package com.spoongecko.browser;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.PersistableBundle;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoView;

/**
 * The overflow menu and the long-press context menu. Both are built with
 * the same clean icon-row helper and dismissed together when either is shown.
 */
public final class PopupsController {

    public interface Host {
        void onNewTab();
        /** [INCOGNITO] A new tab that leaves no trace: no history, no saved tab, cookies kept apart. */
        void onNewIncognitoTab();
        /** [WINDOW] Another browser window, with its own tabs. */
        void onNewWindow();
        /** [WINDOW] [INCOGNITO] Another browser window whose first tab is an incognito tab. */
        void onNewIncognitoWindow();
        /** [WINDOW] Whether the current tab has an openable web URL for a new window. */
        default boolean canOpenCurrentTabInNewWindow() { return false; }
        /** [WINDOW] Open the current tab's URL in a new browser window. */
        default void onOpenCurrentTabInNewWindow() {}
        /** [WINDOW] [INCOGNITO] Open the current tab's URL in a new incognito browser window. */
        default void onOpenCurrentTabInNewIncognitoWindow() {}
        boolean canGoForward();
        void onForward();
        void onReload();
        default boolean canGoHome() { return true; }
        void onHome();
        default boolean canShare() { return true; }
        void onShare();
        default boolean canOpenInExternalApp() { return false; }
        default void onOpenInExternalApp() {}
        default boolean canOpenExternalUrl(String url) { return false; }
        default void onOpenExternalUrlInApp(String url) {}
        void onShowHistory();
        void onShowSettings();
        int activeDownloadCount();
        void onShowExit();
        /** [FIND] Open the find-in-page bar for the current page. */
        default boolean canFindInPage() { return true; }
        void onFindInPage();
        void onOpenInNewTab(String url);
        boolean isTabGroupsEnabled();
        void onOpenInNewTabInGroup(String url);
        /** [DESKTOP] Whether the current tab is showing the desktop site. */
        boolean isDesktopMode();
        /** [DESKTOP] Switch the current tab between the mobile and desktop site. */
        void onToggleDesktopMode();
        /** [DOWNLOAD] Save this address as a file (long-press menu). */
        void onDownloadUrl(String url);
        /** [DOWNLOAD] Show the system list of downloaded files. */
        void onShowDownloads();
        /** [PDF] Menu entry for the page on screen ("Download PDF" / "Save page as PDF"), or null for none. */
        String pdfMenuLabel();
        /** [PDF] The user chose that entry. */
        void onPdfMenuAction();
        /** [TRANSLATE] Menu entry for page translation, or null when this device cannot translate. */
        String translateMenuLabel();
        /** [TRANSLATE] The user chose that entry. */
        void onTranslateMenuAction();
        /** [BOOKMARKS] Label for bookmarking/unbookmarking the current session page, or null if not bookmarkable. */
        String bookmarkMenuLabel();
        /** [BOOKMARKS] Whether the current session page is currently bookmarked. */
        default boolean isCurrentPageBookmarked() { return false; }
        /** [INCOGNITO] Whether the active tab is in incognito mode. */
        default boolean isIncognito() { return false; }
        /** [BOOKMARKS] Toggle bookmark state for the current session page. */
        void onToggleBookmark();
        /** [BOOKMARKS] Show the saved bookmarks dialog. */
        void onShowBookmarks();
        /** [SELECT] Trigger native text selection at a long-pressed context-menu point. */
        default void onSelectTextAt(int screenX, int y, String fallbackText) {}
    }

    private final Activity activity;
    private final GeckoView geckoView;
    private final View menuAnchor;
    private final Host host;

    private PopupWindow menuPopup;
    private PopupWindow contextMenuPopup;
    private boolean pendingOpenMenuPost = false;
    private boolean menuActionFired = false;
    private View pendingMenuDismissView;
    private Runnable pendingMenuDismissRunnable;

    public PopupsController(Activity activity, GeckoView geckoView, View menuAnchor, Host host) {
        this.activity = activity;
        this.geckoView = geckoView;
        this.menuAnchor = menuAnchor;
        this.host = host;
    }

