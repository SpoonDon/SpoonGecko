package com.spoongecko.browser;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.animation.Interpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Handles live drag-and-drop tab/group reordering, FLIP layout animations, auto-scroll,
 * drop-slot management, group hover highlights, and swipe-to-close gestures for {@link TabSwitcher}.
 */
final class TabSwitcherDrag {

    private static final Interpolator FLIP_INTERPOLATOR = MotionPolish.EMPHASIZED_DECELERATE;
    private static final long FLIP_DURATION_MS = 210L;

    private enum CardDropAction {
        NONE, REORDER_TAB, REORDER_GROUP, MOVE_PAST_GROUP, ADD_TO_GROUP
    }

    private final TabSwitcher switcher;
    private final Activity activity;
    private final TabManager tabManager;
    private final TabSwitcher.Host host;
    private final Handler handler;
    private final int touchSlop;
    private final int longPressTimeoutMs;

    private final Map<Tab, View> liveDragCardCache = new HashMap<>();

    private Tab draggingTab = null;
    private View draggingCardView = null;
    private View dropSlotView = null;
    private boolean dragSettling = false;
    private float dragCardStartLeft = 0f;
    private float dragCardStartTop = 0f;
    private int dragCardWidth = 0;
    private int dragCardHeight = 0;
    private float dragStartRawX = 0f;
    private float dragStartRawY = 0f;
    private float lastDragRawX = 0f;
    private float lastDragRawY = 0f;
    private boolean dragMovedOutsideOrigin = false;
    private boolean dragChangedOrder = false;
    private boolean pendingDragRefresh = false;
    private long lastLiveSwapMs = 0L;
    private String hoverTargetGroupId = null;
    private Tab hoverTargetTab = null;
    private boolean hoverUngroupBar = false;
    private ViewTreeObserver.OnPreDrawListener activeFlipListener = null;

    private int dragAutoScrollDelta = 0;
    private final Runnable dragAutoScrollRunnable = new Runnable() {
        @Override public void run() {
            final ScrollView scrollView = switcher.scrollView;
            if (draggingTab == null || dragSettling || scrollView == null || dragAutoScrollDelta == 0) {
                return;
            }
            scrollView.scrollBy(0, dragAutoScrollDelta);
            evaluateLiveDragTarget(lastDragRawX, lastDragRawY);
            handler.postDelayed(this, 16L);
        }
    };

    TabSwitcherDrag(TabSwitcher switcher) {
        this.switcher = switcher;
        this.activity = switcher.activity;
        this.tabManager = switcher.tabManager;
        this.host = switcher.host;
        this.handler = switcher.handler;
        this.touchSlop = switcher.touchSlop;
        this.longPressTimeoutMs = switcher.longPressTimeoutMs;
    }

    boolean isLiveDragActive() {
        return draggingTab != null && !dragSettling;
    }

    boolean isDraggingOrSettling() {
        return draggingTab != null || dragSettling;
    }

    boolean isDraggingTab() {
        return draggingTab != null;
    }

    void markPendingRefresh() {
        pendingDragRefresh = true;
    }

    void resetForShow() {
        draggingTab = null;
        pendingDragRefresh = false;
    }

    void resetOnDismiss() {
        handler.removeCallbacks(dragAutoScrollRunnable);
        draggingTab = null;
        draggingCardView = null;
        dropSlotView = null;
        dragSettling = false;
        pendingDragRefresh = false;
        liveDragCardCache.clear();
    }

    void detachCachedCards() {
        for (View cv : liveDragCardCache.values()) {
            if (cv != null && cv.getParent() instanceof ViewGroup) {
                ((ViewGroup) cv.getParent()).removeView(cv);
            }
        }
    }

    void clearDropSlotRef() {
        dropSlotView = null;
    }

    View getCachedCard(Tab tab) {
        return liveDragCardCache.get(tab);
    }

    void cacheCardIfDragging(Tab tab, View card) {
        if (draggingTab != null) {
            liveDragCardCache.put(tab, card);
        }
    }

    View obtainSlotIfDragging(Tab tab, int previewH, String groupId) {
        if (draggingTab == null || tab != draggingTab) return null;
        final int slotH = dragCardHeight > 0 ? dragCardHeight : (dp(49) + previewH);
        if (dropSlotView != null && dropSlotView.getParent() instanceof ViewGroup) {
            ((ViewGroup) dropSlotView.getParent()).removeView(dropSlotView);
        }
        if (dropSlotView == null) {
            dropSlotView = createDropSlotView(slotH);
        } else {
            final ViewGroup.LayoutParams slp = dropSlotView.getLayoutParams();
            if (slp != null && slp.height != slotH) {
                slp.height = slotH;
                dropSlotView.setLayoutParams(slp);
            }
        }
        switcher.cardParentGroupMap.put(dropSlotView, groupId);
        return dropSlotView;
    }

    private View createDropSlotView(int heightPx) {
        final FrameLayout slot = new FrameLayout(activity);
        slot.setBackgroundResource(R.drawable.bg_tab_drop_slot);
        slot.setMinimumHeight(heightPx);
        return slot;
    }

    View.OnTouchListener createSwipeToClose(Tab tab) {
        return new SwipeToClose(touchSlop, tab);
    }

