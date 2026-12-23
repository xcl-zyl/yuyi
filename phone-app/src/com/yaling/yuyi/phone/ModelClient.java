package com.yaling.yuyi.phone;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Unified zero-dependency AI HTTP client supporting:
 * 1. Cloud ASR: standard OpenAI /audio/transcriptions AND Volcengine Ark Doubao input_audio chunked transcription
 * 2. Native Multimodal Audio input: Gemini inlineData (audio/mp4) & OpenAI/Doubao input_audio (m4a / wav)
 * 3. Text & Streaming Chat across OpenAI-compatible (including Volcengine Ark Plan), Gemini native, and Anthropic Claude
 * 4. Remote /models fetching & connectivity test
 */
public final class ModelClient {

    public static final class AsrSegment {
        public int startSec;
        public int endSec;
        public String speaker = "";
        public String text;
    }

    public static final class AsrResult {
        public String fullText;
        public List<AsrSegment> segments = new ArrayList<>();
    }

    public static final class ChatMsg {
        public final String role; // system | user | assistant
        public final String content;

        public ChatMsg(String role, String content) {
            this.role = role;
            this.content = content;
        }
    }

    public interface StreamCallback {
        void onDelta(String delta, String fullSoFar);
    }

    // --- 1. Cloud ASR (/audio/transcriptions or Doubao chat input_audio) ---
    public static AsrResult transcribeAudio(PhonePrefs.ModelConfig asrCfg, File audioFile) throws Exception {
        if (!asrCfg.isReady()) {
            throw new IllegalStateException("请先在设置中配置云端语音转写 (ASR) API Key 和模型，或切换为「手机内置离线转写」");
        }
        if (isChatAudioAsrModel(asrCfg)) {
            return transcribeViaChatInputAudio(asrCfg, audioFile);
        }

        String base = trimSlash(asrCfg.baseUrl);
        String endpoint = base.endsWith("/audio/transcriptions") ? base : (base + "/audio/transcriptions");
        String boundary = "----YuyiBoundary" + System.currentTimeMillis();

        HttpURLConnection conn = (HttpURLConnection) new URL(endpoint).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(20000);
        conn.setReadTimeout(120000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Authorization", "Bearer " + asrCfg.apiKey);
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);

        try (DataOutputStream out = new DataOutputStream(conn.getOutputStream())) {
            writeFormField(out, boundary, "model", asrCfg.model);
            writeFormField(out, boundary, "response_format", "verbose_json");
            writeFormField(out, boundary, "language", "zh");
            writeFileField(out, boundary, "file", audioFile.getName(), "audio/mp4", audioFile);
            out.writeBytes("--" + boundary + "--\r\n");
            out.flush();
        }

        int code = conn.getResponseCode();
        String body = readBody(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
        if (code < 200 || code >= 300) {
            if (code == 400 || code == 422) {
                return transcribeAudioSimpleJson(asrCfg, endpoint, audioFile);
            }
            throw new Exception("ASR HTTP " + code + ": " + shorten(body, 220));
        }
        return parseAsrResponse(body);
    }

    public static boolean isChatAudioAsrModel(PhonePrefs.ModelConfig cfg) {
        if (cfg == null) return false;
        String base = cfg.baseUrl == null ? "" : cfg.baseUrl.toLowerCase();
        String model = cfg.model == null ? "" : cfg.model.toLowerCase();
        return base.contains("ark.cn-beijing.volces.com")
                || model.startsWith("doubao")
                || model.contains("audio-preview");
    }

    /**
     * Uses Volcengine Ark Doubao (or OpenAI audio chat) in <=50s active-voice windows so even 10-min
     * recordings transcribe cleanly without long-audio degradation.
     */
    public static AsrResult transcribeViaChatInputAudio(PhonePrefs.ModelConfig cfg, File audioFile) throws Exception {
        float[] pcm = AudioDecoder.decodeToMono16k(audioFile);
        AsrResult res = new AsrResult();
        res.fullText = "";
        if (pcm.length < 1600) return res;

        int winSamples = AudioDecoder.TARGET_SAMPLE_RATE * 50; // 50s safe window for Doubao 2.1 Lite
        StringBuilder full = new StringBuilder();
        String prompt = "请仔细听取这段智能手表录音，将其中全部有效人声准确转写为带标点的中文/英文原话，只输出原话本身，不要任何解释。如果完全没有人声或只有环境杂音，请只回复 [SILENT]。";

        for (int off = 0; off < pcm.length; off += winSamples) {
            int len = Math.min(winSamples, pcm.length - off);
            if (len < 3200) continue;
            float rms = AudioDecoder.computeRms(pcm, off, len);
            if (rms < 0.004f) continue; // skip pure silent window

            byte[] wav = AudioDecoder.encodePcm16Wav(pcm, off, len, AudioDecoder.TARGET_SAMPLE_RATE);
            String txt = analyzeAudioMultimodalBytes(cfg, wav, "wav", "audio/wav", prompt);
            String clean = txt == null ? "" : txt.trim();
            if (clean.isEmpty() || clean.contains("[SILENT]") || clean.contains("没有人声") || clean.contains("完全静默")) {
                continue;
            }
            int startSec = off / AudioDecoder.TARGET_SAMPLE_RATE;
            int endSec = Math.max(startSec + 1, (off + len) / AudioDecoder.TARGET_SAMPLE_RATE);
            AsrSegment seg = new AsrSegment();
            seg.startSec = startSec;
            seg.endSec = endSec;
            seg.text = clean;
            res.segments.add(seg);
            if (full.length() > 0) full.append("\n");
            full.append(clean);
        }
        res.fullText = full.toString().trim();
        return res;
    }

    private static AsrResult transcribeAudioSimpleJson(PhonePrefs.ModelConfig asrCfg, String endpoint, File audioFile) throws Exception {
        String boundary = "----YuyiBoundarySimple" + System.currentTimeMillis();
        HttpURLConnection conn = (HttpURLConnection) new URL(endpoint).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(20000);
        conn.setReadTimeout(120000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Authorization", "Bearer " + asrCfg.apiKey);
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        try (DataOutputStream out = new DataOutputStream(conn.getOutputStream())) {
            writeFormField(out, boundary, "model", asrCfg.model);
            writeFileField(out, boundary, "file", audioFile.getName(), "audio/mp4", audioFile);
            out.writeBytes("--" + boundary + "--\r\n");
            out.flush();
        }
        int code = conn.getResponseCode();
        String body = readBody(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
        if (code < 200 || code >= 300) {
            throw new Exception("ASR HTTP " + code + ": " + shorten(body, 220));
        }
        return parseAsrResponse(body);
    }

    private static AsrResult parseAsrResponse(String body) {
        AsrResult res = new AsrResult();
        try {
            JSONObject obj = new JSONObject(body);
            res.fullText = obj.optString("text", "").trim();
            JSONArray segs = obj.optJSONArray("segments");
            if (segs != null) {
                for (int i = 0; i < segs.length(); i++) {
                    JSONObject s = segs.getJSONObject(i);
                    String txt = s.optString("text", "").trim();
                    if (txt.isEmpty()) continue;
                    AsrSegment as = new AsrSegment();
                    as.startSec = (int) Math.round(s.optDouble("start", 0.0));
                    as.endSec = (int) Math.round(s.optDouble("end", as.startSec + 5.0));
                    as.text = txt;
                    res.segments.add(as);
                }
            }
        } catch (Exception e) {
            res.fullText = body != null ? body.trim() : "";
        }
        if (res.segments.isEmpty() && res.fullText != null && !res.fullText.isEmpty()) {
            AsrSegment s = new AsrSegment();
            s.startSec = 0;
            s.endSec = 60;
            s.text = res.fullText;
            res.segments.add(s);
        }
        return res;
    }

    // --- 2. Multimodal Audio + Prompt (Direct .m4a or .wav analysis) ---
    public static String analyzeAudioMultimodal(PhonePrefs.ModelConfig cfg, File audioFile, String prompt) throws Exception {
        byte[] audioBytes = readFileBytes(audioFile);
        String name = audioFile.getName().toLowerCase();
        String fmt = name.endsWith(".wav") ? "wav" : (name.endsWith(".mp3") ? "mp3" : "m4a");
        String mime = "wav".equals(fmt) ? "audio/wav" : ("mp3".equals(fmt) ? "audio/mpeg" : "audio/mp4");
        return analyzeAudioMultimodalBytes(cfg, audioBytes, fmt, mime, prompt);
    }

    public static String analyzeAudioMultimodalBytes(
            PhonePrefs.ModelConfig cfg, byte[] audioBytes, String openAiFormat, String mimeType, String prompt) throws Exception {
        if (!cfg.isReady()) {
            throw new IllegalStateException("请先在设置中配置多模态直传音频模型（如火山方舟 doubao-seed-2.1-lite 或 Gemini 2.5 Flash）");
        }
        String b64 = Base64.encodeToString(audioBytes, Base64.NO_WRAP);

        if (PhonePrefs.PROTO_GEMINI.equals(cfg.protocol)) {
            String base = trimSlash(cfg.baseUrl);
            String url = base + "/models/" + cfg.model + ":generateContent?key=" + cfg.apiKey;
            JSONObject body = new JSONObject();
            JSONArray parts = new JSONArray();
            JSONObject inlinePart = new JSONObject();
            JSONObject inlineData = new JSONObject();
            inlineData.put("mimeType", mimeType);
            inlineData.put("data", b64);
            inlinePart.put("inlineData", inlineData);
            parts.put(inlinePart);

            JSONObject textPart = new JSONObject();
            textPart.put("text", prompt);
            parts.put(textPart);

            JSONObject content = new JSONObject();
            content.put("role", "user");
            content.put("parts", parts);
            body.put("contents", new JSONArray().put(content));

            JSONObject genCfg = new JSONObject();
            genCfg.put("temperature", 0.2);
            body.put("generationConfig", genCfg);

            String resp = postJson(url, body.toString(), null, 180000);
            return extractGeminiText(resp);
        } else if (PhonePrefs.PROTO_OPENAI.equals(cfg.protocol)) {
            // OpenAI-compatible input_audio (Volcengine Doubao 2.1 Lite supports "m4a" & "wav"; rejects "mp4"!)
            String url = buildOpenAiChatUrl(cfg.baseUrl);
            JSONObject body = new JSONObject();
            body.put("model", cfg.model);
            body.put("temperature", 0.2);
            if (isArkEndpoint(cfg)) {
                body.put("thinking", new JSONObject().put("type", "disabled"));
            }

            JSONArray contentArr = new JSONArray();
            JSONObject audioObj = new JSONObject();
            audioObj.put("type", "input_audio");
            audioObj.put("input_audio", new JSONObject().put("data", b64).put("format", openAiFormat));
            contentArr.put(audioObj);
            contentArr.put(new JSONObject().put("type", "text").put("text", prompt));

            JSONObject userMsg = new JSONObject();
            userMsg.put("role", "user");
            userMsg.put("content", contentArr);
            body.put("messages", new JSONArray().put(userMsg));

            String resp = postJson(url, body.toString(), "Bearer " + cfg.apiKey, 180000);
            return extractOpenAiText(resp);
        } else {
            throw new IllegalStateException("当前所选协议 (" + cfg.protocol + ") 不支持原生音频直传，请切换为火山方舟豆包 / Gemini，或使用「内置离线 ASR + 文本模型」模式");
        }
    }

    // --- 3. Standard Text Completion (Non-streaming) ---
    public static String completeText(PhonePrefs.ModelConfig cfg, String systemPrompt, String userPrompt) throws Exception {
        return completeText(cfg, systemPrompt, userPrompt, true);
    }

    public static String completeText(PhonePrefs.ModelConfig cfg, String systemPrompt, String userPrompt, boolean disableThinking) throws Exception {
        List<ChatMsg> msgs = new ArrayList<>();
        if (systemPrompt != null && !systemPrompt.isEmpty()) {
            msgs.add(new ChatMsg("system", systemPrompt));
        }
        msgs.add(new ChatMsg("user", userPrompt));
        return streamChatInternal(cfg, msgs, null, disableThinking);
    }

    // --- 4. Streaming / Multi-turn Chat (OpenAI / Gemini / Anthropic) ---
    public static String streamChat(PhonePrefs.ModelConfig cfg, List<ChatMsg> messages, StreamCallback cb) throws Exception {
        // Disable hidden long reasoning chains on Volcengine Ark in chat mode for fast 1-2s first token & zero timeout
        return streamChatInternal(cfg, messages, cb, true);
    }

    private static String streamChatInternal(
            PhonePrefs.ModelConfig cfg, List<ChatMsg> messages, StreamCallback cb, boolean disableThinking) throws Exception {
        if (!cfg.isReady()) {
            throw new IllegalStateException("请先前往设置页配置模型 Base URL、API Key 和模型名称");
        }
        if (PhonePrefs.PROTO_GEMINI.equals(cfg.protocol)) {
            return callGeminiChat(cfg, messages, cb);
        }
        if (PhonePrefs.PROTO_ANTHROPIC.equals(cfg.protocol)) {
            return callAnthropicChat(cfg, messages, cb);
        }
        return callOpenAiChat(cfg, messages, cb, disableThinking);
    }

    private static String callOpenAiChat(
            PhonePrefs.ModelConfig cfg, List<ChatMsg> messages, StreamCallback cb, boolean disableThinking) throws Exception {
        String url = buildOpenAiChatUrl(cfg.baseUrl);
        JSONObject body = new JSONObject();
        body.put("model", cfg.model);
        body.put("temperature", 0.3);
        body.put("stream", cb != null);
        if (disableThinking && isArkEndpoint(cfg)) {
            body.put("thinking", new JSONObject().put("type", "disabled"));
        }
        JSONArray arr = new JSONArray();
        for (ChatMsg m : messages) {
            arr.put(new JSONObject().put("role", m.role).put("content", m.content));
        }
        body.put("messages", arr);

        if (cb == null) {
            String resp = postJson(url, body.toString(), "Bearer " + cfg.apiKey, 90000);
            return extractOpenAiText(resp);
        }

        // Streaming SSE request: force identity encoding (disables gzip buffering that can stall SSE until timeout!)
        StringBuilder full = new StringBuilder();
        try {
            HttpURLConnection conn = openPost(url, "Bearer " + cfg.apiKey, 60000);
            conn.setRequestProperty("Accept", "text/event-stream");
            conn.setRequestProperty("Accept-Encoding", "identity");
            conn.setRequestProperty("Cache-Control", "no-cache");
            conn.setRequestProperty("Connection", "close");
            writeUtf8(conn, body.toString());
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new Exception("HTTP " + code + ": " + shorten(readBody(conn.getErrorStream()), 220));
            }

            boolean showedThinking = false;
            try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (!line.startsWith("data:")) continue;
                    String data = line.substring(5).trim();
                    if ("[DONE]".equals(data)) break;
                    if (data.isEmpty()) continue;
                    try {
                        JSONObject o = new JSONObject(data);
                        JSONArray choices = o.optJSONArray("choices");
                        if (choices != null && choices.length() > 0) {
                            JSONObject delta = choices.getJSONObject(0).optJSONObject("delta");
                            if (delta != null) {
                                String piece = delta.optString("content", "");
                                if (!piece.isEmpty() && !"null".equals(piece)) {
                                    full.append(piece);
                                    cb.onDelta(piece, full.toString());
                                } else if (!showedThinking && full.length() == 0) {
                                    String rc = delta.optString("reasoning_content", "");
                                    if (!rc.isEmpty() && !"null".equals(rc)) {
                                        showedThinking = true;
                                        cb.onDelta("", "✦ 模型正在深度思考，马上输出回答…");
                                    }
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (full.length() > 0) {
                return full.toString();
            }
        } catch (Throwable streamErr) {
            if (full.length() > 0) {
                return full.toString();
            }
            // Streaming timed out or dropped before first token -> automatic clean fallback to non-streaming!
            body.put("stream", false);
            try {
                String resp = postJson(url, body.toString(), "Bearer " + cfg.apiKey, 90000);
                String text = extractOpenAiText(resp);
                if (text != null && !text.trim().isEmpty()) {
                    cb.onDelta(text, text);
                    return text;
                }
            } catch (Throwable fallbackErr) {
                throw new Exception(friendlyNetError(fallbackErr), fallbackErr);
            }
            throw new Exception(friendlyNetError(streamErr), streamErr);
        }

        // Empty SSE response fallback
        body.put("stream", false);
        String resp = postJson(url, body.toString(), "Bearer " + cfg.apiKey, 90000);
        String text = extractOpenAiText(resp);
        if (text != null && !text.isEmpty()) cb.onDelta(text, text);
        return text;
    }

    private static String friendlyNetError(Throwable e) {
        String m = e != null && e.getMessage() != null ? e.getMessage() : "网络连接异常";
        String low = m.toLowerCase();
        if (low.contains("timeout") || low.contains("timed out")) {
            return "请求超时（可能网络波动或后台正在批量分析占用并发，请稍后重试）";
        }
        return m;
    }

    private static String callGeminiChat(PhonePrefs.ModelConfig cfg, List<ChatMsg> messages, StreamCallback cb) throws Exception {
        String base = trimSlash(cfg.baseUrl);
        String url = cb != null
                ? (base + "/models/" + cfg.model + ":streamGenerateContent?alt=sse&key=" + cfg.apiKey)
                : (base + "/models/" + cfg.model + ":generateContent?key=" + cfg.apiKey);

        JSONObject body = new JSONObject();
        JSONArray contents = new JSONArray();
        StringBuilder sys = new StringBuilder();
        for (ChatMsg m : messages) {
            if ("system".equals(m.role)) {
                if (sys.length() > 0) sys.append("\n");
                sys.append(m.content);
            } else {
                JSONObject c = new JSONObject();
                c.put("role", "assistant".equals(m.role) ? "model" : "user");
                c.put("parts", new JSONArray().put(new JSONObject().put("text", m.content)));
                contents.put(c);
            }
        }
        if (sys.length() > 0) {
            body.put("systemInstruction", new JSONObject().put("parts", new JSONArray().put(new JSONObject().put("text", sys.toString()))));
        }
        body.put("contents", contents);
        body.put("generationConfig", new JSONObject().put("temperature", 0.3));

        if (cb == null) {
            String resp = postJson(url, body.toString(), null, 120000);
            return extractGeminiText(resp);
        }

        HttpURLConnection conn = openPost(url, null, 120000);
        writeUtf8(conn, body.toString());
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            throw new Exception("Gemini HTTP " + code + ": " + shorten(readBody(conn.getErrorStream()), 220));
        }

        StringBuilder full = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (!line.startsWith("data:")) continue;
                String data = line.substring(5).trim();
                if (data.isEmpty()) continue;
                try {
                    String piece = extractGeminiText(data);
                    if (!piece.isEmpty()) {
                        full.append(piece);
                        cb.onDelta(piece, full.toString());
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return full.toString();
    }

    private static String callAnthropicChat(PhonePrefs.ModelConfig cfg, List<ChatMsg> messages, StreamCallback cb) throws Exception {
        String base = trimSlash(cfg.baseUrl);
        String url = base.endsWith("/v1/messages") ? base : (base.endsWith("/v1") ? base + "/messages" : base + "/v1/messages");

        JSONObject body = new JSONObject();
        body.put("model", cfg.model);
        body.put("max_tokens", 2048);
        body.put("stream", cb != null);
        StringBuilder sys = new StringBuilder();
        JSONArray arr = new JSONArray();
        for (ChatMsg m : messages) {
            if ("system".equals(m.role)) {
                if (sys.length() > 0) sys.append("\n");
                sys.append(m.content);
            } else {
                arr.put(new JSONObject().put("role", m.role).put("content", m.content));
            }
        }
        if (sys.length() > 0) body.put("system", sys.toString());
        body.put("messages", arr);

        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(20000);
        conn.setReadTimeout(120000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("x-api-key", cfg.apiKey);
        conn.setRequestProperty("anthropic-version", "2023-06-01");
        writeUtf8(conn, body.toString());

        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            throw new Exception("Claude HTTP " + code + ": " + shorten(readBody(conn.getErrorStream()), 220));
        }

        if (cb == null) {
            String resp = readBody(conn.getInputStream());
            JSONObject obj = new JSONObject(resp);
            JSONArray content = obj.optJSONArray("content");
            StringBuilder sb = new StringBuilder();
            if (content != null) {
                for (int i = 0; i < content.length(); i++) {
                    sb.append(content.getJSONObject(i).optString("text", ""));
                }
            }
            return sb.toString();
        }

        StringBuilder full = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (!line.startsWith("data:")) continue;
                String data = line.substring(5).trim();
                if (data.isEmpty()) continue;
                try {
                    JSONObject o = new JSONObject(data);
                    if ("content_block_delta".equals(o.optString("type"))) {
                        JSONObject delta = o.optJSONObject("delta");
                        if (delta != null) {
                            String piece = delta.optString("text", "");
                            if (!piece.isEmpty()) {
                                full.append(piece);
                                cb.onDelta(piece, full.toString());
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return full.toString();
    }

    // --- 5. Fetch Remote Model List ---
    public static List<String> fetchModels(PhonePrefs.ModelConfig cfg) throws Exception {
        // Volcengine Ark Agent Plan doesn't always expose /models; return verified built-in catalog directly
        if (isArkEndpoint(cfg)) {
            List<String> arkList = new ArrayList<>();
            arkList.add("deepseek-v4-pro");
            arkList.add("deepseek-v4.1-flash");
            arkList.add("doubao-seed-2.1-lite");
            arkList.add("doubao-seed-2.1-pro");
            arkList.add("doubao-seed-evolving");
            arkList.add("kimi-k3.1-pro");
            arkList.add("glm-5.4");
            arkList.add("glm-5.3-flash");
            arkList.add("ark-code-latest");
            return arkList;
        }
        List<String> out = new ArrayList<>();
        String base = trimSlash(cfg.baseUrl);
        if (PhonePrefs.PROTO_GEMINI.equals(cfg.protocol)) {
            String url = base + "/models?key=" + cfg.apiKey;
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            int code = conn.getResponseCode();
            String body = readBody(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
            if (code < 200 || code >= 300) throw new Exception("HTTP " + code + ": " + shorten(body, 160));
            JSONArray arr = new JSONObject(body).optJSONArray("models");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    String name = arr.getJSONObject(i).optString("name", "");
                    if (name.startsWith("models/")) name = name.substring(7);
                    if (!name.isEmpty()) out.add(name);
                }
            }
        } else {
            String url = base.endsWith("/models") ? base : (base + "/models");
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            if (PhonePrefs.PROTO_ANTHROPIC.equals(cfg.protocol)) {
                conn.setRequestProperty("x-api-key", cfg.apiKey);
                conn.setRequestProperty("anthropic-version", "2023-06-01");
            } else {
                conn.setRequestProperty("Authorization", "Bearer " + cfg.apiKey);
            }
            int code = conn.getResponseCode();
            String body = readBody(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
            if (code < 200 || code >= 300) throw new Exception("HTTP " + code + ": " + shorten(body, 160));
            JSONArray arr = new JSONObject(body).optJSONArray("data");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    String id = arr.getJSONObject(i).optString("id", "");
                    if (!id.isEmpty()) out.add(id);
                }
            }
        }
        Collections.sort(out);
        return out;
    }

    // --- Helpers ---
    private static boolean isArkEndpoint(PhonePrefs.ModelConfig cfg) {
        return cfg != null && cfg.baseUrl != null && cfg.baseUrl.toLowerCase().contains("ark.cn-beijing.volces.com");
    }

    private static String buildOpenAiChatUrl(String baseUrl) {
        String b = trimSlash(baseUrl);
        if (b.endsWith("/chat/completions")) return b;
        return b + "/chat/completions";
    }

    private static HttpURLConnection openPost(String url, String authHeader, int readTimeoutMs) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(20000);
        conn.setReadTimeout(readTimeoutMs);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        if (authHeader != null && !authHeader.isEmpty()) {
            conn.setRequestProperty("Authorization", authHeader);
        }
        return conn;
    }

    private static String postJson(String url, String json, String authHeader, int readTimeoutMs) throws Exception {
        HttpURLConnection conn = openPost(url, authHeader, readTimeoutMs);
        writeUtf8(conn, json);
        int code = conn.getResponseCode();
        String body = readBody(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
        if (code < 200 || code >= 300) {
            throw new Exception("HTTP " + code + ": " + shorten(body, 220));
        }
        return body;
    }

    private static void writeUtf8(HttpURLConnection conn, String s) throws Exception {
        try (OutputStream os = conn.getOutputStream()) {
            os.write(s.getBytes(StandardCharsets.UTF_8));
            os.flush();
        }
    }

    private static String extractOpenAiText(String resp) throws Exception {
        JSONObject obj = new JSONObject(resp);
        JSONArray choices = obj.optJSONArray("choices");
        if (choices == null || choices.length() == 0) return "";
        JSONObject msg = choices.getJSONObject(0).optJSONObject("message");
        return msg != null ? msg.optString("content", "") : "";
    }

    private static String extractGeminiText(String resp) throws Exception {
        JSONObject obj = new JSONObject(resp);
        JSONArray cands = obj.optJSONArray("candidates");
        if (cands == null || cands.length() == 0) return "";
        JSONObject content = cands.getJSONObject(0).optJSONObject("content");
        if (content == null) return "";
        JSONArray parts = content.optJSONArray("parts");
        if (parts == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length(); i++) {
            sb.append(parts.getJSONObject(i).optString("text", ""));
        }
        return sb.toString();
    }

    private static void writeFormField(DataOutputStream out, String boundary, String name, String val) throws Exception {
        out.writeBytes("--" + boundary + "\r\n");
        out.writeBytes("Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n");
        out.write(val.getBytes(StandardCharsets.UTF_8));
        out.writeBytes("\r\n");
    }

    private static void writeFileField(DataOutputStream out, String boundary, String name, String filename, String mime, File file) throws Exception {
        out.writeBytes("--" + boundary + "\r\n");
        out.writeBytes("Content-Disposition: form-data; name=\"" + name + "\"; filename=\"" + filename + "\"\r\n");
        out.writeBytes("Content-Type: " + mime + "\r\n\r\n");
        byte[] buf = new byte[16384];
        try (FileInputStream fis = new FileInputStream(file)) {
            int n;
            while ((n = fis.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        }
        out.writeBytes("\r\n");
    }

    private static byte[] readFileBytes(File f) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream((int) f.length());
        byte[] buf = new byte[16384];
        try (FileInputStream fis = new FileInputStream(f)) {
            int n;
            while ((n = fis.read(buf)) > 0) bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    private static String readBody(InputStream is) throws Exception {
        if (is == null) return "";
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toString("UTF-8");
    }

    private static String trimSlash(String s) {
        if (s == null) return "";
        String r = s.trim();
        while (r.endsWith("/")) r = r.substring(0, r.length() - 1);
        return r;
    }

    private static String shorten(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
