package com.gstar.recorder;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.IBinder;
import android.os.Process;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 前台服务：拉取 HTTP-FLV / HLS 原始码流直接落盘，录完自动无损重封装为 MP4。 */
public class RecordService extends Service {

    public static final String ACTION_START = "com.gstar.recorder.action.START";
    public static final String ACTION_STOP = "com.gstar.recorder.action.STOP";
    public static final String ACTION_STATE = "com.gstar.recorder.action.STATE";

    private static final String CHANNEL = "gstar_recording";
    private static final int NOTI_ID = 1001;
    private static final String TAG = "GstarRecord";
    private static final int IO_BUFFER = 256 * 1024;
    // 正则预编译：HLS 每轮拉列表都要用，避免反复 compile
    private static final Pattern P_MAP = Pattern.compile("#EXT-X-MAP:[^\\n]*URI=\"([^\"]+)\"");
    private static final Pattern P_TARGET = Pattern.compile("#EXT-X-TARGETDURATION:(\\d+)");
    private static final Pattern P_LINES = Pattern.compile("\\r?\\n");

    public static volatile boolean running = false;
    public static volatile boolean converting = false;
    public static volatile String status = "准备就绪";
    public static volatile String quality = "—";
    public static volatile String roomLabel = "";
    public static volatile String currentPath = "";
    public static volatile String platform = "bili";
    public static volatile long bytes = 0;
    public static volatile long startAt = 0;
    public static volatile double kbps = 0;
    public static volatile int reconnects = 0;
    public static volatile String lastError = "";

    private volatile boolean stopFlag = false;
    private volatile HttpURLConnection currentConn;
    private Thread worker;
    private OutputStream out;
    private Uri mediaUri;          // MediaStore 记录
    private Uri outUri;            // 本次源文件的 Uri（SAF 或 MediaStore）
    private File outFile;          // 本次源文件的 File（应用私有目录兜底）
    private String fileName = "";
    private String baseName = "";
    private String cookie = "";
    private long roomId;
    private int qn = 10000;
    private String codec = "0";

    private String input = "";
    private String directUrl = "";
    private String roomKey = "";
    private String anchorUname = "";
    private String anchorTitle = "";
    private int streamType = DouyinApi.TYPE_FLV;

    // 输出设置
    private String treeUri = "";
    private String saveLabel = "";
    private boolean mp4On = true;
    private boolean keepSource = false;
    private String doneName = "";
    private long doneSize = 0;

    private boolean outputOpened = false;
    private long lastBytes, lastAt, lastNotifyAt;
    private volatile boolean autoEnded = false;   // 是否因检测到直播结束而自动停止

    private static final class Src {
        final List<String> urls = new ArrayList<String>();
        int type = DouyinApi.TYPE_FLV;
        String quality = "原画";
        String codec = "avc";
        String referer = "https://live.bilibili.com/";
        String ua = "";
        String streamCookie = "";
    }

