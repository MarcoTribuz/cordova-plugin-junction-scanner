package com.marcotribuzio.junction.scanner;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;
import android.view.animation.OvershootInterpolator;
import android.view.animation.PathInterpolator;

/**
 * Four white corners and a moving line: same drawing as ScanFinder.vue on the app's Home.
 */
public class ScannerFinderView extends View {

    static final int SIDE_DP = 250;
    static final int SHADOW = Color.argb(190, 0, 0, 0);

    private final float density = getResources().getDisplayMetrics().density;
    private final float side = SIDE_DP * density;
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path corners = new Path();
    private final RectF line = new RectF();
    private boolean hasLine = true;
    private float linePosition = 0.12f;
    private ValueAnimator sweep;

    public ScannerFinderView(Context context) {
        super(context);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(4 * density);
        stroke.setColor(Color.WHITE);
        fill.setColor(Color.WHITE);
        // Keeps the white lines visible over a white product.
        stroke.setShadowLayer(5 * density, 0, 0, SHADOW);
        fill.setShadowLayer(5 * density, 0, 0, SHADOW);
        float near = 2 * density, far = side - near;
        addCorner(near, near, 1, 1);
        addCorner(far, near, -1, 1);
        addCorner(far, far, -1, -1);
        addCorner(near, far, 1, -1);
    }

    void setHasLine(boolean value) {
        hasLine = value;
        invalidate();
    }

    private void addCorner(float x, float y, int dx, int dy) {
        float length = 44 * density, radius = 18 * density;
        corners.moveTo(x, y + dy * length);
        corners.lineTo(x, y + dy * radius);
        corners.quadTo(x, y, x + dx * radius, y);
        corners.lineTo(x + dx * length, y);
    }

    /** With animations switched off in the system settings the line stays still. */
    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (!hasLine || !ValueAnimator.areAnimatorsEnabled()) return;
        sweep = ValueAnimator.ofFloat(0.12f, 0.87f);
        sweep.setDuration(1500);
        sweep.setRepeatMode(ValueAnimator.REVERSE);
        sweep.setRepeatCount(ValueAnimator.INFINITE);
        sweep.setInterpolator(new PathInterpolator(0.45f, 0f, 0.55f, 1f));
        sweep.addUpdateListener(a -> {
            linePosition = (float) a.getAnimatedValue();
            invalidate();
        });
        sweep.start();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (sweep != null) sweep.cancel();
    }

    /** Closes the corners on the code, given in the coordinates of the parent view. */
    void closeOn(RectF code) {
        if (sweep != null) sweep.cancel();
        setHasLine(false);
        float scale = (Math.max(code.width(), code.height()) + 32 * density) / side;
        scale = Math.min(Math.max(scale, 0.35f), 1.4f);
        float x = code.centerX() - (getLeft() + side / 2), y = code.centerY() - (getTop() + side / 2);
        animate().translationX(x).translationY(y).scaleX(scale).scaleY(scale)
                .setDuration(320).setInterpolator(new OvershootInterpolator(1.2f)).start();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        canvas.drawPath(corners, stroke);
        if (!hasLine) return;
        float y = side * linePosition;
        line.set(10 * density, y, side - 10 * density, y + 3 * density);
        canvas.drawRoundRect(line, 1.5f * density, 1.5f * density, fill);
    }
}
