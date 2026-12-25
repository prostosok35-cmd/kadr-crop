package com.prostosok.kadr;

import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.Matrix;
import android.graphics.Typeface;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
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
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlayer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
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
    private static final String KEY_CUSTOM_SIZE = "custom_size";
    /** One frame per second, capped so a long video does not blow up memory. */
    private static final int TRIM_STRIP_MAX_FRAMES = 24;
    private static final int TRIM_STRIP_FRAME_WIDTH = 96;
    private static final int TRIM_STRIP_FRAME_HEIGHT = 54;
    /** Longest side of a photo loaded for the scanner; bigger photos are scaled down in memory. */
    private static final int PHOTO_MAX_SIDE = 2048;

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

    private static final class PreparedPhoto {
        final VideoItem item;
        final Bitmap bitmap;
        final String name;
        final String error;

        private PreparedPhoto(VideoItem item, Bitmap bitmap, String name, String error) {
            this.item = item;
            this.bitmap = bitmap;
            this.name = name;
            this.error = error;
        }

        static PreparedPhoto success(VideoItem item, Bitmap bitmap) {
            return new PreparedPhoto(item, bitmap, item.displayName, null);
        }

        static PreparedPhoto failure(String name, String error) {
            return new PreparedPhoto(null, null, name, error);
        }
    }

    private final List<VideoItem> items = new ArrayList<>();
    private final List<Uri> savedUris = new ArrayList<>();
    private final List<String> failedLines = new ArrayList<>();
    private final List<RatioChip> ratioChips = new ArrayList<>();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private SharedPreferences prefs;
    private CropMath.Ratio ratio;
    private int customWidth = 1080;
    private int customHeight = 1080;

    private CropPreviewView previewView;
    private HorizontalScrollView clipsScroll;
    private LinearLayout clipsContainer;
    private LinearLayout ratioContainer;
    private LinearLayout queueBlock;
    private LinearLayout controlsRow;
    private LinearLayout emptyState;
    private LinearLayout renderOverlay;
    private TextView emptyTitle;
    private TextView emptySubtitle;
    private TextView emptyAddButton;
    private TextView emptyPhotoButton;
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
    private VideoTrimSlider trimSlider;
    private TextView trimInfo;
    private EditText sizeInput;
    private ProgressBar emptyProgress;
    private View emptyArt;
    private ProgressRingView renderRing;

    private ExoPlayer player;
    private BatchRenderer renderer;
    private ExecutorService mediaExecutor;
    private ActivityResultLauncher<String[]> pickVideos;
    private ActivityResultLauncher<String> pickPhoto;

    @Nullable
    private VideoItem selected;
    private boolean rendering;
    private boolean preparing;
    private boolean activityStarted;
    private int preparingTotal;
    private int preparingDone;
    private int pendingResultSuccess = -1;
    private int pendingResultFailed;
    private int trimStripGeneration;
    private VideoScrubber scrubber;
    private boolean resumeAfterScrub;
    /** Latest position the finger asks for while dragging the scrubber. */
    private long scrubTargetMs = -1L;
    /** True between a scrub seek and the moment the player is ready to show its frame. */
    private boolean scrubSeekInFlight;
    private boolean scrubDragging;
    private static final long SCRUB_POLL_MS = 30L;

    private TextView scanButton;
    private TextView photoButton;
    private LinearLayout tabBar;
    private TextView tabCropButton;
    private TextView tabMarksButton;
    private TextView tabQueueButton;
    private View framePanel;
    private View marksPanel;
    private TextView updateButton;
    /** 0 — кадр, 1 — знаки, 2 — очередь. Only one panel is shown at a time. */
    private int activeTab;
    private UpdateChecker updateChecker;
    private static final String KEY_UPDATE_PROMPTED = "update_prompted_version";
    private View sizeRow;
    private View timeRow;
    private View trimSliderBox;
    private TextView trimHint;
    /** Photo opened for scanning only; not part of the video render queue. */
    @Nullable
    private Bitmap photoBitmap;
    @Nullable
    private VideoItem photoItem;
    @Nullable
    private VideoItem videoBeforePhoto;
    private ScrollView watermarkScroll;
    private LinearLayout watermarkList;
    /** At most this many mark rows are visible before the list starts to scroll. */
    private static final int MARK_LIST_MAX_ROWS = 3;
    private static final int MARK_ROW_HEIGHT_DP = 38;
    private static final int MARK_ROW_GAP_DP = 5;
    private TextView applyMarksButton;
    private TextView watermarkHint;
    private ExecutorService scanExecutor;
    private int scanGeneration;
    private boolean watermarkScanning;
    private int selectedWatermark = -1;
    @Nullable
    private VideoItem scanningItem;
    @Nullable
    private VideoItem pendingScanItem;
    private String watermarkUiSignature = "";

    /**
     * Shows frames under the finger while the scrubber is dragged. One seek is in flight at a
     * time: a new seek starts only after the player has shown the previous frame, so the decoder
     * never cancels a frame halfway and the preview keeps moving instead of freezing.
     */
    private final Runnable scrubFrameTicker = new Runnable() {
        @Override
        public void run() {
            if (player == null || selected == null || !scrubDragging) {
                return;
            }
            if (scrubSeekInFlight) {
                if (player.getPlaybackState() != Player.STATE_READY) {
                    mainHandler.postDelayed(this, SCRUB_POLL_MS);
                    return;
                }
                scrubSeekInFlight = false;
            }
            if (scrubTargetMs >= 0L) {
                long target = Math.max(0L, Math.min(scrubTargetMs, selected.durationMs));
                scrubTargetMs = -1L;
                scrubSeekInFlight = true;
                player.seekTo(target);
                mainHandler.postDelayed(this, SCRUB_POLL_MS);
            }
        }
    };

    /** Follows playback and draws the playhead on the scrubber; loops inside the trim window. */
    private final Runnable playheadTicker = new Runnable() {
        @Override
        public void run() {
            syncScrubberFromPlayer();
            if (player != null && player.isPlaying()) {
                mainHandler.postDelayed(this, 60L);
            }
        }
    };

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
        pickPhoto = registerForActivityResult(
                new ActivityResultContracts.GetContent(), this::onPhotoPicked);

        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        int[] savedSize = CropMath.parseCustomSize(prefs.getString(KEY_CUSTOM_SIZE, null));
        if (savedSize != null) {
            customWidth = savedSize[0];
            customHeight = savedSize[1];
        } else {
            // Upgrade from v1.0.1: turn the saved ratio + quality preset into an exact size.
            CropMath.Ratio legacy = CropMath.ratioByLabel(prefs.getString(KEY_RATIO, null));
            int legacyShort = prefs.getInt("quality", 1080);
            if (legacyShort < CropMath.MIN_SIDE || legacyShort > CropMath.MAX_SIDE) {
                legacyShort = 1080;
            }
            if (legacy.value >= 1f) {
                customHeight = legacyShort;
                customWidth = Math.round(legacyShort * legacy.value);
            } else {
                customWidth = legacyShort;
                customHeight = Math.round(legacyShort / legacy.value);
            }
            int[] normalized = CropMath.outputSizeExact(customWidth, customHeight);
            customWidth = normalized[0];
            customHeight = normalized[1];
        }
        ratio = ratioForSize(customWidth, customHeight);

        bindViews();
        showAppVersion();
        WindowInsetsControllerCompat controller = WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        controller.setAppearanceLightStatusBars(false);
        controller.setAppearanceLightNavigationBars(false);

        buildRatioChips();
        setupTemplateControls();
        setupListeners();
        setupTabs();
        updateChecker = new UpdateChecker(this);
        updateButton.setOnClickListener(v -> showUpdateDialog());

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

            @Override
            public void onPreviewTapped() {
                togglePlayback();
            }

            @Override
            public void onWatermarkTapped(int index) {
                selectWatermark(index);
            }
        });

        mediaExecutor = Executors.newSingleThreadExecutor();
        scanExecutor = Executors.newSingleThreadExecutor();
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
                } else if (selected != null && selected.isPhoto) {
                    closePhotoMode();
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
        queueBlock = findViewById(R.id.queueBlock);
        controlsRow = findViewById(R.id.controlsRow);
        emptyState = findViewById(R.id.emptyState);
        renderOverlay = findViewById(R.id.renderOverlay);
        emptyTitle = findViewById(R.id.emptyTitle);
        emptySubtitle = findViewById(R.id.emptySubtitle);
        emptyAddButton = findViewById(R.id.emptyAddButton);
        emptyPhotoButton = findViewById(R.id.emptyPhotoButton);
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
        renderKicker = findViewById(R.id.renderKicker);
        renderFile = findViewById(R.id.renderFile);
        versionText = findViewById(R.id.versionText);
        renderRing = findViewById(R.id.renderRing);
        scanButton = findViewById(R.id.scanButton);
        photoButton = findViewById(R.id.photoButton);
        sizeRow = findViewById(R.id.sizeRow);
        timeRow = findViewById(R.id.timeRow);
        trimSliderBox = findViewById(R.id.trimSliderBox);
        trimHint = findViewById(R.id.trimHint);
        watermarkScroll = findViewById(R.id.watermarkScroll);
        watermarkList = findViewById(R.id.watermarkList);
        applyMarksButton = findViewById(R.id.applyMarksButton);
        watermarkHint = findViewById(R.id.watermarkHint);
        tabBar = findViewById(R.id.tabBar);
        tabCropButton = findViewById(R.id.tabCrop);
        tabMarksButton = findViewById(R.id.tabMarks);
        tabQueueButton = findViewById(R.id.tabQueue);
        framePanel = findViewById(R.id.framePanel);
        marksPanel = findViewById(R.id.marksPanel);
        updateButton = findViewById(R.id.updateButton);
    }

    /** Connects the tab strip; each tab shows one panel and keeps the preview tall. */
    private void setupTabs() {
        tabCropButton.setOnClickListener(v -> setActiveTab(0));
        tabMarksButton.setOnClickListener(v -> setActiveTab(1));
        tabQueueButton.setOnClickListener(v -> setActiveTab(2));
        updateTabUi();
    }

    private void setActiveTab(int tab) {
        if (activeTab == tab) {
            return;
        }
        activeTab = tab;
        updateTabUi();
        refreshUi();
    }

    private void updateTabUi() {
        if (tabCropButton == null) {
            return;
        }
        tabCropButton.setSelected(activeTab == 0);
        tabMarksButton.setSelected(activeTab == 1);
        tabQueueButton.setSelected(activeTab == 2);
        int markCount = 0;
        if (selected != null) {
            for (WatermarkMark mark : selected.watermarks) {
                if (mark.enabled) {
                    markCount++;
                }
            }
        }
        tabMarksButton.setText(markCount > 0 ? "Знаки · " + markCount : "Знаки");
        tabQueueButton.setText(items.isEmpty() ? "Очередь" : "Очередь · " + items.size());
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

    private void setupListeners() {
        renderButton.setOnClickListener(v -> onPrimaryClicked());
        View.OnClickListener openPicker = v -> openPicker();
        addButton.setOnClickListener(openPicker);
        emptyAddButton.setOnClickListener(openPicker);
        emptyPhotoButton.setOnClickListener(v -> onPhotoButtonClicked());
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
        int shortSide = Math.min(customWidth, customHeight);
        if (option.value >= 1f) {
            customHeight = shortSide;
            customWidth = Math.round(shortSide * option.value);
        } else {
            customWidth = shortSide;
            customHeight = Math.round(shortSide / option.value);
        }
        int[] normalized = CropMath.outputSizeExact(customWidth, customHeight);
        customWidth = normalized[0];
        customHeight = normalized[1];
        ratio = option;
        prefs.edit().putString(KEY_RATIO, ratio.label)
                .putString(KEY_CUSTOM_SIZE, customWidth + "x" + customHeight).apply();
        sizeInput.setText(customWidth + "x" + customHeight);
        previewView.setTemplateRatio(ratio.value);
        resetCropForNewRatio();
        updateRatioChips();
        refreshUi();
    }

    /**
     * A new template shape starts from the centre at 1x. Keeping an old pan would leave the
     * frame pushed to an edge of the video.
     */
    private void resetCropForNewRatio() {
        if (selected != null) {
            selected.zoom = 1f;
            selected.panX = 0f;
            selected.panY = 0f;
        }
        previewView.setCropParams(1f, 0f, 0f);
        updateCropUi();
    }

    /** The closest preset chip for a size, or an unnamed ratio when nothing matches. */
    private static CropMath.Ratio ratioForSize(int width, int height) {
        float value = (float) width / height;
        for (CropMath.Ratio preset : CropMath.RATIOS) {
            if (Math.abs(preset.value - value) < 0.002f) {
                return preset;
            }
        }
        return new CropMath.Ratio(width + "x" + height, value);
    }

    private void setupTemplateControls() {
        sizeInput = findViewById(R.id.sizeInput);
        trimSlider = findViewById(R.id.trimSlider);
        trimInfo = findViewById(R.id.trimInfo);
        scrubber = findViewById(R.id.scrubber);

        sizeInput.setText(customWidth + "x" + customHeight);
        sizeInput.setOnFocusChangeListener((v, hasFocus) -> {
            if (!hasFocus) {
                applySizeInput();
            }
        });
        sizeInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                sizeInput.clearFocus();
                applySizeInput();
                return true;
            }
            return false;
        });

        trimSlider.setListener(new VideoTrimSlider.Listener() {
            @Override
            public void onRangeChanged(long startMs, long endMs) {
                if (selected == null) {
                    return;
                }
                selected.trimStartMs = startMs;
                selected.trimEndMs = endMs;
                updateTrimInfo();
            }

            @Override
            public void onScrubStarted() {
                if (player != null && player.isPlaying()) {
                    player.pause();
                }
            }

            @Override
            public void onRangeCommitted(long startMs, long endMs) {
                if (selected == null) {
                    return;
                }
                selected.trimStartMs = startMs;
                selected.trimEndMs = endMs;
                long[] window = selected.effectiveTrim();
                if (player != null) {
                    // Restart the preview at the left handle of the new window.
                    player.seekTo(window[0]);
                }
                if (scrubber != null) {
                    scrubber.setPosition(window[0]);
                }
                previewView.setPlaybackMs(window[0]);
                refreshUi();
            }
        });
        scanButton.setOnClickListener(v -> onScanButtonClicked());
        photoButton.setOnClickListener(v -> onPhotoButtonClicked());
        applyMarksButton.setOnClickListener(v -> applyWatermarkExclusion());
        scrubber.setListener(new VideoScrubber.Listener() {
            @Override
            public void onScrubStarted() {
                resumeAfterScrub = player != null && player.isPlaying();
                mainHandler.removeCallbacks(playheadTicker);
                mainHandler.removeCallbacks(scrubFrameTicker);
                scrubDragging = true;
                scrubTargetMs = -1L;
                scrubSeekInFlight = false;
                if (player != null && player.isPlaying()) {
                    player.pause();
                }
            }

            @Override
            public void onScrubMoved(long positionMs) {
                previewView.setPlaybackMs(positionMs);
                if (player != null && selected != null) {
                    // The preview is not clipped, so any position in the full video works.
                    scrubTargetMs = positionMs;
                    mainHandler.removeCallbacks(scrubFrameTicker);
                    mainHandler.post(scrubFrameTicker);
                }
            }

            @Override
            public void onScrubEnded(long positionMs) {
                scrubDragging = false;
                scrubTargetMs = -1L;
                scrubSeekInFlight = false;
                mainHandler.removeCallbacks(scrubFrameTicker);
                if (selected == null) {
                    resumeAfterScrub = false;
                    return;
                }
                long[] window = selected.effectiveTrim();
                long target = positionMs;
                if (target >= window[1] || target < window[0]) {
                    target = window[0];
                }
                if (player != null) {
                    player.seekTo(target);
                    if (resumeAfterScrub) {
                        player.play();
                    }
                }
                previewView.setPlaybackMs(target);
                resumeAfterScrub = false;
            }
        });
        updateTrimUi();
        updateWatermarkUi();
    }

    private void applySizeInput() {
        int[] parsed = CropMath.parseCustomSize(sizeInput.getText().toString());
        if (parsed == null) {
            sizeInput.setText(customWidth + "x" + customHeight);
            Toast.makeText(this, "Введите размер как 480x480 — от "
                    + CropMath.MIN_SIDE + " до " + CropMath.MAX_SIDE, Toast.LENGTH_SHORT).show();
            return;
        }
        if (parsed[0] == customWidth && parsed[1] == customHeight) {
            sizeInput.setText(customWidth + "x" + customHeight);
            return;
        }
        customWidth = parsed[0];
        customHeight = parsed[1];
        ratio = ratioForSize(customWidth, customHeight);
        prefs.edit().putString(KEY_CUSTOM_SIZE, customWidth + "x" + customHeight)
                .putString(KEY_RATIO, ratio.label).apply();
        sizeInput.setText(customWidth + "x" + customHeight);
        previewView.setTemplateRatio(ratio.value);
        resetCropForNewRatio();
        updateRatioChips();
        refreshUi();
    }

    /** Pushes the selected clip's duration and trim window into the slider. */
    private void syncTrimSlider() {
        if (trimSlider == null) {
            return;
        }
        if (selected == null || selected.durationMs <= 0) {
            trimSlider.setDuration(0L);
            trimSlider.setStrip(null);
            trimSlider.setGestureEnabled(false);
            trimSlider.invalidate();
            if (scrubber != null) {
                scrubber.setDuration(0L);
                scrubber.setPosition(0L);
                scrubber.setGestureEnabled(false);
            }
            return;
        }
        trimSlider.setDuration(selected.durationMs);
        trimSlider.setGestureEnabled(!rendering);
        if (scrubber != null) {
            scrubber.setDuration(selected.durationMs);
            scrubber.setGestureEnabled(!rendering);
        }
        if (selected.hasTrim()) {
            long[] window = selected.effectiveTrim();
            trimSlider.setRange(window[0], window[1]);
        } else {
            trimSlider.clearSelection();
        }
        loadTrimStrip(selected);
    }

    /**
     * Builds the filmstrip for a clip. Frames are decoded off the main thread, one per second, so
     * the user can pick the cut by looking at pictures instead of typing seconds.
     */
    private void loadTrimStrip(VideoItem item) {
        trimSlider.setStrip(null);
        final long generation = ++trimStripGeneration;
        final long duration = item.durationMs;
        final Uri uri = item.uri;
        final int rotation = item.rotation;
        if (duration <= 0) {
            return;
        }
        if (mediaExecutor == null) {
            return;
        }
        final long stepMs = Math.max(1000L, duration / TRIM_STRIP_MAX_FRAMES);
        final int frameCount = (int) Math.min(TRIM_STRIP_MAX_FRAMES, duration / stepMs + 1);
        mediaExecutor.execute(() -> {
            List<Bitmap> frames = new ArrayList<>(frameCount);
            MediaMetadataRetriever retriever = new MediaMetadataRetriever();
            try {
                retriever.setDataSource(this, uri);
                for (int i = 0; i < frameCount; i++) {
                    long timeUs = Math.min(duration - 1L, i * stepMs) * 1000L;
                    Bitmap frame = null;
                    try {
                        frame = retriever.getScaledFrameAtTime(
                                timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                                TRIM_STRIP_FRAME_WIDTH, TRIM_STRIP_FRAME_HEIGHT);
                    } catch (Exception ignored) {
                        // Leave this slot empty and keep going.
                    }
                    if (frame == null) {
                        continue;
                    }
                    if (rotation == 90 || rotation == 270) {
                        Matrix matrix = new Matrix();
                        matrix.postRotate(rotation);
                        Bitmap rotated = Bitmap.createBitmap(
                                frame, 0, 0, frame.getWidth(), frame.getHeight(), matrix, true);
                        frame.recycle();
                        frame = rotated;
                    }
                    frames.add(frame);
                }
            } finally {
                try {
                    retriever.release();
                } catch (Exception ignored) {
                    // Nothing else to release.
                }
            }
            final List<Bitmap> result = frames;
            mainHandler.post(() -> {
                if (generation == trimStripGeneration && selected == item && trimSlider != null) {
                    trimSlider.setStrip(new FrameStrip(result));
                } else {
                    for (Bitmap frame : result) {
                        frame.recycle();
                    }
                }
            });
        });
    }

    /** Adapter that hands decoded frames to the slider, one per rail position. */
    private static final class FrameStrip implements VideoTrimSlider.Strip {
        private final List<Bitmap> frames;

        FrameStrip(List<Bitmap> frames) {
            this.frames = frames;
        }

        @Override
        public int frameCount() {
            return frames.size();
        }

        @Override
        public Bitmap getFrame(int index) {
            return index >= 0 && index < frames.size() ? frames.get(index) : null;
        }
    }

    private void updateTrimUi() {
        syncTrimSlider();
        updateTrimInfo();
        updateWatermarkUi();
    }

    private void updateTrimInfo() {
        if (trimInfo == null) {
            return;
        }
        if (selected == null || !selected.hasTrim()) {
            trimInfo.setText("Весь ролик");
            return;
        }
        long[] window = selected.effectiveTrim();
        trimInfo.setText(VideoItem.durationLabel(window[1] - window[0])
                + " · " + VideoItem.durationLabel(window[0])
                + "–" + VideoItem.durationLabel(window[1]));
    }

    private void updateRatioChips() {
        for (RatioChip chip : ratioChips) {
            boolean isSelected = Math.abs(chip.ratio.value - ratio.value) < 0.002f;
            chip.chip.setSelected(isSelected);
            chip.label.setSelected(isSelected);
            chip.chip.setEnabled(!rendering);
            chip.chip.setAlpha(rendering ? 0.4f : 1f);
            chip.glyph.setGlyphColor(getColor(isSelected ? R.color.accent_ink : R.color.text_primary));
        }
    }

    /** Recomputes every enabled/visible state from the current screen state. */
    private void refreshUi() {
        boolean hasItems = !items.isEmpty();
        boolean idle = !rendering;

        boolean photoActive = selected != null && selected.isPhoto;
        boolean hasContent = hasItems || photoActive;
        queueBlock.setVisibility(hasItems && idle && activeTab == 2 ? View.VISIBLE : View.GONE);
        controlsRow.setVisibility(hasItems && idle && !photoActive ? View.VISIBLE : View.GONE);
        previewHint.setVisibility(hasContent && idle ? View.VISIBLE : View.GONE);
        previewHint.setText(photoActive
                ? "Рамка знака · щипок — масштаб · тяните — двигать кадр"
                : "Двигайте окно  ·  щипок — масштаб");
        renderOverlay.setVisibility(rendering ? View.VISIBLE : View.GONE);
        previewView.setVisibility(hasContent && idle ? View.VISIBLE : View.INVISIBLE);

        emptyState.setVisibility(!hasContent && idle ? View.VISIBLE : View.GONE);
        if (!hasContent && idle) {
            if (preparing) {
                showPreparingEmptyState();
            } else {
                showDefaultEmptyState();
            }
        }

        updateRatioChips();

        boolean showTabs = hasContent && idle;
        tabBar.setVisibility(showTabs ? View.VISIBLE : View.GONE);
        framePanel.setVisibility(showTabs && activeTab == 0 ? View.VISIBLE : View.GONE);
        marksPanel.setVisibility(showTabs && activeTab == 1 ? View.VISIBLE : View.GONE);
        if (queueBlock.getVisibility() == View.VISIBLE && (!showTabs || activeTab != 2)) {
            queueBlock.setVisibility(View.GONE);
        }
        int timeVisibility = photoActive ? View.GONE : View.VISIBLE;
        if (sizeRow != null) {
            sizeRow.setVisibility(timeVisibility);
        }
        if (timeRow != null) {
            timeRow.setVisibility(timeVisibility);
        }
        if (trimSliderBox != null) {
            trimSliderBox.setVisibility(timeVisibility);
        }
        if (trimHint != null) {
            trimHint.setVisibility(timeVisibility);
        }
        if (scrubber != null) {
            scrubber.setVisibility(timeVisibility);
        }
        if (photoButton != null) {
            boolean photoClickable = !rendering && !preparing;
            photoButton.setText(photoActive ? "✕  Закрыть фото" : "＋  Фото");
            photoButton.setEnabled(photoClickable);
            photoButton.setAlpha(photoClickable ? 1f : 0.4f);
        }
        sizeInput.setEnabled(idle);
        sizeInput.setAlpha(idle ? 1f : 0.4f);
        boolean trimActive = hasItems && idle && selected != null && !photoActive;
        if (trimSlider != null) {
            trimSlider.setGestureEnabled(trimActive);
        }
        if (scrubber != null) {
            scrubber.setGestureEnabled(trimActive);
        }
        updateTrimInfo();
        updateWatermarkUi();

        queueCount.setText(String.valueOf(items.size()));
        updateTabUi();
        boolean canAdd = !rendering && !preparing;
        addButton.setEnabled(canAdd);
        addButton.setAlpha(canAdd ? 1f : 0.4f);
        emptyAddButton.setEnabled(canAdd);
        emptyAddButton.setAlpha(canAdd ? 1f : 0.4f);
        emptyPhotoButton.setEnabled(canAdd);
        emptyPhotoButton.setAlpha(canAdd ? 1f : 0.4f);

        boolean controlsEnabled = hasItems && idle && selected != null && !photoActive;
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
        } else if (photoActive) {
            renderButton.setEnabled(false);
            renderButton.setBackgroundResource(R.drawable.bg_primary_button);
            renderButton.setTextColor(getColor(R.color.accent_ink));
            renderButton.setText("Рендер только для видео");
            renderButton.setAlpha(0.42f);
            summaryText.setText("Фото · проверка водяных знаков");
        } else if (hasItems) {
            renderButton.setEnabled(true);
            renderButton.setBackgroundResource(R.drawable.bg_primary_button);
            renderButton.setTextColor(getColor(R.color.accent_ink));
            renderButton.setText(items.size() == 1 ? "Рендерить видео" : "Рендерить " + items.size() + " видео");
            renderButton.setAlpha(1f);
            String frameInfo = customWidth + " × " + customHeight;
            String trimSummary = "";
            if (selected != null && selected.hasTrim()) {
                long[] window = selected.effectiveTrim();
                if (window[1] > window[0]) {
                    trimSummary = " · кусок " + VideoItem.durationLabel(window[1] - window[0]);
                }
            }
            summaryText.setText(items.size() + " видео · " + frameInfo + trimSummary);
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
        emptyPhotoButton.setVisibility(View.VISIBLE);
        emptyPhotoButton.setEnabled(!rendering && !preparing);
        emptyPhotoButton.setAlpha(!rendering && !preparing ? 1f : 0.4f);
    }

    private void showPreparingEmptyState() {
        emptyArt.setVisibility(View.VISIBLE);
        emptyTitle.setText("Готовлю видео…");
        emptySubtitle.setText(preparingDone + " из " + Math.max(1, preparingTotal));
        emptyProgress.setVisibility(View.VISIBLE);
        emptyAddButton.setVisibility(View.GONE);
        emptyPhotoButton.setVisibility(View.GONE);
    }

    private void updateCropUi() {
        if (selected == null) {
            zoomBadge.setText("1.0×");
            return;
        }
        zoomBadge.setText(String.format(Locale.US, "%.1f×", selected.zoom));
        if (!selected.watermarks.isEmpty()) {
            updateWatermarkUi();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Photo mode for the watermark scanner
    // ---------------------------------------------------------------------------------------------

    private void onPhotoButtonClicked() {
        if (rendering || preparing) {
            return;
        }
        if (selected != null && selected.isPhoto) {
            closePhotoMode();
            return;
        }
        pickPhoto.launch("image/*");
    }

    private void onPhotoPicked(@Nullable Uri uri) {
        if (uri == null || rendering || preparing || isFinishing() || isDestroyed()) {
            return;
        }
        mediaExecutor.execute(() -> {
            PreparedPhoto prepared = loadPhoto(uri);
            mainHandler.post(() -> onPhotoPrepared(prepared));
        });
    }

    /** Decodes one photo to a preview-sized bitmap and builds a photo item for the scanner. */
    private PreparedPhoto loadPhoto(Uri uri) {
        String displayName = null;
        Bitmap bitmap = null;
        try {
            displayName = queryDisplayName(uri);
            ImageDecoder.Source source = ImageDecoder.createSource(getContentResolver(), uri);
            bitmap = ImageDecoder.decodeBitmap(source, (decoder, info, s) -> {
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                int iw = info.getSize().getWidth();
                int ih = info.getSize().getHeight();
                int max = Math.max(iw, ih);
                if (max > PHOTO_MAX_SIDE) {
                    float k = PHOTO_MAX_SIDE / (float) max;
                    decoder.setTargetSize(Math.max(1, Math.round(iw * k)),
                            Math.max(1, Math.round(ih * k)));
                }
            });
            if (bitmap == null || bitmap.getWidth() <= 0 || bitmap.getHeight() <= 0) {
                return PreparedPhoto.failure(displayName, "не удалось открыть картинку");
            }
            int width = bitmap.getWidth();
            int height = bitmap.getHeight();
            float tf = Math.min(1f, 360f / Math.max(width, height));
            Bitmap thumb;
            if (tf >= 1f) {
                thumb = bitmap.copy(Bitmap.Config.ARGB_8888, true);
            } else {
                thumb = Bitmap.createScaledBitmap(bitmap,
                        Math.max(1, Math.round(width * tf)),
                        Math.max(1, Math.round(height * tf)), true);
            }
            String title = stripExtension(displayName);
            VideoItem item = new VideoItem(uri, displayName, title, width, height, 0, 0, thumb);
            item.isPhoto = true;
            return PreparedPhoto.success(item, bitmap);
        } catch (Exception e) {
            if (bitmap != null && !bitmap.isRecycled()) {
                bitmap.recycle();
            }
            return PreparedPhoto.failure(displayName, "файл повреждён или недоступен");
        }
    }

    private void onPhotoPrepared(PreparedPhoto prepared) {
        if (isFinishing() || isDestroyed()) {
            recyclePhoto(prepared);
            return;
        }
        if (rendering || preparing) {
            recyclePhoto(prepared);
            return;
        }
        if (prepared.item == null) {
            String name = prepared.name != null ? prepared.name : "фото";
            Toast.makeText(this, "Не удалось открыть «" + name + "»: " + prepared.error,
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (selected != null && !selected.isPhoto) {
            videoBeforePhoto = selected;
        }
        VideoItem oldPhoto = photoItem;
        if (oldPhoto != null && oldPhoto != prepared.item && oldPhoto.thumbnail != null
                && !oldPhoto.thumbnail.isRecycled()) {
            oldPhoto.thumbnail.recycle();
        }
        photoItem = prepared.item;
        Bitmap oldPhotoBitmap = photoBitmap;
        photoBitmap = prepared.bitmap;
        selected = photoItem;
        selectedWatermark = -1;
        activeTab = 1;
        reloadPreview();
        // The stage now shows the new photo, so the previous bitmap can be freed.
        if (oldPhotoBitmap != null && oldPhotoBitmap != prepared.bitmap
                && !oldPhotoBitmap.isRecycled()) {
            oldPhotoBitmap.recycle();
        }
        updateTrimUi();
        rebuildClipCards(false);
        refreshUi();
    }

    private static void recyclePhoto(PreparedPhoto prepared) {
        if (prepared.bitmap != null && !prepared.bitmap.isRecycled()) {
            prepared.bitmap.recycle();
        }
        if (prepared.item != null && prepared.item.thumbnail != null
                && !prepared.item.thumbnail.isRecycled()) {
            prepared.item.thumbnail.recycle();
        }
    }

    /** Replaces the preview bitmap of the photo; the old one is recycled after the stage drops it. */
    private void setPhotoBitmap(@Nullable Bitmap bitmap) {
        if (photoBitmap != null && photoBitmap != bitmap && !photoBitmap.isRecycled()) {
            photoBitmap.recycle();
        }
        photoBitmap = bitmap;
    }

    private void closePhotoMode() {
        if (selected == null || !selected.isPhoto) {
            return;
        }
        VideoItem restore = videoBeforePhoto;
        videoBeforePhoto = null;
        if (restore == null || !items.contains(restore)) {
            restore = items.isEmpty() ? null : items.get(0);
        }
        selected = restore;
        if (selected == null) {
            releasePlayer();
            previewView.setPhoto(null);
            setPhotoBitmap(null);
            previewView.setClip(null);
            selectedWatermark = -1;
            updateWatermarkUi();
        } else {
            reloadPreview();
        }
        updateTrimUi();
        rebuildClipCards(false);
        refreshUi();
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
            // The queue is not restored between launches, so a temporary read grant from the
            // picker is enough. Persisting grants here would slowly exhaust the system limit.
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
            if (prepared.item != null && prepared.item.thumbnail != null) {
                prepared.item.thumbnail.recycle();
            }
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
                updateTrimUi();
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
        Bitmap frame = null;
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

            frame = loadThumbnail(retriever, 360, 360);
            if (frame == null) {
                return PreparedVideo.failure(displayName, "не удалось прочитать кадр");
            }

            // MediaMetadataRetriever normally applies rotation, but some devices return the raw
            // frame. Rotate only when the bitmap orientation differs from the display orientation.
            boolean frameLandscape = frame.getWidth() > frame.getHeight();
            boolean displayLandscape = displayWidth > displayHeight;
            if (swap && frame.getWidth() != frame.getHeight() && frameLandscape != displayLandscape) {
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
            if (frame != null && !frame.isRecycled()) {
                frame.recycle();
            }
            return PreparedVideo.failure(displayName, "файл повреждён или недоступен");
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
                // Nothing else to release.
            }
        }
    }

    /**
     * Decodes a small thumbnail instead of a full-resolution frame, which keeps memory use low
     * for 4K/8K sources. Falls back to a full frame and scales it if scaled decoding fails.
     */
    private static Bitmap loadThumbnail(MediaMetadataRetriever retriever, int targetWidth, int targetHeight) {
        try {
            Bitmap scaled = retriever.getScaledFrameAtTime(
                    0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, targetWidth, targetHeight);
            if (scaled != null) {
                return scaled;
            }
        } catch (Exception ignored) {
            // Try later key frames below.
        }
        try {
            Bitmap scaled = retriever.getScaledFrameAtTime(
                    1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, targetWidth, targetHeight);
            if (scaled != null) {
                return scaled;
            }
        } catch (Exception ignored) {
            // Fall back to the full-size decoder.
        }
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
                // Return null if no frame can be decoded.
            }
        }
        if (frame != null) {
            frame = scaleThumbnail(frame, 360);
        }
        return frame;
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
        videoBeforePhoto = null;
        if (player != null) {
            player.pause();
            player.clearMediaItems();
        }
        reloadPreview();
        updateClipSelection();
        updateTrimUi();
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
            updateTrimUi();
        }
        rebuildClipCards(false);
        if (item.thumbnail != null && !item.thumbnail.isRecycled()) {
            item.thumbnail.recycle();
        }
        refreshUi();
    }

    private void reloadPreview() {
        if (selected == null) {
            previewView.setPhoto(null);
            setPhotoBitmap(null);
            previewView.setClip(null);
            selectedWatermark = -1;
            updateWatermarkUi();
            updateCropUi();
            return;
        }
        if (selected.isPhoto) {
            releasePlayer();
            previewView.setPhoto(photoBitmap);
            previewView.setClip(selected);
            previewView.setPlaybackMs(0L);
            selectedWatermark = -1;
            updateWatermarkUi();
            if (!selected.watermarksScanned && !rendering) {
                requestWatermarkScan(selected);
            }
            updateCropUi();
            updatePlayUi(false);
            return;
        }
        previewView.setPhoto(null);
        setPhotoBitmap(null);
        createPlayer();
        previewView.setClip(selected);
        player.setMediaItem(buildPreviewMediaItem(selected));
        player.prepare();
        long[] window = selected.effectiveTrim();
        if (scrubber != null) {
            scrubber.setDuration(selected.durationMs);
            scrubber.setPosition(window[0]);
        }
        selectedWatermark = -1;
        previewView.setPlaybackMs(window[0]);
        updateWatermarkUi();
        if (!selected.watermarksScanned && !rendering) {
            requestWatermarkScan(selected);
        }
        updateCropUi();
        updatePlayUi(false);
    }

    /**
     * Preview plays the full file so the scrubber can show any frame. The trim window is enforced
     * while playback runs, so the preview still matches what the render will save.
     */
    private MediaItem buildPreviewMediaItem(VideoItem item) {
        return new MediaItem.Builder().setUri(item.uri).build();
    }

    /** Moves the playhead to the current player position and loops playback inside the trim window. */
    private void syncScrubberFromPlayer() {
        if (scrubber == null || player == null || selected == null || selected.isPhoto) {
            return;
        }
        long[] window = selected.effectiveTrim();
        long pos = player.getCurrentPosition();
        if (player.isPlaying() && (pos >= window[1] - 1L || pos < window[0] - 1L)) {
            player.seekTo(window[0]);
            pos = window[0];
        }
        long shown = Math.max(0L, Math.min(pos, selected.durationMs));
        scrubber.setPosition(shown);
        previewView.setPlaybackMs(shown);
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
                mainHandler.removeCallbacks(playheadTicker);
                if (isPlaying) {
                    mainHandler.post(playheadTicker);
                } else {
                    syncScrubberFromPlayer();
                }
            }

            @Override
            public void onPositionDiscontinuity(Player.PositionInfo oldPosition,
                    Player.PositionInfo newPosition, int reason) {
                syncScrubberFromPlayer();
            }

            @Override
            public void onPlayerError(PlaybackException error) {
                if (rendering || isFinishing() || isDestroyed()) {
                    return;
                }
                previewView.showError();
            }
        });
        previewView.setPlayer(player);
    }

    private void releasePlayer() {
        mainHandler.removeCallbacks(playheadTicker);
        mainHandler.removeCallbacks(scrubFrameTicker);
        scrubDragging = false;
        scrubTargetMs = -1L;
        scrubSeekInFlight = false;
        resumeAfterScrub = false;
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
        if (selected == null || player == null || rendering || selected.isPhoto) {
            return;
        }
        if (player.isPlaying()) {
            player.pause();
        } else {
            long[] window = selected.effectiveTrim();
            long pos = player.getCurrentPosition();
            if (pos < window[0] || pos >= window[1] - 1L) {
                player.seekTo(window[0]);
            }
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
        selected.clearTrim();
        if (player != null) {
            player.seekTo(0L);
        }
        if (scrubber != null) {
            scrubber.setPosition(0L);
        }
        previewView.setPlaybackMs(0L);
        previewView.setCropParams(1f, 0f, 0f);
        updateTrimUi();
        updateCropUi();
        refreshUi();
    }

    // ---------------------------------------------------------------------------------------------
    // Watermark and link scanner
    // ---------------------------------------------------------------------------------------------

    private void onScanButtonClicked() {
        if (selected == null || rendering || preparing) {
            return;
        }
        selected.watermarksScanned = false;
        selected.watermarks.clear();
        selectedWatermark = -1;
        setActiveTab(1);
        requestWatermarkScan(selected);
        updateWatermarkUi();
    }

    /** Runs the scanner on a background thread; one scan at a time, the latest request wins. */
    private void requestWatermarkScan(VideoItem item) {
        if (item == null || rendering || scanExecutor == null) {
            return;
        }
        if (watermarkScanning) {
            if (scanningItem != item) {
                pendingScanItem = item;
            }
            return;
        }
        watermarkScanning = true;
        scanningItem = item;
        final int generation = ++scanGeneration;
        updateWatermarkUi();
        scanExecutor.execute(() -> {
            List<WatermarkMark> found;
            try {
                if (item.isPhoto) {
                    found = WatermarkScanner.scanPhoto(photoBitmap);
                } else {
                    found = WatermarkScanner.scan(this, item);
                }
            } catch (Throwable error) {
                found = new ArrayList<>();
            }
            final List<WatermarkMark> result = found;
            mainHandler.post(() -> {
                if (generation != scanGeneration || isFinishing() || isDestroyed()) {
                    return;
                }
                item.watermarks.clear();
                item.watermarks.addAll(result);
                item.watermarksScanned = true;
                watermarkScanning = false;
                scanningItem = null;
                if (selected == item) {
                    selectedWatermark = -1;
                    updateWatermarkUi();
                }
                VideoItem next = pendingScanItem;
                pendingScanItem = null;
                if (next != null && !next.watermarksScanned && !rendering) {
                    requestWatermarkScan(next);
                }
            });
        });
    }

    private boolean markInsideCrop(WatermarkMark mark) {
        if (selected == null || selected.width <= 0 || selected.height <= 0) {
            return true;
        }
        CropMath.CropRect crop = CropMath.cropRect(
                selected.width, selected.height, ratio.value, selected.zoom, selected.panX, selected.panY);
        float ml = mark.left * 2f - 1f;
        float mr = mark.right * 2f - 1f;
        float mt = 1f - 2f * mark.top;
        float mb = 1f - 2f * mark.bottom;
        return mr > crop.left && ml < crop.right && mt > crop.bottom && mb < crop.top;
    }

    private void selectWatermark(int index) {
        if (selected == null || index < 0 || index >= selected.watermarks.size()) {
            return;
        }
        selectedWatermark = index;
        WatermarkMark mark = selected.watermarks.get(index);
        if (!mark.enabled) {
            updateWatermarkUi();
            return;
        }
        if (selected.isPhoto) {
            updateWatermarkUi();
            return;
        }
        if (player != null && player.isPlaying()) {
            player.pause();
        }
        long target = mark.kind == WatermarkMark.KIND_APPEARING
                ? (mark.startMs + mark.endMs) / 2L : mark.startMs;
        target = Math.max(0L, Math.min(selected.durationMs - 1L, target));
        if (player != null) {
            player.seekTo(target);
        }
        if (scrubber != null) {
            scrubber.setPosition(target);
        }
        previewView.setPlaybackMs(target);
        updateWatermarkUi();
    }

    private void toggleWatermark(int index) {
        if (selected == null || index < 0 || index >= selected.watermarks.size()) {
            return;
        }
        WatermarkMark mark = selected.watermarks.get(index);
        mark.enabled = !mark.enabled;
        if (!mark.enabled && selectedWatermark == index) {
            selectedWatermark = -1;
        }
        updateWatermarkUi();
    }

    private void applyWatermarkExclusion() {
        if (selected == null || rendering) {
            return;
        }
        int enabled = 0;
        for (WatermarkMark mark : selected.watermarks) {
            if (mark.enabled) {
                enabled++;
            }
        }
        if (enabled == 0) {
            Toast.makeText(this, "Все знаки скрыты — исключать нечего", Toast.LENGTH_SHORT).show();
            return;
        }
        if (player != null && player.isPlaying()) {
            player.pause();
        }
        float[] found = CropMath.findCropExcluding(selected.width, selected.height, ratio.value,
                selected.watermarks, 0.025f);
        if (found == null) {
            Toast.makeText(this, "Обрезкой не убрать: знак слишком близко к середине. Поправьте кадр вручную",
                    Toast.LENGTH_LONG).show();
            return;
        }
        selected.zoom = found[0];
        selected.panX = found[1];
        selected.panY = found[2];
        previewView.setCropParams(selected.zoom, selected.panX, selected.panY);
        updateCropUi();
        Toast.makeText(this, "Кадр подобран — знаки вне кадра. Поправьте пальцем, если нужно",
                Toast.LENGTH_SHORT).show();
    }

    /** Refreshes buttons, hint, preview boxes, strip markers and the mark list. */
    private void updateWatermarkUi() {
        if (scanButton == null || watermarkList == null || previewView == null || trimSlider == null) {
            return;
        }
        List<WatermarkMark> marks = selected != null
                ? selected.watermarks : java.util.Collections.<WatermarkMark>emptyList();
        previewView.setWatermarks(marks, selectedWatermark);
        trimSlider.setWatermarks(marks);

        boolean hasSelection = selected != null && !rendering;
        boolean scanningHere = watermarkScanning && scanningItem == selected;
        boolean anyEnabled = false;
        for (WatermarkMark mark : marks) {
            if (mark.enabled) {
                anyEnabled = true;
                break;
            }
        }

        if (!hasSelection) {
            scanButton.setText("○  Найти знаки");
            scanButton.setEnabled(false);
            scanButton.setAlpha(0.4f);
        } else if (scanningHere) {
            scanButton.setText("Ищу…");
            scanButton.setEnabled(false);
            scanButton.setAlpha(0.55f);
        } else if (selected.watermarksScanned || watermarkScanning) {
            scanButton.setText("↻  Повторить");
            scanButton.setEnabled(!watermarkScanning);
            scanButton.setAlpha(watermarkScanning ? 0.4f : 1f);
        } else {
            scanButton.setText("○  Найти знаки");
            scanButton.setEnabled(true);
            scanButton.setAlpha(1f);
        }

        applyMarksButton.setVisibility(hasSelection && anyEnabled ? View.VISIBLE : View.GONE);
        applyMarksButton.setAlpha(hasSelection && idleForMarks() ? 1f : 0.45f);
        applyMarksButton.setEnabled(hasSelection && idleForMarks());

        boolean photo = selected != null && selected.isPhoto;
        if (!hasSelection) {
            watermarkHint.setVisibility(View.GONE);
        } else if (scanningHere) {
            watermarkHint.setVisibility(View.VISIBLE);
            watermarkHint.setText(photo
                    ? "Ищу водяные знаки на фото…"
                    : "Ищу водяные знаки, ссылки и всплывающие плашки по всему кадру…");
        } else if (!selected.watermarksScanned) {
            watermarkHint.setVisibility(watermarkScanning ? View.VISIBLE : View.GONE);
            watermarkHint.setText("Ждёт своей очереди на проверку…");
        } else if (marks.isEmpty()) {
            watermarkHint.setVisibility(View.VISIBLE);
            watermarkHint.setText(photo
                    ? "Похоже, на фото знаков ничего не нашлось."
                    : "Похоже на водяные знаки, ссылки или плашки ничего не нашлось.");
        } else {
            watermarkHint.setVisibility(View.VISIBLE);
            watermarkHint.setText(photo
                    ? "Возможно, это знаки на фото. Номер на картинке — номер строки. Нажмите на строку, чтобы перейти к знаку. Уберите лишние, если это не знак."
                    : "Возможно, это знаки в любом месте кадра. Номер на превью — номер строки. Оранжевый — попадёт в кадр, зелёный — уйдёт при обрезке. Уберите лишние, если это не знак.");
        }

        StringBuilder signature = new StringBuilder();
        signature.append(selected == null ? "-" : System.identityHashCode(selected))
                .append('|').append(selectedWatermark);
        for (WatermarkMark mark : marks) {
            signature.append(mark.enabled ? '1' : '0')
                    .append(markInsideCrop(mark) ? 'i' : 'o')
                    .append(mark.kind);
        }
        if (signature.toString().equals(watermarkUiSignature)) {
            return;
        }
        watermarkUiSignature = signature.toString();
        watermarkList.removeAllViews();
        for (int i = 0; i < marks.size(); i++) {
            watermarkList.addView(buildMarkRow(i, marks.get(i)));
        }
        updateTabUi();
        // Cap the list height so a long list of marks never squeezes the preview stage.
        int shownRows = Math.min(marks.size(), MARK_LIST_MAX_ROWS);
        int listHeight = shownRows * MARK_ROW_HEIGHT_DP
                + Math.max(0, shownRows - 1) * MARK_ROW_GAP_DP;
        ViewGroup.LayoutParams scrollParams = watermarkScroll.getLayoutParams();
        scrollParams.height = marks.isEmpty() ? 0 : dp(listHeight);
        watermarkScroll.setLayoutParams(scrollParams);
        watermarkScroll.setVisibility(marks.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private boolean idleForMarks() {
        return selected != null && !rendering && !preparing;
    }

    private View buildMarkRow(int index, WatermarkMark mark) {
        boolean inside = mark.enabled && markInsideCrop(mark);
        String when;
        if (selected != null && selected.isPhoto) {
            when = "на фото";
        } else if (mark.kind == WatermarkMark.KIND_STATIC) {
            when = "весь ролик";
        } else {
            when = VideoItem.durationLabel(mark.startMs) + "–" + VideoItem.durationLabel(mark.endMs);
        }
        String status = !mark.enabled ? "скрыт" : (inside ? "в кадре" : "вне кадра");

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackgroundResource(R.drawable.bg_mark_row);
        row.setPadding(dp(11), 0, dp(4), 0);
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(MARK_ROW_HEIGHT_DP));
        rowParams.topMargin = index == 0 ? 0 : dp(MARK_ROW_GAP_DP);
        row.setLayoutParams(rowParams);
        row.setSelected(index == selectedWatermark);
        row.setClickable(true);
        row.setFocusable(true);

        TextView title = new TextView(this);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setIncludeFontPadding(false);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        String head = (index + 1) + "  ·  " + when + "  ·  ";
        SpannableStringBuilder line = new SpannableStringBuilder(head).append(status);
        line.setSpan(new ForegroundColorSpan(getColor(mark.enabled
                        ? R.color.text_primary : R.color.text_tertiary)),
                0, head.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        int statusColor = !mark.enabled ? getColor(R.color.text_tertiary)
                : (inside ? getColor(R.color.warning) : getColor(R.color.accent));
        line.setSpan(new ForegroundColorSpan(statusColor),
                head.length(), line.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        title.setText(line);
        row.addView(title, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView action = new TextView(this);
        action.setText(mark.enabled ? "Не знак" : "Вернуть");
        action.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        action.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        action.setIncludeFontPadding(false);
        action.setGravity(Gravity.CENTER);
        action.setPadding(dp(9), dp(7), dp(9), dp(7));
        action.setTextColor(getColor(mark.enabled ? R.color.text_secondary : R.color.accent));
        action.setClickable(true);
        action.setFocusable(true);
        action.setOnClickListener(v -> toggleWatermark(index));
        row.addView(action);

        row.setOnClickListener(v -> selectWatermark(index));
        return row;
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
        scanGeneration++;
        watermarkScanning = false;
        scanningItem = null;
        pendingScanItem = null;
        rendering = true;
        savedUris.clear();
        failedLines.clear();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        renderRing.reset();
        renderKicker.setText("РЕНДЕР 1 ИЗ " + items.size());
        renderFile.setText(items.get(0).displayName);
        refreshUi();
        renderer.start(items, customWidth, customHeight);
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
        if (activityStarted) {
            completeFinishedUi(success, failed);
        } else {
            // The render can finish while the app is in the background. Reload the preview and
            // show the result dialog only when the screen is visible again.
            pendingResultSuccess = success;
            pendingResultFailed = failed;
            refreshUi();
        }
    }

    private void completeFinishedUi(int success, int failed) {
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
        } catch (ActivityNotFoundException | SecurityException e) {
            Toast.makeText(this, "Не нашлось приложения для просмотра видео", Toast.LENGTH_SHORT).show();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // In-app update
    // ---------------------------------------------------------------------------------------------

    @Nullable
    private UpdateChecker.Release availableUpdate;
    private long lastUpdateCheckMs;

    /** Quiet check at launch: shows a small badge and one dialog per version. */
    private void checkForUpdatesSilently() {
        if (updateChecker == null || availableUpdate != null
                || System.currentTimeMillis() - lastUpdateCheckMs < 60L * 60L * 1000L) {
            return;
        }
        lastUpdateCheckMs = System.currentTimeMillis();
        updateChecker.check((release, error) -> {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            if (release == null || !updateChecker.isNewer(release.versionName)) {
                availableUpdate = null;
                updateButton.setVisibility(View.GONE);
                return;
            }
            availableUpdate = release;
            updateButton.setText("⭳  " + release.versionName);
            updateButton.setVisibility(View.VISIBLE);
            String asked = prefs.getString(KEY_UPDATE_PROMPTED, "");
            if (!release.versionName.equals(asked)) {
                prefs.edit().putString(KEY_UPDATE_PROMPTED, release.versionName).apply();
                showUpdateDialog();
            }
        });
    }

    private void showUpdateDialog() {
        if (availableUpdate == null) {
            if (updateChecker == null) {
                return;
            }
            Toast.makeText(this, "Проверяю обновления…", Toast.LENGTH_SHORT).show();
            updateChecker.check((release, error) -> {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                if (release == null || !updateChecker.isNewer(release.versionName)) {
                    availableUpdate = null;
                    updateButton.setVisibility(View.GONE);
                    Toast.makeText(this, error == null
                                    ? "У вас последняя версия"
                                    : "Не удалось проверить: " + error,
                            Toast.LENGTH_LONG).show();
                    return;
                }
                availableUpdate = release;
                updateButton.setText("⭳  " + release.versionName);
                updateButton.setVisibility(View.VISIBLE);
                showUpdateDialog();
            });
            return;
        }
        UpdateChecker.Release release = availableUpdate;
        StringBuilder message = new StringBuilder();
        message.append("Версия ").append(release.versionName)
                .append(" (у вас ").append(updateChecker.currentVersionName()).append(").");
        String notes = release.notes == null ? "" : release.notes.trim();
        if (!notes.isEmpty()) {
            if (notes.length() > 420) {
                notes = notes.substring(0, 420) + "…";
            }
            message.append("\n\n").append(notes);
        }
        message.append("\n\nОбновление скачается в приложение. Система спросит разрешение на установку.");
        new AlertDialog.Builder(this)
                .setTitle("Доступно обновление")
                .setMessage(message.toString())
                .setPositiveButton("Скачать и установить", (dialog, which) -> downloadUpdate())
                .setNegativeButton("Позже", null)
                .show();
    }

    private void downloadUpdate() {
        if (updateChecker == null || availableUpdate == null) {
            return;
        }
        final UpdateChecker.Release release = availableUpdate;
        updateButton.setEnabled(false);
        updateButton.setText("⭳  0%");
        updateChecker.download(release, new UpdateChecker.DownloadCallback() {
            @Override
            public void onProgress(int percent) {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                updateButton.setText("⭳  " + percent + "%");
            }

            @Override
            public void onDone(@Nullable java.io.File apk, @Nullable String error) {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                updateButton.setEnabled(true);
                updateButton.setText("⭳  " + release.versionName);
                if (apk == null) {
                    Toast.makeText(MainActivity.this,
                            "Не удалось скачать обновление: " + error, Toast.LENGTH_LONG).show();
                    return;
                }
                requestInstall(apk);
            }
        });
    }

    private void requestInstall(java.io.File apk) {
        if (!updateChecker.canRequestInstall()) {
            new AlertDialog.Builder(this)
                    .setTitle("Нужно разрешение")
                    .setMessage("Разрешите «Кадру» установку приложений из этого источника, "
                            + "затем нажмите «Обновить» ещё раз.")
                    .setPositiveButton("Открыть настройки",
                            (dialog, which) -> updateChecker.openInstallSettings())
                    .setNegativeButton("Позже", null)
                    .show();
            return;
        }
        if (!updateChecker.install(apk)) {
            Toast.makeText(this, "Не нашлось системного установщика", Toast.LENGTH_LONG).show();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------------------------------

    @Override
    protected void onStart() {
        super.onStart();
        activityStarted = true;
        if (!rendering && !preparing) {
            checkForUpdatesSilently();
        }
        if (pendingResultSuccess >= 0) {
            int success = pendingResultSuccess;
            int failed = pendingResultFailed;
            pendingResultSuccess = -1;
            pendingResultFailed = 0;
            completeFinishedUi(success, failed);
        }
    }

    @Override
    protected void onStop() {
        activityStarted = false;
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
        if (scanExecutor != null) {
            scanExecutor.shutdownNow();
        }
        releasePlayer();
        mainHandler.removeCallbacksAndMessages(null);
        for (VideoItem item : items) {
            if (item.thumbnail != null && !item.thumbnail.isRecycled()) {
                item.thumbnail.recycle();
            }
        }
        items.clear();
        previewView.setPhoto(null);
        setPhotoBitmap(null);
        if (photoItem != null && photoItem.thumbnail != null && !photoItem.thumbnail.isRecycled()) {
            photoItem.thumbnail.recycle();
        }
        super.onDestroy();
    }
}
