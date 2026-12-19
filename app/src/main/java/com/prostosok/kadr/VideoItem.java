package com.prostosok.kadr;

import android.graphics.Bitmap;
import android.net.Uri;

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
        if (durationMs <= 0) {
            return "—";
        }
        int totalSeconds = Math.round(durationMs / 1000f);
        int hours = totalSeconds / 3600;
        int minutes = (totalSeconds % 3600) / 60;
        int seconds = totalSeconds % 60;
        if (hours > 0) {
            return String.format(java.util.Locale.US, "%d:%02d:%02d", hours, minutes, seconds);
        }
        return String.format(java.util.Locale.US, "%d:%02d", minutes, seconds);
    }
}
