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
    public static final String VERSION = "1.2.1";
    public static final int VERSION_CODE = 18;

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
                        addIncident(new IncidentRecord(
                                now, "crash", "high", meta.displayLabel(),
                                "Ошибка загрузки/работы плагина: " + err.getClass().getSimpleName(),
                                String.valueOf(err.getMessage()),
                                "Плагин выбросил необработанное исключение при загрузке или работе в PythonPluginsEngine.",
                                meta.id + ".py",
                                stackStr,
                                MaxTraceStore.SESSION_ID
                        ), false);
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
                                Thread cur = Thread.currentThread();
                                String culprit = PluginAttribution.detectCulprit(cur, cur.getStackTrace());
                                if (PluginAttribution.isPluginCulprit(culprit)) {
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
                                Thread cur = Thread.currentThread();
                                String culprit = PluginAttribution.detectCulprit(cur, cur.getStackTrace());
                                if (PluginAttribution.isPluginCulprit(culprit)) {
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
                        synchronized (sIncidents) {
                            if (sIncidents.size() >= MAX_INCIDENTS) sIncidents.remove(0);
                            sIncidents.add(inc);
                        }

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

    public static void addIncident(IncidentRecord rec, boolean urgentFlush) {
        synchronized (sIncidents) {
            if (sIncidents.size() >= MAX_INCIDENTS) sIncidents.remove(0);
            sIncidents.add(rec);
        }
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
        hookThreadStart();
        hookPluginsWatchdogExecution();
        hookNotificationCenter();
        hookConnectionsManager();
        hookRunOnUIThread();
        installUncaughtExceptionHandler();
        registerComponentCallbacks(ctx);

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
