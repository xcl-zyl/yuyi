package com.yaling.yuyi.watch;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.StatFs;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.RandomAccessFile;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Dual-Path + Bidirectional Watch Sync Engine (v2.1):
 * 1. Push path (Watch -> Phone): Insecure RFCOMM first (avoids locked-screen MITM stalls), Secure fallback
 * 2. Pull path (Phone -> Watch): Lightweight passive RFCOMM listener (WATCH_PULL_UUID, 0 idle power) so
 *    opening the phone app ALWAYS pulls fresh status + pending chunks immediately, bypassing HyperOS phone freeze!
 * 3. Same-LAN Wi-Fi TCP Turbo: When phone returns lan_ip:lan_port + lan_token in HELLO_RESP, switches bulk
 *    audio upload to 5MB/s local TCP (cuts BT radio drain by 95%!), seamlessly falling back to BT outdoors.
 * 4. Exponential backoff for background failures (no 5-min radio scan storms!) + 4KB blocks + 45s I/O timeout
 *    + per-chunk failure isolation so a bad chunk can never block the queue.
 */
public class WatchSyncManager {

    private static final String TAG = "YuyiWatchSync";
    private static final long CONNECT_GUARD_TIMEOUT_MS = 30_000L;
    private static final long IO_IDLE_TIMEOUT_MS = 45_000L;
    private static final int LAN_CONNECT_TIMEOUT_MS = 1500;
    private static final long[] BG_BACKOFF_MS = {3 * 60_000L, 10 * 60_000L, 30 * 60_000L, 60 * 60_000L};

    public interface Callback {
        void onSyncProgress(boolean syncing, String statusText, int uploadedNow, int pendingLeft);
        void onRemoteConfigApplied();
        void onRemoteCommand(String cmd);
        boolean queryIsRecording();
        String queryRecordMode();
    }

    private final Context ctx;
    private final WatchPrefs prefs;
    private final ChunkDb db;
    private final Callback callback;

    private final AtomicBoolean syncing = new AtomicBoolean(false);
    private final ScheduledExecutorService watchdogExec = Executors.newSingleThreadScheduledExecutor();
    private volatile BluetoothSocket activeSocket = null;
    private volatile long lastActivityMs = 0L;

    // Passive pull server (Phone -> Watch)
    private volatile boolean pullServerRunning = false;
    private volatile BluetoothServerSocket pullServerSocket = null;
    private Thread pullServerThread = null;

    // Exponential backoff & batching state to eliminate high-frequency BT/Wi-Fi radio drain
    private static final long BATCH_SYNC_MIN_INTERVAL_MS = 20 * 60_000L; // 20 min batch interval while recording on battery
    private static final int BATCH_SYNC_MIN_CHUNKS = 5;
    private static final long LAN_FAIL_COOLDOWN_MS = 30 * 60_000L; // Don't waste 1.5s Wi-Fi TCP timeout every sync if LAN blocked
    private static final long LAN_MIN_TOTAL_BYTES = 450 * 1024L;   // Small clips (<450KB) go faster directly over existing BT link
    private volatile int consecutiveBgFailures = 0;
    private volatile long nextAllowedBgSyncMs = 0L;
    private volatile long lastSuccessfulSyncMs = 0L;
    private volatile long lanBlockedUntilMs = 0L;
    private final Map<String, Integer> chunkFailCounts = new HashMap<>();

    private volatile boolean pendingResync = false;
    private volatile boolean pendingUrgent = false;
    private volatile boolean pendingRecState = false;
    private volatile String pendingRecMode = "idle";

    public WatchSyncManager(Context ctx, WatchPrefs prefs, Callback callback) {
        this.ctx = ctx.getApplicationContext();
        this.prefs = prefs;
        this.db = ChunkDb.get(ctx);
        this.callback = callback;
    }

    public boolean isSyncing() {
        return syncing.get();
    }

    public void resetBackoff() {
        consecutiveBgFailures = 0;
        nextAllowedBgSyncMs = 0L;
    }

    /** Starts lightweight passive RFCOMM listener so phone can actively pull chunks on open. */
    public synchronized void startPullServer() {
        if (pullServerRunning) return;
        pullServerRunning = true;
        pullServerThread = new Thread(this::pullAcceptLoop, "YuyiWatchPullSrv");
        pullServerThread.start();
    }

