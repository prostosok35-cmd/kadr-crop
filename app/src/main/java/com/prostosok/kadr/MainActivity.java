package com.prostosok.kadr;

import android.app.AlertDialog;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Typeface;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.ComponentActivity;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.Nullable;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlayer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Single-screen batch cropping editor.
 *
 * <p>The template (aspect ratio + quality) is global and remembered between launches. Each clip
 * stores its own zoom and pan, so every video can be framed separately, while the template stays
 * the same for the whole batch. Rendering always uses the same template for all clips.
 */
@UnstableApi
public class MainActivity extends ComponentActivity {

    private static final String PREFS = "kadr_prefs";
    private static final String KEY_RATIO = "ratio";
    private static final String KEY_QUALITY = "quality";

    private static final class RatioChip {
        final CropMath.Ratio ratio;
        final View chip;
        final TextView label;
        final RatioGlyphView glyph;

        RatioChip(CropMath.Ratio ratio, View chip, TextView label, RatioGlyphView glyph) {
            this.ratio = ratio;
            this.chip = chip;
            this.label = label;
            this.glyph = glyph;
        }
    }

    private static final class PreparedVideo {
        final VideoItem item;
        final String name;
        final String error;

        private PreparedVideo(VideoItem item, String name, String error) {
            this.item = item;
            this.name = name;
            this.error = error;
        }

        static PreparedVideo success(VideoItem item) {
            return new PreparedVideo(item, item.displayName, null);
        }

        static PreparedVideo failure(String name, String error) {
            return new PreparedVideo(null, name, error);
        }
    }

    private final List<VideoItem> items = new ArrayList<>();
    private final List<Uri> savedUris = new ArrayList<>();
    private final List<String> failedLines = new ArrayList<>();
    private final List<RatioChip> ratioChips = new ArrayList<>();
    private final Map<Integer, TextView> qualityViews = new HashMap<>();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private SharedPreferences prefs;
    private CropMath.Ratio ratio;
    private int shortSide;

    private CropPreviewView previewView;
    private HorizontalScrollView clipsScroll;
    private LinearLayout clipsContainer;
    private LinearLayout ratioContainer;
    private LinearLayout qualityGroup;
    private LinearLayout queueBlock;
    private LinearLayout controlsRow;
    private LinearLayout emptyState;
    private LinearLayout renderOverlay;
    private TextView emptyTitle;
    private TextView emptySubtitle;
    private TextView emptyAddButton;
    private TextView addButton;
    private TextView queueCount;
    private TextView summaryText;
    private TextView renderButton;
    private TextView playButton;
    private TextView resetButton;
    private TextView applyAllButton;
    private TextView zoomBadge;
    private TextView previewHint;
    private TextView renderKicker;
    private TextView renderFile;
    private TextView versionText;
    private ProgressBar emptyProgress;
    private View emptyArt;
    private ProgressRingView renderRing;

    private ExoPlayer player;
    private BatchRenderer renderer;
    private ExecutorService mediaExecutor;
    private ActivityResultLauncher<String[]> pickVideos;

    @Nullable
    private VideoItem selected;
    private boolean rendering;
    private boolean preparing;
    private int preparingTotal;
    private int preparingDone;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        getWindow().setStatusBarContrastEnforced(false);
        getWindow().setNavigationBarContrastEnforced(false);
        setContentView(R.layout.activity_main);

        applyWindowInsets();
        registerBackHandler();

        pickVideos = registerForActivityResult(
                new ActivityResultContracts.OpenMultipleDocuments(), this::onVideosPicked);

        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        ratio = CropMath.ratioByLabel(prefs.getString(KEY_RATIO, "1:1"));
        shortSide = prefs.getInt(KEY_QUALITY, 1080);
        if (!CropMath.isSupportedQuality(shortSide)) {
            shortSide = 1080;
        }

        bindViews();
        showAppVersion();
        WindowInsetsControllerCompat controller = WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        controller.setAppearanceLightStatusBars(false);
        controller.setAppearanceLightNavigationBars(false);

        buildRatioChips();
        setupQualitySelector();
        setupListeners();

