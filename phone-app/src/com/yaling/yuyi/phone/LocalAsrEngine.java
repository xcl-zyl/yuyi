package com.yaling.yuyi.phone;

import android.content.Context;
import android.util.Log;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.OfflineModelConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizer;
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizerResult;
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig;
import com.k2fsa.sherpa.onnx.OfflineStream;
import com.k2fsa.sherpa.onnx.SileroVadModelConfig;
import com.k2fsa.sherpa.onnx.SpeechSegment;
import com.k2fsa.sherpa.onnx.Vad;
import com.k2fsa.sherpa.onnx.VadModelConfig;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 100% On-Device Offline ASR Engine powered by Sherpa-ONNX + SenseVoice-Small (int8) + Silero VAD.
 * - Zero API key, zero network traffic, zero token cost during transcription.
 * - Supports Chinese / English / Cantonese / Japanese / Korean mixed speech with auto punctuation & ITN.
 * - Automatically extracts bundled Silero VAD (208KB) from res/raw; locates preinstalled or downloaded
 *   SenseVoice model files in external/internal app filesDir.
 */
public final class LocalAsrEngine {

    private static final String TAG = "YuyiLocalAsr";
    private static final String MODEL_SUBDIR = "asr_models/sensevoice";
    private static final String FILE_MODEL = "model.int8.onnx";
    private static final String FILE_TOKENS = "tokens.txt";
    private static final String FILE_VAD = "silero_vad.int8.onnx";

    // China-friendly mirror first (HF-Mirror), with direct HuggingFace fallback
    private static final String[] MODEL_MIRRORS = new String[]{
            "https://hf-mirror.com/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09/resolve/main/",
            "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09/resolve/main/"
    };

    private static final Object LOCK = new Object();
    private static volatile OfflineRecognizer cachedRecognizer;
    private static volatile String cachedModelDirPath;
    private static final long IDLE_RELEASE_MS = 3 * 60_000L;
    private static final AtomicInteger ACTIVE_CALLS = new AtomicInteger(0);
    private static final ScheduledExecutorService IDLE_SCHEDULER = Executors.newSingleThreadScheduledExecutor();
    private static volatile ScheduledFuture<?> pendingReleaseTask;

    public interface DownloadCallback {
        void onProgress(int percent, String statusText);
        void onSuccess();
        void onError(String message);
    }

    private LocalAsrEngine() {}

    /**
     * Resolves existing model directory (checks external app filesDir first for zero-wait preinstall,
     * then internal filesDir). If neither has model.int8.onnx yet, returns external filesDir as target.
     */
    public static File resolveModelDir(Context ctx) {
        Context app = ctx.getApplicationContext();
        File extBase = app.getExternalFilesDir(null);
        File extDir = extBase != null ? new File(extBase, MODEL_SUBDIR) : null;
        File intDir = new File(app.getFilesDir(), MODEL_SUBDIR);

        if (extDir != null && hasCoreFiles(extDir)) return extDir;
        if (extBase != null && hasCoreFiles(extBase)) return extBase;
        if (hasCoreFiles(intDir)) return intDir;
        return intDir;
    }

    private static boolean hasCoreFiles(File dir) {
        if (dir == null || !dir.isDirectory()) return false;
        File m = new File(dir, FILE_MODEL);
        File t = new File(dir, FILE_TOKENS);
        return m.isFile() && m.length() > 50_000_000L && t.isFile() && t.length() > 10_000L;
    }

    public static boolean isModelReady(Context ctx) {
        return hasCoreFiles(resolveModelDir(ctx));
    }

    public static String getStatusSummary(Context ctx) {
        File dir = resolveModelDir(ctx);
        if (hasCoreFiles(dir)) {
            long mb = new File(dir, FILE_MODEL).length() / (1024L * 1024L);
            return "已就绪 · SenseVoice 本地离线引擎 (" + mb + " MB · 免配零费用)";
        }
        return "待下载 · 首次需拉取离线语音包 (~226 MB，之后永久断网可用)";
    }