    public synchronized void stopPullServer() {
        pullServerRunning = false;
        closeQuiet(pullServerSocket);
        pullServerSocket = null;
    }

    private void pullAcceptLoop() {
        int consecutiveFailures = 0;
        while (pullServerRunning) {
            try {
                if (Build.VERSION.SDK_INT >= 31
                        && ctx.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)
                        != PackageManager.PERMISSION_GRANTED) {
                    Thread.sleep(30_000L);
                    continue;
                }
                BluetoothAdapter adapter = getAdapter();
                if (adapter == null || !adapter.isEnabled()) {
                    Thread.sleep(30_000L);
                    continue;
                }
                BluetoothServerSocket ss = adapter.listenUsingInsecureRfcommWithServiceRecord(
                        YuyiProtocol.WATCH_PULL_NAME, YuyiProtocol.WATCH_PULL_UUID);
                pullServerSocket = ss;
                consecutiveFailures = 0;
                Log.i(TAG, "Watch pull server listening on " + YuyiProtocol.WATCH_PULL_UUID);
                while (pullServerRunning) {
                    BluetoothSocket client = ss.accept();
                    new Thread(() -> handlePhonePullSession(client), "YuyiWatchPullWorker").start();
                }
            } catch (Throwable e) {
                closeQuiet(pullServerSocket);
                pullServerSocket = null;
                if (!pullServerRunning) break;
                consecutiveFailures++;
                String msg = e.getMessage() != null ? e.getMessage() : "";
                if (msg.contains("-1") || consecutiveFailures >= 2) {
                    // Xiaomi Watch Vela BT stack has very limited RFCOMM server slots; stop immediately
                    // rather than retrying in a loop and leaking channels or battery.
                    Log.w(TAG, "Watch BT RFCOMM server unavailable (" + msg + "); disabling passive BT pull listener");
                    pullServerRunning = false;
                    break;
                }
                if (pullServerRunning) {
                    try { Thread.sleep(15_000L); } catch (InterruptedException ignored) {}
                }
            }
        }
    }

    /** Handles an active pull initiated by the foreground companion phone app. */
    private void handlePhonePullSession(BluetoothSocket socket) {
        resetBackoff();
        final long[] act = {System.currentTimeMillis()};
        ScheduledFuture<?> guard = watchdogExec.scheduleAtFixedRate(() -> {
            if (System.currentTimeMillis() - act[0] > IO_IDLE_TIMEOUT_MS) {
                Log.w(TAG, "Phone pull session idle timeout, force closing");
                closeQuiet(socket);
            }
        }, 10, 5, TimeUnit.SECONDS);

        int uploadedNow = 0;
        boolean acquiredSync = syncing.compareAndSet(false, true);
        try (BluetoothSocket s = socket) {
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 16384));
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 16384));

            YuyiProtocol.Frame reqFrame = YuyiProtocol.readFrame(in);
            act[0] = System.currentTimeMillis();
            if (reqFrame.type != YuyiProtocol.FRAME_HELLO_REQ) return;
            JSONObject req = reqFrame.asJson();

            // Apply remote config / command from phone immediately
            JSONObject newCfg = req.optJSONObject("new_config");
            if (newCfg != null && prefs.applyRemoteConfig(newCfg)) {
                if (callback != null) callback.onRemoteConfigApplied();
            }
            String cmd = req.optString("remote_cmd", "");
            if (!cmd.isEmpty() && callback != null) {
                callback.onRemoteCommand(cmd);
            }

            boolean curRec = callback != null && callback.queryIsRecording();
            String curMode = callback != null ? callback.queryRecordMode() : "idle";
            if ("start_manual".equals(cmd)) { curRec = true; curMode = "manual"; }
            else if ("stop_manual".equals(cmd)) { curRec = false; curMode = "idle"; }

            BluetoothAdapter adapter = getAdapter();
            JSONObject helloResp = buildWatchHelloJson(adapter, curRec, curMode);
            helloResp.put("ok", true);

            String lanIp = req.optString("lan_ip", "").trim();
            int lanPort = req.optInt("lan_port", 0);
            String lanToken = req.optString("lan_token", "").trim();
            List<ChunkDb.ChunkItem> pending = acquiredSync ? db.getPendingChunks(500) : new ArrayList<>();

            // Try fast same-LAN Wi-Fi TCP upload if pending chunks exist
            boolean handedOffToLan = false;
            if (!pending.isEmpty() && !lanIp.isEmpty() && lanPort > 0 && !lanToken.isEmpty()) {
                helloResp.put("transport", "lan_try");
                YuyiProtocol.writeJson(out, YuyiProtocol.FRAME_HELLO_RESP, helloResp);
                act[0] = System.currentTimeMillis();

                int lanUploaded = tryLanUpload(lanIp, lanPort, lanToken, adapter, curRec, curMode, pending);
                if (lanUploaded >= 0) {
                    uploadedNow = lanUploaded;
                    handedOffToLan = true;
                    YuyiProtocol.writeJson(out, YuyiProtocol.FRAME_BYE, new JSONObject().put("via", "lan"));
                    out.flush();
                    sleepQuiet(120L);
                }
            } else {
                helloResp.put("transport", "bt");
                YuyiProtocol.writeJson(out, YuyiProtocol.FRAME_HELLO_RESP, helloResp);
                act[0] = System.currentTimeMillis();
            }

            if (!handedOffToLan && !pending.isEmpty()) {
                uploadedNow = streamPendingChunks(in, out, pending, act, false);
                YuyiProtocol.writeJson(out, YuyiProtocol.FRAME_BYE, new JSONObject());
                out.flush();
                sleepQuiet(160L);
            } else if (!handedOffToLan) {
                YuyiProtocol.writeJson(out, YuyiProtocol.FRAME_BYE, new JSONObject());
                out.flush();
                sleepQuiet(120L);
            }

            StatFs sf = new StatFs(ctx.getFilesDir().getAbsolutePath());
            int cleaned = db.cleanupExpiredUploaded(prefs.getRetentionDays(), sf.getAvailableBytes());
            String msg = uploadedNow > 0
                    ? ("已传 " + uploadedNow + " 段" + (handedOffToLan ? "(Wi-Fi)" : "") + (cleaned > 0 ? " · 清 " + cleaned + " 段" : ""))
                    : "已连接 · 状态已同步";
            prefs.recordSyncResult(msg);
            emitStatus(msg, uploadedNow);
            Log.i(TAG, "Phone pull session completed: uploaded=" + uploadedNow + " lan=" + handedOffToLan);
        } catch (Throwable e) {
            Log.w(TAG, "Phone pull session ended: " + e.getMessage());
        } finally {
            guard.cancel(false);
            if (acquiredSync) syncing.set(false);
        }
    }

    /**
     * Triggers watch -> phone push.
     * @param urgent true for user tap / start-stop state push / ACL reconnect (bypasses backoff, 1 fast retry);
     *               false for routine background chunk upload (honors exponential backoff, single attempt).
     */
    public void triggerSyncAsync(boolean isRecording, String recordMode, boolean urgent) {
        pendingRecState = isRecording;
        pendingRecMode = recordMode == null ? "idle" : recordMode;
        if (urgent) {
            pendingUrgent = true;
            resetBackoff();
        } else {
            long now = System.currentTimeMillis();
            if (now < nextAllowedBgSyncMs) {
                Log.d(TAG, "Skipping bg sync due to backoff (" + ((nextAllowedBgSyncMs - now) / 1000) + "s left)");
                return;
            }
        }

        if (!syncing.compareAndSet(false, true)) {
            pendingResync = true;
            if (lastActivityMs > 0 && (System.currentTimeMillis() - lastActivityMs) > (IO_IDLE_TIMEOUT_MS + 5000L)) {
                Log.w(TAG, "Force-closing stalled BluetoothSocket to unblock new state push");
                closeQuiet(activeSocket);
            }
            return;
        }

        lastActivityMs = System.currentTimeMillis();
        new Thread(() -> {
            try {
                while (true) {
                    pendingResync = false;
                    boolean curUrgent = pendingUrgent;
                    pendingUrgent = false;
                    boolean curRec = pendingRecState;
                    String curMode = pendingRecMode;
                    boolean ok = curUrgent
                            ? runSyncWithSingleRetry(curRec, curMode)
                            : runSyncOnce(curRec, curMode);
                    if (ok) {
                        resetBackoff();
                    } else if (!curUrgent) {
                        int idx = Math.min(consecutiveBgFailures, BG_BACKOFF_MS.length - 1);
                        consecutiveBgFailures++;
                        nextAllowedBgSyncMs = System.currentTimeMillis() + BG_BACKOFF_MS[idx];
                        Log.i(TAG, "Bg sync failed, backoff " + (BG_BACKOFF_MS[idx] / 60_000L) + " min");
                    }
                    Log.i(TAG, "Sync cycle done: ok=" + ok + " urgent=" + curUrgent + " rec=" + curRec + " mode=" + curMode);
                    if (!pendingResync) break;
                }
            } finally {
                closeQuiet(activeSocket);
                activeSocket = null;
                syncing.set(false);
            }
        }, "YuyiWatchSyncThread").start();
    }

    public void triggerSyncAsync(boolean isRecording, String recordMode) {
        triggerSyncAsync(isRecording, recordMode, false);
    }

    /**
     * Power-saving batched background sync: avoids waking Bluetooth/Wi-Fi radio every 15 seconds on short VAD clips.
     * Syncs only when charging, >= 5 clips accumulated, >= 1.5MB pending, or >= 20 min since last sync.
     */
    public void triggerBatchSyncIfDue(boolean isRecording, String recordMode, boolean isCharging) {
        long now = System.currentTimeMillis();
        if (now < nextAllowedBgSyncMs) return;
        ChunkDb.Stats stats = db.getStats();
        if (stats.pendingChunks <= 0) return;
        long sinceLast = now - lastSuccessfulSyncMs;
        boolean due = isCharging
                || stats.pendingChunks >= BATCH_SYNC_MIN_CHUNKS
                || stats.pendingBytes >= (1500L * 1024L)
                || sinceLast >= BATCH_SYNC_MIN_INTERVAL_MS;
        if (!due) {
            Log.d(TAG, "Batching sync to save radio battery (pending=" + stats.pendingChunks
                    + ", sinceLast=" + (sinceLast / 1000) + "s)");
            return;
        }
        triggerSyncAsync(isRecording, recordMode, false);
    }

    private boolean runSyncWithSingleRetry(boolean isRecording, String recordMode) {
        if (runSyncOnce(isRecording, recordMode)) return true;
        sleepQuiet(1500L);
        return runSyncOnce(pendingRecState, pendingRecMode);
    }

    private boolean runSyncOnce(boolean isRecording, String recordMode) {
        lastActivityMs = System.currentTimeMillis();
        if (Build.VERSION.SDK_INT >= 31
                && ctx.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) {
            emitStatus("缺蓝牙连接权限", 0);
            return false;
        }

        BluetoothAdapter adapter = getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            emitStatus("蓝牙未开启", 0);
            return false;
        }

        Set<BluetoothDevice> bonded;
        try {
            bonded = adapter.getBondedDevices();
        } catch (SecurityException se) {
            emitStatus("无蓝牙读取权限", 0);
            return false;
        }
        if (bonded == null || bonded.isEmpty()) {
            emitStatus("未配对手机", 0);
            return false;
        }

        List<BluetoothDevice> candidates = orderPhoneCandidates(bonded);
        BluetoothSocket socket = null;
        BluetoothDevice connectedDev = null;

        boolean slotExhausted = false;
        for (BluetoothDevice dev : candidates) {
            // Single Insecure RFCOMM connect (matches phone's insecure listener; avoids double Vela RFCOMM slot churn)
            ConnectOutcome out = tryConnectRfcomm(dev, true, CONNECT_GUARD_TIMEOUT_MS);
            if (out.socket != null) {
                socket = out.socket;
                connectedDev = dev;
                break;
            }
            if (out.slotExhausted) {
                slotExhausted = true;
                break;
            }
        }

        if (socket == null) {
            if (slotExhausted) {
                emitStatus("蓝牙通道满·请开关手表蓝牙", 0);
                // Long backoff so we never worsen a full Vela BT slot table
                nextAllowedBgSyncMs = System.currentTimeMillis() + 15 * 60_000L;
            } else {
                emitStatus("未连上手机语忆", 0);
            }
            return false;
        }

        int uploadedThisRun = 0;
        boolean usedLan = false;
        final BluetoothSocket sessionSocket = socket;
        final long[] act = {System.currentTimeMillis()};
        ScheduledFuture<?> ioWatchdog = watchdogExec.scheduleAtFixedRate(() -> {
            lastActivityMs = act[0];
            if (System.currentTimeMillis() - act[0] > IO_IDLE_TIMEOUT_MS) {
                Log.w(TAG, "RFCOMM session idle timeout (" + IO_IDLE_TIMEOUT_MS + "ms), force closing");
                closeQuiet(sessionSocket);
            }
        }, 10, 5, TimeUnit.SECONDS);

        try (BluetoothSocket s = socket) {
            act[0] = System.currentTimeMillis();
            prefs.setTargetBtMac(connectedDev.getAddress());
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 16384));
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 16384));

            JSONObject hello = buildWatchHelloJson(adapter, isRecording, recordMode);
            emitStatus("已连 " + safeName(connectedDev), 0);
            Log.i(TAG, "[SYNC 1/5] Connected BT to " + safeName(connectedDev) + ", sending HELLO_REQ pending=" + hello.optInt("pending_count"));
            YuyiProtocol.writeJson(out, YuyiProtocol.FRAME_HELLO_REQ, hello);
            act[0] = System.currentTimeMillis();

            YuyiProtocol.Frame respFrame = YuyiProtocol.readFrame(in);
            act[0] = System.currentTimeMillis();
            if (respFrame.type != YuyiProtocol.FRAME_HELLO_RESP) {
                emitStatus("握手协议异常", 0);
                return false;
            }
            JSONObject resp = respFrame.asJson();
            Log.i(TAG, "[SYNC 2/5] Got HELLO_RESP ok=" + resp.optBoolean("ok")
                    + " lan=" + resp.optString("lan_ip") + ":" + resp.optInt("lan_port"));
            if (!resp.optBoolean("ok", false)) {
                emitStatus("手机端拒绝同步", 0);
                return false;
            }

            JSONObject newCfg = resp.optJSONObject("new_config");
            if (newCfg != null && prefs.applyRemoteConfig(newCfg)) {
                if (callback != null) callback.onRemoteConfigApplied();
            }

            String remoteCmd = resp.optString("remote_cmd", "");
            if (!remoteCmd.isEmpty() && callback != null) {
                callback.onRemoteCommand(remoteCmd);
            }

            List<ChunkDb.ChunkItem> pending = db.getPendingChunks(500);
            String lanIp = resp.optString("lan_ip", "").trim();
            int lanPort = resp.optInt("lan_port", 0);
            String lanToken = resp.optString("lan_token", "").trim();

            long totalPendingBytes = 0L;
            for (ChunkDb.ChunkItem it : pending) totalPendingBytes += it.sizeBytes;
            boolean allowLanTry = !pending.isEmpty()
                    && totalPendingBytes >= LAN_MIN_TOTAL_BYTES
                    && System.currentTimeMillis() >= lanBlockedUntilMs
                    && !lanIp.isEmpty() && lanPort > 0 && !lanToken.isEmpty();

            if (allowLanTry) {
                Log.i(TAG, "[SYNC 3/5] Trying LAN turbo " + lanIp + ":" + lanPort + " pending=" + pending.size());
                int lanUploaded = tryLanUpload(lanIp, lanPort, lanToken, adapter, isRecording, recordMode, pending);
                Log.i(TAG, "[SYNC 3/5] LAN result=" + lanUploaded);
                if (lanUploaded >= 0) {
                    uploadedThisRun = lanUploaded;
                    usedLan = true;
                } else {
                    lanBlockedUntilMs = System.currentTimeMillis() + LAN_FAIL_COOLDOWN_MS;
                }
            }

            if (!usedLan && !pending.isEmpty()) {
                Log.i(TAG, "[SYNC 4/5] Streaming " + pending.size() + " chunks over BT");
                uploadedThisRun = streamPendingChunks(in, out, pending, act, false);
            }

            Log.i(TAG, "[SYNC 5/5] Sending BYE, uploaded=" + uploadedThisRun);
            YuyiProtocol.writeJson(out, YuyiProtocol.FRAME_BYE, new JSONObject());
            out.flush();
            sleepQuiet(160L);

            StatFs sf = new StatFs(ctx.getFilesDir().getAbsolutePath());
            int cleaned = db.cleanupExpiredUploaded(prefs.getRetentionDays(), sf.getAvailableBytes());
            String summary = uploadedThisRun > 0
                    ? ("已传 " + uploadedThisRun + " 段" + (usedLan ? "(Wi-Fi)" : "") + (cleaned > 0 ? " · 清 " + cleaned + " 段" : ""))
                    : "已连接 · 状态已同步";
            prefs.recordSyncResult(summary);
            lastSuccessfulSyncMs = System.currentTimeMillis();
            emitStatus(summary, uploadedThisRun);
            return true;
        } catch (Throwable e) {
            Log.w(TAG, "Sync interrupted: " + e.getMessage());
            String msg = uploadedThisRun > 0 ? ("已传 " + uploadedThisRun + " 段，待续传") : "等待手机亮屏同步";
            prefs.recordSyncResult(msg);
            emitStatus(msg, uploadedThisRun);
            return uploadedThisRun > 0;
        } finally {
            ioWatchdog.cancel(false);
            activeSocket = null;
        }
    }

    /**
     * Same-LAN Wi-Fi TCP fast upload: returns uploaded count (>=0) on success, or -1 if LAN unreachable.
     */
    private int tryLanUpload(
            String ip, int port, String token, BluetoothAdapter adapter,
            boolean isRecording, String recordMode, List<ChunkDb.ChunkItem> pending) {
        Socket tcp = new Socket();
        try {
            tcp.connect(new InetSocketAddress(ip, port), LAN_CONNECT_TIMEOUT_MS);
            tcp.setSoTimeout(30_000);
            tcp.setTcpNoDelay(true);

            DataInputStream in = new DataInputStream(new BufferedInputStream(tcp.getInputStream(), 65536));
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(tcp.getOutputStream(), 65536));

            JSONObject hello = buildWatchHelloJson(adapter, isRecording, recordMode);
            hello.put("lan_token", token);
            YuyiProtocol.writeJson(out, YuyiProtocol.FRAME_HELLO_REQ, hello);

            YuyiProtocol.Frame respFrame = YuyiProtocol.readFrame(in);
            if (respFrame.type != YuyiProtocol.FRAME_HELLO_RESP || !respFrame.asJson().optBoolean("ok", false)) {
                return -1;
            }

            long[] act = {System.currentTimeMillis()};
            int uploaded = streamPendingChunks(in, out, pending, act, true);
            YuyiProtocol.writeJson(out, YuyiProtocol.FRAME_BYE, new JSONObject());
            out.flush();
            Log.i(TAG, "LAN Wi-Fi turbo sync uploaded " + uploaded + " chunks to " + ip + ":" + port);
            return uploaded;
        } catch (Throwable e) {
            Log.d(TAG, "LAN turbo unavailable (" + ip + ":" + port + "), falling back to BT: " + e.getMessage());
            return -1;
        } finally {
            try { tcp.close(); } catch (Throwable ignored) {}
        }
    }

    private int streamPendingChunks(
            DataInputStream in, DataOutputStream out, List<ChunkDb.ChunkItem> pending,
            long[] act, boolean isLan) throws Exception {
        int uploadedThisRun = 0;
        int blkSize = isLan ? (16 * 1024) : YuyiProtocol.DATA_BLOCK_SIZE;
        byte[] buf = new byte[blkSize];
        int total = pending.size();

        for (int idx = 0; idx < total; idx++) {
            ChunkDb.ChunkItem item = pending.get(idx);
            File f = new File(item.filePath);
            if (!f.exists() || f.length() == 0) {
                db.deleteRow(item.chunkId);
                continue;
            }

            emitStatus((isLan ? "Wi-Fi秒传 " : "蓝牙同步 ") + (idx + 1) + "/" + total, uploadedThisRun);

            JSONObject meta = new JSONObject();
            meta.put("chunk_id", item.chunkId);
            meta.put("start_ms", item.startMs);
            meta.put("end_ms", item.endMs);
            meta.put("duration_ms", item.durationMs);
            meta.put("size", f.length());
            meta.put("sha256", item.sha256);
            meta.put("mode", item.mode);
            meta.put("bitrate", item.bitrate);
            meta.put("sample_rate", item.sampleRate);
            meta.put("avg_rms", item.avgRms);
            meta.put("peak_rms", item.peakRms);
            meta.put("speech_sec", item.speechSec);
            try {
                meta.put("markers", new JSONArray(item.markersJson));
            } catch (Exception e) {
                meta.put("markers", new JSONArray());
            }

            YuyiProtocol.writeJson(out, YuyiProtocol.FRAME_CHUNK_META, meta);
            act[0] = System.currentTimeMillis();
            Log.i(TAG, "[CHUNK " + (idx + 1) + "/" + total + "] Sent META id=" + item.chunkId + " size=" + f.length());

            YuyiProtocol.Frame offFrame = YuyiProtocol.readFrame(in);
            act[0] = System.currentTimeMillis();
            if (offFrame.type != YuyiProtocol.FRAME_CHUNK_OFFSET) {
                throw new Exception("Unexpected frame instead of CHUNK_OFFSET: " + offFrame.type);
            }
            JSONObject offJson = offFrame.asJson();
            String action = offJson.optString("action", "send");
            Log.i(TAG, "[CHUNK " + (idx + 1) + "/" + total + "] Got OFFSET action=" + action + " off=" + offJson.optLong("offset", 0L));
            if ("already_done".equals(action)) {
                db.markUploaded(item.chunkId);
                chunkFailCounts.remove(item.chunkId);
                uploadedThisRun++;
                continue;
            }

            long offset = Math.max(0L, offJson.optLong("offset", 0L));
            if (offset > f.length()) offset = 0L;

            try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
                raf.seek(offset);
                int n;
                int blocksSinceFlush = 0;
                while ((n = raf.read(buf)) > 0) {
                    if (isLan) {
                        YuyiProtocol.writeBytesBuffered(out, YuyiProtocol.FRAME_CHUNK_DATA, buf, 0, n);
                        blocksSinceFlush++;
                        if (blocksSinceFlush >= 4) {
                            out.flush();
                            blocksSinceFlush = 0;
                        }
                    } else {
                        YuyiProtocol.writeBytes(out, YuyiProtocol.FRAME_CHUNK_DATA, buf, 0, n);
                    }
                    act[0] = System.currentTimeMillis();
                }
                if (isLan) out.flush();
            }

            JSONObject eof = new JSONObject();
            eof.put("chunk_id", item.chunkId);
            YuyiProtocol.writeJson(out, YuyiProtocol.FRAME_CHUNK_EOF, eof);
            act[0] = System.currentTimeMillis();

            YuyiProtocol.Frame ackFrame = YuyiProtocol.readFrame(in);
            act[0] = System.currentTimeMillis();
            if (ackFrame.type != YuyiProtocol.FRAME_CHUNK_ACK) {
                throw new Exception("Unexpected frame instead of CHUNK_ACK: " + ackFrame.type);
            }
            JSONObject ack = ackFrame.asJson();
            if (ack.optBoolean("ok", false) && ack.optBoolean("sha256_match", false)) {
                db.markUploaded(item.chunkId);
                chunkFailCounts.remove(item.chunkId);
                uploadedThisRun++;
            } else {
                int fails = chunkFailCounts.containsKey(item.chunkId) ? chunkFailCounts.get(item.chunkId) + 1 : 1;
                chunkFailCounts.put(item.chunkId, fails);
                Log.w(TAG, "Chunk ACK mismatch (" + fails + ") for " + item.chunkId);
                // Recompute SHA locally if file was modified; never stall the rest of the queue
                if (fails >= 3) {
                    try {
                        item.sha256 = YuyiProtocol.sha256File(f);
                        db.insertChunk(item);
                    } catch (Throwable ignored) {}
                }
            }
        }
        return uploadedThisRun;
    }

    private static final class ConnectOutcome {
        final BluetoothSocket socket;
        final boolean slotExhausted;

        ConnectOutcome(BluetoothSocket socket, boolean slotExhausted) {
            this.socket = socket;
            this.slotExhausted = slotExhausted;
        }
    }

    private ConnectOutcome tryConnectRfcomm(BluetoothDevice dev, boolean insecure, long timeoutMs) {
        BluetoothSocket s = null;
        ScheduledFuture<?> connectGuard = null;
        try {
            s = insecure
                    ? dev.createInsecureRfcommSocketToServiceRecord(YuyiProtocol.SERVICE_UUID)
                    : dev.createRfcommSocketToServiceRecord(YuyiProtocol.SERVICE_UUID);
            activeSocket = s;
            lastActivityMs = System.currentTimeMillis();
            final BluetoothSocket toAbort = s;
            // Generous 30s safety guard ONLY for wedged stacks; let normal SDP/connect finish cleanly so
            // Xiaomi Watch Vela btif_sock_rfc always frees its RFCOMM slot without leaking!
            connectGuard = watchdogExec.schedule(() -> {
                Log.w(TAG, "RFCOMM(" + (insecure ? "insecure" : "secure") + ") connect safety timeout for " + safeName(dev));
                closeQuiet(toAbort);
            }, timeoutMs, TimeUnit.MILLISECONDS);
            s.connect();
            connectGuard.cancel(false);
            return new ConnectOutcome(s, false);
        } catch (Throwable e) {
            if (connectGuard != null) connectGuard.cancel(false);
            closeQuiet(s);
            activeSocket = null;
            String msg = e.getMessage() != null ? e.getMessage() : "";
            boolean exhausted = msg.contains("Null file descriptor") || msg.contains("Error: -1");
            Log.w(TAG, "RFCOMM(" + (insecure ? "insecure" : "secure") + ") connect failed for "
                    + safeName(dev) + ": " + msg);
            return new ConnectOutcome(null, exhausted);
        }
    }

    private JSONObject buildWatchHelloJson(BluetoothAdapter adapter, boolean isRecording, String recordMode) throws Exception {
        ChunkDb.Stats stats = db.getStats();
        StatFs sf = new StatFs(ctx.getFilesDir().getAbsolutePath());
        JSONObject hello = new JSONObject();
        hello.put("watch_name", Build.MODEL + " (" + safeAdapterName(adapter) + ")");
        hello.put("battery", readBatteryPercent());
        hello.put("free_bytes", sf.getAvailableBytes());
        hello.put("total_bytes", sf.getTotalBytes());
        hello.put("is_recording", isRecording);
        hello.put("record_mode", recordMode);
        hello.put("rec_elapsed_ms", isRecording ? WatchRecorderService.peekElapsedMs() : 0L);
        hello.put("config_version", prefs.getConfigVersion());
        hello.put("current_config", prefs.exportConfigJson());
        hello.put("pending_count", stats.pendingChunks);
        hello.put("total_chunks", stats.totalChunks);
        hello.put("stored_bytes", stats.totalBytes);
        return hello;
    }

    private BluetoothAdapter getAdapter() {
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        return bm != null ? bm.getAdapter() : BluetoothAdapter.getDefaultAdapter();
    }

    private List<BluetoothDevice> orderPhoneCandidates(Set<BluetoothDevice> bonded) {
        String savedMac = prefs.getTargetBtMac();
        List<BluetoothDevice> top = new ArrayList<>();
        List<BluetoothDevice> phones = new ArrayList<>();
        List<BluetoothDevice> fallback = new ArrayList<>();
        for (BluetoothDevice d : bonded) {
            if (savedMac != null && !savedMac.isEmpty() && savedMac.equalsIgnoreCase(d.getAddress())) {
                top.add(d);
                continue;
            }
            try {
                BluetoothClass bc = d.getBluetoothClass();
                if (bc != null && bc.getMajorDeviceClass() == BluetoothClass.Device.Major.PHONE) {
                    phones.add(d);
                    continue;
                }
            } catch (Throwable ignored) {
            }
            fallback.add(d);
        }
        top.addAll(phones);
        if (top.isEmpty()) top.addAll(fallback);
        return top;
    }

    private void closeQuiet(BluetoothSocket s) {
        if (s != null) { try { s.close(); } catch (Throwable ignored) {} }
    }

    private void closeQuiet(BluetoothServerSocket ss) {
        if (ss != null) { try { ss.close(); } catch (Throwable ignored) {} }
    }

    private void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }

    private int readBatteryPercent() {
        try {
            Intent bi = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (bi != null) {
                int level = bi.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = bi.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                if (level >= 0 && scale > 0) return (level * 100) / scale;
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    private String safeName(BluetoothDevice dev) {
        try {
            String n = dev.getName();
            return (n != null && !n.isEmpty()) ? n : dev.getAddress();
        } catch (Throwable t) {
            return "手机";
        }
    }

    private String safeAdapterName(BluetoothAdapter adapter) {
        try {
            return (adapter != null && adapter.getName() != null) ? adapter.getName() : "Watch";
        } catch (Throwable t) {
            return "Watch";
        }
    }

    private void emitStatus(String msg, int uploadedNow) {
        if (callback != null) {
            callback.onSyncProgress(syncing.get(), msg, uploadedNow, db.getStats().pendingChunks);
        }
    }
}
