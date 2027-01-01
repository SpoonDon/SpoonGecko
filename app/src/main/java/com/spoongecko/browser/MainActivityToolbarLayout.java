package com.spoongecko.browser;

import android.app.Activity;
import android.graphics.Rect;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.TouchDelegate;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;

import java.util.ArrayList;
import java.util.List;

/**
 * Responsive toolbar sizing, forward-button visibility policy, and expanded
 * 48dp {@link TouchDelegate} wiring for {@link MainActivity}.
 */
final class MainActivityToolbarLayout {

    interface Host {
        boolean isDestroying();
        ScreenController getScreen();
        View getUrlBarPanel();
        View getUrlInputContainer();
        View getTabButton();
        View getForwardButton();
        View getMenuButton();
        ViewGroup getExtensionActions();
        EditText getUrlBar();
        View getUrlSecurityIcon();
        View getUrlActionButton();
    }

    private final Activity activity;
    private final Host host;

    private Boolean lastCompactToolbar = null;
    private boolean lastExtensionTouchVis = false;
    private Runnable pendingToolbarTouchDelegateRunnable;
    private Runnable pendingUrlTouchDelegateRunnable;

    MainActivityToolbarLayout(Activity activity, Host host) {
        this.activity = activity;
        this.host = host;
    }

    void invalidateModeCache() {
        lastCompactToolbar = null;
    }

    void cancelPendingDelegates() {
        final View urlBarPanel = host.getUrlBarPanel();
        if (urlBarPanel != null && pendingToolbarTouchDelegateRunnable != null) {
            urlBarPanel.removeCallbacks(pendingToolbarTouchDelegateRunnable);
            pendingToolbarTouchDelegateRunnable = null;
        }
        final View urlInputContainer = host.getUrlInputContainer();
        if (urlInputContainer != null && pendingUrlTouchDelegateRunnable != null) {
            urlInputContainer.removeCallbacks(pendingUrlTouchDelegateRunnable);
            pendingUrlTouchDelegateRunnable = null;
        }
    }

    float availableToolbarWidthDp() {
        final float density = activity.getResources().getDisplayMetrics().density;
        if (density <= 0f) return 400f;
        final ScreenController screen = host.getScreen();
        final View urlBarPanel = host.getUrlBarPanel();
        final int horizInset = screen != null ? screen.getHorizontalInsetPx() : 0;
        final int wPx = (urlBarPanel != null && urlBarPanel.getWidth() > 0)
                ? urlBarPanel.getWidth()
                : Math.max(DialogFit.windowWidth(activity),
                        activity.getResources().getDisplayMetrics().widthPixels);
        return Math.max(0f, (wPx - horizInset) / density);
    }

    boolean isCompactToolbarWidth() {
        return availableToolbarWidthDp() < 400f;
    }

    float estimatedUrlContainerWidthDp() {
        final float density = activity.getResources().getDisplayMetrics().density;
        final View urlInputContainer = host.getUrlInputContainer();
        if (urlInputContainer != null && urlInputContainer.getWidth() > 0 && density > 0f) {
            return urlInputContainer.getWidth() / density;
        }
        final float panelDp = availableToolbarWidthDp();
        final boolean compact = panelDp < 400f;
        final float tabDp = compact ? 42f : 48f;
        final float extDp = compact ? 40f : 44f;
        final float menuDp = compact ? 38f : 42f;
        final ViewGroup extensionActions = host.getExtensionActions();
        final boolean extVis = extensionActions != null && extensionActions.getVisibility() == View.VISIBLE;
        final View forwardButton = host.getForwardButton();
        final boolean fwdVis = forwardButton != null && forwardButton.getVisibility() == View.VISIBLE;
        return Math.max(0f, panelDp - (12f + tabDp + menuDp + (extVis ? extDp : 0f) + (fwdVis ? tabDp : 0f)));
    }

