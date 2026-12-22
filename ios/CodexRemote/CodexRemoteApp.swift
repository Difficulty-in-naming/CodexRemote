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
        .task {
            if UserDefaults.standard.object(forKey:"notify") as? Bool != false {
                _ = try? await UNUserNotificationCenter.current().requestAuthorization(options:[.alert,.sound])
            }
        }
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
                Section {
                    Toggle("完成与授权通知",isOn:$notify)
                    Toggle("通知提示音",isOn:$sound).disabled(!notify)
                    Button("系统通知设置") {
                        if let url = URL(string:UIApplication.openNotificationSettingsURLString) { UIApplication.shared.open(url) }
                    }
                } footer: { Text("通知依赖与电脑的连接。iOS 挂起应用后，回到前台会同步最新进度。") }
                Section("连接电脑") { AddressButtons { dismiss() } }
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
            .navigationTitle("设置")
            .toolbar { Button("完成") { dismiss() } }
            .onAppear { if remote.connected && remote.choices.isEmpty { remote.send("models") } }
        }
    }
}

private struct AddressButtons: View {
    @EnvironmentObject var remote: Remote
    @Environment(\.scenePhase) var phase
    @StateObject private var request = IPRequest()
    @State private var ip = ""
    @State private var mesh = false
    @State private var open = false
    var done: () -> Void = {}

    var body: some View {
        HStack(spacing:24) {
            Button("输入 IP 连接") { mesh = false; open = true }
            Button("CF 连接") { mesh = true; open = true }
        }
        .buttonStyle(.borderless)
        .sheet(isPresented:$open, onDismiss:{ request.cancel() }) {
            NavigationStack {
                Form {
                    Section {
                        TextField(mesh ? "电脑的 Mesh IPv4 地址" : "电脑的 IPv4 地址",text:$ip)
                            .keyboardType(.decimalPad).disabled(request.busy)
                    } footer: {
                        if mesh {
                            Text("两端用 Cloudflare One 加入同一 Zero Trust 组织。在电脑端点「CF 连接」核对 Mesh 地址。")
                        } else { Text("输入电脑连接窗口中的局域网或私人 VPN 地址。") }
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
                            request.start(ip.trimmingCharacters(in:.whitespacesAndNewlines),mesh:mesh) { value in
                                open = false
                                remote.pairWith(value)
                                done()
                            }
                        }.disabled(ip.isEmpty)
                    } else if !request.code.isEmpty {
                        Button("一致，同意配对") { request.confirm() }.disabled(request.confirmed)
                    }
                }
                .navigationTitle(mesh ? "CF 连接" : "输入 IP 连接")
                .toolbar { Button("取消") { request.cancel(); open = false } }
                .onChange(of:phase) { _, next in if next == .background { request.cancel(); open = false } }
            }
            .presentationDetents([.medium,.large])
        }
    }
}
