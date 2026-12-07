package com.jin.freeze.xposed;

import android.app.ActivityManager;
import android.app.TaskStackListener;
import android.content.ComponentName;
import android.os.Handler;
import android.os.HandlerThread;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 应用回后台定时冻结（测试版）。
 *
 * 机制：system_server 里注册 TaskStackListener，主要靠 onTaskStackChanged（每次任务栈变化都触发），
 * 直接读 RootWindowContainer 的「栈顶已恢复 Activity」拿到真值：
 * - 前台包变了：旧包记为退到后台，按配置延时排队暂停；新包取消自己的待执行冻结。
 * - 到点时再确认「还在后台 + 仍在名单 + 标签命中」才真正暂停。
 *
 * 冻结一律 suspend（暂停）+ force-stop；再次点开由 DoL 的活体解冻放行。
 * 全程跑在独立线程；诊断写 /data/system/jin_bg.log（system:system 644）。
 */
final class BackgroundFreezeHook {

    private static final String TAG = "JinBgFreeze";
    private static final String LOG_PATH = "/data/system/jin_bg.log";
    private static final int MAX_PENDING = 64;
    private static final int LOG_MAX_BYTES = 32 * 1024;
    /** 等 ActivityManager 就绪的上限：240 × 500ms = 2 分钟。 */
    private static final int MAX_ATTEMPTS = 240;

    private static volatile boolean installed;
    private static Handler worker;
    private static TaskStackListener listener;
    /** ActivityTaskManagerService 实例：读 RootWindowContainer / 按 taskId 反查包名。 */
    private static Object atms;
    private static String topSource = "";

    private static final Map<Integer, String[]> TASK_PKGS = new HashMap<>();
    /** 当前处于前台的实例键（只保留栈顶那一个）。 */
    private static final Set<String> FOREGROUND = new HashSet<>();
    private static final Map<String, Runnable> PENDING = new HashMap<>();
    /** 最近一次真正执行暂停的时间：同一实例 2 秒内的重复触发直接忽略。 */
    private static final Map<String, Long> LAST_FROZEN = new HashMap<>();
    private static String lastForeground;

    /** 栈变化去抖间隔：一串栈事件只触发一次栈顶反射读取。 */
    private static final long TOP_DEBOUNCE_MS = 150L;
    /** 去抖用的固定 Runnable，避免每次栈变化都新建。 */
    private static final Runnable EVALUATE_TOP = () -> {
        try {
            evaluateTop();
        } catch (Throwable t) {
            log("栈评估异常：" + t);
        }
    };

    private BackgroundFreezeHook() {
    }

    /** 后台定时冻结与即停Lite 都没开：回调直接短路，不反射、不排队，避免空转发热。 */
    private static boolean inactive() {
        return !JinHookConfig.bgEnabled() && !JinHookConfig.tombEnabled();
    }

    static synchronized void install(ClassLoader classLoader, HookKit kit) {
        if (installed) {
            return;
        }
        installed = true;
        try {
            HandlerThread thread = new HandlerThread("jin-bg-freeze");
            thread.start();
            worker = new Handler(thread.getLooper());
            atms = resolveAtms();
            // onSystemServerStarting 阶段 IActivityManager 还没 publish，注册要等它就绪
            registerWhenReady(kit, 0);
        } catch (Throwable t) {
            log("install 失败：" + t);
        }
    }

    private static void registerWhenReady(HookKit kit, int attempt) {
        Handler handler = worker;
        if (handler == null) {
            return;
        }
        handler.postDelayed(() -> {
            try {
                if (tryRegister()) {
                    return;
                }
            } catch (Throwable t) {
                log("注册异常：" + t);
            }
            if (attempt >= MAX_ATTEMPTS) {
                log("注册超时：等不到 ActivityManager");
                return;
            }
            registerWhenReady(kit, attempt + 1);
        }, attempt == 0 ? 0 : 500);
    }

