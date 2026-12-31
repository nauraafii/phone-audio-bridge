package com.phoneaudio.app;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

public final class SegmentedSwitchView extends View {
    public interface OnSelectionChangedListener {
        void onSelectionChanged(int index);
    }

    private static final class ThumbAnimatorListener implements ValueAnimator.AnimatorUpdateListener {
        private final SegmentedSwitchView view;

        ThumbAnimatorListener(SegmentedSwitchView view) {
            this.view = view;
        }

        @Override
        public void onAnimationUpdate(ValueAnimator animation) {
            view.thumbPos = ((Float) animation.getAnimatedValue()).floatValue();
            view.invalidate();
        }
    }

    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final float density;

    private String[] labels = new String[]{"Low · 40ms", "Smooth · 80ms"};
    private int selectedIndex = 0;
    private float thumbPos = 0f;
    private int activeTextColor = 0xFFFFFFFF;
    private int inactiveTextColor = 0xFF888888;
    private ValueAnimator animator;
    private OnSelectionChangedListener listener;

    public SegmentedSwitchView(Context context) {
        super(context);
        density = context.getResources().getDisplayMetrics().density;
        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(Math.max(1f, density));
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTextSize(13f * density);
        textPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.NORMAL));
        textPaint.setFontFeatureSettings("tnum");
        setClickable(true);
    }

    public void setLabels(String left, String right) {
        labels = new String[]{left, right};
        if (selectedIndex >= labels.length) {
            selectedIndex = labels.length - 1;
            thumbPos = selectedIndex;
        }
        textPaint.setTextSize(13f * density);
        invalidate();
    }

    public void setLabels(String[] items) {
        if (items == null || items.length < 2) {
            return;
        }
        labels = items;
        if (selectedIndex >= labels.length) {
            selectedIndex = labels.length - 1;
            thumbPos = selectedIndex;
        }
        textPaint.setTextSize((labels.length >= 3 ? 11.5f : 13f) * density);
        invalidate();
    }

    public void setOnSelectionChangedListener(OnSelectionChangedListener listener) {
        this.listener = listener;
    }

    public void applyColors(int trackBg, int border, int thumbBg, int activeText, int inactiveText) {
        bgPaint.setColor(trackBg);
        borderPaint.setColor(border);
        thumbPaint.setColor(thumbBg);
        activeTextColor = activeText;
        inactiveTextColor = inactiveText;
        invalidate();
    }

    public int getSelectedIndex() {
        return selectedIndex;
    }

    public void setSelectedIndex(int index, boolean animate) {
        int maxIdx = labels.length - 1;
        int clamped = index <= 0 ? 0 : (index >= maxIdx ? maxIdx : index);
        if (clamped == selectedIndex && !animate) {
            thumbPos = clamped;
            invalidate();
            return;
        }
        selectedIndex = clamped;
        if (animator != null) {
            animator.cancel();
        }
        if (animate) {
            animator = ValueAnimator.ofFloat(thumbPos, (float) clamped);
            animator.setDuration(180L);
            animator.setInterpolator(new DecelerateInterpolator());
            animator.addUpdateListener(new ThumbAnimatorListener(this));
            animator.start();
        } else {
            thumbPos = clamped;
            invalidate();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        if (animator != null) {
            animator.cancel();
            animator = null;
        }
        super.onDetachedFromWindow();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = MeasureSpec.getSize(widthMeasureSpec);
        int h = Math.round(48f * density);
        setMeasuredDimension(w, h);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (event.getAction() == MotionEvent.ACTION_UP) {
            float segW = Math.max(1f, getWidth() / (float) labels.length);
            int next = (int) (event.getX() / segW);
            if (next < 0) next = 0;
            if (next >= labels.length) next = labels.length - 1;
            if (next != selectedIndex) {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                setSelectedIndex(next, true);
                if (listener != null) {
                    listener.onSelectionChanged(next);
                }
            }
            performClick();
            return true;
        }
        return super.onTouchEvent(event);
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float pad = 4f * density;
        float w = getWidth();
        float h = getHeight();
        float outerR = 12f * density;
        float innerR = 8f * density;

        rect.set(0.5f * density, 0.5f * density, w - 0.5f * density, h - 0.5f * density);
        canvas.drawRoundRect(rect, outerR, outerR, bgPaint);
        canvas.drawRoundRect(rect, outerR, outerR, borderPaint);

        float segW = (w - pad * 2f) / labels.length;
        float tx = pad + segW * thumbPos;
        rect.set(tx, pad, tx + segW, h - pad);
        canvas.drawRoundRect(rect, innerR, innerR, thumbPaint);

        Paint.FontMetrics fm = textPaint.getFontMetrics();
        float cy = (h - fm.ascent - fm.descent) * 0.5f;

        for (int i = 0; i < labels.length; i++) {
            textPaint.setColor(selectedIndex == i ? activeTextColor : inactiveTextColor);
            canvas.drawText(labels[i], pad + segW * (i + 0.5f), cy, textPaint);
        }
    }
}
