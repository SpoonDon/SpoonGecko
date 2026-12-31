package com.spoongecko.browser;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.SystemClock;
import android.text.Layout;
import android.util.AttributeSet;
import android.widget.EditText;

/**
 * EditText that replaces the snapping vertical system caret (API 29+) with a smooth-gliding,
 * rounded-pill caret using frame-rate-independent exponential damping and a cosine-eased blink.
 *
 * Preserves native text selection handles, IME composition, accessibility, RTL layout, and
 * horizontal scrolling untouched. On API 26–28 or when animations are disabled, falls back cleanly.
 */
public class SmoothCursorEditText extends EditText {

    private static final float GLIDE_SPEED = 26f;
    private static final float SNAP_EPSILON_PX = 0.45f;
    private static final long TICK_INTERVAL_MS = 16L;

    private final Paint cursorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF cursorRect = new RectF();
    private final boolean customCursorActive;
    private final float cursorWidthPx;
    private final float cursorCornerRadiusPx;
    private final float cursorVerticalInsetPx;

    private float currentX = Float.NaN;
    private float currentTop = Float.NaN;
    private float currentBottom = Float.NaN;
    private float targetX = Float.NaN;
    private float targetTop = Float.NaN;
    private float targetBottom = Float.NaN;

    private long lastFrameMs = 0L;
    private long lastMoveMs = 0L;
    private int lastSelStart = -1;
    private int lastSelEnd = -1;
    private boolean focusedState = false;
    private boolean attached = false;
    private boolean tickScheduled = false;

    private final Runnable animationTick = new Runnable() {
        @Override
        public void run() {
            tickScheduled = false;
            if (!attached || !focusedState || !isShown()) return;
            if (getSelectionStart() != getSelectionEnd()) return;
            invalidate();
        }
    };

    public SmoothCursorEditText(Context context) {
        this(context, null);
    }

    public SmoothCursorEditText(Context context, AttributeSet attrs) {
        this(context, attrs, android.R.attr.editTextStyle);
    }

