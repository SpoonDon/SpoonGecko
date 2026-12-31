package com.spoongecko.browser;

import android.app.Activity;
import android.app.Dialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Queries installed apps and browsers that can open a URL or external Intent and presents a
 * dark-glass prompt/chooser prioritizing domain-matching apps (e.g. Play Store) with options to
 * open in an external app or continue in SpoonGecko.
 */
final class ExternalAppOpener {

    private static final String TAG = "SpoonGecko";
    private static final String PROBE_HOST = "spoongecko-probe.invalid";
    private static final long BROWSER_CACHE_TTL_MS = 60_000L;
    private static final long SPECIALIZED_CACHE_TTL_MS = 60_000L;
    private static final int SPECIALIZED_CACHE_MAX = 128;

    private static final class BrowserCacheSnapshot {
        final Set<String> packages;
        final long capturedAtMs;

        BrowserCacheSnapshot(Set<String> packages, long capturedAtMs) {
            this.packages = packages;
            this.capturedAtMs = capturedAtMs;
        }
    }

    private static final class SpecializedCacheEntry {
        final List<TargetApp> apps;
        final long capturedAtMs;

        SpecializedCacheEntry(List<TargetApp> apps, long capturedAtMs) {
            this.apps = apps;
            this.capturedAtMs = capturedAtMs;
        }
    }

