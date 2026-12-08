import Foundation

/// 五平台统一取流解析：B站 / 抖音 / 快手 / 斗鱼 / 虎牙。
/// 能自动解析的走官方/网页接口；抖音与斗鱼因浏览器签名校验，
/// 采用「粘贴 FLV / m3u8 流地址直录」兜底，拿到的仍是主播推流原画质。
enum LivePlatforms {

    // MARK: - 工具

    /// 从任意文本里提取第一个房间号（3-12 位数字）
    static func roomID(_ input: String) -> String {
        let pattern = "\\d{3,12}"
        let re = try? NSRegularExpression(pattern: pattern)
        let range = NSRange(input.startIndex..., in: input)
        if let m = re?.firstMatch(in: input, range: range),
           let r = Range(m.range, in: input) {
            return String(input[r])
        }
        return ""
    }

    static func isStreamURL(_ s: String) -> Bool {
        let t = s.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard t.hasPrefix("http://") || t.hasPrefix("https://") else { return false }
        return t.contains(".flv") || t.contains(".m3u8") ||
               t.contains("pull.yximgs.com") || t.contains("flv.huya.com") ||
               t.contains("hls.huya.com") || t.contains("/live/")
    }

    static func streamKind(_ u: String) -> String {
        u.lowercased().contains(".m3u8") ? "hls" : "flv"
    }

