import SwiftUI
import AVKit
import Network

struct Conversation: View {
    @EnvironmentObject var remote: Remote
    @AppStorage("font") private var pointSize = 16
    @State private var atEnd = true
    @State private var scrollID: String?
    @FocusState private var editing: Bool
    @State private var visible = false

    var body: some View {
        VStack(spacing:0) {
            transcript
            if !remote.following {
                Button("回到最新消息",systemImage:"arrow.down") { remote.follow(true); scrollID = "bottom" }
                    .font(.callout).padding(6)
            }
            queue
            editor
            usage
        }
        .navigationTitle(remote.current.isEmpty ? "新聊天" : remote.chat.string("name"))
        .navigationBarTitleDisplayMode(.inline)
        .onAppear { visible = true; if remote.current.isEmpty { editing = true } }
        .onDisappear { visible = false }
        .sheet(item:$remote.document) { doc in
            NavigationStack {
                ScrollView {
                    if doc.title.lowercased().hasSuffix(".md") { MarkdownText(source:doc.content).padding() }
                    else { Text(verbatim:doc.content).textSelection(.enabled).padding() }
                }
                .environment(\.openURL,OpenURLAction { _ in .discarded })
                .navigationTitle(doc.title).navigationBarTitleDisplayMode(.inline)
                .toolbar { Button("完成") { remote.document = nil } }
            }
        }
        .confirmationDialog("消息未发送",isPresented:Binding(get:{ !remote.conflict.isEmpty },set:{ if !$0 { remote.conflict = "" } })) {
            if remote.conflict == "settingsBusy" {
                Button("沿用原设置排队") { remote.submit(inherit:true) }
            } else { Button("重试原聊天") { remote.submit() } }
            if !remote.chat.running { Button("新建分支发送") { remote.submit("forkSend") } }
        }
    }

    // Some desktop runs continue in a record without a new user message.
    private var visibleTurns: [Packet] {
        var result: [Packet] = []
        for var item in remote.turns {
            if let last = result.last, last.running, last.string("answer").isEmpty,
               (item["user"] as? [String] ?? []).isEmpty {
                result.removeLast()
                item["user"] = last["user"]
                item["inputs"] = last["inputs"]
                item["steps"] = last.objects("steps") + item.objects("steps")
            }
            result.append(item)
        }
        return result
    }

    private var transcript: some View {
        ScrollView {
            LazyVStack(alignment:.leading,spacing:18) {
                if remote.more {
                    Button("查看更早的消息") {
                        if let first = remote.turns.first { remote.send("more",["before":first.integer("seq")]) }
                    }.font(.callout).frame(maxWidth:.infinity)
                }
                ForEach(visibleTurns,id:\.rowID) { turn in
                    TurnView(turn:turn,live:turn.rowID == remote.turns.last?.rowID ? remote.live : nil)
                }
                if let request = remote.approval {
                    VStack(alignment:.leading,spacing:10) {
                        Text(request.string("reason")).bold()
                        Text(verbatim:request.string("detail")).font(.system(.footnote,design:.monospaced))
                        HStack {
                            Button("拒绝",role:.destructive) { approve(request,false) }
                            Spacer()
                            Button("允许这一次") { approve(request,true) }
                        }.buttonStyle(.bordered)
                    }.padding().background(.quaternary,in:RoundedRectangle(cornerRadius:16))
                }
                Color.clear.frame(height:2).id("bottom")
            }.scrollTargetLayout().padding()
        }
        .font(.system(size:CGFloat(pointSize)))
        .scrollDismissesKeyboard(.interactively)
        .defaultScrollAnchor(.bottom,for:.initialOffset)
        .scrollPosition(id:$scrollID,anchor:.bottom)
        .onChange(of:remote.current) { _,_ in scrollID = "bottom" }
        .onScrollGeometryChange(for:Bool.self) { geometry in
            geometry.contentSize.height - geometry.visibleRect.maxY < 110
        } action: { _,near in
            atEnd = near
            if near && visible { remote.follow(true) }
        }
        .onScrollPhaseChange { _,phase in
            if phase == .idle && visible { remote.follow(atEnd) }
            if phase == .interacting { remote.follow(false) }
        }
        .onScrollGeometryChange(for:CGFloat.self) { $0.contentSize.height } action: { _,_ in
            if remote.following { scrollID = "bottom" }
        }
        .environment(\.openURL,OpenURLAction { url in
            remote.preview(url.absoluteString)
            return .handled
        })
    }

