package com.yaling.yuyi.phone;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;

import java.util.Calendar;
import java.util.List;
import java.util.Locale;

/**
 * Apple Health inspired 24-hour Daily Busyness / Voice Activity Rhythm Chart:
 * - X-axis: 00:00 to 24:00 divided into 48 half-hour rounded bars
 * - Y-axis: Voice activity & busyness intensity (Idle / Normal / Busy)
 * - Orange highlight dots mark watch-flagged key moments
 * - Interactive touch/drag scrubbing reveals exact half-hour breakdown and quick audio playback
 */
public class DailyRhythmChartView extends LinearLayout {

    public interface OnBucketPlayListener {
        void onPlay(String chunkId, int offsetSec, String title);
    }

    private static final int BUCKET_COUNT = 48; // 30 minutes per bar

    private static final class Bucket {
        boolean hasRecording;
        long recordedMs;
        double speechSec;
        double weightedRmsSum;
        boolean hasFlag;
        float score; // 0..1
        String chunkId;
        int offsetSec;
        String eventTitle;
    }

    private final Context ctx;
    private final AppleTheme theme;
    private final OnBucketPlayListener playListener;

    private final Bucket[] buckets = new Bucket[BUCKET_COUNT];
    private int selectedIdx = -1;
    private String summaryText = "当日暂无录音记录";

    private TextView tvReadout;
    private TextView btnQuickPlay;
    private RhythmCanvas chartCanvas;

    public DailyRhythmChartView(Context ctx, AppleTheme theme, OnBucketPlayListener playListener) {
        super(ctx);
        this.ctx = ctx;
        this.theme = theme;
        this.playListener = playListener;
        for (int i = 0; i < BUCKET_COUNT; i++) buckets[i] = new Bucket();

        setOrientation(VERTICAL);
        setBackground(AppleUiKit.roundRectBorder(theme.surface, AppleUiKit.dp(ctx, 16),
                theme.isDark ? 1 : 0, theme.cardBorder));
        setPadding(AppleUiKit.dp(ctx, 14), AppleUiKit.dp(ctx, 12), AppleUiKit.dp(ctx, 14), AppleUiKit.dp(ctx, 12));

        buildUi();
    }

