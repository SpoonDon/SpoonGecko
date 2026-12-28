package com.spoongecko.browser;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;

/**
 * Full-bleed dithered dark-glass ambient backdrops matching Settings' smooth
 * symmetrical glow language while giving each primary screen a quiet tonal hint.
 * Scales smoothly to any phone, foldable, or tablet with zero AMOLED banding.
 */
final class AmbientBackdropDrawable extends Drawable {

    private final Paint basePaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final Paint topGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final Paint bottomGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);

    private final int[] baseColors;
    private final int[] topGlowColors;
    private final int[] bottomGlowColors;
    private final float topCenterY;
    private final float bottomCenterY;

    private int cachedW = -1;
    private int cachedH = -1;

    private AmbientBackdropDrawable(int[] baseColors,
                                    int[] topGlowColors,
                                    int[] bottomGlowColors,
                                    float topCenterY,
                                    float bottomCenterY) {
        this.baseColors = baseColors;
        this.topGlowColors = topGlowColors;
        this.bottomGlowColors = bottomGlowColors;
        this.topCenterY = topCenterY;
        this.bottomCenterY = bottomCenterY;
    }

    /** Start page (normal browsing): deep void obsidian with a quiet centered sapphire wash. */
    static AmbientBackdropDrawable startNormal() {
        return new AmbientBackdropDrawable(
                new int[]{0xFF03060D, 0xFF010206, 0xFF000000, 0xFF020409},
                new int[]{0x1C0A84FF, 0x0C0A66C2, 0x04073B75, 0x00000000},
                new int[]{0x0D0A84FF, 0x04073B75, 0x00000000},
                0.26f,
                0.88f);
    }

    /** Start page (incognito): velvet obsidian with a calm amethyst atmospheric glow. */
    static AmbientBackdropDrawable startIncognito() {
        return new AmbientBackdropDrawable(
                new int[]{0xFF0C0716, 0xFF05030B, 0xFF020105, 0xFF06030D},
                new int[]{0x227C3AED, 0x0F6D28D9, 0x055B21B6, 0x00000000},
                new int[]{0x147C3AED, 0x065B21B6, 0x00000000},
                0.26f,
                0.88f);
    }

    /** Downloads screen: cool muted sapphire-steel wash matching download accent colors. */
    static AmbientBackdropDrawable downloads() {
        return new AmbientBackdropDrawable(
                new int[]{0xFF060A13, 0xFF03050B, 0xFF020306, 0xFF04070E},
                new int[]{0x1A0A84FF, 0x0C1E5A9C, 0x0412375F, 0x00000000},
                new int[]{0x120A84FF, 0x0512375F, 0x00000000},
                0.18f,
                0.88f);
    }

    /** Extensions screen: quiet slate-indigo dark-glass wash distinct from Settings & Downloads. */
    static AmbientBackdropDrawable extensions() {
        return new AmbientBackdropDrawable(
                new int[]{0xFF070814, 0xFF03040B, 0xFF020206, 0xFF05060F},
                new int[]{0x1A5E5CE6, 0x0C4338CA, 0x04312E81, 0x00000000},
                new int[]{0x125E5CE6, 0x05312E81, 0x00000000},
                0.18f,
                0.88f);
    }

    @Override
    protected void onBoundsChange(Rect bounds) {
        super.onBoundsChange(bounds);
        final int w = bounds.width();
        final int h = bounds.height();
        if (w <= 0 || h <= 0 || (w == cachedW && h == cachedH)) return;
        cachedW = w;
        cachedH = h;

        basePaint.setShader(new LinearGradient(
                0f, bounds.top,
                0f, bounds.bottom,
                baseColors,
                new float[]{0f, 0.36f, 0.74f, 1f},
                Shader.TileMode.CLAMP));

        final float topRadius = Math.max(w * 0.95f, h * 0.62f);
        topGlowPaint.setShader(new RadialGradient(
                bounds.exactCenterX(),
                bounds.top + h * topCenterY,
                topRadius,
                topGlowColors,
                new float[]{0f, 0.38f, 0.72f, 1f},
                Shader.TileMode.CLAMP));

        final float bottomRadius = Math.max(w * 0.9f, h * 0.56f);
        bottomGlowPaint.setShader(new RadialGradient(
                bounds.exactCenterX(),
                bounds.top + h * bottomCenterY,
                bottomRadius,
                bottomGlowColors,
                new float[]{0f, 0.48f, 1f},
                Shader.TileMode.CLAMP));
    }

    @Override
    public void draw(Canvas canvas) {
        final Rect b = getBounds();
        if (b.isEmpty()) return;
        if (b.width() != cachedW || b.height() != cachedH) {
            onBoundsChange(b);
        }
        canvas.drawRect(b, basePaint);
        canvas.drawRect(b, topGlowPaint);
        canvas.drawRect(b, bottomGlowPaint);
    }

    @Override
    public void setAlpha(int alpha) {
        basePaint.setAlpha(alpha);
        topGlowPaint.setAlpha(alpha);
        bottomGlowPaint.setAlpha(alpha);
        invalidateSelf();
    }

    @Override
    public void setColorFilter(ColorFilter colorFilter) {
        basePaint.setColorFilter(colorFilter);
        topGlowPaint.setColorFilter(colorFilter);
        bottomGlowPaint.setColorFilter(colorFilter);
        invalidateSelf();
    }

    @Override
    @SuppressWarnings("deprecation")
    public int getOpacity() {
        return PixelFormat.OPAQUE;
    }
}