    private func approve(_ request: Packet,_ yes: Bool) {
        if let key = request["key"] { remote.send("approve",["key":key,"yes":yes]) }
    }

    @ViewBuilder private var queue: some View {
        if !remote.queued.isEmpty {
            ScrollView {
                ForEach(remote.queued,id:\.rowID) { item in
                    HStack {
                        VStack(alignment:.leading) {
                            Text(item.string("text")).lineLimit(2)
                            Text("已排队").font(.caption).foregroundStyle(.secondary)
                        }
                        Spacer()
                        if remote.chat.running {
                            if remote.chat["mine"] as? Bool == true || remote.chat["canSteer"] as? Bool == true {
                                Button("立即发送") { remote.queueAction(item.rowID,now:true) }
                            } else {
                                Button("如何立即发送") {
                                    remote.error = "这轮任务没有联动，消息会在本轮结束后发送。下次请从手机发起任务，或在电脑端连接程序中点「联动打开 Codex」再开始任务。"
                                }
                            }
                        }
                        Button("撤回") { remote.queueAction(item.rowID,now:false) }
                    }.font(.callout).padding(.horizontal)
                }
            }.frame(maxHeight:110).disabled(!remote.queueKey.isEmpty || !remote.connected)
        }
    }

    private var editor: some View {
        let typed = !remote.draft.trimmingCharacters(in:.whitespacesAndNewlines).isEmpty
        let stop = !typed && remote.chat.running && remote.chat["mine"] as? Bool == true
        return VStack(alignment:.leading,spacing:8) {
            HStack(spacing:2) {
                let hint = remote.suggested.isEmpty ? (remote.chat.running ? "回车排队" : "输入消息") : ""
                TextField(hint,text:$remote.draft,axis:.vertical)
                    .focused($editing).lineLimit(1...6)
                    .submitLabel(.send)
                    .onSubmit { if typed { remote.submit() } }
                    .overlay(alignment:.leading) {
                        if remote.draft.isEmpty {
                            Text(remote.suggested).lineLimit(1).foregroundStyle(.secondary).allowsHitTesting(false)
                        }
                    }
                if !remote.suggested.isEmpty && remote.draft.isEmpty {
                    Button { remote.acceptSuggestion() } label: {
                        Image(systemName:"arrow.turn.down.left").font(.footnote).foregroundStyle(.secondary).frame(width:38,height:36)
                    }.accessibilityLabel("填入预测，不发送")
                }
            }.font(.system(size:CGFloat(pointSize))).frame(minHeight:36)
            HStack {
                modelPicker
                depthPicker
                Spacer()
                Button {
                    if stop { remote.send("stop",["turn":remote.chat.string("turn")]) }
                    else { remote.submit(); remote.follow(true); scrollID = "bottom" }
                } label: {
                    Image(systemName:stop ? "stop.circle.fill" : "arrow.up.circle.fill").font(.system(size:34))
                }.accessibilityLabel(stop ? "停止" : remote.chat.running ? "排队发送" : "发送")
                .disabled(!remote.connected || remote.waiting || !(typed || stop))
            }.lineLimit(1).font(.callout).tint(.primary)
        }
        .padding(.horizontal,14).padding(.vertical,9)
        .background(Color(.secondarySystemBackground),in:RoundedRectangle(cornerRadius:24))
        .padding(.horizontal,12)
    }
    private var modelPicker: some View {
        Menu {
            Button("跟随 Codex") { remote.select("","") }
            ForEach(remote.choices,id:\.rowID) { item in
                Button(item.string("name")) {
                    let levels = item["levels"] as? [String] ?? []
                    remote.select(item.rowID,levels.contains(remote.effort) ? remote.effort : item.string("default"))
                }
            }
        } label: {
            Text(remote.choices.first { $0.rowID == remote.model }?.string("name") ?? "跟随 Codex")
            Image(systemName:"chevron.down").font(.caption2)
        }
    }
    private var depthPicker: some View {
        let item = remote.choices.first { $0.rowID == remote.model }
        var levels = item?["levels"] as? [String] ?? []
        if item?["auto"] as? Bool == true && !levels.contains("auto") { levels.insert("auto",at:0) }
        let labels = ["minimal":"最低","none":"关闭","low":"低","medium":"中","high":"高","xhigh":"极高","auto":"Auto"]
        return Menu {
            ForEach(levels,id:\.self) { level in
                Button(labels[level] ?? level) { remote.select(remote.model,level) }
            }
        } label: {
            Text(labels[remote.effort] ?? (remote.effort.isEmpty ? "思考深度" : remote.effort))
            Image(systemName:"chevron.down").font(.caption2)
        }
    }
    private var usage: some View {
        let value = remote.usage
        func metric(_ key: String,_ format: String) -> String {
            if let number = value[key] as? NSNumber { return String(format:format,number.doubleValue) }
            return "—"
        }
        return HStack {
            Text(metric("tps","%.0f")+" tok/s").foregroundStyle(.orange)
            Spacer()
            Text("缓存 "+metric("hit","%.2f%%"))
            Spacer()
            Text((value["partial"] as? Bool == true ? "部分约 " : "会话约 ")+metric("usd","$%.2f"))
            Spacer()
            Text("剩余 "+metric("remaining","%.0f%%")).foregroundStyle(.cyan)
        }.font(.caption).foregroundStyle(.secondary).padding(.horizontal,18).padding(.vertical,8)
    }
}

