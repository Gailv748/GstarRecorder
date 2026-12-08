package com.gstar.recorder;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** B站 直播流解析：只取 HTTP-FLV 原始码流地址，不做任何转码。 */
public final class BiliApi {

    public static final String UA_WEB = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36";
    private static final String REFERER = "https://live.bilibili.com/";

    private BiliApi() {}

    public static final class Qn {
        public final int qn;
        public final String desc;
        public Qn(int qn, String desc) { this.qn = qn; this.desc = desc; }
    }

    public static final class Room {
        public long roomId;
        public int liveStatus;
        public String title = "";
        public String uname = "";
    }

    public static final class StreamInfo {
        public final List<String> urls = new ArrayList<String>();
        public int actualQn;
        public String qnDesc = "";
        public String codec = "avc";
    }

    private static void applyHeaders(HttpURLConnection c, String cookie) {
        c.setRequestProperty("User-Agent", UA_WEB);
        c.setRequestProperty("Referer", REFERER);
        c.setRequestProperty("Origin", "https://live.bilibili.com");
        if (cookie != null && cookie.trim().length() > 0) {
            c.setRequestProperty("Cookie", cookie.trim());
        }
    }

    public static String get(String url, String cookie) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(12000);
        c.setReadTimeout(12000);
        c.setRequestMethod("GET");
        c.setInstanceFollowRedirects(true);
        applyHeaders(c, cookie);
        c.setRequestProperty("Accept", "application/json, text/plain, */*");
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try {
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in != null) {
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) > 0) bos.write(b, 0, n);
                in.close();
            }
            if (code >= 400) throw new IOException("HTTP " + code);
            return new String(bos.toByteArray(), "UTF-8");
        } finally {
            c.disconnect();
        }
    }

    public static JSONObject getJson(String url, String cookie) throws Exception {
        return new JSONObject(get(url, cookie));
    }

    /** 支持纯数字房间号、短号、以及完整的直播间链接。 */
    public static long parseRoomId(String input) throws Exception {
        if (input == null) throw new Exception("请输入房间号");
        String s = input.trim();
        if (s.matches("\\d{1,12}")) return Long.parseLong(s);
        Matcher m = Pattern.compile("live\\.bilibili\\.com/(?:h5/)?(\\d{1,12})").matcher(s);
        if (m.find()) return Long.parseLong(m.group(1));
        m = Pattern.compile("(\\d{3,12})").matcher(s);
        if (m.find()) return Long.parseLong(m.group(1));
        throw new Exception("无法识别房间号，请输入纯数字或直播间链接");
    }

    public static Room resolve(String input, String cookie) throws Exception {
        long id = parseRoomId(input);
        JSONObject j = getJson("https://api.live.bilibili.com/room/v1/Room/room_init?id=" + id, cookie);
        if (j.optInt("code", -1) != 0) {
            throw new Exception("房间不存在或接口异常：" + j.optString("message", ""));
        }
        JSONObject d = j.optJSONObject("data");
        if (d == null) throw new Exception("房间信息为空");
        Room r = new Room();
        r.roomId = d.optLong("room_id", id);
        r.liveStatus = d.optInt("live_status", 0);
        try {
            JSONObject j2 = getJson("https://api.live.bilibili.com/room/v1/Room/get_info?room_id=" + r.roomId, cookie);
            JSONObject d2 = j2.optJSONObject("data");
            if (d2 != null) {
                r.title = d2.optString("title", "");
                if (d2.has("live_status")) r.liveStatus = d2.optInt("live_status", r.liveStatus);
            }
        } catch (Exception ignored) {}
        // 主播昵称（UP 主名字）：get_info 只给 area_name 分区名，需要单独取
        r.uname = anchorName(r.roomId, cookie);
        return r;
    }

    /** 取直播间主播昵称（UP 主名字），失败返回空串。 */
    public static String anchorName(long roomId, String cookie) {
        try {
            JSONObject j = getJson("https://api.live.bilibili.com/live_user/v1/UserInfo/"
                    + "get_anchor_in_room?roomid=" + roomId, cookie);
            if (j.optInt("code", -1) == 0) {
                JSONObject d = j.optJSONObject("data");
                JSONObject info = d == null ? null : d.optJSONObject("info");
                if (info != null) {
                    String n = info.optString("uname", "").trim();
                    if (n.length() > 0) return n;
                }
            }
        } catch (Exception ignored) {}
        return "";
    }

    private static String playInfoUrl(long roomId, int qn, String codec) {
        return "https://api.live.bilibili.com/xlive/web-room/v2/index/getRoomPlayInfo"
                + "?room_id=" + roomId
                + "&protocol=0&format=0&codec=" + codec
                + "&qn=" + qn
                + "&platform=web&ptype=8&dolby=5&panorama=1";
    }

    /** 读取服务端公布的可用画质列表（原画 / 蓝光 / 4K / 杜比 …）。 */
    public static List<Qn> qualityList(long roomId, String cookie) {
        List<Qn> list = new ArrayList<Qn>();
        try {
            JSONObject play = getJson(playInfoUrl(roomId, 10000, "0"), cookie)
                    .getJSONObject("data").getJSONObject("playurl_info").getJSONObject("playurl");
            JSONArray a = play.optJSONArray("g_qn_desc");
            if (a != null) {
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.optJSONObject(i);
                    if (o == null) continue;
                    int q = o.optInt("qn", 0);
                    String desc = o.optString("desc", "");
                    if (q > 0 && desc.length() > 0) list.add(new Qn(q, desc));
                }
            }
        } catch (Exception ignored) {}
        if (list.isEmpty()) {
            list.add(new Qn(10000, "原画"));
            list.add(new Qn(400, "蓝光"));
            list.add(new Qn(250, "超清"));
            list.add(new Qn(150, "高清"));
            list.add(new Qn(80, "流畅"));
        }
        Collections.sort(list, new Comparator<Qn>() {
            @Override public int compare(Qn a, Qn b) { return b.qn - a.qn; }
        });
        return list;
    }

    public static StreamInfo fetchStream(long roomId, int qn, String codec, String cookie) throws Exception {
        JSONObject j = getJson(playInfoUrl(roomId, qn, codec), cookie);
        if (j.optInt("code", -1) != 0) {
            throw new Exception("获取播放地址失败：" + j.optString("message", ""));
        }
        return parsePlayInfo(j, qn, codec);
    }

    private static StreamInfo parsePlayInfo(JSONObject j, int qn, String codec) throws Exception {
        JSONObject play = j.getJSONObject("data").getJSONObject("playurl_info").getJSONObject("playurl");
        StreamInfo s = new StreamInfo();
        s.codec = "1".equals(codec) ? "hevc" : "avc";
        s.actualQn = qn;
        JSONArray streams = play.optJSONArray("stream");
        if (streams != null) {
            for (int i = 0; i < streams.length(); i++) {
                JSONObject st = streams.optJSONObject(i);
                if (st == null) continue;
                JSONArray fmts = st.optJSONArray("format");
                if (fmts == null) continue;
                for (int k = 0; k < fmts.length(); k++) {
                    JSONObject f = fmts.optJSONObject(k);
                    if (f == null) continue;
                    JSONArray cds = f.optJSONArray("codec");
                    if (cds == null) continue;
                    for (int m = 0; m < cds.length(); m++) {
                        JSONObject c = cds.optJSONObject(m);
                        if (c == null) continue;
                        String base = c.optString("base_url", "");
                        int cur = c.optInt("current_qn", 0);
                        JSONArray infos = c.optJSONArray("url_info");
                        if (infos == null) continue;
                        if (cur > 0) s.actualQn = cur;
                        for (int n = 0; n < infos.length(); n++) {
                            JSONObject u = infos.optJSONObject(n);
                            if (u == null) continue;
                            String url = join(u.optString("host", ""), base, u.optString("extra", ""));
                            if (url.startsWith("http") && !s.urls.contains(url)) s.urls.add(url);
                        }
                    }
                }
            }
        }
        if (s.urls.isEmpty()) throw new Exception("未获取到 FLV 流（主播可能未开播）");
        s.qnDesc = descFor(play, s.actualQn);
        return s;
    }

    private static String join(String host, String base, String extra) {
        String u = host + base;
        if (extra == null || extra.length() == 0) return u;
        if (u.endsWith("?") || u.endsWith("&")) return u + extra;
        return u + (u.contains("?") ? "&" : "?") + extra;
    }

    public static String descFor(int qn) {
        switch (qn) {
            case 30000: return "杜比";
            case 20000: return "4K";
            case 15000: return "2K";
            case 10000: return "原画";
            case 400: return "蓝光";
            case 250: return "超清";
            case 150: return "高清";
            case 80: return "流畅";
            default: return "qn" + qn;
        }
    }

    private static String descFor(JSONObject play, int qn) {
        try {
            JSONArray a = play.optJSONArray("g_qn_desc");
            if (a != null) {
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.optJSONObject(i);
                    if (o != null && o.optInt("qn") == qn) {
                        String d = o.optString("desc", "");
                        if (d.length() > 0) return d;
                    }
                }
            }
        } catch (Exception ignored) {}
        return descFor(qn);
    }

    /** 旧版 playUrl 接口，作为主接口异常时的兜底。 */
    public static StreamInfo legacy(long roomId, int qn, String cookie) throws Exception {
        JSONObject j = getJson("https://api.live.bilibili.com/room/v1/Room/playUrl?cid="
                + roomId + "&qn=" + qn + "&platform=web", cookie);
        if (j.optInt("code", -1) != 0) {
            throw new Exception("备用接口失败：" + j.optString("message", ""));
        }
        JSONObject d = j.getJSONObject("data");
        StreamInfo s = new StreamInfo();
        s.actualQn = d.optInt("current_qn", qn);
        s.qnDesc = descFor(s.actualQn);
        JSONArray du = d.optJSONArray("durl");
        if (du != null) {
            for (int i = 0; i < du.length(); i++) {
                String u = du.optJSONObject(i).optString("url", "");
                if (u.startsWith("http")) s.urls.add(u);
            }
        }
        if (s.urls.isEmpty()) throw new Exception("备用接口未返回流地址");
        return s;
    }

    /** 打开长连接，直接读取 FLV 字节流。 */
    public static HttpURLConnection openFlv(String url, String cookie) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestMethod("GET");
        c.setInstanceFollowRedirects(true);
        applyHeaders(c, cookie);
        c.setRequestProperty("Accept", "*/*");
        c.setRequestProperty("Accept-Encoding", "identity");
        c.connect();
        return c;
    }
}
