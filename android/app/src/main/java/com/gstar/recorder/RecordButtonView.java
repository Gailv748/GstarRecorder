package com.gstar.recorder;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.LinearInterpolator;

/**
 * 支付宝蓝液态玻璃录制按钮：玻璃光晕 + 渐变核心 + 旋转光环 + 顶部高光。
 *
 * 性能要点（v1.4）：
 *  · 所有 Shader / Path / RectF 在尺寸或状态变化时预建并复用，onDraw 内零对象分配；
 *  · 去掉软件层才生效的 setShadowLayer（CPU 模糊，最贵的一次绘制），改由光晕承担；
 *  · 走硬件加速，重绘节流到 30fps，窗口不可见时暂停旋转动画。
 */
public class RecordButtonView extends View {

    private static final long FRAME_MS = 33;   // ≈30fps
    private final int[] SWEEP = ThemeManager.sweep();   // 随主题变化，recreate 时重建

    private boolean recording = false;
    private float phase = 0f;
    private ValueAnimator anim;
    private long lastFrameAt;
    private boolean windowVisible = true;

    private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint coreGlass = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint coreMain = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint icon = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sheen = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final Path glassPath = new Path();
    private final RectF iconRect = new RectF();
    private float cx, cy, r;

    public RecordButtonView(Context c, AttributeSet a) {
        super(c, a);
        glow.setStyle(Paint.Style.FILL);
        ring.setStyle(Paint.Style.STROKE);
        coreGlass.setStyle(Paint.Style.FILL);
        coreMain.setStyle(Paint.Style.FILL);
        rim.setStyle(Paint.Style.STROKE);
        icon.setStyle(Paint.Style.FILL);
        icon.setColor(Color.WHITE);
        sheen.setStyle(Paint.Style.FILL);
        // 走窗口级硬件加速，不额外建离屏 layer（layer 每帧都要重绘纹理，反而更费）
        setLayerType(View.LAYER_TYPE_NONE, null);
        setClickable(true);
        setFocusable(true);
    }

    public void setRecording(boolean r) {
        if (recording == r) return;
        recording = r;
        rebuildShaders();
        if (r && windowVisible) startAnim(); else stopAnim();
        invalidate();
    }

    @Override protected void onSizeChanged(int width, int height, int ow, int oh) {
        super.onSizeChanged(width, height, ow, oh);
        cx = width / 2f; cy = height / 2f;
        r = Math.min(width, height) / 2f;
        if (r <= 0) return;
        glassPath.reset();
        glassPath.addCircle(cx, cy, r * 0.66f, Path.Direction.CW);
        float s = r * 0.19f;
        iconRect.set(cx - s, cy - s, cx + s, cy + s);
        rebuildShaders();
        if (recording && windowVisible) startAnim();
    }

    /** 所有渐变只在尺寸 / 录制状态变化时重建，绘制帧里不再 new 任何对象。 */
    private void rebuildShaders() {
        if (r <= 0) return;
        glow.setShader(new RadialGradient(cx, cy, r,
                recording ? 0x55FF6B6B : ((0x55FFFFFF & ThemeManager.primary()) | 0x55000000),
                0x00000000, Shader.TileMode.CLAMP));
        ring.setShader(new SweepGradient(cx, cy, SWEEP, null));
        ring.setStrokeWidth(r * 0.045f);
        rim.setColor(0xCCFFFFFF);
        rim.setStrokeWidth(r * 0.02f);
        coreGlass.setShader(new LinearGradient(cx - r, cy - r, cx + r, cy + r,
                0x33FFFFFF, 0x0DFFFFFF, Shader.TileMode.CLAMP));
        coreMain.setShader(new LinearGradient(cx - r, cy - r, cx + r, cy + r,
                recording ? 0xFFFF8A8A : ThemeManager.coreLight(),
                recording ? 0xFFE14D4D : ThemeManager.primaryDark(),
                Shader.TileMode.CLAMP));
        sheen.setShader(new LinearGradient(cx, cy - r * 0.66f, cx, cy + r * 0.1f,
                0x66FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP));
    }

    private void startAnim() {
        if (anim != null) return;
        lastFrameAt = 0;
        anim = ValueAnimator.ofFloat(0f, 1f);
        anim.setDuration(3200);
        anim.setRepeatCount(ValueAnimator.INFINITE);
        anim.setInterpolator(new LinearInterpolator());
        anim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override public void onAnimationUpdate(ValueAnimator a) {
                long now = SystemClock.uptimeMillis();
                if (now - lastFrameAt < FRAME_MS) return;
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

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (recording && windowVisible) startAnim();
    }

    @Override protected void onDetachedFromWindow() {
        stopAnim();
        super.onDetachedFromWindow();
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        windowVisible = visibility == View.VISIBLE;
        if (recording && windowVisible) startAnim(); else stopAnim();
    }

    @Override protected void onDraw(Canvas cv) {
        super.onDraw(cv);
        if (r <= 0) return;

        float breath = 1f + (recording ? 0.03f * (float) Math.sin(phase * Math.PI * 6) : 0f);

        // 外层彩色光晕（同时承担原先 shadowLayer 的柔光效果）
        cv.drawCircle(cx, cy, r * breath, glow);

        // 玻璃外环：旋转的极光色
        cv.save();
        if (recording) cv.rotate(phase * 360f, cx, cy);
        cv.drawCircle(cx, cy, r * 0.90f, ring);
        cv.restore();

        // 半透明玻璃底盘
        cv.drawCircle(cx, cy, r * 0.79f, rim);
        cv.drawCircle(cx, cy, r * 0.78f, coreGlass);

        // 蓝色（录制中变珊瑚红）渐变核心
        cv.drawCircle(cx, cy, r * 0.66f * breath, coreMain);

        // 顶部液态玻璃高光
        cv.save();
        cv.clipPath(glassPath);
        cv.drawRect(cx - r, cy - r, cx + r, cy, sheen);
        cv.restore();

        // 中心图标：圆点 / 停止方块
        if (recording) {
            cv.drawRoundRect(iconRect, r * 0.05f, r * 0.05f, icon);
        } else {
            cv.drawCircle(cx, cy, r * 0.22f, icon);
        }
    }
}
