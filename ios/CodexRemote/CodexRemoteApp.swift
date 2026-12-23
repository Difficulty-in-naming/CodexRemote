import SwiftUI
import UserNotifications
import VisionKit
import Vision
import AVFoundation

@main
struct CodexRemoteApp: App {
    @StateObject private var remote = Remote()
    @UIApplicationDelegateAdaptor(Notifications.self) private var notifications
    @Environment(\.scenePhase) private var phase

    var body: some Scene {
        WindowGroup {
            Group {
                if remote.pair == nil { PairView() }
                else { HomeView() }
            }
            .environmentObject(remote)
            .onChange(of: phase, initial: true) { _, next in
                if next == .active { remote.resume() }
                if next == .background { remote.suspend() }
            }
            .onChange(of: notifications.target) { _, id in
                if !id.isEmpty { remote.go(id); notifications.target = "" }
            }
            .onOpenURL { url in
                if url.scheme == "codexremote", url.host == "chat", UUID(uuidString: url.lastPathComponent) != nil {
                    remote.go(url.lastPathComponent)
                }
            }
            .alert("Codex 远程",isPresented:Binding(get:{ !remote.error.isEmpty },set:{ if !$0 { remote.error = "" } })) {
                Button("好") {}
            } message: { Text(remote.error) }
            .preferredColorScheme(.dark)
        }
    }
}

final class Notifications: NSObject, UIApplicationDelegate, UNUserNotificationCenterDelegate, ObservableObject {
    @Published var target = ""
    func application(_ application: UIApplication, didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey:Any]? = nil) -> Bool {
        UNUserNotificationCenter.current().delegate = self
        return true
    }
    func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification,
                                withCompletionHandler completion: @escaping (UNNotificationPresentationOptions) -> Void) {
        completion([.banner,.sound])
    }
    func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse,
                                withCompletionHandler completion: @escaping () -> Void) {
        if let id = response.notification.request.content.userInfo["thread"] as? String {
            DispatchQueue.main.async { self.target = id }
        }
        completion()
    }
}

struct PairView: View {
    @EnvironmentObject private var remote: Remote
    @State private var code = ""
    @State private var scanning = false
    @State private var manual = false
    var body: some View {
        VStack(spacing:20) {
            Image(systemName:"terminal.fill").font(.system(size:50))
            Text("连接电脑").font(.largeTitle.bold())
            Text("在同一局域网或私人 VPN 内，打开电脑上的「Codex 远程连接」。")
                .multilineTextAlignment(.center).foregroundStyle(.secondary)
            if DataScannerViewController.isSupported {
                Button("扫码连接",systemImage:"qrcode.viewfinder") {
                    Task {
                        if await AVCaptureDevice.requestAccess(for:.video), DataScannerViewController.isAvailable {
                            scanning = true
                        } else { manual = true; remote.error = "无法使用相机，请粘贴电脑配对码。" }
                    }
                }.buttonStyle(.borderedProminent).controlSize(.large)
            }
            AddressButtons()
            if manual || !DataScannerViewController.isSupported {
                SecureField("电脑上复制的配对码",text:$code).textFieldStyle(.roundedBorder).textInputAutocapitalization(.never)
                Button("连接") { remote.pairWith(code) }.disabled(code.isEmpty)
            } else { Button("粘贴配对码") { manual = true } }
        }
        .padding(28).frame(maxWidth:440)
        .sheet(isPresented:$scanning) {
            NavigationStack {
                QRScanner { value in
                    scanning = false
                    if value.isEmpty {
                        manual = true
                        remote.error = "无法启动扫描，请粘贴电脑配对码。"
                    } else { remote.pairWith(value) }
                }
                .navigationTitle("对准电脑上的配对二维码")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar { Button("取消") { scanning = false } }
            }
        }
    }
}

