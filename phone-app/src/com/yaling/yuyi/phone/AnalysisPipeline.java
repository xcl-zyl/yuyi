package com.yaling.yuyi.phone;

import android.content.Context;
import android.content.Intent;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Dual-mode background audio analysis pipeline:
 * - Mode 1 (asr_llm):
 *     Step A: Built-in On-Device Offline ASR (SenseVoice + Silero VAD, zero API key) OR optional Cloud ASR
 *     Step B: Pre-filled / Custom Text LLM timeline & todo extraction
 * - Mode 2 (multimodal):
 *     Direct audio upload to Multimodal LLM (e.g. Volcengine Doubao 2.1 Lite or Google Gemini 2.5 Flash).
 *     For OpenAI/Doubao clips longer than 65 seconds, automatically slices active voice into <=50s WAV
 *     windows to prevent long-audio degradation and save tokens.
 */
public class AnalysisPipeline {

    private static final String TAG = "YuyiAnalysis";
    public static final String BROADCAST_ANALYSIS_UPDATE = "com.yaling.yuyi.phone.ANALYSIS_UPDATE";

    public static final class ProgressSnapshot {
        public final boolean active;
        public final boolean completedOk;
        public final String title;
        public final String detail;
        public final int current;
        public final int total;
        public final int ownerHits;
        public final long updatedAtMs;

        public ProgressSnapshot(boolean active, boolean completedOk, String title, String detail,
                                int current, int total, int ownerHits) {
            this.active = active;
            this.completedOk = completedOk;
            this.title = title == null ? "" : title;
            this.detail = detail == null ? "" : detail;
            this.current = current;
            this.total = total;
            this.ownerHits = ownerHits;
            this.updatedAtMs = System.currentTimeMillis();
        }

        public int percent() {
            if (total <= 0) return active ? 0 : (completedOk ? 100 : 0);
            return Math.max(0, Math.min(100, (current * 100) / total));
        }

        public boolean isVisible() {
            if (active) return true;
            // Keep final completion banner visible briefly (6s) so user sees 100% done cleanly
            return !title.isEmpty() && (System.currentTimeMillis() - updatedAtMs) < 6000L;
        }
    }

    private static volatile AnalysisPipeline instance;
    private static volatile ProgressSnapshot currentProgress = new ProgressSnapshot(false, false, "", "", 0, 0, 0);
    private final AtomicBoolean cancelFlag = new AtomicBoolean(false);
    private final AtomicBoolean bootRecovered = new AtomicBoolean(false);
    private final Context ctx;
    private final PhonePrefs prefs;
    private final YuyiDb db;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    public static ProgressSnapshot getProgress() {
        return currentProgress;
    }

    public void cancelActiveBatch() {
        cancelFlag.set(true);
        ProgressSnapshot cur = currentProgress;
        if (cur.active) {
            updateProgress(true, false, "正在停止当前任务…", cur.detail, cur.current, cur.total, cur.ownerHits);
        }
    }

    private void updateProgress(boolean active, boolean ok, String title, String detail,
                                int current, int total, int ownerHits) {
        currentProgress = new ProgressSnapshot(active, ok, title, detail, current, total, ownerHits);
        notifyProgressOnly();
    }

    public static AnalysisPipeline get(Context ctx) {
        if (instance == null) {
            synchronized (AnalysisPipeline.class) {
                if (instance == null) {
                    instance = new AnalysisPipeline(ctx.getApplicationContext());
                }
            }
        }
        return instance;
    }

    private AnalysisPipeline(Context ctx) {
        this.ctx = ctx;
        this.prefs = new PhonePrefs(ctx);
        this.db = YuyiDb.get(ctx);
    }

    private void ensureBootRecovery() {
        if (bootRecovered.compareAndSet(false, true)) {
            int recovered = db.recoverStaleProcessingChunks();
            if (recovered > 0) {
                Log.i(TAG, "Recovered " + recovered + " interrupted processing chunk(s)");
            }
        }
    }

    private boolean canRunCloudSummaryNow() {
        if (PhonePrefs.ANALYSIS_MODE_MULTIMODAL.equals(prefs.getAnalysisMode())) {
            return prefs.getMultimodalConfig().isReady();
        }
        return prefs.getTextAnalyzerConfig().isReady();
    }

    private boolean canProcessPendingNow(boolean allowLocal, boolean allowCloud) {
        if (PhonePrefs.ANALYSIS_MODE_MULTIMODAL.equals(prefs.getAnalysisMode())) {
            return allowCloud && prefs.getMultimodalConfig().isReady();
        }
        if (prefs.isLocalAsrSelected()) {
            return allowLocal || allowCloud;
        }
        return allowCloud && prefs.getAsrConfig().isReady();
    }

    public interface ChunkPageFetcher {
        List<YuyiDb.AudioChunk> fetchAfter(Long afterStartMs, String afterChunkId, int limit);
    }

    public interface ChunkWorkConsumer {
        boolean process(YuyiDb.AudioChunk chunk, int indexInPage, int pageSize);
    }

    public static final class BatchStats {
        public int processed;
        public int succeeded;
        public int failed;
        public boolean cancelled;
    }

