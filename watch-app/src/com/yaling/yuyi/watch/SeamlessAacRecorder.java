package com.yaling.yuyi.watch;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioRecordingConfiguration;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.MediaRecorder;
import android.os.Build;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Ultra-low-power AAC (.m4a) recorder for Xiaomi Watch 5 eSIM:
 * - Reads 4096-sample (256ms) PCM blocks -> 75% fewer thread wakeups than 64ms reads
 * - Zero background IPC broadcasts (level is polled in-memory only when UI is foreground)
 * - Smart VAD Power-Save Mode (default ON):
 *     * Keeps a zero-allocation 2.0s pre-roll ring buffer while listening quietly (0 MediaCodec CPU, 0 flash I/O)
 *     * On speech detection, flushes the 2.0s pre-roll + live speech into AAC-LC so the first word is NEVER clipped
 *     * Seals and sleeps MediaCodec/MediaMuxer after 10s of continuous silence -> massive battery & sync savings
 *     * Continuous speech still rotates seamlessly every chunkMinutes without dropping audio
 * - Optional Continuous Mode (when vadPowerSave is OFF) preserves non-stop zero-gap recording
 */
public class SeamlessAacRecorder {

    private static final String TAG = "YuyiRecorder";
    public static final int SAMPLE_RATE = 16000;
    private static final int CHANNEL_COUNT = 1;
    private static final int READ_SAMPLES = 4096; // 256ms per read at 16kHz
    private static final int FRAME_MS = (READ_SAMPLES * 1000) / SAMPLE_RATE; // 256ms
    private static final int PRE_ROLL_FRAMES = 10; // ~2.56s pre-roll ring buffer
    private static final int SILENCE_HANG_FRAMES = 78; // ~20s silence before sealing clip & sleeping encoder
    private static final int DEEP_SLEEP_IDLE_FRAMES = 235; // ~60s of quiet -> release AudioRecord & WakeLock for true AP deep sleep
    private static final int SNIFF_WINDOW_FRAMES = 11; // ~2.8s brief mic sniff after waking from deep sleep
    private static final int SNIFF_EXTEND_FRAMES = 6; // +1.5s grace window if sniff heard candidate voice
    private static final int ZERO_PREEMPT_FRAMES = 14; // ~3.6s all-zero frames = mic preempted
    private static final int SILENCE_CHECK_INTERVAL_FRAMES = 12; // ~3.0s AudioRecordingConfiguration check

    public interface Listener {
        void onChunkSealed(ChunkDb.ChunkItem chunk);
        void onMicWaitingChanged(boolean micWaiting);
        void onMicSilencedChanged(boolean silenced);
        void onDeepSleepStateChanged(boolean sleeping);
        void onFatalError(String reason);
    }

    private final AudioManager audioManager;
    private final File outputDir;
    private final Listener listener;
    private volatile boolean running = false;
    private volatile String currentMode = "manual";
    private volatile int bitrate = 24000;
    private volatile long chunkDurationMs = 10 * 60 * 1000L;
    private volatile int powerMode = WatchPrefs.POWER_MODE_DEEP_SLEEP;
    private volatile int sensitivity = WatchPrefs.SENSITIVITY_HIGH;
    private Thread workerThread;

    private final Object deepSleepLock = new Object();
    private volatile boolean deepSleeping = false;
    private volatile boolean wokeForSniff = false;

    private final CopyOnWriteArrayList<Long> pendingMarkers = new CopyOnWriteArrayList<>();
    private volatile long sessionStartMs = 0L;
    private volatile int sealedCount = 0;
    private volatile float instantLevel = 0f;
    private volatile boolean lastMicWaiting = false;
    private volatile boolean micSilenced = false;
    private volatile boolean forceReopenMic = false;

    public SeamlessAacRecorder(Context ctx, File outputDir, Listener listener) {
        this.audioManager = ctx != null ? (AudioManager) ctx.getApplicationContext().getSystemService(Context.AUDIO_SERVICE) : null;
        this.outputDir = outputDir;
        this.listener = listener;
        if (!outputDir.exists()) {
            outputDir.mkdirs();
        }
    }

