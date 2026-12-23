package com.yaling.yuyi.phone;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.util.Log;

import com.k2fsa.sherpa.onnx.OnlineStream;
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor;
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 100% On-Device Offline Speaker Voiceprint & Diarization Engine powered by
 * Sherpa-ONNX SpeakerEmbeddingExtractor + Alibaba 3D-Speaker Cam++ (zh-cn, ~27 MB).
 *
 * Key capabilities:
 * - Zero cloud cost, zero network required during inference, voiceprint vectors stored privately on device
 * - Dual enrollment:
 *     1) Direct phone mic recording (6-12s natural speech)
 *     2) Watch audio clip calibration (tap any sentence spoken by yourself in synced watch recordings
 *        to enroll pure watch-mic acoustics -> dramatic accuracy boost!)
 * - Multi-sample + centroid cosine scoring with adaptive short-utterance guard (avoids mislabeling "嗯/好")
 * - Within-chunk online clustering for unknown speakers ("对方A", "对方B", ...)
 * - 3-minute idle auto-release of native ONNX memory
 */
public final class SpeakerVoiceprintEngine {

    private static final String TAG = "YuyiVoiceprint";
    public static final String OWNER_NAME = "我";
    private static final String MODEL_SUBDIR = "asr_models/sensevoice";
    private static final String FILE_SPEAKER_MODEL = "3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx";
    private static final String FILE_VOICEPRINTS_DB = "yuyi_voiceprints_v1.json";

    private static final String[] MODEL_MIRRORS = new String[]{
            "https://hf-mirror.com/csukuangfj/speaker-embedding-models/resolve/main/",
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/"
    };

    private static final int SAMPLE_RATE = AudioDecoder.TARGET_SAMPLE_RATE; // 16000
    private static final int MAX_SAMPLES_PER_SPEAKER = 14;
    private static final int MIN_IDENTIFY_SAMPLES = (int) (0.70f * SAMPLE_RATE); // 0.70s
    private static final int MIN_CLUSTER_SAMPLES = (int) (1.00f * SAMPLE_RATE);  // 1.00s
    private static final int MIN_ENROLL_SPEECH_SAMPLES = (int) (0.90f * SAMPLE_RATE); // 0.90s active voice
    private static final long IDLE_RELEASE_MS = 3 * 60_000L;

    private static final Object LOCK = new Object();
    private static volatile SpeakerEmbeddingExtractor cachedExtractor;
    private static volatile String cachedModelPath;
    private static final AtomicInteger ACTIVE_CALLS = new AtomicInteger(0);
    private static final ScheduledExecutorService IDLE_SCHEDULER = Executors.newSingleThreadScheduledExecutor();
    private static volatile ScheduledFuture<?> pendingReleaseTask;

    public static final class VoiceSample {
        public final float[] vec;
        public final String source; // "phone_mic" | "watch_clip"
        public final long createdAt;

        public VoiceSample(float[] vec, String source, long createdAt) {
            this.vec = vec;
            this.source = source == null ? "phone_mic" : source;
            this.createdAt = createdAt;
        }
    }

    public static final class SpeakerProfile {
        public final String name;
        public final List<VoiceSample> samples = new ArrayList<>();
        public float[] centroid;
        public float[] watchCentroid;

        public SpeakerProfile(String name) {
            this.name = name;
        }

        public void recomputeCentroids() {
            centroid = computeCentroid(samples, null);
            watchCentroid = computeCentroid(samples, "watch_clip");
        }

        public float scoreAgainst(float[] emb) {
            if (emb == null || samples.isEmpty()) return -1f;
            float best = -1f;
            if (centroid != null) best = Math.max(best, dot(emb, centroid));
            if (watchCentroid != null) best = Math.max(best, dot(emb, watchCentroid) + 0.015f);
            for (VoiceSample s : samples) {
                float sc = dot(emb, s.vec);
                // Slightly discount individual sample vs centroid to suppress outlier noise
                best = Math.max(best, "watch_clip".equals(s.source) ? sc : (sc * 0.97f));
            }
            return best;
        }

        public int countBySource(String src) {
            int n = 0;
            for (VoiceSample s : samples) {
                if (src.equals(s.source)) n++;
            }
            return n;
        }
    }