struct QRScanner: UIViewControllerRepresentable {
    let found: (String) -> Void
    final class Delegate: NSObject, DataScannerViewControllerDelegate {
        let found: (String) -> Void
        init(_ found: @escaping (String) -> Void) { self.found = found }
        func dataScanner(_ scanner: DataScannerViewController, didAdd items: [RecognizedItem], allItems: [RecognizedItem]) {
            for item in items {
                if case .barcode(let barcode) = item, let code = barcode.payloadStringValue, Pairing(code) != nil {
                    scanner.stopScanning()
                    found(code)
                    return
                }
            }
        }
    }
    func makeCoordinator() -> Delegate { Delegate(found) }
    func makeUIViewController(context: Context) -> DataScannerViewController {
        let scanner = DataScannerViewController(recognizedDataTypes:[.barcode(symbologies:[.qr])])
        scanner.delegate = context.coordinator
        return scanner
    }
    func updateUIViewController(_ scanner: DataScannerViewController, context: Context) {
        guard !scanner.isScanning else { return }
        DispatchQueue.main.async {
            do { try scanner.startScanning() } catch { found("") }
        }
    }
    static func dismantleUIViewController(_ scanner: DataScannerViewController, coordinator: Delegate) {
        scanner.stopScanning()
    }
}

struct HomeView: View {
    @EnvironmentObject var remote: Remote
    @State private var query = ""
    @State private var settings = false
    @State private var terminal = false
    @State private var projects = false
    @State private var expanded = Set<String>()
    @State private var initialized = false
    private var filtered: [Packet] {
        remote.rows.filter { query.isEmpty || ($0.string("name")+" "+$0.string("group")).localizedCaseInsensitiveContains(query) }
    }
    private func groups(_ rows: [Packet]) -> [String] {
        var seen = Set<String>()
        return rows.map { $0.string("project") }.filter { seen.insert($0).inserted }
    }
    private func name(_ id: String) -> String {
        remote.rows.first { $0.string("project") == id }?.string("group") ?? "未归入项目"
    }
    var body: some View {
        NavigationStack {
            List {
                ForEach(groups(filtered),id:\.self) { key in
                    let items = filtered.filter { $0.string("project") == key }
                    Section {
                        DisclosureGroup(isExpanded:Binding(get:{ !query.isEmpty || expanded.contains(key) },
                            set:{ show in
                                if show { expanded.insert(key) } else { expanded.remove(key) }
                            })) {
                            ForEach(items,id:\.rowID) { row in
                                Button { remote.open(row.rowID) } label: {
                                    HStack {
                                        if row.running { ProgressView().controlSize(.small) }
                                        else if remote.unread.contains(row.rowID) { Circle().fill(.blue).frame(width:9,height:9) }
                                        Text(row.string("name")).lineLimit(1)
                                        Spacer()
                                        Text(Date(timeIntervalSince1970:Double(row.integer("at"))),format:.dateTime.month(.twoDigits).day(.twoDigits))
                                            .foregroundStyle(.secondary).font(.caption).lineLimit(1)
                                    }
                                }.tint(.primary)
                                .contextMenu { CopyActions(id:row.rowID) }
                            }
                        } label: {
                            Label(name(key),systemImage:"folder")
                            Spacer()
                            if !expanded.contains(key) && items.contains(where: { $0.running }) { ProgressView() }
                            if !expanded.contains(key) && items.contains(where: { remote.unread.contains($0.rowID) }) {
                                Circle().fill(.blue).frame(width:9,height:9)
                            }
                            Text("\(items.count)").foregroundStyle(.secondary)
                        }
                    }
                }
            }
            .navigationTitle("所有聊天")
            .searchable(text:$query,prompt:"搜索聊天或项目")
            .onChange(of:remote.rows.count,initial:true) { _, count in
                if count > 0 && !initialized {
                    expanded = Set(groups(remote.rows).prefix(2))
                    initialized = true
                }
            }
            .toolbar {
                terminalButton
                Button("新建聊天",systemImage:"square.and.pencil") { projects = true }.disabled(!remote.connected)
                Button("设置",systemImage:"gearshape") { settings = true }
            }
            .confirmationDialog("选择项目",isPresented:$projects) {
                ForEach(groups(remote.rows).filter { $0 != "-" },id:\.self) { key in
                    Button(name(key)) { remote.open("",project:key) }
                }
                Button("未归入项目") { remote.open("",project:"-") }
            }
            .navigationDestination(isPresented:Binding(get:{ remote.inChat },set:{ if !$0 && remote.inChat { remote.open("") } })) {
                Conversation().toolbar {
                    terminalButton
                    Button("设置",systemImage:"gearshape") { settings = true }
                    if !remote.current.isEmpty { Menu("会话操作",systemImage:"ellipsis") { CopyActions(id:remote.current) } }
                }
            }
        }
        .safeAreaInset(edge:.top) {
            if !remote.connected {
                HStack { Text(remote.status); Button("重新配对") { remote.forget() } }
                    .font(.subheadline).frame(maxWidth:.infinity).padding(8).background(.thinMaterial)
            }
        }
        .sheet(isPresented:$settings) { SettingsView() }
        .sheet(isPresented:$terminal) {
            if let pair = remote.pair { TerminalView(pair:pair,thread:remote.current) }
        }
        .onChange(of:remote.current) { _, _ in terminal = false }
        .task {
            if UserDefaults.standard.object(forKey:"notify") as? Bool != false {
                _ = try? await UNUserNotificationCenter.current().requestAuthorization(options:[.alert,.sound])
            }
        }
    }

