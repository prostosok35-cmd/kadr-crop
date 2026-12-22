package com.prostosok.kadr;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.View;

/** Small illustration for the empty queue: framed clips stacked like a storyboard. */
public class EmptyFrameView extends View {

    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint accentPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint inkPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint cornerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final Path playPath = new Path();
    private LinearGradient accentGradient;

    public EmptyFrameView(Context context) {
        this(context, null);
    }

    public EmptyFrameView(Context context, AttributeSet attrs) {
        super(context, attrs);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeWidth(dp(1.2f));
        cornerPaint.setStyle(Paint.Style.STROKE);
        cornerPaint.setStrokeWidth(dp(2.6f));
        cornerPaint.setStrokeCap(Paint.Cap.ROUND);
        cornerPaint.setStrokeJoin(Paint.Join.ROUND);
        cornerPaint.setColor(getContext().getColor(R.color.accent_ink));
        inkPaint.setColor(getContext().getColor(R.color.accent_ink));
        accentPaint.setStyle(Paint.Style.FILL);
    }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        float cx = w / 2f;
        float cy = h / 2f;
        float half = dp(27);
        accentGradient = new LinearGradient(
                cx - half, cy - half, cx + half, cy + half,
                0xFFE7FF7C, 0xFFC4F13B, Shader.TileMode.CLAMP);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f;

        // Back cards, slightly rotated.
        fillPaint.setColor(0xFF1A222D);
        strokePaint.setColor(0xFF334153);
        canvas.save();
        canvas.rotate(-9f, cx, cy);
        rect.set(cx - dp(30), cy - dp(34), cx + dp(30), cy + dp(34));
        canvas.drawRoundRect(rect, dp(12), dp(12), fillPaint);
        canvas.drawRoundRect(rect, dp(12), dp(12), strokePaint);
        canvas.restore();

        fillPaint.setColor(0xFF202A37);
        strokePaint.setColor(0xFF3C4A5E);
        canvas.save();
        canvas.rotate(7f, cx, cy);
        rect.set(cx - dp(28), cy - dp(32), cx + dp(28), cy + dp(32));
        canvas.drawRoundRect(rect, dp(12), dp(12), fillPaint);
        canvas.drawRoundRect(rect, dp(12), dp(12), strokePaint);
        canvas.restore();

        // Front lime tile.
        float frontHalf = dp(27);
        rect.set(cx - frontHalf, cy - frontHalf, cx + frontHalf, cy + frontHalf);
        accentPaint.setShader(accentGradient);
        canvas.drawRoundRect(rect, dp(15), dp(15), accentPaint);

        // Crop brackets inside the tile.
        float inset = dp(12);
        float len = dp(9);
        float l = rect.left + inset;
        float t = rect.top + inset;
        float r = rect.right - inset;
        float b = rect.bottom - inset;
        canvas.drawPath(corner(l, t + len, l, t, l + len, t), cornerPaint);
        canvas.drawPath(corner(r - len, t, r, t, r, t + len), cornerPaint);
        canvas.drawPath(corner(r, b - len, r, b, r - len, b), cornerPaint);
        canvas.drawPath(corner(l + len, b, l, b, l, b - len), cornerPaint);

        // Play mark in the middle.
        playPath.reset();
        playPath.moveTo(cx - dp(5.5f), cy - dp(8));
        playPath.lineTo(cx + dp(8.5f), cy);
        playPath.lineTo(cx - dp(5.5f), cy + dp(8));
        playPath.close();
        canvas.drawPath(playPath, inkPaint);
    }

    private static Path corner(float x1, float y1, float x2, float y2, float x3, float y3) {
        Path p = new Path();
        p.moveTo(x1, y1);
        p.lineTo(x2, y2);
        p.lineTo(x3, y3);
        return p;
    }
}
