import SwiftUI

// MARK: - 全局录制仓库（多房间并发）

final class RecordingStore: ObservableObject {
    @Published var recorders: [Recorder] = []
    @Published var history: [HistoryItem] = HistoryStore.load()
    @Published var files: [OutputFile] = FileManager.listRecordings()

    func addRecorder(_ r: Recorder) { recorders.append(r) }
    func removeRecorder(_ r: Recorder) {
        r.stop()
        recorders.removeAll { $0.id == r.id }
    }

    func refreshFiles() { files = FileManager.listRecordings() }

    func addHistory(_ item: HistoryItem) {
        HistoryStore.add(item)
        history = HistoryStore.load()
    }
    func removeHistory(_ item: HistoryItem) {
        HistoryStore.remove(item)
        history = HistoryStore.load()
    }
}

// MARK: - 主题色（支付宝蓝）

extension Color {
    static let aliBlue = Color(red: 0.05, green: 0.52, blue: 0.98)
    static let aliBlueDeep = Color(red: 0.02, green: 0.36, blue: 0.86)
    static let glassCard = Color.white.opacity(0.16)
}

// MARK: - 主界面

struct ContentView: View {
    @EnvironmentObject var store: RecordingStore
    @State private var platform: Platform = .bili
    @State private var input = ""
    @State private var direct = ""
    @State private var cookie = ""
    @State private var showAdvanced = false
    @State private var toast = ""

