package com.gstar.recorder;

import android.util.Base64;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 快手 / 虎牙 / 斗鱼 取流（v2.0 新增）。
 *
 *  · 快手：直播间页 SSR 内嵌 playUrls，含多档位 FLV，自动选最高码率并留多路 CDN 备选；
 *  · 虎牙：m.huya.com 页面解出 sStreamName / sFlvAntiCode / liveLineUrl，
 *          优先构造 HTTP-FLV（tx.flv.huya.com 公网线路），HLS 调度域名常被网络侧拦截；
 *  · 斗鱼：官方开放接口取主播信息；H5 取流需浏览器端 JS 签名，稳定做法是流地址直录。
 * 三者都支持「粘贴 FLV / m3u8 直录」，拿到的仍是主播推流原画质。
 */
public final class LivePlatforms {

    public static final String UA_PC = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36";
    public static final String UA_MOBILE = "Mozilla/5.0 (iPhone; CPU iPhone OS 16_0 like Mac OS X) "
            + "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/16.0 Mobile/15E148 Safari/604.1";

    private static final Pattern P_DIGITS = Pattern.compile("\\d{3,12}");
    private static final Pattern P_KS_FLV = Pattern.compile("\"url\"\\s*:\\s*\"(https?://[^\"\\\\]+\\.flv[^\"\\\\]*)\"");
    private static final Pattern P_HUYA_HOST = Pattern.compile("https?://[a-z0-9.\\-]*flv\\.huya\\.com");
    private static final Pattern P_TITLE = Pattern.compile("<title>([^<]+)</title>");

    private LivePlatforms() {}

    public static final class Info {
        public final List<String> urls = new ArrayList<String>();
        public int type = DouyinApi.TYPE_FLV;
        public String quality = "原画";
        public String uname = "";
        public String title = "";
        public String referer = "";
        public String ua = UA_PC;
        public String cookie = "";
        public String note = "";
        public boolean live = true;
        public String roomKey = "";
    }

    /* ---------------- 对外入口 ---------------- */

    public static boolean isStreamUrl(String s) {
        if (s == null) return false;
        String t = s.trim().toLowerCase();
        if (!t.startsWith("http://") && !t.startsWith("https://")) return false;
        return t.contains(".flv") || t.contains(".m3u8")
                || t.contains("pull.yximgs.com") || t.contains("flv.huya.com")
                || t.contains("hls.huya.com");
    }

    public static boolean isDirectType(String s) {
        return s != null && s.trim().toLowerCase().contains(".m3u8");
    }

    /** 解析房间；失败时尽量返回带 note 的 Info（urls 可能为空），不轻易抛异常。 */
    public static Info resolve(String plat, String input, String direct, String cookie) {
        Info in = new Info();
        in.roomKey = input == null ? "" : input.trim();
        in.cookie = cookie == null ? "" : cookie;
        in.referer = refererOf(plat);
        in.ua = "huya".equals(plat) ? UA_MOBILE : UA_PC;

        String d = direct == null ? "" : direct.trim();
        if (isStreamUrl(d)) {
            in.urls.add(d);
            in.type = isDirectType(d) ? DouyinApi.TYPE_HLS : DouyinApi.TYPE_FLV;
            in.quality = "源流原画";
            in.note = "流地址直录 · 原始画质";
            in.roomKey = d;
            fillMeta(plat, input, cookie, in);
            return in;
        }
        if (isStreamUrl(in.roomKey)) {
            in.urls.add(in.roomKey);
            in.type = isDirectType(in.roomKey) ? DouyinApi.TYPE_HLS : DouyinApi.TYPE_FLV;
            in.quality = "源流原画";
            in.note = "流地址直录 · 原始画质";
            return in;
        }

        try {
            if ("kuaishou".equals(plat)) resolveKuaishou(input, cookie, in);
            else if ("huya".equals(plat)) resolveHuya(input, cookie, in);
            else if ("douyu".equals(plat)) resolveDouyu(input, cookie, in);
            else if ("douyin".equals(plat)) {
                in.note = "抖音需粘贴流地址直录：浏览器 F12 → Network → 复制 .flv / .m3u8";
            }
        } catch (Exception e) {
            in.note = e.getMessage() == null ? "解析失败，可改用流地址直录" : e.getMessage();
        }
        if (in.urls.isEmpty() && in.note.length() == 0) {
            in.note = "未取到自动流地址，请在「流地址直录」粘贴 .flv / .m3u8";
        }
        return in;
    }

