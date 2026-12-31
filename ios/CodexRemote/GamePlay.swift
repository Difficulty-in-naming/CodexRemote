import SwiftUI
import AVFoundation
import VideoToolbox
import CoreImage

struct GamePlay: View {
    let pair: Pairing
    let thread: String
    @StateObject private var session = GameSession()
    @EnvironmentObject private var remote: Remote
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var phase
    @State private var confirmStop = false
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var tools = false
    @State private var still: UIImage?
    @State private var saved = false

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            if session.live {
                GameSurface(view:session.surface)
                    .aspectRatio(session.aspect,contentMode:.fit)
                    .frame(maxWidth:.infinity,maxHeight:.infinity)
                    .ignoresSafeArea()
                    .allowsHitTesting(!tools && !session.paused && still == nil)
                if let still {
                    Sketch(image:still,first:(remote.notes.map(\.number).max() ?? 0)+1,
                           canKeep:session.canKeep,cancel:{ self.still = nil; tools = false }) { jpeg,pins,keep in
                        session.pending = pins
                        session.wire.send(["op":"snapshot","size":jpeg.count,"keep":keep],payload:jpeg)
                    }
                } else if !tools {
                    grip
                } else {
                    Color.clear.ignoresSafeArea().contentShape(Rectangle()).onTapGesture { tools = false }
                }
            } else if session.retry {
                Button(session.idle ? "进入运行模式" : "重新连接") { connect(true) }
                    .buttonStyle(.bordered)
            } else { ProgressView() }
            if !session.live || (tools && still == nil) { toolbar }
            if saved {
                Text("已暂存到原聊天").font(.callout).padding(12).background(Color.panel,in:Capsule())
                    .allowsHitTesting(false)
                    .task {
                        try? await Task.sleep(for:.seconds(1.3))
                        saved = false
                    }
            }
        }
        .animation(reduceMotion ? nil : .easeOut(duration:0.16),value:tools)
        .statusBarHidden()
        .persistentSystemOverlays(.hidden)
        .defersSystemGestures(on:session.live && still == nil && !tools ? .bottom : [])
        .onChange(of:session.live) { _,_ in tools = false; still = nil }
        .preferredColorScheme(.dark)
        .confirmationDialog("电脑上的游戏也会停止",isPresented:$confirmStop,titleVisibility:.visible) {
            Button("停止运行",role:.destructive) { session.wire.send(["op":"stop"]) }
        }
        .onAppear { connect(true) }
        .onDisappear { session.stop() }
        .onChange(of:phase) { _,value in if value == .background { dismiss() } }
        .onChange(of:remote.current) { _,_ in dismiss() }
        .onChange(of:session.feedback) { _,value in
            guard !value.isEmpty, thread == remote.current else { return }
            remote.notes += value
            if session.live { still = nil; tools = false; saved = true }
            else { dismiss() }
        }
    }

    private var grip: some View {
        VStack(spacing:0) {
            Spacer()
            Capsule().fill(.white.opacity(0.6)).frame(width:46,height:3).offset(y:6)
                .frame(maxWidth:.infinity).frame(height:28).contentShape(Rectangle())
                .gesture(DragGesture(minimumDistance:4).onEnded { drag in
                    let rise = -drag.translation.height
                    if rise > 20 && rise > abs(drag.translation.width) { tools = true }
                })
                .accessibilityLabel("显示工具栏").accessibilityAddTraits(.isButton)
                .accessibilityAction { tools = true }
        }.ignoresSafeArea()
    }

    private var toolbar: some View {
        VStack {
            HStack {
                HStack(spacing:0) {
                    Button { dismiss() } label: { ToolIcon(name:"chevron.left",label:"返回聊天") }
                    Text(session.paused ? "已暂停" : session.status).font(.footnote).padding(.trailing,16)
                }.background(Color.panel.opacity(0.92),in:RoundedRectangle(cornerRadius:22))
                Spacer()
                if session.live {
                    Button("停止运行",role:.destructive) { confirmStop = true }
                        .foregroundStyle(Color(rgb:0xff978e)).frame(minHeight:44).padding(.horizontal,14)
                        .background(Color.panel.opacity(0.92),in:Capsule())
                }
            }
            Spacer()
            if session.live {
                HStack(spacing:16) {
                    Button(session.paused ? "继续" : "暂停") {
                        session.wire.send(["op":"pause","paused":!session.paused])
                    }.frame(minWidth:44,minHeight:44)
                    Button { still = session.freeze() } label: {
                        Label("截图标注",systemImage:"pencil.tip").foregroundStyle(Color.action)
                    }
                    Button { tools = false } label: { ToolIcon(name:"chevron.down",label:"收起工具栏") }
                }.padding(.leading,14).padding(4).background(Color.panel.opacity(0.94),in:Capsule())
                    .transition(.move(edge:.bottom).combined(with:.opacity))
            }
        }.font(.callout).foregroundStyle(Color.ink).padding(12)
    }

    private func connect(_ start: Bool) { session.connect(pair,thread:thread,start:start,chat:remote.wire) }
}

