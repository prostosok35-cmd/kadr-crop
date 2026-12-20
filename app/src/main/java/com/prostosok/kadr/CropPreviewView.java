package com.prostosok.kadr;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import androidx.annotation.Nullable;
import androidx.media3.common.Player;
import androidx.media3.ui.PlayerView;

/**
 * Interactive crop stage.
 *
 * <p>The whole video stays visible, scaled to fit the stage. A crop frame with the template
 * aspect ratio sits on top of it; everything outside the frame is dimmed, so the user can see
 * which part of the picture will be kept and which part will be cut. Dragging moves the frame
 * over the video, pinching changes its size. The frame uses the same math as the renderer
 * ({@link CropMath#cropRect}), so the export shows exactly what the frame shows.
 */
public class CropPreviewView extends ViewGroup {

    public interface Listener {
        void onCropChanged(float zoom, float panX, float panY);

        void onInteractionStart();

        /** Called when the user taps the stage without dragging; toggles playback. */
        void onPreviewTapped();
    }

    private static final float INSET_SIDE_DP = 12f;
    /** Room at the top for the hint pill, so it never covers the frame corners. */
    private static final float INSET_TOP_DP = 28f;
    private static final float INSET_BOTTOM_DP = 12f;

    private final PlayerView playerView;
    private final RectF videoRect = new RectF();
    private final RectF cropViewRect = new RectF();
    private final Paint dimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bracketPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private float ratio = 1f;
    private float zoom = 1f;
    private float panX = 0f;
    private float panY = 0f;
    private int sourceWidth;
    private int sourceHeight;
    private boolean hasClip;
    private boolean gestureTouch;
    private boolean playerFailed;

    private float lastX;
    private float lastY;
    private boolean pinching;
    private float pinchStartSpan;
    private float pinchStartZoom;
    @Nullable
    private Listener listener;
    @Nullable
    private Player player;

    public CropPreviewView(Context context) {
        this(context, null);
    }

    public CropPreviewView(Context context, AttributeSet attrs) {
        super(context, attrs);
        setWillNotDraw(false);
        float density = getResources().getDisplayMetrics().density;

        View player = LayoutInflater.from(context).inflate(R.layout.view_player, this, false);
        addView(player);
        playerView = (PlayerView) player;
        playerView.setClickable(false);
        playerView.setFocusable(false);
        playerView.setBackgroundColor(Color.BLACK);

        dimPaint.setColor(Color.argb(150, 11, 12, 15));

        gridPaint.setStyle(Paint.Style.STROKE);
        gridPaint.setColor(Color.argb(54, 255, 255, 255));
        gridPaint.setStrokeWidth(1f * density);

        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setColor(Color.argb(200, 255, 255, 255));
        borderPaint.setStrokeWidth(1.2f * density);

        shadowPaint.setStyle(Paint.Style.STROKE);
        shadowPaint.setColor(Color.argb(95, 0, 0, 0));
        shadowPaint.setStrokeCap(Paint.Cap.ROUND);
        shadowPaint.setStrokeJoin(Paint.Join.ROUND);

        bracketPaint.setStyle(Paint.Style.STROKE);
        bracketPaint.setColor(context.getColor(R.color.accent));
        bracketPaint.setStrokeCap(Paint.Cap.ROUND);
        bracketPaint.setStrokeJoin(Paint.Join.ROUND);
    }

    public void setListener(@Nullable Listener listener) {
        this.listener = listener;
    }

    public void setPlayer(@Nullable Player player) {
        this.player = player;
        clearError();
        playerView.setPlayer(player);
    }

    public void setTemplateRatio(float ratio) {
        if (Math.abs(this.ratio - ratio) > 0.0001f) {
            this.ratio = ratio;
            requestLayout();
            updateCropViewRect();
            invalidate();
        }
    }