    private static String refererOf(String plat) {
        if ("kuaishou".equals(plat)) return "https://live.kuaishou.com/";
        if ("huya".equals(plat)) return "https://www.huya.com/";
        if ("douyu".equals(plat)) return "https://www.douyu.com/";
        if ("douyin".equals(plat)) return "https://live.douyin.com/";
        return "https://live.bilibili.com/";
    }

    private static void fillMeta(String plat, String input, String cookie, Info in) {
        try {
            String rid = digits(input);
            if ("douyu".equals(plat) && rid.length() > 0) {
                JSONObject j = new JSONObject(get("https://open.douyucdn.cn/api/RoomApi/room/" + rid,
                        "https://www.douyu.com/", UA_PC, ""));
                JSONObject d = j.optJSONObject("data");
                if (d != null) {
                    in.uname = d.optString("owner_name", "");
                    in.title = d.optString("room_name", "");
                    in.live = "1".equals(d.optString("room_status", ""));
                }
            } else if ("huya".equals(plat) && rid.length() > 0) {
                String s = unescape(get("https://m.huya.com/" + rid, "https://www.huya.com/", UA_MOBILE, cookie));
                in.uname = grab(s, "sNick");
                in.title = grab(s, "sIntroduction");
            }
        } catch (Exception ignored) {}
    }

    /* ---------------- 快手 ---------------- */

    private static void resolveKuaishou(String input, String cookie, Info in) throws Exception {
        String page = input == null ? "" : input.trim();
        if (!page.startsWith("http")) {
            page = "https://live.kuaishou.com/u/" + page;
        }
        String s = unescape(get(page, "https://live.kuaishou.com/", UA_PC, cookie));
        Matcher t = P_TITLE.matcher(s);
        if (t.find()) in.title = t.group(1).trim();
        for (String k : new String[]{"userName", "user_name", "authorName", "nickname"}) {
            String v = grab(s, k);
            if (v.length() > 0) { in.uname = v; break; }
        }
        List<String> cands = new ArrayList<String>();
        Matcher m = P_KS_FLV.matcher(s);
        while (m.find()) {
            String u = m.group(1);
            if (u.startsWith("http") && !cands.contains(u)) cands.add(u);
        }
        if (cands.isEmpty()) {
            in.note = "快手未内嵌流地址（可能未开播），请粘贴 .flv / .m3u8 直录";
            return;
        }
        java.util.Collections.sort(cands, new Comparator<String>() {
            @Override public int compare(String a, String b) { return rank(b) - rank(a); }
        });
        for (int i = 0; i < cands.size() && in.urls.size() < 3; i++) in.urls.add(cands.get(i));
        String best = in.urls.get(0);
        in.quality = best.contains("Ultra2k") ? "超清 2K+"
                : (best.contains("Fhd") ? "蓝光 1080P" : "原画");
        in.quality += " · 最高档位";
        in.note = "自动选取最高码率线路";
    }

    private static int rank(String u) {
        String[] tags = {"Ultra2k", "Ultra", "Fhd", "Hd", "Sd", "Ld"};
        for (int i = 0; i < tags.length; i++) if (u.contains(tags[i])) return 10 - i;
        return 0;
    }

    /* ---------------- 虎牙 ---------------- */