    private static boolean tryRegister() throws Throwable {
        Object am = Class.forName("android.app.ActivityManager")
                .getMethod("getService").invoke(null);
        if (am == null) {
            return false;
        }
        if (atms == null) {
            atms = resolveAtms();
        }
        if (listener == null) {
            listener = buildListener();
        }
        Class<?> listenerCls = Class.forName("android.app.ITaskStackListener");
        am.getClass().getMethod("registerTaskStackListener", listenerCls)
                .invoke(am, listener);
        log("install OK：TaskStackListener 已注册 atms=" + (atms != null));
        // 装好后先记一次当前前台，避免把「安装前的状态」误当成切换
        post(() -> {
            String key = currentTopKey();
            if (key != null) {
                lastForeground = key;
                FOREGROUND.clear();
                FOREGROUND.add(key);
                log("初始前台 " + key + " via=" + topSource);
            }
        });
        return true;
    }

    private static TaskStackListener buildListener() {
        return new TaskStackListener() {
            @Override
            public void onTaskStackChanged() {
                // 高频回调：去抖合并，一串栈事件只触发一次栈顶反射读取
                Handler handler = worker;
                if (handler == null) {
                    return;
                }
                handler.removeCallbacks(EVALUATE_TOP);
                handler.postDelayed(EVALUATE_TOP, TOP_DEBOUNCE_MS);
            }

            @Override
            public void onTaskCreated(int taskId, ComponentName componentName) {
                if (inactive() || componentName == null || componentName.getPackageName() == null) {
                    return;
                }
                final String pkg = componentName.getPackageName();
                post(() -> remember(taskId, pkg, currentUserId()));
            }

            @Override
            public void onTaskMovedToFront(ActivityManager.RunningTaskInfo info) {
                if (!inactive()) {
                    onTaskFront(info);
                }
            }

            @Override
            public void onTaskMovedToBack(ActivityManager.RunningTaskInfo info) {
                if (!inactive()) {
                    onTaskBack(info);
                }
            }

            // 运行时 TaskStackListener 里有这两个回调，编译期桩没声明，故不加 @Override
            public void onTaskFocusChanged(int taskId, boolean focused) {
                if (inactive()) {
                    return;
                }
                post(() -> {
                    String[] entry = TASK_PKGS.get(taskId);
                    if (entry == null) {
                        String pkg = resolvePkg(taskId);
                        if (pkg == null) {
                            return;
                        }
                        entry = new String[]{pkg, String.valueOf(currentUserId())};
                        TASK_PKGS.put(taskId, entry);
                    }
                    int user = parseUser(entry[1]);
                    if (focused) {
                        markForeground(keyOf(entry[0], user));
                    } else {
                        markBackground(keyOf(entry[0], user), entry[0], user);
                    }
                });
            }

            // 划掉任务：onTaskRemovalStarted 在移除前触发，能直接拿到包名；onTaskRemoved 兜底
            public void onTaskRemovalStarted(ActivityManager.RunningTaskInfo info) {
                if (inactive() || info == null) {
                    return;
                }
                final int taskId = info.taskId;
                ComponentName cn = info.baseActivity != null ? info.baseActivity : info.topActivity;
                final String fromInfo = cn != null ? cn.getPackageName() : null;
                final int user = userIdOf(info);
                post(() -> onTaskSwiped(taskId, fromInfo, user));
            }

            public void onTaskRemoved(int taskId) {
                if (!inactive()) {
                    post(() -> onTaskSwiped(taskId, null, 0));
                }
            }
        };
    }

    /**
     * 按系统真值重算栈顶 Activity，判断前台是否切换：
     * 旧包退后台 → 排队冻结；新包 → 取消自己的待执行。
     */
    private static void evaluateTop() {
        // 开关全关：不做任何栈顶反射，只清掉前台标记，避免开启后误判切换
        if (inactive()) {
            lastForeground = null;
            return;
        }
        String key = currentTopKey();
        if (key == null) {
            return;
        }
        String prev = lastForeground;
        lastForeground = key;
        FOREGROUND.clear();
        FOREGROUND.add(key);
        if (key.equals(prev)) {
            cancelPending(key);
            return;
        }
        log("前台 " + (prev == null ? "?" : prev) + " -> " + key + " via=" + topSource);
        cancelPending(key);
        if (prev != null) {
            markBackground(prev, pkgOf(prev), userOf(prev));
        }
    }

