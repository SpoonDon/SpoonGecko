package com.spoongecko.browser;

import android.app.Activity;
import android.os.Handler;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.widget.Toast;

import org.mozilla.geckoview.GeckoPreferenceController;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoView;

/**
 * Coordinates script-assisted text selection carets and synthetic long-press
 * fallback for {@link MainActivity}.
 */
final class MainActivitySelection {

    private static final String PREF_SCRIPT_CHANGE_UPDATE_MODE =
            "layout.accessiblecaret.script_change_update_mode";

    interface Host {
        boolean isUsable();
        GeckoView getGeckoView();
        Tab getActiveTab();
        DragDropController getDragDrop();
        BrowserDialogs getDialogs();
        void searchSelectedText(String text);
    }

    private final Activity activity;
    private final Handler uiHandler;
    private final Host host;

    private Runnable pendingSyntheticLongPressStart;
    private Runnable pendingSyntheticLongPressUp;
    private Runnable pendingSelectTextStep;
    private Runnable pendingSelectTextFallback;
    private Runnable pendingRestoreCaretPrefTask;
    private long selectTextAttemptSeq = 0L;
    private long waitingSelectionAttemptId = 0L;
    private GeckoSession waitingSelectionSession;
    private boolean scriptCaretPrefModified = false;
    private boolean dispatchingSyntheticTouch = false;
    private boolean syntheticTouchDown = false;
    private long syntheticTouchDownTime = 0L;
    private float syntheticTouchX = 0f;
    private float syntheticTouchY = 0f;

    MainActivitySelection(Activity activity, Handler uiHandler, Host host) {
        this.activity = activity;
        this.uiHandler = uiHandler;
        this.host = host;
    }

    boolean isDispatchingSyntheticTouch() {
        return dispatchingSyntheticTouch;
    }

    void handleNativeSelectionActionShown(GeckoSession session) {
        if (waitingSelectionAttemptId != 0L && session == waitingSelectionSession) {
            onNativeSelectionActionShown();
        }
    }

