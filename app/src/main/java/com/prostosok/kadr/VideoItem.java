package com.prostosok.kadr;

import android.graphics.Bitmap;
import android.net.Uri;
import java.util.ArrayList;
import java.util.List;

/** One source video in the render queue with its own framing. */
public final class VideoItem {
    public final Uri uri;
    public final String displayName;
    public final String title;
    public final int width;
    public final int height;
    public final int durationMs;
    public final int rotation;
    public final Bitmap thumbnail;

    public float zoom = 1f;
    public float panX = 0f;
    public float panY = 0f;
    /** Trim window in milliseconds; {@link CropMath#USE_FULL_DURATION} keeps the whole video. */
    public long trimStartMs = CropMath.USE_FULL_DURATION;
    public long trimEndMs = CropMath.USE_FULL_DURATION;
    /** Suspected watermarks, logos and pop-up links found by the scanner. */
    public final List<WatermarkMark> watermarks = new ArrayList<>();
    public boolean watermarksScanned;
    /** True for a still photo that is opened only for watermark scanning. */
    public boolean isPhoto;

    public boolean hasTrim() {
        return trimStartMs > 0 || trimEndMs > 0;
    }

    public void clearTrim() {
        trimStartMs = CropMath.USE_FULL_DURATION;
        trimEndMs = CropMath.USE_FULL_DURATION;
    }

    public VideoItem(
            Uri uri,
            String displayName,
            String title,
            int width,
            int height,
            int durationMs,
            int rotation,
            Bitmap thumbnail) {
        this.uri = uri;
        this.displayName = displayName;
        this.title = title;
        this.width = width;
        this.height = height;
        this.durationMs = durationMs;
        this.rotation = rotation;
        this.thumbnail = thumbnail;
    }

    public String durationLabel() {
        return durationLabel(durationMs);
    }

    public String trimLabel() {
        if (!hasTrim()) {
            return null;
        }
        long[] window = effectiveTrim();
        return durationLabel(window[1] - window[0])
                + "  ·  " + durationLabel(window[0]) + "–" + durationLabel(window[1]);
    }

    public long[] effectiveTrim() {
        return CropMath.trimWindow(trimStartMs, trimEndMs, durationMs);
    }

    public static String durationLabel(long durationMsValue) {
        if (durationMsValue <= 0) {
            return "—";
        }
        int totalSeconds = (int) Math.round(durationMsValue / 1000f);
        int hours = totalSeconds / 3600;
        int minutes = (totalSeconds % 3600) / 60;
        int seconds = totalSeconds % 60;
        if (hours > 0) {
            return String.format(java.util.Locale.US, "%d:%02d:%02d", hours, minutes, seconds);
        }
        return String.format(java.util.Locale.US, "%d:%02d", minutes, seconds);
    }
}
