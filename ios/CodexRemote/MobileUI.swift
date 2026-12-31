import SwiftUI
import UserNotifications

extension EnvironmentValues {
    @Entry var chatSize: CGFloat = 14
}

extension Color {
    init(rgb: Int) {
        self.init(red:Double(rgb >> 16 & 255)/255, green:Double(rgb >> 8 & 255)/255, blue:Double(rgb & 255)/255)
    }
    static let canvas = Color(rgb:0x0a0a0a)
    static let chatBackground = Color(rgb:0x131313)
    static let panel = Color(rgb:0x19191b)
    static let listSurface = Color(rgb:0x1d1d1f)
    static let surface = Color(rgb:0x252527)
    static let ink = Color(rgb:0xf6f6f6)
    static let muted = Color(rgb:0xaaaab0)
    static let action = Color(rgb:0x76c4ff)
    static let rule = Color(rgb:0x38383b)
}

struct ToolIcon: View {
    let name: String
    let label: String

    var body: some View {
        Image(systemName:name).font(.system(size:21)).foregroundStyle(Color.ink)
            .frame(width:44,height:44).contentShape(Rectangle()).accessibilityLabel(label)
    }
}

struct UnreadDot: View {
    var body: some View {
        Circle().fill(Color(rgb:0x27a8ff)).frame(width:9,height:9).accessibilityLabel("未读")
    }
}

struct BusyRing: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.scenePhase) private var phase

    var body: some View {
        TimelineView(.animation(minimumInterval:0.05,paused:reduceMotion || phase != .active)) { tick in
            let fraction = tick.date.timeIntervalSinceReferenceDate.truncatingRemainder(dividingBy:1.6)/1.6
            ZStack {
                Circle().stroke(.white.opacity(0.22),lineWidth:2)
                Circle().trim(from:0.5,to:0.75).stroke(.white.opacity(0.56),lineWidth:2)
                Circle().trim(from:0.75,to:1).stroke(Color.ink,lineWidth:2)
            }
            .frame(width:14,height:14).rotationEffect(.degrees(reduceMotion ? 0 : fraction*360))
        }
        .frame(width:16,height:16).accessibilityLabel("执行中")
    }
}

struct MobileTabs: View {
    let labels: [String]
    @Binding var selection: Int
    @Environment(\.chatSize) private var size

    var body: some View {
        HStack(spacing:0) {
            ForEach(labels.indices,id:\.self) { i in
                Button { selection = i } label: {
                    Text(labels[i]).lineLimit(1)
                        .font(.system(size:labels.count > 2 ? min(16,max(14,size)) : size))
                        .foregroundStyle(selection == i ? Color.ink : Color.muted)
                        .padding(.horizontal,4).frame(maxWidth:.infinity,minHeight:44)
                        .background(selection == i ? (labels.count > 2 ? Color(rgb:0x434347) : Color.rule) : Color.clear,
                                    in:RoundedRectangle(cornerRadius:11))
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityAddTraits(selection == i ? .isSelected : [])
            }
        }
        .padding(3).background(labels.count > 2 ? Color(rgb:0x29292c) : Color.listSurface,
                               in:RoundedRectangle(cornerRadius:14))
    }
}

struct SheetHeader: View {
    let title: String
    let close: String
    @Environment(\.dismiss) private var dismiss
    @Environment(\.chatSize) private var size

    var body: some View {
        HStack {
            Text(title).font(.system(size:max(19,size*1.21),weight:.bold)).lineLimit(1).accessibilityAddTraits(.isHeader)
            Spacer()
            Button(close) { dismiss() }.frame(minWidth:44,minHeight:48).tint(Color.action)
        }.padding(.horizontal,20).padding(.top,14).padding(.bottom,4)
    }
}

struct MobileSheet<Content: View>: View {
    let title: String
    let close: String
    @ViewBuilder let content: () -> Content
    @Environment(\.chatSize) private var size

    var body: some View {
        VStack(spacing:0) {
            SheetHeader(title:title,close:close)
            ScrollView {
                VStack(alignment:.leading,spacing:0) { content() }
                    .frame(maxWidth:.infinity,alignment:.leading).padding(.horizontal,16).padding(.bottom,16)
            }.scrollDismissesKeyboard(.interactively)
        }
        .font(.system(size:size)).foregroundStyle(Color.ink).tint(Color.action)
        .presentationBackground(Color.panel).presentationCornerRadius(24)
        .presentationDetents([.medium,.large]).presentationDragIndicator(.visible)
    }
}

struct ChoiceRow: View {
    let label: String
    var detail = ""
    var icon = ""
    var selected = false
    let action: () -> Void