    /**
     * Pages strictly forward using the (start_ms, chunk_id) keyset cursor so permanently failing
     * chunks in an earlier page never block later chunks (e.g. #41+) from being attempted.
     */
    public static BatchStats drainKeysetQueue(
            int pageSize, int maxPages, AtomicBoolean cancelFlag,
            ChunkPageFetcher fetcher, ChunkWorkConsumer consumer) {
        BatchStats stats = new BatchStats();
        Long cursorStartMs = null;
        String cursorChunkId = null;

        for (int pageIdx = 0; pageIdx < maxPages; pageIdx++) {
            List<YuyiDb.AudioChunk> page = fetcher.fetchAfter(cursorStartMs, cursorChunkId, pageSize);
            if (page == null || page.isEmpty()) {
                break;
            }
            int size = page.size();
            for (int i = 0; i < size; i++) {
                if (cancelFlag != null && cancelFlag.get()) {
                    stats.cancelled = true;
                    return stats;
                }
                YuyiDb.AudioChunk ch = page.get(i);
                cursorStartMs = ch.startMs;
                cursorChunkId = ch.chunkId;
                boolean ok = consumer.process(ch, i, size);
                stats.processed++;
                if (ok) {
                    stats.succeeded++;
                } else {
                    stats.failed++;
                }
            }
        }
        return stats;
    }

    /**
     * Background entry after watch sync:
     * - auto_local_asr defaults ON (runs on-device SenseVoice only, audio stays local).
     * - auto_cloud_analyze defaults OFF (no cloud LLM/ASR/multimodal upload until toggled ON).
     * Pages strictly forward via (start_ms, chunk_id) keyset cursor so failing or un-summarized
     * rows never starve newer recordings.
     */
    public void enqueueAutoSync() {
        boolean allowLocal = prefs.isAutoLocalAsrEnabled();
        boolean allowCloud = prefs.isAutoCloudAnalyzeEnabled();
        if (!allowLocal && !allowCloud) {
            return;
        }
        executor.submit(() -> {
            ensureBootRecovery();
            cancelFlag.set(false);
            int totalProcessed = 0;
            int totalFailed = 0;

            if (canProcessPendingNow(prefs.isAutoLocalAsrEnabled(), prefs.isAutoCloudAnalyzeEnabled())) {
                BatchStats pendingStats = drainKeysetQueue(40, 50, cancelFlag,
                        (afterMs, afterId, limit) -> {
                            boolean localNow = prefs.isAutoLocalAsrEnabled();
                            boolean cloudNow = prefs.isAutoCloudAnalyzeEnabled();
                            if (!canProcessPendingNow(localNow, cloudNow)) {
                                return new ArrayList<>();
                            }
                            return db.getPendingAnalysisChunksAfter(afterMs, afterId, limit);
                        },
                        (ch, idx, pageSize) -> {
                            boolean cloudNow = prefs.isAutoCloudAnalyzeEnabled();
                            updateProgress(true, false, cloudNow ? "正在离线转写与 AI 分析" : "正在本地离线转写",
                                    "处理第 " + (idx + 1) + " / " + pageSize + " 段 (" + YuyiProtocol.hhmm(ch.startMs) + ")",
                                    idx, pageSize, 0);
                            return processChunkAndCheckOk(ch, cloudNow);
                        });
                totalProcessed += pendingStats.processed;
                totalFailed += pendingStats.failed;
                if (pendingStats.cancelled) {
                    updateProgress(false, false, "已停止后台处理",
                            "已完成 " + totalProcessed + " 段", totalProcessed, totalProcessed, 0);
                    return;
                }
            }

            if (prefs.isAutoCloudAnalyzeEnabled()
                    && !PhonePrefs.ANALYSIS_MODE_MULTIMODAL.equals(prefs.getAnalysisMode())
                    && prefs.getTextAnalyzerConfig().isReady()) {
                BatchStats cloudStats = drainKeysetQueue(40, 50, cancelFlag,
                        (afterMs, afterId, limit) -> {
                            if (!prefs.isAutoCloudAnalyzeEnabled()
                                    || PhonePrefs.ANALYSIS_MODE_MULTIMODAL.equals(prefs.getAnalysisMode())
                                    || !prefs.getTextAnalyzerConfig().isReady()) {
                                return new ArrayList<>();
                            }
                            return db.getTranscribedChunksAfter(afterMs, afterId, limit);
                        },
                        (ch, idx, pageSize) -> {
                            updateProgress(true, false, "正在离线转写与 AI 分析",
                                    "总结第 " + (idx + 1) + " / " + pageSize + " 段 (" + YuyiProtocol.hhmm(ch.startMs) + ")",
                                    idx, pageSize, 0);
                            return processChunkAndCheckOk(ch, prefs.isAutoCloudAnalyzeEnabled());
                        });
                totalProcessed += cloudStats.processed;
                totalFailed += cloudStats.failed;
                if (cloudStats.cancelled) {
                    updateProgress(false, false, "已停止后台处理",
                            "已完成 " + totalProcessed + " 段", totalProcessed, totalProcessed, 0);
                    return;
                }
            }

            if (totalProcessed > 0) {
                int okCount = totalProcessed - totalFailed;
                String detail = totalFailed > 0
                        ? ("共处理 " + totalProcessed + " 段（成功 " + okCount + " · 失败 " + totalFailed + "）")
                        : ("共处理 " + totalProcessed + " 段录音");
                updateProgress(false, totalFailed == 0,
                        prefs.isAutoCloudAnalyzeEnabled() ? "自动分析已完成" : "本地离线转写已完成",
                        detail, totalProcessed, totalProcessed, 0);
            }
        });
    }

