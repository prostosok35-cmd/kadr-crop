package com.prostosok.kadr;

/**
 * One suspected watermark, logo or link overlay: a rectangle in normalized display coordinates
 * (left/top/right/bottom in 0..1, origin at the top-left of the video) plus the time range where
 * it is visible. {@link #enabled} is the user's decision: keep it in the list or drop it.
 */
public final class WatermarkMark {

    /** Visible during the whole clip (or during most sampled frames at the same place). */
    public static final int KIND_STATIC = 0;
    /** Appears only during a part of the clip, e.g. a pop-up link or a sticker. */
    public static final int KIND_APPEARING = 1;

    public final float left;
    public final float top;
    public final float right;
    public final float bottom;
    public final long startMs;
    public final long endMs;
    public final int kind;
    public final float confidence;
    public boolean enabled = true;

    public WatermarkMark(float left, float top, float right, float bottom,
                         long startMs, long endMs, int kind, float confidence) {
        this.left = clamp01(Math.min(left, right));
        this.top = clamp01(Math.min(top, bottom));
        this.right = clamp01(Math.max(left, right));
        this.bottom = clamp01(Math.max(top, bottom));
        this.startMs = Math.max(0L, Math.min(startMs, endMs));
        this.endMs = Math.max(this.startMs, endMs);
        this.kind = kind;
        this.confidence = clamp01(confidence);
    }

    private static float clamp01(float value) {
        return Math.max(0f, Math.min(1f, value));
    }

    public float width() {
        return right - left;
    }

    public float height() {
        return bottom - top;
    }

    public boolean visibleAt(long ms) {
        return ms >= startMs && ms <= endMs;
    }

    /** Intersection over union of the two rectangles, 0..1. */
    public static float iou(float l1, float t1, float r1, float b1,
                            float l2, float t2, float r2, float b2) {
        float iw = Math.min(r1, r2) - Math.max(l1, l2);
        float ih = Math.min(b1, b2) - Math.max(t1, t2);
        if (iw <= 0f || ih <= 0f) {
            return 0f;
        }
        float inter = iw * ih;
        float a1 = Math.max(0f, r1 - l1) * Math.max(0f, b1 - t1);
        float a2 = Math.max(0f, r2 - l2) * Math.max(0f, b2 - t2);
        float union = a1 + a2 - inter;
        return union <= 0f ? 0f : inter / union;
    }
}
