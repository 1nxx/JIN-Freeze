package com.jin.freeze.xposed;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 冻结/解冻监听（正式版只做解冻统计，不落调试日志）。
 *
 * 挂三处：
 *  - com.android.server.am.Freezer 的 freeze/thaw 相关方法
 *  - com.miui.server.greeze.GreezeManagerStub 的方法（并打印 mGreezeManagerService 的真实类）
 *  - android.os.Process.setProcessFrozen(int,int,boolean)
 *
 * GreezeManagerService#thaw 的回调喂给 ThawStats，作为「系统解冻次数」的唯一数据源。
 * DEBUG_LOG=true 时额外把每次调用（入参/返回值/耗时/调用栈）写到
 * /data/system/jin_freeze_probe.log 供排查；正式版关闭，不在系统目录留调试痕迹。
 */
final class FreezeProbe {

    /** 调试流水开关：正式版 false，不写 /data/system/jin_freeze_probe.log。排查时临时改 true 重新编译。 */
    private static final boolean DEBUG_LOG = false;
    static final String PATH = "/data/system/jin_freeze_probe.log";
    private static final long MAX_BYTES = 8L * 1024 * 1024;
    private static final int MAX_PER_METHOD = 400;
    private static final int STACK_FRAMES = 12;

    private static final Object LOCK = new Object();
    private static final Map<String, Integer> COUNTS = new HashMap<>();
    private static boolean installed;

    private FreezeProbe() {
    }

    static void install(ClassLoader cl, HookKit kit) {
        if (installed) {
            return;
        }
        installed = true;
        if (DEBUG_LOG) {
            header(cl, kit);
        }
        // AOSP 末端入口
        hookClass(cl, kit, "com.android.server.am.Freezer",
                new String[]{"freeze", "thaw", "unfreeze"}, true);
        // HyperOS 真正的冻结服务（运行时确认存在，thawUid 就是解冻入口）。
        // 这里的解冻回调同时喂给 ThawStats，作为「系统解冻次数」的唯一数据源。
        hookClass(cl, kit, "com.miui.server.greeze.GreezeManagerService",
                new String[]{"freeze", "thaw", "greeze"}, false, true);
        // MIUI/HyperOS 桥
        hookClass(cl, kit, "com.miui.server.greeze.GreezeManagerStub",
                new String[]{"freeze", "thaw", "greeze", "report", "concerned"}, false);
        // 进程冻结系统接口
        hookProcessSetFrozen(cl, kit);
        // 其它可能经手的入口：存在就挂，不存在就记一笔
        hookClass(cl, kit, "miui.greeze.IGreezeManager$Stub$Proxy",
                new String[]{"freeze", "thaw", "greeze", "quick"}, false);
        hookClass(cl, kit, "com.android.server.am.CachedAppOptimizer",
                new String[]{"freeze", "thaw"}, false);
        hookClass(cl, kit, "com.android.server.am.OomAdjusterModernImpl",
                new String[]{"freeze", "thaw"}, false);
        hookClass(cl, kit, "com.android.server.am.ActivityManagerService",
                new String[]{"setProcessFrozen", "freezeProcess", "unfreezeProcess"}, false);
        if (DEBUG_LOG) {
            kit.log("FreezeProbe 日志: " + PATH);
            // system_server 启动早期 /data 可能还没解密，补写一次文件头
            Thread late = new Thread(() -> {
                try {
                    Thread.sleep(20000L);
                } catch (InterruptedException ignored) {
                    return;
                }
                write("==== boot 标记 " + readSmall("/proc/sys/kernel/random/boot_id")
                        + " pam=" + prop("persist.sys.powmillet.enable")
                        + " millet=" + prop("sys.millet.monitor") + " ====\n");
            }, "jin-probe-late");
            late.setDaemon(true);
            late.start();
        }
    }

