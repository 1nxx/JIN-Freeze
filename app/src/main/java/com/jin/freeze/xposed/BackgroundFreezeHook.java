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
 * 后台延时冻结（测试版）。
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
    /** system_server 里常驻的 system Context（查音频 / 服务用）。 */
    private static android.content.Context appContext;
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

    private BackgroundFreezeHook() {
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
            appContext = systemContext();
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
                post(BackgroundFreezeHook::evaluateTop);
            }

            @Override
            public void onTaskCreated(int taskId, ComponentName componentName) {
                if (componentName == null || componentName.getPackageName() == null) {
                    return;
                }
                final String pkg = componentName.getPackageName();
                post(() -> remember(taskId, pkg, currentUserId()));
            }

            @Override
            public void onTaskMovedToFront(ActivityManager.RunningTaskInfo info) {
                onTaskFront(info);
            }

            @Override
            public void onTaskMovedToBack(ActivityManager.RunningTaskInfo info) {
                onTaskBack(info);
            }

            // 运行时 TaskStackListener 里有这两个回调，编译期桩没声明，故不加 @Override
            public void onTaskFocusChanged(int taskId, boolean focused) {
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
                if (info == null) {
                    return;
                }
                final int taskId = info.taskId;
                ComponentName cn = info.baseActivity != null ? info.baseActivity : info.topActivity;
                final String fromInfo = cn != null ? cn.getPackageName() : null;
                final int user = userIdOf(info);
                post(() -> onTaskSwiped(taskId, fromInfo, user));
            }

            public void onTaskRemoved(int taskId) {
                post(() -> onTaskSwiped(taskId, null, 0));
            }
        };
    }

    /**
     * 按系统真值重算栈顶 Activity，判断前台是否切换：
     * 旧包退后台 → 排队冻结；新包 → 取消自己的待执行。
     */
    private static void evaluateTop() {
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
     * 名单内的应用立即暂停，不依赖划卡冻结开关。
     * 放音频 / 前台服务 / 分屏小窗这些「到点不冻」的应用，手动划掉时按用户意图处理，直接暂停。
     */
    private static void onTaskSwiped(int taskId, String hintPkg, int hintUser) {
        String[] entry = TASK_PKGS.remove(taskId);
        String pkg = entry != null ? entry[0] : hintPkg;
        int user = entry != null ? parseUser(entry[1]) : hintUser;
        if (pkg == null || pkg.isEmpty()) {
            return;
        }
        String key = keyOf(pkg, user);
        cancelPending(key);
        FOREGROUND.remove(key);
        if (!JinHookConfig.bgFreezeTarget(pkg, user)) {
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
        log("划掉立即暂停 " + key);
        JinFreeze.freezeSuspended(pkg, "bg-swipe", user);
    }

    /** 实例进入前台：清掉还没到点的冻结。 */
    private static void markForeground(String key) {
        FOREGROUND.add(key);
        cancelPending(key);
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

    /** 实例退到后台：按延时排队暂停；同一实例只排一个。 */
    private static void markBackground(String key, String pkg, int userId) {
        FOREGROUND.remove(key);
        Handler handler = worker;
        if (handler == null || pkg == null) {
            return;
        }
        if (PENDING.containsKey(key) || PENDING.size() >= MAX_PENDING) {
            return;
        }
        if (!JinHookConfig.bgFreezeTarget(pkg, userId)) {
            log("跳过（不在范围） " + key);
            return;
        }
        final Runnable task = () -> {
            PENDING.remove(key);
            try {
                if (FOREGROUND.contains(key)) {
                    log("到点跳过（已回前台） " + key);
                    return;
                }
                if (!JinHookConfig.bgFreezeTarget(pkg, userId)) {
                    log("到点跳过（不在范围） " + key);
                    return;
                }
                // 放音频 / 有前台服务 / 仍可见（分屏、小窗、画中画）都不冻：
                // 这些情况系统仍认为应用在工作，冻掉会中断播放、下载或正在看的画面
                String reason = skipReason(pkg, userId);
                if (reason != null) {
                    log("到点跳过（" + reason + "） " + key);
                    return;
                }
                // 同一个切换会同时收到栈变化 / 焦点 / 移后台三种事件，2 秒内只冻一次
                long now = android.os.SystemClock.elapsedRealtime();
                Long last = LAST_FROZEN.get(key);
                if (last != null && now - last < 2000L) {
                    return;
                }
                LAST_FROZEN.put(key, now);
                log("到点暂停 " + key + " " + probe(pkg));
                JinFreeze.freezeSuspended(pkg, "bg", userId);
            } catch (Throwable t) {
                log("执行失败 " + key + "：" + t);
            }
        };
        PENDING.put(key, task);
        int delay = JinHookConfig.bgDelaySeconds();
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

    /** 到点前的「不该冻」判断，返回原因（null = 可以冻）：
     * 1. 正在放音频（音乐、视频、播客）——冻掉会直接断声；
     * 2. 有前台服务（下载、导航、录音）——冻掉会中断任务；
     * 3. 还有可见界面（分屏、小窗、画中画）——只是没拿到焦点，并没有退到后台。
     * 任何一项判断失败都当作「不跳过」，保持功能可用。
     */
    private static String skipReason(String pkg, int userId) {
        int uid = uidOf(pkg, userId);
        if (uid >= 0) {
            try {
                if (playingAudio(uid)) {
                    return "正在播放音频";
                }
            } catch (Throwable ignored) {
            }
            try {
                if (hasForegroundService(uid)) {
                    return "有前台服务";
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            if (hasVisibleActivity(pkg)) {
                return "仍可见（分屏/小窗）";
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 该 uid 是否有活跃的音频播放（AudioManager.getActivePlaybackConfigurations）。 */
    private static boolean playingAudio(int uid) throws Throwable {
        if (appContext == null) {
            return false;
        }
        Object am = appContext.getSystemService(android.content.Context.AUDIO_SERVICE);
        if (am == null) {
            return false;
        }
        Object listObj = am.getClass().getMethod("getActivePlaybackConfigurations").invoke(am);
        if (!(listObj instanceof java.util.List)) {
            return false;
        }
        for (Object config : (java.util.List<?>) listObj) {
            if (config == null) {
                continue;
            }
            boolean active = false;
            Object state = callNoArg(config, "isActive");
            if (state instanceof Boolean) {
                active = (Boolean) state;
            }
            if (!active) {
                // AudioPlaybackConfiguration.PLAYER_STATE_STARTED = 2
                Object playerState = callNoArg(config, "getPlayerState");
                active = playerState instanceof Integer && ((Integer) playerState) == 2;
            }
            if (!active) {
                continue;
            }
            Object clientUid = callNoArg(config, "getClientUid");
            if (clientUid instanceof Integer && ((Integer) clientUid) == uid) {
                return true;
            }
        }
        return false;
    }

    /** 该 uid 是否有前台服务（getRunningServices → RunningServiceInfo.foreground）。 */
    private static boolean hasForegroundService(int uid) throws Throwable {
        if (appContext == null) {
            return false;
        }
        Object am = appContext.getSystemService(android.content.Context.ACTIVITY_SERVICE);
        if (am == null) {
            return false;
        }
        Object listObj = am.getClass().getMethod("getRunningServices", int.class)
                .invoke(am, Integer.MAX_VALUE);
        if (!(listObj instanceof java.util.List)) {
            return false;
        }
        for (Object service : (java.util.List<?>) listObj) {
            if (service == null) {
                continue;
            }
            Object serviceUid = JinRecents.field(service, "uid");
            Object foreground = JinRecents.field(service, "foreground");
            if (serviceUid instanceof Integer && (Integer) serviceUid == uid
                    && Boolean.TRUE.equals(foreground)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 该应用是否还「真的显示着」且不在全屏里（分屏、悬浮小窗、画中画）。
     * 两个条件同时满足才算：
     * 1. 窗口模式不是全屏（1）——分屏/小窗/画中画的模式都不同；
     * 2. 界面仍处于可见请求状态——已经退到桌面时系统会把它标成不可见，不会误判。
     * 只有窗口模式而不看可见性，会把「已经收起的悬浮窗」也算进来；
     * 只看可见性又会把退场动画中的界面算进来：所以两个一起用。
     */
    private static boolean hasVisibleActivity(String pkg) {
        Object root = JinRecents.field(atms, "mRootWindowContainer");
        return hasNonFullscreenActivity(root, pkg, 0);
    }

    private static boolean hasNonFullscreenActivity(Object container, String pkg, int depth) {
        if (container == null || depth > 8) {
            return false;
        }
        try {
            Object name = JinRecents.field(container, "packageName");
            if (name instanceof String && pkg.equals(name)) {
                Object mode = callNoArg(container, "getWindowingMode");
                boolean nonFullscreen = mode instanceof Integer
                        && (Integer) mode != 0 && (Integer) mode != 1;
                if (nonFullscreen) {
                    Object visible = JinRecents.field(container, "mVisibleRequested");
                    if (visible instanceof Boolean && (Boolean) visible) {
                        return true;
                    }
                }
            }
            Object children = JinRecents.field(container, "mChildren");
            if (children instanceof java.util.List) {
                for (Object child : (java.util.List<?>) children) {
                    if (hasNonFullscreenActivity(child, pkg, depth + 1)) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** 诊断用：把三项检查的结果拼成一行，冻结时一起写进日志。 */
    private static String probe(String pkg) {
        String visible;
        String audio;
        String service;
        try {
            visible = String.valueOf(hasVisibleActivity(pkg));
        } catch (Throwable t) {
            visible = "?";
        }
        int uid = uidOf(pkg, 0);
        try {
            audio = String.valueOf(playingAudio(uid));
        } catch (Throwable t) {
            audio = "?";
        }
        try {
            service = String.valueOf(hasForegroundService(uid));
        } catch (Throwable t) {
            service = "?";
        }
        return "visible=" + visible + " audio=" + audio + " fgs=" + service;
    }

    /** pkg + 用户 → uid；取不到返回 -1（调用方按「不跳过」处理）。 */
    private static int uidOf(String pkg, int userId) {
        try {
            Object pm = Class.forName("android.app.AppGlobals")
                    .getMethod("getPackageManager").invoke(null);
            for (java.lang.reflect.Method method : pm.getClass().getMethods()) {
                if (!"getPackageUid".equals(method.getName())
                        || method.getParameterCount() != 3) {
                    continue;
                }
                Class<?>[] types = method.getParameterTypes();
                Object[] args = new Object[types.length];
                for (int i = 0; i < types.length; i++) {
                    if (types[i] == String.class) {
                        args[i] = pkg;
                    } else if (types[i] == int.class) {
                        args[i] = i == types.length - 1 ? userId : 0;
                    } else if (types[i] == long.class) {
                        args[i] = 0L;
                    } else {
                        return -1;
                    }
                }
                Object result = method.invoke(pm, args);
                return result instanceof Integer ? (Integer) result : -1;
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    /** 反射取 ActivityThread.getSystemContext()：system_server 里常驻的 Context。 */
    private static android.content.Context systemContext() {
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object current = activityThread.getMethod("currentActivityThread").invoke(null);
            java.lang.reflect.Method method =
                    activityThread.getDeclaredMethod("getSystemContext");
            method.setAccessible(true);
            return (android.content.Context) method.invoke(current);
        } catch (Throwable t) {
            log("取 system Context 失败：" + t);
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
