import Foundation
import Network
import Security
import CryptoKit
import Combine

typealias Packet = [String: Any]

struct Pairing {
    let host: NWEndpoint.Host
    let fingerprint: Data
    let token: String
    let scope: String

    init?(_ text: String) {
        let parts = text.components(separatedBy: ":")
        guard parts.count == 5, parts[0] == "CR1", parts[2] == "47653",
              let ip = IPv4Address(parts[1]), parts[3].count == 43, parts[4].count == 43,
              let pin = Data(base64Encoded: parts[3].replacingOccurrences(of: "-", with: "+")
                .replacingOccurrences(of: "_", with: "/") + "="), pin.count == 32 else { return nil }
        host = .ipv4(ip)
        fingerprint = pin
        token = parts[4]
        scope = parts[3]
    }

    private static let query: [String: Any] = [
        kSecClass as String: kSecClassGenericPassword,
        kSecAttrService as String: "studio.minigames.codexremote",
        kSecAttrAccount as String: "paired-host"
    ]

    func connection() -> NWConnection {
        Self.transport(host) { $0 == fingerprint }
    }

    static func transport(_ host: NWEndpoint.Host, verify: @escaping (Data) -> Bool) -> NWConnection {
        let tls = NWProtocolTLS.Options()
        sec_protocol_options_set_verify_block(tls.securityProtocolOptions, { _, trust, complete in
            let ref = sec_trust_copy_ref(trust).takeRetainedValue()
            guard let cert = (SecTrustCopyCertificateChain(ref) as? [SecCertificate])?.first else {
                complete(false)
                return
            }
            complete(verify(Data(SHA256.hash(data: SecCertificateCopyData(cert) as Data))))
        }, .main)
        return NWConnection(host: host, port: 47653, using: NWParameters(tls: tls, tcp: .init()))
    }

    static func load() -> Pairing? {
        var query = self.query
        query[kSecReturnData as String] = true
        var result: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &result) == errSecSuccess,
              let data = result as? Data, let code = String(data: data, encoding: .utf8) else { return nil }
        return Pairing(code)
    }

    static func save(_ code: String) -> Bool {
        let values: [String: Any] = [kSecValueData as String: Data(code.utf8),
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly]
        let status = SecItemUpdate(query as CFDictionary, values as CFDictionary)
        if status == errSecItemNotFound {
            return SecItemAdd(query.merging(values) { _, value in value } as CFDictionary, nil) == errSecSuccess
        }
        return status == errSecSuccess
    }

    static func forget() -> Bool {
        let status = SecItemDelete(query as CFDictionary)
        return status == errSecSuccess || status == errSecItemNotFound
    }
}

// The QR pin is checked during TLS, before the pairing secret is sent.
@MainActor final class Connection {
    private var socket: NWConnection?
    private var pending = Data()
    private var searchOffset = 0
    private var deadline: Task<Void, Never>?
    var onPacket: ((Packet) -> Void)?
    var pairingOnly = false
    var onDisconnect: ((String) -> Void)?
    var connected: Bool { socket != nil }

    func start(_ pair: Pairing) {
        start(pair.connection(), hello:["token": pair.token, "compact": true, "media": true])
    }

    func start(_ connection: NWConnection, hello: Packet) {
        stop()
        socket = connection
        connection.stateUpdateHandler = { [weak self, weak connection] state in
            Task { @MainActor in
                guard let self, let connection, self.socket === connection else { return }
                switch state {
                case .ready:
                    self.send(hello)
                    self.read(connection)
                case .failed, .waiting: self.failed()
                default: break
                }
            }
        }
        connection.start(queue: .main)
        expectResponse(in: 15)
    }

    func expectResponse(in seconds: UInt64) {
        deadline?.cancel()
        deadline = Task { [weak self] in
            try? await Task.sleep(nanoseconds: seconds * 1_000_000_000)
            if !Task.isCancelled { self?.failed() }
        }
    }

    func stop() {
        deadline?.cancel()
        socket?.cancel()
        socket = nil
        pending.removeAll()
        searchOffset = 0
    }

    private func failed() {
        stop()
        onDisconnect?("电脑未连接，正在重试…")
    }

