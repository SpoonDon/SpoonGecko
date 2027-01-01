package com.spoongecko.browser;

import android.content.Context;
import android.content.SharedPreferences;

import org.mozilla.geckoview.GeckoSession;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Persistent per-site permissions and display preferences for normal tabs, paired
 * with strictly in-memory session overrides for incognito tabs.
 *
 * Uses its own SharedPreferences file ("spoongecko_site_prefs") so global
 * browser preferences in "spoongecko_prefs" remain untouched.
 */
final class SitePermissionsStore {

    private static final String PREFS_NAME = "spoongecko_site_prefs";
    private static final String KEY_HOSTS = "configured_hosts";
    private static final String SEP = "|";

    static final String KEY_CAMERA = "camera";
    static final String KEY_MIC = "mic";
    static final String KEY_DESKTOP = "desktop_mode";

    enum Decision {
        ASK(0),
        ALLOW(1),
        BLOCK(2);

        final int code;

        Decision(int code) {
            this.code = code;
        }

        static Decision fromCode(int code) {
            if (code == ALLOW.code) return ALLOW;
            if (code == BLOCK.code) return BLOCK;
            return ASK;
        }
    }

    enum DesktopPref {
        DEFAULT(0),
        DESKTOP(1),
        MOBILE(2);

        final int code;

        DesktopPref(int code) {
            this.code = code;
        }

        static DesktopPref fromCode(int code) {
            if (code == DESKTOP.code) return DESKTOP;
            if (code == MOBILE.code) return MOBILE;
            return DEFAULT;
        }
    }

    /** In-memory overrides for incognito tabs (never written to disk). */
    private static final Map<String, Map<String, Integer>> PRIVATE_OVERRIDES =
            Collections.synchronizedMap(new HashMap<>());

    private SitePermissionsStore() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    static String normalizeHost(String urlOrHost) {
        if (urlOrHost == null) return "";
        final String trimmed = urlOrHost.trim();
        if (trimmed.isEmpty()) return "";
        String host;
        if (trimmed.contains("://")) {
            host = LocalAddress.hostOf(trimmed);
        } else {
            final LocalAddress.Authority a = LocalAddress.parseAuthority(trimmed);
            host = a != null ? a.host : trimmed;
        }
        if (host == null) return "";
        host = host.trim().toLowerCase(Locale.ROOT);
        if (host.startsWith("[") && host.endsWith("]") && host.length() > 2) {
            host = host.substring(1, host.length() - 1);
        }
        return host;
    }