    private var terminalButton: some View {
        Button("远程终端",systemImage:"terminal") { terminal = true }.disabled(!remote.connected)
    }
}

private struct TerminalView: View {
    let pair: Pairing
    let thread: String
    @Environment(\.dismiss) private var dismiss
    @State private var wire = Connection()
    @State private var state = "connecting"
    @State private var code = ""
    @State private var host = ""
    @State private var cwd = ""
    @State private var shell = ""
    @State private var ssh = false
    @State private var target = ""
    @State private var command = ""
    @State private var confirming = false
    @State private var message = ""
    @State private var output = ""

    private var destination: String {
        ssh ? "\(host) → SSH · \(target)" : "\(host) · \(shell)\n\(cwd)"
    }

    var body: some View {
        NavigationStack {
            Form {
                if state == "locked" {
                    Section {
                        SecureField("8 位终端授权码",text:$code).keyboardType(.numberPad)
                        Button("授权此手机") { connect() }.disabled(code.count != 8)
                    } footer: { Text("在电脑连接程序点「授权终端」，输入一次性授权码。仅此手机可用，电脑端退出后失效。") }
                } else if state == "ready" || state == "running" {
                    Section {
                        Picker("终端",selection:$ssh) {
                            Text(shell).tag(false)
                            Text("SSH").tag(true)
                        }.pickerStyle(.segmented)
                        if ssh {
                            Text("通过 \(host) 的 SSH 客户端连接").foregroundStyle(.secondary)
                            TextField("主机别名或 user@host",text:$target)
                        } else { Text(verbatim:destination).font(.callout).textSelection(.enabled) }
                        TextField("输入或粘贴命令",text:$command,axis:.vertical)
                            .font(.system(.body,design:.monospaced)).lineLimit(3...8)
                    } footer: {
                        Text(ssh ? "使用电脑上已信任、可免交互登录的主机。" : "每次启动新进程，命令不会发给 Codex。")
                    }
                    .autocorrectionDisabled().textInputAutocapitalization(.never)
                    .disabled(state == "running")
                    if state == "running" {
                        Button("停止并断开",role:.destructive) { disconnect() }
                    } else {
                        Button("运行命令") { confirming = true }
                            .disabled(command.trimmingCharacters(in:.whitespacesAndNewlines).isEmpty ||
                                      command.utf16.count > 16000 || (ssh && target.isEmpty))
                    }
                } else if state == "connecting" { ProgressView("正在连接电脑…") }
                else { Button("重新连接") { connect() } }
                if !message.isEmpty { Text(verbatim:message).font(.callout) }
                if !output.isEmpty {
                    Section {
                        Button("复制输出",systemImage:"doc.on.doc") { UIPasteboard.general.string = output }
                        Text(verbatim:output).font(.system(.callout,design:.monospaced)).textSelection(.enabled)
                    }
                }
            }
            .navigationTitle("远程终端").navigationBarTitleDisplayMode(.inline)
            .toolbar { Button("关闭") { dismiss() } }
            .alert("确认运行命令？",isPresented:$confirming) {
                Button("取消",role:.cancel) {}
                Button("运行") {
                    guard state == "ready" else { return }
                    state = "running"
                    message = "运行中 · 最长 60 秒，关闭会断开终端"
                    output = ""
                    wire.send(["op":"run","mode":ssh ? "ssh":"local","target":target,"command":command])
                    wire.expectResponse(in:75)
                }
            } message: { Text(verbatim:destination+"\n\n"+command) }
        }
        .onAppear { connect() }
        .onDisappear { wire.stop(); wire.onPacket = nil; wire.onDisconnect = nil }
        .onChange(of:ssh) { _, _ in message = ""; output = "" }
    }

