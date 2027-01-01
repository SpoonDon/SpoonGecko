package com.spoongecko.browser;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;

import org.mozilla.geckoview.AllowOrDeny;
import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoSessionSettings;
import org.mozilla.geckoview.GeckoView;
import org.mozilla.geckoview.WebExtension;
import org.mozilla.geckoview.WebResponse;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Owns the single extensions toolbar button, its dropdown list of active
 * extensions, and the GeckoView popup window shown for browser/page actions.
 */
final class ExtensionToolbar {

    private static final String TAG = "SpoonGecko";
    private static final Set<String> POPUP_BROWSER_SCHEMES = new HashSet<>(Arrays.asList(
            "http", "https", "about", "data", "blob", "ws", "wss", "javascript",
            "moz-extension", "extension"));

    private final ExtensionManager manager;
    private final Handler main;
    private final List<LinearLayout> toolbarContainers = new ArrayList<>();
    private int toolbarGeneration = 0;

    private Activity pendingPopupActivity;
    private Dialog activePopupDialog;
    private GeckoSession activePopupSession;
    private String activePopupExtensionId;

    /** The list of active extensions opened by the toolbar's extensions button (null when closed). */
    private PopupWindow extensionMenu;
    /** The rows inside {@link #extensionMenu}, kept so an open list can follow changes. */
    private LinearLayout extensionMenuRows;
    private Runnable extensionMenuRelayout;

    ExtensionToolbar(ExtensionManager manager, Handler main) {
        this.manager = manager;
        this.main = main;
    }

    void registerToolbar(LinearLayout container) {
        if (container == null) return;
        pruneToolbarContainers();
        if (!toolbarContainers.contains(container)) {
            toolbarContainers.add(container);
        }
    }

    void attachToolbar(LinearLayout container) {
        if (container == null) return;
        registerToolbar(container);
        rebuildToolbar();
    }

    void clearPendingPopupActivity(Activity a) {
        if (this.pendingPopupActivity == a) this.pendingPopupActivity = null;
    }

    void onActivityDestroyed(Activity a) {
        if (pendingPopupActivity == a) pendingPopupActivity = null;
        if (extensionMenu != null && extensionMenu.getContentView() != null) {
            final Activity menuOwner = ExtensionManager.findActivity(
                    extensionMenu.getContentView().getContext());
            if (menuOwner == a) dismissExtensionMenu();
        }
        for (int i = toolbarContainers.size() - 1; i >= 0; i--) {
            final LinearLayout c = toolbarContainers.get(i);
            if (c == null || ExtensionManager.findActivity(c.getContext()) == a) {
                toolbarContainers.remove(i);
            }
        }
    }

    void dismissPopupIfMatching(String extensionId) {
        if (extensionId != null && extensionId.equals(activePopupExtensionId)) {
            dismissActiveActionPopup();
        }
    }

    GeckoResult<GeckoSession> toggleActionPopup(WebExtension extension,
                                                WebExtension.Action action) {
        if (extension != null
                && activePopupDialog != null
                && activePopupDialog.isShowing()
                && extension.id.equals(activePopupExtensionId)) {
            dismissActiveActionPopup();
            return null;
        }
        return openActionPopup(extension, action);
    }

    private void pruneToolbarContainers() {
        for (int i = toolbarContainers.size() - 1; i >= 0; i--) {
            final LinearLayout c = toolbarContainers.get(i);
            final Activity a = c == null ? null : ExtensionManager.findActivity(c.getContext());
            if (c == null || (a != null && !ExtensionManager.isUiAvailable(a))) {
                toolbarContainers.remove(i);
            }
        }
    }

