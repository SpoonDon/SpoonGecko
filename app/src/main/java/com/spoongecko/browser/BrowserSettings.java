package com.spoongecko.browser;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.text.format.DateUtils;
import android.util.Log;

import org.mozilla.geckoview.ContentBlocking;
import org.mozilla.geckoview.GeckoPreferenceController;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoRuntimeSettings;
import org.mozilla.geckoview.GeckoSession;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Central browser preferences backed by SharedPreferences ("spoongecko_prefs").
 */
final class BrowserSettings {

    private static final String TAG = "SpoonGecko";
    static final String PREFS_NAME = "spoongecko_prefs";

    private static final String KEY_SEARCH_ENGINE = "pref_search_engine";
    private static final String KEY_SEARCH_SUGGESTIONS = "pref_search_suggestions";
    private static final String KEY_DEFAULT_DESKTOP = "pref_default_desktop";
    private static final String KEY_BOTTOM_TOOLBAR = "pref_bottom_toolbar";
    private static final String KEY_TAB_GROUPS = "pref_tab_groups";
    private static final String KEY_AUTO_GROUP_LINKS = "pref_auto_group_links";
    private static final String KEY_EXTERNAL_LINKS_MODE = "pref_external_links_mode";
    private static final String KEY_RAM_PERSISTENCE_MODE = "pref_ram_persistence_mode";
    private static final String KEY_RAM_KEEP_ALIVE_SERVICE = "pref_ram_keep_alive_service";
    private static final String KEY_AUTO_DOWNLOAD_LINKS = "pref_auto_download_links";
    private static final String KEY_PDF_VIEWER = "pref_pdf_viewer";
    private static final String KEY_PDF_HEADERS_FOOTERS = "pref_pdf_headers_footers";
    private static final String KEY_AUTOPLAY_POLICY = "pref_autoplay_policy";
    private static final String KEY_TRACKING_LEVEL = "pref_tracking_level";
    private static final String KEY_DOH_MODE = "pref_doh_mode";
    private static final String KEY_DNS_PROVIDER = "pref_dns_provider";
    private static final String KEY_CUSTOM_DOH_URI = "pref_custom_doh_uri";
    private static final String KEY_DNS_BOOTSTRAP_IP = "pref_dns_bootstrap_ip";
    private static final String KEY_DNS_ALLOW_LOCAL = "pref_dns_allow_local";
    private static final String KEY_APP_UPDATE_INTERVAL = "pref_app_update_interval";
    private static final String KEY_APP_UPDATE_LAST_CHECK = "pref_app_update_last_check";
    private static final String KEY_APP_UPDATE_LAST_NOTIFIED_TAG = "pref_app_update_last_notified_tag";
    private static final String KEY_APP_UPDATE_SKIPPED_TAG = "pref_app_update_skipped_tag";
    private static final String KEY_APP_UPDATE_CACHED_JSON = "pref_app_update_cached_json";
    private static final String KEY_APP_UPDATE_CACHED_ETAG = "pref_app_update_cached_etag";
    private static final String KEY_APP_UPDATE_NOTIF_ASKED = "pref_app_update_notif_asked";
    private static final String KEY_HTTPS_ONLY_MODE = "pref_https_only_mode";
    private static final String KEY_LOCK_INCOGNITO = "pref_lock_incognito";
    private static final String KEY_INCOGNITO_NOTIF_ASKED = "pref_incognito_notif_asked";
    private static final String KEY_PASSWORD_SAVE_ENABLED = "pref_password_save_enabled";
    private static final String KEY_PASSWORD_AUTOFILL_ENABLED = "pref_password_autofill_enabled";

    private static final Pattern NUMERIC_IPV4 = Pattern.compile(
            "^((25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)$");

    enum SearchEngine {
        BRAVE("brave", "Brave Search", "https://search.brave.com/search?q="),
        DUCKDUCKGO("duckduckgo", "DuckDuckGo", "https://duckduckgo.com/?q="),
        GOOGLE("google", "Google", "https://www.google.com/search?q="),
        ECOSIA("ecosia", "Ecosia", "https://www.ecosia.org/search?q=");

        final String key;
        final String displayName;
        final String searchUrlPrefix;

        SearchEngine(String key, String displayName, String searchUrlPrefix) {
            this.key = key;
            this.displayName = displayName;
            this.searchUrlPrefix = searchUrlPrefix;
        }