    public void enqueuePending() {
        enqueueAutoSync();
    }

    /**
     * Manual batch analysis for pending / transcribed / failed chunks.
     */
    public void enqueuePendingAndErrors(String dateKey) {
        enqueuePendingAndErrors(dateKey, true);
    }

    public void enqueuePendingAndErrors(String dateKey, boolean allowCloud) {
        executor.submit(() -> {
            ensureBootRecovery();
            cancelFlag.set(false);
            if (dateKey != null && !dateKey.isEmpty()) {
                List<YuyiDb.AudioChunk> targets = new ArrayList<>();
                for (YuyiDb.AudioChunk ch : db.getChunksByDate(dateKey)) {
                    boolean needLocal = "pending".equals(ch.analysisStatus) || "error".equals(ch.analysisStatus);
                    boolean needCloud = allowCloud && "transcribed".equals(ch.analysisStatus);
                    if (needLocal || needCloud) {
                        targets.add(ch);
                    }
                }
                if (targets.isEmpty()) return;
                int total = targets.size();
                int failed = 0;
                for (int i = 0; i < total; i++) {
                    if (cancelFlag.get()) {
                        updateProgress(false, false, "已停止批量分析", "已完成 " + i + " / " + total + " 段", i, total, 0);
                        return;
                    }
                    YuyiDb.AudioChunk ch = targets.get(i);
                    updateProgress(true, false, allowCloud ? "正在转写与 AI 分析" : "正在本地离线转写",
                            "处理第 " + (i + 1) + " / " + total + " 段 (" + YuyiProtocol.hhmm(ch.startMs) + ")",
                            i, total, 0);
                    if (!processChunkAndCheckOk(ch, allowCloud || prefs.isAutoCloudAnalyzeEnabled())) {
                        failed++;
                    }
                }
                int okCount = total - failed;
                String detail = failed > 0
                        ? ("共处理 " + total + " 段（成功 " + okCount + " · 失败 " + failed + "）")
                        : ("共处理 " + total + " 段录音");
                updateProgress(false, failed == 0, "批量分析已完成", detail, total, total, 0);
                return;
            }

            BatchStats stats = drainKeysetQueue(40, 50, cancelFlag,
                    (afterMs, afterId, limit) -> {
                        boolean includeTranscribed = allowCloud && canRunCloudSummaryNow();
                        return db.getRetryableChunksAfter(afterMs, afterId, limit, includeTranscribed);
                    },
                    (ch, idx, pageSize) -> {
                        updateProgress(true, false, allowCloud ? "正在转写与 AI 分析" : "正在本地离线转写",
                                "处理第 " + (idx + 1) + " / " + pageSize + " 段 (" + YuyiProtocol.hhmm(ch.startMs) + ")",
                                idx, pageSize, 0);
                        return processChunkAndCheckOk(ch, allowCloud || prefs.isAutoCloudAnalyzeEnabled());
                    });

            if (stats.cancelled) {
                updateProgress(false, false, "已停止批量分析",
                        "已完成 " + stats.processed + " 段", stats.processed, stats.processed, 0);
                return;
            }
            if (stats.processed > 0) {
                String detail = stats.failed > 0
                        ? ("共处理 " + stats.processed + " 段（成功 " + stats.succeeded + " · 失败 " + stats.failed + "）")
                        : ("共处理 " + stats.processed + " 段录音");
                updateProgress(false, stats.failed == 0, "批量分析已完成", detail, stats.processed, stats.processed, 0);
            }
        });
    }

    private boolean processChunkAndCheckOk(YuyiDb.AudioChunk ch, boolean allowCloud) {
        processSingleChunk(ch, allowCloud);
        YuyiDb.AudioChunk after = db.getChunkById(ch.chunkId);
        return after == null || !"error".equals(after.analysisStatus);
    }

    public void reanalyzeChunk(String chunkId) {
        executor.submit(() -> {
            ensureBootRecovery();
            YuyiDb.AudioChunk ch = db.getChunkById(chunkId);
            if (ch != null) {
                db.updateChunkStatus(chunkId, "pending", "", null);
                ch.analysisStatus = "pending";
                processSingleChunk(ch, true);
            }
        });
    }

    public void rebuildDailySummaryAsync(String dateKey) {
        executor.submit(() -> {
            try {
                synthesizeDailyOverview(dateKey);
                notifyUpdate(dateKey);
            } catch (Throwable e) {
                Log.w(TAG, "rebuildDailySummary warn: " + e.getMessage());
            }
        });
    }

