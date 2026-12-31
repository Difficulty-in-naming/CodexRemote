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
    @State private var atEnd = true
    @State private var scrollID: String?
    @FocusState private var editing: Bool
    @FocusState private var answering: Int?
    @State private var visible = false
    @State private var panel: Panel?
    private enum Panel: Identifiable {
        case model, depth, actions, web(URL), file(String)
        var id: String {
            switch self {
            case .model: return "model"
            case .depth: return "depth"
            case .actions: return "actions"
            case .web(let url): return url.absoluteString
            case .file(let key): return key
            }
        }
    }

    var body: some View {
        GeometryReader { geometry in
            VStack(spacing:0) {
                header
                transcript
                    .overlay(alignment:.bottomTrailing) {
                        if !remote.following {
                            Button(action:jump) {
                                Image(systemName:"arrow.down").font(.system(size:20,weight:.semibold))
                                    .foregroundStyle(Color.ink).frame(width:38,height:38)
                                    .background(Color(rgb:0x292929),in:Circle())
                                    .overlay(Circle().stroke(Color(rgb:0x444444)))
                            }.accessibilityLabel("回到最新消息").padding(.trailing,16).padding(.bottom,4)
                        }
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
        .background(Color.chatBackground.ignoresSafeArea())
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
            }
        }
        .confirmationDialog("消息未发送",isPresented:Binding(get:{ !remote.conflict.isEmpty },set:{ if !$0 { remote.conflict = "" } })) {
            if remote.conflict == "settingsBusy" {
                Button("沿用原设置排队") { remote.submit(inherit:true) }
            } else { Button("重试原聊天") { remote.submit() } }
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
        scrollID = "bottom"
    }

    private func openLink(_ url: URL) -> OpenURLAction.Result {
        let key = url.absoluteString
        if key.range(of:#"^#file-[0-9]{1,18}-[0-9]{1,9}$"#,options:.regularExpression) != nil {
            if remote.connected { panel = .file(key) } else { remote.error = "请先连接电脑" }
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

    private var transcript: some View {
        ScrollView {
            LazyVStack(alignment:.leading,spacing:18) {
                if remote.more {
                    Button("查看更早的消息") {
                        if let first = remote.turns.first { remote.send("more",["before":first.integer("seq")]) }
                    }.font(.callout).frame(maxWidth:.infinity)
                }
                ForEach(visibleTurns,id:\.rowID) { turn in
                    let tail = turn.rowID == remote.turns.last?.rowID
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
                Color.clear.frame(height:2).id("bottom")
            }.scrollTargetLayout().padding()
        }
        .font(.system(size:size))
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
        .environment(\.openURL,OpenURLAction { url in openLink(url) })
    }

    private func approve(_ request: Packet,_ yes: Bool) {
        if let key = request["key"] { remote.send("approve",["key":key,"yes":yes]) }
    }

    @ViewBuilder private var queue: some View {
        let items = remote.queued.dropFirst(remote.outgoing.isEmpty ? 0 : 1)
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
                                        Button("立即发送") { remote.queueAction(item.rowID,now:true) }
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

    private func submit() {
        remote.submit()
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
                    Button("立即发送") {
                        remote.submit("steer", inherit:true)
                        jump()
                    }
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

private struct Bubble: View {
    let text: String
    @Environment(\.chatSize) private var size
    var body: some View {
        Text(verbatim:text).textSelection(.enabled).lineSpacing(size*0.27)
            .padding(.horizontal,14).padding(.vertical,10)
            .background(Color(rgb:0x262626),in:RoundedRectangle(cornerRadius:17))
            .overlay(RoundedRectangle(cornerRadius:17).stroke(Color(rgb:0x373737)))
            .frame(maxWidth:.infinity,alignment:.trailing).padding(.leading,36).padding(.bottom,5)
    }
}

private struct Thinking: View {
    @Environment(\.chatSize) private var size
    var body: some View {
        HStack(spacing:7) {
            BusyRing()
            Text("正在思考").foregroundStyle(Color.muted).font(.system(size:max(12,size-1)))
        }
    }
}

private struct Fold<Content: View>: View {
    let title: String
    var commands = false
    var busy = false
    @ViewBuilder let content: () -> Content
    @State private var expanded = false
    @Environment(\.chatSize) private var size

    var body: some View {
        VStack(alignment:.leading,spacing:6) {
            Button { withAnimation(.easeInOut(duration:0.14)) { expanded.toggle() } } label: {
                HStack(spacing:6) {
                    if busy { BusyRing() }
                    else if commands { Image(systemName:"terminal") }
                    Text(title)
                    Image(systemName:"chevron.right").font(.caption).rotationEffect(.degrees(expanded ? 90 : 0))
                }
                .font(.system(size:max(12,size-1))).foregroundStyle(Color.muted)
                .frame(maxWidth:.infinity,minHeight:34,alignment:.leading).contentShape(Rectangle())
            }.buttonStyle(.plain).accessibilityValue(expanded ? "已展开" : "已收起")
            if expanded {
                VStack(alignment:.leading,spacing:10) { content() }
                    .padding(.leading,commands ? 24 : 0)
                    .overlay(alignment:.leading) {
                        if commands { Color(rgb:0x414141).frame(width:1).padding(.leading,8) }
                    }
            }
        }
    }
}

struct TurnView: View {
    let turn: Packet
    let live: Packet?
    let tail: Bool
    @Environment(\.chatSize) private var size
    private var steps: [Packet] {
        var value = turn.objects("steps")
        if turn.running, let live { value.append(live) }
        return value
    }
    private var duration: String {
        guard turn.integer("ms") > 0 else { return "执行记录" }
        let seconds = max(1,Int((Double(turn.integer("ms"))/1000).rounded()))
        let minutes = seconds >= 60 ? "\(seconds/60) 分钟 " : ""
        return "用时 "+minutes+"\(seconds%60) 秒"
    }

    var body: some View {
        VStack(alignment:.leading,spacing:12) {
            ForEach(Array((turn["user"] as? [String] ?? []).enumerated()),id:\.offset) { index,text in
                if !text.isEmpty { Bubble(text:text) }
                ForEach(turn.objects("inputs").filter { $0.integer("index") == index },id:\.mediaKey) { photo in
                    MediaTile(key:photo.mediaKey,label:"图片附件")
                }
            }
            if turn.running {
                activity(steps,active:tail)
            } else {
                let messages = steps.filter { $0["message"] != nil }
                ForEach(Array(messages.enumerated()),id:\.offset) { _,part in followup(part) }
                if steps.count > messages.count {
                    Fold(title:duration) { activity(steps.filter { $0["message"] == nil },active:false) }
                }
            }
            if !turn.string("answer").isEmpty { MarkdownText(source:turn.string("answer")) }
        }
    }

    @ViewBuilder private func followup(_ item: Packet) -> some View {
        if !item.string("message").isEmpty { Bubble(text:item.string("message")) }
        ForEach(item["images"] as? [String] ?? [],id:\.self) { key in MediaTile(key:key,label:"图片附件") }
    }

    private func groups(_ parts: [Packet]) -> [Range<Int>] {
        var ranges: [Range<Int>] = []
        var i = 0
        while i < parts.count {
            let start = i
            if parts[i]["message"] != nil || parts[i]["text"] != nil { i += 1 }
            else {
                while i < parts.count && parts[i]["message"] == nil && parts[i]["text"] == nil { i += 1 }
            }
            ranges.append(start..<i)
        }
        return ranges
    }

    @ViewBuilder private func activity(_ parts: [Packet],active: Bool) -> some View {
        ForEach(groups(parts),id:\.lowerBound) { range in
            let part = parts[range.lowerBound]
            if let text = part["text"] as? String { MarkdownText(source:text) }
            else if part["message"] != nil { followup(part) }
            else { commandGroup(parts[range],busy:active && range.upperBound == parts.count) }
        }
        if active && (parts.isEmpty || parts.last?["text"] != nil || parts.last?["message"] != nil) { Thinking() }
    }

    private func commandGroup(_ items: ArraySlice<Packet>,busy: Bool) -> some View {
        let count = items.reduce(0) { $0+$1.integer("cmd") }
        let title = count == 0 ? "执行记录" : (busy ? "正在执行 " : "执行了 ")+"\(count) 条命令"
        return Fold(title:title,commands:true,busy:busy) {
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

extension Dictionary where Key == String, Value == Any {
    var mediaKey: String { string("key") }
}

struct MarkdownText: View {
    let source: String
    var links = true
    @Environment(\.chatSize) private var size
    private enum Block {
        case paragraph(String), heading(String), code(String), quote(String), table([[String]]), media(String,String), rule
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
            if !paragraph.isEmpty { parts.append(.paragraph(paragraph.joined(separator:"\n"))); paragraph.removeAll() }
        }
        var i = 0
        while i < lines.count {
            let line = lines[i].trimmingCharacters(in:.newlines)
            let trimmed = line.trimmingCharacters(in:.whitespaces)
            i += 1
            if trimmed.isEmpty { flush(); continue }
            if trimmed.hasPrefix("~~~") || trimmed.hasPrefix("```") {
                flush()
                let marker = String(trimmed.prefix(while:{ $0 == trimmed.first }))
                let start = i
                while i < lines.count && !lines[i].trimmingCharacters(in:.whitespaces).hasPrefix(marker) { i += 1 }
                parts.append(.code(lines[start..<i].joined(separator:"\n")))
                i += 1
            } else if links, let match = Self.media.firstMatch(in:trimmed,range:NSRange(location:0,length:trimmed.utf16.count)) {
                flush()
                let raw = trimmed as NSString
                parts.append(.media(raw.substring(with:match.range(at:2)),raw.substring(with:match.range(at:1))))
            } else if trimmed.contains("|"), i < lines.count,
                      Self.divider.firstMatch(in:lines[i],range:NSRange(location:0,length:lines[i].utf16.count)) != nil {
                flush()
                var rows = [cells(line)]
                i += 1
                while i < lines.count && lines[i].contains("|") {
                    rows.append(cells(lines[i]))
                    i += 1
                }
                parts.append(.table(rows))
            } else if trimmed == "---" || trimmed == "***" {
                flush()
                parts.append(.rule)
            } else if trimmed.hasPrefix("#"), let split = trimmed.firstIndex(of:" "), trimmed[..<split].allSatisfy({ $0 == "#" }) {
                flush()
                parts.append(.heading(String(trimmed[trimmed.index(after:split)...])))
            } else if trimmed.hasPrefix("> ") {
                flush()
                parts.append(.quote(String(trimmed.dropFirst(2))))
            } else if trimmed.hasPrefix("- ") || trimmed.hasPrefix("* ") || trimmed.hasPrefix("+ ") {
                paragraph.append(String(line.prefix(while:{ $0.isWhitespace }))+"•  "+String(trimmed.dropFirst(2)))
            } else { paragraph.append(line) }
        }
        flush()
        return parts
    }

    private func inlineText(_ text: String) -> Text {
        let rendered = try? AttributedString(markdown:text,options:.init(interpretedSyntax:.inlineOnlyPreservingWhitespace))
        return Text(rendered ?? AttributedString(text))
    }

    var body: some View {
        VStack(alignment:.leading,spacing:13) {
            ForEach(Array(blocks.enumerated()),id:\.offset) { _,block in
                switch block {
                case .media(let key,let label): MediaTile(key:key,label:label).id(key)
                case .heading(let text): inlineText(text).font(.system(size:size*1.15,weight:.bold))
                case .paragraph(let text): inlineText(text).lineSpacing(size*0.32)
                case .quote(let text):
                    inlineText(text).foregroundStyle(Color.muted).padding(.leading,12)
                        .overlay(alignment:.leading) { Color.muted.frame(width:2) }
                case .code(let text):
                    ScrollView(.horizontal) {
                        Text(verbatim:text).font(.system(size:max(12,size*0.93),design:.monospaced))
                            .lineSpacing(4).padding(13)
                    }.background(Color(rgb:0x222222),in:RoundedRectangle(cornerRadius:12))
                case .table(let rows): table(rows)
                case .rule: Divider()
                }
            }
        }
        .frame(maxWidth:.infinity,alignment:.leading).textSelection(.enabled)
        .tint(Color(rgb:0x36acff))
    }

    private func table(_ rows: [[String]]) -> some View {
        let columns = max(1,rows.map(\.count).max() ?? 1)
        return ScrollView(.horizontal) {
            Grid(alignment:.leading,horizontalSpacing:0,verticalSpacing:0) {
                ForEach(rows.indices,id:\.self) { row in
                    GridRow {
                        ForEach(rows[row].indices,id:\.self) { col in
                            inlineText(rows[row][col])
                                .font(.system(size:max(12,size*0.93),weight:row == 0 ? .bold : .regular))
                                .padding(.horizontal,11).padding(.vertical,9)
                                .frame(maxWidth:.infinity,alignment:.leading)
                                .containerRelativeFrame(.horizontal) { width,_ in max(100,width/CGFloat(columns)) }
                                .overlay(alignment:.leading) { if col > 0 { Color.rule.frame(width:0.7) } }
                        }
                    }
                    if row+1 < rows.count { Divider().gridCellUnsizedAxes(.horizontal) }
                }
            }
        }.background(Color(rgb:0x242424),in:RoundedRectangle(cornerRadius:14))
            .clipShape(RoundedRectangle(cornerRadius:14))
            .overlay(RoundedRectangle(cornerRadius:14).stroke(Color.rule))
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
