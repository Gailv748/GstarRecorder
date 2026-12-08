package com.gstar.recorder;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;

/** B站 扫码登录页：二维码本地生成，登录内容不出设备。 */
public class QrLoginActivity extends Activity {

    private ImageView ivQr;
    private TextView tvState, tvTip;
    private volatile boolean alive = false;
    private volatile String currentKey = "";
    private Thread pollThread;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_qrlogin);
        setResult(RESULT_CANCELED);
        alive = true;

        ivQr = findViewById(R.id.ivQr);
        tvState = findViewById(R.id.tvState);
        tvTip = findViewById(R.id.tvTip);
        findViewById(R.id.btnRefresh).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { load(); }
        });
        findViewById(R.id.btnManual).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { cancelAndFinish(); }
        });
        findViewById(R.id.btnBack).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { cancelAndFinish(); }
        });
        load();
    }

    private void cancelAndFinish() {
        alive = false;
        stopPolling();
        setResult(RESULT_CANCELED);
        finish();
    }

    @Override public void onBackPressed() { cancelAndFinish(); }

    @Override protected void onDestroy() {
        alive = false;
        stopPolling();
        super.onDestroy();
    }

    /* ---------------- 二维码 ---------------- */

    private void load() {
        stopPolling();
        setState("正在获取二维码…", "请稍候，正在连接 B站");
        ivQr.setImageBitmap(null);
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    final BiliLogin.Qr q = BiliLogin.generate();
                    final Bitmap bm = renderQr(q.url);
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            if (!alive) return;
                            ivQr.setImageBitmap(bm);
                            currentKey = q.key;
                            setState("请用 B站 App 扫码", "打开 B站 → 我的 → 扫一扫");
                            startPolling(q);
                        }
                    });
                } catch (final Exception e) {
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            if (!alive) return;
                            String m = e.getMessage();
                            setState("获取二维码失败", m == null ? "请检查网络后点「刷新二维码」" : m);
                        }
                    });
                }
            }
        }, "GstarQrFetch").start();
    }

    private Bitmap renderQr(String content) throws Exception {
        QRCodeWriter writer = new QRCodeWriter();
        BitMatrix m = writer.encode(content, BarcodeFormat.QR_CODE, 560, 560);
        int w = m.getWidth(), h = m.getHeight();
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        int[] row = new int[w];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                row[x] = m.get(x, y) ? 0xFF12305E : 0xFFFFFFFF;
            }
            bmp.setPixels(row, 0, w, 0, y, w, 1);
        }
        return bmp;
    }

    /* ---------------- 轮询 ---------------- */
    // 注意：用户会切到 B站 App 去扫码，此时本 Activity 进入后台，
    // 但轮询线程必须继续运行，所以只在真正销毁/主动退出时才停止。

    private void startPolling(final BiliLogin.Qr q) {
        pollThread = new Thread(new Runnable() {
            @Override public void run() {
                while (alive && q.key.equals(currentKey)) {
                    BiliLogin.Poll p;
                    try {
                        p = BiliLogin.poll(q);
                    } catch (Exception e) {
                        if (!alive || !q.key.equals(currentKey)) break;
                        setStateOnUi("网络异常，正在重试…", "保持在本页面即可，切到 B站 App 扫码不影响登录");
                        sleep(2500);
                        continue;
                    }
                    if (!alive || !q.key.equals(currentKey)) break;
                    final int code = p.code;
                    final String msg = p.message;
                    final String cookie = p.cookie;
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            if (!alive) return;
                            if (code == BiliLogin.CODE_SUCCESS && BiliLogin.hasSessdata(cookie)) {
                                setState("登录成功", "正在保存登录态…");
                                Prefs.setCookie(QrLoginActivity.this, cookie);
                                Intent data = new Intent();
                                data.putExtra("cookie", cookie);
                                setResult(RESULT_OK, data);
                                alive = false;
                                finish();
                            } else if (code == BiliLogin.CODE_SUCCESS) {
                                setState("已确认登录，但未取到凭证", "请刷新二维码重试，或改用手动填写 Cookie");
                            } else if (code == BiliLogin.CODE_SCANNED) {
                                setState("已扫码，请在手机上确认登录", "在 B站 App 里点「确认登录」");
                            } else if (code == BiliLogin.CODE_EXPIRED) {
                                setState("二维码已失效", "点击下方「刷新二维码」重新获取");
                            } else if (code == BiliLogin.CODE_WAIT) {
                                setState("请用 B站 App 扫码", "打开 B站 → 我的 → 扫一扫");
                            } else {
                                setState(msg.length() > 0 ? msg : "等待扫码…", "长时间无响应请刷新二维码");
                            }
                        }
                    });
                    if (code == BiliLogin.CODE_SUCCESS || code == BiliLogin.CODE_EXPIRED) break;
                    sleep(2000);
                }
            }
        }, "GstarQrPoll");
        pollThread.setDaemon(true);
        pollThread.start();
    }

    private void stopPolling() {
        currentKey = "";
        Thread t = pollThread;
        if (t != null) {
            t.interrupt();
            pollThread = null;
        }
    }

    private void setStateOnUi(final String s, final String tip) {
        runOnUiThread(new Runnable() {
            @Override public void run() { if (alive) setState(s, tip); }
        });
    }

    private void setState(String s, String tip) {
        tvState.setText(s);
        tvTip.setText(tip);
    }

    private void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }
}
