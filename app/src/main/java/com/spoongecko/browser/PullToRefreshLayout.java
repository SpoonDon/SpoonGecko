package com.spoongecko.browser;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.AttributeSet;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewParent;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ProgressBar;

import org.mozilla.geckoview.PanZoomController;

/**
 * Pull-to-refresh container for BrowserGeckoView.
 *
 * Strictly prevents false refresh triggers when scrolling up partway and reversing downward,
 * during horizontal swipes, during multi-touch/pinch zoom, or while scrolling inner web containers:
 *  - A pull can only begin if the page is already at top (scrollY <= 2) at ACTION_DOWN.
 *  - Any upward finger movement (scrolling down), horizontal drag, multi-pointer touch, or page
 *    scroll away from top permanently disarms the gesture until the finger lifts.
 *  - GeckoView's InputResultDetail must confirm neither page JS nor an inner scrollable container
 *    with content above (SCROLLABLE_FLAG_TOP) owns the touch.
 */
public class PullToRefreshLayout extends FrameLayout {

    public interface CanPullCallback {
        boolean canStartPull();
    }

    public interface OnRefreshListener {
        void onRefresh();
    }

    private static final long REFRESH_TIMEOUT_MS = 2500L;

    private final int touchSlop;
    private final float disarmUpSlop;
    private final float reversalDisarmSlop;
    private final float moveQuerySlop;
    private final float pullStartSlop;
    private final float fastPullOverrideSlop;
    private final float triggerDistance;
    private final float maxDropPx;
    private final float hiddenY;
    private final Handler main = new Handler(Looper.getMainLooper());

    private BrowserGeckoView geckoView;
    private FrameLayout indicatorPill;
    private GradientDrawable indicatorBg;
    private ImageView arrowIcon;
    private ProgressBar spinner;

    private CanPullCallback canPullCallback;
    private OnRefreshListener refreshListener;

    private long activeDownTime = -1L;
    private int activePointerId = MotionEvent.INVALID_POINTER_ID;
    private long firstDownwardMoveTime = -1L;
    private boolean gotDownDetail = false;
    private boolean gotMoveDetail = false;
    private boolean downHandledContent = false;
    private boolean detailSafe = false;
    private boolean armed = false;
    private boolean disarmed = true;
    private boolean pulling = false;
    private boolean refreshing = false;
    private boolean wasReady = false;
    private Boolean lastStyledReady = null;
    private Boolean lastStyledReady = null;

    private float downX;
    private float downY;
    private float lastY;
    private float maxY;
    private float pullStartY;
    private float currentRawPull;

    private final Runnable refreshTimeoutTask = () -> setRefreshing(false);

    public PullToRefreshLayout(Context context) {
        this(context, null);
    }