struct TurnView: View {
    let turn: Packet
    let live: Packet?
    private var steps: [Packet] {
        var value = turn.objects("steps")
        if turn.running, let live { value.append(live) }
        return value
    }
    var body: some View {
        VStack(alignment:.leading,spacing:12) {
            ForEach(Array((turn["user"] as? [String] ?? []).enumerated()),id:\.offset) { index,text in
                if !text.isEmpty { bubble(text) }
                ForEach(turn.objects("inputs").filter { $0.integer("index") == index },id: \.mediaKey) { photo in
                    MediaTile(key:photo.mediaKey,label:"图片附件")
                }
            }
            if turn.running {
                activity(steps)
                ProgressView().controlSize(.small).accessibilityLabel("执行中")
            } else {
                let messages = steps.filter { $0["message"] != nil }
                ForEach(Array(messages.enumerated()),id:\.offset) { _,part in followup(part) }
                if steps.count > messages.count {
                    DisclosureGroup {
                        activity(steps.filter { $0["message"] == nil })
                    } label: {
                        let seconds = max(1,turn.integer("ms")/1000)
                        Text(turn.integer("ms") > 0 ? "用时 \(seconds) 秒" : "执行记录").font(.callout).foregroundStyle(.secondary)
                    }
                }
            }
            if !turn.string("answer").isEmpty { MarkdownText(source:turn.string("answer")) }
        }
    }
    @ViewBuilder private func followup(_ item: Packet) -> some View {
        if !item.string("message").isEmpty { bubble(item.string("message")) }
        ForEach(item["images"] as? [String] ?? [],id:\.self) { key in MediaTile(key:key,label:"图片附件") }
    }
    private func bubble(_ value: String) -> some View {
        Text(verbatim:value).textSelection(.enabled)
            .padding(12).background(Color(.secondarySystemBackground),in:RoundedRectangle(cornerRadius:18))
            .frame(maxWidth:.infinity,alignment:.trailing).padding(.leading,30)
    }
    private func activity(_ parts: [Packet]) -> some View {
        ForEach(Array(parts.enumerated()),id:\.offset) { _,part in
            if let text = part["text"] as? String { MarkdownText(source:text) }
            else if part["message"] != nil { followup(part) }
            else if !part.string("info").isEmpty {
                DisclosureGroup(part.string("label")) { Text(verbatim:part.string("info")).textSelection(.enabled) }
                    .font(.callout).foregroundStyle(.secondary)
            } else { Text(part.string("label")).font(.callout).foregroundStyle(.secondary) }
        }
    }
}

extension Dictionary where Key == String, Value == Any {
    var mediaKey: String { string("key") }
}

