import Foundation
import Combine
import UserNotifications

extension Dictionary where Key == String, Value == Any {
    func string(_ key: String) -> String { self[key] as? String ?? "" }
    func objects(_ key: String) -> [Packet] { self[key] as? [Packet] ?? [] }
    func integer(_ key: String) -> Int { self[key] as? Int ?? 0 }
    var rowID: String { string("id") }
    var running: Bool { string("status") == "inProgress" }
}

@MainActor final class Remote: ObservableObject {
    @Published private(set) var pair = Pairing.load()
    @Published private(set) var status = "正在连接电脑…"
    @Published private(set) var rows: [Packet] = []
    @Published private(set) var turns: [Packet] = []
    @Published private(set) var current = ""
    @Published private(set) var project = ""
    @Published private(set) var queued: [Packet] = []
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
    @Published var following = true
    @Published var error = ""
    @Published var conflict = ""
    @Published var document: Document?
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
    private var sentKey = ""
    private var sentText = ""
    private var sentModel: [String: String] = [:]
    private var revision = -1
    private var retry: Task<Void, Never>?
    private var delay: UInt64 = 1
    private var requestedDocument = ""
    var connected: Bool { status.isEmpty }
    var inChat: Bool { !current.isEmpty || !project.isEmpty }
    var chat: Packet { rows.first { $0.rowID == current } ?? [:] }
    var choices: [Packet] { menu.objects("choices") }
    var model: String { selection["model"] ?? chat["model"] as? String ?? menu.string("model") }
    var effort: String { selection["effort"] ?? chat["effort"] as? String ?? menu.string("effort") }
    var draftID: String { current.isEmpty && !project.isEmpty ? "new:"+project : current }

    init() {
        wire.onPacket = { [weak self] packet in self?.receive(packet) }
        wire.onDisconnect = { [weak self] message in self?.disconnected(message) }
        predictor = defaults.string(forKey: key("predictor")) ?? "gpt-6.3-astra"
    }
    private func key(_ group: String, _ id: String = "") -> String {
        "\(pair?.scope ?? ""):\(group):\(id)"
    }

    func pairWith(_ text: String) {
        let code = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let value = Pairing(code) else { error = "不是有效的 Codex 远程配对码"; return }
        guard Pairing.save(code) else { error = "无法将配对凭据存入钥匙串"; return }
        if pair != nil {
            retry?.cancel()
            wire.stop()
            status = "正在连接电脑…"
            pending = ""
            waiting = false
            unread = []
            rows = []
            reset("", "")
        }
        pair = value
        active = false
        predictor = defaults.string(forKey: key("predictor")) ?? "gpt-6.3-astra"
        resume()
    }

    func forget() {
        guard Pairing.forget() else { error = "无法移除配对凭据"; return }
        retry?.cancel()
        wire.stop()
        status = "正在连接电脑…"
        pair = nil
        rows = []
        unread = []
        pending = ""
        waiting = false
        reset("", "")
        UNUserNotificationCenter.current().removeAllDeliveredNotifications()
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
        menu = [:]
        queueKey = ""
        if waiting { error = "连接中断，请核对记录后再发送" }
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
        turns = []
        queued = []
        menu = [:]
        usage = [:]
        approval = nil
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
        draft = defaults.string(forKey: key("draft",draftID)) ?? ""
        restoring = false
    }

    func open(_ id: String, project: String = "") {
        pending = ""
        reset(id,project)
        unread.remove(id)
        defaults.removeObject(forKey: key("dot",id))
        UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: [id])
        if connected && active {
            send("open")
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

    func submit(_ op: String = "send", inherit: Bool = false) {
        let value = draft.trimmingCharacters(in: .whitespacesAndNewlines)
        guard connected, !waiting, !value.isEmpty, inChat else { return }
        waiting = true
        sentKey = draftID
        sentText = draft
        sentModel = inherit ? [:] : selection
        var packet: Packet = ["text":value, "project":project.isEmpty ? "-" : project]
        if !sentModel.isEmpty { packet["selection"] = sentModel }
        send(op,packet)
    }

    func queueAction(_ id: String, now: Bool) {
        guard connected, queueKey.isEmpty else { return }
        queueKey = id
        send(now ? "sendNow" : "withdraw",["key":id, "turn":chat.string("turn")])
    }

    func preview(_ key: String) {
        guard connected, key.range(of: #"^#doc-\d{1,18}-\d{1,9}$"#,options:.regularExpression) != nil else { return }
        requestedDocument = key
        send("document",["key":key])
    }

    func acceptSuggestion() {
        guard draft.isEmpty && !suggested.isEmpty else { return }
        prediction = ""
        draft = suggested
    }

    private func predict() {
        guard active, connected, draft.isEmpty, !waiting, queued.isEmpty,
              predictor != "off", let turn = turns.last, turn.rowID == chat.string("turn"),
              turn.string("status") == "completed", chat.string("status") == "completed",
              !turn.string("answer").isEmpty, choices.contains(where: {
                  $0.rowID == predictor && ($0["levels"] as? [String] ?? []).contains("low")
              }) else { suggested = ""; return }
        let id = current+":"+turn.rowID+":"+predictor
        if ticket != id {
            ticket = id
            prediction = ""
            send("predict",["model":predictor,"turn":turn.rowID])
        }
        suggested = prediction
    }

    private func notify(_ row: Packet, approval: Bool) {
        guard defaults.object(forKey:"notify") as? Bool != false else { return }
        let notice = UNMutableNotificationContent()
        notice.title = row.string("group") + (approval ? " · 等待授权" : " · 已完成")
        notice.body = row.string("name")
        notice.userInfo = ["thread":row.rowID]
        if defaults.object(forKey:"sound") as? Bool != false { notice.sound = .default }
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier:row.rowID,content:notice,trigger:nil))
    }