    public static final class EnrollResult {
        public boolean ok;
        public int totalSamples;
        public int watchSamples;
        public float activeSpeechSec;
        public int dim;
        public float consistencyScore;
        public String message;
    }

    public interface DownloadCallback {
        void onProgress(int percent, String statusText);
        void onSuccess();
        void onError(String message);
    }

    private SpeakerVoiceprintEngine() {}

    // ==================== 1. Model Discovery & Lifecycle ====================

    public static File resolveModelFile(Context ctx) {
        Context app = ctx.getApplicationContext();
        File extBase = app.getExternalFilesDir(null);
        File[] candidates = new File[]{
                extBase != null ? new File(new File(extBase, MODEL_SUBDIR), FILE_SPEAKER_MODEL) : null,
                extBase != null ? new File(extBase, FILE_SPEAKER_MODEL) : null,
                new File(new File(app.getFilesDir(), MODEL_SUBDIR), FILE_SPEAKER_MODEL),
                new File(app.getFilesDir(), FILE_SPEAKER_MODEL)
        };
        for (File f : candidates) {
            if (isValidModelFile(f)) return f;
        }
        return extBase != null ? new File(extBase, FILE_SPEAKER_MODEL) : new File(app.getFilesDir(), FILE_SPEAKER_MODEL);
    }

    private static boolean isValidModelFile(File f) {
        return f != null && f.isFile() && f.length() > 15_000_000L;
    }

    public static boolean isModelReady(Context ctx) {
        return isValidModelFile(resolveModelFile(ctx));
    }

    public static String getStatusSummary(Context ctx) {
        File mf = resolveModelFile(ctx);
        if (!isValidModelFile(mf)) {
            return "声纹模型待下载 (~27 MB，阿里 3D-Speaker 中文声纹)";
        }
        long mb = mf.length() / (1024L * 1024L);
        SpeakerProfile owner = loadProfiles(ctx).get(OWNER_NAME);
        if (owner == null || owner.samples.isEmpty()) {
            return "模型已就绪 (" + mb + " MB) · 尚未录入「我」的声纹";
        }
        int total = owner.samples.size();
        int watchN = owner.countBySource("watch_clip");
        if (watchN > 0) {
            return "已启用 · 「我」已录 " + total + " 条样本（含 " + watchN + " 条手表原声校准）";
        }
        return "已启用 · 「我」已录 " + total + " 条手机样本（建议再点手表原声校准 1~2 句）";
    }

    private static SpeakerEmbeddingExtractor getOrLoadExtractor(Context ctx) throws Exception {
        File mf = resolveModelFile(ctx);
        if (!isValidModelFile(mf)) {
            throw new IllegalStateException("离线中文声纹模型尚未下载，请在设置中点击下载 (~27 MB)");
        }
        synchronized (LOCK) {
            String path = mf.getAbsolutePath();
            if (cachedExtractor != null && path.equals(cachedModelPath)) {
                return cachedExtractor;
            }
            releaseLocked();
            long t0 = System.currentTimeMillis();
            SpeakerEmbeddingExtractorConfig cfg = new SpeakerEmbeddingExtractorConfig(path, 2, false, "cpu");
            SpeakerEmbeddingExtractor ex = new SpeakerEmbeddingExtractor(null, cfg);
            cachedExtractor = ex;
            cachedModelPath = path;
            Log.i(TAG, "3D-Speaker Cam++ loaded in " + (System.currentTimeMillis() - t0)
                    + "ms, dim=" + ex.dim() + " from " + path);
            return ex;
        }
    }

    public static void release() {
        synchronized (LOCK) {
            cancelIdleReleaseLocked();
            releaseLocked();
        }
    }

    private static void cancelIdleReleaseLocked() {
        if (pendingReleaseTask != null) {
            pendingReleaseTask.cancel(false);
            pendingReleaseTask = null;
        }
    }

    private static void scheduleIdleRelease() {
        synchronized (LOCK) {
            cancelIdleReleaseLocked();
            pendingReleaseTask = IDLE_SCHEDULER.schedule(() -> {
                synchronized (LOCK) {
                    if (ACTIVE_CALLS.get() == 0 && cachedExtractor != null) {
                        Log.i(TAG, "Auto-releasing idle 3D-Speaker extractor");
                        releaseLocked();
                    }
                }
            }, IDLE_RELEASE_MS, TimeUnit.MILLISECONDS);
        }
    }