    public boolean isRunning() { return running; }
    public String getCurrentMode() { return currentMode; }
    public void setMode(String mode) { this.currentMode = mode; }
    public long getSessionElapsedMs() { return running ? Math.max(0, System.currentTimeMillis() - sessionStartMs) : 0L; }
    public int getSealedCount() { return sealedCount; }
    public float getInstantLevel() { return (running && !deepSleeping && !micSilenced) ? instantLevel : 0f; }
    public boolean isVadPowerSave() { return powerMode > WatchPrefs.POWER_MODE_CONTINUOUS; }
    public int getPowerMode() { return powerMode; }
    public int getSensitivity() { return sensitivity; }
    public boolean isDeepSleeping() { return running && deepSleeping; }
    public boolean isMicSilenced() { return running && micSilenced; }

    public void setPowerMode(int mode) {
        this.powerMode = Math.max(0, Math.min(2, mode));
        if (this.powerMode != WatchPrefs.POWER_MODE_DEEP_SLEEP) {
            wakeFromDeepSleep(false);
        }
    }

    public void setSensitivity(int level) {
        this.sensitivity = Math.max(WatchPrefs.SENSITIVITY_NORMAL, Math.min(WatchPrefs.SENSITIVITY_MAX, level));
    }

    public void setVadPowerSave(boolean enabled) {
        setPowerMode(enabled ? WatchPrefs.POWER_MODE_DEEP_SLEEP : WatchPrefs.POWER_MODE_CONTINUOUS);
    }

    /** Forces a fresh AudioRecord reopen (used right after foreground FGS mic-type upgrade). */
    public void requestMicReopen() {
        forceReopenMic = true;
        wakeFromDeepSleep(false);
        Thread t = workerThread;
        if (t != null) {
            t.interrupt();
        }
    }

    /** Wakes the recorder from deep-sleep pause for a brief ~2.8s mic sniff (or full active listening). */
    public void wakeFromDeepSleep(boolean sniffOnly) {
        synchronized (deepSleepLock) {
            if (!deepSleeping) return;
            wokeForSniff = sniffOnly;
            deepSleeping = false;
            deepSleepLock.notifyAll();
        }
    }

    public void addMarkerNow() {
        if (running) {
            pendingMarkers.add(System.currentTimeMillis());
            wakeFromDeepSleep(false);
        }
    }

    public synchronized void start(String mode, int bitrateBps, int chunkMinutes, int pwrMode, int sensLevel) {
        if (running) {
            this.currentMode = mode;
            setPowerMode(pwrMode);
            setSensitivity(sensLevel);
            return;
        }
        this.currentMode = mode;
        this.bitrate = bitrateBps;
        this.chunkDurationMs = Math.max(1, chunkMinutes) * 60L * 1000L;
        this.powerMode = Math.max(0, Math.min(2, pwrMode));
        this.sensitivity = Math.max(WatchPrefs.SENSITIVITY_NORMAL, Math.min(WatchPrefs.SENSITIVITY_MAX, sensLevel));
        this.running = true;
        this.deepSleeping = false;
        this.wokeForSniff = false;
        this.forceReopenMic = false;
        this.sessionStartMs = System.currentTimeMillis();
        this.sealedCount = 0;
        this.lastMicWaiting = false;
        this.micSilenced = false;
        this.pendingMarkers.clear();

        workerThread = new Thread(this::runLoop, "YuyiSeamlessRec");
        workerThread.setPriority(Thread.NORM_PRIORITY);
        workerThread.start();
    }

    public synchronized void start(String mode, int bitrateBps, int chunkMinutes, int pwrMode) {
        start(mode, bitrateBps, chunkMinutes, pwrMode, this.sensitivity);
    }

