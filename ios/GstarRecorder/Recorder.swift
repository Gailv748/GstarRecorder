import Foundation
import Combine

/// 录制会话：一个直播间对应一个 Recorder 实例，支持多房间并发。
/// iOS 前台可用；切后台后系统可能暂停拉流（见 README 限制说明）。
final class Recorder: ObservableObject, Identifiable {

    let id = UUID().uuidString
    @Published var snapshot = RecordSnapshot()

    private var session: URLSession?
    private var task: URLSessionDataTask?
    private var fileHandle: FileHandle?
    private var cancelFlag = false
    private var currentURL: URL?
    private var room: RoomInfo?
    private var rawFile: URL?
    private var startedAt: Date = Date()
    private var lastDataAt: Date = Date()
    private var failCount = 0
    private var endVotes = 0
    private var autoEnded = false
    private var wroteAny = false
    private var urlsQueue: [String] = []
    private var referer = ""
    private var ua = ""
    private var cookie = ""
    private let ioQueue = DispatchQueue(label: "com.gstar.io.\(UUID().uuidString)")

    // MARK: - 开始录制

    func start(room: RoomInfo) async {
        cancelFlag = false
        autoEnded = false
        wroteAny = false
        failCount = 0
        endVotes = 0
        self.room = room
        self.referer = room.stream.referer
        self.ua = room.stream.ua.isEmpty ? HTTPClient.desktopUA : room.stream.ua
        self.cookie = room.stream.cookie
        self.urlsQueue = room.stream.urls
        startedAt = Date()
        lastDataAt = Date()

        update { s in
            s.phase = .resolving
            s.message = "准备录制"
            s.label = room.label
            s.quality = room.stream.quality
        }

        while !cancelFlag && !urlsQueue.isEmpty {
            let urlStr = urlsQueue.removeFirst()
            currentURL = URL(string: urlStr)
            let ok = await pump(urlStr)
            if cancelFlag { break }
            if ok {
                wroteAny = true
                break
            }
            failCount += 1
            update { s in
                s.phase = .reconnecting
                s.reconnects += 1
                s.message = "续流中（第 \(self.failCount) 次）"
            }
            // 检测直播是否结束
            if await shouldAutoStop() { break }
            await pause(ms: min(1500 + failCount * 1500, 12000))
        }

        if cancelFlag {
            finish(cancelled: true)
            return
        }

        // 关闭文件 → 无损转 MP4
        closeFile()
        guard let raw = rawFile, wroteAny else {
            update { s in s.phase = .error; s.message = "未获取到任何数据，录制取消" }
            cleanupRaw()
            return
        }

        update { s in s.phase = .finishing; s.message = "正在生成 MP4" }
        let baseName = room.label
        let mp4URL = FileManager.uniqueFileURL(name: baseName, ext: "mp4")
        do {
            try await convertToMP4(from: raw, to: mp4URL, kind: room.stream.kind)
            try? FileManager.default.removeItem(at: raw)
            update { s in
                s.phase = .done
                s.durationSec = Int(Date().timeIntervalSince(startedAt))
                s.message = autoEnded ? "直播已结束 · 自动保存" : "录制完成"
                s.lastFilePath = mp4URL.path
            }
        } catch {
            // 转封装失败时保留原始码流，不丢数据
            let rawFinal = FileManager.uniqueFileURL(name: baseName, ext: room.stream.kind)
            try? FileManager.default.moveItem(at: raw, to: rawFinal)
            update { s in
                s.phase = .done
                s.message = "已保存原始码流（MP4 转换失败：\(error.localizedDescription)）"
                s.lastFilePath = rawFinal.path
            }
        }
    }

    /// 拉一条流直到断开/结束。返回是否收到过数据。
    private func pump(_ urlString: String) async -> Bool {
        guard let url = URL(string: urlString) else { return false }
        // 创建原始文件
        let ext = room?.stream.kind ?? "flv"
        let raw = FileManager.uniqueFileURL(name: (room?.label ?? "录制") + "_raw", ext: ext)
        rawFile = raw
        FileManager.default.createFile(atPath: raw.path, contents: nil)
        do {
            fileHandle = try FileHandle(forWritingTo: raw)
        } catch {
            return false
        }

        let cfg = URLSessionConfiguration.default
        cfg.timeoutIntervalForRequest = 15
        cfg.timeoutIntervalForResource = 86400
        cfg.urlCache = nil
        cfg.requestCachePolicy = .reloadIgnoringLocalAndRemoteCacheData
        let session = URLSession(configuration: cfg)
        self.session = session

        var req = URLRequest(url: url)
        req.setValue(ua, forHTTPHeaderField: "User-Agent")
        req.setValue("*/*", forHTTPHeaderField: "Accept")
        if !referer.isEmpty { req.setValue(referer, forHTTPHeaderField: "Referer") }
        if !cookie.isEmpty { req.setValue(cookie, forHTTPHeaderField: "Cookie") }

        return await withCheckedContinuation { (cont: CheckedContinuation<Bool, Never>) in
            let task = session.dataTask(with: req) { [weak self] data, resp, error in
                guard let self = self else { cont.resume(returning: false); return }
                if let http = resp as? HTTPURLResponse, !(200...299).contains(http.statusCode) {
                    cont.resume(returning: self.wroteAny)
                    return
                }
                if let d = data, !d.isEmpty {
                    self.ioQueue.sync {
                        self.fileHandle?.write(d)
                    }
                    self.wroteAny = true
                    self.lastDataAt = Date()
                    self.update { s in
                        s.bytes += Int64(d.count)
                        s.phase = .recording
                        s.message = "录制中"
                        s.durationSec = Int(Date().timeIntervalSince(self.startedAt))
                    }
                }
                cont.resume(returning: self.wroteAny)
            }
            self.task = task
            task.resume()
        }
    }

