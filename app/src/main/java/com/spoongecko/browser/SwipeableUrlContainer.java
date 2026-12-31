package com.spoongecko.browser;

import android.content.Context;
import android.graphics.Rect;
import android.os.Build;
import android.util.AttributeSet;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewParent;
import android.widget.LinearLayout;

import java.util.Collections;
import java.util.List;

/**
 * URL bar pill container that cleanly intercepts horizontal swipes across the entire address
 * bar area (working identically for both top and bottom toolbar positions, and avoiding bottom
 * system-gesture conflicts).
 */
public class SwipeableUrlContainer extends LinearLayout {

    public interface SwipeDelegate {
        boolean canSwipeTabs();
        void onSwipeSwitchTab(int delta);
    }

    private final int touchSlop;
    private final float density;
    private final float maxVisualShift;
    private final float switchThreshold;
    private final Rect exclusionRect = new Rect();
    private final List<Rect> exclusionList = Collections.singletonList(exclusionRect);

    private SwipeDelegate swipeDelegate;
    private View visualTarget;
    private float downX;
    private float downY;
    private int activePointerId = MotionEvent.INVALID_POINTER_ID;
    private boolean dragging = false;
    private boolean rejectedVertical = false;
    private final int[] screenLoc = new int[2];

    public SwipeableUrlContainer(Context context) {
        this(context, null);
    }

    public SwipeableUrlContainer(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public SwipeableUrlContainer(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        this.density = context.getResources().getDisplayMetrics().density;
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        maxVisualShift = 44f * density;
        switchThreshold = 48f * density;
    }

    public void setSwipeDelegate(SwipeDelegate delegate, View visualTarget) {
        this.swipeDelegate = delegate;
        this.visualTarget = visualTarget;
    }

    @Override
    public void requestDisallowInterceptTouchEvent(boolean disallowIntercept) {
        if (disallowIntercept && canSwipe()) {
            // Unfocused EditText horizontal scrolling must not block URL-bar tab swipes.
            return;
        }
        super.requestDisallowInterceptTouchEvent(disallowIntercept);
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            final int w = r - l;
            final int h = b - t;
            if (w > 0 && h > 0 && (changed || exclusionRect.width() != w || exclusionRect.height() != h)) {
                exclusionRect.set(0, 0, w, h);
                setSystemGestureExclusionRects(exclusionList);
            }
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        cancelDrag();
        super.onDetachedFromWindow();
    }

    private boolean canSwipe() {
        return swipeDelegate != null && swipeDelegate.canSwipeTabs();
    }

    private float effectiveSwitchThreshold() {
        final int w = getWidth();
        if (w <= 0) return switchThreshold;
        return Math.min(switchThreshold, Math.max(24f * density, w * 0.24f));
    }

    private View targetView() {
        if (visualTarget != null && visualTarget.getWidth() >= Math.round(36f * density)) {
            return visualTarget;
        }
        return this;
    }

    private void resetVisual() {
        final View target = targetView();
        target.animate().cancel();
        target.animate()
                .translationX(0f)
                .alpha(1f)
                .setDuration(MotionPolish.animatorsEnabled() ? 200L : 0L)
                .setInterpolator(MotionPolish.EMPHASIZED_DECELERATE)
                .start();
    }

    private void cancelDrag() {
        if (dragging) {
            resetVisual();
            dragging = false;
        }
        rejectedVertical = false;
        activePointerId = MotionEvent.INVALID_POINTER_ID;
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        if (!canSwipe()) {
            cancelDrag();
            return false;
        }
        final int action = ev.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                activePointerId = ev.getPointerId(0);
                downX = ev.getRawX();
                downY = ev.getRawY();
                dragging = false;
                rejectedVertical = false;
                return false;

            case MotionEvent.ACTION_POINTER_DOWN:
                cancelDrag();
                return false;

            case MotionEvent.ACTION_MOVE: {
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) return false;
                final int ptrIdx = ev.findPointerIndex(activePointerId);
                if (ptrIdx < 0) return false;
                if (dragging) return true;
                if (rejectedVertical) return false;
                getLocationOnScreen(screenLoc);
                final float dx = (ev.getX(ptrIdx) + screenLoc[0]) - downX;
                final float dy = (ev.getY(ptrIdx) + screenLoc[1]) - downY;
                if (Math.abs(dy) > touchSlop * 1.5f && Math.abs(dy) > Math.abs(dx) * 1.35f) {
                    rejectedVertical = true;
                    return false;
                }
                if (Math.abs(dx) > touchSlop && Math.abs(dx) >= Math.abs(dy) * 0.9f) {
                    dragging = true;
                    final ViewParent parent = getParent();
                    if (parent != null) parent.requestDisallowInterceptTouchEvent(true);
                    cancelLongPress();
                    return true;
                }
                return false;
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                cancelDrag();
                return false;

            default:
                return false;
        }
    }

