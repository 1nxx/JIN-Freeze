package com.jin.freeze.xposed;

import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.os.SystemClock;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

/**
 * 活体解冻（DoL）：照抄 Thanox 的 ActivityStartHookRegistry。
 *
 * Hook 点：com.android.server.wm.ActivityStarter.executeRequest（hookBefore），
 * args[0] 是 ActivityStarter.Request，字段：intent / userId / resultTo / callingPackage / activityInfo。
 *
 * 逻辑（与 Thanox 一致）：
 * - activityInfo 已解析且带 FLAG_SUSPENDED（suspend 冻结）→ 清掉该标记后放行；
 * - activityInfo 为空（disable-user 冻结导致解析失败）→ 先启用应用，最多等 300ms，
 *   再调用 Request.resolveActivity(supervisor) 重新解析，让这次启动能继续。
 * 只解冻、不回冻，回冻交给划卡/锁屏两条通道。
 */
final class DoLHook {

    private static final String ACTIVITY_STARTER = "com.android.server.wm.ActivityStarter";
    private static final int FLAG_SUSPENDED = 0x40000000;
    private static final long ENABLE_TIMEOUT_MS = 300L;
    /**
     * enable 已改成带 DONT_KILL_APP（JinFreeze.setState），PMS 不再补发
     * `Killing <pid>: change <pkg>`，所以只需要极短的缓冲等 PMS 内部缓存翻新；
     * 之前等 300ms 仍会被更晚到达的 kill 打断（实测 369ms），不如从根上不产生 kill。
     */
    private static final long ENABLE_SETTLE_MS = 50L;
    /** 清 suspend 标记后等后台解暂停收尾的最长时间；超时也放行，避免卡 system_server 主线程。 */
    private static final long UNSUSPEND_WAIT_MS = 250L;

    private DoLHook() {
    }

    static void install(ClassLoader classLoader, HookKit kit) {
        Class<?> starter = findClass(ACTIVITY_STARTER, classLoader);
        if (starter == null) {
            kit.log("DoL：找不到 " + ACTIVITY_STARTER);
            return;
        }
        Method target = findMostArgs(starter, "executeRequest");
        if (target == null) {
            kit.log("DoL：找不到 executeRequest");
            return;
        }
        kit.hook(target, (thisObj, args, proceed) -> {
            try {
                handle(thisObj, args, kit);
            } catch (Throwable t) {
                kit.log("DoL 异常: " + t);
            }
            return proceed.run();
        });
        kit.log("DoL Hook: executeRequest");
    }

