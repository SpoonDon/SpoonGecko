package com.spoongecko.browser;

import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Build;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.animation.Interpolator;
import android.view.animation.OvershootInterpolator;
import android.view.animation.PathInterpolator;
import android.widget.AbsListView;
import android.widget.ImageView;

/**
 * Shared motion curves, tactile micro-feedback, and pure animation math helpers.
 * All visual effects automatically respect the system animator-duration scale.
 */
final class MotionPolish {

    /** Material emphasized decelerate curve (fast start, silky landing). */
    static final Interpolator EMPHASIZED_DECELERATE = new PathInterpolator(0.2f, 0.0f, 0.0f, 1.0f);

    /** Material emphasized accelerate curve (quick, clean dismissal). */
    static final Interpolator EMPHASIZED_ACCELERATE = new PathInterpolator(0.3f, 0.0f, 0.8f, 0.15f);

    /** Subtle springy settle for button release and pull-to-refresh arrival. */
    static final Interpolator SOFT_OVERSHOOT = new OvershootInterpolator(0.9f);

    private static final float SCROLL_FRICTION_FACTOR = 0.85f;
    private static final long PRESS_DOWN_MS = 75L;
    private static final long PRESS_UP_MS = 180L;
    private static final long CROSSFADE_OUT_MS = 75L;
    private static final long CROSSFADE_IN_MS = 150L;

    /** Smooth caret blink period in ms (solid hold + cosine fade down/up). */
    static final long CURSOR_BLINK_PERIOD_MS = 1050L;
    /** Duration caret stays completely opaque after any keystroke or cursor move. */
    static final long CURSOR_SOLID_HOLD_MS = 450L;

    private static final int TAG_CROSSFADE_GEN = R.id.tag_motion_crossfade_gen;

    private MotionPolish() {}

    static boolean animatorsEnabled() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return ValueAnimator.areAnimatorsEnabled();
        }
        return true;
    }

    /**
     * Frame-rate-independent exponential damping interpolation factor in [0, 1].
     * Pure math helper (safe for JVM unit tests).
     */
    static float dampAlpha(float dtSeconds, float speed) {
        if (dtSeconds <= 0f || speed <= 0f || Float.isNaN(dtSeconds) || Float.isNaN(speed)) {
            return 0f;
        }
        final float clampedDt = Math.min(dtSeconds, 0.05f);
        final float factor = (float) (1.0 - Math.exp(-speed * clampedDt));
        return Math.max(0f, Math.min(1f, factor));
    }

    /**
     * Smooth cosine-eased caret opacity in [0, 1]. Holds at 1.0f after movement so typing
     * always feels crisp and legible, then breathes smoothly instead of snapping off.
     * Pure math helper (safe for JVM unit tests).
     */
    static float cursorBlinkAlpha(long elapsedMs) {
        if (elapsedMs <= CURSOR_SOLID_HOLD_MS) return 1f;
        final long cycleMs = Math.max(0L, elapsedMs - CURSOR_SOLID_HOLD_MS) % CURSOR_BLINK_PERIOD_MS;
        final double phase = (cycleMs / (double) CURSOR_BLINK_PERIOD_MS) * (Math.PI * 2.0);
        // cos(0) = 1 (solid) -> cos(pi) = -1 (soft dim) -> cos(2*pi) = 1 (solid).
        // Map smoothly to [0.0, 1.0] and bias slightly bright for pleasant readability.
        final double raw = 0.5 + 0.5 * Math.cos(phase);
        final double eased = raw * raw * (3.0 - 2.0 * raw);
        return (float) Math.max(0.0, Math.min(1.0, eased));
    }

    /**
     * Attaches a subtle tactile press-scale animation that never consumes touch events,
     * preserving ripples, clicks, long-clicks, and accessibility unchanged.
     */
    @SuppressLint("ClickableViewAccessibility")
    static void attachPressScale(View view, float pressedScale) {
        if (view == null) return;
        view.setOnTouchListener((v, ev) -> {
            if (!v.isEnabled()) return false;
            final int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                if (animatorsEnabled()) {
                    v.animate().cancel();
                    v.animate()
                            .scaleX(pressedScale)
                            .scaleY(pressedScale)
                            .setDuration(PRESS_DOWN_MS)
                            .setInterpolator(EMPHASIZED_DECELERATE)
                            .start();
                }
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                v.animate().cancel();
                if (animatorsEnabled()) {
                    v.animate()
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(PRESS_UP_MS)
                            .setInterpolator(SOFT_OVERSHOOT)
                            .start();
                } else {
                    v.setScaleX(1f);
                    v.setScaleY(1f);
                }
            }
            return false;
        });
    }

    /**
     * Applies a slightly silkier fling deceleration curve to ListView/AbsListView containers.
     */
    static void smoothScrollFriction(AbsListView listView) {
        if (listView == null) return;
        final Context ctx = listView.getContext();
        if (ctx == null) return;
        final float base = ViewConfiguration.getScrollFriction();
        listView.setFriction(base * SCROLL_FRICTION_FACTOR);
    }

    /**
     * Subtle icon/favicon swap crossfade with a tiny scale breath. Cancels any in-flight
     * transition so rapid redirects or tab switches never leave a stale icon or dim alpha.
     */
    static void crossfadeSwap(ImageView view, Runnable applyNewImage) {
        if (view == null || applyNewImage == null) return;
        final Object prevObj = view.getTag(TAG_CROSSFADE_GEN);
        final int gen = (prevObj instanceof Integer ? (Integer) prevObj : 0) + 1;
        view.setTag(TAG_CROSSFADE_GEN, gen);
        view.animate().cancel();

        if (!animatorsEnabled() || view.getVisibility() != View.VISIBLE || view.getDrawable() == null) {
            applyNewImage.run();
            view.setAlpha(1f);
            view.setScaleX(1f);
            view.setScaleY(1f);
            return;
        }

        view.animate()
                .alpha(0f)
                .scaleX(0.86f)
                .scaleY(0.86f)
                .setDuration(CROSSFADE_OUT_MS)
                .setInterpolator(EMPHASIZED_ACCELERATE)
                .withEndAction(() -> {
                    final Object curObj = view.getTag(TAG_CROSSFADE_GEN);
                    if (!(curObj instanceof Integer) || (Integer) curObj != gen) return;
                    applyNewImage.run();
                    view.setAlpha(0f);
                    view.setScaleX(0.86f);
                    view.setScaleY(0.86f);
                    view.animate()
                            .alpha(1f)
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(CROSSFADE_IN_MS)
                            .setInterpolator(EMPHASIZED_DECELERATE)
                            .start();
                })
                .start();
    }
}
