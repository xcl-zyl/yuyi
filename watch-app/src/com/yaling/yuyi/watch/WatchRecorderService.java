package com.yaling.yuyi.watch;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.StatFs;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.wear.ongoing.OngoingActivity;
import androidx.wear.ongoing.Status;

import java.io.File;

/**
 * Ultra-low-power Foreground Service for Xiaomi Watch 5 eSIM (v2.1):
 * - Eliminates Android 14 dataSync 6h FGS timeout completely (keeps an idle MICROPHONE|CONNECTED_DEVICE FGS shell
 *   overnight when auto-schedule is enabled so Android 14 won't silence next-day capture, while releasing mic,
 *   sniff alarms, and wake locks; exits cleanly when idle in manual-only mode)
 * - Eliminates 1,500x/day Notification & OngoingActivity rebuilds (deduplicated; uses native Chronometer)
 * - Eliminates 180,000x/day background IPC broadcasts (foreground MainActivity polls in-memory level)
 * - Eliminates 5-min blind Bluetooth scan storms (event-driven sync + Phone->Watch active pull + LAN TCP turbo)
 */
public class WatchRecorderService extends Service {

    private static final String TAG = "YuyiWatchSvc";
    private static final String CHANNEL_ID = "yuyi_watch_recorder_v2";
    private static final int NOTIF_ID_RECORDING = 79801;
    private static final int NOTIF_ID_IDLE = 79802;
    private static final int LEGACY_NOTIF_1 = 79751;
    private static final int LEGACY_NOTIF_2 = 79752;

    public static final String ACTION_START_MANUAL = "com.yaling.yuyi.watch.START_MANUAL";
    public static final String ACTION_STOP_MANUAL = "com.yaling.yuyi.watch.STOP_MANUAL";
    public static final String ACTION_EVAL_SCHEDULE = "com.yaling.yuyi.watch.EVAL_SCHEDULE";
    public static final String ACTION_SYNC_NOW = "com.yaling.yuyi.watch.SYNC_NOW";
    public static final String ACTION_ADD_MARKER = "com.yaling.yuyi.watch.ADD_MARKER";
    public static final String ACTION_CONFIG_CHANGED = "com.yaling.yuyi.watch.CONFIG_CHANGED";
    public static final String ACTION_FOREGROUND_UPGRADE = "com.yaling.yuyi.watch.FOREGROUND_UPGRADE";
    public static final String ACTION_SNIFF_WAKE = "com.yaling.yuyi.watch.ACTION_SNIFF_WAKE";

    private static final int SNIFF_ALARM_REQ_CODE = 797509;
    private static final long DEEP_SLEEP_SNIFF_INTERVAL_MS = 10_000L; // 10s true AP sleep -> ~2.8s mic sniff

    public static final String BROADCAST_STATE = "com.yaling.yuyi.watch.BROADCAST_STATE";

    private static volatile WatchRecorderService activeInstance;

    public static float peekLiveLevel() {
        WatchRecorderService svc = activeInstance;
        return (svc != null && svc.recorder != null) ? svc.recorder.getInstantLevel() : 0f;
    }

    public static boolean peekIsRecording() {
        WatchRecorderService svc = activeInstance;
        return svc != null && svc.recorder != null && svc.recorder.isRunning();
    }

    public static String peekMode() {
        WatchRecorderService svc = activeInstance;
        return (svc != null && svc.recorder != null) ? svc.recorder.getCurrentMode() : "idle";
    }

    public static long peekElapsedMs() {
        WatchRecorderService svc = activeInstance;
        return (svc != null && svc.recorder != null) ? svc.recorder.getSessionElapsedMs() : 0L;
    }

    public static boolean peekMicWaiting() {
        WatchRecorderService svc = activeInstance;
        return svc != null && svc.micWaiting;
    }

    public static boolean peekMicSilenced() {
        WatchRecorderService svc = activeInstance;
        return svc != null && svc.micSilenced;
    }

    public static boolean peekSyncing() {
        WatchRecorderService svc = activeInstance;
        return svc != null && svc.syncManager != null && svc.syncManager.isSyncing();
    }

    public static String peekSyncText() {
        WatchRecorderService svc = activeInstance;
        return svc != null ? svc.syncStatusText : "";
    }

