package com.exteraplugins.MaxTrace;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Debug;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BackDrawable;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.LaunchActivity;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

public class Main {
    public static final String TAG = "MaxTrace";
    public static final String VERSION = "1.2.0";
    public static final int VERSION_CODE = 17;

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
        sOnRefreshCb = null;
        sOnSendLogsCb = null;
        sOnClearAllCb = null;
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

    // ==================================================================
    // Material Design 3 (M3 / Material You) Design System & Dashboard UI
    // ==================================================================

    private static volatile String sDashboardPayloadJson = null;
    private static volatile boolean sDashboardIsRu = true;
    private static volatile Runnable sOnRefreshCb = null;
    private static volatile Runnable sOnSendLogsCb = null;
    private static volatile Runnable sOnClearAllCb = null;

    public static void pySetDashboardCallbacks(Runnable onRefresh, Runnable onSendLogs, Runnable onClearAll) {
        sOnRefreshCb = onRefresh;
        sOnSendLogsCb = onSendLogs;
        sOnClearAllCb = onClearAll;
    }

    public static void pyOpenDashboard(final String payloadJson, final boolean isRu) {
        sDashboardPayloadJson = payloadJson;
        sDashboardIsRu = isRu;
        AndroidUtilities.runOnUIThread(new Runnable() {
            @Override
            public void run() {
                try {
                    MaxTraceActivity fragment = new MaxTraceActivity();
                    BaseFragment last = null;
                    try {
                        last = LaunchActivity.getLastFragment();
                    } catch (Throwable ignored) {}
                    if (last != null) {
                        last.presentFragment(fragment);
                        return;
                    }
                    if (LaunchActivity.instance != null) {
                        LaunchActivity.instance.presentFragment(fragment);
                        return;
                    }
                    Log.e(TAG, "pyOpenDashboard: no active LaunchActivity or fragment");
                } catch (Throwable t) {
                    FileLog.e(t);
                    Log.e(TAG, "pyOpenDashboard error", t);
                }
            }
        });
    }

    public static void pyUpdateDashboard(final String payloadJson) {
        sDashboardPayloadJson = payloadJson;
        AndroidUtilities.runOnUIThread(new Runnable() {
            @Override
            public void run() {
                MaxTraceActivity.updateLivePayload(payloadJson);
            }
        });
    }

    public static int getResDrawable(String... candNames) {
        if (candNames == null) return 0;
        try {
            Class<?> rDraw = Class.forName("org.telegram.messenger.R$drawable");
            for (String name : candNames) {
                try {
                    Field f = rDraw.getField(name);
                    int res = f.getInt(null);
                    if (res != 0) return res;
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx != null) {
            String[] pkgs = new String[]{
                ctx.getPackageName(),
                "org.telegram.messenger",
                "com.exteragram.messenger",
                "com.radolyn.ayugram"
            };
            for (String pkg : pkgs) {
                for (String name : candNames) {
                    try {
                        int res = ctx.getResources().getIdentifier(name, "drawable", pkg);
                        if (res != 0) return res;
                    } catch (Throwable ignored) {}
                }
            }
        }
        return 0;
    }

    public static class M3Palette {
        public final boolean dark;
        public final int surface;
        public final int surfaceContainerLow;
        public final int surfaceContainer;
        public final int surfaceContainerHigh;
        public final int surfaceContainerHighest;

        public final int primary;
        public final int onPrimary;
        public final int primaryContainer;
        public final int onPrimaryContainer;

        public final int secondaryContainer;
        public final int onSecondaryContainer;

        public final int onSurface;
        public final int onSurfaceVariant;
        public final int outline;
        public final int outlineVariant;

        // Semantic diagnostic tokens (harmonized M3 foreground & tonal container)
        public final int alarmFg;
        public final int alarmBg;
        public final int warnFg;
        public final int warnBg;
        public final int okFg;
        public final int okBg;
        public final int infoFg;
        public final int infoBg;

        private static int getSysColor(Context ctx, String name, int fallback) {
            if (ctx != null && Build.VERSION.SDK_INT >= 31) {
                try {
                    int id = ctx.getResources().getIdentifier(name, "color", "android");
                    if (id != 0) {
                        return ctx.getColor(id);
                    }
                } catch (Throwable ignored) {}
            }
            return fallback;
        }

        private static int blend(int color1, int color2, float ratio) {
            float inv = 1.0f - ratio;
            int r = (int) (Color.red(color1) * inv + Color.red(color2) * ratio);
            int g = (int) (Color.green(color1) * inv + Color.green(color2) * ratio);
            int b = (int) (Color.blue(color1) * inv + Color.blue(color2) * ratio);
            return Color.rgb(Math.min(255, Math.max(0, r)), Math.min(255, Math.max(0, g)), Math.min(255, Math.max(0, b)));
        }

        public static M3Palette resolve(Context ctx) {
            boolean isDark = Theme.isCurrentThemeDark();
            return new M3Palette(ctx, isDark);
        }

        private M3Palette(Context ctx, boolean isDark) {
            this.dark = isDark;
            if (isDark) {
                int n900 = getSysColor(ctx, "system_neutral1_900", 0xFF191C20);
                int n800 = getSysColor(ctx, "system_neutral1_800", 0xFF2E3135);
                int n1000 = getSysColor(ctx, "system_neutral1_1000", 0xFF0C0E12);
                int n100 = getSysColor(ctx, "system_neutral1_100", 0xFFE2E2E9);
                int nv200 = getSysColor(ctx, "system_neutral2_200", 0xFFC4C6D0);
                int nv400 = getSysColor(ctx, "system_neutral2_400", 0xFF8E9099);
                int nv700 = getSysColor(ctx, "system_neutral2_700", 0xFF44474F);

                this.surface = blend(n900, n1000, 0.55f);
                this.surfaceContainerLow = blend(n900, n1000, 0.25f);
                this.surfaceContainer = n900;
                this.surfaceContainerHigh = blend(n900, n800, 0.45f);
                this.surfaceContainerHighest = blend(n900, n800, 0.85f);

                this.primary = getSysColor(ctx, "system_accent1_200", 0xFFB0C6FF);
                this.onPrimary = getSysColor(ctx, "system_accent1_800", 0xFF002D6E);
                this.primaryContainer = getSysColor(ctx, "system_accent1_700", 0xFF28437F);
                this.onPrimaryContainer = getSysColor(ctx, "system_accent1_100", 0xFFD9E2FF);

                this.secondaryContainer = getSysColor(ctx, "system_accent2_700", 0xFF3E4759);
                this.onSecondaryContainer = getSysColor(ctx, "system_accent2_100", 0xFFDAE2F9);

                this.onSurface = n100;
                this.onSurfaceVariant = nv200;
                this.outline = nv400;
                this.outlineVariant = nv700;

                this.alarmFg = 0xFFFF6E68;
                this.alarmBg = 0x2EFF5449;
                this.warnFg = 0xFFFFB25E;
                this.warnBg = 0x2EFF9500;
                this.okFg = 0xFF5EE0A0;
                this.okBg = 0x2834D399;
                this.infoFg = this.primary;
                this.infoBg = (this.primary & 0x00FFFFFF) | 0x26000000;
            } else {
                int n10 = getSysColor(ctx, "system_neutral1_10", 0xFFFBFBFF);
                int n50 = getSysColor(ctx, "system_neutral1_50", 0xFFF0F1F8);
                int n100 = getSysColor(ctx, "system_neutral1_100", 0xFFE3E5EE);
                int n900 = getSysColor(ctx, "system_neutral1_900", 0xFF1A1B20);
                int nv700 = getSysColor(ctx, "system_neutral2_700", 0xFF45464F);
                int nv500 = getSysColor(ctx, "system_neutral2_500", 0xFF757780);
                int nv200 = getSysColor(ctx, "system_neutral2_200", 0xFFC5C6D0);

                this.surface = blend(n10, n50, 0.25f);
                this.surfaceContainerLow = blend(n10, n50, 0.55f);
                this.surfaceContainer = n50;
                this.surfaceContainerHigh = blend(n50, n100, 0.50f);
                this.surfaceContainerHighest = n100;

                this.primary = getSysColor(ctx, "system_accent1_600", 0xFF3E5AA9);
                this.onPrimary = 0xFFFFFFFF;
                this.primaryContainer = getSysColor(ctx, "system_accent1_100", 0xFFD9E2FF);
                this.onPrimaryContainer = getSysColor(ctx, "system_accent1_900", 0xFF001945);

                this.secondaryContainer = getSysColor(ctx, "system_accent2_100", 0xFFDAE2F9);
                this.onSecondaryContainer = getSysColor(ctx, "system_accent2_900", 0xFF131C2B);

                this.onSurface = n900;
                this.onSurfaceVariant = nv700;
                this.outline = nv500;
                this.outlineVariant = nv200;

                this.alarmFg = 0xFFC62828;
                this.alarmBg = 0x1FD32F2F;
                this.warnFg = 0xFFC25E00;
                this.warnBg = 0x1FED6C02;
                this.okFg = 0xFF147A4B;
                this.okBg = 0x1E10B981;
                this.infoFg = this.primary;
                this.infoBg = (this.primary & 0x00FFFFFF) | 0x1E000000;
            }
        }
    }

    public static Drawable createM3Ripple(int bgColor, int rippleColor, float topRadiusDp, float bottomRadiusDp, int strokeColor) {
        float tR = AndroidUtilities.dp(topRadiusDp);
        float bR = AndroidUtilities.dp(bottomRadiusDp);
        float[] radii = new float[] { tR, tR, tR, tR, bR, bR, bR, bR };

        GradientDrawable content = new GradientDrawable();
        content.setColor(bgColor);
        content.setCornerRadii(radii);
        if (strokeColor != 0) {
            content.setStroke(AndroidUtilities.dp(1), strokeColor);
        }

        GradientDrawable mask = new GradientDrawable();
        mask.setColor(0xFFFFFFFF);
        mask.setCornerRadii(radii);

        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask);
    }

    public static GradientDrawable createM3Shape(int bgColor, float topRadiusDp, float bottomRadiusDp, int strokeColor) {
        float tR = AndroidUtilities.dp(topRadiusDp);
        float bR = AndroidUtilities.dp(bottomRadiusDp);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bgColor);
        gd.setCornerRadii(new float[] { tR, tR, tR, tR, bR, bR, bR, bR });
        if (strokeColor != 0) {
            gd.setStroke(AndroidUtilities.dp(1), strokeColor);
        }
        return gd;
    }

