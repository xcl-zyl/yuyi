package com.yaling.yuyi.phone;

import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Page 1 ("手记"): Apple iOS 18 Journal + Voice Memos + Health 24h Rhythm Chart.
 * - Large Title header + compact Watch Status Pill (taps open iOS Bottom Sheet) + Theme Quick Toggle
 * - 7-day Apple Calendar strip with recording indicator dots
 * - 24h Daily Busyness / Voice Activity Rhythm Chart (X: 00:00-24:00, Y: Idle/Normal/Busy)
 * - Native SegmentedControl ("每日时间线" / "语音备忘录")
 * - Apple Intelligence glow Daily Summary card & expandable Journal cards with inline red waveform
 */
public class TimelineView extends LinearLayout {

    public interface PlayAction {
        void onPlayChunk(String chunkId, int offsetSec, String title);
    }

    public interface HostActions {
        void onToggleTheme();
        void onOpenSettings();
    }

    private final Context ctx;
    private final AppleTheme theme;
    private final PhonePrefs prefs;
    private final YuyiDb db;
    private final PlayAction playAction;
    private final HostActions hostActions;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private String selectedDate;
    private String lastObservedToday;
    private boolean userPinnedHistory = false;
    private int subTab = 0; // 0 = Daily Timeline, 1 = Voice Memos (Raw Chunks)
    private String lastSyncBanner = "蓝牙/局域网同步已就绪";
    private long expandedEventId = -1L;
    private boolean showCollapsedEvents = false;
    private boolean showCollapsedChunks = false;

    private TextView tvSubDate;
    private TextView btnBackToday;
    private LinearLayout watchPill;
    private View watchDot;
    private TextView tvWatchPill;
    private HorizontalScrollView dateHScroll;
    private LinearLayout dateStrip;
    private DailyRhythmChartView rhythmChart;
    private LinearLayout taskProgressCard;
    private TextView tvTaskProgTitle;
    private TextView tvTaskProgPct;
    private TextView btnTaskProgCancel;
    private LinearLayout taskProgTrack;
    private View taskProgFill;
    private TextView tvTaskProgDetail;
    private ScrollView mainScroll;
    private LinearLayout inlineSeg;
    private LinearLayout stickyBar;
    private LinearLayout stickySeg;
    private TextView tvStickyDate;
    private LinearLayout listContainer;

    public TimelineView(Context ctx, AppleTheme theme, PlayAction playAction, HostActions hostActions) {
        super(ctx);
        this.ctx = ctx;
        this.theme = theme;
        this.prefs = new PhonePrefs(ctx);
        this.db = YuyiDb.get(ctx);
        this.playAction = playAction;
        this.hostActions = hostActions;
        this.lastObservedToday = YuyiProtocol.dateKey(System.currentTimeMillis());
        this.selectedDate = this.lastObservedToday;

        setOrientation(VERTICAL);
        setBackgroundColor(theme.bgGrouped);
        buildLayout();
        refresh();
    }

    public void setSyncBanner(String text) {
        if (text != null && !text.isEmpty()) {
            this.lastSyncBanner = text;
        }
        refresh();
    }

    public void scrollToTop() {
        if (mainScroll != null) {
            mainScroll.smoothScrollTo(0, 0);
        }
    }

    private void switchSubTab(int idx, boolean jumpToTop) {
        subTab = idx;
        AppleUiKit.setSegmentedControlIndex(inlineSeg, theme, idx);
        AppleUiKit.setSegmentedControlIndex(stickySeg, theme, idx);
        renderContentList();
        if (jumpToTop && mainScroll != null) {
            if (stickyBar != null) stickyBar.setVisibility(GONE);
            // When switching from sticky bar deep down in the list, jump cleanly back to top summary/start
            mainScroll.post(() -> mainScroll.scrollTo(0, 0));
        }
    }