    /// JSON 字符串反转义（含 \uXXXX）
    static func unescape(_ s: String) -> String {
        guard let data = ("\"" + s + "\"").data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data) as? String else {
            return s
        }
        return obj
    }

    /// 从文本中用正则抓取某个 key 对应的字符串值
    static func grabString(_ s: String, key: String) -> String {
        let pattern = "\"" + NSRegularExpression.escapedPattern(for: key) + "\"\\s*:\\s*\"(([^\"\\\\]|\\\\.)*)\""
        guard let re = try? NSRegularExpression(pattern: pattern),
              let m = re.firstMatch(in: s, range: NSRange(s.startIndex..., in: s)),
              let r = Range(m.range(at: 1), in: s) else { return "" }
        return unescape(String(s[r]))
    }

    /// 匹配所有正则捕获组
    static func matches(_ s: String, pattern: String, group: Int = 1) -> [String] {
        guard let re = try? NSRegularExpression(pattern: pattern) else { return [] }
        let results = re.matches(in: s, range: NSRange(s.startIndex..., in: s))
        return results.compactMap { m in
            guard let r = Range(m.range(at: group), in: s) else { return nil }
            return String(s[r])
        }
    }

    static func dedup(_ arr: [String]) -> [String] {
        var seen = Set<String>()
        return arr.filter { seen.insert($0).inserted }
    }

    static func qnDesc(_ qn: Int) -> String {
        if qn >= 10000 { return "原画" }
        if qn >= 400 { return "蓝光" }
        if qn >= 250 { return "超清" }
        if qn >= 150 { return "高清" }
        return "流畅"
    }

    // MARK: - 入口

    static func resolve(platform: Platform, input: String, direct: String,
                        cookie: String, qn: Int = 10000) async throws -> RoomInfo {
        let inText = input.trimmingCharacters(in: .whitespacesAndNewlines)
        let dText = direct.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !inText.isEmpty || !dText.isEmpty else {
            throw AppError.message("请输入房间号 / 直播间链接或粘贴流地址")
        }

        // 流地址直录优先级最高
        if isStreamURL(dText) {
            var r = RoomInfo(platform: platform, room: roomID(inText), live: true)
            var st = StreamInfo(urls: [dText], kind: streamKind(dText),
                                quality: "源流原画", referer: platform.referer,
                                ua: HTTPClient.desktopUA)
            if !cookie.isEmpty { st.cookie = cookie }
            r.stream = st
            r.note = "流地址直录 · 原始画质"
            return r
        }
        if isStreamURL(inText) && dText.isEmpty {
            var r = RoomInfo(platform: platform, live: true)
            r.stream = StreamInfo(urls: [inText], kind: streamKind(inText),
                                  quality: "源流原画", referer: platform.referer,
                                  ua: HTTPClient.desktopUA)
            r.note = "流地址直录 · 原始画质"
            return r
        }

        switch platform {
        case .bili:     return try await resolveBili(inText, cookie: cookie, qn: qn)
        case .kuaishou: return try await resolveKuaishou(inText, cookie: cookie)
        case .huya:     return try await resolveHuya(inText, cookie: cookie)
        case .douyu:    return try await resolveDouyu(inText, cookie: cookie)
        case .douyin:   return try await resolveDouyin(inText)
        }
    }

    // MARK: - B站

    private static func resolveBili(_ input: String, cookie: String, qn: Int) async throws -> RoomInfo {
        let rid = roomID(input)
        guard !rid.isEmpty else { throw AppError.message("请输入 B站 房间号或直播间链接") }
        var r = RoomInfo(platform: .bili, room: rid)
        await fillBiliMeta(&r, rid: rid, cookie: cookie)

        let api = "https://api.live.bilibili.com/xlive/web-room/v2/index/getRoomPlayInfo"
                    + "?room_id=" + rid + "&protocol=0&format=0&codec=0&qn=" + String(qn)
                    + "&platform=web&ptype=8&dolby=5&panorama=1"
        guard let obj = try? await HTTPClient.jsonData(api,
                referer: "https://live.bilibili.com/" + rid, cookie: cookie) else {
            throw AppError.message("B站 取流接口请求失败")
        }
        let code = (obj["code"] as? NSNumber)?.intValue ?? -1
        if code != 0 {
            // 备用旧接口
            let legacyAPI = "https://api.live.bilibili.com/room/v1/Room/playUrl?cid=" + rid
                          + "&qn=" + String(qn) + "&platform=web"
            if let legacy = try? await HTTPClient.jsonData(legacyAPI,
                    referer: "https://live.bilibili.com/", cookie: cookie),
               (legacy["code"] as? NSNumber)?.intValue == 0,
               let data = legacy["data"] as? [String: Any],
               let durl = data["durl"] as? [[String: Any]] {
                let urls = durl.compactMap { $0["url"] as? String }
                if !urls.isEmpty {
                    r.stream = StreamInfo(urls: dedup(urls), kind: "flv", quality: "原画",
                                          referer: "https://live.bilibili.com/", cookie: cookie,
                                          ua: HTTPClient.desktopUA)
                    return r
                }
            }
            throw AppError.message("B站 接口返回 code=\(code)（未开播或需要登录态）")
        }

        var urls: [String] = []
        var actualQn = 0
        if let data = obj["data"] as? [String: Any],
           let playInfo = data["playurl_info"] as? [String: Any],
           let playurl = playInfo["playurl"] as? [String: Any],
           let streams = playurl["stream"] as? [[String: Any]] {
            for st in streams {
                guard let formats = st["format"] as? [[String: Any]] else { continue }
                for f in formats {
                    guard let codecs = f["codec"] as? [[String: Any]] else { continue }
                    for c in codecs {
                        let cname = (c["codec_name"] as? String) ?? ""
                        if !cname.isEmpty && cname.lowercased() != "avc" { continue }
                        let curQn = (c["current_qn"] as? NSNumber)?.intValue ?? 0
                        if curQn > actualQn { actualQn = curQn }
                        let base = (c["base_url"] as? String) ?? ""
                        guard let infos = c["url_info"] as? [[String: Any]] else { continue }
                        for info in infos {
                            let host = (info["host"] as? String) ?? ""
                            let extra = (info["extra"] as? String) ?? ""
                            if host.isEmpty || base.isEmpty { continue }
                            var full = host + base
                            if !extra.isEmpty {
                                if full.hasSuffix("?") || full.hasSuffix("&") { full += extra }
                                else if full.contains("?") { full += "&" + extra }
                                else { full += "?" + extra }
                            }
                            urls.append(full)
                        }
                    }
                }
            }
        }
        guard !urls.isEmpty else {
            throw AppError.message("未获取到 B站 流地址（可能需要登录或当前未开播）")
        }
        let desc = qnDesc(actualQn)
        r.quality = desc
        r.stream = StreamInfo(urls: dedup(urls), kind: "flv",
                              quality: desc + " · qn" + String(actualQn),
                              referer: "https://live.bilibili.com/", cookie: cookie,
                              ua: HTTPClient.desktopUA)
        return r
    }

    private static func fillBiliMeta(_ r: inout RoomInfo, rid: String, cookie: String) async {
        if let initObj = try? await HTTPClient.jsonData(
                "https://api.live.bilibili.com/room/v1/Room/room_init?id=" + rid,
                referer: "https://live.bilibili.com/", cookie: cookie),
           (initObj["code"] as? NSNumber)?.intValue == 0,
           let data = initObj["data"] as? [String: Any] {
            r.live = (data["live_status"] as? NSNumber)?.intValue == 1
            if let roomID = (data["room_id"] as? NSNumber)?.intValue, roomID > 0 {
                r.room = String(roomID)
            }
        }
        if let gi = try? await HTTPClient.jsonData(
                "https://api.live.bilibili.com/room/v1/Room/get_info?room_id=" + r.room,
                referer: "https://live.bilibili.com/", cookie: cookie),
           let data = gi["data"] as? [String: Any] {
            r.title = (data["title"] as? String) ?? ""
        }
        if let an = try? await HTTPClient.jsonData(
                "https://api.live.bilibili.com/live_user/v1/UserInfo/get_anchor_in_room?roomid=" + r.room,
                referer: "https://live.bilibili.com/", cookie: cookie),
           let data = an["data"] as? [String: Any],
           let info = data["info"] as? [String: Any] {
            r.uname = (info["uname"] as? String) ?? ""
        }
    }

    // MARK: - 快手

    private static func kuaishouPageURL(_ input: String) -> String {
        let s = input.trimmingCharacters(in: .whitespacesAndNewlines)
        if s.hasPrefix("http") { return s }
        let id = s.hasPrefix("u/") ? String(s.dropFirst(2)) : s
        if id.isEmpty { return "https://live.kuaishou.com/" }
        return "https://live.kuaishou.com/u/" + id
    }

    private static func ksQualityRank(_ u: String) -> Int {
        let tags = ["Ultra2k", "Ultra", "Fhd", "Hd", "Sd", "Ld"]
        for (i, t) in tags.enumerated() {
            if u.contains(t) { return 10 - i }
        }
        return 0
    }

    private static func resolveKuaishou(_ input: String, cookie: String) async throws -> RoomInfo {
        let page = kuaishouPageURL(input)
        guard let html = try? await HTTPClient.getText(page,
                referer: "https://live.kuaishou.com/", cookie: cookie) else {
            throw AppError.message("快手页面打开失败")
        }
        let s = unescape(html)
        var r = RoomInfo(platform: .kuaishou, room: input, live: true)

        if let t = matches(s, pattern: "<title>([^<]+)</title>").first {
            r.title = t.trimmingCharacters(in: .whitespacesAndNewlines)
        }
        for k in ["userName", "user_name", "authorName", "nickname"] {
            let v = grabString(s, key: k)
            if !v.isEmpty { r.uname = v; break }
        }

        let pattern = "\"url\"\\s*:\\s*\"(https?://[^\"\\\\]+\\.flv[^\"\\\\]*)\""
        let cands = dedup(matches(s, pattern: pattern))
        guard !cands.isEmpty else {
            throw AppError.message("快手未内嵌流地址（直播间可能未开播），请在「流地址直录」粘贴 .flv / .m3u8")
        }
        // 按画质档位排序，主地址 + 最多 2 个备选
        let sorted = cands.sorted { ksQualityRank($0) > ksQualityRank($1) }
        let urls = Array(sorted.prefix(3))
        var q = "原画"
        if urls[0].contains("Ultra2k") { q = "超清 2K+" }
        else if urls[0].contains("Fhd") { q = "蓝光 1080P" }
        r.quality = q
        r.stream = StreamInfo(urls: urls, kind: "flv", quality: q + " · 最高档位",
                              referer: "https://live.kuaishou.com/", cookie: cookie,
                              ua: HTTPClient.desktopUA)
        return r
    }

    // MARK: - 虎牙

    private static func resolveHuya(_ input: String, cookie: String) async throws -> RoomInfo {
        let rid = roomID(input)
        guard !rid.isEmpty else { throw AppError.message("请输入虎牙房间号或直播间链接") }
        guard let html = try? await HTTPClient.getText("https://m.huya.com/" + rid,
                referer: "https://www.huya.com/", cookie: cookie, ua: HTTPClient.mobileUA) else {
            throw AppError.message("虎牙页面打开失败")
        }
        let s = unescape(html)
        var r = RoomInfo(platform: .huya, room: rid)
        r.uname = grabString(s, key: "sNick")
        r.title = grabString(s, key: "sIntroduction")
        if r.title.isEmpty { r.title = grabString(s, key: "sRoomName") }

        let stream = grabString(s, key: "sStreamName")
        let anti = grabString(s, key: "sFlvAntiCode")
        var suffix = grabString(s, key: "sFlvUrlSuffix")
        if suffix.isEmpty { suffix = "flv" }

        // 优先 HTTP-FLV：HLS 调度域名常被网络侧拦截
        var hosts = dedup(matches(s, pattern: "https?://[a-z0-9.\\-]*flv\\.huya\\.com"))
        hosts.sort { a, b in
            let ta = a.contains("tx.flv.huya.com"), tb = b.contains("tx.flv.huya.com")
            return ta && !tb
        }
        var urls: [String] = []
        for h in hosts {
            if stream.isEmpty { break }
            let httpsHost = h.hasPrefix("http://") ? "https://" + h.dropFirst(7) : h
            var u = httpsHost + "/src/" + stream + "." + suffix
            if !anti.isEmpty { u += "?" + anti }
            urls.append(u)
        }

        // 由 liveLineUrl 推导公网 FLV
        var hlsURL: String = ""
        let ll = grabString(s, key: "liveLineUrl")
        if !ll.isEmpty {
            let padded = ll + String(repeating: "=", count: (4 - ll.count % 4) % 4)
            if let raw = Data(base64Encoded: padded),
               var u = String(data: raw, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines) {
                if u.hasPrefix("//") { u = "https:" + u }
                else if u.hasPrefix("http://") { u = "https://" + u.dropFirst(7) }
                if u.hasPrefix("http") {
                    hlsURL = u
                    let flv = u.replacingOccurrences(of: ".hls.huya.com", with: ".flv.huya.com")
                               .replacingOccurrences(of: ".m3u8", with: ".flv")
                    if flv != u { urls.append(flv) }
                }
            }
        }

        urls = dedup(urls)
        var kind = "flv"
        if urls.isEmpty && !hlsURL.isEmpty {
            urls = [hlsURL]
            kind = "hls"
        }
        guard !urls.isEmpty else {
            throw AppError.message("虎牙当前未开播或未返回流地址，可在「流地址直录」粘贴 .flv / .m3u8")
        }
        r.live = true
        var q = grabString(s, key: "sDisplayName")
        if q.isEmpty { q = "原画" }
        r.quality = q + " · 最高档位"
        r.stream = StreamInfo(urls: urls, kind: kind, quality: r.quality,
                              referer: "https://www.huya.com/", cookie: cookie,
                              ua: HTTPClient.mobileUA)
        return r
    }

    // MARK: - 斗鱼（需粘贴流地址）

    private static func resolveDouyu(_ input: String, cookie: String) async throws -> RoomInfo {
        let rid = roomID(input)
        var r = RoomInfo(platform: .douyu, room: rid)
        if !rid.isEmpty {
            if let obj = try? await HTTPClient.jsonData(
                    "https://open.douyucdn.cn/api/RoomApi/room/" + rid,
                    referer: "https://www.douyu.com/"),
               (obj["error"] as? NSNumber)?.intValue == 0,
               let data = obj["data"] as? [String: Any] {
                r.uname = (data["owner_name"] as? String) ?? ""
                r.title = (data["room_name"] as? String) ?? ""
                r.live = (data["room_status"] as? String) == "1"
            }
        }
        r.note = "斗鱼有浏览器签名校验，请在「流地址直录」粘贴浏览器 F12 复制的 .flv / .m3u8 地址（原画质）"
        throw AppError.message("斗鱼需粘贴流地址直录：浏览器 F12 → Network → 过滤 flv/m3u8 → 复制地址")
    }

    // MARK: - 抖音（需粘贴流地址）

    private static func resolveDouyin(_ input: String) async throws -> RoomInfo {
        var r = RoomInfo(platform: .douyin, room: roomID(input), live: true)
        r.note = "抖音有 a_bogus 签名校验，请在「流地址直录」粘贴浏览器 F12 复制的 .flv / .m3u8 地址（原画质）"
        throw AppError.message("抖音需粘贴流地址直录：浏览器 F12 → Network → 过滤 flv/m3u8 → 复制地址")
    }

    // MARK: - HLS 工具

    static func absoluteURL(base: String, ref: String) -> String? {
        let r = ref.trimmingCharacters(in: .whitespacesAndNewlines)
        if r.isEmpty || r.hasPrefix("#") { return nil }
        if r.hasPrefix("http://") || r.hasPrefix("https://") { return r }
        guard let b = URL(string: base), let u = URL(string: r) else { return nil }
        return URL(string: r, relativeTo: b)?.absoluteString ?? u.absoluteString
    }

    /// 从 master m3u8 里选 BANDWIDTH 最高的子列表，保证最高画质
    static func pickVariant(_ text: String, base: String) -> String? {
        let lines = text.replacingOccurrences(of: "\r\n", with: "\n").components(separatedBy: "\n")
        var best: String? = nil
        var bestBW = -1
        for (i, raw) in lines.enumerated() {
            let ln = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            guard ln.hasPrefix("#EXT-X-STREAM-INF:") else { continue }
            var bw = 0
            if let m = try? NSRegularExpression(pattern: "BANDWIDTH=(\\d+)").firstMatch(
                    in: ln, range: NSRange(ln.startIndex..., in: ln)),
               let r = Range(m.range(at: 1), in: ln) {
                bw = Int(ln[r]) ?? 0
            }
            if bw < bestBW { continue }
            var j = i + 1
            while j < min(i + 4, lines.count) {
                if let u = absoluteURL(base: base, ref: lines[j]) {
                    best = u
                    bestBW = bw
                    break
                }
                j += 1
            }
        }
        return best
    }
}