    void onSelectTextAt(int screenX, int screenY, String fallbackText) {
        final GeckoView geckoView = host.getGeckoView();
        if (!host.isUsable() || geckoView == null || !geckoView.isAttachedToWindow()) {
            return;
        }
        final Tab active = host.getActiveTab();
        if (active == null || active.session == null || !active.session.isOpen()) {
            return;
        }
        final int[] onScreen = new int[2];
        geckoView.getLocationOnScreen(onScreen);
        final int w = Math.max(1, geckoView.getWidth());
        final int h = Math.max(1, geckoView.getHeight());
        final float localX = Math.max(1f, Math.min(w - 1f, screenX - onScreen[0]));
        final float localY = Math.max(1f, Math.min(h - 1f, screenY - onScreen[1]));
        final float xRatio = Math.max(0f, Math.min(1f, localX / w));
        final float yRatio = Math.max(0f, Math.min(1f, localY / h));

        final Runnable fallback = () -> {
            if (!host.isUsable()) return;
            final BrowserDialogs dialogs = host.getDialogs();
            if (!TextUtils.isEmpty(fallbackText) && dialogs != null) {
                dialogs.showSelectableTextDialog(fallbackText,
                        () -> host.searchSelectedText(fallbackText));
            } else {
                Toast.makeText(activity, "No selectable text here", Toast.LENGTH_SHORT).show();
            }
        };

        final DragDropController dragDrop = host.getDragDrop();
        if (dragDrop == null) {
            fallback.run();
            return;
        }

        cancelSyntheticLongPress();
        final long attemptId = ++selectTextAttemptSeq;
        waitingSelectionAttemptId = attemptId;
        waitingSelectionSession = active.session;

        final boolean[] stepStarted = {false};
        final Runnable beginStep = new Runnable() {
            @Override
            public void run() {
                if (stepStarted[0]) return;
                stepStarted[0] = true;
                uiHandler.removeCallbacks(this);
                final GeckoView gv = host.getGeckoView();
                if (gv != null) gv.removeCallbacks(this);
                if (!host.isUsable()
                        || gv == null || !gv.isAttachedToWindow()
                        || host.getActiveTab() != active
                        || waitingSelectionAttemptId != attemptId) {
                    return;
                }
                gv.requestFocus();
                active.session.setFocused(true);

                dragDrop.prepareTextSelect(active.session, xRatio, yRatio, true, result -> {
                    final GeckoView gvNow = host.getGeckoView();
                    if (!host.isUsable()
                            || gvNow == null
                            || host.getActiveTab() != active
                            || waitingSelectionAttemptId != attemptId) {
                        return;
                    }
                    if (result == null || !result.armed) {
                        waitingSelectionAttemptId = 0L;
                        waitingSelectionSession = null;
                        scheduleRestoreScriptCaretPref(0L);
                        fallback.run();
                        return;
                    }

                    final int curW = Math.max(1, gvNow.getWidth());
                    final int curH = Math.max(1, gvNow.getHeight());
                    final float targetX = result.hasExactPoint
                            ? Math.max(1f, Math.min(curW - 1f, result.exactXRatio * curW))
                            : localX;
                    final float targetY = result.hasExactPoint
                            ? Math.max(1f, Math.min(curH - 1f, result.exactYRatio * curH))
                            : localY;

                    if (result.selected) {
                        // Wait briefly for GeckoView AccessibleCaret + ShowSelectionAction from JS selection;
                        // if the native selection toolbar does not appear, fall through to synthetic long-press.
                        pendingSelectTextStep = () -> {
                            pendingSelectTextStep = null;
                            if (waitingSelectionAttemptId != attemptId
                                    || !host.isUsable()
                                    || host.getActiveTab() != active) {
                                return;
                            }
                            scheduleRestoreScriptCaretPref(0L);
                            dragDrop.clearTextSelection(active.session);
                            pendingSelectTextStep = () -> {
                                pendingSelectTextStep = null;
                                if (waitingSelectionAttemptId != attemptId) return;
                                startSyntheticLongPress(active, targetX, targetY, attemptId, fallback);
                            };
                            uiHandler.postDelayed(pendingSelectTextStep, 40L);
                        };
                        uiHandler.postDelayed(pendingSelectTextStep, 240L);
                    } else {
                        scheduleRestoreScriptCaretPref(0L);
                        startSyntheticLongPress(active, targetX, targetY, attemptId, fallback);
                    }
                });
            }
        };

        enableScriptSelectionCarets(() -> uiHandler.post(() -> {
            if (waitingSelectionAttemptId != attemptId || stepStarted[0]) return;
            final GeckoView gv = host.getGeckoView();
            if (gv != null) gv.postDelayed(beginStep, 35L);
            else uiHandler.postDelayed(beginStep, 35L);
        }));
        pendingSelectTextStep = beginStep;
        uiHandler.postDelayed(beginStep, 120L);
    }

