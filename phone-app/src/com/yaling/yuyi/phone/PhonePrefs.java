package com.yaling.yuyi.phone;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Manages phone-side AI model configurations:
 * - Mode 1 (asr_llm): Built-in On-Device Offline ASR (SenseVoice + Silero VAD, zero API key) OR Cloud ASR
 *                     + Independent Text Analyzer LLM
 * - Mode 2 (multimodal): Dedicated Multimodal Direct Audio LLM (stored separately so switching modes
 *                        never overwrites your text model!)
 * - Chat QA LLM (shares Text Analyzer LLM by default)
 * - Zero hardcoded secrets in APK source; supports secure one-time provisioning via yuyi_seed_config.json
 *   (immediately deleted upon consumption).
 */
public class PhonePrefs {

    private static final String TAG = "YuyiPrefs";
    private static final String PREF_NAME = "yuyi_phone_prefs";

    public static final String ANALYSIS_MODE_ASR_LLM = "asr_llm";
    public static final String ANALYSIS_MODE_MULTIMODAL = "multimodal";

    public static final String ASR_ENGINE_LOCAL = "local";
    public static final String ASR_ENGINE_CLOUD = "cloud";

    public static final String PROTO_OPENAI = "openai";
    public static final String PROTO_GEMINI = "gemini";
    public static final String PROTO_ANTHROPIC = "anthropic";

    public static final String DEFAULT_ARK_BASE_URL = "https://ark.cn-beijing.volces.com/api/v3";
    public static final String DEFAULT_TEXT_MODEL = "";
    public static final String DEFAULT_MULTIMODAL_MODEL = "";

    public static final class ModelConfig {
        public String protocol; // openai | gemini | anthropic
        public String baseUrl;
        public String apiKey;
        public String model;

        public ModelConfig(String protocol, String baseUrl, String apiKey, String model) {
            this.protocol = protocol;
            this.baseUrl = baseUrl == null ? "" : baseUrl.trim();
            this.apiKey = apiKey == null ? "" : apiKey.trim();
            this.model = model == null ? "" : model.trim();
        }

        public boolean isReady() {
            return !baseUrl.isEmpty() && !apiKey.isEmpty() && !model.isEmpty();
        }
    }

    public static final class VendorPreset {
        public final String label;
        public final String protocol;
        public final String baseUrl;
        public final String defaultModel;
        public final boolean supportsAudioMultimodal;

        public VendorPreset(String label, String protocol, String baseUrl, String defaultModel, boolean multimodal) {
            this.label = label;
            this.protocol = protocol;
            this.baseUrl = baseUrl;
            this.defaultModel = defaultModel;
            this.supportsAudioMultimodal = multimodal;
        }
    }

    // Text Analyzer & Chat LLM presets (supports any OpenAI-compatible, Gemini, or Anthropic endpoint)
    public static final VendorPreset[] LLM_PRESETS = new VendorPreset[]{
            new VendorPreset("DeepSeek (官方直连)", PROTO_OPENAI, "https://api.deepseek.com/v1", "deepseek-chat", false),
            new VendorPreset("OpenAI (GPT)", PROTO_OPENAI, "https://api.openai.com/v1", "gpt-4o-mini", false),
            new VendorPreset("Google Gemini (原生)", PROTO_GEMINI, "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash", true),
            new VendorPreset("Anthropic Claude (原生)", PROTO_ANTHROPIC, "https://api.anthropic.com", "claude-sonnet-4-20250514", false),
            new VendorPreset("火山方舟 · DeepSeek / Doubao", PROTO_OPENAI, DEFAULT_ARK_BASE_URL, "deepseek-v3-250324", false),
            new VendorPreset("硅基流动 SiliconFlow", PROTO_OPENAI, "https://api.siliconflow.cn/v1", "Qwen/Qwen2.5-72B-Instruct", false),
            new VendorPreset("OpenRouter (聚合网关)", PROTO_OPENAI, "https://openrouter.ai/api/v1", "google/gemini-2.5-flash", false),
            new VendorPreset("本地 Ollama / 自定义 OpenAI 兼容", PROTO_OPENAI, "http://192.168.1.100:11434/v1", "qwen2.5:14b", false)
    };

