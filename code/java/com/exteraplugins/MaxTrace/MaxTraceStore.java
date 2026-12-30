package com.exteraplugins.MaxTrace;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * Crash-proof persistent store for MaxTrace diagnostic telemetry.
 * Stores reports primarily inside app-private filesDir/maxtrace_reports (never evicted as cache),
 * writes crash reports synchronously with fsync() inside UncaughtExceptionHandler before process death,
 * and reloads previous-session incidents across restarts so users can investigate post-mortem reports.
 */
public final class MaxTraceStore {
    private static final String TAG = "MaxTraceStore";

    public static final String FILE_CRASHES = "mt_crashes.json";
    public static final String FILE_STALLS = "mt_stalls.json";
    public static final String FILE_CPU_HOGS = "mt_cpu_hogs.json";
    public static final String FILE_LEAKS = "mt_leaks.json";
    public static final String FILE_MEM_PRESSURE = "mt_mem_pressure.json";
    public static final String FILE_NETWORK = "mt_network_alerts.json";
    public static final String FILE_INCIDENTS = "mt_incidents.json";
    public static final String FILE_SESSION = "mt_session_meta.json";
    public static final String FILE_EXIT_SEEN = "mt_exit_seen.json";

    private static volatile File sPrimaryDir = null;
    private static volatile File sExternalMirrorDir = null;

    public static final long PROCESS_START_MS = System.currentTimeMillis();
    public static final String SESSION_ID = Long.toHexString(PROCESS_START_MS) + "-" + android.os.Process.myPid();
    public static volatile String sPreviousSessionId = "";

