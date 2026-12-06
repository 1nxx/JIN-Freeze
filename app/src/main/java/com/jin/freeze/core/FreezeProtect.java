package com.jin.freeze.core;

import android.content.Context;
import android.os.BatteryManager;
import android.os.SystemClock;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * 冻结保护：冻结动作发生前同步判断一次，不做常驻监听、不轮询、不补冻。
 *
 * - 充电时不冻结：充电中任何冻结入口都不执行。
 * - 有通知不冻结：有活跃通知的应用跳过本次冻结（通知划掉后也不补冻）。
 * - 系统保护（仅普通模式）：42 个系统关键应用永不冻结、不能加入列表，
 *   列表显示时名称后面带「（普通模式保护）」；极客模式不受限制。
 *
 * 通知必须借 root / Shizuku 通道查（普通 App 进程与 Dhizuku 都查不到其它应用的通知）；
 * 查询结果缓存 2 秒，一次批量冻结只起一次 shell，避免逐包 dumpsys 慢到卡顿。
 * 任何查询失败都按「没有通知」放行，避免保护失效导致应用永远冻不住。
 */
public final class FreezeProtect {

    /** 充电中所有冻结都不执行。 */
    public static final String KEY_CHARGING = "freeze_protect_charging";
    /** 有通知的应用跳过本次冻结。 */
    public static final String KEY_NOTIFY = "freeze_protect_notify";
    /** 功能模式偏好键，与凚列表（freeze_list）里的 geek_mode 同一份 prefs。 */
    public static final String KEY_GEEK_MODE = "geek_mode";

    /**
     * 系统关键应用名单（43 个，普通模式保护）。
     * 口径取自冻结管家 1.3.018 的 DEFAULT_PROTECTED（其 dex 内为 42 个，宣传口径 43），
     * 凚补上 com.google.android.permissioncontroller（部分 ROM 用 Google 系权限控制器）：
     * 系统界面、桌面、电话、Provider 九件套、MIUI 安全组件、小米推送/账号/定位、
     * WebView、权限控制器、双输入法、LSPosed 管理器。
     * 非 MIUI 机型上 com.miui.* / com.xiaomi.* 多数不存在，按包名集合判断，无副作用。
     */
    public static final String[] DEFAULT_PROTECTED = {
            // AOSP 核心
            "com.android.systemui",
            "com.android.settings",
            "com.android.phone",
            "com.android.server.telecom",
            "com.android.bluetooth",
            "com.android.nfc",
            "com.android.emergency",
            "com.android.cellbroadcastreceiver",
            "com.android.location.fused",
            "com.android.externalstorage",
            "com.android.keychain",
            "com.android.packageinstaller",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            // Provider 六件套 + 杂项
            "com.android.providers.telephony",
            "com.android.providers.media",
            "com.android.providers.media.module",
            "com.android.providers.settings",
            "com.android.providers.contacts",
            "com.android.providers.downloads",
            "com.android.providers.calendar",
            "com.android.providers.userdictionary",
            "com.android.providers.blockednumber",
            // MIUI / HyperOS
            "com.miui.home",
            "com.miui.securitycenter",
            "com.miui.securitycore",
            "com.lbe.security.miui",
            "com.miui.powerkeeper",
            "com.miui.daemon",
            "com.miui.system",
            "com.miui.core",
            "com.miui.core.internal.services",
            "com.miui.packageinstaller",
            "com.miui.contentcatcher",
            "com.miui.micloudsync",
            "com.miui.cloudbackup",
            // 小米基础服务
            "com.xiaomi.xmsf",
            "com.xiaomi.account",
            "com.xiaomi.location.fused",
            "com.xiaomi.bluetooth",
            // 输入法 / WebView / LSPosed
            "com.google.android.webview",
            "com.baidu.input_mi",
            "com.sohu.inputmethod.sogou.xiaomi",
            "org.lsposed.manager",
    };

    /** 普通模式下列表名称的后缀。 */
    public static final String SUFFIX = "（普通模式保护）";

    private static final long NOTIFY_CACHE_MS = 2000L;
    private static volatile long notifyAt;
    private static volatile Set<String> notifyPkgs = Collections.emptySet();

    /** 名单做成 HashSet：skipReason 是每次冻结的必经点，避免逐个比对。 */
    private static final Set<String> PROTECTED = new HashSet<>();
    static {
        Collections.addAll(PROTECTED, DEFAULT_PROTECTED);
    }

    private FreezeProtect() {
    }