    private static void header(ClassLoader cl, HookKit kit) {
        StringBuilder sb = new StringBuilder();
        sb.append("\n========== 凚 冻结探测 ==========\n");
        sb.append("time=").append(now()).append('\n');
        sb.append("system_server pid=").append(android.os.Process.myPid()).append('\n');
        sb.append("boot_id=").append(readSmall("/proc/sys/kernel/random/boot_id")).append('\n');
        sb.append("sys.millet.monitor=").append(prop("sys.millet.monitor")).append('\n');
        sb.append("persist.sys.powmillet.enable=").append(prop("persist.sys.powmillet.enable")).append('\n');
        try {
            Class<?> stub = Class.forName("com.miui.server.greeze.GreezeManagerStub", false, cl);
            Field f = findField(stub, "mGreezeManagerService");
            if (f != null) {
                f.setAccessible(true);
                Object v = f.get(null);
                sb.append("GreezeManagerStub.mGreezeManagerService=")
                        .append(v == null ? "null" : v.getClass().getName()).append('\n');
            } else {
                sb.append("GreezeManagerStub.mGreezeManagerService=字段不存在\n");
            }
            sb.append("GreezeManagerStub 方法: ").append(methodNames(stub)).append('\n');
        } catch (Throwable t) {
            sb.append("GreezeManagerStub 不存在: ").append(t).append('\n');
        }
        try {
            Class<?> fz = Class.forName("com.android.server.am.Freezer", false, cl);
            sb.append("am.Freezer 方法: ").append(methodNames(fz)).append('\n');
        } catch (Throwable t) {
            sb.append("am.Freezer 不存在: ").append(t).append('\n');
        }
        write(sb.toString());
        kit.log("FreezeProbe 安装完成");
    }

    private static void hookClass(ClassLoader cl, HookKit kit, String className,
                                  String[] keywords, boolean required) {
        hookClass(cl, kit, className, keywords, required, false);
    }

    private static void hookClass(ClassLoader cl, HookKit kit, String className,
                                  String[] keywords, boolean required, boolean stats) {
        try {
            Class<?> target = Class.forName(className, false, cl);
            int hit = 0;
            for (Method method : target.getDeclaredMethods()) {
                String name = method.getName().toLowerCase(Locale.ROOT);
                if (!match(name, keywords) || isGetter(name)) {
                    continue;
                }
                final String methodName = method.getName();
                final boolean trackThaw = stats && name.contains("thaw");
                final String sig = className + "#" + method.getName() + "(" + params(method) + ")";
                if (kit.hook(method, (thisObj, args, proceed) -> {
                    // 统计与日志限流解耦：超过 400 条后日志停写，但解冻计数仍要继续
                    if (trackThaw) {
                        try {
                            ThawStats.onProbeThaw(methodName, args);
                        } catch (Throwable ignored) {
                        }
                    }
                    if (!DEBUG_LOG || !allow(sig)) {
                        return proceed.run();
                    }
                    String head = "CALL " + sig + " thread=" + Thread.currentThread().getName()
                            + " args=" + format(args);
                    long start = System.currentTimeMillis();
                    String stack = stack();
                    Object ret;
                    try {
                        ret = proceed.run();
                    } catch (Throwable t) {
                        write(head + " -> THROW " + t + " (" + (System.currentTimeMillis() - start) + "ms)\n" + stack);
                        throw t;
                    }
                    write(head + " -> " + brief(ret) + " (" + (System.currentTimeMillis() - start) + "ms)\n" + stack);
                    return ret;
                })) {
                    hit++;
                }
            }
            write("[install] " + className + " 挂上 " + hit + " 个方法");
        } catch (Throwable t) {
            write("[install] " + className + " 不可用: " + t);
            if (required) {
                kit.log("FreezeProbe 无法挂 " + className + ": " + t);
            }
        }
    }

