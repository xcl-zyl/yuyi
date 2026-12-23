package com.yaling.yuyi.phone;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Dual-Path + Bidirectional Companion Sync Service (v2.2):
 * 1. Passive BT RFCOMM server (Insecure primary + auto-rebuild on BT state/ACL change) for Watch -> Phone pushes
 * 2. Active Pull Client (Phone -> Watch via WATCH_PULL_UUID) so opening the phone app or tapping Sync
 *    IMMEDIATELY pulls all pending recordings + fresh watch telemetry, defeating HyperOS screen-off process freeze!
 * 3. Same-LAN Wi-Fi TCP Turbo receiver (ephemeral port + random 32-hex auth token) advertised inside BT HELLO_RESP:
 *    transfers dozens of watch audio chunks in seconds over local Wi-Fi, with automatic BT fallback outdoors.
 * 4. Hardened 45s I/O timeout + clean corrupt-.part wipe (eliminates infinite SHA-256 resume loop).
 */
public class PhoneSyncService extends Service {

    private static final String TAG = "YuyiPhoneSync";
    private static final String CHANNEL_RECORDING = "yuyi_phone_recording_v3";
    private static final String CHANNEL_IDLE = "yuyi_phone_idle_v3";
    private static final int NOTIF_ID_RECORDING = 79761;
    private static final int NOTIF_ID_IDLE = 79762;
    private static final long SESSION_IDLE_TIMEOUT_MS = 45_000L;

    public static final String ACTION_PULL_NOW = "com.yaling.yuyi.phone.ACTION_PULL_NOW";
    public static final String EXTRA_REMOTE_CMD = "remote_cmd";
    public static final String BROADCAST_SYNC_UPDATE = "com.yaling.yuyi.phone.SYNC_UPDATE";

    private static volatile PhoneSyncService activeInstance;
    private static volatile long lastPullAttemptMs = 0L;

    private Bitmap recLargeIcon;
    private volatile boolean running = false;
    private volatile BluetoothServerSocket insecureServerSocket;
    private volatile ServerSocket lanServerSocket;
    private volatile int lanServerPort = 0;
    private volatile String lanAuthToken = "";

    private final Object btWaitLock = new Object();
    private final AtomicBoolean pulling = new AtomicBoolean(false);
    private final ScheduledExecutorService sessionWatchdog = Executors.newSingleThreadScheduledExecutor();
    private PhonePrefs prefs;
    private YuyiDb db;
    private File audioDir;

