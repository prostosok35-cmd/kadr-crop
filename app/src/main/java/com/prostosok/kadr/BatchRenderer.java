package com.prostosok.kadr;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Log;
import androidx.media3.common.Effect;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.effect.Crop;
import androidx.media3.effect.Presentation;
import androidx.media3.transformer.Composition;
import androidx.media3.transformer.EditedMediaItem;
import androidx.media3.transformer.Effects;
import androidx.media3.transformer.ExportException;
import androidx.media3.transformer.ExportResult;
import androidx.media3.transformer.ProgressHolder;
import androidx.media3.transformer.Transformer;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Renders queue items one after another with Media3 Transformer.
 *
 * <p>Each output is first written to the app cache, then copied to MediaStore
 * ({@code Movies/Kadr}) so the user finds the result in the gallery without storage permissions.
 * One failed clip does not stop the rest of the queue.
 */
@UnstableApi
public final class BatchRenderer {

    public interface Callback {
        void onItemStarted(int index, int total, Job job);

        void onProgress(int index, int total, int percent);

        void onItemSaved(int index, int total, Job job, Uri savedUri);

        void onItemFailed(int index, int total, Job job, String message);

        void onFinished(int success, int failed);
    }

    /** Immutable snapshot of one source video and its framing. */
    public static final class Job {
        public final Uri uri;
        public final String displayName;
        public final String title;
        public final int width;
        public final int height;
        public final float zoom;
        public final float panX;
        public final float panY;
        public final long trimStartMs;
        public final long trimEndMs;
        private final long durationMs;

        Job(VideoItem item) {
            this.uri = item.uri;
            this.displayName = item.displayName;
            this.title = item.title;
            this.width = item.width;
            this.height = item.height;
            this.zoom = item.zoom;
            this.panX = item.panX;
            this.panY = item.panY;
            this.trimStartMs = item.trimStartMs;
            this.trimEndMs = item.trimEndMs;
            this.durationMs = item.durationMs;
        }

        long durationMs() {
            return durationMs;
        }
    }

    private static final String TAG = "KadrRenderer";

    private static final class Run {
        final int id;
        final List<Job> jobs;
        final int templateWidth;
        final int templateHeight;

        int index;
        int success;
        int failed;
        int lastProgress = -1;
        boolean running = true;
        boolean awaitingCallback;
        volatile boolean cancelled;

        Transformer transformer;
        String tempPath;

        Run(int id, List<Job> jobs, int templateWidth, int templateHeight) {
            this.id = id;
            this.jobs = jobs;
            this.templateWidth = templateWidth;
            this.templateHeight = templateHeight;
        }
    }

    private final Context context;
    private final Callback callback;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
    private final List<Runnable> pollingRunnables = new ArrayList<>();

    private Run currentRun;
    private int runCounter;

    public BatchRenderer(Context context, Callback callback) {
        this.context = context.getApplicationContext();
        this.callback = callback;
    }

    public void start(List<VideoItem> items, int templateWidth, int templateHeight) {
        final List<Job> jobs = new ArrayList<>(items.size());
        for (VideoItem item : items) {
            jobs.add(new Job(item));
        }
        final int widthSnapshot = templateWidth;
        final int heightSnapshot = templateHeight;
        mainHandler.post(() -> {
            if (currentRun != null && currentRun.running) {
                return;
            }
            Run run = new Run(++runCounter, jobs, widthSnapshot, heightSnapshot);
            currentRun = run;
            next(run);
        });
    }

    private void next(Run run) {
        if (currentRun != run || run.cancelled || !run.running) {
            return;
        }
        if (run.index >= run.jobs.size()) {
            finish(run);
            return;
        }
        final Job job = run.jobs.get(run.index);
        callback.onItemStarted(run.index, run.jobs.size(), job);

        File dir = new File(context.getCacheDir(), "render");
        if (!dir.exists() && !dir.mkdirs()) {
            failItem(run, job, new IOException("Не удалось создать временную папку"));
            return;
        }
        File temp = new File(dir, "kadr_export_" + run.id + "_" + run.index + ".mp4");
        if (temp.exists()) {
            //noinspection ResultOfMethodCallIgnored
            temp.delete();
        }
        run.tempPath = temp.getAbsolutePath();
        run.lastProgress = -1;
        run.awaitingCallback = true;

        try {
            CropMath.CropRect crop = CropMath.cropRect(
                    job.width, job.height, (float) run.templateWidth / run.templateHeight,
                    job.zoom, job.panX, job.panY);
            int[] output = CropMath.outputSizeExact(run.templateWidth, run.templateHeight);

            List<Effect> videoEffects = new ArrayList<>(2);
            videoEffects.add(new Crop(crop.left, crop.right, crop.bottom, crop.top));
            videoEffects.add(Presentation.createForWidthAndHeight(
                    output[0], output[1], Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP));
            Effects effects = new Effects(Collections.emptyList(), videoEffects);

            MediaItem.Builder mediaBuilder = new MediaItem.Builder().setUri(job.uri);
            if (job.trimStartMs > 0 || job.trimEndMs > 0) {
                long[] window = CropMath.trimWindow(job.trimStartMs, job.trimEndMs, job.durationMs());
                if (window[1] > window[0]) {
                    mediaBuilder.setClippingConfiguration(new MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionMs(window[0])
                            .setEndPositionMs(window[1])
                            .build());
                }
            }
            MediaItem mediaItem = mediaBuilder.build();
            EditedMediaItem editedMediaItem =
                    new EditedMediaItem.Builder(mediaItem).setEffects(effects).build();

            Transformer transformer = new Transformer.Builder(context)
                    .setVideoMimeType(MimeTypes.VIDEO_H264)
                    .setAudioMimeType(MimeTypes.AUDIO_AAC)
                    .addListener(new Transformer.Listener() {
                        @Override
                        public void onCompleted(Composition composition, ExportResult exportResult) {
                            mainHandler.post(() -> onExportCompleted(run, job));
                        }

                        @Override
                        public void onError(
                                Composition composition,
                                ExportResult exportResult,
                                ExportException exportException) {
                            mainHandler.post(() -> onExportFailed(run, job, exportException));
                        }
                    })
                    .build();
            run.transformer = transformer;
            transformer.start(editedMediaItem, run.tempPath);
            startProgressPolling(run);
        } catch (Throwable t) {
            Log.e(TAG, "Could not start export for " + job.displayName, t);
            failItem(run, job, t);
        }
    }

