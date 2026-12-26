package com.yaling.yuyi.phone;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.app.TimePickerDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Page 3 ("设置"): Apple iOS 18 Inset Grouped Preferences view.
 * - Mode 1 (Built-in Offline SenseVoice ASR OR Cloud ASR) + Independent Text Analyzer LLM
 * - Mode 2 (Dedicated Multimodal Direct Audio LLM, stored independently from Text LLM)
 * - Chat QA LLM (shares Text Analyzer LLM by default)
 * - Watch Remote Schedule, Bitrate & Retention rules
 */
public class SettingsView extends LinearLayout {

    public interface Callbacks {
        void onThemeChanged();
        void onSaved();
    }

    private final Context ctx;
    private final AppleTheme theme;
    private final PhonePrefs prefs;
    private final Callbacks callbacks;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private String analysisMode;
    private String asrEngine;
    private AppleUiKit.AppleSwitchView swAutoLocalAsr;
    private AppleUiKit.AppleSwitchView swAutoCloudAnalyze;
    private AppleUiKit.AppleSwitchView swSkipSilent;

    // Mode 1: ASR wrapper (local offline SenseVoice vs cloud API) + Text LLM wrapper
    private LinearLayout mode1Wrapper;
    private LinearLayout localAsrBox;
    private LinearLayout cloudAsrBox;
    private View localStatusDot;
    private TextView tvLocalAsrStatus;
    private TextView btnLocalDownload;
    private TextView btnLocalTest;
    private volatile boolean downloadingModel = false;
    private AtomicBoolean downloadCancelFlag;

    private EditText etAsrUrl, etAsrKey, etAsrModel;

    // Text Analyzer LLM (Mode 1)
    private String textProto;
    private TextView tvTextProto;
    private EditText etTextUrl, etTextKey, etTextModel;

    // Mode 2: Dedicated Multimodal Direct Audio LLM
    private LinearLayout mode2Wrapper;
    private String mmProto;
    private TextView tvMmProto;
    private EditText etMmUrl, etMmKey, etMmModel;

    // Chat LLM
    private AppleUiKit.AppleSwitchView swShareChat;
    private LinearLayout chatCustomBox;
    private String chatProto;
    private TextView tvChatProto;
    private EditText etChatUrl, etChatKey, etChatModel;

    // Watch Schedule & Compression
    private AppleUiKit.AppleSwitchView swWatchAuto;
    private int selectedWatchPowerMode = PhonePrefs.WATCH_POWER_DEEP_SLEEP;
    private LinearLayout watchPowerSeg;
    private LinearLayout scheduleListBox;
    private List<PhonePrefs.ScheduleSlot> editingSlots = new ArrayList<>();
    private int selectedBitrate = 24000;
    private EditText etChunkMin, etRetentionDays, etLowBatt;

    // Background Keep-Alive (HyperOS / Android Doze)
    private TextView tvKeepAliveStatus;
    private TextView btnBatteryWhitelist;

    // Offline Speaker Voiceprint Identification ("我")
    private AppleUiKit.AppleSwitchView swSpeakerId;
    private View speakerDot;
    private TextView tvSpeakerStatus;
    private LinearLayout spkProgressBox;
    private TextView tvSpkProgTitle;
    private TextView tvSpkProgPct;
    private TextView btnSpkProgCancel;
    private LinearLayout spkProgTrack;
    private View spkProgFill;
    private TextView tvSpkProgDetail;
    private float selectedSpeakerThresh = 0.45f;
    private volatile boolean downloadingSpeakerModel = false;
    private AtomicBoolean speakerDlCancel;

    private static final int SLOT_TEXT = 0;
    private static final int SLOT_MM = 1;
    private static final int SLOT_CHAT = 2;
    private static final int SLOT_ASR = 3;
    private final String[] keyBoundOrigins = new String[]{"", "", "", ""};
    private boolean suppressKeyWatch = false;

    public SettingsView(Context ctx, AppleTheme theme, Callbacks callbacks) {
        super(ctx);
        this.ctx = ctx;
        this.theme = theme;
        this.prefs = new PhonePrefs(ctx);
        this.callbacks = callbacks;
        this.editingSlots = prefs.getWatchSchedules();
        this.analysisMode = prefs.getAnalysisMode();
        this.asrEngine = prefs.getAsrEngine();
        this.selectedBitrate = prefs.getWatchBitrate();

        setOrientation(VERTICAL);
        setBackgroundColor(theme.bgGrouped);
        buildUi();
        loadValues();
    }

