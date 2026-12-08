package com.gstar.recorder;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 多直播间并发录制服务：每个会话一条独立线程、独立输出文件、独立通知与状态。
 * 与单录制 RecordService 完全隔离，互不干扰。
 *
 * 会话状态通过广播 ACTION_MULTI_STATE 发出（JSON 数组），UI 层订阅刷新。
 */
public class MultiRecordService extends Service {

    private static final String TAG = "GstarMulti";
    private static final String CHANNEL = "gstar_multi";
    private static final int NOTI_BASE = 8100;   // 每个会话一个通知：NOTI_BASE + slot

    public static final String ACTION_ADD = "com.gstar.multi.ADD";
    public static final String ACTION_STOP_ONE = "com.gstar.multi.STOP_ONE";
    public static final String ACTION_STOP_ALL = "com.gstar.multi.STOP_ALL";
    public static final String ACTION_STATE = "com.gstar.multi.STATE";
    public static final String EXTRA_SESSION = "sessionId";

    private final Map<String, Session> sessions = new ConcurrentHashMap<String, Session>();
    private int slotCounter = 0;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "多直播间录制",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("每个直播间的独立录制状态");
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_STICKY;
        String action = intent.getAction();
        if (ACTION_ADD.equals(action)) {
            String id = intent.getStringExtra(EXTRA_SESSION);
            if (id == null || id.isEmpty()) id = String.valueOf(System.currentTimeMillis());
            Session s = new Session(id);
            s.platform = nvl(intent.getStringExtra("platform"));
            s.input = nvl(intent.getStringExtra("input"));
            s.direct = nvl(intent.getStringExtra("direct"));
            s.cookie = nvl(intent.getStringExtra("cookie"));
            s.label = nvl(intent.getStringExtra("label"));
            s.qn = intent.getIntExtra("qn", 10000);
            if (s.label.isEmpty()) s.label = s.input.isEmpty() ? s.direct : s.input;
            s.slot = ++slotCounter;
            foregroundKeepAlive();   // 常驻前台通知，防止被杀
            sessions.put(id, s);
            new Thread(s, "GstarMulti-" + s.slot).start();
            broadcastState();
        } else if (ACTION_STOP_ONE.equals(action)) {
            String id = intent.getStringExtra(EXTRA_SESSION);
            if (id != null) {
                Session s = sessions.get(id);
                if (s != null) s.stopFlag = true;
            }
        } else if (ACTION_STOP_ALL.equals(action)) {
            for (Session s : sessions.values()) s.stopFlag = true;
        }
        return START_STICKY;
    }

    /** 一个保活用的前台通知（服务级）；每个会话另有独立通知。 */
    private void foregroundKeepAlive() {
        try {
            PendingIntent pi = PendingIntent.getActivity(this, 0,
                    new Intent(this, MultiRecordActivity.class), pendingFlags());
            Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
            b.setSmallIcon(R.drawable.ic_stat)
                    .setContentTitle("Gstar录屏 · 多直播间录制")
                    .setContentText("正在同时录制多个直播间，点击管理")
                    .setContentIntent(pi)
                    .setOngoing(true).setOnlyAlertOnce(true);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTI_BASE, b.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTI_BASE, b.build());
            }
        } catch (Exception e) { Log.e(TAG, "foreground failed", e); }
    }

    private int pendingFlags() {
        int f = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) f |= PendingIntent.FLAG_IMMUTABLE;
        return f;
    }

    // ==================== 单个录制会话 ====================

    private final class Session implements Runnable {
        final String id;
        volatile boolean stopFlag = false;
        volatile String phase = "连接中";
        volatile String quality = "—";
        volatile long bytes = 0;
        volatile long lastGrow = System.currentTimeMillis();   // 最近一次真正写入数据的时间
        volatile long startAt = System.currentTimeMillis();
        volatile int reconnects = 0;
        volatile String lastError = "";
        volatile boolean autoEnd = false;   // 直播结束自动停止标记
        int slot;
        String platform, input, direct, cookie, label;
        int qn;

        Session(String id) { this.id = id; }

        @Override public void run() {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            LivePlatforms.Info info = null;
            try {
                info = resolve();
            } catch (Exception e) {
                lastError = msg(e);
                phase = "解析失败";
                notifyOne();
                broadcastState();
                finish();
                return;
            }
            if (info == null || info.urls.isEmpty()) {
                lastError = info == null ? "无流地址" : nvl(info.note);
                phase = "无流地址";
                notifyOne();
                broadcastState();
                finish();
                return;
            }
            quality = info.quality;

            File dir = getExternalFilesDir(android.os.Environment.DIRECTORY_MOVIES);
            if (dir == null) dir = getFilesDir();
            File folder = new File(dir, "Gstar录屏/多录制");
            if (!folder.exists()) folder.mkdirs();
            String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.CHINA).format(new Date());
            String safe = label.replaceAll("[\\\\/:*?\"<>|\\r\\n]", "_");
            if (safe.length() > 20) safe = safe.substring(0, 20);
            String ext = info.type == DouyinApi.TYPE_HLS ? ".ts" : ".flv";
            File raw = new File(folder, RecordService.platformName(platform) + "_" + safe + "_" + ts + ext);

            boolean wrote = false;
            int fail = 0;
            lastGrow = System.currentTimeMillis();
            try {
                OutputStream os = new BufferedOutputStream(new FileOutputStream(raw), 256 * 1024);
                try {
                    if (info.type == DouyinApi.TYPE_HLS) {
                        wrote = pumpHls(info, os);
                    } else {
                        for (String u : info.urls) {
                            if (stopFlag) break;
                            if (pumpFlv(u, info, os, wrote)) { wrote = true; break; }
                        }
                    }
                    long idle = System.currentTimeMillis() - lastGrow;
                    // 直播结束自动停止：长时无新数据
                    if (!stopFlag && wrote && idle > 60000L) autoEnd = true;
                } finally {
                    try { os.flush(); os.close(); } catch (Exception ignored) {}
                }
            } catch (Exception e) {
                lastError = msg(e);
            }

            if (wrote && bytes > 0) {
                phase = "生成 MP4";
                broadcastState();
                convertAndSave(raw, info.type, folder);
            } else {
                if (raw.exists()) raw.delete();
                phase = "未录制到数据";
            }
            finish();
        }

        private LivePlatforms.Info resolve() {
            if ("douyin".equals(platform)) {
                LivePlatforms.Info r = new LivePlatforms.Info();
                String u = "";
                if (LivePlatforms.isStreamUrl(direct)) u = direct;
                else if (LivePlatforms.isStreamUrl(input)) u = input;
                if (!u.isEmpty()) {
                    r.urls.add(u);
                    r.type = LivePlatforms.isDirectType(u) ? DouyinApi.TYPE_HLS : DouyinApi.TYPE_FLV;
                }
                r.quality = "源流原画";
                r.referer = "https://live.douyin.com/";
                r.ua = DouyinApi.UA;
                r.roomKey = input;
                if (r.urls.isEmpty()) r.note = "抖音请填流地址直录";
                return r;
            }
            return LivePlatforms.resolve(platform, input, direct, cookie);
        }

        private boolean pumpFlv(String url, LivePlatforms.Info info, OutputStream os, boolean skipHeader) throws Exception {
            HttpURLConnection c = null;
            InputStream in = null;
            try {
                if ("bili".equals(platform)) c = BiliApi.openFlv(url, info.cookie);
                else if ("douyin".equals(platform)) c = DouyinApi.openFlv(url, info.cookie);
                else c = LivePlatforms.openFlv(url, info.referer, info.ua, info.cookie);
                int code = c.getResponseCode();
                if (code != 200) { lastError = "HTTP " + code; return false; }
                in = new BufferedInputStream(c.getInputStream(), 64 * 1024);
                byte[] buf = new byte[64 * 1024];
                if (skipHeader) {
                    byte[] head = new byte[13];
                    int off = 0;
                    while (off < 13) { int n = in.read(head, off, 13 - off); if (n < 0) break; off += n; }
                    if (!(off == 13 && head[0] == 'F' && head[1] == 'L' && head[2] == 'V') && off > 0) {
                        os.write(head, 0, off); bytes += off; lastGrow = System.currentTimeMillis();
                    }
                }
                phase = "录制中";
                while (!stopFlag) {
                    int n = in.read(buf);
                    if (n < 0) break;
                    if (n > 0) { os.write(buf, 0, n); bytes += n; lastGrow = System.currentTimeMillis(); tick(); }
                }
                os.flush();
                return true;
            } finally {
                if (in != null) try { in.close(); } catch (Exception ignored) {}
                if (c != null) c.disconnect();
            }
        }

        private boolean pumpHls(LivePlatforms.Info info, OutputStream os) throws Exception {
            String playlist = info.urls.get(0);
            java.util.Set<String> seen = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
            int empty = 0;
            boolean got = false;
            boolean mapWritten = false;   // init 段（EXT-X-MAP）只写一次，独立于分片去重集合
            while (!stopFlag) {
                byte[] body = DouyinApi.getBytes(playlist, info.referer, info.cookie);
                String text = new String(body, "UTF-8");
                if (!text.contains("#EXTM3U")) { lastError = "播放列表异常"; return got; }
                String variant = DouyinApi.pickVariant(text, playlist);
                if (variant != null) { playlist = variant; continue; }
                if (!mapWritten) {
                    java.util.regex.Matcher mm = java.util.regex.Pattern.compile("#EXT-X-MAP:[^\\n]*URI=\"([^\"]+)\"").matcher(text);
                    if (mm.find()) {
                        byte[] init = DouyinApi.getBytes(DouyinApi.absUrl(playlist, mm.group(1)), info.referer, info.cookie);
                        os.write(init); bytes += init.length; got = true; lastGrow = System.currentTimeMillis();
                    }
                    mapWritten = true;
                }
                int fresh = 0;
                for (String line : text.split("\\r?\\n")) {
                    if (stopFlag) break;
                    String seg = DouyinApi.absUrl(playlist, line);
                    if (seg.isEmpty() || seen.contains(seg)) continue;
                    try {
                        byte[] b = DouyinApi.getBytes(seg, info.referer, info.cookie);
                        if (b.length > 0) { os.write(b); bytes += b.length; got = true; fresh++; lastGrow = System.currentTimeMillis(); tick(); }
                    } catch (Exception e) { lastError = "分片失败"; }
                    seen.add(seg);
                    if (seen.size() > 5000) seen.clear();
                }
                if (text.contains("#EXT-X-ENDLIST")) { os.flush(); return got; }
                empty = fresh == 0 ? empty + 1 : 0;
                if (empty >= 12) return got;
                Thread.sleep(3000);
            }
            return got;
        }

        private void convertAndSave(File raw, int type, File folder) {
            File mp4 = null;
            try {
                String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.CHINA).format(new Date());
                String safe = label.replaceAll("[\\\\/:*?\"<>|\\r\\n]", "_");
                mp4 = new File(folder, RecordService.platformName(platform) + "_" + safe + "_" + ts + ".mp4");
                FlvRemuxer.Result r;
                // try-with-resources：任何异常路径都保证关闭输出流
                try (OutputStream os = new BufferedOutputStream(new FileOutputStream(mp4), 256 * 1024)) {
                    FlvRemuxer.Source src = new FlvRemuxer.Source() {
                        @Override public InputStream open() throws Exception { return new FileInputStream(raw); }
                    };
                    r = (type == DouyinApi.TYPE_HLS)
                            ? TsRemuxer.convert(src, os, System.currentTimeMillis() - startAt)
                            : FlvRemuxer.convert(src, os, System.currentTimeMillis() - startAt);
                }
                if (r.ok && mp4.length() > 0) {
                    Prefs.Item it = new Prefs.Item();
                    it.name = mp4.getName();
                    it.path = mp4.getAbsolutePath();
                    it.uri = "";
                    it.size = mp4.length();
                    it.duration = System.currentTimeMillis() - startAt;
                    it.time = System.currentTimeMillis();
                    it.quality = quality;
                    Prefs.addFile(MultiRecordService.this, it);
                    if (!Prefs.keepSource(MultiRecordService.this)) raw.delete();
                    phase = "完成";
                } else {
                    phase = "完成(原始码流)";
                    lastError = r.message;
                }
            } catch (Exception e) {
                phase = "完成(原始码流)";
                lastError = msg(e);
                if (mp4 != null && mp4.exists()) mp4.delete();   // 清理半成品，原始码流仍在
            }
        }

        private void tick() {
            long now = System.currentTimeMillis();
            if (now - lastTick >= 1500) {
                lastTick = now;
                notifyOne();
                broadcastState();
            }
        }
        private long lastTick = 0;

        private void notifyOne() {
            try {
                PendingIntent pi = PendingIntent.getActivity(MultiRecordService.this, slot,
                        new Intent(MultiRecordService.this, MultiRecordActivity.class), pendingFlags());
                Intent si = new Intent(ACTION_STOP_ONE, null);
                si.setClass(MultiRecordService.this, MultiRecordService.class);
                si.putExtra(EXTRA_SESSION, id);
                PendingIntent spi = PendingIntent.getService(MultiRecordService.this, slot, si, pendingFlags());
                Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        ? new Notification.Builder(MultiRecordService.this, CHANNEL) : new Notification.Builder(MultiRecordService.this);
                b.setSmallIcon(R.drawable.ic_stat)
                        .setContentTitle(RecordService.platformName(platform) + " · " + label)
                        .setContentText(phase + " · " + RecordService.fmtSize(bytes))
                        .setContentIntent(pi).setOnlyAlertOnce(true)
                        .addAction(R.drawable.ic_stat_stop, "停止", spi);
                NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.notify(NOTI_BASE + slot, b.build());
            } catch (Exception ignored) {}
        }

        private void finish() {
            if (autoEnd) phase = "直播已结束 · 已保存";
            notifyOne();                 // 先发一条完成态通知（通知栏保留完成信息）
            sessions.remove(id);         // 从会话表移除
            broadcastState();            // 再广播：数组里已不含本会话，UI 据此清理该行
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            // 延迟撤销会话通知，让完成状态短暂可见
            if (nm != null) {
                android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
                h.postDelayed(new Runnable() {
                    @Override public void run() {
                        NotificationManager m = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                        if (m != null) m.cancel(NOTI_BASE + slot);
                    }
                }, 5000);
            }
            if (sessions.isEmpty()) stopSelf();
        }
    }

    // ==================== 状态广播 ====================

    private void broadcastState() {
        try {
            org.json.JSONArray arr = new org.json.JSONArray();
            for (Session s : sessions.values()) {
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("id", s.id);
                o.put("platform", s.platform);
                o.put("label", s.label);
                o.put("phase", s.phase);
                o.put("quality", s.quality);
                o.put("bytes", s.bytes);
                o.put("duration", System.currentTimeMillis() - s.startAt);
                o.put("error", s.lastError);
                arr.put(o);
            }
            Intent i = new Intent(ACTION_STATE).putExtra("data", arr.toString());
            sendBroadcast(i);
        } catch (Exception ignored) {}
    }

    private static String nvl(String s) { return s == null ? "" : s; }
    private static String msg(Throwable e) {
        String m = e.getMessage();
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
    }

    @Override public void onDestroy() {
        for (Session s : sessions.values()) s.stopFlag = true;
        super.onDestroy();
    }
}
