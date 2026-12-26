package com.yaling.yuyi.watch;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.StatFs;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Apple watchOS 11 Voice Memos & Sleep inspired UI for Xiaomi Watch 5 eSIM (480x480 / 240x240dp OLED):
 * - Pure black OLED background, gesture swipe left/right between 3 clean pages + bottom pagination dots
 * - Page 0 (Voice Recorder):
 *     Idle: Classic double-ring red shutter button + crisp schedule/sync subtitle
 *     Recording: Tabular timer (MM:SS.d) + Live scrolling Apple Red waveform with blue playhead
 *                + Circular Flag & Stop action buttons
 * - Page 1 (Auto Schedule):
 *     Grouped #1C1C1E capsules with authentic Apple green toggle, time range presets & hour nudgers
 * - Page 2 (Sync & 7-Day Storage):
 *     Segmented green/blue storage bar, Apple blue Sync Now capsule, AAC bitrate switcher & battery whitelist
 */
public class MainActivity extends Activity {

    private static final int REQ_PERMS = 1001;

    private WatchPrefs prefs;
    private ChunkDb db;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat clockFmt = new SimpleDateFormat("HH:mm", Locale.US);

    private int currentPage = 0; // 0=Record, 1=Schedule, 2=Storage
    private float touchDownX = 0f;
    private float touchDownY = 0f;
    private boolean swiped = false;

    private View[] pages = new View[3];
    private WatchAppleViews.PageDotsView pageDots;
    private WatchAppleViews.RecordingBezelRingView bezelRing;

    // Page 0: Record views
    private TextView tvClock;
    private TextView tvTopState;
    private LinearLayout idleBox;
    private WatchAppleViews.AppleRecordButton btnIdleRecord;
    private TextView tvIdleHint;
    private TextView tvIdleSub;
    private LinearLayout activeBox;
    private TextView tvLiveTimer;
    private WatchAppleViews.LiveWaveformView liveWaveform;
    private WatchAppleViews.AppleRoundButton btnFlag;
    private WatchAppleViews.AppleRoundButton btnStop;
    private long flagToastUntilMs = 0L;
    private int blinkTick = 0;

    // Page 1: Schedule views
    private WatchAppleViews.AppleToggleView swAuto;
    private TextView tvScheduleRange;
    private TextView tvScheduleDays;
    private TextView[] presetChips = new TextView[3];

    // Page 2: Storage & Sync views
    private TextView tvStoreChunks;
    private TextView tvStoreBytes;
    private WatchAppleViews.StorageBarView storageBar;
    private TextView tvStoreDetail;
    private TextView tvSyncState;
    private TextView btnSyncNow;
    private TextView tvBitrateVal;
    private TextView tvVadVal;
    private TextView tvSensVal;
    private TextView tvBattVal;