    void onLiveDragTouchEvent(MotionEvent ev) {
        if (draggingTab == null || dragSettling) return;
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_MOVE:
                handleLiveDragMove(ev.getRawX(), ev.getRawY());
                break;
            case MotionEvent.ACTION_UP:
                handleLiveDragEnd(false);
                break;
            case MotionEvent.ACTION_CANCEL:
                handleLiveDragEnd(true);
                break;
            default:
                break;
        }
    }

    boolean startCardDrag(View cardView, Tab tab) {
        final TabSwitcherStage stageView = switcher.stageView;
        final FrameLayout dragOverlay = switcher.dragOverlay;
        final LinearLayout contentContainer = switcher.contentContainer;
        final ScrollView scrollView = switcher.scrollView;
        if (cardView == null || !cardView.isAttachedToWindow() || tab == null || switcher.selectionMode) {
            return false;
        }
        if (draggingTab != null || dragSettling || stageView == null
                || dragOverlay == null || contentContainer == null || scrollView == null) {
            return false;
        }
        if (!(cardView.getParent() instanceof ViewGroup)) return false;

        final int cardW = cardView.getWidth();
        final int cardH = cardView.getHeight();
        if (cardW <= 0 || cardH <= 0) return false;

        switcher.hideUndoBanner();
        cardView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);

        final ViewGroup parentRow = (ViewGroup) cardView.getParent();
        final int indexInRow = parentRow.indexOfChild(cardView);
        final ViewGroup.LayoutParams origLp = cardView.getLayoutParams();
        final String parentGroupId = switcher.cardParentGroupMap.get(cardView);

        final int[] cardLoc = new int[2];
        final int[] overlayLoc = new int[2];
        cardView.getLocationInWindow(cardLoc);
        dragOverlay.getLocationInWindow(overlayLoc);
        final float startLeft = (cardLoc[0] - overlayLoc[0]) - cardView.getTranslationX();
        final float startTop = (cardLoc[1] - overlayLoc[1]) - cardView.getTranslationY();

        draggingTab = tab;
        draggingCardView = cardView;
        dragSettling = false;
        dragCardWidth = cardW;
        dragCardHeight = cardH;
        dragCardStartLeft = startLeft;
        dragCardStartTop = startTop;
        dragStartRawX = stageView.getLastRawX();
        dragStartRawY = stageView.getLastRawY();
        if (dragStartRawX == 0f && dragStartRawY == 0f) {
            dragStartRawX = cardLoc[0] + cardW * 0.5f;
            dragStartRawY = cardLoc[1] + cardH * 0.5f;
        }
        lastDragRawX = dragStartRawX;
        lastDragRawY = dragStartRawY;
        dragMovedOutsideOrigin = false;
        dragChangedOrder = false;
        pendingDragRefresh = false;
        lastLiveSwapMs = 0L;
        hoverTargetGroupId = null;
        hoverTargetTab = null;
        hoverUngroupBar = false;

        liveDragCardCache.clear();
        liveDragCardCache.putAll(switcher.renderedCardViews);
        liveDragCardCache.remove(tab);
        switcher.renderedCardViews.remove(tab);
        switcher.cardParentGroupMap.remove(cardView);

        dropSlotView = createDropSlotView(cardH);
        switcher.cardParentGroupMap.put(dropSlotView, parentGroupId);

        final ViewGroup.LayoutParams slotLp;
        if (origLp instanceof LinearLayout.LayoutParams) {
            final LinearLayout.LayoutParams copied = new LinearLayout.LayoutParams((LinearLayout.LayoutParams) origLp);
            copied.height = cardH;
            slotLp = copied;
        } else {
            slotLp = new ViewGroup.LayoutParams(cardW, cardH);
        }

        parentRow.removeViewAt(indexInRow);
        parentRow.addView(dropSlotView, indexInRow, slotLp);

        cardView.animate().cancel();
        cardView.setPressed(false);
        cardView.setAlpha(1f);
        cardView.setElevation(dp(14));
        cardView.setForeground(activity.getDrawable(R.drawable.bg_tab_card_border_active));

        final FrameLayout.LayoutParams overlayLp = new FrameLayout.LayoutParams(
                cardW, cardH, Gravity.TOP | Gravity.START);
        dragOverlay.removeAllViews();
        dragOverlay.addView(cardView, overlayLp);
        cardView.setPivotX(cardW * 0.5f);
        cardView.setPivotY(cardH * 0.5f);
        cardView.setTranslationX(startLeft);
        cardView.setTranslationY(startTop);
        cardView.invalidate();
        dragOverlay.invalidate();
        cardView.post(() -> {
            if (draggingCardView == cardView && !dragSettling && cardView.isAttachedToWindow()) {
                cardView.animate()
                        .scaleX(1.04f)
                        .scaleY(1.04f)
                        .setDuration(130L)
                        .setInterpolator(FLIP_INTERPOLATOR)
                        .start();
            }
        });

        stageView.notifyDragStarted();

        if (switcher.newTabFab != null) switcher.newTabFab.setVisibility(View.GONE);
        if (switcher.dragBar != null && switcher.dragHint != null) {
            final boolean grouped = tab.groupId != null && tabManager.getGroupForTab(tab) != null;
            if (switcher.rearrangeMode || !switcher.isGroupsEnabled()) {
                switcher.dragHint.setText(R.string.tab_switcher_drag_hint_reorder);
            } else {
                switcher.dragHint.setText(grouped
                        ? R.string.tab_switcher_drag_hint_ungroup
                        : R.string.tab_switcher_drag_hint_group);
            }
            switcher.dragBar.setBackgroundResource(R.drawable.bg_glass_dialog);
            switcher.dragBar.setVisibility(View.VISIBLE);
        }
        return true;
    }

    private CardDropAction classifyCardDrop(Tab dragged, Tab targetTab) {
        if (dragged == null || targetTab == null || dragged == targetTab) return CardDropAction.NONE;
        final TabGroup draggedGroup = tabManager.getGroupForTab(dragged);
        final TabGroup targetGroup = tabManager.getGroupForTab(targetTab);
        if (draggedGroup != null && targetGroup != null && draggedGroup.id.equals(targetGroup.id)) {
            return CardDropAction.REORDER_TAB;
        }
        if (targetGroup == null) {
            if (switcher.rearrangeMode && draggedGroup != null) {
                return CardDropAction.REORDER_GROUP;
            }
            return CardDropAction.REORDER_TAB;
        }
        if (switcher.rearrangeMode) {
            return draggedGroup != null
                    ? CardDropAction.REORDER_GROUP : CardDropAction.MOVE_PAST_GROUP;
        }
        return switcher.isGroupsEnabled() ? CardDropAction.ADD_TO_GROUP : CardDropAction.REORDER_TAB;
    }

    private void handleLiveDragMove(float rawX, float rawY) {
        lastDragRawX = rawX;
        lastDragRawY = rawY;
        if (draggingCardView != null) {
            draggingCardView.setTranslationX(dragCardStartLeft + (rawX - dragStartRawX));
            draggingCardView.setTranslationY(dragCardStartTop + (rawY - dragStartRawY));
        }
        if (!dragMovedOutsideOrigin) {
            final float dx = rawX - dragStartRawX;
            final float dy = rawY - dragStartRawY;
            if (dx * dx + dy * dy > (float) (touchSlop * touchSlop * 4)) {
                dragMovedOutsideOrigin = true;
            }
        }
        evaluateLiveDragTarget(rawX, rawY);
        updateDragAutoScrollWindowY(rawY);
    }

    private void evaluateLiveDragTarget(float rawX, float rawY) {
        if (draggingTab == null || dragSettling) return;

        final View dragBar = switcher.dragBar;
        final ScrollView scrollView = switcher.scrollView;
        final boolean canUngroup = !switcher.rearrangeMode && switcher.isGroupsEnabled()
                && draggingTab.groupId != null && tabManager.getGroupForTab(draggingTab) != null;
        if (canUngroup && dragBar != null && dragBar.getVisibility() == View.VISIBLE
                && isPointInView(dragBar, rawX, rawY, dp(6))) {
            dragMovedOutsideOrigin = true;
            hoverUngroupBar = true;
            hoverTargetTab = null;
            setHoveredGroupHighlight(null);
            dragBar.setBackgroundResource(R.drawable.bg_glass_button_red);
            return;
        }
        if (hoverUngroupBar) {
            hoverUngroupBar = false;
            if (dragBar != null) dragBar.setBackgroundResource(R.drawable.bg_glass_dialog);
        }

        final Rect rect = new Rect();
        if (dropSlotView != null && dropSlotView.isAttachedToWindow()
                && getSettledWindowRect(dropSlotView, rect)) {
            if (rawX >= rect.left - dp(2) && rawX <= rect.right + dp(2)
                    && rawY >= rect.top - dp(2) && rawY <= rect.bottom + dp(2)) {
                hoverTargetTab = null;
                setHoveredGroupHighlight(null);
                return;
            }
        }

        // Only consider hits whose pointer lies near or inside the visible ScrollView area.
        if (scrollView != null && isPointInView(scrollView, rawX, rawY, dp(16))) {
            Tab hitCard = findSettledCardAt(rawX, rawY, rect);
            if (hitCard != null && hitCard != draggingTab) {
                final CardDropAction action = classifyCardDrop(draggingTab, hitCard);
                final long now = SystemClock.uptimeMillis();
                switch (action) {
                    case REORDER_TAB:
                        hoverTargetTab = null;
                        setHoveredGroupHighlight(null);
                        if (now - lastLiveSwapMs >= 95L && tabManager.reorderTab(draggingTab, hitCard)) {
                            lastLiveSwapMs = now;
                            dragChangedOrder = true;
                            dragMovedOutsideOrigin = true;
                            triggerLiveSwapFeedback();
                            relayoutDuringDragWithFlip();
                        }
                        return;
                    case ADD_TO_GROUP:
                        dragMovedOutsideOrigin = true;
                        hoverTargetTab = hitCard;
                        setHoveredGroupHighlight(draggingTab.isPrivate == hitCard.isPrivate
                                ? hitCard.groupId : null);
                        return;
                    case REORDER_GROUP:
                    case MOVE_PAST_GROUP:
                        hoverTargetTab = null;
                        setHoveredGroupHighlight(null);
                        tryLiveGroupOrCardBlockSwap(draggingTab, hitCard, rawY, now);
                        return;
                    default:
                        break;
                }
            }

            if (switcher.isGroupsEnabled()) {
                for (Map.Entry<String, View> entry : switcher.renderedGroupViews.entrySet()) {
                    final String gid = entry.getKey();
                    final View gView = entry.getValue();
                    if (gid == null || gView == null || !gView.isAttachedToWindow()) continue;
                    if (gid.equals(draggingTab.groupId)) continue;
                    if (!getSettledWindowRect(gView, rect)) continue;
                    if (rawX < rect.left || rawX > rect.right || rawY < rect.top || rawY > rect.bottom) {
                        continue;
                    }
                    final TabGroup tg = tabManager.getGroup(gid);
                    if (tg == null) continue;
                    dragMovedOutsideOrigin = true;
                    if (!switcher.rearrangeMode) {
                        hoverTargetTab = null;
                        setHoveredGroupHighlight(draggingTab.isPrivate == tg.isPrivate ? gid : null);
                    } else {
                        hoverTargetTab = null;
                        setHoveredGroupHighlight(null);
                        tryLiveGroupSectionSwap(draggingTab, gid, rawY, rect, SystemClock.uptimeMillis());
                    }
                    return;
                }
            }
        }

        hoverTargetTab = null;
        setHoveredGroupHighlight(null);
    }

    private Tab findSettledCardAt(float rawX, float rawY, Rect scratch) {
        Tab best = null;
        float bestDistSq = Float.MAX_VALUE;
        final float maxSlopDistSq = (float) dp(14) * dp(14);
        for (Map.Entry<Tab, View> entry : switcher.renderedCardViews.entrySet()) {
            final Tab candidate = entry.getKey();
            final View card = entry.getValue();
            if (candidate == null || candidate == draggingTab
                    || card == null || !card.isAttachedToWindow()) {
                continue;
            }
            if (!getSettledWindowRect(card, scratch)) continue;
            if (rawX >= scratch.left - dp(4) && rawX <= scratch.right + dp(4)
                    && rawY >= scratch.top - dp(4) && rawY <= scratch.bottom + dp(4)) {
                return candidate;
            }
            final float cx = Math.max(scratch.left, Math.min(rawX, scratch.right));
            final float cy = Math.max(scratch.top, Math.min(rawY, scratch.bottom));
            final float dx = rawX - cx;
            final float dy = rawY - cy;
            final float distSq = dx * dx + dy * dy;
            if (distSq <= maxSlopDistSq && distSq < bestDistSq) {
                bestDistSq = distSq;
                best = candidate;
            }
        }
        return best;
    }

    private void tryLiveGroupOrCardBlockSwap(Tab dragged, Tab targetTab, float rawY, long now) {
        if (now - lastLiveSwapMs < 220L) return;
        final TabGroup dg = tabManager.getGroupForTab(dragged);
        final TabGroup tg = tabManager.getGroupForTab(targetTab);
        if (tg != null) {
            final View gView = switcher.renderedGroupViews.get(tg.id);
            final Rect gRect = new Rect();
            if (gView != null && gView.isAttachedToWindow() && getSettledWindowRect(gView, gRect)) {
                tryLiveGroupSectionSwap(dragged, tg.id, rawY, gRect, now);
                return;
            }
        }
        if (dg == null) return;
        final View gView = switcher.renderedGroupViews.get(dg.id);
        final View tView = switcher.renderedCardViews.get(targetTab);
        final Rect gRect = new Rect();
        final Rect tRect = new Rect();
        if (gView == null || tView == null
                || !getSettledWindowRect(gView, gRect) || !getSettledWindowRect(tView, tRect)) {
            return;
        }
        final List<Tab> all = tabManager.getTabs();
        int dIdx = -1;
        for (int i = 0; i < all.size(); i++) {
            if (dg.id.equals(all.get(i).groupId)) {
                dIdx = i;
                break;
            }
        }
        final int tIdx = all.indexOf(targetTab);
        if (dIdx < 0 || tIdx < 0) return;
        final boolean movingDown = dIdx < tIdx;
        if (movingDown && rawY < tRect.centerY() - dp(8)) return;
        if (!movingDown && rawY > tRect.centerY() + dp(8)) return;
        if (tabManager.moveGroupToTab(dg.id, targetTab)) {
            lastLiveSwapMs = now;
            dragChangedOrder = true;
            dragMovedOutsideOrigin = true;
            triggerLiveSwapFeedback();
            relayoutDuringDragWithFlip();
        }
    }

    private void tryLiveGroupSectionSwap(Tab dragged, String targetGroupId,
                                         float rawY, Rect targetRect, long now) {
        if (now - lastLiveSwapMs < 220L) return;
        final TabGroup dg = tabManager.getGroupForTab(dragged);
        final List<Tab> all = tabManager.getTabs();
        int dIdx = dg != null ? -1 : all.indexOf(dragged);
        int tIdx = -1;
        for (int i = 0; i < all.size(); i++) {
            final String gid = all.get(i).groupId;
            if (dg != null && dIdx < 0 && dg.id.equals(gid)) dIdx = i;
            if (tIdx < 0 && targetGroupId.equals(gid)) tIdx = i;
        }
        if (dIdx < 0 || tIdx < 0) return;
        final boolean movingDown = dIdx < tIdx;
        final int centerY = targetRect.centerY();
        if (movingDown && rawY < centerY - dp(8)) return;
        if (!movingDown && rawY > centerY + dp(8)) return;

        final boolean moved = dg != null
                ? tabManager.reorderGroup(dg.id, targetGroupId)
                : tabManager.moveTabPastGroup(dragged, targetGroupId);
        if (moved) {
            lastLiveSwapMs = now;
            dragChangedOrder = true;
            dragMovedOutsideOrigin = true;
            triggerLiveSwapFeedback();
            relayoutDuringDragWithFlip();
        }
    }

    private void triggerLiveSwapFeedback() {
        if (draggingCardView != null) {
            draggingCardView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        }
    }

    private void setHoveredGroupHighlight(String groupId) {
        if (groupId == null ? hoverTargetGroupId == null : groupId.equals(hoverTargetGroupId)) {
            return;
        }
        if (hoverTargetGroupId != null) {
            final TabGroup prevGroup = tabManager.getGroup(hoverTargetGroupId);
            final GradientDrawable prevBg = switcher.renderedGroupBgs.get(hoverTargetGroupId);
            final View prevView = switcher.renderedGroupViews.get(hoverTargetGroupId);
            if (prevBg != null && prevGroup != null) {
                prevBg.setStroke(Math.max(1, dp(1)), prevGroup.fillColor(0x66));
            }
            if (prevView != null) {
                prevView.animate().scaleX(1f).scaleY(1f).setDuration(110L).start();
            }
        }
        hoverTargetGroupId = groupId;
        if (groupId != null) {
            final TabGroup nextGroup = tabManager.getGroup(groupId);
            final GradientDrawable nextBg = switcher.renderedGroupBgs.get(groupId);
            final View nextView = switcher.renderedGroupViews.get(groupId);
            if (nextBg != null && nextGroup != null) {
                nextBg.setStroke(Math.max(2, dp(2)), nextGroup.fillColor(0xEE));
            }
            if (nextView != null) {
                nextView.animate().scaleX(1.015f).scaleY(1.015f).setDuration(110L).start();
            }
        }
    }

    private void relayoutDuringDragWithFlip() {
        final LinearLayout contentContainer = switcher.contentContainer;
        final ScrollView scrollView = switcher.scrollView;
        if (contentContainer == null || scrollView == null || draggingTab == null) return;
        if (activeFlipListener != null) {
            final ViewTreeObserver vto = contentContainer.getViewTreeObserver();
            if (vto.isAlive()) vto.removeOnPreDrawListener(activeFlipListener);
            activeFlipListener = null;
        }

        final int savedScrollY = scrollView.getScrollY();
        final Map<String, Rect> oldGroupRects = snapshotRects(switcher.renderedGroupViews, true);
        final Map<Tab, Rect> oldCardRects = snapshotRects(switcher.renderedCardViews, true);
        final Rect oldSlotRect = new Rect();
        final boolean hadOldSlot = dropSlotView != null && dropSlotView.isAttachedToWindow();
        if (hadOldSlot) {
            getLiveWindowRect(dropSlotView, oldSlotRect);
            dropSlotView.animate().cancel();
            dropSlotView.setTranslationX(0f);
            dropSlotView.setTranslationY(0f);
        }

        switcher.grid.rebuildContentInternal(true);

        final ViewTreeObserver observer = contentContainer.getViewTreeObserver();
        if (!observer.isAlive()) return;
        final ViewTreeObserver.OnPreDrawListener listener = new ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                final LinearLayout cc = switcher.contentContainer;
                final ScrollView sv = switcher.scrollView;
                if (cc != null) {
                    final ViewTreeObserver vto = cc.getViewTreeObserver();
                    if (vto.isAlive()) vto.removeOnPreDrawListener(this);
                }
                if (activeFlipListener == this) activeFlipListener = null;
                if (cc == null || sv == null || draggingTab == null) {
                    return true;
                }

                sv.setScrollY(savedScrollY);

                // Measure ALL new layout positions while every view is untranslated.
                final Map<String, Rect> newGroupRects = snapshotRects(switcher.renderedGroupViews, false);
                final Map<Tab, Rect> newCardRects = snapshotRects(switcher.renderedCardViews, false);
                final Rect newSlotRect = new Rect();
                final boolean hasNewSlot = dropSlotView != null && dropSlotView.isAttachedToWindow();
                if (hasNewSlot) {
                    getLiveWindowRect(dropSlotView, newSlotRect);
                }

                final Map<String, Integer> groupDx = new HashMap<>();
                final Map<String, Integer> groupDy = new HashMap<>();
                for (Map.Entry<String, Rect> entry : newGroupRects.entrySet()) {
                    final String gid = entry.getKey();
                    final Rect oldR = oldGroupRects.get(gid);
                    final View gv = switcher.renderedGroupViews.get(gid);
                    if (oldR == null || gv == null) continue;
                    final int dx = oldR.left - entry.getValue().left;
                    final int dy = oldR.top - entry.getValue().top;
                    groupDx.put(gid, dx);
                    groupDy.put(gid, dy);
                    if (dx != 0 || dy != 0) animateFlip(gv, dx, dy);
                }

                for (Map.Entry<Tab, Rect> entry : newCardRects.entrySet()) {
                    final Rect oldR = oldCardRects.get(entry.getKey());
                    final View cv = switcher.renderedCardViews.get(entry.getKey());
                    if (oldR == null || cv == null) continue;
                    animateChildFlip(cv, oldR, entry.getValue(), groupDx, groupDy);
                }

                if (hadOldSlot && hasNewSlot && dropSlotView != null) {
                    animateChildFlip(dropSlotView, oldSlotRect, newSlotRect, groupDx, groupDy);
                }
                return true;
            }
        };
        activeFlipListener = listener;
        observer.addOnPreDrawListener(listener);
    }

    private static <K> Map<K, Rect> snapshotRects(Map<K, View> views, boolean resetTranslation) {
        final Map<K, Rect> rects = new HashMap<>();
        for (Map.Entry<K, View> entry : views.entrySet()) {
            final View v = entry.getValue();
            if (v != null && v.isAttachedToWindow()) {
                final Rect r = new Rect();
                getLiveWindowRect(v, r);
                rects.put(entry.getKey(), r);
                if (resetTranslation) {
                    v.animate().cancel();
                    v.setTranslationX(0f);
                    v.setTranslationY(0f);
                }
            }
        }
        return rects;
    }

    private void animateChildFlip(View v, Rect oldR, Rect newR,
                                  Map<String, Integer> groupDx, Map<String, Integer> groupDy) {
        final String parentGid = switcher.cardParentGroupMap.get(v);
        final Integer pdx = parentGid != null ? groupDx.get(parentGid) : null;
        final Integer pdy = parentGid != null ? groupDy.get(parentGid) : null;
        final float dx = (oldR.left - newR.left) - (pdx != null ? pdx : 0);
        final float dy = (oldR.top - newR.top) - (pdy != null ? pdy : 0);
        if (Math.abs(dx) >= 1f || Math.abs(dy) >= 1f) {
            animateFlip(v, dx, dy);
        }
    }

    private static void animateFlip(View v, float dx, float dy) {
        v.setTranslationX(dx);
        v.setTranslationY(dy);
        v.animate().translationX(0f).translationY(0f)
                .setDuration(FLIP_DURATION_MS)
                .setInterpolator(FLIP_INTERPOLATOR)
                .start();
    }

    private static void getLiveWindowRect(View view, Rect out) {
        final int[] loc = new int[2];
        view.getLocationInWindow(loc);
        out.set(loc[0], loc[1], loc[0] + view.getWidth(), loc[1] + view.getHeight());
    }

    private boolean getSettledWindowRect(View view, Rect out) {
        if (view == null || !view.isAttachedToWindow()) return false;
        final int[] loc = new int[2];
        view.getLocationInWindow(loc);
        float tx = view.getTranslationX();
        float ty = view.getTranslationY();
        final String parentGid = switcher.cardParentGroupMap.get(view);
        if (parentGid != null) {
            final View gv = switcher.renderedGroupViews.get(parentGid);
            if (gv != null) {
                tx += gv.getTranslationX();
                ty += gv.getTranslationY();
            }
        }
        final int left = Math.round(loc[0] - tx);
        final int top = Math.round(loc[1] - ty);
        out.set(left, top, left + view.getWidth(), top + view.getHeight());
        return true;
    }

    private static boolean isPointInView(View view, float rawX, float rawY, int slopPx) {
        if (view == null || !view.isAttachedToWindow()) return false;
        final int[] loc = new int[2];
        view.getLocationInWindow(loc);
        return rawX >= loc[0] - slopPx && rawX <= loc[0] + view.getWidth() + slopPx
                && rawY >= loc[1] - slopPx && rawY <= loc[1] + view.getHeight() + slopPx;
    }

    private void updateDragAutoScrollWindowY(float rawY) {
        final ScrollView scrollView = switcher.scrollView;
        if (scrollView == null || !scrollView.isAttachedToWindow()) return;
        final int[] scrollLoc = new int[2];
        scrollView.getLocationInWindow(scrollLoc);
        final float yInScroll = rawY - scrollLoc[1];
        final int zone = dp(64);
        final int h = scrollView.getHeight();
        int delta = 0;
        if (h > zone * 2) {
            if (yInScroll < zone) {
                delta = -dp(12);
            } else if (yInScroll > h - zone) {
                delta = dp(12);
            }
        }
        if (delta == dragAutoScrollDelta) return;
        dragAutoScrollDelta = delta;
        handler.removeCallbacks(dragAutoScrollRunnable);
        if (delta != 0) {
            handler.post(dragAutoScrollRunnable);
        }
    }

    private void stopDragAutoScroll() {
        dragAutoScrollDelta = 0;
        handler.removeCallbacks(dragAutoScrollRunnable);
    }

    private void handleLiveDragEnd(boolean cancelled) {
        if (draggingTab == null || dragSettling) return;
        dragSettling = true;
        stopDragAutoScroll();

        final Tab finishedTab = draggingTab;
        final View lifted = draggingCardView;
        final boolean movedOutside = dragMovedOutsideOrigin;
        final boolean changedOrder = dragChangedOrder;
        final boolean dropUngroup = !cancelled && hoverUngroupBar;
        final String dropGroupId = !cancelled && !dropUngroup ? hoverTargetGroupId : null;
        final Tab dropTargetTab = !cancelled && !dropUngroup ? hoverTargetTab : null;

        setHoveredGroupHighlight(null);
        if (switcher.dragBar != null) {
            switcher.dragBar.setBackgroundResource(R.drawable.bg_glass_dialog);
        }

        final FrameLayout dragOverlay = switcher.dragOverlay;
        if (lifted == null || dragOverlay == null) {
            finalizeLiveDragState(finishedTab, movedOutside, changedOrder, !cancelled);
            return;
        }

        if (dropGroupId != null && !switcher.rearrangeMode && switcher.isGroupsEnabled()) {
            final TabGroup targetGroup = tabManager.getGroup(dropGroupId);
            if (targetGroup != null) {
                if (finishedTab.isPrivate != targetGroup.isPrivate) {
                    Toast.makeText(activity, R.string.tab_group_mix_blocked, Toast.LENGTH_SHORT).show();
                } else {
                    final View targetAnchor = dropTargetTab != null
                            ? switcher.renderedCardViews.get(dropTargetTab)
                            : switcher.renderedGroupViews.get(dropGroupId);
                    final int[] anchorLoc = new int[2];
                    final int[] overlayLoc = new int[2];
                    dragOverlay.getLocationInWindow(overlayLoc);
                    float targetX = dragCardStartLeft;
                    float targetY = dragCardStartTop;
                    if (targetAnchor != null && targetAnchor.isAttachedToWindow()) {
                        targetAnchor.getLocationInWindow(anchorLoc);
                        targetX = (anchorLoc[0] - overlayLoc[0])
                                + (targetAnchor.getWidth() - lifted.getWidth()) * 0.5f;
                        targetY = (anchorLoc[1] - overlayLoc[1])
                                + (targetAnchor.getHeight() - lifted.getHeight()) * 0.5f;
                    }
                    lifted.animate()
                            .translationX(targetX)
                            .translationY(targetY)
                            .scaleX(0.92f)
                            .scaleY(0.92f)
                            .alpha(0.75f)
                            .setDuration(150L)
                            .setInterpolator(FLIP_INTERPOLATOR)
                            .withEndAction(() -> {
                                final boolean added = dropTargetTab != null
                                        ? tabManager.addTabToGroup(finishedTab, targetGroup.id, dropTargetTab)
                                        : tabManager.addTabToGroup(finishedTab, targetGroup.id);
                                finalizeLiveDragState(finishedTab, movedOutside, changedOrder || added, false);
                            })
                            .start();
                    return;
                }
            }
        }

        boolean didChange = changedOrder;
        if (dropUngroup) {
            tabManager.removeTabFromGroup(finishedTab);
            host.tabsEdited();
            didChange = true;
            relayoutDuringDragWithFlip();
        }
        final boolean finalDidChange = didChange;

        final Runnable settleRun = () -> {
            final FrameLayout overlay = switcher.dragOverlay;
            if (draggingCardView != lifted || !dragSettling || overlay == null) return;
            float targetX = dragCardStartLeft;
            float targetY = dragCardStartTop;
            if (dropSlotView != null && dropSlotView.isAttachedToWindow()) {
                final int[] slotLoc = new int[2];
                final int[] overlayLoc = new int[2];
                dropSlotView.getLocationInWindow(slotLoc);
                overlay.getLocationInWindow(overlayLoc);
                targetX = (slotLoc[0] - overlayLoc[0])
                        + (dropSlotView.getWidth() - lifted.getWidth()) * 0.5f;
                targetY = slotLoc[1] - overlayLoc[1];
            }
            lifted.animate()
                    .translationX(targetX)
                    .translationY(targetY)
                    .scaleX(1f)
                    .scaleY(1f)
                    .alpha(1f)
                    .setDuration(150L)
                    .setInterpolator(FLIP_INTERPOLATOR)
                    .withEndAction(() -> finalizeLiveDragState(
                            finishedTab, movedOutside, finalDidChange, !cancelled))
                    .start();
        };

        if (dropUngroup && dropSlotView != null) {
            dropSlotView.post(settleRun);
        } else {
            settleRun.run();
        }
    }

    private void finalizeLiveDragState(Tab finishedTab, boolean movedOutside,
                                       boolean changedOrder, boolean allowLongPressMenu) {
        endLiveDragImmediate();
        if (changedOrder) {
            host.tabsEdited();
        }
        switcher.refresh();
        if (allowLongPressMenu && !movedOutside && !changedOrder
                && finishedTab != null && !switcher.rearrangeMode) {
            switcher.menus.openTabCardActions(finishedTab);
        }
    }

    void endLiveDragImmediate() {
        stopDragAutoScroll();
        if (switcher.contentContainer != null && activeFlipListener != null) {
            final ViewTreeObserver vto = switcher.contentContainer.getViewTreeObserver();
            if (vto.isAlive()) vto.removeOnPreDrawListener(activeFlipListener);
        }
        activeFlipListener = null;
        setHoveredGroupHighlight(null);
        if (draggingCardView != null) {
            draggingCardView.animate().cancel();
            draggingCardView.setElevation(0f);
            draggingCardView.setScaleX(1f);
            draggingCardView.setScaleY(1f);
            draggingCardView.setAlpha(1f);
            draggingCardView.setTranslationX(0f);
            draggingCardView.setTranslationY(0f);
        }
        if (switcher.dragOverlay != null) {
            switcher.dragOverlay.removeAllViews();
        }
        for (View cv : liveDragCardCache.values()) {
            if (cv != null) {
                cv.animate().cancel();
                cv.setTranslationX(0f);
                cv.setTranslationY(0f);
            }
        }
        liveDragCardCache.clear();
        for (View gv : switcher.renderedGroupViews.values()) {
            if (gv != null) {
                gv.animate().cancel();
                gv.setTranslationX(0f);
                gv.setTranslationY(0f);
                gv.setScaleX(1f);
                gv.setScaleY(1f);
            }
        }
        if (dropSlotView != null) {
            dropSlotView.animate().cancel();
            if (dropSlotView.getParent() instanceof ViewGroup) {
                ((ViewGroup) dropSlotView.getParent()).removeView(dropSlotView);
            }
        }
        draggingTab = null;
        draggingCardView = null;
        dropSlotView = null;
        dragSettling = false;
        dragCardWidth = 0;
        dragCardHeight = 0;
        dragMovedOutsideOrigin = false;
        dragChangedOrder = false;
        pendingDragRefresh = false;
        hoverTargetTab = null;
        hoverUngroupBar = false;

        if (switcher.dragBar != null) {
            switcher.dragBar.setBackgroundResource(R.drawable.bg_glass_dialog);
            if (switcher.rearrangeMode && !switcher.selectionMode) {
                if (switcher.dragHint != null) {
                    switcher.dragHint.setText(R.string.tab_switcher_rearrange_hint);
                }
                switcher.dragBar.setVisibility(View.VISIBLE);
            } else {
                switcher.dragBar.setVisibility(View.GONE);
            }
        }
        if (switcher.newTabFab != null) {
            switcher.newTabFab.setVisibility(
                    (switcher.selectionMode || switcher.rearrangeMode) ? View.GONE : View.VISIBLE);
        }
    }

    /**
     * Horizontal swipe closes a tab (outside selection/rearrange mode), long-press drags to
     * rearrange (or in rearrange mode horizontal drag immediately rearranges without closing).
     */
    private final class SwipeToClose implements View.OnTouchListener {
        private final int slop;
        private final Tab tab;
        private float downX;
        private float downY;
        private boolean dragging;
        private boolean longPressed;
        private View activeView;
        private final Runnable longPressRunnable = new Runnable() {
            @Override
            public void run() {
                if (activeView == null || !activeView.isAttachedToWindow()) return;
                if (dragging || switcher.selectionMode) return;
                longPressed = true;
                final View card = activeView;
                activeView = null;
                if (!switcher.rearrangeMode && !switcher.isGroupsEnabled() && tabManager.count() <= 1) {
                    card.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                    switcher.menus.openTabCardActions(tab);
                    return;
                }
                if (!startCardDrag(card, tab) && !switcher.rearrangeMode) {
                    switcher.menus.openTabCardActions(tab);
                }
            }
        };

        SwipeToClose(int slop, Tab tab) {
            this.slop = slop;
            this.tab = tab;
        }

        private void cancelLongPressTimer() {
            handler.removeCallbacks(longPressRunnable);
        }

        @Override
        public boolean onTouch(View v, MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = e.getRawX();
                    downY = e.getRawY();
                    dragging = false;
                    longPressed = false;
                    activeView = v;
                    cancelLongPressTimer();
                    if (!switcher.selectionMode) {
                        handler.postDelayed(longPressRunnable, Math.min(350L, longPressTimeoutMs));
                    }
                    return true;
                case MotionEvent.ACTION_POINTER_DOWN:
                    cancelLongPressTimer();
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    final float dx = e.getRawX() - downX;
                    final float dy = e.getRawY() - downY;
                    if (Math.abs(dx) > slop || Math.abs(dy) > slop) {
                        cancelLongPressTimer();
                    }
                    if (longPressed) return true;
                    if (switcher.rearrangeMode && !switcher.selectionMode) {
                        if (Math.abs(dx) > slop * 0.75f && Math.abs(dx) > Math.abs(dy)) {
                            longPressed = true;
                            activeView = null;
                            final ViewParent p = v.getParent();
                            if (p != null) p.requestDisallowInterceptTouchEvent(true);
                            startCardDrag(v, tab);
                        }
                        return true;
                    }
                    if (!switcher.selectionMode && !dragging && Math.abs(dx) > slop && Math.abs(dx) > Math.abs(dy)) {
                        dragging = true;
                        final ViewParent p = v.getParent();
                        if (p != null) p.requestDisallowInterceptTouchEvent(true);
                    }
                    if (dragging) {
                        v.setTranslationX(dx);
                        v.setAlpha(Math.max(0.2f, 1f - Math.abs(dx) / Math.max(1, v.getWidth())));
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP: {
                    cancelLongPressTimer();
                    final float dx = e.getRawX() - downX;
                    final float dy = e.getRawY() - downY;
                    if (dragging) {
                        if (Math.abs(dx) > v.getWidth() * 0.4f) flingAway(v, dx > 0);
                        else settle(v);
                    } else if (!longPressed && Math.abs(dx) <= slop && Math.abs(dy) <= slop) {
                        v.performClick();
                    }
                    dragging = false;
                    activeView = null;
                    return true;
                }
                case MotionEvent.ACTION_CANCEL:
                    cancelLongPressTimer();
                    if (dragging) settle(v);
                    dragging = false;
                    longPressed = false;
                    activeView = null;
                    return true;
                default:
                    return false;
            }
        }

        private void flingAway(View v, boolean toRight) {
            final Dialog expectedDialog = switcher.getDialog();
            v.setEnabled(false);
            v.setOnTouchListener(null);
            final float off = v.getWidth() * (toRight ? 1.2f : -1.2f);
            v.animate().translationX(off).alpha(0f).setDuration(140)
                    .withEndAction(() -> {
                        if (switcher.getDialog() == expectedDialog
                                && expectedDialog != null && expectedDialog.isShowing()) {
                            switcher.closeTab(tab);
                        }
                    }).start();
        }

        private void settle(View v) {
            v.animate().translationX(0f).alpha(1f).setDuration(120).start();
        }
    }

    private int dp(int v) {
        return switcher.dp(v);
    }
}