    private void buildUi() {
        // iOS Large Title + right Save button
        LinearLayout header = new LinearLayout(ctx);
        header.setOrientation(HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(16), dp(14), dp(16), dp(8));

        TextView tvTitle = new TextView(ctx);
        tvTitle.setText("设置");
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28);
        tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        tvTitle.setTextColor(theme.labelPrimary);
        tvTitle.setLayoutParams(new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(tvTitle);

        TextView btnSaveTop = AppleUiKit.pillLabel(ctx, "保存", theme.blue, Color.WHITE);
        btnSaveTop.setPadding(dp(16), dp(7), dp(16), dp(7));
        btnSaveTop.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        btnSaveTop.setOnClickListener(v -> saveAll());
        header.addView(btnSaveTop);
        addView(header);

        ScrollView scroll = new ScrollView(ctx);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setLayoutParams(new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout body = new LinearLayout(ctx);
        body.setOrientation(VERTICAL);
        body.setPadding(dp(16), dp(4), dp(16), dp(34));

        // === Group 0: Appearance ===
        body.addView(sectionHeader("外观显示"));
        LinearLayout gTheme = AppleUiKit.insetCard(ctx, theme, 14);
        gTheme.setPadding(dp(12), dp(12), dp(12), dp(12));
        String curTheme = prefs.getThemeMode();
        int tIdx = PhonePrefs.THEME_LIGHT.equals(curTheme) ? 1 : (PhonePrefs.THEME_DARK.equals(curTheme) ? 2 : 0);
        LinearLayout themeSeg = AppleUiKit.makeSegmentedControl(
                ctx, theme, new String[]{"跟随系统", "浅色模式", "深色模式"}, tIdx, idx -> {
                    String next = idx == 1 ? PhonePrefs.THEME_LIGHT : (idx == 2 ? PhonePrefs.THEME_DARK : PhonePrefs.THEME_SYSTEM);
                    if (!next.equals(prefs.getThemeMode())) {
                        prefs.setThemeMode(next);
                        if (callbacks != null) callbacks.onThemeChanged();
                    }
                });
        gTheme.addView(themeSeg);
        body.addView(gTheme);

        // === Group 1: Analysis Pipeline Mode ===
        body.addView(sectionHeader("录音分析引擎"));
        LinearLayout gMode = AppleUiKit.insetCard(ctx, theme, 14);
        LinearLayout segWrap = new LinearLayout(ctx);
        segWrap.setOrientation(VERTICAL);
        segWrap.setPadding(dp(12), dp(12), dp(12), dp(10));
        int modeIdx = PhonePrefs.ANALYSIS_MODE_MULTIMODAL.equals(analysisMode) ? 1 : 0;
        LinearLayout modeSeg = AppleUiKit.makeSegmentedControl(
                ctx, theme, new String[]{"内置/独立 ASR + 文本", "多模态直传音频"}, modeIdx, idx -> {
                    analysisMode = idx == 1 ? PhonePrefs.ANALYSIS_MODE_MULTIMODAL : PhonePrefs.ANALYSIS_MODE_ASR_LLM;
                    applyModeVisibility();
                });
        segWrap.addView(modeSeg);

        TextView tvModeNote = new TextView(ctx);
        tvModeNote.setText("默认仅在手机本地完成离线转写（原声不出手机）。自动云端总结默认关闭：开启后，「内置离线 ASR + 文本」模式仅向所配模型发送转写文本；若切到「云端 API 转写」或「多模态直传音频」，则会将对应录音音频上传至你填写的服务商接口。各模式 API Key 独立保存不串用。");
        tvModeNote.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tvModeNote.setTextColor(theme.labelSecondary);
        tvModeNote.setPadding(dp(2), dp(8), dp(2), 0);
        tvModeNote.setLineSpacing(dp(2), 1f);
        segWrap.addView(tvModeNote);
        gMode.addView(segWrap);

        gMode.addView(AppleUiKit.hairline(ctx, theme, 14));
        swAutoLocalAsr = addToggleRow(gMode, "同步后自动本地离线转写（仅本机）");
        gMode.addView(AppleUiKit.hairline(ctx, theme, 14));
        swAutoCloudAnalyze = addToggleRow(gMode, "同步后自动云端 AI 总结");
        gMode.addView(AppleUiKit.hairline(ctx, theme, 14));
        swSkipSilent = addToggleRow(gMode, "自动跳过纯静音片段（省电省额度）");
        body.addView(gMode);

        // === Group 1B: Offline Speaker Voiceprint ("我" Recognition) ===
        body.addView(sectionHeader("声纹识别 · 认出「我」（100% 离线免费）"));
        LinearLayout gSpk = AppleUiKit.insetCard(ctx, theme, 14);
        swSpeakerId = addToggleRow(gSpk, "开启说话人识别（自动区分 [我] 与 [对方]）");
        gSpk.addView(AppleUiKit.hairline(ctx, theme, 14));

        LinearLayout spkBox = new LinearLayout(ctx);
        spkBox.setOrientation(VERTICAL);
        spkBox.setPadding(dp(14), dp(12), dp(14), dp(12));

        LinearLayout spkStatusRow = new LinearLayout(ctx);
        spkStatusRow.setOrientation(HORIZONTAL);
        spkStatusRow.setGravity(Gravity.CENTER_VERTICAL);

        speakerDot = new View(ctx);
        LayoutParams sdlp = new LayoutParams(dp(8), dp(8));
        sdlp.setMargins(0, 0, dp(8), 0);
        speakerDot.setLayoutParams(sdlp);
        spkStatusRow.addView(speakerDot);

        tvSpeakerStatus = new TextView(ctx);
        tvSpeakerStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        tvSpeakerStatus.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tvSpeakerStatus.setTextColor(theme.labelPrimary);
        tvSpeakerStatus.setLayoutParams(new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        spkStatusRow.addView(tvSpeakerStatus);
        spkBox.addView(spkStatusRow);

        TextView tvSpkDesc = new TextView(ctx);
        tvSpkDesc.setText("基于阿里 3D-Speaker Cam++ 中文离线声纹模型。先用手机录 10 秒声纹，再在「手记」展开原声里轻点 1~2 句自己说的话做「手表原声校准」，即可精准区分你的发言与待办。");
        tvSpkDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tvSpkDesc.setTextColor(theme.labelSecondary);
        tvSpkDesc.setPadding(0, dp(6), 0, dp(10));
        tvSpkDesc.setLineSpacing(dp(2), 1f);
        spkBox.addView(tvSpkDesc);

        selectedSpeakerThresh = prefs.getSpeakerThreshold();
        int thIdx = selectedSpeakerThresh <= 0.40f ? 0 : (selectedSpeakerThresh >= 0.50f ? 2 : 1);
        LinearLayout thSeg = AppleUiKit.makeSegmentedControl(
                ctx, theme, new String[]{"宽松", "标准 (推荐)", "严格"}, thIdx, idx ->
                        selectedSpeakerThresh = idx == 0 ? 0.38f : (idx == 2 ? 0.53f : 0.45f));
        LayoutParams thlp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        thlp.setMargins(0, 0, 0, dp(10));
        thSeg.setLayoutParams(thlp);
        spkBox.addView(thSeg);

        LinearLayout spkBtns = new LinearLayout(ctx);
        spkBtns.setOrientation(HORIZONTAL);

        TextView btnEnroll = AppleUiKit.pillLabel(ctx, "🎙 录制我的声纹", theme.blue, Color.WHITE);
        btnEnroll.setPadding(dp(12), dp(8), dp(12), dp(8));
        btnEnroll.setOnClickListener(v -> startPhoneVoiceprintEnrollment());
        spkBtns.addView(btnEnroll);

        TextView btnRelabel = AppleUiKit.pillLabel(ctx, "↻ 重标今日录音", theme.greenSoftBg, theme.green);
        btnRelabel.setPadding(dp(11), dp(8), dp(11), dp(8));
        LayoutParams rllp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rllp.setMargins(dp(7), 0, 0, 0);
        btnRelabel.setLayoutParams(rllp);
        btnRelabel.setOnClickListener(v -> showRelabelTodayDialog());
        spkBtns.addView(btnRelabel);

        TextView btnSpkMgr = AppleUiKit.pillLabel(ctx, "管理", theme.fillTertiary, theme.labelPrimary);
        btnSpkMgr.setPadding(dp(11), dp(8), dp(11), dp(8));
        LayoutParams mglp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mglp.setMargins(dp(7), 0, 0, 0);
        btnSpkMgr.setLayoutParams(mglp);
        btnSpkMgr.setOnClickListener(v -> showSpeakerManageDialog());
        spkBtns.addView(btnSpkMgr);

        spkBox.addView(spkBtns);

        // Live relabel / batch progress bar directly inside Voiceprint card
        spkProgressBox = new LinearLayout(ctx);
        spkProgressBox.setOrientation(VERTICAL);
        spkProgressBox.setBackground(AppleUiKit.roundRect(theme.fillTertiary, dp(12)));
        spkProgressBox.setPadding(dp(12), dp(10), dp(12), dp(10));
        LayoutParams pblp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pblp.setMargins(0, dp(10), 0, 0);
        spkProgressBox.setLayoutParams(pblp);
        spkProgressBox.setVisibility(GONE);

        LinearLayout pTop = new LinearLayout(ctx);
        pTop.setOrientation(HORIZONTAL);
        pTop.setGravity(Gravity.CENTER_VERTICAL);

        tvSpkProgTitle = new TextView(ctx);
        tvSpkProgTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tvSpkProgTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tvSpkProgTitle.setTextColor(theme.labelPrimary);
        tvSpkProgTitle.setLayoutParams(new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        pTop.addView(tvSpkProgTitle);

        tvSpkProgPct = new TextView(ctx);
        tvSpkProgPct.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvSpkProgPct.setTypeface(Typeface.DEFAULT_BOLD);
        tvSpkProgPct.setFontFeatureSettings("tnum");
        tvSpkProgPct.setTextColor(theme.blue);
        pTop.addView(tvSpkProgPct);

        btnSpkProgCancel = AppleUiKit.pillLabel(ctx, "停止", theme.redSoftBg, theme.red);
        btnSpkProgCancel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        btnSpkProgCancel.setPadding(dp(8), dp(2), dp(8), dp(2));
        LayoutParams clp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.setMargins(dp(8), 0, 0, 0);
        btnSpkProgCancel.setLayoutParams(clp);
        btnSpkProgCancel.setOnClickListener(v -> AnalysisPipeline.get(ctx).cancelActiveBatch());
        pTop.addView(btnSpkProgCancel);
        spkProgressBox.addView(pTop);

        spkProgTrack = new LinearLayout(ctx);
        spkProgTrack.setOrientation(HORIZONTAL);
        spkProgTrack.setBackground(AppleUiKit.roundRect(theme.isDark ? 0xFF3A3A3C : 0xFFD8D8DD, dp(4)));
        LayoutParams tlp2 = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6));
        tlp2.setMargins(0, dp(7), 0, dp(6));
        spkProgTrack.setLayoutParams(tlp2);

        spkProgFill = new View(ctx);
        spkProgFill.setBackground(AppleUiKit.roundRect(theme.blue, dp(4)));
        spkProgFill.setLayoutParams(new LayoutParams(dp(8), ViewGroup.LayoutParams.MATCH_PARENT));
        spkProgTrack.addView(spkProgFill);
        spkProgressBox.addView(spkProgTrack);

        tvSpkProgDetail = new TextView(ctx);
        tvSpkProgDetail.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tvSpkProgDetail.setTextColor(theme.labelSecondary);
        spkProgressBox.addView(tvSpkProgDetail);

        spkBox.addView(spkProgressBox);
        gSpk.addView(spkBox);
        body.addView(gSpk);

        // === Mode 1 Container: ASR Engine + Text Analyzer LLM ===
        mode1Wrapper = new LinearLayout(ctx);
        mode1Wrapper.setOrientation(VERTICAL);

        // --- Group 2A: ASR Engine (Local Built-in Offline vs Cloud API) ---
        mode1Wrapper.addView(sectionHeader("语音转写引擎 (ASR)"));
        LinearLayout gAsr = AppleUiKit.insetCard(ctx, theme, 14);

        LinearLayout asrSegWrap = new LinearLayout(ctx);
        asrSegWrap.setOrientation(VERTICAL);
        asrSegWrap.setPadding(dp(12), dp(12), dp(12), dp(10));
        int asrIdx = PhonePrefs.ASR_ENGINE_CLOUD.equals(asrEngine) ? 1 : 0;
        LinearLayout asrSeg = AppleUiKit.makeSegmentedControl(
                ctx, theme, new String[]{"手机内置离线 (免配)", "云端 API 转写"}, asrIdx, idx -> {
                    asrEngine = idx == 1 ? PhonePrefs.ASR_ENGINE_CLOUD : PhonePrefs.ASR_ENGINE_LOCAL;
                    applyAsrEngineVisibility();
                });
        asrSegWrap.addView(asrSeg);
        gAsr.addView(asrSegWrap);
        gAsr.addView(AppleUiKit.hairline(ctx, theme, 14));

        // Built-in Local Offline SenseVoice card body
        localAsrBox = new LinearLayout(ctx);
        localAsrBox.setOrientation(VERTICAL);
        localAsrBox.setPadding(dp(14), dp(12), dp(14), dp(12));

        LinearLayout statusRow = new LinearLayout(ctx);
        statusRow.setOrientation(HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);

        localStatusDot = new View(ctx);
        LayoutParams dotLp = new LayoutParams(dp(8), dp(8));
        dotLp.setMargins(0, 0, dp(8), 0);
        localStatusDot.setLayoutParams(dotLp);
        statusRow.addView(localStatusDot);

        tvLocalAsrStatus = new TextView(ctx);
        tvLocalAsrStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        tvLocalAsrStatus.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tvLocalAsrStatus.setTextColor(theme.labelPrimary);
        tvLocalAsrStatus.setLayoutParams(new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        statusRow.addView(tvLocalAsrStatus);
        localAsrBox.addView(statusRow);

        TextView tvLocalDesc = new TextView(ctx);
        tvLocalDesc.setText("基于端侧 SenseVoice-Small (int8) + Silero VAD 神经网络，中英粤日韩混合自动加标点，全程断网在手机本地运行，无需任何 ASR API Key。");
        tvLocalDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tvLocalDesc.setTextColor(theme.labelSecondary);
        tvLocalDesc.setPadding(0, dp(6), 0, dp(10));
        tvLocalDesc.setLineSpacing(dp(2), 1f);
        localAsrBox.addView(tvLocalDesc);

        LinearLayout localBtns = new LinearLayout(ctx);
        localBtns.setOrientation(HORIZONTAL);
        btnLocalTest = AppleUiKit.pillLabel(ctx, "自检本地引擎", theme.greenSoftBg, theme.green);
        btnLocalTest.setPadding(dp(12), dp(7), dp(12), dp(7));
        btnLocalTest.setOnClickListener(v -> runLocalAsrSelfTest());

        btnLocalDownload = AppleUiKit.pillLabel(ctx, "下载 / 重装离线模型", theme.blueSoftBg, theme.blue);
        btnLocalDownload.setPadding(dp(12), dp(7), dp(12), dp(7));
        LayoutParams dlp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.setMargins(dp(8), 0, 0, 0);
        btnLocalDownload.setLayoutParams(dlp);
        btnLocalDownload.setOnClickListener(v -> triggerLocalModelDownload());

        localBtns.addView(btnLocalTest);
        localBtns.addView(btnLocalDownload);
        localAsrBox.addView(localBtns);
        gAsr.addView(localAsrBox);

        // Optional Cloud ASR form body
        cloudAsrBox = new LinearLayout(ctx);
        cloudAsrBox.setOrientation(VERTICAL);
        addActionRow(cloudAsrBox, "选择云端 ASR 厂商模板", "预设 ›", theme.blue, () ->
                pickPreset(PhonePrefs.ASR_PRESETS, p ->
                        applyPresetEndpoint(SLOT_ASR, etAsrUrl, etAsrKey, etAsrModel, p)));
        cloudAsrBox.addView(AppleUiKit.hairline(ctx, theme, 14));
        etAsrUrl = addInputRow(cloudAsrBox, "Base URL", "https://api.openai.com/v1", false);
        cloudAsrBox.addView(AppleUiKit.hairline(ctx, theme, 14));
        etAsrKey = addInputRow(cloudAsrBox, "API Key", "填写云端 ASR 专用密钥", true);
        attachKeyOriginWatcher(SLOT_ASR, etAsrUrl, etAsrKey);
        cloudAsrBox.addView(AppleUiKit.hairline(ctx, theme, 14));
        etAsrModel = addInputRow(cloudAsrBox, "模型名", "如 whisper-1 / SenseVoiceSmall", false);
        gAsr.addView(cloudAsrBox);

        mode1Wrapper.addView(gAsr);

        // --- Group 2B: Text Analyzer LLM ---
        mode1Wrapper.addView(sectionHeader("文本总结模型（整理每日时间线）"));
        LinearLayout gText = AppleUiKit.insetCard(ctx, theme, 14);
        addActionRow(gText, "厂商快捷模板", "选择 ›", theme.blue, () ->
                pickPreset(PhonePrefs.LLM_PRESETS, p -> {
                    textProto = p.protocol;
                    tvTextProto.setText(protoLabel(textProto) + " ▾");
                    applyPresetEndpoint(SLOT_TEXT, etTextUrl, etTextKey, etTextModel, p);
                }));
        gText.addView(AppleUiKit.hairline(ctx, theme, 14));
        tvTextProto = addActionRow(gText, "接口协议", "OpenAI 兼容 ▾", theme.labelSecondary, () -> cycleProto(0));
        gText.addView(AppleUiKit.hairline(ctx, theme, 14));
        etTextUrl = addInputRow(gText, "Base URL", "https://api.deepseek.com/v1", false);
        gText.addView(AppleUiKit.hairline(ctx, theme, 14));
        etTextKey = addInputRow(gText, "API Key", "填写文本总结模型密钥", true);
        attachKeyOriginWatcher(SLOT_TEXT, etTextUrl, etTextKey);
        gText.addView(AppleUiKit.hairline(ctx, theme, 14));
        etTextModel = addInputRow(gText, "模型名", "如 deepseek-chat / gpt-4o-mini", false);
        gText.addView(AppleUiKit.hairline(ctx, theme, 14));
        gText.addView(makeModelTestRow(() -> fetchAndPickModel(SLOT_TEXT, textProto, etTextUrl, etTextKey, etTextModel),
                () -> testModel(SLOT_TEXT, textProto, etTextUrl, etTextKey, etTextModel)));
        mode1Wrapper.addView(gText);

        body.addView(mode1Wrapper);

        // === Mode 2 Container: Dedicated Multimodal Direct Audio LLM ===
        mode2Wrapper = new LinearLayout(ctx);
        mode2Wrapper.setOrientation(VERTICAL);
        mode2Wrapper.addView(sectionHeader("多模态直传音频模型（一步听录音出时间线）"));
        LinearLayout gMm = AppleUiKit.insetCard(ctx, theme, 14);
        addActionRow(gMm, "多模态音频厂商模板", "选择 ›", theme.blue, () ->
                pickPreset(PhonePrefs.MULTIMODAL_PRESETS, p -> {
                    mmProto = p.protocol;
                    tvMmProto.setText(protoLabel(mmProto) + " ▾");
                    applyPresetEndpoint(SLOT_MM, etMmUrl, etMmKey, etMmModel, p);
                }));
        gMm.addView(AppleUiKit.hairline(ctx, theme, 14));
        tvMmProto = addActionRow(gMm, "接口协议", "OpenAI 兼容 ▾", theme.labelSecondary, () -> cycleProto(1));
        gMm.addView(AppleUiKit.hairline(ctx, theme, 14));
        etMmUrl = addInputRow(gMm, "Base URL", "https://generativelanguage.googleapis.com/v1beta", false);
        gMm.addView(AppleUiKit.hairline(ctx, theme, 14));
        etMmKey = addInputRow(gMm, "API Key", "填写多模态模型专用密钥", true);
        attachKeyOriginWatcher(SLOT_MM, etMmUrl, etMmKey);
        gMm.addView(AppleUiKit.hairline(ctx, theme, 14));
        etMmModel = addInputRow(gMm, "模型名", "如 gemini-2.5-flash / gpt-4o-audio-preview", false);
        gMm.addView(AppleUiKit.hairline(ctx, theme, 14));

        TextView tvMmNote = new TextView(ctx);
        tvMmNote.setText("支持 Gemini 原生音频直传或 OpenAI 兼容 input_audio 接口；单段超过 65 秒自动按有声窗口切分并还原时间戳。");
        tvMmNote.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tvMmNote.setTextColor(theme.labelSecondary);
        tvMmNote.setPadding(dp(14), dp(8), dp(14), dp(4));
        tvMmNote.setLineSpacing(dp(2), 1f);
        gMm.addView(tvMmNote);

        gMm.addView(makeModelTestRow(() -> fetchAndPickModel(SLOT_MM, mmProto, etMmUrl, etMmKey, etMmModel),
                () -> testModel(SLOT_MM, mmProto, etMmUrl, etMmKey, etMmModel)));
        mode2Wrapper.addView(gMm);
        body.addView(mode2Wrapper);

        // === Group 4: Chat LLM ===
        body.addView(sectionHeader("记忆对话问答模型"));
        LinearLayout gChat = AppleUiKit.insetCard(ctx, theme, 14);
        swShareChat = addToggleRow(gChat, "与「文本总结模型」共用配置");
        swShareChat.setOnToggleListener(checked -> chatCustomBox.setVisibility(checked ? GONE : VISIBLE));

        chatCustomBox = new LinearLayout(ctx);
        chatCustomBox.setOrientation(VERTICAL);
        chatCustomBox.addView(AppleUiKit.hairline(ctx, theme, 14));
        addActionRow(chatCustomBox, "对话厂商模板", "选择 ›", theme.blue, () ->
                pickPreset(PhonePrefs.LLM_PRESETS, p -> {
                    chatProto = p.protocol;
                    tvChatProto.setText(protoLabel(chatProto) + " ▾");
                    applyPresetEndpoint(SLOT_CHAT, etChatUrl, etChatKey, etChatModel, p);
                }));
        chatCustomBox.addView(AppleUiKit.hairline(ctx, theme, 14));
        tvChatProto = addActionRow(chatCustomBox, "接口协议", "OpenAI 兼容 ▾", theme.labelSecondary, () -> cycleProto(2));
        chatCustomBox.addView(AppleUiKit.hairline(ctx, theme, 14));
        etChatUrl = addInputRow(chatCustomBox, "Base URL", "https://api.deepseek.com/v1", false);
        chatCustomBox.addView(AppleUiKit.hairline(ctx, theme, 14));
        etChatKey = addInputRow(chatCustomBox, "API Key", "填写对话模型密钥", true);
        attachKeyOriginWatcher(SLOT_CHAT, etChatUrl, etChatKey);
        chatCustomBox.addView(AppleUiKit.hairline(ctx, theme, 14));
        etChatModel = addInputRow(chatCustomBox, "模型名", "如 deepseek-chat / gpt-4o-mini", false);
        gChat.addView(chatCustomBox);
        body.addView(gChat);

        // === Group 5: Watch Schedule & Storage ===
        body.addView(sectionHeader("手表定时录音、省电与存储（蓝牙即时下发）"));
        LinearLayout gWatch = AppleUiKit.insetCard(ctx, theme, 14);
        swWatchAuto = addToggleRow(gWatch, "开启手表自动定时录音");
        gWatch.addView(AppleUiKit.hairline(ctx, theme, 14));

        LinearLayout pmWrap = new LinearLayout(ctx);
        pmWrap.setOrientation(VERTICAL);
        pmWrap.setPadding(dp(14), dp(10), dp(14), dp(10));
        TextView pmLbl = new TextView(ctx);
        pmLbl.setText("手表录音省电模式（蓝牙自动下发）");
        pmLbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        pmLbl.setTextColor(theme.labelSecondary);
        pmLbl.setPadding(0, 0, 0, dp(8));
        pmWrap.addView(pmLbl);

        selectedWatchPowerMode = prefs.getWatchPowerMode();
        watchPowerSeg = AppleUiKit.makeSegmentedControl(
                ctx, theme, new String[]{"连续录", "语音省电", "深度省电 (推荐)"}, selectedWatchPowerMode, idx ->
                        selectedWatchPowerMode = idx);
        pmWrap.addView(watchPowerSeg);

        TextView tvVadHint = new TextView(ctx);
        tvVadHint.setText("• 深度省电：安静 60 秒彻底关麦并释放唤醒锁，每 10 秒短暂检测人声，全天续航大幅延长。\n• 语音省电：常开麦克风静音停编码，回补前 2.5 秒减少漏首字。\n• 连续录：全时录音，重要会议防漏可用。");
        tvVadHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tvVadHint.setTextColor(theme.labelSecondary);
        tvVadHint.setPadding(0, dp(8), 0, 0);
        tvVadHint.setLineSpacing(dp(2), 1f);
        pmWrap.addView(tvVadHint);
        gWatch.addView(pmWrap);
        gWatch.addView(AppleUiKit.hairline(ctx, theme, 14));

        scheduleListBox = new LinearLayout(ctx);
        scheduleListBox.setOrientation(VERTICAL);
        gWatch.addView(scheduleListBox);

        LinearLayout slotActs = new LinearLayout(ctx);
        slotActs.setOrientation(HORIZONTAL);
        slotActs.setPadding(dp(14), dp(10), dp(14), dp(10));
        TextView btnAddSlot = AppleUiKit.pillLabel(ctx, "+ 添加时段", theme.blueSoftBg, theme.blue);
        btnAddSlot.setPadding(dp(12), dp(7), dp(12), dp(7));
        btnAddSlot.setOnClickListener(v -> showAddSlotDialog());
        TextView btnAllDay = AppleUiKit.pillLabel(ctx, "00:00–24:00 全天", theme.fillTertiary, theme.labelPrimary);
        btnAllDay.setPadding(dp(12), dp(7), dp(12), dp(7));
        LayoutParams adlp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        adlp.setMargins(dp(8), 0, 0, 0);
        btnAllDay.setLayoutParams(adlp);
        btnAllDay.setOnClickListener(v -> {
            editingSlots.clear();
            editingSlots.add(new PhonePrefs.ScheduleSlot("all_day", true, 0, 1440, 0x7F));
            renderSlots();
        });
        slotActs.addView(btnAddSlot);
        slotActs.addView(btnAllDay);
        gWatch.addView(slotActs);

        gWatch.addView(AppleUiKit.hairline(ctx, theme, 14));
        LinearLayout brWrap = new LinearLayout(ctx);
        brWrap.setOrientation(VERTICAL);
        brWrap.setPadding(dp(14), dp(10), dp(14), dp(10));
        TextView brLbl = new TextView(ctx);
        brLbl.setText("手表压缩码率（16kHz 单声道 AAC）");
        brLbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        brLbl.setTextColor(theme.labelSecondary);
        brLbl.setPadding(0, 0, 0, dp(8));
        brWrap.addView(brLbl);
        int brIdx = selectedBitrate <= 16000 ? 0 : (selectedBitrate <= 24000 ? 1 : 2);
        LinearLayout brSeg = AppleUiKit.makeSegmentedControl(
                ctx, theme, new String[]{"16kbps 省空间", "24kbps 推荐", "32kbps 高清"}, brIdx, idx ->
                        selectedBitrate = idx == 0 ? 16000 : (idx == 1 ? 24000 : 32000));
        brWrap.addView(brSeg);
        gWatch.addView(brWrap);

        gWatch.addView(AppleUiKit.hairline(ctx, theme, 14));
        etChunkMin = addInputRow(gWatch, "切片时长(分)", "10", false);
        etChunkMin.setInputType(InputType.TYPE_CLASS_NUMBER);
        gWatch.addView(AppleUiKit.hairline(ctx, theme, 14));
        etRetentionDays = addInputRow(gWatch, "手表保留(天)", "7", false);
        etRetentionDays.setInputType(InputType.TYPE_CLASS_NUMBER);
        gWatch.addView(AppleUiKit.hairline(ctx, theme, 14));
        etLowBatt = addInputRow(gWatch, "低电保护(%)", "10", false);
        etLowBatt.setInputType(InputType.TYPE_CLASS_NUMBER);
        body.addView(gWatch);

        // === Group 6: Background Keep-Alive & HyperOS Anti-Freeze ===
        body.addView(sectionHeader("手机后台保活与防冻结（息屏自动同步）"));
        LinearLayout gAlive = AppleUiKit.insetCard(ctx, theme, 14);
        LinearLayout aliveBox = new LinearLayout(ctx);
        aliveBox.setOrientation(VERTICAL);
        aliveBox.setPadding(dp(14), dp(12), dp(14), dp(12));

        tvKeepAliveStatus = new TextView(ctx);
        tvKeepAliveStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        tvKeepAliveStatus.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tvKeepAliveStatus.setTextColor(theme.labelPrimary);
        aliveBox.addView(tvKeepAliveStatus);

        TextView tvAliveDesc = new TextView(ctx);
        tvAliveDesc.setText("小米 / HyperOS 息屏 5 秒后会冻结后台进程导致手表推送超时。建议在「应用信息」中开启「自启动」并将省电策略设为「无限制」；即便不改，每次打开本应用也会自动从手表极速拉取（同 Wi-Fi 自动走局域网秒传）。");
        tvAliveDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tvAliveDesc.setTextColor(theme.labelSecondary);
        tvAliveDesc.setPadding(0, dp(6), 0, dp(10));
        tvAliveDesc.setLineSpacing(dp(2), 1f);
        aliveBox.addView(tvAliveDesc);

        LinearLayout aliveBtns = new LinearLayout(ctx);
        aliveBtns.setOrientation(HORIZONTAL);
        btnBatteryWhitelist = AppleUiKit.pillLabel(ctx, "忽略电池优化", theme.blueSoftBg, theme.blue);
        btnBatteryWhitelist.setPadding(dp(12), dp(7), dp(12), dp(7));
        btnBatteryWhitelist.setOnClickListener(v -> requestBatteryIgnore());

        TextView btnAppInfo = AppleUiKit.pillLabel(ctx, "应用信息（无限制/自启动）", theme.fillTertiary, theme.labelPrimary);
        btnAppInfo.setPadding(dp(12), dp(7), dp(12), dp(7));
        LayoutParams ailp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ailp.setMargins(dp(8), 0, 0, 0);
        btnAppInfo.setLayoutParams(ailp);
        btnAppInfo.setOnClickListener(v -> openAppDetailsSettings());

        aliveBtns.addView(btnBatteryWhitelist);
        aliveBtns.addView(btnAppInfo);
        aliveBox.addView(aliveBtns);
        gAlive.addView(aliveBox);
        body.addView(gAlive);

        // Full-width bottom Save button
        TextView btnSaveBig = new TextView(ctx);
        btnSaveBig.setText("保存全部设置");
        btnSaveBig.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        btnSaveBig.setTypeface(Typeface.DEFAULT_BOLD);
        btnSaveBig.setTextColor(Color.WHITE);
        btnSaveBig.setGravity(Gravity.CENTER);
        btnSaveBig.setPadding(dp(14), dp(13), dp(14), dp(13));
        btnSaveBig.setBackground(AppleUiKit.roundRect(theme.blue, dp(14)));
        LayoutParams blp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.setMargins(0, dp(18), 0, 0);
        btnSaveBig.setLayoutParams(blp);
        btnSaveBig.setOnClickListener(v -> saveAll());
        body.addView(btnSaveBig);

        scroll.addView(body);
        addView(scroll);
    }

    private LinearLayout makeModelTestRow(Runnable onFetch, Runnable onTest) {
        LinearLayout btns = new LinearLayout(ctx);
        btns.setOrientation(HORIZONTAL);
        btns.setPadding(dp(12), dp(10), dp(12), dp(10));
        TextView btnFetch = AppleUiKit.pillLabel(ctx, "选择 / 拉取模型", theme.fillTertiary, theme.labelPrimary);
        btnFetch.setPadding(dp(12), dp(7), dp(12), dp(7));
        btnFetch.setOnClickListener(v -> onFetch.run());

        TextView btnTest = AppleUiKit.pillLabel(ctx, "测试连通性", theme.greenSoftBg, theme.green);
        btnTest.setPadding(dp(12), dp(7), dp(12), dp(7));
        LayoutParams tlp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.setMargins(dp(8), 0, 0, 0);
        btnTest.setLayoutParams(tlp);
        btnTest.setOnClickListener(v -> onTest.run());

        btns.addView(btnFetch);
        btns.addView(btnTest);
        return btns;
    }

    private void applyModeVisibility() {
        boolean isMulti = PhonePrefs.ANALYSIS_MODE_MULTIMODAL.equals(analysisMode);
        mode1Wrapper.setVisibility(isMulti ? GONE : VISIBLE);
        mode2Wrapper.setVisibility(isMulti ? VISIBLE : GONE);
    }

    private void applyAsrEngineVisibility() {
        boolean isCloud = PhonePrefs.ASR_ENGINE_CLOUD.equals(asrEngine);
        localAsrBox.setVisibility(isCloud ? GONE : VISIBLE);
        cloudAsrBox.setVisibility(isCloud ? VISIBLE : GONE);
        refreshLocalAsrStatusUi();
    }

    private void refreshLocalAsrStatusUi() {
        boolean ready = LocalAsrEngine.isModelReady(ctx);
        GradientDrawable dg = new GradientDrawable();
        dg.setShape(GradientDrawable.OVAL);
        dg.setColor(ready ? theme.green : theme.orange);
        localStatusDot.setBackground(dg);
        tvLocalAsrStatus.setText(LocalAsrEngine.getStatusSummary(ctx));
        if (!downloadingModel) {
            btnLocalDownload.setText(ready ? "重新校验 / 更新" : "一键下载离线包");
        }
    }

    private void runLocalAsrSelfTest() {
        if (!LocalAsrEngine.isModelReady(ctx)) {
            Toast.makeText(ctx, "离线模型尚未下载，请先点右侧下载按钮", Toast.LENGTH_SHORT).show();
            return;
        }
        btnLocalTest.setText("检测中…");
        new Thread(() -> {
            try {
                String msg = LocalAsrEngine.selfTest(ctx);
                mainHandler.post(() -> {
                    btnLocalTest.setText("自检本地引擎");
                    refreshLocalAsrStatusUi();
                    Toast.makeText(ctx, "✅ " + msg, Toast.LENGTH_LONG).show();
                });
            } catch (Throwable e) {
                mainHandler.post(() -> {
                    btnLocalTest.setText("自检本地引擎");
                    Toast.makeText(ctx, "自检失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
                });
            }
        }).start();
    }

    private void triggerLocalModelDownload() {
        if (downloadingModel) {
            if (downloadCancelFlag != null) downloadCancelFlag.set(true);
            downloadingModel = false;
            btnLocalDownload.setText("一键下载离线包");
            refreshLocalAsrStatusUi();
            return;
        }
        downloadingModel = true;
        downloadCancelFlag = new AtomicBoolean(false);
        btnLocalDownload.setText("取消下载");
        tvLocalAsrStatus.setText("正在连接镜像源准备下载…");

        LocalAsrEngine.downloadModel(ctx, downloadCancelFlag, new LocalAsrEngine.DownloadCallback() {
            @Override
            public void onProgress(int percent, String statusText) {
                mainHandler.post(() -> tvLocalAsrStatus.setText(statusText));
            }

            @Override
            public void onSuccess() {
                mainHandler.post(() -> {
                    downloadingModel = false;
                    refreshLocalAsrStatusUi();
                    Toast.makeText(ctx, "✅ 手机内置离线语音引擎已就绪", Toast.LENGTH_LONG).show();
                });
            }

            @Override
            public void onError(String message) {
                mainHandler.post(() -> {
                    downloadingModel = false;
                    refreshLocalAsrStatusUi();
                    Toast.makeText(ctx, message, Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    private void loadValues() {
        boolean isMulti = PhonePrefs.ANALYSIS_MODE_MULTIMODAL.equals(prefs.getAnalysisMode());
        analysisMode = isMulti ? PhonePrefs.ANALYSIS_MODE_MULTIMODAL : PhonePrefs.ANALYSIS_MODE_ASR_LLM;
        asrEngine = prefs.getAsrEngine();
        applyModeVisibility();
        applyAsrEngineVisibility();

        swAutoLocalAsr.setChecked(prefs.isAutoLocalAsrEnabled());
        swAutoCloudAnalyze.setChecked(prefs.isAutoCloudAnalyzeEnabled());
        swSkipSilent.setChecked(prefs.isSkipSilentChunks());
        swSpeakerId.setChecked(prefs.isSpeakerIdEnabled());
        selectedSpeakerThresh = prefs.getSpeakerThreshold();
        refreshSpeakerStatus();

        suppressKeyWatch = true;
        try {
            PhonePrefs.ModelConfig asr = prefs.getAsrConfig();
            etAsrUrl.setText(asr.baseUrl);
            etAsrKey.setText(asr.apiKey);
            etAsrModel.setText(asr.model);
            keyBoundOrigins[SLOT_ASR] = asr.apiKey.isEmpty() ? "" : PhonePrefs.normalizeEndpointOrigin(asr.baseUrl);

            PhonePrefs.ModelConfig txt = prefs.getTextAnalyzerConfig();
            textProto = txt.protocol;
            tvTextProto.setText(protoLabel(textProto) + " ▾");
            etTextUrl.setText(txt.baseUrl);
            etTextKey.setText(txt.apiKey);
            etTextModel.setText(txt.model);
            keyBoundOrigins[SLOT_TEXT] = txt.apiKey.isEmpty() ? "" : PhonePrefs.normalizeEndpointOrigin(txt.baseUrl);

            PhonePrefs.ModelConfig mm = prefs.getMultimodalConfig();
            mmProto = mm.protocol;
            tvMmProto.setText(protoLabel(mmProto) + " ▾");
            etMmUrl.setText(mm.baseUrl);
            etMmKey.setText(mm.apiKey);
            etMmModel.setText(mm.model);
            keyBoundOrigins[SLOT_MM] = mm.apiKey.isEmpty() ? "" : PhonePrefs.normalizeEndpointOrigin(mm.baseUrl);

            boolean share = prefs.isChatSharingAnalyzer();
            swShareChat.setChecked(share);
            chatCustomBox.setVisibility(share ? GONE : VISIBLE);
            PhonePrefs.ModelConfig ch = prefs.getStandaloneChatConfig();
            chatProto = ch.protocol;
            tvChatProto.setText(protoLabel(chatProto) + " ▾");
            etChatUrl.setText(ch.baseUrl);
            etChatKey.setText(ch.apiKey);
            etChatModel.setText(ch.model);
            keyBoundOrigins[SLOT_CHAT] = ch.apiKey.isEmpty() ? "" : PhonePrefs.normalizeEndpointOrigin(ch.baseUrl);
        } finally {
            suppressKeyWatch = false;
        }

        swWatchAuto.setChecked(prefs.isWatchAutoEnabled());
        selectedWatchPowerMode = prefs.getWatchPowerMode();
        AppleUiKit.setSegmentedControlIndex(watchPowerSeg, theme, selectedWatchPowerMode);
        selectedBitrate = prefs.getWatchBitrate();
        etChunkMin.setText(String.valueOf(prefs.getWatchChunkMinutes()));
        etRetentionDays.setText(String.valueOf(prefs.getWatchRetentionDays()));
        etLowBatt.setText(String.valueOf(prefs.getWatchLowBatteryPct()));
        renderSlots();
        refreshKeepAliveStatus();
    }

    public void refreshSpeakerStatus() {
        if (tvSpeakerStatus == null || speakerDot == null) return;
        boolean modelOk = SpeakerVoiceprintEngine.isModelReady(ctx);
        boolean enrolled = SpeakerVoiceprintEngine.hasOwnerVoiceprint(ctx);
        GradientDrawable dg = new GradientDrawable();
        dg.setShape(GradientDrawable.OVAL);
        dg.setColor((modelOk && enrolled) ? theme.green : (modelOk ? theme.blue : theme.orange));
        speakerDot.setBackground(dg);
        if (!downloadingSpeakerModel) {
            tvSpeakerStatus.setText(SpeakerVoiceprintEngine.getStatusSummary(ctx));
        }
        updateProgressUi();
    }

    public void updateProgressUi() {
        if (spkProgressBox == null) return;
        AnalysisPipeline.ProgressSnapshot p = AnalysisPipeline.getProgress();
        if (p == null || !p.isVisible()) {
            spkProgressBox.setVisibility(GONE);
            return;
        }
        spkProgressBox.setVisibility(VISIBLE);
        int pct = p.percent();
        tvSpkProgTitle.setText(p.active ? ("● " + p.title) : ((p.completedOk ? "✓ " : "○ ") + p.title));
        tvSpkProgTitle.setTextColor(p.active ? theme.labelPrimary : (p.completedOk ? theme.green : theme.orange));
        tvSpkProgPct.setText(p.total > 0 ? (p.current + "/" + p.total + " · " + pct + "%") : (pct + "%"));
        tvSpkProgPct.setTextColor(p.active ? theme.blue : (p.completedOk ? theme.green : theme.orange));
        tvSpkProgDetail.setText(p.detail);
        btnSpkProgCancel.setVisibility(p.active ? VISIBLE : GONE);
        spkProgFill.setBackground(AppleUiKit.roundRect(
                p.active ? theme.blue : (p.completedOk ? theme.green : theme.orange), dp(4)));

        final int finalPct = pct;
        spkProgTrack.post(() -> {
            int fullW = spkProgTrack.getWidth();
            if (fullW <= 0) return;
            int fillW = Math.max(dp(8), (fullW * Math.max(3, finalPct)) / 100);
            ViewGroup.LayoutParams lp = spkProgFill.getLayoutParams();
            lp.width = fillW;
            spkProgFill.setLayoutParams(lp);
        });
        if (!p.active) {
            mainHandler.postDelayed(this::updateProgressUi, 6200L);
        }
    }

    private void startPhoneVoiceprintEnrollment() {
        if (!SpeakerVoiceprintEngine.isModelReady(ctx)) {
            new AlertDialog.Builder(ctx)
                    .setTitle("需要下载中文声纹模型 (~27 MB)")
                    .setMessage("阿里 3D-Speaker 中文声纹模型只需下载一次，之后永久离线运行，是否立即下载？")
                    .setPositiveButton("立即下载", (d, w) -> triggerSpeakerModelDownload())
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }
        if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            if (ctx instanceof Activity) {
                ((Activity) ctx).requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 2002);
                Toast.makeText(ctx, "请先授予麦克风权限，然后再次点击「录制我的声纹」", Toast.LENGTH_LONG).show();
            }
            return;
        }
        showVoiceprintEnrollDialog();
    }

    private void showVoiceprintEnrollDialog() {
        Dialog dlg = new Dialog(ctx);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout sheet = new LinearLayout(ctx);
        sheet.setOrientation(VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(theme.isDark ? 0xFF1C1C1E : 0xFFF2F2F7);
        float r = dp(22);
        bg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        sheet.setBackground(bg);
        sheet.setPadding(dp(20), dp(14), dp(20), dp(26));

        View handle = new View(ctx);
        handle.setBackground(AppleUiKit.roundRect(theme.labelTertiary, dp(3)));
        LayoutParams hlp = new LayoutParams(dp(38), dp(4));
        hlp.gravity = Gravity.CENTER_HORIZONTAL;
        hlp.setMargins(0, 0, 0, dp(14));
        handle.setLayoutParams(hlp);
        sheet.addView(handle);

        TextView tvTitle = new TextView(ctx);
        tvTitle.setText("录入「我」的声纹");
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
        tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        tvTitle.setTextColor(theme.labelPrimary);
        sheet.addView(tvTitle);

        TextView tvHint = new TextView(ctx);
        tvHint.setText("用平时说话的自然语气，朗读下面这段话（6~12 秒即可，录完后还可去「手记」原声里点 1~2 句手表录音做精准校准）：");
        tvHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tvHint.setTextColor(theme.labelSecondary);
        tvHint.setPadding(0, dp(6), 0, dp(12));
        tvHint.setLineSpacing(dp(2), 1f);
        sheet.addView(tvHint);

        LinearLayout quoteCard = AppleUiKit.insetCard(ctx, theme, 14);
        quoteCard.setPadding(dp(14), dp(12), dp(14), dp(12));
        TextView tvSample = new TextView(ctx);
        tvSample.setText("“今天天气挺不错的，上午九点开会讨论一下接下来的工作安排，中午一起去吃饭，下午记得把进度整理好发给大家。”");
        tvSample.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tvSample.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tvSample.setTextColor(theme.labelPrimary);
        tvSample.setLineSpacing(dp(4), 1f);
        quoteCard.addView(tvSample);
        sheet.addView(quoteCard);

        // Live meter bar
        LinearLayout meterWrap = new LinearLayout(ctx);
        meterWrap.setOrientation(VERTICAL);
        meterWrap.setPadding(0, dp(14), 0, dp(14));

        TextView tvTimer = new TextView(ctx);
        tvTimer.setText("准备就绪 · 点击下方按钮开始说话");
        tvTimer.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tvTimer.setFontFeatureSettings("tnum");
        tvTimer.setTextColor(theme.labelSecondary);
        tvTimer.setGravity(Gravity.CENTER);
        meterWrap.addView(tvTimer);

        LinearLayout barTrack = new LinearLayout(ctx);
        barTrack.setOrientation(HORIZONTAL);
        barTrack.setBackground(AppleUiKit.roundRect(theme.fillTertiary, dp(4)));
        LayoutParams trLp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8));
        trLp.setMargins(0, dp(8), 0, 0);
        barTrack.setLayoutParams(trLp);

        View barFill = new View(ctx);
        barFill.setBackground(AppleUiKit.roundRect(theme.red, dp(4)));
        barFill.setLayoutParams(new LayoutParams(dp(8), ViewGroup.LayoutParams.MATCH_PARENT));
        barTrack.addView(barFill);
        meterWrap.addView(barTrack);
        sheet.addView(meterWrap);

        final SpeakerVoiceprintEngine.PhoneMicCapture capture = new SpeakerVoiceprintEngine.PhoneMicCapture();
        final boolean[] isRec = {false};

        TextView btnRec = new TextView(ctx);
        btnRec.setText("开始录制声纹（建议说满 6 秒）");
        btnRec.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        btnRec.setTypeface(Typeface.DEFAULT_BOLD);
        btnRec.setTextColor(Color.WHITE);
        btnRec.setGravity(Gravity.CENTER);
        btnRec.setPadding(dp(14), dp(13), dp(14), dp(13));
        btnRec.setBackground(AppleUiKit.roundRect(theme.blue, dp(14)));
        sheet.addView(btnRec);

        btnRec.setOnClickListener(v -> {
            if (!isRec[0]) {
                isRec[0] = true;
                btnRec.setText("停止录制并提取声纹");
                btnRec.setBackground(AppleUiKit.roundRect(theme.red, dp(14)));
                tvTimer.setText("正在采集声纹… 0.0s / 12.0s");
                capture.start(12, new SpeakerVoiceprintEngine.PhoneMicCapture.Listener() {
                    @Override
                    public void onLevel(float level01, float elapsedSec) {
                        mainHandler.post(() -> {
                            tvTimer.setText(String.format(Locale.US, "正在采集声纹… %.1fs / 12.0s", elapsedSec));
                            int maxW = Math.max(dp(16), barTrack.getWidth());
                            int fw = Math.max(dp(8), Math.round(maxW * Math.max(0.06f, level01)));
                            ViewGroup.LayoutParams lp = barFill.getLayoutParams();
                            lp.width = fw;
                            barFill.setLayoutParams(lp);
                        });
                    }

                    @Override
                    public void onFinished(float[] pcm16k) {
                        mainHandler.post(() -> {
                            isRec[0] = false;
                            btnRec.setEnabled(false);
                            btnRec.setText("正在离线提取声纹特征…");
                            btnRec.setBackground(AppleUiKit.roundRect(theme.labelTertiary, dp(14)));
                        });
                        new Thread(() -> {
                            try {
                                SpeakerVoiceprintEngine.EnrollResult res =
                                        SpeakerVoiceprintEngine.enrollFromPcm(ctx, SpeakerVoiceprintEngine.OWNER_NAME, pcm16k, "phone_mic");
                                mainHandler.post(() -> {
                                    refreshSpeakerStatus();
                                    Toast.makeText(ctx, (res.ok ? "✅ " : "提示：") + res.message, Toast.LENGTH_LONG).show();
                                    if (res.ok) {
                                        dlg.dismiss();
                                        askRelabelAfterEnroll();
                                    } else {
                                        btnRec.setEnabled(true);
                                        btnRec.setText("重新录制声纹");
                                        btnRec.setBackground(AppleUiKit.roundRect(theme.blue, dp(14)));
                                        tvTimer.setText(res.message);
                                    }
                                });
                            } catch (Throwable e) {
                                mainHandler.post(() -> {
                                    btnRec.setEnabled(true);
                                    btnRec.setText("重新录制声纹");
                                    btnRec.setBackground(AppleUiKit.roundRect(theme.blue, dp(14)));
                                    tvTimer.setText("提取失败：" + e.getMessage());
                                });
                            }
                        }, "YuyiEnrollExtract").start();
                    }

                    @Override
                    public void onError(String msg) {
                        mainHandler.post(() -> {
                            isRec[0] = false;
                            btnRec.setEnabled(true);
                            btnRec.setText("重新录制声纹");
                            btnRec.setBackground(AppleUiKit.roundRect(theme.blue, dp(14)));
                            tvTimer.setText("录音出错：" + msg);
                        });
                    }
                });
            } else {
                capture.stop();
            }
        });

        dlg.setOnDismissListener(d -> capture.stop());
        dlg.setContentView(sheet);
        Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setGravity(Gravity.BOTTOM);
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT);
        }
        dlg.show();
    }

    private void askRelabelAfterEnroll() {
        new AlertDialog.Builder(ctx)
                .setTitle("声纹已保存")
                .setMessage("要立即用你的声纹重新标记今天已经同步的录音（分出 [我] 与 [对方]）吗？")
                .setPositiveButton("仅快速重标说话人（秒级）", (d, w) -> runRelabelToday(false))
                .setNeutralButton("重标 + 刷新今日 AI 摘要", (d, w) -> runRelabelToday(true))
                .setNegativeButton("稍后再说", null)
                .show();
    }

    private void showRelabelTodayDialog() {
        if (!SpeakerVoiceprintEngine.isModelReady(ctx)) {
            Toast.makeText(ctx, "请先下载中文声纹模型", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!SpeakerVoiceprintEngine.hasOwnerVoiceprint(ctx)) {
            Toast.makeText(ctx, "你还没有录入「我」的声纹，请先录制或在手记原声里校准", Toast.LENGTH_LONG).show();
            return;
        }
        String today = YuyiProtocol.dateKey(System.currentTimeMillis());
        String[] opts = {
                "仅快速重标今天 (" + today + ") 说话人（离线秒级，零额度）",
                "重标今天说话人 + 重生成 AI 时间线与梗概"
        };
        new AlertDialog.Builder(ctx)
                .setTitle("用我的声纹重标今日录音")
                .setItems(opts, (d, which) -> runRelabelToday(which == 1))
                .show();
    }

    private void runRelabelToday(boolean refreshLlm) {
        String today = YuyiProtocol.dateKey(System.currentTimeMillis());
        Toast.makeText(ctx, refreshLlm ? "正在重标今日说话人并刷新 AI 总结…" : "正在离线重标今日录音说话人…", Toast.LENGTH_SHORT).show();
        AnalysisPipeline.get(ctx).relabelDateSpeakersAsync(today, refreshLlm, (chunksDone, ownerHits) ->
                mainHandler.post(() -> {
                    Toast.makeText(ctx,
                            "✅ 已完成 " + chunksDone + " 段重标，识别出「我」发言 " + ownerHits + " 句",
                            Toast.LENGTH_LONG).show();
                    if (callbacks != null) callbacks.onSaved();
                }));
    }

    private void showSpeakerManageDialog() {
        String[] opts = {
                "自检 3D-Speaker 中文声纹引擎",
                SpeakerVoiceprintEngine.isModelReady(ctx) ? "重新校验 / 下载声纹模型 (~27MB)" : "下载中文声纹模型 (~27MB)",
                "清空「我」的声纹库重新录入"
        };
        new AlertDialog.Builder(ctx)
                .setTitle("声纹引擎管理")
                .setItems(opts, (d, which) -> {
                    if (which == 0) {
                        new Thread(() -> {
                            try {
                                String msg = SpeakerVoiceprintEngine.selfTest(ctx);
                                mainHandler.post(() -> Toast.makeText(ctx, "✅ " + msg, Toast.LENGTH_LONG).show());
                            } catch (Throwable e) {
                                mainHandler.post(() -> Toast.makeText(ctx, "自检失败：" + e.getMessage(), Toast.LENGTH_LONG).show());
                            }
                        }).start();
                    } else if (which == 1) {
                        triggerSpeakerModelDownload();
                    } else if (which == 2) {
                        new AlertDialog.Builder(ctx)
                                .setTitle("确认清空「我」的声纹？")
                                .setMessage("清空后需要重新录制或在手记原声里重新校准。")
                                .setPositiveButton("清空", (d2, w2) -> {
                                    SpeakerVoiceprintEngine.clearSpeaker(ctx, SpeakerVoiceprintEngine.OWNER_NAME);
                                    refreshSpeakerStatus();
                                    Toast.makeText(ctx, "已清空「我」的声纹样本", Toast.LENGTH_SHORT).show();
                                })
                                .setNegativeButton("取消", null)
                                .show();
                    }
                })
                .show();
    }

    private void triggerSpeakerModelDownload() {
        if (downloadingSpeakerModel) {
            if (speakerDlCancel != null) speakerDlCancel.set(true);
            downloadingSpeakerModel = false;
            refreshSpeakerStatus();
            return;
        }
        downloadingSpeakerModel = true;
        speakerDlCancel = new AtomicBoolean(false);
        tvSpeakerStatus.setText("正在下载 3D-Speaker 中文声纹模型…");
        SpeakerVoiceprintEngine.downloadModel(ctx, speakerDlCancel, new SpeakerVoiceprintEngine.DownloadCallback() {
            @Override
            public void onProgress(int percent, String statusText) {
                mainHandler.post(() -> tvSpeakerStatus.setText(statusText));
            }

            @Override
            public void onSuccess() {
                mainHandler.post(() -> {
                    downloadingSpeakerModel = false;
                    refreshSpeakerStatus();
                    Toast.makeText(ctx, "✅ 中文声纹模型已就绪", Toast.LENGTH_LONG).show();
                });
            }

            @Override
            public void onError(String message) {
                mainHandler.post(() -> {
                    downloadingSpeakerModel = false;
                    refreshSpeakerStatus();
                    Toast.makeText(ctx, message, Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    public void refreshKeepAliveStatus() {
        if (tvKeepAliveStatus == null) return;
        boolean ignored = false;
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm != null && Build.VERSION.SDK_INT >= 23) {
                ignored = pm.isIgnoringBatteryOptimizations(ctx.getPackageName());
            }
        } catch (Throwable ignoredEx) {
        }
        if (ignored) {
            tvKeepAliveStatus.setText("● Android 电池白名单：已加入（小米请再确认「无限制」）");
            tvKeepAliveStatus.setTextColor(theme.green);
            btnBatteryWhitelist.setText("已忽略电池优化");
        } else {
            tvKeepAliveStatus.setText("● Android 电池白名单：未加入（建议点击右侧开启）");
            tvKeepAliveStatus.setTextColor(theme.orange);
            btnBatteryWhitelist.setText("忽略电池优化");
        }
    }

    private void requestBatteryIgnore() {
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(Uri.parse("package:" + ctx.getPackageName()));
            ctx.startActivity(i);
        } catch (Throwable e) {
            openAppDetailsSettings();
        }
    }

    private void openAppDetailsSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(Uri.parse("package:" + ctx.getPackageName()));
            ctx.startActivity(i);
        } catch (Throwable e) {
            Toast.makeText(ctx, "请手动前往 系统设置 → 应用管理 → 语忆", Toast.LENGTH_LONG).show();
        }
    }

    private void renderSlots() {
        scheduleListBox.removeAllViews();
        for (int i = 0; i < editingSlots.size(); i++) {
            final int idx = i;
            PhonePrefs.ScheduleSlot s = editingSlots.get(i);
            if (i > 0) scheduleListBox.addView(AppleUiKit.hairline(ctx, theme, 14));

            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(14), dp(11), dp(14), dp(11));

            TextView tv = new TextView(ctx);
            tv.setText(s.formatRange());
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            tv.setTypeface(Typeface.DEFAULT_BOLD);
            tv.setFontFeatureSettings("tnum");
            tv.setTextColor(theme.labelPrimary);
            row.addView(tv);

            TextView days = new TextView(ctx);
            days.setText("  " + s.formatDays());
            days.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            days.setTextColor(theme.labelSecondary);
            days.setLayoutParams(new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(days);

            if (editingSlots.size() > 1) {
                TextView del = AppleUiKit.pillLabel(ctx, "删除", theme.redSoftBg, theme.red);
                del.setOnClickListener(v -> {
                    editingSlots.remove(idx);
                    renderSlots();
                });
                row.addView(del);
            }
            scheduleListBox.addView(row);
        }
        scheduleListBox.addView(AppleUiKit.hairline(ctx, theme, 14));
    }

    private void showAddSlotDialog() {
        final int[] startMin = {9 * 60};
        final int[] endMin = {21 * 60};
        TimePickerDialog tp1 = new TimePickerDialog(ctx, (v, h, m) -> {
            startMin[0] = h * 60 + m;
            TimePickerDialog tp2 = new TimePickerDialog(ctx, (v2, h2, m2) -> {
                endMin[0] = (h2 == 0 && m2 == 0) ? 1440 : (h2 * 60 + m2);
                String[] repeatOpts = {"每天", "工作日 (周一至周五)", "仅周末"};
                int[] masks = {0x7F, 0x3E, 0x41};
                new AlertDialog.Builder(ctx)
                        .setTitle("选择重复周期")
                        .setItems(repeatOpts, (d, which) -> {
                            editingSlots.add(new PhonePrefs.ScheduleSlot(
                                    "slot_" + System.currentTimeMillis(), true, startMin[0], endMin[0], masks[which]));
                            renderSlots();
                        })
                        .show();
            }, 21, 0, true);
            tp2.setTitle("选择结束时间");
            tp2.show();
        }, 9, 0, true);
        tp1.setTitle("选择开始时间");
        tp1.show();
    }

    private void saveAll() {
        boolean clearedAny = false;
        if (!ensureOriginMatchesOrClearKey(SLOT_ASR, etAsrUrl, etAsrKey, false)) clearedAny = true;
        if (!ensureOriginMatchesOrClearKey(SLOT_TEXT, etTextUrl, etTextKey, false)) clearedAny = true;
        if (!ensureOriginMatchesOrClearKey(SLOT_MM, etMmUrl, etMmKey, false)) clearedAny = true;
        if (!swShareChat.isChecked() && !ensureOriginMatchesOrClearKey(SLOT_CHAT, etChatUrl, etChatKey, false)) {
            clearedAny = true;
        }

        prefs.setAnalysisMode(analysisMode);
        prefs.setAsrEngine(asrEngine);
        prefs.setAutoLocalAsrEnabled(swAutoLocalAsr.isChecked());
        prefs.setAutoCloudAnalyzeEnabled(swAutoCloudAnalyze.isChecked());
        prefs.setSkipSilentChunks(swSkipSilent.isChecked());
        prefs.setSpeakerIdEnabled(swSpeakerId.isChecked());
        prefs.setSpeakerThreshold(selectedSpeakerThresh);

        prefs.saveAsrConfig(etAsrUrl.getText().toString(), etAsrKey.getText().toString(), etAsrModel.getText().toString());
        prefs.saveTextAnalyzerConfig(textProto, etTextUrl.getText().toString(), etTextKey.getText().toString(), etTextModel.getText().toString());
        prefs.saveMultimodalConfig(mmProto, etMmUrl.getText().toString(), etMmKey.getText().toString(), etMmModel.getText().toString());

        prefs.setChatSharingAnalyzer(swShareChat.isChecked());
        if (!swShareChat.isChecked()) {
            prefs.saveChatConfig(chatProto, etChatUrl.getText().toString(), etChatKey.getText().toString(), etChatModel.getText().toString());
        }

        PhonePrefs.ModelConfig savedAsr = prefs.getAsrConfig();
        keyBoundOrigins[SLOT_ASR] = savedAsr.apiKey.isEmpty() ? "" : PhonePrefs.normalizeEndpointOrigin(savedAsr.baseUrl);
        PhonePrefs.ModelConfig savedTxt = prefs.getTextAnalyzerConfig();
        keyBoundOrigins[SLOT_TEXT] = savedTxt.apiKey.isEmpty() ? "" : PhonePrefs.normalizeEndpointOrigin(savedTxt.baseUrl);
        PhonePrefs.ModelConfig savedMm = prefs.getMultimodalConfig();
        keyBoundOrigins[SLOT_MM] = savedMm.apiKey.isEmpty() ? "" : PhonePrefs.normalizeEndpointOrigin(savedMm.baseUrl);
        PhonePrefs.ModelConfig savedChat = prefs.getStandaloneChatConfig();
        keyBoundOrigins[SLOT_CHAT] = savedChat.apiKey.isEmpty() ? "" : PhonePrefs.normalizeEndpointOrigin(savedChat.baseUrl);

        int chunkMin = parseIntSafe(etChunkMin.getText().toString(), 10);
        int retDays = parseIntSafe(etRetentionDays.getText().toString(), 7);
        int lowBatt = parseIntSafe(etLowBatt.getText().toString(), 10);
        prefs.saveWatchConfig(swWatchAuto.isChecked(), selectedWatchPowerMode, editingSlots, selectedBitrate, chunkMin, retDays, lowBatt);
        PhoneSyncService.triggerPullFromWatch(ctx, "");

        Toast.makeText(ctx,
                clearedAny
                        ? "设置已保存（检测到服务地址变更，已自动清空对应旧 API Key）"
                        : "设置已保存 · 正在即时同步到手表",
                clearedAny ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT).show();
        if (callbacks != null) callbacks.onSaved();
    }

    private TextView sectionHeader(String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tv.setTextColor(theme.labelSecondary);
        tv.setPadding(dp(12), dp(14), dp(12), dp(6));
        return tv;
    }

    private AppleUiKit.AppleSwitchView addToggleRow(LinearLayout card, String label) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(10), dp(14), dp(10));

        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        tv.setTextColor(theme.labelPrimary);
        tv.setLayoutParams(new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(tv);

        AppleUiKit.AppleSwitchView sw = new AppleUiKit.AppleSwitchView(ctx, theme);
        row.addView(sw);
        card.addView(row);
        return sw;
    }

    private TextView addActionRow(LinearLayout card, String label, String valueText, int valueColor, Runnable onClick) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(12), dp(14), dp(12));

        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        tv.setTextColor(theme.labelPrimary);
        tv.setLayoutParams(new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(tv);

        TextView val = new TextView(ctx);
        val.setText(valueText);
        val.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        val.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        val.setTextColor(valueColor);
        row.addView(val);

        row.setOnClickListener(v -> onClick.run());
        card.addView(row);
        return val;
    }

    private EditText addInputRow(LinearLayout card, String label, String hint, boolean secret) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(8), dp(14), dp(8));

        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tv.setTextColor(theme.labelPrimary);
        tv.setLayoutParams(new LayoutParams(dp(92), ViewGroup.LayoutParams.WRAP_CONTENT));
        row.addView(tv);

        EditText et = new EditText(ctx);
        et.setHint(hint);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        et.setTextColor(theme.labelPrimary);
        et.setHintTextColor(theme.labelTertiary);
        et.setSingleLine(true);
        et.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        et.setBackground(null);
        et.setPadding(dp(6), dp(4), 0, dp(4));
        if (secret) {
            et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }
        et.setLayoutParams(new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(et);
        card.addView(row);
        return et;
    }

    private interface PresetConsumer {
        void apply(PhonePrefs.VendorPreset p);
    }

    private void pickPreset(PhonePrefs.VendorPreset[] presets, PresetConsumer consumer) {
        String[] labels = new String[presets.length];
        for (int i = 0; i < presets.length; i++) labels[i] = presets[i].label;
        new AlertDialog.Builder(ctx)
                .setTitle("选择模型厂商预设")
                .setItems(labels, (d, which) -> consumer.apply(presets[which]))
                .show();
    }

    private void attachKeyOriginWatcher(int slot, EditText urlEt, EditText keyEt) {
        keyEt.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
                if (suppressKeyWatch) return;
                String trimmed = s == null ? "" : s.toString().trim();
                keyBoundOrigins[slot] = trimmed.isEmpty() ? "" : PhonePrefs.normalizeEndpointOrigin(urlEt.getText().toString());
            }
        });
    }

    private boolean ensureOriginMatchesOrClearKey(int slot, EditText urlEt, EditText keyEt, boolean toastOnClear) {
        String url = urlEt.getText().toString();
        String key = keyEt.getText().toString().trim();
        if (!key.isEmpty() && !PhonePrefs.isKeyBoundToEndpoint(keyBoundOrigins[slot], url, key)) {
            suppressKeyWatch = true;
            keyEt.setText("");
            keyBoundOrigins[slot] = "";
            suppressKeyWatch = false;
            if (toastOnClear) {
                Toast.makeText(ctx, "服务地址已变更，已清空旧 API Key，请填写新密钥", Toast.LENGTH_LONG).show();
            }
            return false;
        }
        return true;
    }

    private void applyPresetEndpoint(int slot, EditText urlEt, EditText keyEt, EditText modelEt, PhonePrefs.VendorPreset p) {
        urlEt.setText(p.baseUrl);
        if (!p.defaultModel.isEmpty()) {
            modelEt.setText(p.defaultModel);
        }
        ensureOriginMatchesOrClearKey(slot, urlEt, keyEt, true);
    }

    // target: 0 = text analyzer, 1 = multimodal, 2 = chat
    private void cycleProto(int target) {
        String cur = target == 0 ? textProto : (target == 1 ? mmProto : chatProto);
        String next = PhonePrefs.PROTO_OPENAI.equals(cur) ? PhonePrefs.PROTO_GEMINI
                : (PhonePrefs.PROTO_GEMINI.equals(cur) ? PhonePrefs.PROTO_ANTHROPIC : PhonePrefs.PROTO_OPENAI);
        if (target == 0) {
            textProto = next;
            tvTextProto.setText(protoLabel(next) + " ▾");
        } else if (target == 1) {
            mmProto = next;
            tvMmProto.setText(protoLabel(next) + " ▾");
        } else {
            chatProto = next;
            tvChatProto.setText(protoLabel(next) + " ▾");
        }
    }

    private String protoLabel(String p) {
        if (PhonePrefs.PROTO_GEMINI.equals(p)) return "Gemini 原生";
        if (PhonePrefs.PROTO_ANTHROPIC.equals(p)) return "Claude 原生";
        return "OpenAI 兼容";
    }

    private void fetchAndPickModel(int slot, String proto, EditText urlEt, EditText keyEt, EditText modelEt) {
        if (!ensureOriginMatchesOrClearKey(slot, urlEt, keyEt, true)) {
            return;
        }
        PhonePrefs.ModelConfig cfg = new PhonePrefs.ModelConfig(
                proto, urlEt.getText().toString(), keyEt.getText().toString(), "probe");
        if (cfg.baseUrl.isEmpty() || cfg.apiKey.isEmpty()) {
            Toast.makeText(ctx, "请先填好 Base URL 和 API Key", Toast.LENGTH_SHORT).show();
            return;
        }
        Toast.makeText(ctx, "正在拉取模型列表…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                List<String> models = ModelClient.fetchModels(cfg);
                mainHandler.post(() -> {
                    if (models.isEmpty()) {
                        Toast.makeText(ctx, "未返回可用模型，请手动填写", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    String[] arr = models.toArray(new String[0]);
                    new AlertDialog.Builder(ctx)
                            .setTitle("选择模型 (" + arr.length + ")")
                            .setItems(arr, (d, which) -> modelEt.setText(arr[which]))
                            .show();
                });
            } catch (Throwable e) {
                mainHandler.post(() -> Toast.makeText(ctx, "拉取失败: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }).start();
    }

    private void testModel(int slot, String proto, EditText urlEt, EditText keyEt, EditText modelEt) {
        if (!ensureOriginMatchesOrClearKey(slot, urlEt, keyEt, true)) {
            return;
        }
        PhonePrefs.ModelConfig cfg = new PhonePrefs.ModelConfig(
                proto, urlEt.getText().toString(), keyEt.getText().toString(), modelEt.getText().toString());
        if (!cfg.isReady()) {
            Toast.makeText(ctx, "请填全 URL、API Key 和模型名", Toast.LENGTH_SHORT).show();
            return;
        }
        Toast.makeText(ctx, "正在测试模型连通性…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                String r = ModelClient.completeText(cfg, "你是连通性测试助手", "请只回复：OK", true);
                mainHandler.post(() -> Toast.makeText(ctx, "✅ 连通成功：" + r.trim(), Toast.LENGTH_LONG).show());
            } catch (Throwable e) {
                mainHandler.post(() -> Toast.makeText(ctx, "测试失败：" + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }).start();
    }

    private int parseIntSafe(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    private int dp(int v) {
        return AppleUiKit.dp(ctx, v);
    }
}