struct MarkdownText: View {
    let source: String
    private static let pattern = try! NSRegularExpression(pattern: #"!\[([^\]\n]*)\]\((#(?:image|video)-\d+-(?:\d+|g|u\d+))\)"#)
    private struct Part {
        var text: String
        var key: String?
    }
    private var parts: [Part] {
        let raw = source as NSString
        var result: [Part] = []
        var offset = 0
        for match in Self.pattern.matches(in:source,range:NSRange(location:0,length:raw.length)) {
            if offset < match.range.location {
                result.append(Part(text:raw.substring(with:NSRange(location:offset,length:match.range.location-offset))))
            }
            result.append(Part(text:raw.substring(with:match.range(at:1)),key:raw.substring(with:match.range(at:2))))
            offset = NSMaxRange(match.range)
        }
        if offset < raw.length { result.append(Part(text:raw.substring(from:offset))) }
        return result
    }
    var body: some View {
        VStack(alignment:.leading,spacing:10) {
            ForEach(Array(parts.enumerated()),id:\.offset) { _,part in
                if let key = part.key {
                    MediaTile(key:key,label:part.text).id(key)
                } else {
                    let text = part.text.trimmingCharacters(in:.newlines)
                    if !text.isEmpty {
                        let rendered = try? AttributedString(markdown:text,options:.init(interpretedSyntax:.inlineOnlyPreservingWhitespace))
                        Text(rendered ?? AttributedString(text)).textSelection(.enabled)
                            .lineSpacing(4).frame(maxWidth:.infinity,alignment:.leading)
                    }
                }
            }
        }
    }
}

// Use a separate pinned connection so a video never blocks chat commands.
@MainActor private final class MediaLoad: ObservableObject {
    @Published var image: UIImage?
    @Published var player: AVPlayer?
    @Published var error = ""
    @Published var progress = 0.0
    private var connection: NWConnection?
    private var relay: RelayPipe?
    private var target: URL?
    private var file: FileHandle?
    private var remaining = 0
    private var header = Data()
    private var timeout: Task<Void, Never>?

    func start(_ remote: Remote, key: String, preview: Bool) {
        guard let pair = remote.pair, !remote.current.isEmpty, connection == nil, player == nil, image == nil else { return }
        guard relay == nil else { return }
        let payload: Packet = ["token":pair.token, "op":"media","key":key,"preview":preview,"id":remote.current]
        if remote.wire.relayed {
            let tunnel = RelayPipe()
            relay = tunnel
            armTimeout()
            tunnel.start(pair.routes, ready: { [weak self, weak tunnel] port in
                guard let self, let tunnel, self.relay === tunnel else { return }
                self.load(pair.connection("127.0.0.1", port: port), payload: payload, key: key)
            }, failed: { [weak self, weak tunnel] in
                guard let self, let tunnel, self.relay === tunnel else { return }
                self.fail()
            })
        } else {
            load(pair.connection(remote.wire.direct ?? pair.host), payload: payload, key: key)
        }
    }

    private func load(_ peer: NWConnection, payload: Packet, key: String) {
        connection = peer
        let video = key.hasPrefix("#video-")
        error = ""
        progress = 0
        header.removeAll()
        remaining = 0
        peer.stateUpdateHandler = { [weak self, weak peer] state in
            Task { @MainActor in
                guard let self, let peer, self.connection === peer else { return }
                switch state {
                case .ready:
                    guard var data = try? JSONSerialization.data(withJSONObject:payload) else { self.fail(); return }
                    data.append(10)
                    peer.send(content:data,completion:.contentProcessed { _ in })
                    self.receive(peer,video:video)
                case .failed, .waiting: self.fail()
                default: break
                }
            }
        }
        peer.start(queue:.main)
        armTimeout()
    }

    private func armTimeout() {
        timeout?.cancel()
        timeout = Task { [weak self] in
            try? await Task.sleep(nanoseconds:30_000_000_000)
            if !Task.isCancelled { self?.fail() }
        }
    }

    private func receive(_ peer: NWConnection, video: Bool) {
        peer.receive(minimumIncompleteLength:1,maximumLength:256*1024) { [weak self, weak peer] data,_,end,failure in
            Task { @MainActor in
                guard let self,let peer,self.connection === peer else { return }
                do {
                    if let data { try self.append(data,video:video) }
                } catch { self.fail(); return }
                if self.connection == nil { return }
                if end || failure != nil { self.fail(); return }
                self.armTimeout()
                self.receive(peer,video:video)
            }
        }
    }