    public interface RelabelCallback {
        void onDone(int chunksRelabeled, int ownerSegCount);
    }

    /**
     * Fast offline speaker relabeling for one chunk using the latest voiceprint profile.
     * Optionally re-runs ONLY the text LLM (skipping SenseVoice ASR) to refresh events with [我]/[对方] context.
     */
    public void relabelChunkSpeakersAsync(String chunkId, boolean refreshLlm, RelabelCallback cb) {
        executor.submit(() -> {
            cancelFlag.set(false);
            int ownerHits = 0;
            int doneChunks = 0;
            try {
                YuyiDb.AudioChunk ch = db.getChunkById(chunkId);
                if (ch != null) {
                    String title = refreshLlm ? "重标本段声纹并刷新 AI" : "正在离线重标本段说话人";
                    updateProgress(true, false, title,
                            "声纹比对：" + YuyiProtocol.hhmm(ch.startMs) + " – " + YuyiProtocol.hhmm(ch.endMs),
                            0, refreshLlm ? 2 : 1, 0);
                    ownerHits = SpeakerVoiceprintEngine.relabelChunkSpeakers(ctx, ch, db);
                    doneChunks = 1;
                    if (refreshLlm) {
                        updateProgress(true, false, title,
                                "已认出「我」" + ownerHits + " 句 · 正在刷新本段 AI 总结…",
                                1, 2, ownerHits);
                        rebuildChunkEventsFromStoredSegments(ch);
                        synthesizeDailyOverview(ch.dateKey);
                    }
                    notifyUpdate(ch.dateKey);
                    updateProgress(false, true, "本段重标完成",
                            "识别出「我」发言 " + ownerHits + " 句",
                            refreshLlm ? 2 : 1, refreshLlm ? 2 : 1, ownerHits);
                }
            } catch (Throwable e) {
                Log.w(TAG, "relabelChunkSpeakersAsync warn: " + e.getMessage());
                updateProgress(false, false, "重标出错", e.getMessage(), 0, 1, ownerHits);
            }
            if (cb != null) cb.onDone(doneChunks, ownerHits);
        });
    }

    /**
     * Batch offline speaker relabeling for all transcribed chunks on a given date with live progress reporting.
     */
    public void relabelDateSpeakersAsync(String dateKey, boolean refreshLlm, RelabelCallback cb) {
        executor.submit(() -> {
            cancelFlag.set(false);
            int doneChunks = 0;
            int totalOwnerHits = 0;
            String title = refreshLlm ? "声纹重标 + 刷新 AI 总结" : "离线声纹重标今日说话人";
            try {
                List<YuyiDb.AudioChunk> allChunks = db.getChunksByDate(dateKey);
                List<YuyiDb.AudioChunk> targets = new ArrayList<>();
                for (YuyiDb.AudioChunk ch : allChunks) {
                    if (!db.getSegmentsByChunk(ch.chunkId).isEmpty()) {
                        targets.add(ch);
                    }
                }
                int total = targets.size();
                if (total == 0) {
                    updateProgress(false, true, "暂无可重标的录音", dateKey + " 还没有已转写的人声片段", 1, 1, 0);
                    if (cb != null) cb.onDone(0, 0);
                    return;
                }

                updateProgress(true, false, title,
                        "准备处理 " + dateKey + " 共 " + total + " 段有声录音…", 0, total, 0);

                for (int i = 0; i < total; i++) {
                    if (cancelFlag.get()) {
                        updateProgress(false, false, "已中止声纹重标",
                                "已完成 " + doneChunks + " / " + total + " 段 · 认出「我」" + totalOwnerHits + " 句",
                                doneChunks, total, totalOwnerHits);
                        if (cb != null) cb.onDone(doneChunks, totalOwnerHits);
                        return;
                    }
                    YuyiDb.AudioChunk ch = targets.get(i);
                    String range = YuyiProtocol.hhmm(ch.startMs) + "–" + YuyiProtocol.hhmm(ch.endMs);
                    updateProgress(true, false, title,
                            "声纹比对 " + (i + 1) + "/" + total + " (" + range + ") · 已认出「我」" + totalOwnerHits + " 句",
                            i, total, totalOwnerHits);

                    int hits = SpeakerVoiceprintEngine.relabelChunkSpeakers(ctx, ch, db);
                    totalOwnerHits += hits;
                    doneChunks++;

                    if (refreshLlm) {
                        updateProgress(true, false, title,
                                "AI 刷新 " + (i + 1) + "/" + total + " (" + range + ") · 已认出「我」" + totalOwnerHits + " 句",
                                i, total, totalOwnerHits);
                        try {
                            rebuildChunkEventsFromStoredSegments(ch);
                        } catch (Throwable llmErr) {
                            Log.w(TAG, "LLM refresh warn for " + ch.chunkId + ": " + llmErr.getMessage());
                        }
                    }
                    updateProgress(true, false, title,
                            "已完成 " + doneChunks + "/" + total + " 段 · 已认出「我」" + totalOwnerHits + " 句",
                            doneChunks, total, totalOwnerHits);
                    notifyUpdate(dateKey);
                }

                if (refreshLlm && doneChunks > 0 && !cancelFlag.get()) {
                    updateProgress(true, false, title,
                            "正在重新汇总 " + dateKey + " 今日智能摘要…", total, total, totalOwnerHits);
                    synthesizeDailyOverview(dateKey);
                    notifyUpdate(dateKey);
                }

                updateProgress(false, true, "声纹重标全部完成",
                        "共处理 " + doneChunks + " 段 · 认出「我」发言 " + totalOwnerHits + " 句",
                        total, total, totalOwnerHits);
            } catch (Throwable e) {
                Log.w(TAG, "relabelDateSpeakersAsync warn: " + e.getMessage());
                updateProgress(false, false, "重标过程出错",
                        e.getMessage() != null ? e.getMessage() : "未知错误", doneChunks, Math.max(1, doneChunks), totalOwnerHits);
            }
            if (cb != null) cb.onDone(doneChunks, totalOwnerHits);
        });
    }