    public static class MaxTraceActivity extends BaseFragment {
        private static final int MP = -1;
        private static final int WC = -2;
        private static final int TAB_CULPRITS = 0;
        private static final int TAB_LAGS = 1;
        private static final int TAB_LEAKS = 2;
        private static final int TAB_NETWORK = 3;
        private static final int TAB_OBSERVERS = 4;
        private static final int TAB_THREADS = 5;
        private static final int TAB_MEMORY = 6;

        private static MaxTraceActivity sActive = null;

        private FrameLayout rootLayout;
        private ScrollView scrollView;
        private LinearLayout content;
        private LinearLayout cardsContainer;
        private LinearLayout chipsRow;
        private LinearLayout heroContainer;
        private EditText searchInput;

        private int activeTab = TAB_CULPRITS;
        private String searchQuery = "";
        private JSONArray pyCulprits = new JSONArray();
        private JSONObject pyMemory = null;

        private String tr(String ru, String en) {
            return sDashboardIsRu ? ru : en;
        }

        public static void updateLivePayload(String json) {
            if (sActive != null && sActive.getParentActivity() != null) {
                sActive.parsePayload(json);
                sActive.rebuildDashboard(sActive.getParentActivity(), false);
            }
        }

        @Override
        public boolean onFragmentCreate() {
            sActive = this;
            parsePayload(sDashboardPayloadJson);
            return super.onFragmentCreate();
        }

        @Override
        public void onFragmentDestroy() {
            super.onFragmentDestroy();
            if (sActive == this) {
                sActive = null;
            }
        }

        private void parsePayload(String json) {
            pyCulprits = new JSONArray();
            pyMemory = null;
            if (json == null || json.isEmpty()) return;
            try {
                JSONObject root = new JSONObject(json);
                JSONArray cArr = root.optJSONArray("culprits");
                if (cArr != null) pyCulprits = cArr;
                pyMemory = root.optJSONObject("memory");
            } catch (Throwable t) {
                Log.e(TAG, "MaxTraceActivity parsePayload err", t);
            }
        }

        private void styleActionBarM3(M3Palette pal) {
            if (actionBar == null) return;
            actionBar.setBackgroundColor(pal.surface);
            actionBar.setTitleColor(pal.onSurface);
            actionBar.setItemsColor(pal.onSurface, false);
            actionBar.setItemsBackgroundColor(pal.surfaceContainerHigh, false);
            actionBar.setCastShadows(false);
        }

        @Override
        public View createView(final Context context) {
            final M3Palette pal = M3Palette.resolve(context);

            if (actionBar == null) {
                actionBar = createActionBar(context);
            }
            actionBar.setBackButtonDrawable(new BackDrawable(false));
            actionBar.setTitle("MaxTrace");
            styleActionBarM3(pal);

            ActionBarMenu menu = actionBar.createMenu();
            int refreshRes = getResDrawable("msg_retry", "menu_refresh", "ic_ab_refresh", "ic_sync");
            if (refreshRes != 0) menu.addItem(1, refreshRes);
            int shareRes = getResDrawable("msg_share", "ic_ab_share", "share");
            if (shareRes != 0) menu.addItem(2, shareRes);
            int clearRes = getResDrawable("msg_delete", "ic_ab_delete");
            if (clearRes != 0) menu.addItem(3, clearRes);

            actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
                @Override
                public void onItemClick(int id) {
                    if (id == -1) {
                        finishFragment();
                    } else if (id == 1) {
                        Runnable cb = sOnRefreshCb;
                        if (cb != null) {
                            try { cb.run(); } catch (Throwable ignored) {}
                        } else {
                            rebuildDashboard(context, true);
                        }
                    } else if (id == 2) {
                        Runnable cb = sOnSendLogsCb;
                        if (cb != null) {
                            try { cb.run(); } catch (Throwable ignored) {}
                        }
                    } else if (id == 3) {
                        Runnable cb = sOnClearAllCb;
                        if (cb != null) {
                            try { cb.run(); } catch (Throwable ignored) {}
                        }
                        pyClearLags();
                        pyClearCrashes();
                        rebuildDashboard(context, true);
                    }
                }
            });

            rootLayout = new FrameLayout(context);
            rootLayout.setBackgroundColor(pal.surface);