    private final BroadcastReceiver systemReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String act = intent.getAction();
            if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(act)) {
                int st = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                if (st == BluetoothAdapter.STATE_ON) {
                    Log.i(TAG, "Bluetooth turned ON -> waking RFCOMM accept loop");
                    closeQuiet(insecureServerSocket);
                    synchronized (btWaitLock) { btWaitLock.notifyAll(); }
                } else if (st == BluetoothAdapter.STATE_OFF || st == BluetoothAdapter.STATE_TURNING_OFF) {
                    closeQuiet(insecureServerSocket);
                }
            } else if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(act)) {
                BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (dev != null && isLikelyWatch(dev)) {
                    Log.i(TAG, "Watch ACL connected -> refreshing socket & triggering pull");
                    triggerPullAsync("");
                }
            }
        }
    };

    public static void ensureStarted(Context ctx) {
        Intent i = new Intent(ctx, PhoneSyncService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Throwable e) {
            Log.w(TAG, "ensureStarted failed: " + e.getMessage());
        }
    }

    public static void triggerPullFromWatch(Context ctx, String remoteCmd) {
        Intent i = new Intent(ctx, PhoneSyncService.class);
        i.setAction(ACTION_PULL_NOW);
        if (remoteCmd != null && !remoteCmd.isEmpty()) {
            i.putExtra(EXTRA_REMOTE_CMD, remoteCmd);
        }
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Throwable e) {
            Log.w(TAG, "triggerPullFromWatch failed: " + e.getMessage());
        }
    }

    /** Called on MainActivity.onResume(): automatically pulls from watch if stale (>90s). */
    public static void triggerPullIfStale(Context ctx) {
        long now = System.currentTimeMillis();
        if (now - lastPullAttemptMs < 90_000L) return;
        PhoneSyncService inst = activeInstance;
        if (inst != null) {
            inst.triggerPullAsync("");
        } else {
            triggerPullFromWatch(ctx, "");
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        activeInstance = this;
        prefs = new PhonePrefs(this);
        db = YuyiDb.get(this);
        audioDir = new File(getFilesDir(), "watch_audio");
        if (!audioDir.exists()) audioDir.mkdirs();
        lanAuthToken = generateRandomHex(16);
        ensureChannel();

        IntentFilter f = new IntentFilter();
        f.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        f.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(systemReceiver, f, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(systemReceiver, f);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        promoteForeground("等待手表同步...");
        startServersIfNeeded();
        if (intent != null && ACTION_PULL_NOW.equals(intent.getAction())) {
            String cmd = intent.getStringExtra(EXTRA_REMOTE_CMD);
            triggerPullAsync(cmd == null ? "" : cmd);
        }
        return START_STICKY;
    }

    private synchronized void startServersIfNeeded() {
        if (running) return;
        running = true;
        new Thread(this::btAcceptLoop, "YuyiBtAccept").start();
        new Thread(this::lanAcceptLoop, "YuyiLanAccept").start();
    }

    // ==================== 1. Passive Bluetooth RFCOMM Server ====================
    private void btAcceptLoop() {
        while (running) {
            try {
                if (!hasBtConnectPermission()) {
                    notifyUi("等待授予蓝牙权限");
                    waitQuiet(15_000L);
                    continue;
                }
                BluetoothAdapter adapter = getAdapter();
                if (adapter == null || !adapter.isEnabled()) {
                    notifyUi("手机蓝牙未开启");
                    waitQuiet(30_000L); // Park cleanly until ACTION_STATE_CHANGED wakes us
                    continue;
                }

                // Use Insecure RFCOMM so background/locked-screen handshakes never hang on MITM renegotiation
                BluetoothServerSocket ss = adapter.listenUsingInsecureRfcommWithServiceRecord(
                        YuyiProtocol.SERVICE_NAME, YuyiProtocol.SERVICE_UUID);
                insecureServerSocket = ss;
                Log.i(TAG, "BT RFCOMM server listening (insecure) on " + YuyiProtocol.SERVICE_UUID);
                notifyUi("同步服务就绪 · 等待手表连接");

                while (running) {
                    final BluetoothSocket client = ss.accept();
                    new Thread(() -> handleWatchPushSession(client), "YuyiBtSession").start();
                }
            } catch (Throwable e) {
                Log.w(TAG, "BT accept loop restart: " + e.getMessage());
                closeQuiet(insecureServerSocket);
                insecureServerSocket = null;
                if (running) waitQuiet(4_000L);
            }
        }
    }

    // ==================== 2. Same-LAN Wi-Fi TCP Turbo Server ====================
    private void lanAcceptLoop() {
        while (running) {
            try {
                ServerSocket ss = new ServerSocket(0);
                ss.setReuseAddress(true);
                lanServerSocket = ss;
                lanServerPort = ss.getLocalPort();
                Log.i(TAG, "LAN Wi-Fi turbo server listening on port " + lanServerPort);
                while (running) {
                    Socket tcp = ss.accept();
                    new Thread(() -> handleLanTurboSession(tcp), "YuyiLanSession").start();
                }
            } catch (Throwable e) {
                Log.w(TAG, "LAN server retry: " + e.getMessage());
                lanServerPort = 0;
                closeQuiet(lanServerSocket);
                lanServerSocket = null;
                if (running) waitQuiet(8_000L);
            }
        }
    }

    private void handleLanTurboSession(Socket tcp) {
        int receivedCount = 0;
        try (Socket s = tcp) {
            s.setSoTimeout((int) SESSION_IDLE_TIMEOUT_MS);
            s.setTcpNoDelay(true);
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 65536));
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 65536));

            YuyiProtocol.Frame first = YuyiProtocol.readFrame(in);
            if (first.type != YuyiProtocol.FRAME_HELLO_REQ) return;
            JSONObject hello = first.asJson();
            if (!lanAuthToken.equals(hello.optString("lan_token", ""))) {
                YuyiProtocol.writeJson(out, YuyiProtocol.FRAME_HELLO_RESP, new JSONObject().put("ok", false));
                return;
            }

            applyWatchHelloTelemetry(hello, null);
            YuyiProtocol.writeJson(out, YuyiProtocol.FRAME_HELLO_RESP, new JSONObject().put("ok", true));
            out.flush();

            long[] lastAct = {System.currentTimeMillis()};
            receivedCount = receiveChunksLoop(in, out, lastAct, hello, true);
            finishSessionUi(hello.optBoolean("is_recording", false), hello.optString("record_mode", "idle"),
                    hello.optInt("battery", -1), receivedCount, true);
        } catch (Throwable e) {
            Log.w(TAG, "LAN turbo session ended: " + e.getMessage());
        }
    }

    // ==================== 3. Active Phone -> Watch Pull Client ====================
    public void triggerPullAsync(String remoteCmd) {
        lastPullAttemptMs = System.currentTimeMillis();
        if (!pulling.compareAndSet(false, true)) return;

        new Thread(() -> {
            try {
                runActivePullOnce(remoteCmd);
            } finally {
                pulling.set(false);
            }
        }, "YuyiPhonePull").start();
    }

    private void runActivePullOnce(String remoteCmd) {
        if (!hasBtConnectPermission()) return;
        BluetoothAdapter adapter = getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            notifyUi("手机蓝牙未开启");
            return;
        }
        Set<BluetoothDevice> bonded;
        try {
            bonded = adapter.getBondedDevices();
        } catch (SecurityException se) {
            return;
        }
        if (bonded == null || bonded.isEmpty()) return;

        List<BluetoothDevice> candidates = orderWatchCandidates(bonded);
        if (candidates.isEmpty()) return;

        notifyUi("正在主动连接手表同步...");
        BluetoothSocket connected = null;
        BluetoothDevice watchDev = null;

        for (BluetoothDevice dev : candidates) {
            connected = connectWatchRfcomm(dev, true, 7_000L);
            if (connected == null) {
                connected = connectWatchRfcomm(dev, false, 5_000L);
            }
            if (connected != null) {
                watchDev = dev;
                break;
            }
        }

        if (connected == null) {
            notifyUi("手表暂未响应（可能处于深睡未录音）");
            return;
        }

        int receivedCount = 0;
        final long[] lastAct = {System.currentTimeMillis()};
        final BluetoothSocket sRef = connected;
        ScheduledFuture<?> guard = sessionWatchdog.scheduleAtFixedRate(() -> {
            if (System.currentTimeMillis() - lastAct[0] > SESSION_IDLE_TIMEOUT_MS) {
                Log.w(TAG, "Active pull idle >45s, closing");
                closeQuiet(sRef);
            }
        }, 10, 5, TimeUnit.SECONDS);

        try (BluetoothSocket s = connected) {
            if (watchDev != null) prefs.setWatchBtMac(watchDev.getAddress());
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 16384));
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 16384));

            JSONObject req = new JSONObject();
            req.put("cmd", "sync_now");
            req.put("server_time_ms", System.currentTimeMillis());
            req.put("new_config", prefs.exportWatchConfigJson());
            String pendingCmd = (remoteCmd != null && !remoteCmd.isEmpty()) ? remoteCmd : prefs.consumeRemoteCmd();
            if (!pendingCmd.isEmpty()) {
                req.put("remote_cmd", pendingCmd);
            }
            attachLanHints(req);

            YuyiProtocol.writeJson(out, YuyiProtocol.FRAME_HELLO_REQ, req);
            out.flush();
            lastAct[0] = System.currentTimeMillis();

            YuyiProtocol.Frame respFrame = YuyiProtocol.readFrame(in);
            lastAct[0] = System.currentTimeMillis();
            if (respFrame.type != YuyiProtocol.FRAME_HELLO_RESP) return;

            JSONObject watchHello = respFrame.asJson();
            applyWatchHelloTelemetry(watchHello, watchDev != null ? watchDev.getAddress() : null);

            receivedCount = receiveChunksLoop(in, out, lastAct, watchHello, false);
            finishSessionUi(
                    watchHello.optBoolean("is_recording", false),
                    watchHello.optString("record_mode", "idle"),
                    watchHello.optInt("battery", -1),
                    receivedCount, false);
            Log.i(TAG, "Active pull from watch succeeded: received=" + receivedCount);
        } catch (Throwable e) {
            Log.w(TAG, "Active pull ended: " + e.getMessage());
            notifyUi(receivedCount > 0 ? ("已拉取 " + receivedCount + " 段录音") : "主动同步中断");
        } finally {
            guard.cancel(false);
        }
    }

    private BluetoothSocket connectWatchRfcomm(BluetoothDevice dev, boolean insecure, long timeoutMs) {
        BluetoothSocket s = null;
        ScheduledFuture<?> fg = null;
        try {
            s = insecure
                    ? dev.createInsecureRfcommSocketToServiceRecord(YuyiProtocol.WATCH_PULL_UUID)
                    : dev.createRfcommSocketToServiceRecord(YuyiProtocol.WATCH_PULL_UUID);
            final BluetoothSocket toAbort = s;
            fg = sessionWatchdog.schedule(() -> closeQuiet(toAbort), timeoutMs, TimeUnit.MILLISECONDS);
            s.connect();
            fg.cancel(false);
            return s;
        } catch (Throwable e) {
            if (fg != null) fg.cancel(false);
            closeQuiet(s);
            return null;
        }
    }

    // ==================== 4. Passive Watch -> Phone Push Handler ====================
    private void handleWatchPushSession(BluetoothSocket socket) {
        int receivedCount = 0;
        final long[] lastAct = {System.currentTimeMillis()};
        ScheduledFuture<?> guard = sessionWatchdog.scheduleAtFixedRate(() -> {
            if (System.currentTimeMillis() - lastAct[0] > SESSION_IDLE_TIMEOUT_MS) {
                Log.w(TAG, "Watch push session idle >45s, force closing socket");
                closeQuiet(socket);
            }
        }, 10, 5, TimeUnit.SECONDS);

        boolean lastWatchRec = prefs != null && prefs.isWatchRecording();
        String lastWatchMode = prefs != null ? prefs.getWatchMode() : "idle";
        int lastBatt = prefs != null ? prefs.getWatchBattery() : -1;

        try (BluetoothSocket s = socket) {
            String remoteMac = null;
            try {
                if (s.getRemoteDevice() != null) remoteMac = s.getRemoteDevice().getAddress();
            } catch (Throwable ignored) {}

            Log.i(TAG, "[PUSH 1/4] Accepted BT socket from " + remoteMac);
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 16384));
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 16384));

            YuyiProtocol.Frame first = YuyiProtocol.readFrame(in);
            lastAct[0] = System.currentTimeMillis();
            if (first.type != YuyiProtocol.FRAME_HELLO_REQ) return;

            JSONObject hello = first.asJson();
            lastWatchRec = hello.optBoolean("is_recording", false);
            lastWatchMode = hello.optString("record_mode", "idle");
            lastBatt = hello.optInt("battery", -1);
            long watchCfgVer = hello.optLong("config_version", 0L);
            Log.i(TAG, "[PUSH 2/4] Got HELLO_REQ rec=" + lastWatchRec + " batt=" + lastBatt
                    + " pending=" + hello.optInt("pending_count"));

            applyWatchHelloTelemetry(hello, remoteMac);

            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("server_time_ms", System.currentTimeMillis());
            if (prefs.getWatchConfigVersion() > watchCfgVer) {
                resp.put("new_config", prefs.exportWatchConfigJson());
            }
            String remoteCmd = prefs.consumeRemoteCmd();
            if (!remoteCmd.isEmpty()) {
                resp.put("remote_cmd", remoteCmd);
            }
            attachLanHints(resp);

            YuyiProtocol.writeJson(out, YuyiProtocol.FRAME_HELLO_RESP, resp);
            out.flush();
            lastAct[0] = System.currentTimeMillis();
            Log.i(TAG, "[PUSH 3/4] Sent HELLO_RESP lan=" + resp.optString("lan_ip") + ":" + resp.optInt("lan_port"));

            receivedCount = receiveChunksLoop(in, out, lastAct, hello, false);
            Log.i(TAG, "[PUSH 4/4] Session completed receivedCount=" + receivedCount);
            finishSessionUi(lastWatchRec, lastWatchMode, lastBatt, receivedCount, false);
        } catch (Throwable e) {
            Log.w(TAG, "Watch push session ended: " + e.getMessage());
            finishSessionUi(lastWatchRec, lastWatchMode, lastBatt, receivedCount, false);
        } finally {
            guard.cancel(false);
        }
    }

    // ==================== Shared Chunk Receiver (BT & LAN) ====================
    private int receiveChunksLoop(
            DataInputStream in, DataOutputStream out, long[] lastAct, JSONObject hello, boolean isLan) throws Exception {
        int receivedCount = 0;
        String watchName = hello.optString("watch_name", prefs.getWatchName());
        int batt = hello.optInt("battery", prefs.getWatchBattery());
        long freeBytes = hello.optLong("free_bytes", prefs.getWatchFreeBytes());
        boolean watchRec = hello.optBoolean("is_recording", prefs.isWatchRecording());
        String watchMode = hello.optString("record_mode", prefs.getWatchMode());
        long recElapsedMs = hello.optLong("rec_elapsed_ms", 0L);
        int pendingCount = hello.optInt("pending_count", 0);

        while (running) {
            YuyiProtocol.Frame f = YuyiProtocol.readFrame(in);
            lastAct[0] = System.currentTimeMillis();
            if (f.type == YuyiProtocol.FRAME_BYE) {
                break;
            }
            if (f.type != YuyiProtocol.FRAME_CHUNK_META) {
                continue;
            }

            JSONObject meta = f.asJson();
            String chunkId = meta.getString("chunk_id");
            String expectedSha = meta.optString("sha256", "");
            long expectedSize = meta.optLong("size", 0L);
            Log.i(TAG, "[RECV] META chunk=" + chunkId + " size=" + expectedSize + " lan=" + isLan);

            if (db.hasCompletedChunk(chunkId, expectedSha)) {
                JSONObject off = new JSONObject();
                off.put("chunk_id", chunkId);
                off.put("action", "already_done");
                off.put("offset", expectedSize);
                YuyiProtocol.writeJson(out, YuyiProtocol.FRAME_CHUNK_OFFSET, off);
                continue;
            }

            File partFile = new File(audioDir, chunkId + ".m4a.part");
            File finalFile = new File(audioDir, chunkId + ".m4a");
            // Only resume on BT if partFile is strictly smaller; on LAN always start fresh (takes <0.1s)
            long existingOffset = (!isLan && partFile.exists()) ? partFile.length() : 0L;
            if (existingOffset >= expectedSize || existingOffset < 0) {
                if (partFile.exists()) partFile.delete();
                existingOffset = 0L;
            }

            JSONObject off = new JSONObject();
            off.put("chunk_id", chunkId);
            off.put("action", "send");
            off.put("offset", existingOffset);
            YuyiProtocol.writeJson(out, YuyiProtocol.FRAME_CHUNK_OFFSET, off);
            lastAct[0] = System.currentTimeMillis();

            try (FileOutputStream fos = new FileOutputStream(partFile, existingOffset > 0)) {
                while (true) {
                    YuyiProtocol.Frame df = YuyiProtocol.readFrame(in);
                    lastAct[0] = System.currentTimeMillis();
                    if (df.type == YuyiProtocol.FRAME_CHUNK_DATA) {
                        if (df.payload.length > 0) {
                            fos.write(df.payload);
                        }
                    } else if (df.type == YuyiProtocol.FRAME_CHUNK_EOF) {
                        fos.flush();
                        break;
                    } else {
                        throw new Exception("Unexpected data frame type: " + df.type);
                    }
                }
            }

            String actualSha = YuyiProtocol.sha256File(partFile);
            boolean ok = expectedSha.isEmpty() || expectedSha.equalsIgnoreCase(actualSha);
            JSONObject ack = new JSONObject();
            ack.put("chunk_id", chunkId);
            ack.put("ok", ok);
            ack.put("sha256_match", ok);

            if (ok) {
                if (finalFile.exists()) finalFile.delete();
                partFile.renameTo(finalFile);

                YuyiDb.AudioChunk ch = new YuyiDb.AudioChunk();
                ch.chunkId = chunkId;
                ch.startMs = meta.optLong("start_ms", System.currentTimeMillis());
                ch.endMs = meta.optLong("end_ms", ch.startMs);
                ch.durationMs = meta.optLong("duration_ms", Math.max(1000L, ch.endMs - ch.startMs));
                ch.dateKey = YuyiProtocol.dateKey(ch.startMs);
                ch.filePath = finalFile.getAbsolutePath();
                ch.sizeBytes = finalFile.length();
                ch.sha256 = actualSha;
                ch.mode = meta.optString("mode", "manual");
                ch.bitrate = meta.optInt("bitrate", 24000);
                ch.avgRms = meta.optDouble("avg_rms", 0.0);
                ch.peakRms = meta.optDouble("peak_rms", 0.0);
                ch.speechSec = meta.optInt("speech_sec", 0);
                ch.markersJson = meta.optJSONArray("markers") != null ? meta.optJSONArray("markers").toString() : "[]";
                ch.analysisStatus = "pending";
                ch.analysisError = "";
                ch.fullTranscript = "";
                ch.receivedAt = System.currentTimeMillis();
                db.upsertChunk(ch);

                receivedCount++;
                prefs.updateWatchLiveStatus(watchName, batt, freeBytes, watchRec, watchMode,
                        Math.max(0, pendingCount - receivedCount), recElapsedMs);
                notifyUi((isLan ? "Wi-Fi秒传 " : "蓝牙已收 ") + receivedCount + " 段录音");

                if (prefs.isAutoAnalyzeEnabled()) {
                    AnalysisPipeline.get(this).enqueuePending();
                }
            } else {
                // Corrupt part file -> delete cleanly so next retry restarts at offset=0 without looping!
                Log.w(TAG, "SHA mismatch for " + chunkId + " (got " + actualSha + " vs " + expectedSha + "), deleting .part");
                partFile.delete();
            }

            YuyiProtocol.writeJson(out, YuyiProtocol.FRAME_CHUNK_ACK, ack);
            lastAct[0] = System.currentTimeMillis();
        }
        return receivedCount;
    }

    private void applyWatchHelloTelemetry(JSONObject hello, String btMac) {
        if (btMac != null && !btMac.isEmpty()) prefs.setWatchBtMac(btMac);
        String watchName = hello.optString("watch_name", prefs.getWatchName());
        int batt = hello.optInt("battery", -1);
        long freeBytes = hello.optLong("free_bytes", 0L);
        boolean watchRec = hello.optBoolean("is_recording", false);
        String watchMode = hello.optString("record_mode", "idle");
        long recElapsedMs = hello.optLong("rec_elapsed_ms", 0L);
        int pendingCount = hello.optInt("pending_count", 0);

        prefs.adoptWatchConfigIfNewer(hello.optJSONObject("current_config"));
        prefs.updateWatchLiveStatus(watchName, batt, freeBytes, watchRec, watchMode, pendingCount, recElapsedMs);

        String recLine = watchRec
                ? ("手表正在录音(" + ("auto".equals(watchMode) ? "定时" : "手动") + ")")
                : "手表未录音 · 待机中";
        promoteForeground(recLine + (batt >= 0 ? (" · 电量 " + batt + "%") : "")
                + (pendingCount > 0 ? (" · 同步中 " + pendingCount + " 段") : ""));
        notifyUi(recLine);
    }

    private void finishSessionUi(boolean watchRec, String watchMode, int batt, int receivedCount, boolean isLan) {
        String tag = isLan ? "(Wi-Fi)" : "";
        String doneSummary = watchRec
                ? ("手表录音中(" + ("auto".equals(watchMode) ? "定时" : "手动") + ")"
                    + (batt >= 0 ? (" · 电量 " + batt + "%") : "")
                    + (receivedCount > 0 ? (" · 刚同步 " + receivedCount + " 段" + tag) : ""))
                : ("手表未录音"
                    + (batt >= 0 ? (" · 电量 " + batt + "%") : "")
                    + (receivedCount > 0 ? (" · 刚同步 " + receivedCount + " 段" + tag) : " · 蓝牙待命中"));
        promoteForeground(doneSummary);
        notifyUi(receivedCount > 0
                ? ("同步完成 · 新增 " + receivedCount + " 段" + tag)
                : (watchRec ? "手表正在录音中" : "手表在线 · 未录音"));
    }

    private void attachLanHints(JSONObject target) {
        try {
            if (lanServerPort > 0 && !lanAuthToken.isEmpty()) {
                String ip = findLocalIpv4();
                if (ip != null && !ip.isEmpty()) {
                    target.put("lan_ip", ip);
                    target.put("lan_port", lanServerPort);
                    target.put("lan_token", lanAuthToken);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static String findLocalIpv4() {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = nif.getName().toLowerCase(Locale.US);
                if (!name.startsWith("wlan") && !name.startsWith("ap") && !name.startsWith("swlan")) continue;
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress() && addr.isSiteLocalAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private List<BluetoothDevice> orderWatchCandidates(Set<BluetoothDevice> bonded) {
        String savedMac = prefs.getWatchBtMac();
        List<BluetoothDevice> top = new ArrayList<>();
        List<BluetoothDevice> watches = new ArrayList<>();
        List<BluetoothDevice> others = new ArrayList<>();
        for (BluetoothDevice d : bonded) {
            if (savedMac != null && !savedMac.isEmpty() && savedMac.equalsIgnoreCase(d.getAddress())) {
                top.add(d);
                continue;
            }
            if (isLikelyWatch(d)) {
                watches.add(d);
            } else {
                others.add(d);
            }
        }
        top.addAll(watches);
        if (top.isEmpty()) top.addAll(others);
        return top;
    }

    private boolean isLikelyWatch(BluetoothDevice d) {
        try {
            String n = d.getName();
            if (n != null) {
                String low = n.toLowerCase(Locale.US);
                if (low.contains("watch") || low.contains("手表") || low.contains("wear")) return true;
            }
            BluetoothClass bc = d.getBluetoothClass();
            if (bc != null && bc.getMajorDeviceClass() == BluetoothClass.Device.Major.WEARABLE) return true;
        } catch (Throwable ignored) {
        }
        return false;
    }

    private boolean hasBtConnectPermission() {
        return Build.VERSION.SDK_INT < 31
                || checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    private BluetoothAdapter getAdapter() {
        BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        return bm != null ? bm.getAdapter() : BluetoothAdapter.getDefaultAdapter();
    }

    private void waitQuiet(long ms) {
        synchronized (btWaitLock) {
            try { btWaitLock.wait(ms); } catch (InterruptedException ignored) {}
        }
    }

    private static String generateRandomHex(int bytes) {
        byte[] b = new byte[bytes];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder(bytes * 2);
        for (byte v : b) sb.append(String.format(Locale.US, "%02x", v & 0xff));
        return sb.toString();
    }

    private void notifyUi(String status) {
        Intent i = new Intent(BROADCAST_SYNC_UPDATE);
        i.setPackage(getPackageName());
        i.putExtra("status", status);
        sendBroadcast(i);
    }

    private void promoteForeground(String text) {
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        boolean watchRec = prefs != null && prefs.isWatchRecording();
        String mode = prefs != null ? prefs.getWatchMode() : "idle";
        String channelId = watchRec ? CHANNEL_RECORDING : CHANNEL_IDLE;
        int targetId = watchRec ? NOTIF_ID_RECORDING : NOTIF_ID_IDLE;
        int staleId = watchRec ? NOTIF_ID_IDLE : NOTIF_ID_RECORDING;
        int iconRes = watchRec ? R.drawable.ic_phone_status_recording : R.drawable.ic_phone_status_idle;
        String title = watchRec
                ? ("● 手表正在录音（" + ("auto".equals(mode) ? "定时" : "手动") + "）")
                : "语忆 · 手表未录音";

        Notification.Builder nb = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, channelId)
                : new Notification.Builder(this);
        nb.setSmallIcon(iconRes)
                .setContentTitle(title)
                .setContentText(text)
                .setColor(watchRec ? 0xFF0A84FF : 0xFF8E8E93)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(pi);
        if (watchRec) {
            nb.setLargeIcon(getRecordingBadgeBitmap());
            long recStart = prefs.getWatchRecStartMs();
            nb.setWhen(recStart > 0 ? recStart : System.currentTimeMillis());
            nb.setShowWhen(true);
            nb.setUsesChronometer(true);
            if (Build.VERSION.SDK_INT >= 26) nb.setColorized(true);
        } else {
            nb.setShowWhen(false);
            nb.setUsesChronometer(false);
        }
        Notification n = nb.build();
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                int type = hasBtConnectPermission()
                        ? ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                        : ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
                startForeground(targetId, n, type);
            } else if (Build.VERSION.SDK_INT >= 29) {
                startForeground(targetId, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(targetId, n);
            }
        } catch (Throwable e) {
            Log.w(TAG, "startForeground warn: " + e.getMessage());
        }
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(staleId);
        } catch (Throwable ignored) {
        }
    }

    private Bitmap getRecordingBadgeBitmap() {
        if (recLargeIcon != null && !recLargeIcon.isRecycled()) return recLargeIcon;
        int sz = 128;
        Bitmap bmp = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStyle(Paint.Style.FILL);
        p.setColor(0xFF0A84FF);
        c.drawCircle(64f, 64f, 60f, p);
        p.setColor(Color.WHITE);
        c.drawRoundRect(new RectF(50f, 28f, 78f, 68f), 14f, 14f, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(7f);
        p.setStrokeCap(Paint.Cap.ROUND);
        c.drawArc(new RectF(39f, 44f, 89f, 84f), 0f, 180f, false, p);
        c.drawLine(64f, 84f, 64f, 97f, p);
        c.drawLine(51f, 97f, 77f, 97f, p);
        p.setStrokeWidth(5.5f);
        p.setColor(0xCCFFFFFF);
        c.drawArc(new RectF(20f, 36f, 44f, 74f), 135f, 90f, false, p);
        c.drawArc(new RectF(84f, 36f, 108f, 74f), -45f, 90f, false, p);
        recLargeIcon = bmp;
        return bmp;
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                try {
                    nm.deleteNotificationChannel("yuyi_phone_sync_v1");
                    nm.deleteNotificationChannel("yuyi_phone_sync_v2");
                } catch (Throwable ignored) {}
                if (nm.getNotificationChannel(CHANNEL_RECORDING) == null) {
                    NotificationChannel chRec = new NotificationChannel(
                            CHANNEL_RECORDING, "手表正在录音状态", NotificationManager.IMPORTANCE_LOW);
                    chRec.setSound(null, null);
                    chRec.enableVibration(false);
                    chRec.setShowBadge(false);
                    nm.createNotificationChannel(chRec);
                }
                if (nm.getNotificationChannel(CHANNEL_IDLE) == null) {
                    NotificationChannel chIdle = new NotificationChannel(
                            CHANNEL_IDLE, "手表未录音后台待命", NotificationManager.IMPORTANCE_MIN);
                    chIdle.setSound(null, null);
                    chIdle.enableVibration(false);
                    chIdle.setShowBadge(false);
                    nm.createNotificationChannel(chIdle);
                }
            }
        }
    }

    private void closeQuiet(BluetoothServerSocket ss) {
        if (ss != null) { try { ss.close(); } catch (Throwable ignored) {} }
    }

    private void closeQuiet(BluetoothSocket s) {
        if (s != null) { try { s.close(); } catch (Throwable ignored) {} }
    }

    private void closeQuiet(ServerSocket ss) {
        if (ss != null) { try { ss.close(); } catch (Throwable ignored) {} }
    }

    @Override
    public void onDestroy() {
        activeInstance = null;
        running = false;
        try { unregisterReceiver(systemReceiver); } catch (Throwable ignored) {}
        synchronized (btWaitLock) { btWaitLock.notifyAll(); }
        closeQuiet(insecureServerSocket);
        closeQuiet(lanServerSocket);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
