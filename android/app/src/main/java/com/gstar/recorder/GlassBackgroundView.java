package com.gstar.recorder;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.LinearInterpolator;

/**
 * 液态玻璃背景：几团缓慢流动的彩色光斑 + 顶部玻璃高光 + 细密光点。
 *
 * 性能要点（v1.4）：
 *  · 走 GPU 硬件加速，不再强制软件层；软件层下大面积径向渐变会把 CPU 打满；
 *  · 光斑用 drawCircle 而不是 drawRect(-r,-r,r,r)，裁掉圆外约 78% 的无效像素；
 *  · 光斑 5→4、半径缩小，重绘频率 60fps→30fps（16 秒一轮的慢动画肉眼无差）；
 *  · Shader / Paint 全部预建复用，onDraw 内零对象分配；
 *  · 窗口不可见（切后台、锁屏）时暂停动画，回前台再恢复。
 */
public class GlassBackgroundView extends View {

    private static final int[] COLORS = {
            0x661677FF,   // 支付宝蓝
            0x4D36CFC9,   // 青
            0x4D8E7BFF,   // 紫
            0x40FF9BCB    // 粉
    };
    private final Paint[] blobs = new Paint[COLORS.length];
    private final Paint sheen = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dots = new Paint(Paint.ANTI_ALIAS_FLAG);
    private ValueAnimator anim;
    private float phase = 0f;
    private float w, h, r;
    private long lastFrameAt;
    private boolean windowVisible = true;
    private boolean paused = false;
    private long frameMs = 33;   // 默认 30fps

    public GlassBackgroundView(Context c, AttributeSet a) {
        super(c, a);
        for (int i = 0; i < blobs.length; i++) {
            blobs[i] = new Paint(Paint.ANTI_ALIAS_FLAG);
            blobs[i].setStyle(Paint.Style.FILL);
        }
        dots.setColor(Color.WHITE);
        // 关键：走窗口级 GPU 硬件加速（LAYER_TYPE_NONE），不再强制软件层，
        // 也不额外创建离屏 layer；软件层下每帧的大面积径向渐变会把 CPU 打满。
        setLayerType(View.LAYER_TYPE_NONE, null);
    }

    @Override protected void onSizeChanged(int width, int height, int ow, int oh) {
        super.onSizeChanged(width, height, ow, oh);
        w = width; h = height;
        r = Math.max(width, height) * 0.55f;
        for (int i = 0; i < blobs.length; i++) {
            blobs[i].setShader(new RadialGradient(0, 0, r,
                    COLORS[i], 0x00000000, Shader.TileMode.CLAMP));
        }
        sheen.setShader(new LinearGradient(0, 0, 0, height * 0.55f,
                0x66FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP));
    }

    @Override protected void onDraw(Canvas cv) {
        super.onDraw(cv);
        if (r <= 0) return;
        for (int i = 0; i < blobs.length; i++) {
            double t = phase * Math.PI * 2 + i * 1.9;
            float cx = (float) (w * (0.5 + 0.42 * Math.sin(t * 0.7 + i)));
            float cy = (float) (h * (0.5 + 0.38 * Math.cos(t * 0.53 + i * 1.3)));
            cv.save();
            cv.translate(cx, cy);
            cv.drawCircle(0, 0, r, blobs[i]);
            cv.restore();
        }
        cv.drawRect(0, 0, w, h, sheen);

        // 细微光点：数量减半，alpha 用相位做极缓慢的呼吸
        for (int i = 0; i < 20; i++) {
            float x = (float) ((i * 73.37 % w));
            float y = (float) ((i * 131.71 % h));
            float a = 0.10f + 0.14f * (float) Math.sin(phase * 6.283 + i);
            dots.setAlpha((int) (a * 255));
            cv.drawCircle(x, y, 1.4f + (i % 3) * 0.5f, dots);
        }
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (windowVisible) startAnim();
    }

    @Override protected void onDetachedFromWindow() {
        stopAnim();
        super.onDetachedFromWindow();
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        windowVisible = visibility == View.VISIBLE;
        if (windowVisible) startAnim(); else stopAnim();
    }

    /** Activity 切后台时调用：彻底停掉动画，避免不可见状态下仍占用 CPU/GPU。 */
    public void setPaused(boolean p) {
        paused = p;
        if (p) stopAnim(); else if (windowVisible) startAnim();
    }

    /** 录制中降到 20fps：后台长时间录制更省电，界面仍保持流动观感。 */
    public void setLowPower(boolean low) {
        frameMs = low ? 50 : 33;
    }

    private void startAnim() {
        if (anim != null || paused || !windowVisible) return;
        lastFrameAt = 0;
        anim = ValueAnimator.ofFloat(0f, 1f);
        anim.setDuration(16000);
        anim.setRepeatCount(ValueAnimator.INFINITE);
        anim.setInterpolator(new LinearInterpolator());
        anim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override public void onAnimationUpdate(ValueAnimator a) {
                // 节流到 30fps：慢速流动动画 60fps 没有意义，只会白白占 GPU/电量
                long now = SystemClock.uptimeMillis();
                if (now - lastFrameAt < frameMs) return;
                lastFrameAt = now;
                phase = a.getAnimatedFraction();
                invalidate();
            }
        });
        anim.start();
    }

    private void stopAnim() {
        if (anim != null) { anim.cancel(); anim = null; }
    }
}