    private WatchPrefs prefs;
    private ChunkDb db;
    private SeamlessAacRecorder recorder;
    private WatchSyncManager syncManager;
    private PowerManager.WakeLock wakeLock;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private volatile boolean micWaiting = false;
    private volatile boolean micSilenced = false;
    private volatile String syncStatusText = "就绪";
    private volatile boolean pausedForLowBattery = false;
    private long lastCleanupMs = 0L;

    // Deduplication state so we NEVER spam NotificationManager / HyperOS DisplayOffload MCU
    private boolean lastNotifInit = false;
    private boolean lastNotifRecording = false;
    private boolean lastNotifHasMicType = false;
    private String lastNotifText = "";

    public static boolean wakeSniffDirect() {
        WatchRecorderService svc = activeInstance;
        if (svc == null || svc.recorder == null || !svc.recorder.isRunning()) return false;
        if (svc.recorder.isDeepSleeping()) {
            if (svc.wakeLock != null && !svc.wakeLock.isHeld()) {
                try { svc.wakeLock.acquire(); } catch (Throwable ignored) {}
            }
            svc.recorder.wakeFromDeepSleep(true);
        }
        return true;
    }

    public static void sendAction(Context ctx, String action) {
        Intent i = new Intent(ctx, WatchRecorderService.class);
        i.setAction(action);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Throwable e) {
            Log.e(TAG, "sendAction failed: " + action + " -> " + e.getMessage());
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        activeInstance = this;
        prefs = new WatchPrefs(this);
        db = ChunkDb.get(this);
        ensureChannel();

        File audioDir = new File(getFilesDir(), "recordings");
        recorder = new SeamlessAacRecorder(this, audioDir, new SeamlessAacRecorder.Listener() {
            @Override
            public void onChunkSealed(ChunkDb.ChunkItem chunk) {
                db.insertChunk(chunk);
                broadcastState();
                syncManager.triggerBatchSyncIfDue(recorder.isRunning(), recorder.getCurrentMode(), isCharging());
            }

            @Override
            public void onMicWaitingChanged(boolean waiting) {
                micWaiting = waiting;
                promoteForegroundIfChanged(recorder.isRunning(), buildStatusLine(), false);
                broadcastState();
            }

            @Override
            public void onMicSilencedChanged(boolean silenced) {
                micSilenced = silenced;
                promoteForegroundIfChanged(recorder.isRunning(), buildStatusLine(), false);
                broadcastState();
            }

            @Override
            public void onDeepSleepStateChanged(boolean sleeping) {
                mainHandler.post(() -> {
                    if (sleeping && recorder != null && recorder.isRunning()) {
                        // Release AP partial wakelock so Snapdragon W5 enters true MCU deep sleep!
                        if (wakeLock != null && wakeLock.isHeld()) {
                            try { wakeLock.release(); } catch (Throwable ignored) {}
                        }
                        scheduleSniffAlarm(DEEP_SLEEP_SNIFF_INTERVAL_MS);
                    } else if (!sleeping && recorder != null && recorder.isRunning()) {
                        cancelSniffAlarm();
                        if (wakeLock != null && !wakeLock.isHeld()) {
                            try { wakeLock.acquire(); } catch (Throwable ignored) {}
                        }
                    }
                });
            }

            @Override
            public void onFatalError(String reason) {
                Log.e(TAG, "Fatal recorder error: " + reason);
                broadcastState();
            }
        });

        syncManager = new WatchSyncManager(this, prefs, new WatchSyncManager.Callback() {
            @Override
            public void onSyncProgress(boolean syncing, String statusText, int uploadedNow, int pendingLeft) {
                syncStatusText = statusText;
                broadcastState();
                if (!syncing && !recorder.isRunning()) {
                    scheduleIdleSleepCheck();
                }
            }

            @Override
            public void onRemoteConfigApplied() {
                mainHandler.post(() -> {
                    recorder.setPowerMode(prefs.getPowerMode());
                    evaluateDesiredState();
                    broadcastState();
                });
            }

            @Override
            public void onRemoteCommand(String cmd) {
                mainHandler.post(() -> {
                    if ("start_manual".equals(cmd)) {
                        startManual();
                    } else if ("stop_manual".equals(cmd)) {
                        stopManual();
                    }
                });
            }

            @Override
            public boolean queryIsRecording() {
                return recorder != null && recorder.isRunning();
            }

            @Override
            public String queryRecordMode() {
                return recorder != null ? recorder.getCurrentMode() : "idle";
            }
        });
        syncManager.startPullServer();

        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "yuyi:watch_recording");
            wakeLock.setReferenceCounted(false);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_EVAL_SCHEDULE;
        // Satisfy startForeground immediately using CONNECTED_DEVICE (no 6h dataSync limit!) or MICROPHONE
        promoteForegroundIfChanged(recorder != null && recorder.isRunning(), buildStatusLine());

