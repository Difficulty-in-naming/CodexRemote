import Foundation
import Combine
import UserNotifications

extension Dictionary where Key == String, Value == Any {
    func string(_ key: String) -> String { self[key] as? String ?? "" }
    func objects(_ key: String) -> [Packet] { self[key] as? [Packet] ?? [] }
    func integer(_ key: String) -> Int { self[key] as? Int ?? 0 }
    var rowID: String { string("id") }
    var levels: [String] {
        var values = self["levels"] as? [String] ?? []
        if self["auto"] as? Bool == true && !values.contains("auto") { values.insert("auto",at:0) }
        return values
    }
    var running: Bool { string("status") == "inProgress" }
}

struct PlayNote: Codable, Equatable, Identifiable {
    let path: String
    let info: String
    let number: Int
    var text: String
    var id: String { "\(path)#\(number)" }
    var title: String { number == 0 ? "试玩截图" : "标签 \(number)" }
}

@MainActor final class Remote: ObservableObject {
    @Published private(set) var pair = Pairing.saved()?.first
    @Published private(set) var computerName = ""
    @Published private(set) var status = "正在连接电脑…"
    @Published private(set) var rows: [Packet] = []
    @Published private(set) var turns: [Packet] = []
    @Published private(set) var loading = false
    private var recent: [(id:String, latest:Packet)] = []
    private var showingPreview = false
    @Published private(set) var current = ""
    @Published private(set) var project = ""
    @Published private(set) var queued: [Packet] = []
    @Published private(set) var prompt: Packet?
    @Published private(set) var pendingQuestions = Set<String>()
    @Published private(set) var answering = false
    @Published private(set) var queueActions = false
    @Published private(set) var directSteer = false
    @Published private(set) var approval: Packet?
    @Published private(set) var live: Packet?
    @Published private(set) var more = false
    @Published private(set) var menu: Packet = [:]
    @Published private(set) var usage: Packet = [:]
    @Published private(set) var unread = Set<String>()
    @Published private(set) var selection: [String: String] = [:]
    @Published private(set) var suggested = ""
    @Published private(set) var waiting = false
    @Published private(set) var queueKey = ""
    struct Delivery: Identifiable {
        let id = UUID()
        let key: String
        let text: String
        let turn: String
        let previous: Int
        var confirmed = false
    }
    @Published private(set) var deliveries: [Delivery] = []
    @Published private(set) var sendingQueued = false
    @Published var following = true
    @Published var error = ""
    @Published var conflict = ""
    @Published var document: Document?
    @Published var notes: [PlayNote] = [] {
        didSet {
            if !draftID.isEmpty && !restoring {
                defaults.set(notes.isEmpty ? nil : try? JSONEncoder().encode(notes),forKey:key("notes",draftID))
            }
            predict()
        }
    }
    @Published var draft = "" {
        didSet {
            if !draftID.isEmpty && !restoring { defaults.set(draft, forKey: key("draft",draftID)) }
            predict()
        }
    }
    @Published var predictor = "gpt-6.3-astra" {
        didSet {
            if pair != nil { defaults.set(predictor, forKey: key("predictor")) }
            predict()
        }
    }
    @Published var automaticPredictions = true {
        didSet {
            if pair != nil { defaults.set(automaticPredictions, forKey: key("automaticPredictions")) }
            predict()
        }
    }

    struct Document: Identifiable {
        let id: String
        let title: String
        let content: String
    }

