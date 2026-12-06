package com.jin.freeze.xposed;

import android.content.Intent;

import java.lang.reflect.Method;
import java.util.List;

/**
 * PMS 查询层过滤（冻结管家 QueryPatch 同款手法，方向相反：滤掉而不是伪造启用）。
 *
 * 背景：凚已在 LauncherAppsService 层做了桌面查询过滤（LauncherHideHook），但 MIUI
 * 桌面的工作区数据库恢复 / 补图标流程不走 LauncherAppsService，直接查 PackageManager。
 * 实测（2026-12-06）：头条 4 个已停用的换图标变体（ugIcon1/2、searchIcon1/2），
 * 重启后桌面照样把它们加回工作区（launcher4x7.db 新增 4 条），组件级翻转
 * （enable→disable）也触发不了清理，只有包级事件（suspend/unsuspend）会让桌面重扫。
 *
 * 手法：hook PackageManagerService（及 ComputerEngine）上返回 List / ParceledListSlice
 * 的 queryIntentActivities 系列查询；请求是桌面扫描意图（LAUNCHER / HOME category）
 * 时，结果里凚名单内已暂停的包整包剔除、多入口去重（与 LauncherApps 层同口径，
 * 复用 LauncherHideHook.filterManagedItems）。桌面从查询层面永远看不到被凚藏掉的
 * 入口：重启恢复、补图标、死条目清理三条路全部收敛到同一视图。
 *
 * 失败安全：过滤异常吞掉维持原结果；凚名单为空直接放行（绝大多数查询零开销）。
 */
final class QueryShield {

    private static volatile boolean installed;

    private QueryShield() {
    }

    static void install(ClassLoader classLoader, HookKit kit) {
        if (installed) {
            return;
        }
        installed = true;
        int count = 0;
        // 冻结管家 QueryPatch 同款口径（handleLoadPackage 反汇编）：
        // 类 PackageManagerService$IPackageManagerImpl / PackageManagerService / ComputerEngine，
        // 方法 queryIntentActivities(+Internal/AsUser) 与 resolveIntent(+Internal)。
        // resolveIntent 是桌面恢复工作区条目 / 解析单入口的通道，漏掉它死图标照样复活。
        for (String name : new String[]{
                "com.android.server.pm.PackageManagerService$IPackageManagerImpl",
                "com.android.server.pm.PackageManagerService",
                "com.android.server.pm.ComputerEngine"}) {
            Class<?> clazz;
            try {
                clazz = Class.forName(name, false, classLoader);
            } catch (Throwable t) {
                continue;
            }
            for (Method method : clazz.getDeclaredMethods()) {
                String mn = method.getName();
                boolean listQuery = "queryIntentActivities".equals(mn)
                        || "queryIntentActivitiesInternal".equals(mn)
                        || "queryIntentActivitiesAsUser".equals(mn);
                boolean single = "resolveIntent".equals(mn)
                        || "resolveIntentInternal".equals(mn);
                if (!listQuery && !single) {
                    continue;
                }
                if (listQuery) {
                    Class<?> ret = method.getReturnType();
                    boolean sliceRet = List.class.isAssignableFrom(ret)
                            || "ParceledListSlice".equals(ret.getSimpleName());
                    if (!sliceRet) {
                        continue;
                    }
                }
                final boolean singleHook = single;
                try {
                    kit.hook(method, (thisObj, args, proceed) -> {
                        Object result = proceed.run();
                        try {
                            if (singleHook) {
                                result = filterSingle(result, args);
                            } else {
                                filter(result, args);
                            }
                        } catch (Throwable t) {
                            // 过滤出错绝不影响桌面：维持原结果
                        }
                        return result;
                    });
                    count++;
                } catch (Throwable t) {
                    kit.log("QueryShield hook " + name + "." + mn + " 失败: " + t);
                }
            }
        }
        kit.log("QueryShield PMS hook: " + count);
    }

    /** 桌面扫描意图 + 返回列表里做名单过滤。 */
    private static void filter(Object result, Object[] args) throws Throwable {
        if (result == null) {
            return;
        }
        // 快速路径：凚名单为空直接放行（绝大多数查询零开销）
        JinHookConfig.Snapshot snap = JinHookConfig.snapshot();
        if (snap == null || snap.packages.isEmpty()) {
            return;
        }
        Intent intent = firstIntent(args);
        if (intent == null || !(intent.hasCategory("android.intent.category.LAUNCHER")
                || intent.hasCategory("android.intent.category.HOME"))) {
            return;
        }
        List<?> items = LauncherHideHook.unwrapSlice(result);
        if (items == null || items.isEmpty()) {
            return;
        }
        LauncherHideHook.filterManagedItems(items, LauncherHideHook.argsUserId(args));
    }

    /**
     * resolveIntent 系（单 ResolveInfo 返回）：名单内已暂停（显示开关关）的入口
     * 返回 null，桌面当成没有这个入口——工作区恢复流程据此删掉死条目。
     */
    private static Object filterSingle(Object result, Object[] args) throws Throwable {
        if (result == null) {
            return null;
        }
        JinHookConfig.Snapshot snap = JinHookConfig.snapshot();
        if (snap == null || snap.packages.isEmpty()) {
            return result;
        }
        Intent intent = firstIntent(args);
        if (intent == null || !(intent.hasCategory("android.intent.category.LAUNCHER")
                || intent.hasCategory("android.intent.category.HOME"))) {
            return result;
        }
        String pkg = LauncherHideHook.itemPkg(result);
        if (pkg != null && LauncherHideHook.isManagedFrozen(pkg,
                LauncherHideHook.argsUserId(args))) {
            return null;
        }
        return result;
    }

    /** 参数里第一个 Intent（PMS 查询签名多变，按顺序找）。 */
    private static Intent firstIntent(Object[] args) {
        if (args == null) {
            return null;
        }
        for (Object a : args) {
            if (a instanceof Intent) {
                return (Intent) a;
            }
        }
        return null;
    }
}
