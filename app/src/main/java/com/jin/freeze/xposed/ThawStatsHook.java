package com.jin.freeze.xposed;

import java.lang.reflect.Method;
import java.util.Locale;

/**
 * 系统解冻统计 Hook：只监听 GreezeManagerService 的 thaw 方法，
 * 将系统解冻事件交给 ThawStats 配对统计，不采集调用栈、参数日志或文件日志。
 */
final class ThawStatsHook {
    private static final String TARGET = "com.miui.server.greeze.GreezeManagerService";

    private ThawStatsHook() {
    }

    static void install(ClassLoader classLoader, HookKit kit) {
        try {
            Class<?> service = Class.forName(TARGET, false, classLoader);
            int hooked = 0;
            for (Method method : service.getDeclaredMethods()) {
                String name = method.getName().toLowerCase(Locale.ROOT);
                if (!name.contains("thaw") || name.startsWith("is") || name.startsWith("get")) {
                    continue;
                }
                final String methodName = method.getName();
                if (kit.hook(method, (thisObj, args, proceed) -> {
                    try {
                        ThawStats.onSystemThaw(methodName, args);
                    } catch (Throwable ignored) {
                    }
                    return proceed.run();
                })) {
                    hooked++;
                }
            }
            if (hooked == 0) {
                kit.log("系统解冻统计未启用：当前 ROM 未找到可用的 Greeze thaw 方法");
            }
        } catch (Throwable error) {
            kit.log("系统解冻统计未启用：" + error.getClass().getSimpleName());
        }
    }
}