    let wire = Connection()
    @Published private(set) var route = ""
    private let defaults = UserDefaults.standard
    private var active = false
    private var compact = false
    private var restoring = false
    private var pending = ""
    private var ticket = ""
    private var prediction = ""
    // A desktop-owned chat can acknowledge a send before its next turn appears in history.
    private struct Start {
        let previous: String
        let text: String
        let at = Date().timeIntervalSince1970
        var queuedID = ""
    }
    @Published private var starts: [String:Start] = [:]
    private var sentKey = ""
    private var sentText = ""
    private var sentMessage = ""
    private var sentNotes: [PlayNote] = []
    private var sentModel: [String: String] = [:]
    private var revision = -1
    private var retry: Task<Void, Never>?
    private var delay: UInt64 = 1
    private var requestedDocument = ""
    var connected: Bool { status.isEmpty }
    var inChat: Bool { !current.isEmpty || !project.isEmpty }
    var chat: Packet { rows.first { $0.rowID == current } ?? [:] }
    var canSteer: Bool { chat.running && (chat["mine"] as? Bool == true || chat["canSteer"] as? Bool == true) }
    var pausedQueue: Bool { directSteer && ["interrupted","failed"].contains(chat.string("status")) }
    var choices: [Packet] { menu.objects("choices") }
    var predictionMode: String { connected ? menu.string("predictionMode") : "" }
    private func setting(_ field: String) -> String {
        if let value = selection[field], !value.isEmpty { return value }
        let value = chat.string(field)
        return value.isEmpty ? menu.string(field) : value
    }
    var model: String { setting("model") }
    var effort: String { setting("effort") }
    var projectName: String {
        if !current.isEmpty { return chat.string("group") }
        return rows.first { $0.string("project") == project }?.string("group") ?? "未归入项目"
    }
    func thinking(_ row: Packet) -> Bool { row.running || starts[row.rowID] != nil }
    func activityTime(_ row: Packet) -> Double {
        max(Double(row.integer("at")),starts[row.rowID]?.at ?? 0)
    }
    var recentRows: [Packet] {
        starts.isEmpty ? rows : rows.sorted { activityTime($0) > activityTime($1) }
    }
    var outgoing: String {
        guard connected, !chat.running, turns.last?.running != true, !pausedQueue || queued.isEmpty else { return "" }
        return queued.first?.string("text") ?? starts[draftID]?.text ?? ""
    }
    var hasOtherUnread: Bool {
        rows.contains { $0.rowID != current && unread.contains($0.rowID) && !thinking($0) }
    }
    var expandedProjects: Set<String>? {
        get { defaults.stringArray(forKey:key("expanded")).map { Set($0) } }
        set { defaults.set(newValue.map { Array($0) },forKey:key("expanded")) }
    }

    var draftID: String { current.isEmpty && !project.isEmpty ? "new:"+project : current }

    init() {
        computerName = pair?.label ?? ""
        wire.onPacket = { [weak self] packet in self?.receive(packet) }
        wire.onDisconnect = { [weak self] message in self?.disconnected(message) }
        predictor = defaults.string(forKey: key("predictor")) ?? "gpt-6.3-astra"
        automaticPredictions = defaults.object(forKey:key("automaticPredictions")) as? Bool ?? (predictor != "off")
    }
    private func key(_ group: String, _ id: String = "") -> String {
        "\(pair?.scope ?? ""):\(group):\(id)"
    }

    func pairWith(_ text: String) {
        let code = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let value = Pairing(code) else { error = "不是有效的 Codex 远程配对码"; return }
        selectComputer(value)
    }

    func selectComputer(_ value: Pairing) {
        guard value.select() else { error = "无法将配对凭据存入钥匙串"; return }
        switchTo(value)
    }

    func forget() {
        guard pair?.forget() == true else { error = "无法移除配对凭据"; return }
        switchTo(Pairing.saved()?.first)
    }

    private func switchTo(_ next: Pairing?) {
        retry?.cancel()
        wire.stop()
        active = false
        delay = 1
        route = ""
        status = "正在连接电脑…"
        starts.removeAll()
        recent.removeAll()
        pendingQuestions.removeAll()
        if waiting || sendingQueued { error = "请回到原电脑核对发送记录后再重试" }
        pair = next
        computerName = next?.label ?? ""
        rows = []
        unread = []
        pending = ""
        waiting = false
        reset("", "")
        UNUserNotificationCenter.current().removeAllDeliveredNotifications()
        guard next != nil else { return }
        predictor = defaults.string(forKey: key("predictor")) ?? "gpt-6.3-astra"
        automaticPredictions = defaults.object(forKey:key("automaticPredictions")) as? Bool ?? (predictor != "off")
        resume()
    }

    func resume() {
        if active && wire.connected { return }
        active = true
        retry?.cancel()
        guard let pair else { return }
        if wire.connected && connected {
            wire.probeDirect(pair)
            wire.expectResponse(in: 15)
            sync()
        } else {
            status = "正在连接电脑…"
            wire.start(pair)
        }
    }

    func suspend() {
        active = false
        retry?.cancel()
        wire.pauseProbes()
        if connected { send("open", ["id":"","suspend":true]) }
    }