    private static File ensureVadFile(Context ctx, File dir) throws Exception {
        if (!dir.exists()) dir.mkdirs();
        File vad = new File(dir, FILE_VAD);
        if (vad.isFile() && vad.length() > 100_000L) {
            return vad;
        }
        File tmp = new File(dir, FILE_VAD + ".tmp");
        try (InputStream is = ctx.getResources().openRawResource(R.raw.silero_vad_int8);
             FileOutputStream fos = new FileOutputStream(tmp)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = is.read(buf)) > 0) {
                fos.write(buf, 0, n);
            }
            fos.flush();
        }
        if (vad.exists()) vad.delete();
        if (!tmp.renameTo(vad)) {
            throw new IllegalStateException("无法释放内置 Silero VAD 模型");
        }
        return vad;
    }

    private static OfflineRecognizer getOrLoadRecognizer(Context ctx) throws Exception {
        File dir = resolveModelDir(ctx);
        if (!hasCoreFiles(dir)) {
            throw new IllegalStateException("手机内置离线语音模型尚未准备完成，请前往「设置」点击下载离线模型包");
        }
        synchronized (LOCK) {
            String path = dir.getAbsolutePath();
            if (cachedRecognizer != null && path.equals(cachedModelDirPath)) {
                return cachedRecognizer;
            }
            releaseCachedLocked();

            long t0 = System.currentTimeMillis();
            OfflineSenseVoiceModelConfig sv = new OfflineSenseVoiceModelConfig();
            sv.setModel(new File(dir, FILE_MODEL).getAbsolutePath());
            sv.setLanguage("auto");
            sv.setUseInverseTextNormalization(true);

            OfflineModelConfig mc = new OfflineModelConfig();
            mc.setSenseVoice(sv);
            mc.setTokens(new File(dir, FILE_TOKENS).getAbsolutePath());
            mc.setNumThreads(4);
            mc.setProvider("cpu");
            mc.setDebug(false);

            FeatureConfig fc = new FeatureConfig();
            fc.setSampleRate(AudioDecoder.TARGET_SAMPLE_RATE);
            fc.setFeatureDim(80);

            OfflineRecognizerConfig cfg = new OfflineRecognizerConfig();
            cfg.setFeatConfig(fc);
            cfg.setModelConfig(mc);
            cfg.setDecodingMethod("greedy_search");

            OfflineRecognizer rec = new OfflineRecognizer(null, cfg);
            cachedRecognizer = rec;
            cachedModelDirPath = path;
            Log.i(TAG, "SenseVoice OfflineRecognizer loaded in " + (System.currentTimeMillis() - t0) + "ms from " + path);
            return rec;
        }
    }

    public static void release() {
        synchronized (LOCK) {
            cancelIdleReleaseLocked();
            releaseCachedLocked();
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
                    if (ACTIVE_CALLS.get() == 0 && cachedRecognizer != null) {
                        Log.i(TAG, "Auto-releasing idle SenseVoice recognizer to free RAM");
                        releaseCachedLocked();
                    }
                }
            }, IDLE_RELEASE_MS, TimeUnit.MILLISECONDS);
        }
    }

    private static void releaseCachedLocked() {
        if (cachedRecognizer != null) {
            try {
                cachedRecognizer.release();
            } catch (Throwable ignored) {
            }
            cachedRecognizer = null;
            cachedModelDirPath = null;
        }
    }

    /**
     * Quick self-check verifying native JNI load + SenseVoice model initialization.
     */
    public static String selfTest(Context ctx) throws Exception {
        ACTIVE_CALLS.incrementAndGet();
        try {
            long t0 = System.currentTimeMillis();
            File dir = resolveModelDir(ctx);
            ensureVadFile(ctx, dir);
            OfflineRecognizer rec = getOrLoadRecognizer(ctx);
            // Feed 0.5s silence to verify inference pipeline end-to-end
            synchronized (LOCK) {
                OfflineStream st = rec.createStream();
                try {
                    st.acceptWaveform(new float[8000], AudioDecoder.TARGET_SAMPLE_RATE);
                    rec.decode(st);
                    rec.getResult(st);
                } finally {
                    st.release();
                }
            }
            long dt = System.currentTimeMillis() - t0;
            return "SenseVoice 本地引擎加载与推理正常 (" + dt + " ms)";
        } finally {
            ACTIVE_CALLS.decrementAndGet();
            scheduleIdleRelease();
        }
    }

    /**
     * Transcribes a local .m4a or .wav recording completely offline with Silero VAD segmentation
     * and SenseVoice-Small int8 recognition, yielding timestamped segments.
     */
    public static ModelClient.AsrResult transcribe(Context ctx, File audioFile) throws Exception {
        ACTIVE_CALLS.incrementAndGet();
        try {
            return transcribeInternal(ctx, audioFile);
        } finally {
            ACTIVE_CALLS.decrementAndGet();
            scheduleIdleRelease();
        }
    }

    private static ModelClient.AsrResult transcribeInternal(Context ctx, File audioFile) throws Exception {
        long tStart = System.currentTimeMillis();
        File dir = resolveModelDir(ctx);
        File vadFile = ensureVadFile(ctx, dir);
        OfflineRecognizer recognizer = getOrLoadRecognizer(ctx);

        float[] pcm = AudioDecoder.decodeToMono16k(audioFile);
        ModelClient.AsrResult result = new ModelClient.AsrResult();
        result.fullText = "";
        if (pcm.length < 1600) {
            return result;
        }

        // 1. Run Silero VAD to slice long audio into natural speech utterances with exact sample offsets
        List<VadSlice> slices = new ArrayList<>();
        SileroVadModelConfig silero = new SileroVadModelConfig();
        silero.setModel(vadFile.getAbsolutePath());
        silero.setThreshold(0.45f);
        silero.setMinSilenceDuration(0.55f);
        silero.setMinSpeechDuration(0.25f);
        silero.setWindowSize(512);
        silero.setMaxSpeechDuration(22.0f);

        VadModelConfig vadCfg = new VadModelConfig();
        vadCfg.setSileroVadModelConfig(silero);
        vadCfg.setSampleRate(AudioDecoder.TARGET_SAMPLE_RATE);
        vadCfg.setNumThreads(2);
        vadCfg.setProvider("cpu");
        vadCfg.setDebug(false);

        Vad vad = new Vad(null, vadCfg);
        try {
            int win = 512;
            float[] buf = new float[win];
            for (int off = 0; off < pcm.length; off += win) {
                int len = Math.min(win, pcm.length - off);
                if (len < win) {
                    Arrays.fill(buf, 0f);
                }
                System.arraycopy(pcm, off, buf, 0, len);
                vad.acceptWaveform(buf);
                drainVad(vad, slices);
            }
            vad.flush();
            drainVad(vad, slices);
        } finally {
            try { vad.release(); } catch (Throwable ignored) {}
        }

        // Fallback for very soft speech where VAD stayed silent but overall audio has real energy
        if (slices.isEmpty()) {
            float rms = AudioDecoder.computeRms(pcm, 0, pcm.length);
            if (rms >= 0.008f) {
                int maxWin = AudioDecoder.TARGET_SAMPLE_RATE * 20;
                for (int off = 0; off < pcm.length; off += maxWin) {
                    int end = Math.min(pcm.length, off + maxWin);
                    if (AudioDecoder.computeRms(pcm, off, end - off) >= 0.006f) {
                        slices.add(new VadSlice(off, Arrays.copyOfRange(pcm, off, end)));
                    }
                }
            }
        }

        // 2. Decode each speech utterance via SenseVoice + optional offline Speaker Voiceprint ID
        SpeakerVoiceprintEngine.SessionIdentifier speakerId = null;
        try {
            if (new PhonePrefs(ctx).isSpeakerIdEnabled() && SpeakerVoiceprintEngine.isModelReady(ctx)) {
                speakerId = new SpeakerVoiceprintEngine.SessionIdentifier(ctx);
            }
        } catch (Throwable ignored) {
        }

        StringBuilder full = new StringBuilder();
        int ownerSegs = 0;
        for (VadSlice sl : slices) {
            if (sl.samples == null || sl.samples.length < 1600) continue;
            // Sub-chunk if longer than 24 seconds for peak SenseVoice accuracy
            int subMax = AudioDecoder.TARGET_SAMPLE_RATE * 24;
            for (int subOff = 0; subOff < sl.samples.length; subOff += subMax) {
                int subEnd = Math.min(sl.samples.length, subOff + subMax);
                float[] chunk = (subOff == 0 && subEnd == sl.samples.length)
                        ? sl.samples
                        : Arrays.copyOfRange(sl.samples, subOff, subEnd);

                String rawTxt;
                synchronized (LOCK) {
                    OfflineStream stream = recognizer.createStream();
                    try {
                        stream.acceptWaveform(chunk, AudioDecoder.TARGET_SAMPLE_RATE);
                        recognizer.decode(stream);
                        OfflineRecognizerResult rr = recognizer.getResult(stream);
                        rawTxt = rr != null ? rr.getText() : "";
                    } finally {
                        stream.release();
                    }
                }
                String clean = cleanSenseVoiceText(rawTxt);
                if (clean.isEmpty()) continue;

                long absStartSample = sl.startSample + subOff;
                int startSec = (int) (absStartSample / AudioDecoder.TARGET_SAMPLE_RATE);
                int endSec = Math.max(startSec + 1, (int) Math.ceil((absStartSample + chunk.length) / (double) AudioDecoder.TARGET_SAMPLE_RATE));

                ModelClient.AsrSegment seg = new ModelClient.AsrSegment();
                seg.startSec = startSec;
                seg.endSec = endSec;
                seg.text = clean;
                if (speakerId != null) {
                    seg.speaker = speakerId.identify(ctx, chunk, startSec, endSec);
                    if (SpeakerVoiceprintEngine.OWNER_NAME.equals(seg.speaker)) ownerSegs++;
                }
                result.segments.add(seg);

                if (full.length() > 0) full.append("\n");
                if (seg.speaker != null && !seg.speaker.isEmpty()) {
                    full.append("[").append(seg.speaker).append("] ");
                }
                full.append(clean);
            }
        }

        result.fullText = full.toString().trim();
        long elapsed = System.currentTimeMillis() - tStart;
        double audioSec = pcm.length / (double) AudioDecoder.TARGET_SAMPLE_RATE;
        Log.i(TAG, String.format(Locale.US,
                "Offline ASR done: audio=%.1fs, slices=%d, segs=%d, owner=%d, chars=%d, cost=%dms (RTF=%.3f)",
                audioSec, slices.size(), result.segments.size(), ownerSegs, result.fullText.length(),
                elapsed, audioSec > 0 ? (elapsed / 1000.0 / audioSec) : 0.0));
        return result;
    }

    private static void drainVad(Vad vad, List<VadSlice> out) {
        while (!vad.empty()) {
            SpeechSegment seg = vad.front();
            vad.pop();
            if (seg != null && seg.getSamples() != null && seg.getSamples().length > 0) {
                out.add(new VadSlice(seg.getStart(), seg.getSamples()));
            }
        }
    }

    private static String cleanSenseVoiceText(String raw) {
        if (raw == null) return "";
        // Strip any special metadata tokens like <|zh|><|NEUTRAL|><|Speech|><|withitn|>
        String s = raw.replaceAll("<\\|[^|]+\\|>", " ").replaceAll("\\s+", " ").trim();
        // Drop pure punctuation / meaningless single-noise artifacts
        String bare = s.replaceAll("[\\p{Punct}\\s，。！？、；：…—~·]", "");
        if (bare.isEmpty()) return "";
        return s;
    }

    /**
     * Downloads SenseVoice-Small int8 files directly (model.int8.onnx + tokens.txt) with mirror fallback.
     * Supports resume via .part files and cancellation.
     */
    public static void downloadModel(Context ctx, AtomicBoolean cancelled, DownloadCallback cb) {
        new Thread(() -> {
            try {
                File dir = resolveModelDir(ctx);
                if (!dir.exists() && !dir.mkdirs()) {
                    cb.onError("无法创建本地模型存储目录");
                    return;
                }
                ensureVadFile(ctx, dir);

                cb.onProgress(1, "正在下载词表 tokens.txt…");
                downloadSingleWithMirrors(FILE_TOKENS, new File(dir, FILE_TOKENS), cancelled, (pct, gotMb, totMb) ->
                        cb.onProgress(Math.min(5, Math.max(1, pct / 20)), "下载词表 tokens.txt…"));

                if (cancelled != null && cancelled.get()) {
                    cb.onError("已取消下载");
                    return;
                }

                cb.onProgress(5, "正在下载 SenseVoice 离线识别模型…");
                downloadSingleWithMirrors(FILE_MODEL, new File(dir, FILE_MODEL), cancelled, (pct, gotMb, totMb) -> {
                    int overall = 5 + (int) Math.round(pct * 0.93);
                    String msg = totMb > 0
                            ? String.format(Locale.US, "下载离线语音模型 %.1f / %.1f MB (%d%%)", gotMb, totMb, overall)
                            : String.format(Locale.US, "下载离线语音模型 %.1f MB…", gotMb);
                    cb.onProgress(Math.min(98, overall), msg);
                });

                cb.onProgress(99, "正在校验并初始化引擎…");
                selfTest(ctx);
                cb.onProgress(100, "本地离线识别引擎已就绪");
                cb.onSuccess();
            } catch (Throwable e) {
                Log.e(TAG, "Model download failed", e);
                cb.onError("模型下载失败：" + e.getMessage());
            }
        }, "YuyiModelDownload").start();
    }

    private interface FileProgress {
        void onStep(int pct, double gotMb, double totalMb);
    }

    private static void downloadSingleWithMirrors(String fileName, File target, AtomicBoolean cancelled, FileProgress fp) throws Exception {
        Exception lastErr = null;
        for (String base : MODEL_MIRRORS) {
            try {
                downloadFile(base + fileName, target, cancelled, fp);
                return;
            } catch (Exception e) {
                if (cancelled != null && cancelled.get()) throw e;
                lastErr = e;
                Log.w(TAG, "Mirror failed (" + base + fileName + "): " + e.getMessage());
            }
        }
        throw lastErr != null ? lastErr : new IllegalStateException("所有镜像源均不可用");
    }

    private static void downloadFile(String urlStr, File target, AtomicBoolean cancelled, FileProgress fp) throws Exception {
        File part = new File(target.getParentFile(), target.getName() + ".part");
        long existing = part.exists() ? part.length() : 0L;

        HttpURLConnection conn = openWithRedirects(urlStr, existing);
        try {
            int code = conn.getResponseCode();
            boolean append = (code == 206 && existing > 0);
            if (code != 200 && code != 206) {
                throw new IllegalStateException("HTTP " + code);
            }
            if (!append) existing = 0L;
            long contentLen = conn.getContentLengthLong();
            long total = contentLen > 0 ? (existing + contentLen) : -1L;

            try (InputStream is = conn.getInputStream();
                 FileOutputStream fos = new FileOutputStream(part, append)) {
                byte[] buf = new byte[32768];
                long got = existing;
                long lastUi = 0L;
                int n;
                while ((n = is.read(buf)) > 0) {
                    if (cancelled != null && cancelled.get()) {
                        throw new IllegalStateException("下载已取消");
                    }
                    fos.write(buf, 0, n);
                    got += n;
                    long now = System.currentTimeMillis();
                    if (now - lastUi >= 250L) {
                        lastUi = now;
                        int pct = total > 0 ? (int) Math.min(100L, (got * 100L) / total) : 0;
                        fp.onStep(pct, got / 1048576.0, total > 0 ? total / 1048576.0 : -1.0);
                    }
                }
                fos.flush();
                fp.onStep(100, got / 1048576.0, total > 0 ? total / 1048576.0 : got / 1048576.0);
            }
        } finally {
            conn.disconnect();
        }

        if (target.exists()) target.delete();
        if (!part.renameTo(target)) {
            throw new IllegalStateException("保存文件失败: " + target.getName());
        }
    }

    private static HttpURLConnection openWithRedirects(String urlStr, long rangeStart) throws Exception {
        String cur = urlStr;
        for (int hops = 0; hops < 6; hops++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(cur).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setRequestProperty("User-Agent", "YuyiPhone/2.1");
            if (rangeStart > 0) {
                conn.setRequestProperty("Range", "bytes=" + rangeStart + "-");
            }
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) throw new IllegalStateException("空重定向地址");
                cur = new URL(new URL(cur), loc).toString();
                continue;
            }
            return conn;
        }
        throw new IllegalStateException("重定向次数过多");
    }

    private static final class VadSlice {
        final long startSample;
        final float[] samples;

        VadSlice(long startSample, float[] samples) {
            this.startSample = startSample;
            this.samples = samples;
        }
    }
}
