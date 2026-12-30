package com.exteraplugins.MaxTrace;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Debug;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.animation.DecelerateInterpolator;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BackDrawable;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.LayoutHelper;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pure Material Design 3 Diagnostic Center for MaxTrace.
 * Displays persistent post-mortem crashes, live & persisted UI freezes, perf_profiler FPS/Jank/CPU/Hook Audits,
 * NotificationCenter leaks, ConnectionsManager floods, and JVM/Native memory reports.
 */
public class MaxTraceActivity extends BaseFragment {
    private static final int MP = -1;
    private static final int WC = -2;

    private static final int NAV_OVERVIEW = 0;
    private static final int NAV_INCIDENTS = 1;
    private static final int NAV_LOAD = 2;
    private static final int NAV_MEMORY = 3;

    private static final int INC_ALL = 0;
    private static final int INC_CRASH = 1;
    private static final int INC_LAG = 2;
    private static final int INC_LEAK = 3;
    private static final int INC_NET = 4;

    private static final int LOAD_HOOKS = 0;
    private static final int LOAD_CPU = 1;
    private static final int LOAD_NC = 2;
    private static final int LOAD_NET = 3;

    private static MaxTraceActivity sActive = null;

    private FrameLayout rootLayout;
    private ScrollView scrollView;
    private LinearLayout contentContainer;
    private LinearLayout navBarContainer;

    private int activeNav = NAV_OVERVIEW;
    private int incidentFilter = INC_ALL;
    private int loadSubTab = LOAD_HOOKS;
    private String searchQuery = "";
    private EditText sharedSearchBox = null;

    private JSONArray pyCulprits = new JSONArray();
    private JSONObject pyMemory = null;

    private int navBottomInsetPx = 0;

    private String tr(String ru, String en) {
        return Main.isDashboardRu() ? ru : en;
    }

    public static void updateLivePayload(String json) {
        if (sActive != null && sActive.getParentActivity() != null) {
            sActive.parsePayload(json);
            sActive.renderCurrentScreen(sActive.getParentActivity(), false);
        }
    }