    private void buildLayout() {
        FrameLayout frame = new FrameLayout(ctx);
        frame.setLayoutParams(new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        mainScroll = new ScrollView(ctx);
        mainScroll.setFillViewport(true);
        mainScroll.setVerticalScrollBarEnabled(false);
        mainScroll.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout inner = new LinearLayout(ctx);
        inner.setOrientation(VERTICAL);
        inner.setPadding(dp(16), dp(14), dp(16), dp(26));

        // 1. iOS 18 Large Title Header + Watch Status Pill + Quick Light/Dark Toggle
        LinearLayout headerRow = new LinearLayout(ctx);
        headerRow.setOrientation(HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout titleCol = new LinearLayout(ctx);
        titleCol.setOrientation(VERTICAL);
        titleCol.setLayoutParams(new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout subDateRow = new LinearLayout(ctx);
        subDateRow.setOrientation(HORIZONTAL);
        subDateRow.setGravity(Gravity.CENTER_VERTICAL);

        tvSubDate = new TextView(ctx);
        tvSubDate.setText(formatFriendlyHeaderDate(selectedDate));
        tvSubDate.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvSubDate.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tvSubDate.setTextColor(theme.labelSecondary);
        subDateRow.addView(tvSubDate);

        btnBackToday = AppleUiKit.pillLabel(ctx, "回到今天", theme.blueSoftBg, theme.blue);
        btnBackToday.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        btnBackToday.setPadding(dp(7), dp(2), dp(7), dp(2));
        LayoutParams btlp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btlp.setMargins(dp(7), 0, 0, 0);
        btnBackToday.setLayoutParams(btlp);
        btnBackToday.setVisibility(GONE);
        btnBackToday.setOnClickListener(v -> {
            String today = YuyiProtocol.dateKey(System.currentTimeMillis());
            lastObservedToday = today;
            selectedDate = today;
            userPinnedHistory = false;
            expandedEventId = -1L;
            showCollapsedEvents = false;
            showCollapsedChunks = false;
            refresh();
        });
        subDateRow.addView(btnBackToday);
        titleCol.addView(subDateRow);

        TextView tvLargeTitle = new TextView(ctx);
        tvLargeTitle.setText("手记");
        tvLargeTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30);
        tvLargeTitle.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        tvLargeTitle.setTextColor(theme.labelPrimary);
        titleCol.addView(tvLargeTitle);
        headerRow.addView(titleCol);

        // Compact Apple Watch status pill -> opens iOS Watch Control Bottom Sheet
        watchPill = new LinearLayout(ctx);
        watchPill.setOrientation(HORIZONTAL);
        watchPill.setGravity(Gravity.CENTER_VERTICAL);
        watchPill.setPadding(dp(10), dp(6), dp(11), dp(6));
        watchPill.setBackground(AppleUiKit.roundRectBorder(theme.surface, dp(16), 1, theme.cardBorder));

        watchDot = new View(ctx);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(7), dp(7));
        dlp.setMargins(0, 0, dp(6), 0);
        watchDot.setLayoutParams(dlp);
        watchPill.addView(watchDot);

        tvWatchPill = new TextView(ctx);
        tvWatchPill.setText("Watch");
        tvWatchPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvWatchPill.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tvWatchPill.setTextColor(theme.labelPrimary);
        watchPill.addView(tvWatchPill);
        watchPill.setOnClickListener(v -> showWatchBottomSheet());
        headerRow.addView(watchPill);

        AppleUiKit.ThemeIconView btnTheme = new AppleUiKit.ThemeIconView(ctx, theme);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(dp(32), dp(32));
        tlp.setMargins(dp(8), 0, 0, 0);
        btnTheme.setLayoutParams(tlp);
        btnTheme.setOnClickListener(v -> {
            if (hostActions != null) hostActions.onToggleTheme();
        });
        headerRow.addView(btnTheme);
        inner.addView(headerRow);

        // 2. 7-Day Apple Calendar Strip
        dateHScroll = new HorizontalScrollView(ctx);
        dateHScroll.setHorizontalScrollBarEnabled(false);
        dateHScroll.setPadding(0, dp(12), 0, dp(10));
        dateStrip = new LinearLayout(ctx);
        dateStrip.setOrientation(HORIZONTAL);
        dateHScroll.addView(dateStrip);
        inner.addView(dateHScroll);

        // 3. 24-Hour Daily Busyness / Voice Activity Rhythm Chart
        rhythmChart = new DailyRhythmChartView(ctx, theme, (chunkId, offsetSec, title) -> {
            if (playAction != null) playAction.onPlayChunk(chunkId, offsetSec, title);
        });
        LayoutParams clp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.setMargins(0, 0, 0, dp(12));
        rhythmChart.setLayoutParams(clp);
        inner.addView(rhythmChart);

        // 3B. Live Background Task Progress Banner (Voiceprint relabeling / Batch AI analysis)
        taskProgressCard = AppleUiKit.insetCard(ctx, theme, 14);
        taskProgressCard.setPadding(dp(14), dp(11), dp(14), dp(11));
        LayoutParams tplp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tplp.setMargins(0, 0, 0, dp(12));
        taskProgressCard.setLayoutParams(tplp);
        taskProgressCard.setVisibility(GONE);

        LinearLayout tpTop = new LinearLayout(ctx);
        tpTop.setOrientation(HORIZONTAL);
        tpTop.setGravity(Gravity.CENTER_VERTICAL);

        tvTaskProgTitle = new TextView(ctx);
        tvTaskProgTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tvTaskProgTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tvTaskProgTitle.setTextColor(theme.labelPrimary);
        tvTaskProgTitle.setLayoutParams(new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tpTop.addView(tvTaskProgTitle);

        tvTaskProgPct = new TextView(ctx);
        tvTaskProgPct.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tvTaskProgPct.setTypeface(Typeface.DEFAULT_BOLD);
        tvTaskProgPct.setFontFeatureSettings("tnum");
        tvTaskProgPct.setTextColor(theme.blue);
        tpTop.addView(tvTaskProgPct);

        btnTaskProgCancel = AppleUiKit.pillLabel(ctx, "停止", theme.redSoftBg, theme.red);
        btnTaskProgCancel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        btnTaskProgCancel.setPadding(dp(8), dp(2), dp(8), dp(2));
        LayoutParams tcancelLp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tcancelLp.setMargins(dp(8), 0, 0, 0);
        btnTaskProgCancel.setLayoutParams(tcancelLp);
        btnTaskProgCancel.setOnClickListener(v -> AnalysisPipeline.get(ctx).cancelActiveBatch());
        tpTop.addView(btnTaskProgCancel);
        taskProgressCard.addView(tpTop);

        taskProgTrack = new LinearLayout(ctx);
        taskProgTrack.setOrientation(HORIZONTAL);
        taskProgTrack.setBackground(AppleUiKit.roundRect(theme.fillTertiary, dp(4)));
        LayoutParams ttrackLp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6));
        ttrackLp.setMargins(0, dp(8), 0, dp(6));
        taskProgTrack.setLayoutParams(ttrackLp);

        taskProgFill = new View(ctx);
        taskProgFill.setBackground(AppleUiKit.roundRect(theme.blue, dp(4)));
        taskProgFill.setLayoutParams(new LayoutParams(dp(8), ViewGroup.LayoutParams.MATCH_PARENT));
        taskProgTrack.addView(taskProgFill);
        taskProgressCard.addView(taskProgTrack);

        tvTaskProgDetail = new TextView(ctx);
        tvTaskProgDetail.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tvTaskProgDetail.setTextColor(theme.labelSecondary);
        taskProgressCard.addView(tvTaskProgDetail);
        inner.addView(taskProgressCard);

        // 4. Native iOS SegmentedControl (synced with sticky floating switcher when scrolling deep)
        inlineSeg = AppleUiKit.makeSegmentedControl(
                ctx, theme, new String[]{"每日时间线", "语音备忘录"}, subTab, idx -> switchSubTab(idx, false));
        LayoutParams slp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.setMargins(0, 0, 0, dp(12));
        inlineSeg.setLayoutParams(slp);
        inner.addView(inlineSeg);

        // 5. Dynamic Timeline / Memos Container
        listContainer = new LinearLayout(ctx);
        listContainer.setOrientation(VERTICAL);
        inner.addView(listContainer);

        mainScroll.addView(inner);
        frame.addView(mainScroll);

        // 6. Sticky Floating Header Bar: appears automatically once scrolled past inlineSeg
        //    so users deep inside 60+ recordings can switch to Timeline Summary or jump to top in 1 tap!
        stickyBar = new LinearLayout(ctx);
        stickyBar.setOrientation(VERTICAL);
        stickyBar.setBackgroundColor(theme.barBg);
        stickyBar.setElevation(dp(4));
        stickyBar.setVisibility(GONE);

        LinearLayout stickyRow = new LinearLayout(ctx);
        stickyRow.setOrientation(HORIZONTAL);
        stickyRow.setGravity(Gravity.CENTER_VERTICAL);
        stickyRow.setPadding(dp(14), dp(8), dp(12), dp(8));

        stickySeg = AppleUiKit.makeSegmentedControl(
                ctx, theme, new String[]{"每日时间线", "语音备忘录"}, subTab, idx -> switchSubTab(idx, true));
        stickySeg.setLayoutParams(new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        stickyRow.addView(stickySeg);

        TextView btnTop = AppleUiKit.pillLabel(ctx, "↑ 顶部", theme.blueSoftBg, theme.blue);
        btnTop.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        btnTop.setPadding(dp(10), dp(7), dp(10), dp(7));
        LayoutParams toplp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        toplp.setMargins(dp(8), 0, 0, 0);
        btnTop.setLayoutParams(toplp);
        btnTop.setOnClickListener(v -> scrollToTop());
        stickyRow.addView(btnTop);

        stickyBar.addView(stickyRow);

        tvStickyDate = new TextView(ctx);
        tvStickyDate.setText(formatFriendlyHeaderDate(selectedDate));
        tvStickyDate.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tvStickyDate.setTextColor(theme.labelSecondary);
        tvStickyDate.setPadding(dp(16), 0, dp(16), dp(6));
        stickyBar.addView(tvStickyDate);
        stickyBar.addView(AppleUiKit.hairline(ctx, theme, 0));

        FrameLayout.LayoutParams stickyLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stickyLp.gravity = Gravity.TOP;
        frame.addView(stickyBar, stickyLp);

        mainScroll.setOnScrollChangeListener((v, scrollX, scrollY, oldScrollX, oldScrollY) -> {
            if (inlineSeg == null || stickyBar == null) return;
            int threshold = Math.max(dp(120), inlineSeg.getTop() - dp(4));
            boolean shouldShow = scrollY >= threshold;
            if (shouldShow && stickyBar.getVisibility() != VISIBLE) {
                stickyBar.setVisibility(VISIBLE);
            } else if (!shouldShow && stickyBar.getVisibility() == VISIBLE) {
                stickyBar.setVisibility(GONE);
            }
        });

        addView(frame);
    }

    public void refresh() {
        String actualToday = YuyiProtocol.dateKey(System.currentTimeMillis());
        if (!actualToday.equals(lastObservedToday)) {
            if (selectedDate.equals(lastObservedToday) || !userPinnedHistory) {
                selectedDate = actualToday;
                expandedEventId = -1L;
                showCollapsedEvents = false;
                showCollapsedChunks = false;
                userPinnedHistory = false;
            }
            lastObservedToday = actualToday;
        }
        tvSubDate.setText(formatFriendlyHeaderDate(selectedDate));
        if (tvStickyDate != null) {
            tvStickyDate.setText(formatFriendlyHeaderDate(selectedDate));
        }
        if (btnBackToday != null) {
            btnBackToday.setVisibility(selectedDate.equals(actualToday) ? GONE : VISIBLE);
        }

        // Watch pill state: vivid Apple Blue accent when recording vs calm neutral pill when idle
        long lastSeen = prefs.getWatchLastSeenMs();
        boolean online = lastSeen > 0 && (System.currentTimeMillis() - lastSeen) < 10 * 60_000L;
        int batt = prefs.getWatchBattery();
        boolean rec = prefs.isWatchRecording();

        watchPill.setBackground(rec
                ? AppleUiKit.roundRectBorder(theme.blueSoftBg, dp(16), dp(1), theme.blue)
                : AppleUiKit.roundRectBorder(theme.surface, dp(16), 1, theme.cardBorder));

        GradientDrawable dotGd = new GradientDrawable();
        dotGd.setShape(GradientDrawable.OVAL);
        dotGd.setColor(rec ? theme.blue : (online ? theme.green : theme.labelTertiary));
        watchDot.setBackground(dotGd);

        StringBuilder pillText = new StringBuilder();
        if (rec) {
            pillText.append("录音中");
        } else if (online) {
            pillText.append("未录音");
        } else {
            pillText.append("未连接");
        }
        if (batt >= 0) pillText.append(" · ").append(batt).append("%");
        tvWatchPill.setText(pillText.toString());
        tvWatchPill.setTextColor(rec ? theme.blue : theme.labelPrimary);

        renderDateStrip();

        List<YuyiDb.AudioChunk> chunks = db.getChunksByDate(selectedDate);
        List<YuyiDb.TimelineEvent> events = db.getEventsByDate(selectedDate);
        rhythmChart.setData(selectedDate, chunks, events);
        updateProgressBanner();

        renderContentList();
    }

    public void updateProgressBanner() {
        if (taskProgressCard == null) return;
        AnalysisPipeline.ProgressSnapshot p = AnalysisPipeline.getProgress();
        if (p == null || !p.isVisible()) {
            taskProgressCard.setVisibility(GONE);
            return;
        }
        taskProgressCard.setVisibility(VISIBLE);
        int pct = p.percent();
        tvTaskProgTitle.setText(p.active ? ("● " + p.title) : ((p.completedOk ? "✓ " : "○ ") + p.title));
        tvTaskProgTitle.setTextColor(p.active ? theme.labelPrimary : (p.completedOk ? theme.green : theme.orange));
        tvTaskProgPct.setText(p.total > 0 ? (p.current + "/" + p.total + " · " + pct + "%") : (pct + "%"));
        tvTaskProgPct.setTextColor(p.active ? theme.blue : (p.completedOk ? theme.green : theme.orange));
        tvTaskProgDetail.setText(p.detail);
        btnTaskProgCancel.setVisibility(p.active ? VISIBLE : GONE);
        taskProgFill.setBackground(AppleUiKit.roundRect(
                p.active ? theme.blue : (p.completedOk ? theme.green : theme.orange), dp(4)));

        final int finalPct = pct;
        taskProgTrack.post(() -> {
            int fullW = taskProgTrack.getWidth();
            if (fullW <= 0) return;
            int fillW = Math.max(dp(8), (fullW * Math.max(3, finalPct)) / 100);
            ViewGroup.LayoutParams lp = taskProgFill.getLayoutParams();
            lp.width = fillW;
            taskProgFill.setLayoutParams(lp);
        });
        if (!p.active) {
            mainHandler.postDelayed(this::updateProgressBanner, 6200L);
        }
    }

    private void renderDateStrip() {
        dateStrip.removeAllViews();
        Set<String> recordedDates = new HashSet<>(db.getAvailableDates(30));
        // Only treat dates with actual chunks as having recording dots
        List<String> calendarDates = new ArrayList<>();
        Calendar cal = Calendar.getInstance();
        // Show 7 days ending today (oldest left -> today right, classic Apple Calendar / Health layout)
        for (int i = 6; i >= 0; i--) {
            Calendar c = (Calendar) cal.clone();
            c.add(Calendar.DAY_OF_MONTH, -i);
            calendarDates.add(YuyiProtocol.dateKey(c.getTimeInMillis()));
        }
        // Also prepend any older dates from DB if present, then sort chronologically (oldest left -> today right)
        for (String d : recordedDates) {
            if (!calendarDates.contains(d)) {
                calendarDates.add(d);
            }
        }
        Collections.sort(calendarDates);
        final String actualToday = YuyiProtocol.dateKey(System.currentTimeMillis());

        int screenW = ctx.getResources().getDisplayMetrics().widthPixels - dp(32);
        int cellW = Math.max(dp(46), screenW / 7);
        String[] weekNames = {"", "日", "一", "二", "三", "四", "五", "六"};

        for (String d : calendarDates) {
            boolean isSel = d.equals(selectedDate);
            boolean isToday = d.equals(actualToday);
            boolean hasData = !db.getChunksByDate(d).isEmpty();

            Calendar c = parseDateCal(d);
            String wLabel = weekNames[c.get(Calendar.DAY_OF_WEEK)];
            String dayNum = String.valueOf(c.get(Calendar.DAY_OF_MONTH));

            LinearLayout cell = new LinearLayout(ctx);
            cell.setOrientation(VERTICAL);
            cell.setGravity(Gravity.CENTER);
            cell.setLayoutParams(new LayoutParams(cellW, ViewGroup.LayoutParams.WRAP_CONTENT));
            cell.setPadding(0, dp(2), 0, dp(2));

            TextView tvWeek = new TextView(ctx);
            tvWeek.setText(wLabel);
            tvWeek.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            tvWeek.setTextColor(isSel ? theme.red : (isToday ? theme.blue : theme.labelSecondary));
            tvWeek.setGravity(Gravity.CENTER);
            cell.addView(tvWeek);

            TextView tvDay = new TextView(ctx);
            tvDay.setText(dayNum);
            tvDay.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            tvDay.setTypeface(Typeface.create("sans-serif-medium", (isSel || isToday) ? Typeface.BOLD : Typeface.NORMAL));
            tvDay.setTextColor(isSel ? Color.WHITE : (isToday ? theme.red : theme.labelPrimary));
            tvDay.setGravity(Gravity.CENTER);
            LayoutParams nlp = new LayoutParams(dp(32), dp(32));
            nlp.setMargins(0, dp(4), 0, dp(4));
            tvDay.setLayoutParams(nlp);
            if (isSel) {
                GradientDrawable bg = new GradientDrawable();
                bg.setShape(GradientDrawable.OVAL);
                bg.setColor(theme.red);
                tvDay.setBackground(bg);
            }
            cell.addView(tvDay);

            View dot = new View(ctx);
            dot.setLayoutParams(new LayoutParams(dp(4), dp(4)));
            if (hasData) {
                GradientDrawable dg = new GradientDrawable();
                dg.setShape(GradientDrawable.OVAL);
                dg.setColor(isSel ? theme.red : theme.labelTertiary);
                dot.setBackground(dg);
            }
            cell.addView(dot);

            cell.setOnClickListener(v -> {
                selectedDate = d;
                userPinnedHistory = !d.equals(actualToday);
                expandedEventId = -1L;
                showCollapsedEvents = false;
                showCollapsedChunks = false;
                refresh();
            });
            dateStrip.addView(cell);
        }

        if (dateHScroll != null && selectedDate.equals(actualToday)) {
            dateHScroll.post(() -> dateHScroll.fullScroll(View.FOCUS_RIGHT));
        }
    }

    private void renderContentList() {
        listContainer.removeAllViews();
        if (subTab == 0) {
            renderTimeline();
        } else {
            renderChunks();
        }
    }

    private void renderTimeline() {
        YuyiDb.DailySummary sum = db.getDailySummary(selectedDate);
        List<YuyiDb.TimelineEvent> events = db.getEventsByDate(selectedDate);
        List<YuyiDb.AudioChunk> chunks = db.getChunksByDate(selectedDate);

        // Apple Intelligence Glow Daily Summary Card
        if (sum != null && sum.overview != null && !sum.overview.isEmpty()) {
            AppleUiKit.AppleGlowCardLayout sc = new AppleUiKit.AppleGlowCardLayout(ctx, theme);
            sc.setPadding(dp(15), dp(13), dp(15), dp(13));

            TextView h = new TextView(ctx);
            h.setText("✦ 今日智能摘要");
            h.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            h.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            h.setTextColor(theme.purple);
            sc.addView(h);

            TextView body = new TextView(ctx);
            body.setText(sum.overview);
            body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
            body.setTextColor(theme.labelPrimary);
            body.setPadding(0, dp(6), 0, 0);
            body.setLineSpacing(dp(3), 1f);
            sc.addView(body);

            try {
                JSONArray todos = new JSONArray(sum.todosJson);
                if (todos.length() > 0) {
                    View div = AppleUiKit.hairline(ctx, theme, 0);
                    LayoutParams dlp = (LayoutParams) div.getLayoutParams();
                    dlp.setMargins(0, dp(10), 0, dp(8));
                    sc.addView(div);

                    TextView todoHdr = new TextView(ctx);
                    todoHdr.setText("待办事项");
                    todoHdr.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                    todoHdr.setTypeface(Typeface.DEFAULT_BOLD);
                    todoHdr.setTextColor(theme.orange);
                    sc.addView(todoHdr);

                    for (int i = 0; i < todos.length(); i++) {
                        TextView item = new TextView(ctx);
                        item.setText("○  " + todos.optString(i));
                        item.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
                        item.setTextColor(theme.labelPrimary);
                        item.setPadding(0, dp(4), 0, 0);
                        sc.addView(item);
                    }
                }
            } catch (Throwable ignored) {
            }
            addBottomGap(sc, 12);
            listContainer.addView(sc);
        }

        if (events.isEmpty()) {
            LinearLayout empty = AppleUiKit.insetCard(ctx, theme, 16);
            empty.setPadding(dp(18), dp(20), dp(18), dp(20));

            TextView title = new TextView(ctx);
            title.setText(chunks.isEmpty() ? "这一天还没有录音手记" : ("已同步 " + chunks.size() + " 段手表录音"));
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
            title.setTypeface(Typeface.DEFAULT_BOLD);
            title.setTextColor(theme.labelPrimary);
            empty.addView(title);

            TextView desc = new TextView(ctx);
            if (chunks.isEmpty()) {
                desc.setText("在手表端开启手动或定时自动录音，连着蓝牙即会自动同步到这里，并生成 24 小时忙碌节律图与 AI 时间线。");
            } else {
                desc.setText("上方 24h 节律图已自动绘制完成。点击下方按钮即可使用内置离线转写或自定义大模型整理今日时间线。");
            }
            desc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            desc.setTextColor(theme.labelSecondary);
            desc.setPadding(0, dp(6), 0, dp(12));
            desc.setLineSpacing(dp(3), 1f);
            empty.addView(desc);

            LinearLayout acts = new LinearLayout(ctx);
            acts.setOrientation(HORIZONTAL);
            if (!chunks.isEmpty()) {
                TextView btnAnalyze = AppleUiKit.pillLabel(ctx, "立即分析待处理片段", theme.blue, Color.WHITE);
                btnAnalyze.setPadding(dp(14), dp(8), dp(14), dp(8));
                btnAnalyze.setOnClickListener(v -> {
                    AnalysisPipeline.get(ctx).enqueuePendingAndErrors(selectedDate);
                    Toast.makeText(ctx, "已启动后台 AI 分析", Toast.LENGTH_SHORT).show();
                });
                acts.addView(btnAnalyze);
            }
            if (!prefs.getAnalyzerConfig().isReady()) {
                TextView btnCfg = AppleUiKit.pillLabel(ctx, "配置自定义模型", theme.blueSoftBg, theme.blue);
                btnCfg.setPadding(dp(14), dp(8), dp(14), dp(8));
                if (!chunks.isEmpty()) {
                    LayoutParams lp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    lp.setMargins(dp(8), 0, 0, 0);
                    btnCfg.setLayoutParams(lp);
                }
                btnCfg.setOnClickListener(v -> {
                    if (hostActions != null) hostActions.onOpenSettings();
                });
                acts.addView(btnCfg);
            }
            if (acts.getChildCount() > 0) empty.addView(acts);

            listContainer.addView(empty);
            return;
        }

        // Build chunk map once so we can inspect transcript length without repeated DB queries
        Map<String, YuyiDb.AudioChunk> chunkMap = new HashMap<>();
        for (YuyiDb.AudioChunk ch : chunks) {
            chunkMap.put(ch.chunkId, ch);
        }

        List<YuyiDb.TimelineEvent> mainEvents = new ArrayList<>();
        List<YuyiDb.TimelineEvent> lowEvents = new ArrayList<>();
        for (YuyiDb.TimelineEvent ev : events) {
            YuyiDb.AudioChunk ch = chunkMap.get(ev.chunkId);
            if (isLowContentEvent(ev, ch)) {
                lowEvents.add(ev);
            } else {
                mainEvents.add(ev);
            }
        }

        if (mainEvents.isEmpty() && !lowEvents.isEmpty()) {
            LinearLayout hint = AppleUiKit.insetCard(ctx, theme, 16);
            hint.setPadding(dp(16), dp(14), dp(16), dp(14));
            TextView ht = new TextView(ctx);
            ht.setText("当日暂无重点对话记录");
            ht.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            ht.setTypeface(Typeface.DEFAULT_BOLD);
            ht.setTextColor(theme.labelPrimary);
            hint.addView(ht);

            TextView hd = new TextView(ctx);
            hd.setText("已自动收起 " + lowEvents.size() + " 条极少文字或无实质内容的片段，如需核对可点击下方展开。");
            hd.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            hd.setTextColor(theme.labelSecondary);
            hd.setPadding(0, dp(4), 0, 0);
            hd.setLineSpacing(dp(2), 1f);
            hint.addView(hd);
            addBottomGap(hint, 10);
            listContainer.addView(hint);
        }

        // Apple Journal style expandable Timeline Cards (main meaningful events)
        for (YuyiDb.TimelineEvent ev : mainEvents) {
            addTimelineEventCard(ev, chunkMap.get(ev.chunkId), false);
        }

        // Collapsible drawer for low-content / noise-only events
        if (!lowEvents.isEmpty()) {
            LinearLayout toggle = makeCollapseToggleRow(
                    "已折叠 " + lowEvents.size() + " 条极少文字 / 无实质内容记录",
                    "包含零散短句、杂音或无有效对话的片段",
                    showCollapsedEvents,
                    () -> {
                        showCollapsedEvents = !showCollapsedEvents;
                        renderContentList();
                    });
            addBottomGap(toggle, 10);
            listContainer.addView(toggle);

            if (showCollapsedEvents) {
                for (YuyiDb.TimelineEvent ev : lowEvents) {
                    addTimelineEventCard(ev, chunkMap.get(ev.chunkId), true);
                }
            }
        }
    }

    private void addTimelineEventCard(YuyiDb.TimelineEvent ev, YuyiDb.AudioChunk cachedChunk, boolean muted) {
        final boolean isExpanded = (ev.id == expandedEventId);
        LinearLayout card = AppleUiKit.insetCard(ctx, theme, 16);
        card.setPadding(dp(15), dp(13), dp(15), dp(13));
        if (muted) card.setAlpha(0.84f);

        // Header row: Category accent dot + tabular time + category pill + chevron
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        View cDot = new View(ctx);
        GradientDrawable cdg = new GradientDrawable();
        cdg.setShape(GradientDrawable.OVAL);
        cdg.setColor(theme.categoryAccent(ev.category));
        cDot.setBackground(cdg);
        LayoutParams dlp = new LayoutParams(dp(8), dp(8));
        dlp.setMargins(0, 0, dp(7), 0);
        cDot.setLayoutParams(dlp);
        row.addView(cDot);

        TextView tvTime = new TextView(ctx);
        tvTime.setText(YuyiProtocol.hhmm(ev.startMs) + " – " + YuyiProtocol.hhmm(ev.endMs));
        tvTime.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tvTime.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tvTime.setFontFeatureSettings("tnum");
        tvTime.setTextColor(theme.labelSecondary);
        row.addView(tvTime);

        TextView tvCat = AppleUiKit.pillLabel(ctx, ev.category,
                theme.categorySoftBg(ev.category), theme.categoryAccent(ev.category));
        LayoutParams clp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.setMargins(dp(8), 0, 0, 0);
        tvCat.setLayoutParams(clp);
        row.addView(tvCat);

        View sp = new View(ctx);
        sp.setLayoutParams(new LayoutParams(0, 1, 1f));
        row.addView(sp);

        TextView tvChev = new TextView(ctx);
        tvChev.setText(isExpanded ? "收起 ▴" : "原声 ▾");
        tvChev.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvChev.setTextColor(theme.blue);
        row.addView(tvChev);
        card.addView(row);

        TextView tvTitle = new TextView(ctx);
        tvTitle.setText(ev.title);
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f);
        tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        tvTitle.setTextColor(theme.labelPrimary);
        tvTitle.setPadding(0, dp(7), 0, dp(4));
        card.addView(tvTitle);

        TextView tvSum = new TextView(ctx);
        tvSum.setText(ev.summary);
        tvSum.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tvSum.setTextColor(theme.labelSecondary);
        tvSum.setLineSpacing(dp(3), 1f);
        card.addView(tvSum);

        try {
            JSONArray kps = new JSONArray(ev.keyPointsJson);
            if (kps.length() > 0) {
                StringBuilder kb = new StringBuilder();
                for (int i = 0; i < kps.length(); i++) {
                    if (i > 0) kb.append("\n");
                    kb.append("• ").append(kps.optString(i));
                }
                TextView tvKp = new TextView(ctx);
                tvKp.setText(kb.toString());
                tvKp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                tvKp.setTextColor(theme.labelSecondary);
                tvKp.setPadding(0, dp(7), 0, 0);
                tvKp.setLineSpacing(dp(2), 1f);
                card.addView(tvKp);
            }
        } catch (Throwable ignored) {
        }

        // Expanded Voice Memos red waveform player + transcript drawer
        if (isExpanded) {
            View sep = AppleUiKit.hairline(ctx, theme, 0);
            LayoutParams sepLp = (LayoutParams) sep.getLayoutParams();
            sepLp.setMargins(0, dp(10), 0, dp(10));
            card.addView(sep);

            YuyiDb.AudioChunk chunk = cachedChunk != null ? cachedChunk : db.getChunkById(ev.chunkId);
            LinearLayout waveRow = new LinearLayout(ctx);
            waveRow.setOrientation(HORIZONTAL);
            waveRow.setGravity(Gravity.CENTER_VERTICAL);
            waveRow.setBackground(AppleUiKit.roundRect(theme.fillTertiary, dp(12)));
            waveRow.setPadding(dp(10), dp(8), dp(12), dp(8));

            TextView btnPlay = new TextView(ctx);
            btnPlay.setText("▶");
            btnPlay.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            btnPlay.setTextColor(Color.WHITE);
            btnPlay.setGravity(Gravity.CENTER);
            GradientDrawable pbg = new GradientDrawable();
            pbg.setShape(GradientDrawable.OVAL);
            pbg.setColor(theme.red);
            btnPlay.setBackground(pbg);
            LayoutParams plp = new LayoutParams(dp(32), dp(32));
            plp.setMargins(0, 0, dp(10), 0);
            btnPlay.setLayoutParams(plp);
            btnPlay.setOnClickListener(v -> {
                if (playAction != null) {
                    playAction.onPlayChunk(ev.chunkId, ev.startOffsetSec,
                            YuyiProtocol.hhmm(ev.startMs) + " " + ev.title);
                }
            });
            waveRow.addView(btnPlay);

            AppleUiKit.MiniWaveformBarView wf = new AppleUiKit.MiniWaveformBarView(
                    ctx, theme, ev.chunkId,
                    chunk != null ? chunk.avgRms : 800,
                    chunk != null ? chunk.speechSec : 60);
            wf.setLayoutParams(new LayoutParams(0, dp(30), 1f));
            wf.setOnClickListener(v -> {
                if (playAction != null) {
                    playAction.onPlayChunk(ev.chunkId, ev.startOffsetSec,
                            YuyiProtocol.hhmm(ev.startMs) + " " + ev.title);
                }
            });
            waveRow.addView(wf);
            card.addView(waveRow);

            List<YuyiDb.TranscriptSegment> segs = db.getSegmentsByChunk(ev.chunkId);
            if (!segs.isEmpty()) {
                TextView tvTip = new TextView(ctx);
                tvTip.setText("轻点任意一句：从该处播放，或标为「我」校准手表声纹");
                tvTip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                tvTip.setTextColor(theme.labelTertiary);
                tvTip.setPadding(0, dp(9), 0, dp(4));
                card.addView(tvTip);

                for (YuyiDb.TranscriptSegment s : segs) {
                    LinearLayout sRow = new LinearLayout(ctx);
                    sRow.setOrientation(HORIZONTAL);
                    sRow.setGravity(Gravity.TOP);
                    sRow.setPadding(dp(4), dp(5), dp(4), dp(5));

                    TextView tvTs = new TextView(ctx);
                    tvTs.setText(YuyiProtocol.hhmmss(s.startMs));
                    tvTs.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                    tvTs.setFontFeatureSettings("tnum");
                    tvTs.setTextColor(theme.labelTertiary);
                    tvTs.setPadding(0, dp(2), dp(6), 0);
                    sRow.addView(tvTs);

                    if (s.speaker != null && !s.speaker.isEmpty()) {
                        boolean isOwner = SpeakerVoiceprintEngine.OWNER_NAME.equals(s.speaker);
                        TextView tvSp = AppleUiKit.pillLabel(
                                ctx, s.speaker,
                                isOwner ? theme.blueSoftBg : theme.fillTertiary,
                                isOwner ? theme.blue : theme.purple);
                        tvSp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
                        tvSp.setPadding(dp(6), dp(1), dp(6), dp(1));
                        LayoutParams splp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                        splp.setMargins(0, dp(1), dp(6), 0);
                        tvSp.setLayoutParams(splp);
                        sRow.addView(tvSp);
                    }

                    TextView tvTxt = new TextView(ctx);
                    tvTxt.setText(s.text);
                    tvTxt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                    tvTxt.setTextColor(SpeakerVoiceprintEngine.OWNER_NAME.equals(s.speaker)
                            ? theme.labelPrimary : theme.labelSecondary);
                    tvTxt.setLineSpacing(dp(2), 1f);
                    tvTxt.setLayoutParams(new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                    sRow.addView(tvTxt);

                    sRow.setOnClickListener(v -> showSegmentActionDialog(chunk, ev, s));
                    card.addView(sRow);
                }
            }
        }

        card.setOnClickListener(v -> {
            expandedEventId = isExpanded ? -1L : ev.id;
            renderContentList();
        });

        addBottomGap(card, 10);
        listContainer.addView(card);
    }

    private void renderChunks() {
        List<YuyiDb.AudioChunk> chunks = db.getChunksByDate(selectedDate);
        if (chunks.isEmpty()) {
            LinearLayout empty = AppleUiKit.insetCard(ctx, theme, 16);
            empty.setPadding(dp(18), dp(22), dp(18), dp(22));
            TextView tv = new TextView(ctx);
            tv.setText("当日暂无手表同步的语音备忘录。");
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            tv.setTextColor(theme.labelSecondary);
            empty.addView(tv);
            listContainer.addView(empty);
            return;
        }

        List<YuyiDb.AudioChunk> mainChunks = new ArrayList<>();
        List<YuyiDb.AudioChunk> lowChunks = new ArrayList<>();
        for (YuyiDb.AudioChunk ch : chunks) {
            if (isLowContentChunk(ch)) {
                lowChunks.add(ch);
            } else {
                mainChunks.add(ch);
            }
        }

        if (mainChunks.isEmpty() && !lowChunks.isEmpty()) {
            LinearLayout hint = AppleUiKit.insetCard(ctx, theme, 16);
            hint.setPadding(dp(16), dp(14), dp(16), dp(14));
            TextView ht = new TextView(ctx);
            ht.setText("当日有效语音片段较少");
            ht.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            ht.setTypeface(Typeface.DEFAULT_BOLD);
            ht.setTextColor(theme.labelPrimary);
            hint.addView(ht);

            TextView hd = new TextView(ctx);
            hd.setText("共 " + lowChunks.size() + " 段静音或极少文字录音已自动折叠，点击下方可随时展开播放。");
            hd.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            hd.setTextColor(theme.labelSecondary);
            hd.setPadding(0, dp(4), 0, 0);
            hint.addView(hd);
            addBottomGap(hint, 10);
            listContainer.addView(hint);
        }

        for (YuyiDb.AudioChunk ch : mainChunks) {
            addChunkCard(ch, false);
        }

        if (!lowChunks.isEmpty()) {
            LinearLayout toggle = makeCollapseToggleRow(
                    "已折叠 " + lowChunks.size() + " 段静音 / 极少文字录音",
                    "有效文字不足 10 字或被判定为静音跳过，点此展开核对",
                    showCollapsedChunks,
                    () -> {
                        showCollapsedChunks = !showCollapsedChunks;
                        renderContentList();
                    });
            addBottomGap(toggle, 10);
            listContainer.addView(toggle);

            if (showCollapsedChunks) {
                for (YuyiDb.AudioChunk ch : lowChunks) {
                    addChunkCard(ch, true);
                }
            }
        }
    }

    private void addChunkCard(YuyiDb.AudioChunk ch, boolean muted) {
        LinearLayout card = AppleUiKit.insetCard(ctx, theme, 16);
        card.setPadding(dp(15), dp(13), dp(15), dp(13));
        if (muted) card.setAlpha(0.84f);

        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        TextView tvHead = new TextView(ctx);
        tvHead.setText(YuyiProtocol.hhmmss(ch.startMs) + " – " + YuyiProtocol.hhmmss(ch.endMs));
        tvHead.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tvHead.setTypeface(Typeface.DEFAULT_BOLD);
        tvHead.setFontFeatureSettings("tnum");
        tvHead.setTextColor(theme.labelPrimary);
        tvHead.setLayoutParams(new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(tvHead);

        TextView st = AppleUiKit.pillLabel(ctx, statusLabel(ch.analysisStatus),
                statusBg(ch.analysisStatus), statusFg(ch.analysisStatus));
        row.addView(st);
        card.addView(row);

        TextView sub = new TextView(ctx);
        sub.setText(("auto".equals(ch.mode) ? "定时录制" : "手动录制")
                + " · " + YuyiProtocol.formatDuration(ch.durationMs)
                + " · " + YuyiProtocol.formatBytes(ch.sizeBytes)
                + " · " + (ch.bitrate / 1000) + "kbps"
                + " · 人声 " + ch.speechSec + "s");
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        sub.setTextColor(theme.labelSecondary);
        sub.setPadding(0, dp(4), 0, dp(9));
        card.addView(sub);

        // Inline Apple Voice Memos red waveform preview
        AppleUiKit.MiniWaveformBarView wf = new AppleUiKit.MiniWaveformBarView(
                ctx, theme, ch.chunkId, ch.avgRms, ch.speechSec);
        LayoutParams wlp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(28));
        wlp.setMargins(0, 0, 0, dp(10));
        wf.setLayoutParams(wlp);
        wf.setOnClickListener(v -> {
            if (playAction != null) {
                playAction.onPlayChunk(ch.chunkId, 0, YuyiProtocol.hhmmss(ch.startMs) + " 原始录音");
            }
        });
        card.addView(wf);

        if (ch.analysisError != null && !ch.analysisError.isEmpty()) {
            TextView err = new TextView(ctx);
            err.setText("提示：" + ch.analysisError);
            err.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            err.setTextColor(theme.orange);
            err.setPadding(0, 0, 0, dp(8));
            card.addView(err);
        }

        TextView previewView = null;
        boolean longTranscript = ch.fullTranscript != null && ch.fullTranscript.length() > 140;
        String shortTranscript = longTranscript ? (ch.fullTranscript.substring(0, 140) + "…") : ch.fullTranscript;
        final boolean[] expanded = {false};
        if (ch.fullTranscript != null && !ch.fullTranscript.isEmpty()) {
            previewView = new TextView(ctx);
            previewView.setText(shortTranscript);
            previewView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            previewView.setTextColor(theme.labelSecondary);
            previewView.setPadding(0, 0, 0, dp(10));
            previewView.setLineSpacing(dp(2), 1f);
            card.addView(previewView);
        }

        LinearLayout btns = new LinearLayout(ctx);
        btns.setOrientation(HORIZONTAL);

        TextView btnPlay = AppleUiKit.pillLabel(ctx, "▶ 播放原声", theme.redSoftBg, theme.red);
        btnPlay.setPadding(dp(12), dp(6), dp(12), dp(6));
        btnPlay.setOnClickListener(v -> {
            if (playAction != null) {
                playAction.onPlayChunk(ch.chunkId, 0, YuyiProtocol.hhmmss(ch.startMs) + " 原始录音");
            }
        });
        btns.addView(btnPlay);

        if (longTranscript && previewView != null) {
            final TextView pv = previewView;
            TextView btnToggle = AppleUiKit.pillLabel(ctx, "展开全文", theme.blueSoftBg, theme.blue);
            btnToggle.setPadding(dp(12), dp(6), dp(12), dp(6));
            LayoutParams tlp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tlp.setMargins(dp(8), 0, 0, 0);
            btnToggle.setLayoutParams(tlp);
            Runnable toggleFull = () -> {
                expanded[0] = !expanded[0];
                pv.setText(expanded[0] ? ch.fullTranscript : shortTranscript);
                btnToggle.setText(expanded[0] ? "收起全文" : "展开全文");
            };
            pv.setOnClickListener(v -> toggleFull.run());
            btnToggle.setOnClickListener(v -> toggleFull.run());
            btns.addView(btnToggle);
        }

        TextView btnRe = AppleUiKit.pillLabel(ctx, "↻ 重新分析", theme.fillTertiary, theme.labelPrimary);
        btnRe.setPadding(dp(12), dp(6), dp(12), dp(6));
        LayoutParams lp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(8), 0, 0, 0);
        btnRe.setLayoutParams(lp);
        btnRe.setOnClickListener(v -> {
            AnalysisPipeline.get(ctx).reanalyzeChunk(ch.chunkId);
            Toast.makeText(ctx, "已加入重新分析队列", Toast.LENGTH_SHORT).show();
        });
        btns.addView(btnRe);
        card.addView(btns);

        addBottomGap(card, 10);
        listContainer.addView(card);
    }

