package com.spoongecko.browser;

import android.content.Context;
import android.util.AttributeSet;
import android.view.MotionEvent;

import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoView;
import org.mozilla.geckoview.PanZoomController;

/**
 * GeckoView subclass that forwards PanZoomController input-result details for touch
 * down/move gestures so PullToRefreshLayout can detect inner scrollable containers
 * (including scroll handoff from nested elements) without double-dispatching.
 */
public class BrowserGeckoView extends GeckoView {

    public interface InputResultListener {
        boolean wantsInputResult(long downTime);
        void onInputResultDetail(long downTime, int actionMasked, long eventTime,
                                 PanZoomController.InputResultDetail detail);
        void onInputResultUnavailable(long downTime, int actionMasked, long eventTime);
    }

    public interface OnTouchStartListener {
        void onTouchStart();
    }

    private InputResultListener inputResultListener;
    private OnTouchStartListener touchStartListener;

    public BrowserGeckoView(Context context) {
        super(context);
    }

    public BrowserGeckoView(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public void setInputResultListener(InputResultListener listener) {
        this.inputResultListener = listener;
    }

    public void setOnTouchStartListener(OnTouchStartListener listener) {
        this.touchStartListener = listener;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        final int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN && touchStartListener != null) {
            touchStartListener.onTouchStart();
        }
        final long downTime = event.getDownTime();
        final long eventTime = event.getEventTime();
        final InputResultListener listener = inputResultListener;
        final boolean trackAction = action == MotionEvent.ACTION_DOWN
                || action == MotionEvent.ACTION_MOVE;
        if (listener != null && trackAction && listener.wantsInputResult(downTime)) {
            final GeckoSession session = getSession();
            if (session == null || !session.isOpen()) {
                listener.onInputResultUnavailable(downTime, action, eventTime);
                return super.onTouchEvent(event);
            }
            final GeckoResult<PanZoomController.InputResultDetail> result =
                    super.onTouchEventForDetailResult(event);
            if (result != null) {
                result.accept(detail -> {
                    final InputResultListener current = inputResultListener;
                    if (current == null) return;
                    if (detail != null) {
                        current.onInputResultDetail(downTime, action, eventTime, detail);
                    } else {
                        current.onInputResultUnavailable(downTime, action, eventTime);
                    }
                }, err -> {
                    final InputResultListener current = inputResultListener;
                    if (current != null) {
                        current.onInputResultUnavailable(downTime, action, eventTime);
                    }
                });
                return true;
            } else {
                listener.onInputResultUnavailable(downTime, action, eventTime);
            }
        }
        return super.onTouchEvent(event);
    }
}