    /** 无损封装转换的结果。 */
    private static final class Conv {
        boolean ok;
        String name = "", path = "", uri = "", msg = "";
        long size;
    }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "录制状态",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("显示直播录制进度与控制按钮");
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) { stopSelf(); return START_NOT_STICKY; }
        String action = intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopRecording();
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(action) && !running) {
            platform = intent.getStringExtra("platform");
            if (platform == null) platform = "bili";
            roomId = intent.getLongExtra("roomId", 0);
            qn = intent.getIntExtra("qn", 10000);
            codec = intent.getStringExtra("codec");
            if (codec == null) codec = "0";
            cookie = intent.getStringExtra("cookie");
            if (cookie == null) cookie = "";
            roomLabel = intent.getStringExtra("label");
            if (roomLabel == null || roomLabel.length() == 0) roomLabel = String.valueOf(roomId);

            input = intent.getStringExtra("input");
            if (input == null) input = "";
            directUrl = intent.getStringExtra("directUrl");
            if (directUrl == null) directUrl = "";
            roomKey = intent.getStringExtra("roomKey");
            if (roomKey == null || roomKey.length() == 0) {
                roomKey = "bili".equals(platform) ? String.valueOf(roomId) : input;
            }
            anchorUname = intent.getStringExtra("uname");
            if (anchorUname == null) anchorUname = "";
            anchorTitle = intent.getStringExtra("title");
            if (anchorTitle == null) anchorTitle = "";

            treeUri = Prefs.getSaveTree(this);
            saveLabel = Prefs.getSaveLabel(this);
            mp4On = Prefs.mp4Enabled(this);
            keepSource = Prefs.keepSource(this);

            boolean valid = "bili".equals(platform)
                    ? roomId > 0
                    : (input.length() > 0 || directUrl.length() > 0);
            if (!valid) { stopSelf(); return START_NOT_STICKY; }

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTI_ID, buildNotification(),
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
                } else {
                    startForeground(NOTI_ID, buildNotification());
                }
            } catch (Exception e) { Log.e(TAG, "startForeground failed", e); }

            running = true;
            converting = false;
            stopFlag = false;
            autoEnded = false;
            outputOpened = false;
            out = null;
            mediaUri = null;
            outUri = null;
            outFile = null;
            currentPath = "";
            doneName = "";
            streamType = DouyinApi.TYPE_FLV;
            bytes = 0; kbps = 0; reconnects = 0; lastError = "";
            startAt = System.currentTimeMillis();
            lastAt = startAt; lastBytes = 0;
            status = "连接中";
            quality = "请求中";
            worker = new Thread(new Runnable() {
                @Override public void run() { recordLoop(); }
            }, "GstarRecorder");
            worker.start();
            broadcast();
        }
        return START_STICKY;
    }

    /** 按平台取流，返回统一结构；顺带把标题换成 UP 主名字。 */
    private Src fetchSrc() throws Exception {
        if ("bili".equals(platform)) {
            // B站：无论用户有没有点「解析」，都取一次主播昵称作为标题与文件名
            try {
                String n = BiliApi.anchorName(roomId, cookie);
                if (n.length() > 0) { anchorUname = n; roomLabel = n; }
            } catch (Exception ignored) {}
            BiliApi.StreamInfo st;
            try {
                st = BiliApi.fetchStream(roomId, qn, codec, cookie);
            } catch (Exception e) {
                Log.w(TAG, "主接口失败，尝试备用接口", e);
                st = BiliApi.legacy(roomId, qn, cookie);
            }
            Src s = new Src();
            s.type = DouyinApi.TYPE_FLV;
            s.quality = st.qnDesc + " · qn" + st.actualQn + " · " + st.codec.toUpperCase(Locale.ROOT);
            s.codec = st.codec;
            s.streamCookie = cookie;
            s.urls.addAll(st.urls);
            return s;
        }
        if ("douyin".equals(platform)) {
            DouyinApi.Result r = DouyinApi.resolve(input, directUrl, cookie);
            if (r.uname.length() > 0) { anchorUname = r.uname; roomLabel = r.uname; }
            if (r.title.length() > 0) anchorTitle = r.title;
            if (r.roomKey.length() > 0) roomKey = r.roomKey;
            Src s = new Src();
            s.type = r.type;
            s.quality = r.quality;
            s.codec = r.codec;
            s.referer = r.referer;
            s.streamCookie = r.cookie;
            s.urls.addAll(r.urls);
            if (s.urls.isEmpty()) throw new Exception("未获取到流地址，请粘贴 FLV / m3u8 直录");
            return s;
        }
        // 快手 / 虎牙 / 斗鱼
        LivePlatforms.Info r = LivePlatforms.resolve(platform, input, directUrl, cookie);
        if (r.urls.isEmpty()) {
            throw new Exception(r.note.length() > 0 ? r.note : "未获取到流地址，请粘贴 FLV / m3u8 直录");
        }
        if (r.uname.length() > 0) { anchorUname = r.uname; roomLabel = r.uname; }
        if (r.title.length() > 0) anchorTitle = r.title;
        if (r.roomKey.length() > 0) roomKey = r.roomKey;
        Src s = new Src();
        s.type = r.type;
        s.quality = r.quality;
        s.codec = "avc";
        s.referer = r.referer;
        s.ua = r.ua;
        s.streamCookie = r.cookie;
        s.urls.addAll(r.urls);
        return s;
    }

    private void recordLoop() {
        // 拉流与转封装（两遍扫描是 CPU 密集）都在本线程：放进后台调度组，别和 UI 抢 CPU
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
        boolean wroteAny = false;
        int fail = 0;
        final Set<String> seen = new LinkedHashSet<String>();
        final LinkedList<String> order = new LinkedList<String>();
        long lastDataAt = System.currentTimeMillis(); // 最近一次真正写出字节的时刻
        int endVotes = 0;                              // 连续判定「直播已结束」的次数，防抖动

        while (!stopFlag) {
            long cycleStartBytes = bytes;
            Src src = null;
            try {
                src = fetchSrc();
            } catch (Exception e) {
                lastError = e.getMessage() == null ? "取流失败" : e.getMessage();
                status = "取流失败：" + lastError;
                broadcast();
            }

            if (src != null && !src.urls.isEmpty()) {
                streamType = src.type;
                quality = src.quality;
                try {
                    if (!outputOpened) {
                        openOutput();
                        if (out == null) throw new Exception("输出流为空，无法写入文件");
                        outputOpened = true;
                    }
                } catch (Exception e) {
                    lastError = "创建文件失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
                    status = lastError;
                    broadcast();
                    finish();
                    return;
                }
                status = "录制中";
                broadcast();

                boolean ok = false;
                try {
                    if (src.type == DouyinApi.TYPE_HLS) {
                        ok = pumpHls(src, seen, order);
                        if (ok) wroteAny = true;
                    } else {
                        for (int i = 0; i < src.urls.size() && !stopFlag; i++) {
                            if (pumpFlv(src.urls.get(i), wroteAny, src)) {
                                ok = true; wroteAny = true; break;
                            }
                        }
                    }
                } catch (InterruptedException ie) {
                    break;
                } catch (Exception e) {
                    if (stopFlag) break;
                    lastError = e.getMessage() == null ? "连接中断" : e.getMessage();
                }
                if (stopFlag) break;
                if (ok) fail = 0; else fail++;
            } else {
                fail++;
            }

            // 本轮是否真正拉到了新数据
            boolean grew = bytes > cycleStartBytes;
            if (grew) lastDataAt = System.currentTimeMillis();
            if (stopFlag) break;

            // 直播结束检测：区分临时断流（续录）与主播真正下播（自动停止并保存）
            if (liveEnded(lastDataAt, grew, wroteAny)) {
                endVotes++;
            } else {
                endVotes = 0;
            }
            if (endVotes >= 2) {
                autoEnded = true;
                status = "直播已结束 · 正在保存…";
                broadcast();
                break;
            }

            status = "续流中（第 " + (reconnects + 1) + " 次）";
            reconnects++;
            broadcast();
            long wait = Math.min(1500L + fail * 1500L, 12000L);
            try { Thread.sleep(wait); } catch (InterruptedException ie) { break; }
        }
        finish();
    }

    /** 判定本轮续流是临时断流还是直播已结束。可查平台以官方状态为准；抖音/斗鱼/流地址直录用长时间无数据保守判定。 */
    private boolean liveEnded(long lastDataAt, boolean grew, boolean wroteAny) {
        if (grew) return false;
        long idle = System.currentTimeMillis() - lastDataAt;
        if (idle < 3000L) return false;
        int live = LivePlatforms.isLive(platform, input, cookie);
        if (live >= 0) {
            return live == 0 && idle >= 6000L;
        }
        if (wroteAny) return idle >= 60000L;
        return idle >= 90000L;
    }

    /** HTTP-FLV：打开长连接，原始字节直写文件。 */
    private boolean pumpFlv(String url, boolean skipFlvHeader, Src src) throws Exception {
        OutputStream os = requireOut();
        HttpURLConnection c = null;
        InputStream in = null;
        try {
            c = openFlvConn(url, src);
            currentConn = c;
            int code = c.getResponseCode();
            if (code != 200) {
                lastError = "CDN 返回 HTTP " + code;
                return false;
            }
            // 包装缓冲：HttpURLConnection 自带缓冲只有几 KB，长连接下减少系统调用
            in = new BufferedInputStream(c.getInputStream(), 64 * 1024);
            byte[] buf = new byte[64 * 1024];

            if (skipFlvHeader) {
                byte[] head = new byte[13];
                int off = 0;
                while (off < 13) {
                    int n = in.read(head, off, 13 - off);
                    if (n < 0) break;
                    off += n;
                }
                boolean isFlvHeader = off == 13 && head[0] == 'F' && head[1] == 'L' && head[2] == 'V';
                if (!isFlvHeader && off > 0) {
                    os.write(head, 0, off);
                    bytes += off;
                }
            }

            while (!stopFlag) {
                int n = in.read(buf);
                if (n < 0) break;
                if (n > 0) {
                    os.write(buf, 0, n);
                    bytes += n;
                    tickRate();
                }
            }
            os.flush();
            return true;
        } finally {
            if (in != null) { try { in.close(); } catch (Exception ignored) {} }
            if (c != null) { try { c.disconnect(); } catch (Exception ignored) {} }
            currentConn = null;
        }
    }

    private HttpURLConnection openFlvConn(String url, Src src) throws Exception {
        if ("bili".equals(platform)) return BiliApi.openFlv(url, src.streamCookie);
        if ("douyin".equals(platform)) return DouyinApi.openFlv(url, src.streamCookie);
        return LivePlatforms.openFlv(url, src.referer, src.ua, src.streamCookie);
    }

    /** HLS：循环拉取 m3u8，按顺序下载分片并拼接写入同一文件。 */
    private boolean pumpHls(Src src, Set<String> seen, LinkedList<String> order) throws Exception {
        OutputStream os = requireOut();
        String playlist = src.urls.get(0);
        boolean initWritten = false;
        boolean gotAny = false;
        int emptyRounds = 0;

        while (!stopFlag) {
            byte[] body = DouyinApi.getBytes(playlist, src.referer, src.streamCookie);
            String text = new String(body, "UTF-8");
            if (!text.contains("#EXTM3U")) {
                lastError = "播放列表格式异常";
                return gotAny;
            }
            String variant = DouyinApi.pickVariant(text, playlist);
            if (variant != null) { playlist = variant; continue; }

            if (!initWritten) {
                Matcher mm = P_MAP.matcher(text);
                if (mm.find()) {
                    String initUrl = DouyinApi.absUrl(playlist, mm.group(1));
                    byte[] init = DouyinApi.getBytes(initUrl, src.referer, src.streamCookie);
                    os.write(init);
                    bytes += init.length;
                    gotAny = true;
                }
                initWritten = true;
            }

            int newSegs = 0;
            for (String line : P_LINES.split(text)) {
                if (stopFlag) break;
                String segUrl = DouyinApi.absUrl(playlist, line);
                if (segUrl.length() == 0 || seen.contains(segUrl)) continue;
                try {
                    byte[] seg = DouyinApi.getBytes(segUrl, src.referer, src.streamCookie);
                    if (seg.length > 0) {
                        os.write(seg);
                        bytes += seg.length;
                        gotAny = true;
                        newSegs++;
                        tickRate();
                    }
                } catch (Exception e) {
                    lastError = "分片下载失败：" + e.getMessage();
                }
                seen.add(segUrl);
                order.add(segUrl);
                if (order.size() > 4000) {
                    for (int k = 0; k < 1000; k++) {
                        String old = order.removeFirst();
                        seen.remove(old);
                    }
                }
            }

            if (text.contains("#EXT-X-ENDLIST")) {
                os.flush();
                stopFlag = true;
                return gotAny;
            }
            emptyRounds = newSegs == 0 ? emptyRounds + 1 : 0;
            if (emptyRounds >= 12) {
                lastError = "播放列表长时间未更新";
                return gotAny;
            }
            Thread.sleep(targetDuration(text));
        }
        return gotAny;
    }

    private int targetDuration(String text) {
        Matcher m = P_TARGET.matcher(text);
        int sec = 2;
        if (m.find()) { try { sec = Integer.parseInt(m.group(1)); } catch (Exception ignored) {} }
        if (sec < 1) sec = 1;
        if (sec > 10) sec = 10;
        return Math.max(500, sec * 1000 - 200);
    }

    private void tickRate() {
        long now = System.currentTimeMillis();
        if (now - lastAt >= 1000) {
            kbps = (bytes - lastBytes) * 8.0 / ((now - lastAt) / 1000.0) / 1000.0;
            lastBytes = bytes;
            lastAt = now;
            status = "录制中";
            // 周期数据不再发全局广播：前台界面按 1s 轮询直接读这些内存字段，
            // 状态突变（取流失败/开始/续流/完成）才 broadcast，省掉每秒一次 Binder 事务。
            // 通知栏重建（PendingIntent + Notification 对象）比广播贵，降到 2 秒一次
            if (now - lastNotifyAt >= 2000) {
                lastNotifyAt = now;
                updateNotification();
            }
        }
    }

    private OutputStream requireOut() throws Exception {
        OutputStream o = out;
        if (o == null) throw new Exception("录制文件输出流未就绪，请停止后重新开始录制");
        return o;
    }

    /* ---------------- 输出文件（支持 SAF 自定义目录） ---------------- */

    /** 创建录制文件并直接为 out 赋值，三级兜底，任何一级失败都不会把 out 留成 null。 */
    private void openOutput() throws Exception {
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.CHINA).format(new Date());
        String safe = roomLabel.replaceAll("[\\\\/:*?\"<>|\\r\\n]", "_").trim();
        if (safe.length() > 24) safe = safe.substring(0, 24);
        if (safe.length() == 0) safe = "live";
        String plat = platformName(platform);
        String ext = streamType == DouyinApi.TYPE_HLS ? ".ts" : ".flv";
        String mime = streamType == DouyinApi.TYPE_HLS ? "video/mp2t" : "video/x-flv";
        baseName = plat + "_" + safe + "_" + ts;
        fileName = baseName + ext;

        // 1) 用户自选目录（SAF，可写任意位置，含 SD 卡，无需存储权限）
        if (treeUri.length() > 0) {
            try {
                Uri doc = createInTree(mime, fileName);
                if (doc != null) {
                    OutputStream o = getContentResolver().openOutputStream(doc);
                    if (o != null) {
                        outUri = doc;
                        out = new BufferedOutputStream(o, IO_BUFFER);
                        currentPath = (saveLabel.length() > 0 ? saveLabel : "自定义目录") + "/" + fileName;
                        return;
                    }
                    DocumentsContract.deleteDocument(getContentResolver(), doc);
                }
            } catch (Exception e) {
                Log.w(TAG, "自定义目录不可用，回退：" + e.getMessage());
            }
        }

        String msError = "";
        // 2) MediaStore（Android 10+）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Video.Media.DISPLAY_NAME, fileName);
                cv.put(MediaStore.Video.Media.MIME_TYPE, mime);
                cv.put(MediaStore.Video.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_MOVIES + "/Gstar录屏");
                mediaUri = getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
                if (mediaUri != null) {
                    OutputStream o = getContentResolver().openOutputStream(mediaUri);
                    if (o != null) {
                        outUri = mediaUri;
                        currentPath = "Movies/Gstar录屏/" + fileName;
                        out = new BufferedOutputStream(o, IO_BUFFER);
                        return;
                    }
                    msError = "MediaStore 返回的流为空";
                } else msError = "MediaStore 未返回 Uri";
            } catch (Exception e) {
                msError = e.getMessage() == null ? e.toString() : e.getMessage();
                Log.w(TAG, "MediaStore 回退：" + msError, e);
            }
        } else {
            try {
                File dir = new File(Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_MOVIES), "Gstar录屏");
                if (!dir.exists() && !dir.mkdirs()) throw new Exception("无法创建目录 " + dir);
                File f = new File(dir, fileName);
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Video.Media.DISPLAY_NAME, fileName);
                cv.put(MediaStore.Video.Media.MIME_TYPE, mime);
                cv.put(MediaStore.Video.Media.DATA, f.getAbsolutePath());
                mediaUri = getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
                if (mediaUri != null) {
                    OutputStream o = getContentResolver().openOutputStream(mediaUri);
                    if (o != null) {
                        outUri = mediaUri;
                        currentPath = f.getAbsolutePath();
                        out = new BufferedOutputStream(o, IO_BUFFER);
                        return;
                    }
                }
                msError = "MediaStore 返回的流为空";
            } catch (Exception e) {
                msError = e.getMessage() == null ? e.toString() : e.getMessage();
            }
        }

        if (mediaUri != null) {
            try { getContentResolver().delete(mediaUri, null, null); } catch (Exception ignored) {}
            mediaUri = null;
        }

        // 3) 应用私有外部目录，永远可写
        File base = getExternalFilesDir(Environment.DIRECTORY_MOVIES);
        if (base == null) throw new Exception("外部存储不可用（" + msError + "），无法创建录制文件");
        File dir = new File(base, "Gstar录屏");
        if (!dir.exists() && !dir.mkdirs()) throw new Exception("无法创建录制目录 " + dir);
        File f = new File(dir, fileName);
        outFile = f;
        outUri = null;
        currentPath = f.getAbsolutePath();
        out = new BufferedOutputStream(new FileOutputStream(f), IO_BUFFER);
    }

    /** 在 SAF 目录树里创建一个文档。 */
    private Uri createInTree(String mime, String displayName) throws Exception {
        Uri tree = Uri.parse(treeUri);
        String id = DocumentsContract.getTreeDocumentId(tree);
        Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, id);
        return DocumentsContract.createDocument(getContentResolver(), parent, mime, displayName);
    }

    private void closeOutput() {
        if (out != null) {
            try { out.flush(); out.close(); } catch (Exception ignored) {}
            out = null;
        }
        if (mediaUri != null) {
            try {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Video.Media.SIZE, bytes);
                cv.put(MediaStore.Video.Media.IS_PENDING, 0);
                getContentResolver().update(mediaUri, cv, null, null);
            } catch (Exception ignored) {}
        }
    }

    /* ---------------- 录制结束 → 自动生成 MP4 ---------------- */

    private void finish() {
        closeOutput();
        long dur = System.currentTimeMillis() - startAt;
        String finalName = fileName;
        String finalPath = currentPath;
        String finalUri = outUri == null ? "" : outUri.toString();
        long finalSize = bytes;

        if (bytes > 0) {
            if (mp4On) {
                converting = true;
                status = "正在生成 MP4…";
                broadcast();
                updateNotification();
                Conv c = convertToMp4();
                if (c.ok) {
                    finalName = c.name;
                    finalPath = c.path;
                    finalUri = c.uri;
                    finalSize = c.size;
                    lastError = "";
                } else {
                    lastError = c.msg;   // 转换失败：保留原始 FLV/TS，绝不丢数据
                }
                converting = false;
            }

            Prefs.Item it = new Prefs.Item();
            it.name = finalName;
            it.path = finalPath;
            it.uri = finalUri;
            it.size = finalSize;
            it.duration = dur;
            it.time = System.currentTimeMillis();
            it.quality = quality;
            Prefs.addFile(this, it);

            Prefs.Anchor a = new Prefs.Anchor();
            a.platform = platform;
            a.room = roomKey;
            a.uname = anchorUname.length() > 0 ? anchorUname
                    : ("bili".equals(platform) ? ("房间" + roomId) : (platformName(platform) + "直播"));
            a.title = anchorTitle;
            a.quality = quality;
            a.qn = qn;
            a.codec = codec;
            a.time = System.currentTimeMillis();
            Prefs.addAnchor(this, a);

            doneName = finalName;
            doneSize = finalSize;
            notifyDone();
        } else {
            deleteSource();
        }

        running = false;
        if (bytes > 0) {
            String suffix = lastError.length() > 0 ? "（" + lastError + "）" : "";
            String head = autoEnded ? "直播已结束 · 自动保存 · " : "录制完成 · ";
            status = head + (finalName.endsWith(".mp4") ? "已生成 MP4" : "原始码流") + suffix;
        } else {
            status = "未录制到数据" + (lastError.length() > 0 ? "：" + lastError : "");
        }
        broadcast();
        stopForeground(true);
        stopSelf();
    }

    private Conv convertToMp4() {
        Conv c = new Conv();
        String tsPart = baseName.length() > 0 ? baseName.substring(baseName.lastIndexOf('_') + 1) : "";
        String mp4Name = roomLabel.replaceAll("[\\\\/:*?\"<>|\\r\\n]", "_").trim();
        if (mp4Name.length() > 24) mp4Name = mp4Name.substring(0, 24);
        if (mp4Name.length() == 0) mp4Name = "Gstar录屏";
        mp4Name = mp4Name + "_" + (tsPart.length() > 0 ? tsPart : "live") + ".mp4";

        final Uri srcSafUri = outUri;
        final File srcFile = outFile;
        final Uri srcMediaUri = mediaUri;
        OutputStream dst = null;
        Uri dstUri = null;
        File dstFile = null;
        CountingOutputStream counter = null;

        try {
            // 输入源：每次 open() 都返回全新流（remux 需要两遍扫描）
            FlvRemuxer.Source src = new FlvRemuxer.Source() {
                @Override public InputStream open() throws Exception {
                    InputStream raw;
                    if (srcFile != null) raw = new FileInputStream(srcFile);
                    else {
                        Uri u = srcSafUri != null ? srcSafUri : srcMediaUri;
                        if (u == null) throw new IOException("源文件 Uri 丢失");
                        raw = getContentResolver().openInputStream(u);
                        if (raw == null) throw new IOException("无法打开源文件");
                    }
                    // remux 要读两遍源文件，缓冲能大幅减少 SAF / 磁盘的小块读取
                    return new BufferedInputStream(raw, IO_BUFFER);
                }
            };

            if (treeUri.length() > 0) {
                try {
                    dstUri = createInTree("video/mp4", mp4Name);
                    if (dstUri != null) dst = getContentResolver().openOutputStream(dstUri);
                } catch (Exception e) {
                    Log.w(TAG, "自定义目录写 MP4 失败，回退", e);
                    dstUri = null;
                }
            }
            if (dst == null && srcFile != null) {
                dstFile = new File(srcFile.getParentFile(), mp4Name);
                dst = new FileOutputStream(dstFile);
            }
            if (dst == null) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Video.Media.DISPLAY_NAME, mp4Name);
                cv.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
                cv.put(MediaStore.Video.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_MOVIES + "/Gstar录屏");
                dstUri = getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
                if (dstUri == null) throw new IOException("无法创建 MP4 文件");
                dst = getContentResolver().openOutputStream(dstUri);
            }
            if (dst == null) throw new IOException("无法打开 MP4 输出流");
            // remux 按 sample 逐帧写（每帧几 KB），SAF/MediaStore 每次 write 都是一次
            // Binder 事务；包一层大缓冲后合并成 256KB 块，长视频转换明显更快
            dst = new BufferedOutputStream(dst, IO_BUFFER);
            counter = new CountingOutputStream(dst);
            // 墙钟录制时长：用于校准 MP4 时间戳，避免直播断流/时间戳空隙导致时长缩水
            long wallMs = System.currentTimeMillis() - startAt;
            FlvRemuxer.Result r = (streamType == DouyinApi.TYPE_HLS)
                    ? TsRemuxer.convert(src, counter, wallMs)
                    : FlvRemuxer.convert(src, counter, wallMs);
            counter.flush();
            counter.close();
            counter = null;
            dst = null;

            if (!r.ok) {
                removeOutput(dstUri, dstFile);
                c.msg = r.message;
                return c;
            }

            if (!keepSource) deleteSource();
            c.ok = true;
            c.name = mp4Name;
            c.msg = r.message;
            c.size = writtenBytes;
            c.uri = dstUri == null ? "" : dstUri.toString();
            c.path = dstFile != null ? dstFile.getAbsolutePath()
                    : (saveLabel.length() > 0 ? saveLabel : "Movies/Gstar录屏") + "/" + mp4Name;
            return c;
        } catch (Exception e) {
            if (counter != null) { try { counter.close(); } catch (Exception ignored) {} }
            else if (dst != null) { try { dst.close(); } catch (Exception ignored) {} }
            removeOutput(dstUri, dstFile);
            c.msg = "MP4 生成失败：" + (e.getMessage() == null ? e.toString() : e.getMessage())
                    + "，已保留原始文件";
            return c;
        }
    }

    private long writtenBytes = 0;

    /** 带字节计数的输出流包装。 */
    private final class CountingOutputStream extends FilterOutputStream {
        CountingOutputStream(OutputStream o) { super(o); writtenBytes = 0; }
        @Override public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
            writtenBytes += len;
        }
        @Override public void write(int b) throws IOException {
            out.write(b);
            writtenBytes++;
        }
    }

    private void removeOutput(Uri u, File f) {
        if (u != null) {
            try { getContentResolver().delete(u, null, null); } catch (Exception ignored) {}
            try { DocumentsContract.deleteDocument(getContentResolver(), u); } catch (Exception ignored) {}
        }
        if (f != null) { try { f.delete(); } catch (Exception ignored) {} }
    }

    private void deleteSource() {
        if (outFile != null) { try { outFile.delete(); } catch (Exception ignored) {} return; }
        Uri u = outUri != null ? outUri : mediaUri;
        if (u != null) {
            try { getContentResolver().delete(u, null, null); } catch (Exception ignored) {}
            try { DocumentsContract.deleteDocument(getContentResolver(), u); } catch (Exception ignored) {}
        }
    }

    private void stopRecording() {
        if (!running) { stopSelf(); return; }
        stopFlag = true;
        status = "正在保存…";
        broadcast();
        HttpURLConnection c = currentConn;
        if (c != null) { try { c.disconnect(); } catch (Exception ignored) {} }
        if (worker != null) worker.interrupt();
    }

    @Override public void onDestroy() {
        stopFlag = true;
        HttpURLConnection c = currentConn;
        if (c != null) { try { c.disconnect(); } catch (Exception ignored) {} }
        super.onDestroy();
    }

    private void broadcast() {
        try {
            Intent i = new Intent(ACTION_STATE);
            i.setPackage(getPackageName());
            sendBroadcast(i);
        } catch (Exception ignored) {}
    }

    private int pendingFlags() {
        int f = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) f |= PendingIntent.FLAG_IMMUTABLE;
        return f;
    }

    private Notification.Builder baseBuilder() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, pendingFlags());
        Intent si = new Intent(this, RecordService.class).setAction(ACTION_STOP);
        PendingIntent spi = PendingIntent.getService(this, 1, si, pendingFlags());
        String plat = platformName(platform);
        Notification.Builder b = baseBuilder();
        b.setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("Gstar录屏 · " + plat + " · " + roomLabel)
                .setContentText(status + " · " + fmtSize(bytes) + " · " + fmtDuration(System.currentTimeMillis() - startAt))
                .setContentIntent(pi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(R.drawable.ic_stat_stop, "停止录制", spi);
        ThemeManager.init(this);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) b.setColor(ThemeManager.primary());
        return b.build();
    }

    private void updateNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTI_ID, buildNotification());
        } catch (Exception ignored) {}
    }

    private void notifyDone() {
        try {
            Intent open = new Intent(this, MainActivity.class);
            open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent pi = PendingIntent.getActivity(this, 2, open, pendingFlags());
            Notification n = baseBuilder()
                    .setSmallIcon(R.drawable.ic_stat)
                    .setContentTitle("录制完成 · Gstar录屏")
                    .setContentText(doneName + " · " + fmtSize(doneSize))
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build();
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTI_ID + 1, n);
        } catch (Exception ignored) {}
    }

    public static String platformName(String p) {
        if ("bili".equals(p)) return "B站";
        if ("douyin".equals(p)) return "抖音";
        if ("kuaishou".equals(p)) return "快手";
        if ("douyu".equals(p)) return "斗鱼";
        if ("huya".equals(p)) return "虎牙";
        return "直播";
    }

    public static String fmtSize(long b) {
        if (b < 1024) return b + " B";
        if (b < 1024L * 1024) return String.format(Locale.CHINA, "%.1f KB", b / 1024.0);
        if (b < 1024L * 1024 * 1024) return String.format(Locale.CHINA, "%.1f MB", b / (1024.0 * 1024));
        return String.format(Locale.CHINA, "%.2f GB", b / (1024.0 * 1024 * 1024));
    }

    public static String fmtDuration(long ms) {
        if (ms < 0) ms = 0;
        long s = ms / 1000;
        return String.format(Locale.CHINA, "%02d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60);
    }

    public static String fmtAgo(long t) {
        long d = System.currentTimeMillis() - t;
        if (d < 60_000L) return "刚刚";
        if (d < 3600_000L) return (d / 60_000L) + " 分钟前";
        if (d < 86400_000L) return (d / 3600_000L) + " 小时前";
        if (d < 30L * 86400_000L) return (d / 86400_000L) + " 天前";
        return new SimpleDateFormat("MM-dd", Locale.CHINA).format(new Date(t));
    }
}
