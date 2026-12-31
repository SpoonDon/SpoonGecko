package com.spoongecko.browser;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;
import android.widget.Toast;

import org.mozilla.geckoview.AllowOrDeny;
import org.mozilla.geckoview.GeckoResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Handles external app handoffs for web URLs, custom schemes (including magnet:),
 * and sanitized intent:// navigations, extracted from MainActivity.
 */
final class ExternalUriRouter {

    private static final String TAG = "SpoonGecko";

    interface Host {
        boolean isAlive();
        TabManager getTabManager();
        ScreenController getScreen();
        void trackExternalAppDialog(Dialog d);
        void restoreHomePanelIfActiveTabEmpty(Tab tab);
    }

    private final Activity activity;
    private final Host host;

    ExternalUriRouter(Activity activity, Host host) {
        this.activity = activity;
        this.host = host;
    }

    void handleExternalAppNavigation(
            Tab tab,
            String uri,
            List<ExternalAppOpener.TargetApp> specializedApps,
            GeckoResult<AllowOrDeny> result) {
        if (result == null) return;
        final TabManager tabManager = host.getTabManager();
        if (!host.isAlive() || tab == null || tabManager == null || !tabManager.getTabs().contains(tab)) {
            result.complete(AllowOrDeny.ALLOW);
            return;
        }
        final BrowserSettings.ExternalLinksMode mode = BrowserSettings.getExternalLinksMode(activity);
        if (mode == BrowserSettings.ExternalLinksMode.NEVER) {
            tab.externalAppBypassHost = ExternalAppOpener.normalizeHost(uri);
            result.complete(AllowOrDeny.ALLOW);
            return;
        }
        final Uri parsed = ExternalAppOpener.parseSafeExternalUri(uri);
        if (parsed == null || specializedApps == null || specializedApps.isEmpty()) {
            result.complete(AllowOrDeny.ALLOW);
            return;
        }
        if (mode == BrowserSettings.ExternalLinksMode.ALWAYS
                && !tab.isPrivate
                && specializedApps.size() == 1) {
            if (ExternalAppOpener.launchInComponent(activity, parsed, specializedApps.get(0).component)) {
                if (TextUtils.equals(tab.pendingLoadUrl, uri)) {
                    tab.pendingLoadUrl = null;
                }
                tab.isLoading = false;
                tab.loadProgress = 0;
                if (tab == tabManager.getActiveTab() && host.getScreen() != null) {
                    host.getScreen().setProgressBarVisible(false);
                }
                result.complete(AllowOrDeny.DENY);
                closeOrphanExternalTab(tab);
            } else {
                tab.externalAppBypassHost = ExternalAppOpener.normalizeHost(uri);
                tab.externalAppBypassUntilMs = SystemClock.elapsedRealtime() + 3000L;
                result.complete(AllowOrDeny.ALLOW);
            }
            return;
        }
        host.trackExternalAppDialog(ExternalAppOpener.showNavigationPromptDialog(
                activity,
                uri,
                tab.isPrivate,
                specializedApps,
                allowInBrowser -> {
                    if (!host.isAlive() || !tabManager.getTabs().contains(tab)) {
                        result.complete(AllowOrDeny.DENY);
                        return;
                    }
                    if (Boolean.TRUE.equals(allowInBrowser)) {
                        tab.externalAppBypassHost = ExternalAppOpener.normalizeHost(uri);
                        tab.externalAppBypassUntilMs = SystemClock.elapsedRealtime() + 3000L;
                        result.complete(AllowOrDeny.ALLOW);
                    } else {
                        if (TextUtils.equals(tab.pendingLoadUrl, uri)) {
                            tab.pendingLoadUrl = null;
                        }
                        tab.isLoading = false;
                        tab.loadProgress = 0;
                        if (tab == tabManager.getActiveTab() && host.getScreen() != null) {
                            host.getScreen().setProgressBarVisible(false);
                        }
                        result.complete(AllowOrDeny.DENY);
                        closeOrphanExternalTab(tab);
                    }
                },
                host::trackExternalAppDialog));
    }

