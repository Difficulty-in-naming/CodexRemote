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

    func connection(_ address: NWEndpoint.Host, port: NWEndpoint.Port = 47653) -> NWConnection {
        Self.transport(address, port: port) { $0 == fingerprint }
    }

    static func transport(_ host: NWEndpoint.Host, port: NWEndpoint.Port = 47653, verify: @escaping (Data) -> Bool) -> NWConnection {
        let tls = NWProtocolTLS.Options()
        sec_protocol_options_set_verify_block(tls.securityProtocolOptions, { _, trust, complete in
            let ref = sec_trust_copy_ref(trust).takeRetainedValue()
            guard let cert = (SecTrustCopyCertificateChain(ref) as? [SecCertificate])?.first else {
                complete(false)
                return
            }
            complete(verify(Data(SHA256.hash(data: SecCertificateCopyData(cert) as Data))))
        }, .main)
        return NWConnection(host: host, port: port, using: NWParameters(tls: tls, tcp: .init()))
    }

    static func load() -> Pairing? {
        guard let data = loadData(query), let code = String(data: data, encoding: .utf8) else { return nil }
        return Pairing(code)
    }

    private static var routeQuery: Packet {
        var q = query
        q[kSecAttrAccount as String] = "routes"
        return q
    }

    var routes: Packet {
        guard let data = Self.loadData(Self.routeQuery),
              let value = try? JSONSerialization.jsonObject(with: data) as? Packet,
              value.string("scope") == scope else { return [:] }
        return value
    }

    func remember(_ packet: Packet) -> Bool {
        var value = packet
        value["scope"] = scope
        guard let data = try? JSONSerialization.data(withJSONObject: value) else { return false }
        return Self.store(data, in: Self.routeQuery)
    }

    private static func loadData(_ query: Packet) -> Data? {
        var q = query
        q[kSecReturnData as String] = true
        var result: CFTypeRef?
        guard SecItemCopyMatching(q as CFDictionary, &result) == errSecSuccess else { return nil }
        return result as? Data
    }

    static func save(_ code: String) -> Bool { store(Data(code.utf8), in: query) }

    private var terminalItem: Packet {
        var item = Self.query
        item[kSecAttrAccount as String] = "terminal:" + scope
        return item
    }

    func terminalAccess() -> String? {
        if let data = Self.loadData(terminalItem) { return String(data:data,encoding:.utf8) }
        let value = UUID().uuidString.lowercased().replacingOccurrences(of:"-",with:"")
        return Self.store(Data(value.utf8), in:terminalItem) ? value : nil
    }

    private static func store(_ data: Data, in query: Packet) -> Bool {
        let values: [String: Any] = [kSecValueData as String: data,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly]
        let status = SecItemUpdate(query as CFDictionary, values as CFDictionary)
        if status == errSecItemNotFound {
            return SecItemAdd(query.merging(values) { _, value in value } as CFDictionary, nil) == errSecSuccess
        }
        return status == errSecSuccess
    }

    static func forget() -> Bool {
        if let pair = load() {
            let result = SecItemDelete(pair.terminalItem as CFDictionary)
            guard result == errSecSuccess || result == errSecItemNotFound else { return false }
        }
        let cleared = SecItemDelete(routeQuery as CFDictionary)
        guard cleared == errSecSuccess || cleared == errSecItemNotFound else { return false }
        let status = SecItemDelete(query as CFDictionary)
        return status == errSecSuccess || status == errSecItemNotFound
    }
}

// The loopback adapter carries only TLS records. No pairing secret goes into the WebSocket handshake.
@MainActor final class RelayPipe {
    private var listener: NWListener?
    private var pipe: NWConnection?
    private var web: URLSessionWebSocketTask?
    private var download: Task<Void, Never>?