    private static final Object IO_LOCK = new Object();
    private static final ExecutorService WRITER = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "MaxTrace-StoreWriter");
            t.setDaemon(true);
            return t;
        }
    });

    private MaxTraceStore() {}

    public static void init(Context ctx) {
        if (ctx != null && sPrimaryDir == null) {
            try {
                File fDir = ctx.getFilesDir();
                if (fDir != null) {
                    File d = new File(fDir, "maxtrace_reports");
                    if (!d.exists()) d.mkdirs();
                    if (d.exists() && d.isDirectory()) {
                        sPrimaryDir = d;
                    }
                }
            } catch (Throwable t) {
                Log.e(TAG, "init primary dir err", t);
            }
        }
        if (sExternalMirrorDir == null) {
            try {
                File ext = new File("/storage/emulated/0/Download/CulpritDetector");
                if (!ext.exists()) ext.mkdirs();
                if (ext.exists() && ext.isDirectory() && ext.canWrite()) {
                    sExternalMirrorDir = ext;
                }
            } catch (Throwable ignored) {}
        }

        // Read previous session ID & write current session metadata
        try {
            String prevJson = readText(FILE_SESSION);
            if (prevJson != null && !prevJson.isEmpty()) {
                JSONObject prev = new JSONObject(prevJson);
                sPreviousSessionId = prev.optString("sessionId", "");
            }
            JSONObject cur = new JSONObject();
            cur.put("sessionId", SESSION_ID);
            cur.put("startMs", PROCESS_START_MS);
            cur.put("pid", android.os.Process.myPid());
            cur.put("version", Main.VERSION);
            writeTextSync(FILE_SESSION, cur.toString());
        } catch (Throwable ignored) {}
    }

    public static void setExternalMirrorDir(String path) {
        if (path == null || path.isEmpty()) return;
        try {
            File f = new File(path);
            if (!f.exists()) f.mkdirs();
            if (f.exists() && f.isDirectory() && f.canWrite()) {
                sExternalMirrorDir = f;
            }
        } catch (Throwable ignored) {}
    }

    public static File getPrimaryDir() {
        return sPrimaryDir;
    }

    public static String readText(String fileName) {
        synchronized (IO_LOCK) {
            File f = resolveReadFile(fileName);
            if (f == null || !f.exists() || !f.isFile()) return null;
            BufferedReader br = null;
            try {
                br = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8), 8192);
                StringBuilder sb = new StringBuilder((int) Math.min(f.length(), 131072));
                char[] buf = new char[4096];
                int n;
                while ((n = br.read(buf)) >= 0) {
                    sb.append(buf, 0, n);
                }
                return sb.toString();
            } catch (Throwable t) {
                Log.w(TAG, "readText err: " + fileName, t);
                return null;
            } finally {
                if (br != null) {
                    try { br.close(); } catch (Throwable ignored) {}
                }
            }
        }
    }

    public static JSONArray readJsonArray(String fileName) {
        String txt = readText(fileName);
        if (txt == null || txt.isEmpty()) return new JSONArray();
        try {
            return new JSONArray(txt);
        } catch (Throwable t) {
            return new JSONArray();
        }
    }

    private static File resolveReadFile(String fileName) {
        if (sPrimaryDir != null) {
            File pf = new File(sPrimaryDir, fileName);
            if (pf.exists() && pf.length() > 0) return pf;
        }
        if (sExternalMirrorDir != null) {
            File ef = new File(sExternalMirrorDir, fileName);
            if (ef.exists() && ef.length() > 0) return ef;
        }
        return null;
    }

    public static void writeTextSync(String fileName, String content) {
        if (content == null) return;
        synchronized (IO_LOCK) {
            if (sPrimaryDir != null) {
                atomicWriteFile(new File(sPrimaryDir, fileName), content, true);
            }
            if (sExternalMirrorDir != null) {
                atomicWriteFile(new File(sExternalMirrorDir, fileName), content, false);
            }
        }
    }

    public static void writeTextAsync(final String fileName, final String content) {
        if (content == null) return;
        try {
            WRITER.execute(new Runnable() {
                @Override
                public void run() {
                    writeTextSync(fileName, content);
                }
            });
        } catch (Throwable t) {
            writeTextSync(fileName, content);
        }
    }

    private static void atomicWriteFile(File target, String content, boolean syncDisk) {
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp." + android.os.Process.myPid());
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(tmp, false);
            fos.write(content.getBytes(StandardCharsets.UTF_8));
            fos.flush();
            if (syncDisk) {
                try {
                    fos.getFD().sync();
                } catch (Throwable ignored) {}
            }
            fos.close();
            fos = null;
            if (!tmp.renameTo(target)) {
                // Fallback direct overwrite if rename across FS or strict permissions failed
                fos = new FileOutputStream(target, false);
                fos.write(content.getBytes(StandardCharsets.UTF_8));
                fos.flush();
                if (syncDisk) {
                    try { fos.getFD().sync(); } catch (Throwable ignored) {}
                }
                fos.close();
                fos = null;
                tmp.delete();
            }
        } catch (Throwable t) {
            Log.w(TAG, "atomicWriteFile err: " + target.getName(), t);
            try { if (tmp.exists()) tmp.delete(); } catch (Throwable ignored) {}
        } finally {
            if (fos != null) {
                try { fos.close(); } catch (Throwable ignored) {}
            }
        }
    }

    public static void clearAll() {
        synchronized (IO_LOCK) {
            String[] allFiles = new String[]{
                FILE_CRASHES, FILE_STALLS, FILE_CPU_HOGS, FILE_LEAKS,
                FILE_MEM_PRESSURE, FILE_NETWORK, FILE_INCIDENTS
            };
            for (String fn : allFiles) {
                deleteSafe(sPrimaryDir, fn);
                deleteSafe(sExternalMirrorDir, fn);
            }
        }
    }

    private static void deleteSafe(File dir, String fn) {
        if (dir == null) return;
        try {
            File f = new File(dir, fn);
            if (f.exists()) f.delete();
        } catch (Throwable ignored) {}
    }

    public static List<JSONObject> readList(String fileName) {
        JSONArray arr = readJsonArray(fileName);
        List<JSONObject> out = new ArrayList<JSONObject>(arr.length());
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null) out.add(o);
        }
        return out;
    }

    public static String listToJsonString(List<JSONObject> items, int maxKeep) {
        if (items == null) return "[]";
        JSONArray arr = new JSONArray();
        int start = Math.max(0, items.size() - maxKeep);
        for (int i = start; i < items.size(); i++) {
            arr.put(items.get(i));
        }
        return arr.toString();
    }
}
