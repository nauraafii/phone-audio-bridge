package com.phoneaudio.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.View;

public final class StereoMeterView extends View {
    private static final long PEAK_HOLD_MS = 600L;
    private static final float[] TICKS = new float[]{0.2f, 0.6f, 0.8f, 0.9f, 1.0f};
    private static final String[] TICK_LABELS = new String[]{"-48", "-24", "-12", "-6", "0"};

    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint hotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint peakPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tickPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();

    private float dispL = 0f;
    private float dispR = 0f;
    private float peakL = 0f;
    private float peakR = 0f;
    private long peakTimeL = 0L;
    private long peakTimeR = 0L;
    private boolean animating = false;
    private final float density;

    public StereoMeterView(Context context) {
        super(context);
        density = context.getResources().getDisplayMetrics().density;
        labelPaint.setTypeface(Typeface.MONOSPACE);
        labelPaint.setTextSize(10f * density);
        tickPaint.setStrokeWidth(Math.max(1f, density));
        peakPaint.setStrokeWidth(Math.max(2f, 2f * density));
    }

    public void applyColors(int trackBg, int fillNormal, int fillHot, int peakColor,
                            int labelColor, int tickColor) {
        trackPaint.setColor(trackBg);
        fillPaint.setColor(fillNormal);
        hotPaint.setColor(fillHot);
        peakPaint.setColor(peakColor);
        labelPaint.setColor(labelColor);
        tickPaint.setColor(tickColor);
        invalidate();
    }

    public void wake() {
        if (!animating) {
            animating = true;
            postInvalidateOnAnimation();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        animating = false;
        super.onDetachedFromWindow();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = MeasureSpec.getSize(widthMeasureSpec);
        int h = Math.round(68f * density);
        setMeasuredDimension(w, h);
    }

    private float smooth(float cur, float target) {
        float alpha = (target > cur) ? 0.45f : 0.14f;
        float next = cur + (target - cur) * alpha;
        return next < 0.002f ? 0f : next;
    }

    private float updatePeak(float curPeak, long peakTime, float curLevel, long now, boolean isLeft) {
        if (curLevel >= curPeak) {
            if (isLeft) peakTimeL = now;
            else peakTimeR = now;
            return curLevel;
        }
        if (now - peakTime > PEAK_HOLD_MS) {
            float decayed = curPeak - 0.018f;
            return decayed < curLevel ? curLevel : Math.max(0f, decayed);
        }
        return curPeak;
    }

    private void drawBar(Canvas canvas, String channel, float top, float barH,
                         float startX, float barW, float level, float peak) {
        float r = 3f * density;
        labelPaint.setTextAlign(Paint.Align.LEFT);
        Paint.FontMetrics fm = labelPaint.getFontMetrics();
        float textY = top + (barH - fm.ascent - fm.descent) * 0.5f;
        canvas.drawText(channel, 0f, textY, labelPaint);

        rect.set(startX, top, startX + barW, top + barH);
        canvas.drawRoundRect(rect, r, r, trackPaint);

        if (level > 0.002f) {
            float normalEnd = Math.min(level, 0.85f);
            rect.set(startX, top, startX + barW * normalEnd, top + barH);
            canvas.drawRoundRect(rect, r, r, fillPaint);

            if (level > 0.85f) {
                float hotStart = startX + barW * 0.85f;
                float hotEnd = startX + barW * Math.min(level, 1f);
                rect.set(hotStart, top, hotEnd, top + barH);
                canvas.drawRoundRect(rect, r * 0.6f, r * 0.6f, hotPaint);
            }
        }

        if (peak > 0.01f) {
            float px = startX + barW * Math.min(peak, 1f);
            canvas.drawLine(px, top - density, px, top + barH + density, peakPaint);
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        AudioBridgeService.Status st = AudioBridgeService.getSnapshot();
        boolean active = st.running && st.connected && !st.idle && !st.muted;
        float targetL = active ? AudioBridgeService.getLevelL() : 0f;
        float targetR = active ? AudioBridgeService.getLevelR() : 0f;

        long now = SystemClock.elapsedRealtime();
        dispL = smooth(dispL, targetL);
        dispR = smooth(dispR, targetR);
        peakL = updatePeak(peakL, peakTimeL, dispL, now, true);
        peakR = updatePeak(peakR, peakTimeR, dispR, now, false);

        float startX = 20f * density;
        float barW = Math.max(10f, getWidth() - startX - 6f * density);
        float barH = 14f * density;
        float topL = 6f * density;
        float topR = topL + barH + 10f * density;

        drawBar(canvas, "L", topL, barH, startX, barW, dispL, peakL);
        drawBar(canvas, "R", topR, barH, startX, barW, dispR, peakR);

        float tickTop = topR + barH + 6f * density;
        labelPaint.setTextAlign(Paint.Align.CENTER);
        for (int i = 0; i < TICKS.length; i++) {
            float tx = startX + barW * TICKS[i];
            canvas.drawLine(tx, tickTop, tx, tickTop + 4f * density, tickPaint);
            if (i == TICKS.length - 1) {
                labelPaint.setTextAlign(Paint.Align.RIGHT);
            }
            canvas.drawText(TICK_LABELS[i], tx, tickTop + 15f * density, labelPaint);
            labelPaint.setTextAlign(Paint.Align.CENTER);
        }

        boolean needsMore = active || dispL > 0.002f || dispR > 0.002f
                || peakL > 0.002f || peakR > 0.002f;
        if (needsMore && isAttachedToWindow() && getWindowVisibility() == VISIBLE) {
            animating = true;
            postInvalidateOnAnimation();
        } else {
            animating = false;
        }
    }
}