    func start(_ routes: Packet, ready: @escaping (NWEndpoint.Port) -> Void, failed: @escaping () -> Void) {
        let address = routes.string("url"), ticket = routes.string("ticket")
        guard address.range(of: "^wss://[a-zA-Z0-9.-]+$", options: .regularExpression) != nil,
              ticket.range(of: "^[0-9a-f]{64}$", options: .regularExpression) != nil,
              let url = URL(string: address + "/phone") else { failed(); return }
        var request = URLRequest(url: url, timeoutInterval: 12)
        request.setValue("Bearer " + ticket, forHTTPHeaderField: "Authorization")
        let ws = URLSession.shared.webSocketTask(with: request)
        ws.maximumMessageSize = 65536
        web = ws
        ws.resume()
        download = Task { [weak self] in
            do {
                guard case .string("ready") = try await ws.receive(), !Task.isCancelled else {
                    throw URLError(.badServerResponse)
                }
                let params = NWParameters.tcp
                params.requiredLocalEndpoint = .hostPort(host: "127.0.0.1", port: .any)
                let server = try NWListener(using: params)
                guard self != nil else { ws.cancel(); return }
                self?.listener = server
                server.stateUpdateHandler = { [weak self, weak server] state in
                    Task { @MainActor in
                        guard let self, let server, self.listener === server else { return }
                        switch state {
                        case .ready:
                            if let port = server.port { ready(port) } else { failed() }
                        case .failed: failed()
                        default: break
                        }
                    }
                }
                server.newConnectionHandler = { [weak self] peer in
                    Task { @MainActor in
                        guard let self, self.listener != nil else { peer.cancel(); return }
                        self.listener?.cancel()
                        self.listener = nil
                        self.pipe = peer
                        peer.start(queue: .main)
                        self.upload(peer, ws)
                        self.download = Task { [weak self] in
                            do {
                                while !Task.isCancelled {
                                    guard case .data(let data) = try await ws.receive() else { break }
                                    try await withCheckedThrowingContinuation { (done: CheckedContinuation<Void, Error>) in
                                        peer.send(content: data, completion: .contentProcessed { error in
                                            if let error { done.resume(throwing: error) } else { done.resume() }
                                        })
                                    }
                                }
                            } catch { /* A broken tunnel ends the inner TLS stream. */ }
                            self?.stop()
                        }
                    }
                }
                server.start(queue: .main)
            } catch { if !Task.isCancelled { failed() } }
        }
    }

    private func upload(_ peer: NWConnection, _ ws: URLSessionWebSocketTask) {
        peer.receive(minimumIncompleteLength: 1, maximumLength: 32768) { [weak self] data, _, end, error in
            Task { @MainActor in
                guard let self, self.pipe === peer else { return }
                do {
                    if let data { try await ws.send(.data(data)) }
                    if end || error != nil { self.stop() } else { self.upload(peer, ws) }
                } catch { self.stop() }
            }
        }
    }

    func stop() {
        download?.cancel()
        listener?.cancel()
        listener = nil
        pipe?.cancel()
        pipe = nil
        web?.cancel(with: .goingAway, reason: nil)
        web = nil
    }
}

// The QR pin is checked during TLS, before the pairing secret is sent.
@MainActor final class Connection {
    private var socket: NWConnection?
    private var pending = Data()
    private var searchOffset = 0
    private var deadline: Task<Void, Never>?
    var onPacket: ((Packet) -> Void)?
    var onStream: ((Data) -> Void)?
    var pairingOnly = false
    var onDisconnect: ((String) -> Void)?
    private var candidates: [NWConnection] = []
    private var relayDelay: Task<Void, Never>?
    private var relay: RelayPipe?
    private var probe: Task<Void, Never>?
    private var checking: NWConnection?
    private var lastSend = Date.distantPast
    private(set) var direct: NWEndpoint.Host?
    var connected: Bool { socket != nil || !candidates.isEmpty || relay != nil }
    var relayed: Bool { relay != nil && socket != nil }

    private func addresses(_ pair: Pairing) -> [NWEndpoint.Host] {
        var ips = [pair.host]
        for value in (pair.routes["direct"] as? [String] ?? []).prefix(2) {
            if let ip = IPv4Address(value), IPRequest.isPrivate(ip), !ips.contains(.ipv4(ip)) {
                ips.append(.ipv4(ip))
            }
        }
        return ips
    }

    private var initial: Packet?

    func start(_ pair: Pairing, hello: Packet? = nil) {
        stop()
        initial = hello
        for ip in addresses(pair) { attempt(pair.connection(ip), pair, ip) }
        if !pair.routes.string("url").isEmpty {
            relayDelay = Task { [weak self] in
                try? await Task.sleep(nanoseconds: 2_500_000_000)
                if !Task.isCancelled { self?.openRelay(pair) }
            }
        }
        expectResponse(in: 20)
    }

    private func openRelay(_ pair: Pairing) {
        relayDelay?.cancel()
        relayDelay = nil
        let tunnel = RelayPipe()
        relay = tunnel
        tunnel.start(pair.routes, ready: { [weak self, weak tunnel] port in
            guard let self, let tunnel, self.relay === tunnel else { return }
            self.attempt(pair.connection("127.0.0.1", port: port), pair, nil)
        }, failed: { [weak self, weak tunnel] in
            guard let self, let tunnel, self.relay === tunnel else { return }
            tunnel.stop()
            self.relay = nil
            if self.candidates.isEmpty { self.failed() }
        })
    }

