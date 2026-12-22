package com.prostosok.kadr;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;
import androidx.annotation.Nullable;
import java.util.Collections;
import java.util.List;

/**
 * Two-handle timeline trimmer with a filmstrip.
 *
 * <p>Thumbnails are drawn evenly across the rail. Two handles mark the start and the end of the
 * range. Dragging a handle snaps it to the closest thumbnail frame, so the user picks the cut by
 * looking at the frames, not by typing seconds. The range is outlined in the accent color;
 * everything outside is dimmed.
 */
public class VideoTrimSlider extends View {

    public interface Listener {
        /** Called while the user drags; values are milliseconds inside [0, durationMs]. */
        void onRangeChanged(long startMs, long endMs);

        /** Called when the user starts interacting (e.g. to pause the preview). */
        void onScrubStarted();

        /** Called when the user lifts the finger. */
        void onRangeCommitted(long startMs, long endMs);
    }

    private static final float HANDLE_WIDTH_DP = 13f;
    private static final float RAIL_HEIGHT_DP = 52f;
    /** Extra space around each handle, so a near miss still grabs it. */
    private static final float HANDLE_GRAB_SLOP_DP = 18f;
    /** Shortest window the handles may create, so a drag never leaves an empty range. */
    private static final long MIN_WINDOW_MS = 500L;

    private static final int MODE_RESIZE_START = 0;
    private static final int MODE_RESIZE_END = 1;
    private static final int MODE_PAN = 2;

    private final Paint dimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint rangePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint handlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gripPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint framePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint timePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint markVeilPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint markBarPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private long durationMs;
    private long startMs;
    private long endMs;
    private boolean gestureEnabled = true;
    private boolean hasSelection;
    @Nullable
    private Listener listener;
    @Nullable
    private Strip strip;
    private List<WatermarkMark> watermarks = Collections.emptyList();

    private int dragMode = MODE_RESIZE_START;
    private float panAnchorX;
    private long panAnchorStartMs;
    private boolean gestureActive;
    private float density;

    public VideoTrimSlider(Context context) {
        this(context, null);
    }

    public VideoTrimSlider(Context context, AttributeSet attrs) {
        super(context, attrs);
        density = getResources().getDisplayMetrics().density;
        dimPaint.setColor(Color.argb(158, 11, 12, 15));
        rangePaint.setStyle(Paint.Style.STROKE);
        rangePaint.setColor(Color.argb(235, 217, 255, 87));
        rangePaint.setStrokeWidth(2f * density);
        handlePaint.setColor(Color.argb(255, 217, 255, 87));
        gripPaint.setColor(Color.argb(190, 16, 20, 8));
        gripPaint.setStrokeWidth(1.6f * density);
        framePaint.setColor(Color.argb(36, 255, 255, 255));
        framePaint.setStrokeWidth(1f * density);
        timePaint.setColor(Color.argb(235, 255, 255, 255));
        timePaint.setTextSize(10f * density);
        timePaint.setShadowLayer(3f * density, 0f, 1f, Color.argb(170, 0, 0, 0));
        markVeilPaint.setStyle(Paint.Style.FILL);
        markVeilPaint.setColor(Color.argb(34, 255, 180, 84));
        markBarPaint.setStyle(Paint.Style.FILL);
        markBarPaint.setColor(Color.argb(242, 255, 180, 84));
        setWillNotDraw(false);
    }

    /** Marks time ranges where a suspected watermark is visible, so they show up on the strip. */
    public void setWatermarks(List<WatermarkMark> marks) {
        this.watermarks = marks == null ? Collections.emptyList() : marks;
        invalidate();
    }

    public void setListener(@Nullable Listener listener) {
        this.listener = listener;
    }

    public void setGestureEnabled(boolean enabled) {
        gestureEnabled = enabled;
        invalidate();
    }

    /** Sets the video duration and resets the range to the full video. */
    public void setDuration(long duration) {
        this.durationMs = Math.max(0L, duration);
        this.startMs = 0L;
        this.endMs = durationMs;
        this.hasSelection = false;
        invalidate();
    }

    /** Loads thumbnails for the filmstrip. */
    public void setStrip(@Nullable Strip strip) {
        this.strip = strip;
        invalidate();
    }

    /** Applies a committed range in milliseconds. */
    public void setRange(long newStartMs, long newEndMs) {
        this.startMs = Math.max(0L, Math.min(durationMs, newStartMs));
        this.endMs = Math.max(0L, Math.min(durationMs, newEndMs));
        this.hasSelection = true;
        invalidate();
    }

