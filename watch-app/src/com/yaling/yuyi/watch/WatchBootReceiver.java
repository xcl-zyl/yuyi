package com.yaling.yuyi.watch;

import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class WatchBootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String action = intent.getAction();
        WatchPrefs prefs = new WatchPrefs(context);

        if (WatchRecorderService.ACTION_SNIFF_WAKE.equals(action)) {
            if (!WatchRecorderService.wakeSniffDirect() && WatchRecorderService.peekIsRecording()) {
                WatchRecorderService.sendAction(context, WatchRecorderService.ACTION_SNIFF_WAKE);
            }
            return;
        }

        if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)
                || Intent.ACTION_POWER_CONNECTED.equals(action)) {
            if (ChunkDb.get(context).getStats().pendingChunks > 0 || prefs.isManualActive()
                    || ScheduleEngine.evaluate(prefs, System.currentTimeMillis()).active) {
                WatchRecorderService.sendAction(context, WatchRecorderService.ACTION_SYNC_NOW);
            }
            return;
        }

        if (ScheduleEngine.ACTION_SCHEDULE_TICK.equals(action)
                || Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                || Intent.ACTION_TIME_CHANGED.equals(action)
                || Intent.ACTION_TIMEZONE_CHANGED.equals(action)) {
            ScheduleEngine.scheduleNextAlarm(context, prefs);
            boolean shouldBeActive = prefs.isManualActive()
                    || ScheduleEngine.evaluate(prefs, System.currentTimeMillis()).active
                    || WatchRecorderService.peekIsRecording()
                    || ChunkDb.get(context).getStats().pendingChunks > 0;
            if (shouldBeActive) {
                WatchRecorderService.sendAction(context, WatchRecorderService.ACTION_EVAL_SCHEDULE);
            }
        }
    }
}
