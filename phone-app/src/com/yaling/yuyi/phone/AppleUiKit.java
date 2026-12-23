package com.yaling.yuyi.phone;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Reusable iOS 18 HIG custom widgets & drawing helpers:
 * - AppleSwitchView: Authentic iOS green capsule toggle
 * - MiniWaveformBarView: Voice Memos red/gray vertical bar waveform preview
 * - AppleTabIconView: Crisp custom-drawn vector tab bar icons (Journal / Chat / Settings)
 * - AppleGlowCardLayout: Subtle Apple Intelligence iridescent border for AI Summary cards
 * - ThemeIconView: Minimal sun/moon quick theme toggle button
 */
public final class AppleUiKit {

    private AppleUiKit() {}

    public static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    public static float dpf(Context ctx, float v) {
        return v * ctx.getResources().getDisplayMetrics().density;
    }

    public static GradientDrawable roundRect(int fill, float radiusPx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fill);
        gd.setCornerRadius(radiusPx);
        return gd;
    }

    public static GradientDrawable roundRectBorder(int fill, float radiusPx, int strokeWidthPx, int strokeColor) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fill);
        gd.setCornerRadius(radiusPx);
        gd.setStroke(strokeWidthPx, strokeColor);
        return gd;
    }

    public static View hairline(Context ctx, AppleTheme theme, int leftMarginDp) {
        View v = new View(ctx);
        v.setBackgroundColor(theme.separator);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Math.round(0.6f * ctx.getResources().getDisplayMetrics().density)));
        lp.setMargins(dp(ctx, leftMarginDp), 0, 0, 0);
        v.setLayoutParams(lp);
        return v;
    }

    public static TextView pillLabel(Context ctx, String text, int bg, int fg) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tv.setTextColor(fg);
        tv.setPadding(dp(ctx, 10), dp(ctx, 4), dp(ctx, 10), dp(ctx, 4));
        tv.setBackground(roundRect(bg, dp(ctx, 12)));
        return tv;
    }

    public static LinearLayout insetCard(Context ctx, AppleTheme theme, int radiusDp) {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundRectBorder(theme.surface, dp(ctx, radiusDp),
                theme.isDark ? 1 : 0, theme.cardBorder));
        return card;
    }

    /** Authentic iOS 18 green capsule switch (replaces legacy Android Switch). */
    public static class AppleSwitchView extends View {
        public interface OnToggleListener {
            void onToggled(boolean checked);
        }

        private boolean checked = false;
        private AppleTheme theme;
        private OnToggleListener listener;
        private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();

        public AppleSwitchView(Context ctx, AppleTheme theme) {
            super(ctx);
            this.theme = theme;
            thumbPaint.setColor(Color.WHITE);
            shadowPaint.setColor(0x22000000);
            setOnClickListener(v -> {
                checked = !checked;
                invalidate();
                if (listener != null) listener.onToggled(checked);
            });
        }

        public void setChecked(boolean c) {
            this.checked = c;
            invalidate();
        }

        public boolean isChecked() {
            return checked;
        }

        public void setOnToggleListener(OnToggleListener l) {
            this.listener = l;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            setMeasuredDimension(dp(getContext(), 48), dp(getContext(), 28));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float r = h * 0.5f;
            int offColor = theme.isDark ? 0xFF39393D : 0xFFE9E9EA;
            trackPaint.setColor(checked ? theme.green : offColor);
            rect.set(0, 0, w, h);
            canvas.drawRoundRect(rect, r, r, trackPaint);

            float pad = h * 0.085f;
            float thumbR = r - pad;
            float cx = checked ? (w - pad - thumbR) : (pad + thumbR);
            canvas.drawCircle(cx, r + dpf(getContext(), 0.7f), thumbR, shadowPaint);
            canvas.drawCircle(cx, r, thumbR, thumbPaint);
        }
    }

    /** Apple Voice Memos red/gray vertical bar waveform preview inside expanded timeline & chunk cards. */
    public static class MiniWaveformBarView extends View {
        private final AppleTheme theme;
        private final float[] heights;
        private float progress = 0.25f;
        private boolean playing = false;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();

        public MiniWaveformBarView(Context ctx, AppleTheme theme, String seedKey, double avgRms, int speechSec) {
            super(ctx);
            this.theme = theme;
            int count = 42;
            this.heights = new float[count];
            long seed = seedKey != null ? seedKey.hashCode() : 12345L;
            float energyBoost = (float) Math.min(1.0, Math.max(0.28, (avgRms / 1800.0) + (speechSec > 0 ? 0.22 : 0.0)));
            for (int i = 0; i < count; i++) {
                seed = (seed * 1103515245L + 12345L) & 0x7fffffffL;
                float rnd = (seed % 1000) / 1000f;
                float envelope = (float) Math.sin((i + 1) / (double) (count + 1) * Math.PI);
                float bar = 0.16f + (0.28f + 0.56f * rnd) * (0.45f + 0.55f * envelope) * energyBoost;
                heights[i] = Math.max(0.14f, Math.min(1.0f, bar));
            }
        }

        public void setPlaybackState(boolean playing, float progress) {
            this.playing = playing;
            this.progress = Math.max(0f, Math.min(1f, progress));
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            float d = getResources().getDisplayMetrics().density;
            float cy = h * 0.5f;
            float maxHalf = (h * 0.5f) - 2f * d;
            float step = w / (float) heights.length;
            float barW = Math.max(1.8f * d, step * 0.48f);
            float rad = barW * 0.5f;

            for (int i = 0; i < heights.length; i++) {
                float frac = i / (float) heights.length;
                boolean filled = playing ? (frac <= progress) : (i % 7 != 0 && frac <= 0.35f);
                paint.setColor(filled ? theme.red : (theme.isDark ? 0xFF48484A : 0xFFC7C7CC));
                float x = i * step + step * 0.5f;
                float halfH = Math.max(2f * d, heights[i] * maxHalf);
                rect.set(x - barW * 0.5f, cy - halfH, x + barW * 0.5f, cy + halfH);
                canvas.drawRoundRect(rect, rad, rad, paint);
            }
        }
    }

    /** Subtle Apple Intelligence iridescent outline container for Daily AI Summary cards. */
    public static class AppleGlowCardLayout extends LinearLayout {
        private final AppleTheme theme;
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();

        public AppleGlowCardLayout(Context ctx, AppleTheme theme) {
            super(ctx);
            this.theme = theme;
            setOrientation(VERTICAL);
            setWillNotDraw(false);
            bgPaint.setStyle(Paint.Style.FILL);
            bgPaint.setColor(theme.surface);
            borderPaint.setStyle(Paint.Style.STROKE);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            float d = getResources().getDisplayMetrics().density;
            float stroke = 1.4f * d;
            float rad = 16f * d;
            rect.set(stroke * 0.5f, stroke * 0.5f, w - stroke * 0.5f, h - stroke * 0.5f);
            canvas.drawRoundRect(rect, rad, rad, bgPaint);

            borderPaint.setStrokeWidth(stroke);
            borderPaint.setShader(new LinearGradient(
                    0, 0, w, h,
                    new int[]{0xCC0A84FF, 0xCCBF5AF2, 0xCCFF375F, 0xCCFF9F0A},
                    null, Shader.TileMode.CLAMP));
            canvas.drawRoundRect(rect, rad, rad, borderPaint);
            super.onDraw(canvas);
        }
    }

    /** Crisp custom vector icons for bottom iOS TabBar (no emojis). */
    public static class AppleTabIconView extends View {
        public static final int ICON_JOURNAL = 0;
        public static final int ICON_CHAT = 1;
        public static final int ICON_SETTINGS = 2;

        private final int type;
        private boolean active;
        private final AppleTheme theme;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final RectF rect = new RectF();

        public AppleTabIconView(Context ctx, AppleTheme theme, int type) {
            super(ctx);
            this.theme = theme;
            this.type = type;
        }

        public void setActive(boolean active) {
            this.active = active;
            invalidate();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            setMeasuredDimension(dp(getContext(), 24), dp(getContext(), 24));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float d = getResources().getDisplayMetrics().density;
            int color = active ? theme.blue : theme.labelSecondary;
            paint.setColor(color);
            paint.setStrokeWidth(1.75f * d);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);

            if (type == ICON_JOURNAL) {
                // Soundwave + timeline bars icon
                paint.setStyle(Paint.Style.STROKE);
                float[] xs = {0.20f, 0.35f, 0.50f, 0.65f, 0.80f};
                float[] hs = {0.22f, 0.44f, 0.68f, 0.48f, 0.26f};
                paint.setStrokeWidth(2.2f * d);
                for (int i = 0; i < xs.length; i++) {
                    float x = w * xs[i];
                    float half = h * hs[i] * 0.5f;
                    canvas.drawLine(x, h * 0.5f - half, x, h * 0.5f + half, paint);
                }
            } else if (type == ICON_CHAT) {
                // Rounded iMessage bubble with AI sparkle dot inside
                paint.setStyle(active ? Paint.Style.FILL : Paint.Style.STROKE);
                rect.set(2.5f * d, 3.2f * d, w - 2.5f * d, h - 5.8f * d);
                canvas.drawRoundRect(rect, 6.5f * d, 6.5f * d, paint);
                // Tail
                path.reset();
                path.moveTo(6.8f * d, h - 6.2f * d);
                path.lineTo(4.2f * d, h - 2.4f * d);
                path.lineTo(10.6f * d, h - 5.8f * d);
                path.close();
                canvas.drawPath(path, paint);

                // Inner AI 4-point sparkle
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(active ? Color.WHITE : color);
                float cx = w * 0.5f;
                float cy = (3.2f * d + (h - 5.8f * d)) * 0.5f;
                float sr = 3.5f * d;
                float ir = 1.15f * d;
                path.reset();
                path.moveTo(cx, cy - sr);
                path.lineTo(cx + ir, cy - ir);
                path.lineTo(cx + sr, cy);
                path.lineTo(cx + ir, cy + ir);
                path.lineTo(cx, cy + sr);
                path.lineTo(cx - ir, cy + ir);
                path.lineTo(cx - sr, cy);
                path.lineTo(cx - ir, cy - ir);
                path.close();
                canvas.drawPath(path, paint);
            } else {
                // Minimal 3-slider Apple preferences icon
                paint.setStyle(Paint.Style.STROKE);
                float[] ys = {0.26f, 0.50f, 0.74f};
                float[] knobs = {0.35f, 0.68f, 0.42f};
                for (int i = 0; i < 3; i++) {
                    float y = h * ys[i];
                    float kx = w * knobs[i];
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawLine(3f * d, y, w - 3f * d, y, paint);
                    paint.setStyle(Paint.Style.FILL);
                    canvas.drawCircle(kx, y, 2.6f * d, paint);
                    if (!active) {
                        paint.setColor(theme.barBg);
                        canvas.drawCircle(kx, y, 1.1f * d, paint);
                        paint.setColor(color);
                    }
                }
            }
        }
    }

    /** Crisp sun/moon quick theme switch icon for top bar. */
    public static class ThemeIconView extends View {
        private final AppleTheme theme;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        public ThemeIconView(Context ctx, AppleTheme theme) {
            super(ctx);
            this.theme = theme;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            setMeasuredDimension(dp(getContext(), 32), dp(getContext(), 32));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float cx = getWidth() * 0.5f;
            float cy = getHeight() * 0.5f;
            float d = getResources().getDisplayMetrics().density;

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(theme.surface);
            canvas.drawCircle(cx, cy, cx - 1f * d, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setColor(theme.cardBorder);
            paint.setStrokeWidth(1f * d);
            canvas.drawCircle(cx, cy, cx - 1f * d, paint);

            if (theme.isDark) {
                // Sun icon (tap to switch to light)
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(theme.orange);
                canvas.drawCircle(cx, cy, 4.0f * d, paint);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(1.5f * d);
                paint.setStrokeCap(Paint.Cap.ROUND);
                for (int i = 0; i < 8; i++) {
                    double a = i * Math.PI / 4.0;
                    canvas.drawLine(
                            cx + (float) Math.cos(a) * 6.0f * d,
                            cy + (float) Math.sin(a) * 6.0f * d,
                            cx + (float) Math.cos(a) * 7.8f * d,
                            cy + (float) Math.sin(a) * 7.8f * d, paint);
                }
            } else {
                // Crescent moon icon (tap to switch to dark)
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(theme.labelPrimary);
                canvas.drawCircle(cx, cy, 6.2f * d, paint);
                paint.setColor(theme.surface);
                canvas.drawCircle(cx + 2.8f * d, cy - 2.0f * d, 5.4f * d, paint);
            }
        }
    }

    /** iOS 18 native SegmentedControl helper. */
    public static LinearLayout makeSegmentedControl(
            Context ctx, AppleTheme theme, String[] labels, int selectedIndex,
            final java.util.function.IntConsumer onSelect) {
        LinearLayout bar = new LinearLayout(ctx);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setPadding(dp(ctx, 2), dp(ctx, 2), dp(ctx, 2), dp(ctx, 2));
        bar.setBackground(roundRect(theme.isDark ? 0xFF1C1C1E : 0xFFE3E3E8, dp(ctx, 9)));

        final TextView[] items = new TextView[labels.length];
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            TextView tv = new TextView(ctx);
            tv.setText(labels[i]);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(dp(ctx, 6), dp(ctx, 7), dp(ctx, 6), dp(ctx, 7));
            tv.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            items[i] = tv;
            bar.addView(tv);
        }

        Runnable applyStyle = () -> {
            // updated via tag
            int cur = bar.getTag() instanceof Integer ? (Integer) bar.getTag() : selectedIndex;
            for (int i = 0; i < items.length; i++) {
                boolean sel = (i == cur);
                items[i].setTextColor(sel ? theme.labelPrimary : theme.labelSecondary);
                if (sel) {
                    items[i].setBackground(roundRect(theme.isDark ? 0xFF3A3A3C : Color.WHITE, dp(ctx, 7)));
                } else {
                    items[i].setBackground(null);
                }
            }
        };
        bar.setTag(selectedIndex);
        applyStyle.run();

        for (int i = 0; i < items.length; i++) {
            final int idx = i;
            items[i].setOnClickListener(v -> {
                setSegmentedControlIndex(bar, theme, idx);
                if (onSelect != null) onSelect.accept(idx);
            });
        }
        return bar;
    }

    public static void setSegmentedControlIndex(LinearLayout bar, AppleTheme theme, int idx) {
        if (bar == null) return;
        bar.setTag(idx);
        int count = bar.getChildCount();
        for (int i = 0; i < count; i++) {
            View child = bar.getChildAt(i);
            if (!(child instanceof TextView)) continue;
            TextView tv = (TextView) child;
            boolean sel = (i == idx);
            tv.setTextColor(sel ? theme.labelPrimary : theme.labelSecondary);
            if (sel) {
                tv.setBackground(roundRect(theme.isDark ? 0xFF3A3A3C : Color.WHITE, dp(bar.getContext(), 7)));
            } else {
                tv.setBackground(null);
            }
        }
    }
}