    @Override
    public boolean onFragmentCreate() {
        sActive = this;
        parsePayload(Main.getDashboardPayloadJson());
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
            Log.e(Main.TAG, "parsePayload err", t);
        }
    }

    private void styleActionBarM3(M3Design.Palette pal) {
        if (actionBar == null) return;
        actionBar.setBackgroundColor(pal.surface);
        actionBar.setTitleColor(pal.onSurface);
        actionBar.setItemsColor(pal.onSurface, false);
        actionBar.setItemsBackgroundColor(pal.surfaceContainerHigh, false);
        actionBar.setCastShadows(false);
    }

    @Override
    public View createView(final Context context) {
        final M3Design.Palette pal = M3Design.Palette.resolve(context);
        try {
            navBottomInsetPx = AndroidUtilities.navigationBarHeight;
        } catch (Throwable ignored) {}

        if (actionBar == null) {
            actionBar = createActionBar(context);
        }
        actionBar.setBackButtonDrawable(new BackDrawable(false));
        actionBar.setTitle("MaxTrace");
        actionBar.setSubtitle("Diagnostic Center");
        actionBar.setSubtitleColor(pal.onSurfaceVariant);
        styleActionBarM3(pal);

        ActionBarMenu menu = actionBar.createMenu();
        menu.addItem(1, M3Design.createM3VectorIcon(context, M3Design.ICON_REFRESH, pal.onSurface));
        menu.addItem(2, M3Design.createM3VectorIcon(context, M3Design.ICON_SHARE, pal.onSurface));
        menu.addItem(3, M3Design.createM3VectorIcon(context, M3Design.ICON_SETTINGS, pal.onSurface));

        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                } else if (id == 1) {
                    triggerRefresh(context);
                } else if (id == 2) {
                    showExportDialog(context);
                } else if (id == 3) {
                    showSettingsDialog(context);
                }
            }
        });

        rootLayout = new FrameLayout(context);
        rootLayout.setBackgroundColor(pal.surface);

        if (Build.VERSION.SDK_INT >= 21) {
            rootLayout.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                @Override
                public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                    int b = insets.getSystemWindowInsetBottom();
                    if (b >= 0) {
                        navBottomInsetPx = b;
                        buildNavigationBar(context);
                        updateScrollBottomPadding(context);
                    }
                    return insets;
                }
            });
        }

        scrollView = new ScrollView(context);
        scrollView.setFillViewport(true);
        scrollView.setClipToPadding(false);
        scrollView.setBackgroundColor(pal.surface);
        scrollView.setVerticalScrollBarEnabled(false);

        contentContainer = new LinearLayout(context);
        contentContainer.setOrientation(LinearLayout.VERTICAL);
        contentContainer.setClipToPadding(false);
        updateScrollBottomPadding(context);
        scrollView.addView(contentContainer, LayoutHelper.createFrame(MP, WC));

        rootLayout.addView(scrollView, LayoutHelper.createFrame(MP, MP));

        // Bottom M3 NavigationBar docked at bottom
        navBarContainer = new LinearLayout(context);
        navBarContainer.setOrientation(LinearLayout.VERTICAL);
        FrameLayout.LayoutParams navLp = new FrameLayout.LayoutParams(MP, WC, Gravity.BOTTOM);
        rootLayout.addView(navBarContainer, navLp);

        fragmentView = rootLayout;
        buildNavigationBar(context);
        renderCurrentScreen(context, false);
        return fragmentView;
    }

    private void updateScrollBottomPadding(Context ctx) {
        if (contentContainer == null) return;
        int bottomSpace = M3Design.dp(ctx, 88) + navBottomInsetPx;
        contentContainer.setPadding(M3Design.dp(ctx, 16), M3Design.dp(ctx, 12), M3Design.dp(ctx, 16), bottomSpace);
    }

    @Override
    public void onResume() {
        super.onResume();
        if (getParentActivity() != null) {
            buildNavigationBar(getParentActivity());
            renderCurrentScreen(getParentActivity(), false);
        }
    }

    private void triggerRefresh(Context context) {
        Runnable cb = Main.getOnRefreshCb();
        if (cb != null) {
            try { cb.run(); } catch (Throwable ignored) {}
        }
        renderCurrentScreen(context, true);
        Toast.makeText(context, tr("Данные обновлены", "Diagnostics refreshed"), Toast.LENGTH_SHORT).show();
    }

    // ------------------------------------------------------------------
    // M3 Bottom NavigationBar
    // ------------------------------------------------------------------

    private void buildNavigationBar(final Context context) {
        if (navBarContainer == null) return;
        navBarContainer.removeAllViews();
        final M3Design.Palette pal = M3Design.Palette.resolve(context);
        navBarContainer.setBackgroundColor(pal.surfaceContainer);
        navBarContainer.setElevation(0f);

        // Top subtle hairline divider (1dp outlineVariant)
        View line = new View(context);
        line.setBackgroundColor(M3Design.withAlpha(pal.outlineVariant, 0x80));
        navBarContainer.addView(line, LayoutHelper.createLinear(MP, 1));

        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(M3Design.dp(context, 8), M3Design.dp(context, 8), M3Design.dp(context, 8),
                M3Design.dp(context, 8) + navBottomInsetPx);

        final int[] icons = new int[]{
            M3Design.ICON_OVERVIEW, M3Design.ICON_INCIDENTS, M3Design.ICON_LOAD, M3Design.ICON_MEMORY
        };
        final String[] labels = new String[]{
            tr("Обзор", "Overview"),
            tr("Инциденты", "Incidents"),
            tr("Нагрузка", "Load"),
            tr("Память", "Memory")
        };

        for (int i = 0; i < 4; i++) {
            final int idx = i;
            final boolean selected = (idx == activeNav);
            LinearLayout item = new LinearLayout(context);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setGravity(Gravity.CENTER);
            item.setClickable(true);
            item.setFocusable(true);

            FrameLayout pill = new FrameLayout(context);
            pill.setBackground(selected
                    ? M3Design.shape(context, pal.secondaryContainer, 999f, 999f, 0)
                    : null);
            int pillW = M3Design.dp(context, 62);
            int pillH = M3Design.dp(context, 32);

            ImageView iv = M3Design.iconView(
                    context, icons[i],
                    selected ? pal.onSecondaryContainer : pal.onSurfaceVariant, 22f);
            FrameLayout.LayoutParams ivLp = new FrameLayout.LayoutParams(M3Design.dp(context, 22), M3Design.dp(context, 22), Gravity.CENTER);
            pill.addView(iv, ivLp);
            item.addView(pill, new LinearLayout.LayoutParams(pillW, pillH));

            TextView tv = new TextView(context);
            tv.setText(labels[i]);
            tv.setSingleLine(true);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            tv.setTypeface(selected ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            tv.setTextColor(selected ? pal.onSurface : pal.onSurfaceVariant);
            tv.setPadding(0, M3Design.dp(context, 4), 0, 0);
            item.addView(tv, LayoutHelper.createLinear(WC, WC));

            item.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    M3Design.triggerHaptic(v);
                    if (activeNav != idx) {
                        activeNav = idx;
                        searchQuery = "";
                        sharedSearchBox = null;
                        buildNavigationBar(context);
                        renderCurrentScreen(context, true);
                    }
                }
            });

            row.addView(item, new LinearLayout.LayoutParams(0, WC, 1.0f));
        }

        navBarContainer.addView(row, LayoutHelper.createLinear(MP, WC));
    }

    // ------------------------------------------------------------------
    // Screen Rendering Coordinator
    // ------------------------------------------------------------------

    private void renderCurrentScreen(Context context, boolean animate) {
        if (contentContainer == null || context == null) return;
        M3Design.Palette pal = M3Design.Palette.resolve(context);
        styleActionBarM3(pal);
        if (rootLayout != null) rootLayout.setBackgroundColor(pal.surface);
        if (scrollView != null) {
            scrollView.setBackgroundColor(pal.surface);
            scrollView.scrollTo(0, 0);
        }

        contentContainer.removeAllViews();
        if (activeNav == NAV_OVERVIEW) {
            renderOverviewTab(context, pal);
        } else if (activeNav == NAV_INCIDENTS) {
            renderIncidentsTab(context, pal);
        } else if (activeNav == NAV_LOAD) {
            renderLoadTab(context, pal);
        } else {
            renderMemoryTab(context, pal);
        }

        if (animate) {
            contentContainer.setAlpha(0f);
            contentContainer.animate()
                    .alpha(1f)
                    .setDuration(190)
                    .setInterpolator(new DecelerateInterpolator())
                    .start();
        }
    }

    // ------------------------------------------------------------------
    // Tab 0: Overview (Hero + Metrics + Unified Plugin Health Ranking)
    // ------------------------------------------------------------------

    private void renderOverviewTab(final Context context, final M3Design.Palette pal) {
        List<Main.IncidentRecord> allIncidents = buildMergedIncidentsList();
        List<PluginAttribution.HookAuditEntry> audits = Main.buildFullAuditSnapshot();

        int liveCritical = 0;
        int prevCrashes = 0;
        for (Main.IncidentRecord ir : allIncidents) {
            if (ir.isCurrentSession() && ("critical".equals(ir.severity) || "high".equals(ir.severity))) {
                liveCritical++;
            }
            if (!ir.isCurrentSession() && "crash".equals(ir.category)) {
                prevCrashes++;
            }
        }

        boolean alert = liveCritical > 0 || prevCrashes > 0;

        // 1. M3 Hero Banner (28dp container)
        LinearLayout hero = new LinearLayout(context);
        hero.setOrientation(LinearLayout.VERTICAL);
        hero.setBackground(M3Design.shape(context, pal.primaryContainer, 28f, 28f, 0));
        hero.setPadding(M3Design.dp(context, 20), M3Design.dp(context, 18), M3Design.dp(context, 20), M3Design.dp(context, 18));

        LinearLayout heroTop = new LinearLayout(context);
        heroTop.setOrientation(LinearLayout.HORIZONTAL);
        heroTop.setGravity(Gravity.CENTER_VERTICAL);

        TextView heroTitle = new TextView(context);
        heroTitle.setText(alert
                ? tr("Требует внимания", "Issues Detected")
                : tr("Система стабильна", "System Healthy"));
        heroTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 21f);
        heroTitle.setTypeface(Typeface.DEFAULT_BOLD);
        heroTitle.setTextColor(pal.onPrimaryContainer);
        heroTop.addView(heroTitle, new LinearLayout.LayoutParams(0, WC, 1.0f));

        heroTop.addView(M3Design.pillBadge(
                context, "v" + Main.VERSION,
                alert ? pal.alarmFg : pal.okFg,
                alert ? pal.alarmBg : pal.okBg));
        hero.addView(heroTop, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 6));

        TextView heroSub = new TextView(context);
        if (prevCrashes > 0) {
            heroSub.setText(tr(
                    "Найдены сохранённые краши (" + prevCrashes + ") с прошлой сессии. Откройте отчёт или выберите плагин ниже.",
                    "Persisted crashes (" + prevCrashes + ") from previous session found. Tap any plugin below to inspect."));
        } else if (liveCritical > 0) {
            heroSub.setText(tr(
                    "В текущей сессии зафиксировано событий: " + liveCritical + ". Детали с причинами и стеками ниже.",
                    liveCritical + " critical/high events recorded in this session. Inspect details below."));
        } else {
            heroSub.setText(tr(
                    "Фоновый профайлер активен: краши, фризы UI, утечки памяти и нагрузка CPU автоматически сохраняются.",
                    "Background profiler active: crashes, UI stalls, memory leaks and CPU hogs are saved continuously."));
        }
        heroSub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        heroSub.setTextColor(M3Design.withAlpha(pal.onPrimaryContainer, 0xDB));
        heroSub.setLineSpacing(M3Design.dp(context, 2), 1.0f);
        hero.addView(heroSub, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 14));

        LinearLayout heroActions = new LinearLayout(context);
        heroActions.setOrientation(LinearLayout.HORIZONTAL);
        TextView btnCopyReport = M3Design.pillButton(
                context, tr("Полный отчёт", "Full Report"),
                pal.primary, pal.onPrimary, 0,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        M3Design.triggerHaptic(v);
                        showTextReportDialog(context);
                    }
                });
        heroActions.addView(btnCopyReport, new LinearLayout.LayoutParams(0, WC, 1.0f));
        heroActions.addView(new View(context), new LinearLayout.LayoutParams(M3Design.dp(context, 8), 1));
        TextView btnZipLogs = M3Design.pillButton(
                context, tr("Экспорт архива", "Export ZIP"),
                M3Design.withAlpha(pal.surface, pal.dark ? 0x55 : 0xCC), pal.onPrimaryContainer, 0,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        M3Design.triggerHaptic(v);
                        Runnable cb = Main.getOnSendLogsCb();
                        if (cb != null) {
                            try { cb.run(); } catch (Throwable ignored) {}
                        }
                    }
                });
        heroActions.addView(btnZipLogs, new LinearLayout.LayoutParams(0, WC, 1.0f));
        hero.addView(heroActions, LayoutHelper.createLinear(MP, WC));

        contentContainer.addView(hero, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 12));

        // 2. M3 2x2 Tonal Telemetry Grid (perf_profiler + MaxTrace metrics)
        Runtime rt = Runtime.getRuntime();
        long javaUsedMb = (rt.totalMemory() - rt.freeMemory()) / 1048576L;
        long javaMaxMb = rt.maxMemory() / 1048576L;
        long nativeMb = Debug.getNativeHeapAllocatedSize() / 1048576L;
        int tf = Main.sTotalFrames.get();
        int jf = Main.sJankFrames.get();
        int bjf = Main.sBigJankFrames.get();
        float jankPct = tf > 0 ? (jf * 100f / tf) : 0f;
        int fps = Main.sCurrentFps;
        int fpsColor = (fps > 0 && fps < 40) ? pal.alarmFg : ((fps > 0 && fps < 50) ? pal.warnFg : pal.okFg);

        int lagsCount;
        synchronized (Main.sLagRecords) { lagsCount = Main.sLagRecords.size(); }
        int crashesCount = 0;
        for (Main.IncidentRecord ir : allIncidents) {
            if ("crash".equals(ir.category)) crashesCount++;
        }
        synchronized (Main.sCrashRecords) {
            if (Main.sCrashRecords.size() > crashesCount) crashesCount = Main.sCrashRecords.size();
        }
        int bgHotCount;
        long bgCpuTotal = 0;
        synchronized (Main.STATS_LOCK) {
            bgHotCount = Main.sBgThreadStats.size();
            for (Main.BgThreadStat bs : Main.sBgThreadStats.values()) bgCpuTotal += bs.totalCpuMs;
        }

        LinearLayout gridRow1 = new LinearLayout(context);
        gridRow1.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout fpsTile = M3Design.metricTile(
                context, pal,
                tr("Отрисовка / FPS", "Render / FPS"),
                fps > 0 ? (fps + " FPS") : tr("Измерение", "Measuring"),
                fps > 0 ? fpsColor : pal.onSurface,
                String.format(Locale.US, tr("Макс: %.0f мс · Лаги: %.1f%% (%d)", "Max: %.0f ms · Jank: %.1f%% (%d)"), Main.sMaxFrameMs, jankPct, bjf)
        );
        LinearLayout.LayoutParams tLp1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f);
        tLp1.rightMargin = M3Design.dp(context, 8);
        gridRow1.addView(fpsTile, tLp1);

        LinearLayout incTile = M3Design.metricTile(
                context, pal,
                tr("Краши и фризы", "Crashes & Stalls"),
                crashesCount + " / " + lagsCount,
                crashesCount > 0 ? pal.alarmFg : (lagsCount > 0 ? pal.warnFg : pal.okFg),
                tr("Всего событий: " + allIncidents.size(), "Total saved: " + allIncidents.size())
        );
        incTile.setClickable(true);
        incTile.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                M3Design.triggerHaptic(v);
                activeNav = NAV_INCIDENTS;
                buildNavigationBar(context);
                renderCurrentScreen(context, true);
            }
        });
        gridRow1.addView(incTile, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f));
        contentContainer.addView(gridRow1, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 8));

        LinearLayout gridRow2 = new LinearLayout(context);
        gridRow2.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout cpuTile = M3Design.metricTile(
                context, pal,
                tr("Фоновый CPU", "Background CPU"),
                String.valueOf(bgHotCount),
                bgHotCount > 0 ? pal.warnFg : pal.okFg,
                tr("Потоки: " + Thread.activeCount() + " · " + bgCpuTotal + " мс", "Threads: " + Thread.activeCount() + " · " + bgCpuTotal + " ms")
        );
        cpuTile.setClickable(true);
        cpuTile.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                M3Design.triggerHaptic(v);
                activeNav = NAV_LOAD;
                loadSubTab = LOAD_CPU;
                buildNavigationBar(context);
                renderCurrentScreen(context, true);
            }
        });
        LinearLayout.LayoutParams tLp2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f);
        tLp2.rightMargin = M3Design.dp(context, 8);
        gridRow2.addView(cpuTile, tLp2);

        LinearLayout memTile = M3Design.metricTile(
                context, pal,
                tr("Память Heap", "Memory Heap"),
                javaUsedMb + " MB",
                pal.onSurface,
                String.format(Locale.US, "Max: %d MB · Native: %d MB", javaMaxMb, nativeMb)
        );
        memTile.setClickable(true);
        memTile.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                M3Design.triggerHaptic(v);
                activeNav = NAV_MEMORY;
                buildNavigationBar(context);
                renderCurrentScreen(context, true);
            }
        });
        gridRow2.addView(memTile, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f));
        contentContainer.addView(gridRow2, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 8));

        // 3. Per-Plugin Health Ranking (Unified Scorecard)
        contentContainer.addView(M3Design.sectionHeader(context, pal, tr("Здоровье и рейтинг плагинов", "Plugin Health & Risk Ranking")));

        if (audits.isEmpty()) {
            contentContainer.addView(M3Design.emptyCard(
                    context, pal, tr("Чисто", "Clean"),
                    tr("Нагрузка от плагинов не обнаружена", "No Plugin Issues Found"),
                    tr("Все установленные плагины работают без крашей, долгих хуков и критических рисков.",
                            "Installed plugins currently show no crashes, stalls or risky hooks.")
            ), LayoutHelper.createLinear(MP, WC));
            return;
        }

        int n = Math.min(audits.size(), 40);
        for (int i = 0; i < n; i++) {
            final PluginAttribution.HookAuditEntry pa = audits.get(i);
            float topR = M3Design.groupTopRadius(i);
            float botR = M3Design.groupBottomRadius(i, n);
            int botMargin = M3Design.groupBottomMarginDp(i, n);

            String sevLabel;
            int fg, bg;
            if (pa.crashHits > 0 || pa.notResponding || !pa.errorSummary.isEmpty() || !pa.criticalHooks.isEmpty() || pa.stallHits > 0) {
                sevLabel = pa.crashHits > 0 ? ("CRASH x" + pa.crashHits)
                        : (!pa.errorSummary.isEmpty() ? "ERR"
                        : (pa.stallHits > 0 ? ("STALL x" + pa.stallHits) : "CRIT"));
                fg = pal.alarmFg;
                bg = pal.alarmBg;
            } else if (!pa.highHooks.isEmpty() || pa.cpuSpikes > 0 || pa.netReqPerMin >= 30 || pa.leakHits > 0) {
                sevLabel = pa.cpuSpikes > 0 ? ("CPU " + pa.cpuTotalMs + "ms") : "WARN";
                fg = pal.warnFg;
                bg = pal.warnBg;
            } else {
                sevLabel = "LOW";
                fg = pal.okFg;
                bg = pal.okBg;
            }

            LinearLayout card = new LinearLayout(context);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setElevation(0f);
            card.setBackground(M3Design.ripple(context, pal.surfaceContainer, pal.onSurface, topR, botR, 0));
            card.setPadding(M3Design.dp(context, 16), M3Design.dp(context, 14), M3Design.dp(context, 16), M3Design.dp(context, 14));
            card.setClickable(true);
            card.setFocusable(true);

            LinearLayout r1 = new LinearLayout(context);
            r1.setOrientation(LinearLayout.HORIZONTAL);
            r1.setGravity(Gravity.CENTER_VERTICAL);

            TextView nameTv = M3Design.titleMedium(context, pal, pa.pluginName);
            nameTv.setSingleLine(true);
            nameTv.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams nLp = new LinearLayout.LayoutParams(0, WC, 1.0f);
            nLp.rightMargin = M3Design.dp(context, 8);
            r1.addView(nameTv, nLp);

            r1.addView(M3Design.pillBadge(context, sevLabel, fg, bg));
            card.addView(r1, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 6));

            String statsLine = String.format(Locale.US,
                    "Xposed: %d  •  Events: %d  •  Exec: %d (%d ms)",
                    pa.xposedCount, pa.eventCount, pa.execCalls, pa.execTotalMs);
            if (pa.ncObservers > 0) statsLine += "  •  NC: " + pa.ncObservers;
            if (pa.netReqPerMin > 0) statsLine += "  •  Net: " + pa.netReqPerMin + "/m";

            TextView metaTv = M3Design.labelMedium(context, pal, statsLine);
            metaTv.setTextColor(pal.onSurfaceVariant);
            card.addView(metaTv, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 4));

            String advice = PluginAttribution.buildHookAdvice(pa, Main.isDashboardRu());
            if (!advice.isEmpty()) {
                TextView advTv = new TextView(context);
                advTv.setText(advice);
                advTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
                advTv.setTextColor(fg);
                advTv.setMaxLines(2);
                advTv.setEllipsize(TextUtils.TruncateAt.END);
                card.addView(advTv, LayoutHelper.createLinear(MP, WC));
            }

            final int fFg = fg;
            final int fBg = bg;
            final String fBadge = sevLabel;
            card.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    M3Design.triggerHaptic(v);
                    showPluginHealthDialog(context, pal, pa, fBadge, fFg, fBg);
                }
            });

            contentContainer.addView(card, LayoutHelper.createLinear(MP, WC, 0, 0, 0, botMargin));
        }
    }

    // ------------------------------------------------------------------
    // Tab 1: Incidents (Persisted + Live Crashes, UI Lags, Leaks, Network)
    // ------------------------------------------------------------------

    private List<Main.IncidentRecord> buildMergedIncidentsList() {
        List<Main.IncidentRecord> out = new ArrayList<Main.IncidentRecord>();
        synchronized (Main.sIncidents) {
            out.addAll(Main.sIncidents);
        }
        // Guarantee every CrashRecord is represented in the Incidents list even if older stores evicted it
        synchronized (Main.sCrashRecords) {
            for (Main.CrashRecord cr : Main.sCrashRecords) {
                boolean exists = false;
                for (Main.IncidentRecord ex : out) {
                    if ("crash".equals(ex.category) && Math.abs(ex.timestamp - cr.timestamp) <= 5000L) {
                        exists = true;
                        break;
                    }
                }
                if (!exists) {
                    String details = (cr.stackTrace != null ? cr.stackTrace : "")
                            + ((cr.breadcrumbs != null && !cr.breadcrumbs.isEmpty()) ? ("\n\n" + cr.breadcrumbs) : "");
                    out.add(new Main.IncidentRecord(
                            cr.timestamp, "crash", "critical", cr.culprit,
                            "Краш: " + PluginAttribution.shortClassName(cr.exceptionClass),
                            (cr.message == null || cr.message.isEmpty()) ? cr.exceptionClass : (PluginAttribution.shortClassName(cr.exceptionClass) + ": " + cr.message),
                            "Поток [" + cr.threadName + "]",
                            "Thread [" + cr.threadName + "]",
                            details.trim(),
                            cr.sessionId
                    ));
                }
            }
        }
        // Append Python-collected historical cards if not already present
        if (pyCulprits != null) {
            for (int i = 0; i < pyCulprits.length(); i++) {
                JSONObject o = pyCulprits.optJSONObject(i);
                if (o == null) continue;
                String label = o.optString("label", "Event");
                String culprit = o.optString("culprit", "Unknown");
                String reason = o.optString("reason", "");
                String where = o.optString("where", "");
                String scope = o.optString("event_scope", "history");
                String level = o.optString("alert_level", "alarm");
                String catRaw = o.optString("cat", "other");
                String details = o.optString("details", "");
                long ts = o.optLong("ts_ms", 0);

                String cat = "err";
                if ("crash".equals(catRaw)) cat = "crash";
                else if ("anr".equals(catRaw)) cat = "lag";
                else if ("mem".equals(catRaw)) cat = "leak";
                else if (label.toLowerCase(Locale.US).contains("flood")) cat = "network";

                boolean dup = false;
                for (Main.IncidentRecord ex : out) {
                    boolean closeTime = (ts > 0 && ex.timestamp > 0 && Math.abs(ex.timestamp - ts) <= 15000L);
                    if ("crash".equals(cat) && "crash".equals(ex.category) && closeTime) {
                        dup = true;
                        break;
                    }
                    if (ex.culprit.equals(culprit) && closeTime && ex.category.equals(cat)) {
                        dup = true;
                        break;
                    }
                    if (ex.culprit.equals(culprit) && ex.category.equals(cat) && ex.title.equals(label)
                            && !reason.isEmpty() && ex.reason.contains(reason)) {
                        dup = true;
                        break;
                    }
                }
                if (!dup) {
                    String sid = "current".equals(scope) ? MaxTraceStore.SESSION_ID : "prev-py";
                    out.add(new Main.IncidentRecord(ts, cat, "crash".equals(cat) ? "critical" : ("warning".equals(level) ? "warn" : "high"),
                            culprit, label, reason, "", where, details, sid));
                }
            }
        }
        Collections.sort(out, new Comparator<Main.IncidentRecord>() {
            @Override
            public int compare(Main.IncidentRecord a, Main.IncidentRecord b) {
                boolean ac = a.isCurrentSession();
                boolean bc = b.isCurrentSession();
                if (ac != bc) return ac ? -1 : 1;
                return Long.compare(b.timestamp, a.timestamp);
            }
        });
        return out;
    }

    private void renderIncidentsTab(final Context context, final M3Design.Palette pal) {
        addSearchBox(context, pal, tr("Поиск по плагину, стеку или причине…", "Filter by plugin, stack or reason…"));

        // M3 Filter Chips
        HorizontalScrollView chipScroll = new HorizontalScrollView(context);
        chipScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout chipRow = new LinearLayout(context);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] labels = new String[]{
            tr("Все", "All"),
            tr("Краши", "Crashes"),
            tr("Фризы UI", "UI Stalls"),
            tr("Утечки", "Leaks"),
            tr("Сеть", "Network")
        };
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            TextView chip = M3Design.filterChip(context, pal, labels[i], incidentFilter == idx, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    M3Design.triggerHaptic(v);
                    incidentFilter = idx;
                    renderCurrentScreen(context, true);
                }
            });
            chipRow.addView(chip, LayoutHelper.createLinear(WC, WC, 0, 0, 8, 0));
        }
        chipScroll.addView(chipRow, LayoutHelper.createFrame(WC, WC));
        contentContainer.addView(chipScroll, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 12));

        List<Main.IncidentRecord> all = buildMergedIncidentsList();
        List<Main.IncidentRecord> filtered = new ArrayList<Main.IncidentRecord>();
        for (Main.IncidentRecord ir : all) {
            if (incidentFilter == INC_CRASH && !"crash".equals(ir.category)) continue;
            if (incidentFilter == INC_LAG && !"lag".equals(ir.category) && !"cpu".equals(ir.category)) continue;
            if (incidentFilter == INC_LEAK && !"leak".equals(ir.category)) continue;
            if (incidentFilter == INC_NET && !"network".equals(ir.category)) continue;
            if (!matchesSearch(ir.culprit, ir.title, ir.reason, ir.where, ir.details)) continue;
            filtered.add(ir);
        }

        if (filtered.isEmpty()) {
            contentContainer.addView(M3Design.emptyCard(
                    context, pal, tr("Чисто", "Clean"),
                    tr("Инциденты не найдены", "No Incidents Recorded"),
                    tr("Все краши, зависания, утечки памяти и аномалии плагинов будут сохраняться здесь.",
                            "Crashes, UI stalls, memory leaks and anomalies will appear here automatically.")
            ), LayoutHelper.createLinear(MP, WC));
            return;
        }

        SimpleDateFormat sdf = new SimpleDateFormat("dd.MM HH:mm:ss", Locale.US);
        int n = Math.min(filtered.size(), 80);
        for (int i = 0; i < n; i++) {
            final Main.IncidentRecord ir = filtered.get(i);
            float topR = M3Design.groupTopRadius(i);
            float botR = M3Design.groupBottomRadius(i, n);
            int botMargin = M3Design.groupBottomMarginDp(i, n);

            final boolean isCrit = "critical".equals(ir.severity);
            final boolean isHigh = "high".equals(ir.severity);
            final int fg = isCrit ? pal.alarmFg : (isHigh ? pal.warnFg : pal.infoFg);
            final int bg = isCrit ? pal.alarmBg : (isHigh ? pal.warnBg : pal.infoBg);
            final String scopeTxt = ir.isCurrentSession() ? tr("Текущий", "Live") : tr("Прошлый", "Previous");
            final String tStr = ir.timestamp > 0 ? sdf.format(new Date(ir.timestamp)) : "—";

            LinearLayout card = new LinearLayout(context);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setElevation(0f);
            card.setBackground(M3Design.ripple(context, pal.surfaceContainer, pal.onSurface, topR, botR, 0));
            card.setPadding(M3Design.dp(context, 16), M3Design.dp(context, 14), M3Design.dp(context, 16), M3Design.dp(context, 14));
            card.setClickable(true);
            card.setFocusable(true);

            LinearLayout r1 = new LinearLayout(context);
            r1.setOrientation(LinearLayout.HORIZONTAL);
            r1.setGravity(Gravity.CENTER_VERTICAL);

            TextView culpritPill = M3Design.pillBadge(context, ir.culprit, fg, bg);
            LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, WC, 1.0f);
            cLp.rightMargin = M3Design.dp(context, 8);
            // Allow pill to wrap content nicely without overflowing row
            culpritPill.setLayoutParams(new LinearLayout.LayoutParams(WC, WC));
            r1.addView(culpritPill);
            r1.addView(new View(context), new LinearLayout.LayoutParams(0, 1, 1.0f));
            r1.addView(M3Design.pillBadge(context, scopeTxt, pal.onSecondaryContainer, pal.secondaryContainer));
            card.addView(r1, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 8));

            TextView titleTv = M3Design.titleMedium(context, pal, ir.title);
            card.addView(titleTv, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 4));

            if (!ir.reason.isEmpty()) {
                TextView reasonTv = M3Design.bodyMedium(context, pal, ir.reason);
                reasonTv.setMaxLines(2);
                reasonTv.setEllipsize(TextUtils.TruncateAt.END);
                card.addView(reasonTv, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 6));
            }

            TextView metaTv = M3Design.labelMedium(context, pal, tStr + (ir.where.isEmpty() ? "" : "  •  " + ir.where));
            metaTv.setSingleLine(true);
            metaTv.setEllipsize(TextUtils.TruncateAt.END);
            card.addView(metaTv, LayoutHelper.createLinear(MP, WC));

            card.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    M3Design.triggerHaptic(v);
                    StringBuilder body = new StringBuilder();
                    if (!ir.reason.isEmpty()) body.append(ir.reason).append("\n\n");
                    if (!ir.advice.isEmpty()) body.append(tr("Рекомендация:\n", "Recommendation:\n")).append(ir.advice).append("\n\n");
                    if (!ir.where.isEmpty()) body.append(tr("Место:\n", "Location:\n")).append(ir.where).append("\n\n");
                    if (!ir.details.isEmpty()) body.append(tr("Стек и детали:\n", "Stack & Details:\n")).append(ir.details);
                    showDetailDialog(context, pal, ir.title, scopeTxt, fg, bg,
                            ir.culprit + "  •  " + tStr, body.toString().trim());
                }
            });

            contentContainer.addView(card, LayoutHelper.createLinear(MP, WC, 0, 0, 0, botMargin));
        }
    }

    // ------------------------------------------------------------------
    // Tab 2: Load & Audits (Hook Audit, CPU Threads, NotificationCenter, Network)
    // ------------------------------------------------------------------

    private void renderLoadTab(final Context context, final M3Design.Palette pal) {
        addSearchBox(context, pal, tr("Фильтр по плагину, хуку, потоку…", "Filter by plugin, hook, thread…"));

        HorizontalScrollView chipScroll = new HorizontalScrollView(context);
        chipScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout chipRow = new LinearLayout(context);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] labels = new String[]{
            tr("Аудит хуков", "Hooks Audit"),
            tr("CPU и потоки", "CPU & Threads"),
            "NotificationCenter",
            tr("Сеть", "Network")
        };
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            TextView chip = M3Design.filterChip(context, pal, labels[i], loadSubTab == idx, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    M3Design.triggerHaptic(v);
                    loadSubTab = idx;
                    renderCurrentScreen(context, true);
                }
            });
            chipRow.addView(chip, LayoutHelper.createLinear(WC, WC, 0, 0, 8, 0));
        }
        chipScroll.addView(chipRow, LayoutHelper.createFrame(WC, WC));
        contentContainer.addView(chipScroll, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 12));

        if (loadSubTab == LOAD_HOOKS) renderHooksAuditSubTab(context, pal);
        else if (loadSubTab == LOAD_CPU) renderCpuAndThreadsSubTab(context, pal);
        else if (loadSubTab == LOAD_NC) renderNcObserversSubTab(context, pal);
        else renderNetworkSubTab(context, pal);
    }

    private void renderHooksAuditSubTab(final Context context, final M3Design.Palette pal) {
        List<PluginAttribution.HookAuditEntry> audits = Main.buildFullAuditSnapshot();
        List<PluginAttribution.HookAuditEntry> filtered = new ArrayList<PluginAttribution.HookAuditEntry>();
        for (PluginAttribution.HookAuditEntry pa : audits) {
            if (matchesSearch(pa.pluginName, pa.pluginId, PluginAttribution.joinLimit(pa.allHooks, 20))) {
                filtered.add(pa);
            }
        }
        if (filtered.isEmpty()) {
            contentContainer.addView(M3Design.emptyCard(
                    context, pal, "OK",
                    tr("Активных хуков не найдено", "No Plugin Hooks Tracked"),
                    tr("Когда сторонние плагины установят Xposed или Event хуки, их карта рисков появится здесь.",
                            "Third-party plugin Xposed and event hooks risk audit appears here.")
            ), LayoutHelper.createLinear(MP, WC));
            return;
        }

        int n = filtered.size();
        for (int i = 0; i < n; i++) {
            final PluginAttribution.HookAuditEntry pa = filtered.get(i);
            float topR = M3Design.groupTopRadius(i);
            float botR = M3Design.groupBottomRadius(i, n);
            int botMargin = M3Design.groupBottomMarginDp(i, n);

            boolean isCrit = !pa.criticalHooks.isEmpty() || pa.stallHits > 0;
            boolean isWarn = !pa.highHooks.isEmpty() || !pa.warnHooks.isEmpty();
            final int fg = isCrit ? pal.alarmFg : (isWarn ? pal.warnFg : pal.okFg);
            final int bg = isCrit ? pal.alarmBg : (isWarn ? pal.warnBg : pal.okBg);
            final String badge = isCrit ? "CRIT" : (isWarn ? "WARN" : "LOW");

            LinearLayout card = new LinearLayout(context);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackground(M3Design.ripple(context, pal.surfaceContainer, pal.onSurface, topR, botR, 0));
            card.setPadding(M3Design.dp(context, 16), M3Design.dp(context, 14), M3Design.dp(context, 16), M3Design.dp(context, 14));
            card.setClickable(true);
            card.setFocusable(true);

            LinearLayout r1 = new LinearLayout(context);
            r1.setOrientation(LinearLayout.HORIZONTAL);
            r1.setGravity(Gravity.CENTER_VERTICAL);
            TextView nTv = M3Design.titleMedium(context, pal, pa.pluginName);
            nTv.setSingleLine(true);
            nTv.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, WC, 1.0f);
            lp.rightMargin = M3Design.dp(context, 8);
            r1.addView(nTv, lp);
            r1.addView(M3Design.pillBadge(context, badge, fg, bg));
            card.addView(r1, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 6));

            TextView meta = M3Design.labelMedium(context, pal,
                    String.format(Locale.US, "Xposed: %d  •  Events: %d  •  Calls: %d (%d ms, max %d ms)",
                            pa.xposedCount, pa.eventCount, pa.execCalls, pa.execTotalMs, pa.execMaxMs));
            meta.setTextColor(pal.onSurfaceVariant);
            card.addView(meta, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 6));

            if (!pa.criticalHooks.isEmpty()) {
                TextView tv = new TextView(context);
                tv.setText("CRIT render: " + PluginAttribution.joinLimit(pa.criticalHooks, 5));
                tv.setTypeface(Typeface.MONOSPACE);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
                tv.setTextColor(pal.alarmFg);
                card.addView(tv, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 3));
            }
            if (!pa.highHooks.isEmpty()) {
                TextView tv = new TextView(context);
                tv.setText("HIGH UI: " + PluginAttribution.joinLimit(pa.highHooks, 5));
                tv.setTypeface(Typeface.MONOSPACE);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
                tv.setTextColor(pal.warnFg);
                card.addView(tv, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 3));
            }
            if (!pa.warnHooks.isEmpty()) {
                TextView tv = new TextView(context);
                tv.setText("WARN event: " + PluginAttribution.joinLimit(pa.warnHooks, 5));
                tv.setTypeface(Typeface.MONOSPACE);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
                tv.setTextColor(pal.onSurfaceVariant);
                card.addView(tv, LayoutHelper.createLinear(MP, WC));
            }

            card.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    M3Design.triggerHaptic(v);
                    showPluginHealthDialog(context, pal, pa, badge, fg, bg);
                }
            });

            contentContainer.addView(card, LayoutHelper.createLinear(MP, WC, 0, 0, 0, botMargin));
        }
    }

    private void renderCpuAndThreadsSubTab(final Context context, final M3Design.Palette pal) {
        contentContainer.addView(M3Design.sectionHeader(context, pal, tr("Горячие фоновые потоки (CPU и батарея)", "Hot Background Threads (CPU / Battery)")));
        List<Main.BgThreadStat> bgList = new ArrayList<Main.BgThreadStat>();
        synchronized (Main.STATS_LOCK) {
            for (Main.BgThreadStat bs : Main.sBgThreadStats.values()) {
                if (matchesSearch(bs.threadName, bs.culprit, bs.lastStack)) bgList.add(bs);
            }
        }
        Collections.sort(bgList, new Comparator<Main.BgThreadStat>() {
            @Override
            public int compare(Main.BgThreadStat a, Main.BgThreadStat b) {
                return Long.compare(b.totalCpuMs, a.totalCpuMs);
            }
        });

        if (bgList.isEmpty()) {
            contentContainer.addView(M3Design.emptyCard(
                    context, pal, "OK",
                    tr("Аномальной нагрузки CPU не найдено", "No Hot Background Threads"),
                    tr("Потоки, потребляющие >= 12% ядра CPU в фоне, появятся здесь с точным стеком.",
                            "Threads burning >= 12% CPU in background appear here with stack trace.")
            ), LayoutHelper.createLinear(MP, WC, 0, 0, 0, 12));
        } else {
            int n = Math.min(bgList.size(), 25);
            for (int i = 0; i < n; i++) {
                final Main.BgThreadStat bs = bgList.get(i);
                float topR = M3Design.groupTopRadius(i);
                float botR = M3Design.groupBottomRadius(i, n);
                int botMargin = M3Design.groupBottomMarginDp(i, n);
                final boolean hot = bs.peakCpuPct >= 50;
                final int fg = hot ? pal.alarmFg : pal.warnFg;
                final int bg = hot ? pal.alarmBg : pal.warnBg;

                LinearLayout card = new LinearLayout(context);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setBackground(M3Design.ripple(context, pal.surfaceContainer, pal.onSurface, topR, botR, 0));
                card.setPadding(M3Design.dp(context, 16), M3Design.dp(context, 14), M3Design.dp(context, 16), M3Design.dp(context, 14));
                card.setClickable(true);
                card.setFocusable(true);

                LinearLayout r1 = new LinearLayout(context);
                r1.setOrientation(LinearLayout.HORIZONTAL);
                r1.setGravity(Gravity.CENTER_VERTICAL);
                TextView nTv = M3Design.titleMedium(context, pal, bs.culprit);
                nTv.setSingleLine(true);
                nTv.setEllipsize(TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, WC, 1.0f);
                lp.rightMargin = M3Design.dp(context, 8);
                r1.addView(nTv, lp);
                r1.addView(M3Design.pillBadge(context, bs.peakCpuPct + "%  •  " + bs.totalCpuMs + "ms", fg, bg));
                card.addView(r1, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 4));

                TextView sub = M3Design.labelMedium(context, pal,
                        tr("Поток: ", "Thread: ") + bs.threadName + "  •  " + tr("Всплесков: ", "Spikes: ") + bs.spikes);
                sub.setTextColor(pal.onSurfaceVariant);
                card.addView(sub, LayoutHelper.createLinear(MP, WC));

                card.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        M3Design.triggerHaptic(v);
                        showDetailDialog(context, pal, bs.culprit, bs.peakCpuPct + "% CPU", fg, bg,
                                tr("Поток: ", "Thread: ") + bs.threadName + "  •  CPU: " + bs.totalCpuMs + " ms",
                                (bs.lastStack != null && !bs.lastStack.isEmpty()) ? bs.lastStack : tr("Стек недоступен", "Stack unavailable"));
                    }
                });

                contentContainer.addView(card, LayoutHelper.createLinear(MP, WC, 0, 0, 0, botMargin));
            }
        }

        contentContainer.addView(M3Design.sectionHeader(context, pal, tr("Потоки, запущенные плагинами", "Plugin Thread Ownership")));
        List<Map.Entry<Long, String>> tList = new ArrayList<Map.Entry<Long, String>>();
        for (Map.Entry<Long, String> e : PluginAttribution.sThreadOwners.entrySet()) {
            if (matchesSearch(String.valueOf(e.getKey()), e.getValue())) tList.add(e);
        }
        if (tList.isEmpty()) {
            contentContainer.addView(M3Design.emptyCard(
                    context, pal, tr("Пусто", "Empty"),
                    tr("Потоки плагинов не зафиксированы", "No Plugin Threads Yet"),
                    tr("Каждый Thread, запущенный плагином, связывается с его ID.", "Threads started by plugins are attributed here.")
            ), LayoutHelper.createLinear(MP, WC));
        } else {
            int n = Math.min(tList.size(), 50);
            for (int i = 0; i < n; i++) {
                Map.Entry<Long, String> e = tList.get(i);
                LinearLayout row = new LinearLayout(context);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setBackground(M3Design.shape(context, pal.surfaceContainer,
                        M3Design.groupTopRadius(i), M3Design.groupBottomRadius(i, n), 0));
                row.setPadding(M3Design.dp(context, 16), M3Design.dp(context, 12), M3Design.dp(context, 16), M3Design.dp(context, 12));

                row.addView(M3Design.pillBadge(context, "#" + e.getKey(), pal.infoFg, pal.infoBg),
                        LayoutHelper.createLinear(WC, WC, 0, 0, 10, 0));
                TextView oTv = M3Design.titleMedium(context, pal, e.getValue());
                row.addView(oTv, new LinearLayout.LayoutParams(0, WC, 1.0f));
                contentContainer.addView(row, LayoutHelper.createLinear(MP, WC, 0, 0, 0, M3Design.groupBottomMarginDp(i, n)));
            }
        }
    }

    private void renderNcObserversSubTab(Context context, M3Design.Palette pal) {
        List<Map.Entry<String, ConcurrentHashMap<String, Integer>>> list =
                new ArrayList<Map.Entry<String, ConcurrentHashMap<String, Integer>>>();
        for (Map.Entry<String, ConcurrentHashMap<String, Integer>> e : Main.sPluginObserverDetails.entrySet()) {
            if (matchesSearch(e.getKey())) list.add(e);
        }
        if (list.isEmpty()) {
            contentContainer.addView(M3Design.emptyCard(
                    context, pal, tr("Пусто", "Empty"),
                    tr("Подписчики NotificationCenter не найдены", "No Active NC Observers"),
                    tr("Активные подписки плагинов на события Telegram отображаются здесь.",
                            "Plugin NotificationCenter subscriptions appear here.")
            ), LayoutHelper.createLinear(MP, WC));
            return;
        }
        int n = list.size();
        for (int i = 0; i < n; i++) {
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
            LinearLayout card = new LinearLayout(context);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackground(M3Design.shape(context, pal.surfaceContainer,
                    M3Design.groupTopRadius(i), M3Design.groupBottomRadius(i, n), 0));
            card.setPadding(M3Design.dp(context, 16), M3Design.dp(context, 14), M3Design.dp(context, 16), M3Design.dp(context, 14));

            LinearLayout r1 = new LinearLayout(context);
            r1.setOrientation(LinearLayout.HORIZONTAL);
            r1.setGravity(Gravity.CENTER_VERTICAL);
            r1.addView(M3Design.titleMedium(context, pal, e.getKey()), new LinearLayout.LayoutParams(0, WC, 1.0f));
            boolean high = total >= 25;
            r1.addView(M3Design.pillBadge(context, String.valueOf(total), high ? pal.warnFg : pal.infoFg, high ? pal.warnBg : pal.infoBg));
            card.addView(r1, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 6));

            card.addView(M3Design.bodyMedium(context, pal, sb.toString()), LayoutHelper.createLinear(MP, WC));
            contentContainer.addView(card, LayoutHelper.createLinear(MP, WC, 0, 0, 0, M3Design.groupBottomMarginDp(i, n)));
        }
    }

    private void renderNetworkSubTab(Context context, M3Design.Palette pal) {
        long now = System.currentTimeMillis();
        List<Map.Entry<String, Main.NetworkPluginStats>> list = new ArrayList<Map.Entry<String, Main.NetworkPluginStats>>();
        for (Map.Entry<String, Main.NetworkPluginStats> e : Main.sNetworkStats.entrySet()) {
            if (matchesSearch(e.getKey(), e.getValue().lastRequestType)) list.add(e);
        }
        if (list.isEmpty()) {
            contentContainer.addView(M3Design.emptyCard(
                    context, pal, tr("Тихо", "Idle"),
                    tr("Сетевых запросов от плагинов нет", "No Plugin Network Activity"),
                    tr("Запросы через ConnectionsManager (и риск FloodWait) отслеживаются автоматически.",
                            "Plugin ConnectionsManager requests and FloodWait risks appear here.")
            ), LayoutHelper.createLinear(MP, WC));
            return;
        }
        int n = list.size();
        for (int i = 0; i < n; i++) {
            Map.Entry<String, Main.NetworkPluginStats> e = list.get(i);
            Main.NetworkPluginStats st = e.getValue();
            int reqMin = 0;
            int total;
            String lastType;
            synchronized (st) {
                total = st.totalRequests;
                lastType = st.lastRequestType;
                for (Long t : st.requestTimestamps) {
                    if (now - t <= 60000L) reqMin++;
                }
            }
            boolean high = reqMin >= 30;
            LinearLayout card = new LinearLayout(context);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackground(M3Design.shape(context, pal.surfaceContainer,
                    M3Design.groupTopRadius(i), M3Design.groupBottomRadius(i, n), 0));
            card.setPadding(M3Design.dp(context, 16), M3Design.dp(context, 14), M3Design.dp(context, 16), M3Design.dp(context, 14));

            LinearLayout r1 = new LinearLayout(context);
            r1.setOrientation(LinearLayout.HORIZONTAL);
            r1.setGravity(Gravity.CENTER_VERTICAL);
            r1.addView(M3Design.titleMedium(context, pal, e.getKey()), new LinearLayout.LayoutParams(0, WC, 1.0f));
            r1.addView(M3Design.pillBadge(context, reqMin + " req/m", high ? pal.alarmFg : pal.infoFg, high ? pal.alarmBg : pal.infoBg));
            card.addView(r1, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 6));

            card.addView(M3Design.bodyMedium(context, pal,
                    tr("Всего запросов: ", "Total: ") + total + "  •  " + tr("Последний TL: ", "Last TL: ") + lastType),
                    LayoutHelper.createLinear(MP, WC));
            contentContainer.addView(card, LayoutHelper.createLinear(MP, WC, 0, 0, 0, M3Design.groupBottomMarginDp(i, n)));
        }
    }

    // ------------------------------------------------------------------
    // Tab 3: Memory & Leaks
    // ------------------------------------------------------------------

    private void renderMemoryTab(final Context context, final M3Design.Palette pal) {
        Runtime rt = Runtime.getRuntime();
        double javaUsedMb = (rt.totalMemory() - rt.freeMemory()) / 1048576.0;
        double javaMaxMb = rt.maxMemory() / 1048576.0;
        double nativeHeapMb = Debug.getNativeHeapAllocatedSize() / 1048576.0;

        LinearLayout heapCard = new LinearLayout(context);
        heapCard.setOrientation(LinearLayout.VERTICAL);
        heapCard.setBackground(M3Design.shape(context, pal.surfaceContainer, 24f, 24f, 0));
        heapCard.setPadding(M3Design.dp(context, 18), M3Design.dp(context, 16), M3Design.dp(context, 18), M3Design.dp(context, 16));

        heapCard.addView(M3Design.titleMedium(context, pal, tr("Состояние памяти JVM и Native", "Live JVM & Native Heap")),
                LayoutHelper.createLinear(MP, WC, 0, 0, 0, 6));
        heapCard.addView(M3Design.bodyMedium(context, pal,
                String.format(Locale.US, "Java Heap: %.1f / %.0f MB\nNative Heap Allocated: %.1f MB", javaUsedMb, javaMaxMb, nativeHeapMb)),
                LayoutHelper.createLinear(MP, WC, 0, 0, 0, 12));

        TextView gcBtn = M3Design.pillButton(
                context, tr("Запустить сборщик мусора (Force GC)", "Run Garbage Collector (GC)"),
                pal.primary, pal.onPrimary, 0,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        M3Design.triggerHaptic(v);
                        Main.pyForceGC();
                        Toast.makeText(context, tr("GC запущен…", "GC triggered…"), Toast.LENGTH_SHORT).show();
                        v.postDelayed(new Runnable() {
                            @Override public void run() { renderCurrentScreen(context, true); }
                        }, 360);
                    }
                });
        heapCard.addView(gcBtn, LayoutHelper.createLinear(MP, WC));
        contentContainer.addView(heapCard, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 8));

        // Retained Fragments / Leaks
        contentContainer.addView(M3Design.sectionHeader(context, pal, tr("Удерживаемые экраны (BaseFragment >10с)", "Retained Screens (>10s after destroy)")));
        long now = System.currentTimeMillis();
        List<String[]> leaks = new ArrayList<String[]>();
        synchronized (Main.sTrackedFragments) {
            for (Main.TrackedFragment tf : Main.sTrackedFragments) {
                if (tf.ref.get() != null) {
                    long sec = (now - tf.destroyTime) / 1000L;
                    if (sec >= 10L) {
                        leaks.add(new String[]{tf.className, tf.culprit, String.valueOf(sec)});
                    }
                }
            }
        }
        if (leaks.isEmpty()) {
            contentContainer.addView(M3Design.emptyCard(
                    context, pal, tr("Чисто", "Clean"),
                    tr("Утечек экранов не найдено", "No Screen Leaks Found"),
                    tr("Уничтоженные фрагменты освобождаются своевременно.", "Destroyed fragments are released properly.")
            ), LayoutHelper.createLinear(MP, WC, 0, 0, 0, 8));
        } else {
            for (int i = 0; i < leaks.size(); i++) {
                String[] lk = leaks.get(i);
                LinearLayout card = new LinearLayout(context);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setBackground(M3Design.shape(context, pal.surfaceContainer,
                        M3Design.groupTopRadius(i), M3Design.groupBottomRadius(i, leaks.size()), 0));
                card.setPadding(M3Design.dp(context, 16), M3Design.dp(context, 14), M3Design.dp(context, 16), M3Design.dp(context, 14));

                LinearLayout r1 = new LinearLayout(context);
                r1.setOrientation(LinearLayout.HORIZONTAL);
                r1.setGravity(Gravity.CENTER_VERTICAL);
                TextView cTv = M3Design.titleMedium(context, pal, lk[0]);
                cTv.setSingleLine(true);
                cTv.setEllipsize(TextUtils.TruncateAt.START);
                r1.addView(cTv, new LinearLayout.LayoutParams(0, WC, 1.0f));
                r1.addView(M3Design.pillBadge(context, lk[2] + "s", pal.alarmFg, pal.alarmBg));
                card.addView(r1, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 4));
                card.addView(M3Design.labelMedium(context, pal, tr("Исток: ", "Owner: ") + lk[1]), LayoutHelper.createLinear(MP, WC));
                contentContainer.addView(card, LayoutHelper.createLinear(MP, WC, 0, 0, 0, M3Design.groupBottomMarginDp(i, leaks.size())));
            }
        }

        // Memory Pressure Events (ComponentCallbacks2, persisted)
        if (!Main.sMemoryPressureRecords.isEmpty()) {
            contentContainer.addView(M3Design.sectionHeader(context, pal, tr("Сигналы нехватки памяти (onTrimMemory)", "System Memory Pressure Events")));
            SimpleDateFormat sdf = new SimpleDateFormat("dd.MM HH:mm:ss", Locale.US);
            List<Main.MemoryPressureRecord> memCopy;
            synchronized (Main.sMemoryPressureRecords) {
                memCopy = new ArrayList<Main.MemoryPressureRecord>(Main.sMemoryPressureRecords);
            }
            int mN = Math.min(memCopy.size(), 15);
            for (int i = 0; i < mN; i++) {
                Main.MemoryPressureRecord m = memCopy.get(memCopy.size() - 1 - i);
                LinearLayout row = new LinearLayout(context);
                row.setOrientation(LinearLayout.VERTICAL);
                row.setBackground(M3Design.shape(context, pal.surfaceContainer,
                        M3Design.groupTopRadius(i), M3Design.groupBottomRadius(i, mN), 0));
                row.setPadding(M3Design.dp(context, 16), M3Design.dp(context, 12), M3Design.dp(context, 16), M3Design.dp(context, 12));
                row.addView(M3Design.titleMedium(context, pal, m.levelName + "  (" + sdf.format(new Date(m.timestamp)) + ")"),
                        LayoutHelper.createLinear(MP, WC, 0, 0, 0, 3));
                row.addView(M3Design.labelMedium(context, pal,
                        String.format(Locale.US, "Java %d/%d MB  •  Native %d MB",
                                m.javaUsedBytes / 1048576L, m.javaMaxBytes / 1048576L, m.nativeHeapAllocatedBytes / 1048576L)));
                contentContainer.addView(row, LayoutHelper.createLinear(MP, WC, 0, 0, 0, M3Design.groupBottomMarginDp(i, mN)));
            }
        }

        // Top Memory Consumers from Python snapshot
        if (pyMemory != null) {
            JSONArray tops = pyMemory.optJSONArray("top");
            if (tops != null && tops.length() > 0) {
                contentContainer.addView(M3Design.sectionHeader(context, pal, tr("Распределение памяти по плагинам", "Per-Plugin Memory Usage")));
                int n = tops.length();
                for (int i = 0; i < n; i++) {
                    JSONObject item = tops.optJSONObject(i);
                    if (item == null) continue;
                    String name = item.optString("name", "?");
                    double mb = item.optDouble("mb", 0.0);
                    LinearLayout row = new LinearLayout(context);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setBackground(M3Design.shape(context, pal.surfaceContainer,
                            M3Design.groupTopRadius(i), M3Design.groupBottomRadius(i, n), 0));
                    row.setPadding(M3Design.dp(context, 16), M3Design.dp(context, 12), M3Design.dp(context, 16), M3Design.dp(context, 12));
                    row.addView(M3Design.titleMedium(context, pal, "#" + (i + 1) + "  " + name), new LinearLayout.LayoutParams(0, WC, 1.0f));
                    row.addView(M3Design.pillBadge(context, String.format(Locale.US, "%.2f MB", mb),
                            mb >= 20.0 ? pal.alarmFg : pal.infoFg,
                            mb >= 20.0 ? pal.alarmBg : pal.infoBg));
                    contentContainer.addView(row, LayoutHelper.createLinear(MP, WC, 0, 0, 0, M3Design.groupBottomMarginDp(i, n)));
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Search & Dialog Helpers
    // ------------------------------------------------------------------

    private void addSearchBox(final Context context, final M3Design.Palette pal, String hint) {
        if (sharedSearchBox == null) {
            sharedSearchBox = new EditText(context);
            sharedSearchBox.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
            sharedSearchBox.setSingleLine(true);
            sharedSearchBox.setPadding(M3Design.dp(context, 16), M3Design.dp(context, 11), M3Design.dp(context, 16), M3Design.dp(context, 11));
            sharedSearchBox.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                    String q = s != null ? s.toString().trim().toLowerCase(Locale.US) : "";
                    if (!q.equals(searchQuery)) {
                        searchQuery = q;
                        // Rebuild results cleanly while keeping EditText instance focused
                        repopulateWithoutLosingSearchFocus(context);
                    }
                }
                @Override public void afterTextChanged(Editable s) {}
            });
        }
        sharedSearchBox.setHint(hint);
        sharedSearchBox.setTextColor(pal.onSurface);
        sharedSearchBox.setHintTextColor(pal.onSurfaceVariant);
        sharedSearchBox.setBackground(M3Design.shape(context, pal.surfaceContainerHigh, 14f, 14f, pal.outlineVariant));
        if (sharedSearchBox.getParent() instanceof ViewGroup) {
            ((ViewGroup) sharedSearchBox.getParent()).removeView(sharedSearchBox);
        }
        contentContainer.addView(sharedSearchBox, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 10));
    }

    private void repopulateWithoutLosingSearchFocus(Context context) {
        M3Design.Palette pal = M3Design.Palette.resolve(context);
        // Remove all views except index 0 (searchBox) and 1 (chips)
        while (contentContainer.getChildCount() > 2) {
            contentContainer.removeViewAt(2);
        }
        if (activeNav == NAV_INCIDENTS) {
            // Re-render cards only
            List<Main.IncidentRecord> all = buildMergedIncidentsList();
            List<Main.IncidentRecord> filtered = new ArrayList<Main.IncidentRecord>();
            for (Main.IncidentRecord ir : all) {
                if (incidentFilter == INC_CRASH && !"crash".equals(ir.category)) continue;
                if (incidentFilter == INC_LAG && !"lag".equals(ir.category) && !"cpu".equals(ir.category)) continue;
                if (incidentFilter == INC_LEAK && !"leak".equals(ir.category)) continue;
                if (incidentFilter == INC_NET && !"network".equals(ir.category)) continue;
                if (!matchesSearch(ir.culprit, ir.title, ir.reason, ir.where, ir.details)) continue;
                filtered.add(ir);
            }
            contentContainer.removeAllViews();
            renderIncidentsTab(context, pal);
            if (sharedSearchBox != null) {
                sharedSearchBox.requestFocus();
                sharedSearchBox.setSelection(sharedSearchBox.getText().length());
            }
        } else if (activeNav == NAV_LOAD) {
            if (loadSubTab == LOAD_HOOKS) renderHooksAuditSubTab(context, pal);
            else if (loadSubTab == LOAD_CPU) renderCpuAndThreadsSubTab(context, pal);
            else if (loadSubTab == LOAD_NC) renderNcObserversSubTab(context, pal);
            else renderNetworkSubTab(context, pal);
        }
    }

    private boolean matchesSearch(String... fields) {
        if (searchQuery == null || searchQuery.isEmpty()) return true;
        for (String f : fields) {
            if (f != null && f.toLowerCase(Locale.US).contains(searchQuery)) return true;
        }
        return false;
    }

    private void showPluginHealthDialog(final Context context, final M3Design.Palette pal,
                                        final PluginAttribution.HookAuditEntry pa,
                                        String badge, int fg, int bg) {
        StringBuilder sb = new StringBuilder();
        PluginAttribution.PluginMeta meta = PluginAttribution.sKnownMeta.get(pa.pluginId);
        if (meta != null) {
            sb.append("ID: ").append(meta.id);
            if (!meta.version.isEmpty()) sb.append("  •  v").append(meta.version);
            if (!meta.author.isEmpty()) sb.append("  •  ").append(meta.author);
            sb.append("\n\n");
        }
        String advice = PluginAttribution.buildHookAdvice(pa, Main.isDashboardRu());
        if (!advice.isEmpty()) {
            sb.append(tr("Анализ проблем:\n", "Diagnosis:\n")).append(advice).append("\n\n");
        }
        if (!pa.allHooks.isEmpty()) {
            sb.append(tr("Зарегистрированные хуки (" + pa.allHooks.size() + "):\n", "Registered Hooks (" + pa.allHooks.size() + "):\n"));
            for (String h : pa.allHooks) {
                sb.append("  • ").append(h).append('\n');
            }
            sb.append('\n');
        }
        // Matching incidents for this plugin
        synchronized (Main.sIncidents) {
            int shown = 0;
            for (int i = Main.sIncidents.size() - 1; i >= 0 && shown < 8; i--) {
                Main.IncidentRecord ir = Main.sIncidents.get(i);
                if (ir.culprit.contains(pa.pluginId) || PluginAttribution.stripPluginPrefix(ir.culprit).equals(pa.pluginId)) {
                    if (shown == 0) sb.append(tr("Последние инциденты этого плагина:\n", "Recent Incidents:\n"));
                    sb.append("  [").append(ir.severity).append("] ").append(ir.title).append(" — ").append(ir.reason).append('\n');
                    shown++;
                }
            }
        }
        String subMeta = String.format(Locale.US, "Crashes: %d  •  Stalls: %d  •  Leaks: %d  •  CPU: %d ms",
                pa.crashHits, pa.stallHits, pa.leakHits, pa.cpuTotalMs);
        showDetailDialog(context, pal, pa.pluginName, badge, fg, bg, subMeta,
                sb.length() > 0 ? sb.toString().trim() : tr("Подробностей пока нет", "No further details"));
    }

    private void showTextReportDialog(final Context context) {
        final M3Design.Palette pal = M3Design.Palette.resolve(context);
        final String fullText = Main.pyGetFullReportText(Main.isDashboardRu());
        showDetailDialog(context, pal,
                tr("Полный диагностический отчёт", "Full Diagnostic Report"),
                "MaxTrace", pal.onPrimaryContainer, pal.primaryContainer,
                tr("Включает FPS, инциденты с прошлых сессий, CPU и аудит всех плагинов", "Includes FPS, persisted crashes, CPU & plugin risk audit"),
                fullText);
    }

    private void showExportDialog(final Context context) {
        final M3Design.Palette pal = M3Design.Palette.resolve(context);
        Activity act = context instanceof Activity ? (Activity) context : getParentActivity();
        if (act == null) return;

        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(M3Design.shape(act, pal.surfaceContainerHigh, 28f, 28f, pal.outlineVariant));
        root.setPadding(M3Design.dp(act, 22), M3Design.dp(act, 20), M3Design.dp(act, 22), M3Design.dp(act, 18));

        root.addView(M3Design.headlineSmall(act, pal, tr("Экспорт диагностики", "Export Diagnostics")),
                LayoutHelper.createLinear(MP, WC, 0, 0, 0, 8));
        root.addView(M3Design.bodyMedium(act, pal, tr(
                "Скопируйте текстовый отчёт для разработчика или выгрузите полный ZIP-архив со всеми JSON-дампами и logcat.",
                "Copy the formatted diagnostic report or export the full ZIP archive with JSON telemetry and logcat.")),
                LayoutHelper.createLinear(MP, WC, 0, 0, 0, 18));

        final AlertDialog[] dlgRef = new AlertDialog[1];

        root.addView(M3Design.pillButton(act, tr("Открыть и скопировать отчёт", "View & Copy Text Report"),
                pal.primary, pal.onPrimary, 0, new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        M3Design.triggerHaptic(v);
                        if (dlgRef[0] != null) dlgRef[0].dismiss();
                        showTextReportDialog(context);
                    }
                }), LayoutHelper.createLinear(MP, WC, 0, 0, 0, 8));

        root.addView(M3Design.pillButton(act, tr("Поделиться полным ZIP-архивом", "Share Full ZIP Archive"),
                pal.secondaryContainer, pal.onSecondaryContainer, 0, new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        M3Design.triggerHaptic(v);
                        if (dlgRef[0] != null) dlgRef[0].dismiss();
                        Runnable cb = Main.getOnSendLogsCb();
                        if (cb != null) { try { cb.run(); } catch (Throwable ignored) {} }
                    }
                }), LayoutHelper.createLinear(MP, WC, 0, 0, 0, 8));

        root.addView(M3Design.pillButton(act, tr("Отмена", "Cancel"),
                pal.surfaceContainerHigh, pal.primary, pal.outlineVariant, new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        M3Design.triggerHaptic(v);
                        if (dlgRef[0] != null) dlgRef[0].dismiss();
                    }
                }), LayoutHelper.createLinear(MP, WC));

        dlgRef[0] = M3Design.showDialog(act, root);
    }

    private void showSettingsDialog(final Context context) {
        final M3Design.Palette pal = M3Design.Palette.resolve(context);
        Activity act = context instanceof Activity ? (Activity) context : getParentActivity();
        if (act == null) return;

        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(M3Design.shape(act, pal.surfaceContainerHigh, 28f, 28f, pal.outlineVariant));
        root.setPadding(M3Design.dp(act, 22), M3Design.dp(act, 20), M3Design.dp(act, 22), M3Design.dp(act, 18));

        root.addView(M3Design.headlineSmall(act, pal, tr("Настройки профайлера", "Profiler Settings")),
                LayoutHelper.createLinear(MP, WC, 0, 0, 0, 14));

        // 4 M3 MaterialSwitch Rows
        root.addView(createSwitchItem(act, pal, tr("Отслеживать фризы UI", "Monitor UI Stalls"),
                tr("Watchdog + runOnUIThread профилирование", "Watchdog & runOnUIThread latency"),
                Main.sTrackLags, new SwitchListener() {
                    @Override public void onChanged(boolean checked) {
                        Main.pyUpdateProfilerConfig(Main.sTrackScreens, checked, Main.sLagThresholdMs, Main.sTrackCpu, Main.sTrackFps);
                    }
                }));

        root.addView(createSwitchItem(act, pal, tr("Мониторинг фонового CPU", "Monitor Background CPU"),
                tr("Отлов потоков, садящих батарею", "Detect CPU/battery-heavy background threads"),
                Main.sTrackCpu, new SwitchListener() {
                    @Override public void onChanged(boolean checked) {
                        Main.pyUpdateProfilerConfig(Main.sTrackScreens, Main.sTrackLags, Main.sLagThresholdMs, checked, Main.sTrackFps);
                    }
                }));

        root.addView(createSwitchItem(act, pal, tr("Трекинг FPS и джанка", "Track FPS & Frame Jank"),
                tr("Choreographer счетчик без оверлея", "Choreographer frame metrics (no overlay)"),
                Main.sTrackFps, new SwitchListener() {
                    @Override public void onChanged(boolean checked) {
                        Main.pyUpdateProfilerConfig(Main.sTrackScreens, Main.sTrackLags, Main.sLagThresholdMs, Main.sTrackCpu, checked);
                    }
                }));

        root.addView(createSwitchItem(act, pal, tr("Утечки экранов (WeakRef)", "Track Screen Leaks"),
                tr("Проверка закрытых BaseFragment", "Detect retained destroyed fragments"),
                Main.sTrackScreens, new SwitchListener() {
                    @Override public void onChanged(boolean checked) {
                        Main.pyUpdateProfilerConfig(checked, Main.sTrackLags, Main.sLagThresholdMs, Main.sTrackCpu, Main.sTrackFps);
                    }
                }));

        // Threshold Capsule Row
        root.addView(M3Design.sectionHeader(act, pal, tr("Порог фиксации фриза UI", "UI Stall Threshold")));
        final LinearLayout thrRow = new LinearLayout(act);
        thrRow.setOrientation(LinearLayout.HORIZONTAL);
        final int[] vals = new int[]{150, 250, 500, 750};
        final TextView[] chips = new TextView[vals.length];
        for (int i = 0; i < vals.length; i++) {
            final int vMs = vals[i];
            boolean sel = (Main.sLagThresholdMs == vMs);
            chips[i] = M3Design.filterChip(act, pal, vMs + "ms", sel, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    M3Design.triggerHaptic(v);
                    Main.pyUpdateProfilerConfig(Main.sTrackScreens, Main.sTrackLags, vMs, Main.sTrackCpu, Main.sTrackFps);
                    for (int k = 0; k < vals.length; k++) {
                        boolean s = (vals[k] == vMs);
                        chips[k].setTextColor(s ? pal.onSecondaryContainer : pal.onSurfaceVariant);
                        chips[k].setBackground(M3Design.ripple(context,
                                s ? pal.secondaryContainer : pal.surfaceContainerLow,
                                s ? pal.onSecondaryContainer : pal.onSurface,
                                999f, 999f, s ? 0 : pal.outlineVariant));
                    }
                }
            });
            LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, WC, 1.0f);
            if (i < vals.length - 1) cLp.rightMargin = M3Design.dp(act, 6);
            thrRow.addView(chips[i], cLp);
        }
        root.addView(thrRow, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 18));

        final AlertDialog[] dlgRef = new AlertDialog[1];
        LinearLayout actions = new LinearLayout(act);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.addView(M3Design.pillButton(act, tr("Очистить всё", "Clear All"),
                pal.alarmBg, pal.alarmFg, 0, new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        M3Design.triggerHaptic(v);
                        Main.pyClearAllPersistent();
                        Runnable cb = Main.getOnClearAllCb();
                        if (cb != null) { try { cb.run(); } catch (Throwable ignored) {} }
                        pyCulprits = new JSONArray();
                        if (dlgRef[0] != null) dlgRef[0].dismiss();
                        renderCurrentScreen(context, true);
                        Toast.makeText(context, tr("История и отчёты очищены", "All history cleared"), Toast.LENGTH_SHORT).show();
                    }
                }), LayoutHelper.createLinear(WC, WC, 0, 0, 8, 0));

        actions.addView(new View(act), new LinearLayout.LayoutParams(0, 1, 1.0f));
        actions.addView(M3Design.pillButton(act, tr("Готово", "Done"),
                pal.primary, pal.onPrimary, 0, new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        M3Design.triggerHaptic(v);
                        if (dlgRef[0] != null) dlgRef[0].dismiss();
                    }
                }), LayoutHelper.createLinear(WC, WC));

        root.addView(actions, LayoutHelper.createLinear(MP, WC));
        dlgRef[0] = M3Design.showDialog(act, root);
    }

    private interface SwitchListener {
        void onChanged(boolean checked);
    }

    private View createSwitchItem(Context ctx, M3Design.Palette pal, String title, String sub,
                                boolean initial, final SwitchListener listener) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(M3Design.dp(ctx, 2), M3Design.dp(ctx, 7), M3Design.dp(ctx, 2), M3Design.dp(ctx, 7));

        LinearLayout texts = new LinearLayout(ctx);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(M3Design.titleMedium(ctx, pal, title));
        texts.addView(M3Design.labelMedium(ctx, pal, sub));
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(0, WC, 1.0f);
        tLp.rightMargin = M3Design.dp(ctx, 12);
        row.addView(texts, tLp);

        final M3Design.MaterialSwitchView sw = new M3Design.MaterialSwitchView(ctx, pal, initial);
        row.addView(sw);

        row.setClickable(true);
        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                M3Design.triggerHaptic(v);
                boolean next = !sw.isChecked();
                sw.setChecked(next, true);
                listener.onChanged(next);
            }
        });
        return row;
    }

    private void showDetailDialog(final Context context, final M3Design.Palette pal,
                                  final String title, final String badge, final int badgeFg, final int badgeBg,
                                  final String meta, final String bodyText) {
        Activity act = context instanceof Activity ? (Activity) context : getParentActivity();
        if (act == null) return;

        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(M3Design.shape(act, pal.surfaceContainerHigh, 28f, 28f, pal.outlineVariant));
        root.setPadding(M3Design.dp(act, 22), M3Design.dp(act, 20), M3Design.dp(act, 22), M3Design.dp(act, 16));

        LinearLayout header = new LinearLayout(act);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView tTv = M3Design.headlineSmall(act, pal, title);
        tTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(0, WC, 1.0f);
        tLp.rightMargin = M3Design.dp(act, 8);
        header.addView(tTv, tLp);
        if (badge != null && !badge.isEmpty()) {
            header.addView(M3Design.pillBadge(act, badge, badgeFg, badgeBg));
        }
        root.addView(header, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 6));

        if (meta != null && !meta.isEmpty()) {
            root.addView(M3Design.labelMedium(act, pal, meta), LayoutHelper.createLinear(MP, WC, 0, 0, 0, 12));
        }

        M3Design.MaxHeightScrollView sv = new M3Design.MaxHeightScrollView(act, M3Design.dp(act, 320));
        sv.setVerticalScrollBarEnabled(false);
        sv.addView(M3Design.monospaceInset(act, pal, bodyText != null ? bodyText : ""),
                LayoutHelper.createFrame(MP, WC));
        root.addView(sv, LayoutHelper.createLinear(MP, WC, 0, 0, 0, 14));

        final AlertDialog[] dlgRef = new AlertDialog[1];
        LinearLayout btnRow = new LinearLayout(act);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.END);

        btnRow.addView(M3Design.pillButton(act, tr("Копировать", "Copy"),
                pal.secondaryContainer, pal.onSecondaryContainer, 0, new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        M3Design.triggerHaptic(v);
                        try {
                            ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
                            if (cm != null) {
                                cm.setPrimaryClip(ClipData.newPlainText("MaxTrace", title + "\n" + meta + "\n\n" + bodyText));
                                Toast.makeText(context, tr("Скопировано", "Copied"), Toast.LENGTH_SHORT).show();
                            }
                        } catch (Throwable ignored) {}
                    }
                }), LayoutHelper.createLinear(WC, WC, 0, 0, 8, 0));

        btnRow.addView(M3Design.pillButton(act, tr("Закрыть", "Close"),
                pal.primary, pal.onPrimary, 0, new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        M3Design.triggerHaptic(v);
                        if (dlgRef[0] != null) dlgRef[0].dismiss();
                    }
                }), LayoutHelper.createLinear(WC, WC));

        root.addView(btnRow, LayoutHelper.createLinear(MP, WC));
        dlgRef[0] = M3Design.showDialog(act, root);
    }
}
