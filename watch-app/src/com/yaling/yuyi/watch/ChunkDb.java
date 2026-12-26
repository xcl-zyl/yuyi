package com.yaling.yuyi.watch;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

public class ChunkDb extends SQLiteOpenHelper {

    private static final String DB_NAME = "yuyi_watch_chunks.db";
    private static final int DB_VERSION = 1;

    public static final class ChunkItem {
        public String chunkId;
        public long startMs;
        public long endMs;
        public long durationMs;
        public String filePath;
        public long sizeBytes;
        public String sha256;
        public String mode;
        public int bitrate;
        public int sampleRate;
        public double avgRms;
        public double peakRms;
        public int speechSec;
        public String markersJson;
        public boolean uploaded;
        public long uploadedAt;
    }

    public static final class Stats {
        public int totalChunks;
        public int pendingChunks;
        public int uploadedChunks;
        public long totalBytes;
        public long pendingBytes;
        public long oldestPendingMs;
    }

    private static volatile ChunkDb instance;

    public static ChunkDb get(Context ctx) {
        if (instance == null) {
            synchronized (ChunkDb.class) {
                if (instance == null) {
                    instance = new ChunkDb(ctx.getApplicationContext());
                }
            }
        }
        return instance;
    }

    private ChunkDb(Context context) {
        super(context, DB_NAME, null, DB_VERSION);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS chunks (" +
                "chunk_id TEXT PRIMARY KEY," +
                "start_ms INTEGER NOT NULL," +
                "end_ms INTEGER NOT NULL," +
                "duration_ms INTEGER NOT NULL," +
                "file_path TEXT NOT NULL," +
                "size_bytes INTEGER NOT NULL," +
                "sha256 TEXT NOT NULL," +
                "mode TEXT NOT NULL," +
                "bitrate INTEGER NOT NULL," +
                "sample_rate INTEGER NOT NULL," +
                "avg_rms REAL NOT NULL," +
                "peak_rms REAL NOT NULL," +
                "speech_sec INTEGER NOT NULL," +
                "markers_json TEXT NOT NULL," +
                "uploaded INTEGER NOT NULL DEFAULT 0," +
                "uploaded_at INTEGER NOT NULL DEFAULT 0," +
                "created_at INTEGER NOT NULL" +
                ")");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_chunks_uploaded_start ON chunks(uploaded, start_ms)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
    }

    public synchronized void insertChunk(ChunkItem item) {
        ContentValues cv = new ContentValues();
        cv.put("chunk_id", item.chunkId);
        cv.put("start_ms", item.startMs);
        cv.put("end_ms", item.endMs);
        cv.put("duration_ms", item.durationMs);
        cv.put("file_path", item.filePath);
        cv.put("size_bytes", item.sizeBytes);
        cv.put("sha256", item.sha256);
        cv.put("mode", item.mode);
        cv.put("bitrate", item.bitrate);
        cv.put("sample_rate", item.sampleRate);
        cv.put("avg_rms", item.avgRms);
        cv.put("peak_rms", item.peakRms);
        cv.put("speech_sec", item.speechSec);
        cv.put("markers_json", item.markersJson == null ? "[]" : item.markersJson);
        cv.put("uploaded", item.uploaded ? 1 : 0);
        cv.put("uploaded_at", item.uploadedAt);
        cv.put("created_at", System.currentTimeMillis());
        getWritableDatabase().insertWithOnConflict("chunks", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    }

    public synchronized List<ChunkItem> getPendingChunks(int limit) {
        List<ChunkItem> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query(
                "chunks", null, "uploaded = 0", null, null, null, "start_ms ASC",
                limit > 0 ? String.valueOf(limit) : null)) {
            while (c.moveToNext()) {
                ChunkItem item = readRow(c);
                File f = new File(item.filePath);
                if (!f.exists() || f.length() == 0) {
                    // Never silently delete DB rows here; keep record recoverable/auditable
                    continue;
                }
                out.add(item);
            }
        }
        return out;
    }

    /** Backfills SHA-256 and exact byte size for legacy chunks prior to strict ACK verification. */
    public synchronized void updateChunkIntegrity(String chunkId, String sha256, long sizeBytes) {
        ContentValues cv = new ContentValues();
        cv.put("sha256", sha256);
        cv.put("size_bytes", sizeBytes);
        getWritableDatabase().update("chunks", cv, "chunk_id = ?", new String[]{chunkId});
    }

    public synchronized void markUploaded(String chunkId) {
        ContentValues cv = new ContentValues();
        cv.put("uploaded", 1);
        cv.put("uploaded_at", System.currentTimeMillis());
        getWritableDatabase().update("chunks", cv, "chunk_id = ?", new String[]{chunkId});
    }

