package com.exteraplugins.MaxTrace;

import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Deep plugin attribution and static+dynamic hook auditing for exteraGram / ayuGram.
 * Combines PluginsController metadata, PluginsWatchdog executing/frozen tracking,
 * LSPHooker/Xposed/Event hook mapping, Chaquopy frame matching, and thread ownership.
 */
public final class PluginAttribution {
    private static final String TAG = "MaxTraceAttr";

    public static final class PluginMeta {
        public final String id;
        public String name;
        public String author;
        public String version;
        public boolean enabled;
        public boolean notResponding;
        public Throwable loadOrRuntimeError;

        public PluginMeta(String id) {
            this.id = id;
            this.name = id;
            this.author = "";
            this.version = "";
        }

        public String displayLabel() {
            if (name != null && !name.isEmpty() && !name.equals(id)) {
                return name + " (" + id + ")";
            }
            return id;
        }
    }

    public static final class HookAuditEntry {
        public final String pluginId;
        public final String pluginName;
        public int xposedCount;
        public int eventCount;
        public int execCalls;
        public long execTotalMs;
        public long execMaxMs;
        public int stallHits;
        public int crashHits;
        public int leakHits;
        public int cpuSpikes;
        public long cpuTotalMs;
        public int netReqPerMin;
        public int ncObservers;
        public int score;
        public boolean notResponding;
        public String errorSummary = "";

        public final List<String> criticalHooks = new ArrayList<String>();
        public final List<String> highHooks = new ArrayList<String>();
        public final List<String> warnHooks = new ArrayList<String>();
        public final List<String> allHooks = new ArrayList<String>();

        public HookAuditEntry(String pluginId, String pluginName) {
            this.pluginId = pluginId;
            this.pluginName = pluginName;
        }
    }

    public static final Map<String, PluginMeta> sKnownMeta = new ConcurrentHashMap<String, PluginMeta>();
    public static final Map<Long, String> sThreadOwners = new ConcurrentHashMap<Long, String>();
    private static final int MAX_THREAD_OWNERS = 600;

    // Reflection caches for PluginsController & PluginsWatchdog
    private static volatile boolean sCtrlChecked = false;
    private static Object sPluginsController = null;
    private static Object sWatchdogObj = null;
    private static Map<?, ?> sPluginsMap = null;
    private static Map<?, ?> sHooksMap = null;
    private static Map<?, ?> sExecutingMap = null;
    private static Map<?, ?> sFrozenMap = null;

    private static volatile Method sGetHookedMemberMethod = null;
    private static volatile boolean sGetHookedMemberChecked = false;
    private static volatile Field sPartialHandleField = null;
    private static volatile boolean sPartialChecked = false;
    private static volatile Method sPartialGetTargetMethod = null;
    private static volatile Method sPartialGetMemberMethod = null;
    private static volatile Field sExecPluginIdField = null;
    private static volatile Method sExecGetPluginIdMethod = null;

    // TTL cache for LSPHooker_<method> -> suspect plugin IDs (avoids reflecting hooksMap on every add/removeObserver)
    private static final long SUSPECTS_CACHE_TTL_MS = 5000L;
    private static volatile Map<String, String> sSuspectsByMethodCache = Collections.emptyMap();
    private static volatile long sSuspectsCacheAtMs = 0L;
    private static volatile int sSuspectsCacheHooksSize = -1;
    private static final Object sSuspectsCacheLock = new Object();

    private PluginAttribution() {}