    private func disconnect() {
        wire.stop()
        confirming = false
        message = state == "running" ? "终端已断开，命令可能已执行，请核对结果。" : "终端已断开，请检查连接和授权。"
        state = "disconnected"
    }

    private func connect() {
        guard let access = pair.terminalAccess() else {
            state = "disconnected"
            message = "无法访问终端钥匙串。"
            return
        }
        state = "connecting"
        message = ""
        let tried = !code.isEmpty
        wire.onDisconnect = { _ in disconnect() }
        wire.onPacket = { reply in
            switch reply.string("type") {
            case "locked":
                wire.stop()
                state = "locked"
                if tried { message = "授权码无效或已过期。" }
            case "terminal":
                host = reply.string("host")
                cwd = reply.string("cwd")
                shell = reply.string("shell")
                state = "ready"
            case "result":
                output = reply.string("output")
                message = reply["error"] as? String ?? ("退出码 \(reply.integer("exit"))" + (output.isEmpty ? " · 无输出" : ""))
                state = "ready"
            default:
                disconnect()
                message = reply["message"] as? String ?? "请更新电脑连接程序后再使用终端。"
            }
        }
        wire.start(pair,hello:["op":"terminal","token":pair.token,"id":thread,"access":access,"code":code])
        code = ""
    }
}

struct CopyActions: View {
    let id: String
    var body: some View {
        Button("复制深度链接") { UIPasteboard.general.string = "codex://threads/"+id }
        Button("复制会话 ID") { UIPasteboard.general.string = id }
    }
}

struct SettingsView: View {
    @EnvironmentObject var remote: Remote
    @Environment(\.dismiss) private var dismiss
    @AppStorage("font") private var font = 16
    @AppStorage("notify") private var notify = true
    @AppStorage("sound") private var sound = true
    @State private var page = 0
    @State private var removing = false
    @State private var checking = false
    @State private var update = ""
    private let releases = URL(string:"https://github.com/Difficulty-in-naming/CodexRemote/releases/latest")!