    private void startProgressPolling(final Run run) {
        final ProgressHolder holder = new ProgressHolder();
        final Runnable poll = new Runnable() {
            @Override
            public void run() {
                if (currentRun != run || !run.running || run.cancelled || !run.awaitingCallback) {
                    return;
                }
                Transformer transformer = run.transformer;
                if (transformer == null) {
                    return;
                }
                int state = transformer.getProgress(holder);
                if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                    int progress = Math.max(0, Math.min(100, holder.progress));
                    if (progress != run.lastProgress) {
                        run.lastProgress = progress;
                        callback.onProgress(run.index, run.jobs.size(), progress);
                    }
                }
                mainHandler.postDelayed(this, 250L);
            }
        };
        pollingRunnables.add(poll);
        mainHandler.postDelayed(poll, 250L);
    }

    private void stopProgressPolling() {
        for (Runnable runnable : pollingRunnables) {
            mainHandler.removeCallbacks(runnable);
        }
        pollingRunnables.clear();
    }

    private void onExportCompleted(final Run run, final Job job) {
        if (currentRun != run || run.cancelled || !run.awaitingCallback) {
            return;
        }
        run.awaitingCallback = false;
        run.transformer = null;
        stopProgressPolling();
        final String path = run.tempPath;

        ioExecutor.execute(() -> {
            Uri savedUri = null;
            String error = null;
            try {
                savedUri = saveToGallery(run, job, path);
            } catch (Throwable t) {
                Log.e(TAG, "Could not save export for " + job.displayName, t);
                error = t instanceof IOException && t.getMessage() != null
                        ? t.getMessage()
                        : "Не удалось сохранить видео в галерею.";
            }
            final Uri finalUri = savedUri;
            final String finalError = error;
            mainHandler.post(() -> {
                if (currentRun != run || run.cancelled) {
                    return;
                }
                if (path != null) {
                    //noinspection ResultOfMethodCallIgnored
                    new File(path).delete();
                }
                if (finalUri != null) {
                    run.success++;
                    callback.onItemSaved(run.index, run.jobs.size(), job, finalUri);
                } else {
                    run.failed++;
                    callback.onItemFailed(
                            run.index,
                            run.jobs.size(),
                            job,
                            finalError != null ? finalError : "Не удалось сохранить видео в галерею.");
                }
                run.index++;
                next(run);
            });
        });
    }

    private void onExportFailed(final Run run, final Job job, Throwable error) {
        if (currentRun != run || run.cancelled || !run.awaitingCallback) {
            return;
        }
        run.awaitingCallback = false;
        stopProgressPolling();
        Log.e(TAG, "Export failed for " + job.displayName, error);
        Transformer transformer = run.transformer;
        run.transformer = null;
        if (transformer != null) {
            try {
                transformer.cancel();
            } catch (Throwable ignored) {
                // The export has already failed; cancellation is best-effort cleanup.
            }
        }
        cleanupTemp(run);
        run.failed++;
        callback.onItemFailed(run.index, run.jobs.size(), job, userMessage(error));
        run.index++;
        next(run);
    }

    private void failItem(Run run, Job job, Throwable error) {
        if (currentRun != run || run.cancelled) {
            return;
        }
        if (run.awaitingCallback) {
            onExportFailed(run, job, error);
            return;
        }
        stopProgressPolling();
        cleanupTemp(run);
        run.failed++;
        callback.onItemFailed(run.index, run.jobs.size(), job, userMessage(error));
        run.index++;
        next(run);
    }

    private void finish(Run run) {
        if (currentRun != run || !run.running) {
            return;
        }
        stopProgressPolling();
        run.running = false;
        run.awaitingCallback = false;
        callback.onFinished(run.success, run.failed);
    }

    private void cleanupTemp(Run run) {
        if (run.tempPath != null) {
            //noinspection ResultOfMethodCallIgnored
            new File(run.tempPath).delete();
        }
    }

    /** Stops the current export. Already completed videos in the gallery are kept. */
    public void cancel() {
        Run run = currentRun;
        if (run == null || !run.running) {
            return;
        }
        run.cancelled = true;
        run.running = false;
        run.awaitingCallback = false;
        stopProgressPolling();
        Transformer transformer = run.transformer;
        run.transformer = null;
        if (transformer != null) {
            try {
                transformer.cancel();
            } catch (Throwable t) {
                Log.w(TAG, "Transformer cancel failed", t);
            }
        }
        cleanupTemp(run);
    }

    /** Call when the screen is destroyed. */
    public void release() {
        cancel();
        ioExecutor.shutdownNow();
    }

    private Uri saveToGallery(Run run, Job job, String path) throws IOException {
        if (path == null) {
            throw new IOException("Не удалось сохранить видео в галерею.");
        }
        if (run.cancelled) {
            throw new IOException("Рендер остановлен.");
        }
        String base = sanitizeBase(job.title);
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        String fileName = "kadr_" + base + "_" + stamp + ".mp4";

        ContentResolver resolver = context.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.Video.Media.DISPLAY_NAME, fileName);
        values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Kadr");
        values.put(MediaStore.Video.Media.IS_PENDING, 1);

        Uri collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        Uri uri = resolver.insert(collection, values);
        if (uri == null) {
            throw new IOException("Не удалось создать файл в галерее.");
        }

        boolean saved = false;
        try {
            // Close both streams before publishing the file, otherwise some providers may expose
            // an incomplete video in the gallery.
            try (InputStream in = new FileInputStream(path);
                    OutputStream out = resolver.openOutputStream(uri, "w")) {
                if (out == null) {
                    throw new IOException("Не удалось открыть файл в галерее.");
                }
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    if (run.cancelled) {
                        throw new IOException("Рендер остановлен.");
                    }
                    out.write(buffer, 0, read);
                }
                out.flush();
            }
            if (run.cancelled) {
                throw new IOException("Рендер остановлен.");
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Video.Media.IS_PENDING, 0);
            int updated = resolver.update(uri, done, null, null);
            if (updated <= 0) {
                throw new IOException("Не удалось сохранить видео в галерею.");
            }
            if (run.cancelled) {
                throw new IOException("Рендер остановлен.");
            }
            saved = true;
            return uri;
        } finally {
            if (!saved) {
                try {
                    resolver.delete(uri, null, null);
                } catch (Throwable ignored) {
                    // Best-effort cleanup of a pending MediaStore entry.
                }
            }
        }
    }

    static String sanitizeBase(String title) {
        String value = title == null ? "" : title;
        int dot = value.lastIndexOf('.');
        if (dot > 0 && dot > value.length() - 8) {
            value = value.substring(0, dot);
        }
        value = value.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_");
        value = value.trim().replaceAll("\\s+", "_").replaceAll("_+", "_");
        value = value.replaceAll("^_+|_+$", "");
        if (value.isEmpty()) {
            value = "video";
        }
        if (value.length() > 36) {
            value = value.substring(0, 36);
        }
        return value;
    }

    private static String userMessage(Throwable error) {
        if (error instanceof ExportException) {
            int code = ((ExportException) error).errorCode;
            switch (code) {
                case ExportException.ERROR_CODE_IO_FILE_NOT_FOUND:
                case ExportException.ERROR_CODE_IO_NO_PERMISSION:
                    return "Файл больше недоступен. Добавьте видео заново.";
                case ExportException.ERROR_CODE_DECODER_INIT_FAILED:
                case ExportException.ERROR_CODE_DECODING_FAILED:
                case ExportException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED:
                    return "Формат этого видео не поддерживается устройством.";
                case ExportException.ERROR_CODE_ENCODER_INIT_FAILED:
                case ExportException.ERROR_CODE_ENCODING_FAILED:
                case ExportException.ERROR_CODE_ENCODING_FORMAT_UNSUPPORTED:
                    return "Не удалось закодировать видео. Попробуйте качество 720p.";
                case ExportException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED:
                    return "Не удалось обработать кадры. Попробуйте ещё раз.";
                case ExportException.ERROR_CODE_MUXING_FAILED:
                case ExportException.ERROR_CODE_MUXING_TIMEOUT:
                case ExportException.ERROR_CODE_MUXING_APPEND:
                    return "Не удалось записать готовый файл. Проверьте свободное место.";
                default:
                    break;
            }
        }
        if (error instanceof IOException && error.getMessage() != null
                && !(error.getCause() instanceof ExportException)) {
            String message = error.getMessage();
            if (message.startsWith("Не удалось") || message.startsWith("Рендер")) {
                return message;
            }
        }
        return "Не удалось обработать видео. Попробуйте ещё раз или выберите 720p.";
    }
}
