package com.jin.freeze.ui;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;

/** 背景皮肤：默认（纯色/自定义壁纸）与流光（渐变 + 缓慢漂移的色光）。 */
public final class Skin {

    public static final int DEFAULT = 0;
    public static final int LIQUID = 1;

    private static final String PREFS = "freeze_list";
    private static final String KEY = "bg_skin";
    private static final String THEME_KEY = "bg_skin_theme";
    private static final String SHAPE_KEY = "bg_skin_shape";

    private Skin() {
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static int get(Context c) {
        int v = prefs(c).getInt(KEY, DEFAULT);
        return v == LIQUID ? LIQUID : DEFAULT;
    }

    public static boolean liquid(Context c) {
        return c != null && get(c) == LIQUID;
    }

    public static void set(Context c, int skin) {
        prefs(c).edit().putInt(KEY, skin == LIQUID ? LIQUID : DEFAULT).apply();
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