    private static void onTaskFront(ActivityManager.RunningTaskInfo info) {
        if (info == null) {
            return;
        }
        final int taskId = info.taskId;
        ComponentName cn = info.baseActivity != null ? info.baseActivity : info.topActivity;
        final String fromInfo = cn != null ? cn.getPackageName() : null;
        final int user = userIdOf(info);
        post(() -> {
            String pkg = fromInfo != null ? fromInfo : resolvePkg(taskId);
            if (pkg == null) {
                return;
            }
            remember(taskId, pkg, user);
            markForeground(keyOf(pkg, user));
        });
    }

    private static void onTaskBack(ActivityManager.RunningTaskInfo info) {
        if (info == null) {
            return;
        }
        final int taskId = info.taskId;
        ComponentName cn = info.baseActivity != null ? info.baseActivity : info.topActivity;
        final String fromInfo = cn != null ? cn.getPackageName() : null;
        final int user = userIdOf(info);
        post(() -> {
            String pkg = fromInfo != null ? fromInfo : resolvePkg(taskId);
            if (pkg == null) {
                return;
            }
            remember(taskId, pkg, user);
            markBackground(keyOf(pkg, user), pkg, user);
        });
    }

    /**
     * 任务被划掉（最近任务里清掉、或一键清理）：
     * 后台定时名单内的应用立即处理，不依赖划卡冻结开关。
     */
    private static void onTaskSwiped(int taskId, String hintPkg, int hintUser) {
        if (inactive()) {
            return;
        }
        String[] entry = TASK_PKGS.remove(taskId);
        String pkg = entry != null ? entry[0] : hintPkg;
        int user = entry != null ? parseUser(entry[1]) : hintUser;
        if (pkg == null || pkg.isEmpty()) {
            return;
        }
        String key = keyOf(pkg, user);
        cancelPending(key);
        FOREGROUND.remove(key);
        boolean tomb = JinHookConfig.tombEnabled() && JinHookConfig.tombTarget(pkg, user);
        if (!tomb && !JinHookConfig.bgFreezeTarget(pkg, user)) {
            log("划掉跳过（不在范围） " + key);
            return;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        Long last = LAST_FROZEN.get(key);
        if (last != null && now - last < 3000L) {
            // 刚刚就是这次后台冻结把它结束掉的，不再重复处理
            return;
        }
        LAST_FROZEN.put(key, now);
        if (tomb) {
            log("划掉即停冻结 " + key);
            JinFreeze.freeze(pkg, "swipe-tomb", user);
        } else {
            log("划掉立即暂停 " + key);
            JinFreeze.freezeSuspended(pkg, "bg-swipe", user);
        }
    }

    /**
     * 实例进入前台：清掉还没到点的冻结，并把即停Lite 冻住的进程解冻。
     *
     * 必须先用系统真值复核：任务栈回调在过渡动画、多窗口、桌面重排时会报「已经退到后台的
     * 应用又回到前台」，一旦采信就会同时做两件错事——取消刚排队的后台冻结（表现为
     * 「完全没冻」），以及把刚即停的进程解冻（表现为「即停时灵时不灵」）。
     * 实测日志：10:31:03 排队 com.quark.browser，10:31:04 被误取消。
     */
    private static void markForeground(String key) {
        if (key == null) {
            return;
        }
        FOREGROUND.add(key);
        String top = currentTopKey();
        if (top != null && !top.equals(key)) {
            // 事件与真值不符：不动 PENDING、不解冻，等下一次真事件
            log("前台事件与真值不符，忽略 " + key + " top=" + top);
            return;
        }
        cancelPending(key);
        if (JinHookConfig.tombEnabled()) {
            final String pkg = pkgOf(key);
            final int user = userOf(key);
            post(() -> ProcessFreezer.thaw(pkg, user));
        }
    }

    private static void cancelPending(String key) {
        if (key == null) {
            return;
        }
        Runnable pending = PENDING.remove(key);
        if (pending != null && worker != null) {
            worker.removeCallbacks(pending);
            log("取消待冻结 " + key);
        }
    }

    /** 实例退到后台：按设定秒数排队定时冻结；同一实例只排一个。 */
    private static void markBackground(String key, String pkg, int userId) {
        FOREGROUND.remove(key);
        Handler handler = worker;
        if (handler == null || pkg == null) {
            return;
        }
        if (PENDING.containsKey(key) || PENDING.size() >= MAX_PENDING) {
            return;
        }
        final boolean tomb = JinHookConfig.tombEnabled()
                && JinHookConfig.tombTarget(pkg, userId);
        if (!tomb && !JinHookConfig.bgFreezeTarget(pkg, userId)) {
            log("跳过（不在范围） " + key);
            return;
        }
        // 即停Lite 到后台立即处理；后台定时冻结按用户设定的延时
        final int delay = tomb ? 0 : JinHookConfig.bgDelaySeconds();
        final Runnable task = () -> {
            PENDING.remove(key);
            try {
                // 用系统真值复核是否真的还在前台：FOREGROUND 集合会被过渡动画里的
                // 假前台事件污染，只信集合会漏冻。真值读不到时才退回集合判断。
                String top = currentTopKey();
                if (top != null) {
                    if (top.equals(key)) {
                        log("到点跳过（仍在前台） " + key);
                        return;
                    }
                } else if (FOREGROUND.contains(key)) {
                    log("到点跳过（已回前台） " + key);
                    return;
                }
                boolean nowTomb = JinHookConfig.tombEnabled()
                        && JinHookConfig.tombTarget(pkg, userId);
                if (nowTomb) {
                    // 已经强冻结的应用不归即停Lite 管（雪花状态保持原样）
                    if (JinFreeze.stronglyFrozen(pkg, userId)) {
                        log("到点跳过（已强冻结） " + key);
                        return;
                    }
                } else if (!JinHookConfig.bgFreezeTarget(pkg, userId)) {
                    log("到点跳过（不在范围） " + key);
                    return;
                }
                // 同一个切换会同时收到栈变化 / 焦点 / 移后台三种事件，2 秒内只冻一次
                long now = android.os.SystemClock.elapsedRealtime();
                Long last = LAST_FROZEN.get(key);
                if (last != null && now - last < 2000L) {
                    return;
                }
                LAST_FROZEN.put(key, now);
                log((nowTomb ? "到点即停冻结 " : "到点暂停 ") + key + " 延时");
                // 即停Lite 时 freezeOne 内部会走进程级冻结，其余情况跟随当前模式
                JinFreeze.freeze(pkg, nowTomb ? "bg-tomb" : "bg", userId);
            } catch (Throwable t) {
                log("执行失败 " + key + "：" + t);
            }
        };
        PENDING.put(key, task);
        // 额外等 600ms 让窗口切换动画走完，避免把「正在退场」的界面误判成还可见
        long wait = delay * 1000L + 600L;
        log("排队 " + key + " 延时 " + delay + "s");
        handler.postDelayed(task, wait);
    }

    /** 读栈顶已恢复的 Activity：优先 RootWindowContainer.getTopResumedActivity()，再退到字段。 */
    private static String currentTopKey() {
        if (atms == null) {
            atms = resolveAtms();
        }
        Object root = JinRecents.field(atms, "mRootWindowContainer");
        if (root == null) {
            return null;
        }
        Object record = callNoArg(root, "getTopResumedActivity");
        String source = "getTopResumedActivity";
        if (record == null) {
            record = JinRecents.field(root, "mResumedActivity");
            source = "mResumedActivity";
        }
        if (record == null) {
            record = JinRecents.field(root, "mTopResumedActivity");
            source = "mTopResumedActivity";
        }
        if (record == null) {
            record = callNoArg(root, "getTopActivity");
            source = "getTopActivity";
        }
        if (record == null) {
            return null;
        }
        String pkg = pkgOfRecord(record);
        if (pkg == null || pkg.isEmpty()) {
            return null;
        }
        topSource = source;
        return keyOf(pkg, userIdOfRecord(record));
    }

    private static String pkgOfRecord(Object record) {
        Object value = JinRecents.field(record, "packageName");
        if (value instanceof String && !((String) value).isEmpty()) {
            return (String) value;
        }
        Object cn = JinRecents.field(record, "mActivityComponent");
        if (cn == null) {
            cn = JinRecents.field(record, "info");
        }
        if (cn instanceof ComponentName) {
            return ((ComponentName) cn).getPackageName();
        }
        if (cn != null) {
            Object base = JinRecents.field(cn, "mActivityComponent");
            if (base instanceof ComponentName) {
                return ((ComponentName) base).getPackageName();
            }
        }
        return null;
    }

    private static int userIdOfRecord(Object record) {
        Object value = JinRecents.field(record, "mUserId");
        if (!(value instanceof Integer)) {
            value = JinRecents.field(record, "userId");
        }
        return value instanceof Integer ? (Integer) value : currentUserId();
    }

    private static void remember(int taskId, String pkg, int userId) {
        TASK_PKGS.put(taskId, new String[]{pkg, String.valueOf(userId)});
    }

    private static String keyOf(String pkg, int userId) {
        return userId == 0 ? pkg : pkg + "@" + userId;
    }

    private static String pkgOf(String key) {
        int at = key.lastIndexOf('@');
        return at > 0 ? key.substring(0, at) : key;
    }

    /** 当前栈顶包名；读不到返回 null。开机补冻盘点用它跳过前台应用。 */
    static String foregroundPkg() {
        String key = currentTopKey();
        return key == null ? null : pkgOf(key);
    }

    private static int userOf(String key) {
        int at = key.lastIndexOf('@');
        if (at <= 0) {
            return 0;
        }
        return parseUser(key.substring(at + 1));
    }

    private static int parseUser(String raw) {
        try {
            return Integer.parseInt(raw);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** RunningTaskInfo.userId 是隐藏字段，反射取；拿不到按当前用户。 */
    private static int userIdOf(ActivityManager.RunningTaskInfo info) {
        Object value = JinRecents.field(info, "userId");
        if (!(value instanceof Integer)) {
            value = JinRecents.field(info, "mUserId");
        }
        return value instanceof Integer ? (Integer) value : currentUserId();
    }

    private static int currentUserId() {
        try {
            return (Integer) Class.forName("android.app.ActivityManager")
                    .getMethod("getCurrentUser").invoke(null);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** ServiceManager 里拿 ActivityTaskManagerService 实例（同进程，直接是对象本体）。 */
    private static Object resolveAtms() {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            return sm.getMethod("getService", String.class).invoke(null, "activity_task");
        } catch (Throwable t) {
            log("取不到 ActivityTaskManagerService：" + t);
            return null;
        }
    }

    /** 按 taskId 反查包名：注册前的旧任务没有映射时用。 */
    private static String resolvePkg(int taskId) {
        try {
            JinRecents.TaskInfo info = JinRecents.packageOfTask(atms, taskId);
            return info != null ? info.pkg : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 调无参方法：连同非 public 的声明方法一起找（RootWindowContainer 里的取栈顶方法多为包内可见）。 */    private static Object callNoArg(Object target, String name) {
        if (target == null) {
            return null;
        }
        Class<?> clazz = target.getClass();
        while (clazz != null) {
            try {
                java.lang.reflect.Method method = clazz.getDeclaredMethod(name);
                method.setAccessible(true);
                return method.invoke(target);
            } catch (NoSuchMethodException ignored) {
                clazz = clazz.getSuperclass();
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private static void post(Runnable runnable) {
        Handler handler = worker;
        if (handler == null) {
            return;
        }
        handler.post(() -> {
            try {
                runnable.run();
            } catch (Throwable t) {
                log("回调异常：" + t);
            }
        });
    }

    /** 诊断日志：/data/system/jin_bg.log，超过 32KB 丢掉前半段。 */
    private static void log(String line) {
        try {
            File file = new File(LOG_PATH);
            if (file.length() > LOG_MAX_BYTES) {
                byte[] all = new byte[(int) file.length()];
                java.io.FileInputStream in = new java.io.FileInputStream(file);
                int off = 0;
                while (off < all.length) {
                    int n = in.read(all, off, all.length - off);
                    if (n <= 0) {
                        break;
                    }
                    off += n;
                }
                in.close();
                String text = new String(all, 0, off, StandardCharsets.UTF_8);
                int cut = text.indexOf('\n', text.length() / 2);
                if (cut > 0) {
                    text = text.substring(cut + 1);
                }
                FileOutputStream rewrite = new FileOutputStream(file, false);
                rewrite.write(text.getBytes(StandardCharsets.UTF_8));
                rewrite.close();
            }
            String stamp = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date());
            FileOutputStream out = new FileOutputStream(file, true);
            out.write((stamp + " " + line + "\n").getBytes(StandardCharsets.UTF_8));
            out.close();
            //noinspection ResultOfMethodCallIgnored
            file.setReadable(true, false);
        } catch (Throwable ignored) {
        }
    }
}