    private void rebuildChunkEventsFromStoredSegments(YuyiDb.AudioChunk ch) throws Exception {
        List<YuyiDb.TranscriptSegment> segs = db.getSegmentsByChunk(ch.chunkId);
        if (segs.isEmpty()) return;
        StringBuilder transcriptPrompt = new StringBuilder();
        StringBuilder fullText = new StringBuilder();
        for (YuyiDb.TranscriptSegment ts : segs) {
            String spTag = (ts.speaker != null && !ts.speaker.isEmpty()) ? ("[" + ts.speaker + "] ") : "";
            transcriptPrompt.append("[").append(YuyiProtocol.hhmmss(ts.startMs))
                    .append(" +").append(ts.offsetSec).append("s] ")
                    .append(spTag).append(ts.text).append("\n");
            if (fullText.length() > 0) fullText.append("\n");
            fullText.append(spTag).append(ts.text);
        }
        PhonePrefs.ModelConfig llmCfg = prefs.getTextAnalyzerConfig();
        if (llmCfg.isReady()) {
            List<YuyiDb.TimelineEvent> events = extractEventsFromTranscript(llmCfg, ch, transcriptPrompt.toString());
            db.replaceChunkEvents(ch.chunkId, events);
        }
        db.updateChunkStatus(ch.chunkId, "done", "", fullText.toString());
    }

    private void processSingleChunk(YuyiDb.AudioChunk ch, boolean allowCloud) {
        File audioFile = new File(ch.filePath);
        if (!audioFile.exists() || audioFile.length() == 0) {
            db.updateChunkStatus(ch.chunkId, "error", "本地音频文件不存在", null);
            notifyUpdate(ch.dateKey);
            return;
        }

        // Optional silent chunk skip to save API tokens
        if (prefs.isSkipSilentChunks() && ch.speechSec <= 1 && ch.peakRms > 0 && ch.peakRms < 220.0) {
            db.updateChunkStatus(ch.chunkId, "silent", "纯静音片段，已自动跳过分析", "");
            notifyUpdate(ch.dateKey);
            return;
        }

        String mode = prefs.getAnalysisMode();
        boolean needsCloudAudio = PhonePrefs.ANALYSIS_MODE_MULTIMODAL.equals(mode) || !prefs.isLocalAsrSelected();
        if (needsCloudAudio && !allowCloud) {
            db.updateChunkStatus(ch.chunkId, "pending", "待手动分析（未开启自动云端总结）", null);
            notifyUpdate(ch.dateKey);
            return;
        }

        boolean wasAlreadyTranscribed = "transcribed".equals(ch.analysisStatus);
        db.updateChunkStatus(ch.chunkId, "processing", "", null);
        notifyUpdate(ch.dateKey);

        try {
            boolean shouldSummarize;
            if (PhonePrefs.ANALYSIS_MODE_MULTIMODAL.equals(mode)) {
                shouldSummarize = runMultimodalMode(ch, audioFile);
            } else {
                shouldSummarize = runAsrPlusLlmMode(ch, audioFile, allowCloud, wasAlreadyTranscribed);
            }
            if (allowCloud && shouldSummarize) {
                synthesizeDailyOverview(ch.dateKey);
            }
        } catch (Throwable e) {
            Log.e(TAG, "Chunk analysis failed: " + ch.chunkId + " -> " + e.getMessage(), e);
            db.updateChunkStatus(ch.chunkId, "error", e.getMessage(), null);
        }
        notifyUpdate(ch.dateKey);
    }