    // Dedicated Multimodal Audio-Direct presets
    public static final VendorPreset[] MULTIMODAL_PRESETS = new VendorPreset[]{
            new VendorPreset("Google Gemini 2.5 Flash（原生直传 M4A）", PROTO_GEMINI, "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash", true),
            new VendorPreset("OpenAI GPT-4o Audio（input_audio）", PROTO_OPENAI, "https://api.openai.com/v1", "gpt-4o-audio-preview", true),
            new VendorPreset("OpenRouter Gemini 2.5 Flash", PROTO_OPENAI, "https://openrouter.ai/api/v1", "google/gemini-2.5-flash", true),
            new VendorPreset("火山方舟 · Doubao 多模态", PROTO_OPENAI, DEFAULT_ARK_BASE_URL, "doubao-1-5-pro-32k-250115", true)
    };

    // Optional Cloud ASR presets (when user switches away from built-in offline SenseVoice)
    public static final VendorPreset[] ASR_PRESETS = new VendorPreset[]{
            new VendorPreset("硅基流动 SenseVoice (中文极速)", PROTO_OPENAI, "https://api.siliconflow.cn/v1", "FunAudioLLM/SenseVoiceSmall", false),
            new VendorPreset("Groq Whisper (免费极速)", PROTO_OPENAI, "https://api.groq.com/openai/v1", "whisper-large-v3-turbo", false),
            new VendorPreset("OpenAI Whisper", PROTO_OPENAI, "https://api.openai.com/v1", "whisper-1", false),
            new VendorPreset("自定义 / 本地 Whisper 兼容服务", PROTO_OPENAI, "http://192.168.1.100:8000/v1", "whisper-1", false)
    };

