package com.marcotribuzio.junction.scanner;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;

/** Same drawings as components/ui/icons.js in the app, on a 24 dp grid. */
class ScannerIcon extends Drawable {

    enum Kind { CLOSE, TORCH, NFC }

    private final Path path = new Path();
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;

    ScannerIcon(Kind kind, float density) {
        this.density = density;
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStrokeWidth(kind == Kind.NFC ? 1.8f : 2f);
        switch (kind) {
            case CLOSE:
                line(6, 6, 18, 18);
                line(18, 6, 6, 18);
                break;
            case TORCH:
                line(13, 2, 4, 14, 11, 14, 10, 22, 19, 10, 12, 10);
                path.close();
                break;
            case NFC:
                wave(6f, 8.3f, 15.7f, 2.1f);
                wave(9.5f, 6.2f, 17.8f, 3.3f);
                wave(13f, 4.1f, 19.9f, 4.2f);
                wave(16.5f, 2f, 22f, 5.1f);
                break;
        }
    }

    private void line(float... p) {
        path.moveTo(p[0], p[1]);
        for (int i = 2; i < p.length; i += 2) path.lineTo(p[i], p[i + 1]);
    }

    private void wave(float x, float top, float bottom, float bulge) {
        path.moveTo(x, top);
        path.quadTo(x + bulge, 12, x, bottom);
    }

    void setColor(int color) {
        paint.setColor(color);
        invalidateSelf();
    }

    @Override
    public void draw(Canvas canvas) {
        canvas.save();
        canvas.translate(getBounds().left, getBounds().top);
        canvas.scale(density, density);
        canvas.drawPath(path, paint);
        canvas.restore();
    }

    @Override public int getIntrinsicWidth()  { return Math.round(24 * density); }
    @Override public int getIntrinsicHeight() { return Math.round(24 * density); }
    @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
    @Override public void setColorFilter(ColorFilter filter) { paint.setColorFilter(filter); }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