    private static void releaseLocked() {
        if (cachedExtractor != null) {
            try {
                cachedExtractor.release();
            } catch (Throwable ignored) {}
            cachedExtractor = null;
            cachedModelPath = null;
        }
    }

    public static String selfTest(Context ctx) throws Exception {
        ACTIVE_CALLS.incrementAndGet();
        try {
            long t0 = System.currentTimeMillis();
            SpeakerEmbeddingExtractor ex = getOrLoadExtractor(ctx);
            float[] dummy = new float[SAMPLE_RATE];
            for (int i = 0; i < dummy.length; i++) {
                dummy[i] = (float) (0.05 * Math.sin(2.0 * Math.PI * 220.0 * i / SAMPLE_RATE));
            }
            float[] emb = computeNormalizedLocked(ex, dummy);
            long dt = System.currentTimeMillis() - t0;
            return "3D-Speaker 中文声纹引擎正常 (dim=" + (emb != null ? emb.length : ex.dim()) + ", " + dt + " ms)";
        } finally {
            ACTIVE_CALLS.decrementAndGet();
            scheduleIdleRelease();
        }
    }

    // ==================== 2. Embedding Extraction & Enrollment ====================

    public static float[] extractEmbedding(Context ctx, float[] pcm16k) throws Exception {
        if (pcm16k == null || pcm16k.length < MIN_IDENTIFY_SAMPLES) return null;
        ACTIVE_CALLS.incrementAndGet();
        try {
            SpeakerEmbeddingExtractor ex = getOrLoadExtractor(ctx);
            // Cap single clip to 15s for fast, clean voiceprint extraction
            float[] input = pcm16k.length > SAMPLE_RATE * 15
                    ? Arrays.copyOfRange(pcm16k, 0, SAMPLE_RATE * 15)
                    : pcm16k;
            return computeNormalizedLocked(ex, input);
        } finally {
            ACTIVE_CALLS.decrementAndGet();
            scheduleIdleRelease();
        }
    }

    private static float[] computeNormalizedLocked(SpeakerEmbeddingExtractor ex, float[] pcm16k) {
        synchronized (LOCK) {
            OnlineStream st = ex.createStream();
            try {
                st.acceptWaveform(pcm16k, SAMPLE_RATE);
                st.inputFinished();
                if (!ex.isReady(st)) return null;
                float[] raw = ex.compute(st);
                return normalizeL2(raw);
            } finally {
                st.release();
            }
        }
    }

    /**
     * Enrolls a speaker sample from raw 16kHz mono float PCM (trims leading/trailing silence automatically).
     */
    public static EnrollResult enrollFromPcm(Context ctx, String speakerName, float[] pcm16k, String source) throws Exception {
        EnrollResult res = new EnrollResult();
        if (pcm16k == null || pcm16k.length < MIN_ENROLL_SPEECH_SAMPLES) {
            res.ok = false;
            res.message = "音频太短，请说满至少 2 秒清晰语音";
            return res;
        }
        float[] speech = stripSilenceFrames(pcm16k);
        float activeSec = speech.length / (float) SAMPLE_RATE;
        res.activeSpeechSec = activeSec;
        if (speech.length < MIN_ENROLL_SPEECH_SAMPLES) {
            res.ok = false;
            res.message = "有效人声不足（仅检测到 " + String.format(Locale.US, "%.1f", activeSec) + " 秒），请稍微靠近麦克风重试";
            return res;
        }

        float[] emb = extractEmbedding(ctx, speech);
        if (emb == null || emb.length == 0) {
            res.ok = false;
            res.message = "声纹特征提取失败，请检查模型文件";
            return res;
        }

        Map<String, SpeakerProfile> profiles = loadProfiles(ctx);
        SpeakerProfile profile = profiles.get(speakerName);
        if (profile == null) {
            profile = new SpeakerProfile(speakerName);
            profiles.put(speakerName, profile);
        }
        float consistency = profile.centroid != null ? dot(emb, profile.centroid) : 1.0f;
        profile.samples.add(new VoiceSample(emb, source, System.currentTimeMillis()));
        trimOldSamples(profile);
        profile.recomputeCentroids();
        saveProfiles(ctx, profiles);

        res.ok = true;
        res.totalSamples = profile.samples.size();
        res.watchSamples = profile.countBySource("watch_clip");
        res.dim = emb.length;
        res.consistencyScore = consistency;
        res.message = String.format(Locale.US,
                "已录入「%s」声纹（有效人声 %.1fs · 共 %d 条样本）",
                speakerName, activeSec, res.totalSamples);
        Log.i(TAG, "Enrolled " + speakerName + " src=" + source + " speech=" + activeSec
                + "s samples=" + res.totalSamples + " consistency=" + consistency);
        return res;
    }

