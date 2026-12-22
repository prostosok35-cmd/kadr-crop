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

    /** Custom side cap: enough for 4K-class exports, low enough for hardware encoders. */
    public static final int MAX_SIDE = 3840;
    public static final int MIN_SIDE = 144;

    /** Full-length export: keep every millisecond of the source. */
    public static final long USE_FULL_DURATION = -1L;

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

    /**
     * Output frame size in pixels from an explicit template. Both sides are even because H.264
     * encoders work best with even dimensions. Both sides are honored exactly, so a 480x480
     * template gives a 480x480 file even from a 9:16 source.
     */
    public static int[] outputSizeExact(int templateWidth, int templateHeight) {
        int width = clampSide(templateWidth);
        int height = clampSide(templateHeight);
        width -= width % 2;
        height -= height % 2;
        return new int[] {Math.max(2, width), Math.max(2, height)};
    }

    public static int clampSide(int side) {
        return Math.max(MIN_SIDE, Math.min(MAX_SIDE, side));
    }

    /** Parses “480x480”, “480×480” or “480 480”; {@code null} when the text is not a size. */
    public static int[] parseCustomSize(String text) {
        if (text == null) {
            return null;
        }
        String cleaned = text.trim().toLowerCase(java.util.Locale.US).replace('×', 'x');
        cleaned = cleaned.replaceAll("[hх]", "x");
        String[] parts = cleaned.split("\\s*x\\s*|\\s+");
        if (parts.length != 2) {
            return null;
        }
        try {
            int width = Integer.parseInt(parts[0].trim());
            int height = Integer.parseInt(parts[1].trim());
            if (width < MIN_SIDE || width > MAX_SIDE || height < MIN_SIDE || height > MAX_SIDE) {
                return null;
            }
            return new int[] {width, height};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Parses “m:ss” or “h:mm:ss” or plain seconds; {@code -1} when the text is not a time. */
    public static long parseTimeMs(String text) {
        if (text == null) {
            return -1L;
        }
        String value = text.trim();
        if (value.isEmpty()) {
            return -1L;
        }
        try {
            int colon = value.indexOf(':');
            if (colon < 0) {
                double seconds = Double.parseDouble(value);
                return seconds >= 0 ? Math.round(seconds * 1000L) : -1L;
            }
            int secondColon = value.indexOf(':', colon + 1);
            if (secondColon >= 0) {
                long hours = Long.parseLong(value.substring(0, colon).trim());
                long minutes = Long.parseLong(value.substring(colon + 1, secondColon).trim());
                double seconds = Double.parseDouble(value.substring(secondColon + 1).trim());
                long total = (hours * 3600L + minutes * 60L) * 1000L + Math.round(seconds * 1000L);
                return total >= 0 ? total : -1L;
            }
            long minutes = Long.parseLong(value.substring(0, colon).trim());
            double seconds = Double.parseDouble(value.substring(colon + 1).trim());
            long total = minutes * 60_000L + Math.round(seconds * 1000L);
            return total >= 0 ? total : -1L;
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    /**
     * Effective trim window in milliseconds: start and end inside the source duration.
     * {@code endMs <= 0} or an end past the video means “to the end”. An end that is not after
     * the start collapses to an empty window, which the caller treats as “nothing to render”.
     */
    public static long[] trimWindow(long startMs, long endMs, long durationMs) {
        long duration = Math.max(0L, durationMs);
        long start = Math.max(0L, startMs);
        long end = (endMs <= 0 || endMs > duration) ? duration : endMs;
        if (start >= duration) {
            start = Math.max(0L, duration - 1L);
        }
        if (endMs > 0 && endMs <= start) {
            return new long[] {start, start};
        }
        return new long[] {start, Math.max(end, Math.min(duration, start + 1L))};
    }

    /**
     * Finds the smallest zoom and pan that keeps every enabled mark outside the crop frame.
     *
     * <p>The search tries zoom levels from {@link #MIN_ZOOM} up and a grid of pan positions.
     * It returns {@code {zoom, panX, panY}} or {@code null} when the marks cannot be cropped away
     * (for example, a mark right in the middle of a wide shot).
     */
    public static float[] findCropExcluding(int srcW, int srcH, float ratio,
                                            java.util.List<WatermarkMark> marks, float marginNdc) {
        java.util.List<WatermarkMark> active = new java.util.ArrayList<>();
        if (marks != null) {
            for (WatermarkMark mark : marks) {
                if (mark.enabled) {
                    active.add(mark);
                }
            }
        }
        if (active.isEmpty()) {
            return null;
        }
        final int zoomSteps = 40;
        final int panSteps = 20;
        for (int zi = 0; zi <= zoomSteps; zi++) {
            float zoom = MIN_ZOOM + (MAX_ZOOM - MIN_ZOOM) * zi / zoomSteps;
            float bestScore = Float.MAX_VALUE;
            float[] best = null;
            for (int xi = -panSteps; xi <= panSteps; xi++) {
                float panX = xi / (float) panSteps;
                for (int yi = -panSteps; yi <= panSteps; yi++) {
                    float panY = yi / (float) panSteps;
                    CropRect rect = cropRect(srcW, srcH, ratio, zoom, panX, panY);
                    if (!excludesAll(rect, active, marginNdc)) {
                        continue;
                    }
                    float score = (Math.abs(panX) + Math.abs(panY)) * 0.001f;
                    if (score < bestScore) {
                        bestScore = score;
                        best = new float[] {zoom, panX, panY};
                    }
                }
            }
            if (best != null) {
                return best;
            }
        }
        return null;
    }

    private static boolean excludesAll(CropRect rect, java.util.List<WatermarkMark> marks,
                                       float marginNdc) {
        for (WatermarkMark mark : marks) {
            float ml = mark.left * 2f - 1f - marginNdc;
            float mr = mark.right * 2f - 1f + marginNdc;
            float mt = 1f - 2f * mark.top + marginNdc;
            float mb = 1f - 2f * mark.bottom - marginNdc;
            boolean separated = mr <= rect.left || ml >= rect.right
                    || mt <= rect.bottom || mb >= rect.top;
            if (!separated) {
                return false;
            }
        }
        return true;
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