    void openExternalUriForTab(Tab tab, String uri) {
        if (uri == null || uri.trim().isEmpty()) return;
        if (!host.isAlive()) return;
        try {
            final String trimmed = uri.trim();
            final boolean isPrivate = tab != null && tab.isPrivate;
            if (ExtensionManager.get().handleSubscriptionUri(
                    activity, trimmed, isPrivate, () -> closeOrphanExternalTab(tab))) {
                return;
            }
            final Uri parsed = Uri.parse(trimmed);
            final String scheme = parsed.getScheme();
            final BrowserSettings.ExternalLinksMode mode = BrowserSettings.getExternalLinksMode(activity);

            if ("intent".equalsIgnoreCase(scheme)) {
                final Intent intent = Intent.parseUri(trimmed, Intent.URI_INTENT_SCHEME);
                final String explicitFallback = safeHttpFallbackUrl(intent.getStringExtra("browser_fallback_url"));
                final String action = intent.getAction();
                if (action != null && !Intent.ACTION_VIEW.equals(action)) {
                    if (explicitFallback != null) loadFallbackInTab(tab, explicitFallback);
                    else closeOrphanExternalTab(tab);
                    return;
                }
                if (action == null) intent.setAction(Intent.ACTION_VIEW);
                sanitizeExternalIntent(intent, activity.getPackageName());
                if (activity.getPackageName().equalsIgnoreCase(intent.getPackage())) {
                    if (explicitFallback != null) loadFallbackInTab(tab, explicitFallback);
                    else closeOrphanExternalTab(tab);
                    return;
                }
                final Uri dataUri = intent.getData();
                if (dataUri == null || ExternalAppOpener.isBlockedExternalScheme(dataUri.getScheme())) {
                    if (explicitFallback != null) loadFallbackInTab(tab, explicitFallback);
                    else closeOrphanExternalTab(tab);
                    return;
                }
                intent.setDataAndType(dataUri, null);
                String resolvedFallback = explicitFallback != null
                        ? explicitFallback
                        : buildMarketWebFallback(dataUri);
                if (resolvedFallback == null && ExternalAppOpener.isHttpOrHttps(dataUri.getScheme())) {
                    resolvedFallback = safeHttpFallbackUrl(dataUri.toString());
                }
                final String fallbackUrl = resolvedFallback;
                final int missingRes = ExternalAppOpener.isMagnetUri(dataUri)
                        ? R.string.open_magnet_none : R.string.open_in_app_none;
                if (mode == BrowserSettings.ExternalLinksMode.NEVER) {
                    if (fallbackUrl != null) {
                        loadFallbackInTab(tab, fallbackUrl);
                    } else {
                        Toast.makeText(activity, missingRes, Toast.LENGTH_SHORT).show();
                        closeOrphanExternalTab(tab);
                    }
                    return;
                }
                final List<ExternalAppOpener.TargetApp> apps =
                        ExternalAppOpener.queryAppsForIntent(activity, intent);
                if (apps.isEmpty()) {
                    if (fallbackUrl != null) {
                        loadFallbackInTab(tab, fallbackUrl);
                    } else {
                        if (mode != BrowserSettings.ExternalLinksMode.ALWAYS
                                || isPrivate
                                || !ExternalAppOpener.launchPreparedIntent(activity, intent, null)) {
                            Toast.makeText(activity, missingRes, Toast.LENGTH_LONG).show();
                        }
                        closeOrphanExternalTab(tab);
                    }
                    return;
                }
                if (mode == BrowserSettings.ExternalLinksMode.ALWAYS && !isPrivate && apps.size() == 1) {
                    if (!ExternalAppOpener.launchPreparedIntent(activity, intent, apps.get(0).component)) {
                        if (fallbackUrl != null) {
                            loadFallbackInTab(tab, fallbackUrl);
                        } else {
                            Toast.makeText(activity, R.string.open_in_app_launch_failed, Toast.LENGTH_SHORT).show();
                            closeOrphanExternalTab(tab);
                        }
                    } else {
                        closeOrphanExternalTab(tab);
                    }
                    return;
                }
                final String preview = ExternalAppOpener.isMagnetUri(dataUri)
                        ? ExternalAppOpener.formatMagnetPreview(activity, dataUri)
                        : (!TextUtils.isEmpty(dataUri.toString()) ? dataUri.toString() : trimmed);
                final Runnable fallbackAction = fallbackUrl != null
                        ? () -> loadFallbackInTab(tab, fallbackUrl)
                        : null;
                host.trackExternalAppDialog(ExternalAppOpener.showExternalIntentPromptDialog(
                        activity, preview, intent, isPrivate, apps, fallbackUrl, fallbackAction,
                        () -> closeOrphanExternalTab(tab)));
                return;
            }

            if (ExternalAppOpener.isBlockedExternalScheme(scheme)) {
                closeOrphanExternalTab(tab);
                return;
            }
            final boolean isMagnet = ExternalAppOpener.isMagnetUri(parsed);
            final int missingRes = isMagnet ? R.string.open_magnet_none : R.string.open_in_app_none;
            final String marketWebFallback = buildMarketWebFallback(parsed);
            if (mode == BrowserSettings.ExternalLinksMode.NEVER) {
                if (marketWebFallback != null) {
                    loadFallbackInTab(tab, marketWebFallback);
                } else {
                    Toast.makeText(activity, missingRes, Toast.LENGTH_SHORT).show();
                    closeOrphanExternalTab(tab);
                }
                return;
            }
            final Intent intent = new Intent(Intent.ACTION_VIEW, parsed);
            intent.addCategory(Intent.CATEGORY_BROWSABLE);
            final List<ExternalAppOpener.TargetApp> apps =
                    ExternalAppOpener.queryAppsForIntent(activity, intent);
            if (apps.isEmpty()) {
                if (marketWebFallback != null) {
                    loadFallbackInTab(tab, marketWebFallback);
                } else {
                    if (mode != BrowserSettings.ExternalLinksMode.ALWAYS
                            || isPrivate
                            || !ExternalAppOpener.launchPreparedIntent(activity, intent, null)) {
                        Toast.makeText(activity, missingRes, Toast.LENGTH_LONG).show();
                    }
                    closeOrphanExternalTab(tab);
                }
                return;
            }
            if (mode == BrowserSettings.ExternalLinksMode.ALWAYS && !isPrivate && apps.size() == 1) {
                if (!ExternalAppOpener.launchPreparedIntent(activity, intent, apps.get(0).component)) {
                    if (marketWebFallback != null) {
                        loadFallbackInTab(tab, marketWebFallback);
                    } else {
                        Toast.makeText(activity, R.string.open_in_app_launch_failed, Toast.LENGTH_SHORT).show();
                        closeOrphanExternalTab(tab);
                    }
                } else {
                    closeOrphanExternalTab(tab);
                }
                return;
            }
            final String preview = isMagnet
                    ? ExternalAppOpener.formatMagnetPreview(activity, parsed)
                    : trimmed;
            final Runnable fallbackAction = marketWebFallback != null
                    ? () -> loadFallbackInTab(tab, marketWebFallback)
                    : null;
            host.trackExternalAppDialog(ExternalAppOpener.showExternalIntentPromptDialog(
                    activity, preview, intent, isPrivate, apps, marketWebFallback, fallbackAction,
                    () -> closeOrphanExternalTab(tab)));
        } catch (Exception e) {
            Log.e(TAG, "open external uri failed: " + e.getClass().getSimpleName());
        }
    }

