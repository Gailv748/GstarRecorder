import Foundation

/// 单条流的 HTTP 拉流下载器：用 URLSessionDataTask 逐块写入文件，
/// 记录最后数据到达时间，供上层判定「直播结束 / 断流」。
final class StreamDownloader: NSObject, URLSessionDataDelegate {

    private var session: URLSession!
    private var task: URLSessionDataTask?
    private var fileHandle: FileHandle?
    private let targetURL: URL
    private let referer: String
    private let ua: String
    private let cookie: String

    /// 写入字节数
    private(set) var bytesWritten: Int64 = 0
    /// 最后一次收到数据的绝对时间
    private(set) var lastDataAt: Date = Date()
    /// 本轮是否收到过数据
    private(set) var receivedAny: Bool = false

    private var completion: ((Bool, Error?) -> Void)?
    private var cancelled = false
    private let queue = DispatchQueue(label: "com.gstar.stream.\(UUID().uuidString)")

    init(targetURL: URL, referer: String, ua: String, cookie: String) {
        self.targetURL = targetURL
        self.referer = referer
        self.ua = ua
        self.cookie = cookie
        super.init()
    }

    /// 开始拉流。completion 在流结束/出错/取消时回调一次（success 表示收到过数据）。
    func start(completion: @escaping (Bool, Error?) -> Void) {
        self.completion = completion
        self.cancelled = false
        self.bytesWritten = 0
        self.receivedAny = false
        self.lastDataAt = Date()

        FileManager.default.createFile(atPath: targetURL.path, contents: nil)
        do {
            fileHandle = try FileHandle(forWritingTo: targetURL)
        } catch {
            finish(success: false, error: error)
            return
        }

        let cfg = URLSessionConfiguration.default
        cfg.timeoutIntervalForRequest = 15
        cfg.timeoutIntervalForResource = 86400   // 长流不主动超时
        cfg.urlCache = nil
        cfg.requestCachePolicy = .reloadIgnoringLocalAndRemoteCacheData
        session = URLSession(configuration: cfg, delegate: self, delegateQueue: nil)

        guard let url = URL(string: currentURLString) else {
            finish(success: false, error: AppError.badURL(currentURLString))
            return
        }
        var req = URLRequest(url: url)
        req.setValue(ua, forHTTPHeaderField: "User-Agent")
        req.setValue("*/*", forHTTPHeaderField: "Accept")
        if !referer.isEmpty { req.setValue(referer, forHTTPHeaderField: "Referer") }
        if !cookie.isEmpty { req.setValue(cookie, forHTTPHeaderField: "Cookie") }

        task = session.dataTask(with: req)
        task?.resume()
    }

    private var currentURLString: String = ""
    func setURL(_ s: String) { currentURLString = s }

    func cancel() {
        cancelled = true
        task?.cancel()
        session?.invalidateAndCancel()
        closeFile()
    }

    // MARK: - URLSessionDataDelegate

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask,
                    didReceive response: URLResponse,
                    completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        if let http = response as? HTTPURLResponse, !(200...299).contains(http.statusCode) {
            completionHandler(.cancel)
            finish(success: false, error: AppError.http(http.statusCode))
            return
        }
        completionHandler(.allow)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard !cancelled else { return }
        receivedAny = true
        lastDataAt = Date()
        bytesWritten += Int64(data.count)
        queue.async { [weak self] in
            guard let self = self, let fh = self.fileHandle else { return }
            fh.write(data)
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        queue.sync { self.closeFile() }
        if cancelled { return }
        if let e = error {
            finish(success: receivedAny, error: e)
        } else {
            finish(success: receivedAny, error: nil)
        }
    }

    // MARK: - 内部

    private func closeFile() {
        fileHandle?.synchronizeFile()
        try? fileHandle?.close()
        fileHandle = nil
    }

    private func finish(success: Bool, error: Error?) {
        session?.finishTasksAndInvalidate()
        let cb = completion
        completion = nil
        cb?(success, error)
    }
}