    private static void resolveHuya(String input, String cookie, Info in) throws Exception {
        String rid = digits(input);
        if (rid.length() == 0) { in.note = "请输入虎牙房间号或直播间链接"; return; }
        in.roomKey = rid;
        String s = unescape(get("https://m.huya.com/" + rid, "https://www.huya.com/", UA_MOBILE, cookie));
        in.uname = grab(s, "sNick");
        in.title = grab(s, "sIntroduction");
        if (in.title.length() == 0) in.title = grab(s, "sRoomName");
        String stream = grab(s, "sStreamName");
        String anti = grab(s, "sFlvAntiCode");
        String suffix = grab(s, "sFlvUrlSuffix");
        if (suffix.length() == 0) suffix = "flv";

        List<String> hosts = new ArrayList<String>();
        Matcher hm = P_HUYA_HOST.matcher(s);
        while (hm.find()) if (!hosts.contains(hm.group())) hosts.add(hm.group());
        java.util.Collections.sort(hosts, new Comparator<String>() {
            @Override public int compare(String a, String b) {
                boolean ta = a.contains("tx.flv.huya.com"), tb = b.contains("tx.flv.huya.com");
                return (ta ? 0 : 1) - (tb ? 0 : 1);
            }
        });
        if (stream.length() > 0) {
            for (String h : hosts) {
                h = h.replace("http://", "https://");
                String u = h + "/src/" + stream + "." + suffix + (anti.length() > 0 ? "?" + anti : "");
                if (!in.urls.contains(u)) in.urls.add(u);
            }
        }
        String ll = grab(s, "liveLineUrl");
        if (ll.length() > 0) {
            try {
                String pad = "";
                while ((ll.length() + pad.length()) % 4 != 0) pad += "=";
                String hls = new String(Base64.decode(ll + pad, Base64.DEFAULT), "UTF-8").trim();
                if (hls.startsWith("//")) hls = "https:" + hls;
                else if (hls.startsWith("http://")) hls = "https://" + hls.substring(7);
                String flv = hls.replace(".hls.huya.com", ".flv.huya.com").replace(".m3u8", ".flv");
                if (!flv.equals(hls) && !in.urls.contains(flv)) in.urls.add(flv);
                if (in.urls.isEmpty()) { in.urls.add(hls); in.type = DouyinApi.TYPE_HLS; }
            } catch (Exception ignored) {}
        }
        String disp = grab(s, "sDisplayName");
        in.quality = (disp.length() > 0 ? disp : "原画") + " · 最高档位";
        in.live = !in.urls.isEmpty();
        if (in.urls.isEmpty()) in.note = "虎牙当前未开播或未返回流地址，可粘贴 .flv / .m3u8 直录";
        else in.note = "自动解出 FLV 线路（多路 CDN 自动切换）";
    }

    /* ---------------- 斗鱼 ---------------- */

    private static void resolveDouyu(String input, String cookie, Info in) {
        String rid = digits(input);
        in.roomKey = rid;
        if (rid.length() > 0) {
            try {
                JSONObject j = new JSONObject(get("https://open.douyucdn.cn/api/RoomApi/room/" + rid,
                        "https://www.douyu.com/", UA_PC, ""));
                JSONObject d = j.optJSONObject("data");
                if (d != null) {
                    in.uname = d.optString("owner_name", "");
                    in.title = d.optString("room_name", "");
                    in.live = "1".equals(d.optString("room_status", ""));
                }
            } catch (Exception ignored) {}
        }
        // 斗鱼 H5 取流需要浏览器端 a_bogus / ub98484234 签名，服务端无法稳定复现。
        in.note = "斗鱼需粘贴流地址直录：浏览器 F12 → Network → 过滤 flv/m3u8 → 复制地址";
    }

    /* ---------------- 开播状态查询 ---------------- */