    /**
     * Calibrates speaker voiceprint directly from an existing synced watch .m4a recording segment!
     * Uses exact watch microphone acoustics for maximum recognition accuracy.
     */
    public static EnrollResult enrollFromAudioFileSegment(
            Context ctx, String speakerName, File audioFile, int startSec, int endSec) throws Exception {
        EnrollResult res = new EnrollResult();
        if (audioFile == null || !audioFile.exists()) {
            res.ok = false;
            res.message = "原声录音文件不存在";
            return res;
        }
        float[] fullPcm = AudioDecoder.decodeToMono16k(audioFile);
        if (fullPcm.length < MIN_ENROLL_SPEECH_SAMPLES) {
            res.ok = false;
            res.message = "录音文件过短，无法提取声纹";
            return res;
        }
        int sIdx = Math.max(0, (int) ((startSec - 0.15f) * SAMPLE_RATE));
        int eSec = Math.max(startSec + 2, endSec);
        int eIdx = Math.min(fullPcm.length, (int) ((eSec + 0.25f) * SAMPLE_RATE));
        if (eIdx - sIdx < MIN_ENROLL_SPEECH_SAMPLES) {
            eIdx = Math.min(fullPcm.length, sIdx + SAMPLE_RATE * 3);
        }
        if (eIdx - sIdx < MIN_ENROLL_SPEECH_SAMPLES) {
            res.ok = false;
            res.message = "该句录音太短（不足 1 秒），请选一句稍长的话校准";
            return res;
        }
        float[] slice = Arrays.copyOfRange(fullPcm, sIdx, eIdx);
        return enrollFromPcm(ctx, speakerName, slice, "watch_clip");
    }

    // ==================== 3. Per-Chunk Session Speaker Identifier ====================

    public static final class SessionIdentifier {
        private final Map<String, SpeakerProfile> knownProfiles;
        private final float threshold;
        private final List<float[]> unknownCentroids = new ArrayList<>();
        private final List<Integer> unknownCounts = new ArrayList<>();
        private final String[] unknownNames = {"对方A", "对方B", "对方C", "对方D", "对方E", "对方F"};
        private String lastKnownSpeaker = "";
        private int lastEndSec = -999;

        public SessionIdentifier(Context ctx) {
            this.knownProfiles = loadProfiles(ctx);
            this.threshold = new PhonePrefs(ctx).getSpeakerThreshold();
        }

        public boolean hasAnyKnownProfiles() {
            for (SpeakerProfile p : knownProfiles.values()) {
                if (!p.samples.isEmpty()) return true;
            }
            return false;
        }

