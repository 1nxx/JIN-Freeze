package com.jin.freeze.ui;

import com.jin.freeze.R;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.IntentFilter;
import android.net.Uri;
import android.provider.Settings;
import androidx.core.content.ContextCompat;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewTreeObserver;

import java.lang.ref.WeakReference;

/**
 * 全屏模式及旧半屏 Activity 回退使用的品牌承载层。
 * 正常半屏 Overlay 启动已迁移到无 UI 的 PanelEntryActivity，直接启动 PanelOverlayService；
 * 本 Activity 仅在全屏模式或用户主动选择旧半屏回退时使用。
 */
public class LaunchActivity extends Activity {

    private static final String PREFS = "freeze_list";
    private static final String KEY_FULLSCREEN_OPEN = "fullscreen_open";
    /** 「隐藏后台」：两种形态共用一个 hide_recents 开关。 */
    private static final String KEY_HIDE_RECENTS = "hide_recents";
    public static final String EXTRA_FORCE_PANEL = "com.jin.freeze.extra.FORCE_PANEL";
    private static final int REQUEST_OVERLAY_PERMISSION = 7822;
    private boolean waitingOverlayPermission;
    private boolean serviceStarted;
    private boolean receiverRegistered;
    private boolean fallbackDialogShown;
    private static final long SPLASH_FALLBACK_MS = 8000L;
    private static final long MIN_SPLASH_VISIBLE_MS = 320L;
    private static final long TARGET_FRAME_HOLD_MS = 64L;

    private static volatile WeakReference<LaunchActivity> activeSplash =
            new WeakReference<>(null);

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private boolean targetStarted;
    private boolean dismissScheduled;
    private boolean dismissed;
    private long splashShownAt;
    private Runnable fallbackDismiss;

    private final BroadcastReceiver overlayReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            if (PanelOverlayService.ACTION_OVERLAY_READY.equals(intent.getAction())) {
                serviceStarted = true;
                dismissSplash();
            } else if (PanelOverlayService.ACTION_OVERLAY_FAILED.equals(intent.getAction())) {
                serviceStarted = false;
                String detail = intent.getStringExtra("error");
                String message = "悬浮窗启动失败。";
                if (detail != null && !detail.trim().isEmpty()) {
                    message += "\n\n故障阶段及原因：\n" + detail.trim();
                } else {
                    message += "\n\n服务未提供异常详情，请检查系统悬浮窗权限及前台服务限制。";
                }
                showLegacyFallback(message);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_launch_splash);
        activeSplash = new WeakReference<>(this);
        IntentFilter overlayFilter = new IntentFilter(PanelOverlayService.ACTION_OVERLAY_READY);
        overlayFilter.addAction(PanelOverlayService.ACTION_OVERLAY_FAILED);
        androidx.core.content.ContextCompat.registerReceiver(this, overlayReceiver,
                overlayFilter, ContextCompat.RECEIVER_NOT_EXPORTED);
        receiverRegistered = true;

