package com.prostosok.kadr;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import androidx.annotation.Nullable;
import androidx.media3.common.Player;
import androidx.media3.ui.PlayerView;

/**
 * Interactive crop stage.
 *
 * <p>A PlayerView with {@code resize_mode="zoom"} is placed inside a clipped container sized to
 * the template aspect ratio. Scaling and translating that view reproduces exactly the crop
 * rectangle that the renderer applies to the full-resolution source.
 */
public class CropPreviewView extends ViewGroup {

    public interface Listener {
        void onCropChanged(float zoom, float panX, float panY);

        void onInteractionStart();
    }

    private final FrameLayout clipContainer;
    private final PlayerView playerView;
    private final RectF frameRect = new RectF();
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

    private float lastX;
    private float lastY;
    private boolean pinching;
    private float pinchStartSpan;
    private float pinchStartZoom;
    @Nullable
    private Listener listener;

    public CropPreviewView(Context context) {
        this(context, null);
    }

    public CropPreviewView(Context context, AttributeSet attrs) {
        super(context, attrs);
        setWillNotDraw(false);
        float density = getResources().getDisplayMetrics().density;

        clipContainer = new FrameLayout(context);
        clipContainer.setClipChildren(true);
        clipContainer.setBackgroundColor(Color.BLACK);
        addView(clipContainer, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        LayoutInflater.from(context).inflate(R.layout.view_player, clipContainer, true);
        playerView = clipContainer.findViewById(R.id.player_view);
        playerView.setClickable(false);
        playerView.setFocusable(false);
        playerView.setPivotX(0f);
        playerView.setPivotY(0f);

        gridPaint.setStyle(Paint.Style.STROKE);
        gridPaint.setColor(Color.argb(54, 255, 255, 255));
        gridPaint.setStrokeWidth(1f * density);

        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setColor(Color.argb(175, 255, 255, 255));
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
        playerView.setPlayer(player);
    }

    public void setTemplateRatio(float ratio) {
        if (Math.abs(this.ratio - ratio) > 0.0001f) {
            this.ratio = ratio;
            requestLayout();
            updateTransform();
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
        } else {
            hasClip = true;
            sourceWidth = item.width;
            sourceHeight = item.height;
            zoom = CropMath.clamp(item.zoom, CropMath.MIN_ZOOM, CropMath.MAX_ZOOM);
            panX = CropMath.clamp(item.panX, -1f, 1f);
            panY = CropMath.clamp(item.panY, -1f, 1f);
        }
        pinching = false;
        updateTransform();
        invalidate();
    }

    public void setCropParams(float zoom, float panX, float panY) {
        this.zoom = CropMath.clamp(zoom, CropMath.MIN_ZOOM, CropMath.MAX_ZOOM);
        this.panX = CropMath.clamp(panX, -1f, 1f);
        this.panY = CropMath.clamp(panY, -1f, 1f);
        updateTransform();
        invalidate();
    }

    public void setGestureEnabled(boolean enabled) {
        gestureTouch = enabled;
        if (!enabled) {
            pinching = false;
        }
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
        float inset = Math.min(12f * density, Math.min(width, height) * 0.07f);
        float availableWidth = Math.max(1f, width - 2f * inset);
        float availableHeight = Math.max(1f, height - 2f * inset);
        float frameWidth;
        float frameHeight;
        if (availableWidth / availableHeight > ratio) {
            frameHeight = availableHeight;
            frameWidth = frameHeight * ratio;
        } else {
            frameWidth = availableWidth;
            frameHeight = frameWidth / ratio;
        }
        float left = (width - frameWidth) / 2f;
        float top = (height - frameHeight) / 2f;
        frameRect.set(left, top, left + frameWidth, top + frameHeight);

        clipContainer.measure(
                MeasureSpec.makeMeasureSpec(Math.max(1, Math.round(frameWidth)), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(Math.max(1, Math.round(frameHeight)), MeasureSpec.EXACTLY));
        setMeasuredDimension(width, height);
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int clipLeft = Math.round(frameRect.left);
        int clipTop = Math.round(frameRect.top);
        int clipRight = Math.round(frameRect.right);
        int clipBottom = Math.round(frameRect.bottom);
        clipContainer.layout(clipLeft, clipTop, clipRight, clipBottom);
        updateTransform();
    }

    private int clippedWidth() {
        return clipContainer.getWidth();
    }

    private int clippedHeight() {
        return clipContainer.getHeight();
    }

    /** Maximum view shift in pixels for the current zoom. */
    private float maxShiftX() {
        int viewWidth = clippedWidth();
        if (!hasClip || viewWidth <= 0 || sourceWidth <= 0 || sourceHeight <= 0) {
            return 0f;
        }
        float coverScale = Math.max((float) viewWidth / sourceWidth, (float) clippedHeight() / sourceHeight);
        float baseCropWidth = Math.min(sourceWidth, sourceHeight * ratio);
        float cropWidth = baseCropWidth / zoom;
        return Math.max(0f, zoom * coverScale * (sourceWidth - cropWidth) / 2f);
    }

    private float maxShiftY() {
        int viewHeight = clippedHeight();
        if (!hasClip || viewHeight <= 0 || sourceWidth <= 0 || sourceHeight <= 0) {
            return 0f;
        }
        float coverScale = Math.max((float) clippedWidth() / sourceWidth, (float) viewHeight / sourceHeight);
        float baseCropWidth = Math.min(sourceWidth, sourceHeight * ratio);
        float baseCropHeight = baseCropWidth / ratio;
        float cropHeight = baseCropHeight / zoom;
        return Math.max(0f, zoom * coverScale * (sourceHeight - cropHeight) / 2f);
    }

    private void updateTransform() {
        int width = playerView.getWidth();
        int height = playerView.getHeight();
        if (width <= 0 || height <= 0) {
            return;
        }
        playerView.setPivotX(width / 2f);
        playerView.setPivotY(height / 2f);
        playerView.setScaleX(zoom);
        playerView.setScaleY(zoom);
        playerView.setTranslationX(-panX * maxShiftX());
        playerView.setTranslationY(-panY * maxShiftY());
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        updateTransform();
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
                        zoom = nextZoom;
                        panX = CropMath.clamp(panX, -1f, 1f);
                        panY = CropMath.clamp(panY, -1f, 1f);
                        updateTransform();
                        invalidate();
                        notifyCropChanged();
                    }
                } else {
                    pinching = false;
                    float x = ev.getX();
                    float y = ev.getY();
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
                if (!pinching && Math.abs(ev.getX() - lastX) < 1f) {
                    performClick();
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

    private void panByDrag(float dx, float dy) {
        if (Math.abs(dx) + Math.abs(dy) < 0.01f) {
            return;
        }
        float limitX = maxShiftX();
        float limitY = maxShiftY();
        float nextPanX = limitX > 0.5f ? CropMath.clamp(panX - dx / limitX, -1f, 1f) : 0f;
        float nextPanY = limitY > 0.5f ? CropMath.clamp(panY - dy / limitY, -1f, 1f) : 0f;
        if (Math.abs(nextPanX - panX) > 0.0001f || Math.abs(nextPanY - panY) > 0.0001f) {
            panX = nextPanX;
            panY = nextPanY;
            updateTransform();
            invalidate();
            notifyCropChanged();
        }
    }

    private void notifyCropChanged() {
        if (listener != null) {
            listener.onCropChanged(zoom, panX, panY);
        }
    }

    @Override
    protected void dispatchDraw(Canvas canvas) {
        super.dispatchDraw(canvas);
        if (!hasClip || frameRect.width() <= 1f || frameRect.height() <= 1f) {
            return;
        }
        float density = getResources().getDisplayMetrics().density;
        float l = frameRect.left;
        float t = frameRect.top;
        float r = frameRect.right;
        float b = frameRect.bottom;
        float w = r - l;
        float h = b - t;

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