    public static Object getPluginsController() {
        if (!sCtrlChecked || sPluginsController == null) {
            sCtrlChecked = true;
            try {
                Class<?> pcCls = Class.forName("com.exteragram.messenger.plugins.PluginsController");
                Object pc = null;
                try {
                    Object comp = pcCls.getField("Companion").get(null);
                    if (comp != null) {
                        pc = comp.getClass().getMethod("getInstance").invoke(comp);
                    }
                } catch (Throwable ignored) {}
                if (pc == null) {
                    try {
                        pc = pcCls.getMethod("getInstance").invoke(null);
                    } catch (Throwable ignored) {}
                }
                sPluginsController = pc;
                if (pc != null) {
                    try {
                        Method mGetPlugins = pcCls.getMethod("getPlugins");
                        Object pMap = mGetPlugins.invoke(pc);
                        if (pMap instanceof Map) sPluginsMap = (Map<?, ?>) pMap;
                    } catch (Throwable ignored) {
                        try {
                            Field fP = pcCls.getDeclaredField("plugins");
                            fP.setAccessible(true);
                            Object pMap = fP.get(pc);
                            if (pMap instanceof Map) sPluginsMap = (Map<?, ?>) pMap;
                        } catch (Throwable ignored2) {}
                    }
                    try {
                        Field fH = pcCls.getDeclaredField("hooks");
                        fH.setAccessible(true);
                        Object hObj = fH.get(pc);
                        if (hObj instanceof Map) sHooksMap = (Map<?, ?>) hObj;
                    } catch (Throwable ignored) {}
                    try {
                        Object wd = null;
                        try {
                            wd = pcCls.getMethod("getWatchdog").invoke(pc);
                        } catch (Throwable ignored) {
                            Field fW = pcCls.getDeclaredField("watchdog");
                            fW.setAccessible(true);
                            wd = fW.get(pc);
                        }
                        sWatchdogObj = wd;
                        if (wd != null) {
                            try {
                                Field fE = wd.getClass().getDeclaredField("executingPlugins");
                                fE.setAccessible(true);
                                Object eObj = fE.get(wd);
                                if (eObj instanceof Map) sExecutingMap = (Map<?, ?>) eObj;
                            } catch (Throwable ignored) {}
                            try {
                                Field fF = wd.getClass().getDeclaredField("frozenExecutions");
                                fF.setAccessible(true);
                                Object frObj = fF.get(wd);
                                if (frObj instanceof Map) sFrozenMap = (Map<?, ?>) frObj;
                            } catch (Throwable ignored) {}
                        }
                    } catch (Throwable ignored) {}
                }
            } catch (Throwable t) {
                Log.w(TAG, "PluginsController init skipped: " + t.getMessage());
            }
        }
        return sPluginsController;
    }

    public static Object getWatchdogObject() {
        getPluginsController();
        return sWatchdogObj;
    }

    public static Map<?, ?> getHooksMap() {
        getPluginsController();
        return sHooksMap;
    }

    public static Map<?, ?> getFrozenExecutionsMap() {
        getPluginsController();
        return sFrozenMap;
    }

