package com.gstar.recorder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 抖音直播解析。
 *
 * 说明：抖音 Web 端流地址由 x/webcast/room/web/enter 下发，需浏览器端 a_bogus 签名，
 * 纯客户端零依赖无法稳定复现。因此这里提供两条可靠通道：
 *   1) 直接流地址（HTTP-FLV / HLS m3u8）—— 最稳，原始码流直存；
 *   2) 直播间链接 / 房间号 —— 解析网页元数据（昵称、标题、开播状态），
 *      并尽力从内嵌数据里提取流地址；提取不到时明确引导用户粘贴流地址。
 */
public final class DouyinApi {

    public static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36";
    private static final String REFERER = "https://live.douyin.com/";

    public static final int TYPE_FLV = 0;
    public static final int TYPE_HLS = 1;

    private static volatile String ttwid = "";

    private DouyinApi() {}

    public static final class Result {
        public final List<String> urls = new ArrayList<String>();
        public int type = TYPE_FLV;
        public String quality = "原画·源流";
        public String codec = "avc";
        public String uname = "";
        public String title = "";
        public int liveStatus = 0;   // 0 未知 / 1 直播中 / 2 未开播
        public String referer = REFERER;
        public String cookie = "";
        public String roomKey = "";
    }

    /* ---------------- 基础 HTTP ---------------- */

    private static void headers(HttpURLConnection c, String referer, String cookie) {
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Referer", referer == null ? REFERER : referer);
        c.setRequestProperty("Origin", "https://live.douyin.com");
        c.setRequestProperty("Accept", "*/*");
        if (cookie != null && cookie.length() > 0) c.setRequestProperty("Cookie", cookie);
        if (ttwid.length() > 0 && (cookie == null || !cookie.contains("ttwid"))) {
            c.setRequestProperty("Cookie", ttwid + (cookie == null ? "" : "; " + cookie));
        }
    }

    private static void collectTtwid(HttpURLConnection c) {
        try {
            List<String> vals = c.getHeaderFields().get("Set-Cookie");
            if (vals == null) vals = c.getHeaderFields().get("set-cookie");
            if (vals == null) return;
            for (String v : vals) {
                Matcher m = Pattern.compile("ttwid=([^;]+)").matcher(v == null ? "" : v);
                if (m.find()) { ttwid = "ttwid=" + m.group(1); return; }
            }
        } catch (Exception ignored) {}
    }

