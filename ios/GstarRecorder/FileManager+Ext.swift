import Foundation

extension FileManager {
    /// App 沙盒 Documents 目录（用户可在「文件」App 中访问）
    static var documentsDir: URL {
        let urls = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)
        return urls.first ?? URL(fileURLWithPath: NSTemporaryDirectory())
    }

    /// 录制文件根目录，不存在则创建
    static var recordsDir: URL {
        let dir = documentsDir.appendingPathComponent("GstarRecordings", isDirectory: true)
        if !FileManager.default.fileExists(atPath: dir.path) {
            try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        }
        return dir
    }

    /// 生成不重复的输出文件名
    static func uniqueFileURL(name: String, ext: String, in dir: URL = recordsDir) -> URL {
        let base = name.isEmpty ? "录制" : name
        let formatter = DateFormatter()
        formatter.dateFormat = "yyyyMMdd_HHmmss"
        let stamp = formatter.string(from: Date())
        var candidate = dir.appendingPathComponent("\(base)_\(stamp).\(ext)")
        var idx = 1
        while FileManager.default.fileExists(atPath: candidate.path) {
            candidate = dir.appendingPathComponent("\(base)_\(stamp)_\(idx).\(ext)")
            idx += 1
        }
        return candidate
    }

    /// 列出所有录制文件，按创建时间倒序
    static func listRecordings() -> [OutputFile] {
        let dir = recordsDir
        guard let entries = try? FileManager.default.contentsOfDirectory(at: dir,
                includingPropertiesForKeys: [.creationDateKey, .fileSizeKey],
                options: [.skipsHiddenFiles]) else { return [] }
        let allowed = Set(["flv", "ts", "mp4", "m3u8"])
        var result: [OutputFile] = []
        for url in entries {
            let ext = url.pathExtension.lowercased()
            guard allowed.contains(ext) else { continue }
            let attrs = try? FileManager.default.attributesOfItem(atPath: url.path)
            let size = (attrs?[.size] as? NSNumber)?.int64Value ?? 0
            let date = (attrs?[.creationDate] as? Date) ?? Date.distantPast
            result.append(OutputFile(id: url.path, url: url, name: url.lastPathComponent,
                                     size: size, createdAt: date))
        }
        return result.sorted { $0.createdAt > $1.createdAt }
    }

    /// 人类可读文件大小
    static func humanSize(_ bytes: Int64) -> String {
        if bytes < 1024 { return "\(bytes) B" }
        if bytes < 1024 * 1024 { return String(format: "%.1f KB", Double(bytes) / 1024) }
        if bytes < 1024 * 1024 * 1024 { return String(format: "%.1f MB", Double(bytes) / (1024 * 1024)) }
        return String(format: "%.2f GB", Double(bytes) / (1024 * 1024 * 1024))
    }
}

// MARK: - 历史记录持久化

enum HistoryStore {
    private static let key = "gstar.history.v1"
    private static let defaults = UserDefaults.standard

    static func load() -> [HistoryItem] {
        guard let data = defaults.data(forKey: key),
              let arr = try? JSONDecoder().decode([HistoryItem].self, from: data) else { return [] }
        return arr
    }

    static func add(_ item: HistoryItem) {
        var arr = load().filter { !($0.platform == item.platform && $0.input == item.input) }
        arr.insert(item, at: 0)
        if arr.count > 100 { arr = Array(arr.prefix(100)) }
        if let data = try? JSONEncoder().encode(arr) { defaults.set(data, forKey: key) }
    }

    static func remove(_ item: HistoryItem) {
        var arr = load().filter { $0.id != item.id }
        if let data = try? JSONEncoder().encode(arr) { defaults.set(data, forKey: key) }
    }
}