    public void setClip(@Nullable VideoItem item) {
        if (item == null) {
            hasClip = false;
            sourceWidth = 0;
            sourceHeight = 0;
            zoom = 1f;
            panX = 0f;
            panY = 0f;
            playerFailed = false;
        } else {
            boolean sizeChanged = item.width != sourceWidth || item.height != sourceHeight;
            hasClip = true;
            sourceWidth = item.width;
            sourceHeight = item.height;
            zoom = CropMath.clamp(item.zoom, CropMath.MIN_ZOOM, CropMath.MAX_ZOOM);
            panX = CropMath.clamp(item.panX, -1f, 1f);
            panY = CropMath.clamp(item.panY, -1f, 1f);
            if (sizeChanged) {
                requestLayout();
            }
        }
        playerView.setUseController(false);
        pinching = false;
        updateCropViewRect();
        invalidate();
    }

    public void setCropParams(float zoom, float panX, float panY) {
        this.zoom = CropMath.clamp(zoom, CropMath.MIN_ZOOM, CropMath.MAX_ZOOM);
        this.panX = CropMath.clamp(panX, -1f, 1f);
        this.panY = CropMath.clamp(panY, -1f, 1f);
        updateCropViewRect();
        invalidate();
    }

    public void setGestureEnabled(boolean enabled) {
        gestureTouch = enabled;
        if (!enabled) {
            pinching = false;
        }
    }

    /** Replaces the video with a plain message when decoding fails. */
    public void showError() {
        if (!hasClip || playerFailed) {
            return;
        }
        playerFailed = true;
        playerView.setPlayer(null);
        invalidate();
    }

    private void clearError() {
        if (!playerFailed) {
            return;
        }
        playerFailed = false;
        playerView.setPlayer(player);
        invalidate();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec);
        int height = MeasureSpec.getSize(heightMeasureSpec);
        if (width <= 0 || height <= 0) {
            setMeasuredDimension(width, height);
            return;
        }

        float density = getResources().getDisplayMetrics().density;
        float insetSide = INSET_SIDE_DP * density;
        float insetTop = INSET_TOP_DP * density;
        float insetBottom = INSET_BOTTOM_DP * density;
        float availableWidth = Math.max(1f, width - 2f * insetSide);
        float availableHeight = Math.max(1f, height - insetTop - insetBottom);

        float videoWidth;
        float videoHeight;
        if (hasClip && sourceWidth > 0 && sourceHeight > 0) {
            float sourceRatio = (float) sourceWidth / sourceHeight;
            if (availableWidth / availableHeight > sourceRatio) {
                videoHeight = availableHeight;
                videoWidth = videoHeight * sourceRatio;
            } else {
                videoWidth = availableWidth;
                videoHeight = videoWidth / sourceRatio;
            }
        } else {
            videoWidth = availableWidth;
            videoHeight = availableHeight;
        }
        float left = (width - videoWidth) / 2f;
        float top = insetTop + (availableHeight - videoHeight) / 2f;
        videoRect.set(left, top, left + videoWidth, top + videoHeight);

        playerView.measure(
                MeasureSpec.makeMeasureSpec(Math.max(1, Math.round(videoWidth)), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(Math.max(1, Math.round(videoHeight)), MeasureSpec.EXACTLY));
        setMeasuredDimension(width, height);
        updateCropViewRect();
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int left = Math.round(videoRect.left);
        int top = Math.round(videoRect.top);
        int right = Math.round(videoRect.right);
        int bottom = Math.round(videoRect.bottom);
        playerView.layout(left, top, right, bottom);
        updateCropViewRect();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        updateCropViewRect();
    }

    /** Places the crop frame on screen for the current zoom and pan. */
    private void updateCropViewRect() {
        if (!hasClip || sourceWidth <= 0 || sourceHeight <= 0
                || videoRect.width() <= 1f || videoRect.height() <= 1f) {
            cropViewRect.set(videoRect);
            return;
        }
        CropMath.CropRect crop = CropMath.cropRect(
                sourceWidth, sourceHeight, ratio, zoom, panX, panY);
        float vw = videoRect.width();
        float vh = videoRect.height();
        float l = videoRect.left + (crop.left + 1f) * 0.5f * vw;
        float r = videoRect.left + (crop.right + 1f) * 0.5f * vw;
        float top = videoRect.top + (1f - crop.top) * 0.5f * vh;
        float bottom = videoRect.top + (1f - crop.bottom) * 0.5f * vh;
        cropViewRect.set(l, top, r, bottom);
    }