    public synchronized void deleteRow(String chunkId) {
        getWritableDatabase().delete("chunks", "chunk_id = ?", new String[]{chunkId});
    }

    public synchronized int cleanupExpiredUploaded(int retentionDays, long freeBytesAvailable) {
        long cutoff = System.currentTimeMillis() - Math.max(1, retentionDays) * 86400000L;
        int deleted = 0;

        // Primary rule: strictly delete ONLY chunks older than retentionDays AND uploaded == 1
        try (Cursor c = getReadableDatabase().query(
                "chunks", new String[]{"chunk_id", "file_path"},
                "uploaded = 1 AND start_ms < ?",
                new String[]{String.valueOf(cutoff)},
                null, null, "start_ms ASC")) {
            while (c.moveToNext()) {
                String id = c.getString(0);
                String path = c.getString(1);
                File f = new File(path);
                if (!f.exists() || f.delete()) {
                    deleteRow(id);
                    deleted++;
                }
            }
        }

        // Emergency safety valve: if watch storage < 200 MB, prune oldest uploaded chunks first
        long emergencyFloor = 200L * 1024 * 1024;
        if (freeBytesAvailable > 0 && freeBytesAvailable < emergencyFloor) {
            long needToFree = emergencyFloor - freeBytesAvailable + 100L * 1024 * 1024;
            long freed = 0;
            try (Cursor c = getReadableDatabase().query(
                    "chunks", new String[]{"chunk_id", "file_path", "size_bytes"},
                    "uploaded = 1", null, null, null, "start_ms ASC")) {
                while (c.moveToNext() && freed < needToFree) {
                    String id = c.getString(0);
                    String path = c.getString(1);
                    long sz = c.getLong(2);
                    File f = new File(path);
                    if (!f.exists() || f.delete()) {
                        deleteRow(id);
                        freed += sz;
                        deleted++;
                    }
                }
            }
        }
        return deleted;
    }

    public synchronized Stats getStats() {
        Stats s = new Stats();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT COUNT(*), " +
                        "SUM(CASE WHEN uploaded=0 THEN 1 ELSE 0 END), " +
                        "SUM(CASE WHEN uploaded=1 THEN 1 ELSE 0 END), " +
                        "COALESCE(SUM(size_bytes), 0), " +
                        "COALESCE(SUM(CASE WHEN uploaded=0 THEN size_bytes ELSE 0 END), 0), " +
                        "COALESCE(MIN(CASE WHEN uploaded=0 THEN start_ms ELSE NULL END), 0) " +
                        "FROM chunks", null)) {
            if (c.moveToFirst()) {
                s.totalChunks = c.getInt(0);
                s.pendingChunks = c.getInt(1);
                s.uploadedChunks = c.getInt(2);
                s.totalBytes = c.getLong(3);
                s.pendingBytes = c.getLong(4);
                s.oldestPendingMs = c.getLong(5);
            }
        }
        return s;
    }

    private ChunkItem readRow(Cursor c) {
        ChunkItem item = new ChunkItem();
        item.chunkId = c.getString(c.getColumnIndexOrThrow("chunk_id"));
        item.startMs = c.getLong(c.getColumnIndexOrThrow("start_ms"));
        item.endMs = c.getLong(c.getColumnIndexOrThrow("end_ms"));
        item.durationMs = c.getLong(c.getColumnIndexOrThrow("duration_ms"));
        item.filePath = c.getString(c.getColumnIndexOrThrow("file_path"));
        item.sizeBytes = c.getLong(c.getColumnIndexOrThrow("size_bytes"));
        item.sha256 = c.getString(c.getColumnIndexOrThrow("sha256"));
        item.mode = c.getString(c.getColumnIndexOrThrow("mode"));
        item.bitrate = c.getInt(c.getColumnIndexOrThrow("bitrate"));
        item.sampleRate = c.getInt(c.getColumnIndexOrThrow("sample_rate"));
        item.avgRms = c.getDouble(c.getColumnIndexOrThrow("avg_rms"));
        item.peakRms = c.getDouble(c.getColumnIndexOrThrow("peak_rms"));
        item.speechSec = c.getInt(c.getColumnIndexOrThrow("speech_sec"));
        item.markersJson = c.getString(c.getColumnIndexOrThrow("markers_json"));
        item.uploaded = c.getInt(c.getColumnIndexOrThrow("uploaded")) == 1;
        item.uploadedAt = c.getLong(c.getColumnIndexOrThrow("uploaded_at"));
        return item;
    }
}
