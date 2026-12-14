package com.exteraplugins.MaxTrace;

import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.res.Configuration;
import android.os.Debug;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

public class Main {
    public static final String TAG = "MaxTrace";
    public static final String VERSION = "1.1.11";
    public static final int VERSION_CODE = 16;

    private static volatile boolean sTrackScreens = true;
    private static volatile boolean sTrackLags = true;
    private static volatile int sLagThresholdMs = 500;
    private static volatile boolean sInitialized = false;

    private static final CopyOnWriteArrayList<XC_MethodHook.Unhook> sHooks = new CopyOnWriteArrayList<XC_MethodHook.Unhook>();
    private static ComponentCallbacks2 sCompCallbacks = null;
    private static Context sAppContext = null;

    private static WatchdogThread sWatchdog = null;
    private static final List<TrackedFragment> sTrackedFragments = Collections.synchronizedList(new ArrayList<TrackedFragment>());
    private static final List<LagRecord> sLagRecords = Collections.synchronizedList(new ArrayList<LagRecord>());
    private static final int MAX_LAG_RECORDS = 50;

    private static final List<CrashRecord> sCrashRecords = Collections.synchronizedList(new ArrayList<CrashRecord>());
    private static final int MAX_CRASH_RECORDS = 30;
    private static Thread.UncaughtExceptionHandler sPreviousUEH = null;
    private static Thread.UncaughtExceptionHandler sOurUEH = null;

    private static final List<MemoryPressureRecord> sMemoryPressureRecords = Collections.synchronizedList(new ArrayList<MemoryPressureRecord>());
    private static final int MAX_MEMORY_PRESSURE_RECORDS = 20;

    // Thread ID -> Plugin ID attribution registry
    private static final int MAX_THREAD_OWNERS = 500;
    private static final Map<Long, String> sThreadOwners = new ConcurrentHashMap<Long, String>();

    // NotificationCenter Event ID -> Event Name mapping (built dynamically from NotificationCenter static fields)
    private static final Map<Integer, String> sEventNames = new ConcurrentHashMap<Integer, String>();
    // Plugin ID -> (Event Name -> Count)
    private static final ConcurrentHashMap<String, ConcurrentHashMap<String, Integer>> sPluginObserverDetails = new ConcurrentHashMap<String, ConcurrentHashMap<String, Integer>>();
    // Plugin ID -> Total Observer Count
    private static final ConcurrentHashMap<String, Integer> sObserverCounts = new ConcurrentHashMap<String, Integer>();

    // Plugin ID -> Network Request Stats (total, inLastMinute, lastRequestType, lastRequestTimestamp)
    public static class NetworkPluginStats {
        public int totalRequests = 0;
        public final List<Long> requestTimestamps = new ArrayList<Long>();
        public String lastRequestType = "none";
        public long lastRequestTime = 0;
    }
    private static final Map<String, NetworkPluginStats> sNetworkStats = new ConcurrentHashMap<String, NetworkPluginStats>();

    // Known Plugin ID -> Plugin Name cache
    private static final Map<String, String> sKnownPlugins = new ConcurrentHashMap<String, String>();

    public static class TrackedFragment {
        public final WeakReference<Object> ref;
        public final String className;
        public final long destroyTime;

        public TrackedFragment(Object fragment) {
            this.ref = new WeakReference<Object>(fragment);
            this.className = fragment.getClass().getName();
            this.destroyTime = System.currentTimeMillis();
        }
    }

    public static class LagRecord {
        public final long timestamp;
        public final long durationMs;
        public final String culprit;
        public final String topStack;
        public final String fullStack;

        public LagRecord(long timestamp, long durationMs, String culprit, String topStack, String fullStack) {
            this.timestamp = timestamp;
            this.durationMs = durationMs;
            this.culprit = culprit;
            this.topStack = topStack;
            this.fullStack = fullStack;
        }
    }

    public static class CrashRecord {
        public final long timestamp;
        public final String threadName;
        public final String culprit;
        public final String exceptionClass;
        public final String message;
        public final String stackTrace;

        public CrashRecord(long timestamp, String threadName, String culprit, String exceptionClass, String message, String stackTrace) {
            this.timestamp = timestamp;
            this.threadName = threadName;
            this.culprit = culprit;
            this.exceptionClass = exceptionClass;
            this.message = message;
            this.stackTrace = stackTrace;
        }
    }

    public static class MemoryPressureRecord {
        public final long timestamp;
        public final int level;
        public final long javaUsedBytes;
        public final long javaMaxBytes;
        public final long nativeHeapAllocatedBytes;
        public final String levelName;