    private void buildUi() {
        // Row 1: Title + compact Apple Health legend
        LinearLayout top = new LinearLayout(ctx);
        top.setOrientation(HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView tvTitle = new TextView(ctx);
        tvTitle.setText("全天忙碌节律");
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tvTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tvTitle.setTextColor(theme.labelPrimary);
        tvTitle.setLayoutParams(new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        top.addView(tvTitle);

        top.addView(makeLegendDot("空闲", theme.green));
        top.addView(makeLegendDot("常规", theme.blue));
        top.addView(makeLegendDot("忙碌", theme.red));
        addView(top);

        // Row 2: Live readout + optional quick play button when scrubbing a recorded bar
        LinearLayout subRow = new LinearLayout(ctx);
        subRow.setOrientation(HORIZONTAL);
        subRow.setGravity(Gravity.CENTER_VERTICAL);
        subRow.setPadding(0, AppleUiKit.dp(ctx, 4), 0, AppleUiKit.dp(ctx, 6));

        tvReadout = new TextView(ctx);
        tvReadout.setText(summaryText);
        tvReadout.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvReadout.setTextColor(theme.labelSecondary);
        tvReadout.setFontFeatureSettings("tnum");
        tvReadout.setSingleLine(true);
        tvReadout.setLayoutParams(new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        subRow.addView(tvReadout);

        btnQuickPlay = AppleUiKit.pillLabel(ctx, "▶ 原声", theme.blueSoftBg, theme.blue);
        btnQuickPlay.setVisibility(GONE);
        btnQuickPlay.setOnClickListener(v -> {
            if (selectedIdx >= 0 && selectedIdx < BUCKET_COUNT) {
                Bucket b = buckets[selectedIdx];
                if (b.chunkId != null && playListener != null) {
                    String title = formatRange(selectedIdx) + (b.eventTitle != null ? (" " + b.eventTitle) : " 录音");
                    playListener.onPlay(b.chunkId, b.offsetSec, title);
                }
            }
        });
        subRow.addView(btnQuickPlay);
        addView(subRow);

        // Row 3: 24h interactive bar chart canvas
        chartCanvas = new RhythmCanvas(ctx);
        chartCanvas.setLayoutParams(new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, AppleUiKit.dp(ctx, 118)));
        addView(chartCanvas);
    }

    private TextView makeLegendDot(String text, int color) {
        TextView tv = new TextView(ctx);
        tv.setText("● " + text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        tv.setTextColor(color);
        tv.setPadding(AppleUiKit.dp(ctx, 7), 0, 0, 0);
        return tv;
    }

    public void setData(String dateKey, List<YuyiDb.AudioChunk> chunks, List<YuyiDb.TimelineEvent> events) {
        selectedIdx = -1;
        for (int i = 0; i < BUCKET_COUNT; i++) {
            buckets[i] = new Bucket();
        }

        long dayStartMs = parseDayStartMs(dateKey);
        long bucketMs = 30L * 60L * 1000L;

        long totalRecMs = 0L;
        if (chunks != null) {
            for (YuyiDb.AudioChunk ch : chunks) {
                long s = Math.max(dayStartMs, ch.startMs);
                long e = Math.min(dayStartMs + 24L * 3600_000L, Math.max(ch.endMs, ch.startMs + 1000L));
                if (e <= s) continue;
                long chDur = Math.max(1000L, e - s);
                totalRecMs += chDur;

                int startIdx = (int) Math.max(0, Math.min(BUCKET_COUNT - 1, (s - dayStartMs) / bucketMs));
                int endIdx = (int) Math.max(0, Math.min(BUCKET_COUNT - 1, (e - 1 - dayStartMs) / bucketMs));

                for (int b = startIdx; b <= endIdx; b++) {
                    long bStart = dayStartMs + b * bucketMs;
                    long bEnd = bStart + bucketMs;
                    long overlap = Math.max(0L, Math.min(e, bEnd) - Math.max(s, bStart));
                    if (overlap <= 0) continue;

                    Bucket bk = buckets[b];
                    bk.hasRecording = true;
                    bk.recordedMs += overlap;
                    double frac = overlap / (double) chDur;
                    bk.speechSec += ch.speechSec * frac;
                    bk.weightedRmsSum += ch.avgRms * overlap;
                    if (bk.chunkId == null) {
                        bk.chunkId = ch.chunkId;
                        bk.offsetSec = (int) Math.max(0L, (Math.max(s, bStart) - ch.startMs) / 1000L);
                    }
                }

                // Parse watch-flagged markers
                if (ch.markersJson != null && ch.markersJson.length() > 2) {
                    try {
                        JSONArray arr = new JSONArray(ch.markersJson);
                        for (int k = 0; k < arr.length(); k++) {
                            long ts = arr.optLong(k, 0L);
                            if (ts >= dayStartMs && ts < dayStartMs + 24L * 3600_000L) {
                                int mIdx = (int) ((ts - dayStartMs) / bucketMs);
                                if (mIdx >= 0 && mIdx < BUCKET_COUNT) {
                                    buckets[mIdx].hasFlag = true;
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        // Attach AI event titles onto matching half-hour buckets
        if (events != null) {
            for (YuyiDb.TimelineEvent ev : events) {
                long s = Math.max(dayStartMs, ev.startMs);
                long e = Math.min(dayStartMs + 24L * 3600_000L, Math.max(ev.endMs, ev.startMs + 60_000L));
                int startIdx = (int) Math.max(0, Math.min(BUCKET_COUNT - 1, (s - dayStartMs) / bucketMs));
                int endIdx = (int) Math.max(0, Math.min(BUCKET_COUNT - 1, (e - 1 - dayStartMs) / bucketMs));
                for (int b = startIdx; b <= endIdx; b++) {
                    if (buckets[b].eventTitle == null) {
                        buckets[b].eventTitle = ev.title;
                    }
                    if (buckets[b].chunkId == null && ev.chunkId != null) {
                        buckets[b].chunkId = ev.chunkId;
                        buckets[b].offsetSec = ev.startOffsetSec;
                    }
                }
            }
        }

        // Compute normalized busyness scores (0..1) and summary statistics
        int busySlots = 0;
        int normalSlots = 0;
        int idleSlots = 0;
        for (int i = 0; i < BUCKET_COUNT; i++) {
            Bucket bk = buckets[i];
            if (!bk.hasRecording) {
                bk.score = 0f;
                continue;
            }
            double recSec = Math.max(1.0, bk.recordedMs / 1000.0);
            double speechRatio = Math.min(1.0, bk.speechSec / recSec);
            double avgRms = bk.weightedRmsSum / Math.max(1.0, bk.recordedMs);
            double rmsNorm = Math.min(1.0, avgRms / 1800.0);

            float raw = (float) (0.14 + 0.64 * speechRatio + 0.22 * rmsNorm);
            if (bk.eventTitle != null) {
                raw = Math.max(raw, 0.42f);
            }
            bk.score = Math.max(0.14f, Math.min(1.0f, raw));

            if (bk.score >= 0.68f) busySlots++;
            else if (bk.score >= 0.35f) normalSlots++;
            else idleSlots++;
        }

        if (totalRecMs <= 0) {
            summaryText = "当日暂无手表录音 · 同步后自动生成 24h 忙碌曲线";
        } else {
            summaryText = "已录 " + formatCompactDuration(totalRecMs)
                    + " · 忙碌 " + formatSlotHours(busySlots)
                    + " · 常规 " + formatSlotHours(normalSlots)
                    + " · 空闲 " + formatSlotHours(idleSlots);
        }

        updateReadout();
        chartCanvas.invalidate();
    }

    private void updateReadout() {
        if (selectedIdx < 0 || selectedIdx >= BUCKET_COUNT) {
            tvReadout.setText(summaryText);
            tvReadout.setTextColor(theme.labelSecondary);
            btnQuickPlay.setVisibility(GONE);
            return;
        }
        Bucket bk = buckets[selectedIdx];
        String range = formatRange(selectedIdx);
        if (!bk.hasRecording) {
            tvReadout.setText(range + " · 未录音");
            tvReadout.setTextColor(theme.labelTertiary);
            btnQuickPlay.setVisibility(GONE);
            return;
        }
        String levelTag;
        int color;
        if (bk.score >= 0.68f) {
            levelTag = "高频忙碌";
            color = theme.red;
        } else if (bk.score >= 0.35f) {
            levelTag = "常规沟通";
            color = theme.blue;
        } else {
            levelTag = "安静空闲";
            color = theme.green;
        }
        int pct = Math.round(bk.score * 100);
        StringBuilder sb = new StringBuilder();
        sb.append(range).append(" · ").append(levelTag).append(" ").append(pct).append("%");
        if (bk.eventTitle != null && !bk.eventTitle.isEmpty()) {
            sb.append(" · ").append(bk.eventTitle);
        } else {
            sb.append(" · 人声 ").append(Math.round(bk.speechSec)).append("s");
        }
        tvReadout.setText(sb.toString());
        tvReadout.setTextColor(color);
        btnQuickPlay.setVisibility(bk.chunkId != null ? VISIBLE : GONE);
    }

    private static String formatRange(int idx) {
        int sMin = idx * 30;
        int eMin = sMin + 30;
        return String.format(Locale.US, "%02d:%02d–%02d:%02d",
                sMin / 60, sMin % 60, eMin / 60, eMin % 60);
    }

    private static String formatCompactDuration(long ms) {
        long sec = ms / 1000L;
        if (sec < 60) return sec + "秒";
        long min = sec / 60L;
        if (min < 60) return min + "分钟";
        long h = min / 60L;
        long rm = min % 60L;
        return rm == 0 ? (h + "h") : (h + "h" + rm + "m");
    }

    private static String formatSlotHours(int halfHourSlots) {
        if (halfHourSlots <= 0) return "0h";
        if (halfHourSlots % 2 == 0) return (halfHourSlots / 2) + "h";
        return String.format(Locale.US, "%.1fh", halfHourSlots * 0.5);
    }

    private static long parseDayStartMs(String dateKey) {
        Calendar cal = Calendar.getInstance();
        try {
            String[] p = dateKey.split("-");
            if (p.length == 3) {
                cal.set(Calendar.YEAR, Integer.parseInt(p[0]));
                cal.set(Calendar.MONTH, Integer.parseInt(p[1]) - 1);
                cal.set(Calendar.DAY_OF_MONTH, Integer.parseInt(p[2]));
            }
        } catch (Throwable ignored) {
        }
        cal.set(Calendar.HOUR_OF_DAY, 0);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        return cal.getTimeInMillis();
    }

    private final class RhythmCanvas extends View {
        private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint cursorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint flagPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();

        private float chartLeft, chartRight, chartTop, chartBottom;

        RhythmCanvas(Context context) {
            super(context);
            float d = getResources().getDisplayMetrics().density;
            gridPaint.setStyle(Paint.Style.STROKE);
            gridPaint.setStrokeWidth(0.8f * d);
            gridPaint.setColor(theme.chartGrid);
            gridPaint.setPathEffect(new DashPathEffect(new float[]{3f * d, 3f * d}, 0));

            barPaint.setStyle(Paint.Style.FILL);
            textPaint.setTextSize(9.5f * d);
            textPaint.setColor(theme.labelTertiary);
            textPaint.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));

            cursorPaint.setStyle(Paint.Style.STROKE);
            cursorPaint.setStrokeWidth(1.2f * d);
            cursorPaint.setColor(theme.blue);

            flagPaint.setStyle(Paint.Style.FILL);
            flagPaint.setColor(theme.orange);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            int act = event.getActionMasked();
            if (act == MotionEvent.ACTION_DOWN || act == MotionEvent.ACTION_MOVE) {
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                float x = event.getX();
                if (chartRight > chartLeft) {
                    float norm = (x - chartLeft) / (chartRight - chartLeft);
                    int idx = (int) Math.floor(norm * BUCKET_COUNT);
                    idx = Math.max(0, Math.min(BUCKET_COUNT - 1, idx));
                    if (idx != selectedIdx) {
                        selectedIdx = idx;
                        updateReadout();
                        invalidate();
                    }
                }
                return true;
            } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                return true;
            }
            return super.onTouchEvent(event);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            float d = getResources().getDisplayMetrics().density;

            chartLeft = 18f * d;
            chartRight = w - 4f * d;
            chartTop = 10f * d;
            chartBottom = h - 18f * d;
            float chartW = chartRight - chartLeft;
            float chartH = chartBottom - chartTop;

            // Horizontal dashed reference lines (Busy / Normal / Idle)
            float[] levels = {0.0f, 0.35f, 0.68f, 1.0f};
            String[] yLabels = {"", "闲", "中", "忙"};
            textPaint.setTextAlign(Paint.Align.LEFT);
            for (int i = 0; i < levels.length; i++) {
                float y = chartBottom - levels[i] * chartH;
                canvas.drawLine(chartLeft, y, chartRight, y, gridPaint);
                if (!yLabels[i].isEmpty()) {
                    canvas.drawText(yLabels[i], 0, y + 3.5f * d, textPaint);
                }
            }

            // Vertical 6h dividers + bottom X-axis labels
            int[] hourMarks = {0, 6, 12, 18, 24};
            for (int hr : hourMarks) {
                float frac = hr / 24f;
                float x = chartLeft + frac * chartW;
                if (hr > 0 && hr < 24) {
                    canvas.drawLine(x, chartTop, x, chartBottom, gridPaint);
                }
                String lbl = String.format(Locale.US, "%02d:00", hr);
                if (hr == 0) textPaint.setTextAlign(Paint.Align.LEFT);
                else if (hr == 24) textPaint.setTextAlign(Paint.Align.RIGHT);
                else textPaint.setTextAlign(Paint.Align.CENTER);
                canvas.drawText(lbl, x, h - 3f * d, textPaint);
            }

            // 48 half-hour bars
            float step = chartW / BUCKET_COUNT;
            float barW = Math.max(2f * d, step * 0.62f);
            float rad = barW * 0.5f;

            for (int i = 0; i < BUCKET_COUNT; i++) {
                Bucket bk = buckets[i];
                float cx = chartLeft + i * step + step * 0.5f;
                boolean isSel = (i == selectedIdx);

                if (isSel) {
                    canvas.drawLine(cx, chartTop - 4f * d, cx, chartBottom, cursorPaint);
                }

                float barH;
                int color;
                if (!bk.hasRecording) {
                    barH = 3.2f * d;
                    color = theme.chartTrack;
                } else {
                    barH = Math.max(6f * d, bk.score * chartH);
                    if (bk.score >= 0.68f) color = theme.red;
                    else if (bk.score >= 0.35f) color = theme.blue;
                    else color = theme.green;
                }

                barPaint.setColor(color);
                if (selectedIdx >= 0 && !isSel && bk.hasRecording) {
                    barPaint.setAlpha(125);
                } else {
                    barPaint.setAlpha(255);
                }

                float halfW = isSel ? barW * 0.62f : barW * 0.5f;
                rect.set(cx - halfW, chartBottom - barH, cx + halfW, chartBottom);
                canvas.drawRoundRect(rect, rad, rad, barPaint);

                // Watch flag dot above bar
                if (bk.hasFlag) {
                    canvas.drawCircle(cx, Math.max(4f * d, chartBottom - barH - 4.5f * d), 2.5f * d, flagPaint);
                }
            }
        }
    }
}
