package com.jin.freeze.ui;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;

/**
 * 背景皮肤（出厂默认是「默认」= 静止浅灰白底，值 {@link #CLASSIC}）：
 * <ul>
 *   <li>{@link #CLASSIC} 「默认」——静止浅灰白底（{@code #F2F5F9}），深色自动配套，无漂移不耗电</li>
 *   <li>{@link #LIQUID} 「流光」——渐变 + 缓慢漂移的色光</li>
 *   <li>{@link #DEFAULT} 「经典」——纯色底或自定义壁纸（原默认皮肤，改名后排在列表末尾）</li>
 * </ul>
 * 列表顺序见 {@link #ORDER}；取值与列表行号的互转用 {@link #indexOf(int)} / {@link #at(int)}。
 * 「默认」与流光都属「铺底皮肤」：忽略自定义壁纸、整页铺一层底色、弹窗/按钮走玻璃底，
 * 用 {@link #flowing(Context)} 判断；「色光风格 / 形态 / 性能」这些流光专属项仍用
 * {@link #liquid(Context)} 判断，「默认」下不显示。
 */
public final class Skin {

    public static final int DEFAULT = 0;
    public static final int LIQUID = 1;
    /** 静止的浅灰白底（出厂默认外观，显示名「默认」）。 */
    public static final int CLASSIC = 2;

    /** 皮肤显示名，下标即皮肤值：纯色壁纸款叫「经典」，静止浅灰白款就是出厂默认「默认」。 */
    public static final String[] NAMES = {"经典", "流光", "默认"};
    public static final int COUNT = NAMES.length;
    /** 选择列表的显示顺序：默认（静止浅灰白）置顶，其次流光，最后经典（纯色/壁纸）。 */
    public static final int[] ORDER = {CLASSIC, LIQUID, DEFAULT};
    /** 与 {@link #ORDER} 一一对应的列表文字。 */
    public static final String[] PICKER_NAMES = {NAMES[CLASSIC], NAMES[LIQUID], NAMES[DEFAULT]};

    private static final String PREFS = "freeze_list";
    private static final String KEY = "bg_skin";
    private static final String THEME_KEY = "bg_skin_theme";
    private static final String SHAPE_KEY = "bg_skin_shape";
    private static final String POWER_KEY = "liquid_power";
    /** 流光性能：1 = 性能（默认，正常漂移），0 = 省电（色光静止）。 */
    public static final int POWER_PERFORMANCE = 1;
    public static final int POWER_SAVER = 0;

    private Skin() {
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static int valid(int v) {
        return v == LIQUID ? LIQUID : (v == CLASSIC ? CLASSIC : DEFAULT);
    }

    /**
     * 当前皮肤值。没存过这个键时：出厂默认是「默认」（静止浅灰白底，值 {@link #CLASSIC}）；
     * 但如果用户已经设过自定义壁纸（老版本升级上来），保持 {@link #DEFAULT}，壁纸才不会被铺底盖掉。
     */
    public static int get(Context c) {
        SharedPreferences p = prefs(c);
        if (!p.contains(KEY)) {
            boolean hasWallpaper = p.contains("wallpaper_uri") || p.contains("panel_wallpaper_uri");
            return hasWallpaper ? DEFAULT : CLASSIC;
        }
        return valid(p.getInt(KEY, CLASSIC));
    }

    public static boolean liquid(Context c) {
        return c != null && get(c) == LIQUID;
    }

    /** 当前是否为「默认」皮肤（静止浅灰白底）。 */
    public static boolean classic(Context c) {
        return c != null && get(c) == CLASSIC;
    }

    /**
     * 是否「铺底皮肤」（默认或流光）：忽略壁纸、整页铺底、弹窗/按钮走玻璃层。
     * 与 {@link #liquid(Context)} 的区别是「默认」也算铺底，但它没有色光漂移与流光专属设置。
     */
    public static boolean flowing(Context c) {
        if (c == null) {
            return false;
        }
        int v = get(c);
        return v == LIQUID || v == CLASSIC;
    }

    /** 皮肤显示名。 */
    public static String name(Context c) {
        return name(get(c));
    }

    /** 指定皮肤值对应的显示名。 */
    public static String name(int skin) {
        int v = valid(skin);
        return NAMES[v];
    }

    /** 皮肤值在选择列表里的行号（{@link #ORDER} 下标）；越界回 0。 */
    public static int indexOf(int skin) {
        int v = valid(skin);
        for (int i = 0; i < ORDER.length; i++) {
            if (ORDER[i] == v) {
                return i;
            }
        }
        return 0;
    }

    /** 选择列表行号 → 皮肤值；越界回第 0 行。 */
    public static int at(int index) {
        return (index >= 0 && index < ORDER.length) ? ORDER[index] : ORDER[0];
    }

    public static void set(Context c, int skin) {
        prefs(c).edit().putInt(KEY, valid(skin)).apply();
    }

    public static int liquidPower(Context c) {
        return prefs(c).getInt(POWER_KEY, POWER_PERFORMANCE) == POWER_SAVER
                ? POWER_SAVER : POWER_PERFORMANCE;
    }

    public static void setLiquidPower(Context c, int power) {
        prefs(c).edit().putInt(POWER_KEY,
                power == POWER_SAVER ? POWER_SAVER : POWER_PERFORMANCE).apply();
    }

    /** 流光 + 省电：色光画一帧就停，不再按 10fps 重绘。经典本身静态，不走重绘。 */
    public static boolean liquidLowPower(Context c) {
        return liquid(c) && liquidPower(c) == POWER_SAVER;
    }

    public static boolean night(Context c) {
        return (c.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    /** 流光色光风格索引（{@link LiquidThemes}），0 = 幻彩。 */
    public static int theme(Context c) {
        return prefs(c).getInt(THEME_KEY, 0);
    }

    public static void setTheme(Context c, int theme) {
        prefs(c).edit().putInt(THEME_KEY,
                Math.max(0, Math.min(LiquidThemes.COUNT - 1, theme))).apply();
    }

    /** 流光形态索引（{@link LiquidShape}），0 = 球状。 */
    public static int shape(Context c) {
        return prefs(c).getInt(SHAPE_KEY, LiquidShape.BALL);
    }

    public static void setShape(Context c, int shape) {
        prefs(c).edit().putInt(SHAPE_KEY,
                Math.max(0, Math.min(LiquidShape.COUNT - 1, shape))).apply();
    }
}
