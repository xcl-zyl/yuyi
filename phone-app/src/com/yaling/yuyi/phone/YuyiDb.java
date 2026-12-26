package com.yaling.yuyi.phone;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.util.Log;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Local persistent memory store on the Android phone:
 * - audio_chunks: synced watch recordings + analysis pipeline status
 * - transcript_segments + FTS index (auto-detects FTS5 -> FTS4 -> LIKE fallback)
 * - timeline_events: structured chronological activity cards per day
 * - daily_summaries: synthesized day overview + action items
 * - chat_sessions / chat_messages: multi-turn GPT-style memory QA history
 */
public class YuyiDb extends SQLiteOpenHelper {

    private static final String TAG = "YuyiPhoneDb";
    private static final String DB_NAME = "yuyi_phone_memory.db";
    private static final int DB_VERSION = 2;

    public static final class AudioChunk {
        public String chunkId;
        public String dateKey;
        public long startMs;
        public long endMs;
        public long durationMs;
        public String filePath;
        public long sizeBytes;
        public String sha256;
        public String mode;
        public int bitrate;
        public double avgRms;
        public double peakRms;
        public int speechSec;
        public String markersJson;
        public String analysisStatus; // pending | processing | done | silent | error
        public String analysisError;
        public String fullTranscript;
        public long receivedAt;
    }

    public static final class TranscriptSegment {
        public long id;
        public String chunkId;
        public String dateKey;
        public long startMs;
        public long endMs;
        public int offsetSec;
        public String speaker = "";
        public String text;
    }

    public static final class TimelineEvent {
        public long id;
        public String dateKey;
        public long startMs;
        public long endMs;
        public String title;
        public String category;
        public String summary;
        public String keyPointsJson;
        public String todosJson;
        public String chunkId;
        public int startOffsetSec;
    }

    public static final class DailySummary {
        public String dateKey;
        public String overview;
        public String todosJson;
        public long updatedAt;
    }

    public static final class ChatSession {
        public String sessionId;
        public String title;
        public String scopeDate; // "" for all dates, or "yyyy-MM-dd"
        public long createdAt;
        public long updatedAt;
    }

    public static final class ChatMessage {
        public long id;
        public String sessionId;
        public String role; // user | assistant
        public String content;
        public String citationsJson; // JSONArray of {chunk_id, ts_ms, offset_sec, label, snippet}
        public long createdAt;
    }

    private static volatile YuyiDb instance;
    private boolean ftsAvailable = false;

    public static YuyiDb get(Context ctx) {
        if (instance == null) {
            synchronized (YuyiDb.class) {
                if (instance == null) {
                    instance = new YuyiDb(ctx.getApplicationContext());
                }
            }
        }
        return instance;
    }

    private YuyiDb(Context context) {
        super(context, DB_NAME, null, DB_VERSION);
        detectFts();
        try {
            int recovered = recoverStaleProcessingChunks();
            if (recovered > 0) {
                Log.i(TAG, "Recovered " + recovered + " interrupted processing chunk(s) on DB open");
            }
        } catch (Throwable e) {
            Log.w(TAG, "recoverStaleProcessingChunks on open warn: " + e.getMessage());
        }
    }

