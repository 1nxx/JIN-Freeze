package com.jin.freeze.ui;

/**
 * 光影家族（光影 / 冰霜 / 深海 / 典藏）的配色分发器。
 *
 * <p>四款皮肤共用同一套渲染引擎（{@link LiquidBgView} 色光层、{@link GlassPane}
 * 玻璃盖面、Ui 的面板/按钮底），引擎只认「皮肤值」，配色由这里按皮肤值转发到
 * {@link GlassBg} / {@link FrostBg} / {@link AbyssBg} / {@link TreasureBg} / {@link DeepGrayBg}。
 * 未知值一律回落光影。
 *
 * <p><b>默认皮肤深色 = 深灰</b>（用户指定「深灰完整替换默认皮肤的深色/省电模式」）：
 * TREASURE 的深色模式不用 TreasureBg 夜间色，整套改走 {@link DeepGrayBg}；
 * TREASURE 浅色仍走 TreasureBg。原独立「深灰」皮肤入口已移除，其存档值映射回 TREASURE。
 */
public final class GlassPalettes {

    private GlassPalettes() {
    }

    /** 默认皮肤（TREASURE）的深色模式——用 DeepGrayBg 整套配色。 */
    private static boolean deepGray(int skin, boolean night) {
        return skin == Skin.TREASURE && night;
    }

    public static LiquidShape.Spec[] specs(int skin, boolean night) {
        return deepGray(skin, night) ? DeepGrayBg.specs(night)
                : skin == Skin.TREASURE ? TreasureBg.specs(night)
                : GlassBg.specs(night);
    }

    public static int bgTop(int skin, boolean night) {
        return deepGray(skin, night) ? DeepGrayBg.bgTop(night)
                : skin == Skin.FROST ? FrostBg.bgTop(night)
                : skin == Skin.ABYSS ? AbyssBg.bgTop(night)
                : skin == Skin.TREASURE ? TreasureBg.bgTop(night)
                : GlassBg.bgTop(night);
    }

    public static int bgBottom(int skin, boolean night) {
        return deepGray(skin, night) ? DeepGrayBg.bgBottom(night)
                : skin == Skin.FROST ? FrostBg.bgBottom(night)
                : skin == Skin.ABYSS ? AbyssBg.bgBottom(night)
                : skin == Skin.TREASURE ? TreasureBg.bgBottom(night)
                : GlassBg.bgBottom(night);
    }

    public static int blobColor(int skin, boolean night, int index) {
        return deepGray(skin, night) ? DeepGrayBg.blobColor(night, index)
                : skin == Skin.FROST ? FrostBg.blobColor(night, index)
                : skin == Skin.ABYSS ? AbyssBg.blobColor(night, index)
                : skin == Skin.TREASURE ? TreasureBg.blobColor(night, index)
                : GlassBg.blobColor(night, index);
    }

    public static int baseAlpha(int skin, boolean night) {
        return deepGray(skin, night) ? DeepGrayBg.baseAlpha(night)
                : skin == Skin.FROST ? FrostBg.baseAlpha(night)
                : skin == Skin.ABYSS ? AbyssBg.baseAlpha(night)
                : skin == Skin.TREASURE ? TreasureBg.baseAlpha(night)
                : GlassBg.baseAlpha(night);
    }

    // ---------- 玻璃面板（GlassPane 用） ----------

    public static int paneTop(int skin, boolean night) {
        return deepGray(skin, night) ? DeepGrayBg.paneTop(night)
                : skin == Skin.FROST ? FrostBg.paneTop(night)
                : skin == Skin.ABYSS ? AbyssBg.paneTop(night)
                : skin == Skin.TREASURE ? TreasureBg.paneTop(night)
                : GlassBg.paneTop(night);
    }

    public static int paneBottom(int skin, boolean night) {
        return deepGray(skin, night) ? DeepGrayBg.paneBottom(night)
                : skin == Skin.FROST ? FrostBg.paneBottom(night)
                : skin == Skin.ABYSS ? AbyssBg.paneBottom(night)
                : skin == Skin.TREASURE ? TreasureBg.paneBottom(night)
                : GlassBg.paneBottom(night);
    }

    public static int paneSpecular(int skin, boolean night) {
        return deepGray(skin, night) ? DeepGrayBg.paneSpecular(night)
                : skin == Skin.FROST ? FrostBg.paneSpecular(night)
                : skin == Skin.ABYSS ? AbyssBg.paneSpecular(night)
                : skin == Skin.TREASURE ? TreasureBg.paneSpecular(night)
                : GlassBg.paneSpecular(night);
    }

    public static int paneStroke(int skin, boolean night) {
        return deepGray(skin, night) ? DeepGrayBg.paneStroke(night)
                : skin == Skin.FROST ? FrostBg.paneStroke(night)
                : skin == Skin.ABYSS ? AbyssBg.paneStroke(night)
                : skin == Skin.TREASURE ? TreasureBg.paneStroke(night)
                : GlassBg.paneStroke(night);
    }

    // ---------- 圆形按钮（fab） ----------

    public static int fabTop(int skin, boolean night) {
        return deepGray(skin, night) ? DeepGrayBg.fabTop(night)
                : skin == Skin.FROST ? FrostBg.fabTop(night)
                : skin == Skin.ABYSS ? AbyssBg.fabTop(night)
                : skin == Skin.TREASURE ? TreasureBg.fabTop(night)
                : GlassBg.fabTop(night);
    }

    public static int fabBottom(int skin, boolean night) {
        return deepGray(skin, night) ? DeepGrayBg.fabBottom(night)
                : skin == Skin.FROST ? FrostBg.fabBottom(night)
                : skin == Skin.ABYSS ? AbyssBg.fabBottom(night)
                : skin == Skin.TREASURE ? TreasureBg.fabBottom(night)
                : GlassBg.fabBottom(night);
    }

    public static int fabSpecular(int skin, boolean night) {
        return deepGray(skin, night) ? DeepGrayBg.fabSpecular(night)
                : skin == Skin.FROST ? FrostBg.fabSpecular(night)
                : skin == Skin.ABYSS ? AbyssBg.fabSpecular(night)
                : skin == Skin.TREASURE ? TreasureBg.fabSpecular(night)
                : GlassBg.fabSpecular(night);
    }

    public static int fabStroke(int skin, boolean night) {
        return deepGray(skin, night) ? DeepGrayBg.fabStroke(night)
                : skin == Skin.FROST ? FrostBg.fabStroke(night)
                : skin == Skin.ABYSS ? AbyssBg.fabStroke(night)
                : skin == Skin.TREASURE ? TreasureBg.fabStroke(night)
                : GlassBg.fabStroke(night);
    }

    public static int fabBgTop(int skin, boolean night) {
        return deepGray(skin, night) ? DeepGrayBg.fabBgTop(night)
                : skin == Skin.FROST ? FrostBg.fabBgTop(night)
                : skin == Skin.ABYSS ? AbyssBg.fabBgTop(night)
                : skin == Skin.TREASURE ? TreasureBg.fabBgTop(night)
                : GlassBg.fabBgTop(night);
    }

    public static int fabBgBottom(int skin, boolean night) {
        return deepGray(skin, night) ? DeepGrayBg.fabBgBottom(night)
                : skin == Skin.FROST ? FrostBg.fabBgBottom(night)
                : skin == Skin.ABYSS ? AbyssBg.fabBgBottom(night)
                : skin == Skin.TREASURE ? TreasureBg.fabBgBottom(night)
                : GlassBg.fabBgBottom(night);
    }
}