    /**
     * Canonical permission scope isolating scheme, host, and non-default port
     * (e.g. "https://example.com", "https://example.com:8443", "http://[::1]:8080").
     * Bare hosts without a scheme stay distinct from http:// and https:// origins;
     * non-http(s) URLs and malformed inputs return "" (failing closed to ASK).
     */
    static String normalizePermissionScope(String urlOrHost) {
        if (urlOrHost == null) return "";
        final String trimmed = urlOrHost.trim();
        if (trimmed.isEmpty()) return "";
        final int schemeIdx = trimmed.indexOf("://");
        if (schemeIdx >= 0) {
            final String scheme = trimmed.substring(0, schemeIdx).toLowerCase(Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme)) return "";
            final LocalAddress.Authority a = LocalAddress.parseAuthority(trimmed.substring(schemeIdx + 3));
            if (a == null || a.host == null || a.host.isEmpty() || a.port == 0) return "";
            final String host = stripBrackets(a.host.trim().toLowerCase(Locale.ROOT));
            if (host.isEmpty()) return "";
            final int defaultPort = "https".equals(scheme) ? 443 : 80;
            final String hostPart = host.indexOf(':') >= 0 ? "[" + host + "]" : host;
            final String portPart = (a.port > 0 && a.port != defaultPort) ? ":" + a.port : "";
            return scheme + "://" + hostPart + portPart;
        }
        final LocalAddress.Authority a = LocalAddress.parseAuthority(trimmed);
        if (a == null || a.host == null || a.host.isEmpty() || a.port == 0) return "";
        final String host = stripBrackets(a.host.trim().toLowerCase(Locale.ROOT));
        if (host.isEmpty()) return "";
        if (a.port > 0) {
            final String hostPart = host.indexOf(':') >= 0 ? "[" + host + "]" : host;
            return hostPart + ":" + a.port;
        }
        return host;
    }

    private static String stripBrackets(String host) {
        if (host.startsWith("[") && host.endsWith("]") && host.length() > 2) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    static String contentKey(int geckoPermissionType) {
        switch (geckoPermissionType) {
            case GeckoSession.PermissionDelegate.PERMISSION_GEOLOCATION:
                return "geo";
            case GeckoSession.PermissionDelegate.PERMISSION_DESKTOP_NOTIFICATION:
                return "notif";
            case GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE:
                return "autoplay_audio";
            case GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE:
                return "autoplay_video";
            case GeckoSession.PermissionDelegate.PERMISSION_PERSISTENT_STORAGE:
                return "persist_storage";
            case GeckoSession.PermissionDelegate.PERMISSION_MEDIA_KEY_SYSTEM_ACCESS:
                return "drm";
            case GeckoSession.PermissionDelegate.PERMISSION_STORAGE_ACCESS:
                return "storage_access";
            case GeckoSession.PermissionDelegate.PERMISSION_TRACKING:
                return "tracking";
            case GeckoSession.PermissionDelegate.PERMISSION_XR:
                return "xr";
            case GeckoSession.PermissionDelegate.PERMISSION_LOCAL_DEVICE_ACCESS:
                return "local_device";
            case GeckoSession.PermissionDelegate.PERMISSION_LOCAL_NETWORK_ACCESS:
                return "local_network";
            default:
                return null;
        }
    }

    static int labelResForKey(String key) {
        if (KEY_CAMERA.equals(key)) return R.string.site_perm_camera;
        if (KEY_MIC.equals(key)) return R.string.site_perm_mic;
        if ("geo".equals(key)) return R.string.site_perm_location;
        if ("notif".equals(key)) return R.string.site_perm_notifications;
        if ("autoplay_audio".equals(key)) return R.string.site_perm_autoplay_audio;
        if ("autoplay_video".equals(key)) return R.string.site_perm_autoplay_video;
        if ("persist_storage".equals(key)) return R.string.site_perm_storage;
        if ("drm".equals(key)) return R.string.site_perm_drm;
        if ("storage_access".equals(key)) return R.string.site_perm_cookies;
        if ("local_network".equals(key)) return R.string.site_perm_local_network;
        if ("local_device".equals(key)) return R.string.site_perm_local_device;
        if ("xr".equals(key)) return R.string.site_perm_xr;
        if ("tracking".equals(key)) return R.string.site_perm_tracking;
        return R.string.perm_generic;
    }

    static String[] managedPermissionKeys() {
        return new String[]{
                "geo",
                "notif",
                KEY_CAMERA,
                KEY_MIC,
                "autoplay_audio",
                "autoplay_video",
                "persist_storage",
                "drm",
                "storage_access",
                "local_network",
                "local_device",
                "xr"
        };
    }

    // ------------------------------------------------------------------
    // Read / Write
    // ------------------------------------------------------------------

    static Decision getContentDecision(Context ctx, String urlOrHost, int type, boolean isPrivate) {
        final String key = contentKey(type);
        if (key == null) return Decision.ASK;
        return getDecision(ctx, urlOrHost, key, isPrivate);
    }

    static void setContentDecision(Context ctx, String urlOrHost, int type, Decision d, boolean isPrivate) {
        final String key = contentKey(type);
        if (key == null) return;
        setDecision(ctx, urlOrHost, key, d, isPrivate);
    }

    static Decision getDecision(Context ctx, String urlOrHost, String key, boolean isPrivate) {
        if (ctx == null || key == null || key.isEmpty()) return Decision.ASK;
        final String scope = normalizePermissionScope(urlOrHost);
        if (scope.isEmpty()) return Decision.ASK;
        if (isPrivate) {
            synchronized (PRIVATE_OVERRIDES) {
                final Map<String, Integer> map = PRIVATE_OVERRIDES.get(scope);
                if (map == null) return Decision.ASK;
                final Integer v = map.get(key);
                return v == null ? Decision.ASK : Decision.fromCode(v);
            }
        }
        return Decision.fromCode(prefs(ctx).getInt(prefKey(scope, key), Decision.ASK.code));
    }

    static void setDecision(Context ctx, String urlOrHost, String key, Decision d, boolean isPrivate) {
        if (ctx == null || key == null || key.isEmpty()) return;
        final String scope = normalizePermissionScope(urlOrHost);
        if (scope.isEmpty()) return;
        final Decision safe = d == null ? Decision.ASK : d;
        if (isPrivate) {
            synchronized (PRIVATE_OVERRIDES) {
                if (safe == Decision.ASK) {
                    final Map<String, Integer> map = PRIVATE_OVERRIDES.get(scope);
                    if (map != null) {
                        map.remove(key);
                        if (map.isEmpty()) PRIVATE_OVERRIDES.remove(scope);
                    }
                } else {
                    PRIVATE_OVERRIDES.computeIfAbsent(scope, h -> new HashMap<>())
                            .put(key, safe.code);
                }
            }
            return;
        }
        final SharedPreferences sp = prefs(ctx);
        final SharedPreferences.Editor ed = sp.edit();
        if (safe == Decision.ASK) {
            ed.remove(prefKey(scope, key));
        } else {
            ed.putInt(prefKey(scope, key), safe.code);
        }
        updateHostIndex(sp, ed, scope, key, safe != Decision.ASK);
        ed.apply();
    }

    static DesktopPref getDesktopPref(Context ctx, String urlOrHost, boolean isPrivate) {
        if (ctx == null) return DesktopPref.DEFAULT;
        final String host = normalizeHost(urlOrHost);
        if (host.isEmpty()) return DesktopPref.DEFAULT;
        if (isPrivate) {
            synchronized (PRIVATE_OVERRIDES) {
                final Map<String, Integer> map = PRIVATE_OVERRIDES.get(host);
                if (map == null) return DesktopPref.DEFAULT;
                final Integer v = map.get(KEY_DESKTOP);
                return v == null ? DesktopPref.DEFAULT : DesktopPref.fromCode(v);
            }
        }
        return DesktopPref.fromCode(prefs(ctx).getInt(prefKey(host, KEY_DESKTOP), DesktopPref.DEFAULT.code));
    }

    static void setDesktopPref(Context ctx, String urlOrHost, DesktopPref pref, boolean isPrivate) {
        if (ctx == null) return;
        final String host = normalizeHost(urlOrHost);
        if (host.isEmpty()) return;
        final DesktopPref safe = pref == null ? DesktopPref.DEFAULT : pref;
        if (isPrivate) {
            synchronized (PRIVATE_OVERRIDES) {
                if (safe == DesktopPref.DEFAULT) {
                    final Map<String, Integer> map = PRIVATE_OVERRIDES.get(host);
                    if (map != null) {
                        map.remove(KEY_DESKTOP);
                        if (map.isEmpty()) PRIVATE_OVERRIDES.remove(host);
                    }
                } else {
                    PRIVATE_OVERRIDES.computeIfAbsent(host, h -> new HashMap<>())
                            .put(KEY_DESKTOP, safe.code);
                }
            }
            return;
        }
        final SharedPreferences sp = prefs(ctx);
        final SharedPreferences.Editor ed = sp.edit();
        if (safe == DesktopPref.DEFAULT) {
            ed.remove(prefKey(host, KEY_DESKTOP));
        } else {
            ed.putInt(prefKey(host, KEY_DESKTOP), safe.code);
        }
        updateHostIndex(sp, ed, host, KEY_DESKTOP, safe != DesktopPref.DEFAULT);
        ed.apply();
    }

    // ------------------------------------------------------------------
    // Enumeration & Cleanup
    // ------------------------------------------------------------------

    /** All hosts with any saved persistent rule or current normal-session HTTPS-Only exception. */
    static List<String> getConfiguredHosts(Context ctx) {
        final TreeSet<String> hosts = new TreeSet<>();
        if (ctx != null) {
            final SharedPreferences sp = prefs(ctx);
            final Map<String, ?> all = sp.getAll();
            final Set<String> stored = sp.getStringSet(KEY_HOSTS, Collections.emptySet());
            for (String h : stored) {
                if (h != null && !h.isEmpty() && hasAnyPersistentSetting(all, h, null)) {
                    hosts.add(h);
                }
            }
        }
        for (String h : HttpsOnlyController.getAllowedHosts(false)) {
            if (h != null && !h.isEmpty()) hosts.add(h);
        }
        return new ArrayList<>(hosts);
    }

    /** Fast host count checking each indexed host's known keys plus active HTTPS-Only exceptions. */
    static int countConfiguredHostsFast(Context ctx) {
        final Set<String> hosts = new HashSet<>();
        if (ctx != null) {
            final SharedPreferences sp = prefs(ctx);
            final Set<String> stored = sp.getStringSet(KEY_HOSTS, Collections.emptySet());
            for (String h : stored) {
                if (h != null && !h.isEmpty() && hasAnyPersistentSettingForHost(sp, h, null)) {
                    hosts.add(h);
                }
            }
        }
        for (String h : HttpsOnlyController.getAllowedHosts(false)) {
            if (h != null && !h.isEmpty()) hosts.add(h);
        }
        return hosts.size();
    }

    static int countConfiguredHosts(Context ctx) {
        return getConfiguredHosts(ctx).size();
    }

    static Map<String, String> summariesForHosts(Context ctx, List<String> hosts, boolean isPrivate) {
        final Map<String, String> out = new HashMap<>();
        if (ctx == null || hosts == null || hosts.isEmpty()) return out;
        final Map<String, ?> all = isPrivate ? null : prefs(ctx).getAll();
        final Set<String> httpsAllowed = new HashSet<>(HttpsOnlyController.getAllowedHosts(isPrivate));
        for (String host : hosts) {
            if (host == null || host.isEmpty()) continue;
            out.put(host, formatSummaryForHost(ctx, all, httpsAllowed, host, isPrivate));
        }
        return out;
    }

    static String summaryForHost(Context ctx, String host, boolean isPrivate) {
        if (ctx == null || host == null || host.isEmpty()) return "";
        final Map<String, ?> all = isPrivate ? null : prefs(ctx).getAll();
        final Set<String> httpsAllowed = new HashSet<>(HttpsOnlyController.getAllowedHosts(isPrivate));
        return formatSummaryForHost(ctx, all, httpsAllowed, host, isPrivate);
    }

    private static String formatSummaryForHost(Context ctx, Map<String, ?> all,
                                                 Set<String> httpsAllowed, String host,
                                                 boolean isPrivate) {
        final String normHost = normalizeHost(host);
        final String permScope = normalizePermissionScope(host);
        final String httpsKey = HttpsOnlyController.extractExceptionKey(host);
        final List<String> parts = new ArrayList<>();
        if (host.equals(normHost)) {
            final DesktopPref desk;
            if (isPrivate) {
                desk = getDesktopPref(ctx, normHost, true);
            } else {
                desk = DesktopPref.fromCode(intValue(
                        all != null ? all.get(prefKey(normHost, KEY_DESKTOP)) : null,
                        DesktopPref.DEFAULT.code));
            }
            if (desk == DesktopPref.DESKTOP) parts.add(ctx.getString(R.string.site_settings_desktop_desktop));
            else if (desk == DesktopPref.MOBILE) parts.add(ctx.getString(R.string.site_settings_desktop_mobile));
        }

        if (!httpsKey.isEmpty() && host.equals(httpsKey) && httpsAllowed.contains(httpsKey)) {
            parts.add(ctx.getString(R.string.site_settings_https_exception_short));
        }

        int allowed = 0;
        int blocked = 0;
        if (!permScope.isEmpty()) {
            for (String k : managedPermissionKeys()) {
                final Decision d;
                if (isPrivate) {
                    d = getDecision(ctx, permScope, k, true);
                } else {
                    d = Decision.fromCode(intValue(
                            all != null ? all.get(prefKey(permScope, k)) : null,
                            Decision.ASK.code));
                }
                if (d == Decision.ALLOW) allowed++;
                else if (d == Decision.BLOCK) blocked++;
            }
        }
        if (allowed > 0) parts.add(ctx.getString(R.string.site_settings_summary_allowed, allowed));
        if (blocked > 0) parts.add(ctx.getString(R.string.site_settings_summary_blocked, blocked));
        return String.join(" · ", parts);
    }

    static void clearHost(Context ctx, String urlOrHost, boolean isPrivate) {
        final String permScope = normalizePermissionScope(urlOrHost);
        final String normHost = normalizeHost(urlOrHost);
        final String scope = permScope.isEmpty() ? normHost : permScope;
        if (scope.isEmpty()) return;
        final boolean isBareHost = scope.equals(normHost);
        HttpsOnlyController.disallowHostForSession(urlOrHost, isPrivate);
        if (isPrivate) {
            PRIVATE_OVERRIDES.remove(scope);
            return;
        }
        if (ctx == null) return;
        final SharedPreferences sp = prefs(ctx);
        final SharedPreferences.Editor ed = sp.edit();
        for (String k : managedPermissionKeys()) {
            ed.remove(prefKey(scope, k));
        }
        ed.remove(prefKey(scope, "tracking"));
        if (isBareHost) {
            ed.remove(prefKey(scope, KEY_DESKTOP));
        }
        final Set<String> hosts = new HashSet<>(sp.getStringSet(KEY_HOSTS, Collections.emptySet()));
        hosts.remove(scope);
        ed.putStringSet(KEY_HOSTS, hosts);
        ed.apply();
    }

    static void clearAll(Context ctx) {
        PRIVATE_OVERRIDES.clear();
        HttpsOnlyController.clearSessionExceptions();
        if (ctx != null) {
            prefs(ctx).edit().clear().apply();
        }
    }

    static void clearPrivateSessionOverrides() {
        PRIVATE_OVERRIDES.clear();
    }

    private static boolean hasAnyPersistentSetting(Map<String, ?> all, String host, String excludeKey) {
        if (all == null || all.isEmpty()) return false;
        if (!KEY_DESKTOP.equals(excludeKey)
                && intValue(all.get(prefKey(host, KEY_DESKTOP)), DesktopPref.DEFAULT.code) != DesktopPref.DEFAULT.code) {
            return true;
        }
        for (String k : managedPermissionKeys()) {
            if (!k.equals(excludeKey)
                    && intValue(all.get(prefKey(host, k)), Decision.ASK.code) != Decision.ASK.code) {
                return true;
            }
        }
        return !"tracking".equals(excludeKey)
                && intValue(all.get(prefKey(host, "tracking")), Decision.ASK.code) != Decision.ASK.code;
    }

    private static int intValue(Object v, int fallback) {
        return v instanceof Integer ? (Integer) v : fallback;
    }

    private static boolean hasAnyPersistentSettingForHost(SharedPreferences sp, String host, String excludeKey) {
        if (!KEY_DESKTOP.equals(excludeKey)
                && sp.getInt(prefKey(host, KEY_DESKTOP), DesktopPref.DEFAULT.code) != DesktopPref.DEFAULT.code) {
            return true;
        }
        for (String k : managedPermissionKeys()) {
            if (!k.equals(excludeKey)
                    && sp.getInt(prefKey(host, k), Decision.ASK.code) != Decision.ASK.code) {
                return true;
            }
        }
        return !"tracking".equals(excludeKey)
                && sp.getInt(prefKey(host, "tracking"), Decision.ASK.code) != Decision.ASK.code;
    }

    private static void updateHostIndex(SharedPreferences sp, SharedPreferences.Editor ed,
                                        String host, String key, boolean adding) {
        final Set<String> hosts = new HashSet<>(sp.getStringSet(KEY_HOSTS, Collections.emptySet()));
        if (adding) {
            hosts.add(host);
            ed.putStringSet(KEY_HOSTS, hosts);
        } else if (hosts.contains(host) && !hasAnyPersistentSettingForHost(sp, host, key)) {
            hosts.remove(host);
            ed.putStringSet(KEY_HOSTS, hosts);
        }
    }

    private static String prefKey(String host, String key) {
        return host + SEP + key;
    }
}
