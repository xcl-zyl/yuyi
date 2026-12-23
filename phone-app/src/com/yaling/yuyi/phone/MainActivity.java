package com.yaling.yuyi.phone;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * Apple iOS 18 HIG companion phone shell for 「语忆 (Yuyi)」:
 * - Supports full Light & Dark Apple system themes (Auto / Light / Dark)
 * - 3 crisp vector-icon iOS TabBar pages:
 *     Tab 0: 手记 (24h Busyness Rhythm Chart + AI Daily Timeline + Voice Memos)
 *     Tab 1: 对话 (iMessage + Apple Intelligence Memory QA)
 *     Tab 2: 设置 (iOS Inset Grouped AI Model & Watch Schedule Preferences)
 * - Floating Apple Music-style Mini Audio Player bar when playing audio clips
 */
public class MainActivity extends Activity {

    private static final int REQ_PERMS = 2001;
    private static final String STATE_ACTIVE_TAB = "active_tab";

    private AppleTheme theme;
    private PhonePrefs prefs;
    private AudioPlayerHelper player;

    private TimelineView timelineView;
    private ChatView chatView;
    private SettingsView settingsView;

    private AppleUiKit.AppleTabIconView[] tabIcons = new AppleUiKit.AppleTabIconView[3];
    private TextView[] tabLabels = new TextView[3];

    private LinearLayout miniPlayerWrap;
    private TextView tvPlayerTitle;
    private TextView tvPlayerPos;
    private TextView tvPlayerDur;
    private SeekBar playerSeekBar;
    private TextView btnPlayPause;
    private boolean userDraggingSeek = false;
    private int currentPlayerDurMs = 0;

    private int activeTab = 0;