struct PlayNoteEditor: View {
    let title: String
    let initial: String
    let save: (String?) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var text = ""
    @FocusState private var focused: Bool

    var body: some View {
        VStack(spacing:16) {
            HStack {
                Button("取消") { dismiss() }
                Spacer()
                Text(title).font(.headline)
                Spacer()
                Button("暂存") { save(text.trimmingCharacters(in:.whitespacesAndNewlines)); dismiss() }
            }
            TextField("这里想怎么改？",text:$text,axis:.vertical)
                .lineLimit(2...5).focused($focused).padding(14)
                .background(Color.surface,in:RoundedRectangle(cornerRadius:14))
            Button("删除",role:.destructive) { save(nil); dismiss() }
            Spacer(minLength:0)
        }
        .padding(20).presentationDetents([.height(230),.medium])
        .onAppear { text = initial; focused = true }
    }
}

private struct PlayPin: Identifiable {
    let id: Int
    let point: CGPoint
    let lineCount: Int
    var text = ""
}

private struct Sketch: View {
    let image: UIImage
    let first: Int
    let canKeep: Bool
    let cancel: () -> Void
    let save: (Data,[PlayPin],Bool) -> Void
    @State private var pins: [PlayPin] = []
    @State private var editing: PlayPin?
    private var radius: CGFloat { min(image.size.width,image.size.height)*0.036 }
    @State private var lines: [Path] = []
    @State private var drawing = false
    @State private var saving = false
    @State private var failed = false

    var body: some View {
        VStack {
            picture.overlay {
                GeometryReader { proxy in
                    Color.clear.contentShape(Rectangle())
                        .gesture(DragGesture(minimumDistance:0).onChanged { drag in
                            let scale = image.size.width / proxy.size.width
                            if !drawing {
                                guard hypot(drag.translation.width,drag.translation.height)>6 else { return }
                                var path = Path()
                                path.move(to:CGPoint(x:drag.startLocation.x*scale,y:drag.startLocation.y*scale))
                                lines.append(path)
                                drawing = true
                            }
                            lines[lines.count-1].addLine(to:CGPoint(x:drag.location.x*scale,y:drag.location.y*scale))
                        }.onEnded { drag in
                            if !drawing { tap(drag.startLocation,scale:image.size.width/proxy.size.width) }
                            drawing = false
                        })
                }
            }.allowsHitTesting(!saving).accessibilityLabel("在截图上添加标签或涂鸦")
            if saving { ProgressView("正在添加截图…") }
            else {
                Text("轻点放标签，点标签写说明，拖动涂鸦").font(.footnote).foregroundStyle(Color.muted)
                HStack(spacing:12) {
                    Button("取消",action:cancel)
                    Button("撤销") {
                        if pins.last?.lineCount == lines.count { pins.removeLast() }
                        else { lines.removeLast() }
                    }.disabled((lines.isEmpty && pins.isEmpty) || drawing)
                    if canKeep { Button("暂存继续") { finish(true) } }
                    Button("放入草稿") { finish(false) }.buttonStyle(.borderedProminent)
                        .tint(Color.action).foregroundStyle(.black)
                }.font(.callout).padding(.leading,14).padding(6).background(Color.surface,in:Capsule())
            }
        }
        .frame(maxWidth:.infinity,maxHeight:.infinity)
        .background(Color.black.ignoresSafeArea())
        .disabled(saving)
        .sheet(item:$editing) { pin in
            PlayNoteEditor(title:"标签 \(pin.id)",initial:pin.text) { value in
                guard let i = pins.firstIndex(where:{ $0.id == pin.id }) else { return }
                if let value { pins[i].text = value } else { pins.remove(at:i) }
            }
        }
        .alert("暂时无法添加截图",isPresented:$failed) { Button("好") {} }
    }

