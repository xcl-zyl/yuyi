package com.yaling.yuyi.phone;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Local hybrid memory RAG engine for GPT-style conversational QA over synced watch recordings.
 * Combines natural-language date resolution + timeline summaries + transcript keyword recall,
 * returning grounded citations that link straight back to exact audio chunk playback offsets.
 */
public class MemoryRagEngine {

    public static final class RagAnswer {
        public String replyText;
        public String citationsJson;
        public int retrievedCount;
    }

    private final YuyiDb db;
    private final PhonePrefs prefs;

    public MemoryRagEngine(YuyiDb db, PhonePrefs prefs) {
        this.db = db;
        this.prefs = prefs;
    }

    public RagAnswer ask(
            String sessionId,
            String question,
            String explicitScopeDate,
            ModelClient.StreamCallback streamCb) throws Exception {

        String resolvedDate = (explicitScopeDate != null && !explicitScopeDate.isEmpty())
                ? explicitScopeDate
                : detectDateFromQuestion(question);

        // 1. Gather structured timeline events
        List<YuyiDb.TimelineEvent> events = db.getRecentEvents(resolvedDate, 20);

        // 2. Recall matching transcript segments + recent context segments
        Map<Long, YuyiDb.TranscriptSegment> segMap = new LinkedHashMap<>();
        for (YuyiDb.TranscriptSegment s : db.searchSegments(question, resolvedDate, 18)) {
            segMap.put(s.id, s);
        }
        if (segMap.size() < 8) {
            for (YuyiDb.TranscriptSegment s : db.getRecentSegments(resolvedDate, 12)) {
                segMap.put(s.id, s);
                if (segMap.size() >= 18) break;
            }
        }

        StringBuilder memoryCtx = new StringBuilder();
        JSONArray citations = new JSONArray();
        int refIdx = 0;

        if (!events.isEmpty()) {
            memoryCtx.append("### 已整理的时间线事件:\n");
            for (YuyiDb.TimelineEvent ev : events) {
                if (memoryCtx.length() > 5500) break;
                refIdx++;
                String label = ev.dateKey.substring(5) + " " + YuyiProtocol.hhmm(ev.startMs);
                memoryCtx.append("[#").append(refIdx).append("] ")
                        .append(ev.dateKey).append(" ")
                        .append(YuyiProtocol.hhmm(ev.startMs)).append("-").append(YuyiProtocol.hhmm(ev.endMs))
                        .append(" [").append(ev.category).append("] ")
                        .append(ev.title).append("：").append(clip(ev.summary, 220)).append("\n");
                if (citations.length() < 8) {
                    JSONObject c = new JSONObject();
                    c.put("ref", refIdx);
                    c.put("chunk_id", ev.chunkId);
                    c.put("offset_sec", ev.startOffsetSec);
                    c.put("label", label + " " + ev.title);
                    citations.put(c);
                }
            }
        }

        if (!segMap.isEmpty()) {
            memoryCtx.append("\n### 原始录音逐字稿片段:\n");
            for (YuyiDb.TranscriptSegment seg : segMap.values()) {
                if (memoryCtx.length() > 9500) break;
                refIdx++;
                String label = seg.dateKey.substring(5) + " " + YuyiProtocol.hhmm(seg.startMs);
                String spTag = (seg.speaker != null && !seg.speaker.isEmpty()) ? (" [" + seg.speaker + "]") : "";
                memoryCtx.append("[#").append(refIdx).append("] ")
                        .append(seg.dateKey).append(" ").append(YuyiProtocol.hhmmss(seg.startMs))
                        .append(spTag)
                        .append(" | ").append(clip(seg.text, 240)).append("\n");
                if (citations.length() < 12) {
                    JSONObject c = new JSONObject();
                    c.put("ref", refIdx);
                    c.put("chunk_id", seg.chunkId);
                    c.put("offset_sec", seg.offsetSec);
                    c.put("label", label);
                    citations.put(c);
                }
            }
        }

        if (refIdx == 0) {
            memoryCtx.append("（当前检索范围内暂无已分析的录音记录。请温和提醒用户先同步手表录音并在设置页配置模型完成转写。）");
        }

        String today = YuyiProtocol.dateKey(System.currentTimeMillis());
        String sysPrompt = "你是「语忆」私人语音记忆助手。今天是 " + today + "。\n" +
                "下面是基于用户提问从本地手表录音库中检索到的真实时间线事件与逐字稿片段。" +
                "逐字稿中标有 [我] 的是用户本人（手表佩戴者）说的话，[对方A/对方B] 是对话中的他人。" +
                "请严格依据这些真实记录回答用户问题，清楚区分“你说了什么”和“别人说了什么”，并在引用具体事实时顺手标出时间点（例如 14:20 或 [#编号]）；" +
                "如果记录中没有相关信息，请如实说明未在录音中查到，绝对不要编造。\n\n" +
                memoryCtx;

        List<ModelClient.ChatMsg> messages = new ArrayList<>();
        messages.add(new ModelClient.ChatMsg("system", sysPrompt));

        // Carry last 6 valid history turns (skip prior error messages so they never poison context)
        List<YuyiDb.ChatMessage> history = db.getChatMessages(sessionId);
        int startIdx = Math.max(0, history.size() - 6);
        for (int i = startIdx; i < history.size(); i++) {
            YuyiDb.ChatMessage hm = history.get(i);
            if (hm.content == null || hm.content.startsWith("调用模型失败：")) continue;
            messages.add(new ModelClient.ChatMsg(hm.role, clip(hm.content, 600)));
        }
        messages.add(new ModelClient.ChatMsg("user", question));

        if (streamCb != null) {
            streamCb.onDelta("", "✦ 已检索 " + refIdx + " 条记忆，正在生成回答…");
        }
        String answer = ModelClient.streamChat(prefs.getChatConfig(), messages, streamCb);

        RagAnswer res = new RagAnswer();
        res.replyText = answer;
        res.citationsJson = citations.toString();
        res.retrievedCount = refIdx;
        return res;
    }

    private String detectDateFromQuestion(String q) {
        if (q == null) return "";
        Calendar cal = Calendar.getInstance();
        if (q.contains("今天") || q.contains("今日")) {
            return YuyiProtocol.dateKey(cal.getTimeInMillis());
        }
        if (q.contains("昨天") || q.contains("昨日")) {
            cal.add(Calendar.DAY_OF_YEAR, -1);
            return YuyiProtocol.dateKey(cal.getTimeInMillis());
        }
        if (q.contains("前天")) {
            cal.add(Calendar.DAY_OF_YEAR, -2);
            return YuyiProtocol.dateKey(cal.getTimeInMillis());
        }
        Matcher m = Pattern.compile("(\\d{4}-\\d{2}-\\d{2})").matcher(q);
        if (m.find()) return m.group(1);
        return "";
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : (s.substring(0, max) + "…");
    }
}
