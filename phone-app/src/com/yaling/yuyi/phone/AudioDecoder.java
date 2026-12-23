package com.yaling.yuyi.phone;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Pure Android MediaExtractor + MediaCodec decoder that converts watch .m4a (AAC) or .wav
 * recordings into mono 16kHz float[] PCM samples [-1.0, 1.0], and also packs sub-clips into
 * compact 16kHz mono PCM WAV bytes for chunked multimodal analysis.
 */
public final class AudioDecoder {

    public static final int TARGET_SAMPLE_RATE = 16000;

    private AudioDecoder() {}

    public static float[] decodeToMono16k(File audioFile) throws Exception {
        if (audioFile == null || !audioFile.exists() || audioFile.length() == 0) {
            throw new IllegalArgumentException("音频文件不存在或为空");
        }
        String name = audioFile.getName().toLowerCase();
        if (name.endsWith(".wav")) {
            return decodeWavToMono16k(audioFile);
        }
        return decodeCompressedToMono16k(audioFile);
    }

    private static float[] decodeWavToMono16k(File wavFile) throws Exception {
        byte[] all = new byte[(int) wavFile.length()];
        try (FileInputStream fis = new FileInputStream(wavFile)) {
            int off = 0;
            while (off < all.length) {
                int r = fis.read(all, off, all.length - off);
                if (r <= 0) break;
                off += r;
            }
        }
        if (all.length < 44) return new float[0];
        ByteBuffer hdr = ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN);
        int channels = hdr.getShort(22) & 0xFFFF;
        int sampleRate = hdr.getInt(24);
        if (channels <= 0) channels = 1;
        if (sampleRate <= 0) sampleRate = TARGET_SAMPLE_RATE;