    var body: some View {
        Button(action:action) {
            HStack(spacing:12) {
                if !icon.isEmpty { Image(systemName:icon).font(.system(size:19)).frame(width:22) }
                VStack(alignment:.leading,spacing:3) {
                    Text(label)
                    if !detail.isEmpty { Text(detail).font(.caption).foregroundStyle(Color.muted) }
                }
                Spacer()
                if selected { Image(systemName:"checkmark").foregroundStyle(Color.action) }
            }
            .padding(6).frame(minHeight:50).contentShape(Rectangle())
        }.buttonStyle(.plain).accessibilityAddTraits(selected ? .isSelected : [])
    }
}

struct PrimaryAction: ButtonStyle {
    var destructive = false
    @Environment(\.isEnabled) private var enabled
    func makeBody(configuration: Configuration) -> some View {
        configuration.label.font(.system(size:15,weight:.semibold))
            .foregroundStyle(Color.chatBackground).frame(maxWidth:.infinity,minHeight:48)
            .background(destructive ? Color(rgb:0xffa29c) : Color.ink,in:Capsule())
            .opacity(enabled ? (configuration.isPressed ? 0.7 : 1) : 0.42)
    }
}

struct ChatActions: View {
    let row: Packet
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        MobileSheet(title:row.string("name"),close:"取消") {
            ChoiceRow(label:"复制深度链接",icon:"link") {
                UIPasteboard.general.string = "codex://threads/"+row.rowID
                dismiss()
            }
            Divider()
            ChoiceRow(label:"复制会话 ID",icon:"doc.on.doc") {
                UIPasteboard.general.string = row.rowID
                dismiss()
            }
        }.presentationDetents([.height(200)])
    }
}

struct HomeView: View {
    @EnvironmentObject var remote: Remote
    @Environment(\.chatSize) private var size
    @State private var query = ""
    @State private var searching = false
    @FocusState private var searchFocus: Bool
    @State private var settings = false
    @State private var computers = false
    @State private var terminal = false
    @State private var projects = false
    @State private var selected: Packet?
    @State private var tab = 0
    @State private var limit = HomeView.pageSize
    @State private var expanded = Set<String>()
    @State private var initialized = false
    @State private var returnToTop = false
    private static let pageSize = 20

    private var term: String { query.trimmingCharacters(in:.whitespacesAndNewlines) }
    private var filtered: [Packet] {
        let rows = remote.recentRows
        let q = term
        return q.isEmpty ? rows : rows.filter {
            ($0.string("name")+" "+$0.string("group")).localizedCaseInsensitiveContains(q)
        }
    }
    private func groups(_ rows: [Packet]) -> [String] {
        var seen = Set<String>()
        return rows.map { $0.string("project") }.filter { seen.insert($0).inserted }
    }
    private func search() {
        searching.toggle()
        if !searching { query = "" }
        searchFocus = searching
    }

