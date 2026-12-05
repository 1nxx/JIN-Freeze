package com.jin.freeze.ui;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;

/**
 * 液态色光的 Drawable 形态：给 Dialog 窗口背景用。
 * 窗口背景不参与 measure/layout，所以不会像往 decor 塞 MATCH_PARENT View 那样
 * 把 WRAP_CONTENT 的弹窗撑成整屏高。配色/漂移与 {@link LiquidBgView} 完全同一套。
 */
public class LiquidBgDrawable extends Drawable {

    private static final class Blob {
        float baseX, baseY;
        float travelX, travelY;
        float radius;
        float speedX, speedY;
        float phase;
        int color;
        int falloff;
        float alphaScale;
        RadialGradient shader;
    }

    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint blobPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private Blob[] blobs;
    private final long startTime = SystemClock.uptimeMillis();
    private final boolean night;
    private final Context appContext;

    /** 还活着的液态 Drawable：换色光风格/形态时统一原地换色。弱引用，背景被替换后自动回收。 */
    private static final java.util.Set<LiquidBgDrawable> LIVE =
            java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());

    private int width, height;
    private boolean running;
    /** 整层不透明度（0–255）：「设置页与快面板透明度」派发下来的那一档。 */
    private int drawAlpha = 255;
    /** 与 LiquidBgView 同一档：10fps 慢速漂移。 */
    private static final long FRAME_DELAY_MS = 100;
    // 玻璃底板本身不再各自定时重绘：页面里往往有十几块，
    // 每块 10fps 会叠加成 120fps 的逐帧刷新。漂移动画统一交给页面的 LiquidBgView，
    // 底板只画一次静态底色（半透明叠加，肉眼几乎看不出差别）。

    public LiquidBgDrawable(Context context) {
        appContext = context.getApplicationContext();
        night = (context.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        rebuildBlobs();
        LIVE.add(this);
    }

    /**
     * 按当前流光形态 + 配色重建色团（形态切换可能改个数）。
     * 构造与换主题/换形态共用。
     */
    private void rebuildBlobs() {
        boolean classic = Skin.classic(appContext);
        LiquidShape.Spec[] specs = LiquidShape.specs(Skin.shape(appContext));
        int theme = Skin.theme(appContext);
        int alpha = LiquidShape.baseAlpha(Skin.shape(appContext), night);
        blobs = new Blob[specs.length];
        for (int i = 0; i < specs.length; i++) {
            LiquidShape.Spec s = specs[i];
            Blob b = new Blob();
            b.baseX = s.baseX;
            b.baseY = s.baseY;
            b.travelX = s.travelX;
            b.travelY = s.travelY;
            b.radius = s.radius;
            b.speedX = s.speedX;
            b.speedY = s.speedY;
            b.phase = s.phase;
            b.falloff = s.falloff;
            b.alphaScale = s.alphaScale;
            int color = classic ? ClassicBg.blobColor(night, i % 4)
                    : LiquidThemes.blobColor(theme, night, i % 4);
            int a = Math.round((classic ? alpha * 0.55f : alpha) * s.alphaScale);
            b.color = withAlpha(color, a);
            blobs[i] = b;
        }
    }

    private static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | (Math.max(0, Math.min(255, alpha)) << 24);
    }

    /** 按色团半径/衰减档重建渐变（换色/换形态/尺寸变化后必调）。 */
    private void rebuildShaders() {
        if (width <= 0 || blobs == null) {
            return;
        }
        boolean classic = Skin.classic(appContext);
        int theme = Skin.theme(appContext);
        int top = classic ? ClassicBg.bgTop(night) : LiquidThemes.bgTop(theme, night);
        int bottom = classic ? ClassicBg.bgBottom(night) : LiquidThemes.bgBottom(theme, night);
        bgPaint.setShader(new LinearGradient(0, 0, width * 0.42f, height,
                top, bottom, Shader.TileMode.CLAMP));
        for (Blob b : blobs) {
            b.shader = LiquidShape.shader(b.radius * width, b.color, b.falloff);
        }
    }

    /**
     * 换色光风格 / 流光形态时原地刷新：只换颜色与布局，不动漂移时间轴。
     * 弹窗卡片还在屏上时立刻跟着新配色走，不用关了重开。
     */
    public void applyTheme() {
        rebuildBlobs();
        rebuildShaders();
        invalidateSelf();
    }

    /** 换色光风格/形态后，把还活着的液态 Drawable 全部原地换色（页面层走 {@link LiquidBgView#applyTheme()}）。 */
    public static void refreshAllThemes() {
        for (LiquidBgDrawable d : LIVE) {
            if (d != null) {
                d.applyTheme();
            }
        }
    }

    /** 启动 10fps 漂移；省电模式下只画一帧，重复调用安全。 */
    public void start() {
        // 只画一帧静态底色，不再参与漂移
        running = false;
        invalidateSelf();
    }

    /** 流光性能切换后重画一帧（底板始终静态）。 */
    public void refreshPower() {
        running = false;
        invalidateSelf();
    }

    public static void refreshAllPower() {
        for (LiquidBgDrawable d : LIVE) {
            if (d != null) {
                d.refreshPower();
            }
        }
    }

    /** 停止重绘；窗口还在时静止一帧不耗电。 */
    public void stop() {
        running = false;
    }

    @Override
    protected void onBoundsChange(Rect bounds) {
        super.onBoundsChange(bounds);
        width = bounds.width();
        height = bounds.height();
        rebuildShaders();
    }

    @Override
    public void draw(Canvas canvas) {
        if (width <= 0 || height <= 0 || blobs == null) {
            return;
        }
        bgPaint.setAlpha(drawAlpha);
        blobPaint.setAlpha(drawAlpha);
        canvas.drawRect(0, 0, width, height, bgPaint);
        // 经典皮肤时间轴锁死为 0（静息位置），其余皮肤按启动时刻漂移
        float seconds = Skin.classic(appContext) ? 0f
                : (SystemClock.uptimeMillis() - startTime) / 1000f;
        for (Blob b : blobs) {
            float x = width * (b.baseX
                    + b.travelX * (float) Math.sin(seconds * b.speedX * 1000f + b.phase));
            float y = height * (b.baseY
                    + b.travelY * (float) Math.cos(seconds * b.speedY * 1000f + b.phase * 1.3f));
            if (b.shader == null) {
                b.shader = LiquidShape.shader(b.radius * width, b.color, b.falloff);
            }
            blobPaint.setShader(b.shader);
            canvas.save();
            canvas.translate(x, y);
            canvas.drawCircle(0, 0, Math.max(1f, b.radius * width), blobPaint);
            canvas.restore();
        }
    }

    @Override
    public void setAlpha(int alpha) {
        // 铺底 drawable 是自绘的（底色 + 色团），必须自己吃 alpha：
        // 「设置页与快面板透明度」就是靠 LayerDrawable 把 alpha 派发到这一层来生效的
        int a = Math.max(0, Math.min(255, alpha));
        if (drawAlpha == a) {
            return;
        }
        drawAlpha = a;
        invalidateSelf();
    }

    @Override
    public int getAlpha() {
        return drawAlpha;
    }

    @Override
    public void setColorFilter(ColorFilter colorFilter) {
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
