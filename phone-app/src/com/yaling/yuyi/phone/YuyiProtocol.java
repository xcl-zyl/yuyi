package com.yaling.yuyi.phone;

import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

public final class YuyiProtocol {

    public static final UUID SERVICE_UUID = UUID.fromString("00007975-0000-1000-8000-00805f9b34fb");
    public static final String SERVICE_NAME = "YuyiSync";

    public static final UUID WATCH_PULL_UUID = UUID.fromString("00007976-0000-1000-8000-00805f9b34fb");
    public static final String WATCH_PULL_NAME = "YuyiWatchPull";

    public static final byte FRAME_HELLO_REQ = 0x01;
    public static final byte FRAME_HELLO_RESP = 0x02;
    public static final byte FRAME_CHUNK_META = 0x03;
    public static final byte FRAME_CHUNK_OFFSET = 0x04;
    public static final byte FRAME_CHUNK_DATA = 0x05;
    public static final byte FRAME_CHUNK_EOF = 0x06;
    public static final byte FRAME_CHUNK_ACK = 0x07;
    public static final byte FRAME_BYE = 0x08;
    // Outer encrypted wrapper used transparently for same-LAN Wi-Fi TCP fast transfer
    public static final byte FRAME_ENCRYPTED = 0x20;

    public static final int MAX_FRAME_LEN = 256 * 1024;
    public static final long MAX_CHUNK_BYTES = 32L * 1024 * 1024;
    public static final long MIN_PHONE_FREE_BYTES = 200L * 1024 * 1024;
    public static final int DATA_BLOCK_SIZE = 4 * 1024;

    public static final class Frame {
        public final byte type;
        public final byte[] payload;

        public Frame(byte type, byte[] payload) {
            this.type = type;
            this.payload = payload;
        }

        public JSONObject asJson() throws Exception {
            if (payload == null || payload.length == 0) {
                return new JSONObject();
            }
            return new JSONObject(new String(payload, StandardCharsets.UTF_8));
        }
    }

    public interface FrameIO {
        void writeJson(byte type, JSONObject json) throws IOException;
        void writeBytes(byte type, byte[] buf, int off, int len) throws IOException;
        void writeBytesBuffered(byte type, byte[] buf, int off, int len) throws IOException;
        void flush() throws IOException;
        Frame readFrame() throws IOException;
    }

    /** Direct framing for system-bonded Bluetooth RFCOMM connections. */
    public static final class PlainFrameIO implements FrameIO {
        private final DataInputStream in;
        private final DataOutputStream out;

        public PlainFrameIO(DataInputStream in, DataOutputStream out) {
            this.in = in;
            this.out = out;
        }

        @Override
        public void writeJson(byte type, JSONObject json) throws IOException {
            YuyiProtocol.writeJson(out, type, json);
        }

        @Override
        public void writeBytes(byte type, byte[] buf, int off, int len) throws IOException {
            YuyiProtocol.writeBytes(out, type, buf, off, len);
        }

        @Override
        public void writeBytesBuffered(byte type, byte[] buf, int off, int len) throws IOException {
            YuyiProtocol.writeBytesBuffered(out, type, buf, off, len);
        }

        @Override
        public void flush() throws IOException {
            out.flush();
        }

        @Override
        public Frame readFrame() throws IOException {
            return YuyiProtocol.readFrame(in);
        }
    }

    /**
     * Transparent AES-256-GCM frame wrapper for same-LAN Wi-Fi TCP fast transfer.
     * Uses directional strictly-monotonic sequence nonces + AAD to block tampering and replay.
     */
    public static final class AesGcmFrameIO implements FrameIO {
        private static final int GCM_TAG_BITS = 128;
        private static final int NONCE_LEN = 12;
        private static final int AAD_LEN = 9;
        private static final byte DIR_CLIENT_TO_SERVER = 0x01;
        private static final byte DIR_SERVER_TO_CLIENT = 0x02;

        private final DataInputStream in;
        private final DataOutputStream out;
        private final SecretKeySpec keySpec;
        private final byte txDir;
        private final byte rxDir;
        private long txSeq = 0L;
        private long rxSeq = 0L;

