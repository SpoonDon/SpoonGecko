package com.spoongecko.browser;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;

/**
 * Sleek glass progress drawable with a subtle leading-edge spark glow.
 * Driven purely by ProgressBar's standard level [0, 10000] so there is zero
 * background animation loop or idle battery cost.
 */
final class GlassProgressDrawable extends Drawable {

    private static final int MAX_LEVEL = 10000;

    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final Paint sparkPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final Paint corePaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final RectF trackRect = new RectF();
    private final RectF fillRect = new RectF();
    private final Matrix fillMatrix = new Matrix();
    private final Matrix sparkMatrix = new Matrix();

    private LinearGradient fillShader;
    private RadialGradient sparkShader;
    private float cachedSparkRadius = -1f;
    private boolean fillShaderDirty = true;
    private int startColor = 0xFF0A84FF;
    private int endColor = 0xFF64B5FF;
    private int glowColor = 0xB89ED4FF;
    private boolean incognito;

    GlassProgressDrawable() {
        this(false);
    }

    GlassProgressDrawable(boolean incognito) {
        trackPaint.setColor(0x1AFFFFFF);
        corePaint.setColor(0xEBFFFFFF);
        setIncognito(incognito);
    }

    void setIncognito(boolean incognito) {
        if (this.incognito == incognito && !fillShaderDirty) return;
        this.incognito = incognito;
        if (incognito) {
            startColor = 0xFF7C3AED;
            endColor = 0xFFC8B6FF;
            glowColor = 0xB8DFD2FF;
        } else {
            startColor = 0xFF0A84FF;
            endColor = 0xFF64B5FF;
            glowColor = 0xB89ED4FF;
        }
        fillShaderDirty = true;
        cachedSparkRadius = -1f;
        sparkShader = null;
        invalidateSelf();
    }

    @Override
    protected boolean onLevelChange(int level) {
        invalidateSelf();
        return true;
    }

    @Override
    public void draw(Canvas canvas) {
        final Rect b = getBounds();
        if (b.isEmpty()) return;

        final float w = b.width();
        final float h = b.height();
        final float radius = h * 0.5f;

        trackRect.set(b.left, b.top, b.right, b.bottom);
        canvas.drawRoundRect(trackRect, radius, radius, trackPaint);

        final int level = Math.max(0, Math.min(MAX_LEVEL, getLevel()));
        if (level <= 0) return;

        final float fraction = level / (float) MAX_LEVEL;
        final float fillW = Math.max(h, w * fraction);
        final float right = Math.min(b.right, b.left + fillW);

        final float actualFillW = Math.max(1f, right - b.left);
        if (fillShader == null || fillShaderDirty) {
            fillShaderDirty = false;
            fillShader = new LinearGradient(
                    0f, 0f, 1f, 0f,
                    new int[]{startColor, endColor},
                    new float[]{0f, 1f},
                    Shader.TileMode.CLAMP);
            fillPaint.setShader(fillShader);
        }
        fillMatrix.setScale(actualFillW, 1f);
        fillMatrix.postTranslate(b.left, 0f);
        fillShader.setLocalMatrix(fillMatrix);

        fillRect.set(b.left, b.top, right, b.bottom);
        canvas.drawRoundRect(fillRect, radius, radius, fillPaint);

        // Soft leading-edge spark while actively progressing (fades out at completion).
        if (level > 120 && level < 9950) {
            final float cy = b.exactCenterY();
            final float sparkRadius = Math.max(h * 3.8f, 10f);
            final float fadeNearEnd = level > 9200 ? (9950 - level) / 750f : 1f;
            final int alpha = Math.max(0, Math.min(255, Math.round(255f * fadeNearEnd)));

            if (sparkShader == null || Math.abs(sparkRadius - cachedSparkRadius) > 0.5f) {
                cachedSparkRadius = sparkRadius;
                sparkShader = new RadialGradient(
                        0f, 0f, sparkRadius,
                        new int[]{withAlpha(glowColor, 255), withAlpha(endColor, 90), 0x00000000},
                        new float[]{0f, 0.45f, 1f},
                        Shader.TileMode.CLAMP);
                sparkPaint.setShader(sparkShader);
            }
            sparkMatrix.setTranslate(right, cy);
            sparkShader.setLocalMatrix(sparkMatrix);
            sparkPaint.setAlpha(alpha);

            canvas.save();
            canvas.clipRect(b.left, b.top - sparkRadius, b.right, b.bottom + sparkRadius);
            canvas.drawCircle(right, cy, sparkRadius, sparkPaint);

            corePaint.setAlpha(Math.round(alpha * 0.9f));
            canvas.drawCircle(right - radius * 0.35f, cy, Math.max(1f, radius * 0.72f), corePaint);
            canvas.restore();
        }
    }

    private static int withAlpha(int color, int alpha) {
        return (Math.max(0, Math.min(255, alpha)) << 24) | (color & 0x00FFFFFF);
    }

    @Override
    public void setAlpha(int alpha) {
        trackPaint.setAlpha(Math.round(0x1A * (alpha / 255f)));
        fillPaint.setAlpha(alpha);
        sparkPaint.setAlpha(alpha);
        corePaint.setAlpha(alpha);
        invalidateSelf();
    }

    @Override
    public void setColorFilter(ColorFilter colorFilter) {
        trackPaint.setColorFilter(colorFilter);
        fillPaint.setColorFilter(colorFilter);
        sparkPaint.setColorFilter(colorFilter);
        corePaint.setColorFilter(colorFilter);
        invalidateSelf();
    }

    @Override
    @SuppressWarnings("deprecation")
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