        previewView.setTemplateRatio(ratio.value);
        previewView.setListener(new CropPreviewView.Listener() {
            @Override
            public void onCropChanged(float zoom, float panX, float panY) {
                if (selected == null) {
                    return;
                }
                selected.zoom = zoom;
                selected.panX = panX;
                selected.panY = panY;
                updateCropUi();
            }

            @Override
            public void onInteractionStart() {
                if (player != null && player.isPlaying()) {
                    player.pause();
                }
            }
        });

        mediaExecutor = Executors.newSingleThreadExecutor();
        renderer = new BatchRenderer(this, new BatchRenderer.Callback() {
            @Override
            public void onItemStarted(int index, int total, BatchRenderer.Job job) {
                if (!rendering) {
                    return;
                }
                renderRing.reset();
                renderKicker.setText("РЕНДЕР " + (index + 1) + " ИЗ " + total);
                renderFile.setText(job.displayName);
            }

            @Override
            public void onProgress(int index, int total, int percent) {
                if (!rendering) {
                    return;
                }
                renderRing.setProgress(percent / 100f);
            }

            @Override
            public void onItemSaved(int index, int total, BatchRenderer.Job job, Uri savedUri) {
                if (!rendering) {
                    return;
                }
                savedUris.add(savedUri);
            }

            @Override
            public void onItemFailed(int index, int total, BatchRenderer.Job job, String message) {
                if (!rendering) {
                    return;
                }
                failedLines.add(job.displayName + " — " + message);
            }

            @Override
            public void onFinished(int success, int failed) {
                if (!rendering) {
                    return;
                }
                finishRender(success, failed);
            }
        });

