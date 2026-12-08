package com.gstar.recorder;

import android.net.Uri;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** B站 Web 扫码登录：申请二维码 → 轮询 → 从 Set-Cookie 提取登录态。 */
public final class BiliLogin {

    public static final int CODE_SUCCESS = 0;
    public static final int CODE_EXPIRED = 86038;
    public static final int CODE_SCANNED = 86090;
    public static final int CODE_WAIT = 86101;

    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36";
    private static final String GENERATE =
            "https://passport.bilibili.com/x/passport-login/web/qrcode/generate?source=main-fe-header";
    private static final String POLL =
            "https://passport.bilibili.com/x/passport-login/web/qrcode/poll?source=main-fe-header&qrcode_key=";

    private BiliLogin() {}

    public static final class Qr {
        public String url = "";
        public String key = "";
        public String tempCookie = "";
    }

    public static final class Poll {
        public int code = -1;
        public String message = "";
        public String cookie = "";
    }

    private static HttpURLConnection open(String url, String cookie) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(12000);
        c.setReadTimeout(15000);
        c.setRequestMethod("GET");
        c.setInstanceFollowRedirects(false);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Referer", "https://www.bilibili.com/");
        c.setRequestProperty("Origin", "https://www.bilibili.com");
        c.setRequestProperty("Accept", "application/json, text/plain, */*");
        if (cookie != null && cookie.length() > 0) c.setRequestProperty("Cookie", cookie);
        return c;
    }

    private static String read(HttpURLConnection c) throws Exception {
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        if (in != null) {
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) bos.write(b, 0, n);
            in.close();
        }
        return new String(bos.toByteArray(), "UTF-8");
    }

    /** 把 Set-Cookie 列表拼成请求可用的 Cookie 串。 */
    private static String collectCookies(Map<String, List<String>> headers) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            if (e.getKey() == null || !e.getKey().equalsIgnoreCase("Set-Cookie")) continue;
            for (String v : e.getValue()) {
                String pair = v.split(";", 2)[0].trim();
                int i = pair.indexOf('=');
                if (i <= 0) continue;
                if (sb.length() > 0) sb.append("; ");
                sb.append(pair);
            }
        }
        return sb.toString();
    }

    public static Qr generate() throws Exception {
        HttpURLConnection c = open(GENERATE, null);
        try {
            String body = read(c);
            Qr q = new Qr();
            q.tempCookie = collectCookies(c.getHeaderFields());
            JSONObject j = new JSONObject(body);
            if (j.optInt("code", -1) != 0) {
                throw new Exception("申请二维码失败：" + j.optString("message", ""));
            }
            JSONObject d = j.optJSONObject("data");
            if (d == null) throw new Exception("二维码数据为空");
            q.url = d.optString("url", "");
            q.key = d.optString("qrcode_key", "");
            if (q.url.length() == 0 || q.key.length() == 0) {
                throw new Exception("二维码地址不完整");
            }
            return q;
        } finally {
            c.disconnect();
        }
    }

    public static Poll poll(Qr q) throws Exception {
        HttpURLConnection c = open(POLL + URLEncoder.encode(q.key, "UTF-8"), q.tempCookie);
        try {
            String body = read(c);
            try {
                JSONObject j = new JSONObject(body);
                if (j.optInt("code", -1) != 0) {
                    Poll p = new Poll();
                    p.code = -2;
                    p.message = j.optString("message", "接口异常");
                    return p;
                }
                JSONObject d = j.optJSONObject("data");
                if (d == null) {
                    Poll p = new Poll();
                    p.code = -2;
                    p.message = "返回数据为空";
                    return p;
                }
                Poll p = new Poll();
                // 注意：外层 code 恒为 0，真实状态在 data.code
                p.code = d.optInt("code", -1);
                p.message = d.optString("message", "");
                if (p.code == CODE_SUCCESS) {
                    p.cookie = buildCookie(c.getHeaderFields(), d.optString("url", ""));
                }
                return p;
            } catch (JSONException e) {
                // 少数情况下成功会直接跳转；此时只能靠响应头的 Cookie 判断
                String ck = buildCookie(c.getHeaderFields(), "");
                if (hasSessdata(ck)) {
                    Poll p = new Poll();
                    p.code = CODE_SUCCESS;
                    p.cookie = ck;
                    return p;
                }
                throw e;
            }
        } finally {
            c.disconnect();
        }
    }

    /** 只保留登录所需的字段，避免把无关的大串 Cookie 塞进设置里。 */
    private static String buildCookie(Map<String, List<String>> headers, String jumpUrl) {
        LinkedHashMap<String, String> map = new LinkedHashMap<String, String>();
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            if (e.getKey() == null || !e.getKey().equalsIgnoreCase("Set-Cookie")) continue;
            for (String v : e.getValue()) {
                String pair = v.split(";", 2)[0].trim();
                int i = pair.indexOf('=');
                if (i > 0) map.put(pair.substring(0, i).trim(), pair.substring(i + 1).trim());
            }
        }
        // 兼容旧版：跳转链接的查询参数里也可能带登录凭证
        if (jumpUrl != null && jumpUrl.length() > 0) {
            try {
                Uri u = Uri.parse(jumpUrl);
                String[] keys = {"SESSDATA", "bili_jct", "DedeUserID", "DedeUserID__ckMd5", "sid"};
                for (String k : keys) {
                    String v = u.getQueryParameter(k);
                    if (v != null && v.length() > 0) map.put(k, v);
                }
            } catch (Exception ignored) {}
        }
        String[] need = {"SESSDATA", "bili_jct", "DedeUserID", "DedeUserID__ckMd5",
                "sid", "buvid3", "buvid4", "buvid3_fp", "buvid_fp_plain"};
        StringBuilder sb = new StringBuilder();
        for (String k : need) {
            String v = map.get(k);
            if (v != null && v.length() > 0) {
                if (sb.length() > 0) sb.append("; ");
                sb.append(k).append("=").append(v);
            }
        }
        return sb.toString();
    }

    public static boolean hasSessdata(String cookie) {
        return cookie != null && cookie.contains("SESSDATA=") && cookie.length() > 20;
    }
}
