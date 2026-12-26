package com.yaling.yuyi.watch;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class WatchPrefs {

    private static final String PREF_NAME = "yuyi_watch_prefs";

    private static final String KEY_AUTO_ENABLED = "auto_enabled";
    private static final String KEY_SCHEDULES_JSON = "schedules_json";
    private static final String KEY_BITRATE = "bitrate";
    private static final String KEY_CHUNK_MINUTES = "chunk_minutes";
    private static final String KEY_RETENTION_DAYS = "retention_days";
    private static final String KEY_LOW_BATTERY_PCT = "low_battery_pct";
    private static final String KEY_VAD_POWER_SAVE = "vad_power_save";
    private static final String KEY_POWER_MODE = "power_mode";
    private static final String KEY_MIC_SENSITIVITY = "mic_sensitivity";
    private static final String KEY_CONFIG_VERSION = "config_version";

    public static final int POWER_MODE_CONTINUOUS = 0; // Full non-stop recording
    public static final int POWER_MODE_SMART_VAD = 1;  // Mic on, silence sleeps encoder + batch sync
    public static final int POWER_MODE_DEEP_SLEEP = 2; // Silence >60s releases mic & wakelock, sniffs every 10s (max battery)

    public static final int SENSITIVITY_NORMAL = 0; // Standard (for louder environments)
    public static final int SENSITIVITY_HIGH = 1;   // High (default: optimized for wrist / sleeve)
    public static final int SENSITIVITY_MAX = 2;    // Max (for soft speech / distance)
    private static final String KEY_SKIP_UNTIL_MS = "skip_until_ms";
    private static final String KEY_MANUAL_ACTIVE = "manual_active";
    private static final String KEY_TARGET_BT_MAC = "target_bt_mac";
    private static final String KEY_LAST_SYNC_MS = "last_sync_ms";
    private static final String KEY_LAST_SYNC_MSG = "last_sync_msg";

    public static final class ScheduleSlot {
        public String id;
        public boolean enabled;
        public int startMin; // 0..1439
        public int endMin;   // 1..1440 (1440 = 24:00)
        public int daysMask; // bit 0=Sun..bit 6=Sat; 0x7F = every day

        public ScheduleSlot(String id, boolean enabled, int startMin, int endMin, int daysMask) {
            this.id = id;
            this.enabled = enabled;
            this.startMin = Math.max(0, Math.min(1439, startMin));
            this.endMin = Math.max(1, Math.min(1440, endMin));
            this.daysMask = daysMask == 0 ? 0x7F : daysMask;
        }

        public JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("enabled", enabled);
            o.put("start_min", startMin);
            o.put("end_min", endMin);
            o.put("days_mask", daysMask);
            return o;
        }

        public static ScheduleSlot fromJson(JSONObject o) {
            return new ScheduleSlot(
                    o.optString("id", "slot_1"),
                    o.optBoolean("enabled", true),
                    o.optInt("start_min", 9 * 60),
                    o.optInt("end_min", 21 * 60),
                    o.optInt("days_mask", 0x7F)
            );
        }

        public String formatRange() {
            return formatMinutes(startMin) + " - " + formatMinutes(endMin);
        }

        public static String formatMinutes(int totalMin) {
            if (totalMin >= 1440) return "24:00";
            int h = Math.max(0, totalMin) / 60;
            int m = Math.max(0, totalMin) % 60;
            return String.format(Locale.US, "%02d:%02d", h, m);
        }

        public String formatDays() {
            if ((daysMask & 0x7F) == 0x7F) return "每天";
            if ((daysMask & 0x7F) == 0x3E) return "工作日";
            if ((daysMask & 0x7F) == 0x41) return "周末";
            String[] names = {"日", "一", "二", "三", "四", "五", "六"};
            StringBuilder sb = new StringBuilder("周");
            for (int i = 0; i < 7; i++) {
                if ((daysMask & (1 << i)) != 0) sb.append(names[i]);
            }
            return sb.toString();
        }
    }

    private final SharedPreferences sp;

    public WatchPrefs(Context ctx) {
        this.sp = ctx.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    public boolean isAutoEnabled() {
        return sp.getBoolean(KEY_AUTO_ENABLED, false);
    }

    public void setAutoEnabled(boolean enabled) {
        sp.edit().putBoolean(KEY_AUTO_ENABLED, enabled)
                .putLong(KEY_SKIP_UNTIL_MS, 0L)
                .putLong(KEY_CONFIG_VERSION, System.currentTimeMillis())
                .apply();
    }

    public boolean isVadPowerSave() {
        return getPowerMode() > POWER_MODE_CONTINUOUS;
    }

    public void setVadPowerSave(boolean enabled) {
        setPowerMode(enabled ? POWER_MODE_DEEP_SLEEP : POWER_MODE_CONTINUOUS);
    }

    public int getPowerMode() {
        if (sp.contains(KEY_POWER_MODE)) {
            int m = sp.getInt(KEY_POWER_MODE, POWER_MODE_DEEP_SLEEP);
            return Math.max(0, Math.min(2, m));
        }
        return sp.getBoolean(KEY_VAD_POWER_SAVE, true) ? POWER_MODE_DEEP_SLEEP : POWER_MODE_CONTINUOUS;
    }

    public void setPowerMode(int mode) {
        int clamped = Math.max(0, Math.min(2, mode));
        sp.edit()
                .putInt(KEY_POWER_MODE, clamped)
                .putBoolean(KEY_VAD_POWER_SAVE, clamped > POWER_MODE_CONTINUOUS)
                .putLong(KEY_CONFIG_VERSION, System.currentTimeMillis())
                .apply();
    }

    public int getMicSensitivity() {
        int s = sp.getInt(KEY_MIC_SENSITIVITY, SENSITIVITY_HIGH);
        return Math.max(SENSITIVITY_NORMAL, Math.min(SENSITIVITY_MAX, s));
    }

    public void setMicSensitivity(int level) {
        int clamped = Math.max(SENSITIVITY_NORMAL, Math.min(SENSITIVITY_MAX, level));
        sp.edit().putInt(KEY_MIC_SENSITIVITY, clamped).apply();
    }

    public List<ScheduleSlot> getSchedules() {
        List<ScheduleSlot> list = new ArrayList<>();
        String raw = sp.getString(KEY_SCHEDULES_JSON, "");
        if (raw != null && !raw.isEmpty()) {
            try {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    list.add(ScheduleSlot.fromJson(arr.getJSONObject(i)));
                }
            } catch (Exception ignored) {
            }
        }
        if (list.isEmpty()) {
            list.add(new ScheduleSlot("default_day", true, 9 * 60, 21 * 60, 0x7F));
        }
        return list;
    }

    public void saveSchedules(List<ScheduleSlot> slots, boolean bumpVersion) {
        try {
            JSONArray arr = new JSONArray();
            for (ScheduleSlot s : slots) {
                arr.put(s.toJson());
            }
            SharedPreferences.Editor ed = sp.edit().putString(KEY_SCHEDULES_JSON, arr.toString());
            if (bumpVersion) {
                ed.putLong(KEY_CONFIG_VERSION, System.currentTimeMillis());
            }
            ed.apply();
        } catch (Exception ignored) {
        }
    }

    public int getBitrate() {
        return sp.getInt(KEY_BITRATE, 24000);
    }

    public void setBitrate(int bps) {
        int clamped = bps <= 16000 ? 16000 : (bps >= 32000 ? 32000 : 24000);
        sp.edit().putInt(KEY_BITRATE, clamped)
                .putLong(KEY_CONFIG_VERSION, System.currentTimeMillis())
                .apply();
    }

    public int getChunkMinutes() {
        return sp.getInt(KEY_CHUNK_MINUTES, 10);
    }

    public void setChunkMinutes(int mins) {
        int clamped = Math.max(1, Math.min(30, mins));
        sp.edit().putInt(KEY_CHUNK_MINUTES, clamped).apply();
    }

    public int getRetentionDays() {
        return sp.getInt(KEY_RETENTION_DAYS, 7);
    }

    public int getLowBatteryPct() {
        return sp.getInt(KEY_LOW_BATTERY_PCT, 10);
    }

    public long getConfigVersion() {
        return sp.getLong(KEY_CONFIG_VERSION, 1L);
    }

    public long getSkipUntilMs() {
        return sp.getLong(KEY_SKIP_UNTIL_MS, 0L);
    }

    public void setSkipUntilMs(long ms) {
        sp.edit().putLong(KEY_SKIP_UNTIL_MS, ms).apply();
    }

    public boolean isManualActive() {
        return sp.getBoolean(KEY_MANUAL_ACTIVE, false);
    }

    public void setManualActive(boolean active) {
        sp.edit().putBoolean(KEY_MANUAL_ACTIVE, active).apply();
    }

    public String getTargetBtMac() {
        return sp.getString(KEY_TARGET_BT_MAC, "");
    }

    public void setTargetBtMac(String mac) {
        sp.edit().putString(KEY_TARGET_BT_MAC, mac == null ? "" : mac).apply();
    }

    public long getLastSyncMs() {
        return sp.getLong(KEY_LAST_SYNC_MS, 0L);
    }

    public String getLastSyncMsg() {
        return sp.getString(KEY_LAST_SYNC_MSG, "尚未同步");
    }

    public void recordSyncResult(String msg) {
        sp.edit().putLong(KEY_LAST_SYNC_MS, System.currentTimeMillis())
                .putString(KEY_LAST_SYNC_MSG, msg)
                .apply();
    }

    public JSONObject exportConfigJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("config_version", getConfigVersion());
            o.put("auto_enabled", isAutoEnabled());
            o.put("vad_power_save", isVadPowerSave());
            o.put("power_mode", getPowerMode());
            o.put("bitrate", getBitrate());
            o.put("chunk_minutes", getChunkMinutes());
            o.put("retention_days", getRetentionDays());
            o.put("low_battery_pct", getLowBatteryPct());
            JSONArray arr = new JSONArray();
            for (ScheduleSlot s : getSchedules()) {
                arr.put(s.toJson());
            }
            o.put("schedules", arr);
        } catch (Exception ignored) {
        }
        return o;
    }

    public boolean applyRemoteConfig(JSONObject cfg) {
        if (cfg == null) return false;
        long remoteVer = cfg.optLong("config_version", 0L);
        if (remoteVer <= 0 || remoteVer <= getConfigVersion()) {
            return false;
        }
        SharedPreferences.Editor ed = sp.edit();
        ed.putLong(KEY_CONFIG_VERSION, remoteVer);
        if (cfg.has("auto_enabled")) ed.putBoolean(KEY_AUTO_ENABLED, cfg.optBoolean("auto_enabled", false));
        if (cfg.has("power_mode")) {
            int pm = Math.max(0, Math.min(2, cfg.optInt("power_mode", POWER_MODE_DEEP_SLEEP)));
            ed.putInt(KEY_POWER_MODE, pm);
            ed.putBoolean(KEY_VAD_POWER_SAVE, pm > POWER_MODE_CONTINUOUS);
        } else if (cfg.has("vad_power_save")) {
            boolean v = cfg.optBoolean("vad_power_save", true);
            ed.putBoolean(KEY_VAD_POWER_SAVE, v);
            ed.putInt(KEY_POWER_MODE, v ? POWER_MODE_DEEP_SLEEP : POWER_MODE_CONTINUOUS);
        }
        if (cfg.has("bitrate")) {
            int b = cfg.optInt("bitrate", 24000);
            ed.putInt(KEY_BITRATE, b <= 16000 ? 16000 : (b >= 32000 ? 32000 : 24000));
        }
        if (cfg.has("chunk_minutes")) {
            ed.putInt(KEY_CHUNK_MINUTES, Math.max(1, Math.min(30, cfg.optInt("chunk_minutes", 10))));
        }
        if (cfg.has("retention_days")) {
            ed.putInt(KEY_RETENTION_DAYS, Math.max(1, Math.min(30, cfg.optInt("retention_days", 7))));
        }
        if (cfg.has("low_battery_pct")) {
            ed.putInt(KEY_LOW_BATTERY_PCT, Math.max(5, Math.min(30, cfg.optInt("low_battery_pct", 10))));
        }
        JSONArray arr = cfg.optJSONArray("schedules");
        if (arr != null && arr.length() > 0) {
            ed.putString(KEY_SCHEDULES_JSON, arr.toString());
        }
        ed.putLong(KEY_SKIP_UNTIL_MS, 0L);
        ed.apply();
        return true;
    }
}
