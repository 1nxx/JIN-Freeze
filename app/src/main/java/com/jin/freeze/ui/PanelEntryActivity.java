package com.jin.freeze.ui;

import android.app.Activity;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;

/**
 * No-display launcher trampoline for the half-screen Overlay Service.
 *
 * IMPORTANT: Theme.Jin.OverlayEntry uses windowNoDisplay=true. Android requires an
 * invisible Activity to call finish() before onResume() completes (otherwise the
 * framework throws IllegalStateException for targetSdk > 22). Therefore this
 * Activity must never wait for READY/STOPPED broadcasts or remain alive as a host.
 * It only routes the user launch, starts the foreground service, and finishes
 * synchronously. The Overlay Service owns its entire lifetime independently.
 */
public final class PanelEntryActivity extends Activity {
    private static final String TAG = "JinFreeze";
    private static final String PREFS = "freeze_list";
    private static final String KEY_FULLSCREEN_OPEN = "fullscreen_open";
    private static final String KEY_HIDE_RECENTS = "hide_recents";
    private boolean finishedEntry;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setVisible(false);
        try {
            route(getIntent());
        } catch (Throwable error) {
            showError("半屏启动入口异常", error);
            fallbackToLegacy();
        } finally {
            // Every route must finish synchronously from onCreate. In particular, the
            // NoDisplay half-screen route must not wait for Overlay's first frame here.
            if (!finishedEntry) finishEntry();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        // singleTask 可能在上一轮 finish() 尚未完成销毁时复用这个 NoDisplay Activity。
        // finishedEntry 是单次 onCreate/onNewIntent 的保护位，必须为新 Intent 复位；
        // 否则快速「桌面 → 打开 → Home → 再打开」时，新请求会被旧标记直接吞掉。
        finishedEntry = false;
        try {
            setVisible(false);
            route(intent);
        } catch (Throwable error) {
            showError("半屏启动入口异常", error);
            fallbackToLegacy();
        } finally {
            if (!finishedEntry) finishEntry();
        }
    }

    private void route(Intent intent) {
        boolean forcePanel = intent != null
                && intent.getBooleanExtra(LaunchActivity.EXTRA_FORCE_PANEL, false);
        boolean fullscreen = !forcePanel && getSharedPreferences(PREFS, MODE_PRIVATE)
                .getBoolean(KEY_FULLSCREEN_OPEN, true);
        if (fullscreen) {
            launchFullscreen();
            return;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            // NoDisplay Activity cannot host the permission UI. Delegate to the visible entry.
            launchVisiblePermissionFlow();
            return;
        }
        startOverlayService();
    }

    private void launchFullscreen() {
        try {
            startActivity(new Intent(this, LaunchActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION));
        } catch (Throwable error) {
            showError("无法打开全屏界面", error);
        } finally {
            finishEntry();
        }
    }

    private void launchVisiblePermissionFlow() {
        try {
            startActivity(new Intent(this, LaunchActivity.class)
                    .putExtra(LaunchActivity.EXTRA_FORCE_PANEL, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION));
        } catch (Throwable error) {
            showError("无法打开悬浮窗授权入口", error);
        } finally {
            finishEntry();
        }
    }

    private void startOverlayService() {
        Intent service = new Intent(this, PanelOverlayService.class)
                .putExtra(FreezeListActivity.EXTRA_CHECK_PRIV, true);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                // Called while this user-launched Activity is foreground; Service must
                // call startForeground() immediately in its onStartCommand().
                startForegroundService(service);
            } else {
                startService(service);
            }
        } catch (Throwable error) {
            showError("启动悬浮窗前台服务失败", error);
            fallbackToLegacy();
            return;
        }
        // Do not await service broadcasts here: a windowNoDisplay Activity must finish
        // before performResume() completes. The Service is independent of this Activity.
        finishEntry();
    }

    private void fallbackToLegacy() {
        try {
            stopService(new Intent(this, PanelOverlayService.class));
        } catch (Throwable ignored) { }
        Class<?> legacy = getSharedPreferences(PREFS, MODE_PRIVATE)
                .getBoolean(KEY_HIDE_RECENTS, false)
                ? FreezePanelHiddenActivity.class : FreezePanelActivity.class;
        try {
            startActivity(new Intent(this, legacy)
                    .putExtra(FreezeListActivity.EXTRA_CHECK_PRIV, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK
                            | Intent.FLAG_ACTIVITY_NO_ANIMATION));
        } catch (Throwable error) {
            showError("旧半屏界面也无法启动", error);
        } finally {
            finishEntry();
        }
    }

    private void showError(String prefix, Throwable error) {
        String message = prefix + "：" + error.getClass().getSimpleName();
        if (error.getMessage() != null && !error.getMessage().trim().isEmpty()) {
            message += "：" + error.getMessage().trim();
        }
        Log.e(TAG, message, error);
        Toast.makeText(getApplicationContext(), message, Toast.LENGTH_LONG).show();
    }

    private void finishEntry() {
        if (finishedEntry || isFinishing() || isDestroyed()) return;
        finishedEntry = true;
        finish();
        overridePendingTransition(0, 0);
    }
}
