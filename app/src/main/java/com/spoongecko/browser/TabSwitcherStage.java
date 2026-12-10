package com.spoongecko.browser;

import android.content.Context;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.widget.FrameLayout;

/**
 * Container for the tab switcher scroll grid and floating drag overlay.
 * Tracks pointer coordinates and captures touch events seamlessly once a card
 * is lifted from its grid row so surrounding cards can reflow without cancelling the gesture.
 */
public final class TabSwitcherStage extends FrameLayout {

    interface LiveDragDelegate {
        boolean isLiveDragActive();
        void onLiveDragTouchEvent(MotionEvent event);
    }

    private LiveDragDelegate delegate;
    private float lastRawX;
    private float lastRawY;
    private boolean sentCancelForDrag;

    public TabSwitcherStage(Context context) {
        super(context);
    }

    public TabSwitcherStage(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public TabSwitcherStage(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    void setLiveDragDelegate(LiveDragDelegate delegate) {
        this.delegate = delegate;
        if (delegate == null) {
            sentCancelForDrag = false;
        }
    }

    void notifyDragStarted() {
        sentCancelForDrag = false;
    }

    float getLastRawX() {
        return lastRawX;
    }

    float getLastRawY() {
        return lastRawY;
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        lastRawX = ev.getRawX();
        lastRawY = ev.getRawY();
        if (delegate != null && delegate.isLiveDragActive()) {
            if (!sentCancelForDrag && ev.getActionMasked() != MotionEvent.ACTION_DOWN) {
                sentCancelForDrag = true;
                final MotionEvent cancel = MotionEvent.obtain(ev);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                super.dispatchTouchEvent(cancel);
                cancel.recycle();
            }
            delegate.onLiveDragTouchEvent(ev);
            return true;
        }
        sentCancelForDrag = false;
        return super.dispatchTouchEvent(ev);
    }
}