    private func tap(_ p: CGPoint,scale: CGFloat) {
        let x = p.x*scale, y = p.y*scale
        if let pin = pins.first(where:{ hypot($0.point.x-x,$0.point.y-y) <= max(radius,18*scale) }) {
            editing = pin
            return
        }
        let inset = radius*1.14
        let center = CGPoint(x:max(inset,min(image.size.width-inset,x)),y:max(inset,min(image.size.height-inset,y)))
        pins.append(PlayPin(id:(pins.last?.id ?? (first-1))+1,point:center,lineCount:lines.count))
    }

    private var picture: some View {
        Image(uiImage:image).resizable().scaledToFit().overlay {
            Canvas { context,size in
                let scale = size.width / image.size.width
                context.scaleBy(x:scale,y:scale)
                let width = max(3,min(image.size.width,image.size.height)*0.009)
                for (color,w) in [(Color.white,width*1.55),(Color(rgb:0xff3349),width)] {
                    for path in lines {
                        context.stroke(path,with:.color(color),style:StrokeStyle(lineWidth:w,lineCap:.round,lineJoin:.round))
                    }
                }
                for pin in pins {
                    let rect = CGRect(x:pin.point.x-radius,y:pin.point.y-radius,width:2*radius,height:2*radius)
                    let disk = Path(ellipseIn:rect)
                    context.stroke(disk,with:.color(.white),lineWidth:radius*0.24)
                    context.fill(disk,with:.color(Color(rgb:0x155ae3)))
                    let fontSize = radius*(pin.id < 10 ? 1.26 : pin.id < 100 ? 1.0 : 0.77)
                    let label = Text(String(pin.id)).font(.system(size:fontSize,weight:.bold)).foregroundColor(.white)
                    context.draw(label,at:pin.point)
                }
            }
        }.clipped()
    }

    private func finish(_ keep: Bool) {
        let renderer = ImageRenderer(content:picture.frame(width:image.size.width,height:image.size.height))
        guard let data = renderer.uiImage?.jpegData(compressionQuality:0.94), data.count <= 2097152 else {
            failed = true
            return
        }
        saving = true
        save(data,pins,keep)
    }
}

private struct GameSurface: UIViewRepresentable {
    let view: TouchView
    func makeUIView(context: Context) -> TouchView { view }
    func updateUIView(_ view: TouchView, context: Context) {}
}

@MainActor private final class TouchView: UIView {
    override class var layerClass: AnyClass { AVSampleBufferDisplayLayer.self }
    var renderer: AVSampleBufferVideoRenderer { (layer as! AVSampleBufferDisplayLayer).sampleBufferRenderer }
    private var fingers: [ObjectIdentifier:Int] = [:]
    var input: ((Int,Int,CGFloat,CGFloat) -> Void)?

    func reset() {
        fingers.removeAll()
        renderer.flush()
    }

    private func touch(_ touches: Set<UITouch>, _ phase: Int) {
        guard bounds.width > 0, bounds.height > 0 else { return }
        for t in touches {
            let key = ObjectIdentifier(t)
            if phase == 1 { fingers[key] = (1...32).first { !fingers.values.contains($0) } }
            guard let finger = fingers[key] else { continue }
            let p = t.location(in:self)
            input?(phase,finger,min(1,max(0,p.x/bounds.width)),min(1,max(0,p.y/bounds.height)))
            if phase >= 3 { fingers[key] = nil }
        }
    }
    override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent?) { touch(touches,1) }
    override func touchesMoved(_ touches: Set<UITouch>, with event: UIEvent?) { touch(touches,2) }
    override func touchesEnded(_ touches: Set<UITouch>, with event: UIEvent?) { touch(touches,3) }
    override func touchesCancelled(_ touches: Set<UITouch>, with event: UIEvent?) { touch(touches,4) }
}