    private func disconnected(_ message: String) {
        status = message
        starts.removeAll()
        answering = false
        conflict = ""
        menu = [:]
        queueKey = ""
        if waiting || sendingQueued { error = "连接中断，请核对记录后再发送" }
        deliveries.removeAll()
        sendingQueued = false
        waiting = false
        ticket = ""
        suggested = ""
        guard active, pair != nil else { return }
        let seconds = delay
        delay = min(24, delay * 2)
        retry?.cancel()
        retry = Task { [weak self] in
            try? await Task.sleep(nanoseconds: seconds * 1_000_000_000)
            if !Task.isCancelled { self?.resume() }
        }
    }

    func send(_ op: String, _ fields: Packet = [:]) {
        var packet = fields
        packet["op"] = op
        if packet["id"] == nil { packet["id"] = current }
        wire.send(packet)
    }

    private func sync() {
        send("open",["sync":true, "follow":following])
    }

    func go(_ id: String) {
        if rows.contains(where: { $0.rowID == id }) { open(id) } else { pending = id }
    }

    private func reset(_ id: String, _ project: String) {
        current = id
        self.project = project
        turns = recent.filter { $0.id == id }.map(\.latest)
        showingPreview = !turns.isEmpty
        loading = !id.isEmpty && !showingPreview
        deliveries.removeAll()
        sendingQueued = false
        queued = []
        menu = [:]
        usage = [:]
        approval = nil
        prompt = nil
        answering = false
        conflict = ""
        live = nil
        revision = -1
        queueKey = ""
        requestedDocument = ""
        document = nil
        more = false
        following = true
        ticket = ""
        prediction = ""
        selection = defaults.dictionary(forKey: key("pick",draftID)) as? [String:String] ?? [:]
        restoring = true
        notes = savedNotes(draftID)
        draft = defaults.string(forKey: key("draft",draftID)) ?? ""
        restoring = false
    }

