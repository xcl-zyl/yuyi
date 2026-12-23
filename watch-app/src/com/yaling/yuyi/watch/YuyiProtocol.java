package com.yaling.yuyi.watch;

import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.UUID;

public final class YuyiProtocol {

    // Phone RFCOMM server (Watch -> Phone push)
    public static final UUID SERVICE_UUID = UUID.fromString("00007975-0000-1000-8000-00805f9b34fb");
    public static final String SERVICE_NAME = "YuyiSync";

    // Watch RFCOMM server (Phone -> Watch active pull / instant wake)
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

    public static final int MAX_FRAME_LEN = 2 * 1024 * 1024;
    // 4KB small blocks keep Classic BT RFCOMM responsive and update idle timers smoothly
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

    public static String sha256File(File file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[16384];
        try (FileInputStream fis = new FileInputStream(file)) {
            int n;
            while ((n = fis.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
        }
        byte[] digest = md.digest();
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(String.format(Locale.US, "%02x", b & 0xff));
        }
        return sb.toString();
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
        if (h > 0) {
            return String.format(Locale.US, "%02d:%02d:%02d", h, m, s);
        }
        return String.format(Locale.US, "%02d:%02d", m, s);
    }
}