    private void startSyntheticLongPress(Tab active, float localX, float localY,
                                         long attemptId, Runnable fallback) {
        final GeckoView geckoView = host.getGeckoView();
        if (!host.isUsable()
                || geckoView == null || !geckoView.isAttachedToWindow()
                || host.getActiveTab() != active
                || waitingSelectionAttemptId != attemptId) {
            return;
        }
        pendingSyntheticLongPressStart = () -> {
            pendingSyntheticLongPressStart = null;
            final GeckoView gv = host.getGeckoView();
            if (!host.isUsable()
                    || gv == null || !gv.isAttachedToWindow()
                    || host.getActiveTab() != active
                    || waitingSelectionAttemptId != attemptId) {
                return;
            }
            gv.requestFocus();
            active.session.setFocused(true);

            final int[] onScreen = new int[2];
            gv.getLocationOnScreen(onScreen);
            final long downTime = SystemClock.uptimeMillis();
            syntheticTouchDownTime = downTime;
            syntheticTouchX = localX;
            syntheticTouchY = localY;
            syntheticTouchDown = true;

            final MotionEvent down = obtainFingerTouchEvent(
                    downTime, downTime, MotionEvent.ACTION_DOWN, localX, localY, onScreen);
            dispatchingSyntheticTouch = true;
            try {
                gv.dispatchTouchEvent(down);
            } finally {
                dispatchingSyntheticTouch = false;
                down.recycle();
            }

            final long holdMs = Math.max(ViewConfiguration.getLongPressTimeout() + 250L, 750L);
            pendingSyntheticLongPressUp = () -> {
                pendingSyntheticLongPressUp = null;
                if (!syntheticTouchDown) return;
                syntheticTouchDown = false;
                final GeckoView gvUp = host.getGeckoView();
                if (!host.isUsable() || gvUp == null || !gvUp.isAttachedToWindow()) {
                    return;
                }
                final int[] upOnScreen = new int[2];
                gvUp.getLocationOnScreen(upOnScreen);
                final MotionEvent up = obtainFingerTouchEvent(
                        downTime, downTime + holdMs, MotionEvent.ACTION_UP,
                        localX, localY, upOnScreen);
                dispatchingSyntheticTouch = true;
                try {
                    gvUp.dispatchTouchEvent(up);
                } finally {
                    dispatchingSyntheticTouch = false;
                    up.recycle();
                }
            };
            uiHandler.postDelayed(pendingSyntheticLongPressUp, holdMs);

            pendingSelectTextFallback = () -> {
                pendingSelectTextFallback = null;
                if (waitingSelectionAttemptId != attemptId) return;
                waitingSelectionAttemptId = 0L;
                waitingSelectionSession = null;
                scheduleRestoreScriptCaretPref(0L);
                fallback.run();
            };
            uiHandler.postDelayed(pendingSelectTextFallback, holdMs + 350L);
        };
        geckoView.post(pendingSyntheticLongPressStart);
    }

    private static MotionEvent obtainFingerTouchEvent(long downTime, long eventTime, int action,
                                                      float localX, float localY, int[] onScreen) {
        final int offX = onScreen != null ? onScreen[0] : 0;
        final int offY = onScreen != null ? onScreen[1] : 0;
        final MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[1];
        props[0] = new MotionEvent.PointerProperties();
        props[0].id = 0;
        props[0].toolType = MotionEvent.TOOL_TYPE_FINGER;

        final MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[1];
        coords[0] = new MotionEvent.PointerCoords();
        coords[0].x = offX + localX;
        coords[0].y = offY + localY;
        coords[0].pressure = 1.0f;
        coords[0].size = 0.1f;
        coords[0].touchMajor = 24f;
        coords[0].touchMinor = 24f;

        final MotionEvent ev = MotionEvent.obtain(
                downTime, eventTime, action,
                1, props, coords,
                0, 0, 1.0f, 1.0f, 0, 0,
                InputDevice.SOURCE_TOUCHSCREEN, 0);
        if (offX != 0 || offY != 0) {
            ev.offsetLocation(-offX, -offY);
        }
        return ev;
    }

    private void onNativeSelectionActionShown() {
        final GeckoView geckoView = host.getGeckoView();
        waitingSelectionAttemptId = 0L;
        waitingSelectionSession = null;
        if (pendingSelectTextStep != null) {
            if (geckoView != null) geckoView.removeCallbacks(pendingSelectTextStep);
            uiHandler.removeCallbacks(pendingSelectTextStep);
            pendingSelectTextStep = null;
        }
        if (pendingSelectTextFallback != null) {
            uiHandler.removeCallbacks(pendingSelectTextFallback);
            pendingSelectTextFallback = null;
        }
        if (pendingSyntheticLongPressStart != null) {
            if (geckoView != null) geckoView.removeCallbacks(pendingSyntheticLongPressStart);
            uiHandler.removeCallbacks(pendingSyntheticLongPressStart);
            pendingSyntheticLongPressStart = null;
        }
        scheduleRestoreScriptCaretPref(150L);
    }

