package com.yaling.yuyi.watch;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.MotionEvent;
import android.view.View;

/**
 * Custom Apple watchOS 11 inspired canvas widgets for Xiaomi Watch 5 OLED round display:
 * - AppleRecordButton: Classic Voice Memos double-ring red shutter button
 * - LiveWaveformView: Scrolling Apple Red vertical waveform with blue playhead & orange flag markers
 * - AppleRoundButton: Frosted charcoal circular action buttons (Flag / Stop)
 * - AppleToggleView: Authentic iOS/watchOS green pill toggle switch
 * - StorageBarView: Segmented storage/sync progress pill
 * - PageDotsView: Minimal bottom page indicator dots
 */
public final class WatchAppleViews {

    public static final int COLOR_BG = 0xFF000000;
    public static final int COLOR_CARD = 0xFF1C1C1E;
    public static final int COLOR_CARD_ELEVATED = 0xFF2C2C2E;
    public static final int COLOR_APPLE_RED = 0xFFFF3B30;
    public static final int COLOR_APPLE_BLUE = 0xFF0A84FF;
    public static final int COLOR_APPLE_GREEN = 0xFF30D158;
    public static final int COLOR_APPLE_ORANGE = 0xFFFF9F0A;
    public static final int COLOR_LABEL_PRIMARY = 0xFFFFFFFF;
    public static final int COLOR_LABEL_SECONDARY = 0xFF8E8E93;

    private WatchAppleViews() {}

    /**
     * Idle-state Record Trigger Button:
     * Deliberately calm dark charcoal circle + silver ring + crisp white microphone icon,
     * so at a single glance it is unmistakably "NOT recording yet — tap to start",
     * strongly contrasting with the vivid red pulsing active recording screen.
     */
    public static class AppleRecordButton extends View {
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint micPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF micRect = new RectF();
        private final RectF arcRect = new RectF();
        private float scale = 1f;

        public AppleRecordButton(Context ctx) {
            super(ctx);
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setColor(0x55FFFFFF);
            fillPaint.setStyle(Paint.Style.FILL);
            micPaint.setColor(0xFFF5F5F7);
            micPaint.setStrokeCap(Paint.Cap.ROUND);
            dotPaint.setStyle(Paint.Style.FILL);
            dotPaint.setColor(COLOR_APPLE_RED);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            int act = event.getActionMasked();
            if (act == MotionEvent.ACTION_DOWN) {
                scale = 0.91f;
                invalidate();
            } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                scale = 1f;
                invalidate();
            }
            return super.onTouchEvent(event);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float d = getResources().getDisplayMetrics().density;
            float cx = getWidth() * 0.5f;
            float cy = getHeight() * 0.5f;
            float maxR = Math.min(cx, cy) - 2f * d;

            canvas.save();
            canvas.scale(scale, scale, cx, cy);

            // Calm brushed dark charcoal disc
            fillPaint.setShader(new LinearGradient(
                    cx, cy - maxR, cx, cy + maxR,
                    0xFF28282C, 0xFF161618, Shader.TileMode.CLAMP));
            canvas.drawCircle(cx, cy, maxR - 2.2f * d, fillPaint);

            // Refined outer silver-gray ring
            ringPaint.setStrokeWidth(1.8f * d);
            canvas.drawCircle(cx, cy, maxR - 1.5f * d, ringPaint);

            // Crisp white Apple-style microphone glyph in the center
            float capW = 10.5f * d;
            float capH = 17.5f * d;
            float capTop = cy - 13.5f * d;
            micPaint.setStyle(Paint.Style.FILL);
            micRect.set(cx - capW * 0.5f, capTop, cx + capW * 0.5f, capTop + capH);
            canvas.drawRoundRect(micRect, capW * 0.5f, capW * 0.5f, micPaint);

            // Outer cradle U-arc
            micPaint.setStyle(Paint.Style.STROKE);
            micPaint.setStrokeWidth(2.3f * d);
            float arcR = 9.8f * d;
            float arcCy = capTop + capH - 5.2f * d;
            arcRect.set(cx - arcR, arcCy - arcR, cx + arcR, arcCy + arcR);
            canvas.drawArc(arcRect, 0f, 180f, false, micPaint);

            // Stem + base
            float stemTop = arcCy + arcR;
            float stemBot = stemTop + 5.2f * d;
            canvas.drawLine(cx, stemTop, cx, stemBot, micPaint);
            canvas.drawLine(cx - 5.5f * d, stemBot, cx + 5.5f * d, stemBot, micPaint);

