package com.gstar.recorder;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import android.util.Base64;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 本地流代理：把需要 Referer/UA/Cookie 的直播源包装成 127.0.0.1 上的普通地址，
 * 这样 VLC / MX Player / nPlayer 等任意外部播放器都能直接以最高画质播放。
 *
 * 端点：
 *   GET /raw?u=<base64(url)>            → FLV 原样透传（单长连接）
 *   GET /pl?u=<base64(m3u8 url)>        → 改写后的播放列表（分片/子列表改走本地代理）
 *   GET /seg?u=<base64(segment url)>    → 分片透传
 *   GET /stop                           → 停止服务
 *
 * 注意：仅监听 127.0.0.1，不对外网暴露。
 */
public class StreamProxyService extends Service {

    private static final String TAG = "GstarProxy";
    private static final String CHANNEL = "gstar_proxy";
    private static final int NOTI_ID = 7301;

    public static final String ACTION_START = "com.gstar.proxy.START";
    /** 广播：代理就绪，携带 baseUrl */
    public static final String ACTION_READY = "com.gstar.proxy.READY";
    public static final String EXTRA_BASE_URL = "baseUrl";

    private ServerSocket server;
    private ExecutorService pool;
    private volatile int port = -1;
    private final AtomicInteger connSeq = new AtomicInteger();