    private static void hookProcessSetFrozen(ClassLoader cl, HookKit kit) {
        try {
            Class<?> process = Class.forName("android.os.Process", false, cl);
            Method target = null;
            for (Method m : process.getDeclaredMethods()) {
                if (!"setProcessFrozen".equals(m.getName())) {
                    continue;
                }
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length == 3 && ps[0] == int.class && ps[1] == int.class && ps[2] == boolean.class) {
                    target = m;
                    break;
                }
            }
            if (target == null) {
                write("[install] Process.setProcessFrozen(int,int,boolean) 未找到");
                return;
            }
            final String sig = "android.os.Process#setProcessFrozen(int pid,int uid,boolean frozen)";
            boolean ok = kit.hook(target, (thisObj, args, proceed) -> {
                // 系统自身（uid < 10000）的冻结调用量大且与即停无关，跳过以免刷爆日志
                int uid = args[1] instanceof Integer ? (Integer) args[1] : -1;
                if (uid < 10000) {
                    return proceed.run();
                }
                if (!DEBUG_LOG || !allow(sig)) {
                    return proceed.run();
                }
                String head = "CALL " + sig + " thread=" + Thread.currentThread().getName()
                        + " pid=" + args[0] + " uid=" + args[1] + " frozen=" + args[2];
                String stack = stack();
                long start = System.currentTimeMillis();
                Object ret;
                try {
                    ret = proceed.run();
                } catch (Throwable t) {
                    write(head + " -> THROW " + t + " (" + (System.currentTimeMillis() - start) + "ms)\n" + stack);
                    throw t;
                }
                write(head + " -> " + brief(ret) + " (" + (System.currentTimeMillis() - start) + "ms)\n" + stack);
                return ret;
            });
            write("[install] Process.setProcessFrozen " + (ok ? "已挂" : "挂载失败"));
        } catch (Throwable t) {
            write("[install] Process.setProcessFrozen 不可用: " + t);
        }
    }

    private static boolean match(String name, String[] keywords) {
        for (String key : keywords) {
            if (name.contains(key)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isGetter(String name) {
        return name.startsWith("is") || name.startsWith("get") || name.startsWith("has")
                || name.startsWith("to") || name.startsWith("toString");
    }

    private static synchronized boolean allow(String sig) {
        Integer n = COUNTS.get(sig);
        int next = n == null ? 1 : n + 1;
        COUNTS.put(sig, next);
        return next <= MAX_PER_METHOD;
    }

    private static String format(Object[] args) {
        if (args == null || args.length == 0) {
            return "[]";
        }
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < args.length; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            Object a = args[i];
            if (a == null) {
                sb.append("null");
            } else if (a instanceof String || a instanceof Number || a instanceof Boolean) {
                sb.append(a);
            } else {
                sb.append(a.getClass().getSimpleName());
            }
        }
        return sb.append(']').toString();
    }

    private static String brief(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof String || value instanceof Number || value instanceof Boolean) {
            return String.valueOf(value);
        }
        return value.getClass().getSimpleName();
    }

    private static String stack() {
        StackTraceElement[] els = Thread.currentThread().getStackTrace();
        StringBuilder sb = new StringBuilder("  stack:\n");
        int taken = 0;
        for (StackTraceElement el : els) {
            String cls = el.getClassName();
            if (cls.equals(Thread.class.getName()) || cls.equals(FreezeProbe.class.getName())) {
                continue;
            }
            sb.append("    at ").append(el).append('\n');
            if (++taken >= STACK_FRAMES) {
                break;
            }
        }
        return sb.toString();
    }

    private static String params(Method m) {
        StringBuilder sb = new StringBuilder();
        Class<?>[] ps = m.getParameterTypes();
        for (int i = 0; i < ps.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(ps[i].getSimpleName());
        }
        return sb.toString();
    }

    private static String methodNames(Class<?> c) {
        StringBuilder sb = new StringBuilder();
        try {
            for (Method m : c.getDeclaredMethods()) {
                if (sb.length() > 700) {
                    sb.append("…");
                    break;
                }
                sb.append(m.getName()).append('(').append(params(m)).append(") ");
            }
        } catch (Throwable ignored) {
        }
        return sb.toString();
    }

    private static Field findField(Class<?> c, String name) {
        Class<?> cur = c;
        while (cur != null) {
            try {
                return cur.getDeclaredField(name);
            } catch (Throwable ignored) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }

    private static String prop(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getMethod("get", String.class);
            Object v = get.invoke(null, key);
            return v == null ? "" : String.valueOf(v);
        } catch (Throwable t) {
            return "?";
        }
    }

    private static String readSmall(String path) {
        try {
            byte[] buf = new byte[128];
            try (java.io.FileInputStream in = new java.io.FileInputStream(path)) {
                int n = in.read(buf);
                return n <= 0 ? "" : new String(buf, 0, n, StandardCharsets.UTF_8).trim();
            }
        } catch (Throwable t) {
            return "";
        }
    }

    private static String now() {
        return new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
    }

    static void write(String text) {
        if (!DEBUG_LOG) {
            return;
        }
        synchronized (LOCK) {
            try {
                File file = new File(PATH);
                if (file.length() > MAX_BYTES) {
                    //noinspection ResultOfMethodCallIgnored
                    file.delete();
                }
                try (FileOutputStream out = new FileOutputStream(file, true)) {
                    out.write((now() + " " + text).getBytes(StandardCharsets.UTF_8));
                    if (!text.endsWith("\n")) {
                        out.write('\n');
                    }
                }
                //noinspection ResultOfMethodCallIgnored
                file.setReadable(true, false);
            } catch (Throwable ignored) {
            }
        }
    }
}
