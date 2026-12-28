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
 * Full-bleed, symmetrically balanced amethyst dark-glass backdrop for Settings.
 * Scales seamlessly to any aspect ratio (phones, foldables, tablets) with dithering
 * enabled to avoid dark AMOLED gradient banding.
 */
final class SettingsBackdropDrawable extends Drawable {

    private final Paint basePaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final Paint topGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final Paint bottomGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);

    private int cachedW = -1;
    private int cachedH = -1;

    @Override
    protected void onBoundsChange(Rect bounds) {
        super.onBoundsChange(bounds);
        final int w = bounds.width();
        final int h = bounds.height();
        if (w <= 0 || h <= 0 || (w == cachedW && h == cachedH)) return;
        cachedW = w;
        cachedH = h;

        // Smooth full-height velvet obsidian-to-deep-amethyst vertical wash (no corner hotspots).
        basePaint.setShader(new LinearGradient(
                0f, bounds.top,
                0f, bounds.bottom,
                new int[]{0xFF0E0919, 0xFF07040E, 0xFF040308, 0xFF07040F},
                new float[]{0f, 0.36f, 0.74f, 1f},
                Shader.TileMode.CLAMP));

        // Ultra-wide centered upper atmospheric bloom spanning the full width.
        final float topRadius = Math.max(w * 0.95f, h * 0.62f);
        topGlowPaint.setShader(new RadialGradient(
                bounds.exactCenterX(),
                bounds.top + h * 0.18f,
                topRadius,
                new int[]{0x247C3AED, 0x106D28D9, 0x055B21B6, 0x00000000},
                new float[]{0f, 0.38f, 0.72f, 1f},
                Shader.TileMode.CLAMP));

        // Gentle centered lower counter-glow so the bottom half feels just as cohesive.
        final float bottomRadius = Math.max(w * 0.9f, h * 0.56f);
        bottomGlowPaint.setShader(new RadialGradient(
                bounds.exactCenterX(),
                bounds.bottom - h * 0.14f,
                bottomRadius,
                new int[]{0x1A7C3AED, 0x0A5B21B6, 0x00000000},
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