        if (ACTION_SNIFF_WAKE.equals(action)) {
            if (recorder != null && recorder.isRunning() && recorder.isDeepSleeping()) {
                if (wakeLock != null && !wakeLock.isHeld()) {
                    try { wakeLock.acquire(); } catch (Throwable ignored) {}
                }
                recorder.wakeFromDeepSleep(true);
            } else {
                evaluateDesiredState();
            }
            return START_STICKY;
        }

        if (ACTION_FOREGROUND_UPGRADE.equals(action)) {
            boolean hadMicType = lastNotifHasMicType;
            promoteForegroundIfChanged(recorder != null && recorder.isRunning(), buildStatusLine(), true);
            if (recorder != null && recorder.isRunning() && (!hadMicType || recorder.isMicSilenced())) {
                recorder.requestMicReopen();
            }
            evaluateDesiredState();
            ScheduleEngine.scheduleNextAlarm(this, prefs);
            broadcastState();
            return START_STICKY;
        }

        if (ACTION_START_MANUAL.equals(action)) {
            startManual();
        } else if (ACTION_STOP_MANUAL.equals(action)) {
            stopManual();
        } else if (ACTION_ADD_MARKER.equals(action)) {
            recorder.addMarkerNow();
            broadcastState();
        } else if (ACTION_SYNC_NOW.equals(action)) {
            evaluateDesiredState();
            syncManager.triggerSyncAsync(recorder.isRunning(), recorder.getCurrentMode(), true);
        } else if (ACTION_CONFIG_CHANGED.equals(action)) {
            recorder.setPowerMode(prefs.getPowerMode());
            recorder.setSensitivity(prefs.getMicSensitivity());
            evaluateDesiredState();
            syncManager.triggerSyncAsync(recorder.isRunning(), recorder.getCurrentMode(), true);
        } else {
            evaluateDesiredState();
        }

