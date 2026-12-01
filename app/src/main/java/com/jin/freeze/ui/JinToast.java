package com.jin.freeze.ui;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.jin.freeze.R;

/**
 * 凚统一的轻提示：自绘小胶囊 = 凚的 logo + 文案。
 *
 * 不用系统 Toast 的默认样式的原因：Android 12 起系统会在文字左边自动塞一个应用图标，
 * 这个图标在 SystemUI 里按包名二次加载，取不到时就显示成「未知图标」（灰色机器人）。
 * 这里自己贴 {@link R.drawable#ic_launcher}，任何机型、任何皮肤下都是凚自己的标志。
 * 尺寸、圆角、配色与 {@link FrozenTip} 的「已冻结」提示同一套，视觉上是一家的。
 */
public final class JinToast {

    /** 浅色：白色 90% 不透明 + 极淡描边，深色：中性灰 90%。 */
    private static final int BG_LIGHT = 0xE6FFFFFF;
    private static final int BG_DARK = 0xE64A4F57;
    private static final int TEXT_LIGHT = 0xFF1A1A1A;
    private static final int TEXT_DARK = 0xFFFFFFFF;
    private static final int EDGE_LIGHT = 0x14000000;
    private static final int EDGE_DARK = 0x33FFFFFF;

    private JinToast() {
    }

    public static void show(Context c, CharSequence text) {
        show(c, text, Toast.LENGTH_SHORT);
    }

    public static void show(Context c, CharSequence text, int duration) {
        if (c == null || text == null) {
            return;
        }
        final Context app = c.getApplicationContext();
        // 设置里勾了「去掉 toast 提示」后统一静默，调用点不用各写一遍
        if (app.getSharedPreferences("freeze_list", Context.MODE_PRIVATE)
                .getBoolean("hide_toasts", false)) {
            return;
        }
        // 批量冻结等工作线程也会调到，Toast 构造要求有 Looper，统一投到主线程
        new Handler(Looper.getMainLooper()).post(() -> showOnMain(app, text, duration));
    }

    /** 已经确认要显示、且跳过「去掉提示」判断的入口（服务里用）。 */
    public static void showAlways(Context c, CharSequence text) {
        if (c == null || text == null) {
            return;
        }
        final Context app = c.getApplicationContext();
        new Handler(Looper.getMainLooper()).post(
                () -> showOnMain(app, text, Toast.LENGTH_SHORT));
    }

    private static void showOnMain(Context app, CharSequence text, int duration) {
        boolean night = (app.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        int padH = dp(app, 14);
        int padV = dp(app, 10);

        LinearLayout row = new LinearLayout(app);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(padH, padV, padH, padV);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(night ? BG_DARK : BG_LIGHT);
        bg.setCornerRadius(dp(app, 22));
        bg.setStroke(Math.max(1, dp(app, 0.6f)), night ? EDGE_DARK : EDGE_LIGHT);
        row.setBackground(bg);

        ImageView logo = new ImageView(app);
        logo.setImageResource(R.drawable.ic_launcher);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int side = dp(app, 18);
        row.addView(logo, new LinearLayout.LayoutParams(side, side));

        TextView tv = new TextView(app);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setTextColor(night ? TEXT_DARK : TEXT_LIGHT);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.leftMargin = dp(app, 8);
        row.addView(tv, tlp);

        Toast t = new Toast(app);
        t.setView(row);
        t.setDuration(duration);
        t.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL, 0, dp(app, 112));
        t.show();
    }

    private static int dp(Context c, float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                c.getResources().getDisplayMetrics()));
    }
}