        static SearchEngine fromKey(String key) {
            if (key != null) {
                for (SearchEngine e : values()) {
                    if (e.key.equals(key)) return e;
                }
            }
            return BRAVE;
        }
    }

    enum AutoplayPolicy {
        ALLOW_MUTED("allow_muted", "Allow muted video only"),
        BLOCK_ALL("block_all", "Block all autoplay"),
        ALLOW_ALL("allow_all", "Allow audio and video");

        final String key;
        final String displayName;

        AutoplayPolicy(String key, String displayName) {
            this.key = key;
            this.displayName = displayName;
        }

        static AutoplayPolicy fromKey(String key) {
            if (key != null) {
                for (AutoplayPolicy p : values()) {
                    if (p.key.equals(key)) return p;
                }
            }
            return ALLOW_MUTED;
        }
    }

    enum TrackingLevel {
        STRICT("strict", "Strict", ContentBlocking.EtpLevel.STRICT),
        STANDARD("standard", "Standard (Recommended)", ContentBlocking.EtpLevel.DEFAULT),
        OFF("off", "Off", ContentBlocking.EtpLevel.NONE);

        final String key;
        final String displayName;
        final int etpLevel;

        TrackingLevel(String key, String displayName, int etpLevel) {
            this.key = key;
            this.displayName = displayName;
            this.etpLevel = etpLevel;
        }

        static TrackingLevel fromKey(String key) {
            if (key != null) {
                for (TrackingLevel l : values()) {
                    if (l.key.equals(key)) return l;
                }
            }
            return STANDARD;
        }
    }

    enum DohMode {
        FIRST("first", "Automatic (Prefer DoH)", GeckoRuntimeSettings.TRR_MODE_FIRST),
        ONLY("only", "Strict (DoH only)", GeckoRuntimeSettings.TRR_MODE_ONLY),
        OFF("off", "Off (System DNS)", GeckoRuntimeSettings.TRR_MODE_OFF);

        final String key;
        final String displayName;
        final int trrMode;

        DohMode(String key, String displayName, int trrMode) {
            this.key = key;
            this.displayName = displayName;
            this.trrMode = trrMode;
        }

        static DohMode fromKey(String key) {
            if (key != null) {
                for (DohMode m : values()) {
                    if (m.key.equals(key)) return m;
                }
            }
            return FIRST;
        }
    }

    enum DnsProvider {
        DEFAULT("default", "Default", "Browser default", "", ""),
        CLOUDFLARE("cloudflare", "Cloudflare", "Cloudflare (1.1.1.1)",
                "https://mozilla.cloudflare-dns.com/dns-query", "1.1.1.1"),
        CLOUDFLARE_SECURITY("cloudflare_sec", "Cloudflare Security",
                "Cloudflare Security (Malware filter)",
                "https://security.cloudflare-dns.com/dns-query", "1.1.1.2"),
        QUAD9("quad9", "Quad9", "Quad9 (9.9.9.9)",
                "https://dns.quad9.net/dns-query", "9.9.9.9"),
        ADGUARD("adguard", "AdGuard DNS", "AdGuard DNS (Ad & tracker filter)",
                "https://dns.adguard-dns.com/dns-query", "94.140.14.14"),
        MULLVAD("mullvad", "Mullvad DNS", "Mullvad DNS",
                "https://dns.mullvad.net/dns-query", "194.242.2.2"),
        GOOGLE("google", "Google", "Google Public DNS (8.8.8.8)",
                "https://dns.google/dns-query", "8.8.8.8"),
        CUSTOM("custom", "Custom", "Custom DoH URL", "", "");

        final String key;
        final String shortName;
        final String displayName;
        final String uri;
        final String defaultBootstrapIp;

        DnsProvider(String key, String shortName, String displayName,
                    String uri, String defaultBootstrapIp) {
            this.key = key;
            this.shortName = shortName;
            this.displayName = displayName;
            this.uri = uri;
            this.defaultBootstrapIp = defaultBootstrapIp;
        }

        static DnsProvider fromKey(String key) {
            if (key != null) {
                for (DnsProvider p : values()) {
                    if (p.key.equals(key)) return p;
                }
            }
            return DEFAULT;
        }
    }