        refreshUi();
    }

    private void applyWindowInsets() {
        final View root = findViewById(R.id.root);
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, windowInsets) -> {
            Insets bars = windowInsets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return windowInsets;
        });
        ViewCompat.requestApplyInsets(root);
    }

    private void registerBackHandler() {
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (rendering) {
                    confirmCancelRender();
                } else {
                    finish();
                }
            }
        });
    }

    private void showAppVersion() {
        try {
            String name = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            if (name != null) {
                versionText.setText("v" + name);
            }
        } catch (Exception ignored) {
            // Keep the fallback from the layout.
        }
    }

    private void bindViews() {
        View stagePanel = findViewById(R.id.stagePanel);
        stagePanel.setClipToOutline(true);
        previewView = findViewById(R.id.cropPreview);
        clipsScroll = findViewById(R.id.clipsScroll);
        clipsContainer = findViewById(R.id.clipsContainer);
        ratioContainer = findViewById(R.id.ratioContainer);
        qualityGroup = findViewById(R.id.qualityGroup);
        queueBlock = findViewById(R.id.queueBlock);
        controlsRow = findViewById(R.id.controlsRow);
        emptyState = findViewById(R.id.emptyState);
        renderOverlay = findViewById(R.id.renderOverlay);
        emptyTitle = findViewById(R.id.emptyTitle);
        emptySubtitle = findViewById(R.id.emptySubtitle);
        emptyAddButton = findViewById(R.id.emptyAddButton);
        emptyProgress = findViewById(R.id.emptyProgress);
        emptyArt = findViewById(R.id.emptyArt);
        addButton = findViewById(R.id.addButton);
        queueCount = findViewById(R.id.queueCount);
        summaryText = findViewById(R.id.summaryText);
        renderButton = findViewById(R.id.renderButton);
        playButton = findViewById(R.id.playButton);
        resetButton = findViewById(R.id.resetButton);
        applyAllButton = findViewById(R.id.applyAllButton);
        zoomBadge = findViewById(R.id.zoomBadge);
        previewHint = findViewById(R.id.previewHint);
        renderOverlay = findViewById(R.id.renderOverlay);
        renderKicker = findViewById(R.id.renderKicker);
        renderFile = findViewById(R.id.renderFile);
        versionText = findViewById(R.id.versionText);
        renderRing = findViewById(R.id.renderRing);
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void buildRatioChips() {
        ratioContainer.removeAllViews();
        ratioChips.clear();
        for (CropMath.Ratio option : CropMath.RATIOS) {
            LinearLayout chip = new LinearLayout(this);
            chip.setOrientation(LinearLayout.HORIZONTAL);
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(dp(10), 0, dp(11), 0);
            LinearLayout.LayoutParams chipParams =
                    new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38));
            chipParams.setMarginEnd(dp(8));
            chip.setLayoutParams(chipParams);
            chip.setBackgroundResource(R.drawable.bg_ratio_chip);
            chip.setClickable(true);
            chip.setFocusable(true);

            RatioGlyphView glyph = new RatioGlyphView(this);
            glyph.setRatio(option.value);
            LinearLayout.LayoutParams glyphParams = new LinearLayout.LayoutParams(dp(22), dp(20));
            glyphParams.setMarginEnd(dp(5));
            chip.addView(glyph, glyphParams);

            TextView label = new TextView(this);
            label.setText(option.label);
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            label.setIncludeFontPadding(false);
            label.setTextColor(getColorStateList(R.color.ratio_chip_text));
            chip.addView(label);

            chip.setOnClickListener(v -> {
                if (rendering) {
                    return;
                }
                setRatio(option);
            });
            ratioContainer.addView(chip);
            ratioChips.add(new RatioChip(option, chip, label, glyph));
        }
        updateRatioChips();
    }

    private void setupQualitySelector() {
        qualityViews.put(720, findViewById(R.id.quality720));
        qualityViews.put(1080, findViewById(R.id.quality1080));
        qualityViews.put(1440, findViewById(R.id.quality1440));
        for (Map.Entry<Integer, TextView> entry : qualityViews.entrySet()) {
            entry.getValue().setOnClickListener(v -> {
                if (rendering) {
                    return;
                }
                setQuality(entry.getKey());
            });
        }
        updateQualityChips();
    }

    private void setupListeners() {
        renderButton.setOnClickListener(v -> onPrimaryClicked());
        View.OnClickListener openPicker = v -> openPicker();
        addButton.setOnClickListener(openPicker);
        emptyAddButton.setOnClickListener(openPicker);
        playButton.setOnClickListener(v -> togglePlayback());
        resetButton.setOnClickListener(v -> resetCurrentCrop());
        applyAllButton.setOnClickListener(v -> applyCropToAll());
    }

    private void openPicker() {
        if (rendering || preparing) {
            return;
        }
        pickVideos.launch(new String[] {"video/*"});
    }

    private void setRatio(CropMath.Ratio option) {
        if (option.label.equals(ratio.label)) {
            return;
        }
        ratio = option;
        prefs.edit().putString(KEY_RATIO, ratio.label).apply();
        previewView.setTemplateRatio(ratio.value);
        updateRatioChips();
        refreshUi();
    }

    private void setQuality(int quality) {
        if (quality == shortSide || !CropMath.isSupportedQuality(quality)) {
            return;
        }
        shortSide = quality;
        prefs.edit().putInt(KEY_QUALITY, shortSide).apply();
        updateQualityChips();
        refreshUi();
    }

    private void updateRatioChips() {
        for (RatioChip chip : ratioChips) {
            boolean isSelected = chip.ratio.label.equals(ratio.label);
            chip.chip.setSelected(isSelected);
            chip.label.setSelected(isSelected);
            chip.chip.setEnabled(!rendering);
            chip.chip.setAlpha(rendering ? 0.4f : 1f);
            chip.glyph.setGlyphColor(getColor(isSelected ? R.color.accent_ink : R.color.text_primary));
        }
    }

    private void updateQualityChips() {
        for (Map.Entry<Integer, TextView> entry : qualityViews.entrySet()) {
            TextView view = entry.getValue();
            view.setSelected(entry.getKey() == shortSide);
            view.setEnabled(!rendering);
            view.setAlpha(rendering ? 0.4f : 1f);
        }
        qualityGroup.setAlpha(rendering ? 0.7f : 1f);
    }

    /** Recomputes every enabled/visible state from the current screen state. */
    private void refreshUi() {
        boolean hasItems = !items.isEmpty();
        boolean idle = !rendering;

        queueBlock.setVisibility(hasItems ? View.VISIBLE : View.GONE);
        controlsRow.setVisibility(hasItems && idle ? View.VISIBLE : View.GONE);
        previewHint.setVisibility(hasItems && idle ? View.VISIBLE : View.GONE);
        renderOverlay.setVisibility(rendering ? View.VISIBLE : View.GONE);
        previewView.setVisibility(hasItems && idle ? View.VISIBLE : View.INVISIBLE);

        emptyState.setVisibility(!hasItems && idle ? View.VISIBLE : View.GONE);
        if (!hasItems && idle) {
            if (preparing) {
                showPreparingEmptyState();
            } else {
                showDefaultEmptyState();
            }
        }

        updateRatioChips();
        updateQualityChips();

        queueCount.setText(String.valueOf(items.size()));
        boolean canAdd = !rendering && !preparing;
        addButton.setEnabled(canAdd);
        addButton.setAlpha(canAdd ? 1f : 0.4f);
        emptyAddButton.setEnabled(canAdd);
        emptyAddButton.setAlpha(canAdd ? 1f : 0.4f);

        boolean controlsEnabled = hasItems && idle && selected != null;
        playButton.setEnabled(controlsEnabled);
        resetButton.setEnabled(controlsEnabled);
        applyAllButton.setEnabled(controlsEnabled && items.size() > 1);
        setAlpha(playButton, controlsEnabled ? 1f : 0.4f);
        setAlpha(resetButton, controlsEnabled ? 1f : 0.4f);
        setAlpha(applyAllButton, controlsEnabled && items.size() > 1 ? 1f : 0.4f);
        previewView.setGestureEnabled(controlsEnabled && idle);

        if (rendering) {
            renderButton.setEnabled(true);
            renderButton.setBackgroundResource(R.drawable.bg_danger_button);
            renderButton.setTextColor(getColor(R.color.danger));
            renderButton.setText("Остановить рендер");
            renderButton.setAlpha(1f);
            summaryText.setText("Готовые видео сохраняются в галерею · Movies/Kadr");
        } else if (preparing) {
            renderButton.setEnabled(false);
            renderButton.setBackgroundResource(R.drawable.bg_primary_button);
            renderButton.setTextColor(getColor(R.color.accent_ink));
            renderButton.setText("Подготовка видео…");
            renderButton.setAlpha(0.55f);
            summaryText.setText("Подготовка видео · " + preparingDone + " из " + Math.max(1, preparingTotal));
        } else if (hasItems) {
            int[] output = CropMath.outputSize(ratio.value, shortSide);
            renderButton.setEnabled(true);
            renderButton.setBackgroundResource(R.drawable.bg_primary_button);
            renderButton.setTextColor(getColor(R.color.accent_ink));
            renderButton.setText(items.size() == 1 ? "Рендерить видео" : "Рендерить " + items.size() + " видео");
            renderButton.setAlpha(1f);
            summaryText.setText(items.size() + " видео · " + ratio.label + " · "
                    + output[0] + " × " + output[1]);
        } else {
            renderButton.setEnabled(false);
            renderButton.setBackgroundResource(R.drawable.bg_primary_button);
            renderButton.setTextColor(getColor(R.color.accent_ink));
            renderButton.setText("Рендерить");
            renderButton.setAlpha(0.42f);
            summaryText.setText("Добавьте видео, чтобы начать");
        }
        updateCropUi();
    }

    private static void setAlpha(View view, float alpha) {
        view.setAlpha(alpha);
    }

    private void showDefaultEmptyState() {
        emptyArt.setVisibility(View.VISIBLE);
        emptyTitle.setText("Добавьте видео");
        emptySubtitle.setText("Выберите сразу несколько роликов —\nшаблон применится ко всем");
        emptyProgress.setVisibility(View.GONE);
        emptyAddButton.setVisibility(View.VISIBLE);
        emptyAddButton.setEnabled(!rendering && !preparing);
        emptyAddButton.setAlpha(!rendering && !preparing ? 1f : 0.4f);
    }

    private void showPreparingEmptyState() {
        emptyArt.setVisibility(View.VISIBLE);
        emptyTitle.setText("Готовлю видео…");
        emptySubtitle.setText(preparingDone + " из " + Math.max(1, preparingTotal));
        emptyProgress.setVisibility(View.VISIBLE);
        emptyAddButton.setVisibility(View.GONE);
    }

    private void updateCropUi() {
        if (selected == null) {
            zoomBadge.setText("1.0×");
            return;
        }
        zoomBadge.setText(String.format(Locale.US, "%.1f×", selected.zoom));
    }

    // ---------------------------------------------------------------------------------------------
    // Picking and preparing source videos
    // ---------------------------------------------------------------------------------------------

    private void onVideosPicked(List<Uri> uris) {
        if (uris == null || uris.isEmpty() || rendering || preparing || isFinishing() || isDestroyed()) {
            return;
        }
        HashSet<Uri> alreadyInQueue = new HashSet<>();
        for (VideoItem item : items) {
            alreadyInQueue.add(item.uri);
        }
        HashSet<Uri> seen = new HashSet<>();
        List<Uri> toLoad = new ArrayList<>();
        for (Uri uri : uris) {
            if (uri == null) {
                continue;
            }
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {
                // Some providers do not offer persistable grants; reading still works for this session.
            }
            if (!alreadyInQueue.contains(uri) && seen.add(uri)) {
                toLoad.add(uri);
            }
        }
        if (toLoad.isEmpty()) {
            Toast.makeText(this, "Эти видео уже в очереди", Toast.LENGTH_SHORT).show();
            return;
        }

        preparing = true;
        preparingTotal = toLoad.size();
        preparingDone = 0;
        refreshUi();

        for (final Uri uri : toLoad) {
            mediaExecutor.execute(() -> {
                PreparedVideo prepared = loadVideo(uri);
                mainHandler.post(() -> onVideoPrepared(prepared));
            });
        }
    }

    private void onVideoPrepared(PreparedVideo prepared) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        if (prepared.item != null) {
            items.add(prepared.item);
            boolean first = selected == null;
            if (first) {
                selected = prepared.item;
            }
            rebuildClipCards(true);
            if (first) {
                reloadPreview();
            }
        } else {
            String name = prepared.name != null ? prepared.name : "видео";
            Toast.makeText(this, "Не удалось добавить «" + name + "»: " + prepared.error,
                    Toast.LENGTH_LONG).show();
        }
        preparingDone++;
        if (preparingDone >= preparingTotal) {
            preparing = false;
        }
        refreshUi();
    }

    private PreparedVideo loadVideo(Uri uri) {
        String displayName = null;
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            displayName = queryDisplayName(uri);
            retriever.setDataSource(this, uri);
            String hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO);
            if (!"yes".equalsIgnoreCase(hasVideo)) {
                return PreparedVideo.failure(displayName, "в файле нет видеодорожки");
            }
            int rawWidth = parseInt(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            int rawHeight = parseInt(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            if (rawWidth <= 0 || rawHeight <= 0) {
                return PreparedVideo.failure(displayName, "не удалось определить размер видео");
            }
            int rotation = normalizeRotation(parseInt(
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)));
            boolean swap = rotation == 90 || rotation == 270;
            int displayWidth = swap ? rawHeight : rawWidth;
            int displayHeight = swap ? rawWidth : rawHeight;
            int duration = Math.max(0, parseInt(
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)));

            Bitmap frame = null;
            try {
                frame = retriever.getFrameAtTime();
            } catch (Exception ignored) {
                // Try a key frame near the start below.
            }
            if (frame == null) {
                try {
                    frame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                } catch (Exception ignored) {
                    // Try one second in below.
                }
            }
            if (frame == null) {
                try {
                    frame = retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                } catch (Exception ignored) {
                    // Handled below.
                }
            }
            if (frame == null) {
                return PreparedVideo.failure(displayName, "не удалось прочитать кадр");
            }

            // Some Android versions rotate the extracted frame, some do not. Rotate only when the
            // bitmap is still in landscape while the display orientation is portrait.
            if (swap && frame.getWidth() > frame.getHeight()) {
                Matrix matrix = new Matrix();
                matrix.postRotate(rotation);
                Bitmap rotated = Bitmap.createBitmap(
                        frame, 0, 0, frame.getWidth(), frame.getHeight(), matrix, true);
                if (rotated != frame) {
                    frame.recycle();
                }
                frame = rotated;
            }
            frame = scaleThumbnail(frame, 360);

            String title = stripExtension(displayName);
            VideoItem item = new VideoItem(
                    uri, displayName, title, displayWidth, displayHeight, duration, rotation, frame);
            return PreparedVideo.success(item);
        } catch (Exception e) {
            return PreparedVideo.failure(displayName, "файл повреждён или недоступен");
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
                // Nothing else to release.
            }
        }
    }

    private String queryDisplayName(Uri uri) {
        String fallback = "video.mp4";
        String segment = uri.getLastPathSegment();
        if (segment != null && !segment.isEmpty()) {
            int slash = segment.lastIndexOf('/');
            fallback = slash >= 0 ? segment.substring(slash + 1) : segment;
        }
        ContentResolver resolver = getContentResolver();
        try (Cursor cursor = resolver.query(uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0) {
                    String value = cursor.getString(index);
                    if (value != null && !value.trim().isEmpty()) {
                        return value.trim();
                    }
                }
            }
        } catch (Exception ignored) {
            // Use the fallback derived from the URI.
        }
        return fallback;
    }

    private static int parseInt(@Nullable String value) {
        if (value == null) {
            return 0;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static int normalizeRotation(int rotation) {
        int value = rotation % 360;
        return value < 0 ? value + 360 : value;
    }

    private static String stripExtension(String name) {
        if (name == null || name.trim().isEmpty()) {
            return "video";
        }
        String value = name.trim();
        int dot = value.lastIndexOf('.');
        if (dot > 0) {
            value = value.substring(0, dot);
        }
        return value.isEmpty() ? "video" : value;
    }

    private static Bitmap scaleThumbnail(Bitmap source, int maxSize) {
        int width = source.getWidth();
        int height = source.getHeight();
        int largest = Math.max(width, height);
        if (largest <= maxSize) {
            return source;
        }
        float factor = (float) maxSize / largest;
        int targetWidth = Math.max(1, Math.round(width * factor));
        int targetHeight = Math.max(1, Math.round(height * factor));
        Bitmap scaled = Bitmap.createScaledBitmap(source, targetWidth, targetHeight, true);
        if (scaled != source) {
            source.recycle();
        }
        return scaled;
    }

    // ---------------------------------------------------------------------------------------------
    // Queue and preview
    // ---------------------------------------------------------------------------------------------

    private void rebuildClipCards(boolean scrollToEnd) {
        clipsContainer.removeAllViews();
        for (int i = 0; i < items.size(); i++) {
            final VideoItem item = items.get(i);

            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(6), dp(6), dp(6), dp(7));
            card.setBackgroundResource(R.drawable.bg_clip_card);
            card.setClickable(true);
            card.setFocusable(true);
            card.setSelected(item == selected);
            LinearLayout.LayoutParams cardParams =
                    new LinearLayout.LayoutParams(dp(112), ViewGroup.LayoutParams.WRAP_CONTENT);
            cardParams.setMarginEnd(dp(10));
            card.setLayoutParams(cardParams);

            FrameLayout thumbWrap = new FrameLayout(this);
            ImageView thumb = new ImageView(this);
            thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
            thumb.setBackgroundResource(R.drawable.bg_thumb);
            thumb.setClipToOutline(true);
            thumb.setImageBitmap(item.thumbnail);
            thumbWrap.addView(thumb, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(66)));

            TextView number = new TextView(this);
            number.setText(String.format(Locale.US, "%02d", i + 1));
            number.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
            number.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            number.setIncludeFontPadding(false);
            number.setTextColor(Color.WHITE);
            number.setGravity(Gravity.CENTER);
            number.setBackgroundResource(R.drawable.bg_thumb_badge);
            number.setPadding(dp(5), dp(2), dp(5), dp(2));
            FrameLayout.LayoutParams numberParams =
                    new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            numberParams.gravity = Gravity.TOP | Gravity.START;
            numberParams.setMargins(dp(4), dp(4), 0, 0);
            thumbWrap.addView(number, numberParams);

            TextView remove = new TextView(this);
            remove.setText("×");
            remove.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            remove.setIncludeFontPadding(false);
            remove.setTextColor(Color.WHITE);
            remove.setGravity(Gravity.CENTER);
            remove.setBackgroundResource(R.drawable.bg_remove_button);
            remove.setContentDescription("Убрать видео из очереди");
            FrameLayout.LayoutParams removeParams = new FrameLayout.LayoutParams(dp(24), dp(24));
            removeParams.gravity = Gravity.TOP | Gravity.END;
            removeParams.setMargins(0, dp(4), dp(4), 0);
            remove.setOnClickListener(v -> {
                if (rendering || preparing) {
                    return;
                }
                removeItem(item);
            });
            thumbWrap.addView(remove, removeParams);

            card.addView(thumbWrap, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(66)));

            TextView name = new TextView(this);
            name.setText(item.title);
            name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            name.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            name.setIncludeFontPadding(false);
            name.setTextColor(getColor(R.color.text_primary));
            name.setMaxLines(1);
            name.setEllipsize(android.text.TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams nameParams =
                    new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            nameParams.topMargin = dp(6);
            card.addView(name, nameParams);

            TextView meta = new TextView(this);
            meta.setText(item.durationLabel() + "  ·  " + item.width + "×" + item.height);
            meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
            meta.setIncludeFontPadding(false);
            meta.setTextColor(getColor(R.color.text_secondary));
            meta.setMaxLines(1);
            meta.setEllipsize(android.text.TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams metaParams =
                    new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            metaParams.topMargin = dp(3);
            card.addView(meta, metaParams);

            card.setOnClickListener(v -> {
                if (rendering) {
                    return;
                }
                selectClip(item);
            });
            clipsContainer.addView(card);
        }
        if (scrollToEnd) {
            clipsScroll.post(() -> clipsScroll.fullScroll(View.FOCUS_RIGHT));
        }
    }

    private void selectClip(VideoItem item) {
        if (rendering || item == null) {
            return;
        }
        if (selected == item) {
            return;
        }
        selected = item;
        if (player != null) {
            player.pause();
            player.clearMediaItems();
        }
        reloadPreview();
        updateClipSelection();
        refreshUi();
    }

    private void updateClipSelection() {
        for (int i = 0; i < clipsContainer.getChildCount(); i++) {
            View child = clipsContainer.getChildAt(i);
            child.setSelected(i < items.size() && items.get(i) == selected);
        }
    }

    private void removeItem(VideoItem item) {
        if (rendering || preparing) {
            return;
        }
        int index = items.indexOf(item);
        if (index < 0) {
            return;
        }
        items.remove(index);
        if (selected == item) {
            if (player != null) {
                player.pause();
                player.clearMediaItems();
            }
            selected = items.isEmpty() ? null : items.get(Math.min(index, items.size() - 1));
            if (selected != null) {
                reloadPreview();
            } else {
                releasePlayer();
                previewView.setClip(null);
            }
        }
        rebuildClipCards(false);
        refreshUi();
    }

    private void reloadPreview() {
        if (selected == null) {
            previewView.setClip(null);
            updateCropUi();
            return;
        }
        createPlayer();
        previewView.setClip(selected);
        player.setMediaItem(MediaItem.fromUri(selected.uri));
        player.prepare();
        updateCropUi();
        updatePlayUi(false);
    }

    private void createPlayer() {
        if (player != null) {
            return;
        }
        player = new ExoPlayer.Builder(this).build();
        player.setRepeatMode(Player.REPEAT_MODE_ONE);
        player.addListener(new Player.Listener() {
            @Override
            public void onIsPlayingChanged(boolean isPlaying) {
                updatePlayUi(isPlaying);
            }
        });
        previewView.setPlayer(player);
    }

    private void releasePlayer() {
        if (player != null) {
            previewView.setPlayer(null);
            player.release();
            player = null;
        }
        updatePlayUi(false);
    }

    private void updatePlayUi(boolean playing) {
        if (playButton != null) {
            playButton.setText(playing ? "Ⅱ  Пауза" : "▶  Смотреть");
        }
    }

    private void togglePlayback() {
        if (selected == null || player == null || rendering) {
            return;
        }
        if (player.isPlaying()) {
            player.pause();
        } else {
            player.play();
        }
    }

    private void resetCurrentCrop() {
        if (selected == null || rendering) {
            return;
        }
        selected.zoom = 1f;
        selected.panX = 0f;
        selected.panY = 0f;
        previewView.setCropParams(1f, 0f, 0f);
        updateCropUi();
    }

    private void applyCropToAll() {
        if (selected == null || rendering || items.size() < 2) {
            return;
        }
        for (VideoItem item : items) {
            if (item != selected) {
                item.zoom = selected.zoom;
                item.panX = selected.panX;
                item.panY = selected.panY;
            }
        }
        Toast.makeText(this, "Кадр применён ко всем видео", Toast.LENGTH_SHORT).show();
    }

    // ---------------------------------------------------------------------------------------------
    // Batch rendering
    // ---------------------------------------------------------------------------------------------

    private void onPrimaryClicked() {
        if (rendering) {
            confirmCancelRender();
        } else if (!preparing && !items.isEmpty()) {
            startRender();
        }
    }

    private void startRender() {
        if (rendering || preparing || items.isEmpty()) {
            return;
        }
        releasePlayer();
        rendering = true;
        savedUris.clear();
        failedLines.clear();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        renderRing.reset();
        renderKicker.setText("РЕНДЕР 1 ИЗ " + items.size());
        renderFile.setText(items.get(0).displayName);
        refreshUi();
        renderer.start(items, ratio, shortSide);
    }

    private void confirmCancelRender() {
        if (!rendering) {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Остановить рендер?")
                .setMessage("Уже готовые видео останутся в галерее.")
                .setPositiveButton("Продолжить", null)
                .setNegativeButton("Остановить", (dialog, which) -> stopRender())
                .show();
    }

    private void stopRender() {
        if (!rendering) {
            return;
        }
        rendering = false;
        renderer.cancel();
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (selected != null) {
            reloadPreview();
        }
        refreshUi();
        Toast.makeText(this, "Рендер остановлен", Toast.LENGTH_SHORT).show();
    }

    private void finishRender(int success, int failed) {
        rendering = false;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (selected != null) {
            reloadPreview();
        }
        refreshUi();
        showResultDialog(success, failed);
    }

    private void showResultDialog(int success, int failed) {
        String title;
        StringBuilder message = new StringBuilder();
        if (success > 0) {
            title = failed == 0 ? "Готово!" : "Готово частично";
            message.append(success).append(" видео сохранено в галерею.\nПапка: Movies/Kadr");
            if (failed > 0) {
                message.append("\n\nНе удалось обработать: ").append(failed);
                appendFailedLines(message);
            }
        } else {
            title = "Не получилось";
            message.append("Ни одно видео не удалось обработать.");
            appendFailedLines(message);
        }

        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message.toString())
                .setCancelable(true);
        if (success > 0) {
            builder.setPositiveButton("Открыть видео", (dialog, which) -> openFirstResult());
            builder.setNegativeButton("Закрыть", null);
        } else {
            builder.setPositiveButton("Понятно", null);
        }
        builder.show();
    }

    private void appendFailedLines(StringBuilder message) {
        if (failedLines.isEmpty()) {
            return;
        }
        message.append("\n");
        int limit = Math.min(4, failedLines.size());
        for (int i = 0; i < limit; i++) {
            if (i > 0) {
                message.append("\n");
            }
            message.append("• ").append(failedLines.get(i));
        }
        if (failedLines.size() > limit) {
            message.append("\n…и ещё ").append(failedLines.size() - limit);
        }
    }

    private void openFirstResult() {
        if (savedUris.isEmpty()) {
            return;
        }
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(savedUris.get(0), "video/mp4");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, "Не нашлось приложения для просмотра видео", Toast.LENGTH_SHORT).show();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------------------------------

    @Override
    protected void onStop() {
        if (!rendering && player != null && player.isPlaying()) {
            player.pause();
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (renderer != null) {
            renderer.release();
        }
        if (mediaExecutor != null) {
            mediaExecutor.shutdownNow();
        }
        releasePlayer();
        mainHandler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
