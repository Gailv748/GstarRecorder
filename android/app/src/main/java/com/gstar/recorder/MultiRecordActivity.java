package com.gstar.recorder;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.ArrayAdapter;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 多直播间并发录制管理界面。
 * 功能：添加多个平台直播间同时录制、实时查看各会话状态、单独停止；
 *      自动解析最高画质直播源并通过本地代理丢给任意外部播放器播放。
 */
public class MultiRecordActivity extends Activity {

    private static final String[] PLATS = {"B站", "抖音", "快手", "斗鱼", "虎牙"};
    private static final String[] PLAT_IDS = {"bili", "douyin", "kuaishou", "douyu", "huya"};

    private Spinner spinPlat;
    private EditText etRoom, etDirect;
    private LinearLayout listBox;
    private TextView tvProxy, tvEmpty;
    private final Map<String, View> rows = new LinkedHashMap<String, View>();
    private String proxyBase = "";

    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String data = i.getStringExtra("data");
            if (data != null) render(data);
        }
    };
    private final BroadcastReceiver proxyReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String base = i == null ? null : i.getStringExtra(StreamProxyService.EXTRA_BASE_URL);
            proxyBase = base == null ? "" : base;
            tvProxy.setText(proxyBase.isEmpty() ? "代理：未启动" : "代理：" + proxyBase + "（已就绪）");
        }
    };

    @Override protected void onCreate(Bundle b) {
        ThemeManager.init(this);
        setTheme(new int[]{R.style.AppTheme, R.style.AppTheme_Green, R.style.AppTheme_Purple,
                R.style.AppTheme_Red, R.style.AppTheme_Cyan, R.style.AppTheme_Dark}[ThemeManager.index()]);
        super.onCreate(b);
        int pad = dp(16);
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFFF5F7FA);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("多直播间并发录制");
        title.setTextSize(20); title.setTextColor(0xFF1A1A1A);
        title.setPadding(0, 0, 0, dp(6));
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("可同时录制多个不同平台的直播间；解析出的最高画质直播源可一键交给 VLC / MX Player 等外部播放器。");
        sub.setTextSize(13); sub.setTextColor(0xFF86909C);
        sub.setPadding(0, 0, 0, dp(14));
        root.addView(sub);

        // 平台
        spinPlat = new Spinner(this);
        spinPlat.setAdapter(new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_dropdown_item, PLATS));
        root.addView(spinPlat);

        etRoom = new EditText(this);
        etRoom.setHint("房间号 / 直播间链接（B站·快手·虎牙自动取流）");
        etRoom.setSingleLine(true);
        root.addView(etRoom);

        etDirect = new EditText(this);
        etDirect.setHint("流地址直录（抖音/斗鱼：粘贴 .flv / .m3u8）");
        etDirect.setSingleLine(true);
        root.addView(etDirect);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setPadding(0, dp(10), 0, dp(10));

        Button btnAdd = new Button(this);
        btnAdd.setText("加入录制");
        btnAdd.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        btnAdd.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { addRecording(); }
        });
        btns.addView(btnAdd);

        Button btnPlay = new Button(this);
        btnPlay.setText("外部播放器播放");
        btnPlay.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        btnPlay.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openInPlayer(); }
        });
        btns.addView(btnPlay);
        root.addView(btns);

        tvProxy = new TextView(this);
        tvProxy.setTextSize(12); tvProxy.setTextColor(ThemeManager.primary());
        tvProxy.setPadding(0, 0, 0, dp(10));
        root.addView(tvProxy);

        TextView h = new TextView(this);
        h.setText("正在录制");
        h.setTextSize(15); h.setTextColor(0xFF1A1A1A);
        h.setPadding(0, dp(6), 0, dp(6));
        root.addView(h);

        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(listBox);

        tvEmpty = new TextView(this);
        tvEmpty.setText("暂无录制任务，添加一个直播间开始吧");
        tvEmpty.setTextSize(13); tvEmpty.setTextColor(0xFF86909C);
        tvEmpty.setPadding(0, dp(20), 0, dp(20));
        tvEmpty.setGravity(Gravity.CENTER);
        root.addView(tvEmpty);

        scroll.addView(root);
        setContentView(scroll);

        // 启动本地代理，供外部播放器使用
        startService(new Intent(this, StreamProxyService.class)
                .setAction(StreamProxyService.ACTION_START));
    }

    @Override protected void onResume() {
        super.onResume();
        registerReceiver(stateReceiver, new IntentFilter(MultiRecordService.ACTION_STATE));
        registerReceiver(proxyReceiver, new IntentFilter(StreamProxyService.ACTION_READY));
        // 主动拉取一次当前状态
        sendBroadcast(new Intent(MultiRecordService.ACTION_STATE));
    }

    @Override protected void onPause() {
        unregisterReceiverSafe(stateReceiver);
        unregisterReceiverSafe(proxyReceiver);
        super.onPause();
    }

    private void unregisterReceiverSafe(BroadcastReceiver r) {
        try { unregisterReceiver(r); } catch (Exception ignored) {}
    }

    /** 添加一个并发录制会话。 */
    private void addRecording() {
        String input = etRoom.getText().toString().trim();
        String direct = etDirect.getText().toString().trim();
        if (input.isEmpty() && direct.isEmpty()) {
            toast("请输入房间号或流地址"); return;
        }
        int pos = spinPlat.getSelectedItemPosition();
        if (pos < 0 || pos >= PLAT_IDS.length) pos = 0;
        String plat = PLAT_IDS[pos];
        String id = UUID.randomUUID().toString();
        Intent i = new Intent(this, MultiRecordService.class).setAction(MultiRecordService.ACTION_ADD);
        i.putExtra(MultiRecordService.EXTRA_SESSION, id);
        i.putExtra("platform", plat);
        i.putExtra("input", input);
        i.putExtra("direct", direct);
        i.putExtra("cookie", Prefs.getCookie(this));
        i.putExtra("qn", Prefs.getQn(this));
        i.putExtra("label", (input.isEmpty() ? direct : input));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(i);
        } else {
            startService(i);
        }
        etRoom.setText("");
        etDirect.setText("");
        toast("已加入录制队列");
    }

    /** 自动解析最高画质直播源，通过本地代理交给外部播放器。 */
    private void openInPlayer() {
        String input = etRoom.getText().toString().trim();
        String direct = etDirect.getText().toString().trim();
        if (input.isEmpty() && direct.isEmpty()) {
            toast("请输入房间号或流地址"); return;
        }
        int pos = spinPlat.getSelectedItemPosition();
        if (pos < 0 || pos >= PLAT_IDS.length) pos = 0;
        final String plat = PLAT_IDS[pos];
        final String in = input, d = direct;
        toast("正在解析最高画质直播源…");
        new Thread(new Runnable() {
            @Override public void run() {
                final String[] result = resolveSource(plat, in, d);
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (result == null || result[0].isEmpty()) {
                            toast("解析失败：请改用流地址直录"); return;
                        }
                        String url = result[0];
                        String kind = result[1];
                        String referer = result.length > 2 ? result[2] : "";
                        String ua = result.length > 3 ? result[3] : "";
                        launchPlayer(url, kind, referer, ua);
                    }
                });
            }
        }, "GstarResolvePlay").start();
    }

    /** 返回 [源地址, 类型 flv/hls, 参考, ua] */
    private String[] resolveSource(String plat, String input, String direct) {
        try {
            if (LivePlatforms.isStreamUrl(direct)) {
                return new String[]{direct, LivePlatforms.isDirectType(direct) ? "hls" : "flv", platReferer(plat), ""};
            }
            if (LivePlatforms.isStreamUrl(input)) {
                return new String[]{input, LivePlatforms.isDirectType(input) ? "hls" : "flv", platReferer(plat), ""};
            }
            LivePlatforms.Info info = LivePlatforms.resolve(plat, input, direct, Prefs.getCookie(this));
            if (info.urls.isEmpty()) return null;
            return new String[]{info.urls.get(0),
                    info.type == DouyinApi.TYPE_HLS ? "hls" : "flv",
                    info.referer, info.ua};
        } catch (Exception e) {
            return null;
        }
    }

    private String platReferer(String plat) {
        if ("bili".equals(plat)) return "https://live.bilibili.com/";
        if ("douyin".equals(plat)) return "https://live.douyin.com/";
        if ("kuaishou".equals(plat)) return "https://live.kuaishou.com/";
        if ("douyu".equals(plat)) return "https://www.douyu.com/";
        if ("huya".equals(plat)) return "https://www.huya.com/";
        return "";
    }

    private void launchPlayer(String src, String kind, String referer, String ua) {
        if (proxyBase.isEmpty()) {
            toast("本地代理尚未就绪，请稍候重试"); return;
        }
        // 关键：把解析出的 Referer/UA/Cookie 传给代理，否则 B站/虎牙等带鉴权的流会 403
        Intent cfg = new Intent(this, StreamProxyService.class)
                .setAction(StreamProxyService.ACTION_START)
                .putExtra("referer", referer)
                .putExtra("ua", ua)
                .putExtra("cookie", Prefs.getCookie(this));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(cfg);
        else startService(cfg);

        String enc = android.util.Base64.encodeToString(src.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP);
        String endpoint = "hls".equals(kind) ? "/pl?u=" : "/raw?u=";
        String playUrl = proxyBase + endpoint + enc;

        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(Uri.parse(playUrl), "hls".equals(kind) ? "application/vnd.apple.mpegurl" : "video/*");
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(Intent.createChooser(i, "选择播放器（VLC / MX Player 等）"));
        } catch (Exception e) {
            toast("未安装可播放该源的播放器");
        }
    }

    /** 渲染会话列表。 */
    private void render(String json) {
        try {
            JSONArray arr = new JSONArray(json);
            java.util.Set<String> active = new java.util.HashSet<String>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                String id = o.getString("id");
                active.add(id);
                View row = rows.get(id);
                if (row == null) {
                    row = createRow(id);
                    rows.put(id, row);
                    listBox.addView(row);
                }
                String label = o.optString("label", "");
                String phase = o.optString("phase", "");
                long bytes = o.optLong("bytes", 0);
                long dur = o.optLong("duration", 0);
                ((TextView) row.findViewWithTag("title")).setText(RecordService.platformName(o.optString("platform")) + " · " + label);
                ((TextView) row.findViewWithTag("stat")).setText(phase + " · " + RecordService.fmtSize(bytes)
                        + " · " + RecordService.fmtDuration(dur));
            }
            // 清理已结束 / 已停止的会话行（JSON 中不再出现）
            java.util.Iterator<Map.Entry<String, View>> it = rows.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, View> e = it.next();
                if (!active.contains(e.getKey())) {
                    listBox.removeView(e.getValue());
                    it.remove();
                }
            }
            tvEmpty.setVisibility(rows.isEmpty() ? View.VISIBLE : View.GONE);
        } catch (Exception ignored) {}
    }

    private View createRow(final String id) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setBackgroundColor(0xFFFFFFFF);
        row.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        row.setLayoutParams(lp);

        TextView t = new TextView(this);
        t.setTag("title"); t.setTextSize(14); t.setTextColor(0xFF1A1A1A);
        row.addView(t);

        TextView s = new TextView(this);
        s.setTag("stat"); s.setTextSize(12); s.setTextColor(0xFF86909C);
        row.addView(s);

        Button stop = new Button(this);
        stop.setText("停止该录制");
        stop.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startService(new Intent(MultiRecordActivity.this, MultiRecordService.class)
                        .setAction(MultiRecordService.ACTION_STOP_ONE)
                        .putExtra(MultiRecordService.EXTRA_SESSION, id));
                rows.remove(id);
                View parent = (View) v.getParent();
                if (parent != null) listBox.removeView(parent);
                toast("已停止");
            }
        });
        row.addView(stop);
        return row;
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }
    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }
}