    enum AppUpdateInterval {
        DAILY("daily", "Daily", 1L),
        WEEKLY("weekly", "Weekly", 7L),
        MONTHLY("monthly", "Monthly", 30L),
        NEVER("never", "Never (manual check only)", 0L);

        final String key;
        final String displayName;
        final long days;

        AppUpdateInterval(String key, String displayName, long days) {
            this.key = key;
            this.displayName = displayName;
            this.days = days;
        }

        static AppUpdateInterval fromKey(String key) {
            if (key != null) {
                for (AppUpdateInterval interval : values()) {
                    if (interval.key.equals(key)) return interval;
                }
            }
            return DAILY;
        }
    }

    enum RamPersistenceMode {
        BALANCED("balanced", "Smart (Balanced)",
                "Keeps recent tabs alive across app switches; trims older tabs only under low memory"),
        AGGRESSIVE("aggressive", "Keep tabs alive (OEM persistence)",
                "Retains background priority longer and keeps more tabs in RAM across app switches"),
        BATTERY_SAVER("battery_saver", "Hibernate idle tabs",
                "Frees inactive background tabs quickly to reduce RAM and battery usage");

        final String key;
        final String displayName;
        final String description;

        RamPersistenceMode(String key, String displayName, String description) {
            this.key = key;
            this.displayName = displayName;
            this.description = description;
        }

        static RamPersistenceMode fromKey(String key) {
            if (key != null) {
                for (RamPersistenceMode mode : values()) {
                    if (mode.key.equals(key)) return mode;
                }
            }
            return BALANCED;
        }
    }

    enum ExternalLinksMode {
        ASK("ask", "Ask before opening",
                "Offer supported apps (like Play Store) with an option to continue in browser"),
        ALWAYS("always", "Always open in supported app",
                "Open supported app links directly when a dedicated app is installed"),
        NEVER("never", "Stay in browser",
                "Always open links in SpoonGecko unless manually sent to another app");

        final String key;
        final String displayName;
        final String description;

        ExternalLinksMode(String key, String displayName, String description) {
            this.key = key;
            this.displayName = displayName;
            this.description = description;
        }

        static ExternalLinksMode fromKey(String key) {
            if (key != null) {
                for (ExternalLinksMode mode : values()) {
                    if (mode.key.equals(key)) return mode;
                }
            }
            return ASK;
        }
    }

    private BrowserSettings() {}

    static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    // Search engine & suggestions
    static SearchEngine getSearchEngine(Context ctx) {
        return SearchEngine.fromKey(prefs(ctx).getString(KEY_SEARCH_ENGINE, SearchEngine.BRAVE.key));
    }

    static void setSearchEngine(Context ctx, SearchEngine engine) {
        if (engine == null) return;
        prefs(ctx).edit().putString(KEY_SEARCH_ENGINE, engine.key).apply();
    }

    static String searchUrlForQuery(Context ctx, String query) {
        return getSearchEngine(ctx).searchUrlPrefix + Uri.encode(query == null ? "" : query);
    }

    static String homeSearchHint(Context ctx) {
        return "Search with " + getSearchEngine(ctx).displayName;
    }

