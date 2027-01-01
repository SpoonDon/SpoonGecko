package com.spoongecko.browser;

import android.app.Activity;
import android.net.Uri;
import android.text.TextUtils;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;
import org.mozilla.geckoview.AllowOrDeny;
import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoSession.NavigationDelegate.LoadRequest;
import org.mozilla.geckoview.WebRequestError;
import org.mozilla.geckoview.WebResponse;

import java.io.File;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class BrowserDelegates {
    private static final String TAG = "SpoonGecko";

    /** Schemes Gecko itself can load; everything else goes to the system. */
    // [F10] "moz-extension" and "extension" MUST be in this list: every
    // WebExtension page (uBlock Origin dashboard/options, Dark Reader
    // settings, popup pages opened as tabs, ...) lives under these internal
    // schemes. Without them onLoadRequest DENIED each such load, so the
    // dashboard tab opened blank. Both spellings are allowed to cover
    // whichever scheme the GeckoView version reports.
    private static final Set<String> BROWSER_SCHEMES = new HashSet<>(Arrays.asList(
            "http", "https", "about", "data", "blob", "file", "ws", "wss", "javascript",
            "moz-extension", "extension"));
    private static final Set<String> NEW_SESSION_SCHEMES = new HashSet<>(Arrays.asList(
            "http", "https", "about", "data", "blob", "moz-extension", "extension"));

    static boolean isAllowedNewSessionUri(String rawUri) {
        if (rawUri == null) return true;
        final String trimmed = rawUri.trim();
        if (trimmed.isEmpty()) return true;
        final String scheme = uriScheme(trimmed);
        return scheme != null && NEW_SESSION_SCHEMES.contains(scheme);
    }

    public interface Host {
        TabManager getTabManager();
        HistoryStore getHistoryStore();
        void persistAllTabs();
        void removeFlashGuard();
        void setProgressBarVisible(boolean visible);
        void setLoadProgress(int progress);                                  // [H5]
        void showContextMenu(int x, int y,
                             GeckoSession.ContentDelegate.ContextElement element);
        void setFullScreen(boolean fullScreen);
        Tab createNewSessionTab();                                           // [F6]
        void requestAndroidPermissions(String[] permissions,
                                       GeckoSession.PermissionDelegate.Callback callback);
        void showContentPermissionDialog(String uri, int type, GeckoResult<Integer> result);
        default void showContentPermissionDialog(Tab tab, String uri, int type, GeckoResult<Integer> result) {
            showContentPermissionDialog(uri, type, result);
        }
        void showMediaPermissionDialog(String uri,
                GeckoSession.PermissionDelegate.MediaSource[] video,
                GeckoSession.PermissionDelegate.MediaSource[] audio,
                GeckoSession.PermissionDelegate.MediaCallback callback);    // [H3]
        default void showMediaPermissionDialog(Tab tab, String uri,
                GeckoSession.PermissionDelegate.MediaSource[] video,
                GeckoSession.PermissionDelegate.MediaSource[] audio,
                GeckoSession.PermissionDelegate.MediaCallback callback) {
            showMediaPermissionDialog(uri, video, audio, callback);
        }
        default boolean applyPerSiteDesktopMode(Tab tab, String uri) { return false; }
        void onTabLocationChanged(Tab tab, String url);                      // [H4]
        void onTabLoadError(Tab tab, String failedUrl);
        void openExternalUri(String uri);                                    // [M3]
        void openExternalUriForTab(Tab tab, String uri);
        void handleExternalAppNavigation(
                Tab tab,
                String uri,
                List<ExternalAppOpener.TargetApp> specializedApps,
                GeckoResult<AllowOrDeny> result);
        void downloadFile(String url, String mime, String contentDisposition); // [M3]
        void onSessionGone(Tab tab, boolean crashed);                        // [M9]
        void onPageStarted(Tab tab, String url);
        void onNavigationDenied(Tab tab);
        void updateToolbarState();
        /**
         * [LAN] Android 17 blocks connections to the user's own network until
         * "local network" access is granted. Asks for it, then loads uri.
         */
        void requestLocalNetworkAccess(String uri);
        /**
         * [DOWNLOAD] A page started a download (attachment, download attribute, a type GeckoView
         * can't show, blob: ...). The response is read directly. Returns false if the app could
         * not take it, in which case the old URL-only download is used.
         */
        boolean onDownloadResponse(Tab tab, WebResponse response);
        /** [DOWNLOAD] A page started a navigation matching a previewable file extension: verify headers before downloading vs opening in tab. */
        void handleDownloadNavigation(Tab tab, String url, String referrer, GeckoResult<AllowOrDeny> result);
        /** [POPUP] The new tab has been handed to GeckoView, which opens its session itself. */
        void onNewSessionReturned(Tab tab);
        void onTabScrollChanged(Tab tab, int scrollX, int scrollY);
        void onFaviconDiscovered(Tab tab, String pageUrl, String iconUrl, String fallbackUrl);
        void onPageFaviconFallback(Tab tab, String pageUrl);
        void onTabTitleChanged(Tab tab);
        GeckoSession.PrintDelegate createPrintDelegate(Tab tab);
    }

    private final Activity activity;
    private final Host host;
    private final BrowserPrompts prompts;    // [H1]

    public BrowserDelegates(Activity activity, Host host, BrowserPrompts prompts) {
        this.activity = activity;
        this.host = host;
        this.prompts = prompts;
    }

    public void attach(final Tab tab) {
        final boolean[] disarmedTop = {false};
        final int[] lastProgress = {-1};
        final String[] lastBaseLocation = {baseLocationWithoutFragment(tab.url)};
        attachProgress(tab, disarmedTop, lastProgress, lastBaseLocation);
        attachContent(tab);
        attachPermission(tab);
        attachNavigation(tab, disarmedTop, lastBaseLocation);
        // [H1] Without a PromptDelegate, alert()/confirm()/prompt(), <select>
        // menus, <input type=file>, HTTP auth and share requests all did nothing.
        tab.session.setPromptDelegate(prompts);
        tab.session.setScrollDelegate(new GeckoSession.ScrollDelegate() {
            @Override
            public void onScrollChanged(GeckoSession session, int scrollX, int scrollY) {
                tab.scrollY = scrollY;
                if (scrollY <= 24) {
                    disarmedTop[0] = false;
                    return;
                }
                if (!disarmedTop[0]) {
                    disarmedTop[0] = true;
                    activity.runOnUiThread(() -> host.onTabScrollChanged(tab, scrollX, scrollY));
                }
            }
        });
        // [MEDIA] Lets audio/video keep playing in the background: see MediaPlaybackController.
        tab.session.setMediaSessionDelegate(MediaPlaybackController.get().delegateFor(activity, tab));
        final GeckoSession.PrintDelegate printDelegate = host.createPrintDelegate(tab);
        if (printDelegate != null) {
            tab.session.setPrintDelegate(printDelegate);
        }
    }

    private void attachProgress(final Tab tab, final boolean[] disarmedTop,
                                final int[] lastProgress, final String[] lastBaseLocation) {
        tab.session.setProgressDelegate(new GeckoSession.ProgressDelegate() {
            @Override
            public void onSessionStateChange(GeckoSession sess, GeckoSession.SessionState st) {
                tab.latestState = st;
                if (!tab.isPrivate) host.persistAllTabs();
            }

            @Override
            public void onPageStart(GeckoSession sess, String url) {
                if (url == null || url.startsWith("about:") || ErrorPages.isErrorPageUri(url)) return;
                tab.url = url;
                tab.pendingLoadUrl = url;
                tab.failedUrl = null;
                tab.scrollY = 0;
                tab.hasLoadError = false;
                tab.isLoading = true;
                tab.loadProgress = 0;
                disarmedTop[0] = false;
                lastBaseLocation[0] = baseLocationWithoutFragment(url);
                lastProgress[0] = 0;
                activity.runOnUiThread(() -> host.onPageStarted(tab, url));
            }

            // [H5] The progress bar used to stay at 0% forever because onProgressChange
            // was never implemented.
            @Override
            public void onProgressChange(GeckoSession sess, int progress) {
                if (progress == lastProgress[0]) return;
                lastProgress[0] = progress;
                tab.loadProgress = progress;
                tab.isLoading = progress < 100;
                if (tab == host.getTabManager().getActiveTab()) {
                    activity.runOnUiThread(() -> host.setLoadProgress(progress));
                }
            }

            @Override
            public void onPageStop(GeckoSession sess, boolean success) {
                if (!tab.isPrivate) host.persistAllTabs();
                // Record completed non-private, non-error page loads with URL and timestamp.
                if (success
                        && !tab.isPrivate
                        && !tab.hasLoadError
                        && !TextUtils.isEmpty(tab.url)
                        && !ErrorPages.isErrorPageUri(tab.url)
                        && !ErrorPages.isErrorTitle(tab.title)) {
                    host.getHistoryStore().recordVisit(
                            tab.url, tab.title, System.currentTimeMillis());
                }
                lastProgress[0] = -1;
                tab.isLoading = false;
                tab.loadProgress = success ? 100 : 0;
                if (success && !tab.hasLoadError) {
                    tab.deaths = 0;
                    tab.lastDeathAt = 0L;
                    tab.failedUrl = null;
                    tab.pendingLoadUrl = null;
                    tab.httpsUpgradeSourceUrl = null;
                    tab.httpsUpgradeTargetUrl = null;
                    tab.httpsUpgradeFromPage = false;
                    tab.httpsUpgradeTriggerUrl = null;
                    clearPendingHttpsBypass(tab);
                    tab.externalAppBypassUntilMs = 0L;
                }
                tab.downloadBypassUrl = null;
                tab.downloadBypassRedirectUrl = null;
                final String loadedUrl = (success && !tab.hasLoadError) ? tab.url : null;
                activity.runOnUiThread(() -> {
                    if (tab == host.getTabManager().getActiveTab()) {
                        host.setProgressBarVisible(false);
                    }
                    if (loadedUrl != null && !loadedUrl.isEmpty()) {
                        host.onPageFaviconFallback(tab, loadedUrl);
                    }
                });
            }
        });
    }

    private void attachContent(final Tab tab) {
        tab.session.setContentDelegate(new GeckoSession.ContentDelegate() {
            @Override
            public void onTitleChange(GeckoSession sess, String title) {
                tab.title = title == null ? "" : title;
                activity.runOnUiThread(() -> host.onTabTitleChanged(tab));
            }

            @Override
            public void onFirstContentfulPaint(GeckoSession session) {
                tab.hasContent = true;
                tab.deaths = 0;
                tab.lastDeathAt = 0L;
                host.removeFlashGuard();
            }

            @Override
            public void onWebAppManifest(GeckoSession sess, JSONObject manifest) {
                final String iconUrl = pickManifestIcon(manifest, tab.url);
                if (iconUrl != null && !iconUrl.isEmpty()) {
                    final String pageUrl = tab.url;
                    activity.runOnUiThread(() ->
                            host.onFaviconDiscovered(tab, pageUrl, iconUrl, null));
                }
            }

            @Override
            public void onFullScreen(GeckoSession sess, boolean fullScreen) {
                activity.runOnUiThread(() -> host.setFullScreen(fullScreen));
            }

            @Override
            public void onCloseRequest(GeckoSession sess) {
                activity.runOnUiThread(() -> {
                    if (sess != tab.session) return;
                    int idx = host.getTabManager().getTabs().indexOf(tab);
                    if (idx >= 0) host.getTabManager().closeTab(idx, 350L);
                });
            }

            @Override
            public void onContextMenu(GeckoSession sess, int x, int y,
                                      GeckoSession.ContentDelegate.ContextElement element) {
                activity.runOnUiThread(() -> host.showContextMenu(x, y, element));
            }

            // [M3] Gecko could not render the response (Content-Disposition:
            // attachment, unknown type, ...) — i.e. a download. Route it to the
            // system DownloadManager via the host.
            @Override
            public void onExternalResponse(GeckoSession sess, WebResponse response) {
                tab.pendingLoadUrl = null;
                tab.isLoading = false;
                tab.loadProgress = 0;
                final String uri = response.uri;
                final String mime = header(response, "content-type");
                final String disposition = header(response, "content-disposition");
                activity.runOnUiThread(() -> {
                    if (tab == host.getTabManager().getActiveTab()) {
                        host.setProgressBarVisible(false);
                    }
                    // [DOWNLOAD] The page's own response is read directly, so cookies, POST results
                    // and blob: files all work. The old URL-only request is just the fallback.
                    if (!host.onDownloadResponse(tab, response)) {
                        if (!tab.isPrivate) {
                            host.downloadFile(uri, mime, disposition);
                        } else {
                            DownloadCore.closeQuietly(response.body);
                            android.widget.Toast.makeText(
                                    activity, "Download could not start", android.widget.Toast.LENGTH_SHORT).show();
                        }
                    }
                });
            }

            // [M9] Content process death. The session is closed and unusable.
            // [KILL] The host KEEPS the tab and gives it a fresh session that carries its saved
            // state (see MainActivity.onSessionGone): closing it here is what used to empty the
            // tab list whenever Android reclaimed the page processes of a backgrounded app.
            // A report from a session the tab no longer uses (it was already replaced) is stale
            // and must not touch the tab again.
            @Override
            public void onCrash(GeckoSession sess) {
                activity.runOnUiThread(() -> {
                    if (sess == tab.session) host.onSessionGone(tab, true);
                });
            }

            @Override
            public void onKill(GeckoSession sess) {
                activity.runOnUiThread(() -> {
                    if (sess == tab.session) host.onSessionGone(tab, false);
                });
            }
        });
    }

    private void attachPermission(final Tab tab) {
        // [PERF] No ContentBlocking.Delegate is set on purpose. The old one had an empty
        // onContentBlocked(), but merely having a delegate makes Gecko report every
        // content-blocking event into Java for every tab. Tracking protection itself
        // (ETP STRICT) is configured on the runtime in ExtensionManager and does not
        // depend on a delegate. Set one again here only if blocked-item UI is ever added.

        tab.session.setPermissionDelegate(new GeckoSession.PermissionDelegate() {
            @Override
            public void onAndroidPermissionsRequest(
                    GeckoSession session, String[] permissions,
                    GeckoSession.PermissionDelegate.Callback callback) {
                host.requestAndroidPermissions(permissions, callback);
            }

            @Override
            public GeckoResult<Integer> onContentPermissionRequest(
                    GeckoSession session,
                    GeckoSession.PermissionDelegate.ContentPermission perm) {
                if (perm == null) {
                    return GeckoResult.fromValue(
                            GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY);
                }
                final GeckoResult<Integer> result = new GeckoResult<>();
                final String uri = perm.uri;
                final int type = perm.permission;
                activity.runOnUiThread(() -> host.showContentPermissionDialog(tab, uri, type, result));
                return result;
            }

            // [H3] Camera/microphone requests used to be granted with no user
            // interaction at all (callback.grant(video[0], audio[0]) straight
            // away) — a serious privacy hole. Ask the user first.
            @Override
            public void onMediaPermissionRequest(
                    GeckoSession session, String uri,
                    GeckoSession.PermissionDelegate.MediaSource[] video,
                    GeckoSession.PermissionDelegate.MediaSource[] audio,
                    GeckoSession.PermissionDelegate.MediaCallback callback) {
                activity.runOnUiThread(() ->
                        host.showMediaPermissionDialog(tab, uri, video, audio, callback));
            }
        });
    }

    private void attachNavigation(final Tab tab, final boolean[] disarmedTop,
                                  final String[] lastBaseLocation) {
        tab.session.setNavigationDelegate(new GeckoSession.NavigationDelegate() {
            @Override
            public void onCanGoBack(GeckoSession sess, boolean value) {
                tab.canGoBack = value;
                if (tab == host.getTabManager().getActiveTab()) host.updateToolbarState();
            }

            @Override
            public void onCanGoForward(GeckoSession sess, boolean value) {
                tab.canGoForward = value;
                if (tab == host.getTabManager().getActiveTab()) host.updateToolbarState();
            }

            // [H4] onPageStart only fires for top-level document loads; it never
            // fires for redirects already in flight or SPA pushState navigations,
            // so the URL bar used to show stale addresses. onLocationChange is
            // the authoritative signal.
            @Override
            public void onLocationChange(GeckoSession sess, String url,
                    List<GeckoSession.PermissionDelegate.ContentPermission> perms,
                    Boolean hasUserGesture) {
                if (url == null) return;
                // [LAN] Never let the data: URI of our own error page leak into the
                // URL bar / saved tab URL; the failed address stays shown instead.
                if (ErrorPages.isErrorPageUri(url)) return;
                final boolean isBlank = "about:blank".equals(url);
                if (!isBlank || tab.historyStepPending) {
                    tab.pendingLoadUrl = null;
                }
                tab.hasLoadError = false;
                tab.failedUrl = null;
                // [F14] tab.url is the sanitized value ("" for about:blank);
                // the URL bar must receive THAT, not the raw url — otherwise
                // every fresh tab left "about:blank" sitting in the bar.
                tab.url = isBlank ? "" : url;
                if (isBlank) {
                    lastBaseLocation[0] = "";
                    tab.scrollY = 0;
                    disarmedTop[0] = false;
                } else if (!url.startsWith("about:")) {
                    final String baseLoc = baseLocationWithoutFragment(url);
                    if (!baseLoc.equals(lastBaseLocation[0])) {
                        lastBaseLocation[0] = baseLoc;
                        tab.scrollY = 0;
                        disarmedTop[0] = false;
                    }
                }
                if (!isBlank && !TextUtils.isEmpty(tab.externalAppBypassHost)) {
                    final String locHost = ExternalAppOpener.normalizeHost(url);
                    if (locHost == null
                            || !ExternalAppOpener.sameNavigationSite(locHost, tab.externalAppBypassHost)) {
                        tab.externalAppBypassHost = null;
                    }
                }
                if (tab == host.getTabManager().getActiveTab()) {
                    activity.runOnUiThread(() -> host.onTabLocationChanged(tab, tab.url));
                }
            }

            // [M3] mailto:, tel:, sms:, geo:, market:, intent:, ... were silently
            // failing inside Gecko. Hand them to the system and cancel the load.
            @Override
            public GeckoResult<AllowOrDeny> onLoadRequest(
                    GeckoSession sess, LoadRequest request) {
                if (request == null) {
                    return null;
                }
                final String uri = request.uri;
                final String scheme = uriScheme(uri);
                if (scheme == null) {
                    tab.pendingLoadUrl = null;
                    tab.isLoading = false;
                    activity.runOnUiThread(() -> host.onNavigationDenied(tab));
                    return GeckoResult.deny();
                }
                final boolean isWindowNav =
                        request.target != GeckoSession.NavigationDelegate.TARGET_WINDOW_NONE;
                if (request.isRedirect && "javascript".equals(scheme)) {
                    tab.pendingLoadUrl = null;
                    tab.isLoading = false;
                    activity.runOnUiThread(() -> host.onNavigationDenied(tab));
                    return GeckoResult.deny();
                }
                if (ErrorPages.HTTPS_BYPASS_SCHEME.equals(scheme)) {
                    final String approvedUrl = consumeHttpsBypass(tab, uri, isWindowNav, request.isRedirect);
                    if (approvedUrl != null) {
                        tab.pendingLoadUrl = approvedUrl;
                        tab.url = approvedUrl;
                        activity.runOnUiThread(() -> {
                            if (sess == tab.session) {
                                sess.loadUri(approvedUrl);
                            }
                        });
                    } else {
                        tab.pendingLoadUrl = null;
                        tab.isLoading = false;
                        activity.runOnUiThread(() -> host.onNavigationDenied(tab));
                    }
                    return GeckoResult.deny();
                }
                if (BROWSER_SCHEMES.contains(scheme)) {
                    if ("file".equals(scheme)) {
                        if (!request.isDirectNavigation) {
                            final String triggerScheme = uriScheme(request.triggerUri);
                            if (!"file".equals(triggerScheme)) {
                                tab.pendingLoadUrl = null;
                                tab.isLoading = false;
                                activity.runOnUiThread(() -> host.onNavigationDenied(tab));
                                return GeckoResult.deny();
                            }
                        }
                        if (isRestrictedFileUri(activity, uri)) {
                            tab.pendingLoadUrl = null;
                            tab.isLoading = false;
                            activity.runOnUiThread(() -> host.onNavigationDenied(tab));
                            return GeckoResult.deny();
                        }
                    }
                    if (!isWindowNav) {
                        return null;
                    }
                    // [LAN] On Android 17+ a connection to the user's own network is
                    // blocked until "local network" access is granted, and the failure
                    // is a long hang followed by a timeout. Ask first instead; the
                    // host loads the page once the user has answered.
                    if (LocalNetworkAccess.needsPermissionFor(activity, uri)) {
                        activity.runOnUiThread(() -> host.requestLocalNetworkAccess(uri));
                        return GeckoResult.deny();
                    }
                    // [HTTPS-ONLY] Upgrade public HTTP URLs to HTTPS; bypasses are accepted only via
                    // the one-shot HTTPS_BYPASS_SCHEME capability token embedded in the error page.
                    if (BrowserSettings.isHttpsOnlyMode(activity)
                            && "http".equals(scheme)
                            && request.isRedirect
                            && tab.httpsUpgradeTargetUrl != null
                            && HttpsOnlyController.sameHost(uri, tab.httpsUpgradeTargetUrl)
                            && !HttpsOnlyController.isHostAllowedForSession(uri, tab.isPrivate)) {
                        final String retryHttpsUrl = tab.httpsUpgradeTargetUrl != null
                                ? tab.httpsUpgradeTargetUrl
                                : HttpsOnlyController.toHttps(uri);
                        tab.httpsUpgradeSourceUrl = null;
                        tab.httpsUpgradeTargetUrl = null;
                        tab.httpsUpgradeFromPage = false;
                        tab.httpsUpgradeTriggerUrl = null;
                        final String bypassToken = ErrorPages.generateHttpsBypassToken();
                        tab.pendingHttpsBypassUrl = uri;
                        tab.pendingHttpsBypassHost = HttpsOnlyController.extractExceptionKey(uri);
                        tab.pendingHttpsBypassToken = bypassToken;
                        tab.hasLoadError = true;
                        tab.failedUrl = retryHttpsUrl;
                        tab.pendingLoadUrl = null;
                        tab.url = uri;
                        activity.runOnUiThread(() -> {
                            if (sess == tab.session) {
                                sess.loadUri(ErrorPages.buildHttpsOnly(uri, retryHttpsUrl, bypassToken));
                                host.onTabLoadError(tab, uri);
                            }
                        });
                        return GeckoResult.deny();
                    }
                    final boolean matchingHttpsUpgrade = uri != null
                            && tab.httpsUpgradeTargetUrl != null
                            && uri.equals(tab.httpsUpgradeTargetUrl);
                    final boolean upgradedPageNav = matchingHttpsUpgrade && tab.httpsUpgradeFromPage;
                    final String upgradedTrigger = matchingHttpsUpgrade
                            ? tab.httpsUpgradeTriggerUrl : null;
                    if (matchingHttpsUpgrade) {
                        tab.httpsUpgradeFromPage = false;
                        tab.httpsUpgradeTriggerUrl = null;
                    }
                    if (HttpsOnlyController.shouldUpgrade(activity, uri, tab.isPrivate)) {
                        final String upgraded = HttpsOnlyController.toHttps(uri);
                        tab.httpsUpgradeSourceUrl = uri;
                        tab.httpsUpgradeTargetUrl = upgraded;
                        tab.httpsUpgradeFromPage = !request.isDirectNavigation;
                        tab.httpsUpgradeTriggerUrl = request.triggerUri != null
                                ? request.triggerUri : tab.url;
                        clearPendingHttpsBypass(tab);
                        tab.pendingLoadUrl = upgraded;
                        tab.url = uri;
                        activity.runOnUiThread(() -> {
                            if (sess == tab.session) {
                                sess.loadUri(upgraded);
                            }
                        });
                        return GeckoResult.deny();
                    }
                    final boolean pageInitiatedNav = !request.isDirectNavigation || upgradedPageNav;
                    final String effectiveTriggerUri = request.triggerUri != null
                            ? request.triggerUri : upgradedTrigger;
                    // [DOWNLOAD] A link a PAGE started that points at a previewable media/text file
                    // (mp3, mp4, txt, ...) is verified via headers so real files download instead of
                    // opening the inline viewer, while HTML landing pages still open in the tab.
                    // Typed addresses and loads the app starts itself are never touched.
                    if (DownloadPolicy.shouldInterceptNavigation(activity, uri,
                            pageInitiatedNav && effectiveTriggerUri != null)
                            && !uri.equals(tab.downloadBypassUrl)
                            && !uri.equals(tab.downloadBypassRedirectUrl)) {
                        final GeckoResult<AllowOrDeny> decision = new GeckoResult<>();
                        host.handleDownloadNavigation(tab, uri, effectiveTriggerUri, decision);
                        return decision;
                    }
                    if (ExternalAppOpener.isHttpOrHttps(scheme)
                            && !request.isRedirect
                            && request.target == GeckoSession.NavigationDelegate.TARGET_WINDOW_CURRENT
                            && host.applyPerSiteDesktopMode(tab, uri)) {
                        return GeckoResult.deny();
                    }
                    if (ExternalAppOpener.isHttpOrHttps(scheme)
                            && pageInitiatedNav
                            && BrowserSettings.getExternalLinksMode(activity)
                                    != BrowserSettings.ExternalLinksMode.NEVER) {
                        final String targetHost = ExternalAppOpener.normalizeHost(uri);
                        final String triggerUrl = effectiveTriggerUri != null
                                ? effectiveTriggerUri : tab.url;
                        final String triggerHost = ExternalAppOpener.normalizeHost(triggerUrl);
                        final boolean sameSiteAsTrigger = triggerHost != null
                                && ExternalAppOpener.sameNavigationSite(targetHost, triggerHost);
                        final boolean bypassedForTab = tab.externalAppBypassHost != null
                                && ExternalAppOpener.sameNavigationSite(targetHost, tab.externalAppBypassHost);
                        final boolean redirectBypassActive = request.isRedirect
                                && tab.externalAppBypassUntilMs > 0L
                                && android.os.SystemClock.elapsedRealtime() <= tab.externalAppBypassUntilMs;
                        final boolean authFlow = ExternalAppOpener.isAuthOrOAuthFlow(uri, triggerUrl);
                        if (targetHost != null && !sameSiteAsTrigger && !authFlow
                                && !bypassedForTab && !redirectBypassActive) {
                            final Uri parsedWebUri = ExternalAppOpener.parseSafeExternalUri(uri);
                            if (parsedWebUri != null) {
                                final List<ExternalAppOpener.TargetApp> cachedApps =
                                        ExternalAppOpener.getCachedSpecializedApps(parsedWebUri);
                                if (cachedApps != null) {
                                    if (cachedApps.isEmpty()) {
                                        return null;
                                    }
                                    final GeckoResult<AllowOrDeny> decision = new GeckoResult<>();
                                    host.handleExternalAppNavigation(tab, uri, cachedApps, decision);
                                    return decision;
                                }
                                final String expectedUrl = tab.url;
                                final GeckoResult<AllowOrDeny> decision = new GeckoResult<>();
                                ExternalAppOpener.querySpecializedAppsAsync(activity, parsedWebUri, specializedApps -> {
                                    if (!TextUtils.equals(expectedUrl, tab.url)) {
                                        decision.complete(AllowOrDeny.ALLOW);
                                        return;
                                    }
                                    if (specializedApps != null && !specializedApps.isEmpty()) {
                                        host.handleExternalAppNavigation(tab, uri, specializedApps, decision);
                                    } else {
                                        decision.complete(AllowOrDeny.ALLOW);
                                    }
                                });
                                return decision;
                            }
                        }
                    }
                    return null;   // null == ALLOW (unhandled)
                }
                if (request.isRedirect && !request.hasUserGesture) {
                    return GeckoResult.deny();
                }
                tab.pendingLoadUrl = null;
                tab.isLoading = false;
                activity.runOnUiThread(() -> {
                    if (tab == host.getTabManager().getActiveTab()) {
                        host.setProgressBarVisible(false);
                    }
                    host.openExternalUriForTab(tab, uri);
                });
                return GeckoResult.deny();
            }

            // [LAN] Without this method GeckoView halts every failed load, so the
            // user was left with a blank page — including for a router or modem
            // whose certificate can't be verified. Return an error page instead.
            // For addresses on the user's own network it offers to continue past
            // a certificate warning (see ErrorPages for the exact policy).
            @Override
            public GeckoResult<String> onLoadError(
                    GeckoSession sess, String uri, WebRequestError error) {
                tab.hasLoadError = true;
                tab.isLoading = false;
                tab.loadProgress = 0;
                final String rawUri = sanitizeFailedUri(uri);
                final String pendingFallback = sanitizeFailedUri(tab.pendingLoadUrl);
                final String failedTarget = rawUri != null ? rawUri : pendingFallback;
                tab.pendingLoadUrl = null;
                tab.downloadBypassUrl = null;
                tab.downloadBypassRedirectUrl = null;
                try {
                    final boolean blocked = ErrorPages.isLocalNetworkBlocked(
                            LocalNetworkAccess.isMissing(activity), failedTarget, error);
                    if (blocked && failedTarget != null) {
                        // The permission is what's missing: ask for it, then reload.
                        activity.runOnUiThread(() -> host.requestLocalNetworkAccess(failedTarget));
                    }
                    String httpFallbackUrl = null;
                    if (!blocked && error != null && error.code == WebRequestError.ERROR_HTTPS_ONLY) {
                        httpFallbackUrl = HttpsOnlyController.toHttp(failedTarget);
                    } else if (!blocked && BrowserSettings.isHttpsOnlyMode(activity)
                            && tab.httpsUpgradeTargetUrl != null
                            && failedTarget != null
                            && (failedTarget.equals(tab.httpsUpgradeTargetUrl)
                                || HttpsOnlyController.sameHost(failedTarget, tab.httpsUpgradeTargetUrl))
                            && !HttpsOnlyController.isHostAllowedForSession(failedTarget, tab.isPrivate)
                            && isHttpsUpgradeFailure(error)) {
                        httpFallbackUrl = tab.httpsUpgradeSourceUrl != null
                                ? tab.httpsUpgradeSourceUrl
                                : HttpsOnlyController.toHttp(failedTarget);
                    }
                    tab.httpsUpgradeSourceUrl = null;
                    tab.httpsUpgradeTargetUrl = null;
                    tab.httpsUpgradeFromPage = false;
                    tab.httpsUpgradeTriggerUrl = null;
                    String bypassToken = null;
                    if (httpFallbackUrl != null && !httpFallbackUrl.isEmpty()) {
                        bypassToken = ErrorPages.generateHttpsBypassToken();
                        tab.pendingHttpsBypassUrl = httpFallbackUrl;
                        tab.pendingHttpsBypassHost = HttpsOnlyController.extractExceptionKey(httpFallbackUrl);
                        tab.pendingHttpsBypassToken = bypassToken;
                    } else {
                        clearPendingHttpsBypass(tab);
                    }
                    if (failedTarget != null) {
                        tab.failedUrl = failedTarget;
                        tab.url = failedTarget;
                        activity.runOnUiThread(() -> {
                            if (sess == tab.session) {
                                host.onTabLoadError(tab, failedTarget);
                            }
                        });
                    }
                    return GeckoResult.fromValue(
                            ErrorPages.build(failedTarget, error, blocked, httpFallbackUrl, bypassToken));
                } catch (Exception e) {
                    clearPendingHttpsBypass(tab);
                    if (failedTarget != null) {
                        tab.failedUrl = failedTarget;
                        tab.url = failedTarget;
                        activity.runOnUiThread(() -> {
                            if (sess == tab.session) {
                                host.onTabLoadError(tab, failedTarget);
                            }
                        });
                    }
                    Log.w(TAG, "onLoadError failed", e);
                    return GeckoResult.fromValue(
                            ErrorPages.build(failedTarget, null, false, null, null));
                }
            }

            @Override
            public GeckoResult<GeckoSession> onNewSession(GeckoSession source, String finalUri) {
                // [F6] The URI is informational only: GeckoView loads finalUri into the
                // returned session itself, so we must not load it here.
                // [POPUP] The returned session must be NEW AND UNOPENED. GeckoView opens it
                // itself, attaching it to the window the page asked for; a session that is
                // already open fails with "Must use an unopened GeckoSession instance" and
                // crashed the app for every target=_blank link and window.open().
                if (!isAllowedNewSessionUri(finalUri)) {
                    return GeckoResult.fromValue(null);
                }
                final GeckoResult<GeckoSession> result = new GeckoResult<>();
                activity.runOnUiThread(() -> {
                    final Tab newTab = host.createNewSessionTab();
                    result.complete(newTab.session);
                    host.onNewSessionReturned(newTab);   // shows it once GeckoView has opened it
                });
                return result;
            }
        });
    }

    static void clearPendingHttpsBypass(Tab tab) {
        if (tab == null) return;
        tab.pendingHttpsBypassUrl = null;
        tab.pendingHttpsBypassHost = null;
        tab.pendingHttpsBypassToken = null;
    }

    /**
     * Validates and atomically consumes a one-shot HTTPS-Only bypass capability URI.
     * Returns the approved http(s) URL (and records the session exception) only when
     * the navigation is top-level, non-redirect, and presents the exact pending token.
     */
    static String consumeHttpsBypass(Tab tab, String uri, boolean isWindowNav, boolean isRedirect) {
        if (tab == null || !isWindowNav || isRedirect) return null;
        if (!ErrorPageHtml.isSafeHttpsBypassUrl(uri)) return null;
        final String expectedToken = tab.pendingHttpsBypassToken;
        final String approvedUrl = tab.pendingHttpsBypassUrl;
        if (expectedToken == null || expectedToken.isEmpty()
                || !ErrorPageHtml.isSafeHttpUrl(approvedUrl)) {
            return null;
        }
        final String suppliedToken = uri.substring(ErrorPages.HTTPS_BYPASS_PREFIX.length());
        if (!MessageDigest.isEqual(
                suppliedToken.getBytes(StandardCharsets.UTF_8),
                expectedToken.getBytes(StandardCharsets.UTF_8))) {
            return null;
        }
        final String bypassHost = tab.pendingHttpsBypassHost != null
                ? tab.pendingHttpsBypassHost
                : HttpsOnlyController.extractExceptionKey(approvedUrl);
        clearPendingHttpsBypass(tab);
        tab.httpsUpgradeSourceUrl = null;
        tab.httpsUpgradeTargetUrl = null;
        tab.httpsUpgradeFromPage = false;
        tab.httpsUpgradeTriggerUrl = null;
        HttpsOnlyController.allowHostForSession(bypassHost, tab.isPrivate);
        return approvedUrl;
    }

    private static boolean isHttpsUpgradeFailure(WebRequestError e) {
        if (e == null) return false;
        if (e.category == WebRequestError.ERROR_CATEGORY_SECURITY) return true;
        return e.code == WebRequestError.ERROR_CONNECTION_REFUSED
                || e.code == WebRequestError.ERROR_NET_TIMEOUT
                || e.code == WebRequestError.ERROR_NET_RESET
                || e.code == WebRequestError.ERROR_NET_INTERRUPT
                || e.code == WebRequestError.ERROR_UNKNOWN_SOCKET_TYPE
                || e.code == WebRequestError.ERROR_REDIRECT_LOOP;
    }

    private static String sanitizeFailedUri(String uri) {
        if (uri == null) return null;
        final String trimmed = uri.trim();
        if (trimmed.isEmpty() || "about:blank".equals(trimmed)
                || ErrorPages.isErrorPageUri(trimmed)) {
            return null;
        }
        return trimmed;
    }

    private static boolean isRestrictedFileUri(Activity activity, String uri) {
        if (activity == null || uri == null) return true;
        try {
            final String path = Uri.parse(uri).getPath();
            if (path == null || path.isEmpty()) return true;
            return FilePicker.isRestrictedLocalFile(activity, new File(path));
        } catch (RuntimeException e) {
            return true;
        }
    }

    private static String uriScheme(String uri) {
        if (uri == null) return null;
        try {
            String scheme = Uri.parse(uri).getScheme();
            return scheme == null ? null : scheme.toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return null;
        }
    }

    /** Case-insensitive header lookup; WebMessage.headers is a plain map. */
    private static String header(WebResponse response, String lowerCaseName) {
        if (response.headers == null) return null;
        for (Map.Entry<String, String> e : response.headers.entrySet()) {
            if (e.getKey() != null
                    && e.getKey().toLowerCase(Locale.ROOT).equals(lowerCaseName)) {
                return e.getValue();
            }
        }
        return null;
    }

    private static String baseLocationWithoutFragment(String url) {
        if (url == null) return "";
        final int hash = url.indexOf('#');
        return hash >= 0 ? url.substring(0, hash) : url;
    }

    private static String pickManifestIcon(JSONObject manifest, String baseUrl) {
        if (manifest == null) return null;
        final JSONArray icons = manifest.optJSONArray("icons");
        if (icons == null || icons.length() == 0) return null;
        String bestUrl = null;
        int bestScore = -1;
        for (int i = 0; i < icons.length(); i++) {
            final JSONObject icon = icons.optJSONObject(i);
            if (icon == null) continue;
            final String src = icon.optString("src", "").trim();
            if (src.isEmpty()) continue;
            final String type = icon.optString("type", "").toLowerCase(Locale.ROOT);
            if (type.contains("svg")) continue;
            final String resolved = resolveManifestUrl(baseUrl, src);
            if (resolved == null) continue;
            final String lower = resolved.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".svg") || lower.contains(".svg?")) continue;

            int score = 10;
            final String sizes = icon.optString("sizes", "");
            if (!sizes.isEmpty()) {
                for (String token : sizes.trim().toLowerCase(Locale.ROOT).split("\\s+")) {
                    final int x = token.indexOf('x');
                    if (x > 0 && x + 1 < token.length()) {
                        try {
                            final int w = Integer.parseInt(token.substring(0, x));
                            if (w >= 48 && w <= 192) score = Math.max(score, 50);
                            else if (w > 0) score = Math.max(score, 30);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
            }
            if (score > bestScore) {
                bestScore = score;
                bestUrl = resolved;
            }
        }
        return bestUrl;
    }

    private static String resolveManifestUrl(String baseUrl, String rawSrc) {
        if (rawSrc == null || rawSrc.isEmpty()) return null;
        final String lowerRaw = rawSrc.toLowerCase(Locale.ROOT);
        if (lowerRaw.startsWith("data:image/")) {
            return lowerRaw.startsWith("data:image/svg") ? null : rawSrc;
        }
        final String resolved;
        if (lowerRaw.startsWith("http://") || lowerRaw.startsWith("https://")) {
            resolved = rawSrc;
        } else {
            if (baseUrl == null || baseUrl.isEmpty()) return null;
            try {
                resolved = URI.create(baseUrl).resolve(rawSrc).toString();
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
        final String lower = resolved.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            return resolved;
        }
        if (lower.startsWith("data:image/") && !lower.startsWith("data:image/svg")) {
            return resolved;
        }
        return null;
    }
}