        public MemoryPressureRecord(long timestamp, int level, long javaUsedBytes, long javaMaxBytes, long nativeHeapAllocatedBytes, String levelName) {
            this.timestamp = timestamp;
            this.level = level;
            this.javaUsedBytes = javaUsedBytes;
            this.javaMaxBytes = javaMaxBytes;
            this.nativeHeapAllocatedBytes = nativeHeapAllocatedBytes;
            this.levelName = levelName;
        }
    }

    private static class WatchdogThread extends Thread {
        private final Handler mainHandler = new Handler(Looper.getMainLooper());
        private final Thread mainThread = Looper.getMainLooper().getThread();
        private final AtomicBoolean responded = new AtomicBoolean(true);
        private volatile boolean running = true;

        private final Runnable checkRunnable = new Runnable() {
            @Override
            public void run() {
                responded.set(true);
            }
        };

        public WatchdogThread() {
            super("MaxTrace-Watchdog");
            setDaemon(true);
        }

        public void stopWatchdog() {
            running = false;
            interrupt();
        }

        @Override
        public void run() {
            while (running) {
                if (!sTrackLags) {
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException e) {
                        if (!running) break;
                    }
                    continue;
                }

                responded.set(false);
                mainHandler.post(checkRunnable);

                long startTime = System.currentTimeMillis();
                long threshold = Math.max(200, sLagThresholdMs);

                try {
                    Thread.sleep(threshold);
                } catch (InterruptedException e) {
                    if (!running) break;
                }

                if (!responded.get()) {
                    long stallStart = startTime;
                    StackTraceElement[] stack = mainThread.getStackTrace();
                    String culprit = detectCulprit(stack);
                    String topStack = stack.length > 0 ? stack[0].toString() : "empty";
                    StringBuilder sb = new StringBuilder();
                    int maxLines = Math.min(stack.length, 30);
                    for (int i = 0; i < maxLines; i++) {
                        sb.append(stack[i].toString()).append("\n");
                    }

                    while (!responded.get() && running) {
                        try {
                            Thread.sleep(100);
                        } catch (InterruptedException e) {
                            if (!running) break;
                        }
                    }

                    long totalDuration = System.currentTimeMillis() - stallStart;
                    if (totalDuration >= threshold) {
                        addLagRecord(new LagRecord(stallStart, totalDuration, culprit, topStack, sb.toString()));
                        Log.w(TAG, "UI Stall detected: " + totalDuration + "ms, culprit: " + culprit);
                    }
                }
            }
        }
    }

    public static void updateKnownPlugins() {
        try {
            Class<?> pcCls = Class.forName("com.exteragram.messenger.plugins.PluginsController");
            Object companion = pcCls.getField("Companion").get(null);
            Method getInstanceMethod = companion.getClass().getMethod("getInstance");
            Object instance = getInstanceMethod.invoke(companion);
            if (instance != null) {
                Method getPluginsMethod = instance.getClass().getMethod("getPlugins");
                Map<?, ?> plugins = (Map<?, ?>) getPluginsMethod.invoke(instance);
                if (plugins != null) {
                    for (Map.Entry<?, ?> entry : plugins.entrySet()) {
                        String id = String.valueOf(entry.getKey());
                        Object pObj = entry.getValue();
                        if (pObj != null) {
                            try {
                                Method getNameMethod = pObj.getClass().getMethod("getName");
                                String name = (String) getNameMethod.invoke(pObj);
                                sKnownPlugins.put(id, name != null ? name : id);
                            } catch (Throwable ignored) {
                                sKnownPlugins.put(id, id);
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static String extractSegmentAfter(String cls, String prefix) {
        int start = prefix.length();
        if (cls.length() <= start) return cls;
        int end = cls.indexOf('.', start);
        return end > start ? cls.substring(start, end) : cls.substring(start);
    }

    private static boolean isLikelyPluginClass(String clsName) {
        if (clsName == null) return false;
        return clsName.contains("chaquo")
                || clsName.contains("exteraplugins")
                || clsName.contains("maxplugins")
                || clsName.contains("PyObject")
                || clsName.contains("ayugram.plugins")
                || clsName.contains("exteragram.plugins")
                || clsName.startsWith("$Proxy")
                || clsName.contains(".$Proxy");
    }

    public static String detectCulprit(StackTraceElement[] stack) {
        if (stack == null) return "Unknown";
        for (StackTraceElement elem : stack) {
            String cls = elem.getClassName();
            if (cls.startsWith("com.exteraplugins.")) {
                String pId = extractSegmentAfter(cls, "com.exteraplugins.");
                String pName = sKnownPlugins.get(pId);
                return pName != null ? "Plugin: " + pName + " (" + pId + ")" : "Plugin: " + pId;
            }
            if (cls.startsWith("com.ayugram.plugins.")) {
                String pId = extractSegmentAfter(cls, "com.ayugram.plugins.");
                String pName = sKnownPlugins.get(pId);
                return pName != null ? "Plugin: " + pName + " (" + pId + ")" : "Plugin: " + pId;
            }
            if (cls.startsWith("plugins.")) {
                String pId = extractSegmentAfter(cls, "plugins.");
                String pName = sKnownPlugins.get(pId);
                return pName != null ? "Plugin: " + pName + " (" + pId + ")" : "Plugin: " + pId;
            }
            if (cls.startsWith("com.exteragram.plugins.")) {
                String pId = extractSegmentAfter(cls, "com.exteragram.plugins.");
                String pName = sKnownPlugins.get(pId);
                return pName != null ? "Plugin: " + pName + " (" + pId + ")" : "Plugin: " + pId;
            }
            String file = elem.getFileName();
            if (file != null && file.endsWith(".py")) {
                String base = file;
                if (base.contains("/")) base = base.substring(base.lastIndexOf('/') + 1);
                if (base.contains("\\")) base = base.substring(base.lastIndexOf('\\') + 1);
                if (!base.equals("python.py") && !base.equals("base_plugin.py")) {
                    String pId = base.endsWith(".py") ? base.substring(0, base.length() - 3) : base;
                    String pName = sKnownPlugins.get(pId);
                    return pName != null ? "Python: " + pName + " (" + pId + ")" : "Python: " + pId;
                }
            }
            if (cls.contains("chaquo") || cls.contains("python")) {
                return "Python Plugin Hook (" + elem.getMethodName() + ")";
            }
            if (cls.contains("xposed") || cls.contains("XposedBridge")) {
                return "Xposed Hook: " + elem.getMethodName();
            }
            if (cls.contains("SQLite") || cls.contains("database")) {
                return "Database I/O on UI thread";
            }
            if (cls.contains("FinalizerDaemon") || cls.contains("ReferenceQueueDaemon")) {
                return "GC / Finalizer daemon";
            }
        }
        if (stack.length > 0) {
            return "Host UI: " + stack[0].getClassName() + "." + stack[0].getMethodName();
        }
        return "Unknown";
    }

    public static String detectCulpritFromThrowable(Throwable t) {
        if (t == null) return "Unknown";
        Throwable cur = t;
        while (cur != null) {
            String cul = detectCulprit(cur.getStackTrace());
            if (cul != null && !cul.equals("Unknown") && !cul.startsWith("Host UI")) {
                return cul;
            }
            cur = cur.getCause();
        }
        return detectCulprit(t.getStackTrace());
    }

    private static void addLagRecord(LagRecord record) {
        synchronized (sLagRecords) {
            if (sLagRecords.size() >= MAX_LAG_RECORDS) {
                sLagRecords.remove(0);
            }
            sLagRecords.add(record);
        }
    }

    private static void hookBaseFragment() {
        try {
            Class<?> baseFragmentClass = Class.forName("org.telegram.ui.ActionBar.BaseFragment");
            Method onFragmentDestroyMethod = baseFragmentClass.getDeclaredMethod("onFragmentDestroy");
            XC_MethodHook.Unhook u = XposedBridge.hookMethod(onFragmentDestroyMethod, new XC_MethodHook() {
                @Override
                public void afterHookedMethod(MethodHookParam param) {
                    if (!sTrackScreens) return;
                    Object fragment = param.thisObject;
                    if (fragment != null) {
                        sTrackedFragments.add(new TrackedFragment(fragment));
                    }
                }
            });
            if (u != null) sHooks.add(u);
            Log.d(TAG, "Hooked BaseFragment.onFragmentDestroy");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook BaseFragment.onFragmentDestroy", t);
        }
    }

    private static void hookThreadStart() {
        try {
            Method startMethod = Thread.class.getDeclaredMethod("start");
            XC_MethodHook.Unhook u = XposedBridge.hookMethod(startMethod, new XC_MethodHook() {
                @Override
                public void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Thread target = (Thread) param.thisObject;
                        if (target == null) return;
                        StackTraceElement[] stack = Thread.currentThread().getStackTrace();
                        String culprit = detectCulprit(stack);
                        if (culprit != null && (culprit.startsWith("Plugin: ") || culprit.startsWith("Python: "))) {
                            if (sThreadOwners.size() >= MAX_THREAD_OWNERS) {
                                Iterator<Long> it = sThreadOwners.keySet().iterator();
                                int toRemove = sThreadOwners.size() - (MAX_THREAD_OWNERS / 2);
                                while (it.hasNext() && toRemove > 0) {
                                    it.next();
                                    it.remove();
                                    toRemove--;
                                }
                            }
                            sThreadOwners.put(target.getId(), culprit);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            if (u != null) sHooks.add(u);
            Log.d(TAG, "Hooked Thread.start for thread-attribution");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook Thread.start", t);
        }
    }

    private static void initEventNamesMap(Class<?> ncClass) {
        try {
            for (Field f : ncClass.getDeclaredFields()) {
                if (f.getType() == int.class && java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                    String fname = f.getName();
                    if ("totalEvents".equals(fname)
                            || "currentAccount".equals(fname)
                            || "allowedNotifications".equals(fname)
                            || "currentHeavyOperationFlags".equals(fname)
                            || "allowedNotificationsDumping".equals(fname)) {
                        continue;
                    }
                    try {
                        f.setAccessible(true);
                        int id = f.getInt(null);
                        if (id > 0) {
                            sEventNames.put(id, fname);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            Log.d(TAG, "Loaded " + sEventNames.size() + " NotificationCenter event names");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to load event names", t);
        }
    }

    private static void hookNotificationCenter() {
        try {
            Class<?> ncClass = Class.forName("org.telegram.messenger.NotificationCenter");
            initEventNamesMap(ncClass);

            for (Method m : ncClass.getDeclaredMethods()) {
                String name = m.getName();
                Class<?>[] pTypes = m.getParameterTypes();
                if ("addObserver".equals(name) && pTypes.length >= 2 && pTypes[1] == int.class) {
                    XC_MethodHook.Unhook u = XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        public void afterHookedMethod(MethodHookParam param) {
                            try {
                                StackTraceElement[] stack = Thread.currentThread().getStackTrace();
                                String culprit = detectCulprit(stack);
                                if (culprit != null && (culprit.startsWith("Plugin: ") || culprit.startsWith("Python: "))) {
                                    int eventId = (Integer) param.args[1];
                                    String eventName = sEventNames.get(eventId);
                                    if (eventName == null) eventName = "Event#" + eventId;

                                    sObserverCounts.compute(culprit, (k, v) -> v == null ? 1 : v + 1);

                                    ConcurrentHashMap<String, Integer> details = sPluginObserverDetails.computeIfAbsent(
                                            culprit, k -> new ConcurrentHashMap<String, Integer>());
                                    details.compute(eventName, (k, v) -> v == null ? 1 : v + 1);
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
                    if (u != null) sHooks.add(u);
                } else if ("removeObserver".equals(name) && pTypes.length >= 2 && pTypes[1] == int.class) {
                    XC_MethodHook.Unhook u = XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        public void afterHookedMethod(MethodHookParam param) {
                            try {
                                StackTraceElement[] stack = Thread.currentThread().getStackTrace();
                                String culprit = detectCulprit(stack);
                                if (culprit != null && (culprit.startsWith("Plugin: ") || culprit.startsWith("Python: "))) {
                                    int eventId = (Integer) param.args[1];
                                    String eventName = sEventNames.get(eventId);
                                    if (eventName == null) eventName = "Event#" + eventId;

                                    sObserverCounts.compute(culprit, (k, v) -> (v == null || v <= 1) ? null : v - 1);

                                    ConcurrentHashMap<String, Integer> details = sPluginObserverDetails.get(culprit);
                                    if (details != null) {
                                        details.compute(eventName, (k, v) -> (v == null || v <= 1) ? null : v - 1);
                                    }
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
                    if (u != null) sHooks.add(u);
                }
            }
            Log.d(TAG, "Hooked NotificationCenter observers with event details");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook NotificationCenter", t);
        }
    }

    private static void hookConnectionsManager() {
        try {
            Class<?> cmClass = Class.forName("org.telegram.tgnet.ConnectionsManager");
            for (Method m : cmClass.getDeclaredMethods()) {
                if ("sendRequestInternal".equals(m.getName()) && m.getParameterTypes().length > 0) {
                    XC_MethodHook.Unhook u = XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        public void beforeHookedMethod(MethodHookParam param) {
                            try {
                                String culprit = sThreadOwners.get(Thread.currentThread().getId());
                                if (culprit == null) {
                                    boolean maybePlugin = false;
                                    for (int i = 0; i < param.args.length; i++) {
                                        Object arg = param.args[i];
                                        if (arg != null && isLikelyPluginClass(arg.getClass().getName())) {
                                            maybePlugin = true;
                                            break;
                                        }
                                    }
                                    if (!maybePlugin) return;
                                    StackTraceElement[] stack = Thread.currentThread().getStackTrace();
                                    culprit = detectCulprit(stack);
                                }
                                if (culprit != null && (culprit.startsWith("Plugin: ") || culprit.startsWith("Python: "))) {
                                    Object tlObj = param.args[0];
                                    String reqType = tlObj != null ? tlObj.getClass().getSimpleName() : "TLObject";

                                    NetworkPluginStats stats = sNetworkStats.computeIfAbsent(culprit, k -> new NetworkPluginStats());
                                    long now = System.currentTimeMillis();
                                    synchronized (stats) {
                                        stats.totalRequests++;
                                        stats.lastRequestType = reqType;
                                        stats.lastRequestTime = now;
                                        stats.requestTimestamps.add(now);

                                        // Prune timestamps older than 60s
                                        Iterator<Long> it = stats.requestTimestamps.iterator();
                                        while (it.hasNext()) {
                                            if (now - it.next() > 60000) {
                                                it.remove();
                                            } else {
                                                break;
                                            }
                                        }
                                    }
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
                    if (u != null) sHooks.add(u);
                }
            }
            Log.d(TAG, "Hooked ConnectionsManager.sendRequestInternal for network attribution");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook ConnectionsManager.sendRequestInternal", t);
        }
    }

    private static void hookRunOnUIThread() {
        try {
            Class<?> auClass = Class.forName("org.telegram.messenger.AndroidUtilities");
            for (Method m : auClass.getDeclaredMethods()) {
                if ("runOnUIThread".equals(m.getName()) && m.getParameterTypes().length > 0 && m.getParameterTypes()[0] == Runnable.class) {
                    XC_MethodHook.Unhook u = XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        public void beforeHookedMethod(MethodHookParam param) {
                            try {
                                final Runnable original = (Runnable) param.args[0];
                                if (original == null) return;
                                String rCls = original.getClass().getName();
                                if (!rCls.contains("chaquo")
                                        && !rCls.contains("exteraplugins")
                                        && !rCls.contains("maxplugins")
                                        && !rCls.contains("PyObject")
                                        && !rCls.contains("ayugram.plugins")
                                        && !rCls.contains("exteragram.plugins")) {
                                    return;
                                }
                                StackTraceElement[] stack = Thread.currentThread().getStackTrace();
                                final String culprit = detectCulprit(stack);
                                if (culprit != null && (culprit.startsWith("Plugin: ") || culprit.startsWith("Python: "))) {
                                    param.args[0] = new Runnable() {
                                        @Override
                                        public void run() {
                                            long t0 = System.currentTimeMillis();
                                            try {
                                                original.run();
                                            } finally {
                                                long el = System.currentTimeMillis() - t0;
                                                if (el >= 80) {
                                                    String top = original.getClass().getName();
                                                    addLagRecord(new LagRecord(t0, el, culprit, top, "AndroidUtilities.runOnUIThread stall (" + el + " ms)\n" + top));
                                                    Log.w(TAG, "runOnUIThread task stall: " + el + "ms from " + culprit);
                                                }
                                            }
                                        }
                                    };
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
                    if (u != null) sHooks.add(u);
                }
            }
            Log.d(TAG, "Hooked AndroidUtilities.runOnUIThread for task stall attribution");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook AndroidUtilities.runOnUIThread", t);
        }
    }

    private static void installUncaughtExceptionHandler() {
        try {
            Thread.UncaughtExceptionHandler defaultHandler = Thread.getDefaultUncaughtExceptionHandler();
            if (defaultHandler != null && (defaultHandler == sOurUEH || defaultHandler.getClass().getName().contains("MaxTrace"))) {
                return;
            }
            sPreviousUEH = defaultHandler;
            sOurUEH = new Thread.UncaughtExceptionHandler() {
                @Override
                public void uncaughtException(Thread thread, Throwable throwable) {
                    try {
                        String culprit = detectCulpritFromThrowable(throwable);
                        String stackStr = Log.getStackTraceString(throwable);
                        String excCls = throwable != null ? throwable.getClass().getName() : "UnknownException";
                        String msg = throwable != null ? String.valueOf(throwable.getMessage()) : "";
                        String tName = thread != null ? thread.getName() : "unknown-thread";

                        synchronized (sCrashRecords) {
                            if (sCrashRecords.size() >= MAX_CRASH_RECORDS) {
                                sCrashRecords.remove(0);
                            }
                            sCrashRecords.add(new CrashRecord(System.currentTimeMillis(), tName, culprit, excCls, msg, stackStr));
                        }
                        Log.e(TAG, "MaxTrace intercepted crash in thread [" + tName + "] attributed to: " + culprit);
                    } catch (Throwable ignored) {
                    }
                    Thread.UncaughtExceptionHandler prev = sPreviousUEH;
                    if (prev != null) {
                        prev.uncaughtException(thread, throwable);
                    }
                }
            };
            Thread.setDefaultUncaughtExceptionHandler(sOurUEH);
            Log.d(TAG, "Installed MaxTrace Java UncaughtExceptionHandler");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to install UncaughtExceptionHandler", t);
        }
    }

    public static void registerComponentCallbacks(Context context) {
        if (context == null || sCompCallbacks != null) return;
        try {
            Context appCtx = context.getApplicationContext();
            if (appCtx == null) appCtx = context;
            ComponentCallbacks2 cb = new ComponentCallbacks2() {
                @Override
                public void onTrimMemory(int level) {
                    long now = System.currentTimeMillis();
                    Runtime rt = Runtime.getRuntime();
                    long javaUsed = rt.totalMemory() - rt.freeMemory();
                    long javaMax = rt.maxMemory();
                    long nativeHeap = Debug.getNativeHeapAllocatedSize();

                    String lvlName = "TRIM_LEVEL_" + level;
                    if (level == TRIM_MEMORY_COMPLETE) lvlName = "TRIM_COMPLETE";
                    else if (level == TRIM_MEMORY_MODERATE) lvlName = "TRIM_MODERATE";
                    else if (level == TRIM_MEMORY_RUNNING_CRITICAL) lvlName = "TRIM_RUNNING_CRITICAL";
                    else if (level == TRIM_MEMORY_RUNNING_LOW) lvlName = "TRIM_RUNNING_LOW";
                    else if (level == TRIM_MEMORY_UI_HIDDEN) lvlName = "TRIM_UI_HIDDEN";

                    synchronized (sMemoryPressureRecords) {
                        if (sMemoryPressureRecords.size() >= MAX_MEMORY_PRESSURE_RECORDS) {
                            sMemoryPressureRecords.remove(0);
                        }
                        sMemoryPressureRecords.add(new MemoryPressureRecord(now, level, javaUsed, javaMax, nativeHeap, lvlName));
                    }
                    Log.w(TAG, "Memory pressure trimmed: " + lvlName + ", javaUsed=" + (javaUsed / 1048576) + "MB");
                }

                @Override
                public void onConfigurationChanged(Configuration newConfig) {
                }

                @Override
                public void onLowMemory() {
                    onTrimMemory(TRIM_MEMORY_COMPLETE);
                }
            };
            appCtx.registerComponentCallbacks(cb);
            sAppContext = appCtx;
            sCompCallbacks = cb;
            Log.d(TAG, "ComponentCallbacks2 registered successfully");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to register ComponentCallbacks2", t);
        }
    }

    private static void startWatchdog() {
        if (sWatchdog == null || !sWatchdog.isAlive()) {
            sWatchdog = new WatchdogThread();
            sWatchdog.start();
        }
    }

    public static synchronized void pyInit(boolean trackScreens, boolean trackLags, int lagThresholdMs) {
        sTrackScreens = trackScreens;
        sTrackLags = trackLags;
        sLagThresholdMs = lagThresholdMs;

        if (sInitialized) {
            return;
        }
        sInitialized = true;

        updateKnownPlugins();
        hookBaseFragment();
        hookThreadStart();
        hookNotificationCenter();
        hookConnectionsManager();
        hookRunOnUIThread();
        installUncaughtExceptionHandler();
        startWatchdog();

        try {
            Class<?> appLoader = Class.forName("org.telegram.messenger.ApplicationLoader");
            Context ctx = (Context) appLoader.getField("applicationContext").get(null);
            registerComponentCallbacks(ctx);
        } catch (Throwable ignored) {
        }

        Log.i(TAG, "MaxTrace Full-Upgrade Java-layer loaded: screens=" + sTrackScreens + ", lags=" + sTrackLags);
    }

    public static synchronized void pyUpdateSettings(boolean trackScreens, boolean trackLags, int lagThresholdMs) {
        sTrackScreens = trackScreens;
        sTrackLags = trackLags;
        sLagThresholdMs = lagThresholdMs;
    }

    public static synchronized void pyUnload() {
        if (sWatchdog != null) {
            sWatchdog.stopWatchdog();
            sWatchdog = null;
        }
        for (XC_MethodHook.Unhook u : sHooks) {
            try {
                if (u != null) u.unhook();
            } catch (Throwable ignored) {
            }
        }
        sHooks.clear();
        try {
            if (sCompCallbacks != null) {
                Context ctx = sAppContext;
                if (ctx == null) {
                    Class<?> appLoader = Class.forName("org.telegram.messenger.ApplicationLoader");
                    ctx = (Context) appLoader.getField("applicationContext").get(null);
                }
                if (ctx != null) {
                    ctx.unregisterComponentCallbacks(sCompCallbacks);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            sCompCallbacks = null;
            sAppContext = null;
        }
        try {
            if (sOurUEH != null && Thread.getDefaultUncaughtExceptionHandler() == sOurUEH) {
                Thread.setDefaultUncaughtExceptionHandler(sPreviousUEH);
            }
        } catch (Throwable ignored) {
        } finally {
            sOurUEH = null;
            sPreviousUEH = null;
        }
        sTrackedFragments.clear();
        sThreadOwners.clear();
        sInitialized = false;
        Log.i(TAG, "MaxTrace unloaded cleanly");
    }

    public static synchronized void pyStopWatchdog() {
        pyUnload();
    }

    public static String pyGetThreadOwner(long tid) {
        String owner = sThreadOwners.get(tid);
        return owner != null ? owner : "";
    }

    public static String pyGetThreadStatsJson() {
        StringBuilder sb = new StringBuilder();
        sb.append("{");
        boolean first = true;
        for (Map.Entry<Long, String> entry : sThreadOwners.entrySet()) {
            if (!first) sb.append(",");
            first = false;
            sb.append("\"").append(entry.getKey()).append("\":\"").append(escapeJson(entry.getValue())).append("\"");
        }
        sb.append("}");
        return sb.toString();
    }

    public static String pyGetNotificationStatsJson() {
        StringBuilder sb = new StringBuilder();
        sb.append("{");
        boolean first = true;
        for (Map.Entry<String, Integer> entry : sObserverCounts.entrySet()) {
            if (!first) sb.append(",");
            first = false;
            sb.append("\"").append(escapeJson(entry.getKey())).append("\":").append(entry.getValue());
        }
        sb.append("}");
        return sb.toString();
    }

    public static String pyGetNotificationDetailsJson() {
        StringBuilder sb = new StringBuilder();
        sb.append("{");
        boolean firstP = true;
        for (Map.Entry<String, ConcurrentHashMap<String, Integer>> pEntry : sPluginObserverDetails.entrySet()) {
            if (!firstP) sb.append(",");
            firstP = false;
            sb.append("\"").append(escapeJson(pEntry.getKey())).append("\":{");
            boolean firstE = true;
            for (Map.Entry<String, Integer> eEntry : pEntry.getValue().entrySet()) {
                if (eEntry.getValue() > 0) {
                    if (!firstE) sb.append(",");
                    firstE = false;
                    sb.append("\"").append(escapeJson(eEntry.getKey())).append("\":").append(eEntry.getValue());
                }
            }
            sb.append("}");
        }
        sb.append("}");
        return sb.toString();
    }

    public static String pyGetNetworkStatsJson() {
        long now = System.currentTimeMillis();
        StringBuilder sb = new StringBuilder();
        sb.append("{");
        boolean first = true;
        for (Map.Entry<String, NetworkPluginStats> entry : sNetworkStats.entrySet()) {
            if (!first) sb.append(",");
            first = false;
            NetworkPluginStats stats = entry.getValue();
            int reqLastMin = 0;
            synchronized (stats) {
                for (Long t : stats.requestTimestamps) {
                    if (now - t <= 60000) reqLastMin++;
                }
                sb.append("\"").append(escapeJson(entry.getKey())).append("\":{");
                sb.append("\"total\":").append(stats.totalRequests).append(",");
                sb.append("\"lastMinute\":").append(reqLastMin).append(",");
                sb.append("\"lastType\":\"").append(escapeJson(stats.lastRequestType)).append("\",");
                sb.append("\"lastTime\":").append(stats.lastRequestTime);
                sb.append("}");
            }
        }
        sb.append("}");
        return sb.toString();
    }

    public static void pyForceGC() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Runtime.getRuntime().gc();
                    System.gc();
                    Thread.sleep(50);
                    Runtime.getRuntime().gc();
                    System.gc();
                } catch (Throwable ignored) {
                }
            }
        }, "MaxTrace-GC");
        t.setDaemon(true);
        t.start();
    }

    public static String pyGetLeaksJson() {
        long now = System.currentTimeMillis();
        long leakThresholdMs = 10000;
        StringBuilder sb = new StringBuilder();
        sb.append("[");
        boolean first = true;

        synchronized (sTrackedFragments) {
            Iterator<TrackedFragment> it = sTrackedFragments.iterator();
            while (it.hasNext()) {
                TrackedFragment tf = it.next();
                Object obj = tf.ref.get();
                if (obj == null) {
                    it.remove();
                    continue;
                }
                long elapsed = now - tf.destroyTime;
                if (elapsed >= leakThresholdMs) {
                    if (!first) sb.append(",");
                    first = false;
                    sb.append("{");
                    sb.append("\"className\":\"").append(escapeJson(tf.className)).append("\",");
                    sb.append("\"elapsedSec\":").append(elapsed / 1000).append(",");
                    sb.append("\"destroyTime\":").append(tf.destroyTime);
                    sb.append("}");
                }
            }
        }
        sb.append("]");
        return sb.toString();
    }

    public static String pyGetLagsJson() {
        StringBuilder sb = new StringBuilder();
        sb.append("[");
        boolean first = true;

        synchronized (sLagRecords) {
            for (LagRecord r : sLagRecords) {
                if (!first) sb.append(",");
                first = false;
                sb.append("{");
                sb.append("\"timestamp\":").append(r.timestamp).append(",");
                sb.append("\"durationMs\":").append(r.durationMs).append(",");
                sb.append("\"culprit\":\"").append(escapeJson(r.culprit)).append("\",");
                sb.append("\"topStack\":\"").append(escapeJson(r.topStack)).append("\",");
                sb.append("\"fullStack\":\"").append(escapeJson(r.fullStack)).append("\"");
                sb.append("}");
            }
        }
        sb.append("]");
        return sb.toString();
    }

    public static String pyGetCrashesJson() {
        StringBuilder sb = new StringBuilder();
        sb.append("[");
        boolean first = true;

        synchronized (sCrashRecords) {
            for (CrashRecord c : sCrashRecords) {
                if (!first) sb.append(",");
                first = false;
                sb.append("{");
                sb.append("\"timestamp\":").append(c.timestamp).append(",");
                sb.append("\"threadName\":\"").append(escapeJson(c.threadName)).append("\",");
                sb.append("\"culprit\":\"").append(escapeJson(c.culprit)).append("\",");
                sb.append("\"exceptionClass\":\"").append(escapeJson(c.exceptionClass)).append("\",");
                sb.append("\"message\":\"").append(escapeJson(c.message)).append("\",");
                sb.append("\"stackTrace\":\"").append(escapeJson(c.stackTrace)).append("\"");
                sb.append("}");
            }
        }
        sb.append("]");
        return sb.toString();
    }

    public static String pyGetMemoryPressureJson() {
        StringBuilder sb = new StringBuilder();
        sb.append("[");
        boolean first = true;

        synchronized (sMemoryPressureRecords) {
            for (MemoryPressureRecord m : sMemoryPressureRecords) {
                if (!first) sb.append(",");
                first = false;
                sb.append("{");
                sb.append("\"timestamp\":").append(m.timestamp).append(",");
                sb.append("\"level\":").append(m.level).append(",");
                sb.append("\"levelName\":\"").append(escapeJson(m.levelName)).append("\",");
                sb.append("\"javaUsedBytes\":").append(m.javaUsedBytes).append(",");
                sb.append("\"javaMaxBytes\":").append(m.javaMaxBytes).append(",");
                sb.append("\"nativeHeapAllocatedBytes\":").append(m.nativeHeapAllocatedBytes);
                sb.append("}");
            }
        }
        sb.append("]");
        return sb.toString();
    }

    public static void pyClearCrashes() {
        sCrashRecords.clear();
    }

    public static void pyClearMemoryPressure() {
        sMemoryPressureRecords.clear();
    }

    public static void pyClearLags() {
        sLagRecords.clear();
    }

    public static void pyClearLeaks() {
        sTrackedFragments.clear();
    }

    public static String pyGetSummaryJson() {
        int leaksCount = 0;
        long now = System.currentTimeMillis();
        synchronized (sTrackedFragments) {
            for (TrackedFragment tf : sTrackedFragments) {
                if (tf.ref.get() != null && (now - tf.destroyTime) >= 10000) {
                    leaksCount++;
                }
            }
        }
        int lagsCount;
        synchronized (sLagRecords) {
            lagsCount = sLagRecords.size();
        }
        int crashesCount;
        synchronized (sCrashRecords) {
            crashesCount = sCrashRecords.size();
        }

        StringBuilder sb = new StringBuilder();
        sb.append("{");
        sb.append("\"leaksCount\":").append(leaksCount).append(",");
        sb.append("\"lagsCount\":").append(lagsCount).append(",");
        sb.append("\"crashesCount\":").append(crashesCount).append(",");
        sb.append("\"networkTrackedPlugins\":").append(sNetworkStats.size()).append(",");
        sb.append("\"trackedScreensCount\":").append(sTrackedFragments.size()).append(",");
        sb.append("\"trackedThreadsCount\":").append(sThreadOwners.size());
        sb.append("}");
        return sb.toString();
    }

    private static String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\b", "\\b")
                .replace("\f", "\\f")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }
}