    private static final String[] LOW_CONTENT_KEYWORDS = new String[]{
            "无实质", "零散语音", "无有效", "无明确", "无明显", "未形成", "杂音",
            "无内容", "无对话", "环境音", "静音", "仅有一两", "无法识别"
    };

    private boolean isLowContentEvent(YuyiDb.TimelineEvent ev, YuyiDb.AudioChunk chunk) {
        String combined = ((ev.title != null ? ev.title : "") + " " + (ev.summary != null ? ev.summary : ""));
        for (String kw : LOW_CONTENT_KEYWORDS) {
            if (combined.contains(kw)) return true;
        }
        if (chunk != null) {
            if ("silent".equals(chunk.analysisStatus)) return true;
            if (chunk.fullTranscript != null && AnalysisPipeline.meaningfulCharCount(chunk.fullTranscript) < 12) {
                return true;
            }
        }
        return false;
    }

    private boolean isLowContentChunk(YuyiDb.AudioChunk ch) {
        if ("pending".equals(ch.analysisStatus)
                || "processing".equals(ch.analysisStatus)
                || "error".equals(ch.analysisStatus)) {
            return false;
        }
        if ("silent".equals(ch.analysisStatus)) return true;
        return AnalysisPipeline.meaningfulCharCount(ch.fullTranscript) < 10;
    }