    // --- Mode 1: Built-in Offline ASR (or Cloud ASR) + Text LLM ---
    private boolean runAsrPlusLlmMode(
            YuyiDb.AudioChunk ch, File audioFile, boolean allowCloud, boolean reuseStoredSegments) throws Exception {
        StringBuilder transcriptPrompt = new StringBuilder();
        String fullText;

        if (reuseStoredSegments && !db.getSegmentsByChunk(ch.chunkId).isEmpty()) {
            List<YuyiDb.TranscriptSegment> stored = db.getSegmentsByChunk(ch.chunkId);
            StringBuilder ft = new StringBuilder();
            for (YuyiDb.TranscriptSegment ts : stored) {
                String spTag = (ts.speaker != null && !ts.speaker.isEmpty()) ? ("[" + ts.speaker + "] ") : "";
                transcriptPrompt.append("[").append(YuyiProtocol.hhmmss(ts.startMs))
                        .append(" +").append(ts.offsetSec).append("s] ")
                        .append(spTag).append(ts.text).append("\n");
                if (ft.length() > 0) ft.append("\n");
                ft.append(spTag).append(ts.text);
            }
            fullText = ft.toString();
        } else {
            ModelClient.AsrResult asr;
            if (prefs.isLocalAsrSelected()) {
                asr = LocalAsrEngine.transcribe(ctx, audioFile);
            } else {
                asr = ModelClient.transcribeAudio(prefs.getAsrConfig(), audioFile);
            }

            if (asr.fullText == null || meaningfulCharCount(asr.fullText) < 8) {
                db.updateChunkStatus(ch.chunkId, "silent", "仅零散语气词或无有效语音，已自动折叠", asr.fullText == null ? "" : asr.fullText);
                return false;
            }

            List<YuyiDb.TranscriptSegment> segs = new ArrayList<>();
            for (ModelClient.AsrSegment s : asr.segments) {
                YuyiDb.TranscriptSegment ts = new YuyiDb.TranscriptSegment();
                ts.chunkId = ch.chunkId;
                ts.dateKey = ch.dateKey;
                ts.offsetSec = Math.max(0, s.startSec);
                ts.startMs = ch.startMs + ts.offsetSec * 1000L;
                ts.endMs = ch.startMs + Math.max(ts.offsetSec + 1, s.endSec) * 1000L;
                ts.speaker = s.speaker == null ? "" : s.speaker;
                ts.text = s.text;
                segs.add(ts);
                String spTag = !ts.speaker.isEmpty() ? ("[" + ts.speaker + "] ") : "";
                transcriptPrompt.append("[").append(YuyiProtocol.hhmmss(ts.startMs))
                        .append(" +").append(ts.offsetSec).append("s] ")
                        .append(spTag).append(ts.text).append("\n");
            }
            db.replaceTranscriptSegments(ch.chunkId, segs);
            fullText = asr.fullText;
        }

        if (!allowCloud) {
            db.updateChunkStatus(ch.chunkId, "transcribed", "", fullText);
            return false;
        }

        PhonePrefs.ModelConfig llmCfg = prefs.getTextAnalyzerConfig();
        if (!llmCfg.isReady()) {
            db.updateChunkStatus(ch.chunkId, "transcribed", "已完成本地转写（未配置文本总结模型）", fullText);
            return false;
        }

        List<YuyiDb.TimelineEvent> events = extractEventsFromTranscript(llmCfg, ch, transcriptPrompt.toString());
        db.replaceChunkEvents(ch.chunkId, events);
        db.updateChunkStatus(ch.chunkId, "done", "", fullText);
        return true;
    }