        public String identify(Context ctx, float[] utterancePcm, int startSec, int endSec) {
            if (utterancePcm == null || utterancePcm.length < MIN_IDENTIFY_SAMPLES) {
                // Very short utterance (<0.7s, e.g. "嗯/好的"): don't blindly guess across speakers;
                // inherit previous speaker only if seamlessly contiguous (< 1.2s gap)
                if (!lastKnownSpeaker.isEmpty() && (startSec - lastEndSec) <= 1 && (startSec - lastEndSec) >= 0) {
                    lastEndSec = endSec;
                    return lastKnownSpeaker;
                }
                return "";
            }

            try {
                float[] emb = extractEmbedding(ctx, utterancePcm);
                if (emb == null) return "";

                // 1. Score against all enrolled voiceprints (primarily "我")
                String bestName = null;
                float bestScore = -1f;
                for (SpeakerProfile p : knownProfiles.values()) {
                    float sc = p.scoreAgainst(emb);
                    if (sc > bestScore) {
                        bestScore = sc;
                        bestName = p.name;
                    }
                }

                // Slightly relax threshold for very long clear sentences (>3s)
                float effectiveThresh = utterancePcm.length >= SAMPLE_RATE * 3 ? (threshold - 0.02f) : threshold;
                if (bestName != null && bestScore >= effectiveThresh) {
                    lastKnownSpeaker = bestName;
                    lastEndSec = endSec;
                    return bestName;
                }

                // 2. Unknown speaker -> lightweight online clustering within this chunk ("对方A", "对方B"...)
                if (utterancePcm.length < MIN_CLUSTER_SAMPLES) {
                    return "";
                }
                int bestCluster = -1;
                float bestClusterScore = -1f;
                for (int i = 0; i < unknownCentroids.size(); i++) {
                    float sc = dot(emb, unknownCentroids.get(i));
                    if (sc > bestClusterScore) {
                        bestClusterScore = sc;
                        bestCluster = i;
                    }
                }

                String assigned;
                if (bestCluster >= 0 && bestClusterScore >= 0.46f) {
                    // Online centroid update
                    int cnt = unknownCounts.get(bestCluster);
                    float[] c = unknownCentroids.get(bestCluster);
                    float[] updated = new float[c.length];
                    for (int k = 0; k < c.length; k++) {
                        updated[k] = c[k] * cnt + emb[k];
                    }
                    unknownCentroids.set(bestCluster, normalizeL2(updated));
                    unknownCounts.set(bestCluster, cnt + 1);
                    assigned = unknownNames[bestCluster];
                } else if (unknownCentroids.size() < unknownNames.length) {
                    int idx = unknownCentroids.size();
                    unknownCentroids.add(emb);
                    unknownCounts.add(1);
                    assigned = unknownNames[idx];
                } else {
                    assigned = bestCluster >= 0 ? unknownNames[bestCluster] : "对方";
                }
                lastKnownSpeaker = assigned;
                lastEndSec = endSec;
                return assigned;
            } catch (Throwable e) {
                Log.w(TAG, "identify speaker warn: " + e.getMessage());
                return "";
            }
        }
    }

    /**
     * Fast offline speaker relabeling for an already-transcribed chunk (~0.3-1s, no ASR re-run needed!).
     * Returns number of segments labeled as OWNER_NAME ("我").
     */
    public static int relabelChunkSpeakers(Context ctx, YuyiDb.AudioChunk chunk, YuyiDb db) throws Exception {
        if (chunk == null || !isModelReady(ctx)) return 0;
        File audioFile = new File(chunk.filePath);
        if (!audioFile.exists() || audioFile.length() == 0) return 0;

        List<YuyiDb.TranscriptSegment> segs = db.getSegmentsByChunk(chunk.chunkId);
        if (segs.isEmpty()) return 0;

        float[] fullPcm = AudioDecoder.decodeToMono16k(audioFile);
        if (fullPcm.length < MIN_IDENTIFY_SAMPLES) return 0;

        SessionIdentifier id = new SessionIdentifier(ctx);
        int ownerCount = 0;
        for (YuyiDb.TranscriptSegment s : segs) {
            int sSec = Math.max(0, s.offsetSec);
            int durSec = Math.max(1, (int) Math.round((s.endMs - s.startMs) / 1000.0));
            int eSec = sSec + durSec;
            int sIdx = Math.min(fullPcm.length, sSec * SAMPLE_RATE);
            int eIdx = Math.min(fullPcm.length, eSec * SAMPLE_RATE);
            if (eIdx - sIdx < MIN_IDENTIFY_SAMPLES) {
                db.updateSegmentSpeaker(s.id, "");
                continue;
            }
            float[] slice = Arrays.copyOfRange(fullPcm, sIdx, eIdx);
            String spk = id.identify(ctx, slice, sSec, eSec);
            db.updateSegmentSpeaker(s.id, spk);
            if (OWNER_NAME.equals(spk)) ownerCount++;
        }
        return ownerCount;
    }

    // ==================== 4. Profile Persistence (Private App Storage) ====================

    public static boolean hasOwnerVoiceprint(Context ctx) {
        SpeakerProfile p = loadProfiles(ctx).get(OWNER_NAME);
        return p != null && !p.samples.isEmpty();
    }

    public static int getOwnerSampleCount(Context ctx) {
        SpeakerProfile p = loadProfiles(ctx).get(OWNER_NAME);
        return p != null ? p.samples.size() : 0;
    }

