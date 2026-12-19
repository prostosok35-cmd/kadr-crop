package com.prostosok.kadr;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

/** A miniature outline that shows the proportions of an aspect-ratio preset. */
public class RatioGlyphView extends View {

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private float ratio = 1f;

    public RatioGlyphView(Context context) {
        this(context, null);
    }

    public RatioGlyphView(Context context, AttributeSet attrs) {
        super(context, attrs);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1.7f * getResources().getDisplayMetrics().density);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setColor(context.getColor(R.color.text_primary));
    }

    public void setRatio(float ratio) {
        this.ratio = ratio;
        invalidate();
    }

    public void setGlyphColor(int color) {
        if (paint.getColor() != color) {
            paint.setColor(color);
            invalidate();
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float density = getResources().getDisplayMetrics().density;
        float maxWidth = 16f * density;
        float maxHeight = 13f * density;
        float width;
        float height;
        if (ratio >= 1f) {
            width = maxWidth;
            height = maxWidth / ratio;
        } else {
            height = maxHeight;
            width = maxHeight * ratio;
        }
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f;
        rect.set(cx - width / 2f, cy - height / 2f, cx + width / 2f, cy + height / 2f);
        canvas.drawRoundRect(rect, 2.2f * density, 2.2f * density, paint);
    }
}