        // 系统栏与品牌底色一致，避免透明状态栏/导航栏被 ROM 临时填成黑色或白色。
        getWindow().setStatusBarColor(getColor(R.color.splash_bg));
        getWindow().setNavigationBarColor(getColor(R.color.splash_bg));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            getWindow().setStatusBarContrastEnforced(false);
            getWindow().setNavigationBarContrastEnforced(false);
        }

        // 等品牌承载层至少完成一次预绘制，再启动透明目标 Activity。
        // 不能在 onCreate() 中立即 startActivity，否则两个窗口可能在同一帧交接，品牌层来不及显示。
        View root = findViewById(R.id.launch_splash_root);
        if (root == null) {
            launchTarget();
            return;
        }
        root.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                ViewTreeObserver observer = root.getViewTreeObserver();
                if (observer.isAlive()) {
                    observer.removeOnPreDrawListener(this);
                }
                splashShownAt = android.os.SystemClock.uptimeMillis();
                root.postDelayed(LaunchActivity.this::launchTarget, 32L);
                return true;
            }
        });
    }

    private void launchTarget() {
        if (targetStarted || isFinishing() || isDestroyed()) return;
        targetStarted = true;

        boolean forcePanel = getIntent() != null && getIntent().getBooleanExtra(EXTRA_FORCE_PANEL, false);
        boolean fullscreen = !forcePanel && getSharedPreferences(PREFS, MODE_PRIVATE)
                .getBoolean(KEY_FULLSCREEN_OPEN, true);
        if (!fullscreen) {
            launchOverlayOrRequestPermission();
            return;
        }

        boolean hideRecents = getSharedPreferences(PREFS, MODE_PRIVATE)
                .getBoolean(KEY_HIDE_RECENTS, false);
        Intent target = new Intent(this,
                hideRecents ? FreezeListHiddenActivity.class : FreezeListActivity.class);
        target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        target.putExtra(FreezeListActivity.EXTRA_CHECK_PRIV, true);
        if (Build.VERSION.SDK_INT >= 36) target.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION);
        try {
            startActivity(target);
            overridePendingTransition(0, 0);
            fallbackDismiss = this::dismissSplash;
            mainHandler.postDelayed(fallbackDismiss, SPLASH_FALLBACK_MS);
        } catch (RuntimeException error) {
            dismissSplash();
            throw error;
        }
    }

    private void launchOverlayOrRequestPermission() {
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
            waitingOverlayPermission = true;
            new AlertDialog.Builder(this)
                    .setTitle("需要悬浮窗权限")
                    .setMessage("半屏模式现已由真正的系统悬浮窗承载。请允许凚显示在其他应用上层，才能继续打开半屏面板。")
                    .setPositiveButton("前往授权", (d, w) -> {
                        try {
                            Intent permission = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:" + getPackageName()));
                            startActivityForResult(permission, REQUEST_OVERLAY_PERMISSION);
                        } catch (Throwable error) {
                            showLegacyFallback("无法打开悬浮窗授权页面。");
                        }
                    })
                    .setNegativeButton("暂时使用旧半屏", (d, w) -> startLegacyPanel())
                    .setOnCancelListener(d -> startLegacyPanel())
                    .show();
            return;
        }
        startOverlayService();
    }

    private void startOverlayService() {
        if (serviceStarted) return;
        serviceStarted = true;
        Intent service = new Intent(this, PanelOverlayService.class)
                .putExtra(FreezeListActivity.EXTRA_CHECK_PRIV, true);
        try {
            if (Build.VERSION.SDK_INT >= 26) ContextCompat.startForegroundService(this, service);
            else startService(service);
            fallbackDismiss = this::showLegacyFallbackAfterTimeout;
            mainHandler.postDelayed(fallbackDismiss, SPLASH_FALLBACK_MS);
        } catch (Throwable error) {
            serviceStarted = false;
            showLegacyFallback("无法启动悬浮窗服务：" + error.getMessage());
        }
    }

    private void showLegacyFallbackAfterTimeout() {
        if (!dismissed && !isFinishing()) {
            showLegacyFallback("悬浮窗没有在预期时间内就绪。可以回退到原来的半屏 Activity 模式。");
        }
    }

    private void showLegacyFallback(String message) {
        if (isFinishing() || dismissed || fallbackDialogShown) return;
        fallbackDialogShown = true;
        stopService(new Intent(this, PanelOverlayService.class));
        new AlertDialog.Builder(this)
                .setTitle("悬浮窗未能启动")
                .setMessage(message)
                .setPositiveButton("使用旧半屏", (d, w) -> startLegacyPanel())
                .setNegativeButton("关闭", (d, w) -> dismissSplash())
                .setOnCancelListener(d -> dismissSplash())
                .show();
    }

    private void startLegacyPanel() {
        if (isFinishing() || dismissed) return;
        stopService(new Intent(this, PanelOverlayService.class));
        Intent legacy = new Intent(this,
                getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_HIDE_RECENTS, false)
                        ? FreezePanelHiddenActivity.class : FreezePanelActivity.class);
        legacy.putExtra(FreezeListActivity.EXTRA_CHECK_PRIV, true);
        legacy.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        try {
            startActivity(legacy);
            fallbackDismiss = this::dismissSplash;
            mainHandler.postDelayed(fallbackDismiss, SPLASH_FALLBACK_MS);
        } catch (Throwable error) {
            dismissSplash();
        }
    }

    @Override protected void onResume() {
        super.onResume();
        if (waitingOverlayPermission && Build.VERSION.SDK_INT >= 23
                && Settings.canDrawOverlays(this)) {
            waitingOverlayPermission = false;
            startOverlayService();
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_OVERLAY_PERMISSION && Build.VERSION.SDK_INT >= 23) {
            if (Settings.canDrawOverlays(this)) {
                waitingOverlayPermission = false;
                startOverlayService();
            } else {
                showLegacyFallback("未授予悬浮窗权限。");
            }
        }
    }

    /**
     * 由目标列表 Activity 在 setContentView 后注册：等其真正走到第一轮预绘制，
     * 再延迟一个短帧间隔移除品牌承载层。非本入口启动时此方法自然为空操作。
     */
    static void dismissAfterFirstFrame(Activity target) {
        if (target == null || activeSplash.get() == null) {
            return;
        }
        View decor = target.getWindow() == null ? null : target.getWindow().getDecorView();
        if (decor == null) {
            return;
        }
        decor.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                ViewTreeObserver observer = decor.getViewTreeObserver();
                if (observer.isAlive()) {
                    observer.removeOnPreDrawListener(this);
                }
                decor.post(LaunchActivity::scheduleActiveSplashDismiss);
                return true;
            }
        });
    }

    private static void scheduleActiveSplashDismiss() {
        LaunchActivity activity = activeSplash.get();
        if (activity == null) {
            return;
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            activity.scheduleDismissAfterTargetFrame();
        } else {
            activity.runOnUiThread(activity::scheduleDismissAfterTargetFrame);
        }
    }

    private void scheduleDismissAfterTargetFrame() {
        if (dismissed || dismissScheduled || isFinishing() || isDestroyed()) {
            return;
        }
        dismissScheduled = true;
        long elapsed = splashShownAt > 0L
                ? android.os.SystemClock.uptimeMillis() - splashShownAt : MIN_SPLASH_VISIBLE_MS;
        long delay = Math.max(TARGET_FRAME_HOLD_MS, MIN_SPLASH_VISIBLE_MS - elapsed);
        mainHandler.postDelayed(this::dismissSplash, delay);
    }

    private void dismissSplash() {
        if (dismissed || isFinishing() || isDestroyed()) {
            return;
        }
        dismissed = true;
        if (fallbackDismiss != null) {
            mainHandler.removeCallbacks(fallbackDismiss);
            fallbackDismiss = null;
        }
        finish();
        overridePendingTransition(0, 0);
    }

    @Override
    protected void onDestroy() {
        if (fallbackDismiss != null) {
            mainHandler.removeCallbacks(fallbackDismiss);
            fallbackDismiss = null;
        }
        if (activeSplash.get() == this) {
            activeSplash = new WeakReference<>(null);
        }
        if (receiverRegistered) {
            try { unregisterReceiver(overlayReceiver); } catch (Throwable ignored) { }
            receiverRegistered = false;
        }
        super.onDestroy();
    }
}