    private func checkGitHub() async {
        checking = true
        defer { checking = false }
        do {
            var request = URLRequest(url:releases,cachePolicy:.reloadIgnoringLocalCacheData,timeoutInterval:15)
            request.httpMethod = "HEAD"
            let (_, response) = try await URLSession.shared.data(for:request)
            guard let url = response.url, url.host == "github.com",
                  url.path.hasPrefix("/Difficulty-in-naming/CodexRemote/releases/tag/v"),
                  let version = Bundle.main.object(forInfoDictionaryKey:"CFBundleShortVersionString") as? String else {
                throw URLError(.badServerResponse)
            }
            let tag = String(url.lastPathComponent.dropFirst())
            update = tag.compare(version,options:.numeric) == .orderedDescending ?
                "GitHub 有新版本 "+tag+"。iOS 需要用 Xcode 签名安装。" : "GitHub 最新正式版 "+tag+"，没有可用更新。"
        } catch { update = "无法连接 GitHub，请稍后重试。" }
    }

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                Picker("设置分类", selection: $page) {
                    Text("聊天").tag(0)
                    Text("通知").tag(1)
                    Text("连接与更新").tag(2)
                }
                .pickerStyle(.segmented)
                .padding(.horizontal)
                .padding(.top, 8)
                TabView(selection: $page) {
                    chatSettings.tag(0)
                    notifications.tag(1)
                    connectionSettings.tag(2)
                }
                .tabViewStyle(.page(indexDisplayMode: .never))
            }
            .background(Color(uiColor: .systemGroupedBackground))
            .navigationTitle("设置")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { Button("完成") { dismiss() } }
            .onAppear { if remote.connected && remote.choices.isEmpty { remote.send("models") } }
        }
        .presentationDetents([.medium, .large])
        .presentationDragIndicator(.visible)
    }

    private var chatSettings: some View {
        Form {
            Stepper("聊天字号  \(font)",value:$font,in:12...22)
            Section {
                Picker("下一步预测",selection:$remote.predictor) {
                    Text("关闭").tag("off")
                    ForEach(remote.choices.filter { ($0["levels"] as? [String] ?? []).contains("low") },id:\.rowID) { item in
                        Text(item.string("name")).tag(item.rowID)
                    }
                }
            } footer: { Text("使用低思考，每轮额外调用一次模型。箭头只填入草稿。") }
        }
    }

    private var notifications: some View {
        Form {
            Section {
                Toggle("完成与授权通知",isOn:$notify)
                Toggle("通知提示音",isOn:$sound).disabled(!notify)
                Button("系统通知设置") {
                    if let url = URL(string:UIApplication.openNotificationSettingsURLString) { UIApplication.shared.open(url) }
                }
            } footer: { Text("通知依赖与电脑的连接。iOS 挂起应用后，回到前台会同步最新进度。") }
        }
    }

    private var connectionSettings: some View {
        Form {
            Section("连接电脑") {
                if remote.connected { LabeledContent("当前连接", value: remote.route) }
                AddressButtons { dismiss() }
            }
            Section("应用更新") {
                Button(checking ? "检查中…" : "从 GitHub 检查更新") {
                    Task { await checkGitHub() }
                }.disabled(checking)
                if !update.isEmpty {
                    Text(update).foregroundStyle(.secondary)
                    Link("查看 GitHub 发布页", destination:releases)
                }
            }
            Button("解除配对",role:.destructive) { removing = true }
                .confirmationDialog("下次使用需要重新扫码",isPresented:$removing) {
                    Button("解除配对",role:.destructive) { dismiss(); remote.forget() }
                }
        }
    }
}

private struct AddressButtons: View {
    @EnvironmentObject var remote: Remote
    @Environment(\.scenePhase) var phase
    @StateObject private var request = IPRequest()
    @State private var ip = ""
    @State private var open = false
    var done: () -> Void = {}

    var body: some View {
        Button("输入 IP 连接") { open = true }
        .buttonStyle(.borderless)
        .sheet(isPresented:$open, onDismiss:{ request.cancel() }) {
            NavigationStack {
                Form {
                    Section {
                        TextField("电脑的 IPv4 地址",text:$ip)
                            .keyboardType(.decimalPad).disabled(request.busy)
                    } footer: {
                        Text("输入电脑连接窗口中的局域网或私人 VPN 地址。")
                    }
                    if !request.message.isEmpty {
                        Section {
                            if !request.code.isEmpty {
                                Text("\(request.code.prefix(4))  \(request.code.dropFirst(4).prefix(4))  \(request.code.suffix(4))")
                                    .font(.title2.monospaced().bold())
                            }
                            Text(request.message)
                        }
                    }
                    if !request.busy {
                        Button("请求配对") {
                            request.start(ip.trimmingCharacters(in:.whitespacesAndNewlines)) { value in
                                open = false
                                remote.pairWith(value)
                                done()
                            }
                        }.disabled(ip.isEmpty)
                    } else if !request.code.isEmpty {
                        Button("一致，同意配对") { request.confirm() }.disabled(request.confirmed)
                    }
                }
                .navigationTitle("输入 IP 连接")
                .toolbar { Button("取消") { request.cancel(); open = false } }
                .onChange(of:phase) { _, next in if next == .background { request.cancel(); open = false } }
            }
            .presentationDetents([.medium,.large])
        }
    }
}