    private void enableScriptSelectionCarets(Runnable onDone) {
        if (pendingRestoreCaretPrefTask != null) {
            uiHandler.removeCallbacks(pendingRestoreCaretPrefTask);
            pendingRestoreCaretPrefTask = null;
        }
        scriptCaretPrefModified = true;
        try {
            GeckoPreferenceController.setGeckoPref(
                    PREF_SCRIPT_CHANGE_UPDATE_MODE, 2,
                    GeckoPreferenceController.PREF_BRANCH_USER)
                    .accept(v -> {
                        if (!scriptCaretPrefModified || !host.isUsable()) {
                            try {
                                GeckoPreferenceController.clearGeckoUserPref(PREF_SCRIPT_CHANGE_UPDATE_MODE);
                            } catch (RuntimeException ignored) {
                            }
                            return;
                        }
                        onDone.run();
                    }, err -> {
                        if (!scriptCaretPrefModified || !host.isUsable()) {
                            return;
                        }
                        onDone.run();
                    });
        } catch (RuntimeException e) {
            onDone.run();
        }
    }

    private void scheduleRestoreScriptCaretPref(long delayMs) {
        if (!scriptCaretPrefModified) return;
        if (pendingRestoreCaretPrefTask != null) {
            uiHandler.removeCallbacks(pendingRestoreCaretPrefTask);
            pendingRestoreCaretPrefTask = null;
        }
        if (delayMs <= 0L) {
            restoreScriptCaretPref();
            return;
        }
        pendingRestoreCaretPrefTask = () -> {
            pendingRestoreCaretPrefTask = null;
            restoreScriptCaretPref();
        };
        uiHandler.postDelayed(pendingRestoreCaretPrefTask, delayMs);
    }

    void restoreScriptCaretPref() {
        scriptCaretPrefModified = false;
        if (pendingRestoreCaretPrefTask != null) {
            uiHandler.removeCallbacks(pendingRestoreCaretPrefTask);
            pendingRestoreCaretPrefTask = null;
        }
        try {
            GeckoPreferenceController.clearGeckoUserPref(PREF_SCRIPT_CHANGE_UPDATE_MODE);
        } catch (RuntimeException ignored) {
        }
    }

    void cancelSyntheticLongPress() {
        final GeckoView geckoView = host.getGeckoView();
        waitingSelectionAttemptId = 0L;
        waitingSelectionSession = null;
        if (pendingSelectTextStep != null) {
            if (geckoView != null) geckoView.removeCallbacks(pendingSelectTextStep);
            uiHandler.removeCallbacks(pendingSelectTextStep);
            pendingSelectTextStep = null;
        }
        if (pendingSelectTextFallback != null) {
            uiHandler.removeCallbacks(pendingSelectTextFallback);
            pendingSelectTextFallback = null;
        }
        if (pendingSyntheticLongPressStart != null) {
            if (geckoView != null) geckoView.removeCallbacks(pendingSyntheticLongPressStart);
            uiHandler.removeCallbacks(pendingSyntheticLongPressStart);
            pendingSyntheticLongPressStart = null;
        }
        if (pendingSyntheticLongPressUp != null) {
            uiHandler.removeCallbacks(pendingSyntheticLongPressUp);
            pendingSyntheticLongPressUp = null;
        }
        if (scriptCaretPrefModified) {
            restoreScriptCaretPref();
        }
        if (syntheticTouchDown && geckoView != null && geckoView.isAttachedToWindow()) {
            syntheticTouchDown = false;
            final int[] onScreen = new int[2];
            geckoView.getLocationOnScreen(onScreen);
            final long now = SystemClock.uptimeMillis();
            final MotionEvent cancel = obtainFingerTouchEvent(
                    syntheticTouchDownTime, now, MotionEvent.ACTION_CANCEL,
                    syntheticTouchX, syntheticTouchY, onScreen);
            dispatchingSyntheticTouch = true;
            try {
                geckoView.dispatchTouchEvent(cancel);
            } finally {
                dispatchingSyntheticTouch = false;
                cancel.recycle();
            }
        } else {
            syntheticTouchDown = false;
        }
    }
}
