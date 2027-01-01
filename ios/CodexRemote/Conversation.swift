import SwiftUI
import AVKit
import Network
import SafariServices

struct Conversation: View {
    @EnvironmentObject var remote: Remote
    @Environment(\.chatSize) private var size
    @Binding var settings: Bool
    @Binding var terminal: Bool
    @State private var playing = false
    @State private var editingNote: PlayNote?
    @State private var position = ScrollPosition(edge:.bottom)
    @State private var firstSequence: Int?
    @FocusState private var editing: Bool
    @FocusState private var answering: Int?
    @State private var visible = false
    @State private var panel: Panel?
    private enum Panel: Identifiable {
        case model, depth, actions, web(URL), file(String), media(String)
        var id: String {
            switch self {
            case .model: return "model"
            case .depth: return "depth"
            case .actions: return "actions"
            case .web(let url): return url.absoluteString
            case .file(let key): return key
                case .media(let key): return key
            }
        }
    }

    var body: some View {
        GeometryReader { geometry in
            VStack(spacing:0) {
                header
                transcript
                    .overlay {
                        if remote.loading && remote.connected {
                            ProgressView("正在加载聊天…").foregroundStyle(Color.muted)
                        }
                    }
                    .overlay(alignment:.bottom) {
                        if !remote.following {
                            Button(action:jump) {
                                Image(systemName:"arrow.down").font(.system(size:20,weight:.semibold))
                                    .foregroundStyle(Color.ink).frame(width:38,height:38)
                                    .background(Color(rgb:0x292929),in:Circle())
                                    .overlay(Circle().stroke(Color(rgb:0x444444)))
                            }.accessibilityLabel("回到最新消息").padding(.bottom,4)
                        }
                    }
                if let turn = remote.turns.last, turn.running, turn.integer("start") > 0 {
                    TaskProgress(turn:turn)
                }
                if let prompt = remote.prompt, !prompt.objects("questions").isEmpty {
                    QuestionCard(prompt:prompt,focused:$answering,maxHeight:geometry.size.height)
                        .id(prompt.string("key")).padding(.horizontal,15).padding(.top,4)
                }
                if answering == nil {
                    VStack(spacing:8) {
                        queue
                        editor
                        usage
                    }.padding(.horizontal,15).padding(.top,8).padding(.bottom,10)
                }
            }
            .frame(maxWidth:760).frame(maxWidth:.infinity,maxHeight:.infinity)
        }
        .background(Color(rgb:0x16181b).ignoresSafeArea())
        .toolbar(.hidden,for:.navigationBar)
        .simultaneousGesture(DragGesture(minimumDistance:24).onEnded { gesture in
            if gesture.startLocation.x < 22 && gesture.translation.width > 70 &&
                abs(gesture.translation.height) < 50 { remote.open("") }
        })
        .onAppear { visible = true; if remote.current.isEmpty { editing = true } }
        .onDisappear { visible = false }
        .onChange(of:remote.current) { _,_ in panel = nil; answering = nil; editingNote = nil }
        .onChange(of:remote.prompt?.string("key")) { _,_ in answering = nil }
        .fullScreenCover(isPresented:$playing) {
            if let pair = remote.pair {
                GamePlay(pair:pair, thread:remote.current).environmentObject(remote)
            }
        }
        .sheet(item:$remote.document) { doc in
            MobileSheet(title:doc.title,close:"关闭") {
                if doc.content.isEmpty { Text("空文档") }
                else if doc.title.lowercased().hasSuffix(".md") { MarkdownText(source:doc.content,links:false) }
                else { Text(verbatim:doc.content).textSelection(.enabled) }
            }.environment(\.openURL,OpenURLAction { _ in .discarded })
        }
        .sheet(item:$panel) { item in
            switch item {
            case .actions: ChatActions(row:remote.chat)
            case .model: modelPicker
            case .depth: depthPicker
            case .web(let url): Browser(url:url).ignoresSafeArea()
            case .file(let key): FileDownload(key:key)
                case .media(let key): MediaViewer(key:key)
            }
        }
        .confirmationDialog("消息未发送",isPresented:Binding(get:{ !remote.conflict.isEmpty },set:{ if !$0 { remote.conflict = "" } })) {
            if remote.conflict == "settingsBusy" {
                Button("沿用原设置排队") { submit(inherit:true) }
            } else { Button("重试原聊天") { submit() } }
        }
    }

    private var header: some View {
        HStack(spacing:0) {
            Button { remote.open("") } label: {
                ToolIcon(name:"chevron.left",label:"返回")
                    .overlay(alignment:.topTrailing) {
                        if remote.hasOtherUnread { UnreadDot().padding(.top,6).padding(.trailing,4) }
                    }
            }.accessibilityValue(remote.hasOtherUnread ? "其他聊天有未读消息" : "")
            VStack(spacing:3) {
                Text(remote.current.isEmpty ? "新聊天" : remote.chat.string("name"))
                    .font(.system(size:size*1.09,weight:.bold)).accessibilityAddTraits(.isHeader)
                Text(remote.projectName).font(.system(size:max(12,size*0.84))).foregroundStyle(Color.muted)
            }.lineLimit(1).frame(maxWidth:.infinity)
            Button { editing = false; playing = true } label: { ToolIcon(name:"gamecontroller",label:"Unity 试玩") }
                .disabled(!remote.connected || remote.current.isEmpty)
            Button { terminal = true } label: { ToolIcon(name:"terminal",label:"远程终端") }.disabled(!remote.connected)
            Button { settings = true } label: { ToolIcon(name:"gearshape",label:"设置") }
            if !remote.current.isEmpty {
                Button { panel = .actions } label: { ToolIcon(name:"ellipsis",label:"会话操作") }
            }
        }
        .buttonStyle(.plain).padding(.leading,3).padding(.trailing,5).frame(minHeight:65)
    }

    private func jump() {
        remote.follow(true)
        position.scrollTo(edge:.bottom)
    }