    /// 判定直播是否结束：优先查平台状态；无法查时用「长时间无新数据」保守判定。
    private func shouldAutoStop() async -> Bool {
        if let r = room {
            let (live, known) = await LivePlatformsStatus.query(r)
            if known {
                if !live {
                    endVotes += 1
                    if endVotes >= 2 {
                        autoEnded = true
                        return true
                    }
                } else {
                    endVotes = 0
                }
                return false
            }
        }
        // 兜底：录到过数据但 60 秒无新增
        let idle = Date().timeIntervalSince(lastDataAt)
        if wroteAny && idle > 60 {
            autoEnded = true
            return true
        }
        return false
    }

    // MARK: - 停止 / 转封装

    func stop() {
        cancelFlag = true
        task?.cancel()
        session?.invalidateAndCancel()
        closeFile()
    }

    private func closeFile() {
        ioQueue.sync {
            fileHandle?.synchronizeFile()
            try? fileHandle?.close()
            fileHandle = nil
        }
    }

    private func convertToMP4(from src: URL, to dst: URL, kind: String) async throws {
        try await withCheckedThrowingContinuation { (cont: CheckedContinuation<Void, Error>) in
            DispatchQueue.global(qos: .userInitiated).async {
                do {
                    let input = try FileHandle(forReadingFrom: src)
                    let data = input.readDataToEndOfFile()
                    try? input.close()
                    let out = try FileHandle(forWritingTo: dst)
                    defer { try? out.close() }
                    let wallMs = Int64(Date().timeIntervalSince(self.startedAt) * 1000)
                    if kind == "hls" {
                        _ = try TSRemuxer.remux(data: data, out: out, wallMs: wallMs)
                    } else {
                        _ = try FLVRemuxer.remux(data: data, out: out, wallMs: wallMs)
                    }
                    cont.resume()
                } catch {
                    cont.resume(throwing: error)
                }
            }
        }
    }

    private func finish(cancelled: Bool) {
        closeFile()
        cleanupRaw()
        update { s in
            s.phase = cancelled ? .idle : .done
            s.message = cancelled ? "已停止" : "录制结束"
        }
    }

    private func cleanupRaw() {
        if let raw = rawFile { try? FileManager.default.removeItem(at: raw) }
        rawFile = nil
    }

    private func update(_ block: (inout RecordSnapshot) -> Void) {
        DispatchQueue.main.async { block(&self.snapshot) }
    }

    private func pause(ms: Int) async {
        let n = UInt64(ms) * 1_000_000
        try? await Task.sleep(nanoseconds: n)
    }
}

// MARK: - 直播状态查询

enum LivePlatformsStatus {
    /// 返回 (是否开播, 是否可可靠查询)
    static func query(_ room: RoomInfo) async -> (Bool, Bool) {
        // 粘贴流地址直录无房间上下文
        if LivePlatforms.isStreamURL(room.room) { return (false, false) }
        switch room.platform {
        case .bili:
            let rid = LivePlatforms.roomID(room.room)
            if rid.isEmpty { return (false, false) }
            if let o = try? await HTTPClient.jsonData(
                    "https://api.live.bilibili.com/room/v1/Room/room_init?id=" + rid,
                    referer: "https://live.bilibili.com/"),
               (o["code"] as? NSNumber)?.intValue == 0,
               let d = o["data"] as? [String: Any] {
                return ((d["live_status"] as? NSNumber)?.intValue == 1, true)
            }
        case .douyu:
            let rid = LivePlatforms.roomID(room.room)
            if rid.isEmpty { return (false, false) }
            if let o = try? await HTTPClient.jsonData(
                    "https://open.douyucdn.cn/api/RoomApi/room/" + rid,
                    referer: "https://www.douyu.com/"),
               (o["error"] as? NSNumber)?.intValue == 0,
               let d = o["data"] as? [String: Any] {
                return ((d["room_status"] as? String) == "1", true)
            }
        case .huya:
            let rid = LivePlatforms.roomID(room.room)
            if rid.isEmpty { return (false, false) }
            if let s = try? await HTTPClient.getText("https://m.huya.com/" + rid,
                    referer: "https://www.huya.com/", ua: HTTPClient.mobileUA) {
                let u = LivePlatforms.unescape(s)
                return (u.contains("\"sStreamName\":\"") || u.contains("\"liveLineUrl\":\""), true)
            }
        case .kuaishou:
            if room.room.isEmpty { return (false, false) }
            if let s = try? await HTTPClient.getText(
                    "https://live.kuaishou.com/u/" + room.room,
                    referer: "https://live.kuaishou.com/") {
                let u = LivePlatforms.unescape(s)
                return (!LivePlatforms.matches(u, pattern: "\\.flv").isEmpty, true)
            }
        case .douyin:
            return (false, false)   // a_bogus 签名，无法查询
        }
        return (false, false)
    }
}