    private LinearLayout makeCollapseToggleRow(String title, String subtitle, boolean expanded, Runnable onToggle) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setBackground(AppleUiKit.roundRectBorder(theme.surface, dp(14), 1, theme.cardBorder));
        box.setPadding(dp(14), dp(11), dp(14), dp(11));

        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(VERTICAL);
        col.setLayoutParams(new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView tvT = new TextView(ctx);
        tvT.setText(title);
        tvT.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        tvT.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tvT.setTextColor(theme.labelSecondary);
        col.addView(tvT);

        if (subtitle != null && !subtitle.isEmpty()) {
            TextView tvS = new TextView(ctx);
            tvS.setText(subtitle);
            tvS.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            tvS.setTextColor(theme.labelTertiary);
            tvS.setPadding(0, dp(2), 0, 0);
            col.addView(tvS);
        }
        box.addView(col);

        TextView tvAct = AppleUiKit.pillLabel(
                ctx, expanded ? "收起 ▴" : "展开 ▾", theme.blueSoftBg, theme.blue);
        tvAct.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvAct.setPadding(dp(10), dp(5), dp(10), dp(5));
        LayoutParams alp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        alp.setMargins(dp(8), 0, 0, 0);
        tvAct.setLayoutParams(alp);
        box.addView(tvAct);

        box.setOnClickListener(v -> {
            if (onToggle != null) onToggle.run();
        });
        return box;
    }