    public static void refreshPluginCatalog() {
        getPluginsController();
        Map<?, ?> pMap = sPluginsMap;
        if (pMap == null) return;
        try {
            for (Map.Entry<?, ?> e : pMap.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) continue;
                String id = String.valueOf(e.getKey());
                Object pObj = e.getValue();
                PluginMeta meta = sKnownMeta.get(id);
                if (meta == null) {
                    meta = new PluginMeta(id);
                    sKnownMeta.put(id, meta);
                }
                try { meta.name = safeCallStr(pObj, "getName", id); } catch (Throwable ignored) {}
                try { meta.author = safeCallStr(pObj, "getAuthor", ""); } catch (Throwable ignored) {}
                try { meta.version = safeCallStr(pObj, "getVersion", ""); } catch (Throwable ignored) {}
                try {
                    Object en = pObj.getClass().getMethod("isEnabled").invoke(pObj);
                    if (en instanceof Boolean) meta.enabled = ((Boolean) en).booleanValue();
                } catch (Throwable ignored) {}
                try {
                    Object nr = pObj.getClass().getMethod("isNotResponding").invoke(pObj);
                    if (nr instanceof Boolean) meta.notResponding = ((Boolean) nr).booleanValue();
                } catch (Throwable ignored) {}
                try {
                    Object err = pObj.getClass().getMethod("getError").invoke(pObj);
                    meta.loadOrRuntimeError = (err instanceof Throwable) ? (Throwable) err : null;
                } catch (Throwable ignored) {}
                if (meta.loadOrRuntimeError == null) {
                    try {
                        Field fe = pObj.getClass().getDeclaredField("error");
                        fe.setAccessible(true);
                        Object err = fe.get(pObj);
                        if (err instanceof Throwable) meta.loadOrRuntimeError = (Throwable) err;
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
    }

    public static Map<String, String> readEnginePluginErrorMessages() {
        HashMap<String, String> out = new HashMap<String, String>();
        try {
            Class<?> engCls = Class.forName("com.exteragram.messenger.plugins.PythonPluginsEngine");
            Object eng = null;
            try {
                eng = engCls.getMethod("getInstance").invoke(null);
            } catch (Throwable ignored) {
                try {
                    Object comp = engCls.getField("Companion").get(null);
                    if (comp != null) eng = comp.getClass().getMethod("getInstance").invoke(comp);
                } catch (Throwable ignored2) {}
            }
            if (eng == null) {
                Object pc = getPluginsController();
                if (pc != null) {
                    try {
                        Field fEngines = pc.getClass().getDeclaredField("engines");
                        fEngines.setAccessible(true);
                        Object mObj = fEngines.get(pc);
                        if (mObj instanceof Map) {
                            for (Object v : ((Map<?, ?>) mObj).values()) {
                                if (v != null && v.getClass().getName().contains("PythonPluginsEngine")) {
                                    eng = v;
                                    break;
                                }
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            }
            if (eng == null) return out;
            Field fInst = eng.getClass().getDeclaredField("pluginInstances");
            fInst.setAccessible(true);
            Object mapObj = fInst.get(eng);
            if (!(mapObj instanceof Map)) return out;
            for (Map.Entry<?, ?> e : ((Map<?, ?>) mapObj).entrySet()) {
                if (e.getKey() == null || e.getValue() == null) continue;
                String pid = String.valueOf(e.getKey());
                if (Main.TAG.equals(pid)) continue;
                Object pyObj = e.getValue();
                try {
                    Object errObj = pyObj.getClass().getMethod("callAttr", String.class, Object[].class)
                            .invoke(pyObj, "get", new Object[]{"error_message"});
                    if (errObj != null) {
                        String msg = String.valueOf(errObj);
                        if (!msg.isEmpty() && !"None".equals(msg) && !"null".equals(msg)) {
                            out.put(pid, msg);
                        }
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private static String safeCallStr(Object obj, String method, String fallback) {
        try {
            Object v = obj.getClass().getMethod(method).invoke(obj);
            if (v instanceof String && !((String) v).isEmpty()) return (String) v;
        } catch (Throwable ignored) {}
        return fallback;
    }

    public static String prettyPlugin(String rawId) {
        if (rawId == null || rawId.isEmpty()) return "Unknown";
        String clean = stripPluginPrefix(rawId);
        PluginMeta meta = sKnownMeta.get(clean);
        if (meta != null && meta.name != null && !meta.name.isEmpty() && !meta.name.equals(clean)) {
            return meta.name + " (" + clean + ")";
        }
        return rawId;
    }

    public static String stripPluginPrefix(String s) {
        if (s == null) return "";
        String t = s.trim();
        if (t.startsWith("Plugin: ")) t = t.substring(8);
        else if (t.startsWith("Python: ")) t = t.substring(8);
        int paren = t.lastIndexOf(" (");
        if (paren > 0 && t.endsWith(")")) {
            String inside = t.substring(paren + 2, t.length() - 1).trim();
            if (!inside.isEmpty()) return inside;
        }
        return t;
    }

    public static void registerThreadOwner(Thread t, String owner) {
        if (t == null || owner == null || owner.isEmpty()) return;
        if (sThreadOwners.size() >= MAX_THREAD_OWNERS) {
            int toRm = MAX_THREAD_OWNERS / 3;
            java.util.Iterator<Long> it = sThreadOwners.keySet().iterator();
            while (it.hasNext() && toRm > 0) {
                it.next();
                it.remove();
                toRm--;
            }
        }
        sThreadOwners.put(t.getId(), owner);
    }

    /**
     * Reads PluginsWatchdog.executingPlugins for a given Thread.
     * Supports both current ExecutionInfo and legacy ArrayDeque<ExecutionInfo> layouts.
     */
    public static String getExecutingPluginId(Thread thread) {
        if (thread == null) return null;
        getPluginsController();
        Map<?, ?> map = sExecutingMap;
        if (map == null || map.isEmpty()) return null;
        try {
            Object val = map.get(thread);
            if (val instanceof ArrayDeque) {
                ArrayDeque<?> dq = (ArrayDeque<?>) val;
                synchronized (dq) {
                    val = dq.peekLast();
                }
            }
            if (val == null) return null;
            String pid = extractPluginIdFromExecutionInfo(val);
            if (pid != null && !pid.isEmpty() && !Main.TAG.equals(pid)) {
                return pid;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public static String extractPluginIdFromExecutionInfo(Object execInfo) {
        if (execInfo == null) return null;
        try {
            if (sExecGetPluginIdMethod == null) {
                try {
                    Method m = execInfo.getClass().getMethod("getPluginId");
                    m.setAccessible(true);
                    sExecGetPluginIdMethod = m;
                } catch (Throwable ignored) {}
            }
            if (sExecGetPluginIdMethod != null) {
                Object res = sExecGetPluginIdMethod.invoke(execInfo);
                if (res instanceof String) return (String) res;
            }
            if (sExecPluginIdField == null) {
                Field f = execInfo.getClass().getDeclaredField("pluginId");
                f.setAccessible(true);
                sExecPluginIdField = f;
            }
            Object pid = sExecPluginIdField.get(execInfo);
            if (pid instanceof String) return (String) pid;
        } catch (Throwable ignored) {}
        return null;
    }

    public static Member extractHookedMember(Object rec) {
        if (rec == null) return null;
        String clsName = rec.getClass().getSimpleName();
        if ("XposedHookRecord".equals(clsName)) {
            try {
                Method m = sGetHookedMemberMethod;
                if (m == null && !sGetHookedMemberChecked) {
                    sGetHookedMemberChecked = true;
                    m = rec.getClass().getMethod("getHookedMember");
                    m.setAccessible(true);
                    sGetHookedMemberMethod = m;
                }
                if (m != null) {
                    Object memberObj = m.invoke(rec);
                    if (memberObj instanceof Member) return (Member) memberObj;
                }
            } catch (Throwable ignored) {}
            return null;
        }
        if ("PartialHookRecord".equals(clsName)) {
            try {
                Field fh = sPartialHandleField;
                if (fh == null && !sPartialChecked) {
                    sPartialChecked = true;
                    fh = rec.getClass().getDeclaredField("handle");
                    fh.setAccessible(true);
                    sPartialHandleField = fh;
                }
                if (fh != null) {
                    Object handle = fh.get(rec);
                    if (handle != null) {
                        Method gt = sPartialGetTargetMethod;
                        if (gt == null) {
                            gt = handle.getClass().getMethod("getTarget");
                            gt.setAccessible(true);
                            sPartialGetTargetMethod = gt;
                        }
                        Object target = gt.invoke(handle);
                        if (target != null) {
                            Method gm = sPartialGetMemberMethod;
                            if (gm == null) {
                                gm = target.getClass().getMethod("getMember");
                                gm.setAccessible(true);
                                sPartialGetMemberMethod = gm;
                            }
                            Object memObj = gm.invoke(target);
                            if (memObj instanceof Member) return (Member) memObj;
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    /**
     * Resolves an LSPHooker_<method> name back to all plugins that hooked <method>.
     * Uses a short TTL cache to avoid scanning PluginsController.hooks via reflection on hot UI paths.
     */
    public static String findSuspectsForHookedMethod(String methodName) {
        if (methodName == null || methodName.isEmpty()) return null;
        Map<?, ?> hooksMap = getHooksMap();
        if (hooksMap == null || hooksMap.isEmpty()) return null;
        long now = System.currentTimeMillis();
        int curSize = hooksMap.size();
        Map<String, String> cache = sSuspectsByMethodCache;
        if (now - sSuspectsCacheAtMs > SUSPECTS_CACHE_TTL_MS || curSize != sSuspectsCacheHooksSize) {
            synchronized (sSuspectsCacheLock) {
                now = System.currentTimeMillis();
                if (now - sSuspectsCacheAtMs > SUSPECTS_CACHE_TTL_MS || curSize != sSuspectsCacheHooksSize) {
                    HashMap<String, LinkedHashSet<String>> tmp = new HashMap<String, LinkedHashSet<String>>();
                    try {
                        for (Map.Entry<?, ?> e : hooksMap.entrySet()) {
                            if (!(e.getKey() instanceof String) || !(e.getValue() instanceof Collection)) continue;
                            String pid = (String) e.getKey();
                            if (Main.TAG.equals(pid)) continue;
                            for (Object rec : (Collection<?>) e.getValue()) {
                                Member mem = extractHookedMember(rec);
                                if (mem != null) {
                                    String mName = mem.getName();
                                    if (mName != null && !mName.isEmpty()) {
                                        LinkedHashSet<String> set = tmp.get(mName);
                                        if (set == null) {
                                            set = new LinkedHashSet<String>();
                                            tmp.put(mName, set);
                                        }
                                        set.add(pid);
                                    }
                                }
                            }
                        }
                    } catch (Throwable ignored) {}
                    HashMap<String, String> built = new HashMap<String, String>(tmp.size());
                    for (Map.Entry<String, LinkedHashSet<String>> e : tmp.entrySet()) {
                        StringBuilder sb = new StringBuilder();
                        for (String s : e.getValue()) {
                            if (sb.length() > 0) sb.append(", ");
                            sb.append(s);
                        }
                        built.put(e.getKey(), sb.toString());
                    }
                    cache = built;
                    sSuspectsByMethodCache = cache;
                    sSuspectsCacheAtMs = now;
                    sSuspectsCacheHooksSize = curSize;
                } else {
                    cache = sSuspectsByMethodCache;
                }
            }
        }
        return cache.get(methodName);
    }

    public static boolean isLikelyPluginClass(String clsName) {
        if (clsName == null) return false;
        if (clsName.startsWith("com.exteraplugins.MaxTrace")) return false;
        return clsName.contains("chaquo")
                || clsName.contains("exteraplugins")
                || clsName.contains("maxplugins")
                || clsName.contains("PyObject")
                || clsName.contains("ayugram.plugins")
                || clsName.contains("exteragram.plugins")
                || clsName.startsWith("plugins.")
                || clsName.startsWith("$Proxy")
                || clsName.contains(".$Proxy");
    }

    private static String extractSegmentAfter(String cls, String prefix) {
        int start = prefix.length();
        if (cls.length() <= start) return cls;
        int end = cls.indexOf('.', start);
        return end > start ? cls.substring(start, end) : cls.substring(start);
    }

    private static String formatPluginLabel(String rawId, String kindPrefix) {
        if (rawId == null || rawId.isEmpty()) return "Unknown";
        PluginMeta meta = sKnownMeta.get(rawId);
        String pName = (meta != null && meta.name != null && !meta.name.isEmpty()) ? meta.name : null;
        if (pName != null && !pName.equals(rawId)) {
            return kindPrefix + pName + " (" + rawId + ")";
        }
        return kindPrefix + rawId;
    }

    /**
     * Best-effort culprit detection combining Watchdog executingPlugins, StackTrace, Chaquopy frames,
     * LSPHooker method mapping, and Thread ownership registry.
     */
    public static String detectCulprit(Thread thread, StackTraceElement[] stack) {
        // 1. Live executingPlugins from PluginsWatchdog (highest accuracy for Cython/Chaquopy/hooks)
        String activePid = getExecutingPluginId(thread);
        if (activePid != null && !activePid.isEmpty()) {
            return formatPluginLabel(activePid, "Plugin: ");
        }

        // 2. Stacktrace inspection
        ArrayList<String> lspMethodNames = null;
        if (stack != null) {
            for (StackTraceElement elem : stack) {
                String cls = elem.getClassName();
                if (cls == null) continue;
                if (cls.startsWith("com.exteraplugins.MaxTrace")) continue;

                if (cls.startsWith("LSPHooker_")) {
                    String mn = elem.getMethodName();
                    if (mn != null && !mn.isEmpty()) {
                        if (lspMethodNames == null) lspMethodNames = new ArrayList<String>();
                        if (!lspMethodNames.contains(mn)) lspMethodNames.add(mn);
                    }
                }
                if (cls.startsWith("com.exteraplugins.")) {
                    return formatPluginLabel(extractSegmentAfter(cls, "com.exteraplugins."), "Plugin: ");
                }
                if (cls.startsWith("com.ayugram.plugins.")) {
                    return formatPluginLabel(extractSegmentAfter(cls, "com.ayugram.plugins."), "Plugin: ");
                }
                if (cls.startsWith("plugins.")) {
                    return formatPluginLabel(extractSegmentAfter(cls, "plugins."), "Plugin: ");
                }
                if (cls.startsWith("com.exteragram.plugins.")) {
                    return formatPluginLabel(extractSegmentAfter(cls, "com.exteragram.plugins."), "Plugin: ");
                }

                String file = elem.getFileName();
                if (file != null && file.endsWith(".py")) {
                    String base = file;
                    if (base.contains("/")) base = base.substring(base.lastIndexOf('/') + 1);
                    if (base.contains("\\")) base = base.substring(base.lastIndexOf('\\') + 1);
                    if (!base.equals("python.py") && !base.equals("base_plugin.py") && !base.equals("MaxTrace.py")
                            && !base.startsWith("_")) {
                        String pId = base.endsWith(".py") ? base.substring(0, base.length() - 3) : base;
                        return formatPluginLabel(pId, "Python: ");
                    }
                }
            }
        }

        // 3. Thread ownership map (threads spawned by plugins)
        if (thread != null) {
            String owned = sThreadOwners.get(thread.getId());
            if (owned != null && !owned.isEmpty()) {
                return owned;
            }
        }

        // 4. Resolve ALL LSPHooker_<method> frames against PluginsController.hooks
        if (lspMethodNames != null && !lspMethodNames.isEmpty()) {
            for (String mn : lspMethodNames) {
                String suspects = findSuspectsForHookedMethod(mn);
                if (suspects != null && !suspects.isEmpty()) {
                    String[] parts = suspects.split(",");
                    if (parts.length == 1) {
                        return formatPluginLabel(parts[0].trim(), "Hook [" + mn + "]: ");
                    }
                    StringBuilder sb = new StringBuilder();
                    int show = Math.min(parts.length, 3);
                    for (int i = 0; i < show; i++) {
                        if (i > 0) sb.append(", ");
                        sb.append(prettyPlugin(parts[i].trim()));
                    }
                    if (parts.length > show) sb.append(" +").append(parts.length - show);
                    return "Hook [" + mn + "]: " + sb.toString();
                }
            }
        }

        // 5. Generic technical classification
        if (stack != null) {
            for (StackTraceElement elem : stack) {
                String cls = elem.getClassName();
                if (cls == null || cls.startsWith("com.exteraplugins.MaxTrace")) continue;
                if (cls.contains("chaquo") || cls.contains("elyxcore") || cls.contains("python")) {
                    return "Python Engine (" + elem.getMethodName() + ")";
                }
                if (cls.contains("xposed") || cls.contains("XposedBridge") || cls.startsWith("LSPHooker_")) {
                    return "Xposed Hook (" + elem.getMethodName() + ")";
                }
                if (cls.contains("SQLite") || cls.contains("SQLiteDatabase")) {
                    return "Database I/O on UI thread";
                }
                if (cls.contains("FinalizerDaemon") || cls.contains("ReferenceQueueDaemon")) {
                    return "GC / Finalizer daemon";
                }
            }
            for (StackTraceElement elem : stack) {
                String cls = elem.getClassName();
                if (cls != null && !cls.startsWith("com.exteraplugins.MaxTrace") && !cls.startsWith("java.lang.Thread")) {
                    return "Host UI: " + shortClassName(cls) + "." + elem.getMethodName();
                }
            }
        }
        return "Unknown";
    }

    public static String detectCulpritFromThrowable(Thread thread, Throwable t) {
        if (t == null) return "Unknown";
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth < 12) {
            String cul = detectCulprit(thread, cur.getStackTrace());
            if (cul != null && !cul.equals("Unknown") && !cul.startsWith("Host UI")) {
                return cul;
            }
            cur = cur.getCause();
            depth++;
        }
        return detectCulprit(thread, t.getStackTrace());
    }

    public static String formatHookSuspectsForThrowable(Throwable t) {
        if (t == null) return "";
        StringBuilder sb = new StringBuilder();
        LinkedHashSet<String> seenMethods = new LinkedHashSet<String>();
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth < 12) {
            StackTraceElement[] st = cur.getStackTrace();
            if (st != null) {
                for (StackTraceElement el : st) {
                    String cls = el.getClassName();
                    if (cls != null && cls.startsWith("LSPHooker_")) {
                        String mn = el.getMethodName();
                        if (mn != null && !mn.isEmpty() && seenMethods.add(mn)) {
                            String suspects = findSuspectsForHookedMethod(mn);
                            if (sb.length() > 0) sb.append('\n');
                            sb.append("Hooked ").append(mn).append(" -> ")
                                    .append((suspects != null && !suspects.isEmpty()) ? suspects : "unresolved");
                        }
                    }
                }
            }
            cur = cur.getCause();
            depth++;
        }
        return sb.toString();
    }

    public static boolean isPluginCulprit(String culprit) {
        if (culprit == null) return false;
        return culprit.startsWith("Plugin: ")
                || culprit.startsWith("Python: ")
                || culprit.startsWith("Hook [");
    }

    public static String shortClassName(String cls) {
        if (cls == null) return "?";
        int idx = cls.lastIndexOf('.');
        return idx >= 0 ? cls.substring(idx + 1) : cls;
    }

    // ------------------------------------------------------------------
    // Hook Risk Classification (integrated from perf_profiler)
    // ------------------------------------------------------------------

    public static int classifyHookRisk(String memberName) {
        if (memberName == null) return 0;
        if ("onDraw".equals(memberName)
                || "dispatchDraw".equals(memberName)
                || "draw".equals(memberName)
                || "onMeasure".equals(memberName)
                || "onLayout".equals(memberName)
                || "drawChatForegroundElements".equals(memberName)
                || "drawAvatarWithStory".equals(memberName)
                || "drawMessage".equals(memberName)) {
            return 3; // CRITICAL: frame render path (60-120Hz)
        }
        if ("postNotificationName".equals(memberName)
                || "setText".equals(memberName)
                || "isSendingCallback".equals(memberName)
                || "updateCounters".equals(memberName)
                || "bindView".equals(memberName)
                || "setMessageObject".equals(memberName)
                || "onTouchEvent".equals(memberName)
                || "onInterceptTouchEvent".equals(memberName)
                || "getChatFull".equals(memberName)
                || "sendMessage".equals(memberName)) {
            return 2; // HIGH: hot UI / frequent path
        }
        return 0;
    }

    public static boolean isHeavyEventName(String hookName) {
        if (hookName == null) return false;
        return hookName.contains("processUpdates")
                || hookName.contains("UserStatus")
                || hookName.contains("UserTyping")
                || hookName.contains("NewMessage")
                || hookName.contains("NewChannelMessage")
                || hookName.contains("ReadHistory")
                || hookName.contains("ChatParticipant");
    }

    public static String buildHookAdvice(HookAuditEntry e, boolean ru) {
        StringBuilder sb = new StringBuilder();
        if (!e.criticalHooks.isEmpty()) {
            sb.append(ru
                    ? "Рендер-хуки (" + joinLimit(e.criticalHooks, 4) + ") выполняются на каждом кадре 60-120 раз/сек — главная причина падения FPS и дёрганой прокрутки. Стоит вынести логику из onDraw/onMeasure или кэшировать вычисления.\n"
                    : "Render hooks (" + joinLimit(e.criticalHooks, 4) + ") run every frame at 60-120Hz, causing FPS drops and scroll jank. Move logic out of draw/measure or cache values.\n");
        }
        if (!e.highHooks.isEmpty()) {
            sb.append(ru
                    ? "Горячие UI-хуки (" + joinLimit(e.highHooks, 4) + ") срабатывают при каждом обновлении чата/ячейки — любые синхронные операции в них тормозят интерфейс.\n"
                    : "Hot UI hooks (" + joinLimit(e.highHooks, 4) + ") fire frequently during chat/list updates; blocking work there stalls the UI thread.\n");
        }
        if (!e.warnHooks.isEmpty()) {
            sb.append(ru
                    ? "Тяжёлые TL/JNI события (" + joinLimit(e.warnHooks, 4) + ") — возможна лишняя нагрузка через Chaquopy при каждом апдейте.\n"
                    : "Heavy TL/JNI events (" + joinLimit(e.warnHooks, 4) + ") can cause overhead across the Chaquopy bridge on every update.\n");
        }
        if (e.cpuSpikes > 0) {
            sb.append(ru
                    ? "Обнаружены всплески фонового CPU (" + e.cpuSpikes + "x, суммарно " + e.cpuTotalMs + " мс) — проверьте циклы polling или тяжелую обработку в потоках.\n"
                    : "Background CPU spikes detected (" + e.cpuSpikes + "x, total " + e.cpuTotalMs + "ms) — check tight polling loops or heavy background tasks.\n");
        }
        if (e.ncObservers > 8) {
            sb.append(ru
                    ? "Большое число подписок NotificationCenter (" + e.ncObservers + ") — убедитесь, что removeObserver вызывается при закрытии экранов/выгрузке.\n"
                    : "High active NotificationCenter observers (" + e.ncObservers + ") — verify removeObserver is called cleanly.\n");
        }
        if (e.netReqPerMin >= 30) {
            sb.append(ru
                    ? "Слишком частые сетевые запросы (" + e.netReqPerMin + "/мин) — риск получить FloodWait от серверов Telegram.\n"
                    : "Excessive network calls (" + e.netReqPerMin + "/min) — high FloodWait risk.\n");
        }
        if (e.errorSummary != null && !e.errorSummary.isEmpty()) {
            sb.append(ru ? "Ошибка движка: " + e.errorSummary : "Engine error: " + e.errorSummary);
        }
        return sb.toString().trim();
    }

    public static List<HookAuditEntry> collectFullPluginAudit(
            Map<String, Integer> stallsByPlugin,
            Map<String, Integer> crashesByPlugin,
            Map<String, Integer> leaksByPlugin,
            Map<String, int[]> cpuByPlugin,
            Map<String, Integer> netReqMinByPlugin,
            Map<String, Integer> ncObserversByPlugin,
            Map<String, Main.PluginExecStat> execByPlugin) {

        refreshPluginCatalog();
        Map<String, HookAuditEntry> map = new HashMap<String, HookAuditEntry>();

        // Seed from catalog
        for (PluginMeta meta : sKnownMeta.values()) {
            if (Main.TAG.equals(meta.id)) continue;
            if (!meta.enabled && meta.loadOrRuntimeError == null && !meta.notResponding) {
                // Keep enabled or errored plugins, plus any plugin with recorded runtime issues below
            }
            HookAuditEntry e = new HookAuditEntry(meta.id, meta.displayLabel());
            e.notResponding = meta.notResponding;
            if (meta.loadOrRuntimeError != null) {
                e.errorSummary = meta.loadOrRuntimeError.getClass().getSimpleName() + ": " + String.valueOf(meta.loadOrRuntimeError.getMessage());
                e.score += 120;
            }
            if (meta.notResponding) {
                e.score += 100;
            }
            map.put(meta.id, e);
        }

        // Hooks inspection
        Map<?, ?> hooksMap = getHooksMap();
        if (hooksMap != null) {
            try {
                for (Map.Entry<?, ?> entry : hooksMap.entrySet()) {
                    if (!(entry.getKey() instanceof String) || !(entry.getValue() instanceof Collection)) continue;
                    String pid = (String) entry.getKey();
                    if (Main.TAG.equals(pid)) continue;
                    HookAuditEntry pa = map.get(pid);
                    if (pa == null) {
                        pa = new HookAuditEntry(pid, prettyPlugin(pid));
                        map.put(pid, pa);
                    }
                    for (Object rec : (Collection<?>) entry.getValue()) {
                        if (rec == null) continue;
                        String clsName = rec.getClass().getSimpleName();
                        if ("XposedHookRecord".equals(clsName) || "PartialHookRecord".equals(clsName)) {
                            pa.xposedCount++;
                            try {
                                Member mem = extractHookedMember(rec);
                                if (mem != null) {
                                    String mName = mem.getName();
                                    String label = mem.getDeclaringClass().getSimpleName() + "." + mName;
                                    pa.allHooks.add(label);
                                    int risk = classifyHookRisk(mName);
                                    if (risk == 3) {
                                        pa.criticalHooks.add(label);
                                        pa.score += 50;
                                    } else if (risk == 2) {
                                        pa.highHooks.add(label);
                                        pa.score += 20;
                                    } else {
                                        pa.score += 2;
                                    }
                                }
                            } catch (Throwable ignored) {}
                        } else if ("EventHookRecord".equals(clsName)) {
                            pa.eventCount++;
                            try {
                                String hName = (String) rec.getClass().getMethod("getHookName").invoke(rec);
                                boolean sub = ((Boolean) rec.getClass().getMethod("isMatchSubstring").invoke(rec)).booleanValue();
                                pa.allHooks.add("Event:" + hName + (sub ? "*" : ""));
                                if (sub || isHeavyEventName(hName)) {
                                    pa.warnHooks.add(hName + (sub ? " (*substr*)" : ""));
                                    pa.score += 12;
                                } else {
                                    pa.score += 1;
                                }
                            } catch (Throwable ignored) {}
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }

        // Merge runtime telemetry
        if (execByPlugin != null) {
            for (Map.Entry<String, Main.PluginExecStat> e : execByPlugin.entrySet()) {
                HookAuditEntry pa = ensureAuditEntry(map, e.getKey());
                pa.execCalls = e.getValue().calls;
                pa.execTotalMs = e.getValue().totalMs;
                pa.execMaxMs = e.getValue().maxMs;
                if (pa.execTotalMs > 500) pa.score += 15;
            }
        }
        if (stallsByPlugin != null) {
            for (Map.Entry<String, Integer> e : stallsByPlugin.entrySet()) {
                HookAuditEntry pa = ensureAuditEntry(map, e.getKey());
                pa.stallHits += e.getValue();
                pa.score += e.getValue() * 80;
            }
        }
        if (crashesByPlugin != null) {
            for (Map.Entry<String, Integer> e : crashesByPlugin.entrySet()) {
                HookAuditEntry pa = ensureAuditEntry(map, e.getKey());
                pa.crashHits += e.getValue();
                pa.score += e.getValue() * 150;
            }
        }
        if (leaksByPlugin != null) {
            for (Map.Entry<String, Integer> e : leaksByPlugin.entrySet()) {
                HookAuditEntry pa = ensureAuditEntry(map, e.getKey());
                pa.leakHits += e.getValue();
                pa.score += e.getValue() * 60;
            }
        }
        if (cpuByPlugin != null) {
            for (Map.Entry<String, int[]> e : cpuByPlugin.entrySet()) {
                HookAuditEntry pa = ensureAuditEntry(map, e.getKey());
                pa.cpuSpikes += e.getValue()[0];
                pa.cpuTotalMs += e.getValue()[1];
                pa.score += e.getValue()[0] * 30;
            }
        }
        if (netReqMinByPlugin != null) {
            for (Map.Entry<String, Integer> e : netReqMinByPlugin.entrySet()) {
                HookAuditEntry pa = ensureAuditEntry(map, e.getKey());
                pa.netReqPerMin = Math.max(pa.netReqPerMin, e.getValue());
                if (e.getValue() >= 30) pa.score += 45;
            }
        }
        if (ncObserversByPlugin != null) {
            for (Map.Entry<String, Integer> e : ncObserversByPlugin.entrySet()) {
                HookAuditEntry pa = ensureAuditEntry(map, e.getKey());
                pa.ncObservers = e.getValue();
                if (e.getValue() > 8) pa.score += 15;
            }
        }

        List<HookAuditEntry> out = new ArrayList<HookAuditEntry>();
        for (HookAuditEntry pa : map.values()) {
            if (pa.score > 0 || pa.xposedCount > 0 || pa.eventCount > 0 || pa.execCalls > 0
                    || pa.ncObservers > 0 || pa.netReqPerMin > 0) {
                out.add(pa);
            }
        }
        Collections.sort(out, new Comparator<HookAuditEntry>() {
            @Override
            public int compare(HookAuditEntry a, HookAuditEntry b) {
                return Integer.compare(b.score, a.score);
            }
        });
        return out;
    }

    private static HookAuditEntry ensureAuditEntry(Map<String, HookAuditEntry> map, String rawKey) {
        String id = stripPluginPrefix(rawKey);
        if (id.isEmpty()) id = rawKey;
        HookAuditEntry pa = map.get(id);
        if (pa == null) {
            pa = new HookAuditEntry(id, prettyPlugin(id));
            map.put(id, pa);
        }
        return pa;
    }

    public static String joinLimit(List<String> list, int max) {
        if (list == null || list.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int n = Math.min(max, list.size());
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(", ");
            sb.append(list.get(i));
        }
        if (list.size() > max) {
            sb.append(" (+").append(list.size() - max).append(')');
        }
        return sb.toString();
    }
}
