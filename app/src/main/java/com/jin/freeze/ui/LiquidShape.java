package com.jin.freeze.ui;

import android.graphics.RadialGradient;
import android.graphics.Shader;

/**
 * 流光形态：色团布局 + 渐变手感。
 * 与配色（{@link LiquidThemes}）正交——形态管「长什么样」，配色管「什么颜色」。
 * 共用一套漂移公式，只是位置/半径/衰减不同，保证切换时手感一致。
 */
public final class LiquidShape {

    /** 形态名称，顺序与下方常量一致。 */
    public static final String[] NAMES = {"球状", "烟状", "散开", "光斑", "云海", "星云"};

    public static final int BALL = 0;     // 默认：清晰色团球
    public static final int SMOKE = 1;    // 无球，烟雾柔化
    public static final int SCATTER = 2;  // 全屏散开，看不见团
    public static final int BOKEH = 3;    // 散落光斑（失焦光点）
    public static final int CLOUD = 4;    // 大团云海横向舒展
    public static final int NEBULA = 5;   // 星云：中等亮核+外晕
    public static final int COUNT = NAMES.length;

    /** 渐变衰减档。 */
    public static final int FALLOFF_HARD = 0;    // 两档：中心满色→透明（球感）
    public static final int FALLOFF_SOFT = 1;    // 指数雾：无聚光点（烟感）
    public static final int FALLOFF_PLATEAU = 2; // 平台：中心不亮，外圈渐隐（散开感）
    public static final int FALLOFF_BOKEH = 3;   // 实心到 55% 再软落（光斑感）

    /** 一颗色团的几何参数（相对宽高）。 */
    public static final class Spec {
        final float baseX, baseY;
        final float travelX, travelY;
        final float radius;
        final float speedX, speedY;
        final float phase;
        final int falloff;
        /** 单团透明度系数（1 = 满），用来做一点层次差。 */
        final float alphaScale;

        Spec(float baseX, float baseY, float travelX, float travelY, float radius,
             float speedX, float speedY, float phase, int falloff, float alphaScale) {
            this.baseX = baseX;
            this.baseY = baseY;
            this.travelX = travelX;
            this.travelY = travelY;
            this.radius = radius;
            this.speedX = speedX;
            this.speedY = speedY;
            this.phase = phase;
            this.falloff = falloff;
            this.alphaScale = alphaScale;
        }
    }

    private LiquidShape() {
    }

    private static int idx(int shape) {
        return Math.max(0, Math.min(COUNT - 1, shape));
    }

    /** 形态的色光基透明度（还没有乘单团 alphaScale）。 */
    public static int baseAlpha(int shape, boolean night) {
        switch (idx(shape)) {
            case SMOKE:
                return night ? 115 : 135;
            case SCATTER:
                return night ? 75 : 55;
            case BOKEH:
                return night ? 150 : 170;
            case CLOUD:
                return night ? 95 : 75;
            case NEBULA:
                return night ? 125 : 105;
            case BALL:
            default:
                return night ? 100 : 120;
        }
    }