    public SmoothCursorEditText(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        final float density = context.getResources().getDisplayMetrics().density;
        cursorWidthPx = 2f * density;
        cursorCornerRadiusPx = cursorWidthPx * 0.5f;
        cursorVerticalInsetPx = 1.5f * density;

        cursorPaint.setStyle(Paint.Style.FILL);
        cursorPaint.setColor(context.getColor(R.color.glass_accent_blue_text));

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Hide only the snapping vertical caret line; native selection handles stay visible.
            setTextCursorDrawable(new ColorDrawable(Color.TRANSPARENT));
            customCursorActive = true;
        } else {
            customCursorActive = false;
        }
    }

    /** Optional accent override if a surface wants a custom caret tint. */
    public void setCursorColor(int color) {
        cursorPaint.setColor(color);
        invalidate();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
        focusedState = hasFocus();
        if (focusedState && customCursorActive) {
            resetBlinkAndSchedule();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        attached = false;
        removeCallbacks(animationTick);
        tickScheduled = false;
        super.onDetachedFromWindow();
    }

    @Override
    protected void onFocusChanged(boolean focused, int direction, android.graphics.Rect previouslyFocusedRect) {
        super.onFocusChanged(focused, direction, previouslyFocusedRect);
        focusedState = focused;
        if (!customCursorActive) return;
        if (focused) {
            currentX = Float.NaN;
            currentTop = Float.NaN;
            currentBottom = Float.NaN;
            resetBlinkAndSchedule();
        } else {
            removeCallbacks(animationTick);
            tickScheduled = false;
            currentX = Float.NaN;
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (!customCursorActive) return;
        if (hasWindowFocus && focusedState && attached) {
            resetBlinkAndSchedule();
        } else {
            removeCallbacks(animationTick);
            tickScheduled = false;
        }
    }

    @Override
    protected void onSelectionChanged(int selStart, int selEnd) {
        super.onSelectionChanged(selStart, selEnd);
        if (!customCursorActive) return;
        if (selStart != lastSelStart || selEnd != lastSelEnd) {
            lastSelStart = selStart;
            lastSelEnd = selEnd;
            if (focusedState && attached) {
                resetBlinkAndSchedule();
            }
        }
    }

    @Override
    protected void onTextChanged(CharSequence text, int start, int lengthBefore, int lengthAfter) {
        super.onTextChanged(text, start, lengthBefore, lengthAfter);
        if (customCursorActive && focusedState && attached) {
            resetBlinkAndSchedule();
        }
    }

    private void resetBlinkAndSchedule() {
        final long now = SystemClock.uptimeMillis();
        lastMoveMs = now;
        lastFrameMs = now;
        removeCallbacks(animationTick);
        tickScheduled = false;
        invalidate();
    }

    private void scheduleNextTick() {
        if (tickScheduled || !attached || !focusedState || !hasWindowFocus() || !isShown()) return;
        tickScheduled = true;
        postOnAnimationDelayed(animationTick, TICK_INTERVAL_MS);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (!customCursorActive || !focusedState || !attached || !hasWindowFocus() || !isCursorVisible()) return;

        final int selStart = getSelectionStart();
        final int selEnd = getSelectionEnd();
        // Do not draw a caret over an active range selection (e.g. selectAllOnFocus).
        if (selStart < 0 || selStart != selEnd) {
            currentX = Float.NaN;
            return;
        }

        final Layout layout = getLayout();
        if (layout == null) return;

        final int textLen = getText() != null ? getText().length() : 0;
        final int safeOffset = Math.max(0, Math.min(selStart, textLen));
        final int line = layout.getLineForOffset(safeOffset);

        // Compute horizontal caret coordinate inside the EditText's content/canvas coordinates.
        final float primaryX = layout.getPrimaryHorizontal(safeOffset);
        final int contentOffsetX = getCompoundPaddingLeft();
        final int extendedTop = getExtendedPaddingTop();
        final int extendedBottom = getExtendedPaddingBottom();
        final int availableH = getHeight() - extendedTop - extendedBottom;
        final int layoutH = layout.getHeight();
        int verticalOffset = 0;
        if (layoutH < availableH) {
            final int vGrav = getGravity() & android.view.Gravity.VERTICAL_GRAVITY_MASK;
            if (vGrav == android.view.Gravity.BOTTOM) {
                verticalOffset = availableH - layoutH;
            } else if (vGrav == android.view.Gravity.CENTER_VERTICAL) {
                verticalOffset = (availableH - layoutH) / 2;
            }
        }
        final int contentOffsetY = extendedTop + verticalOffset;

        // In single-line or horizontally scrollable fields, View.draw() translates canvas by scrollX
        // before calling onDraw(), so layout coordinates map directly to canvas coordinates.
        targetX = contentOffsetX + primaryX;
        targetTop = contentOffsetY + layout.getLineTop(line) + cursorVerticalInsetPx;
        targetBottom = contentOffsetY + layout.getLineBottom(line) - cursorVerticalInsetPx;

        // Clamp slightly inside visible horizontal viewport edge so caret doesn't clip weirdly.
        final float minHeight = Math.max(12f, getTextSize() * 1.05f);
        if (targetBottom - targetTop < minHeight) {
            final float mid = (targetTop + targetBottom) * 0.5f;
            targetTop = mid - minHeight * 0.5f;
            targetBottom = mid + minHeight * 0.5f;
        }

        final long now = SystemClock.uptimeMillis();
        final boolean animate = MotionPolish.animatorsEnabled();
        boolean stillGliding = false;

        if (!animate || Float.isNaN(currentX) || Float.isNaN(currentTop) || Float.isNaN(currentBottom)) {
            currentX = targetX;
            currentTop = targetTop;
            currentBottom = targetBottom;
            lastFrameMs = now;
        } else {
            final float dtSec = (now - lastFrameMs) / 1000f;
            lastFrameMs = now;
            final float alpha = MotionPolish.dampAlpha(dtSec, GLIDE_SPEED);
            currentX += (targetX - currentX) * alpha;
            currentTop += (targetTop - currentTop) * alpha;
            currentBottom += (targetBottom - currentBottom) * alpha;

            if (Math.abs(targetX - currentX) <= SNAP_EPSILON_PX
                    && Math.abs(targetTop - currentTop) <= SNAP_EPSILON_PX
                    && Math.abs(targetBottom - currentBottom) <= SNAP_EPSILON_PX) {
                currentX = targetX;
                currentTop = targetTop;
                currentBottom = targetBottom;
            } else {
                stillGliding = true;
            }
        }

        final float blinkAlpha = animate
                ? (stillGliding ? 1f : MotionPolish.cursorBlinkAlpha(now - lastMoveMs))
                : 1f;

        if (blinkAlpha > 0.01f) {
            final int savedAlpha = cursorPaint.getAlpha();
            cursorPaint.setAlpha(Math.round(255f * blinkAlpha));
            final float halfW = cursorWidthPx * 0.5f;
            cursorRect.set(currentX - halfW, currentTop, currentX + halfW, currentBottom);
            canvas.drawRoundRect(cursorRect, cursorCornerRadiusPx, cursorCornerRadiusPx, cursorPaint);
            cursorPaint.setAlpha(savedAlpha);
        }

        if (stillGliding) {
            postInvalidateOnAnimation();
        } else if (animate) {
            scheduleNextTick();
        }
    }
}