    public synchronized void stop() {
        running = false;
        forceReopenMic = false;
        synchronized (deepSleepLock) {
            deepSleeping = false;
            deepSleepLock.notifyAll();
        }
        Thread t = workerThread;
        workerThread = null;
        if (t != null) {
            t.interrupt();
            try {
                t.join(4500);
            } catch (InterruptedException ignored) {
            }
        }
        instantLevel = 0f;
        updateMicWaiting(false);
        updateMicSilenced(false);
    }

    private void runLoop() {
        double noiseFloor = 65.0;
        int zeroBackoffStreak = 0;
        while (running) {
            forceReopenMic = false;
            AudioRecord audioRecord = null;
            EncoderSession enc = null;
            boolean requestDeepSleep = false;
            boolean hitZeroPreempt = false;
            boolean reopenRequested = false;
            boolean sniffMode = wokeForSniff;
            wokeForSniff = false;

            try {
                audioRecord = openAudioRecord();
                if (audioRecord == null) {
                    instantLevel = 0f;
                    updateMicWaiting(true);
                    zeroBackoffStreak++;
                    sleepQuiet(Math.min(20_000L, 3000L * zeroBackoffStreak));
                    continue;
                }

                audioRecord.startRecording();

                short[] pcmShort = new short[READ_SAMPLES];
                byte[] pcmBytes = new byte[READ_SAMPLES * 2];

                // Fixed zero-allocation pre-roll ring buffer (~2.56s) for VAD power-save modes
                byte[][] preRollRing = new byte[PRE_ROLL_FRAMES][READ_SAMPLES * 2];
                int[] preRollLens = new int[PRE_ROLL_FRAMES];
                int preRollHead = 0;
                int preRollCount = 0;

                int framesRead = 0;
                int consecutiveZeroReads = 0;
                int silentHangCounter = 0;
                int recentSpeechMask = 0; // 5-frame sliding window (~1.28s)
                int quietIdleFrames = 0;
                int sniffFramesElapsed = 0;
                int sniffLimit = SNIFF_WINDOW_FRAMES;

                while (running) {
                    if (forceReopenMic) {
                        forceReopenMic = false;
                        reopenRequested = true;
                        Log.i(TAG, "Foreground upgrade requested -> reopening AudioRecord");
                        break;
                    }

                    int read = audioRecord.read(pcmShort, 0, pcmShort.length);
                    if (read <= 0) {
                        Log.w(TAG, "AudioRecord read error=" + read + ", recreating mic");
                        break;
                    }
                    framesRead++;

                    // Detect Android 14 background mic silencing (isClientSilenced) early & periodically
                    if (framesRead == 1 || (framesRead % SILENCE_CHECK_INTERVAL_FRAMES) == 0) {
                        boolean silencedNow = checkIfClientSilenced(audioRecord);
                        if (silencedNow) {
                            instantLevel = 0f;
                            updateMicSilenced(true);
                            updateMicWaiting(true);
                            if (enc != null) {
                                enc.closeAndSeal();
                                enc = null;
                            }
                            // Wait quietly instead of churning AudioRecord every 2 seconds
                            sleepQuiet(2000L);
                            continue;
                        } else if (micSilenced) {
                            updateMicSilenced(false);
                            updateMicWaiting(false);
                        }
                    }

                    double sumSq = 0.0;
                    boolean allZero = true;
                    int zeroCrossings = 0;
                    short prev = 0;
                    for (int i = 0; i < read; i++) {
                        short s = pcmShort[i];
                        if (s != 0) allZero = false;
                        if (i > 0 && ((s >= 0 && prev < 0) || (s < 0 && prev >= 0))) {
                            zeroCrossings++;
                        }
                        prev = s;
                        sumSq += s * (double) s;
                        pcmBytes[i * 2] = (byte) (s & 0xff);
                        pcmBytes[i * 2 + 1] = (byte) ((s >> 8) & 0xff);
                    }

                    if (allZero) {
                        consecutiveZeroReads++;
                        if (consecutiveZeroReads >= ZERO_PREEMPT_FRAMES) {
                            instantLevel = 0f;
                            boolean sysSilenced = checkIfClientSilenced(audioRecord);
                            if (sysSilenced) {
                                updateMicSilenced(true);
                                updateMicWaiting(true);
                                if (enc != null) {
                                    enc.closeAndSeal();
                                    enc = null;
                                }
                                sleepQuiet(2000L);
                                continue;
                            }
                            updateMicWaiting(true);
                            if (consecutiveZeroReads == ZERO_PREEMPT_FRAMES && zeroBackoffStreak == 0) {
                                Log.w(TAG, "Mic appears preempted (all-zero PCM), sleeping encoder & backing off...");
                            }
                            if (enc != null) {
                                enc.closeAndSeal();
                                enc = null;
                            }
                            if (consecutiveZeroReads >= ZERO_PREEMPT_FRAMES + 4) {
                                hitZeroPreempt = true;
                                break;
                            }
                            continue;
                        }
                    } else {
                        if (micSilenced) {
                            updateMicSilenced(false);
                        }
                        if (lastMicWaiting || zeroBackoffStreak > 0) {
                            updateMicWaiting(false);
                        }
                        zeroBackoffStreak = 0;
                        consecutiveZeroReads = 0;
                    }

                    double rms = Math.sqrt(sumSq / read);
                    double zcr = zeroCrossings / (double) read;
                    float normNow = (float) Math.min(1.0, Math.sqrt(rms / 4500.0));
                    instantLevel = normNow;

                    // Adaptive noise floor tracking (lowered for wrist distance & sleeve attenuation)
                    if (rms < noiseFloor) {
                        noiseFloor = noiseFloor * 0.72 + rms * 0.28;
                    } else if (rms < noiseFloor * 1.40) {
                        noiseFloor = noiseFloor * 0.96 + rms * 0.04;
                    }
                    if (noiseFloor < 35.0) noiseFloor = 35.0;
                    if (noiseFloor > 260.0) noiseFloor = 260.0;

                    double speechThresh = computeSpeechThreshold(noiseFloor, sensitivity);
                    // Lowered ZCR floor (0.005) prevents filtering out sleeve-attenuated low-frequency voices
                    boolean voiceBand = (zcr >= 0.005 && zcr <= 0.45) || rms > (speechThresh * 1.45);
                    boolean isSpeechNow = (rms >= speechThresh) && voiceBand;
                    int byteCount = read * 2;
                    int curPowerMode = powerMode;

                    if (curPowerMode > WatchPrefs.POWER_MODE_CONTINUOUS) {
                        if (enc == null) {
                            // Always record into pre-roll ring so speech start is preserved cleanly
                            System.arraycopy(pcmBytes, 0, preRollRing[preRollHead], 0, byteCount);
                            preRollLens[preRollHead] = byteCount;
                            preRollHead = (preRollHead + 1) % PRE_ROLL_FRAMES;
                            if (preRollCount < PRE_ROLL_FRAMES) preRollCount++;

                            recentSpeechMask = ((recentSpeechMask << 1) | (isSpeechNow ? 1 : 0)) & 0x1F;
                            int recentHits = Integer.bitCount(recentSpeechMask);
                            if (isSpeechNow) {
                                quietIdleFrames = 0;
                                if (sniffMode && sniffLimit == SNIFF_WINDOW_FRAMES) {
                                    // Heard candidate voice during sniff -> extend window to confirm speech
                                    sniffLimit = SNIFF_WINDOW_FRAMES + SNIFF_EXTEND_FRAMES;
                                }
                            } else {
                                quietIdleFrames++;
                            }

                            boolean strongSingleHit = isSpeechNow && rms >= (speechThresh * 1.55);
                            boolean triggerConfirmed = (recentHits >= 2) || strongSingleHit;
                            if (triggerConfirmed) {
                                // Confirmed human speech -> flush ~2.5s pre-roll & start AAC encoding
                                sniffMode = false;
                                long nowWall = System.currentTimeMillis();
                                long startWall = nowWall - ((long) preRollCount * FRAME_MS);
                                enc = new EncoderSession(bitrate, currentMode, startWall);
                                int oldest = (preRollHead - preRollCount + PRE_ROLL_FRAMES) % PRE_ROLL_FRAMES;
                                for (int k = 0; k < preRollCount; k++) {
                                    int idx = (oldest + k) % PRE_ROLL_FRAMES;
                                    boolean wasSpeech = k >= (preRollCount - Math.max(1, recentHits));
                                    enc.feedPcm(preRollRing[idx], preRollLens[idx], wasSpeech ? rms : noiseFloor, wasSpeech);
                                }
                                preRollCount = 0;
                                recentSpeechMask = 0;
                                silentHangCounter = 0;
                                quietIdleFrames = 0;
                            } else if (curPowerMode == WatchPrefs.POWER_MODE_DEEP_SLEEP) {
                                if (sniffMode) {
                                    sniffFramesElapsed++;
                                    if (sniffFramesElapsed >= sniffLimit && recentHits == 0) {
                                        requestDeepSleep = true;
                                        break;
                                    }
                                } else if (quietIdleFrames >= DEEP_SLEEP_IDLE_FRAMES) {
                                    requestDeepSleep = true;
                                    break;
                                }
                            }
                        } else {
                            // Actively encoding a speech segment
                            enc.feedPcm(pcmBytes, byteCount, rms, isSpeechNow);
                            if (isSpeechNow) {
                                silentHangCounter = 0;
                            } else {
                                silentHangCounter++;
                                if (silentHangCounter >= SILENCE_HANG_FRAMES) {
                                    enc.closeAndSeal();
                                    enc = null;
                                    silentHangCounter = 0;
                                    recentSpeechMask = 0;
                                    preRollCount = 0;
                                    quietIdleFrames = 0;
                                }
                            }
                        }
                    } else {
                        // Continuous non-stop recording mode
                        if (enc == null) {
                            enc = new EncoderSession(bitrate, currentMode, System.currentTimeMillis());
                        }
                        enc.feedPcm(pcmBytes, byteCount, rms, rms >= speechThresh);
                    }
                }

                if (enc != null) {
                    enc.closeAndSeal();
                    enc = null;
                }
            } catch (Throwable t) {
                Log.e(TAG, "Recorder cycle error, will self-heal: " + t.getMessage(), t);
                if (enc != null) {
                    try { enc.closeAndSeal(); } catch (Throwable ignored) {}
                    enc = null;
                }
                if (running && !forceReopenMic) {
                    instantLevel = 0f;
                    updateMicWaiting(true);
                    sleepQuiet(2500);
                }
            } finally {
                if (audioRecord != null) {
                    try { audioRecord.stop(); } catch (Throwable ignored) {}
                    try { audioRecord.release(); } catch (Throwable ignored) {}
                }
            }

            if (running && reopenRequested) {
                // Reopen immediately without sleep so newly-upgraded foreground mic takes effect right away
                zeroBackoffStreak = 0;
                continue;
            }
            if (running && (requestDeepSleep || hitZeroPreempt) && powerMode == WatchPrefs.POWER_MODE_DEEP_SLEEP) {
                if (hitZeroPreempt) zeroBackoffStreak++;
                instantLevel = 0f;
                Log.i(TAG, "Entering AP deep sleep (AudioRecord released, sniff=" + sniffMode + ", zeroPreempt=" + hitZeroPreempt + ")");
                synchronized (deepSleepLock) {
                    deepSleeping = true;
                }
                if (listener != null) listener.onDeepSleepStateChanged(true);
                synchronized (deepSleepLock) {
                    while (running && deepSleeping) {
                        try {
                            deepSleepLock.wait();
                        } catch (InterruptedException ignored) {
                            if (!running) break;
                        }
                    }
                }
                if (running && listener != null) listener.onDeepSleepStateChanged(false);
            } else if (running && hitZeroPreempt) {
                zeroBackoffStreak++;
                long backoffMs = zeroBackoffStreak <= 1 ? 3000L : (zeroBackoffStreak == 2 ? 8000L : 20_000L);
                sleepQuiet(backoffMs);
            } else if (running) {
                sleepQuiet(1000);
            }
        }
    }

