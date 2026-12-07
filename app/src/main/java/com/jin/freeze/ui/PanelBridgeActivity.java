package com.jin.freeze.ui;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;

/**
 * Minimal Activity bridge for APIs that require an Activity token (system settings,
 * SAF document picker, application chooser, and launching another app).
 * The half-screen UI and its controller live in PanelOverlayService.
 */
public final class PanelBridgeActivity extends Activity {
    private static final int REQUEST_BRIDGE = 7821;
    private boolean launchedExternal;
    private boolean externalWasPaused;
    private boolean closeAfterLaunch;
    private int kind;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent in = getIntent();
        kind = in.getIntExtra(PanelOverlayService.EXTRA_BRIDGE_KIND, -1);
        closeAfterLaunch = in.getBooleanExtra(
                PanelOverlayService.EXTRA_BRIDGE_CLOSE_AFTER_LAUNCH, false);
        Intent target = getIntentExtra(in, PanelOverlayService.EXTRA_BRIDGE_TARGET);
        try {
            if (kind == PanelOverlayService.BRIDGE_DOCUMENT) {
                String[] mime = in.getStringArrayExtra(PanelOverlayService.EXTRA_BRIDGE_MIME);
                Intent open = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType(mime != null && mime.length == 1 ? mime[0] : "*/*");
                if (mime != null && mime.length > 1) open.putExtra(Intent.EXTRA_MIME_TYPES, mime);
                startActivityForResult(open, REQUEST_BRIDGE);
            } else if (kind == PanelOverlayService.BRIDGE_INTENT_RESULT) {
                if (target == null) throw new IllegalArgumentException("缺少目标 Intent");
                target.removeFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                startActivityForResult(target, REQUEST_BRIDGE);
            } else if (kind == PanelOverlayService.BRIDGE_EXTERNAL) {
                if (target == null) throw new IllegalArgumentException("缺少目标 Intent");
                // Bridge Activity 本身位于应用任务内；移除 Service/后台启动时遗留的
                // NEW_TASK/CLEAR_TASK，避免系统把返回目标丢到另一个 task。
                target.removeFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                startActivity(target);
                launchedExternal = true;
                if (closeAfterLaunch) {
                    // 从半屏切换到全屏时，Service 已隐藏 Overlay。目标 Activity 已启动，
                    // 此时必须停止悬浮窗前台服务，避免全屏界面出现后仍残留一个不可见 FGS。
                    stopService(new Intent(this, PanelOverlayService.class));
                    finish();
                    overridePendingTransition(0, 0);
                }
            } else {
                finish();
            }
        } catch (Throwable error) {
            sendResult(kind, Activity.RESULT_CANCELED, null);
            finish();
        }
    }

    private static Intent getIntentExtra(Intent src, String key) {
        if (Build.VERSION.SDK_INT >= 33) return src.getParcelableExtra(key, Intent.class);
        //noinspection deprecation
        return src.getParcelableExtra(key);
    }

    @Override protected void onPause() {
        super.onPause();
        if (launchedExternal) externalWasPaused = true;
    }

    @Override protected void onResume() {
        super.onResume();
        // External target has returned to this transparent bridge. Restore the Overlay window.
        if (launchedExternal && externalWasPaused && !closeAfterLaunch) {
            launchedExternal = false;
            externalWasPaused = false;
            sendResult(PanelOverlayService.BRIDGE_EXTERNAL, Activity.RESULT_CANCELED, null);
            finish();
            overridePendingTransition(0, 0);
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_BRIDGE) return;
        sendResult(kind, resultCode, data);
        finish();
        overridePendingTransition(0, 0);
    }

    private void sendResult(int bridgeKind, int resultCode, Intent data) {
        Intent out = new Intent(PanelOverlayService.ACTION_BRIDGE_RESULT)
                .setPackage(getPackageName())
                .putExtra(PanelOverlayService.EXTRA_BRIDGE_KIND, bridgeKind)
                .putExtra(PanelOverlayService.EXTRA_BRIDGE_CODE, resultCode);
        if (data != null) out.putExtra(PanelOverlayService.EXTRA_BRIDGE_DATA, data);
        sendBroadcast(out);
    }
}