    static String safeHttpFallbackUrl(String rawFallback) {
        final Uri u = ExternalAppOpener.parseSafeExternalUri(rawFallback);
        if (u == null || !ExternalAppOpener.isHttpOrHttps(u.getScheme())) return null;
        return rawFallback.trim();
    }

    static String browserUrlForContextMenu(String rawUrl) {
        final String webUrl = safeHttpFallbackUrl(rawUrl);
        if (webUrl != null) return webUrl;
        if (rawUrl == null || rawUrl.trim().isEmpty()) return null;
        try {
            return buildMarketWebFallback(Uri.parse(rawUrl.trim()));
        } catch (RuntimeException e) {
            return null;
        }
    }

    static void sanitizeExternalIntent(Intent intent, String selfPackage) {
        if (intent == null) return;
        intent.setComponent(null);
        intent.setSelector(null);
        intent.setClipData(null);
        intent.setSourceBounds(null);
        intent.replaceExtras((Bundle) null);
        final Set<String> categories = intent.getCategories();
        if (categories != null && !categories.isEmpty()) {
            for (String c : new ArrayList<>(categories)) {
                intent.removeCategory(c);
            }
        }
        intent.setFlags(0);
        intent.addCategory(Intent.CATEGORY_BROWSABLE);
        final Uri data = intent.getData();
        intent.setDataAndType(data, null);
        if (selfPackage != null && selfPackage.equalsIgnoreCase(intent.getPackage())) {
            intent.setPackage(selfPackage);
        }
    }