    private static double computeSpeechThreshold(double noiseFloor, int sens) {
        if (sens == WatchPrefs.SENSITIVITY_MAX) {
            return Math.min(260.0, Math.max(75.0, noiseFloor * 1.35 + 24.0));
        }
        if (sens == WatchPrefs.SENSITIVITY_NORMAL) {
            return Math.min(480.0, Math.max(155.0, noiseFloor * 1.85 + 60.0));
        }
        // Default: SENSITIVITY_HIGH (optimized for wrist wearing & winter sleeves)
        return Math.min(360.0, Math.max(105.0, noiseFloor * 1.55 + 38.0));
    }

    private boolean checkIfClientSilenced(AudioRecord rec) {
        if (Build.VERSION.SDK_INT < 29 || audioManager == null || rec == null) return false;
        try {
            int sessionId = rec.getAudioSessionId();
            List<AudioRecordingConfiguration> configs = audioManager.getActiveRecordingConfigurations();
            if (configs == null) return false;
            for (AudioRecordingConfiguration cfg : configs) {
                if (cfg.getClientAudioSessionId() == sessionId) {
                    return cfg.isClientSilenced();
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private final class EncoderSession {
        private MediaCodec codec;
        private MediaFormat outputFormat;
        private MuxerSlot slot;
        private final MediaCodec.BufferInfo bufInfo = new MediaCodec.BufferInfo();
        private long totalSamplesFed = 0L;
        private long chunkStartWallMs;
        private long chunkBasePtsUs = 0L;
        private double chunkRmsSum = 0.0;
        private int chunkRmsCount = 0;
        private double chunkPeakRms = 0.0;
        private int speechFramesInChunk = 0;
        private final String mode;
        private final int bps;

        EncoderSession(int bitrateBps, String mode, long startWallMs) throws Exception {
            this.bps = bitrateBps;
            this.mode = mode;
            this.chunkStartWallMs = startWallMs;
            this.codec = createAacEncoder(bitrateBps);
            this.codec.start();
        }

        void feedPcm(byte[] pcmBytes, int byteCount, double rms, boolean isSpeech) throws Exception {
            chunkRmsSum += rms;
            chunkRmsCount++;
            if (rms > chunkPeakRms) chunkPeakRms = rms;
            if (isSpeech) speechFramesInChunk++;

            int offset = 0;
            while (offset < byteCount && running) {
                int inIdx = codec.dequeueInputBuffer(10000);
                if (inIdx >= 0) {
                    ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                    if (inBuf != null) {
                        inBuf.clear();
                        int toWrite = Math.min(inBuf.remaining(), byteCount - offset);
                        inBuf.put(pcmBytes, offset, toWrite);
                        long ptsUs = (totalSamplesFed * 1_000_000L) / SAMPLE_RATE;
                        codec.queueInputBuffer(inIdx, 0, toWrite, ptsUs, 0);
                        offset += toWrite;
                        totalSamplesFed += (toWrite / 2);
                    }
                } else {
                    drain(false);
                }
            }
            drain(false);
        }

        void closeAndSeal() {
            try {
                if (codec != null) {
                    int inIdx = codec.dequeueInputBuffer(10000);
                    if (inIdx >= 0) {
                        long ptsUs = (totalSamplesFed * 1_000_000L) / SAMPLE_RATE;
                        codec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    }
                    drain(true);
                }
            } catch (Throwable e) {
                Log.w(TAG, "EOS flush warn: " + e.getMessage());
            }

            if (slot != null) {
                sealAndEmit(slot, bps, chunkRmsSum, chunkRmsCount, chunkPeakRms, speechFramesInChunk);
                slot = null;
            }
            if (codec != null) {
                try { codec.stop(); } catch (Throwable ignored) {}
                try { codec.release(); } catch (Throwable ignored) {}
                codec = null;
            }
        }

        private void drain(boolean toEos) throws Exception {
            while (true) {
                int outIdx = codec.dequeueOutputBuffer(bufInfo, toEos ? 10000 : 0);
                if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    break;
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    outputFormat = codec.getOutputFormat();
                    if (slot == null) {
                        slot = openNewMuxer(outputFormat, chunkStartWallMs, mode);
                    }
                } else if (outIdx >= 0) {
                    ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                    boolean isConfig = (bufInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    if (!isConfig && bufInfo.size > 0 && outBuf != null) {
                        if (slot == null && outputFormat != null) {
                            slot = openNewMuxer(outputFormat, chunkStartWallMs, mode);
                        }
                        if (slot != null) {
                            long nowWall = System.currentTimeMillis();
                            if (!toEos && slot.framesWritten > 0
                                    && (nowWall - slot.startWallMs) >= chunkDurationMs) {
                                sealAndEmit(slot, bps, chunkRmsSum, chunkRmsCount, chunkPeakRms, speechFramesInChunk);
                                chunkStartWallMs = nowWall;
                                chunkBasePtsUs = bufInfo.presentationTimeUs;
                                chunkRmsSum = 0.0;
                                chunkRmsCount = 0;
                                chunkPeakRms = 0.0;
                                speechFramesInChunk = 0;
                                slot = openNewMuxer(outputFormat, nowWall, mode);
                            }

                            long relPts = Math.max(0L, bufInfo.presentationTimeUs - chunkBasePtsUs);
                            if (slot.framesWritten > 0 && relPts <= slot.lastPtsUs) {
                                relPts = slot.lastPtsUs + 21333L;
                            }
                            MediaCodec.BufferInfo wi = new MediaCodec.BufferInfo();
                            wi.offset = bufInfo.offset;
                            wi.size = bufInfo.size;
                            wi.flags = bufInfo.flags & ~MediaCodec.BUFFER_FLAG_END_OF_STREAM;
                            wi.presentationTimeUs = relPts;

                            outBuf.position(bufInfo.offset);
                            outBuf.limit(bufInfo.offset + bufInfo.size);
                            slot.muxer.writeSampleData(slot.trackIndex, outBuf, wi);
                            slot.lastPtsUs = relPts;
                            slot.framesWritten++;
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                    if ((bufInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break;
                    }
                }
            }
        }
    }

    private static final class MuxerSlot {
        String chunkId;
        File file;
        MediaMuxer muxer;
        int trackIndex;
        long startWallMs;
        long lastPtsUs;
        int framesWritten;
        String mode;
    }

    private MuxerSlot openNewMuxer(MediaFormat format, long startWallMs, String mode) throws Exception {
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date(startWallMs));
        String chunkId = "yy_" + ts + "_" + (startWallMs % 1000);
        File file = new File(outputDir, chunkId + ".m4a");
        MediaMuxer muxer = new MediaMuxer(file.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        int trackIdx = muxer.addTrack(format);
        muxer.start();

        MuxerSlot slot = new MuxerSlot();
        slot.chunkId = chunkId;
        slot.file = file;
        slot.muxer = muxer;
        slot.trackIndex = trackIdx;
        slot.startWallMs = startWallMs;
        slot.lastPtsUs = 0L;
        slot.framesWritten = 0;
        slot.mode = mode;
        return slot;
    }

    private void sealAndEmit(MuxerSlot slot, int bps, double rmsSum, int rmsCount, double peakRms, int speechFrames) {
        long endWallMs = System.currentTimeMillis();
        try {
            if (slot.framesWritten > 0) {
                slot.muxer.stop();
            }
        } catch (Throwable e) {
            Log.w(TAG, "Muxer stop warn: " + e.getMessage());
        }
        try {
            slot.muxer.release();
        } catch (Throwable ignored) {
        }

        if (slot.framesWritten == 0 || !slot.file.exists() || slot.file.length() < 1024) {
            if (slot.file.exists()) slot.file.delete();
            return;
        }

        // In VAD power-save mode, drop accidental brief 1-frame clicks/bumps (< 2 speech frames & no user marker)
        int speechSec = (int) Math.round(speechFrames * (FRAME_MS / 1000.0));
        boolean hasMarker = false;
        for (Long m : pendingMarkers) {
            if (m >= slot.startWallMs - 1000 && m <= endWallMs + 1000) {
                hasMarker = true;
                break;
            }
        }
        // Drop only tiny non-speech clicks/bumps (< ~0.5s active speech & very low peak & no manual marker)
        if (powerMode > WatchPrefs.POWER_MODE_CONTINUOUS && speechFrames < 2 && !hasMarker && peakRms < 140.0) {
            slot.file.delete();
            Log.d(TAG, "Dropped tiny non-speech glitch clip: " + slot.chunkId + " (speechFrames=" + speechFrames + ", peak=" + peakRms + ")");
            return;
        }

        try {
            String sha = YuyiProtocol.sha256File(slot.file);
            JSONArray markersArr = new JSONArray();
            List<Long> consumed = new ArrayList<>();
            for (Long m : pendingMarkers) {
                if (m >= slot.startWallMs - 1000 && m <= endWallMs + 1000) {
                    JSONObject mo = new JSONObject();
                    mo.put("ts_ms", m);
                    mo.put("offset_sec", Math.max(0, (m - slot.startWallMs) / 1000));
                    markersArr.put(mo);
                    consumed.add(m);
                }
            }
            pendingMarkers.removeAll(consumed);

            ChunkDb.ChunkItem item = new ChunkDb.ChunkItem();
            item.chunkId = slot.chunkId;
            item.startMs = slot.startWallMs;
            item.endMs = endWallMs;
            item.durationMs = Math.max(1000L, endWallMs - slot.startWallMs);
            item.filePath = slot.file.getAbsolutePath();
            item.sizeBytes = slot.file.length();
            item.sha256 = sha;
            item.mode = slot.mode;
            item.bitrate = bps;
            item.sampleRate = SAMPLE_RATE;
            item.avgRms = rmsCount > 0 ? (rmsSum / rmsCount) : 0.0;
            item.peakRms = peakRms;
            item.speechSec = Math.max(speechSec, speechFrames > 0 ? 1 : 0);
            item.markersJson = markersArr.toString();
            item.uploaded = false;
            item.uploadedAt = 0L;

            sealedCount++;
            if (listener != null) {
                listener.onChunkSealed(item);
            }
        } catch (Throwable e) {
            Log.e(TAG, "Failed to finalize chunk: " + e.getMessage(), e);
        }
    }

    private AudioRecord openAudioRecord() {
        int minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(minBuf * 4, READ_SAMPLES * 2 * 4);
        int[] sources = {MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC};
        for (int src : sources) {
            try {
                AudioRecord rec = new AudioRecord(
                        src, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT, bufSize);
                if (rec.getState() == AudioRecord.STATE_INITIALIZED) {
                    return rec;
                }
                rec.release();
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private MediaCodec createAacEncoder(int bitrateBps) throws Exception {
        MediaFormat fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNEL_COUNT);
        fmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps);
        fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, READ_SAMPLES * 2 * 2);
        MediaCodec codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        return codec;
    }

    private void updateMicWaiting(boolean waiting) {
        if (lastMicWaiting != waiting) {
            lastMicWaiting = waiting;
            if (listener != null) {
                listener.onMicWaitingChanged(waiting);
            }
        }
    }

    private void updateMicSilenced(boolean silenced) {
        if (micSilenced != silenced) {
            micSilenced = silenced;
            Log.w(TAG, "System mic silenced state changed -> " + silenced);
            if (listener != null) {
                listener.onMicSilencedChanged(silenced);
            }
        }
    }

    private void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