    private static void handle(Object starterObj, Object[] args, HookKit kit) throws Exception {
        if (args == null || args.length == 0 || args[0] == null) {
            return;
        }
        Object request = args[0];
        Intent intent = (Intent) getField(request, "intent");
        if (intent == null || intent.getComponent() == null) {
            return;
        }
        int userId = (Integer) getField(request, "userId");
        String pkg = intent.getComponent().getPackageName();
        List<Integer> users = JinHookConfig.listedUsers(pkg);
        if (users.isEmpty()) {
            return;
        }
        int targetUser = users.contains(userId) ? userId : users.get(0);
        // 即停Lite：启动前先把冻住的进程解冻，否则被冻结进程无法响应启动
        if (JinHookConfig.tombEnabled()) {
            ProcessFreezer.thaw(pkg, targetUser);
        }
        // 解冻放行由三个开关共用：静默打开（点置灰图标）、网页免解链启动
        // （网页/scheme/推送等任意来源，全局免适配，2.10.45 起），以及「桌面始终显示」
        // 打开时的桌面图标启动（2.10.46 补：图标既然一直摆着，点开就必须真解冻，
        // 否则只有 QueryShield 伪造的启用态，系统里包还是停用，凚列表对不上、
        // 应用退出后进程被杀，再从列表点启动就成了冷启动）
        boolean launcherStart = isFromLauncher(request, intent);
        // 无感跳转唤醒：仅应用间跳转（调用方是第三方应用，非桌面、非凚自身）触发，
        // 与网页免解链的「任意来源」区分开。命中后解冻并在退后台时自动回冻。
        boolean appJump = JinHookConfig.jumpThawEnabled() && !launcherStart
                && isThirdPartyCaller(request, intent);
        if (!JinHookConfig.silentOpenEnabled() && !JinHookConfig.linkThawEnabled()
                && !appJump && !(JinHookConfig.launcherShowEnabled() && launcherStart)) {
            return;
        }
        ActivityInfo activityInfo = (ActivityInfo) getField(request, "activityInfo");
        // 真停用（disable-user）时 QueryShield 会把入口伪造出来给桌面用，activityInfo
        // 因此可能非空；只按「activityInfo 为空」判断 disable-user 会漏掉这条路，
        // 表现就是「点开了但没解冻」。这里补一次真实状态查询。
        boolean disabledNow = !JinFreeze.isEnabledNow(pkg, targetUser);
        if (activityInfo != null && activityInfo.applicationInfo != null && !disabledNow) {
            ApplicationInfo app = activityInfo.applicationInfo;
            if ((app.flags & FLAG_SUSPENDED) != 0) {
                // 只清启动用的 suspend 标记，不在 system_server 主线程里做解暂停的重活
                // （在 ActivityStarter 里同步调 PMS 可能卡死主线程，触发 Watchdog 重启系统）。
                app.flags &= ~FLAG_SUSPENDED;
                kit.log("DoL 清除 suspend 标记: " + pkg);
                // 真正解暂停放后台线程，但放行前短超时等它收尾：否则本次启动请求
                // 仍带着旧的 suspend 状态被系统拦下，表现为「要点好几次才拉起」。
                // 只等后台任务的 Future（最多 250ms），不在主线程同步调 PMS。
                java.util.concurrent.Future<?> unfreeze = JinFreeze.unfreezeNowAsync(pkg, targetUser);
                try {
                    unfreeze.get(UNSUSPEND_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
                } catch (Throwable ignored) {
                }
                kit.log((JinHookConfig.linkThawEnabled() ? "免解链" : "静默打开")
                        + "解暂停完成: " + pkg);
                // 重新解析，让后续校验拿到不带 suspend 标记的 activityInfo
                resolveAgain(starterObj, request, pkg, kit);
            }
            scheduleRefreeze(pkg, targetUser, appJump);
            return;
        }
        // 解析不到 ActivityInfo，或解析到了但系统里仍是停用：disable-user 冻结，
        // 先真启用再重新解析。只靠 QueryShield 伪造的话，系统状态不变，
        // 凚列表还显示冻结，应用退出后进程被杀，下次启动就是冷启动。
        kit.log("DoL 解冻并重新解析: " + pkg + " user=" + targetUser
                + " disabled=" + disabledNow + " aiNull=" + (activityInfo == null)
                + " fromLauncher=" + launcherStart);
        JinFreeze.unfreezeNow(pkg, targetUser);
        long deadline = SystemClock.elapsedRealtime() + ENABLE_TIMEOUT_MS;
        while (!JinFreeze.isEnabledNow(pkg, targetUser)
                && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(20);
        }
        // 启用不杀进程后不会再出现「起来又被 kill」，这里只留一点缓冲让 PMS
        // 的状态同步到解析缓存，避免 resolveActivity 拿到旧的停用态。
        SystemClock.sleep(ENABLE_SETTLE_MS);
        resolveAgain(starterObj, request, pkg, kit);
        scheduleRefreeze(pkg, targetUser, appJump);
    }

    /** 重新解析 activityInfo：清 suspend 标记 / 真启用之后都走一次，让本次启动拿到新状态。 */
    private static void resolveAgain(Object starterObj, Object request, String pkg, HookKit kit) {
        try {
            Object supervisor = getField(starterObj, "mSupervisor");
            Method resolve = null;
            for (Method method : request.getClass().getDeclaredMethods()) {
                if ("resolveActivity".equals(method.getName()) && method.getParameterCount() == 1) {
                    resolve = method;
                    break;
                }
            }
            if (resolve != null && supervisor != null) {
                resolve.setAccessible(true);
                resolve.invoke(request, supervisor);
                kit.log("DoL resolveActivity 完成: " + pkg);
            }
        } catch (Throwable t) {
            kit.log("DoL resolveActivity 失败 " + pkg + ": " + t);
        }
    }

    /**
     * 解冻后按来源登记回冻：
     * - 跳转唤醒（appJump）：用 jump_refreeze（默认 120 秒）；
     * - 网页免解链（link_thaw）：用 link_refreeze（默认不回冻）。
     * 静默打开/桌面图标启动不登记回冻，回冻仍交给划卡/锁屏通道。
     * 只有真正「本次执行了免解链或跳转唤醒解冻」才调度，避免影响其它通道。
     */
    private static void scheduleRefreeze(String pkg, int userId, boolean appJump) {
        if (appJump) {
            RefreezeScheduler.schedule(pkg, userId,
                    JinHookConfig.jumpRefreezeSeconds(), true);
        } else if (JinHookConfig.linkThawEnabled()) {
            RefreezeScheduler.schedule(pkg, userId,
                    JinHookConfig.linkRefreezeSeconds(), false);
        }
    }

    /**
     * 这次启动是不是「从桌面点图标」：callingPackage 是系统当前桌面，或者意图本身就是
     * 桌面入口（带 CATEGORY_LAUNCHER）。冻结管家没这一步——它在 Launcher 里自己适配入口；
     * 凚的桌面图标是 QueryShield 伪造出来的，点开时必须在启动路径上补真解冻。
     */
    private static boolean isFromLauncher(Object request, Intent intent) {
        if (intent != null && intent.hasCategory(Intent.CATEGORY_LAUNCHER)) {
            return true;
        }
        try {
            Object caller = getField(request, "callingPackage");
            if (!(caller instanceof String)) {
                return false;
            }
            String home = homePackage();
            return home != null && home.equals(caller);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 调用方是不是「第三方应用」：callingPackage 非空、不是凚自身、不是桌面。
     * 用于区分「应用间跳转」（购物拉起支付）与桌面图标启动/系统自身启动。
     * 取不到 callingPackage 时保守返回 false（不触发跳转唤醒，按原逻辑走）。
     */
    private static boolean isThirdPartyCaller(Object request, Intent intent) {
        try {
            Object caller = getField(request, "callingPackage");
            String c = caller instanceof String ? (String) caller : null;
            if (c == null || c.isEmpty()) {
                // callingPackage 取不到（PendingIntent / 系统代发）时，用意图特征兜底：
                // 显式指定组件且不是桌面入口的跳转，仍按应用间跳转处理，保证托管让路生效。
                return intent != null && intent.getComponent() != null
                        && !intent.hasCategory(Intent.CATEGORY_LAUNCHER);
            }
            if (c.equals("com.jin.freeze") || c.equals("android")) {
                return false;
            }
            String home = homePackage();
            return home == null || !home.equals(c);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 系统当前桌面包名（PackageManagerInternal.getHomeActivities）；取不到返回 null。 */
    private static volatile String homePackage;
    private static volatile boolean homeResolved;

    private static String homePackage() {
        // 只有真正解析成功才缓存：开机早期 PMI 还没注册时不要永久缓存 null
        if (homeResolved && homePackage != null) {
            return homePackage;
        }
        try {
            Object pmi = JinFreeze.packageManagerInternal();
            if (pmi != null) {
                for (Method method : pmi.getClass().getMethods()) {
                    if (!"getHomeActivities".equals(method.getName())
                            || method.getParameterCount() != 1) {
                        continue;
                    }
                    java.util.ArrayList<Object> out = new java.util.ArrayList<>();
                    method.invoke(pmi, out);
                    for (Object info : out) {
                        Object ai = getField(info, "activityInfo");
                        Object name = ai == null ? null : getField(ai, "packageName");
                        if (name instanceof String) {
                            homePackage = (String) name;
                            homeResolved = true;
                            break;
                        }
                    }
                    break;
                }
            }
        } catch (Throwable ignored) {
            // 查询失败就只认 CATEGORY_LAUNCHER 这一条判据
        }
        return homePackage;
    }

    /** 同名重载取参数最多的那个（与 Thanox XposedHelpersExt.findMethodWithMostArgs 一致）。 */
    private static Method findMostArgs(Class<?> clazz, String name) {
        Method best = null;
        for (Method method : clazz.getDeclaredMethods()) {
            if (!name.equals(method.getName())) {
                continue;
            }
            if (best == null || method.getParameterCount() > best.getParameterCount()) {
                best = method;
            }
        }
        return best;
    }

    private static Object getField(Object target, String name) throws Exception {
        Field field = null;
        Class<?> clazz = target.getClass();
        while (clazz != null && field == null) {
            try {
                field = clazz.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                clazz = clazz.getSuperclass();
            }
        }
        if (field == null) {
            return null;
        }
        field.setAccessible(true);
        return field.get(target);
    }

    private static Class<?> findClass(String name, ClassLoader classLoader) {
        try {
            return Class.forName(name, false, classLoader);
        } catch (Throwable t) {
            return null;
        }
    }
}