    public static synchronized String ensureTtwid() {
        if (ttwid.length() > 0) return ttwid;
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(REFERER).openConnection();
            c.setConnectTimeout(10000);
            c.setReadTimeout(12000);
            c.setInstanceFollowRedirects(true);
            headers(c, REFERER, null);
            c.connect();
            collectTtwid(c);
            InputStream in = c.getInputStream();
            byte[] b = new byte[4096];
            while (in.read(b) > 0) { /* 触发响应 */ }
            in.close();
        } catch (Exception ignored) {
        } finally { if (c != null) c.disconnect(); }
        return ttwid;
    }

    public static String get(String url, String referer) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(12000);
        c.setReadTimeout(15000);
        c.setRequestMethod("GET");
        c.setInstanceFollowRedirects(true);
        headers(c, referer, null);
        try {
            collectTtwid(c);
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            if (in != null) {
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) > 0) bos.write(b, 0, n);
                in.close();
            }
            if (code >= 400) throw new IOException("HTTP " + code);
            return new String(bos.toByteArray(), "UTF-8");
        } finally { c.disconnect(); }
    }

    /** 短连接读取整段字节（m3u8 文本或 TS 分片）。 */
    public static byte[] getBytes(String url, String referer, String cookie) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(12000);
        c.setReadTimeout(20000);
        c.setRequestMethod("GET");
        c.setInstanceFollowRedirects(true);
        headers(c, referer, cookie);
        c.setRequestProperty("Accept-Encoding", "identity");
        try {
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            if (in != null) {
                byte[] b = new byte[16384];
                int n;
                while ((n = in.read(b)) > 0) bos.write(b, 0, n);
                in.close();
            }
            if (code >= 400) throw new IOException("HTTP " + code);
            return bos.toByteArray();
        } finally { c.disconnect(); }
    }

    /** 打开 FLV 长连接，直接读取原始字节流。 */
    public static HttpURLConnection openFlv(String url, String cookie) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestMethod("GET");
        c.setInstanceFollowRedirects(true);
        headers(c, REFERER, cookie);
        c.setRequestProperty("Accept-Encoding", "identity");
        c.connect();
        return c;
    }

    /* ---------------- 输入识别 ---------------- */

    public static boolean isStreamUrl(String s) {
        if (s == null) return false;
        String t = s.trim().toLowerCase();
        return t.startsWith("http") && (t.contains(".flv") || t.contains(".m3u8"));
    }

    /** 支持 live.douyin.com/123、v.douyin.com 短链、纯数字房间号。 */
    public static String parseWebRid(String input) throws Exception {
        if (input == null) throw new Exception("请输入抖音直播间链接或房间号");
        String s = input.trim();
        Matcher m = Pattern.compile("live\\.douyin\\.com/(\\d{6,20})").matcher(s);
        if (m.find()) return m.group(1);
        if (s.matches("\\d{6,20}")) return s;
        if (s.matches("https?://\\S+")) {
            // 短链：跟随重定向拿最终地址
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(s).openConnection();
                c.setConnectTimeout(10000);
                c.setReadTimeout(10000);
                c.setInstanceFollowRedirects(true);
                headers(c, REFERER, null);
                c.connect();
                String fin = c.getURL().toString();
                c.disconnect();
                Matcher m2 = Pattern.compile("(\\d{6,20})").matcher(fin);
                if (m2.find()) return m2.group(1);
            } catch (Exception ignored) {}
            Matcher m3 = Pattern.compile("(\\d{6,20})").matcher(s);
            if (m3.find()) return m3.group(1);
        }
        throw new Exception("无法识别抖音房间号，请输入 live.douyin.com 链接或纯数字房间号");
    }

    /* ---------------- 网页 / 流解析 ---------------- */

    public static Result resolve(String input, String directUrl, String userCookie) throws Exception {
        Result r = new Result();
        r.cookie = userCookie == null ? "" : userCookie.trim();
        ensureTtwid();

        String stream = directUrl == null ? "" : directUrl.trim();
        if (stream.length() == 0 && isStreamUrl(input)) stream = input.trim();

        if (stream.length() > 0) {
            r.urls.add(stream);
            r.type = stream.toLowerCase().contains(".m3u8") ? TYPE_HLS : TYPE_FLV;
            r.quality = r.type == TYPE_HLS ? "HLS·源流" : "FLV·源流";
            r.roomKey = stream;
            r.uname = "抖音直播";
            r.liveStatus = 1;
            return r;
        }

        String rid = parseWebRid(input);
        r.roomKey = rid;
        String html;
        try {
            html = get("https://live.douyin.com/" + rid, REFERER);
        } catch (Exception e) {
            throw new Exception("打开抖音直播间失败：" + e.getMessage());
        }
        html = html.replace("\\/", "/").replace("\\\"", "\"");

        r.uname = pick(html, "nickname");
        r.title = pick(html, "title");
        if (r.uname.length() == 0) r.uname = "抖音主播";
        if ("$undefined".equals(r.uname)) r.uname = "抖音主播";
        if ("$undefined".equals(r.title)) r.title = "";
        if (html.contains("\"liveStatus\":\"normal\"") || html.contains("\"status\":2")) {
            r.liveStatus = 1;
        }

        List<String> found = extractStreams(html);
        if (found.isEmpty()) {
            throw new Exception("抖音直播流受签名保护，请粘贴 FLV / m3u8 流地址后录制\n"
                    +"（点「如何获取流地址」看 30 秒教程）");
        }
        for (String u : found) if (!r.urls.contains(u)) r.urls.add(u);
        r.type = r.urls.get(0).toLowerCase().contains(".m3u8") ? TYPE_HLS : TYPE_FLV;
        r.quality = r.type == TYPE_HLS ? "HLS·源流" : "FLV·源流";
        return r;
    }

    private static String pick(String html, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]{1,120})\"").matcher(html);
        while (m.find()) {
            String v = m.group(1).trim();
            if (v.length() > 0 && !v.contains("undefined")) return v;
        }
        return "";
    }

    private static List<String> extractStreams(String html) {
        Set<String> out = new LinkedHashSet<String>();
        Matcher m = Pattern.compile("https?://[^\"'\\s<>\\\\]+").matcher(html);
        while (m.find()) {
            String u = m.group().replace("&amp;", "&");
            String low = u.toLowerCase();
            if ((low.contains(".flv") || low.contains(".m3u8"))
                    && (low.contains("douyin") || low.contains("bytecdn")
                    || low.contains("amemv") || low.contains("ixigua")
                    || low.contains("snssdk") || low.contains("pstatp"))) {
                out.add(u);
            }
        }
        return new ArrayList<String>(out);
    }

    /* ---------------- 房间信息（供 UI 显示） ---------------- */

    public static final class RoomInfo {
        public String rid = "";
        public String uname = "";
        public String title = "";
        public int liveStatus = 0;
        public boolean streamFound = false;
    }

    public static RoomInfo probe(String input, String directUrl, String userCookie) {
        RoomInfo ri = new RoomInfo();
        try {
            if (directUrl != null && directUrl.trim().length() > 0) {
                ri.rid = "直录流地址";
                ri.uname = "自定义流";
                ri.title = directUrl.trim();
                ri.liveStatus = 1;
                ri.streamFound = true;
                return ri;
            }
            if (isStreamUrl(input)) {
                ri.rid = "直录流地址";
                ri.uname = "自定义流";
                ri.title = input.trim();
                ri.liveStatus = 1;
                ri.streamFound = true;
                return ri;
            }
            ri.rid = parseWebRid(input);
            ensureTtwid();
            String html = get("https://live.douyin.com/" + ri.rid, REFERER)
                    .replace("\\/", "/").replace("\\\"", "\"");
            ri.uname = pick(html, "nickname");
            ri.title = pick(html, "title");
            if (html.contains("\"liveStatus\":\"normal\"") || html.contains("\"status\":2")) {
                ri.liveStatus = 1;
            }
            ri.streamFound = !extractStreams(html).isEmpty();
        } catch (Exception e) {
            ri.title = e.getMessage() == null ? "解析失败" : e.getMessage();
        }
        return ri;
    }

    /* ---------------- m3u8 工具 ---------------- */

    /** 把 m3u8 里的相对分片地址解析成绝对地址。 */
    public static String absUrl(String base, String line) {
        if (line == null) return "";
        String t = line.trim();
        if (t.length() == 0 || t.startsWith("#")) return "";
        if (t.startsWith("http")) return t;
        try {
            URL u = new URL(base);
            if (t.startsWith("/")) return u.getProtocol() + "://" + u.getAuthority() + t;
            String p = u.getPath();
            int slash = p.lastIndexOf('/');
            String dir = slash >= 0 ? p.substring(0, slash + 1) : "/";
            return u.getProtocol() + "://" + u.getAuthority() + dir + t;
        } catch (Exception e) {
            return t;
        }
    }

    /** 若是 master playlist，选码率最高的子列表；否则返回自身。 */
    public static String pickVariant(String body, String base) {
        if (body == null || !body.contains("#EXT-X-STREAM-INF")) return null;
        String[] lines = body.split("\\r?\\n");
        String best = null;
        long bestBw = -1;
        for (int i = 0; i < lines.length; i++) {
            String l = lines[i].trim();
            if (l.startsWith("#EXT-X-STREAM-INF")) {
                long bw = -1;
                Matcher m = Pattern.compile("BANDWIDTH=(\\d+)").matcher(l);
                if (m.find()) { try { bw = Long.parseLong(m.group(1)); } catch (Exception ignored) {} }
                for (int j = i + 1; j < lines.length; j++) {
                    String u = lines[j].trim();
                    if (u.length() == 0 || u.startsWith("#")) continue;
                    if (bw > bestBw) { bestBw = bw; best = absUrl(base, u); }
                    break;
                }
            }
        }
        return best;
    }
}