    // 最近一次解析出的流参数（供 /raw /pl /seg 之外，播放器拉流时复用）
    private volatile String currentReferer = "";
    private volatile String currentUa = "";
    private volatile String currentCookie = "";

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "直播源代理",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("本地转发直播流给外部播放器");
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_START.equals(intent.getAction())) {
            currentReferer = nvl(intent.getStringExtra("referer"));
            currentUa = nvl(intent.getStringExtra("ua"));
            currentCookie = nvl(intent.getStringExtra("cookie"));
        }
        startAsForeground();
        if (server == null) startServer();
        return START_STICKY;
    }

    private void startAsForeground() {
        try {
            Intent open = new Intent(this, MainActivity.class);
            PendingIntent pi = PendingIntent.getActivity(this, 0, open, pendingFlags());
            Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
            b.setSmallIcon(R.drawable.ic_stat)
                    .setContentTitle("Gstar录屏 · 直播源代理运行中")
                    .setContentText("外部播放器可通过本地代理播放最高画质直播源")
                    .setContentIntent(pi)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTI_ID, b.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTI_ID, b.build());
            }
        } catch (Exception e) {
            Log.e(TAG, "startForeground failed", e);
        }
    }

    private int pendingFlags() {
        int f = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) f |= PendingIntent.FLAG_IMMUTABLE;
        return f;
    }

    private void startServer() {
        pool = Executors.newCachedThreadPool();
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    server = new ServerSocket();
                    // 只绑定本机回环地址
                    server.bind(new InetSocketAddress("127.0.0.1", 0));
                    port = server.getLocalPort();
                    String base = "http://127.0.0.1:" + port;
                    Intent ready = new Intent(ACTION_READY).putExtra(EXTRA_BASE_URL, base);
                    sendBroadcast(ready);
                    Log.i(TAG, "proxy listening on " + base);
                    while (!server.isClosed()) {
                        final Socket s = server.accept();
                        pool.execute(new Runnable() {
                            @Override public void run() { handle(s); }
                        });
                    }
                } catch (Exception e) {
                    Log.w(TAG, "proxy stopped: " + e.getMessage());
                }
            }
        }, "GstarProxyAccept").start();
    }

    private void handle(Socket s) {
        try {
            s.setSoTimeout(20000);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) return;
            String[] parts = requestLine.split(" ");
            String path = parts.length >= 2 ? parts[1] : "/";
            // 读掉剩余请求头
            String h;
            while ((h = readLine(in)) != null && !h.isEmpty()) { }

            if (path.startsWith("/stop")) {
                respond(out, "200 OK", "text/plain", "stopped".getBytes(StandardCharsets.UTF_8));
                stopSelf();
                return;
            }

            Uri u = Uri.parse(path);
            String enc = u.getQueryParameter("u");
            String target = enc == null ? "" : new String(Base64.decode(enc, Base64.URL_SAFE | Base64.NO_WRAP), StandardCharsets.UTF_8);
            if (target.isEmpty()) {
                respond(out, "400 Bad Request", "text/plain", "missing u".getBytes(StandardCharsets.UTF_8));
                return;
            }

            String p = u.getPath();
            if ("/pl".equals(p)) {
                byte[] body = rewritePlaylist(target);
                respond(out, "200 OK", "application/vnd.apple.mpegurl", body);
            } else if ("/seg".equals(p) || "/raw".equals(p)) {
                streamThrough(target, out);
            } else {
                respond(out, "404 Not Found", "text/plain", "not found".getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            Log.w(TAG, "handle#" + connSeq.incrementAndGet() + ": " + e.getMessage());
        } finally {
            // 所有路径（含分片透传成功）统一关闭 socket，发送 FIN，避免播放器挂起
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    /** FLV / TS 分片：开流后原样转发，浏览器式分块写出。 */
    private void streamThrough(String target, OutputStream out) throws Exception {
        HttpURLConnection c = open(target);
        int code = c.getResponseCode();
        if (code != 200) {
            respond(out, "502 Bad Gateway", "text/plain", ("upstream " + code).getBytes(StandardCharsets.UTF_8));
            c.disconnect();
            return;
        }
        String ctype = nvl(c.getContentType());
        if (ctype.isEmpty()) ctype = "video/mp2t";
        out.write(("HTTP/1.1 200 OK\r\n" +
                "Content-Type: " + ctype + "\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Cache-Control: no-cache\r\n" +
                "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
        InputStream in = c.getInputStream();
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            out.flush();
        }
        in.close();
        c.disconnect();
    }

    /** 改写 m3u8：把每行 URI 变成走本地代理的绝对地址，保证分片也带正确请求头。 */
    private byte[] rewritePlaylist(String playlistURL) throws Exception {
        HttpURLConnection c = open(playlistURL);
        int code = c.getResponseCode();
        if (code != 200) { c.disconnect(); return ("#EXTM3U\n").getBytes(StandardCharsets.UTF_8); }
        InputStream in = c.getInputStream();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        in.close(); c.disconnect();
        String text = new String(bos.toByteArray(), StandardCharsets.UTF_8);
        String base = "http://127.0.0.1:" + port;
        String[] lines = text.split("\\r?\\n");
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            String t = line.trim();
            if (t.isEmpty()) { sb.append(line).append('\n'); continue; }
            if (t.startsWith("#")) {
                // 处理 EXT-X-MAP 的 URI 属性
                if (t.startsWith("#EXT-X-MAP") && t.contains("URI=\"")) {
                    int a = t.indexOf("URI=\"") + 5;
                    int b = t.indexOf('"', a);
                    if (b > a) {
                        String abs = DouyinApi.absUrl(playlistURL, t.substring(a, b));
                        t = t.substring(0, a) + base + "/seg?u=" + enc(abs) + t.substring(b);
                    }
                }
                sb.append(t).append('\n');
                continue;
            }
            String abs = DouyinApi.absUrl(proxyAwareBase(playlistURL), t);
            // 若行本身指向子播放列表，让子列表继续走 /pl；否则走 /seg
            String ep = abs.toLowerCase(Locale.US).contains(".m3u8") ? "/pl" : "/seg";
            sb.append(base).append(ep).append("?u=").append(enc(abs)).append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** 上一次改写后传给播放器的子列表地址里 u= 是原始地址，重新取时要解出来。 */
    private String proxyAwareBase(String maybeProxyURL) {
        Uri u = Uri.parse(maybeProxyURL);
        String e = u.getQueryParameter("u");
        if (e != null) {
            try { return new String(Base64.decode(e, Base64.URL_SAFE | Base64.NO_WRAP), StandardCharsets.UTF_8); }
            catch (Exception ignored) { }
        }
        return maybeProxyURL;
    }

    private HttpURLConnection open(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new java.net.URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", currentUa.isEmpty() ? DouyinApi.UA : currentUa);
        c.setRequestProperty("Accept", "*/*");
        if (!currentReferer.isEmpty()) c.setRequestProperty("Referer", currentReferer);
        if (!currentCookie.isEmpty()) c.setRequestProperty("Cookie", currentCookie);
        return c;
    }

    private static String enc(String s) {
        return Base64.encodeToString(s.getBytes(StandardCharsets.UTF_8), Base64.URL_SAFE | Base64.NO_WRAP);
    }

    private static String nvl(String s) { return s == null ? "" : s; }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 8192) break;
        }
        return b.size() == 0 && c == -1 ? null : b.toString("UTF-8");
    }

    private static void respond(OutputStream out, String status, String ctype, byte[] body) throws IOException {
        out.write(("HTTP/1.1 " + status + "\r\nContent-Type: " + ctype +
                "\r\nContent-Length: " + body.length + "\r\nAccess-Control-Allow-Origin: *\r\n" +
                "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }

    @Override public void onDestroy() {
        try { if (server != null) server.close(); } catch (Exception ignored) {}
        if (pool != null) pool.shutdownNow();
        super.onDestroy();
    }
}