    /** 取形态的全部色团布局。 */
    public static Spec[] specs(int shape) {
        switch (idx(shape)) {
            case SMOKE:
                return new Spec[]{
                        new Spec(0.18f, 0.18f, 0.22f, 0.14f, 0.82f, 0.00017f, 0.00011f, 0f,
                                FALLOFF_SOFT, 1f),
                        new Spec(0.88f, 0.28f, 0.18f, 0.16f, 0.74f, 0.00013f, 0.00019f, 1.7f,
                                FALLOFF_SOFT, 1f),
                        new Spec(0.78f, 0.86f, 0.20f, 0.12f, 0.78f, 0.00015f, 0.00013f, 3.4f,
                                FALLOFF_SOFT, 0.9f),
                        new Spec(0.14f, 0.88f, 0.18f, 0.14f, 0.70f, 0.00011f, 0.00016f, 5.1f,
                                FALLOFF_SOFT, 1f),
                };
            case SCATTER:
                return new Spec[]{
                        new Spec(0.10f, 0.12f, 0.14f, 0.10f, 1.10f, 0.00012f, 0.00010f, 0f,
                                FALLOFF_PLATEAU, 1f),
                        new Spec(0.90f, 0.18f, 0.12f, 0.12f, 1.15f, 0.00010f, 0.00014f, 0.9f,
                                FALLOFF_PLATEAU, 1f),
                        new Spec(0.55f, 0.08f, 0.14f, 0.08f, 1.05f, 0.00013f, 0.00009f, 1.8f,
                                FALLOFF_PLATEAU, 0.9f),
                        new Spec(0.18f, 0.55f, 0.12f, 0.14f, 1.20f, 0.00011f, 0.00012f, 2.7f,
                                FALLOFF_PLATEAU, 1f),
                        new Spec(0.82f, 0.50f, 0.14f, 0.12f, 1.08f, 0.00012f, 0.00011f, 3.6f,
                                FALLOFF_PLATEAU, 1f),
                        new Spec(0.25f, 0.92f, 0.12f, 0.10f, 1.18f, 0.00010f, 0.00013f, 4.5f,
                                FALLOFF_PLATEAU, 0.95f),
                        new Spec(0.72f, 0.88f, 0.14f, 0.12f, 1.12f, 0.00013f, 0.00010f, 5.4f,
                                FALLOFF_PLATEAU, 1f),
                        new Spec(0.48f, 0.48f, 0.16f, 0.14f, 1.30f, 0.00009f, 0.00012f, 6.3f,
                                FALLOFF_PLATEAU, 1f),
                };
            case BOKEH:
                return new Spec[]{
                        new Spec(0.15f, 0.22f, 0.12f, 0.10f, 0.20f, 0.00016f, 0.00012f, 0.3f,
                                FALLOFF_BOKEH, 1f),
                        new Spec(0.78f, 0.18f, 0.10f, 0.12f, 0.16f, 0.00012f, 0.00015f, 1.1f,
                                FALLOFF_BOKEH, 0.9f),
                        new Spec(0.50f, 0.38f, 0.14f, 0.10f, 0.22f, 0.00014f, 0.00011f, 2.0f,
                                FALLOFF_BOKEH, 1f),
                        new Spec(0.22f, 0.62f, 0.12f, 0.14f, 0.18f, 0.00011f, 0.00016f, 2.8f,
                                FALLOFF_BOKEH, 0.95f),
                        new Spec(0.85f, 0.58f, 0.10f, 0.12f, 0.24f, 0.00013f, 0.00010f, 3.7f,
                                FALLOFF_BOKEH, 1f),
                        new Spec(0.40f, 0.82f, 0.14f, 0.10f, 0.17f, 0.00015f, 0.00013f, 4.6f,
                                FALLOFF_BOKEH, 0.9f),
                        new Spec(0.68f, 0.72f, 0.12f, 0.12f, 0.21f, 0.00010f, 0.00014f, 5.5f,
                                FALLOFF_BOKEH, 1f),
                        new Spec(0.12f, 0.40f, 0.10f, 0.14f, 0.15f, 0.00016f, 0.00011f, 6.4f,
                                FALLOFF_BOKEH, 0.85f),
                };
            case CLOUD:
                return new Spec[]{
                        new Spec(0.20f, 0.35f, 0.10f, 0.08f, 1.05f, 0.00008f, 0.00006f, 0f,
                                FALLOFF_PLATEAU, 1f),
                        new Spec(0.55f, 0.28f, 0.12f, 0.08f, 1.20f, 0.00007f, 0.00005f, 1.4f,
                                FALLOFF_PLATEAU, 1f),
                        new Spec(0.85f, 0.42f, 0.10f, 0.08f, 0.95f, 0.00008f, 0.00006f, 2.8f,
                                FALLOFF_PLATEAU, 0.9f),
                        new Spec(0.35f, 0.58f, 0.12f, 0.08f, 1.15f, 0.00006f, 0.00007f, 4.2f,
                                FALLOFF_PLATEAU, 1f),
                        new Spec(0.70f, 0.65f, 0.10f, 0.08f, 1.10f, 0.00008f, 0.00005f, 5.6f,
                                FALLOFF_PLATEAU, 0.95f),
                };
            case NEBULA:
                return new Spec[]{
                        new Spec(0.30f, 0.28f, 0.18f, 0.16f, 0.42f, 0.00014f, 0.00012f, 0.2f,
                                FALLOFF_BOKEH, 1f),
                        new Spec(0.72f, 0.22f, 0.16f, 0.14f, 0.36f, 0.00012f, 0.00015f, 1.2f,
                                FALLOFF_SOFT, 0.9f),
                        new Spec(0.18f, 0.60f, 0.14f, 0.18f, 0.48f, 0.00013f, 0.00011f, 2.2f,
                                FALLOFF_BOKEH, 1f),
                        new Spec(0.60f, 0.55f, 0.18f, 0.14f, 0.40f, 0.00011f, 0.00013f, 3.2f,
                                FALLOFF_SOFT, 0.95f),
                        new Spec(0.82f, 0.80f, 0.16f, 0.16f, 0.44f, 0.00012f, 0.00010f, 4.2f,
                                FALLOFF_BOKEH, 1f),
                        new Spec(0.40f, 0.88f, 0.14f, 0.12f, 0.38f, 0.00015f, 0.00014f, 5.2f,
                                FALLOFF_SOFT, 0.9f),
                };
            case BALL:
            default:
                return new Spec[]{
                        new Spec(0.22f, 0.20f, 0.20f, 0.12f, 0.62f, 0.00017f, 0.00011f, 0f,
                                FALLOFF_HARD, 1f),
                        new Spec(0.86f, 0.32f, 0.16f, 0.14f, 0.54f, 0.00013f, 0.00019f, 1.7f,
                                FALLOFF_HARD, 1f),
                        new Spec(0.72f, 0.82f, 0.18f, 0.10f, 0.50f, 0.00015f, 0.00013f, 3.4f,
                                FALLOFF_HARD, 0.85f),
                        new Spec(0.12f, 0.86f, 0.16f, 0.12f, 0.46f, 0.00011f, 0.00016f, 5.1f,
                                FALLOFF_HARD, 1f),
                };
        }
    }

