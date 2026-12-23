package com.prostosok.kadr;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.media.MediaMetadataRetriever;
import androidx.annotation.Nullable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Decodes a few small frames of a clip and hands them to {@link WatermarkDetector}. All work is
 * local: the video is never uploaded anywhere.
 */
public final class WatermarkScanner {

    /** Longest side of the analysis frame in pixels. Small enough to scan in a couple of seconds. */
    private static final int ANALYSIS_MAX_SIDE = 256;
    private static final int ANALYSIS_MAX_WIDTH = 192;
    private static final int ANALYSIS_MAX_HEIGHT = 144;

    private WatermarkScanner() {
    }

    /**
     * Scans the clip for overlay candidates. Blocking call: run it on a background thread.
     *
     * @return candidate marks, never {@code null}; an empty list when nothing was found or the
     *         clip could not be decoded
     */
    public static List<WatermarkMark> scan(Context context, VideoItem item) {
        if (item == null || item.uri == null || item.durationMs <= 0 || item.width <= 0
                || item.height <= 0) {
            return Collections.emptyList();
        }
        // About two samples per second (10..24), so the time ranges of a mark are short.
        int samples = Math.max(10, Math.min(24, (int) Math.round(item.durationMs / 500.0)));
        float scale = Math.min(ANALYSIS_MAX_WIDTH / (float) item.width,
                ANALYSIS_MAX_HEIGHT / (float) item.height);
        int w = Math.max(48, Math.round(item.width * scale));
        int h = Math.max(48, Math.round(item.height * scale));

        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        List<int[]> frames = new ArrayList<>(samples);
        long[] times = new long[samples];
        int used = 0;
        try {
            retriever.setDataSource(context, item.uri);
            for (int i = 0; i < samples; i++) {
                double ratio = 0.02 + 0.96 * i / Math.max(1, samples - 1);
                long timeMs = Math.round(item.durationMs * ratio);
                timeMs = Math.max(0L, Math.min(item.durationMs - 1L, timeMs));
                Bitmap frame = null;
                try {
                    // OPTION_CLOSEST gives the real frame near the time, not the nearest
                    // keyframe, so neighbouring samples differ and the motion test works.
                    frame = retriever.getScaledFrameAtTime(
                            timeMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST,
                            ANALYSIS_MAX_SIDE, ANALYSIS_MAX_SIDE);
                } catch (Exception ignored) {
                    // Fall back to a keyframe below.
                }
                if (frame == null) {
                    try {
                        frame = retriever.getScaledFrameAtTime(
                                timeMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                                ANALYSIS_MAX_SIDE, ANALYSIS_MAX_SIDE);
                    } catch (Exception ignored) {
                        // Try the next sample.
                    }
                }
                if (frame == null) {
                    continue;
                }
                int[] luma = toLuma(frame, item.rotation, w, h);
                frame.recycle();
                if (luma != null) {
                    times[used] = timeMs;
                    used++;
                    frames.add(luma);
                }
            }
        } catch (Exception ignored) {
            // Fall through with whatever frames were decoded.
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
                // Nothing else to release.
            }
        }
        if (frames.size() < 3) {
            return Collections.emptyList();
        }
        long[] usedTimes = new long[frames.size()];
        System.arraycopy(times, 0, usedTimes, 0, frames.size());
        return WatermarkDetector.detect(frames, w, h, usedTimes, item.durationMs);
    }

    /**
     * Scans a single photo for overlay candidates. Blocking call: run it on a background thread.
     *
     * @return candidate marks, never {@code null}; an empty list when nothing was found
     */
    public static List<WatermarkMark> scanPhoto(Bitmap source) {
        if (source == null || source.getWidth() <= 0 || source.getHeight() <= 0) {
            return Collections.emptyList();
        }
        float scale = Math.min(ANALYSIS_MAX_WIDTH / (float) source.getWidth(),
                ANALYSIS_MAX_HEIGHT / (float) source.getHeight());
        int w = Math.max(48, Math.round(source.getWidth() * scale));
        int h = Math.max(48, Math.round(source.getHeight() * scale));
        int[] luma = toLuma(source, 0, w, h);
        if (luma == null) {
            return Collections.emptyList();
        }
        return WatermarkDetector.detectImage(luma, w, h);
    }

    /** Rotates the frame to display orientation, scales it to w×h and returns its luma plane. */
    @Nullable
    private static int[] toLuma(Bitmap source, int rotation, int w, int h) {
        Bitmap oriented = source;
        if (rotation == 90 || rotation == 270) {
            Matrix matrix = new Matrix();
            matrix.postRotate(rotation);
            oriented = Bitmap.createBitmap(source, 0, 0,
                    source.getWidth(), source.getHeight(), matrix, true);
        }
        Bitmap scaled = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(scaled);
        Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        canvas.drawBitmap(oriented, null, new Rect(0, 0, w, h), paint);
        if (oriented != source && !oriented.isRecycled()) {
            oriented.recycle();
        }
        int[] pixels = new int[w * h];
        scaled.getPixels(pixels, 0, w, 0, 0, w, h);
        scaled.recycle();
        int[] luma = new int[w * h];
        for (int i = 0; i < pixels.length; i++) {
            int pixel = pixels[i];
            int r = (pixel >> 16) & 0xFF;
            int g = (pixel >> 8) & 0xFF;
            int b = pixel & 0xFF;
            luma[i] = (r * 77 + g * 150 + b * 29) >> 8;
        }
        return luma;
    }
}