    public PullToRefreshLayout(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public PullToRefreshLayout(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        disarmUpSlop = Math.max(touchSlop, dpF(10f));
        reversalDisarmSlop = Math.max(touchSlop * 1.25f, dpF(12f));
        moveQuerySlop = Math.max(touchSlop * 0.4f, dpF(3f));
        pullStartSlop = Math.max(touchSlop * 1.5f, dpF(16f));
        fastPullOverrideSlop = Math.max(pullStartSlop * 2f, dpF(34f));
        triggerDistance = dpF(68f);
        maxDropPx = dpF(72f);
        hiddenY = -dpF(64f);
        buildIndicator(context);
    }

    private void buildIndicator(Context context) {
        final int size = dp(42);
        indicatorPill = new FrameLayout(context);
        indicatorPill.setElevation(dpF(6f));
        indicatorPill.setClickable(false);
        indicatorPill.setFocusable(false);
        indicatorPill.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);

        indicatorBg = new GradientDrawable();
        indicatorBg.setShape(GradientDrawable.OVAL);
        indicatorBg.setColor(0xEE18181A);
        indicatorBg.setStroke(dp(1), 0x44FFFFFF);
        indicatorPill.setBackground(indicatorBg);

        arrowIcon = new ImageView(context);
        arrowIcon.setImageResource(R.drawable.ic_retry);
        arrowIcon.setImageTintList(ColorStateList.valueOf(0xCCFFFFFF));
        arrowIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        final LayoutParams iconLp = new LayoutParams(dp(20), dp(20), Gravity.CENTER);
        indicatorPill.addView(arrowIcon, iconLp);

        spinner = new ProgressBar(context);
        spinner.setIndeterminate(true);
        spinner.setIndeterminateTintList(ColorStateList.valueOf(Color.WHITE));
        spinner.setVisibility(GONE);
        final LayoutParams spinLp = new LayoutParams(dp(22), dp(22), Gravity.CENTER);
        indicatorPill.addView(spinner, spinLp);

        indicatorPill.setTranslationY(hiddenY);
        indicatorPill.setAlpha(0f);
        indicatorPill.setVisibility(INVISIBLE);

        final LayoutParams pillLp = new LayoutParams(size, size, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        addView(indicatorPill, pillLp);
    }

    @Override
    protected void onFinishInflate() {
        super.onFinishInflate();
        for (int i = 0; i < getChildCount(); i++) {
            final View child = getChildAt(i);
            if (child instanceof BrowserGeckoView) {
                attachGeckoView((BrowserGeckoView) child);
                break;
            }
        }
        indicatorPill.bringToFront();
    }

    public void attachGeckoView(BrowserGeckoView view) {
        this.geckoView = view;
        if (view == null) return;
        view.setInputResultListener(new BrowserGeckoView.InputResultListener() {
            @Override
            public boolean wantsInputResult(long downTime) {
                return armed && !disarmed && !pulling && !refreshing && downTime == activeDownTime;
            }

            @Override
            public void onInputResultDetail(long downTime, int actionMasked, long eventTime,
                                            PanZoomController.InputResultDetail detail) {
                handleInputResultDetail(downTime, actionMasked, eventTime, detail);
            }

            @Override
            public void onInputResultUnavailable(long downTime, int actionMasked, long eventTime) {
                if (downTime != activeDownTime || disarmed) return;
                if (actionMasked == MotionEvent.ACTION_DOWN) {
                    // When GeckoView cannot hit-test (e.g. a page currently stalled/loading or
                    // showing an error page), fall back to our top-of-page scroll check instead
                    // of blocking refresh on the exact pages users most need to reload.
                    if (canPullNow()) {
                        gotDownDetail = true;
                        detailSafe = true;
                    } else {
                        disarmed = true;
                        detailSafe = false;
                    }
                } else if (actionMasked == MotionEvent.ACTION_MOVE
                        && !downHandledContent
                        && ((gotDownDetail && detailSafe) || (!gotDownDetail && canPullNow()))
                        && firstDownwardMoveTime >= 0L
                        && eventTime >= firstDownwardMoveTime) {
                    gotMoveDetail = true;
                    detailSafe = true;
                }
            }
        });
        indicatorPill.bringToFront();
    }

    public void setCanPullCallback(CanPullCallback callback) {
        this.canPullCallback = callback;
    }

    public void setOnRefreshListener(OnRefreshListener listener) {
        this.refreshListener = listener;
    }

    public void onPageScrolledAwayFromTop() {
        disarmed = true;
        if (pulling) {
            pulling = false;
            animateHideIndicator();
        }
    }

    public void setRefreshing(boolean isRefreshing) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post(() -> setRefreshing(isRefreshing));
            return;
        }
        if (isRefreshing) {
            startRefreshing();
        } else {
            main.removeCallbacks(refreshTimeoutTask);
            if (refreshing) {
                refreshing = false;
                if (!pulling) animateHideIndicator();
            }
        }
    }

    public void cancelPendingPull() {
        disarmed = true;
        armed = false;
        if (pulling) {
            pulling = false;
            animateHideIndicator();
        }
        setRefreshing(false);
    }

    private static boolean isNeverPullDetail(PanZoomController.InputResultDetail detail) {
        if (detail.handledResult() == PanZoomController.INPUT_RESULT_IGNORED) {
            return true;
        }
        return (detail.scrollableDirections() & PanZoomController.SCROLLABLE_FLAG_TOP) != 0;
    }

    private void handleInputResultDetail(long downTime, int actionMasked, long eventTime,
                                         PanZoomController.InputResultDetail detail) {
        if (downTime != activeDownTime || disarmed || pulling || refreshing) return;
        if (isNeverPullDetail(detail)) {
            disarmed = true;
            detailSafe = false;
            return;
        }
        if (detail.handledResult() == PanZoomController.INPUT_RESULT_HANDLED_CONTENT) {
            if (actionMasked == MotionEvent.ACTION_DOWN) {
                // SPAs commonly install document-level touchstart listeners at top of page;
                // defer the decision to ACTION_MOVE before rejecting the pull outright.
                gotDownDetail = true;
                downHandledContent = true;
                detailSafe = false;
            } else {
                disarmed = true;
                detailSafe = false;
            }
            return;
        }
        if (actionMasked == MotionEvent.ACTION_DOWN) {
            gotDownDetail = true;
            downHandledContent = false;
            detailSafe = true;
        } else if (actionMasked == MotionEvent.ACTION_MOVE
                && firstDownwardMoveTime >= 0L
                && eventTime >= firstDownwardMoveTime) {
            gotMoveDetail = true;
            detailSafe = true;
        }
    }

    private boolean canPullNow() {
        return canPullCallback == null || canPullCallback.canStartPull();
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        final int action = ev.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                activeDownTime = ev.getDownTime();
                activePointerId = ev.getPointerId(0);
                firstDownwardMoveTime = -1L;
                gotDownDetail = false;
                gotMoveDetail = false;
                downHandledContent = false;
                detailSafe = false;
                pulling = false;
                currentRawPull = 0f;
                downX = ev.getX(0);
                downY = ev.getY(0);
                lastY = downY;
                maxY = downY;
                armed = !refreshing && ev.getPointerCount() == 1 && canPullNow();
                disarmed = !armed;
                return false;

            case MotionEvent.ACTION_POINTER_DOWN:
                disarmed = true;
                if (pulling) {
                    pulling = false;
                    animateHideIndicator();
                }
                return false;

            case MotionEvent.ACTION_POINTER_UP: {
                final int liftedIdx = ev.getActionIndex();
                if (ev.getPointerId(liftedIdx) == activePointerId) {
                    disarmed = true;
                }
                return false;
            }

            case MotionEvent.ACTION_MOVE: {
                if (pulling) return true;
                if (disarmed || refreshing) return false;
                if (ev.getPointerCount() > 1 || !canPullNow()) {
                    disarmed = true;
                    return false;
                }
                final int idx = ev.findPointerIndex(activePointerId);
                if (idx < 0) {
                    disarmed = true;
                    return false;
                }
                final float x = ev.getX(idx);
                final float y = ev.getY(idx);
                final float dx = x - downX;
                final float dy = y - downY;
                lastY = y;
                if (y > maxY) maxY = y;

                // Any clear upward finger movement (scrolling down) or direction reversal disarms.
                if (dy < -disarmUpSlop || y < maxY - reversalDisarmSlop) {
                    disarmed = true;
                    return false;
                }

                // Horizontal swipes belong to the page (carousels, image strips, etc.).
                if (Math.abs(dx) > Math.max(touchSlop * 1.2f, dpF(14f))
                        && Math.abs(dx) > Math.max(0f, dy) * 1.15f) {
                    disarmed = true;
                    return false;
                }

                if (dy >= moveQuerySlop && firstDownwardMoveTime < 0L) {
                    firstDownwardMoveTime = ev.getEventTime();
                }

                // Wait for GeckoView InputResultDetail confirmation (with an override for fast
                // downward pulls unless ACTION_DOWN reported JS content handling that needs MOVE).
                final boolean confirmedSafe = (gotMoveDetail && detailSafe)
                        || (gotDownDetail && detailSafe && dy >= fastPullOverrideSlop)
                        || (!gotDownDetail && !gotMoveDetail && !downHandledContent && dy >= fastPullOverrideSlop);
                if (!confirmedSafe) {
                    return false;
                }

                if (dy > pullStartSlop
                        && dy > Math.abs(dx) * 1.35f
                        && y >= maxY - dpF(2f)) {
                    pulling = true;
                    pullStartY = Math.min(y, downY + pullStartSlop);
                    currentRawPull = Math.max(0f, y - pullStartY);
                    final ViewParent p = getParent();
                    if (p != null) p.requestDisallowInterceptTouchEvent(true);
                    updatePullVisual(currentRawPull);
                    return true;
                }
                return false;
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                disarmed = true;
                activePointerId = MotionEvent.INVALID_POINTER_ID;
                return pulling;

            default:
                return false;
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        if (!pulling) return super.onTouchEvent(ev);
        final int action = ev.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_POINTER_DOWN:
                pulling = false;
                disarmed = true;
                animateHideIndicator();
                return true;

            case MotionEvent.ACTION_POINTER_UP: {
                final int liftedIdx = ev.getActionIndex();
                if (ev.getPointerId(liftedIdx) == activePointerId) {
                    pulling = false;
                    disarmed = true;
                    animateHideIndicator();
                }
                return true;
            }

            case MotionEvent.ACTION_MOVE: {
                if (ev.getPointerCount() > 1 || !canPullNow()) {
                    pulling = false;
                    disarmed = true;
                    animateHideIndicator();
                    return true;
                }
                final int idx = ev.findPointerIndex(activePointerId);
                if (idx < 0) {
                    pulling = false;
                    disarmed = true;
                    animateHideIndicator();
                    return true;
                }
                currentRawPull = Math.max(0f, ev.getY(idx) - pullStartY);
                updatePullVisual(currentRawPull);
                return true;
            }

            case MotionEvent.ACTION_UP:
                pulling = false;
                disarmed = true;
                activePointerId = MotionEvent.INVALID_POINTER_ID;
                if (currentRawPull >= triggerDistance && canPullNow()) {
                    startRefreshing();
                } else {
                    animateHideIndicator();
                }
                return true;

            case MotionEvent.ACTION_CANCEL:
                pulling = false;
                disarmed = true;
                activePointerId = MotionEvent.INVALID_POINTER_ID;
                animateHideIndicator();
                return true;

            default:
                return true;
        }
    }

    private void updatePullVisual(float rawPull) {
        if (indicatorPill.getVisibility() != VISIBLE) {
            indicatorPill.animate().cancel();
            indicatorPill.setVisibility(VISIBLE);
        }
        arrowIcon.setVisibility(VISIBLE);
        spinner.setVisibility(GONE);

        final float progress = Math.min(1f, rawPull / triggerDistance);
        final float extraPull = Math.max(0f, rawPull - triggerDistance);
        final float effectivePull = rawPull <= triggerDistance
                ? rawPull
                : triggerDistance + extraPull * 0.55f;
        final float dampedDrop = (float) (maxDropPx * (1.0 - Math.exp(-effectivePull / (triggerDistance * 1.12f))));
        final float restStartY = -dpF(48f);
        indicatorPill.setTranslationY(restStartY + dampedDrop);
        indicatorPill.setAlpha(Math.min(1f, progress * 1.45f));

        final boolean ready = rawPull >= triggerDistance;
        final float overStretch = Math.min(0.05f, (extraPull / (triggerDistance * 3f)) * 0.05f);
        final float scale = 0.72f + 0.28f * progress + (ready ? overStretch : 0f);
        if (ready && !wasReady) {
            wasReady = true;
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            indicatorPill.animate().cancel();
            if (MotionPolish.animatorsEnabled()) {
                indicatorPill.setScaleX(1.07f);
                indicatorPill.setScaleY(1.07f);
                indicatorPill.animate()
                        .scaleX(scale)
                        .scaleY(scale)
                        .setDuration(140L)
                        .setInterpolator(MotionPolish.EMPHASIZED_DECELERATE)
                        .start();
            } else {
                indicatorPill.setScaleX(scale);
                indicatorPill.setScaleY(scale);
            }
        } else if (!ready) {
            if (wasReady) {
                wasReady = false;
                indicatorPill.animate().cancel();
            }
            indicatorPill.setScaleX(scale);
            indicatorPill.setScaleY(scale);
        }
        arrowIcon.setRotation(progress * 260f + (extraPull / triggerDistance) * 45f);

        if (lastStyledReady == null || lastStyledReady != ready) {
            lastStyledReady = ready;
            indicatorBg.setColor(ready ? 0xF5252529 : 0xEE18181A);
            indicatorBg.setStroke(dp(1), ready ? 0xAAFFFFFF : 0x44FFFFFF);
            arrowIcon.setImageTintList(ColorStateList.valueOf(ready ? Color.WHITE : 0xAAFFFFFF));
        }
    }

    private void startRefreshing() {
        refreshing = true;
        wasReady = false;
        lastStyledReady = null;
        indicatorPill.animate().cancel();
        indicatorPill.setVisibility(VISIBLE);
        arrowIcon.setVisibility(GONE);
        spinner.setVisibility(VISIBLE);
        indicatorBg.setColor(0xF5252529);
        indicatorBg.setStroke(dp(1), 0x88FFFFFF);

        indicatorPill.animate()
                .translationY(dpF(18f))
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(MotionPolish.animatorsEnabled() ? 220L : 0L)
                .setInterpolator(MotionPolish.SOFT_OVERSHOOT)
                .start();

        main.removeCallbacks(refreshTimeoutTask);
        main.postDelayed(refreshTimeoutTask, REFRESH_TIMEOUT_MS);

        if (refreshListener != null) refreshListener.onRefresh();
    }

    private void animateHideIndicator() {
        wasReady = false;
        indicatorPill.animate().cancel();
        indicatorPill.animate()
                .translationY(hiddenY)
                .alpha(0f)
                .scaleX(0.75f)
                .scaleY(0.75f)
                .setDuration(MotionPolish.animatorsEnabled() ? 170L : 0L)
                .setInterpolator(MotionPolish.EMPHASIZED_ACCELERATE)
                .withEndAction(() -> {
                    if (!pulling && !refreshing) {
                        indicatorPill.setVisibility(INVISIBLE);
                    }
                })
                .start();
    }

    @Override
    protected void onDetachedFromWindow() {
        main.removeCallbacks(refreshTimeoutTask);
        if (indicatorPill != null) {
            indicatorPill.animate().cancel();
        }
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDetachedFromWindow() {
        main.removeCallbacks(refreshTimeoutTask);
        if (indicatorPill != null) {
            indicatorPill.animate().cancel();
        }
        super.onDetachedFromWindow();
    }

    private int dp(int v) {
        return BrowserDialogs.dp(getContext(), v);
    }

    private float dpF(float v) {
        return v * getResources().getDisplayMetrics().density;
    }
}