@MainActor private final class GameSession: ObservableObject {
    @Published var status = "连接 Unity…"
    @Published var live = false
    @Published var retry = false
    @Published var idle = false
    @Published var paused = false
    @Published var feedback: [PlayNote] = []
    var pending: [PlayPin] = []
    var canKeep = false
    @Published var aspect: CGFloat = 1
    let wire = Connection()
    let surface = TouchView()
    private var hevc = VTIsHardwareDecodeSupported(kCMVideoCodecType_HEVC)
    private var buffer = Data()
    private var header: Packet?
    private var format: CMVideoFormatDescription?
    private var timer: Task<Void,Never>?
    private var seq = 0
    private var ack = 0
    private var fallback: (() -> Void)?

    func connect(_ pair: Pairing, thread: String, start: Bool, chat: Connection) {
        stop()
        status = start ? "正在检查 Unity…" : "连接 Unity…"
        retry = false
        idle = false
        paused = false
        buffer.removeAll()
        header = nil
        format = nil
        ack = 0
        seq = 0
        fallback = { [weak self] in self?.connect(pair,thread:thread,start:false,chat:chat) }
        surface.isMultipleTouchEnabled = true
        surface.input = { [weak self] phase,id,x,y in
            guard let self, !self.paused else { return }
            self.seq += 1
            self.wire.send(["op":"touch","phase":phase,"seq":self.seq,"finger":id,"x":x,"y":y])
        }
        wire.onDisconnect = { [weak self] _ in self?.failed("试玩已断开") }
        wire.onStream = { [weak self] data in self?.receive(data) }
        wire.start(pair,hello:["op":"play","token":pair.token,"id":thread,"hevc":hevc,"start":start], via:chat)
    }

    func stop() {
        timer?.cancel()
        wire.stop()
        surface.reset()
        live = false
    }

    private func failed(_ note: String) {
        stop()
        status = note
        retry = true
    }

    private func receive(_ data: Data) {
        buffer.append(data)
        while !buffer.isEmpty {
            if let packet = header {
                let n = packet.integer("size")
                guard n > 0 && n <= 2097152 else { failed("无效的视频帧"); return }
                if buffer.count < n { return }
                let bytes = Data(buffer.prefix(n))
                header = nil
                buffer.removeFirst(n)
                let h265 = packet.string("codec") == "hevc"
                guard display(bytes,h265) else {
                    if h265 && hevc {
                        hevc = false
                        fallback?()
                    } else { failed("视频解码失败") }
                    return
                }
                if ack == 0 { status = h265 ? "H.265" : "H.264" }
                ack = packet.integer("frame")
                wire.send(["op":"ack","frame":ack])
                continue
            }
            guard let newline = buffer.firstIndex(of:10) else {
                if buffer.count > 8192 { failed("电脑响应过长") }
                return
            }
            guard let p = try? JSONSerialization.jsonObject(with:buffer.prefix(upTo:newline)) as? Packet else {
                failed("无法读取电脑响应"); return
            }
            buffer.removeSubrange(...newline)
            switch p.string("type") {
            case "readyGame":
                canKeep = p["keepSnapshots"] as? Bool == true
                aspect = CGFloat(p.integer("w")) / CGFloat(max(1,p.integer("h")))
                status = "正在获取画面…"
                live = true
                timer = Task { [weak self] in
                    while !Task.isCancelled {
                        do { try await Task.sleep(nanoseconds:500_000_000) } catch { return }
                        guard let self else { return }
                        self.wire.send(["op":"ack","frame":self.ack])
                    }
                }
            case "idle": idle = true; failed("Unity 尚未运行"); return
            case "frame": header = p
            case "stopping": failed("已请求停止运行"); return
            case "alive":
                if let progress = p["message"] as? String { status = progress }
            case "pause": paused = p["paused"] as? Bool == true
            case "snapshot":
                let info = "Unity 试玩 · \(p.string("scene")) · \(p.integer("width"))×\(p.integer("height"))"
                let path = p.string("path").replacingOccurrences(of:"\\",with:"/")
                feedback = pending.isEmpty ? [PlayNote(path:path,info:info,number:0,text:"")] :
                    pending.map { PlayNote(path:path,info:info,number:$0.id,text:$0.text) }
                pending = []
                if p["keep"] as? Bool != true { stop(); return }
            case "error": failed(p.string("message")); return
            default: failed("请更新电脑连接程序"); return
            }
        }
    }