    /**
     * The toolbar shows ONE extensions button (the puzzle-piece icon) instead of one
     * button per extension, so any number of extensions takes the room of a single button.
     */
    void rebuildToolbar() {
        if (toolbarContainers.isEmpty()) return;
        manager.runOnMain(() -> {
            pruneToolbarContainers();
            if (toolbarContainers.isEmpty()) return;
            final int generation = ++toolbarGeneration;
            final boolean hasActions = !activeToolbarActions().isEmpty();
            if (!hasActions) {
                dismissExtensionMenu();
            }
            for (LinearLayout container : new ArrayList<>(toolbarContainers)) {
                try {
                    final Context c = container.getContext();
                    if (!hasActions) {
                        if (container.getChildCount() > 0) {
                            container.removeAllViews();
                        }
                        if (container.getVisibility() != View.GONE) {
                            container.setVisibility(View.GONE);
                        }
                        continue;
                    }
                    if (container.getChildCount() == 1 && container.getChildAt(0) instanceof ImageButton) {
                        if (container.getVisibility() != View.VISIBLE) {
                            container.setVisibility(View.VISIBLE);
                        }
                        continue;
                    }
                    container.removeAllViews();
                    final ImageButton button = new ImageButton(c);
                    button.setBackground(new android.graphics.drawable.RippleDrawable(
                            android.content.res.ColorStateList.valueOf(c.getColor(R.color.glass_ripple)), null, null));
                    button.setScaleType(ImageView.ScaleType.FIT_CENTER);
                    button.setPadding(dp(c, 12), dp(c, 12), dp(c, 12), dp(c, 12));
                    button.setMinimumWidth(dp(c, 48));
                    button.setMinimumHeight(dp(c, 48));
                    button.setContentDescription("Extensions");
                    button.setImageResource(R.drawable.ic_extension);
                    button.setOnClickListener(this::toggleExtensionMenu);
                    container.addView(button, new LinearLayout.LayoutParams(
                            dp(c, 48), dp(c, 48)));
                    if (container.getVisibility() != View.VISIBLE) {
                        container.setVisibility(View.VISIBLE);
                    }
                } catch (Exception e) {
                    Log.w(TAG, "rebuildToolbar failed", e);
                }
            }
            if (hasActions && extensionMenu != null && extensionMenu.isShowing() && extensionMenuRows != null) {
                fillExtensionMenu(extensionMenuRows, extensionMenuRows.getContext(), generation);
                if (extensionMenuRelayout != null) extensionMenuRelayout.run();
            }
        });
    }

    /** The toolbar actions that are shown: those of extensions that are not turned off. */
    private List<Map.Entry<String, WebExtension.Action>> activeToolbarActions() {
        final List<Map.Entry<String, WebExtension.Action>> out = new ArrayList<>();
        final Map<String, WebExtension> installed = manager.getInstalledMap();
        for (Map.Entry<String, WebExtension.Action> entry : manager.getToolbarActions().entrySet()) {
            if (entry.getValue() == null) continue;
            final WebExtension ext = installed.get(entry.getKey());
            if (ext != null && ext.metaData != null && !ext.metaData.enabled) continue;
            out.add(entry);
        }
        return out;
    }

