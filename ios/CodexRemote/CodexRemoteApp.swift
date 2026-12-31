import SwiftUI
import UserNotifications
import VisionKit
import Vision
import AVFoundation

@main
struct CodexRemoteApp: App {
    @StateObject private var remote = Remote()
    @AppStorage("font") private var size = 14
    @UIApplicationDelegateAdaptor(Notifications.self) private var notifications
    @Environment(\.scenePhase) private var phase

    var body: some Scene {
        WindowGroup {
            Group {
                if remote.pair == nil { PairView() }
                else { HomeView().id(remote.pair?.scope) }
            }
            .environmentObject(remote)
            .environment(\.chatSize,CGFloat(min(20,max(12,size))))
            .font(.system(size:CGFloat(min(20,max(12,size)))))
            .tint(Color.action).foregroundStyle(Color.ink)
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
        let soundOnly = notification.request.content.userInfo["soundOnly"] as? Bool == true
        completion(soundOnly ? [.sound] : [.banner,.sound])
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
    @State private var settings = false
    @FocusState private var enteringCode: Bool
    var body: some View {
        GeometryReader { geometry in
            ScrollView {
                VStack(spacing:0) {
                    Path { path in
                        path.move(to:CGPoint(x:19,y:23))
                        path.addLine(to:CGPoint(x:34,y:35))
                        path.addLine(to:CGPoint(x:19,y:48))
                        path.move(to:CGPoint(x:38,y:48))
                        path.addLine(to:CGPoint(x:53,y:48))
                    }
                        .stroke(Color.chatBackground,style:StrokeStyle(lineWidth:5.3,lineCap:.round,lineJoin:.round))
                        .frame(width:72,height:72).background(Color.ink,in:RoundedRectangle(cornerRadius:16))
                        .accessibilityHidden(true)
                    Text("连接电脑").font(.system(size:24,weight:.bold)).padding(.top,24)
                    Text("打开电脑上的「Codex 远程连接」\n用移动数据也能扫「跨网二维码」")
                        .font(.system(size:14)).multilineTextAlignment(.center).lineSpacing(5)
                        .foregroundStyle(Color.muted).padding(.top,16).padding(.bottom,32)
                    if DataScannerViewController.isSupported {
                        Button {
                            Task {
                                if await AVCaptureDevice.requestAccess(for:.video), DataScannerViewController.isAvailable {
                                    scanning = true
                                } else { manual = true; remote.error = "无法使用相机，请粘贴电脑配对码。" }
                            }
                        } label: {
                            Label("扫码连接",systemImage:"qrcode.viewfinder")
                        }.buttonStyle(PrimaryAction())
                    }
                    AddressButtons()
                    Button("粘贴配对码") {
                        manual.toggle()
                        enteringCode = manual
                    }.foregroundStyle(Color.muted).frame(minHeight:44)
                    if manual || !DataScannerViewController.isSupported {
                        HStack {
                            SecureField("电脑上复制的配对码",text:$code)
                                .focused($enteringCode).textInputAutocapitalization(.never)
                                .padding(12).background(Color.surface,in:RoundedRectangle(cornerRadius:12))
                            Button("连接") { remote.pairWith(code); code = "" }.disabled(code.isEmpty)
                        }
                    }
                }
                .frame(maxWidth:340).padding(.horizontal,24).padding(.top,64).padding(.bottom,32)
                .frame(maxWidth:.infinity,minHeight:geometry.size.height)
            }
        }
        .overlay(alignment:.topTrailing) {
            if remote.pair == nil {
                Button { settings = true } label: { ToolIcon(name:"gearshape",label:"设置") }
                    .padding(.trailing,7).padding(.top,10)
            }
        }
        .background(Color.canvas.ignoresSafeArea())
        .sheet(isPresented:$settings) { SettingsView() }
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

struct TerminalView: View {
    let pair: Pairing
    let thread: String
    let chat: Connection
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

    private var address: String { target.trimmingCharacters(in:.whitespacesAndNewlines) }
    private var destination: String {
        ssh ? "\(host) → SSH · \(address)" : "\(host) · \(shell)\n\(cwd)"
    }

    var body: some View {
        MobileSheet(title:"远程终端",close:"关闭") {
            if state == "locked" {
                SecureField("8 位终端授权码",text:$code).keyboardType(.numberPad)
                    .padding(12).background(Color.surface,in:RoundedRectangle(cornerRadius:12))
                Text("在电脑连接程序点「授权终端」，输入一次性授权码。仅此手机可用，电脑端退出后失效。")
                    .foregroundStyle(Color.muted).padding(.top,10)
            } else if state == "ready" || state == "running" {
                terminalForm.disabled(state == "running")
            } else if state == "connecting" { ProgressView("正在连接电脑…") }
            HStack {
                Text(verbatim:message).font(.system(size:13)).foregroundStyle(Color.muted)
                Spacer()
                if !output.isEmpty {
                    Button { UIPasteboard.general.string = output } label: {
                        ToolIcon(name:"doc.on.doc",label:"复制输出")
                    }
                }
            }.padding(.vertical,10)
            if !output.isEmpty {
                Text(verbatim:output).font(.system(.callout,design:.monospaced)).textSelection(.enabled)
                    .padding(12).frame(maxWidth:.infinity,alignment:.leading)
                    .background(Color(rgb:0x101011),in:RoundedRectangle(cornerRadius:14)).padding(.bottom,10)
            }
            if state == "running" {
                Button("停止并断开") { disconnect() }.buttonStyle(PrimaryAction(destructive:true))
            } else if state == "ready" {
                Button("运行命令") { confirming = true }
                    .buttonStyle(PrimaryAction())
                    .disabled(command.trimmingCharacters(in:.whitespacesAndNewlines).isEmpty ||
                              command.utf16.count > 16000 || (ssh && address.isEmpty))
            } else if state != "connecting" {
                Button(state == "locked" ? "授权此手机" : "重新连接") { connect() }
                    .buttonStyle(PrimaryAction())
                    .disabled(state == "locked" && code.range(of:"^[0-9]{8}$",options:.regularExpression) == nil)
            }
        }
        .alert("确认运行命令？",isPresented:$confirming) {
            Button("取消",role:.cancel) {}
            Button("运行") {
                guard state == "ready" else { return }
                state = "running"
                message = "运行中 · 最长 60 秒，关闭会断开终端"
                output = ""
                wire.send(["op":"run","mode":ssh ? "ssh":"local","target":ssh ? address : "","command":command])
                wire.expectResponse(in:75)
            }
        } message: { Text(verbatim:destination+"\n\n"+command) }
        .onAppear { connect() }
        .onDisappear { wire.stop(); wire.onPacket = nil; wire.onDisconnect = nil }
        .onChange(of:ssh) { _,_ in message = ""; output = "" }
    }

    private var terminalForm: some View {
        VStack(alignment:.leading,spacing:10) {
            MobileTabs(labels:[shell,"SSH"],selection:Binding(get:{ ssh ? 1 : 0 },set:{ ssh = $0 == 1 }))
            Text(ssh ? "通过 \(host) 的 SSH 客户端连接" : host+"\n"+cwd)
                .foregroundStyle(Color.muted).textSelection(.enabled)
            if ssh {
                TextField("主机别名或 user@host",text:$target)
                    .padding(12).background(Color.surface,in:RoundedRectangle(cornerRadius:12))
            }
            TextField("输入或粘贴命令",text:$command,axis:.vertical)
                .font(.system(.body,design:.monospaced)).lineLimit(3...8)
                .padding(12).background(Color.surface,in:RoundedRectangle(cornerRadius:12))
            if message.isEmpty {
                Text(ssh ? "使用电脑上已信任、可免交互登录的主机。" : "每次启动新进程，命令不会发给 Codex。")
                    .font(.system(size:13)).foregroundStyle(Color.muted)
            }
        }
        .autocorrectionDisabled().textInputAutocapitalization(.never)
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
        wire.start(pair,hello:["op":"terminal","token":pair.token,"id":thread,"access":access,"code":code], via:chat)
        code = ""
    }
}

struct ComputerPicker: View {
    @EnvironmentObject private var remote: Remote
    @Environment(\.dismiss) private var dismiss
    @State private var adding = false
    @State private var removing = false
    private let computers = Pairing.saved() ?? []

    var body: some View {
        MobileSheet(title:"切换电脑",close:"取消") {
            ForEach(computers,id:\.scope) { computer in
                ChoiceRow(label:computer.label,detail:"\(computer.address) · \(computer.scope.prefix(6))",
                          selected:computer.scope == remote.pair?.scope) {
                    dismiss()
                    if computer.scope != remote.pair?.scope { remote.selectComputer(computer) }
                }
                Divider()
            }
            ChoiceRow(label:"添加电脑",detail:"扫码、粘贴配对码或输入 IP",icon:"qrcode.viewfinder") {
                adding = true
            }
            Divider()
            Button("移除当前电脑",role:.destructive) { removing = true }
                .frame(minHeight:48)
                .confirmationDialog("移除 \(remote.computerName) 后，下次连接需要重新配对",isPresented:$removing,titleVisibility:.visible) {
                    Button("移除",role:.destructive) {
                        dismiss()
                        remote.forget()
                    }
                }
        }
        .sheet(isPresented:$adding) {
            NavigationStack {
                PairView()
                    .navigationTitle("添加电脑")
                    .navigationBarTitleDisplayMode(.inline)
                    .toolbar { Button("取消") { adding = false } }
            }.presentationDetents([.large])
        }
    }
}

struct SettingsView: View {
    @EnvironmentObject var remote: Remote
    @Environment(\.dismiss) private var dismiss
    @AppStorage("font") private var font = 14
    @AppStorage("notify") private var notify = true
    @AppStorage("sound") private var sound = true
    @State private var page = 0
    @State private var computers = false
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

    private var paired: Bool { remote.pair != nil }
    private var size: Int { min(20,max(12,font)) }
    @State private var choosing = false

    var body: some View {
        VStack(spacing:0) {
            SheetHeader(title:"设置",close:"完成")
            MobileTabs(labels:["聊天","通知",paired ? "连接与更新" : "更新"],selection:$page)
                .padding(.horizontal,16).padding(.top,4).padding(.bottom,14)
            TabView(selection:$page) {
                chatSettings.tag(0)
                notifications.tag(1)
                connectionSettings.tag(2)
            }.tabViewStyle(.page(indexDisplayMode:.never))
        }
        .font(.system(size:CGFloat(max(14,size)))).foregroundStyle(Color.ink).tint(Color.action)
        .presentationBackground(Color.panel).presentationCornerRadius(24)
        .presentationDetents([.medium,.large]).presentationDragIndicator(.visible)
        .onAppear { if remote.connected && remote.choices.isEmpty { remote.send("models") } }
        .sheet(isPresented:$choosing) {
            MobileSheet(title:"下一步预测",close:"取消") {
                ChoiceRow(label:"关闭",selected:remote.predictor == "off") { remote.predictor = "off"; choosing = false }
                ForEach(remote.choices.filter { $0.levels.contains("low") },id:\.rowID) { item in
                    Divider()
                    ChoiceRow(label:item.string("name"),selected:remote.predictor == item.rowID) {
                        remote.predictor = item.rowID
                        choosing = false
                    }
                }
            }
        }
    }

    private var chatSettings: some View {
        ScrollView {
            VStack(spacing:13) {
                VStack(spacing:0) {
                    HStack {
                        Text("字号")
                        Text("\(size)").foregroundStyle(Color.muted)
                        Spacer()
                        Button("恢复默认") { font = 14 }.tint(Color.muted).frame(minHeight:44)
                    }
                    HStack {
                        Button("A") { font = max(12,size-1) }.font(.system(size:13))
                            .frame(width:34,height:46).accessibilityLabel("减小字号")
                        Slider(value:Binding(get:{ Double(size) },set:{ font = Int($0) }),in:12...20,step:1)
                            .accessibilityLabel("字号").accessibilityValue("\(size)")
                        Button("A") { font = min(20,size+1) }.font(.system(size:23))
                            .frame(width:34,height:46).accessibilityLabel("增大字号")
                    }.tint(Color.ink)
                }.padding(.horizontal,16).padding(.vertical,2).background(Color.surface,in:RoundedRectangle(cornerRadius:16))
                if paired {
                    VStack(alignment:.leading,spacing:3) {
                        if remote.predictionMode == "model" {
                            Button { choosing = true } label: {
                                HStack {
                                    Text("下一步预测")
                                    Spacer()
                                    Text(predictionName).lineLimit(1).foregroundStyle(Color.muted)
                                    Image(systemName:"chevron.right").font(.caption).foregroundStyle(Color.muted)
                                }.frame(minHeight:48).contentShape(Rectangle())
                            }.buttonStyle(.plain).disabled(remote.choices.isEmpty)
                        } else {
                            Toggle("下一步预测",isOn:$remote.automaticPredictions)
                                .frame(minHeight:48).disabled(!["desktop","gateway"].contains(remote.predictionMode))
                        }
                        Text(predictionNote)
                            .font(.system(size:CGFloat(max(13,size-1)))).lineSpacing(4)
                            .foregroundStyle(Color.muted).padding(.bottom,11)
                    }.padding(.horizontal,16).background(Color.surface,in:RoundedRectangle(cornerRadius:16))
                }
            }.padding(.horizontal,16)
        }
    }

    private var predictionNote: String {
        switch remote.predictionMode {
        case "desktop": return "只显示联动桌面已有的建议。点灰色箭头填入草稿。"
        case "gateway": return "使用网关的官方预测配置，可能消耗额度。点灰色箭头填入草稿。"
        case "model": return "每轮额外调用一次模型，使用低思考。点灰色箭头只填入草稿，不会发送。"
        default:
            if !remote.connected { return "请先连接电脑。" }
            return remote.menu.isEmpty ? "正在读取预测设置…" : "请将电脑连接程序更新至 1.0.25 或更高版本。"
        }
    }

    private var predictionName: String {
        if remote.predictor == "off" { return "关闭" }
        return remote.choices.first { $0.rowID == remote.predictor }?.string("name") ?? remote.predictor
    }

    private var notifications: some View {
        ScrollView {
            VStack(spacing:0) {
                Toggle("完成与授权通知",isOn:$notify).frame(minHeight:48)
                    .onChange(of:notify) { _,enabled in
                        if enabled { Task { _ = try? await UNUserNotificationCenter.current().requestAuthorization(options:[.alert,.sound]) } }
                    }
                Divider()
                Toggle("通知提示音",isOn:$sound).disabled(!notify).frame(minHeight:48)
                Divider()
                Button {
                    if let url = URL(string:UIApplication.openNotificationSettingsURLString) { UIApplication.shared.open(url) }
                } label: {
                    HStack {
                        Text("系统通知设置")
                        Spacer()
                        Image(systemName:"chevron.right").foregroundStyle(Color.muted)
                    }.frame(minHeight:48).contentShape(Rectangle())
                }.buttonStyle(.plain)
                Text("iOS 挂起应用后，回到前台会同步最新进度。")
                    .font(.system(size:13)).foregroundStyle(Color.muted)
                    .frame(maxWidth:.infinity,alignment:.leading).padding(.bottom,11)
            }
            .tint(Color(rgb:0x168af3)).padding(.horizontal,16)
            .background(Color.surface,in:RoundedRectangle(cornerRadius:16)).padding(.horizontal,16)
        }
    }

    private var connectionSettings: some View {
        ScrollView {
            VStack(spacing:13) {
                if paired {
                    VStack(spacing:0) {
                        Button { computers = true } label: {
                            LabeledContent("切换电脑",value:remote.computerName)
                                .frame(minHeight:48).contentShape(Rectangle())
                        }.buttonStyle(.plain)
                        Divider()
                        LabeledContent("连接方式",value:remote.connected ? remote.route : "未连接").frame(minHeight:48)
                        Divider()
                        AddressButtons { dismiss() }
                    }.padding(.horizontal,16).background(Color.surface,in:RoundedRectangle(cornerRadius:16))
                }
                VStack(spacing:0) {
                    LabeledContent("当前版本",value:Bundle.main.object(forInfoDictionaryKey:"CFBundleShortVersionString") as? String ?? "—")
                        .frame(minHeight:48)
                    Divider()
                    Button(checking ? "检查中…" : "从 GitHub 检查更新") { Task { await checkGitHub() } }
                        .frame(minHeight:48).disabled(checking)
                    if !update.isEmpty {
                        Text(update).font(.system(size:13)).foregroundStyle(Color.muted)
                        Link("查看 GitHub 发布页",destination:releases).frame(minHeight:44)
                    }
                }.padding(.horizontal,16).background(Color.surface,in:RoundedRectangle(cornerRadius:16))
            }.padding(.horizontal,16)
        }
        .sheet(isPresented:$computers) { ComputerPicker() }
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
            .frame(minHeight:48)
            .sheet(isPresented:$open,onDismiss:{ request.cancel() }) {
                MobileSheet(title:"输入 IP 连接",close:"取消") {
                    TextField("电脑的局域网或 VPN 地址",text:$ip)
                        .keyboardType(.decimalPad).disabled(request.busy)
                        .padding(12).background(Color.surface,in:RoundedRectangle(cornerRadius:12))
                    if !request.code.isEmpty {
                        Text("\(request.code.prefix(4))  \(request.code.dropFirst(4).prefix(4))  \(request.code.suffix(4))")
                            .font(.title2.monospaced().bold()).frame(maxWidth:.infinity).padding(.top,12)
                    }
                    Text(request.message.isEmpty ? "输入电脑连接窗口中的 IPv4 地址。" : request.message)
                        .foregroundStyle(Color.muted).padding(.vertical,12)
                    if !request.busy {
                        Button("请求配对") {
                            request.start(ip.trimmingCharacters(in:.whitespacesAndNewlines)) { value in
                                open = false
                                remote.pairWith(value)
                                done()
                            }
                        }.buttonStyle(PrimaryAction()).disabled(ip.isEmpty)
                    } else if !request.code.isEmpty {
                        Button("一致，同意配对") { request.confirm() }
                            .buttonStyle(PrimaryAction()).disabled(request.confirmed)
                    }
                }
                .onChange(of:phase) { _,next in if next == .background { request.cancel(); open = false } }
            }
    }
}