    // --- Mode 2: Native Multimodal LLM direct audio upload ---
    private boolean runMultimodalMode(YuyiDb.AudioChunk ch, File audioFile) throws Exception {
        PhonePrefs.ModelConfig mmCfg = prefs.getMultimodalConfig();
        if (!mmCfg.isReady()) {
            throw new IllegalStateException("请先在「设置」中配置多模态音频模型与 API Key");
        }

        long durSec = Math.max(1L, ch.durationMs / 1000L);
        if (PhonePrefs.PROTO_OPENAI.equals(mmCfg.protocol) && durSec > 65L) {
            ModelClient.AsrResult asr = ModelClient.transcribeViaChatInputAudio(mmCfg, audioFile);
            if (asr.fullText == null || asr.fullText.trim().length() < 2) {
                db.updateChunkStatus(ch.chunkId, "silent", "多模态未检测到有效人声", "");
                return false;
            }
            List<YuyiDb.TranscriptSegment> segs = new ArrayList<>();
            StringBuilder transcriptPrompt = new StringBuilder();
            for (ModelClient.AsrSegment s : asr.segments) {
                YuyiDb.TranscriptSegment ts = new YuyiDb.TranscriptSegment();
                ts.chunkId = ch.chunkId;
                ts.dateKey = ch.dateKey;
                ts.offsetSec = Math.max(0, s.startSec);
                ts.startMs = ch.startMs + ts.offsetSec * 1000L;
                ts.endMs = ch.startMs + Math.max(ts.offsetSec + 1, s.endSec) * 1000L;
                ts.text = s.text;
                segs.add(ts);
                transcriptPrompt.append("[").append(YuyiProtocol.hhmmss(ts.startMs))
                        .append(" +").append(ts.offsetSec).append("s] ")
                        .append(ts.text).append("\n");
            }
            db.replaceTranscriptSegments(ch.chunkId, segs);
            List<YuyiDb.TimelineEvent> events = extractEventsFromTranscript(mmCfg, ch, transcriptPrompt.toString());
            db.replaceChunkEvents(ch.chunkId, events);
            db.updateChunkStatus(ch.chunkId, "done", "", asr.fullText);
            return true;
        }

        // Single-shot direct .m4a audio upload (Gemini any length, or Doubao <= 65s)
        String prompt = "这是一段佩戴手表录制的日常语音，开始时间 " +
                YuyiProtocol.dateKey(ch.startMs) + " " + YuyiProtocol.hhmmss(ch.startMs) +
                "，总时长约 " + durSec + " 秒。\n" +
                (!"[]".equals(ch.markersJson) ? ("用户重点打点时间戳: " + ch.markersJson + "\n") : "") +
                "请同时完成两件事并严格输出单个 JSON 对象（不要 markdown 代码块以外的多余文字）：\n" +
                "1. segments: 按时间顺序转写所有有效人声，含 start_sec、end_sec、text（若全段纯静音或无意义杂音则返回空数组并将 silent 设为 true）。\n" +
                "2. events: 总结这段时间用户做了什么，含 start_offset_sec、end_offset_sec、title、category(工作|会议|沟通|通勤|学习|生活|想法)、summary、key_points[]、todos[]。\n" +
                "JSON 格式：{\"silent\":false,\"segments\":[{\"start_sec\":0,\"end_sec\":15,\"text\":\"...\"}],\"events\":[{\"start_offset_sec\":0,\"end_offset_sec\":120,\"title\":\"...\",\"category\":\"工作\",\"summary\":\"...\",\"key_points\":[],\"todos\":[]}]}";

        String raw = ModelClient.analyzeAudioMultimodal(mmCfg, audioFile, prompt);
        JSONObject root = extractJsonObject(raw);
        if (root.optBoolean("silent", false)) {
            db.updateChunkStatus(ch.chunkId, "silent", "多模态判定为静音/无有效语音", "");
            return false;
        }

        List<YuyiDb.TranscriptSegment> segs = new ArrayList<>();
        StringBuilder fullText = new StringBuilder();
        JSONArray segArr = root.optJSONArray("segments");
        if (segArr != null) {
            for (int i = 0; i < segArr.length(); i++) {
                JSONObject s = segArr.getJSONObject(i);
                String t = s.optString("text", "").trim();
                if (t.isEmpty()) continue;
                YuyiDb.TranscriptSegment ts = new YuyiDb.TranscriptSegment();
                ts.chunkId = ch.chunkId;
                ts.dateKey = ch.dateKey;
                ts.offsetSec = Math.max(0, s.optInt("start_sec", 0));
                ts.startMs = ch.startMs + ts.offsetSec * 1000L;
                ts.endMs = ch.startMs + Math.max(ts.offsetSec + 1, s.optInt("end_sec", ts.offsetSec + 5)) * 1000L;
                ts.text = t;
                segs.add(ts);
                if (fullText.length() > 0) fullText.append("\n");
                fullText.append(t);
            }
        }
        db.replaceTranscriptSegments(ch.chunkId, segs);

        List<YuyiDb.TimelineEvent> events = parseEventsArray(root.optJSONArray("events"), ch);
        db.replaceChunkEvents(ch.chunkId, events);
        if (segs.isEmpty() && events.isEmpty()) {
            db.updateChunkStatus(ch.chunkId, "silent", "未提取到有效内容", "");
            return false;
        } else {
            db.updateChunkStatus(ch.chunkId, "done", "", fullText.toString());
            return true;
        }
    }

    private List<YuyiDb.TimelineEvent> extractEventsFromTranscript(
            PhonePrefs.ModelConfig llmCfg, YuyiDb.AudioChunk ch, String transcriptPrompt) throws Exception {
        String sys = "你是私人生活与工作记忆整理助手。请根据带时间戳与说话人标签的手表录音逐字稿，提取用户在这一时段做过的事情。\n" +
                "说话人说明：标签 [我] 代表佩戴手表的用户本人，[对方A/对方B] 等代表对话中的其他人；若未标说话人则结合语境判断。\n" +
                "总结事件时请清晰区分用户本人的言行与他人的发言；todos 仅提取属于 [我] 本人需要执行或承诺的待办事项（不要把别人自己的事算作用户待办）。\n" +
                "重要过滤规则：如果逐字稿里只有零散的语气词（如“嗯、啊、好”）、极短无意义杂音或完全无法构成一件具体事件，请直接输出 {\"events\":[]}，不要勉强生成“无实质内容/零散语音”之类的占位事件！\n" +
                "请严格输出合法的 JSON 对象（不要输出多余解释），格式如下：\n" +
                "{\"events\":[{\"start_offset_sec\":0,\"end_offset_sec\":300,\"title\":\"简短事件标题\",\"category\":\"工作|会议|沟通|通勤|学习|生活|想法\",\"summary\":\"2~3句清晰总结\",\"key_points\":[\"要点1\"],\"todos\":[\"待办事项(没有则空数组)\"]}]}";
        String user = "录音开始时间: " + YuyiProtocol.dateKey(ch.startMs) + " " + YuyiProtocol.hhmmss(ch.startMs) +
                "，总时长 " + (ch.durationMs / 1000) + " 秒。\n" +
                (!"[]".equals(ch.markersJson) ? ("用户重点标记时间点(JSON): " + ch.markersJson + "\n") : "") +
                "逐字稿：\n" + transcriptPrompt;

        String raw = ModelClient.completeText(llmCfg, sys, user, true);
        return parseEventsJson(raw, ch);
    }

