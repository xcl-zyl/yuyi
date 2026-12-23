package com.yaling.yuyi.watch;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import java.util.Calendar;
import java.util.List;

/**
 * Supports multiple arbitrary daily/weekday time ranges, including:
 * - Standard daytime ranges (e.g. 09:00 - 21:00)
 * - Full 24h continuous mode (00:00 - 24:00)
 * - Overnight cross-midnight ranges (e.g. 22:00 - 06:00)
 *
 * Power-optimized: schedules ONLY at exact window transitions (no 15-min empty wakeups overnight!).
 */
public final class ScheduleEngine {

    public static final String ACTION_SCHEDULE_TICK = "com.yaling.yuyi.watch.ACTION_SCHEDULE_TICK";
    private static final int ALARM_REQ_CODE = 797501;

    public static final class WindowState {
        public boolean active;
        public long currentEndMs;
        public long nextTransitionMs;
        public String label;
    }

    public static WindowState evaluate(WatchPrefs prefs, long nowMs) {
        WindowState res = new WindowState();
        res.active = false;
        res.currentEndMs = 0L;
        res.nextTransitionMs = Long.MAX_VALUE;
        res.label = "";

        if (!prefs.isAutoEnabled()) {
            return res;
        }

        List<WatchPrefs.ScheduleSlot> slots = prefs.getSchedules();
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(nowMs);

        Calendar dayStartCal = (Calendar) cal.clone();
        dayStartCal.set(Calendar.HOUR_OF_DAY, 0);
        dayStartCal.set(Calendar.MINUTE, 0);
        dayStartCal.set(Calendar.SECOND, 0);
        dayStartCal.set(Calendar.MILLISECOND, 0);
        long todayZero = dayStartCal.getTimeInMillis();

        for (int dayOffset = -1; dayOffset <= 7; dayOffset++) {
            Calendar anchor = (Calendar) dayStartCal.clone();
            anchor.add(Calendar.DAY_OF_YEAR, dayOffset);
            long anchorZero = anchor.getTimeInMillis();
            int dowBit = 1 << (anchor.get(Calendar.DAY_OF_WEEK) - 1);

            for (WatchPrefs.ScheduleSlot slot : slots) {
                if (!slot.enabled) continue;
                if ((slot.daysMask & dowBit) == 0) continue;

                long winStart = anchorZero + slot.startMin * 60_000L;
                long winEnd;
                if (slot.startMin == 0 && slot.endMin >= 1440) {
                    winEnd = anchorZero + 1440 * 60_000L;
                } else if (slot.endMin > slot.startMin) {
                    winEnd = anchorZero + slot.endMin * 60_000L;
                } else {
                    winEnd = anchorZero + (1440 + slot.endMin) * 60_000L;
                }

                if (nowMs >= winStart && nowMs < winEnd) {
                    res.active = true;
                    if (winEnd > res.currentEndMs) {
                        res.currentEndMs = winEnd;
                        res.label = slot.formatRange();
                    }
                    if (winEnd < res.nextTransitionMs) {
                        res.nextTransitionMs = winEnd;
                    }
                } else if (winStart > nowMs && winStart < res.nextTransitionMs) {
                    res.nextTransitionMs = winStart;
                }
            }
        }

        long skipUntil = prefs.getSkipUntilMs();
        if (res.active && skipUntil > nowMs) {
            res.active = false;
            if (skipUntil < res.nextTransitionMs) {
                res.nextTransitionMs = skipUntil + 1000L;
            }
        }

        if (res.nextTransitionMs == Long.MAX_VALUE) {
            res.nextTransitionMs = todayZero + 24 * 3600_000L;
        }
        return res;
    }

    public static void scheduleNextAlarm(Context ctx, WatchPrefs prefs) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;

        Intent i = new Intent(ctx, WatchBootReceiver.class);
        i.setAction(ACTION_SCHEDULE_TICK);
        PendingIntent pi = PendingIntent.getBroadcast(
                ctx, ALARM_REQ_CODE, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        am.cancel(pi);

        if (!prefs.isAutoEnabled()) {
            return;
        }

        long now = System.currentTimeMillis();
        WindowState st = evaluate(prefs, now);
        // Wake ONLY at the actual next transition (window start or window end), zero 15-min empty wakeups!
        long triggerAt = Math.max(now + 15_000L, st.nextTransitionMs + 500L);

        try {
            if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi);
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi);
            }
        } catch (Throwable e) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi);
        }
    }
}