    // Live runtime state
    private boolean isRecording = false;
    private String recordMode = "idle";
    private long elapsedMs = 0L;
    private boolean micWaiting = false;
    private boolean micSilenced = false;
    private boolean syncing = false;
    private String syncText = "";
    private boolean wasRecordingUi = false;

    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            isRecording = intent.getBooleanExtra("recording", false);
            recordMode = intent.getStringExtra("mode");
            elapsedMs = intent.getLongExtra("elapsed_ms", 0L);
            micWaiting = intent.getBooleanExtra("mic_waiting", false);
            micSilenced = intent.getBooleanExtra("mic_silenced", false);
            syncing = intent.getBooleanExtra("syncing", false);
            String st = intent.getStringExtra("sync_text");
            if (st != null && !st.isEmpty()) syncText = st;
            refreshUi();
        }
    };

    // High-smoothness foreground-only waveform & clock ticker (paused immediately in onPause -> 0 idle power)
    private final Runnable liveTicker = new Runnable() {
        @Override
        public void run() {
            boolean recNow = WatchRecorderService.peekIsRecording();
            if (recNow) {
                isRecording = true;
                recordMode = WatchRecorderService.peekMode();
                elapsedMs = WatchRecorderService.peekElapsedMs();
                micWaiting = WatchRecorderService.peekMicWaiting();
                micSilenced = WatchRecorderService.peekMicSilenced();
                if (!wasRecordingUi) {
                    liveWaveform.reset();
                    refreshUi();
                }
                float lvl = WatchRecorderService.peekLiveLevel();
                liveWaveform.pushSample(lvl, micWaiting);
                bezelRing.stepPulse(lvl);
                tvLiveTimer.setText(formatTabularTime(elapsedMs));
                blinkTick++;
                if (blinkTick % 5 == 0) {
                    updateTopHeader();
                }
            } else if (wasRecordingUi) {
                isRecording = false;
                refreshUi();
            } else {
                tvClock.setText(clockFmt.format(new Date()));
            }
            uiHandler.postDelayed(this, recNow ? 80L : 1000L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = new WatchPrefs(this);
        db = ChunkDb.get(this);

        buildUi();
        requestNeededPermissions();

        if (db.getStats().pendingChunks > 0 && !prefs.isManualActive()
                && !ScheduleEngine.evaluate(prefs, System.currentTimeMillis()).active) {
            WatchRecorderService.sendAction(this, WatchRecorderService.ACTION_SYNC_NOW);
        } else if (prefs.isManualActive()
                || ScheduleEngine.evaluate(prefs, System.currentTimeMillis()).active) {
            WatchRecorderService.sendAction(this, WatchRecorderService.ACTION_EVAL_SCHEDULE);
        } else if (prefs.isAutoEnabled()) {
            ScheduleEngine.scheduleNextAlarm(this, prefs);
        }
        syncSnapshotFromService();
        // While foreground (TOP), opportunistically upgrade FGS to MICROPHONE & reopen silenced mic
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                && (prefs.isAutoEnabled() || prefs.isManualActive()
                || WatchRecorderService.peekIsRecording() || WatchRecorderService.peekMicSilenced())) {
            WatchRecorderService.sendAction(this, WatchRecorderService.ACTION_FOREGROUND_UPGRADE);
        }
        refreshUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        IntentFilter f = new IntentFilter(WatchRecorderService.BROADCAST_STATE);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(stateReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(stateReceiver, f);
        }
        syncSnapshotFromService();
        // While foreground (TOP), opportunistically upgrade FGS to MICROPHONE & reopen silenced mic
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                && (prefs.isAutoEnabled() || prefs.isManualActive()
                || WatchRecorderService.peekIsRecording() || WatchRecorderService.peekMicSilenced())) {
            WatchRecorderService.sendAction(this, WatchRecorderService.ACTION_FOREGROUND_UPGRADE);
        }
        refreshUi();
        uiHandler.removeCallbacks(liveTicker);
        uiHandler.post(liveTicker);
    }

    @Override
    protected void onPause() {
        super.onPause();
        uiHandler.removeCallbacks(liveTicker);
        try {
            unregisterReceiver(stateReceiver);
        } catch (Throwable ignored) {
        }
    }

    private void syncSnapshotFromService() {
        isRecording = WatchRecorderService.peekIsRecording();
        recordMode = WatchRecorderService.peekMode();
        elapsedMs = WatchRecorderService.peekElapsedMs();
        micWaiting = WatchRecorderService.peekMicWaiting();
        micSilenced = WatchRecorderService.peekMicSilenced();
        syncing = WatchRecorderService.peekSyncing();
        String st = WatchRecorderService.peekSyncText();
        if (st != null && !st.isEmpty()) syncText = st;
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        int act = ev.getActionMasked();
        if (act == MotionEvent.ACTION_DOWN) {
            touchDownX = ev.getRawX();
            touchDownY = ev.getRawY();
            swiped = false;
        } else if (act == MotionEvent.ACTION_UP && !swiped) {
            float dx = ev.getRawX() - touchDownX;
            float dy = ev.getRawY() - touchDownY;
            if (Math.abs(dx) > dp(38) && Math.abs(dx) > Math.abs(dy) * 1.45f) {
                swiped = true;
                if (dx < 0 && currentPage < 2) {
                    vibrateTick();
                    switchPage(currentPage + 1);
                    return true;
                } else if (dx > 0 && currentPage > 0) {
                    vibrateTick();
                    switchPage(currentPage - 1);
                    return true;
                }
            }
        }
        return super.dispatchTouchEvent(ev);
    }

    private void buildUi() {
        FrameLayout outer = new FrameLayout(this);
        outer.setBackgroundColor(WatchAppleViews.COLOR_BG);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.TRANSPARENT);
        root.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Page host occupying all space above the bottom indicator strip (prevents overlap)
        FrameLayout pageHost = new FrameLayout(this);
        pageHost.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        pages[0] = buildRecordPage();
        pages[1] = buildSchedulePage();
        pages[2] = buildStoragePage();

        for (View p : pages) {
            pageHost.addView(p);
        }
        root.addView(pageHost);

        // Dedicated non-overlapping bottom watchOS pagination dots strip
        pageDots = new WatchAppleViews.PageDotsView(this);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(96), dp(22));
        dotLp.gravity = Gravity.CENTER_HORIZONTAL;
        dotLp.bottomMargin = dp(6);
        pageDots.setLayoutParams(dotLp);
        pageDots.setOnClickListener(v -> {
            vibrateTick();
            switchPage((currentPage + 1) % 3);
        });
        root.addView(pageDots);

        outer.addView(root);

        // Bezel-hugging pulsing red halo ring visible ONLY while recording
        bezelRing = new WatchAppleViews.RecordingBezelRingView(this);
        bezelRing.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        bezelRing.setVisibility(View.GONE);
        outer.addView(bezelRing);

        setContentView(outer);
        switchPage(0);
    }

    private View buildRecordPage() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(dp(16), dp(14), dp(16), dp(4));
        box.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Top watchOS clock + subtle live status
        tvClock = new TextView(this);
        tvClock.setText(clockFmt.format(new Date()));
        tvClock.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvClock.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tvClock.setTextColor(WatchAppleViews.COLOR_LABEL_SECONDARY);
        tvClock.setGravity(Gravity.CENTER);
        box.addView(tvClock);

        tvTopState = new TextView(this);
        tvTopState.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        tvTopState.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tvTopState.setTextColor(WatchAppleViews.COLOR_LABEL_PRIMARY);
        tvTopState.setGravity(Gravity.CENTER);
        tvTopState.setPadding(dp(10), dp(3), dp(10), dp(3));
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stLp.setMargins(0, dp(3), 0, dp(2));
        tvTopState.setLayoutParams(stLp);
        box.addView(tvTopState);

        // Middle interactive stage
        FrameLayout stage = new FrameLayout(this);
        stage.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // --- Idle State: Calm dark charcoal mic button (unmistakably NOT recording) ---
        idleBox = new LinearLayout(this);
        idleBox.setOrientation(LinearLayout.VERTICAL);
        idleBox.setGravity(Gravity.CENTER);
        idleBox.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        btnIdleRecord = new WatchAppleViews.AppleRecordButton(this);
        LinearLayout.LayoutParams recLp = new LinearLayout.LayoutParams(dp(80), dp(80));
        recLp.setMargins(0, dp(2), 0, dp(6));
        btnIdleRecord.setLayoutParams(recLp);
        btnIdleRecord.setOnClickListener(v -> {
            vibrateMedium();
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestNeededPermissions();
                return;
            }
            liveWaveform.reset();
            WatchRecorderService.sendAction(this, WatchRecorderService.ACTION_START_MANUAL);
        });
        idleBox.addView(btnIdleRecord);

        tvIdleHint = new TextView(this);
        tvIdleHint.setText("轻点开始录音");
        tvIdleHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tvIdleHint.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tvIdleHint.setTextColor(0xFFE5E5EA);
        tvIdleHint.setGravity(Gravity.CENTER);
        idleBox.addView(tvIdleHint);

        tvIdleSub = new TextView(this);
        tvIdleSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        tvIdleSub.setTextColor(WatchAppleViews.COLOR_LABEL_SECONDARY);
        tvIdleSub.setGravity(Gravity.CENTER);
        tvIdleSub.setPadding(0, dp(2), 0, 0);
        idleBox.addView(tvIdleSub);
        stage.addView(idleBox);

        // --- Recording State: Tabular Timer + Scrolling Apple Red Waveform + Flag/Stop ---
        activeBox = new LinearLayout(this);
        activeBox.setOrientation(LinearLayout.VERTICAL);
        activeBox.setGravity(Gravity.CENTER);
        activeBox.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        tvLiveTimer = new TextView(this);
        tvLiveTimer.setText("00:00.0");
        tvLiveTimer.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        tvLiveTimer.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        tvLiveTimer.setFontFeatureSettings("tnum");
        tvLiveTimer.setTextColor(WatchAppleViews.COLOR_LABEL_PRIMARY);
        tvLiveTimer.setGravity(Gravity.CENTER);
        activeBox.addView(tvLiveTimer);

        liveWaveform = new WatchAppleViews.LiveWaveformView(this);
        LinearLayout.LayoutParams wfLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(50));
        wfLp.setMargins(0, dp(4), 0, dp(8));
        liveWaveform.setLayoutParams(wfLp);
        activeBox.addView(liveWaveform);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER);

        btnFlag = new WatchAppleViews.AppleRoundButton(this, WatchAppleViews.AppleRoundButton.ICON_FLAG);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(dp(44), dp(44));
        flp.setMargins(0, 0, dp(18), 0);
        btnFlag.setLayoutParams(flp);
        btnFlag.setOnClickListener(v -> {
            vibrateTick();
            liveWaveform.dropFlagMarker();
            WatchRecorderService.sendAction(this, WatchRecorderService.ACTION_ADD_MARKER);
            flagToastUntilMs = System.currentTimeMillis() + 2000L;
            updateTopHeader();
        });
        btnRow.addView(btnFlag);

        btnStop = new WatchAppleViews.AppleRoundButton(this, WatchAppleViews.AppleRoundButton.ICON_STOP);
        btnStop.setLayoutParams(new LinearLayout.LayoutParams(dp(44), dp(44)));
        btnStop.setOnClickListener(v -> {
            vibrateMedium();
            WatchRecorderService.sendAction(this, WatchRecorderService.ACTION_STOP_MANUAL);
        });
        btnRow.addView(btnStop);

        activeBox.addView(btnRow);
        activeBox.setVisibility(View.GONE);
        stage.addView(activeBox);

        box.addView(stage);
        return box;
    }

    private View buildSchedulePage() {
        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        sv.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(dp(22), dp(14), dp(22), dp(16));

        TextView title = new TextView(this);
        title.setText("定时录音");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(WatchAppleViews.COLOR_APPLE_ORANGE);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, 0, 0, dp(8));
        box.addView(title);

        // Capsule 1: Master switch
        LinearLayout toggleCard = makeWatchCard();
        toggleCard.setOrientation(LinearLayout.HORIZONTAL);
        toggleCard.setGravity(Gravity.CENTER_VERTICAL);
        toggleCard.setPadding(dp(12), dp(10), dp(12), dp(10));

        TextView tvAutoLbl = new TextView(this);
        tvAutoLbl.setText("自动定时");
        tvAutoLbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tvAutoLbl.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tvAutoLbl.setTextColor(Color.WHITE);
        tvAutoLbl.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        toggleCard.addView(tvAutoLbl);

        swAuto = new WatchAppleViews.AppleToggleView(this);
        swAuto.setLayoutParams(new LinearLayout.LayoutParams(dp(42), dp(25)));
        toggleCard.addView(swAuto);

        toggleCard.setOnClickListener(v -> {
            vibrateTick();
            boolean next = !prefs.isAutoEnabled();
            prefs.setAutoEnabled(next);
            ScheduleEngine.scheduleNextAlarm(this, prefs);
            WatchRecorderService.sendAction(this, WatchRecorderService.ACTION_CONFIG_CHANGED);
            refreshUi();
        });
        box.addView(toggleCard);

        // Capsule 2: Active schedule slot + quick presets + hour nudgers
        LinearLayout slotCard = makeWatchCard();
        slotCard.setOrientation(LinearLayout.VERTICAL);
        slotCard.setGravity(Gravity.CENTER_HORIZONTAL);
        slotCard.setPadding(dp(10), dp(10), dp(10), dp(10));

        tvScheduleRange = new TextView(this);
        tvScheduleRange.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        tvScheduleRange.setTypeface(Typeface.DEFAULT_BOLD);
        tvScheduleRange.setFontFeatureSettings("tnum");
        tvScheduleRange.setTextColor(Color.WHITE);
        tvScheduleRange.setGravity(Gravity.CENTER);
        slotCard.addView(tvScheduleRange);

        tvScheduleDays = new TextView(this);
        tvScheduleDays.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        tvScheduleDays.setTextColor(WatchAppleViews.COLOR_LABEL_SECONDARY);
        tvScheduleDays.setPadding(0, dp(2), 0, dp(8));
        slotCard.addView(tvScheduleDays);

        // Presets row
        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.setGravity(Gravity.CENTER);
        String[] presetLabels = {"09-21", "08-22", "全天"};
        int[][] presetVals = {{9 * 60, 21 * 60}, {8 * 60, 22 * 60}, {0, 24 * 60}};
        for (int i = 0; i < 3; i++) {
            final int sMin = presetVals[i][0];
            final int eMin = presetVals[i][1];
            TextView p = makeMiniPill(presetLabels[i]);
            p.setOnClickListener(v -> applyPreset(sMin, eMin));
            presetChips[i] = p;
            row1.addView(p);
        }
        slotCard.addView(row1);

        // Fine hour adjust row
        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.setGravity(Gravity.CENTER);
        row2.setPadding(0, dp(6), 0, 0);
        TextView b1 = makeMiniPill("起-");
        b1.setOnClickListener(v -> adjustPrimarySlot(-60, 0));
        TextView b2 = makeMiniPill("起+");
        b2.setOnClickListener(v -> adjustPrimarySlot(60, 0));
        TextView b3 = makeMiniPill("止-");
        b3.setOnClickListener(v -> adjustPrimarySlot(0, -60));
        TextView b4 = makeMiniPill("止+");
        b4.setOnClickListener(v -> adjustPrimarySlot(0, 60));
        row2.addView(b1);
        row2.addView(b2);
        row2.addView(b3);
        row2.addView(b4);
        slotCard.addView(row2);
        box.addView(slotCard);

        TextView hint = new TextView(this);
        hint.setText("手机端可配置多时段自动同步");
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        hint.setTextColor(WatchAppleViews.COLOR_LABEL_SECONDARY);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, dp(2), 0, 0);
        box.addView(hint);

        sv.addView(box);
        return sv;
    }

    private View buildStoragePage() {
        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        sv.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(dp(22), dp(14), dp(22), dp(16));

        TextView title = new TextView(this);
        title.setText("同步与存储");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(WatchAppleViews.COLOR_APPLE_BLUE);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, 0, 0, dp(8));
        box.addView(title);

        // Card 1: Storage gauge
        LinearLayout storeCard = makeWatchCard();
        storeCard.setOrientation(LinearLayout.VERTICAL);
        storeCard.setPadding(dp(12), dp(10), dp(12), dp(10));

        LinearLayout sTop = new LinearLayout(this);
        sTop.setOrientation(LinearLayout.HORIZONTAL);
        sTop.setGravity(Gravity.CENTER_VERTICAL);
        tvStoreChunks = new TextView(this);
        tvStoreChunks.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tvStoreChunks.setTypeface(Typeface.DEFAULT_BOLD);
        tvStoreChunks.setTextColor(Color.WHITE);
        tvStoreChunks.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        sTop.addView(tvStoreChunks);

        tvStoreBytes = new TextView(this);
        tvStoreBytes.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tvStoreBytes.setTextColor(WatchAppleViews.COLOR_LABEL_SECONDARY);
        sTop.addView(tvStoreBytes);
        storeCard.addView(sTop);

        storageBar = new WatchAppleViews.StorageBarView(this);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(6));
        barLp.setMargins(0, dp(7), 0, dp(7));
        storageBar.setLayoutParams(barLp);
        storeCard.addView(storageBar);

        tvStoreDetail = new TextView(this);
        tvStoreDetail.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        tvStoreDetail.setTextColor(WatchAppleViews.COLOR_LABEL_SECONDARY);
        tvStoreDetail.setLineSpacing(dp(2), 1f);
        storeCard.addView(tvStoreDetail);
        box.addView(storeCard);

        // Sync status + full-width Apple Blue pill action
        tvSyncState = new TextView(this);
        tvSyncState.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        tvSyncState.setTextColor(WatchAppleViews.COLOR_LABEL_SECONDARY);
        tvSyncState.setGravity(Gravity.CENTER);
        tvSyncState.setPadding(0, 0, 0, dp(6));
        box.addView(tvSyncState);

        btnSyncNow = new TextView(this);
        btnSyncNow.setText("立即同步手机");
        btnSyncNow.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        btnSyncNow.setTypeface(Typeface.DEFAULT_BOLD);
        btnSyncNow.setTextColor(Color.WHITE);
        btnSyncNow.setGravity(Gravity.CENTER);
        btnSyncNow.setPadding(dp(12), dp(9), dp(12), dp(9));
        GradientDrawable syncBg = new GradientDrawable();
        syncBg.setCornerRadius(dp(18));
        syncBg.setColor(WatchAppleViews.COLOR_APPLE_BLUE);
        btnSyncNow.setBackground(syncBg);
        LinearLayout.LayoutParams syncLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        syncLp.setMargins(0, 0, 0, dp(8));
        btnSyncNow.setLayoutParams(syncLp);
        btnSyncNow.setOnClickListener(v -> {
            vibrateTick();
            WatchRecorderService.sendAction(this, WatchRecorderService.ACTION_SYNC_NOW);
            Toast.makeText(this, "开始蓝牙同步...", Toast.LENGTH_SHORT).show();
        });
        box.addView(btnSyncNow);

        // Card 2: Settings rows (Bitrate + Battery whitelist)
        LinearLayout cfgCard = makeWatchCard();
        cfgCard.setOrientation(LinearLayout.VERTICAL);
        cfgCard.setPadding(dp(12), dp(2), dp(12), dp(2));

        LinearLayout brRow = makeSettingRow("音质压缩");
        tvBitrateVal = new TextView(this);
        tvBitrateVal.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tvBitrateVal.setTypeface(Typeface.DEFAULT_BOLD);
        tvBitrateVal.setTextColor(WatchAppleViews.COLOR_APPLE_BLUE);
        brRow.addView(tvBitrateVal);
        brRow.setOnClickListener(v -> {
            vibrateTick();
            int cur = prefs.getBitrate();
            int next = cur <= 16000 ? 24000 : (cur <= 24000 ? 32000 : 16000);
            prefs.setBitrate(next);
            Toast.makeText(this, "下段生效: " + (next / 1000) + "kbps", Toast.LENGTH_SHORT).show();
            refreshUi();
        });
        cfgCard.addView(brRow);

        View sepVad = new View(this);
        sepVad.setBackgroundColor(0x1EFFFFFF);
        sepVad.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1) / 2)));
        cfgCard.addView(sepVad);

        LinearLayout vadRow = makeSettingRow("省电模式");
        tvVadVal = new TextView(this);
        tvVadVal.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tvVadVal.setTypeface(Typeface.DEFAULT_BOLD);
        vadRow.addView(tvVadVal);
        vadRow.setOnClickListener(v -> {
            vibrateTick();
            int cur = prefs.getPowerMode();
            int next = (cur == WatchPrefs.POWER_MODE_DEEP_SLEEP) ? WatchPrefs.POWER_MODE_SMART_VAD
                    : (cur == WatchPrefs.POWER_MODE_SMART_VAD ? WatchPrefs.POWER_MODE_CONTINUOUS : WatchPrefs.POWER_MODE_DEEP_SLEEP);
            prefs.setPowerMode(next);
            WatchRecorderService.sendAction(this, WatchRecorderService.ACTION_CONFIG_CHANGED);
            String tip = next == WatchPrefs.POWER_MODE_DEEP_SLEEP ? "深度省电：安静60秒关麦深睡"
                    : (next == WatchPrefs.POWER_MODE_SMART_VAD ? "语音省电：静音停编码·不漏首字" : "连续录制：全时录音");
            Toast.makeText(this, tip, Toast.LENGTH_SHORT).show();
            refreshUi();
        });
        cfgCard.addView(vadRow);

        View sepSens = new View(this);
        sepSens.setBackgroundColor(0x1EFFFFFF);
        sepSens.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1) / 2)));
        cfgCard.addView(sepSens);

        LinearLayout sensRow = makeSettingRow("拾音灵敏度");
        tvSensVal = new TextView(this);
        tvSensVal.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tvSensVal.setTypeface(Typeface.DEFAULT_BOLD);
        sensRow.addView(tvSensVal);
        sensRow.setOnClickListener(v -> {
            vibrateTick();
            int cur = prefs.getMicSensitivity();
            int next = (cur == WatchPrefs.SENSITIVITY_HIGH) ? WatchPrefs.SENSITIVITY_MAX
                    : (cur == WatchPrefs.SENSITIVITY_MAX ? WatchPrefs.SENSITIVITY_NORMAL : WatchPrefs.SENSITIVITY_HIGH);
            prefs.setMicSensitivity(next);
            WatchRecorderService.sendAction(this, WatchRecorderService.ACTION_CONFIG_CHANGED);
            String tip = next == WatchPrefs.SENSITIVITY_MAX ? "极高：轻声/远距也能触发"
                    : (next == WatchPrefs.SENSITIVITY_HIGH ? "高灵敏：适配手腕与袖口遮挡" : "标准：适合较吵环境");
            Toast.makeText(this, tip, Toast.LENGTH_SHORT).show();
            refreshUi();
        });
        cfgCard.addView(sensRow);

        View sep = new View(this);
        sep.setBackgroundColor(0x1EFFFFFF);
        sep.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1) / 2)));
        cfgCard.addView(sep);

        LinearLayout battRow = makeSettingRow("后台保活");
        tvBattVal = new TextView(this);
        tvBattVal.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tvBattVal.setTypeface(Typeface.DEFAULT_BOLD);
        battRow.addView(tvBattVal);
        battRow.setOnClickListener(v -> requestBatteryIgnore());
        cfgCard.addView(battRow);

        box.addView(cfgCard);

        sv.addView(box);
        return sv;
    }

    private LinearLayout makeSettingRow(String label) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(9), 0, dp(9));
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTextColor(Color.WHITE);
        tv.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(tv);
        return row;
    }

    private LinearLayout makeWatchCard() {
        LinearLayout card = new LinearLayout(this);
        GradientDrawable gd = new GradientDrawable();
        gd.setCornerRadius(dp(16));
        gd.setColor(WatchAppleViews.COLOR_CARD);
        card.setBackground(gd);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(8));
        card.setLayoutParams(lp);
        return card;
    }

    private TextView makeMiniPill(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextColor(Color.WHITE);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(8), dp(5), dp(8), dp(5));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(2), 0, dp(2), 0);
        tv.setLayoutParams(lp);
        GradientDrawable gd = new GradientDrawable();
        gd.setCornerRadius(dp(11));
        gd.setColor(WatchAppleViews.COLOR_CARD_ELEVATED);
        tv.setBackground(gd);
        return tv;
    }

    private void switchPage(int idx) {
        currentPage = idx;
        for (int i = 0; i < 3; i++) {
            pages[i].setVisibility(i == idx ? View.VISIBLE : View.GONE);
        }
        pageDots.setActive(idx);
        refreshUi();
    }

    private void applyPreset(int startMin, int endMin) {
        vibrateTick();
        List<WatchPrefs.ScheduleSlot> list = new ArrayList<>();
        list.add(new WatchPrefs.ScheduleSlot("slot_1", true, startMin, endMin, 0x7F));
        prefs.saveSchedules(list, true);
        prefs.setAutoEnabled(true);
        WatchRecorderService.sendAction(this, WatchRecorderService.ACTION_CONFIG_CHANGED);
        refreshUi();
    }

    private void adjustPrimarySlot(int deltaStart, int deltaEnd) {
        vibrateTick();
        List<WatchPrefs.ScheduleSlot> list = prefs.getSchedules();
        WatchPrefs.ScheduleSlot s = list.get(0);
        s.startMin = (s.startMin + deltaStart + 1440) % 1440;
        int ne = s.endMin + deltaEnd;
        if (ne <= 0) ne = 1440;
        if (ne > 1440) ne = 60;
        s.endMin = ne;
        prefs.saveSchedules(list, true);
        WatchRecorderService.sendAction(this, WatchRecorderService.ACTION_CONFIG_CHANGED);
        refreshUi();
    }

    private void updateTopHeader() {
        tvClock.setText(clockFmt.format(new Date()));
        long now = System.currentTimeMillis();
        GradientDrawable badge = new GradientDrawable();
        badge.setCornerRadius(dp(12));
        if (isRecording) {
            if (now < flagToastUntilMs) {
                tvTopState.setText("⚑ 已记录重点标记");
                tvTopState.setTextColor(Color.BLACK);
                badge.setColor(WatchAppleViews.COLOR_APPLE_ORANGE);
            } else if (micSilenced) {
                tvTopState.setText("⚠ 系统静音·自动恢复中");
                tvTopState.setTextColor(WatchAppleViews.COLOR_APPLE_ORANGE);
                badge.setColor(0x33FF9F0A);
            } else if (micWaiting) {
                tvTopState.setText("等待麦克风恢复…");
                tvTopState.setTextColor(WatchAppleViews.COLOR_APPLE_ORANGE);
                badge.setColor(0x33FF9F0A);
            } else {
                String dot = ((blinkTick / 5) % 2 == 0) ? "● " : "○ ";
                tvTopState.setText(dot + ("auto".equals(recordMode) ? "REC 定时录音中" : "REC 正在录音"));
                tvTopState.setTextColor(Color.WHITE);
                badge.setColor(WatchAppleViews.COLOR_APPLE_RED);
            }
        } else {
            if (prefs.isAutoEnabled()) {
                tvTopState.setText("未录音 · 定时 " + prefs.getSchedules().get(0).formatRange().replace(" ", ""));
                tvTopState.setTextColor(WatchAppleViews.COLOR_APPLE_ORANGE);
                badge.setColor(0x28FF9F0A);
            } else {
                tvTopState.setText("○ 未录音 · 待机中");
                tvTopState.setTextColor(0xFFAEAEB2);
                badge.setColor(WatchAppleViews.COLOR_CARD);
            }
        }
        tvTopState.setBackground(badge);
    }

    private void refreshUi() {
        wasRecordingUi = isRecording;
        ChunkDb.Stats stats = db.getStats();

        // Page 0: Record + bezel red ring overlay (visible ONLY while actively recording)
        bezelRing.setVisibility(isRecording ? View.VISIBLE : View.GONE);
        updateTopHeader();
        idleBox.setVisibility(isRecording ? View.GONE : View.VISIBLE);
        activeBox.setVisibility(isRecording ? View.VISIBLE : View.GONE);
        if (isRecording) {
            tvLiveTimer.setText(formatTabularTime(elapsedMs));
        } else {
            String syncTag = stats.pendingChunks > 0 ? ("待同步 " + stats.pendingChunks + " 段") : "全部已同步";
            tvIdleSub.setText("已录 " + stats.totalChunks + " 段 · " + syncTag);
        }

        // Page 1: Schedule
        boolean autoOn = prefs.isAutoEnabled();
        swAuto.setChecked(autoOn);
        List<WatchPrefs.ScheduleSlot> slots = prefs.getSchedules();
        WatchPrefs.ScheduleSlot primary = slots.get(0);
        tvScheduleRange.setText(primary.formatRange());
        tvScheduleDays.setText(slots.size() > 1
                ? (primary.formatDays() + " · 共 " + slots.size() + " 个时段")
                : primary.formatDays());

        int[][] presetVals = {{9 * 60, 21 * 60}, {8 * 60, 22 * 60}, {0, 24 * 60}};
        for (int i = 0; i < 3; i++) {
            boolean match = autoOn && primary.startMin == presetVals[i][0] && primary.endMin == presetVals[i][1];
            GradientDrawable gd = new GradientDrawable();
            gd.setCornerRadius(dp(11));
            gd.setColor(match ? WatchAppleViews.COLOR_APPLE_ORANGE : WatchAppleViews.COLOR_CARD_ELEVATED);
            presetChips[i].setBackground(gd);
            presetChips[i].setTextColor(match ? Color.BLACK : Color.WHITE);
        }

        // Page 2: Storage & Sync
        StatFs sf = new StatFs(getFilesDir().getAbsolutePath());
        tvStoreChunks.setText("本机 " + stats.totalChunks + " 段录音");
        tvStoreBytes.setText(YuyiProtocol.formatBytes(stats.totalBytes));
        if (stats.totalChunks > 0) {
            storageBar.setFractions(
                    stats.uploadedChunks / (float) stats.totalChunks,
                    stats.pendingChunks / (float) stats.totalChunks);
        } else {
            storageBar.setFractions(0f, 0f);
        }
        tvStoreDetail.setText("已同步 " + stats.uploadedChunks + " · 待传 " + stats.pendingChunks
                + "\n可用 " + YuyiProtocol.formatBytes(sf.getAvailableBytes()) + " · 自动保留 " + prefs.getRetentionDays() + " 天");

        tvSyncState.setText(syncing ? ("同步中 · " + syncText) : prefs.getLastSyncMsg());
        tvSyncState.setTextColor(syncing ? WatchAppleViews.COLOR_APPLE_BLUE : WatchAppleViews.COLOR_LABEL_SECONDARY);
        btnSyncNow.setText(syncing ? "正在蓝牙同步…" : "立即同步手机");

        tvBitrateVal.setText((prefs.getBitrate() / 1000) + "kbps AAC");

        int powerMode = prefs.getPowerMode();
        if (powerMode == WatchPrefs.POWER_MODE_DEEP_SLEEP) {
            tvVadVal.setText("深度省电 ✓");
            tvVadVal.setTextColor(WatchAppleViews.COLOR_APPLE_GREEN);
        } else if (powerMode == WatchPrefs.POWER_MODE_SMART_VAD) {
            tvVadVal.setText("语音省电");
            tvVadVal.setTextColor(WatchAppleViews.COLOR_APPLE_BLUE);
        } else {
            tvVadVal.setText("全程录");
            tvVadVal.setTextColor(WatchAppleViews.COLOR_APPLE_ORANGE);
        }

        int sens = prefs.getMicSensitivity();
        if (sens == WatchPrefs.SENSITIVITY_MAX) {
            tvSensVal.setText("极高");
            tvSensVal.setTextColor(WatchAppleViews.COLOR_APPLE_ORANGE);
        } else if (sens == WatchPrefs.SENSITIVITY_NORMAL) {
            tvSensVal.setText("标准");
            tvSensVal.setTextColor(WatchAppleViews.COLOR_APPLE_BLUE);
        } else {
            tvSensVal.setText("高灵敏 ✓");
            tvSensVal.setTextColor(WatchAppleViews.COLOR_APPLE_GREEN);
        }

        boolean battOk = false;
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            battOk = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Throwable ignored) {
        }
        tvBattVal.setText(battOk ? "已开启 ✓" : "去开启 ›");
        tvBattVal.setTextColor(battOk ? WatchAppleViews.COLOR_APPLE_GREEN : WatchAppleViews.COLOR_APPLE_ORANGE);
    }

    private static String formatTabularTime(long ms) {
        long totalTenths = Math.max(0L, ms / 100L);
        long tenths = totalTenths % 10L;
        long totalSec = totalTenths / 10L;
        long h = totalSec / 3600L;
        long m = (totalSec % 3600L) / 60L;
        long s = totalSec % 60L;
        if (h > 0) {
            return String.format(Locale.US, "%d:%02d:%02d", h, m, s);
        }
        return String.format(Locale.US, "%02d:%02d.%d", m, s, tenths);
    }

    private void requestNeededPermissions() {
        List<String> need = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (Build.VERSION.SDK_INT >= 31) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                need.add(Manifest.permission.BLUETOOTH_CONNECT);
            }
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                need.add(Manifest.permission.BLUETOOTH_SCAN);
            }
        }
        if (!need.isEmpty()) {
            requestPermissions(need.toArray(new String[0]), REQ_PERMS);
        }
    }

    private void requestBatteryIgnore() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) {
                Toast.makeText(this, "已在后台保活白名单中", Toast.LENGTH_SHORT).show();
                return;
            }
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Throwable e) {
            Toast.makeText(this, "请保持系统后台保活权限", Toast.LENGTH_SHORT).show();
        }
    }

    private void vibrateTick() {
        try {
            Vibrator v = (Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (v != null && v.hasVibrator()) {
                v.vibrate(VibrationEffect.createOneShot(18, VibrationEffect.DEFAULT_AMPLITUDE));
            }
        } catch (Throwable ignored) {
        }
    }

    private void vibrateMedium() {
        try {
            Vibrator v = (Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (v != null && v.hasVibrator()) {
                v.vibrate(VibrationEffect.createOneShot(32, VibrationEffect.DEFAULT_AMPLITUDE));
            }
        } catch (Throwable ignored) {
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