        // Locate "data" chunk cleanly
        int pos = 12;
        int dataStart = 44;
        int dataLen = all.length - 44;
        while (pos + 8 <= all.length) {
            int sz = hdr.getInt(pos + 4);
            if (all[pos] == 'd' && all[pos + 1] == 'a' && all[pos + 2] == 't' && all[pos + 3] == 'a') {
                dataStart = pos + 8;
                dataLen = Math.min(Math.max(0, sz), all.length - dataStart);
                break;
            }
            pos += 8 + Math.max(0, sz);
        }
        return pcm16BytesToMono16kFloat(all, dataStart, dataLen, sampleRate, channels);
    }

    private static float[] decodeCompressedToMono16k(File audioFile) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        try {
            extractor.setDataSource(audioFile.getAbsolutePath());
            int audioTrack = -1;
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    audioTrack = i;
                    format = f;
                    break;
                }
            }
            if (audioTrack < 0 || format == null) {
                throw new IllegalStateException("未在文件中找到音频轨道: " + audioFile.getName());
            }

            extractor.selectTrack(audioTrack);
            String mime = format.getString(MediaFormat.KEY_MIME);
            int sampleRate = format.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ? format.getInteger(MediaFormat.KEY_SAMPLE_RATE) : TARGET_SAMPLE_RATE;
            int channels = format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 1;

            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(format, null, null, 0);
            codec.start();

            ByteArrayOutputStream pcmOut = new ByteArrayOutputStream(256 * 1024);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean outputDone = false;
            int stallLoops = 0;

            while (!outputDone && stallLoops < 4000) {
                if (!inputDone) {
                    int inIdx = codec.dequeueInputBuffer(10000);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                        if (inBuf != null) {
                            int sz = extractor.readSampleData(inBuf, 0);
                            if (sz < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            } else {
                                long pts = extractor.getSampleTime();
                                codec.queueInputBuffer(inIdx, 0, sz, pts, 0);
                                extractor.advance();
                            }
                        }
                    }
                }

                int outIdx = codec.dequeueOutputBuffer(info, 10000);
                if (outIdx >= 0) {
                    stallLoops = 0;
                    if (info.size > 0) {
                        ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                        if (outBuf != null) {
                            byte[] chunk = new byte[info.size];
                            outBuf.position(info.offset);
                            outBuf.limit(info.offset + info.size);
                            outBuf.get(chunk);
                            pcmOut.write(chunk);
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true;
                    }
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFmt = codec.getOutputFormat();
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    }
                } else {
                    stallLoops++;
                }
            }

            byte[] pcmBytes = pcmOut.toByteArray();
            return pcm16BytesToMono16kFloat(pcmBytes, 0, pcmBytes.length, sampleRate, channels);
        } finally {
            if (codec != null) {
                try { codec.stop(); } catch (Throwable ignored) {}
                try { codec.release(); } catch (Throwable ignored) {}
            }
            try { extractor.release(); } catch (Throwable ignored) {}
        }
    }

    private static float[] pcm16BytesToMono16kFloat(byte[] bytes, int offset, int length, int srcRate, int channels) {
        if (length <= 1) return new float[0];
        int ch = Math.max(1, channels);
        int frameBytes = 2 * ch;
        int frames = length / frameBytes;
        if (frames <= 0) return new float[0];

        float[] mono = new float[frames];
        int p = offset;
        for (int i = 0; i < frames; i++) {
            float sum = 0f;
            for (int c = 0; c < ch; c++) {
                short s = (short) ((bytes[p] & 0xFF) | (bytes[p + 1] << 8));
                sum += s / 32768.0f;
                p += 2;
            }
            mono[i] = sum / ch;
        }

        if (srcRate == TARGET_SAMPLE_RATE || srcRate <= 0) {
            return mono;
        }
        // Fast linear resampling to 16kHz
        double ratio = (double) TARGET_SAMPLE_RATE / (double) srcRate;
        int outLen = Math.max(1, (int) Math.round(frames * ratio));
        float[] resampled = new float[outLen];
        double step = (double) srcRate / (double) TARGET_SAMPLE_RATE;
        for (int i = 0; i < outLen; i++) {
            double srcPos = i * step;
            int idx0 = (int) srcPos;
            if (idx0 >= frames - 1) {
                resampled[i] = mono[frames - 1];
            } else {
                float frac = (float) (srcPos - idx0);
                resampled[i] = mono[idx0] * (1f - frac) + mono[idx0 + 1] * frac;
            }
        }
        return resampled;
    }

    public static float computeRms(float[] samples, int offset, int length) {
        if (samples == null || length <= 0) return 0f;
        int end = Math.min(samples.length, offset + length);
        int n = Math.max(1, end - offset);
        double sumSq = 0.0;
        for (int i = offset; i < end; i++) {
            double v = samples[i];
            sumSq += v * v;
        }
        return (float) Math.sqrt(sumSq / n);
    }

    public static byte[] encodePcm16Wav(float[] samples, int offset, int length, int sampleRate) {
        int end = Math.min(samples.length, offset + length);
        int n = Math.max(0, end - offset);
        int dataSize = n * 2;
        byte[] wav = new byte[44 + dataSize];
        ByteBuffer hdr = ByteBuffer.wrap(wav, 0, 44).order(ByteOrder.LITTLE_ENDIAN);
        hdr.put(new byte[]{'R', 'I', 'F', 'F'});
        hdr.putInt(36 + dataSize);
        hdr.put(new byte[]{'W', 'A', 'V', 'E'});
        hdr.put(new byte[]{'f', 'm', 't', ' '});
        hdr.putInt(16);
        hdr.putShort((short) 1); // PCM
        hdr.putShort((short) 1); // Mono
        hdr.putInt(sampleRate);
        hdr.putInt(sampleRate * 2);
        hdr.putShort((short) 2);
        hdr.putShort((short) 16);
        hdr.put(new byte[]{'d', 'a', 't', 'a'});
        hdr.putInt(dataSize);

        int p = 44;
        for (int i = offset; i < end; i++) {
            float f = samples[i];
            if (f > 1f) f = 1f;
            if (f < -1f) f = -1f;
            short s = (short) Math.round(f * 32767f);
            wav[p++] = (byte) (s & 0xFF);
            wav[p++] = (byte) ((s >> 8) & 0xFF);
        }
        return wav;
    }
}