    static boolean isSearchSuggestionsEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_SEARCH_SUGGESTIONS, true);
    }

    static void setSearchSuggestionsEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_SEARCH_SUGGESTIONS, enabled).apply();
    }

    // Display & browsing
    static boolean isDefaultDesktopMode(Context ctx) {
        return prefs(ctx).getBoolean(KEY_DEFAULT_DESKTOP, false);
    }

    static void setDefaultDesktopMode(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_DEFAULT_DESKTOP, enabled).apply();
    }

    static boolean isBottomToolbar(Context ctx) {
        return prefs(ctx).getBoolean(KEY_BOTTOM_TOOLBAR, false);
    }

    static void setBottomToolbar(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_BOTTOM_TOOLBAR, enabled).apply();
    }

    static boolean isTabGroupsEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_TAB_GROUPS, true);
    }

    static void setTabGroupsEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_TAB_GROUPS, enabled).apply();
    }

    static boolean isAutoGroupLinksEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_AUTO_GROUP_LINKS, true);
    }

    static void setAutoGroupLinksEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_AUTO_GROUP_LINKS, enabled).apply();
    }

    static RamPersistenceMode getRamPersistenceMode(Context ctx) {
        return RamPersistenceMode.fromKey(
                prefs(ctx).getString(KEY_RAM_PERSISTENCE_MODE, RamPersistenceMode.BALANCED.key));
    }

    static void setRamPersistenceMode(Context ctx, RamPersistenceMode mode) {
        if (mode == null) return;
        prefs(ctx).edit().putString(KEY_RAM_PERSISTENCE_MODE, mode.key).apply();
        if (ExtensionManager.isRuntimeCreated()) {
            applyRamPersistencePrefs(ctx);
        }
    }

    static boolean isRamKeepAliveServiceEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_RAM_KEEP_ALIVE_SERVICE, false);
    }

    static void setRamKeepAliveServiceEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_RAM_KEEP_ALIVE_SERVICE, enabled).apply();
        RamKeepAliveService.sync(ctx);
    }

    static void applyRamPersistencePrefs(Context ctx) {
        if (ctx == null) return;
        final RamPersistenceMode mode = getRamPersistenceMode(ctx);
        final boolean unloadOnLowMem = mode != RamPersistenceMode.AGGRESSIVE;
        final int maxTotalViewers = mode == RamPersistenceMode.BATTERY_SAVER ? 2 : -1;
        final int maxEntries = mode == RamPersistenceMode.BATTERY_SAVER ? 25 : 50;
        setPrefQuietly("browser.tabs.unloadOnLowMemory", unloadOnLowMem);
        setPrefQuietly("browser.sessionhistory.max_total_viewers", maxTotalViewers);
        setPrefQuietly("browser.sessionhistory.max_entries", maxEntries);
    }

    static boolean isBackgroundRestricted(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false;
        final ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
        return am != null && am.isBackgroundRestricted();
    }

    static boolean isIgnoringBatteryOptimizations(Context ctx) {
        final PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(ctx.getPackageName());
    }

    static String oemBatteryStatusSummary(Context ctx) {
        if (isBackgroundRestricted(ctx)) {
            return "Background restricted \u00b7 OEM may kill tabs immediately (tap to allow)";
        }
        if (isIgnoringBatteryOptimizations(ctx)) {
            return "Unrestricted \u00b7 Battery optimization disabled for SpoonGecko";
        }
        return "Battery optimized \u00b7 Tap for OEM RAM tips & unrestricted setup";
    }

    static String lastProcessExitSummary(Context ctx) {
        if (ctx == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null;
        try {
            final ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return null;
            final List<ApplicationExitInfo> reasons =
                    am.getHistoricalProcessExitReasons(ctx.getPackageName(), 0, 5);
            if (reasons == null || reasons.isEmpty()) return null;
            ApplicationExitInfo chosen = null;
            final String mainProc = ctx.getPackageName();
            for (ApplicationExitInfo info : reasons) {
                if (info == null) continue;
                if (mainProc.equals(info.getProcessName())
                        && info.getReason() != ApplicationExitInfo.REASON_EXIT_SELF) {
                    chosen = info;
                    break;
                }
            }
            if (chosen == null) {
                for (ApplicationExitInfo info : reasons) {
                    if (info != null && mainProc.equals(info.getProcessName())) {
                        chosen = info;
                        break;
                    }
                }
            }
            if (chosen == null) chosen = reasons.get(0);
            if (chosen == null) return null;
            final String label = exitReasonLabel(chosen.getReason());
            final StringBuilder sb = new StringBuilder(label);
            final long ts = chosen.getTimestamp();
            if (ts > 0L) {
                final CharSequence rel = DateUtils.getRelativeTimeSpanString(
                        ts, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS,
                        DateUtils.FORMAT_ABBREV_RELATIVE);
                sb.append(" \u00b7 ").append(rel);
            }
            final long pssKb = chosen.getPss();
            if (pssKb > 0L) {
                sb.append(" \u00b7 ~").append(Math.max(1L, pssKb / 1024L)).append(" MB");
            }
            return sb.toString();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private static String exitReasonLabel(int reason) {
        switch (reason) {
            case ApplicationExitInfo.REASON_LOW_MEMORY:
                return "Low memory (OS killed)";
            case ApplicationExitInfo.REASON_CRASH:
            case ApplicationExitInfo.REASON_CRASH_NATIVE:
                return "App crash";
            case ApplicationExitInfo.REASON_ANR:
                return "Not responding (ANR)";
            case ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE:
                return "Background limit (OEM/OS)";
            case ApplicationExitInfo.REASON_USER_REQUESTED:
                return "Closed from Recents";
            case ApplicationExitInfo.REASON_USER_STOPPED:
                return "Force-stopped";
            case ApplicationExitInfo.REASON_PERMISSION_CHANGE:
                return "Permission change";
            case ApplicationExitInfo.REASON_PACKAGE_UPDATED:
                return "App updated";
            case ApplicationExitInfo.REASON_EXIT_SELF:
                return "Normal exit";
            case ApplicationExitInfo.REASON_FREEZER:
                return "Frozen in background";
            default:
                return "System / OEM kill";
        }
    }

    static String detectedRamLabel(Context ctx) {
        final ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null) return "Unknown";
        final ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        if (mi.totalMem <= 0L) return am.isLowRamDevice() ? "Low-RAM device" : "Standard";
        final double gb = mi.totalMem / (1024.0 * 1024.0 * 1024.0);
        final String tier;
        if (am.isLowRamDevice() || mi.totalMem <= 4_500_000_000L) {
            tier = "Low-RAM tier";
        } else if (mi.totalMem <= 8_500_000_000L) {
            tier = "Standard tier";
        } else {
            tier = "High-RAM tier";
        }
        return String.format(Locale.US, "%.1f GB (%s)", gb, tier);
    }

    static boolean isPdfViewerEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_PDF_VIEWER, true);
    }

    static void setPdfViewerEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_PDF_VIEWER, enabled).apply();
        PdfSupport.setViewerEnabled(enabled);
    }

    static boolean isPdfHeadersFootersEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_PDF_HEADERS_FOOTERS, true);
    }

    static org.mozilla.geckoview.GeckoResult<Void> setPdfHeadersFootersEnabled(
            Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_PDF_HEADERS_FOOTERS, enabled).apply();
        return PdfSupport.applyHeadersFootersPref(enabled);
    }

    // Downloads
    static boolean isAutoDownloadLinks(Context ctx) {
        return prefs(ctx).getBoolean(KEY_AUTO_DOWNLOAD_LINKS, true);
    }

    static void setAutoDownloadLinks(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_AUTO_DOWNLOAD_LINKS, enabled).apply();
    }

    // Autoplay
    static AutoplayPolicy getAutoplayPolicy(Context ctx) {
        return AutoplayPolicy.fromKey(prefs(ctx).getString(KEY_AUTOPLAY_POLICY, AutoplayPolicy.ALLOW_MUTED.key));
    }

    static void setAutoplayPolicy(Context ctx, AutoplayPolicy policy) {
        if (policy == null) return;
        prefs(ctx).edit().putString(KEY_AUTOPLAY_POLICY, policy.key).apply();
    }

    static int autoplayAnswer(Context ctx, int permissionType) {
        final AutoplayPolicy policy = getAutoplayPolicy(ctx);
        switch (policy) {
            case ALLOW_ALL:
                return GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW;
            case BLOCK_ALL:
                return GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY;
            case ALLOW_MUTED:
            default:
                return permissionType == GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE
                        ? GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW
                        : GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY;
        }
    }

    // Privacy & security
    static TrackingLevel getTrackingLevel(Context ctx) {
        return TrackingLevel.fromKey(prefs(ctx).getString(KEY_TRACKING_LEVEL, TrackingLevel.STANDARD.key));
    }

    static void setTrackingLevel(Context ctx, TrackingLevel level) {
        if (level == null) return;
        prefs(ctx).edit().putString(KEY_TRACKING_LEVEL, level.key).apply();
    }

    static boolean isHttpsOnlyMode(Context ctx) {
        return prefs(ctx).getBoolean(KEY_HTTPS_ONLY_MODE, false);
    }

    static void setHttpsOnlyMode(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_HTTPS_ONLY_MODE, enabled).apply();
        if (!enabled) {
            HttpsOnlyController.clearSessionExceptions();
        }
    }

    static boolean isLockIncognitoEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_LOCK_INCOGNITO, false);
    }

    static void setLockIncognitoEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_LOCK_INCOGNITO, enabled).apply();
    }

    static boolean wasIncognitoNotificationAsked(Context ctx) {
        return prefs(ctx).getBoolean(KEY_INCOGNITO_NOTIF_ASKED, false);
    }

    static void markIncognitoNotificationAsked(Context ctx) {
        prefs(ctx).edit().putBoolean(KEY_INCOGNITO_NOTIF_ASKED, true).apply();
    }

    // Built-in password manager (default OFF so password-manager extensions stay unaffected).
    static boolean isPasswordSaveEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_PASSWORD_SAVE_ENABLED, false);
    }

    static void setPasswordSaveEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_PASSWORD_SAVE_ENABLED, enabled).apply();
    }

    static boolean isPasswordAutofillEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_PASSWORD_AUTOFILL_ENABLED, false);
    }

    static void setPasswordAutofillEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_PASSWORD_AUTOFILL_ENABLED, enabled).apply();
        if (ExtensionManager.isRuntimeCreated()) {
            final GeckoRuntime rt = ExtensionManager.get().getRuntime();
            if (rt != null) {
                try {
                    rt.getSettings().setLoginAutofillEnabled(enabled);
                } catch (RuntimeException e) {
                    Log.w(TAG, "could not update loginAutofillEnabled", e);
                }
            }
        }
    }

    static DohMode getDohMode(Context ctx) {
        return DohMode.fromKey(prefs(ctx).getString(KEY_DOH_MODE, DohMode.FIRST.key));
    }

    static DnsProvider getDnsProvider(Context ctx) {
        return DnsProvider.fromKey(prefs(ctx).getString(KEY_DNS_PROVIDER, DnsProvider.DEFAULT.key));
    }

    static String getCustomDohUri(Context ctx) {
        return prefs(ctx).getString(KEY_CUSTOM_DOH_URI, "");
    }

    static String getDnsBootstrapIp(Context ctx) {
        return prefs(ctx).getString(KEY_DNS_BOOTSTRAP_IP, "");
    }

    static boolean isDnsAllowLocalEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_DNS_ALLOW_LOCAL, true);
    }

    static void setDnsConfig(Context ctx, DohMode mode, DnsProvider provider,
                             String customUri, String bootstrapIp, boolean allowLocal) {
        prefs(ctx).edit()
                .putString(KEY_DOH_MODE, (mode != null ? mode : DohMode.FIRST).key)
                .putString(KEY_DNS_PROVIDER, (provider != null ? provider : DnsProvider.DEFAULT).key)
                .putString(KEY_CUSTOM_DOH_URI, customUri == null ? "" : customUri.trim())
                .putString(KEY_DNS_BOOTSTRAP_IP, bootstrapIp == null ? "" : bootstrapIp.trim())
                .putBoolean(KEY_DNS_ALLOW_LOCAL, allowLocal)
                .apply();
    }

    static String effectiveDohUri(Context ctx) {
        final DnsProvider p = getDnsProvider(ctx);
        if (p == DnsProvider.CUSTOM) {
            final String custom = getCustomDohUri(ctx).trim();
            return isValidDohUrl(custom) ? custom : "";
        }
        return p.uri;
    }

    static String effectiveBootstrapIp(Context ctx) {
        final String explicit = getDnsBootstrapIp(ctx).trim();
        if (!explicit.isEmpty() && isValidBootstrapIp(explicit)) {
            return explicit;
        }
        final DnsProvider p = getDnsProvider(ctx);
        return p != DnsProvider.CUSTOM ? p.defaultBootstrapIp : "";
    }

    static boolean isValidDohUrl(String raw) {
        if (raw == null) return false;
        final String s = raw.trim();
        if (s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            final char c = s.charAt(i);
            if (c <= 0x20 || c == 0x7F) return false;
        }
        final Uri uri = Uri.parse(s);
        if (!"https".equalsIgnoreCase(uri.getScheme())) return false;
        if (uri.getUserInfo() != null && !uri.getUserInfo().isEmpty()) return false;
        final String host = uri.getHost();
        return host != null && !host.trim().isEmpty();
    }

    static boolean isValidBootstrapIp(String raw) {
        if (raw == null) return true;
        final String s = raw.trim();
        if (s.isEmpty()) return true;
        if (NUMERIC_IPV4.matcher(s).matches()) return true;
        // Pure-Java IPv6 literal check without performing blocking DNS resolution on UI thread.
        return s.indexOf('%') < 0 && LocalAddress.parseIPv6(s) != null;
    }

    static String dohSummary(Context ctx) {
        final DohMode mode = getDohMode(ctx);
        if (mode == DohMode.OFF) {
            return mode.displayName;
        }
        final DnsProvider provider = getDnsProvider(ctx);
        if (provider == DnsProvider.CUSTOM) {
            final String url = getCustomDohUri(ctx).trim();
            final Uri parsed = url.isEmpty() ? null : Uri.parse(url);
            final String host = parsed != null && parsed.getHost() != null ? parsed.getHost() : url;
            return mode.displayName + " \u00b7 " + (host.isEmpty() ? "Custom" : host);
        }
        return mode.displayName + " \u00b7 " + provider.shortName;
    }

    static int effectiveTrrMode(Context ctx) {
        final DohMode mode = getDohMode(ctx);
        if (mode == DohMode.OFF) {
            return GeckoRuntimeSettings.TRR_MODE_OFF;
        }
        final String uri = effectiveDohUri(ctx);
        if (uri.isEmpty()) {
            // No valid HTTPS DoH endpoint configured (e.g. "Default" on GeckoView AAR where no
            // built-in TRR endpoint is provisioned, or an invalid Custom URL). Fall back cleanly
            // to system/Private DNS so DNS resolution never stalls.
            return GeckoRuntimeSettings.TRR_MODE_OFF;
        }
        return mode.trrMode;
    }

    static void applyRuntimeSettings(Context ctx, GeckoRuntime runtime) {
        if (runtime == null) return;
        try {
            final GeckoRuntimeSettings settings = runtime.getSettings();
            settings.getContentBlocking().setEnhancedTrackingProtectionLevel(getTrackingLevel(ctx).etpLevel);
            settings.setTrustedRecursiveResolverMode(effectiveTrrMode(ctx));
        } catch (RuntimeException e) {
            Log.w(TAG, "applying runtime settings failed", e);
        }
        applyDnsPrefs(ctx);
        applyAutoplayPrefs(ctx);
    }

    static void applyAutoplayPrefs(Context ctx) {
        if (ctx == null) return;
        final AutoplayPolicy policy = getAutoplayPolicy(ctx);
        final int autoplayDefault;
        final int blockingPolicy;
        final boolean blockUntilForeground;
        switch (policy) {
            case ALLOW_ALL:
                autoplayDefault = 0; // Allow audio & video autoplay
                blockingPolicy = 0;  // Sticky user activation
                blockUntilForeground = false;
                break;
            case BLOCK_ALL:
                autoplayDefault = 5; // Block all autoplay unless activated
                blockingPolicy = 1;  // Transient activation prevents unrequested/background autoplay
                blockUntilForeground = true;
                break;
            case ALLOW_MUTED:
            default:
                autoplayDefault = 1; // Block audible autoplay, allow muted autoplay
                blockingPolicy = 1;  // Transient activation keeps audible autoplay blocked after unrelated taps
                blockUntilForeground = true;
                break;
        }
        setPrefQuietly("media.autoplay.default", autoplayDefault);
        setPrefQuietly("media.block-autoplay-until-in-foreground", blockUntilForeground);
        setPrefQuietly("media.autoplay.blocking_policy", blockingPolicy);
    }

    static void applyDnsPrefs(Context ctx) {
        final int effectiveMode = effectiveTrrMode(ctx);
        final String uri = effectiveDohUri(ctx);
        final String bootstrap = effectiveBootstrapIp(ctx);
        final boolean allowLocal = isDnsAllowLocalEnabled(ctx);
        setPrefQuietly("network.trr.mode", effectiveMode);
        if (uri.isEmpty()) {
            clearPrefQuietly("network.trr.uri");
            clearPrefQuietly("network.trr.custom_uri");
        } else {
            setPrefQuietly("network.trr.uri", uri);
            setPrefQuietly("network.trr.custom_uri", uri);
        }
        if (bootstrap.isEmpty()) {
            clearPrefQuietly("network.trr.bootstrapAddr");
        } else {
            setPrefQuietly("network.trr.bootstrapAddr", bootstrap);
        }
        setPrefQuietly("network.trr.allow-rfc1918", allowLocal);
    }

    private static void setPrefQuietly(String pref, Object value) {
        try {
            if (value instanceof Boolean) {
                GeckoPreferenceController.setGeckoPref(
                        pref, (Boolean) value, GeckoPreferenceController.PREF_BRANCH_USER)
                        .exceptionally(e -> { Log.w(TAG, "pref failed: " + pref, e); return null; });
            } else if (value instanceof Integer) {
                GeckoPreferenceController.setGeckoPref(
                        pref, (Integer) value, GeckoPreferenceController.PREF_BRANCH_USER)
                        .exceptionally(e -> { Log.w(TAG, "pref failed: " + pref, e); return null; });
            } else if (value instanceof String) {
                GeckoPreferenceController.setGeckoPref(
                        pref, (String) value, GeckoPreferenceController.PREF_BRANCH_USER)
                        .exceptionally(e -> { Log.w(TAG, "pref failed: " + pref, e); return null; });
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "could not set Gecko pref " + pref, e);
        }
    }

    private static void clearPrefQuietly(String pref) {
        try {
            GeckoPreferenceController.clearGeckoUserPref(pref)
                    .exceptionally(e -> { Log.w(TAG, "clear pref failed: " + pref, e); return null; });
        } catch (RuntimeException e) {
            Log.w(TAG, "could not clear Gecko pref " + pref, e);
        }
    }

    // App updates
    static AppUpdateInterval getAppUpdateInterval(Context ctx) {
        return AppUpdateInterval.fromKey(
                prefs(ctx).getString(KEY_APP_UPDATE_INTERVAL, AppUpdateInterval.DAILY.key));
    }

    static void setAppUpdateInterval(Context ctx, AppUpdateInterval interval) {
        if (interval == null) return;
        prefs(ctx).edit().putString(KEY_APP_UPDATE_INTERVAL, interval.key).apply();
    }

    static long getLastAppUpdateCheckMs(Context ctx) {
        return prefs(ctx).getLong(KEY_APP_UPDATE_LAST_CHECK, 0L);
    }

    static void setLastAppUpdateCheckMs(Context ctx, long timeMs) {
        prefs(ctx).edit().putLong(KEY_APP_UPDATE_LAST_CHECK, Math.max(0L, timeMs)).apply();
    }

    static String getLastNotifiedAppVersion(Context ctx) {
        return prefs(ctx).getString(KEY_APP_UPDATE_LAST_NOTIFIED_TAG, "");
    }

    static void setLastNotifiedAppVersion(Context ctx, String tag) {
        prefs(ctx).edit().putString(KEY_APP_UPDATE_LAST_NOTIFIED_TAG, tag == null ? "" : tag).apply();
    }

    static String getSkippedAppVersion(Context ctx) {
        return prefs(ctx).getString(KEY_APP_UPDATE_SKIPPED_TAG, "");
    }

    static void setSkippedAppVersion(Context ctx, String tag) {
        prefs(ctx).edit().putString(KEY_APP_UPDATE_SKIPPED_TAG, tag == null ? "" : tag).apply();
    }

    static String getCachedReleaseJson(Context ctx) {
        return prefs(ctx).getString(KEY_APP_UPDATE_CACHED_JSON, "");
    }

    static String getCachedReleaseEtag(Context ctx) {
        return prefs(ctx).getString(KEY_APP_UPDATE_CACHED_ETAG, "");
    }

    static void saveCachedRelease(Context ctx, String etag, String json) {
        prefs(ctx).edit()
                .putString(KEY_APP_UPDATE_CACHED_ETAG, etag == null ? "" : etag)
                .putString(KEY_APP_UPDATE_CACHED_JSON, json == null ? "" : json)
                .apply();
    }

    static void clearCachedRelease(Context ctx) {
        prefs(ctx).edit()
                .remove(KEY_APP_UPDATE_CACHED_ETAG)
                .remove(KEY_APP_UPDATE_CACHED_JSON)
                .apply();
    }

    static boolean wasAppUpdateNotificationAsked(Context ctx) {
        return prefs(ctx).getBoolean(KEY_APP_UPDATE_NOTIF_ASKED, false);
    }

    static void markAppUpdateNotificationAsked(Context ctx) {
        prefs(ctx).edit().putBoolean(KEY_APP_UPDATE_NOTIF_ASKED, true).apply();
    }

    static ExternalLinksMode getExternalLinksMode(Context ctx) {
        return ExternalLinksMode.fromKey(
                prefs(ctx).getString(KEY_EXTERNAL_LINKS_MODE, ExternalLinksMode.ASK.key));
    }

    static void setExternalLinksMode(Context ctx, ExternalLinksMode mode) {
        if (mode == null) return;
        prefs(ctx).edit().putString(KEY_EXTERNAL_LINKS_MODE, mode.key).apply();
    }
}
