package com.spoongecko.browser;

import android.app.Activity;
import android.app.DownloadManager;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.text.TextUtils;
import android.util.Log;
import android.webkit.URLUtil;

import org.mozilla.geckoview.AllowOrDeny;
import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoWebExecutor;
import org.mozilla.geckoview.WebRequest;
import org.mozilla.geckoview.WebResponse;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Bridges GeckoView download responses, header probes for previewable file links,
 * and DownloadManager fallback requests out of MainActivity.
 */
final class DownloadBridge {

    private static final String TAG = "SpoonGecko";

    interface Host {
        boolean isAlive();
        TabManager getTabManager();
        ScreenController getScreen();
        GeckoRuntime getRuntime();
        Handler getUiHandler();
        void askForNotificationPermissionOnce();
        void restoreHomePanelIfActiveTabEmpty(Tab tab);
    }

    private final Activity activity;
    private final Host host;
    private GeckoWebExecutor downloadProbeExecutor;
    private final Set<Runnable> pendingDownloadProbeTimeouts =
            Collections.newSetFromMap(new ConcurrentHashMap<>());

    DownloadBridge(Activity activity, Host host) {
        this.activity = activity;
        this.host = host;
    }

    void destroy() {
        final Handler uiHandler = host.getUiHandler();
        for (Runnable r : new ArrayList<>(pendingDownloadProbeTimeouts)) {
            uiHandler.removeCallbacks(r);
        }
        pendingDownloadProbeTimeouts.clear();
        downloadProbeExecutor = null;
    }

    private GeckoWebExecutor getDownloadProbeExecutor() {
        final GeckoRuntime runtime = host.getRuntime();
        if (downloadProbeExecutor == null && runtime != null) {
            downloadProbeExecutor = new GeckoWebExecutor(runtime);
        }
        return downloadProbeExecutor;
    }

    /**
     * Only auto-close a download tab when a page opened it automatically, nothing was ever
     * painted inside it (preserving countdown/warning/landing pages that sites deliberately open),
     * it has no back history, and at least one other tab remains in the window.
     */
    static boolean shouldAutoCloseDownloadTab(boolean openedByPage, boolean hasContent,
                                              boolean canGoBack, int tabCount) {
        return openedByPage && !hasContent && !canGoBack && tabCount > 1;
    }

    boolean onDownloadResponse(final Tab tab, WebResponse response) {
        Runnable whenStreamDone = null;
        try {
            final TabManager tabManager = host.getTabManager();
            final GeckoRuntime runtime = host.getRuntime();
            if (runtime == null || tab == null || tabManager == null) return false;
            final String mime = responseHeader(response, "content-type");
            final String disposition = responseHeader(response, "content-disposition");
            final String fallbackTitle = tab.title;
            final boolean isPrivate = tab.isPrivate;
            if (shouldAutoCloseDownloadTab(
                    tab.openedByPage, tab.hasContent, tab.canGoBack, tabManager.count())) {
                final int idx = tabManager.getTabs().indexOf(tab);
                if (idx >= 0) {
                    whenStreamDone = tabManager.closeTabDeferringSession(idx);
                }
            }
            if (!BrowserSettings.isPdfViewerEnabled(activity)
                    && response.body != null
                    && PdfSupport.isPdfResponse(response.uri, mime, disposition)) {
                if (PdfSupport.handleExternalPdfResponse(
                        activity, runtime, response, fallbackTitle, isPrivate, whenStreamDone)) {
                    return true;
                }
            }
            host.askForNotificationPermissionOnce();
            DownloadEngine.get(activity).enqueue(runtime,
                    DownloadEngine.requestFromResponse(response, whenStreamDone, isPrivate));
            return true;
        } catch (RuntimeException e) {
            if (whenStreamDone != null) whenStreamDone.run();
            Log.w(TAG, "download engine could not start, using the fallback", e);
            return false;
        }
    }