    var body: some View {
        NavigationStack {
            VStack(spacing:0) {
                homeBar
                if searching {
                    HStack {
                        TextField("搜索聊天或项目",text:$query).focused($searchFocus)
                            .padding(12).background(Color.surface,in:RoundedRectangle(cornerRadius:12))
                        Button("取消") { search() }.frame(minWidth:44,minHeight:44)
                    }.padding(.horizontal,15).padding(.bottom,10)
                }
                MobileTabs(labels:["最近","按项目"],selection:$tab).padding(.horizontal,15).padding(.bottom,8)
                chatList
            }
            .frame(maxWidth:760).frame(maxWidth:.infinity).background(Color.canvas.ignoresSafeArea())
            .toolbar(.hidden,for:.navigationBar)
            .navigationDestination(isPresented:Binding(get:{ remote.inChat },set:{ if !$0 && remote.inChat { remote.open("") } })) {
                Conversation(settings:$settings,terminal:$terminal)
            }
        }
        .font(.system(size:size)).foregroundStyle(Color.ink)
        .safeAreaInset(edge:.top,spacing:0) {
            if !remote.connected {
                HStack {
                    Text(remote.status).font(.system(size:13)).foregroundStyle(Color.muted)
                    Spacer()
                    Button("切换电脑") { computers = true }.frame(minHeight:44)
                }.padding(.horizontal,14).background(Color.surface)
            }
        }
        .sheet(isPresented:$settings) { SettingsView() }
        .sheet(isPresented:$computers) { ComputerPicker() }
        .sheet(isPresented:$terminal) {
            if let pair = remote.pair { TerminalView(pair:pair,thread:remote.current,chat:remote.wire) }
        }
        .sheet(isPresented:$projects) { projectPicker }
        .sheet(isPresented:Binding(get:{ selected != nil },set:{ if !$0 { selected = nil } })) {
            if let selected { ChatActions(row:selected) }
        }
        .onChange(of:remote.current) { _,_ in terminal = false }
        .onChange(of:remote.rows.count,initial:true) { _,count in
            if count > 0 && !initialized {
                expanded = remote.expandedProjects ?? Set(groups(remote.rows).prefix(2))
                initialized = true
            }
        }
        .onChange(of:remote.waiting) { _,waiting in
            if waiting && !remote.chat.running { returnToTop = true }
        }
        .task {
            if UserDefaults.standard.object(forKey:"notify") as? Bool != false {
                _ = try? await UNUserNotificationCenter.current().requestAuthorization(options:[.alert,.sound])
            }
        }
    }

    private var homeBar: some View {
        HStack(spacing:0) {
            Button { computers = true } label: {
                VStack(alignment:.leading,spacing:2) {
                    Text("所有聊天").font(.system(size:min(29,max(21,size*1.66)),weight:.bold))
                        .lineLimit(1).minimumScaleFactor(0.8).accessibilityAddTraits(.isHeader)
                    Text(remote.computerName + " ▾").font(.system(size:13)).lineLimit(1).foregroundStyle(Color.muted)
                }
            }.accessibilityHint("切换电脑")
            Spacer(minLength:0)
            Button(action:search) { ToolIcon(name:"magnifyingglass",label:"搜索聊天") }
            Button { terminal = true } label: { ToolIcon(name:"terminal",label:"远程终端") }.disabled(!remote.connected)
            Button { projects = true } label: { ToolIcon(name:"square.and.pencil",label:"新建聊天") }.disabled(!remote.connected)
            Button { settings = true } label: { ToolIcon(name:"gearshape",label:"设置") }
        }
        .buttonStyle(.plain).padding(.leading,17).padding(.trailing,7).padding(.top,12).padding(.bottom,10)
    }

    private var projectPicker: some View {
        let rows = remote.recentRows
        let keys = groups(rows).filter { $0 != "-" } + ["-"]
        return MobileSheet(title:"在哪个项目新建聊天？",close:"取消") {
            ForEach(keys,id:\.self) { key in
                let name = rows.first { $0.string("project") == key }?.string("group") ?? "未归入项目"
                ChoiceRow(label:name,icon:"folder") {
                    projects = false
                    remote.open("",project:key)
                }
                Divider()
            }
        }
    }

    private var chatList: some View {
        let rows = filtered
        return ScrollViewReader { proxy in
            ScrollView {
                LazyVStack(spacing:0) {
                    Color.clear.frame(height:4).id("top")
                    if rows.isEmpty && remote.connected {
                        Text(term.isEmpty ? "还没有聊天，点右上角新建" : "没有匹配的聊天")
                            .foregroundStyle(Color.muted).padding(.vertical,54)
                    } else if tab == 0 {
                        section(Array(rows.prefix(limit)),project:nil)
                        if rows.count > limit {
                            Button("加载更多") { limit += Self.pageSize }.frame(maxWidth:.infinity,minHeight:48)
                        }
                    } else {
                        let byProject = Dictionary(grouping:rows) { $0.string("project") }
                        ForEach(groups(rows),id:\.self) { key in
                            section(byProject[key] ?? [],project:key)
                        }
                    }
                }.padding(.horizontal,15).padding(.bottom,18)
            }
            .scrollDismissesKeyboard(.interactively)
            .onChange(of:tab) { _,_ in limit = Self.pageSize; proxy.scrollTo("top",anchor:.top) }
            .onChange(of:query) { _,_ in limit = Self.pageSize; proxy.scrollTo("top",anchor:.top) }
            .onAppear {
                if tab == 0 && returnToTop { proxy.scrollTo("top",anchor:.top) }
                returnToTop = false
            }
        }
    }