    func send(_ object: Packet) {
        guard let connection = socket, var data = try? JSONSerialization.data(withJSONObject: object) else { return }
        data.append(10)
        connection.send(content: data, completion: .contentProcessed { [weak self, weak connection] error in
            if error != nil {
                Task { @MainActor in
                    if let connection, self?.socket === connection { self?.failed() }
                }
            }
        })
    }

    private func read(_ connection: NWConnection) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 64 * 1024) { [weak self, weak connection] data, _, ended, error in
            Task { @MainActor in
                guard let self, let connection, self.socket === connection else { return }
                if let data {
                    self.pending.append(data)
                    if self.pairingOnly && self.pending.count > 512 { self.failed(); return }
                    while let end = self.pending.dropFirst(self.searchOffset).firstIndex(of: 10) {
                        let frame = self.pending.prefix(upTo: end)
                        self.pending.removeSubrange(...end)
                        self.searchOffset = 0
                        guard let packet = try? JSONSerialization.jsonObject(with: frame) as? Packet else {
                            self.failed()
                            return
                        }
                        self.expectResponse(in: self.pairingOnly ? 65 : 375)
                        self.onPacket?(packet)
                        if self.socket !== connection { return }
                    }
                    self.searchOffset = self.pending.count
                }
                if ended || error != nil { self.failed() } else { self.read(connection) }
            }
        }
    }
}

@MainActor final class IPRequest: ObservableObject {
    @Published var message = ""
    @Published var code = ""
    @Published var busy = false
    @Published var confirmed = false
    private let link = Connection()
    private var pin = ""

    func cancel(_ reason: String = "") {
        link.stop()
        message = reason
        busy = false
        confirmed = false
        code = ""
        pin = ""
    }

    func start(_ ip: String, mesh: Bool, complete: @escaping (String) -> Void) {
        guard !busy, let address = IPv4Address(ip) else { message = "请输入有效的 IPv4 地址。"; return }
        let a = address.rawValue[0], b = address.rawValue[1]
        let allowed = a == 10 || (a == 192 && b == 168) || (a == 172 && (16...31).contains(b))
            || (a == 100 && (64...127).contains(b))
        guard allowed else { message = "请使用局域网或私人 VPN 地址。"; return }
        if mesh && !(a == 100 && (96...111).contains(b)) {
            message = "请输入 Cloudflare Mesh 默认地址，自定义地址请用「输入 IP 连接」。"
            return
        }
        busy = true
        message = "正在请求配对…"
        link.pairingOnly = true
        link.onDisconnect = { [weak self] _ in
            self?.cancel("未完成配对，请检查电脑是否同意、网络及电脑端版本。")
        }
        link.onPacket = { [weak self] packet in
            guard let self else { return }
            let nonce = packet.string("nonce")
            if packet.string("type") == "verify", self.code.isEmpty, !self.pin.isEmpty,
               nonce.range(of:"^[a-f0-9]{32}$",options:.regularExpression) != nil {
                let data = Data((self.pin + ":" + nonce).utf8)
                self.code = SHA256.hash(data:data).prefix(6).map { String(format:"%02X",$0) }.joined()
                self.message = "请逐位核对。两端都同意后才会连接，60 秒内有效。"
            } else if packet.string("type") == "paired", self.confirmed,
                      packet.string("token").range(of:"^[A-Za-z0-9_-]{43}$",options:.regularExpression) != nil {
                let value = "CR1:\(ip):47653:\(self.pin):" + packet.string("token")
                self.cancel()
                complete(value)
            } else { self.cancel("配对未获同意，或电脑繁忙。请确认电脑已更新后重试。") }
        }
        // This connection sends no stored credentials. The user checks its certificate on both devices.
        let transport = Pairing.transport(.ipv4(address)) { [weak self] digest in
            guard let self, self.busy else { return false }
            self.pin = digest.base64EncodedString().replacingOccurrences(of:"+",with:"-")
                .replacingOccurrences(of:"/",with:"_").replacingOccurrences(of:"=",with:"")
            return true
        }
        link.start(transport,hello:["op":"pair"])
    }

    func confirm() {
        guard busy, !code.isEmpty, !confirmed else { return }
        confirmed = true
        message = "正在等待电脑确认…"
        link.send(["op":"confirm","code":code])
    }
}