    var body: some View {
        NavigationView {
            ZStack {
                LinearGradient(gradient: Gradient(colors: [.aliBlue, .aliBlueDeep, .indigo]),
                               startPoint: .topLeading, endPoint: .bottomTrailing)
                    .ignoresSafeArea()

                ScrollView {
                    VStack(spacing: 18) {
                        header
                        platformPicker
                        inputCard
                        if showAdvanced { advancedCard }
                        startButton
                        recordingSection
                        historySection
                        filesSection
                    }
                    .padding()
                }
            }
            .navigationTitle("Gstar录屏")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button {
                        withAnimation { showAdvanced.toggle() }
                    } label: {
                        Image(systemName: "gearshape.fill").foregroundColor(.white)
                    }
                }
            }
            .overlay(alignment: .bottom) {
                if !toast.isEmpty {
                    Text(toast)
                        .font(.subheadline)
                        .padding(.horizontal, 16).padding(.vertical, 10)
                        .background(Color.black.opacity(0.75))
                        .foregroundColor(.white)
                        .cornerRadius(20)
                        .padding(.bottom, 24)
                        .transition(.opacity)
                }
            }
        }
    }

    // MARK: 头部

    private var header: some View {
        VStack(spacing: 6) {
            HStack {
                Image(systemName: "record.circle.fill")
                    .font(.system(size: 34))
                    .foregroundColor(.white)
                VStack(alignment: .leading) {
                    Text("Gstar录屏").font(.title2.bold()).foregroundColor(.white)
                    Text("五平台直播录制 · V1.0.0").font(.caption).foregroundColor(.white.opacity(0.8))
                }
                Spacer()
            }
        }
        .padding(.vertical, 4)
    }

    // MARK: 平台选择

    private var platformPicker: some View {
        glassCard {
            VStack(alignment: .leading, spacing: 10) {
                Text("选择平台").font(.headline).foregroundColor(.white)
                LazyVGrid(columns: [GridItem(.adaptive(minimum: 70))], spacing: 10) {
                    ForEach(Platform.allCases) { p in
                        Button {
                            platform = p
                        } label: {
                            Text(p.name)
                                .font(.subheadline.weight(.semibold))
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 10)
                                .background(platform == p ? Color.white : Color.white.opacity(0.12))
                                .foregroundColor(platform == p ? .aliBlue : .white)
                                .cornerRadius(12)
                        }
                    }
                }
            }
        }
    }

    // MARK: 输入区

    private var inputCard: some View {
        glassCard {
            VStack(alignment: .leading, spacing: 12) {
                TextField("房间号 / 直播间链接（B站·快手·虎牙自动取流）",
                          text: $input)
                    .textFieldStyle(.plain)
                    .padding(12)
                    .background(Color.white.opacity(0.14))
                    .cornerRadius(10)
                    .foregroundColor(.white)
                    .autocapitalization(.none)
                    .disableAutocorrection(true)

                TextField("流地址直录（抖音/斗鱼：粘贴 .flv / .m3u8）",
                          text: $direct)
                    .textFieldStyle(.plain)
                    .padding(12)
                    .background(Color.white.opacity(0.14))
                    .cornerRadius(10)
                    .foregroundColor(.white)
                    .autocapitalization(.none)
                    .disableAutocorrection(true)
            }
        }
    }

    // MARK: 高级设置

    private var advancedCard: some View {
        glassCard {
            VStack(alignment: .leading, spacing: 10) {
                Text("Cookie（可选，B站高画质需登录态）")
                    .font(.subheadline).foregroundColor(.white.opacity(0.9))
                TextEditor(text: $cookie)
                    .frame(height: 70)
                    .padding(8)
                    .background(Color.white.opacity(0.14))
                    .cornerRadius(10)
                    .foregroundColor(.white)
                    .autocapitalization(.none)
                    .disableAutocorrection(true)
            }
        }
    }

    // MARK: 开始按钮

    private var startButton: some View {
        Button {
            Task { await startRecording() }
        } label: {
            HStack {
                Image(systemName: "record.circle")
                Text("开始录制").font(.headline)
            }
            .frame(maxWidth: .infinity)
            .padding(.vertical, 16)
            .background(Color.white)
            .foregroundColor(.aliBlue)
            .cornerRadius(16)
            .shadow(color: .black.opacity(0.15), radius: 8, x: 0, y: 4)
        }
    }

    // MARK: 录制中列表

    @ViewBuilder
    private var recordingSection: some View {
        if !store.recorders.isEmpty {
            VStack(alignment: .leading, spacing: 12) {
                Text("录制中（\(store.recorders.count)）").font(.headline).foregroundColor(.white)
                ForEach(store.recorders) { r in
                    RecorderRow(recorder: r) {
                        store.removeRecorder(r)
                    }
                }
            }
        }
    }

    // MARK: 历史记录

    @ViewBuilder
    private var historySection: some View {
        if !store.history.isEmpty {
            glassCard {
                VStack(alignment: .leading, spacing: 10) {
                    Text("历史主播").font(.headline).foregroundColor(.white)
                    ForEach(store.history) { item in
                        HStack {
                            Button {
                                input = item.input
                                platform = Platform(rawValue: item.platform) ?? .bili
                            } label: {
                                VStack(alignment: .leading) {
                                    Text(item.label).foregroundColor(.white).font(.subheadline)
                                    Text(item.input).foregroundColor(.white.opacity(0.6)).font(.caption)
                                }
                            }
                            Spacer()
                            Button {
                                store.removeHistory(item)
                            } label: {
                                Image(systemName: "xmark.circle.fill").foregroundColor(.white.opacity(0.7))
                            }
                        }
                        Divider().background(Color.white.opacity(0.2))
                    }
                }
            }
        }
    }

    // MARK: 文件列表

    @ViewBuilder
    private var filesSection: some View {
        glassCard {
            VStack(alignment: .leading, spacing: 10) {
                HStack {
                    Text("录制文件").font(.headline).foregroundColor(.white)
                    Spacer()
                    Button {
                        store.refreshFiles()
                    } label: {
                        Image(systemName: "arrow.clockwise").foregroundColor(.white)
                    }
                }
                if store.files.isEmpty {
                    Text("暂无文件").font(.caption).foregroundColor(.white.opacity(0.7))
                } else {
                    ForEach(store.files.prefix(20)) { f in
                        HStack {
                            Image(systemName: "film").foregroundColor(.white.opacity(0.8))
                            VStack(alignment: .leading) {
                                Text(f.name).font(.caption).foregroundColor(.white).lineLimit(1)
                                Text(FileManager.humanSize(f.size)).font(.caption2).foregroundColor(.white.opacity(0.6))
                            }
                            Spacer()
                            Button {
                                share(file: f)
                            } label: {
                                Image(systemName: "square.and.arrow.up").foregroundColor(.white)
                            }
                        }
                    }
                }
            }
        }
    }

    // MARK: - 逻辑

    private func startRecording() async {
        do {
            let room = try await LivePlatforms.resolve(platform: platform, input: input,
                                                       direct: direct, cookie: cookie)
            let rec = Recorder()
            store.addRecorder(rec)
            store.addHistory(HistoryItem(platform: platform.rawValue,
                                         input: input.isEmpty ? direct : input,
                                         label: room.label))
            showToast("已开始：\(room.label)")
            await rec.start(room: room)
            store.refreshFiles()
        } catch {
            showToast(error.localizedDescription)
        }
    }

    private func share(file: OutputFile) {
        // 通过系统分享面板导出（可存到「文件」App 或第三方播放器）
        let activity = UIActivityViewController(activityItems: [file.url], applicationActivities: nil)
        if let scene = UIApplication.shared.connectedScenes.first as? UIWindowScene,
           let root = scene.windows.first?.rootViewController {
            root.present(activity, animated: true)
        }
    }

    private func showToast(_ msg: String) {
        withAnimation { toast = msg }
        DispatchQueue.main.asyncAfter(deadline: .now() + 2.5) {
            withAnimation { toast = "" }
        }
    }
}