    private static android.content.SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(SwipeFreeze.PREFS, Context.MODE_PRIVATE);
    }

    public static boolean chargingEnabled(Context c) {
        return c != null && prefs(c).getBoolean(KEY_CHARGING, false);
    }

    public static void setChargingEnabled(Context c, boolean on) {
        if (c != null) {
            prefs(c).edit().putBoolean(KEY_CHARGING, on).apply();
        }
    }

    public static boolean notifyEnabled(Context c) {
        return c != null && prefs(c).getBoolean(KEY_NOTIFY, false);
    }

    public static void setNotifyEnabled(Context c, boolean on) {
        if (c != null) {
            prefs(c).edit().putBoolean(KEY_NOTIFY, on).apply();
        }
    }

    /** 当前是否正在充电（电池服务，毫秒级）。 */
    public static boolean isCharging(Context c) {
        if (c == null) {
            return false;
        }
        try {
            BatteryManager bm = (BatteryManager) c.getSystemService(Context.BATTERY_SERVICE);
            return bm != null && bm.isCharging();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 当前进程能否查其它应用的通知：
     * root / Shizuku 通道可以；Dhizuku 只有 DPM 权限，查不到。
     */
    public static boolean canQueryNotifications(Context c) {
        if (c == null || AuthMode.DHIZUKU.equals(AuthMode.get(c))) {
            return false;
        }
        PrivShell.Mode m = PrivShell.peek();
        return m == PrivShell.Mode.ROOT || m == PrivShell.Mode.SHIZUKU;
    }

    /** 功能模式：true = 极客（全部功能不限制），false = 普通（带系统保护）。 */
    public static boolean geekMode(Context c) {
        return c == null || prefs(c).getBoolean(KEY_GEEK_MODE, true);
    }

    /** 实例键（pkg 或 pkg@用户）是否属于普通模式保护名单（不看模式，模式由调用方判断）。 */
    public static boolean isProtectedKey(String key) {
        return key != null && PROTECTED.contains(packageOf(key.trim()));
    }

    /** 普通模式下该应用是否受保护：极客模式一律放行。 */
    public static boolean isProtected(Context c, String key) {
        return !geekMode(c) && isProtectedKey(key);
    }

    /**
     * 本次冻结是否该跳过：返回 null = 放行，否则返回原因（{@link #REASON_PROTECTED} /
     * {@link #REASON_CHARGING} / {@link #REASON_NOTIFY}）。必须在 IO 线程调用（可能要起一次 shell 查通知）。
     */
    public static String skipReason(Context c, String key) {
        if (c == null || key == null || key.isEmpty()) {
            return null;
        }
        if (isProtected(c, key)) {
            return REASON_PROTECTED;
        }
        if (chargingEnabled(c) && isCharging(c)) {
            return REASON_CHARGING;
        }
        if (notifyEnabled(c) && activeNotificationPkgs(c).contains(packageOf(key))) {
            return REASON_NOTIFY;
        }
        return null;
    }

    public static final String REASON_PROTECTED = "protected";
    public static final String REASON_CHARGING = "charging";
    public static final String REASON_NOTIFY = "notification";

    /** 跳过原因给用户看的中文。 */
    public static String reasonText(String reason) {
        if (REASON_PROTECTED.equals(reason)) {
            return "系统保护";
        }
        if (REASON_CHARGING.equals(reason)) {
            return "充电中";
        }
        if (REASON_NOTIFY.equals(reason)) {
            return "有通知";
        }
        return "";
    }

    /** 当前有活跃通知的包名集合；查不到返回空集合（放行）。 */
    public static Set<String> activeNotificationPkgs(Context c) {
        long now = SystemClock.elapsedRealtime();
        if (now - notifyAt < NOTIFY_CACHE_MS) {
            return notifyPkgs;
        }
        Set<String> out = new HashSet<>();
        if (canQueryNotifications(c)) {
            PrivShell.Result r = PrivShell.exec(
                    "dumpsys notification --noredact 2>/dev/null | grep -o 'pkg=[^ ]*'", 10);
            if (r != null && r.out != null && r.code == 0) {
                for (String line : r.out.split("\n")) {
                    String t = line.trim();
                    if (t.startsWith("pkg=") && t.length() > 4) {
                        out.add(t.substring(4).trim());
                    }
                }
            }
        }
        notifyPkgs = out;
        notifyAt = now;
        return out;
    }

    /** 实例键（pkg 或 pkg@用户）取纯包名。 */
    public static String packageOf(String key) {
        int at = key.lastIndexOf('@');
        return at > 0 ? key.substring(0, at) : key;
    }
}