    public static final class ScheduleSlot {
        public String id;
        public boolean enabled;
        public int startMin;
        public int endMin;
        public int daysMask;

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
                    o.optString("id", "slot_" + System.currentTimeMillis()),
                    o.optBoolean("enabled", true),
                    o.optInt("start_min", 9 * 60),
                    o.optInt("end_min", 21 * 60),
                    o.optInt("days_mask", 0x7F)
            );
        }

        public String formatRange() {
            return formatMin(startMin) + " - " + formatMin(endMin);
        }

        public static String formatMin(int m) {
            if (m >= 1440) return "24:00";
            return String.format(Locale.US, "%02d:%02d", Math.max(0, m) / 60, Math.max(0, m) % 60);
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

    public PhonePrefs(Context ctx) {
        Context app = ctx.getApplicationContext();
        this.sp = app.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        consumeSeedConfigIfPresent(app);
    }

    /** Test-friendly constructor accepting a SharedPreferences instance directly. */
    public PhonePrefs(SharedPreferences sp) {
        this.sp = sp;
    }

    /**
     * Returns true when switching from oldBaseUrl to newBaseUrl crosses to a different
     * scheme://host:effectivePort while an existing API key is non-empty, so callers can clear
     * the stale key and prevent sending one vendor's secret to another vendor's endpoint.
     */
    public static boolean shouldClearKeyOnPresetSwitch(String oldBaseUrl, String oldKey, String newBaseUrl) {
        if (oldKey == null || oldKey.trim().isEmpty()) {
            return false;
        }
        String oldOrigin = normalizeEndpointOrigin(oldBaseUrl);
        String newOrigin = normalizeEndpointOrigin(newBaseUrl);
        if (oldOrigin.isEmpty()) {
            return false;
        }
        return !oldOrigin.equals(newOrigin);
    }

    /**
     * Returns true if currentKey is empty or still bound to the normalized scheme://host:port
     * of currentBaseUrl.
     */
    public static boolean isKeyBoundToEndpoint(String boundOrigin, String currentBaseUrl, String currentKey) {
        if (currentKey == null || currentKey.trim().isEmpty()) {
            return true;
        }
        String curOrigin = normalizeEndpointOrigin(currentBaseUrl);
        if (curOrigin.isEmpty()) {
            return false;
        }
        if (boundOrigin == null || boundOrigin.trim().isEmpty()) {
            return true;
        }
        return boundOrigin.trim().equals(curOrigin);
    }

    public static String normalizeEndpointOrigin(String rawUrl) {
        if (rawUrl == null) return "";
        String s = rawUrl.trim();
        if (s.isEmpty()) return "";
        try {
            URI uri = URI.create(s);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme != null && !scheme.isEmpty() && host != null && !host.isEmpty()) {
                String lowerScheme = scheme.toLowerCase(Locale.US);
                String lowerHost = host.toLowerCase(Locale.US);
                int port = uri.getPort();
                if (port <= 0) {
                    port = "http".equals(lowerScheme) ? 80 : ("https".equals(lowerScheme) ? 443 : -1);
                }
                return port > 0 ? (lowerScheme + "://" + lowerHost + ":" + port) : (lowerScheme + "://" + lowerHost);
            }
        } catch (Throwable ignored) {
        }
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s.toLowerCase(Locale.US);
    }

    /**
     * Securely ingests a one-time drop-in provisioning JSON (e.g. pushed via ADB during setup)
     * into private SharedPreferences and immediately deletes the seed file.
     */
    private void consumeSeedConfigIfPresent(Context app) {
        File extDir = app.getExternalFilesDir(null);
        File[] candidates = new File[]{
                extDir != null ? new File(extDir, "yuyi_seed_config.json") : null,
                new File(app.getFilesDir(), "yuyi_seed_config.json")
        };
        for (File f : candidates) {
            if (f == null || !f.exists() || !f.isFile()) continue;
            try (FileInputStream fis = new FileInputStream(f)) {
                byte[] buf = new byte[(int) Math.min(f.length(), 65536)];
                int n = fis.read(buf);
                if (n > 0) {
                    JSONObject obj = new JSONObject(new String(buf, 0, n, StandardCharsets.UTF_8));
                    SharedPreferences.Editor ed = sp.edit();
                    applySeedJson(obj, ed);
                    ed.apply();
                    Log.i(TAG, "Consumed one-time yuyi_seed_config.json into private prefs");
                }
            } catch (Throwable e) {
                Log.w(TAG, "Failed to consume seed config: " + e.getMessage());
            } finally {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    private void applySeedJson(JSONObject obj, SharedPreferences.Editor ed) {
        if (obj.has("analysis_mode")) ed.putString("analysis_mode", obj.optString("analysis_mode", ANALYSIS_MODE_ASR_LLM));
        if (obj.has("asr_engine")) ed.putString("asr_engine", obj.optString("asr_engine", ASR_ENGINE_LOCAL));
        if (obj.has("auto_local_asr")) ed.putBoolean("auto_local_asr", obj.optBoolean("auto_local_asr", true));
        if (obj.has("auto_cloud_analyze")) ed.putBoolean("auto_cloud_analyze", obj.optBoolean("auto_cloud_analyze", false));

        if (obj.has("asr_base_url")) ed.putString("asr_base_url", obj.optString("asr_base_url", "").trim());
        if (obj.has("asr_api_key")) {
            String k = obj.optString("asr_api_key", "").trim();
            String u = obj.has("asr_base_url") ? obj.optString("asr_base_url", "") : sp.getString("asr_base_url", "");
            ed.putString("asr_api_key", k);
            ed.putString("asr_key_origin", k.isEmpty() ? "" : normalizeEndpointOrigin(u));
        }
        if (obj.has("asr_model")) ed.putString("asr_model", obj.optString("asr_model", "").trim());

        if (obj.has("text_proto")) ed.putString("an_proto", obj.optString("text_proto", PROTO_OPENAI).trim());
        if (obj.has("text_base_url")) ed.putString("an_base_url", obj.optString("text_base_url", "").trim());
        if (obj.has("text_api_key")) {
            String k = obj.optString("text_api_key", "").trim();
            String u = obj.has("text_base_url") ? obj.optString("text_base_url", "") : sp.getString("an_base_url", "");
            ed.putString("an_api_key", k);
            ed.putString("an_key_origin", k.isEmpty() ? "" : normalizeEndpointOrigin(u));
        }
        if (obj.has("text_model")) ed.putString("an_model", obj.optString("text_model", "").trim());

        if (obj.has("mm_proto")) ed.putString("mm_proto", obj.optString("mm_proto", PROTO_OPENAI).trim());
        if (obj.has("mm_base_url")) ed.putString("mm_base_url", obj.optString("mm_base_url", "").trim());
        if (obj.has("mm_api_key")) {
            String k = obj.optString("mm_api_key", "").trim();
            String u = obj.has("mm_base_url") ? obj.optString("mm_base_url", "") : sp.getString("mm_base_url", "");
            ed.putString("mm_api_key", k);
            ed.putString("mm_key_origin", k.isEmpty() ? "" : normalizeEndpointOrigin(u));
        }
        if (obj.has("mm_model")) ed.putString("mm_model", obj.optString("mm_model", "").trim());

        if (obj.has("chat_share_analyzer")) ed.putBoolean("chat_share_analyzer", obj.optBoolean("chat_share_analyzer", true));
        if (obj.has("chat_proto")) ed.putString("chat_proto", obj.optString("chat_proto", PROTO_OPENAI).trim());
        if (obj.has("chat_base_url")) ed.putString("chat_base_url", obj.optString("chat_base_url", "").trim());
        if (obj.has("chat_api_key")) {
            String k = obj.optString("chat_api_key", "").trim();
            String u = obj.has("chat_base_url") ? obj.optString("chat_base_url", "") : sp.getString("chat_base_url", "");
            ed.putString("chat_api_key", k);
            ed.putString("chat_key_origin", k.isEmpty() ? "" : normalizeEndpointOrigin(u));
        }
        if (obj.has("chat_model")) ed.putString("chat_model", obj.optString("chat_model", "").trim());
    }

    // --- Theme Mode ("system" | "light" | "dark") ---
    public static final String THEME_SYSTEM = "system";
    public static final String THEME_LIGHT = "light";
    public static final String THEME_DARK = "dark";

    public String getThemeMode() {
        return sp.getString("ui_theme_mode", THEME_SYSTEM);
    }

    public void setThemeMode(String mode) {
        sp.edit().putString("ui_theme_mode", mode).apply();
    }

    // --- Analysis Mode ---
    public String getAnalysisMode() {
        return sp.getString("analysis_mode", ANALYSIS_MODE_ASR_LLM);
    }

    public void setAnalysisMode(String mode) {
        sp.edit().putString("analysis_mode", mode).apply();
    }

    public String getAsrEngine() {
        return sp.getString("asr_engine", ASR_ENGINE_LOCAL);
    }

    public void setAsrEngine(String engine) {
        sp.edit().putString("asr_engine", ASR_ENGINE_CLOUD.equals(engine) ? ASR_ENGINE_CLOUD : ASR_ENGINE_LOCAL).apply();
    }

    public boolean isLocalAsrSelected() {
        return ASR_ENGINE_LOCAL.equals(getAsrEngine());
    }

    public boolean isAutoLocalAsrEnabled() {
        return sp.getBoolean("auto_local_asr", true);
    }

    public void setAutoLocalAsrEnabled(boolean enabled) {
        sp.edit().putBoolean("auto_local_asr", enabled).apply();
    }

    public boolean isAutoCloudAnalyzeEnabled() {
        return sp.getBoolean("auto_cloud_analyze", false);
    }

    public void setAutoCloudAnalyzeEnabled(boolean enabled) {
        sp.edit().putBoolean("auto_cloud_analyze", enabled).apply();
    }

    public boolean isAutoAnalyzeEnabled() {
        return isAutoLocalAsrEnabled() || isAutoCloudAnalyzeEnabled();
    }

    public void setAutoAnalyzeEnabled(boolean enabled) {
        setAutoLocalAsrEnabled(enabled);
        setAutoCloudAnalyzeEnabled(enabled);
    }

    public boolean isSkipSilentChunks() {
        return sp.getBoolean("skip_silent", true);
    }

    public void setSkipSilentChunks(boolean skip) {
        sp.edit().putBoolean("skip_silent", skip).apply();
    }

    // --- Offline Speaker Voiceprint Identification ---
    public boolean isSpeakerIdEnabled() {
        return sp.getBoolean("speaker_id_enabled", true);
    }

    public void setSpeakerIdEnabled(boolean enabled) {
        sp.edit().putBoolean("speaker_id_enabled", enabled).apply();
    }

    public float getSpeakerThreshold() {
        return sp.getFloat("speaker_id_threshold", 0.45f);
    }

    public void setSpeakerThreshold(float threshold) {
        sp.edit().putFloat("speaker_id_threshold", Math.max(0.30f, Math.min(0.68f, threshold))).apply();
    }

    private String readBoundApiKey(String keyPref, String originPref, String baseUrl) {
        String key = sp.getString(keyPref, "").trim();
        String boundOrigin = sp.getString(originPref, "");
        return isKeyBoundToEndpoint(boundOrigin, baseUrl, key) ? key : "";
    }

    private String resolveKeyForSave(String keyPref, String urlPref, String originPref, String newBaseUrl, String candidateKey) {
        String k = candidateKey == null ? "" : candidateKey.trim();
        if (k.isEmpty()) return "";
        String newOrigin = normalizeEndpointOrigin(newBaseUrl);
        if (newOrigin.isEmpty()) return "";

        String oldKey = sp.getString(keyPref, "").trim();
        String oldOrigin = sp.getString(originPref, "");
        if (oldOrigin == null || oldOrigin.isEmpty()) {
            oldOrigin = normalizeEndpointOrigin(sp.getString(urlPref, ""));
        }
        if (!oldKey.isEmpty() && k.equals(oldKey) && !oldOrigin.isEmpty() && !oldOrigin.equals(newOrigin)) {
            return "";
        }
        return k;
    }

    // --- Cloud ASR Config (only required when asr_engine == cloud; independent API key) ---
    public ModelConfig getAsrConfig() {
        String base = sp.getString("asr_base_url", "");
        String key = readBoundApiKey("asr_api_key", "asr_key_origin", base);
        return new ModelConfig(
                PROTO_OPENAI,
                base,
                key,
                sp.getString("asr_model", "")
        );
    }

    public void saveAsrConfig(String baseUrl, String apiKey, String model) {
        String cleanBase = baseUrl == null ? "" : baseUrl.trim();
        String cleanKey = resolveKeyForSave("asr_api_key", "asr_base_url", "asr_key_origin", cleanBase, apiKey);
        sp.edit()
                .putString("asr_base_url", cleanBase)
                .putString("asr_api_key", cleanKey)
                .putString("asr_key_origin", cleanKey.isEmpty() ? "" : normalizeEndpointOrigin(cleanBase))
                .putString("asr_model", model == null ? "" : model.trim())
                .apply();
    }

    // --- Text Analyzer LLM Config (Mode 1: ASR + Text LLM, also default for Daily Overview & Chat) ---
    public ModelConfig getTextAnalyzerConfig() {
        String base = sp.getString("an_base_url", "");
        String key = readBoundApiKey("an_api_key", "an_key_origin", base);
        return new ModelConfig(
                sp.getString("an_proto", PROTO_OPENAI),
                base,
                key,
                sp.getString("an_model", "")
        );
    }

    public void saveTextAnalyzerConfig(String proto, String baseUrl, String apiKey, String model) {
        String cleanBase = baseUrl == null ? "" : baseUrl.trim();
        String cleanKey = resolveKeyForSave("an_api_key", "an_base_url", "an_key_origin", cleanBase, apiKey);
        sp.edit()
                .putString("an_proto", proto)
                .putString("an_base_url", cleanBase)
                .putString("an_api_key", cleanKey)
                .putString("an_key_origin", cleanKey.isEmpty() ? "" : normalizeEndpointOrigin(cleanBase))
                .putString("an_model", model == null ? "" : model.trim())
                .apply();
    }

    // --- Dedicated Multimodal Audio-Direct LLM Config (Mode 2: Direct Audio Upload; independent API key) ---
    public ModelConfig getMultimodalConfig() {
        String base = sp.getString("mm_base_url", "");
        String key = readBoundApiKey("mm_api_key", "mm_key_origin", base);
        return new ModelConfig(
                sp.getString("mm_proto", PROTO_OPENAI),
                base,
                key,
                sp.getString("mm_model", "")
        );
    }

    public void saveMultimodalConfig(String proto, String baseUrl, String apiKey, String model) {
        String cleanBase = baseUrl == null ? "" : baseUrl.trim();
        String cleanKey = resolveKeyForSave("mm_api_key", "mm_base_url", "mm_key_origin", cleanBase, apiKey);
        sp.edit()
                .putString("mm_proto", proto)
                .putString("mm_base_url", cleanBase)
                .putString("mm_api_key", cleanKey)
                .putString("mm_key_origin", cleanKey.isEmpty() ? "" : normalizeEndpointOrigin(cleanBase))
                .putString("mm_model", model == null ? "" : model.trim())
                .apply();
    }

    /**
     * Active analyzer config corresponding to the currently selected analysis mode.
     */
    public ModelConfig getAnalyzerConfig() {
        if (ANALYSIS_MODE_MULTIMODAL.equals(getAnalysisMode())) {
            return getMultimodalConfig();
        }
        return getTextAnalyzerConfig();
    }

    public void saveAnalyzerConfig(String proto, String baseUrl, String apiKey, String model) {
        saveTextAnalyzerConfig(proto, baseUrl, apiKey, model);
    }

    // --- Chat LLM Config ---
    public boolean isChatSharingAnalyzer() {
        return sp.getBoolean("chat_share_analyzer", true);
    }

    public void setChatSharingAnalyzer(boolean share) {
        sp.edit().putBoolean("chat_share_analyzer", share).apply();
    }

    public ModelConfig getStandaloneChatConfig() {
        String base = sp.getString("chat_base_url", "");
        String key = readBoundApiKey("chat_api_key", "chat_key_origin", base);
        return new ModelConfig(
                sp.getString("chat_proto", PROTO_OPENAI),
                base,
                key,
                sp.getString("chat_model", "")
        );
    }

    public ModelConfig getChatConfig() {
        if (isChatSharingAnalyzer()) {
            return getTextAnalyzerConfig();
        }
        return getStandaloneChatConfig();
    }

    public void saveChatConfig(String proto, String baseUrl, String apiKey, String model) {
        String cleanBase = baseUrl == null ? "" : baseUrl.trim();
        String cleanKey = resolveKeyForSave("chat_api_key", "chat_base_url", "chat_key_origin", cleanBase, apiKey);
        sp.edit()
                .putString("chat_proto", proto)
                .putString("chat_base_url", cleanBase)
                .putString("chat_api_key", cleanKey)
                .putString("chat_key_origin", cleanKey.isEmpty() ? "" : normalizeEndpointOrigin(cleanBase))
                .putString("chat_model", model == null ? "" : model.trim())
                .apply();
    }

    // --- Remote Watch Config ---
    public long getWatchConfigVersion() {
        return sp.getLong("w_cfg_ver", 1L);
    }

    public boolean isWatchAutoEnabled() {
        return sp.getBoolean("w_auto_enabled", false);
    }

    public static final int WATCH_POWER_CONTINUOUS = 0;
    public static final int WATCH_POWER_SMART_VAD = 1;
    public static final int WATCH_POWER_DEEP_SLEEP = 2;

    public boolean isWatchVadPowerSave() {
        return getWatchPowerMode() > WATCH_POWER_CONTINUOUS;
    }

    public int getWatchPowerMode() {
        if (sp.contains("w_power_mode")) {
            return Math.max(0, Math.min(2, sp.getInt("w_power_mode", WATCH_POWER_DEEP_SLEEP)));
        }
        return sp.getBoolean("w_vad_power_save", true) ? WATCH_POWER_DEEP_SLEEP : WATCH_POWER_CONTINUOUS;
    }

    public String getWatchBtMac() {
        return sp.getString("ws_bt_mac", "");
    }

    public void setWatchBtMac(String mac) {
        if (mac != null && !mac.trim().isEmpty()) {
            sp.edit().putString("ws_bt_mac", mac.trim()).apply();
        }
    }

    public int getWatchBitrate() {
        return sp.getInt("w_bitrate", 24000);
    }

    public int getWatchChunkMinutes() {
        return sp.getInt("w_chunk_minutes", 10);
    }

    public int getWatchRetentionDays() {
        return sp.getInt("w_retention_days", 7);
    }

    public int getWatchLowBatteryPct() {
        return sp.getInt("w_low_batt", 10);
    }

    public List<ScheduleSlot> getWatchSchedules() {
        List<ScheduleSlot> out = new ArrayList<>();
        String raw = sp.getString("w_schedules", "");
        if (raw != null && !raw.isEmpty()) {
            try {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    out.add(ScheduleSlot.fromJson(arr.getJSONObject(i)));
                }
            } catch (Exception ignored) {
            }
        }
        if (out.isEmpty()) {
            out.add(new ScheduleSlot("default_day", true, 9 * 60, 21 * 60, 0x7F));
        }
        return out;
    }

    public void saveWatchConfig(boolean autoEnabled, int powerMode, List<ScheduleSlot> slots, int bitrate, int chunkMin, int retentionDays, int lowBatt) {
        try {
            int pm = Math.max(0, Math.min(2, powerMode));
            JSONArray arr = new JSONArray();
            for (ScheduleSlot s : slots) arr.put(s.toJson());
            sp.edit()
                    .putBoolean("w_auto_enabled", autoEnabled)
                    .putInt("w_power_mode", pm)
                    .putBoolean("w_vad_power_save", pm > WATCH_POWER_CONTINUOUS)
                    .putString("w_schedules", arr.toString())
                    .putInt("w_bitrate", bitrate)
                    .putInt("w_chunk_minutes", Math.max(1, Math.min(30, chunkMin)))
                    .putInt("w_retention_days", Math.max(1, Math.min(30, retentionDays)))
                    .putInt("w_low_batt", Math.max(5, Math.min(30, lowBatt)))
                    .putLong("w_cfg_ver", System.currentTimeMillis())
                    .apply();
        } catch (Exception ignored) {
        }
    }

    public void saveWatchConfig(boolean autoEnabled, boolean vadPowerSave, List<ScheduleSlot> slots, int bitrate, int chunkMin, int retentionDays, int lowBatt) {
        saveWatchConfig(autoEnabled, vadPowerSave ? WATCH_POWER_DEEP_SLEEP : WATCH_POWER_CONTINUOUS, slots, bitrate, chunkMin, retentionDays, lowBatt);
    }

    public void saveWatchConfig(boolean autoEnabled, List<ScheduleSlot> slots, int bitrate, int chunkMin, int retentionDays, int lowBatt) {
        saveWatchConfig(autoEnabled, isWatchVadPowerSave(), slots, bitrate, chunkMin, retentionDays, lowBatt);
    }

    public void adoptWatchConfigIfNewer(JSONObject watchCfg) {
        if (watchCfg == null) return;
        long wVer = watchCfg.optLong("config_version", 0L);
        if (wVer > getWatchConfigVersion()) {
            SharedPreferences.Editor ed = sp.edit();
            ed.putLong("w_cfg_ver", wVer);
            ed.putBoolean("w_auto_enabled", watchCfg.optBoolean("auto_enabled", false));
            if (watchCfg.has("power_mode")) {
                int pm = Math.max(0, Math.min(2, watchCfg.optInt("power_mode", WATCH_POWER_DEEP_SLEEP)));
                ed.putInt("w_power_mode", pm);
                ed.putBoolean("w_vad_power_save", pm > WATCH_POWER_CONTINUOUS);
            } else if (watchCfg.has("vad_power_save")) {
                boolean v = watchCfg.optBoolean("vad_power_save", true);
                ed.putBoolean("w_vad_power_save", v);
                ed.putInt("w_power_mode", v ? WATCH_POWER_DEEP_SLEEP : WATCH_POWER_CONTINUOUS);
            }
            ed.putInt("w_bitrate", watchCfg.optInt("bitrate", 24000));
            ed.putInt("w_chunk_minutes", watchCfg.optInt("chunk_minutes", 10));
            ed.putInt("w_retention_days", watchCfg.optInt("retention_days", 7));
            ed.putInt("w_low_batt", watchCfg.optInt("low_battery_pct", 10));
            JSONArray arr = watchCfg.optJSONArray("schedules");
            if (arr != null && arr.length() > 0) ed.putString("w_schedules", arr.toString());
            ed.apply();
        }
    }

    public JSONObject exportWatchConfigJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("config_version", getWatchConfigVersion());
            o.put("auto_enabled", isWatchAutoEnabled());
            o.put("vad_power_save", isWatchVadPowerSave());
            o.put("power_mode", getWatchPowerMode());
            o.put("bitrate", getWatchBitrate());
            o.put("chunk_minutes", getWatchChunkMinutes());
            o.put("retention_days", getWatchRetentionDays());
            o.put("low_battery_pct", getWatchLowBatteryPct());
            JSONArray arr = new JSONArray();
            for (ScheduleSlot s : getWatchSchedules()) arr.put(s.toJson());
            o.put("schedules", arr);
        } catch (Exception ignored) {
        }
        return o;
    }

    // --- Watch Live Status & Remote Command ---
    public void queueRemoteCmd(String cmd) {
        sp.edit().putString("pending_remote_cmd", cmd == null ? "" : cmd).apply();
    }

    public String consumeRemoteCmd() {
        String cmd = sp.getString("pending_remote_cmd", "");
        if (!cmd.isEmpty()) {
            sp.edit().putString("pending_remote_cmd", "").apply();
        }
        return cmd;
    }

    public void updateWatchLiveStatus(String name, int battery, long freeBytes, boolean recording, String mode, int pendingCount) {
        updateWatchLiveStatus(name, battery, freeBytes, recording, mode, pendingCount, 0L);
    }

    public void updateWatchLiveStatus(String name, int battery, long freeBytes, boolean recording, String mode, int pendingCount, long recElapsedMs) {
        sp.edit()
                .putString("ws_name", name)
                .putInt("ws_batt", battery)
                .putLong("ws_free", freeBytes)
                .putBoolean("ws_rec", recording)
                .putString("ws_mode", mode)
                .putInt("ws_pending", pendingCount)
                .putLong("ws_rec_start_ms", recording ? (System.currentTimeMillis() - Math.max(0L, recElapsedMs)) : 0L)
                .putLong("ws_seen_ms", System.currentTimeMillis())
                .apply();
    }

    public long getWatchRecStartMs() { return sp.getLong("ws_rec_start_ms", 0L); }

    public String getWatchName() { return sp.getString("ws_name", "未连接手表"); }
    public int getWatchBattery() { return sp.getInt("ws_batt", -1); }
    public long getWatchFreeBytes() { return sp.getLong("ws_free", 0L); }
    public boolean isWatchRecording() { return sp.getBoolean("ws_rec", false); }
    public String getWatchMode() { return sp.getString("ws_mode", "idle"); }
    public int getWatchPendingCount() { return sp.getInt("ws_pending", 0); }
    public long getWatchLastSeenMs() { return sp.getLong("ws_seen_ms", 0L); }
}
