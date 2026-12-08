import Foundation

// MARK: - 平台

enum Platform: String, CaseIterable, Identifiable {
    case bili
    case douyin
    case kuaishou
    case douyu
    case huya

    var id: String { rawValue }

    var name: String {
        switch self {
        case .bili:     return "B站"
        case .douyin:   return "抖音"
        case .kuaishou: return "快手"
        case .douyu:    return "斗鱼"
        case .huya:     return "虎牙"
        }
    }

    var referer: String {
        switch self {
        case .bili:     return "https://live.bilibili.com/"
        case .douyin:   return "https://live.douyin.com/"
        case .kuaishou: return "https://live.kuaishou.com/"
        case .douyu:    return "https://www.douyu.com/"
        case .huya:     return "https://www.huya.com/"
        }
    }
}

// MARK: - 流信息

struct StreamInfo {
    var urls: [String] = []
    var kind: String = "flv"      // flv | hls
    var quality: String = ""
    var codec: String = "avc"
    var referer: String = ""
    var cookie: String = ""
    var ua: String = ""

    var isEmpty: Bool { urls.isEmpty }
}

// MARK: - 直播间信息

struct RoomInfo {
    var platform: Platform
    var room: String = ""
    var uname: String = ""
    var title: String = ""
    var live: Bool = false
    var quality: String = ""
    var note: String = ""
    var stream: StreamInfo = StreamInfo()

    /// 文件 / 通知优先使用的名字：UP 主 > 房间号后缀 > 平台名
    var label: String {
        if !uname.isEmpty { return sanitizeFileName(uname) }
        if !room.isEmpty {
            if room.hasPrefix("http"), let u = URL(string: room) {
                var seg = u.path.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
                if let i = seg.lastIndex(of: "/") { seg = String(seg[seg.index(after: i)...]) }
                if !seg.isEmpty && seg.count < 24 {
                    return sanitizeFileName(platform.name + "·" + seg)
                }
            }
            return sanitizeFileName("房间" + room)
        }
        return platform.name
    }

    private func sanitizeFileName(_ s: String) -> String {
        let illegal = CharacterSet(charactersIn: "/\\:*?\"<>|\n\r\t")
        let cleaned = s.components(separatedBy: illegal).joined(separator: "_")
        return cleaned.trimmingCharacters(in: .whitespacesAndNewlines)
    }
}

// MARK: - 录制状态

enum RecordPhase: String {
    case idle        = "就绪"
    case resolving   = "解析中"
    case recording   = "录制中"
    case reconnecting = "续流中"
    case finishing   = "转封装中"
    case done        = "已完成"
    case error       = "出错"
}

struct RecordSnapshot {
    var phase: RecordPhase = .idle
    var message: String = ""
    var bytes: Int64 = 0
    var durationSec: Int = 0
    var reconnects: Int = 0
    var label: String = ""
    var quality: String = ""
    var lastFilePath: String = ""
}

// MARK: - 历史记录

struct HistoryItem: Identifiable, Codable, Equatable {
    let id: String
    let platform: String
    let input: String
    let label: String
    let createdAt: Double

    init(platform: String, input: String, label: String, createdAt: Double = Date().timeIntervalSince1970) {
        self.id = "\(platform)|\(input)|\(Int(createdAt * 1000))"
        self.platform = platform
        self.input = input
        self.label = label
        self.createdAt = createdAt
    }
}

// MARK: - 输出文件

struct OutputFile: Identifiable, Equatable {
    let id: String
    let url: URL
    let name: String
    let size: Int64
    let createdAt: Date
}