    private void dispatchCancelToSuper(MotionEvent ev) {
        final MotionEvent cancel = MotionEvent.obtain(ev);
        cancel.setAction(MotionEvent.ACTION_CANCEL);
        super.onTouchEvent(cancel);
        cancel.recycle();
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        if (!canSwipe()) {
            cancelDrag();
            return super.onTouchEvent(ev);
        }
        final int action = ev.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                activePointerId = ev.getPointerId(0);
                downX = ev.getRawX();
                downY = ev.getRawY();
                dragging = false;
                rejectedVertical = false;
                return super.onTouchEvent(ev) || true;

            case MotionEvent.ACTION_POINTER_DOWN: {
                final boolean wasDragging = dragging;
                cancelDrag();
                if (wasDragging) {
                    dispatchCancelToSuper(ev);
                    return true;
                }
                return super.onTouchEvent(ev);
            }

            case MotionEvent.ACTION_MOVE: {
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) {
                    return super.onTouchEvent(ev);
                }
                final int ptrIdx = ev.findPointerIndex(activePointerId);
                if (ptrIdx < 0) {
                    return super.onTouchEvent(ev);
                }
                getLocationOnScreen(screenLoc);
                final float dx = (ev.getX(ptrIdx) + screenLoc[0]) - downX;
                final float dy = (ev.getY(ptrIdx) + screenLoc[1]) - downY;
                if (!dragging && !rejectedVertical) {
                    if (Math.abs(dy) > touchSlop * 1.5f && Math.abs(dy) > Math.abs(dx) * 1.35f) {
                        rejectedVertical = true;
                    } else if (Math.abs(dx) > touchSlop && Math.abs(dx) >= Math.abs(dy) * 0.9f) {
                        dragging = true;
                        final ViewParent parent = getParent();
                        if (parent != null) parent.requestDisallowInterceptTouchEvent(true);
                        cancelLongPress();
                        dispatchCancelToSuper(ev);
                    }
                }
                if (dragging) {
                    final float shift = Math.max(-maxVisualShift,
                            Math.min(maxVisualShift, dx * 0.35f));
                    final View target = targetView();
                    target.setTranslationX(shift);
                    target.setAlpha(Math.max(0.55f,
                            1f - (Math.abs(shift) / maxVisualShift) * 0.35f));
                    return true;
                }
                return super.onTouchEvent(ev);
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (!dragging) {
                    rejectedVertical = false;
                    activePointerId = MotionEvent.INVALID_POINTER_ID;
                    return super.onTouchEvent(ev);
                }
                final int ptrIdx = activePointerId != MotionEvent.INVALID_POINTER_ID
                        ? ev.findPointerIndex(activePointerId) : -1;
                getLocationOnScreen(screenLoc);
                final float dx = ptrIdx >= 0
                        ? (ev.getX(ptrIdx) + screenLoc[0]) - downX
                        : ev.getRawX() - downX;
                final boolean completed = action == MotionEvent.ACTION_UP;
                dragging = false;
                rejectedVertical = false;
                activePointerId = MotionEvent.INVALID_POINTER_ID;
                resetVisual();
                if (completed && Math.abs(dx) >= effectiveSwitchThreshold() && swipeDelegate != null) {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                    swipeDelegate.onSwipeSwitchTab(dx < 0 ? 1 : -1);
                }
                return true;
            }

            default:
                return super.onTouchEvent(ev);
        }
    }
}