    /** Opens (or closes) the list of active extensions under the extensions button. */
    private void toggleExtensionMenu(View anchor) {
        if (extensionMenu != null && extensionMenu.isShowing()) {
            dismissExtensionMenu();
            return;
        }
        final Context c = anchor.getContext();
        final Activity owner = ExtensionManager.findActivity(c);
        if (owner instanceof MainActivity) {
            ((MainActivity) owner).ensureActiveForPopup();
        } else if (ExtensionManager.isUiAvailable(owner)) {
            manager.setCurrentActivity(owner);
        }
        final int pad = dp(c, 6);
        final FrameLayout card = new FrameLayout(c);
        card.setBackgroundResource(R.drawable.bg_glass_dialog);
        card.setPadding(pad, pad, pad, pad);
        card.setClipToOutline(true);

        final ScrollView scroll = new ScrollView(c);
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        scroll.setVerticalScrollBarEnabled(false);
        final int innerRadius = dp(c, 14);
        scroll.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), innerRadius);
            }
        });
        scroll.setClipToOutline(true);

        final LinearLayout rows = new LinearLayout(c);
        rows.setOrientation(LinearLayout.VERTICAL);
        fillExtensionMenu(rows, c, toolbarGeneration);
        if (rows.getChildCount() == 0) return;

        scroll.addView(rows, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        final PopupWindow popup = new PopupWindow(card, dp(c, 260),
                ViewGroup.LayoutParams.WRAP_CONTENT, true);
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        popup.setOutsideTouchable(true);
        popup.setElevation(dp(c, 8));
        popup.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING);
        extensionMenu = popup;
        extensionMenuRows = rows;

        final int[] lastPlacement = {-1, -1, -1, -1};
        final Runnable computeAndApply = () -> {
            if (!anchor.isAttachedToWindow()) return;
            if (owner != null && (owner.isFinishing() || owner.isDestroyed())) return;
            final int windowW = owner != null ? DialogFit.windowWidth(owner)
                    : c.getResources().getDisplayMetrics().widthPixels;
            final int windowH = owner != null ? DialogFit.windowHeight(owner)
                    : c.getResources().getDisplayMetrics().heightPixels;
            final Rect visible = owner != null ? DialogFit.visibleBounds(owner)
                    : new Rect(0, 0, windowW, windowH);
            final int safeLeft = Math.max(dp(c, 8), visible.left + dp(c, 8));
            final int safeRight = Math.min(windowW - dp(c, 8), visible.right - dp(c, 8));
            final int safeTop = Math.max(dp(c, 16), visible.top + dp(c, 8));
            final int safeBottom = Math.min(windowH - dp(c, 16), visible.bottom - dp(c, 8));

            final int width = Math.min(dp(c, 260),
                    Math.max(dp(c, 120), Math.min((int) (windowW * 0.92f), safeRight - safeLeft)));
            final int contentW = Math.max(dp(c, 60), width - pad * 2);
            rows.measure(
                    View.MeasureSpec.makeMeasureSpec(contentW, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            final int wanted = rows.getMeasuredHeight() + pad * 2;

            final int[] anchorInWindow = new int[2];
            anchor.getLocationInWindow(anchorInWindow);
            final int spaceBelow = Math.max(0,
                    safeBottom - (anchorInWindow[1] + anchor.getHeight() + dp(c, 8)));
            final int spaceAbove = Math.max(0, anchorInWindow[1] - dp(c, 8) - safeTop);
            final boolean openAbove = spaceBelow < Math.min(wanted, dp(c, 160))
                    && spaceAbove > spaceBelow;
            final int available = Math.max(dp(c, 48), openAbove ? spaceAbove : spaceBelow);
            final int popupH = Math.min(wanted, available);

            final int x = Math.max(safeLeft, Math.min(safeRight - width,
                    anchorInWindow[0] + anchor.getWidth() - width));
            final int y = openAbove
                    ? Math.max(safeTop, anchorInWindow[1] - popupH - dp(c, 8))
                    : Math.max(safeTop, Math.min(safeBottom - popupH,
                            anchorInWindow[1] + anchor.getHeight() + dp(c, 8)));

            if (popupH >= wanted && scroll.getScrollY() != 0) {
                scroll.scrollTo(0, 0);
            }

            try {
                if (!popup.isShowing()) {
                    lastPlacement[0] = x;
                    lastPlacement[1] = y;
                    lastPlacement[2] = width;
                    lastPlacement[3] = popupH;
                    popup.setWidth(width);
                    popup.setHeight(popupH);
                    popup.showAtLocation(anchor, Gravity.TOP | Gravity.LEFT, x, y);
                } else if (x != lastPlacement[0] || y != lastPlacement[1]
                        || width != lastPlacement[2] || popupH != lastPlacement[3]) {
                    lastPlacement[0] = x;
                    lastPlacement[1] = y;
                    lastPlacement[2] = width;
                    lastPlacement[3] = popupH;
                    popup.update(x, y, width, popupH);
                }
            } catch (Exception e) {
                Log.w(TAG, "could not show the extensions list", e);
                dismissExtensionMenu();
            }
        };

        extensionMenuRelayout = computeAndApply;
        computeAndApply.run();
        if (!popup.isShowing()) {
            dismissExtensionMenu();
            return;
        }

        final Runnable stopResizeWatch = owner != null
                ? DialogFit.watch(owner, computeAndApply) : null;
        final Runnable stopAnchorWatch = DialogFit.watchAnchor(anchor, computeAndApply);
        popup.setOnDismissListener(() -> {
            if (stopResizeWatch != null) stopResizeWatch.run();
            stopAnchorWatch.run();
            if (extensionMenu == popup) {
                extensionMenu = null;
                extensionMenuRows = null;
                extensionMenuRelayout = null;
            }
        });
    }

    /** (Re)builds the rows of the list: icon + name of every active extension. */
    private void fillExtensionMenu(LinearLayout rows, Context c, int generation) {
        rows.removeAllViews();
        final Map<String, WebExtension> installed = manager.getInstalledMap();
        for (Map.Entry<String, WebExtension.Action> entry : activeToolbarActions()) {
            final View row = extensionMenuRow(c, installed.get(entry.getKey()),
                    entry.getValue(), generation);
            final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(c, 2);
            lp.bottomMargin = dp(c, 2);
            rows.addView(row, lp);
        }
    }

    private View extensionMenuRow(Context c, WebExtension ext, final WebExtension.Action action,
                                  final int generation) {
        final LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(c, 48));
        row.setPadding(dp(c, 12), dp(c, 10), dp(c, 14), dp(c, 10));
        row.setBackgroundResource(R.drawable.bg_glass_menu_item);
        row.setContentDescription(extensionLabel(ext, action));
        final boolean actionEnabled = !Boolean.FALSE.equals(action.enabled);
        row.setClickable(actionEnabled);
        row.setFocusable(actionEnabled);
        row.setEnabled(actionEnabled);
        row.setAlpha(actionEnabled ? 1f : 0.4f);

        final ImageView icon = new ImageView(c);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        icon.setImageResource(R.drawable.ic_extension);
        row.addView(icon, new LinearLayout.LayoutParams(dp(c, 28), dp(c, 28)));
        if (action.icon != null) {
            action.icon.getBitmap(48).accept(bitmap -> main.post(() -> {
                if (bitmap != null && generation == toolbarGeneration) {
                    icon.setImageBitmap(bitmap);
                }
            }));
        }

        final TextView label = new TextView(c);
        label.setText(extensionLabel(ext, action));
        label.setTextColor(0xFFFFFFFF);
        label.setTextSize(14);
        label.setTypeface(label.getTypeface(), Typeface.BOLD);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMarginStart(dp(c, 12));
        row.addView(label, lp);

        if (action.badgeText != null && !action.badgeText.isEmpty()) {
            final TextView badge = new TextView(c);
            badge.setText(action.badgeText);
            badge.setTextSize(11);
            badge.setSingleLine(true);
            badge.setPadding(dp(c, 6), dp(c, 2), dp(c, 6), dp(c, 2));
            badge.setTextColor(action.badgeTextColor != null ? action.badgeTextColor : 0xFFFFFFFF);
            final GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(c, 8));
            bg.setColor(action.badgeBackgroundColor != null
                    ? action.badgeBackgroundColor : 0xFF4A90E2);
            badge.setBackground(bg);
            final LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.setMarginStart(dp(c, 8));
            row.addView(badge, blp);
        }

        if (actionEnabled) {
            row.setOnClickListener(v -> {
                final Activity owner = ExtensionManager.findActivity(c);
                if (owner instanceof MainActivity) {
                    ((MainActivity) owner).ensureActiveForPopup();
                } else if (ExtensionManager.isUiAvailable(owner)) {
                    manager.setCurrentActivity(owner);
                }
                if (ExtensionManager.isUiAvailable(owner)) {
                    pendingPopupActivity = owner;
                    main.post(() -> {
                        if (pendingPopupActivity == owner) pendingPopupActivity = null;
                    });
                }
                dismissExtensionMenu();
                try {
                    action.click();
                } catch (Exception e) {
                    Log.w(TAG, "action click failed", e);
                }
            });
        }
        return row;
    }

    private static String extensionLabel(WebExtension ext, WebExtension.Action action) {
        if (ext != null) return ExtensionManager.displayName(ext);
        if (action != null && action.title != null && !action.title.isEmpty()) return action.title;
        return "Extension";
    }

    void dismissExtensionMenu() {
        final PopupWindow p = extensionMenu;
        extensionMenu = null;
        extensionMenuRows = null;
        extensionMenuRelayout = null;
        if (p != null) {
            try { p.dismiss(); } catch (Exception ignored) {}
        }
    }

    void dismissActiveActionPopup() {
        final Dialog d = activePopupDialog;
        activePopupDialog = null;
        activePopupSession = null;
        activePopupExtensionId = null;
        if (d != null) {
            try { if (d.isShowing()) d.dismiss(); } catch (Exception ignored) {}
        }
    }

    /**
     * Popup display follows GeckoView's contract: the embedder supplies an
     * already-open GeckoSession; GeckoView then calls loadUri(popupUri) on it.
     */
    GeckoResult<GeckoSession> openActionPopup(WebExtension extension,
                                              WebExtension.Action action) {
        Activity candidate = pendingPopupActivity;
        pendingPopupActivity = null;
        if (!ExtensionManager.isUiAvailable(candidate)) {
            candidate = manager.getCurrentActivity();
        }
        final ExtensionManager.Host host = manager.getHost();
        if (!ExtensionManager.isUiAvailable(candidate) && host instanceof Activity) {
            candidate = (Activity) host;
        }
        if (!ExtensionManager.isUiAvailable(candidate)) {
            candidate = MainActivity.getTopActiveWindow();
        }
        final Activity activity = candidate;
        final GeckoRuntime runtime = manager.getRuntime();
        if (!ExtensionManager.isUiAvailable(activity) || runtime == null) return null;
        dismissActiveActionPopup();
        GeckoSession popupSession = null;
        GeckoView surface = null;
        try {
            final boolean tpEnabled =
                    BrowserSettings.getTrackingLevel(activity) != BrowserSettings.TrackingLevel.OFF;
            final boolean isPrivate = manager.isActiveContextPrivate();
            popupSession = new GeckoSession(
                    new GeckoSessionSettings.Builder()
                            .usePrivateMode(isPrivate)
                            .useTrackingProtection(tpEnabled)
                            .build());
            final Dialog dialog = new Dialog(activity);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            attachPopupDelegates(activity, runtime, popupSession, dialog, isPrivate);

            surface = new GeckoView(activity);
            surface.setBackgroundColor(Color.TRANSPARENT);
            dialog.setContentView(surface);
            if (dialog.getWindow() != null) {
                dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            }

            final GeckoSession sessionRef = popupSession;
            final GeckoView surfaceRef = surface;
            activePopupDialog = dialog;
            activePopupSession = sessionRef;
            activePopupExtensionId = extension != null ? extension.id : null;

            surfaceRef.setSession(sessionRef);
            sessionRef.open(runtime);
            fitActionPopup(activity, dialog);
            DialogFit.followResize(activity, dialog, () -> fitActionPopup(activity, dialog));
            dialog.show();
            manager.trackDialog(activity, dialog, () -> {
                if (activePopupDialog == dialog) {
                    activePopupDialog = null;
                    activePopupSession = null;
                    activePopupExtensionId = null;
                }
                try { surfaceRef.releaseSession(); } catch (Exception ignored) {}
                try { sessionRef.close(); } catch (Exception ignored) {}
            });
            return GeckoResult.fromValue(sessionRef);
        } catch (Exception e) {
            Log.w(TAG, "could not open extension popup", e);
            dismissActiveActionPopup();
            if (surface != null) {
                try { surface.releaseSession(); } catch (Exception ignored) {}
            }
            if (popupSession != null) {
                try { popupSession.close(); } catch (Exception ignored) {}
            }
            return null;
        }
    }

    private void attachPopupDelegates(final Activity activity,
                                      final GeckoRuntime runtime,
                                      final GeckoSession popupSession,
                                      final Dialog dialog,
                                      final boolean isPrivate) {
        if (activity instanceof MainActivity) {
            final MainActivity mainAct = (MainActivity) activity;
            final BrowserPrompts prompts = mainAct.getPrompts();
            if (prompts != null) popupSession.setPromptDelegate(prompts);
            popupSession.setPrintDelegate(PdfSupport.createPrintDelegate(
                    activity, runtime, new PdfSupport.TabInfoProvider() {
                        @Override public String getTitle() { return "Extension"; }
                        @Override public String getUrl() { return null; }
                        @Override public boolean isPrivate() { return isPrivate; }
                    }));
            popupSession.setSelectionActionDelegate(
                    new SearchSelectionDelegate(activity, text -> {
                        final String searchUrl = BrowserSettings.searchUrlForQuery(activity, text);
                        if (activity instanceof ExtensionManager.Host) {
                            ((ExtensionManager.Host) activity).openExtensionTab(searchUrl, true);
                        } else {
                            manager.openInBrowserTab(searchUrl);
                        }
                    }));
            popupSession.setPermissionDelegate(new GeckoSession.PermissionDelegate() {
                @Override
                public void onAndroidPermissionsRequest(
                        GeckoSession session, String[] permissions, Callback callback) {
                    mainAct.requestAndroidPermissions(permissions, callback);
                }

                @Override
                public GeckoResult<Integer> onContentPermissionRequest(
                        GeckoSession session, ContentPermission perm) {
                    if (perm == null) {
                        return GeckoResult.fromValue(ContentPermission.VALUE_DENY);
                    }
                    final GeckoResult<Integer> res = new GeckoResult<>();
                    main.post(() -> mainAct.showContentPermissionDialog(perm.uri, perm.permission, res));
                    return res;
                }

                @Override
                public void onMediaPermissionRequest(
                        GeckoSession session, String uri, MediaSource[] video,
                        MediaSource[] audio, MediaCallback callback) {
                    main.post(() -> mainAct.showMediaPermissionDialog(uri, video, audio, callback));
                }
            });
        }

        popupSession.setContentDelegate(new GeckoSession.ContentDelegate() {
            @Override
            public void onCloseRequest(GeckoSession session) {
                main.post(() -> {
                    try { if (dialog.isShowing()) dialog.dismiss(); } catch (Exception ignored) {}
                });
            }

            @Override
            public void onExternalResponse(GeckoSession session, WebResponse response) {
                if (response == null) return;
                main.post(() -> {
                    final Context ctx = manager.getAppContext() != null
                            ? manager.getAppContext() : activity.getApplicationContext();
                    if (ctx != null) {
                        try {
                            DownloadEngine.get(ctx).enqueue(runtime,
                                    DownloadEngine.requestFromResponse(response, null, isPrivate));
                        } catch (Exception e) {
                            Log.w(TAG, "popup external download failed", e);
                        }
                    }
                });
            }

            @Override
            public void onCrash(GeckoSession session) {
                main.post(() -> {
                    try { if (dialog.isShowing()) dialog.dismiss(); } catch (Exception ignored) {}
                });
            }

            @Override
            public void onKill(GeckoSession session) {
                main.post(() -> {
                    try { if (dialog.isShowing()) dialog.dismiss(); } catch (Exception ignored) {}
                });
            }
        });

        popupSession.setNavigationDelegate(new GeckoSession.NavigationDelegate() {
            @Override
            public GeckoResult<AllowOrDeny> onLoadRequest(
                    GeckoSession session, LoadRequest request) {
                final String uri = request != null ? request.uri : null;
                final String scheme = uriScheme(uri);
                if (scheme == null || "file".equals(scheme) || "javascript".equals(scheme)
                        || (request.isRedirect && ("data".equals(scheme) || "blob".equals(scheme)))) {
                    return GeckoResult.deny();
                }
                if (POPUP_BROWSER_SCHEMES.contains(scheme)) {
                    if (LocalNetworkAccess.needsPermissionFor(activity, uri)) {
                        if (activity instanceof MainActivity) {
                            main.post(() -> ((MainActivity) activity).requestLocalNetworkAccess(uri));
                        }
                        return GeckoResult.deny();
                    }
                    return null;
                }
                main.post(() -> {
                    final ExtensionManager.Host h = (activity instanceof ExtensionManager.Host)
                            ? (ExtensionManager.Host) activity : manager.getHost();
                    if (h != null) h.openExternalUri(uri);
                });
                return GeckoResult.deny();
            }

            @Override
            public GeckoResult<GeckoSession> onNewSession(GeckoSession source, String finalUri) {
                if (!BrowserDelegates.isAllowedNewSessionUri(finalUri)) {
                    return GeckoResult.fromValue(null);
                }
                final GeckoResult<GeckoSession> result = new GeckoResult<>();
                main.post(() -> {
                    final ExtensionManager.Host h = (activity instanceof ExtensionManager.Host)
                            ? (ExtensionManager.Host) activity : manager.getHost();
                    GeckoSession tabSession = null;
                    if (h != null) {
                        try { tabSession = h.openExtensionTab(null, true); } catch (Exception e) {
                            Log.w(TAG, "popup onNewSession failed", e);
                        }
                    }
                    if (tabSession != null) {
                        result.complete(tabSession);
                        try { if (dialog.isShowing()) dialog.dismiss(); } catch (Exception ignored) {}
                    } else {
                        result.completeExceptionally(new IllegalStateException("No host window"));
                    }
                });
                return result;
            }
        });
    }

    static String uriScheme(String uri) {
        if (uri == null) return null;
        try {
            final String scheme = Uri.parse(uri).getScheme();
            return scheme == null ? null : scheme.toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return null;
        }
    }

    private static void fitActionPopup(Activity activity, Dialog dialog) {
        final Window w = dialog.getWindow();
        if (w == null) return;
        final int width = Math.min(dp(activity, 340), (int) (DialogFit.windowWidth(activity) * 0.9f));
        final int height = Math.min(dp(activity, 420), (int) (DialogFit.windowHeight(activity) * 0.9f));
        w.setLayout(width, height);
    }

    private static int dp(Context c, int v) {
        return BrowserDialogs.dp(c, v);
    }
}