// MARK: - 玻璃卡片

struct GlassCard<Content: View>: View {
    @ViewBuilder let content: Content
    var body: some View {
        content
            .padding(16)
            .background(.ultraThinMaterial)
            .background(Color.white.opacity(0.08))
            .cornerRadius(18)
            .overlay(RoundedRectangle(cornerRadius: 18)
                        .stroke(Color.white.opacity(0.25), lineWidth: 1))
    }
}

extension View {
    func glassCard<Content: View>(@ViewBuilder _ content: () -> Content) -> some View {
        GlassCard(content: content)
    }
}

// MARK: - 录制行

struct RecorderRow: View {
    @ObservedObject var recorder: Recorder
    let onStop: () -> Void

    var body: some View {
        glassCard {
            VStack(alignment: .leading, spacing: 8) {
                HStack {
                    Text(recorder.snapshot.label).font(.subheadline.bold()).foregroundColor(.white)
                    Spacer()
                    statusBadge(recorder.snapshot.phase)
                }
                Text("\(recorder.snapshot.message) · \(recorder.snapshot.durationSec)s · "
                     + FileManager.humanSize(recorder.snapshot.bytes))
                    .font(.caption).foregroundColor(.white.opacity(0.85))
                HStack {
                    ProgressView(value: Float(recorder.snapshot.durationSec), total: 3600)
                        .tint(.white)
                    Button("停止") { onStop() }
                        .font(.caption.weight(.semibold))
                        .padding(.horizontal, 12).padding(.vertical, 6)
                        .background(Color.red.opacity(0.85))
                        .foregroundColor(.white)
                        .cornerRadius(10)
                }
            }
        }
    }

    @ViewBuilder
    private func statusBadge(_ phase: RecordPhase) -> some View {
        let color: Color = {
            switch phase {
            case .recording: return .green
            case .error: return .red
            case .done: return .blue
            default: return .orange
            }
        }()
        Text(phase.rawValue).font(.caption2.weight(.semibold))
            .padding(.horizontal, 8).padding(.vertical, 4)
            .background(color).foregroundColor(.white).cornerRadius(8)
    }
}