    private final BroadcastReceiver updateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            if (PhoneSyncService.BROADCAST_SYNC_UPDATE.equals(intent.getAction())) {
                timelineView.setSyncBanner(intent.getStringExtra("status"));
            } else if (AnalysisPipeline.BROADCAST_ANALYSIS_UPDATE.equals(intent.getAction())) {
                boolean progressOnly = intent.getBooleanExtra("progress_only", false);
                timelineView.updateProgressBanner();
                settingsView.updateProgressUi();
                if (!progressOnly) {
                    timelineView.refresh();
                }
            }
        }
    };

    private final BroadcastReceiver dateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            if (timelineView != null) {
                timelineView.refresh();
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = new PhonePrefs(this);
        theme = AppleTheme.resolve(this);

        if (savedInstanceState != null) {
            activeTab = savedInstanceState.getInt(STATE_ACTIVE_TAB, 0);
        }

        player = new AudioPlayerHelper((playing, title, posMs, durMs) -> runOnUiThread(() -> {
            if (durMs <= 0 && !playing) {
                miniPlayerWrap.setVisibility(View.GONE);
                currentPlayerDurMs = 0;
                userDraggingSeek = false;
                return;
            }
            miniPlayerWrap.setVisibility(View.VISIBLE);
            tvPlayerTitle.setText(title);
            currentPlayerDurMs = Math.max(0, durMs);
            btnPlayPause.setText(playing ? "❚❚" : "▶");
            if (!userDraggingSeek) {
                if (playerSeekBar.getMax() != currentPlayerDurMs) {
                    playerSeekBar.setMax(Math.max(1, currentPlayerDurMs));
                }
                playerSeekBar.setProgress(Math.max(0, Math.min(posMs, currentPlayerDurMs)));
                tvPlayerPos.setText(YuyiProtocol.formatDuration(posMs));
                tvPlayerDur.setText(YuyiProtocol.formatDuration(currentPlayerDurMs));
            }
        }));

        buildUi();
        theme.applySystemBars(this);
        requestNeededPermissions();
        PhoneSyncService.ensureStarted(this);
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt(STATE_ACTIVE_TAB, activeTab);
    }

    @Override
    protected void onResume() {
        super.onResume();
        IntentFilter f = new IntentFilter();
        f.addAction(PhoneSyncService.BROADCAST_SYNC_UPDATE);
        f.addAction(AnalysisPipeline.BROADCAST_ANALYSIS_UPDATE);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(updateReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(updateReceiver, f);
        }

        IntentFilter df = new IntentFilter();
        df.addAction(Intent.ACTION_DATE_CHANGED);
        df.addAction(Intent.ACTION_TIME_CHANGED);
        df.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(dateReceiver, df, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(dateReceiver, df);
        }

        timelineView.refresh();
        chatView.renderMessages();
        settingsView.refreshKeepAliveStatus();
        settingsView.refreshSpeakerStatus();
        // Automatically pull latest telemetry & pending watch chunks on app open (defeats screen-off freeze)
        PhoneSyncService.triggerPullIfStale(this);
    }

    @Override
    protected void onPause() {
        super.onPause();
        try {
            unregisterReceiver(updateReceiver);
        } catch (Throwable ignored) {
        }
        try {
            unregisterReceiver(dateReceiver);
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onDestroy() {
        if (player != null) player.stop();
        super.onDestroy();
    }

    private void toggleLightDarkQuick() {
        String next = theme.isDark ? PhonePrefs.THEME_LIGHT : PhonePrefs.THEME_DARK;
        prefs.setThemeMode(next);
        recreate();
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(theme.bgGrouped);

        // Page host
        FrameLayout host = new FrameLayout(this);
        host.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        TimelineView.PlayAction playAction = (chunkId, offsetSec, title) -> {
            YuyiDb.AudioChunk ch = YuyiDb.get(this).getChunkById(chunkId);
            if (ch == null) {
                Toast.makeText(this, "未找到本地录音文件", Toast.LENGTH_SHORT).show();
                return;
            }
            player.playAt(ch.filePath, offsetSec, title);
        };

        TimelineView.HostActions hostActions = new TimelineView.HostActions() {
            @Override
            public void onToggleTheme() {
                toggleLightDarkQuick();
            }

            @Override
            public void onOpenSettings() {
                switchTab(2);
            }
        };

        timelineView = new TimelineView(this, theme, playAction, hostActions);
        chatView = new ChatView(this, theme, playAction, hostActions);
        settingsView = new SettingsView(this, theme, new SettingsView.Callbacks() {
            @Override
            public void onThemeChanged() {
                recreate();
            }

            @Override
            public void onSaved() {
                timelineView.refresh();
                chatView.renderMessages();
            }
        });

        host.addView(timelineView);
        host.addView(chatView);
        host.addView(settingsView);
        root.addView(host);

        // Floating Apple Voice Memos-style Mini Audio Player (with draggable SeekBar & -15s/+15s jump)
        miniPlayerWrap = new LinearLayout(this);
        miniPlayerWrap.setOrientation(LinearLayout.VERTICAL);
        miniPlayerWrap.setBackgroundColor(theme.bgGrouped);
        miniPlayerWrap.setPadding(dp(12), dp(6), dp(12), dp(6));
        miniPlayerWrap.setVisibility(View.GONE);

        LinearLayout playerCard = new LinearLayout(this);
        playerCard.setOrientation(LinearLayout.VERTICAL);
        playerCard.setBackground(AppleUiKit.roundRectBorder(
                theme.isDark ? 0xFF242426 : 0xFFFFFFFF, dp(16), 1, theme.cardBorder));
        playerCard.setPadding(dp(12), dp(9), dp(10), dp(8));

        // Top row: Red indicator + Title + [-15s] [Play/Pause] [+15s] [Close]
        LinearLayout pTopRow = new LinearLayout(this);
        pTopRow.setOrientation(LinearLayout.HORIZONTAL);
        pTopRow.setGravity(Gravity.CENTER_VERTICAL);

        View redDot = new View(this);
        GradientDrawable rdg = new GradientDrawable();
        rdg.setShape(GradientDrawable.OVAL);
        rdg.setColor(theme.red);
        redDot.setBackground(rdg);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(dp(8), dp(8));
        rlp.setMargins(0, 0, dp(8), 0);
        redDot.setLayoutParams(rlp);
        pTopRow.addView(redDot);

        tvPlayerTitle = new TextView(this);
        tvPlayerTitle.setTextColor(theme.labelPrimary);
        tvPlayerTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        tvPlayerTitle.setTypeface(Typeface.DEFAULT_BOLD);
        tvPlayerTitle.setSingleLine(true);
        tvPlayerTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        tvPlayerTitle.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        pTopRow.addView(tvPlayerTitle);

        TextView btnBack15 = AppleUiKit.pillLabel(this, "-15s", theme.fillTertiary, theme.labelPrimary);
        btnBack15.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        btnBack15.setPadding(dp(8), dp(5), dp(8), dp(5));
        LinearLayout.LayoutParams b15lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        b15lp.setMargins(dp(6), 0, dp(6), 0);
        btnBack15.setLayoutParams(b15lp);
        btnBack15.setOnClickListener(v -> player.seekBy(-15_000));
        pTopRow.addView(btnBack15);

        btnPlayPause = new TextView(this);
        btnPlayPause.setText("❚❚");
        btnPlayPause.setTextColor(Color.WHITE);
        btnPlayPause.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        btnPlayPause.setGravity(Gravity.CENTER);
        GradientDrawable pbg = new GradientDrawable();
        pbg.setShape(GradientDrawable.OVAL);
        pbg.setColor(theme.red);
        btnPlayPause.setBackground(pbg);
        btnPlayPause.setLayoutParams(new LinearLayout.LayoutParams(dp(32), dp(32)));
        btnPlayPause.setOnClickListener(v -> player.togglePause());
        pTopRow.addView(btnPlayPause);

        TextView btnFwd15 = AppleUiKit.pillLabel(this, "+15s", theme.fillTertiary, theme.labelPrimary);
        btnFwd15.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        btnFwd15.setPadding(dp(8), dp(5), dp(8), dp(5));
        LinearLayout.LayoutParams f15lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        f15lp.setMargins(dp(6), 0, dp(4), 0);
        btnFwd15.setLayoutParams(f15lp);
        btnFwd15.setOnClickListener(v -> player.seekBy(15_000));
        pTopRow.addView(btnFwd15);

        TextView btnCloseP = new TextView(this);
        btnCloseP.setText("✕");
        btnCloseP.setTextColor(theme.labelSecondary);
        btnCloseP.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        btnCloseP.setPadding(dp(8), dp(4), dp(4), dp(4));
        btnCloseP.setOnClickListener(v -> player.stop());
        pTopRow.addView(btnCloseP);
        playerCard.addView(pTopRow);

        // Bottom row: Current time + Full-width draggable SeekBar + Total duration
        LinearLayout pSeekRow = new LinearLayout(this);
        pSeekRow.setOrientation(LinearLayout.HORIZONTAL);
        pSeekRow.setGravity(Gravity.CENTER_VERTICAL);
        pSeekRow.setPadding(0, dp(5), 0, 0);

        tvPlayerPos = new TextView(this);
        tvPlayerPos.setText("00:00");
        tvPlayerPos.setTextColor(theme.labelSecondary);
        tvPlayerPos.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tvPlayerPos.setFontFeatureSettings("tnum");
        pSeekRow.addView(tvPlayerPos);

        playerSeekBar = new SeekBar(this);
        playerSeekBar.setMax(100);
        playerSeekBar.setProgressTintList(ColorStateList.valueOf(theme.red));
        playerSeekBar.setThumbTintList(ColorStateList.valueOf(theme.red));
        playerSeekBar.setProgressBackgroundTintList(ColorStateList.valueOf(theme.isDark ? 0xFF48484A : 0xFFD1D1D6));
        playerSeekBar.setPadding(dp(10), dp(4), dp(10), dp(4));
        LinearLayout.LayoutParams sblp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        playerSeekBar.setLayoutParams(sblp);
        playerSeekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) {
                    tvPlayerPos.setText(YuyiProtocol.formatDuration(progress));
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                userDraggingSeek = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                int target = seekBar.getProgress();
                userDraggingSeek = false;
                player.seekTo(target);
            }
        });
        pSeekRow.addView(playerSeekBar);

        tvPlayerDur = new TextView(this);
        tvPlayerDur.setText("00:00");
        tvPlayerDur.setTextColor(theme.labelSecondary);
        tvPlayerDur.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tvPlayerDur.setFontFeatureSettings("tnum");
        pSeekRow.addView(tvPlayerDur);

        playerCard.addView(pSeekRow);
        miniPlayerWrap.addView(playerCard);
        root.addView(miniPlayerWrap);

        // Authentic iOS 18 Tab Bar with hairline divider & custom crisp vector icons
        root.addView(AppleUiKit.hairline(this, theme, 0));

        LinearLayout bottomNav = new LinearLayout(this);
        bottomNav.setOrientation(LinearLayout.HORIZONTAL);
        bottomNav.setBackgroundColor(theme.barBg);
        bottomNav.setPadding(dp(6), dp(6), dp(6), dp(10));

        String[] names = {"手记", "对话", "设置"};
        int[] iconTypes = {
                AppleUiKit.AppleTabIconView.ICON_JOURNAL,
                AppleUiKit.AppleTabIconView.ICON_CHAT,
                AppleUiKit.AppleTabIconView.ICON_SETTINGS
        };
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setGravity(Gravity.CENTER);
            item.setPadding(0, dp(2), 0, dp(2));
            item.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            AppleUiKit.AppleTabIconView icon = new AppleUiKit.AppleTabIconView(this, theme, iconTypes[i]);
            icon.setLayoutParams(new LinearLayout.LayoutParams(dp(24), dp(24)));
            tabIcons[i] = icon;
            item.addView(icon);

            TextView lbl = new TextView(this);
            lbl.setText(names[i]);
            lbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
            lbl.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            lbl.setGravity(Gravity.CENTER);
            lbl.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            lbl.setPadding(0, dp(2), 0, 0);
            tabLabels[i] = lbl;
            item.addView(lbl);

            item.setOnClickListener(v -> {
                if (idx == 0 && activeTab == 0 && timelineView != null) {
                    timelineView.scrollToTop();
                } else {
                    switchTab(idx);
                }
            });
            bottomNav.addView(item);
        }
        root.addView(bottomNav);

        setContentView(root);
        switchTab(activeTab);
    }

    private void switchTab(int idx) {
        activeTab = idx;
        timelineView.setVisibility(idx == 0 ? View.VISIBLE : View.GONE);
        chatView.setVisibility(idx == 1 ? View.VISIBLE : View.GONE);
        settingsView.setVisibility(idx == 2 ? View.VISIBLE : View.GONE);
        for (int i = 0; i < 3; i++) {
            boolean sel = (i == idx);
            tabIcons[i].setActive(sel);
            tabLabels[i].setTextColor(sel ? theme.blue : theme.labelSecondary);
            tabLabels[i].setTypeface(Typeface.create("sans-serif-medium", sel ? Typeface.BOLD : Typeface.NORMAL));
        }
    }

    private void requestNeededPermissions() {
        List<String> need = new ArrayList<>();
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

    private int dp(int v) {
        return AppleUiKit.dp(this, v);
    }
}