        ScheduleEngine.scheduleNextAlarm(this, prefs);
        broadcastState();
        return START_STICKY;
    }

    private void startManual() {
        if (!hasMicPermission()) {
            syncStatusText = "请先授予录音权限";
            broadcastState();
            return;
        }
        prefs.setManualActive(true);
        prefs.setSkipUntilMs(0L);
        pausedForLowBattery = false;
        ensureRecording("manual");
        promoteForegroundIfChanged(true, buildStatusLine());
        broadcastState();
        syncManager.triggerSyncAsync(true, "manual", true);
    }

    private void stopManual() {
        prefs.setManualActive(false);
        ScheduleEngine.WindowState ws = ScheduleEngine.evaluate(prefs, System.currentTimeMillis());
        if (ws.active && ws.currentEndMs > System.currentTimeMillis()) {
            prefs.setSkipUntilMs(ws.currentEndMs);
        }
        stopRecordingInternal();
        ScheduleEngine.scheduleNextAlarm(this, prefs);
        promoteForegroundIfChanged(false, "已停止录音 · 正在同步");
        broadcastState();
        syncManager.triggerSyncAsync(false, "idle", true);
        scheduleIdleSleepCheck();
    }

    private void evaluateDesiredState() {
        long now = System.currentTimeMillis();
        int batt = readBatteryPercent();
        boolean charging = isCharging();
        int lowThreshold = prefs.getLowBatteryPct();

        if (!charging && batt > 0 && batt <= lowThreshold) {
            if (recorder.isRunning()) {
                pausedForLowBattery = true;
                stopRecordingInternal();
            }
        } else if (pausedForLowBattery && (charging || batt >= lowThreshold + 5)) {
            pausedForLowBattery = false;
        }

        boolean manual = prefs.isManualActive();
        ScheduleEngine.WindowState ws = ScheduleEngine.evaluate(prefs, now);

        if (!pausedForLowBattery && hasMicPermission()) {
            if (manual) {
                ensureRecording("manual");
            } else if (ws.active) {
                ensureRecording("auto");
            } else if (recorder.isRunning()) {
                stopRecordingInternal();
            }
        }

        // Periodic 7-day cleanup every 6 hours
        if (now - lastCleanupMs > 6 * 3600_000L) {
            lastCleanupMs = now;
            StatFs sf = new StatFs(getFilesDir().getAbsolutePath());
            db.cleanupExpiredUploaded(prefs.getRetentionDays(), sf.getAvailableBytes());
        }

        ScheduleEngine.scheduleNextAlarm(this, prefs);
        promoteForegroundIfChanged(recorder.isRunning(), buildStatusLine());

        if (recorder.isRunning()) {
            // Only run low-frequency 10-min battery/schedule guard while actively recording
            mainHandler.removeCallbacks(recordingGuardTick);
            mainHandler.postDelayed(recordingGuardTick, 10 * 60_000L);
        } else {
            mainHandler.removeCallbacks(recordingGuardTick);
            if (db.getStats().pendingChunks > 0) {
                syncManager.triggerSyncAsync(false, "idle", false);
            }
            scheduleIdleSleepCheck();
        }
    }

    private void ensureRecording(String mode) {
        if (!hasMicPermission()) return;
        boolean wasRunning = recorder.isRunning();
        promoteForegroundIfChanged(true, buildStatusLineFor(true, mode));
        if (!wasRunning && wakeLock != null && !wakeLock.isHeld()) {
            try { wakeLock.acquire(); } catch (Throwable ignored) {}
        }
        recorder.start(mode, prefs.getBitrate(), prefs.getChunkMinutes(), prefs.getPowerMode(), prefs.getMicSensitivity());
        if (!wasRunning) {
            syncManager.triggerSyncAsync(true, mode, true);
        }
    }

    private void stopRecordingInternal() {
        cancelSniffAlarm();
        boolean wasRunning = recorder.isRunning();
        recorder.stop();
        micWaiting = false;
        micSilenced = false;
        if (wakeLock != null && wakeLock.isHeld()) {
            try { wakeLock.release(); } catch (Throwable ignored) {}
        }
        if (wasRunning) {
            syncManager.triggerSyncAsync(false, "idle", true);
        }
    }

    private void scheduleSniffAlarm(long delayMs) {
        try {
            AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
            if (am == null) return;
            Intent i = new Intent(this, WatchBootReceiver.class);
            i.setAction(ACTION_SNIFF_WAKE);
            PendingIntent pi = PendingIntent.getBroadcast(
                    this, SNIFF_ALARM_REQ_CODE, i,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            long triggerAt = System.currentTimeMillis() + Math.max(4_000L, delayMs);
            if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi);
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi);
            }
        } catch (Throwable e) {
            Log.w(TAG, "scheduleSniffAlarm warn: " + e.getMessage());
        }
    }

    private void cancelSniffAlarm() {
        try {
            AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
            if (am == null) return;
            Intent i = new Intent(this, WatchBootReceiver.class);
            i.setAction(ACTION_SNIFF_WAKE);
            PendingIntent pi = PendingIntent.getBroadcast(
                    this, SNIFF_ALARM_REQ_CODE, i,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            am.cancel(pi);
        } catch (Throwable ignored) {
        }
    }

    /**
     * When NOT recording (e.g. after 21:00 or manually stopped), gracefully stop the foreground service
     * once sync finishes so the watch AP enters true MCU deep sleep (zero overnight drain, zero FGS timeout!).
     * Exact AlarmManager will wake the service on time for the next scheduled recording window.
     */
    private void scheduleIdleSleepCheck() {
        mainHandler.removeCallbacks(idleSleepRunnable);
        mainHandler.postDelayed(idleSleepRunnable, 20_000L);
    }

    /**
     * When NOT recording:
     * - If scheduled auto-recording is enabled, KEEP the foreground service alive with zero AudioRecord
     *   and zero WakeLock so Android 14 preserves FOREGROUND_SERVICE_TYPE_MICROPHONE eligibility overnight
     *   and next morning's alarm starts recording un-silenced!
     * - Only stopSelf() when auto-recording is OFF and sync finished.
     */
    private final Runnable idleSleepRunnable = () -> {
        if (recorder != null && recorder.isRunning()) return;
        if (syncManager != null && syncManager.isSyncing()) {
            scheduleIdleSleepCheck();
            return;
        }
        ScheduleEngine.scheduleNextAlarm(this, prefs);
        if (prefs.isAutoEnabled()) {
            cancelSniffAlarm();
            if (wakeLock != null && wakeLock.isHeld()) {
                try { wakeLock.release(); } catch (Throwable ignored) {}
            }
            promoteForegroundIfChanged(false, "定时待机中 · 到点自动开录", false);
            Log.i(TAG, "Scheduled overnight standby -> mic & wakelock released, FGS kept alive to preserve MIC eligibility");
            return;
        }
        Log.i(TAG, "Idle & auto OFF & sync finished -> stopping watch FGS cleanly");
        stopForeground(true);
        stopSelf();
    };

    private final Runnable recordingGuardTick = new Runnable() {
        @Override
        public void run() {
            evaluateDesiredState();
            broadcastState();
        }
    };

    private boolean hasMicPermission() {
        return checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasBtConnectPermission() {
        return Build.VERSION.SDK_INT < 31
                || checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    private String buildStatusLine() {
        boolean rec = recorder != null && recorder.isRunning();
        return buildStatusLineFor(rec, rec ? recorder.getCurrentMode() : "idle");
    }

    // Static text (no ticking seconds!) so NotificationManager & MCU Offload are NEVER spammed
    private String buildStatusLineFor(boolean rec, String mode) {
        if (rec) {
            String tag = "auto".equals(mode) ? "定时录音中" : "手动录音中";
            if (micSilenced) return "麦克风被系统静音 · 请点开语忆";
            if (micWaiting) return tag + " (等待麦克风)";
            int pm = prefs.getPowerMode();
            if (pm == WatchPrefs.POWER_MODE_DEEP_SLEEP) return tag + " · 深度省电";
            if (pm == WatchPrefs.POWER_MODE_SMART_VAD) return tag + " · 语音省电";
            return tag;
        }
        if (pausedForLowBattery) return "低电量已暂停";
        if (prefs != null && prefs.isAutoEnabled()) return "定时待机中 · 到点自动开录";
        return "语忆同步中";
    }

    private synchronized void promoteForegroundIfChanged(boolean useMicType, String statusText) {
        promoteForegroundIfChanged(useMicType, statusText, false);
    }

    /**
     * Decouples visual recording state (blue vs neutral icon + chronometer) from the Android 14
     * FGS capability type (MICROPHONE kept alive whenever auto-schedule is enabled).
     * Always uses one stable notification ID (NOTIF_ID_RECORDING) to avoid notification churn.
     */
    private synchronized void promoteForegroundIfChanged(boolean useMicType, String statusText, boolean forceUpgrade) {
        boolean recordingVisual = useMicType && hasMicPermission();
        boolean wantMicCapability = (recordingVisual || (prefs != null && prefs.isAutoEnabled())) && hasMicPermission();
        if (!forceUpgrade && lastNotifInit && lastNotifRecording == recordingVisual && statusText.equals(lastNotifText)) {
            if (!wantMicCapability || lastNotifHasMicType) {
                return;
            }
        }

        int targetId = NOTIF_ID_RECORDING;
        Notification notif = buildNotification(targetId, statusText, recordingVisual && !micSilenced);
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                int type;
                if (wantMicCapability) {
                    type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                    if (hasBtConnectPermission()) {
                        type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
                    }
                } else if (hasBtConnectPermission()) {
                    type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
                } else {
                    type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                }
                startForeground(targetId, notif, type);
                lastNotifHasMicType = (type & ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) != 0;
            } else if (Build.VERSION.SDK_INT >= 30) {
                int type = wantMicCapability
                        ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                        : ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
                startForeground(targetId, notif, type);
                lastNotifHasMicType = wantMicCapability;
            } else {
                startForeground(targetId, notif);
                lastNotifHasMicType = wantMicCapability;
            }
            lastNotifInit = true;
            lastNotifRecording = recordingVisual;
            lastNotifText = statusText;
        } catch (Throwable e) {
            Log.w(TAG, "promoteForeground fallback (bg mic restriction): " + e.getMessage());
            try {
                if (Build.VERSION.SDK_INT >= 34 && hasBtConnectPermission()) {
                    startForeground(targetId, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
                } else {
                    startForeground(targetId, notif);
                }
                lastNotifInit = true;
                lastNotifRecording = recordingVisual;
                lastNotifHasMicType = false;
                lastNotifText = statusText;
            } catch (Throwable ignored) {
            }
        }

        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.cancel(NOTIF_ID_IDLE);
                nm.cancel(LEGACY_NOTIF_1);
                nm.cancel(LEGACY_NOTIF_2);
            }
        } catch (Throwable ignored) {
        }
    }

    private Notification buildNotification(int notifId, String statusText, boolean recordingNow) {
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        int iconRes = recordingNow ? R.drawable.ic_yuyi_mic_active : R.drawable.ic_yuyi_mic_idle;
        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(iconRes)
                .setContentTitle(recordingNow ? "语忆 · 正在录音" : "语忆 · 未录音")
                .setContentText(statusText)
                .setColor(recordingNow ? 0xFF0A84FF : 0xFF8E8E93)
                .setColorized(recordingNow)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setContentIntent(pi);

        if (recordingNow) {
            long start = System.currentTimeMillis() - (recorder != null ? recorder.getSessionElapsedMs() : 0L);
            builder.setWhen(start).setShowWhen(true).setUsesChronometer(true);
        }

        // Preserve user-approved 12 o'clock watchface icons (Blue mic when recording, White mic when idle)
        try {
            Status ongoingStatus = new Status.Builder()
                    .addTemplate("#status#")
                    .addPart("status", new Status.TextPart(statusText))
                    .build();
            OngoingActivity ongoing = new OngoingActivity.Builder(this, notifId, builder)
                    .setAnimatedIcon(iconRes)
                    .setStaticIcon(iconRes)
                    .setTitle(recordingNow ? "正在录音" : "语忆同步")
                    .setTouchIntent(pi)
                    .setStatus(ongoingStatus)
                    .build();
            ongoing.apply(this);
        } catch (Throwable e) {
            Log.d(TAG, "OngoingActivity skipped: " + e.getMessage());
        }
        return builder.build();
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                try { nm.deleteNotificationChannel("yuyi_watch_recorder_v1"); } catch (Throwable ignored) {}
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    NotificationChannel ch = new NotificationChannel(
                            CHANNEL_ID, "语忆后台录音与同步", NotificationManager.IMPORTANCE_LOW);
                    ch.setSound(null, null);
                    ch.enableVibration(false);
                    ch.setShowBadge(false);
                    nm.createNotificationChannel(ch);
                }
            }
        }
    }

    private int readBatteryPercent() {
        try {
            Intent bi = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (bi != null) {
                int level = bi.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = bi.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                if (level >= 0 && scale > 0) return (level * 100) / scale;
            }
        } catch (Throwable ignored) {
        }
        return 100;
    }

    private boolean isCharging() {
        try {
            Intent bi = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (bi != null) {
                int st = bi.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                return st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private void broadcastState() {
        Intent i = new Intent(BROADCAST_STATE);
        i.setPackage(getPackageName());
        i.putExtra("recording", recorder != null && recorder.isRunning());
        i.putExtra("mode", recorder != null ? recorder.getCurrentMode() : "idle");
        i.putExtra("elapsed_ms", recorder != null ? recorder.getSessionElapsedMs() : 0L);
        i.putExtra("sealed_count", recorder != null ? recorder.getSealedCount() : 0);
        i.putExtra("level", recorder != null ? recorder.getInstantLevel() : 0f);
        i.putExtra("mic_waiting", micWaiting);
        i.putExtra("mic_silenced", micSilenced);
        i.putExtra("low_batt_paused", pausedForLowBattery);
        i.putExtra("syncing", syncManager != null && syncManager.isSyncing());
        i.putExtra("sync_text", syncStatusText);
        sendBroadcast(i);
    }

    @Override
    public void onDestroy() {
        activeInstance = null;
        mainHandler.removeCallbacks(recordingGuardTick);
        mainHandler.removeCallbacks(idleSleepRunnable);
        if (syncManager != null) syncManager.stopPullServer();
        stopRecordingInternal();
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.cancel(NOTIF_ID_RECORDING);
                nm.cancel(NOTIF_ID_IDLE);
            }
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