    private void synthesizeDailyOverview(String dateKey) throws Exception {
        List<YuyiDb.TimelineEvent> events = db.getEventsByDate(dateKey);
        if (events.isEmpty()) return;

        JSONArray mergedTodos = new JSONArray();
        StringBuilder sb = new StringBuilder();
        for (YuyiDb.TimelineEvent e : events) {
            sb.append(YuyiProtocol.hhmm(e.startMs)).append("-").append(YuyiProtocol.hhmm(e.endMs))
                    .append(" [").append(e.category).append("] ").append(e.title)
                    .append("：").append(e.summary).append("\n");
            try {
                JSONArray td = new JSONArray(e.todosJson);
                for (int i = 0; i < td.length(); i++) {
                    String item = td.optString(i, "").trim();
                    if (!item.isEmpty()) mergedTodos.put(item);
                }
            } catch (Throwable ignored) {
            }
        }

        PhonePrefs.ModelConfig llmCfg = prefs.getTextAnalyzerConfig();
        if (!llmCfg.isReady()) {
            db.saveDailySummary(dateKey, "当日共整理出 " + events.size() + " 条时间线事件。", mergedTodos.toString());
            return;
        }

        String sys = "你是个人日程回顾助手。请根据用户今天按时间线整理的事件列表，生成一段 2~3 句精炼、温暖且高信息密度的「今日总览」，直接输出纯文本即可，不要标题。";
        String overview = ModelClient.completeText(llmCfg, sys, "日期: " + dateKey + "\n" + sb, true).trim();
        if (overview.isEmpty()) {
            overview = "当日共记录并整理 " + events.size() + " 件主要事项。";
        }
        db.saveDailySummary(dateKey, overview, mergedTodos.toString());
    }

    private List<YuyiDb.TimelineEvent> parseEventsJson(String raw, YuyiDb.AudioChunk ch) throws Exception {
        JSONObject obj = extractJsonObject(raw);
        return parseEventsArray(obj.optJSONArray("events"), ch);
    }

    private List<YuyiDb.TimelineEvent> parseEventsArray(JSONArray arr, YuyiDb.AudioChunk ch) {
        List<YuyiDb.TimelineEvent> list = new ArrayList<>();
        if (arr == null) return list;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject e = arr.optJSONObject(i);
            if (e == null) continue;
            String title = e.optString("title", "").trim();
            if (title.isEmpty()) continue;

            int sOff = Math.max(0, e.optInt("start_offset_sec", 0));
            int eOff = Math.max(sOff + 10, e.optInt("end_offset_sec", (int) Math.max(10, ch.durationMs / 1000)));
            YuyiDb.TimelineEvent ev = new YuyiDb.TimelineEvent();
            ev.dateKey = ch.dateKey;
            ev.startOffsetSec = sOff;
            ev.startMs = ch.startMs + sOff * 1000L;
            ev.endMs = Math.min(ch.endMs, ch.startMs + eOff * 1000L);
            if (ev.endMs <= ev.startMs) ev.endMs = ch.endMs;
            ev.title = title;
            ev.category = e.optString("category", "生活");
            ev.summary = e.optString("summary", "");
            JSONArray kp = e.optJSONArray("key_points");
            ev.keyPointsJson = kp != null ? kp.toString() : "[]";
            JSONArray td = e.optJSONArray("todos");
            ev.todosJson = td != null ? td.toString() : "[]";
            ev.chunkId = ch.chunkId;
            list.add(ev);
        }
        return list;
    }

    private JSONObject extractJsonObject(String raw) throws Exception {
        if (raw == null) return new JSONObject();
        String s = raw.trim();
        int first = s.indexOf('{');
        int last = s.lastIndexOf('}');
        if (first >= 0 && last > first) {
            return new JSONObject(s.substring(first, last + 1));
        }
        return new JSONObject();
    }

    public static int meaningfulCharCount(String raw) {
        if (raw == null || raw.isEmpty()) return 0;
        String s = raw.replaceAll("\\[(我|对方[A-Z]?|他人[A-Z]?)\\]", "");
        s = s.replaceAll("[\\s\\p{Punct}，。！？、；：…—~·“”‘’（）【】《》嗯啊哦呃噢哈唔哼咦唉哎呀吧呢吗啦嘛]", "");
        return s.length();
    }

    private void notifyUpdate(String dateKey) {
        Intent i = new Intent(BROADCAST_ANALYSIS_UPDATE);
        i.setPackage(ctx.getPackageName());
        i.putExtra("date_key", dateKey);
        i.putExtra("progress_only", false);
        ctx.sendBroadcast(i);
    }

    private void notifyProgressOnly() {
        Intent i = new Intent(BROADCAST_ANALYSIS_UPDATE);
        i.setPackage(ctx.getPackageName());
        i.putExtra("progress_only", true);
        ctx.sendBroadcast(i);
    }
}