    private static volatile BrowserCacheSnapshot browserCacheSnapshot;
    private static final AtomicBoolean WARMING_BROWSER_CACHE = new AtomicBoolean(false);
    private static final Map<String, SpecializedCacheEntry> SPECIALIZED_CACHE =
            new LinkedHashMap<String, SpecializedCacheEntry>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, SpecializedCacheEntry> eldest) {
                    return size() > SPECIALIZED_CACHE_MAX;
                }
            };
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final ExecutorService QUERY_EXECUTOR = createQueryExecutor();

    private static ExecutorService createQueryExecutor() {
        final ThreadPoolExecutor pool = new ThreadPoolExecutor(
                1, 1, 20L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
            final Thread t = new Thread(r, "spoongecko-extapp-query");
            t.setDaemon(true);
            return t;
        });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    static final class TargetApp {
        final ComponentName component;
        final String packageName;
        final String label;
        final Drawable icon;
        final boolean specialized;

        TargetApp(ComponentName component, String packageName, String label,
                  Drawable icon, boolean specialized) {
            this.component = component;
            this.packageName = packageName;
            this.label = label;
            this.icon = icon;
            this.specialized = specialized;
        }
    }

    private ExternalAppOpener() { }

    static boolean isBlockedExternalScheme(String scheme) {
        if (scheme == null || scheme.isEmpty()) return true;
        final String s = scheme.toLowerCase(Locale.ROOT);
        return "file".equals(s)
                || "content".equals(s)
                || "javascript".equals(s)
                || "data".equals(s)
                || "blob".equals(s)
                || "about".equals(s)
                || "android-app".equals(s)
                || "moz-extension".equals(s)
                || "extension".equals(s)
                || "resource".equals(s)
                || "intent".equals(s)
                || "vbscript".equals(s)
                || "jar".equals(s)
                || "view-source".equals(s)
                || "filesystem".equals(s)
                || "chrome".equals(s);
    }

    static boolean isSupportedUrl(String rawUrl) {
        return parseSafeExternalUri(rawUrl) != null;
    }

    private static boolean hasControlOrWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            final char c = s.charAt(i);
            if (c <= 0x20 || c == 0x7f) return true;
        }
        return false;
    }

    static Uri parseSafeExternalUri(String rawUrl) {
        if (rawUrl == null) return null;
        final String trimmed = rawUrl.trim();
        if (trimmed.isEmpty() || hasControlOrWhitespace(trimmed)) return null;
        final Uri parsed;
        try {
            parsed = Uri.parse(trimmed);
        } catch (RuntimeException e) {
            return null;
        }
        final String scheme = parsed.getScheme();
        if (isBlockedExternalScheme(scheme)) return null;
        if (isHttpOrHttps(scheme)) {
            final String host = parsed.getHost();
            if (host == null || host.trim().isEmpty()) return null;
            final String userInfo = parsed.getUserInfo();
            if (userInfo != null && !userInfo.isEmpty()) return null;
            final int schemeSep = trimmed.indexOf("://");
            if (schemeSep >= 0) {
                int authEnd = trimmed.length();
                for (int i = schemeSep + 3; i < trimmed.length(); i++) {
                    final char c = trimmed.charAt(i);
                    if (c == '/' || c == '\\' || c == '?' || c == '#') {
                        authEnd = i;
                        break;
                    }
                }
                if (trimmed.indexOf('@', schemeSep + 3) >= 0
                        && trimmed.indexOf('@', schemeSep + 3) < authEnd) {
                    return null;
                }
            }
            return parsed;
        }
        final String ssp = parsed.getSchemeSpecificPart();
        return (ssp != null && !ssp.trim().isEmpty()) ? parsed : null;
    }

    static boolean isHttpOrHttps(String scheme) {
        return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
    }

    static boolean isMagnetUri(Uri uri) {
        return uri != null && "magnet".equalsIgnoreCase(uri.getScheme());
    }

    static String formatMagnetPreview(Context context, Uri uri) {
        final String baseTitle = context != null
                ? context.getString(R.string.open_magnet_title)
                : "Magnet link";
        if (uri == null || !isMagnetUri(uri)) return baseTitle;
        try {
            // Note: Uri.getQueryParameter fails on opaque magnet:? URIs, so parse the SSP directly.
            final String ssp = uri.getEncodedSchemeSpecificPart();
            if (ssp == null || ssp.isEmpty()) return baseTitle;
            final int q = ssp.indexOf('?');
            final String query = q >= 0 ? ssp.substring(q + 1) : ssp;
            String displayName = null;
            String infoHash = null;
            for (String part : query.split("&")) {
                final int eq = part.indexOf('=');
                if (eq <= 0 || eq >= part.length() - 1) continue;
                final String key = part.substring(0, eq).toLowerCase(Locale.ROOT);
                final String rawVal = part.substring(eq + 1);
                if ("dn".equals(key) && displayName == null) {
                    final String decoded = Uri.decode(rawVal.replace('+', ' ')).trim();
                    if (!decoded.isEmpty()) {
                        displayName = decoded.length() > 80
                                ? decoded.substring(0, 79) + "\u2026"
                                : decoded;
                    }
                } else if ("xt".equals(key) && infoHash == null) {
                    final String decoded = Uri.decode(rawVal).trim();
                    final int lastColon = decoded.lastIndexOf(':');
                    if (lastColon >= 0 && lastColon < decoded.length() - 1) {
                        final String hash = decoded.substring(lastColon + 1).trim();
                        if (hash.length() >= 8) {
                            infoHash = hash.length() > 12 ? hash.substring(0, 12) + "\u2026" : hash;
                        }
                    }
                }
            }
            if (displayName != null) return baseTitle + " \u00b7 " + displayName;
            if (infoHash != null) return baseTitle + " \u00b7 " + infoHash;
        } catch (RuntimeException ignored) {
        }
        return baseTitle;
    }

    static String normalizeHost(String url) {
        if (url == null || url.isEmpty()) return null;
        try {
            final String host = Uri.parse(url.trim()).getHost();
            if (host == null || host.trim().isEmpty()) return null;
            return host.trim().toLowerCase(Locale.ROOT);
        } catch (RuntimeException e) {
            return null;
        }
    }

    static boolean sameNavigationSite(String hostA, String hostB) {
        if (hostA == null || hostB == null) return false;
        return stripMobilePrefix(hostA).equalsIgnoreCase(stripMobilePrefix(hostB));
    }

    static boolean isAuthOrOAuthFlow(String uri, String triggerUri) {
        return isAuthUrl(uri) || isAuthUrl(triggerUri);
    }

    private static boolean isAuthUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isEmpty()) return false;
        try {
            final Uri u = Uri.parse(rawUrl.trim());
            final String host = u.getHost();
            if (host != null) {
                final String h = host.trim().toLowerCase(Locale.ROOT);
                if (h.equals("accounts.google.com")
                        || h.equals("myaccount.google.com")
                        || h.equals("accounts.youtube.com")
                        || h.equals("login.google.com")
                        || h.equals("accounts.firefox.com")
                        || h.equals("accounts.spotify.com")
                        || h.equals("login.live.com")
                        || h.equals("login.microsoftonline.com")
                        || h.equals("login.yahoo.com")
                        || h.equals("appleid.apple.com")
                        || h.equals("id.apple.com")
                        || h.endsWith(".auth0.com")
                        || h.endsWith(".okta.com")
                        || h.endsWith(".oktapreview.com")) {
                    return true;
                }
            }
            final String path = u.getPath();
            if (path != null) {
                final String p = path.toLowerCase(Locale.ROOT);
                if (p.equals("/o/oauth2")
                        || p.startsWith("/o/oauth2/")
                        || p.equals("/oauth")
                        || p.startsWith("/oauth/")
                        || p.equals("/oauth2")
                        || p.startsWith("/oauth2/")
                        || p.startsWith("/login/oauth/")
                        || p.equals("/servicelogin")
                        || p.startsWith("/servicelogin/")
                        || p.equals("/signin")
                        || p.startsWith("/signin/")) {
                    return true;
                }
            }
        } catch (RuntimeException ignored) {
        }
        return false;
    }

    private static String stripMobilePrefix(String host) {
        final String h = host.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("www.")) return h.substring(4);
        if (h.startsWith("m.")) return h.substring(2);
        if (h.startsWith("mobile.")) return h.substring(7);
        return h;
    }

    static void warmBrowserCacheAsync(Context context) {
        if (context == null) return;
        final Context appCtx = context.getApplicationContext();
        final long now = SystemClock.elapsedRealtime();
        final BrowserCacheSnapshot snapshot = browserCacheSnapshot;
        if (snapshot != null && (now - snapshot.capturedAtMs) < BROWSER_CACHE_TTL_MS) {
            return;
        }
        if (!WARMING_BROWSER_CACHE.compareAndSet(false, true)) return;
        try {
            QUERY_EXECUTOR.execute(() -> {
                try {
                    final PackageManager pm = appCtx.getPackageManager();
                    if (pm != null) {
                        refreshGenericBrowserPackages(pm, appCtx.getPackageName());
                    }
                } finally {
                    WARMING_BROWSER_CACHE.set(false);
                }
            });
        } catch (RuntimeException e) {
            WARMING_BROWSER_CACHE.set(false);
        }
    }

    static String specializedCacheKey(Uri uri) {
        if (uri == null || !isHttpOrHttps(uri.getScheme())) return null;
        final String host = uri.getHost();
        if (host == null || host.trim().isEmpty()) return null;
        final String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        final String normHost = host.trim().toLowerCase(Locale.ROOT);
        final String rawPath = uri.getPath();
        String normPath = "";
        if (rawPath != null && !rawPath.isEmpty() && !"/".equals(rawPath)) {
            normPath = rawPath.charAt(0) == '/' ? rawPath : "/" + rawPath;
            if (normPath.length() > 1 && normPath.endsWith("/")) {
                normPath = normPath.substring(0, normPath.length() - 1);
            }
            if (normPath.length() > 120) {
                normPath = normPath.substring(0, 120);
            }
        }
        return scheme + "://" + normHost + normPath;
    }

    static List<TargetApp> getCachedSpecializedApps(Uri uri) {
        final String key = specializedCacheKey(uri);
        if (key == null) return null;
        final SpecializedCacheEntry entry;
        synchronized (SPECIALIZED_CACHE) {
            entry = SPECIALIZED_CACHE.get(key);
        }
        if (entry == null) return null;
        if ((SystemClock.elapsedRealtime() - entry.capturedAtMs) >= SPECIALIZED_CACHE_TTL_MS) {
            synchronized (SPECIALIZED_CACHE) {
                if (SPECIALIZED_CACHE.get(key) == entry) {
                    SPECIALIZED_CACHE.remove(key);
                }
            }
            return null;
        }
        return entry.apps;
    }

    static List<TargetApp> querySpecializedApps(Context context, Uri uri) {
        if (context == null || uri == null || !isHttpOrHttps(uri.getScheme())) {
            return new ArrayList<>();
        }
        return querySupportedApps(context, uri, true, true);
    }

    static void querySpecializedAppsAsync(Context context, Uri uri,
                                          Consumer<List<TargetApp>> callback) {
        if (callback == null) return;
        if (context == null || uri == null || !isHttpOrHttps(uri.getScheme())) {
            MAIN_HANDLER.post(() -> callback.accept(new ArrayList<>()));
            return;
        }
        final List<TargetApp> cached = getCachedSpecializedApps(uri);
        if (cached != null) {
            MAIN_HANDLER.post(() -> callback.accept(cached));
            return;
        }
        final Context appCtx = context.getApplicationContext();
        final String cacheKey = specializedCacheKey(uri);
        try {
            QUERY_EXECUTOR.execute(() -> {
                final List<TargetApp> apps = querySupportedApps(appCtx, uri, true, false);
                final List<TargetApp> snapshot = Collections.unmodifiableList(new ArrayList<>(apps));
                if (cacheKey != null) {
                    final long now = SystemClock.elapsedRealtime();
                    synchronized (SPECIALIZED_CACHE) {
                        SPECIALIZED_CACHE.put(cacheKey, new SpecializedCacheEntry(snapshot, now));
                    }
                }
                MAIN_HANDLER.post(() -> callback.accept(snapshot));
            });
        } catch (RuntimeException e) {
            MAIN_HANDLER.post(() -> callback.accept(new ArrayList<>()));
        }
    }

    static List<TargetApp> querySupportedApps(Context context, Uri uri) {
        return querySupportedApps(context, uri, false, true);
    }

    private static List<TargetApp> querySupportedApps(Context context, Uri uri,
                                                      boolean specializedOnly,
                                                      boolean loadIcons) {
        final List<TargetApp> result = new ArrayList<>();
        if (context == null || uri == null) return result;
        final PackageManager pm = context.getPackageManager();
        if (pm == null) return result;

        final String selfPkg = context.getPackageName();
        final boolean webUrl = isHttpOrHttps(uri.getScheme());
        final Set<String> genericBrowserPackages = webUrl
                ? getGenericBrowserPackages(context, pm, selfPkg)
                : new HashSet<>();

        final Intent targetIntent = new Intent(Intent.ACTION_VIEW, uri)
                .addCategory(Intent.CATEGORY_BROWSABLE);
        final List<ResolveInfo> resolved = queryActivitiesCompat(pm, targetIntent);
        final Map<String, TargetApp> dedup = new LinkedHashMap<>();

        for (ResolveInfo ri : resolved) {
            if (ri == null || ri.activityInfo == null) continue;
            final ActivityInfo ai = ri.activityInfo;
            if (!ai.exported || ai.packageName == null || ai.name == null) continue;
            if (selfPkg != null && selfPkg.equalsIgnoreCase(ai.packageName)) continue;
            if ("android".equals(ai.packageName) && ai.name.contains("ResolverActivity")) continue;

            final boolean isGenericBrowser = webUrl
                    && genericBrowserPackages.contains(ai.packageName);
            final boolean specialized = webUrl && !isGenericBrowser;
            if (specializedOnly && !specialized) continue;

            final TargetApp existing = dedup.get(ai.packageName);
            if (existing != null) {
                if (existing.specialized || !specialized) continue;
            }

            CharSequence rawLabel = null;
            try {
                rawLabel = ri.loadLabel(pm);
            } catch (RuntimeException ignored) { }
            final String label = (rawLabel != null && !rawLabel.toString().trim().isEmpty())
                    ? rawLabel.toString().trim()
                    : ai.packageName;

            Drawable icon = null;
            if (loadIcons) {
                try {
                    icon = ri.loadIcon(pm);
                } catch (RuntimeException ignored) { }
            }

            dedup.put(ai.packageName, new TargetApp(
                    new ComponentName(ai.packageName, ai.name),
                    ai.packageName,
                    label,
                    icon,
                    specialized));
        }

        result.addAll(dedup.values());
        result.sort(Comparator
                .comparing((TargetApp a) -> !a.specialized)
                .thenComparing(a -> a.label.toLowerCase(Locale.ROOT))
                .thenComparing(a -> a.packageName));
        return result;
    }

    static List<TargetApp> queryAppsForIntent(Context context, Intent sanitizedIntent) {
        final List<TargetApp> result = new ArrayList<>();
        if (context == null || sanitizedIntent == null) return result;
        final PackageManager pm = context.getPackageManager();
        if (pm == null) return result;

        final String selfPkg = context.getPackageName();
        final List<ResolveInfo> resolved = queryActivitiesCompat(pm, sanitizedIntent);
        final Map<String, TargetApp> dedup = new LinkedHashMap<>();

        for (ResolveInfo ri : resolved) {
            if (ri == null || ri.activityInfo == null) continue;
            final ActivityInfo ai = ri.activityInfo;
            if (!ai.exported || ai.packageName == null || ai.name == null) continue;
            if (selfPkg != null && selfPkg.equalsIgnoreCase(ai.packageName)) continue;
            if ("android".equals(ai.packageName) && ai.name.contains("ResolverActivity")) continue;
            if (dedup.containsKey(ai.packageName)) continue;

            CharSequence rawLabel = null;
            try {
                rawLabel = ri.loadLabel(pm);
            } catch (RuntimeException ignored) { }
            final String label = (rawLabel != null && !rawLabel.toString().trim().isEmpty())
                    ? rawLabel.toString().trim()
                    : ai.packageName;

            Drawable icon = null;
            try {
                icon = ri.loadIcon(pm);
            } catch (RuntimeException ignored) { }

            dedup.put(ai.packageName, new TargetApp(
                    new ComponentName(ai.packageName, ai.name),
                    ai.packageName,
                    label,
                    icon,
                    true));
        }

        result.addAll(dedup.values());
        result.sort(Comparator
                .comparing((TargetApp a) -> a.label.toLowerCase(Locale.ROOT))
                .thenComparing(a -> a.packageName));
        return result;
    }

    private static Set<String> getGenericBrowserPackages(Context context, PackageManager pm, String selfPkg) {
        final long now = SystemClock.elapsedRealtime();
        final BrowserCacheSnapshot snapshot = browserCacheSnapshot;
        if (snapshot != null) {
            if ((now - snapshot.capturedAtMs) >= BROWSER_CACHE_TTL_MS) {
                warmBrowserCacheAsync(context);
            }
            return snapshot.packages;
        }
        return refreshGenericBrowserPackages(pm, selfPkg);
    }

    private static Set<String> refreshGenericBrowserPackages(PackageManager pm, String selfPkg) {
        final long now = SystemClock.elapsedRealtime();
        final Set<String> pkgs = new HashSet<>();
        final String[] schemes = {"https", "http"};
        for (String scheme : schemes) {
            final Intent probe = new Intent(Intent.ACTION_VIEW,
                    Uri.parse(scheme + "://" + PROBE_HOST))
                    .addCategory(Intent.CATEGORY_BROWSABLE);
            for (ResolveInfo ri : queryActivitiesCompat(pm, probe)) {
                if (ri == null || ri.activityInfo == null) continue;
                final String pkg = ri.activityInfo.packageName;
                if (pkg != null && !pkg.equalsIgnoreCase(selfPkg)) {
                    pkgs.add(pkg);
                }
            }
        }
        browserCacheSnapshot = new BrowserCacheSnapshot(pkgs, now);
        return pkgs;
    }

    @SuppressWarnings("deprecation")
    private static List<ResolveInfo> queryActivitiesCompat(PackageManager pm, Intent intent) {
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                return pm.queryIntentActivities(
                        intent,
                        PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL));
            }
            return pm.queryIntentActivities(intent, PackageManager.MATCH_ALL);
        } catch (RuntimeException e) {
            Log.w(TAG, "queryIntentActivities failed", e);
            return new ArrayList<>();
        }
    }

    static Dialog showOpenWithDialog(Activity activity, String rawUrl, boolean isIncognito) {
        return showOpenWithDialog(activity, rawUrl, isIncognito, null, null);
    }

    static Dialog showOpenWithDialog(Activity activity, String rawUrl, boolean isIncognito,
                                     Runnable onContinueInBrowser, Runnable onDismissWithoutBrowser) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            if (onDismissWithoutBrowser != null) onDismissWithoutBrowser.run();
            return null;
        }
        final Uri uri = parseSafeExternalUri(rawUrl);
        if (uri == null) {
            Toast.makeText(activity, R.string.open_in_app_none, Toast.LENGTH_SHORT).show();
            if (onDismissWithoutBrowser != null) onDismissWithoutBrowser.run();
            return null;
        }

        final List<TargetApp> apps = querySupportedApps(activity, uri);
        if (apps.isEmpty()) {
            if (!isHttpOrHttps(uri.getScheme())) {
                if (!openWithSystemChooser(activity, uri)) {
                    Toast.makeText(activity, R.string.open_in_app_none, Toast.LENGTH_SHORT).show();
                }
            } else {
                Toast.makeText(activity, R.string.open_in_app_none, Toast.LENGTH_SHORT).show();
            }
            if (onDismissWithoutBrowser != null) onDismissWithoutBrowser.run();
            return null;
        }

        final Map<String, Integer> labelCounts = countLabels(apps);
        final LinearLayout content = BrowserDialogs.glassContent(activity);
        content.addView(BrowserDialogs.glassTitle(
                activity, activity.getString(R.string.open_in_app_title)));
        addSubtitleAndIncognitoNote(activity, content, formatPreviewUrl(activity, rawUrl, uri), isIncognito);

        final Dialog dialog = BrowserDialogs.createGlassDialog(activity, content, true, 0.88f);
        final boolean[] resolved = {false};

        final boolean showSections = isHttpOrHttps(uri.getScheme());
        boolean renderedSpecializedHeader = false;
        boolean renderedBrowsersHeader = false;

        for (TargetApp app : apps) {
            if (showSections && app.specialized && !renderedSpecializedHeader) {
                renderedSpecializedHeader = true;
                addSectionHeader(activity, content,
                        activity.getString(R.string.open_in_app_section_supported));
            } else if (showSections && !app.specialized && !renderedBrowsersHeader) {
                renderedBrowsersHeader = true;
                addSectionHeader(activity, content,
                        activity.getString(R.string.open_in_app_section_browsers));
            }
            final Integer count = labelCounts.get(app.label.toLowerCase(Locale.ROOT));
            final boolean showPkg = count != null && count > 1;
            final LinearLayout row = buildAppRow(activity, app, showPkg);
            row.setOnClickListener(v -> {
                if (resolved[0]) return;
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                resolved[0] = true;
                dialog.dismiss();
                if (!launchInComponent(activity, uri, app.component)) {
                    Toast.makeText(activity, R.string.open_in_app_launch_failed, Toast.LENGTH_SHORT).show();
                }
                if (onDismissWithoutBrowser != null) onDismissWithoutBrowser.run();
            });
            addRowWithTopMargin(activity, content, row);
        }

        if (onContinueInBrowser != null) {
            final TextView continueBtn = BrowserDialogs.glassButton(
                    activity,
                    activity.getString(R.string.open_in_app_continue_browser),
                    BrowserDialogs.BTN_PRIMARY);
            continueBtn.setOnClickListener(v -> {
                if (resolved[0]) return;
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                resolved[0] = true;
                dialog.dismiss();
                onContinueInBrowser.run();
            });
            final LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, BrowserDialogs.dp(activity, 48));
            clp.topMargin = BrowserDialogs.dp(activity, 14);
            content.addView(continueBtn, clp);
        }

        final TextView cancelBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
        cancelBtn.setOnClickListener(v -> dialog.dismiss());

        final TextView sysBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.open_in_app_system_chooser),
                BrowserDialogs.BTN_NEUTRAL);
        sysBtn.setOnClickListener(v -> {
            if (resolved[0]) return;
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            resolved[0] = true;
            dialog.dismiss();
            if (!openWithSystemChooser(activity, uri)) {
                Toast.makeText(activity, R.string.open_in_app_none, Toast.LENGTH_SHORT).show();
            }
            if (onDismissWithoutBrowser != null) onDismissWithoutBrowser.run();
        });

        final LinearLayout footer = BrowserDialogs.glassButtonRow(activity, cancelBtn, sysBtn);
        if (onContinueInBrowser != null && footer.getLayoutParams() instanceof LinearLayout.LayoutParams) {
            ((LinearLayout.LayoutParams) footer.getLayoutParams()).topMargin =
                    BrowserDialogs.dp(activity, 8);
        }
        content.addView(footer);

        dialog.setOnDismissListener(d -> {
            if (!resolved[0] && onDismissWithoutBrowser != null) {
                resolved[0] = true;
                onDismissWithoutBrowser.run();
            }
        });
        if (!safeShowDialog(dialog)) {
            if (!resolved[0] && onDismissWithoutBrowser != null) {
                resolved[0] = true;
                onDismissWithoutBrowser.run();
            }
            return null;
        }
        return dialog;
    }

    /**
     * Prompts when navigating to a web URL that has at least one specialized native app installed
     * (e.g. Play Store, YouTube, Maps). Calls {@code onDecision(true)} to continue in browser,
     * or {@code onDecision(false)} when opened externally or cancelled.
     */
    static Dialog showNavigationPromptDialog(Activity activity,
                                             String rawUrl,
                                             boolean isIncognito,
                                             List<TargetApp> specializedApps,
                                             Consumer<Boolean> onDecision,
                                             Consumer<Dialog> onExpandedDialog) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()
                || specializedApps == null || specializedApps.isEmpty()) {
            if (onDecision != null) onDecision.accept(false);
            return null;
        }
        final Uri uri = parseSafeExternalUri(rawUrl);
        if (uri == null) {
            if (onDecision != null) onDecision.accept(false);
            return null;
        }

        final Map<String, Integer> labelCounts = countLabels(specializedApps);
        final LinearLayout content = BrowserDialogs.glassContent(activity);
        content.addView(BrowserDialogs.glassTitle(
                activity, activity.getString(R.string.open_in_app_prompt_title)));
        addSubtitleAndIncognitoNote(activity, content, formatPreviewUrl(activity, rawUrl, uri), isIncognito);

        final Dialog dialog = BrowserDialogs.createGlassDialog(activity, content, true, 0.88f);
        final boolean[] decided = {false};

        for (TargetApp app : specializedApps) {
            final Integer count = labelCounts.get(app.label.toLowerCase(Locale.ROOT));
            final boolean showPkg = count != null && count > 1;
            final LinearLayout row = buildAppRow(activity, app, showPkg);
            row.setOnClickListener(v -> {
                if (decided[0]) return;
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                decided[0] = true;
                dialog.dismiss();
                if (!launchInComponent(activity, uri, app.component)) {
                    Toast.makeText(activity, R.string.open_in_app_launch_failed, Toast.LENGTH_SHORT).show();
                }
                if (onDecision != null) onDecision.accept(false);
            });
            addRowWithTopMargin(activity, content, row);
        }

        final TextView allAppsBtn = BrowserDialogs.glassButton(
                activity,
                activity.getString(R.string.open_in_app_more_apps),
                BrowserDialogs.BTN_NEUTRAL);
        allAppsBtn.setOnClickListener(v -> {
            if (decided[0]) return;
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            decided[0] = true;
            dialog.dismiss();
            final Dialog fullDialog = showOpenWithDialog(
                    activity,
                    rawUrl,
                    isIncognito,
                    () -> {
                        if (onDecision != null) onDecision.accept(true);
                    },
                    () -> {
                        if (onDecision != null) onDecision.accept(false);
                    });
            if (onExpandedDialog != null && fullDialog != null) {
                onExpandedDialog.accept(fullDialog);
            }
        });

        final TextView continueBtn = BrowserDialogs.glassButton(
                activity,
                activity.getString(R.string.open_in_app_continue_browser),
                BrowserDialogs.BTN_PRIMARY);
        continueBtn.setOnClickListener(v -> {
            if (decided[0]) return;
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            decided[0] = true;
            dialog.dismiss();
            if (onDecision != null) onDecision.accept(true);
        });

        content.addView(BrowserDialogs.glassButtonRow(activity, allAppsBtn, continueBtn));

        dialog.setOnDismissListener(d -> {
            if (!decided[0]) {
                decided[0] = true;
                if (onDecision != null) onDecision.accept(false);
            }
        });
        if (!safeShowDialog(dialog)) {
            if (!decided[0]) {
                decided[0] = true;
                if (onDecision != null) onDecision.accept(false);
            }
            return null;
        }
        return dialog;
    }

    /**
     * Prompts for custom-scheme or intent:// navigations (e.g. market://, mailto:, intent://).
     */
    static Dialog showExternalIntentPromptDialog(Activity activity,
                                                 String previewLabel,
                                                 Intent sanitizedIntent,
                                                 boolean isIncognito,
                                                 List<TargetApp> apps,
                                                 String fallbackWebUrl,
                                                 Runnable onContinueFallback,
                                                 Runnable onDismissWithoutBrowser) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()
                || apps == null || apps.isEmpty() || sanitizedIntent == null) {
            if (onDismissWithoutBrowser != null) onDismissWithoutBrowser.run();
            return null;
        }
        final Map<String, Integer> labelCounts = countLabels(apps);
        final LinearLayout content = BrowserDialogs.glassContent(activity);
        content.addView(BrowserDialogs.glassTitle(
                activity, activity.getString(R.string.open_in_app_prompt_title)));
        addSubtitleAndIncognitoNote(activity, content, previewLabel, isIncognito);

        final Dialog dialog = BrowserDialogs.createGlassDialog(activity, content, true, 0.88f);
        final boolean[] resolved = {false};

        for (TargetApp app : apps) {
            final Integer count = labelCounts.get(app.label.toLowerCase(Locale.ROOT));
            final boolean showPkg = count != null && count > 1;
            final LinearLayout row = buildAppRow(activity, app, showPkg);
            row.setOnClickListener(v -> {
                if (resolved[0]) return;
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                resolved[0] = true;
                dialog.dismiss();
                if (!launchPreparedIntent(activity, sanitizedIntent, app.component)) {
                    if (fallbackWebUrl != null && onContinueFallback != null) {
                        onContinueFallback.run();
                        return;
                    }
                    Toast.makeText(activity, R.string.open_in_app_launch_failed, Toast.LENGTH_SHORT).show();
                }
                if (onDismissWithoutBrowser != null) onDismissWithoutBrowser.run();
            });
            addRowWithTopMargin(activity, content, row);
        }

        if (fallbackWebUrl != null && onContinueFallback != null) {
            final TextView cancelBtn = BrowserDialogs.glassButton(
                    activity, activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
            cancelBtn.setOnClickListener(v -> dialog.dismiss());

            final TextView continueBtn = BrowserDialogs.glassButton(
                    activity,
                    activity.getString(R.string.open_in_app_continue_browser),
                    BrowserDialogs.BTN_PRIMARY);
            continueBtn.setOnClickListener(v -> {
                if (resolved[0]) return;
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                resolved[0] = true;
                dialog.dismiss();
                onContinueFallback.run();
            });
            content.addView(BrowserDialogs.glassButtonRow(activity, cancelBtn, continueBtn));
        } else {
            final TextView cancelBtn = BrowserDialogs.glassButton(
                    activity, activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
            cancelBtn.setOnClickListener(v -> dialog.dismiss());
            final LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, BrowserDialogs.dp(activity, 48));
            clp.topMargin = BrowserDialogs.dp(activity, 14);
            content.addView(cancelBtn, clp);
        }

        dialog.setOnDismissListener(d -> {
            if (!resolved[0] && onDismissWithoutBrowser != null) {
                resolved[0] = true;
                onDismissWithoutBrowser.run();
            }
        });
        if (!safeShowDialog(dialog)) {
            if (!resolved[0] && onDismissWithoutBrowser != null) {
                resolved[0] = true;
                onDismissWithoutBrowser.run();
            }
            return null;
        }
        return dialog;
    }

    private static boolean safeShowDialog(Dialog dialog) {
        try {
            dialog.show();
            return true;
        } catch (WindowManager.BadTokenException | IllegalArgumentException e) {
            Log.w(TAG, "Failed to show external app dialog", e);
            return false;
        }
    }

    private static Map<String, Integer> countLabels(List<TargetApp> apps) {
        final Map<String, Integer> counts = new HashMap<>();
        for (TargetApp app : apps) {
            final String norm = app.label.toLowerCase(Locale.ROOT);
            final Integer c = counts.get(norm);
            counts.put(norm, c == null ? 1 : c + 1);
        }
        return counts;
    }

    private static void addSubtitleAndIncognitoNote(Activity activity, LinearLayout content,
                                                    String previewText, boolean isIncognito) {
        if (!TextUtils.isEmpty(previewText)) {
            final TextView subtitle = new TextView(activity);
            subtitle.setText(previewText);
            subtitle.setTypeface(BrowserDialogs.interTypeface(activity));
            subtitle.setTextColor(0x8CFFFFFF);
            subtitle.setTextSize(12.5f);
            subtitle.setSingleLine(true);
            subtitle.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            final LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            slp.topMargin = BrowserDialogs.dp(activity, 4);
            content.addView(subtitle, slp);
        }

        if (isIncognito) {
            final TextView note = new TextView(activity);
            note.setText(R.string.open_in_app_incognito_note);
            note.setTypeface(BrowserDialogs.interTypeface(activity));
            note.setTextColor(0xFFD8B4FE);
            note.setTextSize(12f);
            note.setBackgroundResource(R.drawable.bg_pill_incognito);
            note.setPadding(
                    BrowserDialogs.dp(activity, 10),
                    BrowserDialogs.dp(activity, 6),
                    BrowserDialogs.dp(activity, 10),
                    BrowserDialogs.dp(activity, 6));
            final LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            nlp.topMargin = BrowserDialogs.dp(activity, 10);
            content.addView(note, nlp);
        }
    }

    private static void addRowWithTopMargin(Activity activity, LinearLayout parent, View row) {
        final LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = BrowserDialogs.dp(activity, 8);
        parent.addView(row, rlp);
    }

    private static void addSectionHeader(Activity activity, LinearLayout parent, String title) {
        final TextView hdr = new TextView(activity);
        hdr.setText(title);
        hdr.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
        hdr.setTextColor(0x99FFFFFF);
        hdr.setTextSize(11.5f);
        hdr.setAllCaps(false);
        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = BrowserDialogs.dp(activity, 12);
        parent.addView(hdr, lp);
    }

    private static LinearLayout buildAppRow(Activity activity, TargetApp app, boolean showPackage) {
        final LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(BrowserDialogs.dp(activity, 52));
        row.setPadding(
                BrowserDialogs.dp(activity, 12),
                BrowserDialogs.dp(activity, 10),
                BrowserDialogs.dp(activity, 12),
                BrowserDialogs.dp(activity, 10));
        row.setBackgroundResource(R.drawable.bg_chip);
        row.setClickable(true);
        row.setFocusable(true);

        final ImageView iconView = new ImageView(activity);
        final int iconSize = BrowserDialogs.dp(activity, 32);
        iconView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        Drawable icon = app.icon;
        if (icon == null && app.component != null) {
            final PackageManager pm = activity.getPackageManager();
            if (pm != null) {
                try {
                    icon = pm.getActivityIcon(app.component);
                } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
                }
                if (icon == null) {
                    try {
                        icon = pm.getApplicationIcon(app.packageName);
                    } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
                    }
                }
            }
        }
        if (icon != null) {
            iconView.setImageDrawable(icon);
        } else {
            iconView.setImageResource(R.drawable.ic_open_in_app);
        }
        final LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(iconSize, iconSize);
        ilp.setMarginEnd(BrowserDialogs.dp(activity, 12));
        row.addView(iconView, ilp);

        final LinearLayout textCol = new LinearLayout(activity);
        textCol.setOrientation(LinearLayout.VERTICAL);

        final TextView titleView = new TextView(activity);
        titleView.setText(app.label);
        titleView.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
        titleView.setTextColor(0xF5FFFFFF);
        titleView.setTextSize(14f);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        textCol.addView(titleView);

        if (showPackage) {
            final TextView pkgView = new TextView(activity);
            pkgView.setText(app.packageName);
            pkgView.setTypeface(BrowserDialogs.interTypeface(activity));
            pkgView.setTextColor(0x7AFFFFFF);
            pkgView.setTextSize(11f);
            pkgView.setSingleLine(true);
            pkgView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            textCol.addView(pkgView);
        }

        row.addView(textCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (app.specialized) {
            final TextView badge = new TextView(activity);
            badge.setText(R.string.open_in_app_badge_supported);
            badge.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
            badge.setTextSize(10f);
            badge.setTextColor(0xFF64B5FF);
            badge.setBackgroundResource(R.drawable.bg_pill_active);
            badge.setPadding(
                    BrowserDialogs.dp(activity, 8),
                    BrowserDialogs.dp(activity, 2),
                    BrowserDialogs.dp(activity, 8),
                    BrowserDialogs.dp(activity, 2));
            final LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.setMarginStart(BrowserDialogs.dp(activity, 8));
            row.addView(badge, blp);
        }

        return row;
    }

    static String formatPreviewUrl(Context context, String rawUrl, Uri uri) {
        if (isMagnetUri(uri)) {
            return formatMagnetPreview(context, uri);
        }
        final String scheme = uri.getScheme();
        final String host = uri.getHost();
        if (host != null && !host.isEmpty()) {
            final String lowerScheme = scheme != null ? scheme.toLowerCase(Locale.ROOT) : "";
            final String cleanHost = host.startsWith("www.") ? host.substring(4) : host;
            final int port = uri.getPort();
            final boolean showPort = port > 0
                    && !("http".equals(lowerScheme) && port == 80)
                    && !("https".equals(lowerScheme) && port == 443);
            final String formattedHost = showPort
                    ? (cleanHost.indexOf(':') >= 0 && !cleanHost.startsWith("[")
                            ? "[" + cleanHost + "]:" + port
                            : cleanHost + ":" + port)
                    : cleanHost;
            final String prefix = lowerScheme.isEmpty() ? "" : (lowerScheme + "://");
            final String path = uri.getPath();
            final String tail = (path != null && path.length() > 1) ? path : "";
            return prefix + formattedHost + tail;
        }
        return rawUrl != null ? rawUrl.trim() : uri.toString();
    }

    static boolean launchInComponent(Context context, Uri uri, ComponentName component) {
        if (context == null || uri == null || component == null) return false;
        try {
            final Intent intent = new Intent(Intent.ACTION_VIEW, uri);
            intent.addCategory(Intent.CATEGORY_BROWSABLE);
            intent.setComponent(component);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            intent.replaceExtras((Bundle) null);
            context.startActivity(intent);
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "launchInComponent failed for " + component.getPackageName(), e);
            return false;
        }
    }

    static boolean launchPreparedIntent(Context context, Intent sanitizedIntent,
                                        ComponentName component) {
        if (context == null || sanitizedIntent == null) return false;
        try {
            final Intent copy = new Intent(sanitizedIntent);
            if (component != null) copy.setComponent(component);
            copy.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(copy);
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "launchPreparedIntent failed", e);
            return false;
        }
    }

    static boolean openWithSystemChooser(Activity activity, Uri uri) {
        if (activity == null || uri == null) return false;
        try {
            final Intent view = new Intent(Intent.ACTION_VIEW, uri);
            view.addCategory(Intent.CATEGORY_BROWSABLE);
            view.replaceExtras((Bundle) null);
            final Intent chooser = Intent.createChooser(
                    view, activity.getString(R.string.open_in_app_title));
            if (chooser == null) return false;
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(chooser);
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "openWithSystemChooser failed", e);
            return false;
        }
    }
}
