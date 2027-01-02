package com.exteraplugins.MaxTrace;

import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.res.Configuration;
import android.os.Debug;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import android.view.Choreographer;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.LaunchActivity;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

public class Main {
    public static final String TAG = "MaxTrace";
    public static final String VERSION = "1.2.13";
    public static final int VERSION_CODE = 23;

    // Config flags
    public static volatile boolean sTrackScreens = true;
    public static volatile boolean sTrackLags = true;
    public static volatile boolean sTrackCpu = true;
    public static volatile boolean sTrackFps = true;
    public static volatile int sLagThresholdMs = 250;
    private static volatile boolean sInitialized = false;
    private static volatile boolean sForeground = true;

    private static final CopyOnWriteArrayList<XC_MethodHook.Unhook> sHooks = new CopyOnWriteArrayList<XC_MethodHook.Unhook>();
    private static ComponentCallbacks2 sCompCallbacks = null;
    private static Context sAppContext = null;

    // Main looper & Watchdog/Sampler
    private static Handler sMainHandler = null;
    private static Thread sMainThread = null;
    private static SamplerThread sSamplerThread = null;
    private static long sCachedClkTck = 0L;

    // Choreographer FPS / Jank tracking (perf_profiler telemetry, no overlay)
    private static boolean sFrameCallbackActive = false;
    private static long sLastFrameNanos = 0L;
    private static long sFpsWindowStartNanos = 0L;
    private static int sFpsWindowFrames = 0;
    public static volatile int sCurrentFps = 0;
    public static final AtomicInteger sTotalFrames = new AtomicInteger(0);
    public static final AtomicInteger sJankFrames = new AtomicInteger(0);
    public static final AtomicInteger sBigJankFrames = new AtomicInteger(0);
    public static volatile float sMaxFrameMs = 0f;

    // Persistent + Live Diagnostic Records
    public static final List<TrackedFragment> sTrackedFragments = Collections.synchronizedList(new ArrayList<TrackedFragment>());
    public static final List<LagRecord> sLagRecords = Collections.synchronizedList(new ArrayList<LagRecord>());
    public static final List<CrashRecord> sCrashRecords = Collections.synchronizedList(new ArrayList<CrashRecord>());
    public static final List<MemoryPressureRecord> sMemoryPressureRecords = Collections.synchronizedList(new ArrayList<MemoryPressureRecord>());
    public static final List<IncidentRecord> sIncidents = Collections.synchronizedList(new ArrayList<IncidentRecord>());

    private static final int MAX_LAG_RECORDS = 80;
    private static final int MAX_CRASH_RECORDS = 60;
    private static final int MAX_MEM_RECORDS = 40;
    private static final int MAX_INCIDENTS = 160;

    // Aggregated Leaderboard Stats (merged from perf_profiler + MaxTrace)
    public static final Object STATS_LOCK = new Object();
    public static final Map<String, StallStat> sStallStats = new HashMap<String, StallStat>();
    public static final Map<String, BgThreadStat> sBgThreadStats = new HashMap<String, BgThreadStat>();
    public static final Map<Integer, Long> sPrevThreadTicks = new HashMap<Integer, Long>();
    public static final Map<String, PluginExecStat> sPluginExecStats = new ConcurrentHashMap<String, PluginExecStat>();
    private static long sLastBgSampleMs = 0L;
    private static long sLastHealthPollMs = 0L;
    private static long sLastPersistFlushMs = 0L;
    private static volatile boolean sStoreDirty = false;
    private static final Set<String> sReportedPluginErrors = Collections.synchronizedSet(new HashSet<String>());
    private static final Map<String, Long> sLastFloodAlertMs = new ConcurrentHashMap<String, Long>();

    // UEH chaining
    private static Thread.UncaughtExceptionHandler sPreviousUEH = null;
    private static Thread.UncaughtExceptionHandler sOurUEH = null;

    // NotificationCenter Observers Details
    private static final Map<Integer, String> sEventNames = new ConcurrentHashMap<Integer, String>();
    public static final ConcurrentHashMap<String, ConcurrentHashMap<String, Integer>> sPluginObserverDetails = new ConcurrentHashMap<String, ConcurrentHashMap<String, Integer>>();
    public static final ConcurrentHashMap<String, Integer> sObserverCounts = new ConcurrentHashMap<String, Integer>();
    private static final Map<Object, String> sObserverOwners = Collections.synchronizedMap(new java.util.WeakHashMap<Object, String>());
    private static final Map<String, Long> sLastNcAlertMs = new ConcurrentHashMap<String, Long>();

    // ConnectionsManager Network Stats
    public static class NetworkPluginStats {
        public int totalRequests = 0;
        public final List<Long> requestTimestamps = new ArrayList<Long>();
        public String lastRequestType = "none";
        public long lastRequestTime = 0;
    }
    public static final Map<String, NetworkPluginStats> sNetworkStats = new ConcurrentHashMap<String, NetworkPluginStats>();

    // Dashboard Callbacks & Payload
    private static volatile String sDashboardPayloadJson = null;
    private static volatile boolean sDashboardIsRu = true;
    private static volatile Runnable sOnRefreshCb = null;
    private static volatile Runnable sOnSendLogsCb = null;
    private static volatile Runnable sOnClearAllCb = null;

    // Track execution frames for PluginsWatchdog hook
    private static final class ExecFrame {
        final String pluginId;
        final long startMs;
        ExecFrame(String pluginId, long startMs) {
            this.pluginId = pluginId;
            this.startMs = startMs;
        }
    }
    private static final ThreadLocal<Deque<ExecFrame>> sExecStack = new ThreadLocal<Deque<ExecFrame>>() {
        @Override
        protected Deque<ExecFrame> initialValue() {
            return new ArrayDeque<ExecFrame>(4);
        }
    };

    // ------------------------------------------------------------------
    // Data Models
    // ------------------------------------------------------------------

    public static class PluginExecStat {
        public final String pluginId;
        public int calls = 0;
        public long totalMs = 0;
        public long maxMs = 0;
        public int slowCalls = 0;
        public PluginExecStat(String pluginId) { this.pluginId = pluginId; }
    }

    public static class TrackedFragment {
        public final WeakReference<Object> ref;
        public final String className;
        public final String culprit;
        public final long destroyTime;

        public TrackedFragment(Object fragment, String culprit) {
            this.ref = new WeakReference<Object>(fragment);
            this.className = fragment.getClass().getName();
            this.culprit = culprit;
            this.destroyTime = System.currentTimeMillis();
        }
    }

    public static class LagRecord {
        public final long timestamp;
        public final long durationMs;
        public final String culprit;
        public final String topStack;
        public final String fullStack;
        public final String sessionId;

        public LagRecord(long timestamp, long durationMs, String culprit, String topStack, String fullStack, String sessionId) {
            this.timestamp = timestamp;
            this.durationMs = durationMs;
            this.culprit = culprit;
            this.topStack = topStack;
            this.fullStack = fullStack;
            this.sessionId = sessionId != null ? sessionId : MaxTraceStore.SESSION_ID;
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("timestamp", timestamp);
                o.put("durationMs", durationMs);
                o.put("culprit", culprit);
                o.put("topStack", topStack);
                o.put("fullStack", fullStack);
                o.put("sessionId", sessionId);
            } catch (Throwable ignored) {}
            return o;
        }