    private func section(_ items: [Packet], project: String?) -> some View {
        let show = !term.isEmpty || (project.map { expanded.contains($0) } ?? true)
        return LazyVStack(spacing:0) {
            if let project {
                Button {
                    if !term.isEmpty {
                        expanded = [project]
                        search()
                    } else if expanded.remove(project) == nil { expanded.insert(project) }
                    remote.expandedProjects = expanded
                } label: {
                    projectHeader(items,show:show)
                }.buttonStyle(.plain)
            }
            if show {
                ForEach(items,id:\.rowID) { row in
                    if row.rowID != items.first?.rowID {
                        Color.rule.frame(height:0.65).padding(.leading,31)
                    }
                    Button {
                        guard selected == nil else { return }
                        searchFocus = false
                        remote.open(row.rowID)
                    } label: {
                        chatRow(row,recent:project == nil)
                    }
                    .buttonStyle(.plain)
                    .simultaneousGesture(LongPressGesture().onEnded { _ in selected = row })
                    .accessibilityAction(named:"会话操作") { selected = row }
                }
            }
        }
        .padding(.horizontal,17).background(Color.listSurface,in:RoundedRectangle(cornerRadius:15))
        .padding(.bottom,12)
    }

    private func projectHeader(_ items: [Packet],show: Bool) -> some View {
        HStack(spacing:8) {
            Image(systemName:"folder").font(.system(size:18)).frame(width:20).padding(.trailing,3)
            Text(items.first?.string("group") ?? "").font(.system(size:size*1.09,weight:.bold)).lineLimit(1)
            Spacer(minLength:0)
            if !show {
                if items.contains(where:{ remote.unread.contains($0.rowID) }) { UnreadDot() }
                if items.contains(where:{ remote.thinking($0) }) { BusyRing() }
            }
            Text("\(items.count)").foregroundStyle(Color.muted)
            Image(systemName:"chevron.right").font(.system(size:13)).foregroundStyle(Color.muted)
                .rotationEffect(.degrees(show ? 90 : 0))
        }.frame(minHeight:49).contentShape(Rectangle()).accessibilityValue(show ? "已展开" : "已收起")
    }

    private func chatRow(_ row: Packet,recent: Bool) -> some View {
        let caption = Font.system(size:max(12,size-2))
        let time = remote.activityTime(row)
        return HStack(spacing:0) {
            ZStack {
                if remote.pendingQuestions.contains(row.rowID) {
                    Image(systemName:"questionmark.circle").font(.system(size:18)).foregroundStyle(Color.action)
                        .accessibilityLabel("有问题待回答")
                } else if remote.thinking(row) { BusyRing() }
                else if remote.unread.contains(row.rowID) { UnreadDot() }
            }.frame(width:20,height:20).padding(.trailing,11)
            VStack(alignment:.leading,spacing:3) {
                Text(row.string("name")).lineLimit(1)
                if recent { Text(row.string("group")).font(caption).foregroundStyle(Color.muted).lineLimit(1) }
            }.padding(.vertical,recent ? 10 : 0)
            Spacer(minLength:8)
            TimelineView(.periodic(from:.now,by:60)) { tick in
                Text(Self.when(Date(timeIntervalSince1970:time),now:tick.date))
                    .font(caption).foregroundStyle(Color.muted).fixedSize()
            }
        }.frame(minHeight:45).contentShape(Rectangle())
    }

    private static func when(_ date: Date,now: Date) -> String {
        let minutes = Int(now.timeIntervalSince(date)/60)
        if minutes < 1 { return "刚刚" }
        if minutes < 60 { return "\(minutes) 分钟" }
        let calendar = Calendar.current
        if calendar.isDate(date,inSameDayAs:now) { return "\(minutes/60) 小时" }
        if calendar.isDateInYesterday(date) { return "昨天" }
        let year = calendar.component(.year,from:date)
        let prefix = year == calendar.component(.year,from:now) ? "" : "\(year)/"
        return prefix + "\(calendar.component(.month,from:date))/\(calendar.component(.day,from:date))"
    }
}