    private func track(_ row: Packet, event: Bool = false) {
        let id = row.rowID, turn = row.string("turn")
        let before = defaults.string(forKey:key("last",id))
        let state = turn + ":" + (event ? "completed" : row.string("status"))
        let dot = key("dot",id)
        let read = row["desktopRead"] as? Bool == true || (active && id == current)
        if read && defaults.string(forKey:dot) == turn { defaults.removeObject(forKey:dot) }
        if before != state {
            defaults.set(state,forKey:key("last",id))
            let done = event || (before != nil && row.string("status") == "completed")
            if !(active && id == current) && (done || (before == nil && row["unread"] as? Bool == true)) {
                if !read { defaults.set(turn,forKey:dot) }
                if done { notify(row,approval:false) }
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
        }
        var byID: [String:Packet] = Dictionary(uniqueKeysWithValues:(initial ? [] : rows).map { ($0.rowID,$0) })
        for id in msg["removed"] as? [String] ?? [] { byID[id] = nil }
        for row in msg.objects("rows") {
            track(row)
            byID[row.rowID] = row
        }
        rows = byID.values.sorted { $0.integer("at") > $1.integer("at") }
        if byID[pending] != nil { open(pending); return }
        if !current.isEmpty && byID[current] == nil && !waiting { open(""); error = "聊天已归档或不可用"; return }
        if initial && inChat {
            if !compact { send("open") }
            if menu.isEmpty { send("models") }
        }
    }

    private func page(_ msg: Packet, older: Bool) {
        let incoming = msg.objects("turns")
        if !older {
            revision = msg.integer("revision")
            live = msg["live"] as? Packet
            queued = msg.objects("queue")
            approval = msg["approval"] as? Packet
            if incoming.count >= 12 && (incoming.first?.integer("seq") ?? 0) > (turns.last?.integer("seq") ?? 0) { turns = [] }
        }
        if older || turns.isEmpty || (incoming.first?.integer("seq") ?? 0) <= (turns.first?.integer("seq") ?? 0) {
            more = msg["more"] as? Bool == true
        }
        var byID = Dictionary(uniqueKeysWithValues: turns.map { ($0.rowID,$0) })
        for t in incoming { byID[t.rowID] = t }
        turns = byID.values.sorted { $0.integer("seq") < $1.integer("seq") }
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
        if m["queue"] != nil { queued = m.objects("queue") }
        if m["live"] != nil { live = m["live"] as? Packet }
        if let text = m["liveAppend"] as? String, var part = live {
            part["text"] = part.string("text")+text
            live = part
        }
        turns[turns.count-1] = t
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
            if let pair, !pair.remember(m) { error = "无法把备用连接存入钥匙串" }
            return
        case "ready":
            route = wire.relayed ? "Cloudflare 中继" : "直连"
            if active, let pair { wire.probeDirect(pair) }
            compact = true
            if active { sync() }
            return
        case "ping": return
        case "list","rows": catalog(m)
        case "completed": track(m,event:true)
        case "approval": notify(m,approval:true)
        case "models" where current == id:
            menu = m
            if let model = selection["model"] {
                let item = choices.first { $0.rowID == model }
                let levels = item?["levels"] as? [String] ?? []
                let auto = selection["effort"] == "auto" && item?["auto"] as? Bool == true
                if item == nil || (!levels.isEmpty && !levels.contains(selection["effort"] ?? "") && !auto) {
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
            if ticket == id+":"+m.string("turn")+":"+m.string("model") {
                prediction = m.string("text")
                if let reason = m["error"] as? String { error = reason }
            }
        case "sent":
            guard waiting else { return }
            waiting = false
            if sentKey == draftID && sentText == draft { draft = "" }
            if defaults.string(forKey:key("draft",sentKey)) == sentText { defaults.removeObject(forKey:key("draft",sentKey)) }
            if let key = m["queuedId"] as? String, current == id { queued.append(["id":key,"text":sentText]) }
            if id != m.string("origin") && sentKey == draftID {
                defaults.set(sentModel,forKey:key("pick",id))
                go(id)
            }
        case "withdrawn","steered":
            guard current == id else { return }
            queueKey = ""
            if type == "withdrawn", draft.isEmpty, let item = queued.first(where: { $0.rowID == m.string("key") }) {
                draft = item.string("text")
            }
            queued.removeAll { $0.rowID == m.string("key") }
        case "error":
            let op = m.string("op")
            if op == "send" || op == "forkSend" { waiting = false }
            if op == "withdraw" || op == "sendNow" { queueKey = "" }
            if m.string("code") == "unconfirmed", let item = queued.first(where: { $0.rowID == m.string("key") }) {
                draft += (draft.isEmpty ? "" : "\n")+item.string("text")
            }
            if ["settingsBusy","writerBusy"].contains(m.string("code")) && sentKey == draftID && draft == sentText {
                conflict = m.string("code")
            } else { error = m.string("message") }
        default: return
        }
        predict()
    }
}