    func open(_ id: String, project: String = "") {
        pending = ""
        if !id.isEmpty && current == id { return }
        if !current.isEmpty, !chat.isEmpty, let latest = turns.last {
            recent.removeAll { $0.id == current }
            recent.insert((current,latest),at:0)
            if recent.count > 6 { recent.removeLast() }
        }
        reset(id,project)
        unread.remove(id)
        defaults.removeObject(forKey: key("dot",id))
        UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: [id])
        if connected && active {
            send("open",["recent":!id.isEmpty])
            if inChat { send("models") }
        }
    }

    func follow(_ near: Bool) {
        guard following != near else { return }
        following = near
        if compact && connected && active && !current.isEmpty { send("follow",["enabled":near]) }
    }

    func select(_ item: String, _ level: String) {
        selection = item.isEmpty ? [:] : ["model":item]
        if !item.isEmpty && !level.isEmpty { selection["effort"] = level }
        defaults.set(selection,forKey:key("pick",draftID))
    }

    private func savedNotes(_ id: String) -> [PlayNote] {
        guard let data = defaults.data(forKey:key("notes",id)) else { return [] }
        return (try? JSONDecoder().decode([PlayNote].self,from:data)) ?? []
    }

    private var composed: String {
        var result = draft
        var previous = ""
        for note in notes {
            if note.path != previous {
                result += "\n\(note.info)\n![试玩截图](\(note.path))"
                previous = note.path
            }
            if note.number > 0 {
                result += "\n\(note.title)：" + (note.text.isEmpty ? "见图中标记" : note.text)
            } else if !note.text.isEmpty { result += "\n" + note.text }
        }
        return result.trimmingCharacters(in:.whitespacesAndNewlines)
    }

    func submit(_ op: String = "send", inherit: Bool = false) {
        let value = composed
        guard connected, !waiting, !value.isEmpty, inChat else { return }
        guard value.unicodeScalars.count <= 16000 else { error = "请输入 1 至 16000 个字符。"; return }
        if !chat.running && queued.isEmpty && op == "send" {
            starts[draftID] = Start(previous:chat.string("turn"),text:value)
        }
        follow(true)
        waiting = true
        sentKey = draftID
        sentText = draft
        sentNotes = notes
        sentMessage = value
        sentModel = inherit || chat.running || !queued.isEmpty ? [:] : selection
        var packet: Packet = ["text":value, "project":project.isEmpty ? "-" : project]
        if op == "steer" {
            packet["turn"] = chat.string("turn")
            immediate("",value)
        }
        if !sentModel.isEmpty { packet["selection"] = sentModel }
        send(op,packet)
    }

    func queueAction(_ id: String, now: Bool) {
        guard connected, queueKey.isEmpty, let item = queued.first(where:{ $0.rowID == id }) else { return }
        queueKey = id
        sendingQueued = now
        if now {
            follow(true)
            immediate(id,item.string("text"))
        }
        let action = pausedQueue ? "startQueued" : "sendNow"
        send(now ? action : "withdraw",["key":id, "turn":chat.string("turn")])
    }

    private func occurrences(_ text: String) -> Int {
        guard let turn = turns.last else { return 0 }
        let messages = turn["user"] as? [String] ?? []
        return messages.filter { $0 == text }.count + turn.objects("steps").filter {
            $0["source"] == nil && $0.string("message") == text
        }.count
    }

    private func immediate(_ key: String, _ message: String) {
        let text = message.trimmingCharacters(in:.whitespacesAndNewlines)
        let previous = occurrences(text) + deliveries.filter { $0.text == text }.count
        deliveries.append(Delivery(key:key,text:text,turn:chat.string("turn"),previous:previous))
    }

    private func delivered(_ key: String, success: Bool) {
        guard let i = deliveries.firstIndex(where:{ !$0.confirmed && $0.key == key }) else { return }
        if success { deliveries[i].confirmed = true }
        else { deliveries.remove(at:i) }
    }

    private func reconcile() {
        guard !deliveries.isEmpty, let turn = turns.last else { return }
        let advanced = turn.rowID == chat.string("turn") && !(turn["user"] as? [String] ?? []).isEmpty
        deliveries = deliveries.filter {
            $0.turn == turn.rowID ? occurrences($0.text) <= $0.previous : !advanced
        }
    }

    func answer(_ key: String, values: [Any]) {
        guard connected, !answering, let prompt, prompt.string("key") == key,
              values.count == prompt.objects("questions").count else { return }
        answering = true
        send("answer",["key":key,"turn":prompt.string("turn"),"answers":values])
    }

    func preview(_ key: String) {
        guard connected, key.range(of: #"^#doc-\d{1,18}-\d{1,9}$"#,options:.regularExpression) != nil else { return }
        requestedDocument = key
        send("document",["key":key])
    }

    func acceptSuggestion() {
        guard draft.isEmpty && notes.isEmpty && !suggested.isEmpty else { return }
        prediction = ""
        draft = suggested
    }

    private func predict() {
        let mode = predictionMode
        let manual = mode == "model"
        let enabled = manual ? predictor != "off" && choices.contains {
            $0.rowID == predictor && $0.levels.contains("low")
        } : (mode == "desktop" || mode == "gateway") && automaticPredictions
        guard active, connected, draft.isEmpty, notes.isEmpty, !waiting, starts[current] == nil, queued.isEmpty,
              enabled, let turn = turns.last, turn.rowID == chat.string("turn"),
              turn.string("status") == "completed", chat.string("status") == "completed",
              !turn.string("answer").isEmpty else { suggested = ""; return }
        let id = "\(current):\(turn.rowID):\(mode):\(manual ? predictor : "")"
        if ticket != id {
            ticket = id
            prediction = ""
            var request: Packet = ["mode":mode, "turn":turn.rowID]
            if manual { request["model"] = predictor }
            send("predict",request)
        }
        suggested = prediction
    }

    private func notify(_ row: Packet, _ suffix: String, soundOnly: Bool = false) {
        guard defaults.object(forKey:"notify") as? Bool != false else { return }
        let notice = UNMutableNotificationContent()
        notice.title = row.string("group") + " · " + suffix
        notice.body = row.string("name")
        notice.userInfo = ["thread":row.rowID, "soundOnly":soundOnly]
        if defaults.object(forKey:"sound") as? Bool != false { notice.sound = .default }
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier:row.rowID,content:notice,trigger:nil))
    }

    private func track(_ row: Packet, event: Bool = false) {
        let id = row.rowID, turn = row.string("turn")
        let before = defaults.string(forKey:key("last",id))
        let state = turn + ":" + (event ? "completed" : row.string("status"))
        let dot = key("dot",id)
        let open = active && id == current
        let read = row["desktopRead"] as? Bool == true || open
        if read && defaults.string(forKey:dot) == turn { defaults.removeObject(forKey:dot) }
        if before != state {
            defaults.set(state,forKey:key("last",id))
            let done = !turn.isEmpty && (event || (before != nil && row.string("status") == "completed"))
            if !read && (done || (before == nil && row["unread"] as? Bool == true)) {
                defaults.set(turn,forKey:dot)
            }
            if done, row["mobileStarted"] as? Bool == true, !open || defaults.object(forKey:"sound") as? Bool != false {
                notify(row,"已完成",soundOnly:open)
            }
        }
        if !turn.isEmpty && defaults.string(forKey:dot) == turn { unread.insert(id) }
        else { unread.remove(id) }
    }

    private func catalog(_ msg: Packet) {
        let initial = msg.string("type") == "list"
        if initial {
            status = ""
            delay = 1
            compact = msg["compact"] as? Bool == true
            queueActions = msg["queueActions"] as? Bool == true
            directSteer = msg["directSteer"] as? Bool == true
        }
        var byID: [String:Packet] = Dictionary(uniqueKeysWithValues:(initial ? [] : rows).map { ($0.rowID,$0) })
        for id in msg["removed"] as? [String] ?? [] {
            recent.removeAll { $0.id == id }
            byID[id] = nil
            starts[id] = nil
            unread.remove(id)
        }
        for row in msg.objects("rows") {
            track(row)
            if let start = starts[row.rowID] {
                let accepted = row.running || row.string("turn") != start.previous
                if accepted { starts[row.rowID] = nil }
            }
            byID[row.rowID] = row
        }
        rows = byID.values.sorted {
            $0.integer("at") == $1.integer("at") ? $0.rowID < $1.rowID : $0.integer("at") > $1.integer("at")
        }
        if byID[pending] != nil { open(pending); return }
        if !current.isEmpty && byID[current] == nil && !waiting { open(""); error = "聊天已归档或不可用"; return }
        if initial && inChat {
            if !compact { send("open") }
            send("models")
        }
    }

    private func updateQueue(_ items: [Packet]) {
        queued = items
        if !items.isEmpty {
            ticket = ""
            prediction = ""
        }
        guard !chat.running else { return }
        if let item = items.first, !pausedQueue {
            if starts[current]?.queuedID == item.rowID { return }
            starts[current] = Start(previous:chat.string("turn"),text:item.string("text"),queuedID:item.rowID)
        } else if let start = starts[current], !start.queuedID.isEmpty {
            starts[current] = nil
        }
    }

    private func page(_ msg: Packet, older: Bool) {
        let incoming = msg.objects("turns")
        if !older {
            loading = false
            if showingPreview {
                turns = []
                showingPreview = false
            }
            revision = msg.integer("revision")
            live = msg["live"] as? Packet
            updateQueue(msg.objects("queue"))
            approval = msg["approval"] as? Packet
            if incoming.count >= 12 && (incoming.first?.integer("seq") ?? 0) > (turns.last?.integer("seq") ?? 0) { turns = [] }
        }
        if older || turns.isEmpty || (incoming.first?.integer("seq") ?? 0) <= (turns.first?.integer("seq") ?? 0) {
            more = msg["more"] as? Bool == true
        }
        var byID = Dictionary(uniqueKeysWithValues: turns.map { ($0.rowID,$0) })
        for t in incoming { byID[t.rowID] = t }
        turns = byID.values.sorted { $0.integer("seq") < $1.integer("seq") }
        if !older { reconcile() }
    }

    private func apply(_ m: Packet) {
        guard revision >= 0 else { return }
        guard var t = turns.last, t.rowID == m.string("turn"), revision == m.integer("base") else {
            revision = -1
            send("open",["follow":following])
            return
        }
        if let fields = m["fields"] as? Packet { t.merge(fields) { _, new in new } }
        if let offset = m["stepsFrom"] as? Int {
            guard (0...t.objects("steps").count).contains(offset) else {
                revision = -1
                send("open",["follow":following])
                return
            }
            t["steps"] = Array(t.objects("steps").prefix(offset)) + m.objects("steps")
        }
        if let text = m["answerAppend"] as? String { t["answer"] = t.string("answer")+text }
        if m["approval"] != nil { approval = m["approval"] as? Packet }
        if m["queue"] != nil { updateQueue(m.objects("queue")) }
        if m["live"] != nil { live = m["live"] as? Packet }
        if let text = m["liveAppend"] as? String, var part = live {
            part["text"] = part.string("text")+text
            live = part
        }
        turns[turns.count-1] = t
        reconcile()
        revision += 1
    }

    private func receive(_ m: Packet) {
        let type = m.string("type"), id = m.rowID
        switch type {
        case "denied":
            wire.stop()
            status = "配对码已失效，请重新配对"
            return
        case "routes":
            if let pair {
                if !pair.remember(m) { error = "无法把备用连接存入钥匙串" }
                computerName = pair.label
                if active { wire.probeDirect(pair,immediate:m["relayFirst"] as? Bool == true) }
            }
            return
        case "ready":
            route = wire.p2p ? "P2P 直连" : wire.relayed ? "云中继" : "直连"
            if active, let pair { wire.probeDirect(pair) }
            compact = true
            if active { sync() }
            return
        case "ping": return
        case "list","rows": catalog(m)
        case "completed": track(m,event:true)
        case "approval": notify(m,"等待授权")
        case "questionNotice": notify(m,"有问题待回答")
        case "questions":
            pendingQuestions = Set((m["pending"] as? [String:String] ?? [:]).keys)
            if current == id {
                let next = m["prompt"] as? Packet
                if prompt?.string("key") != next?.string("key") { answering = false }
                prompt = next
            }
        case "models" where current == id:
            ticket = ""
            prediction = ""
            menu = m
            if let model = selection["model"] {
                let item = choices.first { $0.rowID == model }
                let levels = item?.levels ?? []
                if item == nil || (!levels.isEmpty && !levels.contains(selection["effort"] ?? "")) {
                    select("","")
                    error = "之前选择的模型或思考深度已不可用，已改为跟随 Codex。"
                }
            }
        case "usage" where current == id: usage = m
        case "page","older":
            if current == id { page(m,older:type == "older") }
        case "delta" where current == id: apply(m)
        case "document" where current == id && requestedDocument == m.string("key"):
            if let reason = m["error"] as? String { error = reason }
            else { document = Document(id:requestedDocument,title:m.string("name"),content:m.string("text")) }
        case "prediction" where current == id:
            if ticket == "\(id):\(m.string("turn")):\(m.string("mode")):\(m.string("model"))" {
                prediction = m.string("text")
                if let reason = m["error"] as? String { error = reason }
            }
        case "sent":
            guard waiting else { return }
            if sentKey == draftID { delivered("",success:true) }
            waiting = false
            if sentKey == draftID && sentText == draft { draft = "" }
            if defaults.string(forKey:key("draft",sentKey)) == sentText { defaults.removeObject(forKey:key("draft",sentKey)) }
            if !sentNotes.isEmpty && savedNotes(sentKey) == sentNotes {
                defaults.removeObject(forKey:key("notes",sentKey))
                if sentKey == draftID { notes = [] }
            }
            let text = sentMessage
            if id != m.string("origin") {
                if m.string("origin").isEmpty {
                    starts[sentKey] = nil
                    defaults.removeObject(forKey:key("pick",sentKey))
                }
                starts[id] = Start(previous:"",text:text)
                defaults.set(sentModel,forKey:key("pick",id))
                if sentKey == draftID { go(id) }
            }
            if let key = m["queuedId"] as? String {
                starts[id]?.queuedID = key
                if current == id && !queued.contains(where:{ $0.rowID == key }) {
                    queued.append(["id":key,"text":text])
                }
            }
        case "withdrawn","steered":
            if let start = starts[id], !start.queuedID.isEmpty && start.queuedID == m.string("key") { starts[id] = nil }
            guard current == id else { return }
            if type == "steered" { delivered(m.string("key"),success:true) }
            queueKey = ""
            sendingQueued = false
            if type == "withdrawn", draft.isEmpty, let item = queued.first(where: { $0.rowID == m.string("key") }) {
                draft = item.string("text")
            }
            updateQueue(queued.filter { $0.rowID != m.string("key") })
        case "error":
            let op = m.string("op")
            if op == "open" && current == id { loading = false }
            if op == "send" || op == "steer" || op == "forkSend" {
                if op == "steer" && sentKey == draftID { delivered("",success:false) }
                if waiting && op == "send" && starts[sentKey]?.text == sentMessage {
                    starts[sentKey] = nil
                }
                waiting = false
            }
            if op == "answer" && current == id { answering = false }
            if current == id && (op == "withdraw" || op == "sendNow" || op == "startQueued") {
                if sendingQueued { delivered(queueKey,success:false) }
                queueKey = ""
                sendingQueued = false
            }
            if current == id, m.string("code") == "unconfirmed", let item = queued.first(where: { $0.rowID == m.string("key") }) {
                draft += (draft.isEmpty ? "" : "\n")+item.string("text")
            }
            if ["settingsBusy","writerBusy"].contains(m.string("code")) && sentKey == draftID && draft == sentText && notes == sentNotes {
                conflict = m.string("code")
            } else { error = m.string("message") }
        default: return
        }
        predict()
    }
}