    /** Interactive dialog when tapping any transcript sentence: play from offset OR enroll watch voiceprint! */
    private void showSegmentActionDialog(YuyiDb.AudioChunk chunk, YuyiDb.TimelineEvent ev, YuyiDb.TranscriptSegment seg) {
        String tsStr = YuyiProtocol.hhmmss(seg.startMs);
        String preview = seg.text.length() > 28 ? (seg.text.substring(0, 28) + "…") : seg.text;
        String curSp = (seg.speaker != null && !seg.speaker.isEmpty()) ? ("（当前：" + seg.speaker + "）") : "";
        String[] items = new String[]{
                "▶ 从 " + tsStr + " 播放原声",
                "✦ 这句是我说的（加入我的手表声纹库）",
                "↻ 用我的声纹重标本段说话人（<1秒）",
                "✦ 重标说话人并刷新本段 AI 总结"
        };
        new AlertDialog.Builder(ctx)
                .setTitle(tsStr + curSp + "\n「" + preview + "」")
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        if (playAction != null) {
                            playAction.onPlayChunk(ev.chunkId, seg.offsetSec, tsStr + " " + ev.title);
                        }
                    } else if (which == 1) {
                        if (chunk == null) {
                            Toast.makeText(ctx, "未找到本地音频文件", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        if (!SpeakerVoiceprintEngine.isModelReady(ctx)) {
                            Toast.makeText(ctx, "请先在「设置」下载离线中文声纹模型 (~27MB)", Toast.LENGTH_LONG).show();
                            return;
                        }
                        Toast.makeText(ctx, "正在提取手表原声声纹…", Toast.LENGTH_SHORT).show();
                        new Thread(() -> {
                            try {
                                int durSec = Math.max(2, (int) Math.round((seg.endMs - seg.startMs) / 1000.0));
                                SpeakerVoiceprintEngine.EnrollResult res =
                                        SpeakerVoiceprintEngine.enrollFromAudioFileSegment(
                                                ctx, SpeakerVoiceprintEngine.OWNER_NAME,
                                                new File(chunk.filePath), seg.offsetSec, seg.offsetSec + durSec);
                                if (res.ok) {
                                    db.updateSegmentSpeaker(seg.id, SpeakerVoiceprintEngine.OWNER_NAME);
                                }
                                mainHandler.post(() -> {
                                    Toast.makeText(ctx, (res.ok ? "✅ " : "提示：") + res.message, Toast.LENGTH_LONG).show();
                                    refresh();
                                });
                            } catch (Throwable e) {
                                mainHandler.post(() -> Toast.makeText(ctx, "校准失败：" + e.getMessage(), Toast.LENGTH_LONG).show());
                            }
                        }, "YuyiEnrollSeg").start();
                    } else if (which == 2 || which == 3) {
                        if (!SpeakerVoiceprintEngine.isModelReady(ctx)) {
                            Toast.makeText(ctx, "离线声纹模型未就绪", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        boolean refreshLlm = (which == 3);
                        Toast.makeText(ctx, refreshLlm ? "正在重标说话人并刷新 AI 总结…" : "正在离线重标本段说话人…", Toast.LENGTH_SHORT).show();
                        AnalysisPipeline.get(ctx).relabelChunkSpeakersAsync(ev.chunkId, refreshLlm, (chunksDone, ownerHits) ->
                                mainHandler.post(() -> {
                                    Toast.makeText(ctx, "✅ 已重标完成，识别出「我」发言 " + ownerHits + " 句", Toast.LENGTH_LONG).show();
                                    refresh();
                                }));
                    }
                })
                .show();
    }

    /** iOS 18 style bottom sheet for Watch telemetry, remote recording & batch AI triggers. */
    private void showWatchBottomSheet() {
        Dialog dlg = new Dialog(ctx);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout sheet = new LinearLayout(ctx);
        sheet.setOrientation(VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(theme.isDark ? 0xFF1C1C1E : 0xFFF2F2F7);
        float r = dp(22);
        bg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        sheet.setBackground(bg);
        sheet.setPadding(dp(18), dp(10), dp(18), dp(26));

        // Grab handle
        View handle = new View(ctx);
        handle.setBackground(AppleUiKit.roundRect(theme.labelTertiary, dp(3)));
        LayoutParams hlp = new LayoutParams(dp(38), dp(4));
        hlp.gravity = Gravity.CENTER_HORIZONTAL;
        hlp.setMargins(0, 0, 0, dp(14));
        handle.setLayoutParams(hlp);
        sheet.addView(handle);

        long lastSeen = prefs.getWatchLastSeenMs();
        boolean online = lastSeen > 0 && (System.currentTimeMillis() - lastSeen) < 10 * 60_000L;
        boolean rec = prefs.isWatchRecording();
        int batt = prefs.getWatchBattery();

        TextView tvName = new TextView(ctx);
        tvName.setText(prefs.getWatchName());
        tvName.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
        tvName.setTypeface(Typeface.DEFAULT_BOLD);
        tvName.setTextColor(theme.labelPrimary);
        sheet.addView(tvName);

        TextView tvRecBadge = AppleUiKit.pillLabel(
                ctx,
                rec ? ("● 正在录音（" + ("auto".equals(prefs.getWatchMode()) ? "定时模式" : "手动模式") + "）")
                        : (online ? "○ 当前未录音 · 待机中" : "○ 手表暂未连接"),
                rec ? theme.blueSoftBg : theme.fillTertiary,
                rec ? theme.blue : theme.labelSecondary);
        LayoutParams rblp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rblp.setMargins(0, dp(8), 0, dp(4));
        tvRecBadge.setLayoutParams(rblp);
        sheet.addView(tvRecBadge);

        StringBuilder meta = new StringBuilder();
        meta.append(online ? "已连接" : "等待握手").append(" · ").append(lastSyncBanner);
        if (lastSeen > 0) meta.append("\n上次同步 ").append(YuyiProtocol.hhmmss(lastSeen));
        if (batt >= 0) meta.append(" · 电量 ").append(batt).append("%");
        if (prefs.getWatchFreeBytes() > 0) meta.append(" · 剩余 ").append(YuyiProtocol.formatBytes(prefs.getWatchFreeBytes()));
        if (prefs.getWatchPendingCount() > 0) meta.append(" · 待传 ").append(prefs.getWatchPendingCount()).append(" 段");
        String modeLabel = PhonePrefs.ANALYSIS_MODE_MULTIMODAL.equals(prefs.getAnalysisMode()) ? "多模态直传" : "独立 ASR+LLM";
        int pm = prefs.getWatchPowerMode();
        String pmLabel = pm == PhonePrefs.WATCH_POWER_DEEP_SLEEP ? "深度省电"
                : (pm == PhonePrefs.WATCH_POWER_SMART_VAD ? "语音省电" : "连续录");
        meta.append("\n手表省电档位：").append(pmLabel)
                .append(" · 分析：").append(modeLabel).append(" (").append(prefs.getAnalyzerConfig().model).append(")");

        TextView tvMeta = new TextView(ctx);
        tvMeta.setText(meta.toString());
        tvMeta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tvMeta.setTextColor(theme.labelSecondary);
        tvMeta.setLineSpacing(dp(3), 1f);
        tvMeta.setPadding(0, dp(6), 0, dp(16));
        sheet.addView(tvMeta);

        // Primary action: Remote start / stop watch recording (pushes immediately via Active Pull)
        TextView btnRemote = makeSheetAction(
                rec ? "停止手表当前录音" : "远程开启手表录音",
                rec ? theme.red : theme.blue, Color.WHITE);
        btnRemote.setOnClickListener(v -> {
            String cmd = rec ? "stop_manual" : "start_manual";
            prefs.queueRemoteCmd(cmd);
            PhoneSyncService.triggerPullFromWatch(ctx, cmd);
            Toast.makeText(ctx, rec ? "已下发停止指令，正在即时同步…" : "已下发开录指令，正在即时同步…", Toast.LENGTH_SHORT).show();
            dlg.dismiss();
        });
        sheet.addView(btnRemote);

        // Grouped secondary actions
        LinearLayout grp = AppleUiKit.insetCard(ctx, theme, 14);
        LayoutParams glp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        glp.setMargins(0, dp(10), 0, dp(12));
        grp.setLayoutParams(glp);

        TextView rowPull = makeSheetGroupRow("立即从手表拉取同步（蓝牙 + Wi-Fi 加速）", theme.blue);
        rowPull.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        rowPull.setOnClickListener(v -> {
            PhoneSyncService.triggerPullFromWatch(ctx, "");
            Toast.makeText(ctx, "正在主动连接手表拉取状态与录音…", Toast.LENGTH_SHORT).show();
            dlg.dismiss();
        });
        grp.addView(rowPull);
        grp.addView(AppleUiKit.hairline(ctx, theme, 14));

        TextView row1 = makeSheetGroupRow("分析全部待处理片段", theme.blue);
        row1.setOnClickListener(v -> {
            AnalysisPipeline.get(ctx).enqueuePendingAndErrors("");
            Toast.makeText(ctx, "已触发后台 AI 分析队列", Toast.LENGTH_SHORT).show();
            dlg.dismiss();
        });
        grp.addView(row1);
        grp.addView(AppleUiKit.hairline(ctx, theme, 14));

        TextView row2 = makeSheetGroupRow("重新汇总 " + selectedDate + " 摘要", theme.labelPrimary);
        row2.setOnClickListener(v -> {
            AnalysisPipeline.get(ctx).rebuildDailySummaryAsync(selectedDate);
            Toast.makeText(ctx, "正在重新汇总 " + selectedDate, Toast.LENGTH_SHORT).show();
            dlg.dismiss();
        });
        grp.addView(row2);
        sheet.addView(grp);

        TextView btnClose = makeSheetAction("完成", theme.surface, theme.labelPrimary);
        btnClose.setOnClickListener(v -> dlg.dismiss());
        sheet.addView(btnClose);

        dlg.setContentView(sheet);
        Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setGravity(Gravity.BOTTOM);
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT);
        }
        dlg.show();
    }