    private void detectFts() {
        try {
            SQLiteDatabase db = getReadableDatabase();
            try (Cursor c = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name='transcript_fts'", null)) {
                ftsAvailable = c.moveToFirst();
            }
        } catch (Throwable ignored) {
            ftsAvailable = false;
        }
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS audio_chunks (" +
                "chunk_id TEXT PRIMARY KEY," +
                "date_key TEXT NOT NULL," +
                "start_ms INTEGER NOT NULL," +
                "end_ms INTEGER NOT NULL," +
                "duration_ms INTEGER NOT NULL," +
                "file_path TEXT NOT NULL," +
                "size_bytes INTEGER NOT NULL," +
                "sha256 TEXT NOT NULL," +
                "mode TEXT NOT NULL," +
                "bitrate INTEGER NOT NULL," +
                "avg_rms REAL NOT NULL DEFAULT 0," +
                "peak_rms REAL NOT NULL DEFAULT 0," +
                "speech_sec INTEGER NOT NULL DEFAULT 0," +
                "markers_json TEXT NOT NULL DEFAULT '[]'," +
                "analysis_status TEXT NOT NULL DEFAULT 'pending'," +
                "analysis_error TEXT NOT NULL DEFAULT ''," +
                "full_transcript TEXT NOT NULL DEFAULT ''," +
                "received_at INTEGER NOT NULL" +
                ")");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_chunks_date ON audio_chunks(date_key, start_ms)");

        db.execSQL("CREATE TABLE IF NOT EXISTS transcript_segments (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "chunk_id TEXT NOT NULL," +
                "date_key TEXT NOT NULL," +
                "start_ms INTEGER NOT NULL," +
                "end_ms INTEGER NOT NULL," +
                "offset_sec INTEGER NOT NULL DEFAULT 0," +
                "speaker TEXT NOT NULL DEFAULT ''," +
                "text TEXT NOT NULL" +
                ")");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_seg_chunk ON transcript_segments(chunk_id)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_seg_date ON transcript_segments(date_key, start_ms)");

        try {
            db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS transcript_fts USING fts5(seg_id UNINDEXED, chunk_id UNINDEXED, date_key UNINDEXED, text)");
            ftsAvailable = true;
        } catch (Throwable e1) {
            try {
                db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS transcript_fts USING fts4(seg_id, chunk_id, date_key, text)");
                ftsAvailable = true;
            } catch (Throwable e2) {
                Log.w(TAG, "FTS unavailable, using LIKE fallback");
                ftsAvailable = false;
            }
        }

        db.execSQL("CREATE TABLE IF NOT EXISTS timeline_events (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "date_key TEXT NOT NULL," +
                "start_ms INTEGER NOT NULL," +
                "end_ms INTEGER NOT NULL," +
                "title TEXT NOT NULL," +
                "category TEXT NOT NULL," +
                "summary TEXT NOT NULL," +
                "key_points_json TEXT NOT NULL DEFAULT '[]'," +
                "todos_json TEXT NOT NULL DEFAULT '[]'," +
                "chunk_id TEXT NOT NULL," +
                "start_offset_sec INTEGER NOT NULL DEFAULT 0" +
                ")");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_events_date ON timeline_events(date_key, start_ms)");

        db.execSQL("CREATE TABLE IF NOT EXISTS daily_summaries (" +
                "date_key TEXT PRIMARY KEY," +
                "overview TEXT NOT NULL," +
                "todos_json TEXT NOT NULL DEFAULT '[]'," +
                "updated_at INTEGER NOT NULL" +
                ")");

        db.execSQL("CREATE TABLE IF NOT EXISTS chat_sessions (" +
                "session_id TEXT PRIMARY KEY," +
                "title TEXT NOT NULL," +
                "scope_date TEXT NOT NULL DEFAULT ''," +
                "created_at INTEGER NOT NULL," +
                "updated_at INTEGER NOT NULL" +
                ")");

        db.execSQL("CREATE TABLE IF NOT EXISTS chat_messages (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "session_id TEXT NOT NULL," +
                "role TEXT NOT NULL," +
                "content TEXT NOT NULL," +
                "citations_json TEXT NOT NULL DEFAULT '[]'," +
                "created_at INTEGER NOT NULL" +
                ")");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_chat_msg_sess ON chat_messages(session_id, id)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            try {
                db.execSQL("ALTER TABLE transcript_segments ADD COLUMN speaker TEXT NOT NULL DEFAULT ''");
                Log.i(TAG, "Upgraded transcript_segments with speaker column");
            } catch (Throwable ignored) {
            }
        }
    }

    // --- Audio Chunks ---
    public synchronized boolean hasCompletedChunk(String chunkId, String expectedSha) {
        return hasCompletedChunk(chunkId, expectedSha, -1L);
    }

    /**
     * Strict completion check: requires valid chunkId, valid 64-hex SHA-256,
     * existing on-disk file matching expectedSize (if >0), and matching on-disk SHA-256.
     * Backfills legacy blank DB sha256 when the on-disk file already matches.
     */
    public synchronized boolean hasCompletedChunk(String chunkId, String expectedSha, long expectedSize) {
        if (!YuyiProtocol.isValidChunkId(chunkId) || !YuyiProtocol.isValidSha256Hex(expectedSha)) {
            return false;
        }
        try (Cursor c = getReadableDatabase().query(
                "audio_chunks", new String[]{"sha256", "file_path", "size_bytes"}, "chunk_id = ?",
                new String[]{chunkId}, null, null, null)) {
            if (c.moveToFirst()) {
                String dbSha = c.getString(0);
                String path = c.getString(1);
                long dbSize = c.getLong(2);
                if (path == null || path.isEmpty()) return false;
                java.io.File f = new java.io.File(path);
                if (!f.isFile() || f.length() <= 0) return false;
                if (expectedSize > 0 && f.length() != expectedSize) return false;
                if (YuyiProtocol.isValidSha256Hex(dbSha) && !expectedSha.equalsIgnoreCase(dbSha)) {
                    return false;
                }
                String diskSha;
                try {
                    diskSha = YuyiProtocol.sha256File(f);
                } catch (Throwable e) {
                    return false;
                }
                if (!expectedSha.equalsIgnoreCase(diskSha)) return false;

                long finalSize = expectedSize > 0 ? expectedSize : f.length();
                if (!YuyiProtocol.isValidSha256Hex(dbSha) || dbSize != finalSize) {
                    try {
                        ContentValues cv = new ContentValues();
                        cv.put("sha256", expectedSha.toLowerCase(java.util.Locale.US));
                        cv.put("size_bytes", finalSize);
                        getWritableDatabase().update("audio_chunks", cv, "chunk_id = ?", new String[]{chunkId});
                    } catch (Throwable e) {
                        Log.w(TAG, "Legacy sha256 backfill warn for " + chunkId + ": " + e.getMessage());
                    }
                }
                return true;
            }
        }
        return false;
    }

    /**
     * Idempotent transactional persistence:
     * - If chunk_id does not exist: inserts cleanly and returns true ONLY on DB commit success.
     * - If chunk_id already exists: updates file_path/size_bytes/sha256/received_at while
     *   preserving existing analysis_status / analysis_error / full_transcript / segments / events.
     */
    public synchronized boolean upsertChunkPreserveAnalysis(AudioChunk ch) {
        if (ch == null || !YuyiProtocol.isValidChunkId(ch.chunkId)
                || !YuyiProtocol.isValidSha256Hex(ch.sha256) || ch.sizeBytes <= 0) {
            return false;
        }
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            boolean exists;
            try (Cursor c = db.query("audio_chunks", new String[]{"chunk_id"}, "chunk_id = ?",
                    new String[]{ch.chunkId}, null, null, null)) {
                exists = c.moveToFirst();
            }

            if (exists) {
                ContentValues cv = new ContentValues();
                cv.put("file_path", ch.filePath);
                cv.put("size_bytes", ch.sizeBytes);
                cv.put("sha256", ch.sha256.toLowerCase(java.util.Locale.US));
                cv.put("received_at", ch.receivedAt > 0 ? ch.receivedAt : System.currentTimeMillis());
                int updated = db.update("audio_chunks", cv, "chunk_id = ?", new String[]{ch.chunkId});
                if (updated <= 0) return false;
                db.setTransactionSuccessful();
                return true;
            }

            ContentValues cv = new ContentValues();
            cv.put("chunk_id", ch.chunkId);
            cv.put("date_key", ch.dateKey);
            cv.put("start_ms", ch.startMs);
            cv.put("end_ms", ch.endMs);
            cv.put("duration_ms", ch.durationMs);
            cv.put("file_path", ch.filePath);
            cv.put("size_bytes", ch.sizeBytes);
            cv.put("sha256", ch.sha256.toLowerCase(java.util.Locale.US));
            cv.put("mode", ch.mode);
            cv.put("bitrate", ch.bitrate);
            cv.put("avg_rms", ch.avgRms);
            cv.put("peak_rms", ch.peakRms);
            cv.put("speech_sec", ch.speechSec);
            cv.put("markers_json", ch.markersJson == null ? "[]" : ch.markersJson);
            cv.put("analysis_status", ch.analysisStatus == null ? "pending" : ch.analysisStatus);
            cv.put("analysis_error", ch.analysisError == null ? "" : ch.analysisError);
            cv.put("full_transcript", ch.fullTranscript == null ? "" : ch.fullTranscript);
            cv.put("received_at", ch.receivedAt > 0 ? ch.receivedAt : System.currentTimeMillis());
            long rowId = db.insertWithOnConflict("audio_chunks", null, cv, SQLiteDatabase.CONFLICT_ABORT);
            if (rowId <= 0) return false;
            db.setTransactionSuccessful();
            return true;
        } catch (Throwable e) {
            Log.e(TAG, "upsertChunkPreserveAnalysis failed for " + ch.chunkId + ": " + e.getMessage());
            return false;
        } finally {
            db.endTransaction();
        }
    }

    public synchronized boolean upsertChunk(AudioChunk ch) {
        return upsertChunkPreserveAnalysis(ch);
    }

    public synchronized void updateChunkStatus(String chunkId, String status, String error, String fullTranscript) {
        ContentValues cv = new ContentValues();
        cv.put("analysis_status", status);
        cv.put("analysis_error", error == null ? "" : error);
        if (fullTranscript != null) {
            cv.put("full_transcript", fullTranscript);
        }
        getWritableDatabase().update("audio_chunks", cv, "chunk_id = ?", new String[]{chunkId});
    }

    public synchronized AudioChunk getChunkById(String chunkId) {
        try (Cursor c = getReadableDatabase().query("audio_chunks", null, "chunk_id = ?", new String[]{chunkId}, null, null, null)) {
            if (c.moveToFirst()) return readChunk(c);
        }
        return null;
    }

    public synchronized List<AudioChunk> getChunksByDate(String dateKey) {
        List<AudioChunk> list = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query("audio_chunks", null, "date_key = ?", new String[]{dateKey}, null, null, "start_ms ASC")) {
            while (c.moveToNext()) list.add(readChunk(c));
        }
        return list;
    }

    public synchronized List<AudioChunk> getPendingAnalysisChunks(int limit) {
        List<AudioChunk> list = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query("audio_chunks", null,
                "analysis_status = 'pending'", null, null, null, "start_ms ASC", String.valueOf(limit))) {
            while (c.moveToNext()) list.add(readChunk(c));
        }
        return list;
    }

    public synchronized List<AudioChunk> getPendingOrTranscribedChunks(int limit) {
        List<AudioChunk> list = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query("audio_chunks", null,
                "analysis_status IN ('pending','transcribed')", null, null, null, "start_ms ASC", String.valueOf(limit))) {
            while (c.moveToNext()) list.add(readChunk(c));
        }
        return list;
    }

    public synchronized List<AudioChunk> getTranscribedChunks(int limit) {
        List<AudioChunk> list = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query("audio_chunks", null,
                "analysis_status = 'transcribed'", null, null, null, "start_ms ASC", String.valueOf(limit))) {
            while (c.moveToNext()) list.add(readChunk(c));
        }
        return list;
    }

    public synchronized List<AudioChunk> getRetryableChunks(int limit, boolean includeTranscribed) {
        List<AudioChunk> list = new ArrayList<>();
        String where = includeTranscribed
                ? "analysis_status IN ('pending','error','transcribed')"
                : "analysis_status IN ('pending','error')";
        try (Cursor c = getReadableDatabase().query("audio_chunks", null,
                where, null, null, null, "start_ms ASC", String.valueOf(limit))) {
            while (c.moveToNext()) list.add(readChunk(c));
        }
        return list;
    }

    public static String recoveredStatusForInterruptedChunk(String currentStatus, boolean hasSegments) {
        if (!"processing".equals(currentStatus)) {
            return currentStatus;
        }
        return hasSegments ? "transcribed" : "pending";
    }

    private synchronized List<AudioChunk> queryChunksByStatusAfter(
            String statusWhere, Long afterStartMs, String afterChunkId, int limit) {
        List<AudioChunk> list = new ArrayList<>();
        String where = statusWhere;
        String[] args = null;
        if (afterStartMs != null && afterChunkId != null) {
            where = "(" + statusWhere + ") AND (start_ms > ? OR (start_ms = ? AND chunk_id > ?))";
            args = new String[]{String.valueOf(afterStartMs), String.valueOf(afterStartMs), afterChunkId};
        }
        try (Cursor c = getReadableDatabase().query("audio_chunks", null,
                where, args, null, null, "start_ms ASC, chunk_id ASC", String.valueOf(limit))) {
            while (c.moveToNext()) list.add(readChunk(c));
        }
        return list;
    }

    public synchronized List<AudioChunk> getPendingAnalysisChunksAfter(Long afterStartMs, String afterChunkId, int limit) {
        return queryChunksByStatusAfter("analysis_status = 'pending'", afterStartMs, afterChunkId, limit);
    }

    public synchronized List<AudioChunk> getTranscribedChunksAfter(Long afterStartMs, String afterChunkId, int limit) {
        return queryChunksByStatusAfter("analysis_status = 'transcribed'", afterStartMs, afterChunkId, limit);
    }

    public synchronized List<AudioChunk> getRetryableChunksAfter(
            Long afterStartMs, String afterChunkId, int limit, boolean includeTranscribed) {
        String statusWhere = includeTranscribed
                ? "analysis_status IN ('pending','error','transcribed')"
                : "analysis_status IN ('pending','error')";
        return queryChunksByStatusAfter(statusWhere, afterStartMs, afterChunkId, limit);
    }

    /**
     * Resets chunks left in 'processing' after a process kill/crash back to 'transcribed'
     * (if transcript segments were already saved) or 'pending' so they are never stuck forever.
     */
    public synchronized int recoverStaleProcessingChunks() {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues toTranscribed = new ContentValues();
        toTranscribed.put("analysis_status", "transcribed");
        toTranscribed.put("analysis_error", "");
        int recoveredTranscribed = db.update(
                "audio_chunks",
                toTranscribed,
                "analysis_status = 'processing' AND chunk_id IN (SELECT DISTINCT chunk_id FROM transcript_segments)",
                null);

        ContentValues toPending = new ContentValues();
        toPending.put("analysis_status", "pending");
        toPending.put("analysis_error", "");
        int recoveredPending = db.update(
                "audio_chunks",
                toPending,
                "analysis_status = 'processing'",
                null);
        return recoveredTranscribed + recoveredPending;
    }

    public synchronized List<String> getAvailableDates(int limit) {
        Set<String> set = new LinkedHashSet<>();
        set.add(YuyiProtocol.dateKey(System.currentTimeMillis()));
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT DISTINCT date_key FROM audio_chunks ORDER BY date_key DESC LIMIT ?",
                new String[]{String.valueOf(limit)})) {
            while (c.moveToNext()) set.add(c.getString(0));
        }
        return new ArrayList<>(set);
    }

    // --- Transcripts & FTS ---
    public synchronized void replaceTranscriptSegments(String chunkId, List<TranscriptSegment> segments) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.delete("transcript_segments", "chunk_id = ?", new String[]{chunkId});
            if (ftsAvailable) {
                try {
                    db.delete("transcript_fts", "chunk_id = ?", new String[]{chunkId});
                } catch (Throwable ignored) {
                }
            }
            for (TranscriptSegment s : segments) {
                ContentValues cv = new ContentValues();
                cv.put("chunk_id", s.chunkId);
                cv.put("date_key", s.dateKey);
                cv.put("start_ms", s.startMs);
                cv.put("end_ms", s.endMs);
                cv.put("offset_sec", s.offsetSec);
                cv.put("speaker", s.speaker == null ? "" : s.speaker);
                cv.put("text", s.text);
                long rowId = db.insert("transcript_segments", null, cv);
                if (ftsAvailable && rowId > 0) {
                    try {
                        ContentValues fcv = new ContentValues();
                        fcv.put("seg_id", String.valueOf(rowId));
                        fcv.put("chunk_id", s.chunkId);
                        fcv.put("date_key", s.dateKey);
                        fcv.put("text", s.text);
                        db.insert("transcript_fts", null, fcv);
                    } catch (Throwable ignored) {
                    }
                }
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public synchronized void updateSegmentSpeaker(long segId, String speaker) {
        ContentValues cv = new ContentValues();
        cv.put("speaker", speaker == null ? "" : speaker);
        getWritableDatabase().update("transcript_segments", cv, "id = ?", new String[]{String.valueOf(segId)});
    }

    public synchronized List<TranscriptSegment> getSegmentsByChunk(String chunkId) {
        List<TranscriptSegment> list = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query("transcript_segments", null,
                "chunk_id = ?", new String[]{chunkId}, null, null, "start_ms ASC")) {
            while (c.moveToNext()) list.add(readSegment(c));
        }
        return list;
    }

    public synchronized List<TranscriptSegment> searchSegments(String query, String dateFilter, int limit) {
        List<TranscriptSegment> list = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        String cleaned = query == null ? "" : query.trim();

        // Build LIKE terms for robust Chinese/English recall (SQLite default unicode61 tokenizer doesn't segment Chinese words well)
        List<String> tokens = extractSearchTokens(cleaned);
        StringBuilder where = new StringBuilder("1=1");
        List<String> args = new ArrayList<>();
        if (dateFilter != null && !dateFilter.isEmpty()) {
            where.append(" AND date_key = ?");
            args.add(dateFilter);
        }
        if (!tokens.isEmpty()) {
            where.append(" AND (");
            for (int i = 0; i < tokens.size(); i++) {
                if (i > 0) where.append(" OR ");
                where.append("text LIKE ?");
                args.add("%" + tokens.get(i) + "%");
            }
            where.append(")");
        }
        try (Cursor c = db.query("transcript_segments", null, where.toString(),
                args.toArray(new String[0]), null, null, "start_ms DESC", String.valueOf(limit))) {
            while (c.moveToNext()) list.add(readSegment(c));
        }
        return list;
    }

    public synchronized List<TranscriptSegment> getRecentSegments(String dateFilter, int limit) {
        List<TranscriptSegment> list = new ArrayList<>();
        String sel = (dateFilter != null && !dateFilter.isEmpty()) ? "date_key = ?" : null;
        String[] args = (dateFilter != null && !dateFilter.isEmpty()) ? new String[]{dateFilter} : null;
        try (Cursor c = getReadableDatabase().query("transcript_segments", null, sel, args, null, null, "start_ms DESC", String.valueOf(limit))) {
            while (c.moveToNext()) list.add(readSegment(c));
        }
        return list;
    }

    // --- Timeline Events & Daily Summaries ---
    public synchronized void replaceChunkEvents(String chunkId, List<TimelineEvent> events) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.delete("timeline_events", "chunk_id = ?", new String[]{chunkId});
            for (TimelineEvent ev : events) {
                ContentValues cv = new ContentValues();
                cv.put("date_key", ev.dateKey);
                cv.put("start_ms", ev.startMs);
                cv.put("end_ms", ev.endMs);
                cv.put("title", ev.title);
                cv.put("category", ev.category);
                cv.put("summary", ev.summary);
                cv.put("key_points_json", ev.keyPointsJson == null ? "[]" : ev.keyPointsJson);
                cv.put("todos_json", ev.todosJson == null ? "[]" : ev.todosJson);
                cv.put("chunk_id", ev.chunkId);
                cv.put("start_offset_sec", ev.startOffsetSec);
                db.insert("timeline_events", null, cv);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public synchronized List<TimelineEvent> getEventsByDate(String dateKey) {
        List<TimelineEvent> list = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query("timeline_events", null,
                "date_key = ?", new String[]{dateKey}, null, null, "start_ms ASC")) {
            while (c.moveToNext()) list.add(readEvent(c));
        }
        return list;
    }

    public synchronized List<TimelineEvent> getRecentEvents(String dateFilter, int limit) {
        List<TimelineEvent> list = new ArrayList<>();
        String sel = (dateFilter != null && !dateFilter.isEmpty()) ? "date_key = ?" : null;
        String[] args = (dateFilter != null && !dateFilter.isEmpty()) ? new String[]{dateFilter} : null;
        try (Cursor c = getReadableDatabase().query("timeline_events", null, sel, args, null, null, "start_ms DESC", String.valueOf(limit))) {
            while (c.moveToNext()) list.add(readEvent(c));
        }
        return list;
    }

    public synchronized void saveDailySummary(String dateKey, String overview, String todosJson) {
        ContentValues cv = new ContentValues();
        cv.put("date_key", dateKey);
        cv.put("overview", overview == null ? "" : overview);
        cv.put("todos_json", todosJson == null ? "[]" : todosJson);
        cv.put("updated_at", System.currentTimeMillis());
        getWritableDatabase().insertWithOnConflict("daily_summaries", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    }

    public synchronized DailySummary getDailySummary(String dateKey) {
        try (Cursor c = getReadableDatabase().query("daily_summaries", null,
                "date_key = ?", new String[]{dateKey}, null, null, null)) {
            if (c.moveToFirst()) {
                DailySummary d = new DailySummary();
                d.dateKey = c.getString(0);
                d.overview = c.getString(1);
                d.todosJson = c.getString(2);
                d.updatedAt = c.getLong(3);
                return d;
            }
        }
        return null;
    }

    // --- Chat Sessions & Messages ---
    public synchronized ChatSession createChatSession(String title, String scopeDate) {
        long now = System.currentTimeMillis();
        ChatSession s = new ChatSession();
        s.sessionId = "chat_" + now;
        s.title = title == null || title.isEmpty() ? "新记忆对话" : title;
        s.scopeDate = scopeDate == null ? "" : scopeDate;
        s.createdAt = now;
        s.updatedAt = now;
        ContentValues cv = new ContentValues();
        cv.put("session_id", s.sessionId);
        cv.put("title", s.title);
        cv.put("scope_date", s.scopeDate);
        cv.put("created_at", s.createdAt);
        cv.put("updated_at", s.updatedAt);
        getWritableDatabase().insert("chat_sessions", null, cv);
        return s;
    }

    public synchronized List<ChatSession> listChatSessions(int limit) {
        List<ChatSession> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query("chat_sessions", null, null, null, null, null, "updated_at DESC", String.valueOf(limit))) {
            while (c.moveToNext()) {
                ChatSession s = new ChatSession();
                s.sessionId = c.getString(0);
                s.title = c.getString(1);
                s.scopeDate = c.getString(2);
                s.createdAt = c.getLong(3);
                s.updatedAt = c.getLong(4);
                out.add(s);
            }
        }
        return out;
    }

    public synchronized void updateSessionTitle(String sessionId, String title) {
        ContentValues cv = new ContentValues();
        cv.put("title", title);
        cv.put("updated_at", System.currentTimeMillis());
        getWritableDatabase().update("chat_sessions", cv, "session_id = ?", new String[]{sessionId});
    }

    public synchronized long addChatMessage(String sessionId, String role, String content, String citationsJson) {
        long now = System.currentTimeMillis();
        ContentValues cv = new ContentValues();
        cv.put("session_id", sessionId);
        cv.put("role", role);
        cv.put("content", content);
        cv.put("citations_json", citationsJson == null ? "[]" : citationsJson);
        cv.put("created_at", now);
        long id = getWritableDatabase().insert("chat_messages", null, cv);
        ContentValues scv = new ContentValues();
        scv.put("updated_at", now);
        getWritableDatabase().update("chat_sessions", scv, "session_id = ?", new String[]{sessionId});
        return id;
    }

    public synchronized List<ChatMessage> getChatMessages(String sessionId) {
        List<ChatMessage> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query("chat_messages", null,
                "session_id = ?", new String[]{sessionId}, null, null, "id ASC")) {
            while (c.moveToNext()) {
                ChatMessage m = new ChatMessage();
                m.id = c.getLong(0);
                m.sessionId = c.getString(1);
                m.role = c.getString(2);
                m.content = c.getString(3);
                m.citationsJson = c.getString(4);
                m.createdAt = c.getLong(5);
                out.add(m);
            }
        }
        return out;
    }

    private List<String> extractSearchTokens(String q) {
        Set<String> tokens = new LinkedHashSet<>();
        if (q.isEmpty()) return new ArrayList<>();
        String[] parts = q.split("[\\s,，。？！?!、:：;；\"'()（）]+");
        String stop = "的了是在我有你他她它这那和与就都也很把被让给吗呢吧啊嘛昨天今天刚才一下什么怎么哪里多少谁";
        for (String p : parts) {
            if (p.length() >= 2 && !stop.contains(p)) {
                tokens.add(p);
                // Extract Chinese 2-gram windows for better substring match on long phrases
                if (p.length() >= 4 && p.charAt(0) >= 0x4E00) {
                    for (int i = 0; i <= p.length() - 2 && tokens.size() < 8; i += 2) {
                        String bi = p.substring(i, i + 2);
                        if (!stop.contains(bi)) tokens.add(bi);
                    }
                }
            }
            if (tokens.size() >= 8) break;
        }
        return new ArrayList<>(tokens);
    }

    private AudioChunk readChunk(Cursor c) {
        AudioChunk ch = new AudioChunk();
        ch.chunkId = c.getString(c.getColumnIndexOrThrow("chunk_id"));
        ch.dateKey = c.getString(c.getColumnIndexOrThrow("date_key"));
        ch.startMs = c.getLong(c.getColumnIndexOrThrow("start_ms"));
        ch.endMs = c.getLong(c.getColumnIndexOrThrow("end_ms"));
        ch.durationMs = c.getLong(c.getColumnIndexOrThrow("duration_ms"));
        ch.filePath = c.getString(c.getColumnIndexOrThrow("file_path"));
        ch.sizeBytes = c.getLong(c.getColumnIndexOrThrow("size_bytes"));
        ch.sha256 = c.getString(c.getColumnIndexOrThrow("sha256"));
        ch.mode = c.getString(c.getColumnIndexOrThrow("mode"));
        ch.bitrate = c.getInt(c.getColumnIndexOrThrow("bitrate"));
        ch.avgRms = c.getDouble(c.getColumnIndexOrThrow("avg_rms"));
        ch.peakRms = c.getDouble(c.getColumnIndexOrThrow("peak_rms"));
        ch.speechSec = c.getInt(c.getColumnIndexOrThrow("speech_sec"));
        ch.markersJson = c.getString(c.getColumnIndexOrThrow("markers_json"));
        ch.analysisStatus = c.getString(c.getColumnIndexOrThrow("analysis_status"));
        ch.analysisError = c.getString(c.getColumnIndexOrThrow("analysis_error"));
        ch.fullTranscript = c.getString(c.getColumnIndexOrThrow("full_transcript"));
        ch.receivedAt = c.getLong(c.getColumnIndexOrThrow("received_at"));
        return ch;
    }

    private TranscriptSegment readSegment(Cursor c) {
        TranscriptSegment s = new TranscriptSegment();
        s.id = c.getLong(c.getColumnIndexOrThrow("id"));
        s.chunkId = c.getString(c.getColumnIndexOrThrow("chunk_id"));
        s.dateKey = c.getString(c.getColumnIndexOrThrow("date_key"));
        s.startMs = c.getLong(c.getColumnIndexOrThrow("start_ms"));
        s.endMs = c.getLong(c.getColumnIndexOrThrow("end_ms"));
        s.offsetSec = c.getInt(c.getColumnIndexOrThrow("offset_sec"));
        int spIdx = c.getColumnIndex("speaker");
        s.speaker = spIdx >= 0 ? c.getString(spIdx) : "";
        if (s.speaker == null) s.speaker = "";
        s.text = c.getString(c.getColumnIndexOrThrow("text"));
        return s;
    }

    private TimelineEvent readEvent(Cursor c) {
        TimelineEvent e = new TimelineEvent();
        e.id = c.getLong(c.getColumnIndexOrThrow("id"));
        e.dateKey = c.getString(c.getColumnIndexOrThrow("date_key"));
        e.startMs = c.getLong(c.getColumnIndexOrThrow("start_ms"));
        e.endMs = c.getLong(c.getColumnIndexOrThrow("end_ms"));
        e.title = c.getString(c.getColumnIndexOrThrow("title"));
        e.category = c.getString(c.getColumnIndexOrThrow("category"));
        e.summary = c.getString(c.getColumnIndexOrThrow("summary"));
        e.keyPointsJson = c.getString(c.getColumnIndexOrThrow("key_points_json"));
        e.todosJson = c.getString(c.getColumnIndexOrThrow("todos_json"));
        e.chunkId = c.getString(c.getColumnIndexOrThrow("chunk_id"));
        e.startOffsetSec = c.getInt(c.getColumnIndexOrThrow("start_offset_sec"));
        return e;
    }
}