    /** Clears the range, so the whole rail counts as unselected again. */
    public void clearSelection() {
        this.startMs = 0L;
        this.endMs = durationMs;
        this.hasSelection = false;
        invalidate();
    }

    public long getStartMs() {
        return startMs;
    }

    public long getEndMs() {
        return endMs;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        super.onMeasure(widthMeasureSpec,
                MeasureSpec.makeMeasureSpec(Math.round(RAIL_HEIGHT_DP * density), MeasureSpec.EXACTLY));
    }

    private float railLeft() {
        return HANDLE_WIDTH_DP * density * 0.5f;
    }

    private float railWidth() {
        return getWidth() - railLeft() * 2f;
    }

    private float positionToX(long ms) {
        if (durationMs <= 0L) {
            return railLeft();
        }
        return railLeft() + (float) ms / durationMs * railWidth();
    }

    private long xToPosition(float x) {
        float railW = railWidth();
        if (railW <= 1f || durationMs <= 0L) {
            return 0L;
        }
        float t = (x - railLeft()) / railW;
        return Math.round(Math.max(0f, Math.min(1f, t)) * durationMs);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        if (w <= 1f || durationMs <= 0L) {
            return;
        }
        float railW = railWidth();
        float left = railLeft();

        if (strip != null) {
            int frames = Math.max(1, strip.frameCount());
            float frameW = railW / frames;
            Rect src = new Rect();
            Rect dst = new Rect();
            for (int i = 0; i < frames; i++) {
                Bitmap bitmap = strip.getFrame(i);
                if (bitmap != null && !bitmap.isRecycled()) {
                    src.set(0, 0, bitmap.getWidth(), bitmap.getHeight());
                    dst.set(Math.round(left + i * frameW), 0,
                            Math.round(left + (i + 1) * frameW), Math.round(h));
                    canvas.drawBitmap(bitmap, src, dst, null);
                }
                if (i > 0) {
                    float x = left + i * frameW;
                    canvas.drawLine(x, 0f, x, h, framePaint);
                }
            }
        }

        float sx = positionToX(startMs);
        float ex = positionToX(endMs);
        canvas.drawRect(left, 0f, sx, h, dimPaint);
        canvas.drawRect(ex, 0f, left + railW, h, dimPaint);
        canvas.drawRect(sx, 1f, ex, h - 1f, rangePaint);
        drawWatermarkBands(canvas, left, railW, h);
        drawHandle(canvas, sx, h);
        drawHandle(canvas, ex, h);
        drawTimeLabels(canvas, sx, ex, w, h);
    }

    /**
     * Marks time ranges that hold a suspected watermark: a solid amber bar at the top of the rail,
     * plus an amber veil only for time-limited marks. Static marks run for the whole clip, so a
     * veil would tint every frame and hide the filmstrip under it.
     */
    private void drawWatermarkBands(Canvas canvas, float railLeft, float railWidth, float h) {
        if (watermarks.isEmpty() || durationMs <= 0L) {
            return;
        }
        float railRight = railLeft + railWidth;
        float radius = 2.5f * density;
        for (WatermarkMark mark : watermarks) {
            if (!mark.enabled) {
                continue;
            }
            long start = Math.max(0L, Math.min(mark.startMs, durationMs));
            long end = Math.max(0L, Math.min(mark.endMs, durationMs));
            float x1 = positionToX(start);
            float x2 = positionToX(end);
            if (x2 - x1 < 3f * density) {
                float mid = (x1 + x2) / 2f;
                x1 = mid - 1.5f * density;
                x2 = mid + 1.5f * density;
            }
            x1 = Math.max(railLeft, x1);
            x2 = Math.min(railRight, x2);
            if (x2 <= x1) {
                continue;
            }
            if (mark.kind == WatermarkMark.KIND_APPEARING) {
                canvas.drawRect(x1, 0f, x2, h, markVeilPaint);
            }
            RectF bar = new RectF(x1, 1.5f * density, x2, 6.5f * density);
            canvas.drawRoundRect(bar, radius, radius, markBarPaint);
        }
    }

    private void drawHandle(Canvas canvas, float x, float h) {
        float handleW = HANDLE_WIDTH_DP * density;
        float radius = 4f * density;
        RectF r = new RectF(x - handleW / 2f, 0f, x + handleW / 2f, h);
        canvas.drawRoundRect(r, radius, radius, handlePaint);
        float centerY = h / 2f;
        float gripH = h * 0.3f;
        canvas.drawLine(x - 1.6f * density, centerY - gripH / 2f,
                x - 1.6f * density, centerY + gripH / 2f, gripPaint);
        canvas.drawLine(x + 1.6f * density, centerY - gripH / 2f,
                x + 1.6f * density, centerY + gripH / 2f, gripPaint);
    }

