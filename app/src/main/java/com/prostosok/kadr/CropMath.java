package com.prostosok.kadr;

/**
 * Pure crop calculations shared by the interactive preview, the batch renderer and unit tests.
 *
 * <p>All crop coordinates are normalized to the display-oriented source frame:
 * left/right in [-1, 1] on X, bottom/top in [-1, 1] on Y (top = +1).
 */
public final class CropMath {

    public static final float MIN_ZOOM = 1f;
    public static final float MAX_ZOOM = 5f;

    public static final class Ratio {
        public final String label;
        public final float value;

        Ratio(String label, float value) {
            this.label = label;
            this.value = value;
        }
    }

    /** Presets are ordered from the most common social formats to less common ones. */
    public static final Ratio[] RATIOS = new Ratio[] {
            new Ratio("1:1", 1f),
            new Ratio("4:5", 4f / 5f),
            new Ratio("3:4", 3f / 4f),
            new Ratio("9:16", 9f / 16f),
            new Ratio("16:9", 16f / 9f),
            new Ratio("4:3", 4f / 3f),
            new Ratio("3:2", 3f / 2f)
    };

    public static final int[] QUALITIES = new int[] {720, 1080, 1440};

    public static final class CropRect {
        public final float left;
        public final float right;
        public final float bottom;
        public final float top;

        CropRect(float left, float right, float bottom, float top) {
            this.left = left;
            this.right = right;
            this.bottom = bottom;
            this.top = top;
        }

        public float widthNdc() {
            return right - left;
        }

        public float heightNdc() {
            return top - bottom;
        }
    }

    private CropMath() {
    }

    public static Ratio ratioByLabel(String label) {
        if (label != null) {
            for (Ratio r : RATIOS) {
                if (r.label.equals(label)) {
                    return r;
                }
            }
        }
        return RATIOS[0];
    }

    public static boolean isSupportedQuality(int shortSide) {
        for (int q : QUALITIES) {
            if (q == shortSide) {
                return true;
            }
        }
        return false;
    }

    public static String qualityLabel(int shortSide) {
        return shortSide + "p";
    }

    /**
     * Output frame size in pixels. The short side equals {@code shortSide}; both sides are even
     * because H.264 encoders work best with even dimensions.
     */
    public static int[] outputSize(float ratio, int shortSide) {
        int width;
        int height;
        if (ratio >= 1f) {
            height = shortSide;
            width = Math.round(shortSide * ratio);
        } else {
            width = shortSide;
            height = Math.round(shortSide / ratio);
        }
        width -= width % 2;
        height -= height % 2;
        return new int[] {Math.max(2, width), Math.max(2, height)};
    }

    public static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    /**
     * Converts zoom + normalized pan into a crop rectangle for the source frame.
     *
     * <p>{@code zoom = 1} is the largest rectangle of the chosen aspect ratio that fits the
     * source. Higher zoom values make the visible area smaller. {@code panX}/{@code panY} move
     * that rectangle from -1 (start edge) to +1 (end edge) within the space allowed by the zoom.
     * The rectangle never leaves the source frame, so the export never shows black bars.
     */
    public static CropRect cropRect(int srcW, int srcH, float ratio, float zoom, float panX, float panY) {
        if (srcW <= 0 || srcH <= 0 || ratio <= 0f) {
            throw new IllegalArgumentException("Source size and ratio must be positive");
        }
        float z = clamp(zoom, MIN_ZOOM, MAX_ZOOM);
        float px = clamp(panX, -1f, 1f);
        float py = clamp(panY, -1f, 1f);

        float cropWidthAtBaseZoom = Math.min(srcW, srcH * ratio);
        float cropHeightAtBaseZoom = cropWidthAtBaseZoom / ratio;
        float cropWidth = cropWidthAtBaseZoom / z;
        float cropHeight = cropHeightAtBaseZoom / z;

        float centerX = srcW / 2f + px * (srcW - cropWidth) / 2f;
        float centerY = srcH / 2f + py * (srcH - cropHeight) / 2f;
        float x = centerX - cropWidth / 2f;
        float y = centerY - cropHeight / 2f;

        float left = clamp(2f * x / srcW - 1f, -1f, 1f);
        float right = clamp(2f * (x + cropWidth) / srcW - 1f, -1f, 1f);
        float bottom = clamp(1f - 2f * (y + cropHeight) / srcH, -1f, 1f);
        float top = clamp(1f - 2f * y / srcH, -1f, 1f);

        // Guard against float equality at extreme values.
        if (right - left < 1e-4f) {
            right = Math.min(1f, left + 1e-4f);
            left = right - 1e-4f;
        }
        if (top - bottom < 1e-4f) {
            top = Math.min(1f, bottom + 1e-4f);
            bottom = top - 1e-4f;
        }
        return new CropRect(left, right, bottom, top);
    }
}