        public static LagRecord fromJson(JSONObject o) {
            if (o == null) return null;
            return new LagRecord(
                    o.optLong("timestamp", 0),
                    o.optLong("durationMs", 0),
                    o.optString("culprit", "Unknown"),
                    o.optString("topStack", ""),
                    o.optString("fullStack", ""),
                    o.optString("sessionId", "")
            );
        }
    }

    public static class StallStat {
        public final String key;
        public String culprit;
        public int count;
        public long maxMs;
        public long totalMs;
        public String lastStack;
        public long lastAtMs;

        public StallStat(String key, String culprit) {
            this.key = key;
            this.culprit = culprit;
        }
    }

    public static class BgThreadStat {
        public final String key;
        public String threadName;
        public String culprit;
        public int spikes;
        public long totalCpuMs;
        public int peakCpuPct;
        public String lastStack;
        public long lastAtMs;

        public BgThreadStat(String key, String threadName, String culprit) {
            this.key = key;
            this.threadName = threadName;
            this.culprit = culprit;
        }
    }

    public static class CrashRecord {
        public final long timestamp;
        public final String threadName;
        public final String culprit;
        public final String exceptionClass;
        public final String message;
        public final String stackTrace;
        public final String breadcrumbs;
        public final String sessionId;

        public CrashRecord(long timestamp, String threadName, String culprit, String exceptionClass,
                           String message, String stackTrace, String breadcrumbs, String sessionId) {
            this.timestamp = timestamp;
            this.threadName = threadName;
            this.culprit = culprit;
            this.exceptionClass = exceptionClass;
            this.message = message;
            this.stackTrace = stackTrace;
            this.breadcrumbs = breadcrumbs != null ? breadcrumbs : "";
            this.sessionId = sessionId != null ? sessionId : MaxTraceStore.SESSION_ID;
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("timestamp", timestamp);
                o.put("threadName", threadName);
                o.put("culprit", culprit);
                o.put("exceptionClass", exceptionClass);
                o.put("message", message);
                o.put("stackTrace", stackTrace);
                o.put("breadcrumbs", breadcrumbs);
                o.put("sessionId", sessionId);
            } catch (Throwable ignored) {}
            return o;
        }

        public static CrashRecord fromJson(JSONObject o) {
            if (o == null) return null;
            return new CrashRecord(
                    o.optLong("timestamp", 0),
                    o.optString("threadName", "unknown"),
                    o.optString("culprit", "Unknown"),
                    o.optString("exceptionClass", "Exception"),
                    o.optString("message", ""),
                    o.optString("stackTrace", ""),
                    o.optString("breadcrumbs", ""),
                    o.optString("sessionId", "")
            );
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

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("timestamp", timestamp);
                o.put("level", level);
                o.put("javaUsedBytes", javaUsedBytes);
                o.put("javaMaxBytes", javaMaxBytes);
                o.put("nativeHeapAllocatedBytes", nativeHeapAllocatedBytes);
                o.put("levelName", levelName);
            } catch (Throwable ignored) {}
            return o;
        }

        public static MemoryPressureRecord fromJson(JSONObject o) {
            if (o == null) return null;
            return new MemoryPressureRecord(
                    o.optLong("timestamp", 0),
                    o.optInt("level", 0),
                    o.optLong("javaUsedBytes", 0),
                    o.optLong("javaMaxBytes", 0),
                    o.optLong("nativeHeapAllocatedBytes", 0),
                    o.optString("levelName", "TRIM")
            );
        }
    }

    /**
     * Unified incident record across ALL categories: crash, lag, cpu, leak, network, hook_err.
     * Persisted reliably across crashes and restarts.
     */
    public static class IncidentRecord {
        public final long timestamp;
        public final String category; // crash, lag, cpu, leak, network, err
        public final String severity; // critical, high, warn
        public final String culprit;
        public final String title;
        public final String reason;
        public final String advice;
        public final String where;
        public final String details;
        public final String sessionId;

        public IncidentRecord(long timestamp, String category, String severity, String culprit,
                              String title, String reason, String advice, String where, String details, String sessionId) {
            this.timestamp = timestamp;
            this.category = category;
            this.severity = severity;
            this.culprit = culprit;
            this.title = title;
            this.reason = reason;
            this.advice = advice != null ? advice : "";
            this.where = where != null ? where : "";
            this.details = details != null ? details : "";
            this.sessionId = sessionId != null ? sessionId : MaxTraceStore.SESSION_ID;
        }

        public boolean isCurrentSession() {
            return MaxTraceStore.SESSION_ID.equals(sessionId);
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("ts", timestamp);
                o.put("cat", category);
                o.put("sev", severity);
                o.put("culprit", culprit);
                o.put("title", title);
                o.put("reason", reason);
                o.put("advice", advice);
                o.put("where", where);
                o.put("details", details);
                o.put("sessionId", sessionId);
            } catch (Throwable ignored) {}
            return o;
        }

        public static IncidentRecord fromJson(JSONObject o) {
            if (o == null) return null;
            return new IncidentRecord(
                    o.optLong("ts", 0),
                    o.optString("cat", "err"),
                    o.optString("sev", "warn"),
                    o.optString("culprit", "Unknown"),
                    o.optString("title", "Incident"),
                    o.optString("reason", ""),
                    o.optString("advice", ""),
                    o.optString("where", ""),
                    o.optString("details", ""),
                    o.optString("sessionId", "")
            );
        }
    }

    // ------------------------------------------------------------------
    // Choreographer FPS / Jank Callback (integrated from perf_profiler)
    // ------------------------------------------------------------------

    private static final Choreographer.FrameCallback sFrameCallback = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            if (!sFrameCallbackActive || !sInitialized || !sTrackFps || !sForeground) {
                sFrameCallbackActive = false;
                return;
            }
            if (sLastFrameNanos != 0L) {
                long deltaNs = frameTimeNanos - sLastFrameNanos;
                float deltaMs = deltaNs / 1_000_000f;
                sTotalFrames.incrementAndGet();
                if (deltaMs > 24f) {
                    sJankFrames.incrementAndGet();
                }
                if (deltaMs > 100f) {
                    sBigJankFrames.incrementAndGet();
                }
                if (deltaMs > sMaxFrameMs) {
                    sMaxFrameMs = deltaMs;
                }
                // Check if plugin actively executing during a severe frame drop (>= 180ms)
                if (deltaMs >= 180f) {
                    String activePid = PluginAttribution.getExecutingPluginId(sMainThread);
                    if (activePid != null) {
                        String culprit = PluginAttribution.prettyPlugin(activePid);
                        long now = System.currentTimeMillis();
                        addIncident(new IncidentRecord(
                                now, "lag", "warn", culprit,
                                String.format(Locale.US, "Пропуск кадра (%.0f мс)", deltaMs),
                                "Во время отрисовки UI-кадра выполнялся код плагина " + culprit + ", что вызвало падение FPS и рывок интерфейса.",
                                "Уберите тяжёлые синхронные вычисления или Xposed render-хуки с главного потока.",
                                "Choreographer.doFrame",
                                String.format(Locale.US, "frame=%.1fms fps=%d jank=%d", deltaMs, sCurrentFps, sJankFrames.get()),
                                MaxTraceStore.SESSION_ID
                        ), false);
                    }
                }
            }
            sLastFrameNanos = frameTimeNanos;
            if (sFpsWindowStartNanos == 0L) {
                sFpsWindowStartNanos = frameTimeNanos;
            }
            sFpsWindowFrames++;
            long windowNs = frameTimeNanos - sFpsWindowStartNanos;
            if (windowNs >= 1_000_000_000L) {
                sCurrentFps = (int) Math.round((sFpsWindowFrames * 1_000_000_000.0) / windowNs);
                sFpsWindowFrames = 0;
                sFpsWindowStartNanos = frameTimeNanos;
            }
            try {
                Choreographer.getInstance().postFrameCallback(this);
            } catch (Throwable t) {
                sFrameCallbackActive = false;
            }
        }
    };

    private static void startFrameMonitor() {
        ensureMainLooper();
        sMainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (sFrameCallbackActive || !sInitialized || !sTrackFps || !sForeground) return;
                sFrameCallbackActive = true;
                sLastFrameNanos = 0L;
                sFpsWindowStartNanos = 0L;
                sFpsWindowFrames = 0;
                try {
                    Choreographer.getInstance().postFrameCallback(sFrameCallback);
                } catch (Throwable t) {
                    sFrameCallbackActive = false;
                }
            }
        });
    }

    private static void stopFrameMonitor() {
        sFrameCallbackActive = false;
        if (sMainHandler != null) {
            sMainHandler.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        Choreographer.getInstance().removeFrameCallback(sFrameCallback);
                    } catch (Throwable ignored) {}
                }
            });
        }
    }

    // ------------------------------------------------------------------
    // Unified Main-Thread Stall Sampler + Background CPU Sampler + Health Poll
    // ------------------------------------------------------------------

    private static volatile long sTickPostedUptimeMs = 0L;
    private static volatile boolean sTickPending = false;
    private static volatile long sLastRecordedStallTickMs = 0L;

    private static final Runnable sUiTickRunnable = new Runnable() {
        @Override
        public void run() {
            sTickPending = false;
        }
    };

    private static class SamplerThread extends Thread {
        private volatile boolean running = true;

        public SamplerThread() {
            super("MaxTrace-Sampler");
            setDaemon(true);
        }

        public void stopSampler() {
            running = false;
            interrupt();
        }

        @Override
        public void run() {
            while (running && sInitialized) {
                try {
                    boolean fg = sForeground;
                    if (fg && sTrackLags && !sTickPending) {
                        sTickPostedUptimeMs = SystemClock.uptimeMillis();
                        sTickPending = true;
                        sMainHandler.post(sUiTickRunnable);
                    }

                    Thread.sleep(fg ? 150L : 3000L);
                    if (!running || !sInitialized) break;

                    long nowUptime = SystemClock.uptimeMillis();
                    if (fg && sTrackLags && sTickPending) {
                        long postedAt = sTickPostedUptimeMs;
                        long stallMs = nowUptime - postedAt;
                        long threshold = Math.max(150L, sLagThresholdMs);
                        if (postedAt > 0L && stallMs >= threshold && postedAt != sLastRecordedStallTickMs) {
                            sLastRecordedStallTickMs = postedAt;
                            captureUiStall(stallMs);
                        }
                    }

                    if (sTrackCpu && (sLastBgSampleMs == 0L || nowUptime - sLastBgSampleMs >= (fg ? 2000L : 5000L))) {
                        sampleBackgroundCpu(nowUptime);
                    }

                    if (sLastHealthPollMs == 0L || nowUptime - sLastHealthPollMs >= 3000L) {
                        sLastHealthPollMs = nowUptime;
                        ensureUncaughtExceptionHandler();
                        pollPluginControllerErrors();
                        checkFragmentLeaksForPersistence();
                    }

                    if (sStoreDirty && (nowUptime - sLastPersistFlushMs >= 1500L)) {
                        sLastPersistFlushMs = nowUptime;
                        persistDirtyAsync();
                    }
                } catch (InterruptedException ie) {
                    if (!running) break;
                } catch (Throwable t) {
                    Log.w(TAG, "Sampler tick err: " + t.getMessage());
                }
            }
        }
    }

    private static void captureUiStall(long initialWaitMs) {
        Thread mt = sMainThread;
        if (mt == null) return;
        StackTraceElement[] trace;
        try {
            trace = mt.getStackTrace();
        } catch (Throwable t) {
            return;
        }
        if (trace == null || trace.length == 0) return;

        long startWall = System.currentTimeMillis();
        String culprit = PluginAttribution.detectCulprit(mt, trace);
        String topFrame = formatTopFrame(trace);
        StringBuilder sb = new StringBuilder();
        int maxLines = Math.min(trace.length, 24);
        for (int i = 0; i < maxLines; i++) {
            if (i > 0) sb.append('\n');
            StackTraceElement el = trace[i];
            sb.append("at ").append(el.getClassName()).append('.').append(el.getMethodName())
                    .append('(').append(el.getFileName()).append(':').append(el.getLineNumber()).append(')');
        }
        String fullStack = sb.toString();

        // Wait up to 3.5s more to measure real full duration while tick stays pending
        long totalMs = initialWaitMs;
        int extraLoops = 0;
        while (sTickPending && sInitialized && extraLoops < 35) {
            try {
                Thread.sleep(100L);
            } catch (InterruptedException ignored) {
                break;
            }
            totalMs = SystemClock.uptimeMillis() - sTickPostedUptimeMs;
            extraLoops++;
        }

        // Group key (perf_profiler style)
        String groupKey = PluginAttribution.shortClassName(trace[0].getClassName()) + "." + trace[0].getMethodName() + ":" + trace[0].getLineNumber();
        for (StackTraceElement el : trace) {
            String cls = el.getClassName();
            if (PluginAttribution.isLikelyPluginClass(cls) || cls.startsWith("LSPHooker_")) {
                groupKey = PluginAttribution.shortClassName(cls) + "." + el.getMethodName() + ":" + el.getLineNumber();
                break;
            }
        }
        String statKey = groupKey + " -> " + culprit;

        synchronized (STATS_LOCK) {
            StallStat st = sStallStats.get(statKey);
            if (st == null) {
                if (sStallStats.size() >= 64) {
                    evictOldestStallLocked();
                }
                st = new StallStat(statKey, culprit);
                sStallStats.put(statKey, st);
            }
            st.count++;
            st.totalMs += totalMs;
            if (totalMs > st.maxMs) {
                st.maxMs = totalMs;
                st.lastStack = fullStack;
            } else if (st.lastStack == null) {
                st.lastStack = fullStack;
            }
            st.lastAtMs = startWall;
        }

        addLagRecord(new LagRecord(startWall, totalMs, culprit, topFrame, fullStack, MaxTraceStore.SESSION_ID));
        String sev = totalMs >= 1000 ? "critical" : (totalMs >= 500 ? "high" : "warn");
        addIncident(new IncidentRecord(
                startWall, "lag", sev, culprit,
                "Зависание UI-потока (" + totalMs + " мс)",
                "Главный поток интерфейса был заблокирован на " + totalMs + " мс в: " + topFrame + ". При задержках >16мс интерфейс дёргается, >5000мс грозит ANR.",
                "Вынесите I/O, сетевые запросы или тяжёлые вычисления из главного потока в фоновый поток/очередь.",
                topFrame,
                fullStack,
                MaxTraceStore.SESSION_ID
        ), totalMs >= 1200);
        Log.w(TAG, "UI Stall: " + totalMs + "ms culprit=" + culprit + " at " + topFrame);
    }

    private static void evictOldestStallLocked() {
        String oldestKey = null;
        long oldestTime = Long.MAX_VALUE;
        for (Map.Entry<String, StallStat> e : sStallStats.entrySet()) {
            if (e.getValue().lastAtMs < oldestTime) {
                oldestTime = e.getValue().lastAtMs;
                oldestKey = e.getKey();
            }
        }
        if (oldestKey != null) sStallStats.remove(oldestKey);
    }

    private static String formatTopFrame(StackTraceElement[] stack) {
        if (stack == null || stack.length == 0) return "unknown";
        for (StackTraceElement el : stack) {
            String cls = el.getClassName();
            if (cls != null && !cls.startsWith("com.exteraplugins.MaxTrace")) {
                return PluginAttribution.shortClassName(cls) + "." + el.getMethodName() + ":" + el.getLineNumber();
            }
        }
        return stack[0].toString();
    }

    // ------------------------------------------------------------------
    // Background CPU / Battery Drain Monitor (/proc/self/task/*/stat)
    // ------------------------------------------------------------------

    private static long getClkTck() {
        long tck = sCachedClkTck;
        if (tck > 0L) return tck;
        try {
            tck = Os.sysconf(OsConstants._SC_CLK_TCK);
        } catch (Throwable ignored) {
            tck = 0L;
        }
        if (tck <= 0L) tck = 100L;
        sCachedClkTck = tck;
        return tck;
    }

    private static String readFirstLine(File f) {
        BufferedReader br = null;
        try {
            br = new BufferedReader(new FileReader(f), 256);
            return br.readLine();
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (br != null) {
                try { br.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static void sampleBackgroundCpu(long nowUptimeMs) {
        long prevTime = sLastBgSampleMs;
        sLastBgSampleMs = nowUptimeMs;
        long elapsedMs = prevTime > 0L ? (nowUptimeMs - prevTime) : 0L;

        File taskDir = new File("/proc/self/task");
        File[] tasks = taskDir.listFiles();
        if (tasks == null) return;

        int mainTid = Process.myPid();
        int selfTid = Process.myTid();

        HashMap<Integer, Long> prevSnap;
        synchronized (STATS_LOCK) {
            prevSnap = new HashMap<Integer, Long>(sPrevThreadTicks);
        }
        long clkTck = getClkTck();
        HashMap<Integer, Long> curTicks = new HashMap<Integer, Long>(tasks.length);
        ArrayList<String> hotComms = null;
        ArrayList<Integer> hotTids = null;
        ArrayList<Integer> hotPcts = null;
        ArrayList<Long> hotCpuMs = null;

        for (File td : tasks) {
            int tid;
            try {
                tid = Integer.parseInt(td.getName());
            } catch (Throwable ignored) {
                continue;
            }
            if (tid == mainTid || tid == selfTid) continue;

            String line = readFirstLine(new File(td, "stat"));
            if (line == null) continue;
            int lp = line.indexOf('(');
            int rp = line.lastIndexOf(')');
            if (lp < 0 || rp <= lp || rp + 2 >= line.length()) continue;
            String comm = line.substring(lp + 1, rp);
            String[] fields = line.substring(rp + 2).split(" ");
            if (fields.length <= 12) continue;

            long ticks;
            try {
                ticks = Long.parseLong(fields[11]) + Long.parseLong(fields[12]);
            } catch (Throwable ignored) {
                continue;
            }
            curTicks.put(tid, ticks);

            if (elapsedMs >= 500L) {
                Long prev = prevSnap.get(tid);
                if (prev != null) {
                    long deltaTicks = ticks - prev;
                    long cpuMs = (deltaTicks * 1000L) / clkTck;
                    int pct = (int) Math.min(100L, (cpuMs * 100L) / elapsedMs);
                    if (pct >= 12 && cpuMs >= 180L) {
                        if (hotComms == null) {
                            hotComms = new ArrayList<String>();
                            hotTids = new ArrayList<Integer>();
                            hotPcts = new ArrayList<Integer>();
                            hotCpuMs = new ArrayList<Long>();
                        }
                        hotComms.add(comm);
                        hotTids.add(tid);
                        hotPcts.add(pct);
                        hotCpuMs.add(cpuMs);
                    }
                }
            }
        }

        synchronized (STATS_LOCK) {
            sPrevThreadTicks.clear();
            sPrevThreadTicks.putAll(curTicks);
        }

        if (hotComms == null || hotComms.isEmpty()) return;

        long nowWall = System.currentTimeMillis();
        for (int i = 0; i < hotComms.size(); i++) {
            String tName = hotComms.get(i);
            int pct = hotPcts.get(i);
            long cpuMs = hotCpuMs.get(i);
            if (tName.startsWith("MaxTrace-")) continue;

            String[] info = captureThreadStackAndOwnerByName(tName);
            String stack = info != null ? info[0] : "";
            String owner = info != null && info[1] != null && !info[1].isEmpty() ? info[1] : ("Thread: " + tName);
            if (isNoisyCpuSample(owner, stack, pct)) continue;
            String statKey = tName + "|" + owner;

            synchronized (STATS_LOCK) {
                BgThreadStat st = sBgThreadStats.get(statKey);
                if (st == null) {
                    if (sBgThreadStats.size() >= 64) {
                        evictOldestBgLocked();
                    }
                    st = new BgThreadStat(statKey, tName, owner);
                    sBgThreadStats.put(statKey, st);
                }
                st.spikes++;
                st.totalCpuMs += cpuMs;
                if (pct > st.peakCpuPct) st.peakCpuPct = pct;
                if (stack != null && !stack.isEmpty()) st.lastStack = stack;
                st.lastAtMs = nowWall;
            }
            sStoreDirty = true;

            if (pct >= 35 && PluginAttribution.isPluginCulprit(owner)) {
                addIncident(new IncidentRecord(
                        nowWall, "cpu", pct >= 70 ? "high" : "warn", owner,
                        "Высокая нагрузка CPU в фоне (" + pct + "%)",
                        "Фоновый поток '" + tName + "' нагрузил процессор (" + pct + "% ядра, +" + cpuMs + " мс CPU), что нагревает устройство и садит батарею.",
                        "Проверьте бесконечные циклы, частые опросы (polling без sleep) или тяжёлый парсинг.",
                        tName,
                        stack != null ? stack : "",
                        MaxTraceStore.SESSION_ID
                ), false);
            }
        }
    }

    private static boolean isNoisyCpuSample(String owner, String stack, int pct) {
        if (PluginAttribution.isPluginCulprit(owner)) return false;
        if (pct >= 50) return false;
        if (owner != null && (owner.contains("Python") || owner.contains("Xposed"))) return false;
        if (stack == null || stack.isEmpty()) return true;
        return stack.contains("Unsafe.park")
                || stack.contains("LockSupport.park")
                || stack.contains("Object.wait")
                || stack.contains("System.arraycopy")
                || stack.contains("Arrays.copyOf")
                || stack.contains("ArraysKt___ArraysJvmKt.copyInto")
                || stack.contains("Linux.close")
                || stack.contains("Linux.poll")
                || stack.contains("Linux.epoll_wait")
                || stack.contains("MessageQueue.nativePollOnce")
                || stack.contains("Handler.sendMessageAtTime")
                || stack.contains("Camera.native_setParameters");
    }

    private static void evictOldestBgLocked() {
        String oldestKey = null;
        long oldestTime = Long.MAX_VALUE;
        for (Map.Entry<String, BgThreadStat> e : sBgThreadStats.entrySet()) {
            if (e.getValue().lastAtMs < oldestTime) {
                oldestTime = e.getValue().lastAtMs;
                oldestKey = e.getKey();
            }
        }
        if (oldestKey != null) sBgThreadStats.remove(oldestKey);
    }

    private static String[] captureThreadStackAndOwnerByName(String commPrefix) {
        try {
            ThreadGroup root = Thread.currentThread().getThreadGroup();
            while (root != null && root.getParent() != null) {
                root = root.getParent();
            }
            if (root == null) return null;
            int est = root.activeCount() + 24;
            Thread[] list = new Thread[est];
            int count = root.enumerate(list, true);
            for (int i = 0; i < count; i++) {
                Thread t = list[i];
                if (t == null || t == sMainThread) continue;
                String name = t.getName();
                if (name != null && (name.equals(commPrefix) || name.startsWith(commPrefix))) {
                    StackTraceElement[] trace = t.getStackTrace();
                    String owner = PluginAttribution.detectCulprit(t, trace);
                    StringBuilder sb = new StringBuilder();
                    if (trace != null) {
                        int lim = Math.min(8, trace.length);
                        for (int j = 0; j < lim; j++) {
                            if (j > 0) sb.append('\n');
                            sb.append("at ").append(trace[j].getClassName()).append('.').append(trace[j].getMethodName())
                                    .append('(').append(trace[j].getLineNumber()).append(')');
                        }
                    }
                    return new String[]{sb.toString(), owner};
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    // ------------------------------------------------------------------
    // Poll PluginsController Errors & Frozen Watchdog Executions
    // ------------------------------------------------------------------

    private static void pollPluginControllerErrors() {
        try {
            PluginAttribution.refreshPluginCatalog();
            long now = System.currentTimeMillis();
            for (PluginAttribution.PluginMeta meta : PluginAttribution.sKnownMeta.values()) {
                if (TAG.equals(meta.id)) continue;
                if (meta.loadOrRuntimeError != null) {
                    Throwable err = meta.loadOrRuntimeError;
                    String sig = "err|" + meta.id + "|" + err.getClass().getName() + "|" + String.valueOf(err.getMessage());
                    if (sReportedPluginErrors.add(sig)) {
                        String stackStr = Log.getStackTraceString(err);
                        String excCls = err.getClass().getName();
                        String msg = String.valueOf(err.getMessage());
                        CrashRecord cr = new CrashRecord(
                                now, "plugin-load", meta.displayLabel(), excCls, msg,
                                stackStr, "Captured from PluginsController.plugins (may have occurred before MaxTrace loaded)",
                                MaxTraceStore.SESSION_ID
                        );
                        synchronized (sCrashRecords) {
                            if (sCrashRecords.size() >= MAX_CRASH_RECORDS) sCrashRecords.remove(0);
                            sCrashRecords.add(cr);
                        }
                        addIncident(new IncidentRecord(
                                now, "crash", "high", meta.displayLabel(),
                                "Ошибка загрузки/работы плагина: " + err.getClass().getSimpleName(),
                                msg,
                                "Плагин выбросил необработанное исключение при загрузке или работе в PythonPluginsEngine.",
                                meta.id + ".py",
                                stackStr,
                                MaxTraceStore.SESSION_ID
                        ), true);
                    }
                }
                if (meta.notResponding) {
                    String sig = "anr|" + meta.id;
                    if (sReportedPluginErrors.add(sig)) {
                        addIncident(new IncidentRecord(
                                now, "lag", "critical", meta.displayLabel(),
                                "Плагин не отвечает (Watchdog)",
                                "Встроенный сторожевой таймер клиента пометил плагин как зависший (isNotResponding = true).",
                                "Проверьте блокирующие вызовы или бесконечный цикл в плагине.",
                                "PluginsWatchdog",
                                "",
                                MaxTraceStore.SESSION_ID
                        ), true);
                    }
                }
            }

            // Also inspect PythonPluginsEngine.pluginInstances["error_message"] (catches pre-MaxTrace load errors)
            Map<String, String> engErrs = PluginAttribution.readEnginePluginErrorMessages();
            if (engErrs != null && !engErrs.isEmpty()) {
                for (Map.Entry<String, String> e : engErrs.entrySet()) {
                    String pid = e.getKey();
                    String msg = e.getValue();
                    if (pid == null || msg == null || msg.isEmpty() || TAG.equals(pid)) continue;
                    String sig = "engerr|" + pid + "|" + msg;
                    if (sReportedPluginErrors.add(sig)) {
                        String culprit = PluginAttribution.prettyPlugin(pid);
                        CrashRecord cr = new CrashRecord(
                                now, "plugin-load", culprit, "PythonError", msg,
                                msg, "Captured from PythonPluginsEngine.pluginInstances.error_message",
                                MaxTraceStore.SESSION_ID
                        );
                        synchronized (sCrashRecords) {
                            if (sCrashRecords.size() >= MAX_CRASH_RECORDS) sCrashRecords.remove(0);
                            sCrashRecords.add(cr);
                        }
                        addIncident(new IncidentRecord(
                                now, "crash", "high", culprit,
                                "Ошибка инициализации плагина",
                                msg,
                                "Ошибка зафиксирована движком плагинов (возможно, ещё до загрузки MaxTrace).",
                                pid + ".py",
                                msg,
                                MaxTraceStore.SESSION_ID
                        ), true);
                    }
                }
            }

            Map<?, ?> frozen = PluginAttribution.getFrozenExecutionsMap();
            if (frozen != null && !frozen.isEmpty()) {
                for (Map.Entry<?, ?> e : frozen.entrySet()) {
                    if (!(e.getKey() instanceof Thread) || e.getValue() == null) continue;
                    Thread ft = (Thread) e.getKey();
                    String pid = PluginAttribution.extractPluginIdFromExecutionInfo(e.getValue());
                    if (pid == null || TAG.equals(pid)) continue;
                    String sig = "frozen|" + pid + "|" + ft.getId();
                    if (sReportedPluginErrors.add(sig)) {
                        StackTraceElement[] st = ft.getStackTrace();
                        StringBuilder sb = new StringBuilder();
                        if (st != null) {
                            for (int i = 0; i < Math.min(20, st.length); i++) {
                                if (i > 0) sb.append('\n');
                                sb.append(st[i].toString());
                            }
                        }
                        String culprit = PluginAttribution.prettyPlugin(pid);
                        addIncident(new IncidentRecord(
                                now, "lag", "critical", culprit,
                                "Зависание выполнения плагина",
                                "Поток [" + ft.getName() + "] завис внутри выполнения плагина " + culprit + ".",
                                "Возможен deadlock, бесконечный цикл или зависший сетевой запрос в UI-потоке.",
                                formatTopFrame(st),
                                sb.toString(),
                                MaxTraceStore.SESSION_ID
                        ), true);
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void checkFragmentLeaksForPersistence() {
        if (!sTrackScreens) return;
        long now = System.currentTimeMillis();
        synchronized (sTrackedFragments) {
            Iterator<TrackedFragment> it = sTrackedFragments.iterator();
            while (it.hasNext()) {
                TrackedFragment tf = it.next();
                if (tf.ref.get() == null) {
                    it.remove();
                    continue;
                }
                long elapsedSec = (now - tf.destroyTime) / 1000L;
                if (elapsedSec >= 15) {
                    String sig = "leak|" + tf.className + "|" + tf.destroyTime;
                    if (sReportedPluginErrors.add(sig)) {
                        String culprit = PluginAttribution.isPluginCulprit(tf.culprit) ? tf.culprit : ("Screen: " + PluginAttribution.shortClassName(tf.className));
                        addIncident(new IncidentRecord(
                                now, "leak", "high", culprit,
                                "Утечка экрана (BaseFragment)",
                                "Закрытый экран " + tf.className + " не освобождается сборщиком мусора уже " + elapsedSec + " сек после onFragmentDestroy.",
                                "Проверьте, что плагин/экран отписывается от NotificationCenter, колбэков, синглтонов и не хранит ссылки на Context/View.",
                                tf.className,
                                "destroyTime=" + tf.destroyTime + ", elapsedSec=" + elapsedSec,
                                MaxTraceStore.SESSION_ID
                        ), false);
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Hooks Installation
    // ------------------------------------------------------------------

    private static void hookBulletinFactory() {
        try {
            Class<?> bfClass = Class.forName("org.telegram.ui.Components.BulletinFactory");
            for (Method m : bfClass.getDeclaredMethods()) {
                final String mName = m.getName();
                final boolean isErr = "createErrorBulletin".equals(mName) || "createErrorBulletinSubtitle".equals(mName);
                final boolean isSimple = "createSimpleBulletin".equals(mName);
                if (!isErr && !isSimple) continue;
                XC_MethodHook.Unhook u = XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    public void beforeHookedMethod(MethodHookParam param) {
                        try {
                            if (param.args == null || param.args.length == 0) return;
                            String text = null;
                            String sub = null;
                            for (int i = 0; i < param.args.length; i++) {
                                Object a = param.args[i];
                                if (a instanceof CharSequence) {
                                    String s = a.toString().trim();
                                    if (!s.isEmpty()) {
                                        if (text == null) text = s;
                                        else if (sub == null) { sub = s; break; }
                                    }
                                }
                            }
                            if (text == null || text.length() < 4) return;
                            if (!isErr && !looksLikeErrorText(text)) return;
                            String full = (sub != null && !sub.isEmpty() && !sub.equalsIgnoreCase("Открыть") && !sub.equalsIgnoreCase("Open"))
                                    ? (text + " — " + sub) : text;
                            String low = full.toLowerCase(Locale.US);
                            if (low.contains("maxtrace")) return;

                            Thread cur = Thread.currentThread();
                            StackTraceElement[] st = cur.getStackTrace();
                            String culprit = PluginAttribution.detectCulprit(cur, st);
                            if (culprit == null || culprit.isEmpty()) culprit = "Unknown / Bulletin";
                            // Only record error bulletins that come from a plugin/python/xposed or look like init/runtime crash
                        boolean fromPlugin = PluginAttribution.isPluginCulprit(culprit)
                                    || culprit.contains("Python") || culprit.contains("Xposed");
                            boolean strongErr = isStrongInitOrAttrError(low);
                            if (!fromPlugin && !strongErr) return;

                            recordBulletinError(culprit, full, text, "BulletinFactory." + mName, strongErr, st);
                        } catch (Throwable ignored) {}
                    }
                });
                if (u != null) sHooks.add(u);
            }
        } catch (Throwable t) {
            Log.w(TAG, "hookBulletinFactory err: " + t.getMessage());
        }
    }

    private static void hookBulletinShow() {
        try {
            Class<?> bClass = Class.forName("org.telegram.ui.Components.Bulletin");
            for (Method m : bClass.getDeclaredMethods()) {
                if (!"show".equals(m.getName())) continue;
                XC_MethodHook.Unhook u = XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    public void afterHookedMethod(MethodHookParam param) {
                        try {
                            inspectBulletinInstance(param.thisObject, "Bulletin.show");
                        } catch (Throwable ignored) {}
                    }
                });
                if (u != null) sHooks.add(u);
            }
        } catch (Throwable t) {
            Log.w(TAG, "hookBulletinShow err: " + t.getMessage());
        }
    }

    private static void scheduleVisibleBulletinChecks() {
        ensureMainLooper();
        final long[] delays = new long[]{250L, 1200L, 3000L};
        for (final long d : delays) {
            sMainHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (!sInitialized) return;
                    try {
                        Class<?> bClass = Class.forName("org.telegram.ui.Components.Bulletin");
                        Object vis = bClass.getMethod("getVisibleBulletin").invoke(null);
                        if (vis != null) {
                            inspectBulletinInstance(vis, "Bulletin.visible@" + d + "ms");
                        }
                    } catch (Throwable ignored) {}
                }
            }, d);
        }
    }

    private static void inspectBulletinInstance(Object bulletin, String where) {
        if (bulletin == null) return;
        try {
            Object layoutObj = null;
            try {
                layoutObj = bulletin.getClass().getMethod("getLayout").invoke(bulletin);
            } catch (Throwable ignored) {
                try {
                    Field fl = bulletin.getClass().getDeclaredField("layout");
                    fl.setAccessible(true);
                    layoutObj = fl.get(bulletin);
                } catch (Throwable ignored2) {}
            }
            if (!(layoutObj instanceof View)) return;
            ArrayList<String> texts = new ArrayList<String>();
            collectViewTexts((View) layoutObj, texts, 0);
            if (texts.isEmpty()) return;

            StringBuilder combined = new StringBuilder();
            for (String s : texts) {
                if ("Открыть".equalsIgnoreCase(s) || "Open".equalsIgnoreCase(s)
                        || "Закрыть".equalsIgnoreCase(s) || "Close".equalsIgnoreCase(s)
                        || "OK".equalsIgnoreCase(s)) continue;
                if (combined.length() > 0) combined.append(" — ");
                combined.append(s);
            }
            String full = combined.toString().trim();
            if (full.length() < 5 || !looksLikeErrorText(full)) return;
            String low = full.toLowerCase(Locale.US);
            if (low.contains("maxtrace")) return;

            boolean strongErr = isStrongInitOrAttrError(low);
            Thread cur = Thread.currentThread();
            StackTraceElement[] st = cur.getStackTrace();
            String culprit = PluginAttribution.detectCulprit(cur, st);
            if (culprit == null || culprit.isEmpty()) culprit = "Unknown (Bulletin)";
            if (!strongErr && !PluginAttribution.isPluginCulprit(culprit)
                    && !culprit.contains("Python") && !culprit.contains("Xposed")) {
                return;
            }
            recordBulletinError(culprit, full, full, where, strongErr, st);
        } catch (Throwable ignored) {}
    }

    private static void collectViewTexts(View v, ArrayList<String> out, int depth) {
        if (v == null || depth > 8 || out.size() >= 8) return;
        if (v instanceof TextView) {
            CharSequence cs = ((TextView) v).getText();
            if (cs != null) {
                String s = cs.toString().trim();
                if (!s.isEmpty()) out.add(s);
            }
        } else if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            int n = Math.min(vg.getChildCount(), 20);
            for (int i = 0; i < n; i++) {
                collectViewTexts(vg.getChildAt(i), out, depth + 1);
            }
        }
    }

    private static boolean isStrongInitOrAttrError(String low) {
        return low.contains("ошибка инициализации")
                || low.contains("attributeerror")
                || low.contains("no attribute")
                || low.contains("has no attribute")
                || low.contains("traceback")
                || low.contains("pyexception")
                || low.contains("failed to load plugin")
                || low.contains("error during on_plugin_load")
                || low.contains("syntaxerror")
                || low.contains("importerror")
                || low.contains("modulenotfounderror")
                || low.contains("nameerror");
    }

    private static void recordBulletinError(final String rawCulprit, final String full, final String keyText,
                                            final String where, final boolean strongErr, StackTraceElement[] st) {
        final String dedupKey = "bul|" + (keyText.length() > 120 ? keyText.substring(0, 120) : keyText);
        if (!sReportedPluginErrors.add(dedupKey)) return;

        final StringBuilder sb = new StringBuilder();
        if (st != null) {
            int lim = Math.min(18, st.length);
            for (int i = 0; i < lim; i++) {
                String cls = st[i].getClassName();
                if (cls != null && cls.startsWith("com.exteraplugins.MaxTrace")) continue;
                if (sb.length() > 0) sb.append('\n');
                sb.append("at ").append(st[i].toString());
            }
        }

        // If culprit is unknown, try locating the plugin file containing the missing symbol/attribute on a background thread
        if (!PluginAttribution.isPluginCulprit(rawCulprit)) {
            final String sym = extractMissingSymbol(full);
            if (sym != null) {
                final long tsNow = System.currentTimeMillis();
                Thread resolver = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        String found = findPluginContainingSymbol(sym);
                        String finalCulprit = (found != null && !found.isEmpty())
                                ? PluginAttribution.prettyPlugin(found)
                                : rawCulprit;
                        String details = sb.toString();
                        if (found != null && !found.isEmpty()) {
                            details = "Matched symbol '" + sym + "' in " + found + ".py\n\n" + details;
                        }
                        commitCapturedInitError(tsNow, finalCulprit, full, where, details, strongErr, "bulletin");
                    }
                }, "MaxTrace-SymFind");
                resolver.setDaemon(true);
                resolver.start();
                return;
            }
        }
        commitCapturedInitError(System.currentTimeMillis(), rawCulprit, full, where, sb.toString(), strongErr, "bulletin");
    }

    private static void commitCapturedInitError(long ts, String culprit, String full, String where,
                                                String details, boolean strongErr, String threadTag) {
        String msg = full.length() > 400 ? full.substring(0, 400) : full;
        if (strongErr) {
            synchronized (sCrashRecords) {
                for (CrashRecord ex : sCrashRecords) {
                    if (msg.equals(ex.message) && Math.abs(ts - ex.timestamp) < 60000L) {
                        return;
                    }
                }
                if (sCrashRecords.size() >= MAX_CRASH_RECORDS) sCrashRecords.remove(0);
                sCrashRecords.add(new CrashRecord(ts, threadTag, culprit, "InitError:" + threadTag, msg, details, where, MaxTraceStore.SESSION_ID));
            }
        }
        addIncident(new IncidentRecord(
                ts,
                strongErr ? "crash" : "err",
                strongErr ? "high" : "warn",
                culprit,
                strongErr ? "Ошибка инициализации плагина" : "Ошибка в уведомлении (Bulletin)",
                msg,
                "Ошибка перехвачена даже если плагин загрузился раньше MaxTrace или скрыл исключение.",
                where,
                details,
                MaxTraceStore.SESSION_ID
        ), strongErr);
        if (strongErr) {
            persistAllSync();
        }
    }

    private static String extractMissingSymbol(String msg) {
        if (msg == null || msg.isEmpty()) return null;
        String[] patterns = new String[]{
            "has no attribute '",
            "has no attribute \"",
            "No module named '",
            "No module named \"",
            "cannot import name '",
            "cannot import name \"",
            "name '",
            "No field "
        };
        for (String p : patterns) {
            int i = msg.indexOf(p);
            if (i < 0) continue;
            String tail = msg.substring(i + p.length());
            StringBuilder sym = new StringBuilder();
            for (int k = 0; k < tail.length(); k++) {
                char c = tail.charAt(k);
                if (Character.isLetterOrDigit(c) || c == '_' || c == '.') sym.append(c);
                else break;
            }
            String s = sym.toString();
            if (s.length() >= 4) return s;
        }
        return null;
    }

    private static String findPluginContainingSymbol(String symbol) {
        if (symbol == null || symbol.length() < 4) return null;
        try {
            Context ctx = sAppContext != null ? sAppContext : ApplicationLoader.applicationContext;
            if (ctx == null) return null;
            File pluginsDir = new File(ctx.getFilesDir(), "plugins");
            if (!pluginsDir.exists() || !pluginsDir.isDirectory()) return null;
            File[] files = pluginsDir.listFiles();
            if (files == null) return null;
            String firstMatch = null;
            int matches = 0;
            byte[] buf = new byte[65536];
            for (File f : files) {
                if (f == null || !f.isFile()) continue;
                String name = f.getName();
                if (!name.endsWith(".py")) continue;
                String pid = name.substring(0, name.length() - 3);
                if (TAG.equals(pid) || "MaxTrace".equalsIgnoreCase(pid)) continue;
                if (f.length() > 1572864L) continue;
                java.io.FileInputStream fis = null;
                try {
                    fis = new java.io.FileInputStream(f);
                    String carry = "";
                    int n;
                    boolean hit = false;
                    while ((n = fis.read(buf)) > 0) {
                        String chunk = carry + new String(buf, 0, n, "UTF-8");
                        if (chunk.contains(symbol)) {
                            hit = true;
                            break;
                        }
                        int keep = Math.min(chunk.length(), symbol.length() + 4);
                        carry = chunk.substring(chunk.length() - keep);
                    }
                    if (hit) {
                        matches++;
                        if (firstMatch == null) firstMatch = pid;
                        if (matches >= 3) break;
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (fis != null) {
                        try { fis.close(); } catch (Throwable ignored) {}
                    }
                }
            }
            if (matches == 1) return firstMatch;
            if (matches > 1) return firstMatch + " (+" + (matches - 1) + ")";
        } catch (Throwable ignored) {}
        return null;
    }

    private static void scanCurrentPidLogcat() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                java.lang.Process proc = null;
                BufferedReader br = null;
                try {
                    int myPid = Process.myPid();
                    proc = Runtime.getRuntime().exec(new String[]{
                        "logcat", "-d", "-v", "time", "--pid=" + myPid, "-t", "1500"
                    });
                    br = new BufferedReader(new java.io.InputStreamReader(proc.getInputStream(), "UTF-8"), 16384);
                    ArrayList<String> lines = new ArrayList<String>(512);
                    String ln;
                    int totalBytes = 0;
                    while ((ln = br.readLine()) != null) {
                        lines.add(ln);
                        totalBytes += ln.length();
                        if (lines.size() >= 1800 || totalBytes >= 262144) break;
                    }
                    if (lines.isEmpty()) return;

                    long now = System.currentTimeMillis();
                    boolean changed = false;
                    for (int i = 0; i < lines.size(); i++) {
                        String cur = lines.get(i);
                        String low = cur.toLowerCase(Locale.US);
                        if (low.contains("maxtrace") || low.contains("culprit")) continue;

                        boolean hit = low.contains("failed to load plugin")
                                || low.contains("error during on_plugin_load")
                                || low.contains("ошибка инициализации")
                                || low.contains("attributeerror:")
                                || low.contains("has no attribute '")
                                || low.contains("modulenotfounderror:")
                                || low.contains("importerror:")
                                || low.contains("syntaxerror:")
                                || low.contains("traceback (most recent call last)");
                        if (!hit) continue;

                        // Prefer the actual error line if we matched traceback header
                        String keyLine = cur;
                        if (low.contains("traceback (most recent call last)")) {
                            for (int j = i + 1; j < Math.min(lines.size(), i + 18); j++) {
                                String nl = lines.get(j).toLowerCase(Locale.US);
                                if (nl.contains("error:") || nl.contains("exception:") || nl.contains("has no attribute")) {
                                    keyLine = lines.get(j);
                                    break;
                                }
                            }
                        }

                        String[] arr = lines.toArray(new String[0]);
                        String pid = extractPluginIdFromLogLine(keyLine, arr, i);
                        String sym = null;
                        if (pid == null || pid.isEmpty()) {
                            sym = extractMissingSymbol(keyLine);
                            if (sym != null) pid = findPluginContainingSymbol(sym);
                        }
                        String culprit = (pid != null && !pid.isEmpty())
                                ? PluginAttribution.prettyPlugin(pid)
                                : "Unknown (logcat)";

                        String cleanMsg = keyLine.trim();
                        if (cleanMsg.length() > 360) cleanMsg = cleanMsg.substring(0, 360);
                        String sig = "lc|" + culprit + "|" + (cleanMsg.length() > 120 ? cleanMsg.substring(0, 120) : cleanMsg);
                        if (!sReportedPluginErrors.add(sig)) continue;

                        boolean dup = false;
                        synchronized (sCrashRecords) {
                            for (CrashRecord ex : sCrashRecords) {
                                if (ex.message != null && (ex.message.equals(cleanMsg)
                                        || (sym != null && ex.message.contains(sym)))
                                        && Math.abs(now - ex.timestamp) < 600000L) {
                                    dup = true;
                                    break;
                                }
                            }
                        }
                        if (dup) continue;

                        StringBuilder ctx = new StringBuilder();
                        int start = Math.max(0, i - 1);
                        int end = Math.min(lines.size(), i + 14);
                        for (int j = start; j < end; j++) {
                            if (ctx.length() > 0) ctx.append('\n');
                            String cl = lines.get(j);
                            ctx.append(cl.length() > 220 ? cl.substring(0, 220) : cl);
                        }
                        if (sym != null && pid != null) {
                            ctx.insert(0, "Matched symbol '" + sym + "' in " + pid + "\n\n");
                        }

                        CrashRecord cr = new CrashRecord(
                                now, "logcat-init", culprit, "InitError:logcat",
                                cleanMsg, ctx.toString(), "Scanned from own-PID logcat (pre-MaxTrace safe)",
                                MaxTraceStore.SESSION_ID
                        );
                        synchronized (sCrashRecords) {
                            if (sCrashRecords.size() >= MAX_CRASH_RECORDS) sCrashRecords.remove(0);
                            sCrashRecords.add(cr);
                        }
                        addIncidentLockedSafe(new IncidentRecord(
                                now, "crash", "high", culprit,
                                "Ошибка плагина при старте (logcat)",
                                cleanMsg,
                                "Ошибка найдена в собственном logcat процесса (в т.ч. если произошла до загрузки MaxTrace).",
                                "logcat --pid=" + myPid,
                                ctx.toString(),
                                MaxTraceStore.SESSION_ID
                        ));
                        changed = true;
                    }
                    if (changed) {
                        persistAllSync();
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "scanCurrentPidLogcat err: " + t.getMessage());
                } finally {
                    if (br != null) {
                        try { br.close(); } catch (Throwable ignored) {}
                    }
                    if (proc != null) {
                        try { proc.destroy(); } catch (Throwable ignored) {}
                    }
                }
            }
        }, "MaxTrace-LogcatScan");
        t.setDaemon(true);
        t.start();
    }

    private static boolean looksLikeErrorText(String text) {
        String low = text.toLowerCase(Locale.US);
        return low.contains("ошибка")
                || low.contains("error")
                || low.contains("failed")
                || low.contains("сбой")
                || low.contains("exception")
                || low.contains("traceback")
                || low.contains("attributeerror")
                || low.contains("no attribute")
                || low.contains("modulenotfound")
                || low.contains("importerror")
                || low.contains("syntaxerror")
                || low.contains("nameerror");
    }

    private static void scanCurrentSessionFileLog() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                RandomAccessFile raf = null;
                try {
                    File logsDir = AndroidUtilities.getLogsDir();
                    if (logsDir == null || !logsDir.exists() || !logsDir.isDirectory()) return;
                    File[] files = logsDir.listFiles();
                    if (files == null || files.length == 0) return;

                    File newest = null;
                    long newestMod = 0L;
                    for (File f : files) {
                        if (f == null || !f.isFile()) continue;
                        String name = f.getName();
                        if (!name.endsWith(".txt") || name.contains("net")) continue;
                        long mod = f.lastModified();
                        if (mod > newestMod) {
                            newestMod = mod;
                            newest = f;
                        }
                    }
                    if (newest == null) return;
                    long now = System.currentTimeMillis();
                    // Only inspect recent logs (modified within last 10 minutes)
                    if (now - newestMod > 600000L) return;

                    long len = newest.length();
                    if (len <= 0L) return;
                    long readLen = Math.min(len, 98304L);
                    raf = new RandomAccessFile(newest, "r");
                    raf.seek(len - readLen);
                    byte[] buf = new byte[(int) readLen];
                    raf.readFully(buf);
                    String chunk = new String(buf, "UTF-8");
                    String[] lines = chunk.split("\n");

                    boolean changed = false;
                    for (int i = 0; i < lines.length; i++) {
                        String ln = lines[i].trim();
                        if (ln.isEmpty()) continue;
                        String low = ln.toLowerCase(Locale.US);
                        if (low.contains("maxtrace") || low.contains("culprit")) continue;

                        boolean hit = low.contains("failed to load plugin")
                                || low.contains("error during on_plugin_load")
                                || low.contains("error executing")
                                || low.contains("ошибка инициализации")
                                || low.contains("attributeerror:")
                                || low.contains("modulenotfounderror:")
                                || low.contains("importerror:")
                                || low.contains("syntaxerror:")
                                || low.contains("has no attribute '");
                        if (!hit) continue;

                        String pid = extractPluginIdFromLogLine(ln, lines, i);
                        String culprit = (pid != null && !pid.isEmpty())
                                ? PluginAttribution.prettyPlugin(pid)
                                : "Unknown (FileLog)";
                        String cleanMsg = ln.length() > 360 ? ln.substring(0, 360) : ln;
                        String sig = "flog|" + culprit + "|" + cleanMsg;
                        if (!sReportedPluginErrors.add(sig)) continue;
                        boolean alreadySaved = false;
                        synchronized (sCrashRecords) {
                            for (CrashRecord ex : sCrashRecords) {
                                if (cleanMsg.equals(ex.message) && Math.abs(now - ex.timestamp) < 600000L) {
                                    alreadySaved = true;
                                    break;
                                }
                            }
                        }
                        if (alreadySaved) continue;

                        StringBuilder ctx = new StringBuilder();
                        int start = Math.max(0, i - 1);
                        int end = Math.min(lines.length, i + 10);
                        for (int j = start; j < end; j++) {
                            if (ctx.length() > 0) ctx.append('\n');
                            String cl = lines[j];
                            ctx.append(cl.length() > 220 ? cl.substring(0, 220) : cl);
                        }

                        CrashRecord cr = new CrashRecord(
                                now, "filelog-init", culprit, "InitError:FileLog",
                                cleanMsg, ctx.toString(), "Scanned from " + newest.getName() + " (pre-MaxTrace safe)",
                                MaxTraceStore.SESSION_ID
                        );
                        synchronized (sCrashRecords) {
                            if (sCrashRecords.size() >= MAX_CRASH_RECORDS) sCrashRecords.remove(0);
                            sCrashRecords.add(cr);
                        }
                        addIncidentLockedSafe(new IncidentRecord(
                                now, "crash", "high", culprit,
                                "Ошибка плагина при старте (FileLog)",
                                cleanMsg,
                                "Ошибка зафиксирована в журнале клиента (в т.ч. если произошла до загрузки MaxTrace).",
                                newest.getName(),
                                ctx.toString(),
                                MaxTraceStore.SESSION_ID
                        ));
                        changed = true;
                    }
                    if (changed) {
                        persistAllSync();
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "scanCurrentSessionFileLog err: " + t.getMessage());
                } finally {
                    if (raf != null) {
                        try { raf.close(); } catch (Throwable ignored) {}
                    }
                }
            }
        }, "MaxTrace-FileLogScan");
        t.setDaemon(true);
        t.start();
    }

    private static String extractPluginIdFromLogLine(String ln, String[] lines, int idx) {
        // Patterns: "Failed to load plugin foo.plugin", "Error during on_plugin_load for foo", "on_change callback for foo/bar"
        String[] markers = new String[]{
            "Failed to load plugin ",
            "on_plugin_load for ",
            "on_plugin_unload for ",
            "refresh import caches for ",
            "unload plugin ",
            "load plugin ",
            "callback for "
        };
        for (String mk : markers) {
            int p = ln.indexOf(mk);
            if (p >= 0) {
                String tail = ln.substring(p + mk.length()).trim();
                StringBuilder id = new StringBuilder();
                for (int i = 0; i < tail.length(); i++) {
                    char c = tail.charAt(i);
                    if (Character.isLetterOrDigit(c) || c == '_' || c == '-') id.append(c);
                    else break;
                }
                if (id.length() >= 2) return id.toString();
            }
        }
        // Fallback: check nearby traceback lines for "<plugin_id>.py"
        int end = Math.min(lines.length, idx + 12);
        for (int j = idx; j < end; j++) {
            String l = lines[j];
            int py = l.indexOf(".py");
            if (py > 0) {
                int s = py - 1;
                while (s >= 0 && (Character.isLetterOrDigit(l.charAt(s)) || l.charAt(s) == '_' || l.charAt(s) == '-')) {
                    s--;
                }
                String cand = l.substring(s + 1, py);
                if (!cand.isEmpty() && !"python".equals(cand) && !"base_plugin".equals(cand) && !"MaxTrace".equals(cand)) {
                    return cand;
                }
            }
        }
        return null;
    }

    private static void hookBaseFragment() {
        try {
            Class<?> baseFragmentClass = Class.forName("org.telegram.ui.ActionBar.BaseFragment");
            Method m = baseFragmentClass.getDeclaredMethod("onFragmentDestroy");
            XC_MethodHook.Unhook u = XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                public void afterHookedMethod(MethodHookParam param) {
                    if (!sTrackScreens || param.thisObject == null) return;
                    String cls = param.thisObject.getClass().getName();
                    if (cls.contains("MaxTrace")) return;
                    String culprit = PluginAttribution.detectCulprit(Thread.currentThread(), Thread.currentThread().getStackTrace());
                    sTrackedFragments.add(new TrackedFragment(param.thisObject, culprit));
                }
            });
            if (u != null) sHooks.add(u);
        } catch (Throwable t) {
            Log.e(TAG, "hookBaseFragment err", t);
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
                        Thread cur = Thread.currentThread();
                        String culprit = PluginAttribution.detectCulprit(cur, cur.getStackTrace());
                        if (PluginAttribution.isPluginCulprit(culprit)) {
                            PluginAttribution.registerThreadOwner(target, culprit);
                        }
                    } catch (Throwable ignored) {}
                }
            });
            if (u != null) sHooks.add(u);
        } catch (Throwable t) {
            Log.e(TAG, "hookThreadStart err", t);
        }
    }

    private static void hookPluginsWatchdogExecution() {
        try {
            Class<?> wdClass = Class.forName("com.exteragram.messenger.plugins.utils.PluginsWatchdog");
            Method mStart = wdClass.getDeclaredMethod("onPluginExecutionStarted", String.class);
            Method mEnd = wdClass.getDeclaredMethod("onPluginExecutionFinished", String.class);

            XC_MethodHook.Unhook u1 = XposedBridge.hookMethod(mStart, new XC_MethodHook() {
                @Override
                public void beforeHookedMethod(MethodHookParam param) {
                    try {
                        String pid = (String) param.args[0];
                        if (pid == null || TAG.equals(pid)) return;
                        Deque<ExecFrame> stack = sExecStack.get();
                        if (stack != null) {
                            stack.push(new ExecFrame(pid, SystemClock.uptimeMillis()));
                        }
                    } catch (Throwable ignored) {}
                }
            });

            XC_MethodHook.Unhook u2 = XposedBridge.hookMethod(mEnd, new XC_MethodHook() {
                @Override
                public void afterHookedMethod(MethodHookParam param) {
                    try {
                        String pid = (String) param.args[0];
                        if (pid == null || TAG.equals(pid)) return;
                        Deque<ExecFrame> stack = sExecStack.get();
                        if (stack == null || stack.isEmpty()) return;
                        ExecFrame f = stack.pop();
                        long elapsed = Math.max(0L, SystemClock.uptimeMillis() - f.startMs);

                        PluginExecStat st = sPluginExecStats.get(pid);
                        if (st == null) {
                            st = new PluginExecStat(pid);
                            sPluginExecStats.put(pid, st);
                        }
                        synchronized (st) {
                            st.calls++;
                            st.totalMs += elapsed;
                            if (elapsed > st.maxMs) st.maxMs = elapsed;
                            if (elapsed >= 60L) st.slowCalls++;
                        }

                        // Record main-thread slow hook execution
                        if (Looper.myLooper() == Looper.getMainLooper() && elapsed >= Math.max(120L, sLagThresholdMs / 2L)) {
                            long now = System.currentTimeMillis();
                            String culprit = PluginAttribution.prettyPlugin(pid);
                            StackTraceElement[] trace = Thread.currentThread().getStackTrace();
                            String top = formatTopFrame(trace);
                            StringBuilder sb = new StringBuilder();
                            for (int i = 0; i < Math.min(18, trace.length); i++) {
                                if (i > 0) sb.append('\n');
                                sb.append(trace[i].toString());
                            }
                            addLagRecord(new LagRecord(now, elapsed, culprit, "HookExec: " + top, sb.toString(), MaxTraceStore.SESSION_ID));
                            if (elapsed >= sLagThresholdMs) {
                                addIncident(new IncidentRecord(
                                        now, "lag", elapsed >= 800 ? "critical" : "high", culprit,
                                        "Медленный хук плагина (" + elapsed + " мс)",
                                        "Выполнение обработчика плагина " + culprit + " на главном UI-потоке заняло " + elapsed + " мс.",
                                        "Оптимизируйте хук или перенесите тяжёлую обработку в фоновый поток.",
                                        top, sb.toString(), MaxTraceStore.SESSION_ID
                                ), elapsed >= 800);
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            });
            if (u1 != null) sHooks.add(u1);
            if (u2 != null) sHooks.add(u2);
            Log.d(TAG, "Hooked PluginsWatchdog execution profiling");
        } catch (Throwable t) {
            Log.w(TAG, "hookPluginsWatchdogExecution skipped: " + t.getMessage());
        }
    }

    private static void initEventNamesMap(Class<?> ncClass) {
        try {
            for (Field f : ncClass.getDeclaredFields()) {
                if (f.getType() == int.class && java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                    String fname = f.getName();
                    if ("totalEvents".equals(fname) || "currentAccount".equals(fname)
                            || "allowedNotifications".equals(fname) || "currentHeavyOperationFlags".equals(fname)
                            || "allowedNotificationsDumping".equals(fname)) {
                        continue;
                    }
                    try {
                        f.setAccessible(true);
                        int id = f.getInt(null);
                        if (id > 0) sEventNames.put(id, fname);
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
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
                                Object obs = (param.args != null && param.args.length > 0) ? param.args[0] : null;
                                Thread cur = Thread.currentThread();
                                String activePid = PluginAttribution.getExecutingPluginId(cur);
                                String culprit = activePid != null ? PluginAttribution.prettyPlugin(activePid) : PluginAttribution.sThreadOwners.get(cur.getId());
                                if (culprit == null) {
                                    if (obs == null || !PluginAttribution.isLikelyPluginClass(obs.getClass().getName())) {
                                        return;
                                    }
                                    culprit = PluginAttribution.detectCulprit(cur, cur.getStackTrace());
                                }
                                if (PluginAttribution.isPluginCulprit(culprit)) {
                                    if (obs != null) {
                                        sObserverOwners.put(obs, culprit);
                                    }
                                    int eventId = (Integer) param.args[1];
                                    String eventName = sEventNames.get(eventId);
                                    if (eventName == null) eventName = "Event#" + eventId;

                                    Integer newTotal = sObserverCounts.compute(culprit, (k, v) -> v == null ? 1 : v + 1);
                                    ConcurrentHashMap<String, Integer> details = sPluginObserverDetails.computeIfAbsent(
                                            culprit, k -> new ConcurrentHashMap<String, Integer>());
                                    Integer evCount = details.compute(eventName, (k, v) -> v == null ? 1 : v + 1);

                                    if ((evCount != null && evCount >= 20) || (newTotal != null && newTotal >= 40)) {
                                        long now = System.currentTimeMillis();
                                        Long last = sLastNcAlertMs.get(culprit);
                                        if (last == null || (now - last) >= 60000L) {
                                            sLastNcAlertMs.put(culprit, now);
                                            addIncident(new IncidentRecord(
                                                    now, "leak", "warn", culprit,
                                                    "Накопление подписчиков NotificationCenter",
                                                    "Плагин " + culprit + " открыл слишком много активных подписок NotificationCenter (всего: " + newTotal + ", событие " + eventName + ": " + evCount + ").",
                                                    "Возможно забыта отписка removeObserver при закрытии экрана или перезагрузке.",
                                                    "NotificationCenter." + eventName,
                                                    "",
                                                    MaxTraceStore.SESSION_ID
                                            ), false);
                                        }
                                    }
                                }
                            } catch (Throwable ignored) {}
                        }
                    });
                    if (u != null) sHooks.add(u);
                } else if ("removeObserver".equals(name) && pTypes.length >= 2 && pTypes[1] == int.class) {
                    XC_MethodHook.Unhook u = XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        public void afterHookedMethod(MethodHookParam param) {
                            try {
                                Object obs = (param.args != null && param.args.length > 0) ? param.args[0] : null;
                                String culprit = obs != null ? sObserverOwners.get(obs) : null;
                                if (culprit == null) {
                                    Thread cur = Thread.currentThread();
                                    String activePid = PluginAttribution.getExecutingPluginId(cur);
                                    culprit = activePid != null ? PluginAttribution.prettyPlugin(activePid) : PluginAttribution.sThreadOwners.get(cur.getId());
                                }
                                if (culprit != null && PluginAttribution.isPluginCulprit(culprit)) {
                                    int eventId = (Integer) param.args[1];
                                    String eventName = sEventNames.get(eventId);
                                    if (eventName == null) eventName = "Event#" + eventId;

                                    sObserverCounts.compute(culprit, (k, v) -> (v == null || v <= 1) ? null : v - 1);
                                    ConcurrentHashMap<String, Integer> details = sPluginObserverDetails.get(culprit);
                                    if (details != null) {
                                        details.compute(eventName, (k, v) -> (v == null || v <= 1) ? null : v - 1);
                                    }
                                }
                            } catch (Throwable ignored) {}
                        }
                    });
                    if (u != null) sHooks.add(u);
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "hookNotificationCenter err", t);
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
                                Thread cur = Thread.currentThread();
                                String activePid = PluginAttribution.getExecutingPluginId(cur);
                                String culprit = activePid != null ? PluginAttribution.prettyPlugin(activePid) : PluginAttribution.sThreadOwners.get(cur.getId());
                                if (culprit == null) {
                                    boolean maybePlugin = false;
                                    for (int i = 0; i < param.args.length; i++) {
                                        Object arg = param.args[i];
                                        if (arg != null && PluginAttribution.isLikelyPluginClass(arg.getClass().getName())) {
                                            maybePlugin = true;
                                            break;
                                        }
                                    }
                                    if (!maybePlugin) return;
                                    culprit = PluginAttribution.detectCulprit(cur, cur.getStackTrace());
                                }
                                if (culprit != null && (PluginAttribution.isPluginCulprit(culprit) || activePid != null)) {
                                    Object tlObj = param.args[0];
                                    String reqType = tlObj != null ? tlObj.getClass().getSimpleName() : "TLObject";
                                    NetworkPluginStats stats = sNetworkStats.computeIfAbsent(culprit, k -> new NetworkPluginStats());
                                    long now = System.currentTimeMillis();
                                    int reqMin = 0;
                                    synchronized (stats) {
                                        stats.totalRequests++;
                                        stats.lastRequestType = reqType;
                                        stats.lastRequestTime = now;
                                        stats.requestTimestamps.add(now);
                                        Iterator<Long> it = stats.requestTimestamps.iterator();
                                        while (it.hasNext()) {
                                            if (now - it.next() > 60000L) it.remove();
                                            else break;
                                        }
                                        reqMin = stats.requestTimestamps.size();
                                    }
                                    if (reqMin >= 30) {
                                        Long lastWarn = sLastFloodAlertMs.get(culprit);
                                        if (lastWarn == null || (now - lastWarn) >= 60000L) {
                                            sLastFloodAlertMs.put(culprit, now);
                                            addIncident(new IncidentRecord(
                                                    now, "network", "high", culprit,
                                                    "Риск FloodWait (" + reqMin + " req/min)",
                                                    "Плагин " + culprit + " отправил " + reqMin + " сетевых запросов к API Telegram за 60 секунд (метод: " + reqType + ").",
                                                    "Добавьте кэширование, debounce или задержку между запросами во избежание временной блокировки API (FloodWait).",
                                                    "ConnectionsManager." + reqType,
                                                    "total=" + stats.totalRequests + ", reqLastMin=" + reqMin,
                                                    MaxTraceStore.SESSION_ID
                                            ), true);
                                        }
                                    }
                                }
                            } catch (Throwable ignored) {}
                        }
                    });
                    if (u != null) sHooks.add(u);
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "hookConnectionsManager err", t);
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
                                if (!PluginAttribution.isLikelyPluginClass(rCls)) return;

                                Thread cur = Thread.currentThread();
                                final String culprit = PluginAttribution.detectCulprit(cur, cur.getStackTrace());
                                if (PluginAttribution.isPluginCulprit(culprit)) {
                                    param.args[0] = new Runnable() {
                                        @Override
                                        public void run() {
                                            long t0 = System.currentTimeMillis();
                                            try {
                                                original.run();
                                            } finally {
                                                long el = System.currentTimeMillis() - t0;
                                                if (el >= 80L) {
                                                    String top = original.getClass().getName();
                                                    addLagRecord(new LagRecord(t0, el, culprit, top,
                                                            "AndroidUtilities.runOnUIThread stall (" + el + " ms)\n" + top,
                                                            MaxTraceStore.SESSION_ID));
                                                    if (el >= 250L) {
                                                        addIncident(new IncidentRecord(
                                                                t0, "lag", el >= 800 ? "critical" : "warn", culprit,
                                                                "Долгая задача на UI-потоке (" + el + " мс)",
                                                                "Задача runOnUIThread, отправленная плагином " + culprit + ", блокировала UI " + el + " мс.",
                                                                "Разбейте задачу или выполняйте подготовку данных в фоне до вызова runOnUIThread.",
                                                                top, "", MaxTraceStore.SESSION_ID
                                                        ), false);
                                                    }
                                                }
                                            }
                                        }
                                    };
                                }
                            } catch (Throwable ignored) {}
                        }
                    });
                    if (u != null) sHooks.add(u);
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "hookRunOnUIThread err", t);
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
                        long now = System.currentTimeMillis();
                        String culprit = PluginAttribution.detectCulpritFromThrowable(thread, throwable);
                        String stackStr = Log.getStackTraceString(throwable);
                        String excCls = throwable != null ? throwable.getClass().getName() : "UnknownException";
                        String msg = throwable != null ? String.valueOf(throwable.getMessage()) : "";
                        String tName = thread != null ? thread.getName() : "unknown-thread";

                        // Capture recent lag/activity breadcrumbs + memory snapshot right at crash
                        Runtime rt = Runtime.getRuntime();
                        long usedMb = (rt.totalMemory() - rt.freeMemory()) / 1048576L;
                        long maxMb = rt.maxMemory() / 1048576L;
                        long nativeMb = Debug.getNativeHeapAllocatedSize() / 1048576L;
                        StringBuilder crumbs = new StringBuilder();
                        crumbs.append(String.format(Locale.US, "Memory: Java=%d/%d MB, Native=%d MB, FPS=%d\n", usedMb, maxMb, nativeMb, sCurrentFps));
                        String hookSuspects = PluginAttribution.formatHookSuspectsForThrowable(throwable);
                        if (!hookSuspects.isEmpty()) {
                            crumbs.append("Hooked frames:\n").append(hookSuspects).append('\n');
                        }
                        synchronized (sLagRecords) {
                            int start = Math.max(0, sLagRecords.size() - 5);
                            for (int i = start; i < sLagRecords.size(); i++) {
                                LagRecord lr = sLagRecords.get(i);
                                crumbs.append("Recent stall: ").append(lr.durationMs).append("ms (").append(lr.culprit).append(") at ").append(lr.topStack).append('\n');
                            }
                        }

                        CrashRecord cr = new CrashRecord(now, tName, culprit, excCls, msg, stackStr, crumbs.toString().trim(), MaxTraceStore.SESSION_ID);
                        synchronized (sCrashRecords) {
                            if (sCrashRecords.size() >= MAX_CRASH_RECORDS) sCrashRecords.remove(0);
                            sCrashRecords.add(cr);
                        }

                        IncidentRecord inc = new IncidentRecord(
                                now, "crash", "critical", culprit,
                                "Краш: " + PluginAttribution.shortClassName(excCls),
                                msg.isEmpty() ? excCls : (PluginAttribution.shortClassName(excCls) + ": " + msg),
                                "Необработанное исключение в потоке [" + tName + "] уронило приложение.",
                                "Thread [" + tName + "]",
                                stackStr + "\n\n" + crumbs.toString(),
                                MaxTraceStore.SESSION_ID
                        );
                        addIncidentLockedSafe(inc);

                        // SYNCHRONOUS fsync save BEFORE OS terminates process!
                        persistAllSync();
                        Log.e(TAG, "Crash persisted synchronously: culprit=" + culprit + " exc=" + excCls);
                    } catch (Throwable ignored) {}

                    Thread.UncaughtExceptionHandler prev = sPreviousUEH;
                    if (prev != null) {
                        prev.uncaughtException(thread, throwable);
                    }
                }
            };
            Thread.setDefaultUncaughtExceptionHandler(sOurUEH);
        } catch (Throwable t) {
            Log.e(TAG, "installUncaughtExceptionHandler err", t);
        }
    }

    private static void ensureUncaughtExceptionHandler() {
        try {
            Thread.UncaughtExceptionHandler cur = Thread.getDefaultUncaughtExceptionHandler();
            if (cur == sOurUEH && sOurUEH != null) return;
            if (cur != null && cur.getClass().getName().contains("MaxTrace")) return;
            if (sOurUEH != null) {
                sPreviousUEH = cur;
                Thread.setDefaultUncaughtExceptionHandler(sOurUEH);
                Log.w(TAG, "UEH was replaced by " + (cur != null ? cur.getClass().getName() : "null") + " — re-chained MaxTrace UEH");
            } else {
                installUncaughtExceptionHandler();
            }
        } catch (Throwable ignored) {}
    }

    private static void collectHistoricalExitCrashes(final Context ctx) {
        if (ctx == null || android.os.Build.VERSION.SDK_INT < 30) return;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Object am = ctx.getSystemService(Context.ACTIVITY_SERVICE);
                    if (am == null) return;
                    Method m = am.getClass().getMethod("getHistoricalProcessExitReasons", String.class, int.class, int.class);
                    Object listObj = m.invoke(am, ctx.getPackageName(), 0, 20);
                    if (!(listObj instanceof List)) return;
                    List<?> exits = (List<?>) listObj;
                    if (exits.isEmpty()) return;

                    JSONArray seenArr = MaxTraceStore.readJsonArray(MaxTraceStore.FILE_EXIT_SEEN);
                    HashSet<Long> seenTs = new HashSet<Long>();
                    for (int i = 0; i < seenArr.length(); i++) {
                        seenTs.add(seenArr.optLong(i, -1L));
                    }

                    boolean changed = false;
                    boolean seenChanged = false;
                    for (int i = exits.size() - 1; i >= 0; i--) {
                        Object info = exits.get(i);
                        if (info == null) continue;
                        Class<?> ic = info.getClass();
                        int reason = ((Number) ic.getMethod("getReason").invoke(info)).intValue();
                        long ts = ((Number) ic.getMethod("getTimestamp").invoke(info)).longValue();
                        if (ts <= 0L || seenTs.contains(ts)) continue;
                        int status = ((Number) ic.getMethod("getStatus").invoke(info)).intValue();
                        long rssKb = ((Number) ic.getMethod("getRss").invoke(info)).longValue();
                        long pssKb = ((Number) ic.getMethod("getPss").invoke(info)).longValue();
                        int importance = ((Number) ic.getMethod("getImportance").invoke(info)).intValue();
                        Object descObj = ic.getMethod("getDescription").invoke(info);
                        String desc = descObj != null ? String.valueOf(descObj) : "";
                        int pid = ((Number) ic.getMethod("getPid").invoke(info)).intValue();

                        if (reason != 3 && reason != 4 && reason != 5 && reason != 6 && reason != 9) {
                            seenTs.add(ts);
                            seenArr.put(ts);
                            seenChanged = true;
                            continue;
                        }

                        // Skip if UEH already recorded a crash within +/- 15s
                        boolean hasMatchingCrash = false;
                        if (reason == 4) {
                            synchronized (sCrashRecords) {
                                for (CrashRecord cr : sCrashRecords) {
                                    if (Math.abs(cr.timestamp - ts) <= 15000L) {
                                        hasMatchingCrash = true;
                                        break;
                                    }
                                }
                            }
                        }

                        String traceSnippet = readExitTraceSummary(info);
                        String meta = "pid=" + pid + ", status=" + status + ", rss=" + (rssKb / 1024L) + "MB, pss=" + (pssKb / 1024L)
                                + "MB, importance=" + importance + (desc.isEmpty() ? "" : (", desc=" + desc));
                        String details = traceSnippet.isEmpty() ? meta : (meta + "\n\n" + traceSnippet);

                        if (reason == 4 && !hasMatchingCrash) {
                            String culprit = "Unknown / Host (Java Exit)";
                            CrashRecord cr = new CrashRecord(ts, "unknown", culprit, "ProcessExit:CRASH",
                                    desc.isEmpty() ? ("status=" + status) : desc, details, meta, "exitinfo");
                            synchronized (sCrashRecords) {
                                if (sCrashRecords.size() >= MAX_CRASH_RECORDS) sCrashRecords.remove(0);
                                sCrashRecords.add(cr);
                            }
                            addIncidentLockedSafe(new IncidentRecord(
                                    ts, "crash", "critical", culprit,
                                    "Краш клиента (ExitInfo)",
                                    desc.isEmpty() ? "Процесс завершился с Java-крашем (UEH не успел сохранить стек)." : desc,
                                    "Обычно это означает, что краш произошёл до загрузки плагина или сторонний обработчик перехватил UEH.",
                                    "ApplicationExitInfo.REASON_CRASH", details, "exitinfo"));
                            changed = true;
                        } else if (reason == 5) {
                            String culprit = "Unknown / Native (" + signalName(status) + ")";
                            CrashRecord cr = new CrashRecord(ts, "native", culprit, "ProcessExit:CRASH_NATIVE",
                                    signalName(status) + (desc.isEmpty() ? "" : (" — " + desc)), details, meta, "exitinfo");
                            synchronized (sCrashRecords) {
                                if (sCrashRecords.size() >= MAX_CRASH_RECORDS) sCrashRecords.remove(0);
                                sCrashRecords.add(cr);
                            }
                            addIncidentLockedSafe(new IncidentRecord(
                                    ts, "crash", "critical", culprit,
                                    "Нативный краш (" + signalName(status) + ")",
                                    "Нативный сбой процесса (C/C++/ART/Skia/libtgvoip). " + (desc.isEmpty() ? "" : desc),
                                    "Проверьте трассировку ниже на наличие сторонних .so библиотек или сбоев рендера/аудио.",
                                    "ApplicationExitInfo.REASON_CRASH_NATIVE", details, "exitinfo"));
                            changed = true;
                        } else if (reason == 6) {
                            addIncidentLockedSafe(new IncidentRecord(
                                    ts, "lag", "critical", "Unknown / ANR",
                                    "ANR (процесс убит системой)",
                                    desc.isEmpty() ? "Система завершила клиент из-за долгого зависания главного потока." : desc,
                                    "Изучите сопутствующие фризы UI перед этим моментом.",
                                    "ApplicationExitInfo.REASON_ANR", details, "exitinfo"));
                            changed = true;
                        } else if (reason == 3 || reason == 9) {
                            String title = reason == 3 ? "Убит из-за нехватки памяти (LOW_MEMORY)" : "Убит за избыточное потребление ресурсов";
                            addIncidentLockedSafe(new IncidentRecord(
                                    ts, "leak", "high", "System / Memory",
                                    title,
                                    "RSS=" + (rssKb / 1024L) + "MB, PSS=" + (pssKb / 1024L) + "MB, importance=" + importance + (desc.isEmpty() ? "" : (" · " + desc)),
                                    "Проверьте вкладку памяти и утечки экранов/подписок NotificationCenter.",
                                    "ApplicationExitInfo", details, "exitinfo"));
                            changed = true;
                        }

                        seenTs.add(ts);
                        seenArr.put(ts);
                        seenChanged = true;
                    }

                    if (seenChanged) {
                        JSONArray trimmed = new JSONArray();
                        int start = Math.max(0, seenArr.length() - 64);
                        for (int i = start; i < seenArr.length(); i++) trimmed.put(seenArr.optLong(i));
                        MaxTraceStore.writeTextAsync(MaxTraceStore.FILE_EXIT_SEEN, trimmed.toString());
                    }
                    if (changed) {
                        persistAllSync();
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "collectHistoricalExitCrashes err: " + t.getMessage());
                }
            }
        }, "MaxTrace-ExitInfo");
        t.setDaemon(true);
        t.start();
    }

    private static String signalName(int status) {
        switch (status) {
            case 4: return "SIGILL";
            case 5: return "SIGTRAP";
            case 6: return "SIGABRT";
            case 7: return "SIGBUS";
            case 8: return "SIGFPE";
            case 9: return "SIGKILL";
            case 11: return "SIGSEGV";
            case 15: return "SIGTERM";
            default: return "signal " + status;
        }
    }

    private static String readExitTraceSummary(Object info) {
        InputStream is = null;
        try {
            Object obj = info.getClass().getMethod("getTraceInputStream").invoke(info);
            if (!(obj instanceof InputStream)) return "";
            is = (InputStream) obj;
            byte[] buf = new byte[12288];
            int total = 0;
            while (total < buf.length) {
                int n = is.read(buf, total, buf.length - total);
                if (n <= 0) break;
                total += n;
            }
            if (total <= 0) return "";
            // Extract printable lines / .so references safely (works for both text ANR traces and protobuf tombstones)
            StringBuilder sb = new StringBuilder();
            StringBuilder cur = new StringBuilder();
            int kept = 0;
            for (int i = 0; i < total && kept < 40; i++) {
                int b = buf[i] & 0xFF;
                if (b >= 32 && b < 127) {
                    cur.append((char) b);
                } else {
                    if (cur.length() >= 10) {
                        String tok = cur.toString().trim();
                        if (tok.contains(".so") || tok.contains("org.telegram") || tok.contains("com.extera")
                                || tok.contains("chaquo") || tok.contains("SIG") || tok.contains("Abort")
                                || tok.contains("at ") || tok.contains("main\"")) {
                            if (sb.length() > 0) sb.append('\n');
                            sb.append(tok.length() > 140 ? tok.substring(0, 140) : tok);
                            kept++;
                        }
                    }
                    cur.setLength(0);
                }
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return "";
        } finally {
            if (is != null) {
                try { is.close(); } catch (Throwable ignored) {}
            }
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
                        if (sMemoryPressureRecords.size() >= MAX_MEM_RECORDS) sMemoryPressureRecords.remove(0);
                        sMemoryPressureRecords.add(new MemoryPressureRecord(now, level, javaUsed, javaMax, nativeHeap, lvlName));
                    }
                    sStoreDirty = true;

                    if (level == TRIM_MEMORY_RUNNING_CRITICAL || level == TRIM_MEMORY_COMPLETE) {
                        addIncident(new IncidentRecord(
                                now, "leak", "high", "Host / Plugins",
                                "Критическая нехватка памяти (" + lvlName + ")",
                                String.format(Locale.US, "Система предупредила о дефиците памяти: Java %d/%d МБ, Native %d МБ.",
                                        javaUsed / 1048576L, javaMax / 1048576L, nativeHeap / 1048576L),
                                "Проверьте утечки экранов, кэши изображений или большое число тяжёлых плагинов.",
                                "ComponentCallbacks2.onTrimMemory",
                                "",
                                MaxTraceStore.SESSION_ID
                        ), true);
                    } else if (level == TRIM_MEMORY_UI_HIDDEN) {
                        persistDirtyAsync();
                    }
                }

                @Override
                public void onConfigurationChanged(Configuration newConfig) {}

                @Override
                public void onLowMemory() {
                    onTrimMemory(TRIM_MEMORY_COMPLETE);
                }
            };
            appCtx.registerComponentCallbacks(cb);
            sAppContext = appCtx;
            sCompCallbacks = cb;
        } catch (Throwable t) {
            Log.e(TAG, "registerComponentCallbacks err", t);
        }
    }

    // ------------------------------------------------------------------
    // Record Management & Crash-Proof Persistence Sync
    // ------------------------------------------------------------------

    public static void addLagRecord(LagRecord rec) {
        synchronized (sLagRecords) {
            if (sLagRecords.size() >= MAX_LAG_RECORDS) sLagRecords.remove(0);
            sLagRecords.add(rec);
        }
        sStoreDirty = true;
    }

    private static void addIncidentLockedSafe(IncidentRecord rec) {
        synchronized (sIncidents) {
            if ("leak".equals(rec.category) && rec.where != null && !rec.where.isEmpty()) {
                for (int i = sIncidents.size() - 1; i >= Math.max(0, sIncidents.size() - 40); i--) {
                    IncidentRecord ex = sIncidents.get(i);
                    if ("leak".equals(ex.category) && rec.where.equals(ex.where)
                            && Math.abs(rec.timestamp - ex.timestamp) < 60000L) {
                        sIncidents.set(i, rec);
                        return;
                    }
                }
            }
            if (sIncidents.size() >= MAX_INCIDENTS) {
                int removeIdx = -1;
                for (int i = 0; i < sIncidents.size(); i++) {
                    if (!"crash".equals(sIncidents.get(i).category)) {
                        removeIdx = i;
                        break;
                    }
                }
                sIncidents.remove(removeIdx >= 0 ? removeIdx : 0);
            }
            sIncidents.add(rec);
        }
    }

    public static void addIncident(IncidentRecord rec, boolean urgentFlush) {
        addIncidentLockedSafe(rec);
        sStoreDirty = true;
        if (urgentFlush) {
            persistDirtyAsync();
        }
    }

    private static void restoreFromDisk() {
        try {
            List<JSONObject> crashes = MaxTraceStore.readList(MaxTraceStore.FILE_CRASHES);
            synchronized (sCrashRecords) {
                sCrashRecords.clear();
                for (JSONObject o : crashes) {
                    CrashRecord cr = CrashRecord.fromJson(o);
                    if (cr != null) sCrashRecords.add(cr);
                }
            }

            List<JSONObject> lags = MaxTraceStore.readList(MaxTraceStore.FILE_STALLS);
            synchronized (sLagRecords) {
                sLagRecords.clear();
                for (JSONObject o : lags) {
                    LagRecord lr = LagRecord.fromJson(o);
                    if (lr != null) sLagRecords.add(lr);
                }
            }

            List<JSONObject> mems = MaxTraceStore.readList(MaxTraceStore.FILE_MEM_PRESSURE);
            synchronized (sMemoryPressureRecords) {
                sMemoryPressureRecords.clear();
                for (JSONObject o : mems) {
                    MemoryPressureRecord mr = MemoryPressureRecord.fromJson(o);
                    if (mr != null) sMemoryPressureRecords.add(mr);
                }
            }

            List<JSONObject> cpus = MaxTraceStore.readList(MaxTraceStore.FILE_CPU_HOGS);
            synchronized (STATS_LOCK) {
                for (JSONObject o : cpus) {
                    String key = o.optString("key", "");
                    if (key.isEmpty()) continue;
                    BgThreadStat bs = new BgThreadStat(key, o.optString("threadName", key), o.optString("culprit", "Unknown"));
                    bs.spikes = o.optInt("spikes", 0);
                    bs.totalCpuMs = o.optLong("totalCpuMs", 0);
                    bs.peakCpuPct = o.optInt("peakCpuPct", 0);
                    bs.lastStack = o.optString("lastStack", "");
                    bs.lastAtMs = o.optLong("lastAtMs", 0);
                    sBgThreadStats.put(key, bs);
                }
            }

            List<JSONObject> incs = MaxTraceStore.readList(MaxTraceStore.FILE_INCIDENTS);
            synchronized (sIncidents) {
                sIncidents.clear();
                for (JSONObject o : incs) {
                    IncidentRecord ir = IncidentRecord.fromJson(o);
                    if (ir != null) sIncidents.add(ir);
                }
            }
            Log.i(TAG, "Restored persistent state: crashes=" + sCrashRecords.size()
                    + ", lags=" + sLagRecords.size() + ", incidents=" + sIncidents.size());
        } catch (Throwable t) {
            Log.e(TAG, "restoreFromDisk err", t);
        }
    }

    private static String serializeCrashes() {
        List<JSONObject> out = new ArrayList<JSONObject>();
        synchronized (sCrashRecords) {
            for (CrashRecord c : sCrashRecords) out.add(c.toJson());
        }
        return MaxTraceStore.listToJsonString(out, MAX_CRASH_RECORDS);
    }

    private static String serializeLags() {
        List<JSONObject> out = new ArrayList<JSONObject>();
        synchronized (sLagRecords) {
            for (LagRecord r : sLagRecords) out.add(r.toJson());
        }
        return MaxTraceStore.listToJsonString(out, MAX_LAG_RECORDS);
    }

    private static String serializeMemPressure() {
        List<JSONObject> out = new ArrayList<JSONObject>();
        synchronized (sMemoryPressureRecords) {
            for (MemoryPressureRecord m : sMemoryPressureRecords) out.add(m.toJson());
        }
        return MaxTraceStore.listToJsonString(out, MAX_MEM_RECORDS);
    }

    private static String serializeCpuHogs() {
        List<JSONObject> out = new ArrayList<JSONObject>();
        synchronized (STATS_LOCK) {
            for (BgThreadStat bs : sBgThreadStats.values()) {
                JSONObject o = new JSONObject();
                try {
                    o.put("key", bs.key);
                    o.put("threadName", bs.threadName);
                    o.put("culprit", bs.culprit);
                    o.put("spikes", bs.spikes);
                    o.put("totalCpuMs", bs.totalCpuMs);
                    o.put("peakCpuPct", bs.peakCpuPct);
                    o.put("lastStack", bs.lastStack != null ? bs.lastStack : "");
                    o.put("lastAtMs", bs.lastAtMs);
                    out.add(o);
                } catch (Throwable ignored) {}
            }
        }
        return MaxTraceStore.listToJsonString(out, 64);
    }

    private static String serializeIncidents() {
        List<JSONObject> out = new ArrayList<JSONObject>();
        synchronized (sIncidents) {
            for (IncidentRecord ir : sIncidents) out.add(ir.toJson());
        }
        return MaxTraceStore.listToJsonString(out, MAX_INCIDENTS);
    }

    public static void persistDirtyAsync() {
        sStoreDirty = false;
        MaxTraceStore.writeTextAsync(MaxTraceStore.FILE_CRASHES, serializeCrashes());
        MaxTraceStore.writeTextAsync(MaxTraceStore.FILE_STALLS, serializeLags());
        MaxTraceStore.writeTextAsync(MaxTraceStore.FILE_MEM_PRESSURE, serializeMemPressure());
        MaxTraceStore.writeTextAsync(MaxTraceStore.FILE_CPU_HOGS, serializeCpuHogs());
        MaxTraceStore.writeTextAsync(MaxTraceStore.FILE_INCIDENTS, serializeIncidents());
    }

    public static void persistAllSync() {
        sStoreDirty = false;
        MaxTraceStore.writeTextSync(MaxTraceStore.FILE_CRASHES, serializeCrashes());
        MaxTraceStore.writeTextSync(MaxTraceStore.FILE_STALLS, serializeLags());
        MaxTraceStore.writeTextSync(MaxTraceStore.FILE_MEM_PRESSURE, serializeMemPressure());
        MaxTraceStore.writeTextSync(MaxTraceStore.FILE_CPU_HOGS, serializeCpuHogs());
        MaxTraceStore.writeTextSync(MaxTraceStore.FILE_INCIDENTS, serializeIncidents());
    }

    // ------------------------------------------------------------------
    // Lifecycle & Python Bridge
    // ------------------------------------------------------------------

    private static void ensureMainLooper() {
        if (sMainHandler == null) {
            Looper looper = Looper.getMainLooper();
            sMainHandler = new Handler(looper);
            sMainThread = looper.getThread();
        }
    }

    public static synchronized void pyInit(boolean trackScreens, boolean trackLags, int lagThresholdMs) {
        sTrackScreens = trackScreens;
        sTrackLags = trackLags;
        sLagThresholdMs = Math.max(150, lagThresholdMs);

        if (sInitialized) return;
        sInitialized = true;

        ensureMainLooper();

        Context ctx = null;
        try {
            ctx = ApplicationLoader.applicationContext;
        } catch (Throwable ignored) {}
        MaxTraceStore.init(ctx);
        restoreFromDisk();

        PluginAttribution.refreshPluginCatalog();
        hookBaseFragment();
        hookBulletinFactory();
        hookBulletinShow();
        hookThreadStart();
        hookPluginsWatchdogExecution();
        hookNotificationCenter();
        hookConnectionsManager();
        hookRunOnUIThread();
        installUncaughtExceptionHandler();
        registerComponentCallbacks(ctx);
        collectHistoricalExitCrashes(ctx);
        scanCurrentSessionFileLog();
        scanCurrentPidLogcat();
        scheduleVisibleBulletinChecks();

        if (sTrackFps && sForeground) startFrameMonitor();
        if (sSamplerThread == null || !sSamplerThread.isAlive()) {
            sSamplerThread = new SamplerThread();
            sSamplerThread.start();
        }
        pollPluginControllerErrors();
        Log.i(TAG, "MaxTrace v" + VERSION + " initialized (persistent store + perf_profiler + M3 UI)");
    }

    public static synchronized void pySetExternalDir(String dirPath) {
        MaxTraceStore.setExternalMirrorDir(dirPath);
    }

    public static synchronized void pyUpdateSettings(boolean trackScreens, boolean trackLags, int lagThresholdMs) {
        sTrackScreens = trackScreens;
        sTrackLags = trackLags;
        sLagThresholdMs = Math.max(150, lagThresholdMs);
    }

    public static synchronized void pyUpdateProfilerConfig(boolean trackScreens, boolean trackLags, int lagThresholdMs, boolean trackCpu, boolean trackFps) {
        sTrackScreens = trackScreens;
        sTrackLags = trackLags;
        sLagThresholdMs = Math.max(150, lagThresholdMs);
        sTrackCpu = trackCpu;
        sTrackFps = trackFps;
        if (sInitialized) {
            if (sTrackFps && sForeground) startFrameMonitor();
            else stopFrameMonitor();
        }
    }

    public static synchronized void pySetForeground(boolean fg) {
        sForeground = fg;
        if (!sInitialized) return;
        if (fg && sTrackFps) {
            startFrameMonitor();
        } else {
            stopFrameMonitor();
            if (!fg) {
                persistDirtyAsync();
            }
        }
    }

    /**
     * Receives Python-side errors/verdicts (load fails, hook exceptions, asyncio fails, JNI globalrefs, ExitInfo)
     * and commits them directly into the unified persistent MaxTraceStore.
     */
    public static void pyReportIssue(String jsonStr) {
        if (jsonStr == null || jsonStr.isEmpty()) return;
        try {
            JSONObject o = new JSONObject(jsonStr);
            long ts = o.optLong("ts", System.currentTimeMillis());
            String cat = o.optString("cat", "err");
            String sev = o.optString("sev", "high");
            String culprit = o.optString("culprit", "Unknown");
            String title = o.optString("title", "Plugin Error");
            String reason = o.optString("reason", "");
            String advice = o.optString("advice", "");
            String where = o.optString("where", "");
            String details = o.optString("details", "");

            // Deduplicate identical recent entries (within 5s)
            synchronized (sIncidents) {
                for (int i = Math.max(0, sIncidents.size() - 12); i < sIncidents.size(); i++) {
                    IncidentRecord ex = sIncidents.get(i);
                    if (ex.culprit.equals(culprit) && ex.title.equals(title)
                            && Math.abs(ex.timestamp - ts) < 5000L) {
                        return;
                    }
                }
            }
            addIncident(new IncidentRecord(ts, cat, sev, culprit, title, reason, advice, where, details, MaxTraceStore.SESSION_ID), "critical".equals(sev));
        } catch (Throwable t) {
            Log.w(TAG, "pyReportIssue err", t);
        }
    }

    public static synchronized void pyUnload() {
        persistAllSync();
        stopFrameMonitor();
        if (sSamplerThread != null) {
            sSamplerThread.stopSampler();
            sSamplerThread = null;
        }
        for (XC_MethodHook.Unhook u : sHooks) {
            try { if (u != null) u.unhook(); } catch (Throwable ignored) {}
        }
        sHooks.clear();
        try {
            if (sCompCallbacks != null) {
                Context ctx = sAppContext != null ? sAppContext : ApplicationLoader.applicationContext;
                if (ctx != null) ctx.unregisterComponentCallbacks(sCompCallbacks);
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
        sOnRefreshCb = null;
        sOnSendLogsCb = null;
        sOnClearAllCb = null;
        sInitialized = false;
        Log.i(TAG, "MaxTrace unloaded cleanly (data saved)");
    }

    public static synchronized void pyStopWatchdog() {
        pyUnload();
    }

    public static void pyForceGC() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Runtime.getRuntime().gc();
                    System.gc();
                    Thread.sleep(60);
                    Runtime.getRuntime().gc();
                    System.gc();
                } catch (Throwable ignored) {}
            }
        }, "MaxTrace-GC");
        t.setDaemon(true);
        t.start();
    }

    public static void pyClearAllPersistent() {
        synchronized (sCrashRecords) { sCrashRecords.clear(); }
        synchronized (sLagRecords) { sLagRecords.clear(); }
        synchronized (sMemoryPressureRecords) { sMemoryPressureRecords.clear(); }
        synchronized (sIncidents) { sIncidents.clear(); }
        synchronized (sTrackedFragments) { sTrackedFragments.clear(); }
        synchronized (STATS_LOCK) {
            sStallStats.clear();
            sBgThreadStats.clear();
        }
        sPluginExecStats.clear();
        sReportedPluginErrors.clear();
        sTotalFrames.set(0);
        sJankFrames.set(0);
        sBigJankFrames.set(0);
        sMaxFrameMs = 0f;
        MaxTraceStore.clearAll();
    }

    public static void pyClearCrashes() {
        synchronized (sCrashRecords) { sCrashRecords.clear(); }
        sStoreDirty = true;
    }

    public static void pyClearMemoryPressure() {
        synchronized (sMemoryPressureRecords) { sMemoryPressureRecords.clear(); }
        sStoreDirty = true;
    }

    public static void pyClearLags() {
        synchronized (sLagRecords) { sLagRecords.clear(); }
        synchronized (STATS_LOCK) { sStallStats.clear(); }
        sStoreDirty = true;
    }

    public static void pyClearLeaks() {
        synchronized (sTrackedFragments) { sTrackedFragments.clear(); }
        sStoreDirty = true;
    }

    // ------------------------------------------------------------------
    // Dashboard & JSON Getters
    // ------------------------------------------------------------------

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
                    try { last = LaunchActivity.getLastFragment(); } catch (Throwable ignored) {}
                    if (last != null) {
                        last.presentFragment(fragment);
                        return;
                    }
                    if (LaunchActivity.instance != null) {
                        LaunchActivity.instance.presentFragment(fragment);
                    }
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

    static String getDashboardPayloadJson() { return sDashboardPayloadJson; }
    static boolean isDashboardRu() { return sDashboardIsRu; }
    static Runnable getOnRefreshCb() { return sOnRefreshCb; }
    static Runnable getOnSendLogsCb() { return sOnSendLogsCb; }
    static Runnable getOnClearAllCb() { return sOnClearAllCb; }

    public static String pyGetThreadOwner(long tid) {
        String owner = PluginAttribution.sThreadOwners.get(tid);
        return owner != null ? owner : "";
    }

    public static String pyGetThreadStatsJson() {
        JSONObject obj = new JSONObject();
        for (Map.Entry<Long, String> e : PluginAttribution.sThreadOwners.entrySet()) {
            try { obj.put(String.valueOf(e.getKey()), e.getValue()); } catch (Throwable ignored) {}
        }
        return obj.toString();
    }

    public static String pyGetNotificationStatsJson() {
        JSONObject obj = new JSONObject();
        for (Map.Entry<String, Integer> e : sObserverCounts.entrySet()) {
            try { obj.put(e.getKey(), e.getValue()); } catch (Throwable ignored) {}
        }
        return obj.toString();
    }

    public static String pyGetNotificationDetailsJson() {
        JSONObject root = new JSONObject();
        for (Map.Entry<String, ConcurrentHashMap<String, Integer>> p : sPluginObserverDetails.entrySet()) {
            JSONObject inner = new JSONObject();
            for (Map.Entry<String, Integer> ev : p.getValue().entrySet()) {
                if (ev.getValue() > 0) {
                    try { inner.put(ev.getKey(), ev.getValue()); } catch (Throwable ignored) {}
                }
            }
            if (inner.length() > 0) {
                try { root.put(p.getKey(), inner); } catch (Throwable ignored) {}
            }
        }
        return root.toString();
    }

    public static String pyGetNetworkStatsJson() {
        long now = System.currentTimeMillis();
        JSONObject root = new JSONObject();
        for (Map.Entry<String, NetworkPluginStats> entry : sNetworkStats.entrySet()) {
            NetworkPluginStats stats = entry.getValue();
            synchronized (stats) {
                int reqMin = 0;
                for (Long t : stats.requestTimestamps) {
                    if (now - t <= 60000L) reqMin++;
                }
                JSONObject o = new JSONObject();
                try {
                    o.put("total", stats.totalRequests);
                    o.put("lastMinute", reqMin);
                    o.put("lastType", stats.lastRequestType);
                    o.put("lastTime", stats.lastRequestTime);
                    root.put(entry.getKey(), o);
                } catch (Throwable ignored) {}
            }
        }
        return root.toString();
    }

    public static String pyGetLeaksJson() {
        long now = System.currentTimeMillis();
        JSONArray arr = new JSONArray();
        synchronized (sTrackedFragments) {
            Iterator<TrackedFragment> it = sTrackedFragments.iterator();
            while (it.hasNext()) {
                TrackedFragment tf = it.next();
                if (tf.ref.get() == null) {
                    it.remove();
                    continue;
                }
                long elapsed = now - tf.destroyTime;
                if (elapsed >= 10000L) {
                    JSONObject o = new JSONObject();
                    try {
                        o.put("className", tf.className);
                        o.put("culprit", tf.culprit);
                        o.put("elapsedSec", elapsed / 1000L);
                        o.put("destroyTime", tf.destroyTime);
                        arr.put(o);
                    } catch (Throwable ignored) {}
                }
            }
        }
        return arr.toString();
    }

    public static String pyGetLagsJson() {
        return serializeLags();
    }

    public static String pyGetCrashesJson() {
        return serializeCrashes();
    }

    public static String pyGetMemoryPressureJson() {
        return serializeMemPressure();
    }

    public static String pyGetSummaryJson() {
        int leaksCount = 0;
        long now = System.currentTimeMillis();
        synchronized (sTrackedFragments) {
            for (TrackedFragment tf : sTrackedFragments) {
                if (tf.ref.get() != null && (now - tf.destroyTime) >= 10000L) leaksCount++;
            }
        }
        int lagsCount;
        synchronized (sLagRecords) { lagsCount = sLagRecords.size(); }
        int crashesCount;
        synchronized (sCrashRecords) { crashesCount = sCrashRecords.size(); }
        int bgHotCount;
        synchronized (STATS_LOCK) { bgHotCount = sBgThreadStats.size(); }

        Runtime rt = Runtime.getRuntime();
        long javaUsedMb = (rt.totalMemory() - rt.freeMemory()) / 1048576L;
        long javaMaxMb = rt.maxMemory() / 1048576L;
        long nativeMb = Debug.getNativeHeapAllocatedSize() / 1048576L;

        JSONObject o = new JSONObject();
        try {
            o.put("leaksCount", leaksCount);
            o.put("lagsCount", lagsCount);
            o.put("crashesCount", crashesCount);
            o.put("incidentsCount", sIncidents.size());
            o.put("networkTrackedPlugins", sNetworkStats.size());
            o.put("trackedScreensCount", sTrackedFragments.size());
            o.put("trackedThreadsCount", PluginAttribution.sThreadOwners.size());
            o.put("fps", sCurrentFps);
            o.put("totalFrames", sTotalFrames.get());
            o.put("jankFrames", sJankFrames.get());
            o.put("bigJankFrames", sBigJankFrames.get());
            o.put("maxFrameMs", Math.round(sMaxFrameMs));
            o.put("javaUsedMb", javaUsedMb);
            o.put("javaMaxMb", javaMaxMb);
            o.put("nativeMb", nativeMb);
            o.put("hotBgThreads", bgHotCount);
        } catch (Throwable ignored) {}
        return o.toString();
    }

    // ------------------------------------------------------------------
    // Full Plugin Audit Helper (aggregates ALL telemetry sources)
    // ------------------------------------------------------------------

    public static List<PluginAttribution.HookAuditEntry> buildFullAuditSnapshot() {
        Map<String, Integer> stallsMap = new HashMap<String, Integer>();
        synchronized (STATS_LOCK) {
            for (StallStat ss : sStallStats.values()) {
                String k = PluginAttribution.stripPluginPrefix(ss.culprit);
                stallsMap.put(k, (stallsMap.containsKey(k) ? stallsMap.get(k) : 0) + ss.count);
            }
        }
        Map<String, Integer> crashesMap = new HashMap<String, Integer>();
        Map<String, Integer> leaksMap = new HashMap<String, Integer>();
        synchronized (sIncidents) {
            for (IncidentRecord ir : sIncidents) {
                String k = PluginAttribution.stripPluginPrefix(ir.culprit);
                if ("crash".equals(ir.category)) {
                    crashesMap.put(k, (crashesMap.containsKey(k) ? crashesMap.get(k) : 0) + 1);
                } else if ("leak".equals(ir.category)) {
                    leaksMap.put(k, (leaksMap.containsKey(k) ? leaksMap.get(k) : 0) + 1);
                }
            }
        }
        Map<String, int[]> cpuMap = new HashMap<String, int[]>();
        synchronized (STATS_LOCK) {
            for (BgThreadStat bs : sBgThreadStats.values()) {
                String k = PluginAttribution.stripPluginPrefix(bs.culprit);
                int[] cur = cpuMap.get(k);
                if (cur == null) cur = new int[]{0, 0};
                cur[0] += bs.spikes;
                cur[1] += (int) Math.min(Integer.MAX_VALUE, bs.totalCpuMs);
                cpuMap.put(k, cur);
            }
        }
        long now = System.currentTimeMillis();
        Map<String, Integer> netMap = new HashMap<String, Integer>();
        for (Map.Entry<String, NetworkPluginStats> e : sNetworkStats.entrySet()) {
            String k = PluginAttribution.stripPluginPrefix(e.getKey());
            int reqMin = 0;
            synchronized (e.getValue()) {
                for (Long t : e.getValue().requestTimestamps) {
                    if (now - t <= 60000L) reqMin++;
                }
            }
            netMap.put(k, reqMin);
        }
        Map<String, Integer> ncMap = new HashMap<String, Integer>();
        for (Map.Entry<String, Integer> e : sObserverCounts.entrySet()) {
            String k = PluginAttribution.stripPluginPrefix(e.getKey());
            ncMap.put(k, e.getValue());
        }

        return PluginAttribution.collectFullPluginAudit(stallsMap, crashesMap, leaksMap, cpuMap, netMap, ncMap, sPluginExecStats);
    }

    public static String pyGetFullReportText(boolean ru) {
        Runtime rt = Runtime.getRuntime();
        long javaUsedMb = (rt.totalMemory() - rt.freeMemory()) / 1048576L;
        long javaMaxMb = rt.maxMemory() / 1048576L;
        long nativeMb = Debug.getNativeHeapAllocatedSize() / 1048576L;
        long cpuMs = Process.getElapsedCpuTime();
        int tf = sTotalFrames.get();
        int jf = sJankFrames.get();
        int bjf = sBigJankFrames.get();
        float jankPct = tf > 0 ? (jf * 100f / tf) : 0f;

        StringBuilder sb = new StringBuilder();
        sb.append(ru ? "=== MaxTrace Полный Диагностический Отчёт (v" + VERSION + ") ===\n"
                : "=== MaxTrace Full Diagnostic Report (v" + VERSION + ") ===\n");
        sb.append(String.format(Locale.US,
                ru ? "FPS: %d | Макс. кадр: %.1f мс | Лаги (>24мс): %d/%d (%.1f%%) | >100мс: %d\n"
                        : "FPS: %d | Max frame: %.1f ms | Jank (>24ms): %d/%d (%.1f%%) | >100ms: %d\n",
                sCurrentFps, sMaxFrameMs, jf, tf, jankPct, bjf));
        sb.append(String.format(Locale.US,
                ru ? "Память Java: %d / %d МБ | Native: %d МБ | CPU процесса: %d мс | Потоков: %d\n"
                        : "Java Heap: %d / %d MB | Native: %d MB | Process CPU: %d ms | Threads: %d\n",
                javaUsedMb, javaMaxMb, nativeMb, cpuMs, Thread.activeCount()));

        // Top Plugin Audit
        List<PluginAttribution.HookAuditEntry> audits = buildFullAuditSnapshot();
        sb.append(ru ? "\n--- Аудит здоровья и хуков плагинов ---\n" : "\n--- Plugin Health & Hook Audit ---\n");
        if (audits.isEmpty()) {
            sb.append(ru ? "Проблемных плагинов не найдено.\n" : "No problematic plugins detected.\n");
        } else {
            for (int i = 0; i < Math.min(20, audits.size()); i++) {
                PluginAttribution.HookAuditEntry pa = audits.get(i);
                sb.append(String.format(Locale.US,
                        "%d) %s [score=%d, crashes=%d, stalls=%d, xposed=%d, events=%d, cpu=%dms, net=%d/m]\n",
                        i + 1, pa.pluginName, pa.score, pa.crashHits, pa.stallHits,
                        pa.xposedCount, pa.eventCount, pa.cpuTotalMs, pa.netReqPerMin));
                String advice = PluginAttribution.buildHookAdvice(pa, ru);
                if (!advice.isEmpty()) {
                    sb.append("   -> ").append(advice.replace("\n", "\n   -> ")).append('\n');
                }
            }
        }

        // Persisted Incidents (newest first)
        SimpleDateFormat sdf = new SimpleDateFormat("dd.MM HH:mm:ss", Locale.US);
        sb.append(ru ? "\n--- Последние инциденты (сохраняются после крашей) ---\n" : "\n--- Recent Persisted Incidents ---\n");
        synchronized (sIncidents) {
            if (sIncidents.isEmpty()) {
                sb.append(ru ? "Инцидентов пока нет.\n" : "No incidents recorded.\n");
            } else {
                int start = Math.max(0, sIncidents.size() - 25);
                for (int i = sIncidents.size() - 1; i >= start; i--) {
                    IncidentRecord ir = sIncidents.get(i);
                    String tStr = ir.timestamp > 0 ? sdf.format(new Date(ir.timestamp)) : "-";
                    sb.append(String.format(Locale.US,
                            "[%s][%s][%s] %s — %s\n   Причина: %s\n",
                            tStr, ir.isCurrentSession() ? "LIVE" : "PREV",
                            ir.severity.toUpperCase(Locale.US), ir.culprit, ir.title, ir.reason));
                    if (!ir.where.isEmpty()) sb.append("   Где: ").append(ir.where).append('\n');
                    if (!ir.advice.isEmpty()) sb.append("   Совет: ").append(ir.advice).append('\n');
                    if (!ir.details.isEmpty()) {
                        String[] lines = ir.details.split("\n");
                        for (int l = 0; l < Math.min(8, lines.length); l++) {
                            sb.append("     ").append(lines[l]).append('\n');
                        }
                    }
                }
            }
        }
        return sb.toString();
    }
}