    private func watchPath(_ peer: NWConnection) {
        peer.viabilityUpdateHandler = { [weak self, weak peer] viable in
            guard !viable else { return }
            Task { @MainActor in
                if let self, let peer, self.socket === peer { self.failed() }
            }
        }
    }

    private func attempt(_ peer: NWConnection, _ pair: Pairing, _ ip: NWEndpoint.Host?) {
        candidates.append(peer)
        watchPath(peer)
        peer.stateUpdateHandler = { [weak self, weak peer] state in
            Task { @MainActor in
                guard let self, let peer, self.candidates.contains(where: { $0 === peer }) else { return }
                switch state {
                case .ready:
                    self.adopt(peer, pair, ip)
                case .waiting, .failed:
                    self.candidates.removeAll { $0 === peer }
                    peer.cancel()
                    if ip == nil { self.relay?.stop(); self.relay = nil }
                    if self.candidates.isEmpty {
                        if self.relayDelay != nil { self.openRelay(pair) }
                        else if self.relay == nil { self.failed() }
                    }
                default: break
                }
            }
        }
        peer.start(queue: .main)
    }

    private func adopt(_ peer: NWConnection, _ pair: Pairing, _ ip: NWEndpoint.Host?) {
        relayDelay?.cancel()
        relayDelay = nil
        for other in candidates where other !== peer { other.cancel() }
        candidates.removeAll()
        pauseProbes()
        if ip != nil { relay?.stop(); relay = nil }
        direct = ip
        socket?.cancel()
        socket = peer
        pending.removeAll()
        searchOffset = 0
        expectResponse(in: onStream == nil ? 15 : 65)
        send(initial ?? ["token": pair.token, "compact": true, "media": true, "questions": true, "routes": true])
        initial = nil
        read(peer)
    }

    func pauseProbes() {
        probe?.cancel()
        probe = nil
        checking?.cancel()
        checking = nil
    }

    func probeDirect(_ pair: Pairing, successes: Int = 0, index: Int = 0) {
        pauseProbes()
        guard relayed else { return }
        let ips = addresses(pair)
        let ip = ips[index % ips.count]
        probe = Task { [weak self] in
            try? await Task.sleep(nanoseconds: successes > 0 ? 5_000_000_000 : 15_000_000_000)
            guard !Task.isCancelled, let self, self.relayed else { return }
            let peer = pair.connection(ip)
            self.checking = peer
            self.watchPath(peer)
            peer.stateUpdateHandler = { [weak self, weak peer] state in
                Task { @MainActor in
                    guard let self, let peer, self.checking === peer else { return }
                    if case .ready = state {
                        if successes >= 2 && Date().timeIntervalSince(self.lastSend) > 3 {
                            self.checking = nil
                            self.adopt(peer, pair, ip)
                        } else { self.probeDirect(pair, successes: successes + 1, index: index) }
                    }
                }
            }
            peer.start(queue: .main)
            try? await Task.sleep(nanoseconds: 3_000_000_000)
            if !Task.isCancelled { self.probeDirect(pair, index: index + 1) }
        }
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
        initial = nil
        pauseProbes()
        relayDelay?.cancel()
        relayDelay = nil
        for peer in candidates { peer.cancel() }
        candidates.removeAll()
        relay?.stop()
        relay = nil
        direct = nil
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

    func send(_ object: Packet, payload: Data? = nil) {
        guard let connection = socket, var data = try? JSONSerialization.data(withJSONObject: object) else { return }
        lastSend = Date()
        data.append(10)
        if let payload { data.append(payload) }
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
                if let data, let stream = self.onStream {
                    self.deadline?.cancel()
                    stream(data)
                    guard self.socket === connection else { return }
                } else if let data {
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

    static func isPrivate(_ address: IPv4Address) -> Bool {
        let a = address.rawValue[0], b = address.rawValue[1]
        return a == 10 || (a == 192 && b == 168) || (a == 172 && (16...31).contains(b))
            || (a == 100 && (64...127).contains(b))
    }

    func start(_ ip: String, complete: @escaping (String) -> Void) {
        guard !busy, let address = IPv4Address(ip) else { message = "请输入有效的 IPv4 地址。"; return }
        guard Self.isPrivate(address) else { message = "请使用局域网或私人 VPN 地址。"; return }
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