    public void showMenu() {
        if (menuPopup != null && menuPopup.isShowing()) {
            safeDismiss(menuPopup);
            return;
        }
        openMenu();
    }

    private void openMenu() {
        final int pad = dp(6);
        final FrameLayout card = new FrameLayout(activity);
        card.setBackgroundResource(R.drawable.bg_glass_dialog);
        card.setPadding(pad, pad, pad, pad);
        card.setClipToOutline(true);

        final ScrollView scroll = new ScrollView(activity);
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        scroll.setVerticalScrollBarEnabled(false);
        final int innerRadius = dp(14);
        scroll.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), innerRadius);
            }
        });
        scroll.setClipToOutline(true);

        final LinearLayout container = new LinearLayout(activity);
        container.setOrientation(LinearLayout.VERTICAL);

        menuActionFired = false;
        // Quick-action bar along the top for frequent one-tap page actions.
        addQuickActionBar(container);
        addDivider(container);

        // Tabs & Windows
        addMenuItem(container, R.drawable.ic_new_tab, "New tab", null, false, false, host::onNewTab);
        addMenuItem(container, R.drawable.ic_incognito, "New incognito tab", null, false, false, host::onNewIncognitoTab);
        addMenuItem(container, R.drawable.ic_new_window, "New window", null, false, false, host::onNewWindow);
        addMenuItem(container, R.drawable.ic_incognito_window, "New incognito window", null, false, false, host::onNewIncognitoWindow);
        if (host.canOpenCurrentTabInNewWindow()) {
            addMenuItem(container, R.drawable.ic_new_window,
                    activity.getString(R.string.menu_open_tab_new_window),
                    null, false, false, host::onOpenCurrentTabInNewWindow);
            addMenuItem(container, R.drawable.ic_incognito_window,
                    activity.getString(R.string.menu_open_tab_new_incognito_window),
                    null, false, false, host::onOpenCurrentTabInNewIncognitoWindow);
        }

        addDivider(container);

        // Page & Tools
        final boolean desktop = host.isDesktopMode();
        addMenuItem(container, R.drawable.ic_desktop, "Desktop site",
                desktop ? "ON" : "OFF", desktop, false, host::onToggleDesktopMode);
        final String pdfLabel = host.pdfMenuLabel();
        if (pdfLabel != null) {
            addMenuItem(container, R.drawable.ic_pdf, pdfLabel, null, false, false, host::onPdfMenuAction);
        }
        final String translateLabel = host.translateMenuLabel();
        if (translateLabel != null) {
            addMenuItem(container, R.drawable.ic_translate, translateLabel, null, false, false, host::onTranslateMenuAction);
        }
        if (host.canOpenInExternalApp()) {
            addMenuItem(container, R.drawable.ic_open_in_app,
                    activity.getString(R.string.menu_open_in_app),
                    null, false, false, host::onOpenInExternalApp);
        }

        addDivider(container);

        // Library & App
        addMenuItem(container, R.drawable.ic_bookmark, "Bookmarks", null, false, false, host::onShowBookmarks);
        addMenuItem(container, R.drawable.ic_history, "History", null, false, false, host::onShowHistory);
        final int activeDownloads = host.activeDownloadCount();
        addMenuItem(container, R.drawable.ic_download, "Downloads",
                activeDownloads > 0 ? String.valueOf(activeDownloads) : null,
                activeDownloads > 0, false, host::onShowDownloads);
        addMenuItem(container, R.drawable.ic_settings, "Settings", null, false, false, host::onShowSettings);

        addDivider(container);
        addMenuItem(container, R.drawable.ic_exit, "Exit", null, false, true, host::onShowExit);

        final boolean bottomToolbar = BrowserSettings.isBottomToolbar(activity);
        if (bottomToolbar) {
            final int childCount = container.getChildCount();
            final View[] children = new View[childCount];
            for (int i = 0; i < childCount; i++) {
                children[i] = container.getChildAt(i);
            }
            container.removeAllViews();
            for (int i = childCount - 1; i >= 0; i--) {
                container.addView(children[i]);
            }
        }

        scroll.addView(container, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // [FIT] Measure items against the padded inner width and track visible window bounds
        // (excluding IME + system bars) so bottom-toolbar / keyboard transitions keep the menu
        // strictly framed inside bg_glass_dialog without items bleeding past the border.
        final int baseMenuWidth = dp(296);
        final int[] lastContentW = {-1};
        final int[] wanted = {0};
        final int[] lastPlacement = {-1, -1, -1, -1}; // x, y, w, h

        final PopupWindow popup = new PopupWindow(card, baseMenuWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT, true);
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        popup.setOutsideTouchable(true);
        popup.setElevation(dp(8));
        popup.setAnimationStyle(R.style.Animation_SpoonGecko_Dialog);
        popup.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING);
        menuPopup = popup;

        final Runnable computeAndApply = () -> {
            if (activity == null || activity.isFinishing() || activity.isDestroyed()
                    || menuAnchor == null || !menuAnchor.isAttachedToWindow()
                    || menuAnchor.getWindowToken() == null) {
                return;
            }
            final int windowW = DialogFit.windowWidth(activity);
            final int windowH = DialogFit.windowHeight(activity);
            final Rect visible = DialogFit.visibleBounds(activity);
            final int safeLeft = Math.max(dp(8), visible.left + dp(8));
            final int safeRight = Math.max(safeLeft + dp(140), Math.min(windowW - dp(8), visible.right - dp(8)));
            final int safeTop = Math.max(dp(16), visible.top + dp(8));
            final int safeBottom = Math.max(safeTop + dp(48), Math.min(windowH - dp(16), visible.bottom - dp(8)));

            final int popupW = Math.min(baseMenuWidth, Math.max(dp(140), safeRight - safeLeft));
            final int contentW = Math.max(dp(80), popupW - pad * 2);
            if (contentW != lastContentW[0]) {
                container.measure(
                        View.MeasureSpec.makeMeasureSpec(contentW, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
                wanted[0] = container.getMeasuredHeight() + pad * 2;
                lastContentW[0] = contentW;
            }

            final int[] anchorInWindow = new int[2];
            menuAnchor.getLocationInWindow(anchorInWindow);
            final int spaceBelow = Math.max(0,
                    safeBottom - (anchorInWindow[1] + menuAnchor.getHeight() + dp(8)));
            final int spaceAbove = Math.max(0, anchorInWindow[1] - dp(8) - safeTop);
            final boolean openAbove = spaceBelow < Math.min(wanted[0], dp(220))
                    && spaceAbove > spaceBelow;
            final int available = Math.max(dp(48), openAbove ? spaceAbove : spaceBelow);
            final int popupH = Math.min(wanted[0], available);

            final int x = Math.max(safeLeft, Math.min(safeRight - popupW,
                    anchorInWindow[0] + menuAnchor.getWidth() - popupW));
            final int y = openAbove
                    ? Math.max(safeTop, anchorInWindow[1] - popupH - dp(8))
                    : Math.max(safeTop, Math.min(safeBottom - popupH,
                            anchorInWindow[1] + menuAnchor.getHeight() + dp(8)));

            if (popupH >= wanted[0] && scroll.getScrollY() != 0) {
                scroll.scrollTo(0, 0);
            }

            try {
                if (!popup.isShowing()) {
                    lastPlacement[0] = x;
                    lastPlacement[1] = y;
                    lastPlacement[2] = popupW;
                    lastPlacement[3] = popupH;
                    popup.setWidth(popupW);
                    popup.setHeight(popupH);
                    popup.showAtLocation(menuAnchor, Gravity.TOP | Gravity.LEFT, x, y);
                    if (bottomToolbar && popupH < wanted[0]) {
                        scroll.post(() -> {
                            if (popup.isShowing()) {
                                scroll.scrollTo(0, Math.max(0, wanted[0] - popupH));
                            }
                        });
                    }
                } else if (x != lastPlacement[0] || y != lastPlacement[1]
                        || popupW != lastPlacement[2] || popupH != lastPlacement[3]) {
                    lastPlacement[0] = x;
                    lastPlacement[1] = y;
                    lastPlacement[2] = popupW;
                    lastPlacement[3] = popupH;
                    popup.update(x, y, popupW, popupH);
                }
            } catch (RuntimeException ignored) {
                if (menuPopup == popup) menuPopup = null;
            }
        };

        if (menuAnchor == null || !menuAnchor.isAttachedToWindow() || menuAnchor.getWindowToken() == null) {
            if (menuPopup == popup) menuPopup = null;
            if (menuAnchor != null && !pendingOpenMenuPost) {
                pendingOpenMenuPost = true;
                menuAnchor.post(() -> {
                    pendingOpenMenuPost = false;
                    if (activity != null && !activity.isFinishing() && !activity.isDestroyed()
                            && menuAnchor.isAttachedToWindow() && menuAnchor.getWindowToken() != null
                            && (menuPopup == null || !menuPopup.isShowing())) {
                        openMenu();
                    }
                });
            }
            return;
        }
        computeAndApply.run();
        if (!popup.isShowing()) {
            if (menuPopup == popup) menuPopup = null;
            return;
        }

        // [RESIZE] Keep menu sized and anchored across window resizes AND keyboard show/hide.
        final Runnable stopResizeWatch = DialogFit.watch(activity, computeAndApply);
        final Runnable stopAnchorWatch = DialogFit.watchAnchor(menuAnchor, computeAndApply);
        popup.setOnDismissListener(() -> {
            stopResizeWatch.run();
            stopAnchorWatch.run();
            if (menuPopup == popup) menuPopup = null;
        });
    }

    private void addQuickActionBar(LinearLayout parent) {
        final LinearLayout strip = new LinearLayout(activity);
        strip.setOrientation(LinearLayout.HORIZONTAL);
        strip.setGravity(Gravity.CENTER_VERTICAL);
        strip.setPadding(dp(4), dp(4), dp(4), dp(4));

        final String bookmarkLabel = host.bookmarkMenuLabel();
        final boolean canBookmark = bookmarkLabel != null;
        final boolean isBookmarked = canBookmark && host.isCurrentPageBookmarked();

        final boolean canForward = host.canGoForward();
        strip.addView(quickIconButton(
                R.drawable.ic_forward,
                activity.getString(R.string.cd_forward),
                canForward,
                false,
                false,
                host::onForward));
        strip.addView(quickIconButton(
                isBookmarked ? R.drawable.ic_bookmark_filled : R.drawable.ic_bookmark,
                canBookmark ? bookmarkLabel : "Bookmark page",
                canBookmark, isBookmarked, true, host::onToggleBookmark));
        final boolean canShare = host.canShare();
        final boolean canFind = host.canFindInPage();
        final boolean canHome = host.canGoHome();
        strip.addView(quickIconButton(R.drawable.ic_share, "Share", canShare, false, false, host::onShare));
        strip.addView(quickIconButton(R.drawable.ic_search, "Find in page", canFind, false, false, host::onFindInPage));
        strip.addView(quickIconButton(R.drawable.ic_home, "Home", canHome, false, false, host::onHome));

        parent.addView(strip, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private ImageButton quickIconButton(int iconRes, String description,
                                        boolean enabled, boolean accentBlue,
                                        boolean bookmarkPop, Runnable action) {
        final ImageButton btn = new ImageButton(activity);
        btn.setImageResource(iconRes);
        btn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        btn.setPadding(dp(12), dp(12), dp(12), dp(12));
        btn.setBackgroundResource(R.drawable.bg_glass_button);
        btn.setContentDescription(description);
        btn.setEnabled(enabled);
        btn.setAlpha(enabled ? 1f : 0.35f);
        if (accentBlue) {
            btn.setColorFilter(0xFF64B5FF, PorterDuff.Mode.SRC_IN);
        }
        MotionPolish.attachPressScale(btn, 0.90f);
        btn.setOnClickListener(v -> {
            if (menuActionFired) return;
            menuActionFired = true;
            if (bookmarkPop && MotionPolish.animatorsEnabled()) {
                final PopupWindow target = menuPopup;
                MotionPolish.popBookmarkIcon(btn, !accentBlue);
                action.run();
                cancelPendingMenuDismiss();
                pendingMenuDismissView = btn;
                pendingMenuDismissRunnable = () -> {
                    pendingMenuDismissRunnable = null;
                    pendingMenuDismissView = null;
                    if (target != null && menuPopup == target) {
                        safeDismiss(target);
                        if (menuPopup == target) menuPopup = null;
                    }
                };
                btn.postDelayed(pendingMenuDismissRunnable, 210L);
            } else {
                dismissAll();
                action.run();
            }
        });
        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        lp.leftMargin = dp(2);
        lp.rightMargin = dp(2);
        btn.setLayoutParams(lp);
        return btn;
    }

    public void showContextMenu(int x, int y,
                                GeckoSession.ContentDelegate.ContextElement element) {
        if (element == null) return;
        final String link = element.linkUri;
        final String src = element.srcUri;
        final boolean hasLink = link != null && !link.isEmpty();
        final boolean hasSrc = src != null && !src.isEmpty()
                && (element.type == GeckoSession.ContentDelegate.ContextElement.TYPE_IMAGE
                || element.type == GeckoSession.ContentDelegate.ContextElement.TYPE_VIDEO
                || element.type == GeckoSession.ContentDelegate.ContextElement.TYPE_AUDIO);

        if (!hasLink && !hasSrc) return;
        if (activity.isFinishing() || activity.isDestroyed() || !geckoView.isAttachedToWindow()) {
            return;
        }

        final int pad = dp(6);
        final FrameLayout card = new FrameLayout(activity);
        card.setBackgroundResource(R.drawable.bg_glass_dialog);
        card.setPadding(pad, pad, pad, pad);
        card.setClipToOutline(true);

        final ScrollView scroll = new ScrollView(activity);
        DialogFit.clipRoundedScroll(scroll, 14);

        final LinearLayout container = new LinearLayout(activity);
        container.setOrientation(LinearLayout.VERTICAL);

        final String headerTarget = hasLink ? link : src;
        addContextHeader(container, headerTarget);
        addDivider(container);

        final String copyableText = firstNonEmptyTrimmed(
                element.linkText, element.title, element.altText);
        final boolean sensitiveClipboard = host.isIncognito();

        if (hasLink) {
            final boolean linkSafeNav = isSafeContextNavScheme(link, false);
            if (linkSafeNav) {
                addMenuItem(container, R.drawable.ic_new_tab, "Open link in new tab", null, false, false,
                        () -> host.onOpenInNewTab(link));
                if (host.isTabGroupsEnabled()) {
                    addMenuItem(container, R.drawable.ic_tab_group,
                            activity.getString(R.string.context_open_in_new_tab_group),
                            null, false, false, () -> host.onOpenInNewTabInGroup(link));
                }
            }
            if (linkSafeNav && host.canOpenExternalUrl(link)) {
                addMenuItem(container, R.drawable.ic_open_in_app,
                        activity.getString(R.string.context_open_link_in_app),
                        null, false, false, () -> host.onOpenExternalUrlInApp(link));
            }
            if (linkSafeNav) {
                addMenuItem(container, R.drawable.ic_download, "Download link", null, false, false,
                        () -> host.onDownloadUrl(link));
            }
            addMenuItem(container, R.drawable.ic_copy, "Copy link", null, false, false,
                    () -> copyToClipboard(activity, link, "URL", sensitiveClipboard));
            if (!copyableText.isEmpty()) {
                addMenuItem(container, R.drawable.ic_copy,
                        activity.getString(R.string.context_copy_link_text),
                        null, false, false, () -> copyToClipboard(activity, copyableText, "Text", sensitiveClipboard));
            }
            if (!hasSrc || !copyableText.isEmpty()) {
                addMenuItem(container, R.drawable.ic_select_text,
                        activity.getString(R.string.context_select_text),
                        null, false, false, () -> host.onSelectTextAt(x, y, copyableText));
            }
            if (linkSafeNav) {
                addMenuItem(container, R.drawable.ic_share, "Share link", null, false, false,
                        () -> shareText(activity, link));
            }
        }
        if (hasSrc) {
            if (hasLink) addDivider(container);
            final boolean srcSafeOpen = isSafeContextNavScheme(src, false);
            final boolean srcSafeDownload = isSafeContextNavScheme(src, true);
            if (srcSafeOpen) {
                addMenuItem(container, R.drawable.ic_new_tab, "Open in new tab", null, false, false,
                        () -> host.onOpenInNewTab(src));
                if (host.isTabGroupsEnabled()) {
                    addMenuItem(container, R.drawable.ic_tab_group,
                            activity.getString(R.string.context_open_in_new_tab_group),
                            null, false, false, () -> host.onOpenInNewTabInGroup(src));
                }
            }
            if (srcSafeOpen && (!hasLink || !src.equals(link)) && host.canOpenExternalUrl(src)) {
                addMenuItem(container, R.drawable.ic_open_in_app,
                        activity.getString(R.string.menu_open_in_app),
                        null, false, false, () -> host.onOpenExternalUrlInApp(src));
            }
            if (srcSafeDownload) {
                addMenuItem(container, R.drawable.ic_download, "Download", null, false, false,
                        () -> host.onDownloadUrl(src));
            }
            addMenuItem(container, R.drawable.ic_copy, "Copy URL", null, false, false,
                    () -> copyToClipboard(activity, src, "URL", sensitiveClipboard));
            if (srcSafeOpen) {
                addMenuItem(container, R.drawable.ic_share, "Share URL", null, false, false,
                        () -> shareText(activity, src));
            }
        }

        scroll.addView(container, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        final int windowW = DialogFit.windowWidth(activity);
        final int windowH = DialogFit.windowHeight(activity);
        final Rect visible = DialogFit.visibleBounds(activity);
        final int safeLeft = Math.max(dp(8), visible.left + dp(8));
        final int safeRight = Math.min(windowW - dp(8), visible.right - dp(8));
        final int safeTop = Math.max(dp(16), visible.top + dp(8));
        final int safeBottom = Math.min(windowH - dp(16), visible.bottom - dp(8));

        final int popupW = Math.min(dp(236), Math.max(dp(140), safeRight - safeLeft));
        final int contentW = Math.max(dp(80), popupW - pad * 2);
        container.measure(
                View.MeasureSpec.makeMeasureSpec(contentW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        final int wantedH = container.getMeasuredHeight() + pad * 2;
        final int availH = Math.max(dp(48), safeBottom - safeTop);
        final int popupH = Math.min(wantedH, availH);

        if (contextMenuPopup != null) {
            safeDismiss(contextMenuPopup);
            contextMenuPopup = null;
        }
        final PopupWindow popup = new PopupWindow(card, popupW, popupH, true);
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        popup.setOutsideTouchable(true);
        popup.setElevation(dp(8));
        popup.setAnimationStyle(R.style.Animation_SpoonGecko_Dialog);
        popup.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING);
        contextMenuPopup = popup;
        // [RESIZE] The menu sits at the spot that was pressed. When the app window is resized that
        // spot is somewhere else (or gone), so the menu is closed rather than left in the wrong
        // place; the watcher stops when the popup is dismissed, however that happens.
        final Runnable stopWatching = DialogFit.watch(activity, this::dismissContextMenu);
        popup.setOnDismissListener(() -> {
            stopWatching.run();
            if (contextMenuPopup == popup) contextMenuPopup = null;
        });
        // [F9] onContextMenu delivers *screen* coordinates (screenX/screenY per
        // the ContentDelegate javadoc), but PopupWindow.showAtLocation() takes
        // window-relative offsets.
        final int[] inWindow = new int[2];
        final int[] onScreen = new int[2];
        geckoView.getLocationInWindow(inWindow);
        geckoView.getLocationOnScreen(onScreen);
        int winX = x - (onScreen[0] - inWindow[0]);
        int winY = y - (onScreen[1] - inWindow[1]);
        if (winX + popupW > safeRight && winX - popupW >= safeLeft) {
            winX -= popupW;
        }
        winX = Math.max(safeLeft, Math.min(safeRight - popupW, winX));
        if (winY + popupH > safeBottom && (winY - safeTop) > (safeBottom - winY)) {
            winY -= popupH;
        }
        winY = Math.max(safeTop, Math.min(safeBottom - popupH, winY));
        try {
            popup.showAtLocation(geckoView, Gravity.TOP | Gravity.LEFT, winX, winY);
        } catch (RuntimeException ignored) {
            stopWatching.run();
            if (contextMenuPopup == popup) contextMenuPopup = null;
        }
    }

    static boolean isSafeContextNavScheme(String rawUrl, boolean allowInlineMediaData) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) return false;
        try {
            final Uri uri = Uri.parse(rawUrl.trim());
            final String scheme = uri.getScheme();
            if (scheme == null || scheme.isEmpty()) return false;
            final String s = scheme.toLowerCase(java.util.Locale.ROOT);
            if (allowInlineMediaData && ("data".equals(s) || "blob".equals(s))) {
                return true;
            }
            return !ExternalAppOpener.isBlockedExternalScheme(s);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void addContextHeader(LinearLayout parent, String rawUrl) {
        String label = rawUrl != null ? rawUrl : "";
        try {
            final Uri uri = Uri.parse(label);
            label = ExternalAppOpener.formatPreviewUrl(activity, label, uri);
        } catch (RuntimeException ignored) { }
        final StringBuilder clean = new StringBuilder(label.length());
        for (int i = 0; i < label.length(); i++) {
            final char c = label.charAt(i);
            if (c >= 0x20 && c != 0x7f) clean.append(c);
        }

        final TextView tv = new TextView(activity);
        tv.setText(clean.toString());
        tv.setTypeface(BrowserDialogs.interTypeface(activity));
        tv.setTextSize(12);
        tv.setTextColor(0x99FFFFFF);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        tv.setPadding(dp(12), dp(8), dp(12), dp(6));
        parent.addView(tv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    public void dismissAll() {
        cancelPendingMenuDismiss();
        if (menuPopup != null) {
            final PopupWindow p = menuPopup;
            menuPopup = null;
            safeDismiss(p);
        }
        dismissContextMenu();
    }

    private void cancelPendingMenuDismiss() {
        if (pendingMenuDismissView != null && pendingMenuDismissRunnable != null) {
            pendingMenuDismissView.removeCallbacks(pendingMenuDismissRunnable);
        }
        pendingMenuDismissView = null;
        pendingMenuDismissRunnable = null;
    }

    private void dismissContextMenu() {
        if (contextMenuPopup != null) {
            final PopupWindow p = contextMenuPopup;
            contextMenuPopup = null;
            safeDismiss(p);
        }
    }

    private static void safeDismiss(PopupWindow popup) {
        if (popup == null) return;
        try {
            if (popup.isShowing()) popup.dismiss();
        } catch (RuntimeException ignored) {
        }
    }

    private void addDivider(LinearLayout parent) {
        if (parent.getChildCount() == 0) return;
        final View divider = new View(activity);
        divider.setBackgroundColor(0x14FFFFFF);
        final LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
        dlp.leftMargin = dp(10);
        dlp.rightMargin = dp(10);
        dlp.topMargin = dp(4);
        dlp.bottomMargin = dp(4);
        parent.addView(divider, dlp);
    }

    private void addMenuItem(LinearLayout parent, int iconRes, String label,
                             String badgeText, boolean badgeAccentBlue,
                             boolean red, Runnable action) {
        final LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(48));
        row.setPadding(dp(12), dp(10), dp(12), dp(10));
        row.setBackgroundResource(R.drawable.bg_glass_menu_item);
        row.setClickable(true);
        row.setFocusable(true);

        if (iconRes != 0) {
            final ImageView iv = new ImageView(activity);
            iv.setImageResource(iconRes);
            iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            iv.setColorFilter(red ? 0xFFFF5E54 : 0xD9FFFFFF, PorterDuff.Mode.SRC_IN);
            iv.setContentDescription(null);
            final LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(18), dp(18));
            ilp.setMarginEnd(dp(12));
            row.addView(iv, ilp);
        }

        final TextView item = new TextView(activity);
        item.setText(label);
        item.setTextSize(14);
        item.setTypeface(item.getTypeface(), android.graphics.Typeface.BOLD);
        item.setTextColor(red ? 0xFFFF5E54 : 0xF5FFFFFF);
        item.setSingleLine(true);
        item.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(item, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (badgeText != null && !badgeText.isEmpty()) {
            final TextView badge = new TextView(activity);
            badge.setText(badgeText);
            badge.setTypeface(BrowserDialogs.interTypeface(activity),
                    android.graphics.Typeface.BOLD);
            badge.setTextSize(10);
            badge.setTextColor(badgeAccentBlue ? 0xFF64B5FF : 0x99FFFFFF);
            badge.setBackgroundResource(badgeAccentBlue ? R.drawable.bg_pill_active : R.drawable.bg_chip);
            badge.setPadding(dp(8), dp(2), dp(8), dp(2));
            final LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.setMarginStart(dp(8));
            row.addView(badge, blp);
        }

        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(1);
        lp.bottomMargin = dp(1);
        parent.addView(row, lp);
        row.setOnClickListener(v -> {
            if (menuActionFired) return;
            menuActionFired = true;
            dismissAll();
            action.run();
        });
    }

    private static String firstNonEmptyTrimmed(String... candidates) {
        if (candidates == null) return "";
        for (String c : candidates) {
            if (c != null) {
                final String trimmed = c.trim();
                if (!trimmed.isEmpty()) return trimmed;
            }
        }
        return "";
    }

    public static void copyToClipboard(Activity activity, String text) {
        copyToClipboard(activity, text, "URL");
    }

    public static void copyToClipboard(Activity activity, String text, String label) {
        copyToClipboard(activity, text, label, false);
    }

    public static void copyToClipboard(Activity activity, String text, String label, boolean sensitive) {
        if (activity == null || text == null || text.isEmpty()) return;
        final ClipboardManager cm = (ClipboardManager)
                activity.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) return;
        final ClipData clip = ClipData.newPlainText(label != null ? label : "Text", text);
        if (sensitive && Build.VERSION.SDK_INT >= 33) {
            final PersistableBundle extras = new PersistableBundle();
            extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
            clip.getDescription().setExtras(extras);
        }
        cm.setPrimaryClip(clip);
        Toast.makeText(activity, "Copied", Toast.LENGTH_SHORT).show();
    }

    /**
     * [F4] This used to throw an uncaught ActivityNotFoundException on devices
     * with no share target (also reachable from navigator.share()). It now
     * reports whether the sheet was actually shown.
     */
    public static boolean shareText(Activity activity, String text) {
        if (activity == null || TextUtils.isEmpty(text)) return false;
        try {
            final Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("text/plain");
            i.putExtra(Intent.EXTRA_TEXT, text);
            final Intent chooser = Intent.createChooser(i, "Share");
            if (chooser == null) return false;
            activity.startActivity(chooser);
            return true;
        } catch (Exception e) {
            Toast.makeText(activity, "No share app available", Toast.LENGTH_SHORT).show();
            return false;
        }
    }

    private int dp(int px) {
        return BrowserDialogs.dp(activity, px);
    }
}