    /**
     * 按衰减档建径向渐变。radiusPx 是最终绘制半径（px）。
     * color 自带的 alpha 会被当作「满值」，各档在它基础上再分配。
     */
    public static RadialGradient shader(float radiusPx, int color, int falloff) {
        float r = Math.max(1f, radiusPx);
        if (falloff == FALLOFF_HARD) {
            return new RadialGradient(0, 0, r, color, 0x00000000, Shader.TileMode.CLAMP);
        }
        int a = (color >>> 24) & 0xFF;
        int rgb = color & 0x00FFFFFF;
        int[] colors;
        float[] stops;
        switch (falloff) {
            case FALLOFF_PLATEAU:
                // 平台式：中心只到 62%（不是 100%），0~22% 保持，外圈渐隐 → 无聚光点
                colors = new int[]{
                        argb(a, 0.62f, rgb), argb(a, 0.62f, rgb), argb(a, 0.40f, rgb),
                        argb(a, 0.18f, rgb), argb(a, 0.06f, rgb), 0x00000000
                };
                stops = new float[]{0f, 0.22f, 0.50f, 0.75f, 0.90f, 1f};
                break;
            case FALLOFF_BOKEH:
                // 光斑：实心到 55% 再软落，像失焦光点
                colors = new int[]{
                        argb(a, 1f, rgb), argb(a, 0.92f, rgb), argb(a, 0.55f, rgb),
                        argb(a, 0.18f, rgb), argb(a, 0.04f, rgb), 0x00000000
                };
                stops = new float[]{0f, 0.55f, 0.72f, 0.88f, 0.96f, 1f};
                break;
            case FALLOFF_SOFT:
            default:
                // 指数雾：0/18/38/58/78/100% 处 100/60/30/12/3/0%
                colors = new int[]{
                        argb(a, 1f, rgb), argb(a, 0.60f, rgb), argb(a, 0.30f, rgb),
                        argb(a, 0.12f, rgb), argb(a, 0.03f, rgb), 0x00000000
                };
                stops = new float[]{0f, 0.18f, 0.38f, 0.58f, 0.78f, 1f};
                break;
        }
        return new RadialGradient(0, 0, r, colors, stops, Shader.TileMode.CLAMP);
    }

    private static int argb(int alpha, float scale, int rgb) {
        int a = Math.round(alpha * scale);
        return (Math.max(0, Math.min(255, a)) << 24) | rgb;
    }
}