    private TextView makeSheetAction(String text, int bg, int fg) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextColor(fg);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(14), dp(13), dp(14), dp(13));
        tv.setBackground(AppleUiKit.roundRect(bg, dp(14)));
        return tv;
    }

    private TextView makeSheetGroupRow(String text, int fg) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tv.setTextColor(fg);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(14), dp(13), dp(14), dp(13));
        return tv;
    }

    private void addBottomGap(View v, int gapDp) {
        LayoutParams lp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(gapDp));
        v.setLayoutParams(lp);
    }

    private static Calendar parseDateCal(String dateKey) {
        Calendar c = Calendar.getInstance();
        try {
            String[] p = dateKey.split("-");
            if (p.length == 3) {
                c.set(Integer.parseInt(p[0]), Integer.parseInt(p[1]) - 1, Integer.parseInt(p[2]), 12, 0, 0);
            }
        } catch (Throwable ignored) {
        }
        return c;
    }

    private static String formatFriendlyHeaderDate(String dateKey) {
        Calendar c = parseDateCal(dateKey);
        String today = YuyiProtocol.dateKey(System.currentTimeMillis());
        String base = new SimpleDateFormat("M月d日 EEEE", Locale.CHINA).format(c.getTime());
        return dateKey.equals(today) ? ("今天 · " + base) : base;
    }

    private String statusLabel(String st) {
        if ("done".equals(st)) return "已分析";
        if ("transcribed".equals(st)) return "已离线转写";
        if ("processing".equals(st)) return "分析中";
        if ("silent".equals(st)) return "静音跳过";
        if ("error".equals(st)) return "需重试";
        return "待分析";
    }

    private int statusBg(String st) {
        if ("done".equals(st)) return theme.greenSoftBg;
        if ("transcribed".equals(st)) return theme.blueSoftBg;
        if ("processing".equals(st)) return theme.blueSoftBg;
        if ("error".equals(st)) return theme.redSoftBg;
        return theme.fillTertiary;
    }

    private int statusFg(String st) {
        if ("done".equals(st)) return theme.green;
        if ("transcribed".equals(st)) return theme.blue;
        if ("processing".equals(st)) return theme.blue;
        if ("error".equals(st)) return theme.red;
        return theme.labelSecondary;
    }

    private int dp(int v) {
        return AppleUiKit.dp(ctx, v);
    }
}