    private void drawTimeLabels(Canvas canvas, float sx, float ex, float w, float h) {
        String startLabel = VideoItem.durationLabel(startMs);
        String endLabel = VideoItem.durationLabel(endMs);
        float labelY = h - 5f * density;
        float gap = 5f * density;
        if (sx + timePaint.measureText(startLabel) + gap > ex - timePaint.measureText(endLabel)) {
            // The window is too narrow for two labels; draw one combined label centered in it.
            String combined = startLabel + "–" + endLabel;
            float combinedWidth = timePaint.measureText(combined);
            float railL = railLeft();
            float railR = w - railL;
            if (combinedWidth > railR - railL) {
                timePaint.setTextAlign(Paint.Align.LEFT);
                canvas.drawText(combined, railL, labelY, timePaint);
                return;
            }
            float mid = CropMath.clamp((sx + ex) / 2f, railL + combinedWidth / 2f, railR - combinedWidth / 2f);
            timePaint.setTextAlign(Paint.Align.CENTER);
            canvas.drawText(combined, mid, labelY, timePaint);
            return;
        }
        timePaint.setTextAlign(Paint.Align.LEFT);
        canvas.drawText(startLabel, Math.max(sx, railLeft()), labelY, timePaint);
        timePaint.setTextAlign(Paint.Align.RIGHT);
        canvas.drawText(endLabel, Math.min(ex, w - railLeft()), labelY, timePaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        if (!gestureEnabled || durationMs <= 0L) {
            return false;
        }
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                float x = ev.getX();
                float grabRadius = HANDLE_WIDTH_DP * density * 0.5f + HANDLE_GRAB_SLOP_DP * density;
                float startX = positionToX(startMs);
                float endX = positionToX(endMs);
                boolean nearStart = Math.abs(x - startX) <= grabRadius;
                boolean nearEnd = Math.abs(x - endX) <= grabRadius;
                long minWindow = minWindowMs();

                if (nearStart || nearEnd) {
                    dragMode = Math.abs(x - startX) <= Math.abs(x - endX)
                            ? MODE_RESIZE_START : MODE_RESIZE_END;
                    hasSelection = true;
                    gestureActive = true;
                    moveActiveHandle(x);
                } else if (hasSelection && endMs - startMs > minWindow
                        && x >= Math.min(startX, endX) && x <= Math.max(startX, endX)) {
                    dragMode = MODE_PAN;
                    gestureActive = true;
                    panAnchorX = x;
                    panAnchorStartMs = startMs;
                } else {
                    // Pressing the middle before a range is picked, or outside the window,
                    // must not shrink anything. Only the edge handles change the range.
                    gestureActive = false;
                    return false;
                }
                if (listener != null) {
                    listener.onScrubStarted();
                }
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (!gestureActive) {
                    return false;
                }
                if (dragMode == MODE_PAN) {
                    moveWindow(ev.getX());
                } else {
                    moveActiveHandle(ev.getX());
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (!gestureActive) {
                    return false;
                }
                gestureActive = false;
                if (listener != null) {
                    listener.onRangeCommitted(startMs, endMs);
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

    private long minWindowMs() {
        return Math.min(MIN_WINDOW_MS, Math.max(0L, durationMs / 2L));
    }

    private void moveActiveHandle(float x) {
        long ms = xToPosition(x);
        long minWindow = minWindowMs();
        if (dragMode == MODE_RESIZE_START) {
            startMs = Math.max(0L, Math.min(ms, endMs - minWindow));
        } else {
            endMs = Math.min(durationMs, Math.max(ms, startMs + minWindow));
        }
        notifyRangeChanged();
    }

    /** Slides the window by the finger offset, keeping its width, inside [0, durationMs]. */
    private void moveWindow(float x) {
        float railW = railWidth();
        if (railW <= 1f || durationMs <= 0L) {
            return;
        }
        long spanMs = endMs - startMs;
        long deltaMs = Math.round((x - panAnchorX) / railW * durationMs);
        long newStart = Math.max(0L, Math.min(durationMs - spanMs, panAnchorStartMs + deltaMs));
        startMs = newStart;
        endMs = newStart + spanMs;
        notifyRangeChanged();
    }

    private void notifyRangeChanged() {
        invalidate();
        if (listener != null) {
            listener.onRangeChanged(startMs, endMs);
        }
    }

    /** Supplies thumbnails for the filmstrip. One frame per position. */
    public interface Strip {
        int frameCount();

        @Nullable
        Bitmap getFrame(int index);
    }
}