    private static String buildMarketWebFallback(Uri parsed) {
        if (parsed == null || !"market".equalsIgnoreCase(parsed.getScheme())) return null;
        final String host = parsed.getHost();
        final String basePath;
        final String requiredParam;
        if ("details".equalsIgnoreCase(host)) {
            basePath = "https://play.google.com/store/apps/details";
            requiredParam = "id";
        } else if ("search".equalsIgnoreCase(host)) {
            basePath = "https://play.google.com/store/search";
            requiredParam = "q";
        } else {
            return null;
        }
        final String encodedQuery = parsed.getEncodedQuery();
        if (TextUtils.isEmpty(encodedQuery)) return null;
        final Uri.Builder builder = Uri.parse(basePath).buildUpon();
        boolean hasRequired = false;
        for (String part : encodedQuery.split("&")) {
            if (part.isEmpty()) continue;
            final int eq = part.indexOf('=');
            if (eq <= 0) continue;
            final String key = Uri.decode(part.substring(0, eq)).toLowerCase(Locale.ROOT);
            if (!isAllowedMarketParam(key)) continue;
            final String rawValue = part.substring(eq + 1).replace('+', ' ');
            final String value = Uri.decode(rawValue);
            if (value == null || value.isEmpty() || containsControlChar(value)) continue;
            if (key.equals(requiredParam)) hasRequired = true;
            builder.appendQueryParameter(key, value);
        }
        return hasRequired ? builder.build().toString() : null;
    }

    private static boolean isAllowedMarketParam(String key) {
        return "id".equals(key)
                || "q".equals(key)
                || "c".equals(key)
                || "hl".equals(key)
                || "gl".equals(key)
                || "referrer".equals(key)
                || "pcampaignid".equals(key);
    }

    private static boolean containsControlChar(String s) {
        for (int i = 0; i < s.length(); i++) {
            final char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f) return true;
        }
        return false;
    }

    private void closeOrphanExternalTab(Tab tab) {
        final TabManager tabManager = host.getTabManager();
        if (!host.isAlive() || tab == null || tabManager == null) return;
        if (!tab.openedByPage || tab.hasContent
                || !TextUtils.isEmpty(tab.url)
                || !TextUtils.isEmpty(tab.pendingLoadUrl)
                || !TextUtils.isEmpty(tab.reloadOnOpen)
                || tabManager.count() <= 1) {
            host.restoreHomePanelIfActiveTabEmpty(tab);
            return;
        }
        final int idx = tabManager.getTabs().indexOf(tab);
        if (idx >= 0) {
            tabManager.closeTab(idx);
        } else {
            host.restoreHomePanelIfActiveTabEmpty(tab);
        }
    }

    private void loadFallbackInTab(Tab tab, String url) {
        final TabManager tabManager = host.getTabManager();
        if (url == null || url.isEmpty() || !host.isAlive()) return;
        final Tab target = tab != null ? tab : (tabManager == null ? null : tabManager.getActiveTab());
        if (target == null) return;
        target.externalAppBypassHost = ExternalAppOpener.normalizeHost(url);
        target.externalAppBypassUntilMs = SystemClock.elapsedRealtime() + 3000L;
        target.pendingLoadUrl = url;
        target.failedUrl = null;
        target.hasLoadError = false;
        if (tabManager != null && target == tabManager.getActiveTab()) {
            host.getScreen().showHomePanel(false);
        }
        if (target.session.isOpen()) {
            target.session.loadUri(url);
        } else {
            target.reloadOnOpen = url;
        }
    }
}