    void applyResponsiveToolbarLayout() {
        final float panelDp = availableToolbarWidthDp();
        final boolean compact = panelDp < 400f;
        final float density = activity.getResources().getDisplayMetrics().density;
        final ScreenController screen = host.getScreen();
        if (screen != null) screen.setCompactToolbarInsets(compact);

        final int tabW = Math.round((compact ? 42f : 48f) * density);
        final int extW = Math.round((compact ? 40f : 44f) * density);
        final int menuW = Math.round((compact ? 38f : 42f) * density);
        final int slotH = Math.round(48f * density);
        final int pillMarginPx = Math.round(4f * density);

        final boolean modeChanged = lastCompactToolbar == null || lastCompactToolbar != compact;
        lastCompactToolbar = compact;

        final View tabButton = host.getTabButton();
        final View forwardButton = host.getForwardButton();
        final View menuButton = host.getMenuButton();
        final View urlInputContainer = host.getUrlInputContainer();
        final ViewGroup extensionActions = host.getExtensionActions();
        final EditText urlBar = host.getUrlBar();

        if (modeChanged) {
            if (tabButton != null && tabButton.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                final LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) tabButton.getLayoutParams();
                lp.width = tabW;
                lp.height = slotH;
                lp.setMarginEnd(0);
                tabButton.setLayoutParams(lp);
            }
            if (forwardButton != null && forwardButton.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                final LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) forwardButton.getLayoutParams();
                lp.width = tabW;
                lp.height = slotH;
                lp.setMarginEnd(0);
                forwardButton.setPaddingRelative(
                        Math.round((compact ? 6f : 9f) * density), Math.round(12f * density),
                        Math.round((compact ? 12f : 15f) * density), Math.round(12f * density));
                forwardButton.setLayoutParams(lp);
            }
            if (urlInputContainer != null && urlInputContainer.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                final LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) urlInputContainer.getLayoutParams();
                lp.setMarginStart(pillMarginPx);
                lp.setMarginEnd(pillMarginPx);
                urlInputContainer.setLayoutParams(lp);
            }
            if (menuButton != null && menuButton.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                final LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) menuButton.getLayoutParams();
                lp.width = menuW;
                lp.height = slotH;
                lp.setMarginStart(0);
                menuButton.setLayoutParams(lp);
            }
            if (extensionActions != null && extensionActions.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                final LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) extensionActions.getLayoutParams();
                lp.height = slotH;
                lp.setMarginStart(0);
                extensionActions.setLayoutParams(lp);
            }
            if (urlBar != null) urlBar.setTextSize(TypedValue.COMPLEX_UNIT_SP, compact ? 13.5f : 14f);
        }

        boolean extChildChanged = false;
        final boolean extTouchVis = extensionActions != null
                && extensionActions.getVisibility() == View.VISIBLE
                && extensionActions.getChildCount() > 0;
        final boolean extVisChanged = extTouchVis != lastExtensionTouchVis;
        lastExtensionTouchVis = extTouchVis;
        final int extPadStart = Math.round((compact ? 8f : 13f) * density);
        final int extPadEnd = Math.round((compact ? 4f : 3f) * density);
        final int extPadV = Math.round(10f * density);
        if (extTouchVis) {
            final View extChild = extensionActions.getChildAt(0);
            if (extChild != null && extChild.getLayoutParams() != null) {
                final ViewGroup.LayoutParams clp = extChild.getLayoutParams();
                if (clp.width != extW || clp.height != slotH) {
                    clp.width = extW;
                    clp.height = slotH;
                    extChild.setLayoutParams(clp);
                    extChildChanged = true;
                }
                if (extChild.getPaddingStart() != extPadStart || extChild.getPaddingEnd() != extPadEnd
                        || extChild.getPaddingTop() != extPadV) {
                    extChild.setPaddingRelative(extPadStart, extPadV, extPadEnd, extPadV);
                }
            }
        }
        syncOpticalEdgePadding(tabButton, forwardButton, menuButton, extTouchVis, compact, density);
        if (modeChanged || extChildChanged || extVisChanged) refreshToolbarTouchDelegates();
    }

    private void syncOpticalEdgePadding(View tabButton, View forwardButton, View menuButton,
            boolean extVis, boolean compact, float density) {
        final boolean fwdVis = forwardButton != null && forwardButton.getVisibility() == View.VISIBLE;
        final View tabCount = tabButton != null ? tabButton.findViewById(R.id.tab_count_text) : null;
        if (tabCount != null) {
            final int s = Math.round((fwdVis ? (compact ? 6f : 9f) : 3f) * density);
            final int e = Math.round((fwdVis ? 0f : 3f) * density);
            if (tabCount.getPaddingStart() != s || tabCount.getPaddingEnd() != e) {
                tabCount.setPaddingRelative(s, tabCount.getPaddingTop(), e, tabCount.getPaddingBottom());
            }
        }
        if (menuButton != null) {
            final int s = Math.round((extVis ? (compact ? 5f : 6f) : (compact ? 6f : 7f)) * density);
            final int e = Math.round((extVis ? (compact ? 9f : 12f) : (compact ? 8f : 11f)) * density);
            final int v = Math.round(12f * density);
            if (menuButton.getPaddingStart() != s || menuButton.getPaddingEnd() != e || menuButton.getPaddingTop() != v) {
                menuButton.setPaddingRelative(s, v, e, v);
            }
        }
    }

    void syncForwardButtonState(boolean fwd) {
        final View forwardButton = host.getForwardButton();
        if (forwardButton == null) return;
        final float panelDp = availableToolbarWidthDp();
        final boolean compact = panelDp < 400f;
        final boolean wide = panelDp >= 440f;

        boolean showForward;
        if (wide) {
            showForward = true;
        } else if (!fwd) {
            showForward = false;
        } else {
            final float tabDp = compact ? 42f : 48f;
            final float fwdDp = tabDp;
            final float extDp = compact ? 40f : 44f;
            final float menuDp = compact ? 38f : 42f;
            final ViewGroup extensionActions = host.getExtensionActions();
            final boolean extVis = extensionActions != null
                    && extensionActions.getVisibility() == View.VISIBLE;
            final float fixedDp = 12f + tabDp + fwdDp + menuDp + (extVis ? extDp : 0f);
            showForward = (panelDp - fixedDp) >= 156f;
        }

        final int targetVis = showForward ? View.VISIBLE : View.GONE;
        if (forwardButton.getVisibility() != targetVis) {
            forwardButton.setVisibility(targetVis);
            syncOpticalEdgePadding(host.getTabButton(), forwardButton, host.getMenuButton(),
                    lastExtensionTouchVis, compact, activity.getResources().getDisplayMetrics().density);
            refreshToolbarTouchDelegates();
        }
        forwardButton.setAlpha(fwd ? 1f : 0.35f);
        forwardButton.setEnabled(fwd);
    }

    void refreshToolbarTouchDelegates() {
        final View urlBarPanel = host.getUrlBarPanel();
        if (urlBarPanel == null) return;
        if (pendingToolbarTouchDelegateRunnable != null) {
            urlBarPanel.removeCallbacks(pendingToolbarTouchDelegateRunnable);
        }
        pendingToolbarTouchDelegateRunnable = () -> {
            if (host.isDestroying() || urlBarPanel.getWidth() <= 0 || urlBarPanel.getHeight() <= 0) {
                return;
            }
            final int minSize = Math.round(48f * activity.getResources().getDisplayMetrics().density);
            final List<TouchDelegate> list = new ArrayList<>();
            addExpandedTouchDelegate(list, urlBarPanel, host.getTabButton(), minSize);
            addExpandedTouchDelegate(list, urlBarPanel, host.getForwardButton(), minSize);
            final ViewGroup extensionActions = host.getExtensionActions();
            if (extensionActions != null && extensionActions.getVisibility() == View.VISIBLE
                    && extensionActions.getChildCount() > 0) {
                final View extChild = extensionActions.getChildAt(0);
                if (extChild != null && extChild.getVisibility() == View.VISIBLE) {
                    final Rect hit = new Rect();
                    extChild.getDrawingRect(hit);
                    if (urlBarPanel instanceof ViewGroup) {
                        ((ViewGroup) urlBarPanel).offsetDescendantRectToMyCoords(extChild, hit);
                        expandTouchRect(list, urlBarPanel, extChild, hit, minSize);
                    }
                }
            }
            addExpandedTouchDelegate(list, urlBarPanel, host.getMenuButton(), minSize);
            urlBarPanel.setTouchDelegate(list.isEmpty() ? null
                    : new TouchDelegateComposite(urlBarPanel, list));
        };
        urlBarPanel.post(pendingToolbarTouchDelegateRunnable);
    }

    void refreshUrlContainerTouchDelegates() {
        final View rawContainer = host.getUrlInputContainer();
        final View container = rawContainer != null
                ? rawContainer : activity.findViewById(R.id.url_input_container);
        if (container == null) return;
        if (pendingUrlTouchDelegateRunnable != null) {
            container.removeCallbacks(pendingUrlTouchDelegateRunnable);
        }
        pendingUrlTouchDelegateRunnable = () -> {
            if (host.isDestroying() || container.getWidth() <= 0 || container.getHeight() <= 0) {
                return;
            }
            final int minSize = Math.round(48f * activity.getResources().getDisplayMetrics().density);
            final List<TouchDelegate> list = new ArrayList<>();
            addExpandedTouchDelegate(list, container, host.getUrlSecurityIcon(), minSize);
            addExpandedTouchDelegate(list, container, host.getUrlActionButton(), minSize);
            container.setTouchDelegate(list.isEmpty() ? null
                    : new TouchDelegateComposite(container, list));
        };
        container.post(pendingUrlTouchDelegateRunnable);
    }

    private static void expandTouchRect(
            List<TouchDelegate> out, View parent, View target, Rect hit, int minSizePx) {
        if (hit.isEmpty()) return;
        final int padW = Math.max(0, (minSizePx - hit.width() + 1) / 2);
        final int padH = Math.max(0, (minSizePx - hit.height() + 1) / 2);
        hit.left = Math.max(0, hit.left - padW);
        hit.top = Math.max(0, hit.top - padH);
        hit.right = Math.min(parent.getWidth(), hit.right + padW);
        hit.bottom = Math.min(parent.getHeight(), hit.bottom + padH);
        out.add(new TouchDelegate(hit, target));
    }

    static void addExpandedTouchDelegate(
            List<TouchDelegate> out, View parent, View child, int minSizePx) {
        if (child == null || child.getVisibility() != View.VISIBLE) return;
        final Rect hit = new Rect();
        child.getHitRect(hit);
        if (hit.isEmpty()) return;
        final int padW = Math.max(0, (minSizePx - hit.width() + 1) / 2);
        final int padH = Math.max(0, (minSizePx - hit.height() + 1) / 2);
        hit.left = Math.max(0, hit.left - padW);
        hit.top = Math.max(0, hit.top - padH);
        hit.right = Math.min(parent.getWidth(), hit.right + padW);
        hit.bottom = Math.min(parent.getHeight(), hit.bottom + padH);
        out.add(new TouchDelegate(hit, child));
    }

    static final class TouchDelegateComposite extends TouchDelegate {
        private final List<TouchDelegate> delegates;
        private TouchDelegate active;

        TouchDelegateComposite(View parent, List<TouchDelegate> delegates) {
            super(new Rect(), parent);
            this.delegates = delegates;
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            final int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                active = null;
                for (TouchDelegate d : delegates) {
                    final MotionEvent copy = MotionEvent.obtain(event);
                    final boolean handled = d.onTouchEvent(copy);
                    copy.recycle();
                    if (handled) {
                        active = d;
                        return true;
                    }
                }
                return false;
            }
            if (active != null) {
                final MotionEvent copy = MotionEvent.obtain(event);
                final boolean handled = active.onTouchEvent(copy);
                copy.recycle();
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    active = null;
                }
                return handled;
            }
            return false;
        }
    }
}
