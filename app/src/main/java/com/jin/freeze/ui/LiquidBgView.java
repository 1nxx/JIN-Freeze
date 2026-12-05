package com.jin.freeze.ui;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.os.SystemClock;
import android.view.View;

/**
 * 液态背景：一层基础渐变 + 四团缓慢漂移的柔性色光。
 * 只用径向渐变画圆，不做实时模糊/截图，单帧就 5 次绘制调用，功耗很低。
 * 不可见时（弹窗关闭、页面切走）自动停止重绘，不占 CPU/GPU。
 */
public class LiquidBgView extends View {

    private static final class Blob {
        float baseX, baseY;      // 静息位置（相对宽高）
        float travelX, travelY;  // 漂移幅度
        float radius;            // 半径（相对宽度）
        float speedX, speedY;    // 角速度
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

    private int width, height;
    private boolean night;
    /** 色团移动很慢，10fps 足够顺滑；比 60fps 省大约六分之五的绘制开销。 */
    private static final long FRAME_DELAY_MS = 100;
    private boolean attached;

    public LiquidBgView(Context context) {
        super(context);
        night = (getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        rebuildBlobs();
    }

    /**
     * 按当前流光形态 + 配色重建色团（形态切换可能改个数）。
     * 构造与换主题/换形态共用。
     */
    private void rebuildBlobs() {
        boolean classic = Skin.classic(getContext());
        LiquidShape.Spec[] specs = LiquidShape.specs(Skin.shape(getContext()));
        int theme = Skin.theme(getContext());
        int alpha = LiquidShape.baseAlpha(Skin.shape(getContext()), night);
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
            // 经典是静态雾面：色光对比度再压低一档，避免看成四团彩色光斑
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
        boolean classic = Skin.classic(getContext());
        int theme = Skin.theme(getContext());
        int top = classic ? ClassicBg.bgTop(night) : LiquidThemes.bgTop(theme, night);
        int bottom = classic ? ClassicBg.bgBottom(night) : LiquidThemes.bgBottom(theme, night);
        bgPaint.setShader(new LinearGradient(0, 0, w(0.42f), height,
                top, bottom, Shader.TileMode.CLAMP));
        for (Blob b : blobs) {
            b.shader = LiquidShape.shader(b.radius * width, b.color, b.falloff);
        }
    }

    /**
     * 换色光风格 / 流光形态时原地刷新：只换颜色与布局，不动漂移时间轴，
     * 这样页面背景立刻跟着设置变，不用重进 App。
     */
    public void applyTheme() {
        rebuildBlobs();
        rebuildShaders();
        invalidate();
    }

    private float w(float ratio) {
        return width * ratio;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        width = w;
        height = h;
        rebuildShaders();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (width == 0 || height == 0 || blobs == null) {
            return;
        }
        boolean classic = Skin.classic(getContext());
        canvas.drawRect(0, 0, width, height, bgPaint);
        // 经典皮肤完全静止：时间轴锁死为 0，色团停在静息位置，只画这一帧
        float seconds = classic ? 0f : (SystemClock.uptimeMillis() - startTime) / 1000f;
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
        // 10fps 慢速漂移：肉眼几乎看不出跳帧，绘制开销远低于 60fps；
        // 省电模式与经典皮肤都只画当前一帧，不再调度下一次重绘
        if (!classic && attached && !Skin.liquidLowPower(getContext())) {
            postInvalidateDelayed(FRAME_DELAY_MS);
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
        invalidate();
    }

    @Override
    protected void onDetachedFromWindow() {
        attached = false;
        super.onDetachedFromWindow();
    }

    /** 按透明度百分比取一层玻璃底（给弹窗内容面板用）。 */
    public static int glassColor(Context c, boolean night, int pct) {
        int base = night ? Color.BLACK : Color.WHITE;
        int a = Math.round(255 * Math.max(0, Math.min(100, pct)) / 100f);
        return Color.argb(a, Color.red(base), Color.green(base), Color.blue(base));
    }
}