    public static synchronized void clearSpeaker(Context ctx, String name) {
        Map<String, SpeakerProfile> map = loadProfiles(ctx);
        map.remove(name);
        saveProfiles(ctx, map);
    }

    public static synchronized Map<String, SpeakerProfile> loadProfiles(Context ctx) {
        Map<String, SpeakerProfile> out = new LinkedHashMap<>();
        File f = new File(ctx.getApplicationContext().getFilesDir(), FILE_VOICEPRINTS_DB);
        if (!f.exists() || f.length() == 0) return out;
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.min(f.length(), 2 * 1024 * 1024)];
            int n = fis.read(buf);
            if (n <= 0) return out;
            JSONObject root = new JSONObject(new String(buf, 0, n, StandardCharsets.UTF_8));
            JSONArray spks = root.optJSONArray("speakers");
            if (spks == null) return out;
            for (int i = 0; i < spks.length(); i++) {
                JSONObject o = spks.optJSONObject(i);
                if (o == null) continue;
                String name = o.optString("name", "").trim();
                if (name.isEmpty()) continue;
                SpeakerProfile p = new SpeakerProfile(name);
                JSONArray arr = o.optJSONArray("samples");
                if (arr != null) {
                    for (int j = 0; j < arr.length(); j++) {
                        JSONObject so = arr.optJSONObject(j);
                        if (so == null) continue;
                        JSONArray va = so.optJSONArray("vec");
                        if (va == null || va.length() == 0) continue;
                        float[] v = new float[va.length()];
                        for (int k = 0; k < va.length(); k++) v[k] = (float) va.optDouble(k, 0.0);
                        p.samples.add(new VoiceSample(normalizeL2(v), so.optString("src", "phone_mic"), so.optLong("ts", 0L)));
                    }
                }
                if (!p.samples.isEmpty()) {
                    p.recomputeCentroids();
                    out.put(name, p);
                }
            }
        } catch (Throwable e) {
            Log.w(TAG, "loadProfiles warn: " + e.getMessage());
        }
        return out;
    }

    private static synchronized void saveProfiles(Context ctx, Map<String, SpeakerProfile> map) {
        File f = new File(ctx.getApplicationContext().getFilesDir(), FILE_VOICEPRINTS_DB);
        File tmp = new File(ctx.getApplicationContext().getFilesDir(), FILE_VOICEPRINTS_DB + ".tmp");
        try {
            JSONArray spks = new JSONArray();
            for (SpeakerProfile p : map.values()) {
                if (p.samples.isEmpty()) continue;
                JSONObject o = new JSONObject();
                o.put("name", p.name);
                JSONArray arr = new JSONArray();
                for (VoiceSample s : p.samples) {
                    JSONObject so = new JSONObject();
                    so.put("src", s.source);
                    so.put("ts", s.createdAt);
                    JSONArray va = new JSONArray();
                    for (float v : s.vec) va.put(Math.round(v * 100000.0) / 100000.0);
                    so.put("vec", va);
                    arr.put(so);
                }
                o.put("samples", arr);
                spks.put(o);
            }
            JSONObject root = new JSONObject();
            root.put("version", 1);
            root.put("speakers", spks);
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(root.toString().getBytes(StandardCharsets.UTF_8));
                fos.flush();
            }
            if (f.exists()) f.delete();
            tmp.renameTo(f);
        } catch (Throwable e) {
            Log.e(TAG, "saveProfiles failed: " + e.getMessage());
        }
    }

    private static void trimOldSamples(SpeakerProfile p) {
        while (p.samples.size() > MAX_SAMPLES_PER_SPEAKER) {
            // Prefer keeping watch_clip samples when pruning oldest
            int removeIdx = 0;
            for (int i = 0; i < p.samples.size(); i++) {
                if (!"watch_clip".equals(p.samples.get(i).source)) {
                    removeIdx = i;
                    break;
                }
            }
            p.samples.remove(removeIdx);
        }
    }

    // ==================== 5. Phone Mic Enrollment Recorder ====================

    public static final class PhoneMicCapture {
        public interface Listener {
            void onLevel(float level01, float elapsedSec);
            void onFinished(float[] pcm16k);
            void onError(String msg);
        }

        private volatile boolean recording = false;
        private Thread thread;

        public void start(int maxSeconds, Listener listener) {
            if (recording) return;
            recording = true;
            thread = new Thread(() -> {
                AudioRecord ar = null;
                try {
                    int minBuf = AudioRecord.getMinBufferSize(
                            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                    int bufSize = Math.max(minBuf * 2, SAMPLE_RATE * 2);
                    ar = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,
                            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize);
                    if (ar.getState() != AudioRecord.STATE_INITIALIZED) {
                        ar.release();
                        ar = new AudioRecord(MediaRecorder.AudioSource.MIC,
                                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize);
                    }
                    if (ar.getState() != AudioRecord.STATE_INITIALIZED) {
                        throw new IllegalStateException("无法启动手机麦克风，请检查录音权限");
                    }
                    ar.startRecording();
                    int maxSamples = Math.max(4, maxSeconds) * SAMPLE_RATE;
                    float[] all = new float[maxSamples];
                    int filled = 0;
                    short[] block = new short[1600]; // 100ms
                    while (recording && filled < maxSamples) {
                        int n = ar.read(block, 0, Math.min(block.length, maxSamples - filled));
                        if (n <= 0) break;
                        double sumSq = 0;
                        for (int i = 0; i < n; i++) {
                            float f = block[i] / 32768f;
                            all[filled + i] = f;
                            sumSq += f * f;
                        }
                        filled += n;
                        float rms = (float) Math.sqrt(sumSq / n);
                        float lvl = (float) Math.min(1.0, Math.sqrt(rms / 0.18));
                        if (listener != null) listener.onLevel(lvl, filled / (float) SAMPLE_RATE);
                    }
                    float[] result = Arrays.copyOf(all, filled);
                    if (listener != null) listener.onFinished(result);
                } catch (Throwable e) {
                    if (listener != null) listener.onError(e.getMessage() != null ? e.getMessage() : "录音失败");
                } finally {
                    recording = false;
                    if (ar != null) {
                        try { ar.stop(); } catch (Throwable ignored) {}
                        try { ar.release(); } catch (Throwable ignored) {}
                    }
                }
            }, "YuyiVoiceEnrollMic");
            thread.start();
        }

        public void stop() {
            recording = false;
        }
    }

    // ==================== 6. Model Downloader (HF-Mirror + GitHub fallback) ====================

    public static void downloadModel(Context ctx, AtomicBoolean cancelled, DownloadCallback cb) {
        new Thread(() -> {
            try {
                File target = resolveModelFile(ctx);
                File dir = target.getParentFile();
                if (dir != null && !dir.exists() && !dir.mkdirs()) {
                    cb.onError("无法创建声纹模型目录");
                    return;
                }
                Exception lastErr = null;
                boolean ok = false;
                for (String base : MODEL_MIRRORS) {
                    try {
                        downloadFile(base + FILE_SPEAKER_MODEL, target, cancelled, cb);
                        ok = true;
                        break;
                    } catch (Exception e) {
                        if (cancelled != null && cancelled.get()) throw e;
                        lastErr = e;
                        Log.w(TAG, "Speaker mirror failed (" + base + "): " + e.getMessage());
                    }
                }
                if (!ok) {
                    throw lastErr != null ? lastErr : new IllegalStateException("所有声纹模型镜像均不可用");
                }
                cb.onProgress(99, "正在校验 3D-Speaker 中文声纹引擎…");
                selfTest(ctx);
                cb.onProgress(100, "中文声纹模型已就绪");
                cb.onSuccess();
            } catch (Throwable e) {
                cb.onError("声纹模型下载失败：" + e.getMessage());
            }
        }, "YuyiSpeakerModelDl").start();
    }

    private static void downloadFile(String urlStr, File target, AtomicBoolean cancelled, DownloadCallback cb) throws Exception {
        File part = new File(target.getParentFile(), target.getName() + ".part");
        long existing = part.exists() ? part.length() : 0L;
        HttpURLConnection conn = openWithRedirects(urlStr, existing);
        try {
            int code = conn.getResponseCode();
            boolean append = (code == 206 && existing > 0);
            if (code != 200 && code != 206) throw new IllegalStateException("HTTP " + code);
            if (!append) existing = 0L;
            long clen = conn.getContentLengthLong();
            long total = clen > 0 ? existing + clen : -1L;
            try (InputStream is = conn.getInputStream();
                 FileOutputStream fos = new FileOutputStream(part, append)) {
                byte[] buf = new byte[32768];
                long got = existing;
                long lastUi = 0L;
                int n;
                while ((n = is.read(buf)) > 0) {
                    if (cancelled != null && cancelled.get()) throw new IllegalStateException("已取消下载");
                    fos.write(buf, 0, n);
                    got += n;
                    long now = System.currentTimeMillis();
                    if (now - lastUi >= 250L) {
                        lastUi = now;
                        int pct = total > 0 ? (int) Math.min(98L, (got * 98L) / total) : 10;
                        String msg = total > 0
                                ? String.format(Locale.US, "下载中文声纹模型 %.1f / %.1f MB (%d%%)", got / 1048576.0, total / 1048576.0, pct)
                                : String.format(Locale.US, "下载中文声纹模型 %.1f MB…", got / 1048576.0);
                        cb.onProgress(pct, msg);
                    }
                }
                fos.flush();
            }
        } finally {
            conn.disconnect();
        }
        if (target.exists()) target.delete();
        if (!part.renameTo(target)) throw new IllegalStateException("保存声纹模型失败");
    }

    private static HttpURLConnection openWithRedirects(String urlStr, long rangeStart) throws Exception {
        String cur = urlStr;
        for (int hops = 0; hops < 6; hops++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(cur).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setRequestProperty("User-Agent", "YuyiPhone/2.3");
            if (rangeStart > 0) conn.setRequestProperty("Range", "bytes=" + rangeStart + "-");
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) throw new IllegalStateException("空重定向");
                cur = new URL(new URL(cur), loc).toString();
                continue;
            }
            return conn;
        }
        throw new IllegalStateException("重定向次数过多");
    }

    // ==================== 7. Signal & Vector Helpers ====================

    private static float[] stripSilenceFrames(float[] pcm) {
        int win = 320; // 20ms
        int frames = pcm.length / win;
        if (frames <= 2) return pcm;
        float[] rmsArr = new float[frames];
        float maxRms = 0f;
        for (int i = 0; i < frames; i++) {
            float r = AudioDecoder.computeRms(pcm, i * win, win);
            rmsArr[i] = r;
            if (r > maxRms) maxRms = r;
        }
        if (maxRms < 0.004f) return new float[0];
        float thresh = Math.max(0.005f, maxRms * 0.12f);
        boolean[] keep = new boolean[frames];
        for (int i = 0; i < frames; i++) {
            if (rmsArr[i] >= thresh) {
                for (int pad = Math.max(0, i - 3); pad <= Math.min(frames - 1, i + 4); pad++) {
                    keep[pad] = true;
                }
            }
        }
        int keptFrames = 0;
        for (boolean k : keep) if (k) keptFrames++;
        if (keptFrames == 0) return new float[0];
        float[] out = new float[keptFrames * win];
        int dst = 0;
        for (int i = 0; i < frames; i++) {
            if (keep[i]) {
                System.arraycopy(pcm, i * win, out, dst, win);
                dst += win;
            }
        }
        return out;
    }

    private static float[] computeCentroid(List<VoiceSample> list, String filterSource) {
        if (list == null || list.isEmpty()) return null;
        int dim = 0;
        int count = 0;
        for (VoiceSample s : list) {
            if (filterSource != null && !filterSource.equals(s.source)) continue;
            if (s.vec != null && s.vec.length > 0) {
                dim = s.vec.length;
                count++;
            }
        }
        if (count == 0 || dim == 0) return null;
        float[] sum = new float[dim];
        for (VoiceSample s : list) {
            if (filterSource != null && !filterSource.equals(s.source)) continue;
            if (s.vec == null || s.vec.length != dim) continue;
            for (int i = 0; i < dim; i++) sum[i] += s.vec[i];
        }
        return normalizeL2(sum);
    }

    private static float[] normalizeL2(float[] v) {
        if (v == null || v.length == 0) return v;
        double sum = 0.0;
        for (float x : v) sum += (double) x * x;
        double norm = Math.sqrt(sum);
        if (norm < 1e-9) return v;
        float[] out = new float[v.length];
        for (int i = 0; i < v.length; i++) out[i] = (float) (v[i] / norm);
        return out;
    }

    private static float dot(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length) return -1f;
        double sum = 0.0;
        for (int i = 0; i < a.length; i++) sum += (double) a[i] * b[i];
        return (float) sum;
    }
}
