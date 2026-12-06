package com.jin.freeze.xposed;

import android.content.Context;
import android.os.BatteryManager;

import java.lang.reflect.Method;
import java.util.List;

/**
 * system_server 侧的冻结保护判断（LSPosed 激活时走这里）。
 *
 * - 充电：直接问 BatteryManager，毫秒级。
 * - 通知：system_server 内读 NMS，无需 shell、无感；接口取不到时按「没有通知」放行，
 *   绝不因为保护判断失败让应用永远冻不住。
 */
final class ProtectGate {

    private static volatile Context context;

    private ProtectGate() {
    }

    /** 跳过原因；null = 放行。 */
    static String skipReason(String pkg) {
        if (JinHookConfig.protectCharging() && isCharging()) {
            return "充电中";
        }
        if (JinHookConfig.protectNotify() && hasNotification(pkg)) {
            return "有通知";
        }
        return null;
    }

    static boolean isCharging() {
        try {
            Context c = context();
            if (c == null) {
                return false;
            }
            BatteryManager bm = (BatteryManager) c.getSystemService(Context.BATTERY_SERVICE);
            return bm != null && bm.isCharging();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 该包是否有活跃通知；任何异常都按「没有」处理。 */
    static boolean hasNotification(String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return false;
        }
        try {
            Context c = context();
            if (c == null) {
                return false;
            }
            Object nm = c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                // NotificationManager.getAppActiveNotifications(pkg, userId)（@hide）
                try {
                    Method m = nm.getClass().getMethod(
                            "getAppActiveNotifications", String.class, int.class);
                    Object list = m.invoke(nm, pkg, 0);
                    if (!isEmpty(list)) {
                        return true;
                    }
                } catch (Throwable ignored) {
                }
            }
            // 兜底：直接问 NMS
            Object service = notificationService();
            if (service != null) {
                Method m = service.getClass().getMethod(
                        "getAppActiveNotifications", String.class, int.class);
                return !isEmpty(m.invoke(service, pkg, 0));
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** List 或 ParceledListSlice 都判空。 */
    private static boolean isEmpty(Object value) {
        if (value == null) {
            return true;
        }
        if (value instanceof List) {
            return ((List<?>) value).isEmpty();
        }
        try {
            Object list = value.getClass().getMethod("getList").invoke(value);
            return !(list instanceof List) || ((List<?>) list).isEmpty();
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static Object notificationService() {
        try {
            Object binder = Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "notification");
            if (binder == null) {
                return null;
            }
            return Class.forName("android.app.INotificationManager$Stub")
                    .getMethod("asInterface", Class.forName("android.os.IBinder"))
                    .invoke(null, binder);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 反射取 system_server 常驻 Context。 */
    private static Context context() {
        Context cached = context;
        if (cached != null) {
            return cached;
        }
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object current = activityThread.getMethod("currentActivityThread").invoke(null);
            Method method = activityThread.getDeclaredMethod("getSystemContext");
            method.setAccessible(true);
            Context c = (Context) method.invoke(current);
            context = c;
            return c;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
