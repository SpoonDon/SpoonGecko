package com.spoongecko.browser;

import android.content.Context;

import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Coordinates HTTPS-Only Mode navigation upgrades, LAN exemptions, and
 * session-only host exceptions when the user chooses to proceed to HTTP.
 */
final class HttpsOnlyController {

    static final int MAX_SESSION_EXCEPTIONS = 256;

    private static final Set<String> NORMAL_HTTP_ALLOW_HOSTS =
            Collections.synchronizedSet(new LinkedHashSet<>());
    private static final Set<String> PRIVATE_HTTP_ALLOW_HOSTS =
            Collections.synchronizedSet(new LinkedHashSet<>());

    private HttpsOnlyController() {}

    static boolean isPublicHttpUrl(String url) {
        if (url == null || !url.regionMatches(true, 0, "http://", 0, 7)) {
            return false;
        }
        final String host = normalizeHost(LocalAddress.hostOf(url));
        if (host.isEmpty()) return false;
        return !LocalAddress.isOverrideEligible(host);
    }

    static boolean isHttpsUrl(String url) {
        return url != null && url.regionMatches(true, 0, "https://", 0, 8);
    }

    static boolean shouldUpgrade(Context ctx, String url, boolean isPrivate) {
        return BrowserSettings.isHttpsOnlyMode(ctx)
                && isPublicHttpUrl(url)
                && !isHostAllowedForSession(url, isPrivate);
    }

    static boolean isHostAllowedForSession(String urlOrHost, boolean isPrivate) {
        final String key = extractExceptionKey(urlOrHost);
        if (key.isEmpty()) return false;
        return allowSet(isPrivate).contains(key);
    }

    static void allowHostForSession(String urlOrHost, boolean isPrivate) {
        final String key = extractExceptionKey(urlOrHost);
        if (key.isEmpty()) return;
        final Set<String> set = allowSet(isPrivate);
        synchronized (set) {
            set.remove(key);
            while (set.size() >= MAX_SESSION_EXCEPTIONS) {
                final Iterator<String> it = set.iterator();
                if (!it.hasNext()) break;
                it.next();
                it.remove();
            }
            set.add(key);
        }
    }

    static void disallowHostForSession(String urlOrHost, boolean isPrivate) {
        final String key = extractExceptionKey(urlOrHost);
        if (!key.isEmpty()) {
            allowSet(isPrivate).remove(key);
        }
    }

    static void clearPrivateSessionExceptions() {
        PRIVATE_HTTP_ALLOW_HOSTS.clear();
    }

    static void clearSessionExceptions() {
        NORMAL_HTTP_ALLOW_HOSTS.clear();
        PRIVATE_HTTP_ALLOW_HOSTS.clear();
    }

    static java.util.List<String> getAllowedHosts(boolean isPrivate) {
        final Set<String> set = allowSet(isPrivate);
        synchronized (set) {
            return new java.util.ArrayList<>(set);
        }
    }

    private static Set<String> allowSet(boolean isPrivate) {
        return isPrivate ? PRIVATE_HTTP_ALLOW_HOSTS : NORMAL_HTTP_ALLOW_HOSTS;
    }

    static String toHttps(String httpUrl) {
        if (httpUrl == null) return null;
        if (httpUrl.regionMatches(true, 0, "http://", 0, 7)) {
            return "https://" + httpUrl.substring(7);
        }
        return httpUrl;
    }

    static String toHttp(String httpsUrl) {
        if (httpsUrl == null) return null;
        if (httpsUrl.regionMatches(true, 0, "https://", 0, 8)) {
            return "http://" + httpsUrl.substring(8);
        }
        return httpsUrl;
    }

    static boolean sameHost(String urlA, String urlB) {
        final String a = extractNormalizedHost(urlA);
        final String b = extractNormalizedHost(urlB);
        return !a.isEmpty() && a.equals(b);
    }

    static String extractExceptionKey(String urlOrHost) {
        if (urlOrHost == null) return "";
        final String trimmed = urlOrHost.trim();
        if (trimmed.isEmpty()) return "";
        final int schemeIdx = trimmed.indexOf("://");
        if (schemeIdx >= 0) {
            final String scheme = trimmed.substring(0, schemeIdx).toLowerCase(Locale.ROOT);
            final int defaultPort = "https".equals(scheme) ? 443 : ("http".equals(scheme) ? 80 : -1);
            final LocalAddress.Authority a = LocalAddress.parseAuthority(trimmed.substring(schemeIdx + 3));
            if (a == null) return "";
            final String host = normalizeHost(a.host);
            if (host.isEmpty()) return "";
            if (a.port > 0 && a.port != defaultPort) {
                return formatHostPort(host, a.port);
            }
            return host;
        }
        final LocalAddress.Authority a = LocalAddress.parseAuthority(trimmed);
        if (a != null) {
            final String host = normalizeHost(a.host);
            if (host.isEmpty()) return "";
            if (a.port > 0 && a.port != 80 && a.port != 443) {
                return formatHostPort(host, a.port);
            }
            return host;
        }
        return normalizeHost(trimmed);
    }

    private static String formatHostPort(String normalizedHost, int port) {
        return normalizedHost.indexOf(':') >= 0
                ? "[" + normalizedHost + "]:" + port
                : normalizedHost + ":" + port;
    }

    static String extractNormalizedHost(String urlOrHost) {
        if (urlOrHost == null) return "";
        final String trimmed = urlOrHost.trim();
        if (trimmed.isEmpty()) return "";
        if (trimmed.contains("://")) {
            return normalizeHost(LocalAddress.hostOf(trimmed));
        }
        final LocalAddress.Authority a = LocalAddress.parseAuthority(trimmed);
        if (a != null) {
            return normalizeHost(a.host);
        }
        return normalizeHost(trimmed);
    }

    private static String normalizeHost(String host) {
        if (host == null) return "";
        String s = host.trim().toLowerCase(Locale.ROOT);
        if (s.startsWith("[") && s.endsWith("]") && s.length() > 2) {
            s = s.substring(1, s.length() - 1);
        }
        return s;
    }
}
