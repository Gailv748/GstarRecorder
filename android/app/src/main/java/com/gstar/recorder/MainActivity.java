package com.gstar.recorder;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity {

    private static final int REQ_LOGIN = 2001;
    private static final int REQ_TREE = 2002;

    private int BLUE = 0xFF1677FF;          // 随主题变化，onCreate 初始化
    private static final int TEXT_MAIN = 0xFF1A1A1A;
    private static final int TEXT_SUB = 0xFF86909C;
    private static final int[] THEME_STYLES = {
            R.style.AppTheme, R.style.AppTheme_Green, R.style.AppTheme_Purple,
            R.style.AppTheme_Red, R.style.AppTheme_Cyan, R.style.AppTheme_Dark
    };

    private EditText etRoom, etCookie, etDirectUrl;
    private TextView tvResolve, tvStatus, tvRoomInfo, tvAdvanced, tvBtnHint, tvFileCount, tvEmpty;
    private TextView tvTime, tvSize, tvRate, tvQuality;
    private TextView tvLoginState, btnQrLogin, btnClearCookie;
    private LinearLayout boxPlat;
    private TextView tvRoomHint, tvDouyinHelp, tvDouyinSettingsNote;
    private static final String[] PLAT_IDS = {"bili", "douyin", "kuaishou", "douyu", "huya"};
    private static final String[] PLAT_NAMES = {"B站", "抖音", "快手", "斗鱼", "虎牙"};
    private TextView tvAnchorCount, tvAnchorEmpty, tvVersion, tvCookieHelp;
    private TextView tvSavePath, btnChooseDir, btnResetDir, btnMp4, btnKeepSource;
    private LinearLayout boxQn, boxCodec, boxAdvanced, boxFiles, boxAnchors, boxDouyin, boxBiliSettings;
    private RecordButtonView btnRecord;
    private GlassBackgroundView glassBg;
    private View tvNotice;

    private final List<BiliApi.Qn> qnList = new ArrayList<BiliApi.Qn>();
    private int selectedQn = 10000;
    private String selectedCodec = "0";
    private BiliApi.Room room = null;
    private long resolvedId = 0;
    private boolean resolving = false, advancedOpen = false, lastRunning = false;

    private String platform = "bili";
    private String roomBili = "", roomDouyin = "";
    private DouyinApi.RoomInfo dyRoom = null;
    private LivePlatforms.Info extraRoom = null;
    private final java.util.HashMap<String, String> roomInputs = new java.util.HashMap<String, String>();

    private final Handler ui = new Handler(Looper.getMainLooper());
    private BroadcastReceiver receiver;
    private Runnable ticker;
    private boolean tickerActive = false;
    private long filesStamp = -1, anchorsStamp = -1;
    private int lastStatusColor = 0;

    @Override protected void onCreate(Bundle savedInstanceState) {
        ThemeManager.init(this);
        BLUE = ThemeManager.primary();
        setTheme(THEME_STYLES[ThemeManager.index()]);
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            getWindow().setStatusBarColor(ThemeManager.statusBar());
            getWindow().setNavigationBarColor(ThemeManager.statusBar());
        }
        bindViews();

        selectedQn = Prefs.getQn(this);
        selectedCodec = Prefs.getCodec(this);
        platform = Prefs.getPlatform(this);
        roomBili = Prefs.getRoom(this);
        roomDouyin = Prefs.getDyRoom(this);

        if (savedInstanceState != null) {
            roomBili = savedInstanceState.getString("roomBili", roomBili);
            roomDouyin = savedInstanceState.getString("roomDouyin", roomDouyin);
            advancedOpen = savedInstanceState.getBoolean("advancedOpen", false);
            String c = savedInstanceState.getString("cookie", null);
            if (c != null) etCookie.setText(c);
            else etCookie.setText(Prefs.getCookie(this));
            String d = savedInstanceState.getString("directUrl", null);
            if (d != null) etDirectUrl.setText(d);
            else etDirectUrl.setText(Prefs.getDirectUrl(this));
        } else {
            etCookie.setText(Prefs.getCookie(this));
            etDirectUrl.setText(Prefs.getDirectUrl(this));
        }

        setupListeners();
        applyPlatform(false);
        updateLoginState();
        updateOutputUi();
        buildQualityChips();
        buildCodecChips();
        renderAnchors();
        renderFiles();
        requestPermissionsIfNeeded();
        if (!Prefs.isNoticeShown(this)) showNotice();
        initTicker();   // 只创建，真正启动放在 onResume
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        captureInputs();
        out.putString("roomBili", roomBili);
        out.putString("roomDouyin", roomDouyin);
        out.putString("cookie", etCookie.getText().toString());
        out.putString("directUrl", etDirectUrl.getText().toString());
        out.putBoolean("advancedOpen", advancedOpen);
    }

    private void bindViews() {
        etRoom = findViewById(R.id.etRoom);
        etCookie = findViewById(R.id.etCookie);
        etDirectUrl = findViewById(R.id.etDirectUrl);
        tvResolve = findViewById(R.id.tvResolve);
        tvStatus = findViewById(R.id.tvStatus);
        tvRoomInfo = findViewById(R.id.tvRoomInfo);
        tvAdvanced = findViewById(R.id.tvAdvanced);
        tvBtnHint = findViewById(R.id.tvBtnHint);
        tvFileCount = findViewById(R.id.tvFileCount);
        tvEmpty = findViewById(R.id.tvEmpty);
        tvTime = findViewById(R.id.tvTime);
        tvSize = findViewById(R.id.tvSize);
        tvRate = findViewById(R.id.tvRate);
        tvQuality = findViewById(R.id.tvQuality);
        boxQn = findViewById(R.id.boxQn);
        boxCodec = findViewById(R.id.boxCodec);
        boxAdvanced = findViewById(R.id.boxAdvanced);
        boxFiles = findViewById(R.id.boxFiles);
        boxAnchors = findViewById(R.id.boxAnchors);
        boxDouyin = findViewById(R.id.boxDouyin);
        boxBiliSettings = findViewById(R.id.boxBiliSettings);
        btnRecord = findViewById(R.id.btnRecord);
        tvNotice = findViewById(R.id.tvNotice);
        tvCookieHelp = findViewById(R.id.tvCookieHelp);
        tvLoginState = findViewById(R.id.tvLoginState);
        btnQrLogin = findViewById(R.id.btnQrLogin);
        btnClearCookie = findViewById(R.id.btnClearCookie);
        boxPlat = findViewById(R.id.boxPlat);
        tvRoomHint = findViewById(R.id.tvRoomHint);
        tvDouyinHelp = findViewById(R.id.tvDouyinHelp);
        tvDouyinSettingsNote = findViewById(R.id.tvDouyinSettingsNote);
        tvAnchorCount = findViewById(R.id.tvAnchorCount);
        tvAnchorEmpty = findViewById(R.id.tvAnchorEmpty);
        tvVersion = findViewById(R.id.tvVersion);
        tvSavePath = findViewById(R.id.tvSavePath);
        btnChooseDir = findViewById(R.id.btnChooseDir);
        btnResetDir = findViewById(R.id.btnResetDir);
        btnMp4 = findViewById(R.id.btnMp4);
        btnKeepSource = findViewById(R.id.btnKeepSource);
        glassBg = findViewById(R.id.glassBg);
        if (tvVersion != null) tvVersion.setText("v2.2.0");
    }

    private void setupListeners() {
        tvResolve.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { resolveRoom(); }
        });
        btnRecord.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleRecord(); }
        });
        tvAdvanced.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                advancedOpen = !advancedOpen;
                applyAdvanced();
            }
        });
        btnQrLogin.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivityForResult(new Intent(MainActivity.this, QrLoginActivity.class), REQ_LOGIN);
            }
        });
        btnClearCookie.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                etCookie.setText("");
                Prefs.setCookie(MainActivity.this, "");
                updateLoginState();
                toast("已清除登录态");
            }
        });
        tvCookieHelp.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showCookieHelp(); }
        });
        tvDouyinHelp.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showDouyinHelp(); }
        });
        tvNotice.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showNotice(false); }
        });
        buildPlatformChips();
        btnChooseDir.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { chooseDir(); }
        });
        btnResetDir.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                Prefs.clearSaveTree(MainActivity.this);
                updateOutputUi();
                toast("已恢复默认目录 Movies / Gstar录屏");
            }
        });
        btnMp4.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                Prefs.setMp4(MainActivity.this, !Prefs.mp4Enabled(MainActivity.this));
                updateOutputUi();
            }
        });
        btnKeepSource.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                Prefs.setKeepSource(MainActivity.this, !Prefs.keepSource(MainActivity.this));
                updateOutputUi();
            }
        });
        addMultiRecordEntry();
    }

    /** 动态添加「多直播间 / 外部播放」入口，避免改动 XML 布局。 */
    private void addMultiRecordEntry() {
        try {
            Button btn = new Button(this);
            btn.setText("多直播间同时录制 · 外部播放器播放");
            btn.setTextColor(0xFFFFFFFF);
            btn.setBackgroundColor(ThemeManager.primary());
            btn.setAllCaps(false);
            btn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    startActivity(new Intent(MainActivity.this, MultiRecordActivity.class));
                }
            });
            ViewGroup.LayoutParams lp = new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            // 找到 tvResolve 所在的线性父容器，插到解析按钮之后
            ViewParent p = tvResolve.getParent();
            if (p instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) p;
                int idx = g.indexOfChild(tvResolve);
                g.addView(btn, idx >= 0 ? idx + 1 : g.getChildCount(), lp);

                // 「界面主题」入口：多套配色随时切换
                Button tbtn = new Button(this);
                tbtn.setText("界面主题 · 当前：" + ThemeManager.name());
                tbtn.setTextColor(0xFFFFFFFF);
                tbtn.setBackgroundColor(ThemeManager.primary());
                tbtn.setAllCaps(false);
                tbtn.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) { showThemePicker(); }
                });
                g.addView(tbtn, idx >= 0 ? idx + 2 : g.getChildCount(), lp);
            }
        } catch (Exception ignored) {}
    }

    /** 主题选择器：单选切换，选中后重建界面让所有自绘 View 用新配色。 */
    private void showThemePicker() {
        final int cur = ThemeManager.index();
        new AlertDialog.Builder(this)
                .setTitle("选择界面主题")
                .setSingleChoiceItems(ThemeManager.NAMES, cur, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        if (which != cur) {
                            ThemeManager.set(MainActivity.this, which);
                            d.dismiss();
                            recreate();
                        } else {
                            d.dismiss();
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /* ---------------- 自定义存放位置 / 输出设置 ---------------- */

    private void chooseDir() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        try {
            startActivityForResult(i, REQ_TREE);
        } catch (Exception e) {
            toast("无法打开目录选择器：" + e.getMessage());
        }
    }

    private String dirLabel(Uri u) {
        try {
            String id = DocumentsContract.getTreeDocumentId(u);
            int colon = id.indexOf(':');
            String p = colon >= 0 ? id.substring(colon + 1) : id;
            if (p.length() == 0) return "内部存储";
            String[] parts = p.split("/");
            if (parts.length > 2) return parts[parts.length - 2] + "/" + parts[parts.length - 1];
            return p;
        } catch (Exception e) {
            return "自定义目录";
        }
    }

    private void updateOutputUi() {
        String tree = Prefs.getSaveTree(this);
        tvSavePath.setText(tree.length() > 0
                ? "当前位置：" + Prefs.getSaveLabel(this)
                : "当前位置：Movies / Gstar录屏（默认）");
        btnResetDir.setVisibility(tree.length() > 0 ? View.VISIBLE : View.GONE);
        boolean mp4 = Prefs.mp4Enabled(this);
        btnMp4.setText(mp4 ? "● 自动生成 MP4 · 已开启" : "○ 自动生成 MP4 · 已关闭");
        btnMp4.setTextColor(mp4 ? BLUE : TEXT_SUB);
        boolean keep = Prefs.keepSource(this);
        btnKeepSource.setText(keep ? "● 保留原始 FLV / TS · 是" : "○ 保留原始 FLV / TS · 否");
        btnKeepSource.setTextColor(keep ? BLUE : TEXT_SUB);
    }

    /* ---------------- 平台切换 ---------------- */

    private static String platName(String p) {
        if ("bili".equals(p)) return "B站";
        if ("douyin".equals(p)) return "抖音";
        if ("kuaishou".equals(p)) return "快手";
        if ("douyu".equals(p)) return "斗鱼";
        if ("huya".equals(p)) return "虎牙";
        return "直播";
    }

    private void buildPlatformChips() {
        boxPlat.removeAllViews();
        for (int i = 0; i < PLAT_IDS.length; i++) {
            final String id = PLAT_IDS[i];
            TextView t = new TextView(this);
            t.setText(PLAT_NAMES[i]);
            t.setTag(id);
            t.setGravity(Gravity.CENTER);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            t.setPadding(dp(3), dp(10), dp(3), dp(10));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.setMargins(dp(4), 0, 0, 0);
            t.setLayoutParams(lp);
            t.setClickable(true);
            t.setFocusable(true);
            t.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { switchPlatform(id); }
            });
            boxPlat.addView(t);
        }
    }

    private void captureInputs() {
        String t = etRoom.getText().toString();
        roomInputs.put(platform, t);
        if ("bili".equals(platform)) roomBili = t;
        else if ("douyin".equals(platform)) roomDouyin = t;
    }

    private void switchPlatform(String p) {
        if (p.equals(platform)) return;
        if (RecordService.running) { toast("录制中，请先停止再切换平台"); return; }
        captureInputs();
        platform = p;
        dyRoom = null;
        extraRoom = null;
        applyPlatform(true);
    }

    private void applyPlatform(boolean persist) {
        boolean bili = "bili".equals(platform);
        String saved = roomInputs.get(platform);
        if (saved == null) saved = bili ? roomBili : ("douyin".equals(platform) ? roomDouyin : "");
        etRoom.setText(saved == null ? "" : saved);

        for (int i = 0; i < boxPlat.getChildCount(); i++) {
            View v = boxPlat.getChildAt(i);
            boolean sel = platform.equals(v.getTag());
            v.setBackgroundResource(sel ? R.drawable.chip_on : R.drawable.chip_off);
            TextView t = (TextView) v;
            t.setTextColor(sel ? Color.WHITE : TEXT_SUB);
            t.setTypeface(null, sel ? Typeface.BOLD : Typeface.NORMAL);
        }

        boxDouyin.setVisibility(bili ? View.GONE : View.VISIBLE);
        boxBiliSettings.setVisibility(bili ? View.VISIBLE : View.GONE);
        tvDouyinSettingsNote.setVisibility(bili ? View.GONE : View.VISIBLE);
        if (bili) {
            tvRoomHint.setText("支持纯数字房间号、短号或 live.bilibili.com 链接");
            etRoom.setHint("房间号 / 直播间链接");
            tvRoomInfo.setText("尚未解析 · 填入房间号点「解析」，标题会显示 UP 主名字");
        } else if ("kuaishou".equals(platform)) {
            tvRoomHint.setText("支持 live.kuaishou.com/u/主播ID 或主播 ID，自动取最高码率");
            etRoom.setHint("快手主播 ID / 直播间链接");
            tvRoomInfo.setText("快手：填直播间链接后点「解析」\n自动选最高码率线路，也可粘贴流地址直录");
        } else if ("huya".equals(platform)) {
            tvRoomHint.setText("支持虎牙房间号或 huya.com 链接，自动解出最高档流");
            etRoom.setHint("虎牙房间号 / 直播间链接");
            tvRoomInfo.setText("虎牙：填房间号后点「解析」\n自动解出 FLV 线路（多路 CDN 自动切换）");
        } else if ("douyu".equals(platform)) {
            tvRoomHint.setText("斗鱼房间号可显示主播信息；录制需粘贴流地址");
            etRoom.setHint("斗鱼房间号（可选）");
            tvRoomInfo.setText("斗鱼：房间号解析出主播信息\n录制请在下方粘贴 F12 复制的 .flv / .m3u8");
        } else {
            tvRoomHint.setText("支持 live.douyin.com 链接、房间号；推荐在下方填流地址");
            etRoom.setHint("抖音房间号 / 直播间链接（可选）");
            tvRoomInfo.setText("抖音：填入直播间链接或流地址后点「解析」\n直录模式粘贴 FLV / m3u8 即可开始");
        }
        if (persist) Prefs.setPlatform(this, platform);
        applyAdvanced();
        updateStats();
    }

    private void applyAdvanced() {
        boxAdvanced.setVisibility(advancedOpen ? View.VISIBLE : View.GONE);
        tvAdvanced.setText(advancedOpen ? "⌄ 高级设置 · 登录与 Cookie（收起）"
                : "› 高级设置 · 扫码登录 / Cookie（解锁原画）");
    }

    /* ---------------- 画质 / 编码 ---------------- */

    private TextView makeChip(String text, Object tag) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTag(tag);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(17), dp(9), dp(17), dp(9));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, dp(8), 0);
        t.setLayoutParams(lp);
        t.setClickable(true);
        t.setFocusable(true);
        return t;
    }

    private void buildQualityChips() {
        boxQn.removeAllViews();
        qnList.clear();
        qnList.add(new BiliApi.Qn(10000, "原画"));
        qnList.add(new BiliApi.Qn(400, "蓝光"));
        qnList.add(new BiliApi.Qn(250, "超清"));
        qnList.add(new BiliApi.Qn(150, "高清"));
        qnList.add(new BiliApi.Qn(80, "流畅"));
        for (final BiliApi.Qn q : qnList) {
            TextView t = makeChip(q.desc, q.qn);
            t.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    selectedQn = q.qn;
                    Prefs.setQn(MainActivity.this, q.qn);
                    applyChipSelection(boxQn, q.qn);
                    updateStats();
                }
            });
            boxQn.addView(t);
        }
        applyChipSelection(boxQn, selectedQn);
    }

    private void buildCodecChips() {
        boxCodec.removeAllViews();
        String[] names = {"H.264 / AVC", "H.265 / HEVC"};
        final String[] vals = {"0", "1"};
        for (int i = 0; i < names.length; i++) {
            final String val = vals[i];
            TextView t = makeChip(names[i], val);
            t.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    selectedCodec = val;
                    Prefs.setCodec(MainActivity.this, val);
                    applyChipSelection(boxCodec, val);
                }
            });
            boxCodec.addView(t);
        }
        applyChipSelection(boxCodec, selectedCodec);
    }

    private void applyChipSelection(LinearLayout box, Object selected) {
        for (int i = 0; i < box.getChildCount(); i++) {
            View v = box.getChildAt(i);
            boolean sel = selected.equals(v.getTag());
            v.setBackgroundResource(sel ? R.drawable.chip_on : R.drawable.chip_off);
            TextView t = (TextView) v;
            t.setTextColor(sel ? Color.WHITE : TEXT_SUB);
            t.setTypeface(null, sel ? Typeface.BOLD : Typeface.NORMAL);
        }
    }

    /* ---------------- 房间解析 ---------------- */

    private void resolveRoom() {
        final String input = etRoom.getText().toString().trim();
        final String direct = etDirectUrl.getText().toString().trim();
        if (input.length() == 0 && direct.length() == 0) {
            toast("请输入房间号 / 直播间链接或流地址"); return;
        }
        if (resolving) return;
        resolving = true;
        tvResolve.setText("解析中");
        tvResolve.setEnabled(false);
        final String plat = platform;
        final String cookie = etCookie.getText().toString().trim();
        new Thread(new Runnable() {
            @Override public void run() {
                if ("douyin".equals(plat)) {
                    final DouyinApi.RoomInfo ri = DouyinApi.probe(input, direct, cookie);
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            resolving = false;
                            tvResolve.setText("解析");
                            tvResolve.setEnabled(true);
                            dyRoom = ri;
                            showDouyinRoom(ri);
                        }
                    });
                    return;
                }
                if ("kuaishou".equals(plat) || "huya".equals(plat) || "douyu".equals(plat)) {
                    final LivePlatforms.Info ri = LivePlatforms.resolve(plat, input, direct, cookie);
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            resolving = false;
                            tvResolve.setText("解析");
                            tvResolve.setEnabled(true);
                            extraRoom = ri;
                            showExtraRoom(ri);
                        }
                    });
                    return;
                }
                try {
                    final BiliApi.Room r = BiliApi.resolve(input, cookie);
                    final List<BiliApi.Qn> qs = BiliApi.qualityList(r.roomId, cookie);
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            resolving = false;
                            tvResolve.setText("解析");
                            tvResolve.setEnabled(true);
                            room = r;
                            resolvedId = r.roomId;
                            qnList.clear();
                            qnList.addAll(qs);
                            buildQualityChips();
                            roomBili = input;
                            Prefs.setRoom(MainActivity.this, input);
                            showRoomInfo();
                            toast(r.liveStatus == 1 ? "解析成功 · 直播中" : "解析成功 · 当前未开播");
                        }
                    });
                } catch (final Exception e) {
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            resolving = false;
                            tvResolve.setText("解析");
                            tvResolve.setEnabled(true);
                            toast(e.getMessage());
                        }
                    });
                }
            }
        }).start();
    }

    /** 主标题写 UP 主名字，房间号与直播标题作为副信息。 */
    private void showRoomInfo() {
        if (room == null) return;
        String up = room.uname == null ? "" : room.uname;
        StringBuilder sb = new StringBuilder();
        if (up.length() > 0) sb.append("UP 主 · ").append(up);
        else sb.append("房间号 ").append(room.roomId);
        sb.append("\n房间 ").append(room.roomId);
        if (room.title.length() > 0) sb.append("  ·  ").append(room.title);
        sb.append("\n").append(room.liveStatus == 1
                ? "● 直播中，可直接开始录制" : "○ 未开播，开始后会持续尝试连接");
        tvRoomInfo.setText(sb.toString());
    }

    private void showDouyinRoom(DouyinApi.RoomInfo ri) {
        StringBuilder sb = new StringBuilder();
        if (ri.uname.length() > 0) sb.append("UP 主 · ").append(ri.uname);
        else sb.append("房间 ").append(ri.rid);
        if (ri.title.length() > 0) sb.append("\n").append(ri.title);
        sb.append("\n");
        if (ri.streamFound) sb.append("● 已识别流地址，可直接开始录制");
        else sb.append("○ 未内嵌流地址，请粘贴 FLV / m3u8 后录制");
        tvRoomInfo.setText(sb.toString());
        toast(ri.streamFound ? "解析成功 · 已识别流地址" : "解析完成 · 需要流地址");
    }

    private void showExtraRoom(LivePlatforms.Info ri) {
        StringBuilder sb = new StringBuilder();
        if (ri.uname.length() > 0) sb.append("UP 主 · ").append(ri.uname);
        else sb.append("房间 ").append(ri.roomKey);
        if (ri.title.length() > 0) sb.append("\n").append(ri.title);
        sb.append("\n");
        if (!ri.urls.isEmpty()) sb.append("● 已取到 ").append(ri.urls.size())
                .append(" 路流 · ").append(ri.quality);
        else sb.append("○ ").append(ri.note);
        tvRoomInfo.setText(sb.toString());
        toast(ri.urls.isEmpty() ? "解析完成 · 需要流地址" : "解析成功 · 已取到流地址");
    }

    /* ---------------- 录制控制 ---------------- */

    private void toggleRecord() {
        if (RecordService.running) stopRecord();
        else startRecord();
    }

    private void startRecord() { startRecordWith(null); }

    private void startRecordWith(Prefs.Anchor anchor) {
        final String input = etRoom.getText().toString().trim();
        final String direct = etDirectUrl.getText().toString().trim();
        final String cookie = etCookie.getText().toString().trim();
        final String plat = platform;

        captureInputs();
        Prefs.setRoom(this, roomBili);
        Prefs.setDyRoom(this, roomDouyin);
        Prefs.setDirectUrl(this, direct);
        Prefs.setCookie(this, cookie);
        Prefs.setQn(this, selectedQn);
        Prefs.setCodec(this, selectedCodec);
        Prefs.setPlatform(this, plat);

        Intent i = new Intent(this, RecordService.class);
        i.setAction(RecordService.ACTION_START);
        i.putExtra("platform", plat);
        i.putExtra("qn", selectedQn);
        i.putExtra("codec", selectedCodec);
        i.putExtra("cookie", cookie);
        i.putExtra("input", input);
        i.putExtra("directUrl", direct);

        if ("bili".equals(plat)) {
            long id;
            try { id = BiliApi.parseRoomId(input); }
            catch (Exception e) { toast(e.getMessage()); return; }
            i.putExtra("roomId", id);
            i.putExtra("roomKey", String.valueOf(id));
            // 标题优先用 UP 主名字；服务侧还会再取一次，保证没解析过也能用昵称命名
            String label = (room != null && room.roomId == id && room.uname.length() > 0)
                    ? room.uname : ("房间" + id);
            i.putExtra("label", label);
            i.putExtra("uname", room != null ? room.uname : "");
            i.putExtra("title", room != null ? room.title : "");
        } else {
            if (input.length() == 0 && direct.length() == 0) {
                toast("请输入房间号 / 链接或粘贴流地址"); return;
            }
            String key = direct.length() > 0 ? direct : input;
            i.putExtra("roomKey", key);
            String label;
            if ("douyin".equals(plat)) {
                label = dyRoom != null && dyRoom.uname.length() > 0 ? dyRoom.uname : "抖音直播";
                if (dyRoom != null) {
                    i.putExtra("uname", dyRoom.uname);
                    i.putExtra("title", dyRoom.title);
                }
            } else {
                label = extraRoom != null && extraRoom.uname.length() > 0
                        ? extraRoom.uname : (platName(plat) + "直播");
                if (extraRoom != null) {
                    i.putExtra("uname", extraRoom.uname);
                    i.putExtra("title", extraRoom.title);
                }
            }
            i.putExtra("label", label);
        }

        startForegroundService(i);
        btnRecord.setRecording(true);
        updateStats();
        toast((anchor != null ? "已按上次配置重新录制 · " : "已开始录制 · ")
                + platName(plat) + " · 可切到后台");
    }

    private void stopRecord() {
        Intent i = new Intent(this, RecordService.class);
        i.setAction(RecordService.ACTION_STOP);
        startService(i);
        btnRecord.setRecording(false);
        updateStats();
        toast("正在保存并生成 MP4…");
    }

    /* ---------------- 状态刷新 ---------------- */

    private void initTicker() {
        ticker = new Runnable() {
            @Override public void run() {
                if (!tickerActive) return;
                updateStats();
                // 录制中 1s 刷新一次（时长/大小/码率），空闲时降到 1.5s，减少无谓的布局测量
                if (tickerActive) ui.postDelayed(this, RecordService.running ? 1000 : 1500);
            }
        };
    }

    private void startTicker() {
        if (tickerActive) return;
        if (ticker == null) initTicker();
        tickerActive = true;
        ui.removeCallbacks(ticker);
        ui.post(ticker);
    }

    private void stopTicker() {
        tickerActive = false;
        if (ticker != null) ui.removeCallbacks(ticker);
    }

    private void updateStats() {
        boolean running = RecordService.running;
        btnRecord.setRecording(running);
        setTextIfChanged(tvTime, running
                ? RecordService.fmtDuration(System.currentTimeMillis() - RecordService.startAt)
                : "00:00:00");
        setTextIfChanged(tvSize, RecordService.fmtSize(RecordService.bytes));
        setTextIfChanged(tvRate, running
                ? String.format(Locale.CHINA, "%.0f", RecordService.kbps) : "—");
        setTextIfChanged(tvQuality, running ? shortQuality(RecordService.quality)
                : ("bili".equals(platform) ? BiliApi.descFor(selectedQn) : "源流"));
        setTextIfChanged(tvStatus, (running ? "● " : "○ ") + RecordService.status
                + (running && RecordService.reconnects > 0
                ? "  ·  续流 " + RecordService.reconnects + " 次" : ""));
        int color = RecordService.converting ? 0xFFFF7D00
                : (running ? BLUE : 0xFF00B42A);
        if (color != lastStatusColor) {
            lastStatusColor = color;
            tvStatus.setTextColor(color);
        }
        setTextIfChanged(tvBtnHint, RecordService.converting ? "正在转封装 MP4，请稍候…"
                : (running ? "点击停止并保存 · 后台录制中" : "点击开始录制"));
        setEnabledIfChanged(etRoom, !running);
        setEnabledIfChanged(etDirectUrl, !running);
        setEnabledIfChanged(tvResolve, !running && !resolving);
        if (lastRunning != running) {
            // 录制中把流动光斑降到 20fps，长时间后台录制更省电
            if (glassBg != null) glassBg.setLowPower(running);
            if (!running) { renderFiles(); renderAnchors(); }
        }
        lastRunning = running;
    }

    /** setText 会触发 requestLayout，进而让整棵 ScrollView 重新测量；值没变就跳过。 */
    private static void setTextIfChanged(TextView t, CharSequence s) {
        if (t == null) return;
        if (!TextUtils.equals(t.getText(), s)) t.setText(s);
    }

    private static void setEnabledIfChanged(View v, boolean en) {
        if (v != null && v.isEnabled() != en) v.setEnabled(en);
    }

    private String shortQuality(String q) {
        if (q == null || q.length() == 0) return "—";
        int i = q.indexOf(" · ");
        return i > 0 ? q.substring(0, i) : q;
    }

    /* ---------------- 历史主播列表 ---------------- */

    private void renderAnchors() {
        long ver = Prefs.anchorsVersion(this);
        if (ver == anchorsStamp) return;   // 数据没变（含 onCreate→onResume 的重复调用）直接跳过
        anchorsStamp = ver;
        final List<Prefs.Anchor> list = Prefs.anchors(this);
        int n = list.size();
        setTextIfChanged(tvAnchorCount, n + " 位");
        tvAnchorEmpty.setVisibility(n == 0 ? View.VISIBLE : View.GONE);
        int child = boxAnchors.getChildCount();
        while (child > n) boxAnchors.removeViewAt(--child);
        for (int idx = 0; idx < n; idx++) {
            final Prefs.Anchor a = list.get(idx);
            // 复用已有行，只有条目变多时才 inflate，避免每次刷新重建几十个 View
            View v = idx < boxAnchors.getChildCount()
                    ? boxAnchors.getChildAt(idx)
                    : getLayoutInflater().inflate(R.layout.item_anchor, boxAnchors, false);
            if (v.getParent() == null) boxAnchors.addView(v);
            TextView avatar = v.findViewById(R.id.tvAvatar);
            setTextIfChanged(avatar, platName(a.platform).substring(0, 1));
            avatar.setBackgroundResource(R.drawable.logo_bg);
            setTextIfChanged((TextView) v.findViewById(R.id.tvName),
                    a.uname.length() > 0 ? a.uname : (platName(a.platform) + "主播"));
            String q = a.quality.length() > 0 ? a.quality : "原画";
            int qi = q.indexOf(" · ");
            if (qi > 0) q = q.substring(0, qi);
            setTextIfChanged((TextView) v.findViewById(R.id.tvMeta),
                    platName(a.platform) + " · " + shortRoom(a.room)
                            + " · 录过 " + a.count + " 次 · " + RecordService.fmtAgo(a.time)
                            + " · " + q);

            v.findViewById(R.id.btnRec).setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View x) { reRecord(a); }
            });
            v.findViewById(R.id.btnDel).setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View x) { confirmDelete(a); }
            });
            v.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View x) { fillFromAnchor(a); }
            });
        }
    }

    private String shortRoom(String room) {
        if (room == null) return "";
        if (room.startsWith("http")) {
            int q = room.indexOf('?');
            String s = q > 0 ? room.substring(0, q) : room;
            int slash = s.lastIndexOf('/');
            return slash >= 0 ? s.substring(slash + 1) : s;
        }
        return room.length() > 16 ? room.substring(0, 16) + "…" : room;
    }

    private void fillFromAnchor(Prefs.Anchor a) {
        if (RecordService.running) { toast("录制中，请先停止"); return; }
        captureInputs();
        platform = a.platform;
        selectedQn = a.qn;
        selectedCodec = a.codec;
        Prefs.setQn(this, a.qn);
        Prefs.setCodec(this, a.codec);
        buildQualityChips();
        buildCodecChips();
        if ("bili".equals(a.platform)) {
            roomBili = a.room;
            roomInputs.put("bili", a.room);
            etDirectUrl.setText("");
        } else if (a.room.startsWith("http")) {
            etDirectUrl.setText(a.room);
            roomDouyin = "";
            roomInputs.put(a.platform, "");
        } else {
            roomDouyin = a.room;
            roomInputs.put(a.platform, a.room);
            etDirectUrl.setText("");
        }
        applyPlatform(true);
        toast("已回填 " + (a.uname.length() > 0 ? a.uname : "主播") + " · 点录制按钮开始");
    }

    private void reRecord(final Prefs.Anchor a) {
        if (RecordService.running) { toast("正在录制中，请先停止"); return; }
        fillFromAnchor(a);
        ui.postDelayed(new Runnable() {
            @Override public void run() { startRecordWith(a); }
        }, 120);
    }

    private void confirmDelete(final Prefs.Anchor a) {
        new AlertDialog.Builder(this)
                .setTitle("移除主播记录")
                .setMessage("从列表中移除「" + (a.uname.length() > 0 ? a.uname : a.room)
                        + "」？\n已录制的文件不会被删除。")
                .setPositiveButton("移除", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        Prefs.removeAnchor(MainActivity.this, a.platform, a.room);
                        renderAnchors();
                        toast("已移除");
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /* ---------------- 文件列表 ---------------- */

    private void renderFiles() {
        long ver = Prefs.filesVersion(this);
        if (ver == filesStamp) return;
        filesStamp = ver;
        List<Prefs.Item> items = Prefs.files(this);
        int n = items.size();
        setTextIfChanged(tvFileCount, n + " 个文件");
        tvEmpty.setVisibility(n == 0 ? View.VISIBLE : View.GONE);
        int child = boxFiles.getChildCount();
        while (child > n) boxFiles.removeViewAt(--child);
        for (int idx = 0; idx < n; idx++) {
            final Prefs.Item it = items.get(idx);
            View v = idx < boxFiles.getChildCount()
                    ? boxFiles.getChildAt(idx)
                    : getLayoutInflater().inflate(R.layout.item_record, boxFiles, false);
            if (v.getParent() == null) boxFiles.addView(v);
            setTextIfChanged((TextView) v.findViewById(R.id.tvName), it.name);
            setTextIfChanged((TextView) v.findViewById(R.id.tvMeta),
                    RecordService.fmtSize(it.size) + "  ·  "
                            + RecordService.fmtDuration(it.duration) + "  ·  " + it.quality);
            v.findViewById(R.id.btnShare).setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View x) { share(it); }
            });
            v.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View x) { showFileDialog(it); }
            });
        }
    }

    private void share(Prefs.Item it) {
        try {
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("video/*");
            Uri u = (it.uri != null && it.uri.length() > 0)
                    ? Uri.parse(it.uri) : Uri.fromFile(new java.io.File(it.path));
            send.putExtra(Intent.EXTRA_STREAM, u);
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(send, "分享录制文件"));
        } catch (Exception e) {
            toast("分享失败，文件路径：" + it.path);
        }
    }

    private void showFileDialog(final Prefs.Item it) {
        new AlertDialog.Builder(this)
                .setTitle(it.name)
                .setMessage("大小：" + RecordService.fmtSize(it.size)
                        + "\n时长：" + RecordService.fmtDuration(it.duration)
                        + "\n画质：" + it.quality
                        + "\n\n保存位置：" + it.path)
                .setPositiveButton("分享", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { share(it); }
                })
                .setNeutralButton("复制路径", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("path", it.path));
                        toast("已复制文件路径");
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    /* ---------------- 弹窗 ---------------- */

    private void showNotice() { showNotice(true); }

    private void showNotice(final boolean firstTime) {
        View v = getLayoutInflater().inflate(R.layout.dialog_notice, null);
        final CheckBox cb = v.findViewById(R.id.cbAgree);
        final AlertDialog d = new AlertDialog.Builder(this).setView(v).setCancelable(false).create();
        cb.setVisibility(firstTime ? View.VISIBLE : View.GONE);
        v.findViewById(R.id.btnOk).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View x) {
                if (firstTime && !cb.isChecked()) { toast("请先阅读并勾选确认"); return; }
                if (firstTime) Prefs.setNoticeShown(MainActivity.this);
                d.dismiss();
            }
        });
        d.show();
    }

    private void showCookieHelp() {
        new AlertDialog.Builder(this)
                .setTitle("如何获取 Cookie")
                .setMessage("推荐直接点上方「扫码登录」，无需手动复制。\n\n"
                        + "若仍需手动获取：\n"
                        + "1. 在电脑浏览器打开 bilibili.com 并登录你的账号\n"
                        + "2. 按 F12 打开开发者工具 → Network（网络）\n"
                        + "3. 刷新页面，点任意 api.bilibili.com 请求 → Headers\n"
                        + "4. 找到 Request Headers 里的 Cookie，复制整行粘贴到上方\n\n"
                        + "至少需要包含 SESSDATA。Cookie 只保存在本机，且仅发送给 B站 官方接口。\n\n"
                        + "注意：原画 / 蓝光 / 4K 还取决于主播推流规格与账号权益，"
                        + "App 会在录制时显示服务端实际下发的画质。")
                .setPositiveButton("知道了", null)
                .show();
    }

    private void showDouyinHelp() {
        new AlertDialog.Builder(this)
                .setTitle("如何获取直播流地址")
                .setMessage("B站 / 快手 / 虎牙：填房间号或直播间链接即可自动取最高画质，无需手动操作。\n\n"
                        + "抖音 / 斗鱼：平台有浏览器签名校验，粘贴流地址最稳定，拿到的就是主播推流的最高码率原流。\n\n"
                        + "步骤（电脑 Chrome）\n"
                        + "1. 打开对应直播间并进入直播\n"
                        + "2. F12 → Network（网络）→ 刷新页面\n"
                        + "3. 过滤框输入 flv 或 m3u8\n"
                        + "4. 右键对应请求 → Copy → Copy link address\n"
                        + "5. 发到手机，粘贴进「流地址直录」\n\n"
                        + "支持 HTTP-FLV 与 HLS(m3u8)，录完都会自动封装成 MP4。"
                        + "流地址通常有时效，过期后重新复制一次即可。")
                .setPositiveButton("知道了", null)
                .show();
    }

    /* ---------------- 结果回传 ---------------- */

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_LOGIN && res == RESULT_OK && data != null) {
            String cookie = data.getStringExtra("cookie");
            if (cookie != null && cookie.length() > 0) {
                etCookie.setText(cookie);
                Prefs.setCookie(this, cookie);
                updateLoginState();
                toast("登录成功 · 已自动写入 Cookie");
            }
        } else if (req == REQ_TREE && res == RESULT_OK && data != null) {
            Uri u = data.getData();
            if (u != null) {
                try {
                    getContentResolver().takePersistableUriPermission(u,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION
                                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                    String label = dirLabel(u);
                    Prefs.setSaveTree(this, u.toString(), label);
                    updateOutputUi();
                    toast("已设置存放位置：" + label);
                } catch (Exception e) {
                    toast("目录授权失败：" + e.getMessage());
                }
            }
        }
    }

    private void updateLoginState() {
        boolean ok = BiliLogin.hasSessdata(etCookie.getText().toString().trim());
        tvLoginState.setText(ok ? "● 已登录 · 可解锁原画 / 蓝光" : "○ 未登录 · B站 通常只下发超清");
        tvLoginState.setTextColor(ok ? BLUE : TEXT_SUB);
    }

    /* ---------------- 生命周期 ---------------- */

    @Override protected void onResume() {
        super.onResume();
        IntentFilter f = new IntentFilter(RecordService.ACTION_STATE);
        receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) { updateStats(); }
        };
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(receiver, f);
        }
        updateStats();
        updateLoginState();
        updateOutputUi();
        renderFiles();
        renderAnchors();
        // 回到前台才恢复流动光斑；若正在录制则保持 20fps 低功耗帧率
        if (glassBg != null) {
            glassBg.setPaused(false);
            glassBg.setLowPower(RecordService.running);
        }
        startTicker();       // 回到前台才刷新，切后台不再空转
    }

    @Override protected void onPause() {
        stopTicker();
        // 切后台/锁屏时立刻停掉动画，避免不可见状态下继续占用 CPU/GPU
        if (glassBg != null) glassBg.setPaused(true);
        if (receiver != null) {
            try { unregisterReceiver(receiver); } catch (Exception ignored) {}
            receiver = null;
        }
        captureInputs();
        super.onPause();
    }

    @Override protected void onDestroy() {
        stopTicker();
        super.onDestroy();
    }

    private void requestPermissionsIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 100);
        }
        if (Build.VERSION.SDK_INT < 29
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 101);
        }
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