            scrollView = new ScrollView(context);
            scrollView.setFillViewport(true);
            scrollView.setClipToPadding(false);
            scrollView.setBackgroundColor(pal.surface);
            scrollView.setVerticalScrollBarEnabled(false);

            int navBottom = 0;
            try {
                navBottom = AndroidUtilities.navigationBarHeight;
            } catch (Throwable ignored) {}

            content = new LinearLayout(context);
            content.setOrientation(LinearLayout.VERTICAL);
            content.setClipToPadding(false);
            content.setPadding(
                AndroidUtilities.dp(16),
                AndroidUtilities.dp(12),
                AndroidUtilities.dp(16),
                AndroidUtilities.dp(28) + navBottom
            );

            // Hero container
            heroContainer = new LinearLayout(context);
            heroContainer.setOrientation(LinearLayout.VERTICAL);
            content.addView(heroContainer, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 12));

            // Horizontal M3 Filter Chips
            HorizontalScrollView chipScroll = new HorizontalScrollView(context);
            chipScroll.setHorizontalScrollBarEnabled(false);
            chipScroll.setClipToPadding(false);
            chipsRow = new LinearLayout(context);
            chipsRow.setOrientation(LinearLayout.HORIZONTAL);
            chipsRow.setGravity(Gravity.CENTER_VERTICAL);
            chipScroll.addView(chipsRow, LayoutHelper.createFrame(WC, WC));
            content.addView(chipScroll, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 12));

            // M3 Outlined Search Input (12dp radius)
            searchInput = new EditText(context);
            searchInput.setHint(tr("Поиск по плагину, стеку или событию…", "Filter by plugin, stack or event…"));
            searchInput.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            searchInput.setTextColor(pal.onSurface);
            searchInput.setHintTextColor(pal.onSurfaceVariant);
            searchInput.setSingleLine(true);
            searchInput.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(11), AndroidUtilities.dp(14), AndroidUtilities.dp(11));
            searchInput.setBackground(createM3Shape(pal.surfaceContainerHigh, 12, 12, pal.outlineVariant));
            searchInput.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                    searchQuery = s != null ? s.toString().trim().toLowerCase(Locale.US) : "";
                    rebuildCardsOnly(context, M3Palette.resolve(context));
                }
                @Override public void afterTextChanged(Editable s) {}
            });
            content.addView(searchInput, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 14));

            // Dynamic cards container
            cardsContainer = new LinearLayout(context);
            cardsContainer.setOrientation(LinearLayout.VERTICAL);
            content.addView(cardsContainer, LayoutHelper.createLinear(MP, WC));

            scrollView.addView(content, LayoutHelper.createFrame(MP, WC));
            rootLayout.addView(scrollView, LayoutHelper.createFrame(MP, MP));

            fragmentView = rootLayout;
            rebuildDashboard(context, false);
            return fragmentView;
        }

        @Override
        public void onResume() {
            super.onResume();
            if (getParentActivity() != null) {
                rebuildDashboard(getParentActivity(), false);
            }
        }

        private int countActiveLeaks() {
            int n = 0;
            long now = System.currentTimeMillis();
            synchronized (sTrackedFragments) {
                for (TrackedFragment tf : sTrackedFragments) {
                    if (tf.ref.get() != null && (now - tf.destroyTime) >= 10000) n++;
                }
            }
            return n;
        }

        private void rebuildDashboard(Context context, boolean animate) {
            if (content == null || context == null) return;
            M3Palette pal = M3Palette.resolve(context);
            styleActionBarM3(pal);
            if (rootLayout != null) rootLayout.setBackgroundColor(pal.surface);
            if (scrollView != null) scrollView.setBackgroundColor(pal.surface);
            if (searchInput != null) {
                searchInput.setTextColor(pal.onSurface);
                searchInput.setHintTextColor(pal.onSurfaceVariant);
                searchInput.setBackground(createM3Shape(pal.surfaceContainerHigh, 12, 12, pal.outlineVariant));
            }

            buildHeroBanner(context, pal);
            buildTabChips(context, pal);
            rebuildCardsOnly(context, pal);

            if (animate && cardsContainer != null) {
                cardsContainer.setAlpha(0f);
                cardsContainer.animate()
                    .alpha(1f)
                    .setDuration(180)
                    .setInterpolator(new DecelerateInterpolator())
                    .start();
            }
        }

        private void buildHeroBanner(Context context, M3Palette pal) {
            heroContainer.removeAllViews();
            int culpritsCount = pyCulprits != null ? pyCulprits.length() : 0;
            int currentCulprits = 0;
            if (pyCulprits != null) {
                for (int i = 0; i < pyCulprits.length(); i++) {
                    JSONObject o = pyCulprits.optJSONObject(i);
                    if (o != null && "current".equals(o.optString("event_scope"))) currentCulprits++;
                }
            }
            int lagsCount;
            synchronized (sLagRecords) { lagsCount = sLagRecords.size(); }
            int leaksCount = countActiveLeaks();
            int netCount = sNetworkStats.size();

            boolean hasAlert = currentCulprits > 0 || leaksCount > 0;
            LinearLayout card = new LinearLayout(context);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackground(createM3Shape(pal.primaryContainer, 28, 28, 0));
            card.setPadding(AndroidUtilities.dp(18), AndroidUtilities.dp(16), AndroidUtilities.dp(18), AndroidUtilities.dp(16));

            LinearLayout topRow = new LinearLayout(context);
            topRow.setOrientation(LinearLayout.HORIZONTAL);
            topRow.setGravity(Gravity.CENTER_VERTICAL);

            TextView titleTv = new TextView(context);
            titleTv.setText(hasAlert
                ? tr("Обнаружены события", "Active Diagnostics")
                : tr("Система стабильна", "System Healthy"));
            titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
            titleTv.setTypeface(Typeface.DEFAULT_BOLD);
            titleTv.setTextColor(pal.onPrimaryContainer);
            topRow.addView(titleTv, new LinearLayout.LayoutParams(0, WC, 1.0f));

            TextView verBadge = new TextView(context);
            verBadge.setText("v" + VERSION);
            verBadge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11);
            verBadge.setTypeface(Typeface.DEFAULT_BOLD);
            verBadge.setTextColor(hasAlert ? pal.alarmFg : pal.okFg);
            verBadge.setBackground(createM3Shape(hasAlert ? pal.alarmBg : pal.okBg, 999, 999, 0));
            verBadge.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(3), AndroidUtilities.dp(10), AndroidUtilities.dp(3));
            topRow.addView(verBadge, LayoutHelper.createLinear(WC, WC));

            card.addView(topRow, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 12));

            LinearLayout statsRow = new LinearLayout(context);
            statsRow.setOrientation(LinearLayout.HORIZONTAL);
            statsRow.setGravity(Gravity.CENTER_VERTICAL);
            int pillBg = pal.dark ? 0x22FFFFFF : 0x66FFFFFF;

            statsRow.addView(createHeroStatPill(context, tr("События", "Events"), culpritsCount, currentCulprits > 0 ? pal.alarmFg : pal.onPrimaryContainer, pal.onPrimaryContainer, pillBg), new LinearLayout.LayoutParams(0, WC, 1.0f));
            statsRow.addView(new View(context), new LinearLayout.LayoutParams(AndroidUtilities.dp(6), 1));
            statsRow.addView(createHeroStatPill(context, tr("Фризы", "Lags"), lagsCount, lagsCount > 0 ? pal.warnFg : pal.onPrimaryContainer, pal.onPrimaryContainer, pillBg), new LinearLayout.LayoutParams(0, WC, 1.0f));
            statsRow.addView(new View(context), new LinearLayout.LayoutParams(AndroidUtilities.dp(6), 1));
            statsRow.addView(createHeroStatPill(context, tr("Утечки", "Leaks"), leaksCount, leaksCount > 0 ? pal.alarmFg : pal.onPrimaryContainer, pal.onPrimaryContainer, pillBg), new LinearLayout.LayoutParams(0, WC, 1.0f));
            statsRow.addView(new View(context), new LinearLayout.LayoutParams(AndroidUtilities.dp(6), 1));
            statsRow.addView(createHeroStatPill(context, tr("Сеть", "Net"), netCount, pal.onPrimaryContainer, pal.onPrimaryContainer, pillBg), new LinearLayout.LayoutParams(0, WC, 1.0f));

            card.addView(statsRow, LayoutHelper.createLinear(MP, WC));
            heroContainer.addView(card, LayoutHelper.createLinear(MP, WC));
        }

        private View createHeroStatPill(Context context, String label, int value, int valCol, int lblCol, int bgCol) {
            LinearLayout pill = new LinearLayout(context);
            pill.setOrientation(LinearLayout.VERTICAL);
            pill.setGravity(Gravity.CENTER);
            pill.setBackground(createM3Shape(bgCol, 18, 18, 0));
            pill.setPadding(AndroidUtilities.dp(6), AndroidUtilities.dp(7), AndroidUtilities.dp(6), AndroidUtilities.dp(7));

            TextView valTv = new TextView(context);
            valTv.setText(String.valueOf(value));
            valTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            valTv.setTypeface(Typeface.DEFAULT_BOLD);
            valTv.setTextColor(valCol);
            pill.addView(valTv, LayoutHelper.createLinear(WC, WC));

            TextView lblTv = new TextView(context);
            lblTv.setText(label);
            lblTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10);
            lblTv.setTextColor((lblCol & 0x00FFFFFF) | 0xCC000000);
            lblTv.setSingleLine(true);
            lblTv.setEllipsize(TextUtils.TruncateAt.END);
            pill.addView(lblTv, LayoutHelper.createLinear(WC, WC));

            return pill;
        }

        private void buildTabChips(final Context context, final M3Palette pal) {
            chipsRow.removeAllViews();
            String[] labels = new String[]{
                tr("Виновники", "Culprits"),
                tr("Фризы UI", "UI Lags"),
                tr("Утечки", "Leaks"),
                tr("Сеть", "Network"),
                tr("События NC", "Observers"),
                tr("Потоки", "Threads"),
                tr("Память", "Memory")
            };
            for (int i = 0; i < labels.length; i++) {
                final int tabIdx = i;
                boolean selected = (tabIdx == activeTab);
                TextView chip = new TextView(context);
                chip.setText(labels[i]);
                chip.setAllCaps(false);
                chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
                chip.setTypeface(selected ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
                chip.setTextColor(selected ? pal.onSecondaryContainer : pal.onSurfaceVariant);
                int bg = selected ? pal.secondaryContainer : pal.surfaceContainerLow;
                int stroke = selected ? 0 : pal.outlineVariant;
                int rip = ((selected ? pal.onSecondaryContainer : pal.onSurface) & 0x00FFFFFF) | 0x20000000;
                chip.setBackground(createM3Ripple(bg, rip, 999, 999, stroke));
                chip.setPadding(AndroidUtilities.dp(15), AndroidUtilities.dp(8), AndroidUtilities.dp(15), AndroidUtilities.dp(8));
                chip.setClickable(true);
                chip.setFocusable(true);
                chip.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                        if (activeTab != tabIdx) {
                            activeTab = tabIdx;
                            buildTabChips(context, M3Palette.resolve(context));
                            rebuildCardsOnly(context, M3Palette.resolve(context));
                        }
                    }
                });
                chipsRow.addView(chip, LayoutHelper.createLinear(WC, WC, 0, 0, 8, 0));
            }
        }

        private boolean matchesSearch(String... fields) {
            if (searchQuery == null || searchQuery.isEmpty()) return true;
            for (String f : fields) {
                if (f != null && f.toLowerCase(Locale.US).contains(searchQuery)) return true;
            }
            return false;
        }

        private void rebuildCardsOnly(Context context, M3Palette pal) {
            if (cardsContainer == null) return;
            cardsContainer.removeAllViews();
            switch (activeTab) {
                case TAB_CULPRITS: renderCulpritsTab(context, pal); break;
                case TAB_LAGS: renderLagsTab(context, pal); break;
                case TAB_LEAKS: renderLeaksTab(context, pal); break;
                case TAB_NETWORK: renderNetworkTab(context, pal); break;
                case TAB_OBSERVERS: renderObserversTab(context, pal); break;
                case TAB_THREADS: renderThreadsTab(context, pal); break;
                case TAB_MEMORY: renderMemoryTab(context, pal); break;
            }
        }

        private TextView createPillButton(Context context, String label, int bg, int fg, View.OnClickListener listener) {
            TextView btn = new TextView(context);
            btn.setText(label);
            btn.setAllCaps(false);
            btn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            btn.setTypeface(Typeface.DEFAULT_BOLD);
            btn.setTextColor(fg);
            btn.setGravity(Gravity.CENTER);
            int rip = (fg & 0x00FFFFFF) | 0x28000000;
            btn.setBackground(createM3Ripple(bg, rip, 999, 999, 0));
            btn.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(10), AndroidUtilities.dp(16), AndroidUtilities.dp(10));
            btn.setClickable(true);
            btn.setFocusable(true);
            btn.setOnClickListener(listener);
            return btn;
        }

        private void addEmptyCard(Context context, M3Palette pal, String badgeText, String titleText, String subText) {
            LinearLayout card = new LinearLayout(context);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setGravity(Gravity.CENTER);
            card.setBackground(createM3Shape(pal.surfaceContainer, 24, 24, 0));
            card.setPadding(AndroidUtilities.dp(24), AndroidUtilities.dp(26), AndroidUtilities.dp(24), AndroidUtilities.dp(26));

            TextView badge = new TextView(context);
            badge.setText(badgeText);
            badge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            badge.setTypeface(Typeface.DEFAULT_BOLD);
            badge.setTextColor(pal.okFg);
            badge.setBackground(createM3Shape(pal.okBg, 999, 999, 0));
            badge.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(5), AndroidUtilities.dp(14), AndroidUtilities.dp(5));
            card.addView(badge, LayoutHelper.createLinear(WC, WC, 0, 0, 0, 10));

            TextView title = new TextView(context);
            title.setText(titleText);
            title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
            title.setTypeface(Typeface.DEFAULT_BOLD);
            title.setTextColor(pal.onSurface);
            title.setGravity(Gravity.CENTER);
            card.addView(title, LayoutHelper.createLinear(WC, WC, 0, 0, 0, 6));

            TextView sub = new TextView(context);
            sub.setText(subText);
            sub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            sub.setTextColor(pal.onSurfaceVariant);
            sub.setGravity(Gravity.CENTER);
            card.addView(sub, LayoutHelper.createLinear(WC, WC));

            cardsContainer.addView(card, LayoutHelper.createLinear(MP, WC, 0, 4, 0, 12));
        }

        private void showDetailDialog(final Context context, final M3Palette pal, final String title, final String badge, final int badgeFg, final int badgeBg, final String meta, final String bodyText) {
            AlertDialog.Builder builder = new AlertDialog.Builder(context);
            LinearLayout root = new LinearLayout(context);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setBackground(createM3Shape(pal.surfaceContainerHigh, 24, 24, 0));
            root.setPadding(AndroidUtilities.dp(20), AndroidUtilities.dp(18), AndroidUtilities.dp(20), AndroidUtilities.dp(16));

            LinearLayout header = new LinearLayout(context);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);

            TextView tTv = new TextView(context);
            tTv.setText(title);
            tTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
            tTv.setTypeface(Typeface.DEFAULT_BOLD);
            tTv.setTextColor(pal.onSurface);
            header.addView(tTv, new LinearLayout.LayoutParams(0, WC, 1.0f));

            if (badge != null && !badge.isEmpty()) {
                TextView bTv = new TextView(context);
                bTv.setText(badge);
                bTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11);
                bTv.setTypeface(Typeface.DEFAULT_BOLD);
                bTv.setTextColor(badgeFg);
                bTv.setBackground(createM3Shape(badgeBg, 999, 999, 0));
                bTv.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(4), AndroidUtilities.dp(10), AndroidUtilities.dp(4));
                header.addView(bTv, LayoutHelper.createLinear(WC, WC, 8, 0, 0, 0));
            }
            root.addView(header, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 8));

            if (meta != null && !meta.isEmpty()) {
                TextView mTv = new TextView(context);
                mTv.setText(meta);
                mTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
                mTv.setTextColor(pal.onSurfaceVariant);
                root.addView(mTv, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 12));
            }

            ScrollView sv = new ScrollView(context);
            sv.setBackground(createM3Shape(pal.surfaceContainerLow, 16, 16, pal.outlineVariant));
            sv.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(10), AndroidUtilities.dp(12), AndroidUtilities.dp(10));

            TextView codeTv = new TextView(context);
            codeTv.setText(bodyText != null ? bodyText : "");
            codeTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            codeTv.setTypeface(Typeface.MONOSPACE);
            codeTv.setTextColor(pal.onSurface);
            codeTv.setTextIsSelectable(true);
            sv.addView(codeTv, LayoutHelper.createFrame(MP, WC));

            LinearLayout.LayoutParams svLp = new LinearLayout.LayoutParams(MP, AndroidUtilities.dp(240));
            svLp.bottomMargin = AndroidUtilities.dp(14);
            root.addView(sv, svLp);

            final AlertDialog[] dlgRef = new AlertDialog[1];
            LinearLayout btnRow = new LinearLayout(context);
            btnRow.setOrientation(LinearLayout.HORIZONTAL);
            btnRow.setGravity(Gravity.END);

            TextView copyBtn = createPillButton(context, tr("Копировать", "Copy"), pal.secondaryContainer, pal.onSecondaryContainer, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    try {
                        ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
                        if (cm != null) {
                            cm.setPrimaryClip(ClipData.newPlainText("MaxTrace", title + "\n" + meta + "\n\n" + bodyText));
                            Toast.makeText(context, tr("Скопировано", "Copied"), Toast.LENGTH_SHORT).show();
                        }
                    } catch (Throwable ignored) {}
                }
            });
            btnRow.addView(copyBtn, LayoutHelper.createLinear(WC, WC, 0, 0, 8, 0));

            TextView closeBtn = createPillButton(context, tr("Закрыть", "Close"), pal.primary, pal.onPrimary, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                }
            });
            btnRow.addView(closeBtn, LayoutHelper.createLinear(WC, WC));
            root.addView(btnRow, LayoutHelper.createLinear(MP, WC));

            builder.setView(root);
            AlertDialog dlg = builder.create();
            dlgRef[0] = dlg;
            try {
                if (dlg.getWindow() != null) {
                    dlg.getWindow().setBackgroundDrawableResource(android.R.color.transparent);
                }
            } catch (Throwable ignored) {}
            showDialog(dlg);
        }

        private void renderCulpritsTab(final Context context, final M3Palette pal) {
            // Action bar pills: Share Logs / Clear
            LinearLayout actRow = new LinearLayout(context);
            actRow.setOrientation(LinearLayout.HORIZONTAL);
            TextView shareBtn = createPillButton(context, tr("Отправить логи", "Share Logs"), pal.primaryContainer, pal.onPrimaryContainer, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    Runnable cb = sOnSendLogsCb;
                    if (cb != null) { try { cb.run(); } catch (Throwable ignored) {} }
                }
            });
            actRow.addView(shareBtn, new LinearLayout.LayoutParams(0, WC, 1.0f));
            actRow.addView(new View(context), new LinearLayout.LayoutParams(AndroidUtilities.dp(8), 1));
            TextView clearBtn = createPillButton(context, tr("Очистить", "Clear"), pal.secondaryContainer, pal.onSecondaryContainer, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    Runnable cb = sOnClearAllCb;
                    if (cb != null) { try { cb.run(); } catch (Throwable ignored) {} }
                    pyCulprits = new JSONArray();
                    rebuildDashboard(context, true);
                }
            });
            actRow.addView(clearBtn, new LinearLayout.LayoutParams(0, WC, 1.0f));
            cardsContainer.addView(actRow, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 12));

            List<JSONObject> filtered = new ArrayList<JSONObject>();
            if (pyCulprits != null) {
                for (int i = 0; i < pyCulprits.length(); i++) {
                    JSONObject o = pyCulprits.optJSONObject(i);
                    if (o == null) continue;
                    if (matchesSearch(o.optString("label"), o.optString("culprit"), o.optString("reason"), o.optString("where"))) {
                        filtered.add(o);
                    }
                }
            }
            if (filtered.isEmpty()) {
                addEmptyCard(context, pal, tr("Чисто", "Clean"), tr("Виновники не найдены", "No Culprits Detected"),
                    tr("Краши, зависания и утечки памяти плагинов появятся здесь автоматически.", "Plugin crashes, UI freezes and memory leaks will appear here automatically."));
                return;
            }

            int n = Math.min(filtered.size(), 60);
            for (int i = 0; i < n; i++) {
                final JSONObject o = filtered.get(i);
                float topR = (i == 0) ? 22f : 6f;
                float botR = (i == n - 1) ? 22f : 6f;
                int botMargin = (i == n - 1) ? 10 : 3;

                final String label = o.optString("label", "Event");
                final String culprit = o.optString("culprit", "Unknown");
                final String reason = o.optString("reason", "");
                final String when = o.optString("when", "");
                final String conf = o.optString("conf", "");
                final String where = o.optString("where", "");
                String scope = o.optString("event_scope", "history");
                String level = o.optString("alert_level", "alarm");

                final boolean isCurrent = "current".equals(scope);
                final int fg = isCurrent ? ("warning".equals(level) ? pal.warnFg : pal.alarmFg) : pal.infoFg;
                final int bg = isCurrent ? ("warning".equals(level) ? pal.warnBg : pal.alarmBg) : pal.infoBg;
                final String scopeBadge = isCurrent ? tr("Текущий", "Live") : tr("История", "History");

                LinearLayout card = new LinearLayout(context);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setBackground(createM3Ripple(pal.surfaceContainer, (pal.onSurface & 0x00FFFFFF) | 0x18000000, topR, botR, 0));
                card.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(14), AndroidUtilities.dp(16), AndroidUtilities.dp(14));
                card.setClickable(true);
                card.setFocusable(true);

                LinearLayout r1 = new LinearLayout(context);
                r1.setOrientation(LinearLayout.HORIZONTAL);
                r1.setGravity(Gravity.CENTER_VERTICAL);

                TextView culpritPill = new TextView(context);
                culpritPill.setText(culprit);
                culpritPill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
                culpritPill.setTypeface(Typeface.DEFAULT_BOLD);
                culpritPill.setTextColor(fg);
                culpritPill.setBackground(createM3Shape(bg, 999, 999, 0));
                culpritPill.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(4), AndroidUtilities.dp(10), AndroidUtilities.dp(4));
                culpritPill.setSingleLine(true);
                culpritPill.setEllipsize(TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(WC, WC);
                cLp.rightMargin = AndroidUtilities.dp(8);
                r1.addView(culpritPill, cLp);

                r1.addView(new View(context), new LinearLayout.LayoutParams(0, 1, 1.0f));

                TextView scPill = new TextView(context);
                scPill.setText(scopeBadge);
                scPill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11);
                scPill.setTypeface(Typeface.DEFAULT_BOLD);
                scPill.setTextColor(fg);
                scPill.setBackground(createM3Shape(bg, 999, 999, 0));
                scPill.setPadding(AndroidUtilities.dp(9), AndroidUtilities.dp(3), AndroidUtilities.dp(9), AndroidUtilities.dp(3));
                r1.addView(scPill, LayoutHelper.createLinear(WC, WC));
                card.addView(r1, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 8));

                TextView titleTv = new TextView(context);
                titleTv.setText(label);
                titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
                titleTv.setTypeface(Typeface.DEFAULT_BOLD);
                titleTv.setTextColor(pal.onSurface);
                titleTv.setMaxLines(2);
                titleTv.setEllipsize(TextUtils.TruncateAt.END);
                card.addView(titleTv, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 4));

                if (!reason.isEmpty()) {
                    TextView reasonTv = new TextView(context);
                    reasonTv.setText(reason);
                    reasonTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
                    reasonTv.setTextColor(pal.onSurfaceVariant);
                    reasonTv.setMaxLines(2);
                    reasonTv.setEllipsize(TextUtils.TruncateAt.END);
                    card.addView(reasonTv, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 6));
                }

                TextView metaTv = new TextView(context);
                metaTv.setText(when + (conf.isEmpty() ? "" : "  •  " + conf));
                metaTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
                metaTv.setTextColor(pal.outline);
                card.addView(metaTv, LayoutHelper.createLinear(MP, WC));

                card.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                        String detail = (reason.isEmpty() ? "" : reason + "\n\n") + (where.isEmpty() ? "" : "Where: " + where);
                        showDetailDialog(context, pal, label, scopeBadge, fg, bg, culprit + "  •  " + when + "  •  " + conf, detail.trim());
                    }
                });

                cardsContainer.addView(card, LayoutHelper.createLinear(MP, WC, 0, 0, 0, botMargin));
            }
        }

        private void renderLagsTab(final Context context, final M3Palette pal) {
            List<LagRecord> list = new ArrayList<LagRecord>();
            synchronized (sLagRecords) {
                for (int i = sLagRecords.size() - 1; i >= 0; i--) {
                    LagRecord r = sLagRecords.get(i);
                    if (matchesSearch(r.culprit, r.topStack, r.fullStack)) list.add(r);
                }
            }
            if (!list.isEmpty()) {
                TextView clearBtn = createPillButton(context, tr("Очистить историю фризов", "Clear UI Lag History"), pal.secondaryContainer, pal.onSecondaryContainer, new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                        pyClearLags();
                        rebuildDashboard(context, true);
                    }
                });
                cardsContainer.addView(clearBtn, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 12));
            } else {
                addEmptyCard(context, pal, tr("Плавно", "Smooth"), tr("Зависаний UI не зафиксировано", "No UI Stalls Recorded"),
                    tr("Watchdog отслеживает блокировки главного потока дольше порога.", "Watchdog monitors main-thread stalls exceeding the threshold."));
                return;
            }

            SimpleDateFormat sdf = new SimpleDateFormat("HH:mm:ss", Locale.US);
            int n = list.size();
            for (int i = 0; i < n; i++) {
                final LagRecord r = list.get(i);
                float topR = (i == 0) ? 22f : 6f;
                float botR = (i == n - 1) ? 22f : 6f;
                final boolean severe = r.durationMs >= 1000;
                final int fg = severe ? pal.alarmFg : pal.warnFg;
                final int bg = severe ? pal.alarmBg : pal.warnBg;
                final String tStr = r.timestamp > 0 ? sdf.format(new Date(r.timestamp)) : "";

                LinearLayout card = new LinearLayout(context);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setBackground(createM3Ripple(pal.surfaceContainer, (pal.onSurface & 0x00FFFFFF) | 0x18000000, topR, botR, 0));
                card.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(14), AndroidUtilities.dp(16), AndroidUtilities.dp(14));
                card.setClickable(true);
                card.setFocusable(true);

                LinearLayout r1 = new LinearLayout(context);
                r1.setOrientation(LinearLayout.HORIZONTAL);
                r1.setGravity(Gravity.CENTER_VERTICAL);

                TextView durPill = new TextView(context);
                durPill.setText(r.durationMs + " ms");
                durPill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
                durPill.setTypeface(Typeface.DEFAULT_BOLD);
                durPill.setTextColor(fg);
                durPill.setBackground(createM3Shape(bg, 999, 999, 0));
                durPill.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(4), AndroidUtilities.dp(10), AndroidUtilities.dp(4));
                r1.addView(durPill, LayoutHelper.createLinear(WC, WC, 0, 0, 8, 0));

                TextView timeTv = new TextView(context);
                timeTv.setText(tStr);
                timeTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
                timeTv.setTextColor(pal.onSurfaceVariant);
                r1.addView(timeTv, LayoutHelper.createLinear(WC, WC));
                card.addView(r1, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 8));

                TextView culTv = new TextView(context);
                culTv.setText(r.culprit);
                culTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
                culTv.setTypeface(Typeface.DEFAULT_BOLD);
                culTv.setTextColor(pal.onSurface);
                card.addView(culTv, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 4));

                TextView topTv = new TextView(context);
                topTv.setText(r.topStack);
                topTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
                topTv.setTypeface(Typeface.MONOSPACE);
                topTv.setTextColor(pal.onSurfaceVariant);
                topTv.setMaxLines(2);
                topTv.setEllipsize(TextUtils.TruncateAt.END);
                card.addView(topTv, LayoutHelper.createLinear(MP, WC));

                card.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                        showDetailDialog(context, pal, r.culprit, r.durationMs + " ms", fg, bg, tr("Время: ", "Time: ") + tStr, r.fullStack);
                    }
                });

                cardsContainer.addView(card, LayoutHelper.createLinear(MP, WC, 0, 0, 0, (i == n - 1) ? 10 : 3));
            }
        }

        private void renderLeaksTab(final Context context, final M3Palette pal) {
            TextView gcBtn = createPillButton(context, tr("Принудительный GC", "Force Garbage Collection"), pal.primary, pal.onPrimary, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    pyForceGC();
                    Toast.makeText(context, tr("GC запущен…", "GC triggered…"), Toast.LENGTH_SHORT).show();
                    v.postDelayed(new Runnable() {
                        @Override public void run() { rebuildDashboard(context, true); }
                    }, 350);
                }
            });
            cardsContainer.addView(gcBtn, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 12));

            long now = System.currentTimeMillis();
            List<String[]> leaks = new ArrayList<String[]>();
            synchronized (sTrackedFragments) {
                for (TrackedFragment tf : sTrackedFragments) {
                    if (tf.ref.get() != null) {
                        long sec = (now - tf.destroyTime) / 1000;
                        if (sec >= 10 && matchesSearch(tf.className)) {
                            leaks.add(new String[]{tf.className, String.valueOf(sec)});
                        }
                    }
                }
            }
            if (leaks.isEmpty()) {
                addEmptyCard(context, pal, tr("Чисто", "Clean"), tr("Утечек экранов не обнаружено", "No Screen Leaks Found"),
                    tr("Удерживаемых BaseFragment старше 10 секунд нет.", "No destroyed BaseFragment instances retained >10s."));
                return;
            }
            for (int i = 0; i < leaks.size(); i++) {
                String[] lk = leaks.get(i);
                float topR = (i == 0) ? 22f : 6f;
                float botR = (i == leaks.size() - 1) ? 22f : 6f;
                LinearLayout card = new LinearLayout(context);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setBackground(createM3Shape(pal.surfaceContainer, topR, botR, 0));
                card.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(14), AndroidUtilities.dp(16), AndroidUtilities.dp(14));

                TextView clsTv = new TextView(context);
                clsTv.setText(lk[0]);
                clsTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
                clsTv.setTypeface(Typeface.DEFAULT_BOLD);
                clsTv.setTextColor(pal.onSurface);
                card.addView(clsTv, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 6));

                TextView badge = new TextView(context);
                badge.setText(tr("Удерживается ", "Retained ") + lk[1] + tr(" сек", "s"));
                badge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
                badge.setTypeface(Typeface.DEFAULT_BOLD);
                badge.setTextColor(pal.alarmFg);
                badge.setBackground(createM3Shape(pal.alarmBg, 999, 999, 0));
                badge.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(3), AndroidUtilities.dp(10), AndroidUtilities.dp(3));
                card.addView(badge, LayoutHelper.createLinear(WC, WC));

                cardsContainer.addView(card, LayoutHelper.createLinear(MP, WC, 0, 0, 0, (i == leaks.size() - 1) ? 10 : 3));
            }
        }

        private void renderNetworkTab(Context context, M3Palette pal) {
            long now = System.currentTimeMillis();
            List<Map.Entry<String, NetworkPluginStats>> list = new ArrayList<Map.Entry<String, NetworkPluginStats>>();
            for (Map.Entry<String, NetworkPluginStats> e : sNetworkStats.entrySet()) {
                if (matchesSearch(e.getKey(), e.getValue().lastRequestType)) list.add(e);
            }
            if (list.isEmpty()) {
                addEmptyCard(context, pal, tr("Тихо", "Idle"), tr("Сетевых запросов пока нет", "No Plugin Network Activity"),
                    tr("Запросы плагинов через ConnectionsManager появятся здесь.", "Plugin requests via ConnectionsManager will appear here."));
                return;
            }
            for (int i = 0; i < list.size(); i++) {
                Map.Entry<String, NetworkPluginStats> e = list.get(i);
                NetworkPluginStats st = e.getValue();
                int reqMin = 0;
                int total;
                String lastType;
                synchronized (st) {
                    total = st.totalRequests;
                    lastType = st.lastRequestType;
                    for (Long t : st.requestTimestamps) {
                        if (now - t <= 60000) reqMin++;
                    }
                }
                boolean high = reqMin >= 30;
                float topR = (i == 0) ? 22f : 6f;
                float botR = (i == list.size() - 1) ? 22f : 6f;
                LinearLayout card = new LinearLayout(context);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setBackground(createM3Shape(pal.surfaceContainer, topR, botR, 0));
                card.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(14), AndroidUtilities.dp(16), AndroidUtilities.dp(14));

                LinearLayout r1 = new LinearLayout(context);
                r1.setOrientation(LinearLayout.HORIZONTAL);
                r1.setGravity(Gravity.CENTER_VERTICAL);

                TextView pTv = new TextView(context);
                pTv.setText(e.getKey());
                pTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
                pTv.setTypeface(Typeface.DEFAULT_BOLD);
                pTv.setTextColor(pal.onSurface);
                r1.addView(pTv, new LinearLayout.LayoutParams(0, WC, 1.0f));

                TextView ratePill = new TextView(context);
                ratePill.setText(reqMin + " req/m");
                ratePill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
                ratePill.setTypeface(Typeface.DEFAULT_BOLD);
                ratePill.setTextColor(high ? pal.alarmFg : pal.infoFg);
                ratePill.setBackground(createM3Shape(high ? pal.alarmBg : pal.infoBg, 999, 999, 0));
                ratePill.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(3), AndroidUtilities.dp(10), AndroidUtilities.dp(3));
                r1.addView(ratePill, LayoutHelper.createLinear(WC, WC, 8, 0, 0, 0));
                card.addView(r1, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 6));

                TextView sub = new TextView(context);
                sub.setText(tr("Всего: ", "Total: ") + total + "  •  " + tr("Последний: ", "Last: ") + lastType);
                sub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
                sub.setTextColor(pal.onSurfaceVariant);
                card.addView(sub, LayoutHelper.createLinear(MP, WC));

                cardsContainer.addView(card, LayoutHelper.createLinear(MP, WC, 0, 0, 0, (i == list.size() - 1) ? 10 : 3));
            }
        }

        private void renderObserversTab(Context context, M3Palette pal) {
            List<Map.Entry<String, ConcurrentHashMap<String, Integer>>> list = new ArrayList<Map.Entry<String, ConcurrentHashMap<String, Integer>>>();
            for (Map.Entry<String, ConcurrentHashMap<String, Integer>> e : sPluginObserverDetails.entrySet()) {
                if (matchesSearch(e.getKey())) list.add(e);
            }
            if (list.isEmpty()) {
                addEmptyCard(context, pal, tr("Пусто", "Empty"), tr("Подписчиков NotificationCenter нет", "No NC Observers Tracked"),
                    tr("Подписки плагинов на события NotificationCenter появятся здесь.", "Plugin NotificationCenter subscriptions will appear here."));
                return;
            }
            for (int i = 0; i < list.size(); i++) {
                Map.Entry<String, ConcurrentHashMap<String, Integer>> e = list.get(i);
                int total = 0;
                StringBuilder sb = new StringBuilder();
                for (Map.Entry<String, Integer> ev : e.getValue().entrySet()) {
                    if (ev.getValue() > 0) {
                        total += ev.getValue();
                        if (sb.length() > 0) sb.append("  •  ");
                        sb.append(ev.getKey()).append(": ").append(ev.getValue());
                    }
                }
                float topR = (i == 0) ? 22f : 6f;
                float botR = (i == list.size() - 1) ? 22f : 6f;
                LinearLayout card = new LinearLayout(context);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setBackground(createM3Shape(pal.surfaceContainer, topR, botR, 0));
                card.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(14), AndroidUtilities.dp(16), AndroidUtilities.dp(14));

                LinearLayout r1 = new LinearLayout(context);
                r1.setOrientation(LinearLayout.HORIZONTAL);
                r1.setGravity(Gravity.CENTER_VERTICAL);
                TextView pTv = new TextView(context);
                pTv.setText(e.getKey());
                pTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
                pTv.setTypeface(Typeface.DEFAULT_BOLD);
                pTv.setTextColor(pal.onSurface);
                r1.addView(pTv, new LinearLayout.LayoutParams(0, WC, 1.0f));

                TextView cnt = new TextView(context);
                cnt.setText(String.valueOf(total));
                cnt.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
                cnt.setTypeface(Typeface.DEFAULT_BOLD);
                cnt.setTextColor(pal.infoFg);
                cnt.setBackground(createM3Shape(pal.infoBg, 999, 999, 0));
                cnt.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(3), AndroidUtilities.dp(10), AndroidUtilities.dp(3));
                r1.addView(cnt, LayoutHelper.createLinear(WC, WC));
                card.addView(r1, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 6));

                TextView evTv = new TextView(context);
                evTv.setText(sb.toString());
                evTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
                evTv.setTextColor(pal.onSurfaceVariant);
                card.addView(evTv, LayoutHelper.createLinear(MP, WC));

                cardsContainer.addView(card, LayoutHelper.createLinear(MP, WC, 0, 0, 0, (i == list.size() - 1) ? 10 : 3));
            }
        }

        private void renderThreadsTab(Context context, M3Palette pal) {
            List<Map.Entry<Long, String>> list = new ArrayList<Map.Entry<Long, String>>();
            for (Map.Entry<Long, String> e : sThreadOwners.entrySet()) {
                if (matchesSearch(String.valueOf(e.getKey()), e.getValue())) list.add(e);
            }
            if (list.isEmpty()) {
                addEmptyCard(context, pal, tr("Пусто", "Empty"), tr("Потоков плагинов не найдено", "No Plugin Threads Tracked"),
                    tr("Фоновые потоки, созданные плагинами, отображаются здесь.", "Background threads spawned by plugins will appear here."));
                return;
            }
            int n = Math.min(list.size(), 80);
            for (int i = 0; i < n; i++) {
                Map.Entry<Long, String> e = list.get(i);
                float topR = (i == 0) ? 22f : 6f;
                float botR = (i == n - 1) ? 22f : 6f;
                LinearLayout card = new LinearLayout(context);
                card.setOrientation(LinearLayout.HORIZONTAL);
                card.setGravity(Gravity.CENTER_VERTICAL);
                card.setBackground(createM3Shape(pal.surfaceContainer, topR, botR, 0));
                card.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(12), AndroidUtilities.dp(16), AndroidUtilities.dp(12));

                TextView tid = new TextView(context);
                tid.setText("#" + e.getKey());
                tid.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
                tid.setTypeface(Typeface.MONOSPACE);
                tid.setTextColor(pal.infoFg);
                tid.setBackground(createM3Shape(pal.infoBg, 999, 999, 0));
                tid.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(3), AndroidUtilities.dp(10), AndroidUtilities.dp(3));
                card.addView(tid, LayoutHelper.createLinear(WC, WC, 0, 0, 10, 0));

                TextView owner = new TextView(context);
                owner.setText(e.getValue());
                owner.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
                owner.setTypeface(Typeface.DEFAULT_BOLD);
                owner.setTextColor(pal.onSurface);
                card.addView(owner, new LinearLayout.LayoutParams(0, WC, 1.0f));

                cardsContainer.addView(card, LayoutHelper.createLinear(MP, WC, 0, 0, 0, (i == n - 1) ? 10 : 3));
            }
        }

        private void renderMemoryTab(Context context, M3Palette pal) {
            Runtime rt = Runtime.getRuntime();
            double javaUsedMb = (rt.totalMemory() - rt.freeMemory()) / 1048576.0;
            double javaMaxMb = rt.maxMemory() / 1048576.0;
            double nativeHeapMb = Debug.getNativeHeapAllocatedSize() / 1048576.0;

            LinearLayout heapCard = new LinearLayout(context);
            heapCard.setOrientation(LinearLayout.VERTICAL);
            heapCard.setBackground(createM3Shape(pal.surfaceContainer, 24, 24, 0));
            heapCard.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(14), AndroidUtilities.dp(16), AndroidUtilities.dp(14));

            TextView hTitle = new TextView(context);
            hTitle.setText(tr("Живая память JVM / Native", "Live JVM & Native Heap"));
            hTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            hTitle.setTypeface(Typeface.DEFAULT_BOLD);
            hTitle.setTextColor(pal.onSurface);
            heapCard.addView(hTitle, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 8));

            TextView hSub = new TextView(context);
            hSub.setText(String.format(Locale.US, "Java Heap: %.1f / %.0f MB\nNative Heap: %.1f MB", javaUsedMb, javaMaxMb, nativeHeapMb));
            hSub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            hSub.setTextColor(pal.onSurfaceVariant);
            hSub.setLineSpacing(AndroidUtilities.dp(3), 1.0f);
            heapCard.addView(hSub, LayoutHelper.createLinear(MP, WC));
            cardsContainer.addView(heapCard, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 12));

            if (pyMemory != null) {
                JSONArray tops = pyMemory.optJSONArray("top");
                if (tops != null && tops.length() > 0) {
                    int n = tops.length();
                    for (int i = 0; i < n; i++) {
                        JSONObject item = tops.optJSONObject(i);
                        if (item == null) continue;
                        String name = item.optString("name", "?");
                        double mb = item.optDouble("mb", 0.0);
                        if (!matchesSearch(name)) continue;
                        float topR = (i == 0) ? 22f : 6f;
                        float botR = (i == n - 1) ? 22f : 6f;

                        LinearLayout row = new LinearLayout(context);
                        row.setOrientation(LinearLayout.HORIZONTAL);
                        row.setGravity(Gravity.CENTER_VERTICAL);
                        row.setBackground(createM3Shape(pal.surfaceContainer, topR, botR, 0));
                        row.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(12), AndroidUtilities.dp(16), AndroidUtilities.dp(12));

                        TextView nTv = new TextView(context);
                        nTv.setText("#" + (i + 1) + "  " + name);
                        nTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
                        nTv.setTypeface(Typeface.DEFAULT_BOLD);
                        nTv.setTextColor(pal.onSurface);
                        row.addView(nTv, new LinearLayout.LayoutParams(0, WC, 1.0f));

                        TextView mTv = new TextView(context);
                        mTv.setText(String.format(Locale.US, "%.2f MB", mb));
                        mTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
                        mTv.setTypeface(Typeface.DEFAULT_BOLD);
                        mTv.setTextColor(mb >= 20.0 ? pal.alarmFg : pal.infoFg);
                        mTv.setBackground(createM3Shape(mb >= 20.0 ? pal.alarmBg : pal.infoBg, 999, 999, 0));
                        mTv.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(3), AndroidUtilities.dp(10), AndroidUtilities.dp(3));
                        row.addView(mTv, LayoutHelper.createLinear(WC, WC));

                        cardsContainer.addView(row, LayoutHelper.createLinear(MP, WC, 0, 0, 0, (i == n - 1) ? 10 : 3));
                    }
                }
            }
        }
    }
}
