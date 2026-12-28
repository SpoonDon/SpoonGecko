package com.spoongecko.browser;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.PorterDuff;
import android.os.Build;
import android.text.TextUtils;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.animation.Interpolator;
import android.view.animation.OvershootInterpolator;
import android.view.animation.PathInterpolator;
import android.widget.AbsListView;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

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
    private static final int TAG_PROGRESS_ANIM = R.id.tag_progress_animator;
    private static final int TAG_THUMB_KEY = R.id.tag_thumb_key;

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

    /** Clamps progress cleanly to [0, max]. Pure math helper (safe for JVM unit tests). */
    static int clampProgress(int value, int max) {
        if (max <= 0) return 0;
        if (value <= 0) return 0;
        return Math.min(value, max);
    }

    /**
     * Smoothly glides a horizontal ProgressBar toward {@code target} without jumpy ticks.
     * Tracks the animator on the view tag so recycled ListView rows never collide.
     */
    static void animateProgressTo(ProgressBar bar, int target, long durationMs) {
        if (bar == null) return;
        final Object prev = bar.getTag(TAG_PROGRESS_ANIM);
        if (prev instanceof ObjectAnimator) {
            ((ObjectAnimator) prev).cancel();
            bar.setTag(TAG_PROGRESS_ANIM, null);
        }
        final int clamped = clampProgress(target, bar.getMax());
        final int current = bar.getProgress();
        if (!animatorsEnabled() || current == clamped || durationMs <= 0L
                || bar.getVisibility() != View.VISIBLE || Math.abs(clamped - current) > 80) {
            bar.setProgress(clamped);
            return;
        }
        final ObjectAnimator anim = ObjectAnimator.ofInt(bar, "progress", current, clamped);
        anim.setDuration(durationMs);
        anim.setInterpolator(EMPHASIZED_DECELERATE);
        bar.setTag(TAG_PROGRESS_ANIM, anim);
        anim.start();
    }

    /** Cancels any in-flight progress glide on a recycled ProgressBar. */
    static void cancelProgressAnimation(ProgressBar bar) {
        if (bar == null) return;
        final Object prev = bar.getTag(TAG_PROGRESS_ANIM);
        if (prev instanceof ObjectAnimator) {
            ((ObjectAnimator) prev).cancel();
            bar.setTag(TAG_PROGRESS_ANIM, null);
        }
    }

    /**
     * Subtle vertical settle + micro-scale pulse on the tab-count badge when its count changes.
     * Skips animation on initial population or unchanged values so there is zero gratuitous bounce.
     */
    static void pulseTabCount(TextView view, String newText) {
        if (view == null) return;
        final CharSequence prev = view.getText();
        final boolean changed = prev != null && prev.length() > 0 && !TextUtils.equals(prev, newText);
        if (!changed || !animatorsEnabled() || view.getVisibility() != View.VISIBLE) {
            view.setText(newText);
            view.setTranslationY(0f);
            view.setScaleX(1f);
            view.setScaleY(1f);
            view.setAlpha(1f);
            return;
        }
        view.animate().cancel();
        view.setText(newText);
        final float nudgePx = 3f * view.getResources().getDisplayMetrics().density;
        view.setTranslationY(-nudgePx);
        view.setScaleX(0.9f);
        view.setScaleY(0.9f);
        view.setAlpha(0.7f);
        view.animate()
                .translationY(0f)
                .scaleX(1f)
                .scaleY(1f)
                .alpha(1f)
                .setDuration(210L)
                .setInterpolator(SOFT_OVERSHOOT)
                .start();
    }

    /**
     * Very subtle scale breath synced with the address-bar focus glass halo.
     */
    static void animateFocusGlow(View view, boolean focused) {
        if (view == null) return;
        view.animate().cancel();
        final float targetScale = focused ? 1.008f : 1f;
        if (!animatorsEnabled()) {
            view.setScaleX(1f);
            view.setScaleY(1f);
            return;
        }
        view.animate()
                .scaleX(targetScale)
                .scaleY(targetScale)
                .setDuration(focused ? 160L : 180L)
                .setInterpolator(EMPHASIZED_DECELERATE)
                .start();
    }

    /**
     * Springy bookmark star toggle pop (overshoot swell when bookmarking, calm settle when removing).
     */
    static void popBookmarkIcon(ImageView view, boolean bookmarked) {
        if (view == null) return;
        view.animate().cancel();
        view.setImageResource(bookmarked ? R.drawable.ic_bookmark_filled : R.drawable.ic_bookmark);
        if (bookmarked) {
            view.setColorFilter(0xFF64B5FF, PorterDuff.Mode.SRC_IN);
        } else {
            view.clearColorFilter();
        }
        if (!animatorsEnabled()) {
            view.setScaleX(1f);
            view.setScaleY(1f);
            return;
        }
        view.setScaleX(bookmarked ? 0.72f : 1.1f);
        view.setScaleY(bookmarked ? 0.72f : 1.1f);
        view.animate()
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(bookmarked ? 220L : 150L)
                .setInterpolator(bookmarked ? SOFT_OVERSHOOT : EMPHASIZED_DECELERATE)
                .start();
    }

    /**
     * Fades a tab-card thumbnail in smoothly (~140ms) only when a new bitmap arrives;
     * unchanged rebinds stay at alpha 1.0 with zero flicker.
     */
    static void fadeInThumbnail(ImageView view, Object thumbKey) {
        if (view == null) return;
        final int newKey = thumbKey != null ? System.identityHashCode(thumbKey) : 0;
        final Object prev = view.getTag(TAG_THUMB_KEY);
        final int prevKey = prev instanceof Integer ? (Integer) prev : 0;
        view.setTag(TAG_THUMB_KEY, newKey);

        if (thumbKey == null) {
            view.animate().cancel();
            view.setAlpha(1f);
            return;
        }
        if (prevKey == newKey || !animatorsEnabled()) {
            view.animate().cancel();
            view.setAlpha(1f);
            return;
        }
        view.animate().cancel();
        view.setAlpha(0f);
        view.animate()
                .alpha(1f)
                .setDuration(140L)
                .setInterpolator(EMPHASIZED_DECELERATE)
                .start();
    }

    /** Clears the tracked thumbnail key when a tab card reverts to placeholder or incognito. */
    static void clearThumbnailKey(ImageView view) {
        if (view == null) return;
        view.animate().cancel();
        view.setAlpha(1f);
        view.setTag(TAG_THUMB_KEY, null);
    }
}
