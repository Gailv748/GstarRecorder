import Foundation

/// 轻量 HTTP 客户端：统一 UA / Referer / Cookie，限制响应体大小，支持 async/await。
enum HTTPClient {
    static let desktopUA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
    static let mobileUA  = "Mozilla/5.0 (iPhone; CPU iPhone OS 16_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/16.0 Mobile/15E148 Safari/604.1"

    private static let maxBody = 8 * 1024 * 1024

    static func getText(_ urlString: String,
                        referer: String = "",
                        cookie: String = "",
                        ua: String = desktopUA,
                        timeout: TimeInterval = 20) async throws -> String {
        let data = try await getData(urlString, referer: referer, cookie: cookie, ua: ua, timeout: timeout)
        return String(data: data, encoding: .utf8)
            ?? String(decoding: data, as: UTF8.self)
    }

    static func getData(_ urlString: String,
                        referer: String = "",
                        cookie: String = "",
                        ua: String = desktopUA,
                        timeout: TimeInterval = 20) async throws -> Data {
        guard let url = URL(string: urlString) else { throw AppError.badURL(urlString) }
        var req = URLRequest(url: url)
        req.httpMethod = "GET"
        req.setValue(ua, forHTTPHeaderField: "User-Agent")
        req.setValue("*/*", forHTTPHeaderField: "Accept")
        req.setValue("zh-CN,zh;q=0.9", forHTTPHeaderField: "Accept-Language")
        if !referer.isEmpty { req.setValue(referer, forHTTPHeaderField: "Referer") }
        if !cookie.isEmpty { req.setValue(cookie, forHTTPHeaderField: "Cookie") }
        req.timeoutInterval = timeout

        let session = URLSession(configuration: .ephemeral)
        defer { session.finishTasksAndInvalidate() }
        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse else { throw AppError.http(-1) }
        guard (200...299).contains(http.statusCode) else { throw AppError.http(http.statusCode) }
        // 防御性截断：页面接口不应返回超大响应
        if data.count > maxBody { return data.prefix(maxBody) }
        return data
    }

    static func postForm(_ urlString: String,
                         body: String,
                         referer: String = "",
                         cookie: String = "",
                         ua: String = desktopUA) async throws -> String {
        guard let url = URL(string: urlString) else { throw AppError.badURL(urlString) }
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue(ua, forHTTPHeaderField: "User-Agent")
        req.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
        if !referer.isEmpty { req.setValue(referer, forHTTPHeaderField: "Referer") }
        if !cookie.isEmpty { req.setValue(cookie, forHTTPHeaderField: "Cookie") }
        req.httpBody = body.data(using: .utf8)
        req.timeoutInterval = 20

        let session = URLSession(configuration: .ephemeral)
        defer { session.finishTasksAndInvalidate() }
        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse else { throw AppError.http(-1) }
        guard (200...299).contains(http.statusCode) else { throw AppError.http(http.statusCode) }
        return String(decoding: data.prefix(maxBody), as: UTF8.self)
    }
}

// MARK: - JSON 便捷解析

extension HTTPClient {
    static func jsonData(_ urlString: String, referer: String = "", cookie: String = "") async throws -> [String: Any] {
        let text = try await getText(urlString, referer: referer, cookie: cookie)
        guard let d = text.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: d) as? [String: Any] else {
            throw AppError.json
        }
        return obj
    }
}

// MARK: - 错误

enum AppError: LocalizedError {
    case badURL(String)
    case http(Int)
    case json
    case message(String)

    var errorDescription: String? {
        switch self {
        case .badURL(let s): return "非法地址：\(s)"
        case .http(let c):   return "HTTP \(c)"
        case .json:          return "数据解析失败"
        case .message(let m): return m
        }
    }
}