        public AesGcmFrameIO(DataInputStream in, DataOutputStream out, byte[] key32, boolean clientInitiated) {
            if (key32 == null || key32.length != 32) {
                throw new IllegalArgumentException("AES-256-GCM key must be 32 bytes");
            }
            this.in = in;
            this.out = out;
            this.keySpec = new SecretKeySpec(key32, "AES");
            this.txDir = clientInitiated ? DIR_CLIENT_TO_SERVER : DIR_SERVER_TO_CLIENT;
            this.rxDir = clientInitiated ? DIR_SERVER_TO_CLIENT : DIR_CLIENT_TO_SERVER;
        }

        @Override
        public void writeJson(byte type, JSONObject json) throws IOException {
            byte[] bytes = json != null ? json.toString().getBytes(StandardCharsets.UTF_8) : new byte[0];
            writeBytes(type, bytes, 0, bytes.length);
        }

        @Override
        public void writeBytes(byte type, byte[] buf, int off, int len) throws IOException {
            writeEncrypted(type, buf, off, len, true);
        }

        @Override
        public void writeBytesBuffered(byte type, byte[] buf, int off, int len) throws IOException {
            writeEncrypted(type, buf, off, len, false);
        }

        private synchronized void writeEncrypted(byte type, byte[] buf, int off, int len, boolean flush) throws IOException {
            if (len < 0 || len > MAX_FRAME_LEN - 32) {
                throw new IOException("Frame payload too large: " + len);
            }
            long seq = txSeq++;
            byte[] plain = new byte[1 + len];
            plain[0] = type;
            if (len > 0) {
                System.arraycopy(buf, off, plain, 1, len);
            }
            byte[] nonce = buildNonce(txDir, seq);
            byte[] aad = buildAad(txDir, seq);
            byte[] cipherText;
            try {
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.ENCRYPT_MODE, keySpec, new GCMParameterSpec(GCM_TAG_BITS, nonce));
                cipher.updateAAD(aad);
                cipherText = cipher.doFinal(plain);
            } catch (Exception e) {
                throw new IOException("AES-GCM encrypt failed", e);
            }
            byte[] packet = new byte[8 + cipherText.length];
            ByteBuffer.wrap(packet).putLong(seq).put(cipherText);
            out.writeByte(FRAME_ENCRYPTED);
            out.writeInt(packet.length);
            out.write(packet);
            if (flush) {
                out.flush();
            }
        }

        @Override
        public synchronized void flush() throws IOException {
            out.flush();
        }