    /** 返回 1=开播中 / 0=已下播 / -1=该平台无法可靠查询（抖音、斗鱼、流地址直录）。 */
    public static int isLive(String plat, String input, String cookie) {
        if (isStreamUrl(input)) return -1;
        try {
            if ("bili".equals(plat)) {
                String rid = digits(input);
                if (rid.length() == 0) return -1;
                String body = get("https://api.live.bilibili.com/room/v1/Room/room_init?id=" + rid,
                        "https://live.bilibili.com/", UA_PC, cookie == null ? "" : cookie);
                JSONObject j = new JSONObject(body);
                if (j.optInt("code", -1) != 0) return -1;
                JSONObject d = j.optJSONObject("data");
                return (d != null && d.optInt("live_status", 0) == 1) ? 1 : 0;
            }
            if ("douyu".equals(plat)) {
                String rid = digits(input);
                if (rid.length() == 0) return -1;
                String body = get("https://open.douyucdn.cn/api/RoomApi/room/" + rid,
                        "https://www.douyu.com/", UA_PC, "");
                JSONObject j = new JSONObject(body);
                if (j.optInt("error", -1) != 0) return -1;
                JSONObject d = j.optJSONObject("data");
                return (d != null && "1".equals(d.optString("room_status", ""))) ? 1 : 0;
            }
            if ("huya".equals(plat)) {
                String rid = digits(input);
                if (rid.length() == 0) return -1;
                String s = unescape(get("https://m.huya.com/" + rid, "https://www.huya.com/", UA_MOBILE,
                        cookie == null ? "" : cookie));
                return (s.contains("\"sStreamName\":\"") || s.contains("\"liveLineUrl\":\"")) ? 1 : 0;
            }
            if ("kuaishou".equals(plat)) {
                String page = input == null ? "" : input.trim();
                if (!page.startsWith("http")) page = "https://live.kuaishou.com/u/" + page;
                String s = unescape(get(page, "https://live.kuaishou.com/", UA_PC,
                        cookie == null ? "" : cookie));
                return P_KS_FLV.matcher(s).find() ? 1 : 0;
            }
        } catch (Exception ignored) {}
        return -1;
    }

    /* ---------------- HTTP / 工具 ---------------- */

    public static String get(String url, String referer, String ua, String cookie) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(12000);
        c.setReadTimeout(15000);
        c.setRequestMethod("GET");
        c.setInstanceFollowRedirects(true);
        applyHeaders(c, referer, ua, cookie);
        try {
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

    public static HttpURLConnection openFlv(String url, String referer, String ua, String cookie) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestMethod("GET");
        c.setInstanceFollowRedirects(true);
        applyHeaders(c, referer, ua, cookie);
        c.setRequestProperty("Accept-Encoding", "identity");
        return c;
    }

    private static void applyHeaders(HttpURLConnection c, String referer, String ua, String cookie) {
        c.setRequestProperty("User-Agent", ua == null ? UA_PC : ua);
        c.setRequestProperty("Accept", "*/*");
        c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
        if (referer != null && referer.length() > 0) c.setRequestProperty("Referer", referer);
        if (cookie != null && cookie.length() > 0) c.setRequestProperty("Cookie", cookie);
    }

    private static String digits(String s) {
        if (s == null) return "";
        Matcher m = P_DIGITS.matcher(s.trim());
        return m.find() ? m.group() : "";
    }

    private static String unescape(String s) {
        return s.replace("\\u002F", "/").replace("\\/", "/")
                .replace("\\u0026", "&").replace("\\u003D", "=")
                .replace("\\u003F", "?").replace("\\u0025", "%")
                .replace("\\u002B", "+").replace("\\u003A", ":")
                .replace("&amp;", "&").replace("&quot;", "\"");
    }

    private static String grab(String s, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
                .matcher(s);
        if (!m.find()) return "";
        String v = m.group(1).replace("\\\"", "\"").replace("\\n", " ").replace("\\t", " ");
        return unescape(v);
    }
}