    func freeze() -> UIImage? {
        if let buffer = surface.renderer.displayedPixelBuffer() {
            let frame = CIImage(cvPixelBuffer:buffer)
            if let image = CIContext().createCGImage(frame,from:frame.extent) { return UIImage(cgImage:image) }
        }
        status = "暂时无法截图"
        return nil
    }

    // Convert an Annex B access unit to the length-prefixed sample expected by Core Media.
    private func display(_ bytes: Data, _ hevc: Bool) -> Bool {
        let marker = Data([0,0,1])
        var nal = bytes.range(of:marker)
        var sets: [NSData] = []
        var sample = Data()
        while let start = nal?.upperBound, start < bytes.endIndex {
            nal = bytes.range(of:marker,in:start..<bytes.endIndex)
            var end = nal?.lowerBound ?? bytes.endIndex
            if nal != nil && end > start && bytes[end-1] == 0 { end -= 1 }
            guard end > start else { return false }
            let type = hevc ? (bytes[start] >> 1) & 63 : bytes[start] & 31
            if hevc ? (32...34).contains(type) : (7...8).contains(type) {
                sets.append(bytes.subdata(in:start..<end) as NSData)
            } else {
                var length = UInt32(end-start).bigEndian
                withUnsafeBytes(of:&length) { sample.append(contentsOf:$0) }
                sample.append(bytes[start..<end])
            }
        }
        if !sets.isEmpty {
            guard sets.count == (hevc ? 3 : 2) else { return false }
            let pointers = sets.map { $0.bytes.assumingMemoryBound(to:UInt8.self) }
            let lengths = sets.map { $0.length }
            var description: CMVideoFormatDescription?
            let result = withExtendedLifetime(sets) {
                hevc ? CMVideoFormatDescriptionCreateFromHEVCParameterSets(allocator:nil,parameterSetCount:sets.count,
                    parameterSetPointers:pointers,parameterSetSizes:lengths,nalUnitHeaderLength:4,extensions:nil,formatDescriptionOut:&description)
                : CMVideoFormatDescriptionCreateFromH264ParameterSets(allocator:nil,parameterSetCount:sets.count,
                    parameterSetPointers:pointers,parameterSetSizes:lengths,nalUnitHeaderLength:4,formatDescriptionOut:&description)
            }
            guard result == noErr else { return false }
            format = description
        }
        guard let format, !sample.isEmpty else { return false }
        var block: CMBlockBuffer?
        let count = sample.count
        guard CMBlockBufferCreateWithMemoryBlock(allocator:nil,memoryBlock:nil,blockLength:count,blockAllocator:nil,
            customBlockSource:nil,offsetToData:0,dataLength:count,flags:0,blockBufferOut:&block) == noErr, let block else { return false }
        let copied = sample.withUnsafeBytes { (raw:UnsafeRawBufferPointer) in
            CMBlockBufferReplaceDataBytes(with:raw.baseAddress!,blockBuffer:block,offsetIntoDestination:0,dataLength:count)
        }
        var buffer: CMSampleBuffer?
        var length = count
        var timing = CMSampleTimingInfo(duration:.invalid,presentationTimeStamp:CMClockGetTime(CMClockGetHostTimeClock()),decodeTimeStamp:.invalid)
        guard copied == noErr, CMSampleBufferCreateReady(allocator:nil,dataBuffer:block,formatDescription:format,
            sampleCount:1,sampleTimingEntryCount:1,sampleTimingArray:&timing,sampleSizeEntryCount:1,sampleSizeArray:&length,
            sampleBufferOut:&buffer) == noErr, let buffer else { return false }
        buffer.sampleAttachments[0][.displayImmediately] = true
        guard surface.renderer.status != .failed else { return false }
        surface.renderer.enqueue(buffer)
        return true
    }
}