    void handleDownloadNavigation(
            final Tab tab,
            final String url,
            final String referrer,
            final GeckoResult<AllowOrDeny> result) {
        if (result == null) return;
        final TabManager tabManager = host.getTabManager();
        final GeckoRuntime runtime = host.getRuntime();
        if (!host.isAlive() || tab == null || tabManager == null
                || !tabManager.getTabs().contains(tab)
                || runtime == null || url == null || url.isEmpty()) {
            result.complete(AllowOrDeny.ALLOW);
            return;
        }
        final GeckoWebExecutor exec = getDownloadProbeExecutor();
        if (exec == null) {
            result.complete(AllowOrDeny.ALLOW);
            return;
        }
        final Handler uiHandler = host.getUiHandler();
        final AtomicBoolean settled = new AtomicBoolean(false);
        final Runnable[] timeoutHolder = new Runnable[1];
        final GeckoResult<?>[] fetchResultRef = new GeckoResult<?>[1];
        final Runnable timeoutTask = () -> {
            pendingDownloadProbeTimeouts.remove(timeoutHolder[0]);
            if (fetchResultRef[0] != null) {
                try { fetchResultRef[0].cancel(); } catch (Throwable ignored) {}
            }
            if (settled.compareAndSet(false, true)) {
                if (!host.isAlive() || !tabManager.getTabs().contains(tab)) {
                    result.complete(AllowOrDeny.DENY);
                    return;
                }
                tab.downloadBypassUrl = url;
                result.complete(AllowOrDeny.ALLOW);
            }
        };
        timeoutHolder[0] = timeoutTask;
        pendingDownloadProbeTimeouts.add(timeoutTask);
        uiHandler.postDelayed(timeoutTask, 8000L);
        try {
            final WebRequest.Builder req = new WebRequest.Builder(url).method("GET");
            if (referrer != null && !referrer.isEmpty()) {
                req.referrer(referrer);
            }
            final int flags = tab.isPrivate
                    ? GeckoWebExecutor.FETCH_FLAGS_PRIVATE
                    : GeckoWebExecutor.FETCH_FLAGS_NONE;
            final GeckoResult<WebResponse> fetchResult = exec.fetch(req.build(), flags);
            fetchResultRef[0] = fetchResult;
            fetchResult.accept(resp -> {
                uiHandler.removeCallbacks(timeoutTask);
                pendingDownloadProbeTimeouts.remove(timeoutTask);
                if (!settled.compareAndSet(false, true)) {
                    if (resp != null) DownloadCore.closeQuietly(resp.body);
                    return;
                }
                if (!host.isAlive() || !tabManager.getTabs().contains(tab)) {
                    if (resp != null) DownloadCore.closeQuietly(resp.body);
                    result.complete(AllowOrDeny.DENY);
                    return;
                }
                if (resp == null || resp.body == null
                        || resp.statusCode < 200 || resp.statusCode >= 400) {
                    if (resp != null) DownloadCore.closeQuietly(resp.body);
                    tab.downloadBypassUrl = url;
                    if (resp != null && resp.uri != null && !resp.uri.equals(url)) {
                        tab.downloadBypassRedirectUrl = resp.uri;
                    }
                    result.complete(AllowOrDeny.ALLOW);
                    return;
                }
                final String mime = responseHeader(resp, "content-type");
                final String disp = responseHeader(resp, "content-disposition");
                if (DownloadPolicy.isHtmlPageResponse(mime, disp)) {
                    DownloadCore.closeQuietly(resp.body);
                    tab.downloadBypassUrl = url;
                    if (resp.uri != null && !resp.uri.equals(url)) {
                        tab.downloadBypassRedirectUrl = resp.uri;
                    }
                    result.complete(AllowOrDeny.ALLOW);
                    return;
                }
                if (TextUtils.equals(tab.pendingLoadUrl, url)) {
                    tab.pendingLoadUrl = null;
                }
                tab.isLoading = false;
                tab.loadProgress = 0;
                if (tab == tabManager.getActiveTab()) {
                    host.getScreen().setProgressBarVisible(false);
                }
                result.complete(AllowOrDeny.DENY);
                if (!onDownloadResponse(tab, resp)) {
                    DownloadCore.closeQuietly(resp.body);
                    downloadFile(resp.uri != null ? resp.uri : url, mime, disp, tab.isPrivate);
                }
                host.restoreHomePanelIfActiveTabEmpty(tab);
            }, error -> {
                uiHandler.removeCallbacks(timeoutTask);
                pendingDownloadProbeTimeouts.remove(timeoutTask);
                if (settled.compareAndSet(false, true)) {
                    if (!host.isAlive() || !tabManager.getTabs().contains(tab)) {
                        result.complete(AllowOrDeny.DENY);
                        return;
                    }
                    tab.downloadBypassUrl = url;
                    result.complete(AllowOrDeny.ALLOW);
                }
            });
        } catch (RuntimeException e) {
            uiHandler.removeCallbacks(timeoutTask);
            pendingDownloadProbeTimeouts.remove(timeoutTask);
            if (settled.compareAndSet(false, true)) {
                if (!host.isAlive() || !tabManager.getTabs().contains(tab)) {
                    result.complete(AllowOrDeny.DENY);
                    return;
                }
                tab.downloadBypassUrl = url;
                result.complete(AllowOrDeny.ALLOW);
            }
        }
    }

    void onDownloadLink(String url, String referrer) {
        final TabManager tabManager = host.getTabManager();
        final Tab active = tabManager != null ? tabManager.getActiveTab() : null;
        final boolean isPrivate = active != null && active.isPrivate;
        try {
            host.askForNotificationPermissionOnce();
            DownloadEngine.get(activity).enqueue(host.getRuntime(),
                    DownloadRequest.forUrl(url, referrer, isPrivate));
        } catch (RuntimeException e) {
            Log.w(TAG, "download engine could not start, using the fallback", e);
            downloadFile(url, null, null, isPrivate);
        }
        host.restoreHomePanelIfActiveTabEmpty(active);
    }

    void downloadFile(String url, String mime, String contentDisposition) {
        downloadFile(url, mime, contentDisposition, false);
    }

    void downloadFile(String url, String mime, String contentDisposition, boolean isPrivate) {
        if (isPrivate) {
            android.widget.Toast.makeText(
                    activity, "Download could not start", android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        final String webUrl = MainActivity.safeWebUrl(url);
        if (webUrl == null) return;
        try {
            final DownloadManager dm = (DownloadManager) activity.getSystemService(Context.DOWNLOAD_SERVICE);
            final DownloadManager.Request req = new DownloadManager.Request(Uri.parse(webUrl));
            if (mime != null) req.setMimeType(mime);
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            final String fileName = DownloadNames.sanitize(
                    URLUtil.guessFileName(webUrl, contentDisposition, mime));
            req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName);
            dm.enqueue(req);
        } catch (Exception e) {
            Log.e(TAG, "download failed: " + e.getClass().getSimpleName());
        }
    }

    private static String responseHeader(WebResponse response, String lowerName) {
        if (response == null || response.headers == null) return null;
        for (Map.Entry<String, String> e : response.headers.entrySet()) {
            if (e.getKey() != null && e.getKey().toLowerCase(Locale.ROOT).equals(lowerName)) {
                return e.getValue();
            }
        }
        return null;
    }
}
