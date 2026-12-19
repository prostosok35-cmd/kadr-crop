package com.prostosok.kadr;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

/** Circular export progress with a smoothly animated accent arc and a large percentage. */
public class ProgressRingView extends View {

    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF arcBounds = new RectF();
    private final float strokeWidth;
    private float shownProgress = 0f;
    private float targetProgress = 0f;
    private ValueAnimator animator;

    public ProgressRingView(Context context) {
        this(context, null);
    }

    public ProgressRingView(Context context, AttributeSet attrs) {
        super(context, attrs);
        float density = getResources().getDisplayMetrics().density;
        strokeWidth = 9f * density;
        trackPaint.setStyle(Paint.Style.STROKE);
        trackPaint.setStrokeWidth(strokeWidth);
        trackPaint.setColor(0xFF2A313D);
        arcPaint.setStyle(Paint.Style.STROKE);
        arcPaint.setStrokeWidth(strokeWidth);
        arcPaint.setStrokeCap(Paint.Cap.ROUND);
        arcPaint.setColor(context.getColor(R.color.accent));
        textPaint.setColor(context.getColor(R.color.text_primary));
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        textPaint.setTextSize(31f * density);
    }

    /** Jumps to zero without animation, used when the next queue item starts. */
    public void reset() {
        if (animator != null) {
            animator.cancel();
            animator = null;
        }
        shownProgress = 0f;
        targetProgress = 0f;
        invalidate();
    }

    public void setProgress(float progress) {
        float nextTarget = CropMath.clamp(progress, 0f, 1f);
        if (animator != null) {
            animator.cancel();
        }
        if (Math.abs(nextTarget - targetProgress) < 0.0005f) {
            return;
        }
        targetProgress = nextTarget;
        animator = ValueAnimator.ofFloat(shownProgress, targetProgress);
        animator.setDuration(220L);
        animator.setInterpolator(new DecelerateInterpolator());
        animator.addUpdateListener(animation -> {
            shownProgress = (float) animation.getAnimatedValue();
            invalidate();
        });
        animator.start();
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
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f;
        float radius = Math.min(getWidth(), getHeight()) / 2f - strokeWidth;
        arcBounds.set(cx - radius, cy - radius, cx + radius, cy + radius);

        canvas.drawCircle(cx, cy, radius, trackPaint);
        if (shownProgress > 0.001f) {
            canvas.drawArc(arcBounds, -90f, 360f * shownProgress, false, arcPaint);
        }

        Paint.FontMetrics fm = textPaint.getFontMetrics();
        float baseline = cy - (fm.ascent + fm.descent) / 2f;
        canvas.drawText(Math.round(shownProgress * 100f) + "%", cx, baseline, textPaint);
    }
}