    private func openLink(_ url: URL) -> OpenURLAction.Result {
        let key = url.absoluteString
        if key.range(of:#"^#file-[0-9]{1,18}-[0-9]{1,9}$"#,options:.regularExpression) != nil {
            if remote.connected { panel = .file(key) } else { remote.error = "请先连接电脑" }
        } else if key.range(of:#"^#(?:image|video)-[0-9]{1,18}-[0-9]{1,9}$"#,options:.regularExpression) != nil {
            if remote.connected { panel = .media(key) } else { remote.error = "请先连接电脑" }
        } else if ["exe","json"].contains(url.pathExtension.lowercased()),
                  url.scheme?.count == 1 || (url.scheme == nil && url.host == nil && url.path.hasPrefix("/")) {
            remote.error = url.pathExtension.lowercased() == "json" ? "请在电脑端打开此文件" : "请在电脑端打开此程序"
        } else if key.hasPrefix("#doc-") {
            if remote.connected { remote.preview(key) } else { remote.error = "请先连接电脑" }
        } else if let scheme = url.scheme?.lowercased(), ["http","https"].contains(scheme),
                  let host = url.host, !host.isEmpty, url.user == nil, url.password == nil,
                  !key.contains("\\") {
            panel = .web(url)
        } else { return .discarded }
        return .handled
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

    private func timestamp(_ date: Date) -> String {
        let calendar = Calendar.current
        let day = calendar.isDateInToday(date) ? "今天" : calendar.isDateInYesterday(date) ? "昨天" :
            date.formatted(.dateTime.month().day())
        return day + " " + chatTime(date)
    }

    private var transcript: some View {
        ScrollView {
            // Measure the actual turns before anchoring: one turn can span dozens of screens.
            VStack(alignment:.leading,spacing:18) {
                if remote.more {
                    Button("查看更早的消息") {
                        if let first = remote.turns.first { remote.send("more",["before":first.integer("seq")]) }
                    }.font(.callout).frame(maxWidth:.infinity)
                }
                let turns = visibleTurns
                ForEach(Array(turns.enumerated()),id:\.element.rowID) { index,turn in
                    let tail = turn.rowID == remote.turns.last?.rowID
                    let previous = index > 0 ? turns[index-1] : nil
                    let previousTime = previous?["answered"] as? Int ?? previous?.integer("start") ?? 0
                    if turn.integer("start") > 0 && (previous == nil || turn.integer("start") - previousTime >= 3600) {
                        let date = Date(timeIntervalSince1970:TimeInterval(turn.integer("start")))
                        Text(timestamp(date))
                            .font(.footnote).foregroundStyle(Color.muted).frame(maxWidth:.infinity)
                    }
                    if let previous, let from = previous["effort"] as? String, let to = turn["effort"] as? String, from != to {
                        HStack(spacing:12) {
                            Color.rule.frame(height:1)
                            Image(systemName:"brain")
                            Text("推理强度已从 \(depthName(from)) 调整为 \(to == "persistent" ? "Persistent" : depthName(to))")
                                .layoutPriority(1)
                            Color.rule.frame(height:1)
                        }.font(.footnote).foregroundStyle(Color.muted).padding(.vertical,12)
                    }
                    TurnView(turn:turn,live:tail ? remote.live : nil,tail:tail)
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
                if !remote.outgoing.isEmpty {
                    Bubble(text:remote.outgoing)
                    HStack {
                        Thinking()
                        Spacer()
                        if let item = remote.queued.first {
                            Button("撤回") { remote.queueAction(item.rowID,now:false) }
                                .disabled(!remote.queueKey.isEmpty).frame(minHeight:44).tint(Color.muted)
                        }
                    }
                }
                ForEach(remote.deliveries) { item in
                    Bubble(text:item.text).overlay(alignment:.bottomTrailing) {
                        Text(item.confirmed ? "已发送" : "发送中…")
                            .font(.system(size:max(12,size-1))).foregroundStyle(Color.muted)
                            .padding(.trailing,4).padding(.bottom,4)
                    }
                }
            }.frame(maxWidth:.infinity,alignment:.leading).padding(.horizontal,12).padding(.vertical,16)
        }
        .font(.system(size:size))
        .foregroundStyle(Color(rgb:0xdfdfdf))
        .scrollDismissesKeyboard(.interactively)
        .defaultScrollAnchor(.bottom,for:.initialOffset)
        .defaultScrollAnchor(remote.following ? .bottom : nil,for:.sizeChanges)
        .scrollPosition($position)
        .onChange(of:remote.current,initial:true) { _,_ in
            firstSequence = nil
            if remote.following { position.scrollTo(edge:.bottom) }
        }
        .onScrollPhaseChange { old,phase,context in
            guard visible else { return }
            if phase == .interacting { remote.follow(false) }
            if phase == .idle && (old == .interacting || old == .decelerating) {
                let geometry = context.geometry
                remote.follow(geometry.contentSize.height - geometry.visibleRect.maxY < 110)
            }
        }
        .onScrollGeometryChange(for:ScrollGeometry.self) { $0 } action: { old,now in
            guard old.contentSize != now.contentSize || old.containerSize != now.containerSize else { return }
            let first = remote.turns.first?.integer("seq")
            if remote.following {
                position.scrollTo(edge:.bottom)
            } else if let first, let firstSequence, first < firstSequence {
                position.scrollTo(y:old.contentOffset.y + now.contentSize.height - old.contentSize.height)
            }
            firstSequence = first
        }
        .id(remote.current)
        .environment(\.openURL,OpenURLAction { url in openLink(url) })
    }

    private func approve(_ request: Packet,_ yes: Bool) {
        if let key = request["key"] { remote.send("approve",["key":key,"yes":yes]) }
    }

    @ViewBuilder private var queue: some View {
        let items = remote.queued.dropFirst(remote.outgoing.isEmpty ? 0 : 1).filter {
            !remote.sendingQueued || remote.queueKey != $0.rowID
        }
        if !items.isEmpty {
            ScrollView {
                VStack(spacing:0) {
                    ForEach(items,id:\.rowID) { item in
                        if item.rowID != items.first?.rowID { Divider() }
                        VStack(alignment:.leading,spacing:0) {
                            Text(verbatim:item.string("text")).lineLimit(1)
                            HStack {
                                Text("已排队").foregroundStyle(Color.muted)
                                Spacer()
                                if (remote.chat.running || remote.pausedQueue) && remote.queueActions {
                                    if remote.canSteer || remote.pausedQueue {
                                        Button("立即发送") {
                                            remote.queueAction(item.rowID,now:true)
                                            editing = false
                                            jump()
                                        }
                                    } else {
                                        Button("如何立即发送") {
                                            remote.error = "这轮任务没有联动，消息会在本轮结束后发送。下次请从手机发起任务，或在电脑端连接程序中点「联动打开 Codex」再开始任务。"
                                        }
                                    }
                                }
                                Button("撤回") { remote.queueAction(item.rowID,now:false) }.tint(Color.muted)
                            }.font(.system(size:max(12,size-1))).frame(minHeight:44)
                        }.padding(.horizontal,13).padding(.top,11)
                    }
                }
            }
            .frame(height:items.count == 1 ? size+62 : 132)
            .background(Color(rgb:0x222222),in:RoundedRectangle(cornerRadius:16))
            .disabled(!remote.queueKey.isEmpty || !remote.connected)
        }
    }

    private func submit(_ op: String = "send", inherit: Bool = false) {
        guard !remote.waiting else { return }
        remote.submit(op,inherit:inherit)
        guard remote.waiting else { return }
        editing = false
        jump()
    }

    private var editor: some View {
        let typed = !remote.notes.isEmpty || !remote.draft.trimmingCharacters(in:.whitespacesAndNewlines).isEmpty
        let stop = !typed && remote.chat.running && remote.chat["mine"] as? Bool == true
        let queueing = typed && (remote.chat.running || !remote.queued.isEmpty)
        let enabled = remote.connected && !remote.waiting && (typed || stop)
        return VStack(alignment:.leading,spacing:0) {
            if !remote.notes.isEmpty { labels }
            entry
            HStack(spacing:12) {
                pickerButton(modelName,depth:false)
                pickerButton(depthName(remote.effort),depth:true).layoutPriority(1)
                Spacer(minLength:0)
                if queueing && remote.directSteer && remote.canSteer {
                    Button("立即发送") { submit("steer",inherit:true) }
                    .font(.system(size:13,weight:.medium)).frame(minHeight:44).fixedSize()
                    .disabled(!enabled || !remote.queueKey.isEmpty)
                }
                Button {
                    if stop { remote.send("stop",["turn":remote.chat.string("turn")]) }
                    else { submit() }
                } label: {
                    Group {
                        if queueing { Text("排队").font(.system(size:13,weight:.bold)).padding(.horizontal,13) }
                        else if stop { RoundedRectangle(cornerRadius:3).frame(width:13,height:13) }
                        else { Image(systemName:"arrow.up").font(.system(size:21,weight:.bold)) }
                    }
                    .foregroundStyle(Color.chatBackground).frame(minWidth:38,minHeight:38)
                    .background(Color.ink,in:Capsule()).frame(minWidth:44,minHeight:44).contentShape(Rectangle())
                }
                .buttonStyle(.plain).accessibilityLabel(stop ? "停止" : queueing ? "排队发送" : "发送")
                .disabled(!enabled).opacity(enabled ? 1 : 0.42).fixedSize()
            }
        }
        .padding(.leading,16).padding(.trailing,9).padding(.vertical,6)
        .background(Color(rgb:0x222222),in:RoundedRectangle(cornerRadius:23))
        .overlay(RoundedRectangle(cornerRadius:23).stroke(Color(rgb:0x3a3a3a)))
    }

    private var labels: some View {
        ScrollView(.horizontal,showsIndicators:false) {
            HStack(spacing:7) {
                ForEach(remote.notes) { note in
                    Button {
                        editing = false
                        editingNote = note
                    } label: {
                        HStack(spacing:6) {
                            Text(note.title).fixedSize()
                            Text(note.text.isEmpty ? "＋" : note.text).lineLimit(1)
                        }.font(.subheadline).frame(maxWidth:185,minHeight:40)
                            .padding(.horizontal,12).foregroundStyle(Color.action)
                            .background(Color(rgb:0x20374b),in:Capsule())
                    }.buttonStyle(.plain)
                }
            }
        }.sheet(item:$editingNote) { note in
            PlayNoteEditor(title:note.title,initial:note.text) { value in
                guard let i = remote.notes.firstIndex(where:{ $0.id == note.id }) else { return }
                if let value { remote.notes[i].text = value } else { remote.notes.remove(at:i) }
            }
        }
    }

    private var entry: some View {
        let ghost = remote.notes.isEmpty && remote.draft.isEmpty && !remote.suggested.isEmpty
        let hint = ghost ? "" : (remote.chat.running ? "回车排队" : "输入消息")
        return HStack(alignment:.top,spacing:2) {
            ZStack(alignment:.topLeading) {
                TextField(hint,text:$remote.draft,axis:.vertical)
                    .focused($editing).lineLimit(1...6).submitLabel(.send)
                    .accessibilityLabel("输入消息")
                    .onSubmit { if !remote.draft.isEmpty || !remote.notes.isEmpty { submit() } }
                    .onKeyPress(.return,phases:.down) { key in
                        if key.modifiers.contains(.shift) { return .ignored }
                        if !remote.draft.isEmpty || !remote.notes.isEmpty { submit() }
                        return .handled
                    }
                if ghost {
                    Text(remote.suggested).foregroundStyle(Color(rgb:0x939398)).lineLimit(3).allowsHitTesting(false)
                }
            }.padding(.vertical,7).frame(maxWidth:.infinity,minHeight:38,alignment:.leading)
            if ghost {
                Button { remote.acceptSuggestion() } label: {
                    Image(systemName:"arrow.turn.down.left").font(.system(size:13)).frame(width:22,height:22)
                        .overlay(RoundedRectangle(cornerRadius:6).stroke(Color(rgb:0x636367)))
                        .foregroundStyle(Color.muted).frame(width:40,height:38).contentShape(Rectangle())
                }.accessibilityLabel("填入预测，不发送")
            }
        }.font(.system(size:size)).lineSpacing(size*0.25)
    }

    private var modelName: String {
        remote.choices.first { $0.rowID == remote.model }?.string("name") ??
            (remote.model.isEmpty ? "跟随 Codex" : remote.model)
    }

    private func depthName(_ level: String) -> String {
        let labels = ["minimal":"最低","none":"关闭","low":"低","medium":"中","high":"高",
                      "xhigh":"极高","persistent":"持续","auto":"Auto","":"思考深度"]
        return labels[level] ?? level
    }

    private func pickerButton(_ text: String,depth: Bool) -> some View {
        Button {
            guard remote.connected else { remote.error = "请先连接电脑"; return }
            guard !remote.menu.isEmpty else { remote.send("models"); remote.error = "正在读取模型，请稍后重试"; return }
            if depth && levels.isEmpty { remote.error = "当前模型没有可选档位"; return }
            panel = depth ? .depth : .model
        } label: {
            HStack(spacing:4) {
                Text(text).lineLimit(1).foregroundStyle(depth && text == "Auto" ? Color.action : Color(rgb:0xcccccc))
                Image(systemName:"chevron.down").font(.system(size:11)).foregroundStyle(Color.muted)
            }.font(.system(size:max(12,size-1))).frame(minHeight:44).contentShape(Rectangle())
        }.buttonStyle(.plain)
    }

    @ViewBuilder private var pickerHint: some View {
        if remote.chat.running {
            Text("排队消息沿用当前设置。新选择在下一次直接发送时生效。")
                .font(.system(size:13)).foregroundStyle(Color.muted).padding(.vertical,10)
        }
    }

    private var modelPicker: some View {
        MobileSheet(title:"选择模型",close:"取消") {
            pickerHint
            ChoiceRow(label:"跟随 Codex",detail:remote.menu.string("model"),selected:remote.selection.isEmpty) {
                remote.select("","")
                panel = nil
            }
            ForEach(remote.choices,id:\.rowID) { item in
                Divider()
                ChoiceRow(label:item.string("name"),selected:remote.selection["model"] == item.rowID) {
                    remote.select(item.rowID,item.levels.contains(remote.effort) ? remote.effort : item.string("default"))
                    panel = nil
                }
            }
        }
    }

    private var levels: [String] { remote.choices.first { $0.rowID == remote.model }?.levels ?? [] }

    private var depthPicker: some View {
        MobileSheet(title:"思考深度",close:"取消") {
            pickerHint
            ForEach(levels,id:\.self) { level in
                ChoiceRow(label:depthName(level),detail:level == "auto" ? "由 Codex++ 按每条消息选择深度" : "",
                          selected:remote.effort == level) {
                    remote.select(remote.model,level)
                    panel = nil
                }
                Divider()
            }
        }
    }

    private var usage: some View {
        let value = remote.usage
        func metric(_ key: String,_ format: String) -> String {
            guard let number = value[key] as? NSNumber else { return "—" }
            return String(format:format,locale:Locale(identifier:"en_US_POSIX"),number.doubleValue)
        }
        let usd = (value["usd"] as? NSNumber)?.doubleValue
        let cost = usd.map { amount in
            let prefix = value["partial"] as? Bool == true ? "部分约 " : "会话约 "
            if amount > 0 && amount < 0.0001 { return prefix+"<$0.0001" }
            return prefix+metric("usd",amount > 0 && amount < 0.01 ? "$%.4f" : "$%.2f")
        } ?? "会话 —"
        let speed = Text(metric("tps","%.0f")+" tok/s").foregroundStyle(Color(rgb:0xeab16c))
        let hit = Text("缓存命中 "+metric("hit","%.2f%%"))
        let price = Text(cost)
        let quota = Text("剩余 "+metric("remaining","%.0f%%")).foregroundStyle(Color(rgb:0xa1d2f7))
        return ViewThatFits(in:.horizontal) {
            HStack(spacing:0) {
                Spacer(minLength:5); speed; Spacer(minLength:5); hit; Spacer(minLength:5)
                price; Spacer(minLength:5); quota; Spacer(minLength:5)
            }
            Grid(horizontalSpacing:18,verticalSpacing:3) {
                GridRow { speed; hit }
                GridRow { price; quota }
            }
        }
        .frame(maxWidth:510).lineLimit(1).font(.system(size:max(12,size*0.82))).foregroundStyle(Color(rgb:0xb8b8bb))
    }
}

private struct QuestionCard: View {
    @EnvironmentObject private var remote: Remote
    @Environment(\.chatSize) private var size
    let prompt: Packet
    let focused: FocusState<Int?>.Binding
    let maxHeight: CGFloat
    @State private var expanded: Bool
    @State private var selected = [Int:Int]()
    @State private var text = [Int:String]()

    init(prompt: Packet, focused: FocusState<Int?>.Binding, maxHeight: CGFloat) {
        self.prompt = prompt
        self.focused = focused
        self.maxHeight = maxHeight
        _expanded = State(initialValue:prompt["blocking"] as? Bool ?? true)
    }

    private var questions: [Packet] { prompt.objects("questions") }
    private var values: [String] {
        questions.enumerated().map { i,question in
            let choices = question.objects("options")
            if let option = selected[i], choices.indices.contains(option) { return choices[option].string("label") }
            return (text[i] ?? "").trimmingCharacters(in:.whitespacesAndNewlines)
        }
    }

    private func reply(skip: Bool) {
        let answers: [Any] = values.map { value -> Any in
            if skip || value.isEmpty { return NSNull() }
            return value
        }
        focused.wrappedValue = nil
        remote.answer(prompt.string("key"),values:answers)
    }

    var body: some View {
        VStack(spacing:0) {
            Button {
                focused.wrappedValue = nil
                expanded.toggle()
            } label: {
                HStack {
                    Image(systemName:"questionmark.circle")
                    Text(expanded ? (questions.count > 1 ? "问题  ·  \(questions.count) 题" : "问题") : "有问题待回答")
                    Spacer()
                    Image(systemName:expanded ? "xmark" : "chevron.up")
                }
                .foregroundStyle(Color.muted).font(.system(size:13,weight:.semibold))
                .frame(minHeight:44).contentShape(Rectangle())
            }.buttonStyle(.plain).accessibilityHint(expanded ? "收起问题" : "展开问题")
            if expanded {
                ScrollView {
                    VStack(alignment:.leading,spacing:9) {
                        ForEach(questions.indices,id:\.self) { index in
                            if index > 0 { Divider() }
                            field(questions[index],index:index)
                        }
                    }.frame(maxWidth:.infinity,alignment:.leading).disabled(remote.answering)
                }
                .scrollDismissesKeyboard(.interactively)
                .frame(maxHeight:max(70,maxHeight*(focused.wrappedValue != nil ? 0.80 : 0.56)-100))
                HStack {
                    Spacer()
                    Button(questions.count > 1 ? "全部跳过" : "跳过") { reply(skip:true) }
                        .padding(.horizontal,17).frame(minHeight:40)
                        .background(Color(rgb:0x333436),in:Capsule())
                    let allow = values.contains { !$0.isEmpty } && values.allSatisfy { $0.unicodeScalars.count <= 4000 }
                    Button(remote.answering ? "发送中…" : "发送") { reply(skip:false) }
                        .foregroundStyle(Color.chatBackground).padding(.horizontal,17).frame(minHeight:40)
                        .background(allow && remote.connected ? Color.ink : Color.muted,in:Capsule()).disabled(!allow)
                }
                .buttonStyle(.plain).disabled(remote.answering || !remote.connected).padding(.top,5).padding(.bottom,11)
            }
        }
        .padding(.horizontal,12).background(Color(rgb:0x2b2c2e),in:RoundedRectangle(cornerRadius:20))
        .overlay(RoundedRectangle(cornerRadius:20).stroke(Color(rgb:0x414244)))
    }

    @ViewBuilder private func field(_ question: Packet,index: Int) -> some View {
        let header = question.string("header")
        let options = question.objects("options")
        if !header.isEmpty && header != "问题" { Text(header).font(.caption).foregroundStyle(Color.muted) }
        Text(question.string("question")).bold()
        ForEach(options.indices,id:\.self) { i in
            option(options[i],index:index,position:i)
        }
        if options.isEmpty || question["isOther"] as? Bool == true {
            let value = Binding<String>(get:{ text[index] ?? "" },set:{ text[index] = $0; selected[index] = nil })
            let hint = options.isEmpty ? "输入回答" : "或自行撰写回复"
            HStack {
                Image(systemName:"square.and.pencil").foregroundStyle(Color.muted)
                Group {
                    if question["isSecret"] as? Bool == true {
                        SecureField(hint,text:value).privacySensitive().textInputAutocapitalization(.never)
                    } else { TextField(hint,text:value,axis:.vertical).lineLimit(1...4) }
                }.focused(focused,equals:index).accessibilityLabel("回答问题 \(index+1)")
            }.frame(minHeight:44)
            if value.wrappedValue.unicodeScalars.count > 4000 {
                Text("回答不能超过 4000 个字符").font(.caption).foregroundStyle(.red)
            }
        }
    }

    private func option(_ item: Packet,index: Int,position: Int) -> some View {
        let picked = selected[index] == position
        return Button {
            focused.wrappedValue = nil
            selected[index] = picked ? nil : position
            text[index] = nil
        } label: {
            HStack(spacing:9) {
                Text("\(position+1)").font(.system(size:13)).foregroundStyle(Color.muted)
                    .frame(width:23,height:23).background(Color(rgb:0x353638),in:RoundedRectangle(cornerRadius:5))
                VStack(alignment:.leading,spacing:3) {
                    Text(item.string("label"))
                    if !item.string("description").isEmpty {
                        Text(item.string("description")).font(.system(size:max(12,size-2))).foregroundStyle(Color.muted)
                    }
                }
                Spacer(minLength:0)
            }
            .padding(6).frame(minHeight:44).contentShape(Rectangle())
            .background(picked ? Color(rgb:0x233c51) : Color.clear,in:RoundedRectangle(cornerRadius:12))
            .overlay(RoundedRectangle(cornerRadius:12).stroke(picked ? Color(rgb:0x4c87b0) : Color.clear))
        }.buttonStyle(.plain).accessibilityAddTraits(picked ? .isSelected : [])
    }
}

private func chatTime(_ date: Date, weekday: Bool = false) -> String {
    let calendar = Calendar.current
    let prefix = weekday && !calendar.isDateInToday(date) ?
        "星期" + String(Array("日一二三四五六")[calendar.component(.weekday,from:date)-1]) : ""
    return prefix + String(format:"%d:%02d",calendar.component(.hour,from:date),calendar.component(.minute,from:date))
}

private struct Bubble: View {
    let text: String
    var collapsible = false
    var segments: [Packet] = []
    @State private var expanded = false
    @State private var truncated = false
    @Environment(\.chatSize) private var size
    private var message: Text {
        if segments.isEmpty { return Text(verbatim:text) }
        var result = Text("")
        for part in segments {
            if let code = part["code"] as? String {
                var value = AttributedString(code)
                value.font = Font.system(size:max(12,size*0.93),design:.monospaced)
                value.backgroundColor = Color(rgb:0x363739)
                result = result + Text(value)
            } else if let mention = part["mention"] as? String {
                let label = Text(Image(systemName:"shippingbox")) + Text(verbatim:" "+mention)
                result = result + label.foregroundColor(Color(rgb:0x36acff))
            } else {
                result = result + Text(verbatim:part.string("text"))
            }
        }
        return result
    }

    var body: some View {
        VStack(alignment:.leading,spacing:10) {
            let content = message.lineSpacing(size*0.32)
            if collapsible {
                content.lineLimit(expanded ? nil : 2)
                    .background {
                        GeometryReader { shown in
                            content.fixedSize(horizontal:false,vertical:true).hidden()
                                .onGeometryChange(for:CGFloat.self) { $0.size.height } action: { height in
                                    if !expanded { truncated = height > shown.size.height }
                                }
                        }
                    }
                if expanded || truncated {
                    Button { expanded.toggle() } label: {
                        HStack(spacing:4) {
                            Text(expanded ? "收起" : "显示更多")
                            Image(systemName:expanded ? "chevron.up" : "chevron.down").font(.caption)
                        }
                    }.buttonStyle(.plain)
                }
            } else { content }
        }.textSelection(.enabled)
            .padding(.horizontal,16).padding(.vertical,13)
            .background(Color(rgb:0x202225),in:RoundedRectangle(cornerRadius:20))
            .frame(maxWidth:515,alignment:.trailing)
            .frame(maxWidth:.infinity,alignment:.trailing).padding(.leading,36).padding(.bottom,26)
            .overlay(alignment:.bottomTrailing) {
                if expanded {
                    Button { UIPasteboard.general.string = text } label: {
                        Image(systemName:"doc.on.doc").frame(width:32,height:26)
                    }.accessibilityLabel("复制消息").tint(Color.muted)
                }
            }
    }
}

private struct TaskProgress: View {
    let turn: Packet
    @Environment(\.chatSize) private var size

    private func label(_ now: Date) -> Text {
        let seconds = max(0,Int(now.timeIntervalSince1970)-turn.integer("start"))
        let hours = seconds >= 3600 ? "\(seconds/3600)小时 " : ""
        let minutes = seconds/60%60 > 0 ? "\(seconds/60%60)分钟 " : ""
        let mode = turn.string("effort") == "persistent" ? "∞  " : ""
        var result = Text(mode).foregroundColor(Color(rgb:0xb38cd7))
        result = result + Text("处理中").foregroundColor(Color(rgb:0xdfdfdf))
        result = result + Text("  \(hours)\(minutes)\(seconds%60)秒")
        return result
    }

    var body: some View {
        TimelineView(.periodic(from:.now,by:1)) { tick in
            let elapsed = label(tick.date)
            if let net = turn["net"] as? Packet {
                let files = Text("此智能体修改了 \(turn.objects("files").count) 个文件")
                    + Text(" +\(net.integer("added"))").foregroundColor(Color(rgb:0x8ed6a5))
                    + Text(" -\(net.integer("removed"))").foregroundColor(Color(rgb:0xff9999))
                ViewThatFits(in:.horizontal) {
                    HStack(spacing:10) {
                        elapsed
                        files
                    }.fixedSize()
                    VStack(spacing:2) {
                        elapsed
                        files
                    }
                }
            } else { elapsed }
        }
        .font(.system(size:max(12,size-2))).foregroundStyle(Color.muted)
        .monospacedDigit().multilineTextAlignment(.center)
        .padding(.horizontal,12).padding(.vertical,7)
        .background(Color(rgb:0x282a2d),in:RoundedRectangle(cornerRadius:18))
        .overlay(RoundedRectangle(cornerRadius:18).stroke(Color.rule))
        .padding(.horizontal,12).padding(.top,3)
    }
}

private struct Thinking: View {
    var label = "正在思考"
    @Environment(\.chatSize) private var size
    var body: some View {
        HStack(spacing:7) {
            BusyRing()
            Text(verbatim:label).foregroundStyle(Color.muted).font(.system(size:size))
        }
    }
}

private struct Fold<Content: View>: View {
    let title: String
    var symbol = ""
    @ViewBuilder let content: (Bool) -> Content
    @State private var toggled = false
    @Environment(\.chatSize) private var size

    var body: some View {
        let gallery = symbol == "photo.stack"
        let expanded = gallery != toggled
        VStack(alignment:.leading,spacing:6) {
            Button { toggled.toggle() } label: {
                HStack(spacing:8) {
                    if !symbol.isEmpty { Image(systemName:symbol) }
                    Text(verbatim:title).multilineTextAlignment(.leading)
                    if symbol.isEmpty || expanded || gallery {
                        Image(systemName:"chevron.right").font(.caption).rotationEffect(.degrees(expanded ? 90 : 0))
                    }
                }
                .font(.system(size:size)).foregroundStyle(Color(rgb:0x97999c))
                .frame(maxWidth:.infinity,minHeight:28,alignment:.leading).contentShape(Rectangle())
            }.buttonStyle(.plain).accessibilityValue(expanded ? "已展开" : "已收起")
            if expanded || symbol.isEmpty {
                VStack(alignment:.leading,spacing:10) { content(expanded) }
                    .padding(.leading,symbol.isEmpty ? 0 : 24)
                    .overlay(alignment:.leading) {
                        if !symbol.isEmpty { Color.rule.frame(width:1).padding(.leading,8) }
                    }
            }
        }
    }
}

struct TurnView: View {
    let turn: Packet
    let live: Packet?
    let tail: Bool
    @EnvironmentObject private var remote: Remote
    @Environment(\.chatSize) private var size
    private var steps: [Packet] {
        var value = turn.objects("steps")
        if turn.running, let live { value.append(live) }
        return value
    }
    private var duration: String {
        guard turn.integer("ms") > 0 else { return "执行记录" }
        let seconds = max(1,turn.integer("ms")/1000)
        if seconds >= 3600 { return "用时 \(seconds/3600)小时 \(seconds/60%60)分钟" }
        let minutes = seconds >= 60 ? "\(seconds/60)分钟 " : ""
        return "用时 "+minutes+"\(seconds%60)秒"
    }

    @State private var showActions = false

    private var collapsed: [Packet] {
        var result: [Packet] = []
        var intro: Packet?
        for part in steps {
            if intro == nil && part["text"] != nil { intro = part }
            if part["message"] != nil {
                if let intro { result.append(intro) }
                result.append(part)
                intro = nil
            }
        }
        return result
    }

    @ViewBuilder private var related: some View {
        let items = turn.objects("threads").filter { thread in remote.rows.contains { $0.rowID == thread.rowID } }
        if !items.isEmpty {
            VStack(alignment:.leading,spacing:0) {
                let height = max(58,size*2.7+20)
                ScrollView {
                    VStack(spacing:0) {
                        ForEach(items,id:\.rowID) { item in
                            Button { remote.open(item.rowID) } label: {
                                HStack(spacing:20) {
                                    Image(systemName:"bubble.left").font(.system(size:18)).foregroundStyle(Color.muted)
                                    VStack(alignment:.leading,spacing:4) {
                                        Text(verbatim:remote.rows.first { $0.rowID == item.rowID }?.string("name") ?? "")
                                            .font(.system(size:max(12,size-1),weight:.bold))
                                        if !item.string("preview").isEmpty {
                                            Text(verbatim:item.string("preview"))
                                                .font(.system(size:max(12,size-1))).foregroundStyle(Color.muted)
                                        }
                                    }.lineLimit(1)
                                }
                                .padding(.leading,26).padding(.trailing,18)
                                .frame(maxWidth:.infinity,minHeight:height,alignment:.leading).contentShape(Rectangle())
                            }.buttonStyle(.plain)
                            .overlay(alignment:.bottom) { Divider().padding(.horizontal,12) }
                        }
                    }
                }
                .frame(height:min(CGFloat(items.count)*height,256))
                .scrollBounceBehavior(.basedOnSize)
                Text("\(items.count) 个聊天").font(.footnote).foregroundStyle(Color.muted)
                    .padding(.horizontal,16).padding(.vertical,14)
            }
            .background(Color(rgb:0x202326),in:RoundedRectangle(cornerRadius:15))
            .clipShape(RoundedRectangle(cornerRadius:15))
            .overlay(RoundedRectangle(cornerRadius:15).stroke(Color.rule))
        }
    }

    private func footer(_ stamp: Int) -> some View {
        HStack(spacing:0) {
            Button { UIPasteboard.general.string = turn.string("answer") } label: {
                Image(systemName:"doc.on.doc").frame(width:36,height:36)
            }.accessibilityLabel("复制")
            Button { showActions = true } label: {
                Image(systemName:"ellipsis").frame(width:36,height:36)
            }.accessibilityLabel("更多操作")
            Text(chatTime(Date(timeIntervalSince1970:TimeInterval(stamp)),weekday:true)).font(.caption)
        }
        .foregroundStyle(Color.muted).buttonStyle(.plain)
        .sheet(isPresented:$showActions) { ChatActions(row:remote.chat) }
    }

    var body: some View {
        VStack(alignment:.leading,spacing:10) {
            ForEach(Array((turn["user"] as? [String] ?? []).enumerated()),id:\.offset) { index,text in
                if !text.isEmpty { Bubble(text:text) }
                ForEach(turn.objects("inputs").filter { $0.integer("index") == index },id:\.mediaKey) { photo in
                    MediaTile(key:photo.mediaKey,label:"图片附件")
                }
            }
            if turn.running {
                activity(steps,active:tail)
            } else {
                let visible = collapsed
                if visible.count < steps.count {
                    Fold(title:duration) { expanded in
                        activity(expanded ? steps : visible,active:false)
                    }
                } else {
                    activity(visible,active:false)
                }
            }
            if !turn.string("answer").isEmpty { MarkdownText(source:turn.string("answer")) }
            related
            if !turn.running && turn.integer("answered") > 0 {
                footer(turn.integer("answered"))
            }
            let files = turn.objects("files")
            if !files.isEmpty { FileChanges(files:files) }
        }
    }

    @ViewBuilder private func followup(_ item: Packet) -> some View {
        if let source = item["source"] as? String {
            HStack(spacing:4) {
                if let row = remote.rows.first(where:{ $0.rowID == source }) {
                    Image(systemName:"bubble.left")
                    Text("由 ChatGPT 从")
                    Button(row.string("name")) { remote.open(source) }.tint(Color(rgb:0x5cb6ff))
                    Text("发来")
                } else { Text("由其他聊天发来") }
            }.font(.system(size:max(12,size-2))).foregroundStyle(Color.muted).frame(maxWidth:.infinity,alignment:.trailing)
        }
        if !item.string("message").isEmpty {
            Bubble(text:item.string("message"),collapsible:item["source"] != nil,
                   segments:item.objects("segments"))
        }
        ForEach(item["images"] as? [String] ?? [],id:\.self) { key in MediaTile(key:key,label:"图片附件") }
    }

    private func groups(_ parts: [Packet]) -> [Range<Int>] {
        var ranges: [Range<Int>] = []
        var i = 0
        while i < parts.count {
            let start = i
            i += 1
            if parts[start].isAction {
                while i < parts.count && parts[i-1]["summary"] == nil && parts[i].isAction {
                    i += 1
                }
            }
            ranges.append(start..<i)
        }
        return ranges
    }

    @ViewBuilder private func activity(_ parts: [Packet],active: Bool) -> some View {
        ForEach(groups(parts),id:\.lowerBound) { range in
            let part = parts[range.lowerBound]
            if let text = part["text"] as? String {
                MarkdownText(source:text,stamp:part.integer("at"))
            } else if part["message"] != nil {
                followup(part)
            } else if let keys = part["gallery"] as? [String] {
                Fold(title:"已查看 \(keys.count) 张图像",symbol:"photo.stack") { _ in
                    ScrollView(.horizontal,showsIndicators:false) {
                        HStack(spacing:4) {
                            ForEach(keys,id:\.self) { key in
                                MediaTile(key:key,label:"已检查的图像",compact:true)
                            }
                        }
                    }
                }
            } else if !part.isAction {
                Label(part.string("label"),systemImage:"arrow.down.left.and.arrow.up.right")
                    .foregroundStyle(Color.muted).frame(minHeight:28)
            } else {
                commandGroup(parts[range],busy:active && range.upperBound == parts.count)
            }
        }
        if active && parts.last?.isAction != true {
            Thinking(label:headline ?? "正在思考")
        }
    }

    private var headline: String? {
        live == nil ? turn["headline"] as? String : nil
    }

    private func commandGroup(_ items: ArraySlice<Packet>,busy: Bool) -> some View {
        let count = items.reduce(0) { $0+$1.integer("cmd") }
        let summary = items.last?["summary"] as? String ?? (count == 0 ? "执行记录" : (busy ? "正在执行 " : "执行了 ")+"\(count) 条命令")
        let title = busy ? headline ?? summary : summary
        let action = busy ? items.last?.string("label") ?? title : title
        let symbol: String
        if action.hasPrefix("已编辑") || action.hasPrefix("编辑了") { symbol = "pencil" }
        else if action.hasPrefix("已创建") { symbol = "square.and.pencil" }
        else if action.contains("聊天") && !action.hasPrefix("已运行") { symbol = "bubble.left" }
        else { symbol = "terminal" }
        return Fold(title:title,symbol:symbol) { _ in
            ForEach(items.indices,id:\.self) { i in
                VStack(alignment:.leading,spacing:3) {
                    Text(items[i].string("label")).font(.system(size:max(12,size-1)))
                    if !items[i].string("info").isEmpty {
                        Text(verbatim:items[i].string("info")).textSelection(.enabled)
                            .font(.system(size:max(12,size-2))).foregroundStyle(Color.muted)
                    }
                }
            }
        }
    }
}

private struct FileChanges: View {
    let files: [Packet]
    @EnvironmentObject private var remote: Remote
    @State private var open = false
    @State private var desktop = false

    private func color(_ file: Packet) -> Color {
        switch file.string("kind") {
        case "add": return Color(rgb:0x61d995)
        case "delete": return Color(rgb:0xff9999)
        default: return Color(rgb:0x82bcff)
        }
    }

    var body: some View {
        VStack(alignment:.leading,spacing:0) {
            HStack {
                Button { open.toggle() } label: {
                    HStack {
                        Image(systemName:open ? "chevron.down" : "chevron.right")
                        Text("本轮改动 · \(files.count) 个文件").bold()
                    }.frame(maxWidth:.infinity,minHeight:40,alignment:.leading).contentShape(Rectangle())
                }
                Button { desktop = true } label: {
                    Label("差异编辑",systemImage:"rectangle.split.2x1")
                        .font(.caption).foregroundStyle(Color.muted).frame(minHeight:40)
                }
            }.buttonStyle(.plain).padding(.horizontal,12)
            if open {
                Divider()
                ScrollView {
                    LazyVStack(spacing:0) {
                        ForEach(files.indices,id:\.self) { i in
                            let file = files[i]
                            HStack {
                                let name = file.string("name")
                                Text(name.hasSuffix(".cs") ? "C#" : name.hasSuffix(".json") ? "{}" : "≡")
                                    .foregroundStyle(Color(rgb:0xb9a4ff)).frame(width:18)
                                Text(verbatim:name).lineLimit(1)
                                    .truncationMode(.middle).foregroundStyle(color(file))
                                Text(verbatim:file.string("folder")).lineLimit(1)
                                    .foregroundStyle(Color.muted).frame(maxWidth:.infinity,alignment:.leading)
                                    .layoutPriority(-1)
                                Text("+\(file.integer("added"))").foregroundStyle(Color(rgb:0x8ed6a5))
                                Text("−\(file.integer("removed"))").foregroundStyle(Color(rgb:0xff9999))
                            }
                            .font(.system(size:12,design:.monospaced))
                            .padding(.horizontal,12).frame(height:29)
                        }
                    }
                }
                .frame(height:CGFloat(min(files.count,8))*29)
                .background(Color(rgb:0x2b2d30))
            }
        }
        .font(.footnote).background(Color(rgb:0x242629))
        .clipShape(RoundedRectangle(cornerRadius:11))
        .overlay(RoundedRectangle(cornerRadius:11).stroke(Color.rule))
        .confirmationDialog("在电脑端打开这条聊天，查看或编辑差异。",isPresented:$desktop,titleVisibility:.visible) {
            Button("复制深度链接") { UIPasteboard.general.string = "codex://threads/"+remote.current }
        }
    }
}

extension Dictionary where Key == String, Value == Any {
    var mediaKey: String { string("key") }
    fileprivate var isAction: Bool {
        self["label"] != nil && self["gallery"] == nil && string("label") != "上下文已自动压缩"
    }
}

struct MarkdownText: View {
    let source: String
    var links = true
    var stamp = 0
    @Environment(\.chatSize) private var size
    @State private var fullTable: Int?
    private enum Block {
        case paragraph(String), heading(Int,String), bullets([String]), code(String,String), quote(String)
        case table([[String]],[Alignment]), media(String,String), rule
    }

    private static let media = try! NSRegularExpression(pattern:#"^!\[([^\]\n]*)\]\((#(?:image|video)-\d{1,18}-(?:\d{1,9}|g|u\d{1,5}))\)$"#)
    private static let divider = try! NSRegularExpression(pattern:#"^\s*\|?\s*:?-+:?\s*(?:\|\s*:?-+:?\s*)+\|?\s*$"#)
    private func cells(_ line: String) -> [String] {
        var row = line.trimmingCharacters(in:.whitespaces)
        if row.first == "|" { row.removeFirst() }
        if row.last == "|" && !row.hasSuffix("\\|") { row.removeLast() }
        var result = [""]
        for ch in row {
            if ch == "|" && result[result.count-1].last != "\\" { result.append("") }
            else { result[result.count-1].append(ch) }
        }
        return result.map { $0.trimmingCharacters(in:.whitespaces) }
    }

    private var blocks: [Block] {
        let lines = source.components(separatedBy:"\n")
        var parts: [Block] = []
        var paragraph: [String] = []
        func flush() {
            if !paragraph.isEmpty {
                parts.append(.paragraph(paragraph.joined(separator:"\n")))
                paragraph.removeAll()
            }
        }
        var i = 0
        while i < lines.count {
            let line = lines[i].trimmingCharacters(in:.newlines)
            let trimmed = line.trimmingCharacters(in:.whitespaces)
            i += 1
            if trimmed.isEmpty {
                flush()
                continue
            }
            if trimmed.hasPrefix("~~~") || trimmed.hasPrefix("```") {
                flush()
                let marker = String(trimmed.prefix(while:{ $0 == trimmed.first }))
                let start = i
                while i < lines.count && !lines[i].trimmingCharacters(in:.whitespaces).hasPrefix(marker) { i += 1 }
                let info = trimmed.dropFirst(marker.count).trimmingCharacters(in:.whitespaces)
                parts.append(.code(info.isEmpty || info == "text" ? "纯文本" : info,lines[start..<i].joined(separator:"\n")))
                i += 1
            } else if links, let match = Self.media.firstMatch(in:trimmed,range:NSRange(location:0,length:trimmed.utf16.count)) {
                flush()
                let raw = trimmed as NSString
                parts.append(.media(raw.substring(with:match.range(at:2)),raw.substring(with:match.range(at:1))))
            } else if trimmed.contains("|"), i < lines.count,
                      Self.divider.firstMatch(in:lines[i],range:NSRange(location:0,length:lines[i].utf16.count)) != nil {
                flush()
                var rows = [cells(line)]
                let alignments = cells(lines[i]).map { cell -> Alignment in
                    if !cell.hasSuffix(":") { return .leading }
                    return cell.hasPrefix(":") ? .center : .trailing
                }
                i += 1
                while i < lines.count && lines[i].contains("|") {
                    rows.append(cells(lines[i]))
                    i += 1
                }
                parts.append(.table(rows,alignments))
            } else if trimmed == "---" || trimmed == "***" {
                flush()
                parts.append(.rule)
            } else if trimmed.hasPrefix("#"), let split = trimmed.firstIndex(of:" "), trimmed[..<split].allSatisfy({ $0 == "#" }) {
                flush()
                parts.append(.heading(trimmed[..<split].count,String(trimmed[trimmed.index(after:split)...])))
            } else if trimmed.hasPrefix("> ") {
                flush()
                parts.append(.quote(String(trimmed.dropFirst(2))))
            } else if trimmed.hasPrefix("- ") || trimmed.hasPrefix("* ") || trimmed.hasPrefix("+ ") {
                flush()
                var items = [String(trimmed.dropFirst(2))]
                while i < lines.count {
                    let next = lines[i].trimmingCharacters(in:.whitespaces)
                    guard next.hasPrefix("- ") || next.hasPrefix("* ") || next.hasPrefix("+ ") else { break }
                    items.append(String(next.dropFirst(2)))
                    i += 1
                }
                parts.append(.bullets(items))
            } else { paragraph.append(line) }
        }
        flush()
        return parts
    }

    private func inlineText(_ text: String) -> Text {
        guard var rendered = try? AttributedString(markdown:text,options:.init(interpretedSyntax:.inlineOnlyPreservingWhitespace))
        else { return Text(verbatim:text) }
        for run in rendered.runs where run.inlinePresentationIntent?.contains(.code) == true {
            rendered[run.range].font = Font.system(size:max(12,size*0.86),design:.monospaced)
            rendered[run.range].backgroundColor = Color(rgb:0x313336)
        }
        guard links, rendered.runs.contains(where:{ $0.link != nil }) else { return Text(rendered) }
        var result = Text("")
        var prior: URL?
        for run in rendered.runs {
            if let url = run.link, url != prior {
                let image = url.absoluteString.hasPrefix("#image-")
                let file = url.pathExtension.lowercased() == "json" ? "curlybraces" : "doc"
                let symbol = image ? "photo" : url.host == nil ? file : "link"
                result = result + Text(Image(systemName:symbol)).foregroundColor(Color(rgb:0x36acff)) + Text(" ")
            }
            result = result + Text(AttributedString(rendered[run.range]))
            prior = run.link
        }
        return result
    }

    var body: some View {
        let content = blocks
        return VStack(alignment:.leading,spacing:15) {
            ForEach(Array(content.enumerated()),id:\.offset) { index,block in
                switch block {
                case .media(let key,let label): MediaTile(key:key,label:label).id(key)
                case .heading(let level,let text):
                    inlineText(text)
                        .font(.system(size:size*(level == 1 ? 1.43 : level == 2 ? 1.25 : 1.1),weight:.bold))
                        .padding(.bottom,-7).accessibilityAddTraits(.isHeader)
                case .paragraph(let text):
                    let time = stamp > 0 && index == content.count-1 ?
                        "   " + chatTime(Date(timeIntervalSince1970:TimeInterval(stamp)),weekday:true) : ""
                    (inlineText(text) + Text(verbatim:time).font(.caption).foregroundColor(.muted))
                        .lineSpacing(size*0.32)
                case .bullets(let items):
                    VStack(alignment:.leading,spacing:4) {
                        ForEach(items.indices,id:\.self) { i in
                            HStack(alignment:.firstTextBaseline,spacing:8) {
                                Text("•").frame(width:14)
                                inlineText(items[i]).lineSpacing(size*0.32)
                            }
                        }
                    }
                case .quote(let text):
                    inlineText(text).foregroundStyle(Color.muted).padding(.leading,12)
                        .overlay(alignment:.leading) { Color.muted.frame(width:2) }
                case .code(let label,let text):
                    CodeBlock(label:label,text:text)
                case .table(let rows,let alignments):
                    table(rows,alignments:alignments)
                        .contextMenu {
                            Button("复制表格",systemImage:"doc.on.doc") {
                                UIPasteboard.general.string = rows.map { $0.joined(separator:"\t") }.joined(separator:"\n")
                            }
                            Button("展开表格",systemImage:"arrow.up.left.and.arrow.down.right") { fullTable = index }
                        }
                case .rule: Divider().padding(.vertical,10)
                }
            }
        }
        .frame(maxWidth:.infinity,alignment:.leading).textSelection(.enabled)
        .tint(Color(rgb:0x36acff))
        .fullScreenCover(isPresented:Binding(get:{ fullTable != nil },set:{ if !$0 { fullTable = nil } })) {
            if let fullTable, content.indices.contains(fullTable), case .table(let rows,let alignments) = content[fullTable] {
                MobileSheet(title:"表格",close:"关闭") {
                    table(rows,alignments:alignments,expanded:true)
                }.background(Color.panel.ignoresSafeArea())
            }
        }
    }

    private func table(_ rows: [[String]],alignments: [Alignment],expanded: Bool = false) -> some View {
        let columns = max(1,rows.map(\.count).max() ?? 1)
        let font = max(12,size*0.86)
        let measure = UIFont.systemFont(ofSize:font)
        var widths = Array(repeating:CGFloat(expanded ? 160 : 130),count:columns)
        for row in rows {
            for (col,value) in row.enumerated() {
                let title = (try? AttributedString(markdown:value)).map { String($0.characters) } ?? value
                let ideal = (title as NSString).size(withAttributes:[.font:measure]).width + (col+1 == columns ? 12 : 24)
                widths[col] = max(widths[col],min(expanded ? 420 : 260,ideal))
            }
        }
        let total = widths.reduce(0,+)
        let minimum = expanded ? total : CGFloat(columns)*110
        let fractions = widths.map { $0/total }
        return ScrollView(.horizontal) {
            Grid(alignment:.leading,horizontalSpacing:0,verticalSpacing:0) {
                ForEach(rows.indices,id:\.self) { row in
                    GridRow {
                        ForEach(rows[row].indices,id:\.self) { col in
                            inlineText(rows[row][col])
                                .font(.system(size:font,weight:row == 0 ? .bold : .regular))
                                .lineSpacing(font*0.45)
                                .padding(.trailing,col+1 == columns ? 0 : 16)
                                .padding(.vertical,row == 0 ? 7 : 10)
                                .frame(maxWidth:.infinity,minHeight:row == 0 ? 30 : 41,
                                       alignment:alignments.indices.contains(col) ? alignments[col] : .leading)
                                .containerRelativeFrame(.horizontal) { width,_ in max(minimum,width)*fractions[col] }
                        }
                    }
                    if row+1 < rows.count {
                        Color(rgb:row == 0 ? 0x3d3f42 : 0x25272a).frame(height:1).gridCellUnsizedAxes(.horizontal)
                    }
                }
            }
        }
    }
}

private struct CodeBlock: View {
    let label: String
    let text: String
    @State private var wrapped = false
    @Environment(\.chatSize) private var size

    var body: some View {
        VStack(alignment:.leading,spacing:4) {
            HStack(spacing:0) {
                Label(label,systemImage:"chevron.left.forwardslash.chevron.right").font(.footnote)
                Spacer()
                Button { wrapped.toggle() } label: {
                    Image(systemName:"return").frame(width:36,height:36)
                }.accessibilityLabel(wrapped ? "停用自动换行" : "启用自动换行")
                Button { UIPasteboard.general.string = text } label: {
                    Image(systemName:"doc.on.doc").frame(width:36,height:36)
                }.accessibilityLabel("复制代码")
            }.buttonStyle(.plain).padding(.top,6).padding(.leading,20).padding(.trailing,7)
            let code = Text(verbatim:text).font(.system(size:max(12,size*0.86),design:.monospaced))
                .lineSpacing(5).padding(.horizontal,20).padding(.bottom,16).textSelection(.enabled)
            if wrapped { code }
            else {
                ScrollView(.horizontal) { code }
            }
        }
        .background(Color(rgb:0x282a2d),in:RoundedRectangle(cornerRadius:18))
        .overlay(RoundedRectangle(cornerRadius:18).stroke(Color(rgb:0x303235)))
    }
}

private struct Browser: UIViewControllerRepresentable {
    let url: URL
    func makeUIViewController(context: Context) -> SFSafariViewController { SFSafariViewController(url:url) }
    func updateUIViewController(_ controller: SFSafariViewController,context: Context) {}
}

private struct FileDownload: View {
    let key: String
    @EnvironmentObject private var remote: Remote
    @Environment(\.dismiss) private var dismiss
    @StateObject private var media = MediaLoad()
    @State private var exporting = false

    var body: some View {
        MobileSheet(title:"保存文件",close:"关闭") {
            if let url = media.download {
                Text(verbatim:url.lastPathComponent).padding(.vertical,12)
                Button("选择保存位置") { exporting = true }.buttonStyle(PrimaryAction())
                    .sheet(isPresented:$exporting,onDismiss:{ media.stop(); dismiss() }) { FilePicker(url:url) }
            } else if !media.error.isEmpty {
                Text(media.error).padding(.vertical,12)
                Button("重试") { media.start(remote,key:key,preview:false) }.buttonStyle(PrimaryAction())
            } else {
                ProgressView("正在下载…",value:media.progress).padding(.top,12)
            }
        }
        .onAppear { media.start(remote,key:key,preview:false) }
        .onDisappear { if !exporting { media.stop() } }
    }
}

private struct FilePicker: UIViewControllerRepresentable {
    let url: URL
    func makeUIViewController(context: Context) -> UIDocumentPickerViewController {
        UIDocumentPickerViewController(forExporting:[url],asCopy:true)
    }
    func updateUIViewController(_ controller: UIDocumentPickerViewController,context: Context) {}
}

// Use a separate pinned connection so a video never blocks chat commands.
@MainActor private final class MediaLoad: ObservableObject {
    @Published var image: UIImage?
    @Published var download: URL?
    private var exportDirectory: URL?
    private var savingFile = false
    @Published var player: AVPlayer?
    @Published var error = ""
    @Published var progress = 0.0
    private var connection: NWConnection?
    private var relay: RelayPipe?
    private var punch: Punch?
    private var target: URL?
    private var file: FileHandle?
    private var remaining = 0
    private var header = Data()
    private var timeout: Task<Void, Never>?

    func start(_ remote: Remote, key: String, preview: Bool) {
        guard let pair = remote.pair, !remote.current.isEmpty, connection == nil, player == nil, image == nil else { return }
        guard relay == nil, punch == nil, download == nil else { return }
        savingFile = key.hasPrefix("#file-")
        error = ""
        let payload: Packet = ["token":pair.token, "op":"media","key":key,"preview":preview,"id":remote.current]
        if remote.wire.p2p {
            let attempt = Punch()
            punch = attempt
            attempt.start(pair, via: remote.wire) { [weak self] peer in
                self?.punch = nil
                if let peer { self?.load(peer, payload: payload, key: key, ready: true) }
                else { self?.loadRelay(pair, payload: payload, key: key) }
            }
        } else if remote.wire.relayed {
            loadRelay(pair, payload: payload, key: key)
        } else {
            load(pair.connection(remote.wire.direct ?? pair.host), payload: payload, key: key)
        }
    }

    private func loadRelay(_ pair: Pairing, payload: Packet, key: String) {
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
    }

    private func load(_ peer: NWConnection, payload: Packet, key: String, ready: Bool = false) {
        connection = peer
        let video = key.hasPrefix("#video-")
        error = ""
        progress = 0
        header.removeAll()
        remaining = 0
        armTimeout()
        if ready {
            request(peer, payload, video)
            return
        }
        peer.stateUpdateHandler = { [weak self, weak peer] state in
            Task { @MainActor in
                guard let self, let peer, self.connection === peer else { return }
                switch state {
                case .ready: self.request(peer, payload, video)
                case .failed, .waiting: self.fail()
                default: break
                }
            }
        }
        peer.start(queue:.main)
    }

    private func request(_ peer: NWConnection, _ payload: Packet, _ video: Bool) {
        guard var data = try? JSONSerialization.data(withJSONObject:payload) else {
            fail()
            return
        }
        data.append(10)
        peer.send(content:data,completion:.contentProcessed { _ in })
        receive(peer,video:video)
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
            let url: URL
            size = meta.integer("size")
            guard size > 0 else { fail(); return }
            if savingFile {
                let name = meta.string("name")
                guard ["apk","pdf","zip","docx","xlsx","pptx","csv"].contains(ext),
                      size <= 128*1024*1024, name.lowercased().hasSuffix("."+ext), !name.hasPrefix("."),
                      !name.contains("/"), !name.contains("\\"), !name.contains(":"),
                      name.rangeOfCharacter(from:.controlCharacters) == nil else { fail("文件名、类型或大小不支持。"); return }
                let folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString,isDirectory:true)
                try FileManager.default.createDirectory(at:folder,withIntermediateDirectories:false)
                exportDirectory = folder
                url = folder.appendingPathComponent(name)
            } else {
                let allowed = video ? ["mp4","m4v","mov","webm","mkv"] : ["jpeg","png","webp","gif","bmp"]
                guard allowed.contains(ext), size <= (video ? 1024 : 64)*1024*1024 else { fail(); return }
                url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension(ext)
            }
            remaining = size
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
            if savingFile {
                download = url
            } else if video {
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
        punch?.cancel()
        punch = nil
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
        download = nil
        if let exportDirectory { try? FileManager.default.removeItem(at:exportDirectory) }
        exportDirectory = nil
    }
}

private struct MediaTile: View {
    let key: String
    let label: String
    var compact = false
    @EnvironmentObject private var remote: Remote
    @Environment(\.scenePhase) private var phase
    @StateObject private var thumb = MediaLoad()
    @State private var presented = false
    @State private var visible = false
    private var video: Bool { key.hasPrefix("#video-") }
    private var compactWidth: CGFloat {
        guard let image = thumb.image else { return 108 }
        return max(40,82*image.size.width/image.size.height)
    }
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
                else if !thumb.error.isEmpty { Text(compact ? "重试" : thumb.error) }
                else { ProgressView() }
            }
            .frame(width:compact ? compactWidth : nil,height:compact ? 82 : video ? 64 : 210)
            .frame(maxWidth:compact ? nil : .infinity)
            .background(Color(.secondarySystemBackground),in:RoundedRectangle(cornerRadius:10))
            .clipShape(RoundedRectangle(cornerRadius:10))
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
