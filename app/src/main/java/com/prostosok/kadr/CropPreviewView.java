package com.prostosok.kadr;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import androidx.annotation.Nullable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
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

        /** Called when the user taps a suspected watermark box on the preview. */
        void onWatermarkTapped(int index);
    }

    private static final float INSET_SIDE_DP = 12f;
    /** Room at the top for the hint pill, so it never covers the frame corners. */
    private static final float INSET_TOP_DP = 28f;
    private static final float INSET_BOTTOM_DP = 12f;

    private final PlayerView playerView;
    private final ImageView photoView;
    private final RectF videoRect = new RectF();
    private final RectF cropViewRect = new RectF();
    private final Paint dimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bracketPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint markFillWarnPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint markFillOkPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint markStrokeWarnPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint markStrokeOkPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint markTagWarnPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint markTagOkPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint markTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint markShadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private List<WatermarkMark> watermarks = Collections.emptyList();
    private int selectedWatermark = -1;
    private long playbackMs;
    private float touchDownX;
    private float touchDownY;
    private boolean touchMoved;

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

        photoView = new ImageView(context);
        photoView.setScaleType(ImageView.ScaleType.FIT_XY);
        photoView.setVisibility(GONE);
        addView(photoView);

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

        int warning = context.getColor(R.color.warning);
        int accent = context.getColor(R.color.accent);
        markFillWarnPaint.setStyle(Paint.Style.FILL);
        markFillWarnPaint.setColor(Color.argb(42, 255, 180, 84));
        markFillOkPaint.setStyle(Paint.Style.FILL);
        markFillOkPaint.setColor(Color.argb(22, 217, 255, 87));
        markStrokeWarnPaint.setStyle(Paint.Style.STROKE);
        markStrokeWarnPaint.setColor(warning);
        markStrokeOkPaint.setStyle(Paint.Style.STROKE);
        markStrokeOkPaint.setColor(accent);
        markTagWarnPaint.setStyle(Paint.Style.FILL);
        markTagWarnPaint.setColor(warning);
        markTagOkPaint.setStyle(Paint.Style.FILL);
        markTagOkPaint.setColor(accent);
        markTextPaint.setColor(context.getColor(R.color.accent_ink));
        markTextPaint.setTextSize(10f * getResources().getDisplayMetrics().scaledDensity);
        markTextPaint.setFakeBoldText(true);
        markTextPaint.setTextAlign(Paint.Align.LEFT);
        markShadowPaint.setStyle(Paint.Style.STROKE);
        markShadowPaint.setColor(Color.argb(160, 0, 0, 0));
    }

    /** Shares the candidate marks of the current clip with the stage. */
    public void setWatermarks(List<WatermarkMark> marks, int selectedIndex) {
        this.watermarks = marks == null ? Collections.emptyList() : marks;
        this.selectedWatermark = selectedIndex;
        invalidate();
    }

    /** Tells the stage which moment of the clip is on screen, to show time-limited marks. */
    public void setPlaybackMs(long ms) {
        if (playbackMs != ms) {
            playbackMs = ms;
            if (!watermarks.isEmpty()) {
                invalidate();
            }
        }
    }

    public void setListener(@Nullable Listener listener) {
        this.listener = listener;
    }

    public void setPlayer(@Nullable Player player) {
        this.player = player;
        clearError();
        playerView.setPlayer(player);
    }

    /** Shows a still photo on the stage instead of the video; {@code null} returns to video. */
    public void setPhoto(@Nullable Bitmap bitmap) {
        if (bitmap == null) {
            photoView.setImageDrawable(null);
            photoView.setVisibility(GONE);
            playerView.setVisibility(VISIBLE);
        } else {
            photoView.setImageBitmap(bitmap);
            photoView.setVisibility(VISIBLE);
            playerView.setVisibility(INVISIBLE);
        }
        invalidate();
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

        int childW = MeasureSpec.makeMeasureSpec(Math.max(1, Math.round(videoWidth)), MeasureSpec.EXACTLY);
        int childH = MeasureSpec.makeMeasureSpec(Math.max(1, Math.round(videoHeight)), MeasureSpec.EXACTLY);
        playerView.measure(childW, childH);
        photoView.measure(childW, childH);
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
        photoView.layout(left, top, right, bottom);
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

    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        return isEnabled() && hasClip && gestureTouch;
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        if (!isEnabled() || !hasClip || !gestureTouch) {
            return false;
        }
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                lastX = ev.getX();
                lastY = ev.getY();
                touchDownX = lastX;
                touchDownY = lastY;
                touchMoved = false;
                pinching = false;
                if (listener != null) {
                    listener.onInteractionStart();
                }
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                return true;

            case MotionEvent.ACTION_POINTER_DOWN:
                if (ev.getPointerCount() >= 2) {
                    pinching = true;
                    touchMoved = true;
                    pinchStartSpan = Math.max(1f, span(ev));
                    pinchStartZoom = zoom;
                    if (listener != null) {
                        listener.onInteractionStart();
                    }
                }
                return true;

            case MotionEvent.ACTION_MOVE:
                if (ev.getPointerCount() >= 2) {
                    if (!pinching) {
                        pinching = true;
                        pinchStartSpan = Math.max(1f, span(ev));
                        pinchStartZoom = zoom;
                    }
                    float currentSpan = span(ev);
                    float nextZoom = CropMath.clamp(pinchStartZoom * currentSpan / pinchStartSpan,
                            CropMath.MIN_ZOOM, CropMath.MAX_ZOOM);
                    if (Math.abs(nextZoom - zoom) > 0.0005f) {
                        applyZoomKeepingCenter(nextZoom);
                        updateCropViewRect();
                        invalidate();
                        notifyCropChanged();
                    }
                } else {
                    pinching = false;
                    float x = ev.getX();
                    float y = ev.getY();
                    if (Math.hypot(x - touchDownX, y - touchDownY) > 7f * getResources().getDisplayMetrics().density) {
                        touchMoved = true;
                    }
                    panByDrag(x - lastX, y - lastY);
                    lastX = x;
                    lastY = y;
                }
                return true;

            case MotionEvent.ACTION_POINTER_UP:
                pinching = false;
                int keepIndex = ev.getActionIndex() == 0 ? 1 : 0;
                if (ev.getPointerCount() > keepIndex) {
                    lastX = ev.getX(keepIndex);
                    lastY = ev.getY(keepIndex);
                }
                return true;

            case MotionEvent.ACTION_UP:
                if (!pinching && !touchMoved) {
                    int markIndex = hitWatermark(ev.getX(), ev.getY());
                    if (markIndex >= 0) {
                        if (listener != null) {
                            listener.onWatermarkTapped(markIndex);
                        }
                    } else {
                        performClick();
                        if (listener != null) {
                            listener.onPreviewTapped();
                        }
                    }
                }
                pinching = false;
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(false);
                }
                return true;

            case MotionEvent.ACTION_CANCEL:
                pinching = false;
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(false);
                }
                return true;

            default:
                return super.onTouchEvent(ev);
        }
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    private static float span(MotionEvent ev) {
        float dx = ev.getX(0) - ev.getX(1);
        float dy = ev.getY(0) - ev.getY(1);
        return (float) Math.hypot(dx, dy);
    }

    /**
     * Moves the crop frame over the video by the finger offset. The frame keeps its size and
     * never leaves the video, so the export never shows black bars.
     */
    private void panByDrag(float dx, float dy) {
        if (Math.abs(dx) + Math.abs(dy) < 0.01f || videoRect.width() <= 1f) {
            return;
        }
        CropMath.CropRect crop = CropMath.cropRect(
                sourceWidth, sourceHeight, ratio, zoom, panX, panY);
        float frameWidth = (crop.right - crop.left) * 0.5f * videoRect.width();
        float frameHeight = (crop.top - crop.bottom) * 0.5f * videoRect.height();
        float halfRangeX = (videoRect.width() - frameWidth) / 2f;
        float halfRangeY = (videoRect.height() - frameHeight) / 2f;
        float nextPanX = halfRangeX > 0.5f ? CropMath.clamp(panX + dx / halfRangeX, -1f, 1f) : 0f;
        float nextPanY = halfRangeY > 0.5f ? CropMath.clamp(panY + dy / halfRangeY, -1f, 1f) : 0f;
        if (Math.abs(nextPanX - panX) > 0.0001f || Math.abs(nextPanY - panY) > 0.0001f) {
            panX = nextPanX;
            panY = nextPanY;
            updateCropViewRect();
            invalidate();
            notifyCropChanged();
        }
    }

    /** Changes zoom while the middle of the crop frame stays on the same spot of the video. */
    private void applyZoomKeepingCenter(float newZoom) {
        CropMath.CropRect before = CropMath.cropRect(
                sourceWidth, sourceHeight, ratio, zoom, panX, panY);
        float centerNdcX = (before.left + before.right) / 2f;
        float centerNdcY = (before.bottom + before.top) / 2f;
        zoom = CropMath.clamp(newZoom, CropMath.MIN_ZOOM, CropMath.MAX_ZOOM);
        CropMath.CropRect centered = CropMath.cropRect(
                sourceWidth, sourceHeight, ratio, zoom, 0f, 0f);
        float halfWidthNdc = (centered.right - centered.left) / 2f;
        float halfHeightNdc = (centered.top - centered.bottom) / 2f;
        panX = resolvePan(centerNdcX, halfWidthNdc);
        panY = resolvePan(centerNdcY, halfHeightNdc);
    }

    private static float resolvePan(float centerNdc, float halfSizeNdc) {
        float maxOffset = 1f - halfSizeNdc;
        if (maxOffset < 0.0001f) {
            return 0f;
        }
        return CropMath.clamp(centerNdc / maxOffset, -1f, 1f);
    }

    private void notifyCropChanged() {
        if (listener != null) {
            listener.onCropChanged(zoom, panX, panY);
        }
    }

    @Override
    protected void dispatchDraw(Canvas canvas) {
        super.dispatchDraw(canvas);
        if (hasClip && playerFailed) {
            drawError(canvas);
            return;
        }
        if (!hasClip || videoRect.width() <= 1f || cropViewRect.width() <= 1f) {
            return;
        }
        float density = getResources().getDisplayMetrics().density;
        float l = cropViewRect.left;
        float t = cropViewRect.top;
        float r = cropViewRect.right;
        float b = cropViewRect.bottom;
        float w = r - l;
        float h = b - t;

        // Dim everything outside the crop frame, so the kept area pops out.
        float viewW = getWidth();
        float viewH = getHeight();
        canvas.drawRect(0f, 0f, viewW, t, dimPaint);
        canvas.drawRect(0f, b, viewW, viewH, dimPaint);
        canvas.drawRect(0f, t, l, b, dimPaint);
        canvas.drawRect(r, t, viewW, b, dimPaint);

        // Rule-of-thirds guides.
        float gx1 = l + w / 3f;
        float gx2 = l + 2f * w / 3f;
        float gy1 = t + h / 3f;
        float gy2 = t + 2f * h / 3f;
        canvas.drawLine(gx1, t + 1f, gx1, b - 1f, gridPaint);
        canvas.drawLine(gx2, t + 1f, gx2, b - 1f, gridPaint);
        canvas.drawLine(l + 1f, gy1, r - 1f, gy1, gridPaint);
        canvas.drawLine(l + 1f, gy2, r - 1f, gy2, gridPaint);

        // Thin framing line with a soft shadow so it stays visible on bright footage.
        float half = 0.75f * density;
        float bl = l + half;
        float bt = t + half;
        float br = r - half;
        float bb = b - half;
        shadowPaint.setStrokeWidth(4.5f * density);
        canvas.drawRect(bl, bt, br, bb, shadowPaint);
        canvas.drawRect(bl, bt, br, bb, borderPaint);

        // Viewfinder corner brackets.
        float len = 19f * density;
        float inset = 1.2f * density;
        float cl = l + inset;
        float ct = t + inset;
        float cr = r - inset;
        float cb = b - inset;
        float bracketShadow = 5f * density;
        float bracketStroke = 3f * density;
        for (int pass = 0; pass < 2; pass++) {
            Paint p = pass == 0 ? shadowPaint : bracketPaint;
            p.setStrokeWidth(pass == 0 ? bracketShadow : bracketStroke);
            drawBrackets(canvas, cl, ct, cr, cb, len, p);
        }
        drawWatermarks(canvas);
    }

    /**
     * Draws suspected watermark boxes: amber while inside the crop frame, lime when outside.
     * Each box carries the number of its row in the list, so list and preview match at a glance.
     * Tags never pile up: a tag that collides with an earlier one moves below or inside its box.
     */
    private void drawWatermarks(Canvas canvas) {
        if (watermarks.isEmpty() || videoRect.width() <= 1f) {
            return;
        }
        float d = getResources().getDisplayMetrics().density;
        float corner = 4f * d;
        float margin = 2f * d;
        float tagH = 16f * d;
        List<RectF> usedTags = new ArrayList<>();
        for (int i = 0; i < watermarks.size(); i++) {
            WatermarkMark mark = watermarks.get(i);
            if (!mark.enabled || !mark.visibleAt(playbackMs)) {
                continue;
            }
            float l = videoRect.left + mark.left * videoRect.width();
            float t = videoRect.top + mark.top * videoRect.height();
            float r = videoRect.left + mark.right * videoRect.width();
            float b = videoRect.top + mark.bottom * videoRect.height();
            RectF box = new RectF(l, t, r, b);
            boolean inFrame = RectF.intersects(box, cropViewRect);
            boolean selected = i == selectedWatermark;
            Paint fill = inFrame ? markFillWarnPaint : markFillOkPaint;
            Paint stroke = inFrame ? markStrokeWarnPaint : markStrokeOkPaint;
            Paint tag = inFrame ? markTagWarnPaint : markTagOkPaint;
            // Dark outline first, so the box stays visible on bright footage.
            markShadowPaint.setStrokeWidth((selected ? 5.5f : 4.2f) * d);
            canvas.drawRoundRect(box, corner, corner, markShadowPaint);
            canvas.drawRoundRect(box, corner, corner, fill);
            stroke.setStrokeWidth((selected ? 3.2f : 2.2f) * d);
            canvas.drawRoundRect(box, corner, corner, stroke);

            String label = String.valueOf(i + 1);
            float textW = markTextPaint.measureText(label);
            float tagW = Math.max(tagH, textW + 9f * d);
            float tagX = Math.max(videoRect.left + margin,
                    Math.min(l, videoRect.right - tagW - margin));
            float tagY = pickTagY(t, b, tagH, margin, tagX, tagW, usedTags);
            RectF tagRect = new RectF(tagX, tagY, tagX + tagW, tagY + tagH);
            usedTags.add(tagRect);
            canvas.drawRoundRect(tagRect, 4f * d, 4f * d, tag);
            float baseline = tagY + tagH / 2f
                    - (markTextPaint.descent() + markTextPaint.ascent()) / 2f;
            canvas.drawText(label, tagX + (tagW - textW) / 2f, baseline, markTextPaint);
        }
    }

    /** Picks the first free spot for a mark tag: above the box, below it, or inside its top. */
    private float pickTagY(float boxTop, float boxBottom, float tagH, float margin,
                           float tagX, float tagW, List<RectF> usedTags) {
        float minY = videoRect.top + margin;
        float maxY = Math.max(minY, videoRect.bottom - tagH - margin);
        float[] candidates = {boxTop - tagH - margin, boxBottom + margin, boxTop + margin};
        float fallback = clampTo(candidates[0], minY, maxY);
        for (float candidate : candidates) {
            float y = clampTo(candidate, minY, maxY);
            RectF probe = new RectF(tagX - margin, y - margin, tagX + tagW + margin, y + tagH + margin);
            boolean free = true;
            for (RectF used : usedTags) {
                if (RectF.intersects(probe, used)) {
                    free = false;
                    break;
                }
            }
            if (free) {
                return y;
            }
        }
        return fallback;
    }

    private static float clampTo(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    /** Index of the active mark under the finger, or -1. Picks the smallest box. */
    private int hitWatermark(float x, float y) {
        int best = -1;
        float bestArea = Float.MAX_VALUE;
        float slop = 10f * getResources().getDisplayMetrics().density;
        for (int i = 0; i < watermarks.size(); i++) {
            WatermarkMark mark = watermarks.get(i);
            if (!mark.enabled || !mark.visibleAt(playbackMs)) {
                continue;
            }
            float l = videoRect.left + mark.left * videoRect.width() - slop;
            float t = videoRect.top + mark.top * videoRect.height() - slop;
            float r = videoRect.left + mark.right * videoRect.width() + slop;
            float b = videoRect.top + mark.bottom * videoRect.height() + slop;
            if (x >= l && x <= r && y >= t && y <= b) {
                float area = (r - l) * (b - t);
                if (area < bestArea) {
                    bestArea = area;
                    best = i;
                }
            }
        }
        return best;
    }

    private void drawError(Canvas canvas) {
        float density = getResources().getDisplayMetrics().density;
        Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        text.setColor(Color.argb(230, 255, 255, 255));
        text.setTextSize(13f * density);
        text.setTextAlign(Paint.Align.CENTER);
        canvas.drawText("Не удалось открыть видео", getWidth() / 2f, getHeight() / 2f, text);
        text.setTextSize(11f * density);
        text.setColor(Color.argb(170, 255, 255, 255));
        canvas.drawText("Выберите другой ролик", getWidth() / 2f, getHeight() / 2f + 18f * density, text);
    }

    private static void drawBrackets(Canvas canvas, float l, float t, float r, float b, float len, Paint paint) {
        canvas.drawLine(l, t + len, l, t, paint);
        canvas.drawLine(l, t, l + len, t, paint);
        canvas.drawLine(r - len, t, r, t, paint);
        canvas.drawLine(r, t, r, t + len, paint);
        canvas.drawLine(r, b - len, r, b, paint);
        canvas.drawLine(r, b, r - len, b, paint);
        canvas.drawLine(l + len, b, l, b, paint);
        canvas.drawLine(l, b, l, b - len, paint);
    }
}