        @Override
        public synchronized Frame readFrame() throws IOException {
            Frame outer = YuyiProtocol.readFrame(in);
            if (outer.type != FRAME_ENCRYPTED) {
                throw new IOException("Expected encrypted LAN frame, got type: " + outer.type);
            }
            if (outer.payload == null || outer.payload.length < 8 + 1 + 16) {
                throw new IOException("Truncated encrypted LAN frame");
            }
            ByteBuffer bb = ByteBuffer.wrap(outer.payload);
            long seq = bb.getLong();
            if (seq != rxSeq) {
                throw new IOException("Unexpected LAN frame sequence: " + seq + " (expected " + rxSeq + ")");
            }
            byte[] cipherText = new byte[outer.payload.length - 8];
            bb.get(cipherText);
            byte[] nonce = buildNonce(rxDir, seq);
            byte[] aad = buildAad(rxDir, seq);
            byte[] plain;
            try {
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, keySpec, new GCMParameterSpec(GCM_TAG_BITS, nonce));
                cipher.updateAAD(aad);
                plain = cipher.doFinal(cipherText);
            } catch (Exception e) {
                throw new IOException("AES-GCM decrypt/auth failed", e);
            }
            rxSeq++;
            if (plain.length < 1) {
                throw new IOException("Empty decrypted frame");
            }
            byte innerType = plain[0];
            byte[] innerPayload = new byte[plain.length - 1];
            if (innerPayload.length > 0) {
                System.arraycopy(plain, 1, innerPayload, 0, innerPayload.length);
            }
            return new Frame(innerType, innerPayload);
        }

        private static byte[] buildNonce(byte dir, long seq) {
            byte[] nonce = new byte[NONCE_LEN];
            nonce[0] = dir;
            ByteBuffer.wrap(nonce, 4, 8).putLong(seq);
            return nonce;
        }

        private static byte[] buildAad(byte dir, long seq) {
            byte[] aad = new byte[AAD_LEN];
            aad[0] = dir;
            ByteBuffer.wrap(aad, 1, 8).putLong(seq);
            return aad;
        }
    }

    public static void writeJson(DataOutputStream out, byte type, JSONObject json) throws IOException {
        byte[] bytes = json != null ? json.toString().getBytes(StandardCharsets.UTF_8) : new byte[0];
        writeBytes(out, type, bytes, 0, bytes.length);
    }

    public static void writeBytes(DataOutputStream out, byte type, byte[] buf, int off, int len) throws IOException {
        out.writeByte(type);
        out.writeInt(len);
        if (len > 0) {
            out.write(buf, off, len);
        }
        out.flush();
    }

    public static void writeBytesBuffered(DataOutputStream out, byte type, byte[] buf, int off, int len) throws IOException {
        out.writeByte(type);
        out.writeInt(len);
        if (len > 0) {
            out.write(buf, off, len);
        }
    }

    public static boolean isValidChunkId(String chunkId) {
        if (chunkId == null || chunkId.length() < 8 || chunkId.length() > 64) return false;
        for (int i = 0; i < chunkId.length(); i++) {
            char c = chunkId.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-';
            if (!ok) return false;
        }
        return true;
    }

    public static boolean isValidSha256Hex(String sha) {
        if (sha == null || sha.length() != 64) return false;
        for (int i = 0; i < 64; i++) {
            char c = sha.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex) return false;
        }
        return true;
    }

    /**
     * Resolves a validated chunk file (<chunkId><suffix>) strictly inside baseDir,
     * blocking path traversal and symlink escape.
     */
    public static File resolveSafeChunkFile(File baseDir, String chunkId, String suffix) throws IOException {
        if (!isValidChunkId(chunkId)) {
            throw new SecurityException("Invalid chunk_id format");
        }
        if (suffix == null || suffix.contains("/") || suffix.contains("\\") || suffix.contains("..")) {
            throw new SecurityException("Invalid file suffix");
        }
        File canonBase = baseDir.getCanonicalFile();
        File candidate = new File(canonBase, chunkId + suffix).getCanonicalFile();
        String basePrefix = canonBase.getPath() + File.separator;
        if (!candidate.getPath().startsWith(basePrefix)) {
            throw new SecurityException("Chunk path escapes storage directory");
        }
        return candidate;
    }

    public static Frame readFrame(DataInputStream in) throws IOException {
        byte type = in.readByte();
        int len = in.readInt();
        if (len < 0 || len > MAX_FRAME_LEN) {
            throw new IOException("Invalid frame length: " + len);
        }
        byte[] payload = new byte[len];
        if (len > 0) {
            in.readFully(payload);
        }
        return new Frame(type, payload);
    }

    public static String toHex(byte[] bytes) {
        if (bytes == null) return "";
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b & 0xff));
        }
        return sb.toString();
    }

    public static byte[] fromHex(String hex) {
        if (hex == null || (hex.length() & 1) != 0) return null;
        int len = hex.length() / 2;
        byte[] out = new byte[len];
        for (int i = 0; i < len; i++) {
            int hi = Character.digit(hex.charAt(i * 2), 16);
            int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) return null;
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    public static String sha256File(File file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[16384];
        try (FileInputStream fis = new FileInputStream(file)) {
            int n;
            while ((n = fis.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
        }
        return toHex(md.digest());
    }

    public static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
        return String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
    }

    public static String formatDuration(long ms) {
        long sec = Math.max(0, ms / 1000);
        long h = sec / 3600;
        long m = (sec % 3600) / 60;
        long s = sec % 60;
        if (h > 0) return String.format(Locale.US, "%02d:%02d:%02d", h, m, s);
        return String.format(Locale.US, "%02d:%02d", m, s);
    }

    public static String dateKey(long ms) {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(ms));
    }

    public static String hhmm(long ms) {
        return new SimpleDateFormat("HH:mm", Locale.US).format(new Date(ms));
    }

    public static String hhmmss(long ms) {
        return new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date(ms));
    }
}
