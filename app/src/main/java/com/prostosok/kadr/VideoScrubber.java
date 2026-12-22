package com.prostosok.kadr;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;
import androidx.annotation.Nullable;

/**
 * Playback position slider. Dragging it scrubs through the whole video, so the preview shows the
 * frame under the finger. The track fills with the accent color up to the playhead.
 */
public class VideoScrubber extends View {

    public interface Listener {
        /** Called once when the finger goes down, to pause the preview. */
        void onScrubStarted();

        /** Called while the finger moves; position is milliseconds inside [0, durationMs]. */
        void onScrubMoved(long positionMs);

        /** Called when the finger goes up. */
        void onScrubEnded(long positionMs);
    }

    private static final float HEIGHT_DP = 30f;
    private static final float TRACK_THICKNESS_DP = 4f;
    private static final float THUMB_RADIUS_DP = 8f;
    private static final float THUMB_INNER_DP = 3.2f;

    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint progressPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint thumbInnerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;

    private long durationMs;
    private long positionMs;
    private boolean gestureEnabled = true;
    private boolean dragging;
    @Nullable
    private Listener listener;

    public VideoScrubber(Context context) {
        this(context, null);
    }

    public VideoScrubber(Context context, AttributeSet attrs) {
        super(context, attrs);
        density = getResources().getDisplayMetrics().density;
        trackPaint.setColor(Color.argb(64, 255, 255, 255));
        trackPaint.setStyle(Paint.Style.STROKE);
        trackPaint.setStrokeWidth(TRACK_THICKNESS_DP * density);
        trackPaint.setStrokeCap(Paint.Cap.ROUND);
        progressPaint.setColor(Color.argb(255, 217, 255, 87));
        progressPaint.setStyle(Paint.Style.STROKE);
        progressPaint.setStrokeWidth(TRACK_THICKNESS_DP * density);
        progressPaint.setStrokeCap(Paint.Cap.ROUND);
        thumbPaint.setColor(Color.argb(255, 217, 255, 87));
        thumbPaint.setStyle(Paint.Style.FILL);
        thumbInnerPaint.setColor(Color.argb(255, 16, 20, 8));
        thumbInnerPaint.setStyle(Paint.Style.FILL);
        setWillNotDraw(false);
    }

    public void setListener(@Nullable Listener listener) {
        this.listener = listener;
    }

    public void setGestureEnabled(boolean enabled) {
        gestureEnabled = enabled;
        invalidate();
    }

    /** Sets the full video duration. Keeps the playhead clamped inside it. */
    public void setDuration(long duration) {
        this.durationMs = Math.max(0L, duration);
        this.positionMs = Math.max(0L, Math.min(positionMs, durationMs));
        invalidate();
    }

    /** Moves the playhead from outside code (playback ticker). Ignored while the user drags. */
    public void setPosition(long ms) {
        if (dragging) {
            return;
        }
        long clamped = Math.max(0L, Math.min(ms, durationMs));
        if (clamped != positionMs) {
            positionMs = clamped;
            invalidate();
        }
    }

    public long getPositionMs() {
        return positionMs;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        super.onMeasure(widthMeasureSpec,
                MeasureSpec.makeMeasureSpec(Math.round(HEIGHT_DP * density), MeasureSpec.EXACTLY));
    }

    private float trackLeft() {
        return THUMB_RADIUS_DP * density;
    }

    private float trackRight() {
        return getWidth() - THUMB_RADIUS_DP * density;
    }

    private float positionToX(long ms) {
        float left = trackLeft();
        float width = trackRight() - left;
        if (durationMs <= 0L || width <= 1f) {
            return left;
        }
        return left + (float) ms / durationMs * width;
    }

    private long xToPosition(float x) {
        float left = trackLeft();
        float width = trackRight() - left;
        if (width <= 1f || durationMs <= 0L) {
            return 0L;
        }
        float t = (x - left) / width;
        return Math.round(Math.max(0f, Math.min(1f, t)) * durationMs);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (durationMs <= 0L || getWidth() <= 1) {
            return;
        }
        float centerY = getHeight() / 2f;
        float left = trackLeft();
        float right = trackRight();
        float x = positionToX(positionMs);

        int saved = canvas.saveLayerAlpha(0f, 0f, getWidth(), getHeight(),
                gestureEnabled ? 255 : 90);
        canvas.drawLine(left, centerY, right, centerY, trackPaint);
        if (x > left) {
            canvas.drawLine(left, centerY, x, centerY, progressPaint);
        }
        canvas.drawCircle(x, centerY, THUMB_RADIUS_DP * density, thumbPaint);
        canvas.drawCircle(x, centerY, THUMB_INNER_DP * density, thumbInnerPaint);
        canvas.restoreToCount(saved);
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        if (!gestureEnabled || durationMs <= 0L) {
            return false;
        }
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                dragging = true;
                positionMs = xToPosition(ev.getX());
                invalidate();
                if (listener != null) {
                    listener.onScrubStarted();
                    listener.onScrubMoved(positionMs);
                }
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (!dragging) {
                    return false;
                }
                long next = xToPosition(ev.getX());
                if (next != positionMs) {
                    positionMs = next;
                    invalidate();
                    if (listener != null) {
                        listener.onScrubMoved(positionMs);
                    }
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (!dragging) {
                    return false;
                }
                dragging = false;
                if (listener != null) {
                    listener.onScrubEnded(positionMs);
                }
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(false);
                }
                return true;
            }
            default:
                return super.onTouchEvent(ev);
        }
    }
}