    private var size = 0
    private func append(_ chunk: Data,video: Bool) throws {
        var data = chunk
        if file == nil {
            header.append(data)
            guard let end = header.firstIndex(of:10) else {
                if header.count > 2048 { fail() }
                return
            }
            guard end <= 2048, let meta = try JSONSerialization.jsonObject(with:header.prefix(upTo:end)) as? Packet,
                  meta.string("type") == "media" else { fail("文件不可用，请在电脑上确认。"); return }
            let ext = meta.string("ext")
            let allowed = video ? ["mp4","m4v","mov","webm","mkv"] : ["jpeg","png","webp","gif","bmp"]
            size = meta.integer("size")
            guard allowed.contains(ext), size > 0, size <= (video ? 1024 : 64)*1024*1024 else { fail(); return }
            remaining = size
            let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension(ext)
            guard FileManager.default.createFile(atPath:url.path,contents:nil) else { fail(); return }
            target = url
            file = try FileHandle(forWritingTo:url)
            data = Data(header.suffix(from:header.index(after:end)))
            header.removeAll()
        }
        guard data.count <= remaining else { fail(); return }
        try file?.write(contentsOf:data)
        remaining -= data.count
        let fraction = 1 - Double(remaining)/Double(size)
        if fraction - progress > 0.01 { progress = fraction }
        if remaining == 0, let url = target {
            try file?.close()
            file = nil
            timeout?.cancel()
            relay?.stop()
            relay = nil
            connection?.cancel()
            connection = nil
            if video {
                let player = AVPlayer(url:url)
                self.player = player
                player.play()
            } else if let result = UIImage(contentsOfFile:url.path) {
                image = result
            } else { fail("无法解码图片") }
        }
    }

    private func fail(_ message: String = "读取失败，点按重试") { stop(); error = message }
    func stop() {
        timeout?.cancel()
        relay?.stop()
        relay = nil
        connection?.cancel()
        connection = nil
        player?.pause()
        player = nil
        image = nil
        try? file?.close()
        file = nil
        if let target { try? FileManager.default.removeItem(at:target) }
        target = nil
    }
}

private struct MediaTile: View {
    let key: String
    let label: String
    @EnvironmentObject private var remote: Remote
    @Environment(\.scenePhase) private var phase
    @StateObject private var thumb = MediaLoad()
    @State private var presented = false
    @State private var visible = false
    private var video: Bool { key.hasPrefix("#video-") }
    private func refresh() {
        if video { return }
        if visible && phase == .active { thumb.start(remote,key:key,preview:true) }
        else { thumb.stop() }
    }
    var body: some View {
        Button { presented = true } label: {
            Group {
                if video { Label(label.isEmpty ? "播放视频" : label, systemImage:"play.circle.fill").padding() }
                else if let photo = thumb.image { Image(uiImage:photo).resizable().scaledToFit() }
                else if !thumb.error.isEmpty { Text(thumb.error) }
                else { ProgressView() }
            }.frame(maxWidth:.infinity).frame(height:video ? 64 : 210)
                .background(Color(.secondarySystemBackground),in:RoundedRectangle(cornerRadius:14))
        }
        .accessibilityLabel((video ? "播放视频：" : "查看图片：")+label)
        .onScrollVisibilityChange(threshold:0.01) { value in visible = value; refresh() }
        .onChange(of:phase) { _,_ in refresh() }
        .onDisappear { thumb.stop() }
        .fullScreenCover(isPresented:$presented) { MediaViewer(key:key) }
    }
}

private struct MediaViewer: View {
    let key: String
    @EnvironmentObject private var remote: Remote
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var phase
    @StateObject private var media = MediaLoad()
    @State private var zoom = 1.0
    var body: some View {
        ZStack(alignment:.topTrailing) {
            Color.black.ignoresSafeArea()
            Group {
                if let player = media.player { VideoPlayer(player:player) }
                else if let photo = media.image {
                    GeometryReader { proxy in
                        ScrollView([.horizontal,.vertical]) {
                            Image(uiImage:photo).resizable().scaledToFit()
                                .frame(width:proxy.size.width*zoom,height:proxy.size.height*zoom)
                                .onTapGesture(count:2) { zoom = zoom > 1 ? 1 : 2.5 }
                        }
                    }
                } else if !media.error.isEmpty {
                    Button(media.error) { media.start(remote,key:key,preview:false) }
                } else { ProgressView(value:media.progress).padding(40) }
            }.frame(maxWidth:.infinity,maxHeight:.infinity)
            Button { dismiss() } label: {
                Image(systemName:"xmark.circle.fill").font(.title).foregroundStyle(.white,.black.opacity(0.6))
            }.padding().accessibilityLabel("关闭预览")
        }
        .onAppear { media.start(remote,key:key,preview:false) }
        .onChange(of:phase) { _,next in if next == .background { media.stop(); dismiss() } }
        .onDisappear { media.stop() }
    }
}