            // Subtle small red record dot accent at upper right of the mic (hints "press to record")
            canvas.drawCircle(cx + 12.5f * d, cy - 12.5f * d, 3.2f * d, dotPaint);

            canvas.restore();
        }
    }

    /**
     * Full-bezel pulsing Apple Red halo ring around the round watch screen edge.
     * Rendered ONLY while actively recording so idle vs. live recording is unmistakable at a glance.
     */
    public static class RecordingBezelRingView extends View {
        private final Paint outerGlow = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint crispRing = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float pulsePhase = 0f;
        private float audioBoost = 0f;

        public RecordingBezelRingView(Context ctx) {
            super(ctx);
            outerGlow.setStyle(Paint.Style.STROKE);
            crispRing.setStyle(Paint.Style.STROKE);
        }

        public void stepPulse(float level) {
            pulsePhase += 0.22f;
            audioBoost = audioBoost * 0.6f + Math.min(1f, level) * 0.4f;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            float d = getResources().getDisplayMetrics().density;
            float cx = w * 0.5f;
            float cy = h * 0.5f;
            float r = Math.min(cx, cy) - 2.2f * d;

            float wave = 0.5f + 0.5f * (float) Math.sin(pulsePhase);
            int glowAlpha = (int) (45 + 75 * wave + 60 * audioBoost);
            int ringAlpha = (int) (165 + 90 * wave);

            outerGlow.setColor(COLOR_APPLE_RED);
            outerGlow.setAlpha(Math.min(200, glowAlpha));
            outerGlow.setStrokeWidth((5.5f + 2.5f * audioBoost) * d);
            canvas.drawCircle(cx, cy, r - 2.2f * d, outerGlow);

            crispRing.setColor(COLOR_APPLE_RED);
            crispRing.setAlpha(Math.min(255, ringAlpha));
            crispRing.setStrokeWidth(2.4f * d);
            canvas.drawCircle(cx, cy, r, crispRing);
        }
    }

    /** Real-time scrolling Apple Voice Memos red vertical soundwave with blue playhead & flag markers. */
    public static class LiveWaveformView extends View {
        private static final int BAR_COUNT = 46;
        private final float[] samples = new float[BAR_COUNT];
        private final boolean[] flags = new boolean[BAR_COUNT];
        private int head = 0;
        private boolean waitingMic = false;
        private int tick = 0;

        private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint flagPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint axisPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint headPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF barRect = new RectF();

        public LiveWaveformView(Context ctx) {
            super(ctx);
            barPaint.setStyle(Paint.Style.FILL);
            flagPaint.setStyle(Paint.Style.FILL);
            flagPaint.setColor(COLOR_APPLE_ORANGE);
            axisPaint.setStyle(Paint.Style.STROKE);
            axisPaint.setColor(0x26FFFFFF);
            headPaint.setStyle(Paint.Style.FILL);
            headPaint.setColor(COLOR_APPLE_BLUE);
            reset();
        }

        public void reset() {
            for (int i = 0; i < BAR_COUNT; i++) {
                samples[i] = 0.05f;
                flags[i] = false;
            }
            head = 0;
            invalidate();
        }

        public void pushSample(float level, boolean micWaiting) {
            this.waitingMic = micWaiting;
            tick++;
            float clamped = Math.max(0f, Math.min(1f, level));
            // Add delicate organic micro-breath when quiet so user clearly sees live recording heartbeat
            float visual;
            if (micWaiting) {
                visual = 0.04f;
            } else if (clamped < 0.08f) {
                visual = 0.07f + 0.05f * (float) Math.abs(Math.sin(tick * 0.45));
            } else {
                // Boost conversational speech dynamics for rich Apple Voice Memos look
                visual = Math.min(1f, 0.12f + (float) Math.pow(clamped, 0.78) * 0.88f);
            }
            samples[head] = visual;
            flags[head] = false;
            head = (head + 1) % BAR_COUNT;
            invalidate();
        }

        public void dropFlagMarker() {
            int latest = (head - 1 + BAR_COUNT) % BAR_COUNT;
            flags[latest] = true;
            samples[latest] = Math.max(samples[latest], 0.55f);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float d = getResources().getDisplayMetrics().density;
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;

            float cy = h * 0.5f;
            float maxHalfH = (h * 0.5f) - 5f * d;
            float playheadX = w - 10f * d;

            // Subtle center baseline
            axisPaint.setStrokeWidth(0.8f * d);
            canvas.drawLine(6f * d, cy, w - 6f * d, cy, axisPaint);

            // Bars scrolling right-to-left up to the blue playhead
            float drawableW = playheadX - 8f * d;
            float step = drawableW / BAR_COUNT;
            float barW = Math.max(1.8f * d, step * 0.52f);
            float radius = barW * 0.5f;

            for (int i = 0; i < BAR_COUNT; i++) {
                // i=0 oldest (left), i=BAR_COUNT-1 newest (right near playhead)
                int idx = (head + i) % BAR_COUNT;
                float val = samples[idx];
                boolean isFlag = flags[idx];

                float x = 8f * d + i * step + step * 0.5f;
                float halfH = Math.max(2f * d, val * maxHalfH);

                // Smooth left-edge fade
                int alpha = 255;
                if (i < 7) {
                    alpha = Math.max(28, (int) (255 * ((i + 1) / 8f)));
                }
                if (isFlag) {
                    flagPaint.setAlpha(alpha);
                    barRect.set(x - barW * 0.65f, cy - halfH, x + barW * 0.65f, cy + halfH);
                    canvas.drawRoundRect(barRect, radius, radius, flagPaint);
                    canvas.drawCircle(x, cy - maxHalfH - 1.5f * d, 2.2f * d, flagPaint);
                } else {
                    barPaint.setColor(waitingMic ? 0xFF636366 : COLOR_APPLE_RED);
                    barPaint.setAlpha(alpha);
                    barRect.set(x - barW * 0.5f, cy - halfH, x + barW * 0.5f, cy + halfH);
                    canvas.drawRoundRect(barRect, radius, radius, barPaint);
                }
            }

            // Blue Apple playhead line + top/bottom pin dots
            headPaint.setStrokeWidth(1.5f * d);
            canvas.drawLine(playheadX, 4f * d, playheadX, h - 4f * d, headPaint);
            canvas.drawCircle(playheadX, 4f * d, 2.5f * d, headPaint);
        }
    }

    /** watchOS circular frosted action button (Flag highlight or Stop square). */
    public static class AppleRoundButton extends View {
        public static final int ICON_FLAG = 1;
        public static final int ICON_STOP = 2;

        private final int iconType;
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path flagPath = new Path();
        private final RectF stopRect = new RectF();
        private boolean pressed = false;

        public AppleRoundButton(Context ctx, int iconType) {
            super(ctx);
            this.iconType = iconType;
            bgPaint.setStyle(Paint.Style.FILL);
            borderPaint.setStyle(Paint.Style.STROKE);
            iconPaint.setStyle(Paint.Style.FILL);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            int act = event.getActionMasked();
            if (act == MotionEvent.ACTION_DOWN) {
                pressed = true;
                invalidate();
            } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                pressed = false;
                invalidate();
            }
            return super.onTouchEvent(event);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float d = getResources().getDisplayMetrics().density;
            float cx = getWidth() * 0.5f;
            float cy = getHeight() * 0.5f;
            float r = Math.min(cx, cy) - 1.5f * d;

            canvas.save();
            if (pressed) canvas.scale(0.92f, 0.92f, cx, cy);

            if (iconType == ICON_STOP) {
                bgPaint.setColor(pressed ? 0xFF3A1A18 : 0xFF231616);
                borderPaint.setColor(0xAAFF3B30);
                borderPaint.setStrokeWidth(1.8f * d);
            } else {
                bgPaint.setColor(pressed ? 0xFF343438 : COLOR_CARD);
                borderPaint.setColor(0x28FFFFFF);
                borderPaint.setStrokeWidth(1f * d);
            }

            canvas.drawCircle(cx, cy, r, bgPaint);
            canvas.drawCircle(cx, cy, r - 0.8f * d, borderPaint);

            if (iconType == ICON_STOP) {
                float half = r * 0.37f;
                iconPaint.setStyle(Paint.Style.FILL);
                iconPaint.setColor(COLOR_APPLE_RED);
                stopRect.set(cx - half, cy - half, cx + half, cy + half);
                canvas.drawRoundRect(stopRect, 4.2f * d, 4.2f * d, iconPaint);
            } else {
                // Crisp Apple orange flag icon
                iconPaint.setColor(COLOR_APPLE_ORANGE);
                iconPaint.setStyle(Paint.Style.STROKE);
                iconPaint.setStrokeWidth(1.9f * d);
                iconPaint.setStrokeCap(Paint.Cap.ROUND);
                float poleX = cx - 4.5f * d;
                float topY = cy - 7.5f * d;
                float botY = cy + 7.5f * d;
                canvas.drawLine(poleX, topY, poleX, botY, iconPaint);

                iconPaint.setStyle(Paint.Style.FILL);
                flagPath.reset();
                flagPath.moveTo(poleX + 0.8f * d, topY + 0.5f * d);
                flagPath.lineTo(cx + 6.5f * d, topY + 2.5f * d);
                flagPath.lineTo(cx + 4.0f * d, topY + 5.8f * d);
                flagPath.lineTo(cx + 6.5f * d, topY + 9.0f * d);
                flagPath.lineTo(poleX + 0.8f * d, topY + 9.0f * d);
                flagPath.close();
                canvas.drawPath(flagPath, iconPaint);
            }
            canvas.restore();
        }
    }

    /** Authentic iOS / watchOS green capsule toggle switch. */
    public static class AppleToggleView extends View {
        private boolean checked = false;
        private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF trackRect = new RectF();

        public AppleToggleView(Context ctx) {
            super(ctx);
            trackPaint.setStyle(Paint.Style.FILL);
            thumbPaint.setStyle(Paint.Style.FILL);
            thumbPaint.setColor(Color.WHITE);
        }

        public void setChecked(boolean c) {
            if (this.checked != c) {
                this.checked = c;
                invalidate();
            }
        }

        public boolean isChecked() {
            return checked;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            if (w <= 0 || h <= 0) return;
            float r = h * 0.5f;
            trackPaint.setColor(checked ? COLOR_APPLE_GREEN : 0xFF3A3A3C);
            trackRect.set(0, 0, w, h);
            canvas.drawRoundRect(trackRect, r, r, trackPaint);

            float pad = h * 0.09f;
            float thumbR = r - pad;
            float cx = checked ? (w - pad - thumbR) : (pad + thumbR);
            canvas.drawCircle(cx, r, thumbR, thumbPaint);
        }
    }

    /** Segmented storage/sync progress pill bar. */
    public static class StorageBarView extends View {
        private float uploadedFrac = 0f;
        private float pendingFrac = 0f;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();

        public StorageBarView(Context ctx) {
            super(ctx);
        }

        public void setFractions(float uploaded, float pending) {
            this.uploadedFrac = Math.max(0f, Math.min(1f, uploaded));
            this.pendingFrac = Math.max(0f, Math.min(1f - this.uploadedFrac, pending));
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            if (w <= 0 || h <= 0) return;
            float r = h * 0.5f;

            paint.setColor(COLOR_CARD_ELEVATED);
            rect.set(0, 0, w, h);
            canvas.drawRoundRect(rect, r, r, paint);

            float upW = w * uploadedFrac;
            if (upW > 0.5f) {
                paint.setColor(COLOR_APPLE_GREEN);
                rect.set(0, 0, Math.max(h, upW), h);
                canvas.drawRoundRect(rect, r, r, paint);
            }
            float pendW = w * pendingFrac;
            if (pendW > 0.5f) {
                paint.setColor(COLOR_APPLE_BLUE);
                float left = Math.min(w - h, upW);
                rect.set(left, 0, Math.min(w, left + Math.max(h, pendW)), h);
                canvas.drawRoundRect(rect, r, r, paint);
            }
        }
    }

    /** Minimal watchOS bottom pagination dots (3 dots). */
    public static class PageDotsView extends View {
        private int count = 3;
        private int active = 0;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF pill = new RectF();

        public PageDotsView(Context ctx) {
            super(ctx);
        }

        public void setActive(int idx) {
            if (active != idx) {
                active = idx;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float d = getResources().getDisplayMetrics().density;
            float cx = getWidth() * 0.5f;
            float cy = getHeight() * 0.5f;
            float gap = 7f * d;
            float dotD = 4.5f * d;
            float activeW = 11f * d;
            float totalW = activeW + (count - 1) * dotD + (count - 1) * gap;
            float x = cx - totalW * 0.5f;

            for (int i = 0; i < count; i++) {
                boolean isSel = (i == active);
                float w = isSel ? activeW : dotD;
                paint.setColor(isSel ? Color.WHITE : 0x50FFFFFF);
                pill.set(x, cy - dotD * 0.5f, x + w, cy + dotD * 0.5f);
                canvas.drawRoundRect(pill, dotD * 0.5f, dotD * 0.5f, paint);
                x += w + gap;
            }
        }
    }
}
