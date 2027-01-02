package com.spoongecko.browser;

import java.util.Locale;

/**
 * Pure-Java origin normalization and matching rules for the local password vault.
 *
 * Strictly isolates credentials by scheme, host, and non-default port when full URLs/origins
 * are provided. For GeckoView's {@code Autocomplete.StorageDelegate.onLoginFetch(String domain)},
 * which supplies a bare domain (e.g. {@code "example.com"} without a scheme), matches only
 * exact host or dot-boundary subdomains while returning each row's exact saved origin so
 * GeckoView enforces scheme/port rules. Non-http(s) schemes are rejected.
 */
final class LoginOrigin {

    private LoginOrigin() {}

    /**
     * Returns canonical "scheme://host[:port]" (omitting default :80 / :443),
     * or "" when the input is not a valid http(s) origin.
     */
    static String normalizeOrigin(String rawUrl) {
        if (rawUrl == null) return "";
        final String trimmed = rawUrl.trim();
        if (trimmed.isEmpty()) return "";
        final int schemeIdx = trimmed.indexOf("://");
        if (schemeIdx <= 0) return "";
        final String scheme = trimmed.substring(0, schemeIdx).toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) return "";
        final String afterScheme = trimmed.substring(schemeIdx + 3);
        if (hasUserInfo(afterScheme)) return "";
        final LocalAddress.Authority a = LocalAddress.parseAuthority(afterScheme);
        if (a == null || a.host == null || a.host.isEmpty() || a.port == 0) return "";
        final String host = stripBrackets(a.host.trim().toLowerCase(Locale.ROOT));
        if (host.isEmpty()) return "";
        final int defaultPort = "https".equals(scheme) ? 443 : 80;
        final String hostPart = host.indexOf(':') >= 0 ? "[" + host + "]" : host;
        final String portPart = (a.port > 0 && a.port != defaultPort) ? ":" + a.port : "";
        return scheme + "://" + hostPart + portPart;
    }

    /** Normalized form action origin, or "" when absent or empty. */
    static String normalizeFormActionOrigin(String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) return "";
        return normalizeOrigin(rawUrl);
    }

    /** Strict origin scope for "Never save for this site" entries. */
    static String normalizeExceptionOrigin(String rawUrl) {
        return normalizeOrigin(rawUrl);
    }

    /** Normalizes an optional HTTP auth realm (trimmed, empty when absent). */
    static String normalizeRealm(String rawRealm) {
        return rawRealm == null ? "" : rawRealm.trim();
    }

    /** True only when both values are valid http(s) origins and match exactly. */
    static boolean canAutofillInto(String savedOrigin, String pageOrigin) {
        final String saved = normalizeOrigin(savedOrigin);
        final String page = normalizeOrigin(pageOrigin);
        return !saved.isEmpty() && saved.equals(page);
    }

    /** True when credentials may be offered to save for this navigation context. */
    static boolean canSaveFor(String pageUrl, boolean isPrivate) {
        return !isPrivate && !normalizeOrigin(pageUrl).isEmpty();
    }

    /**
     * Normalizes a bare domain/hostname passed by GeckoView's {@code onLoginFetch(domain)}.
     * Returns lowercase host (without brackets) or "" if invalid.
     */
    static String normalizeDomainQuery(String rawDomain) {
        if (rawDomain == null) return "";
        final String trimmed = rawDomain.trim();
        if (trimmed.isEmpty()) return "";
        if (trimmed.contains("://")) {
            return extractHost(normalizeOrigin(trimmed));
        }
        if (hasUserInfo(trimmed)) return "";
        for (int i = 0; i < trimmed.length(); i++) {
            final char c = trimmed.charAt(i);
            if (c <= ' ' || c == '/' || c == '\\' || c == '?' || c == '#') return "";
        }
        final LocalAddress.Authority a = LocalAddress.parseAuthority(trimmed);
        if (a == null || a.host == null || a.host.isEmpty() || a.port == 0) return "";
        final String host = stripBrackets(a.host.trim().toLowerCase(Locale.ROOT));
        if (!isValidHostLabels(host)) return "";
        return host;
    }

    /**
     * Matches a saved normalized origin against a GeckoView {@code onLoginFetch} query:
     * - Full URL/origin queries (containing {@code "://"}) require strict scheme+host+port equality.
     * - Bare domain queries (e.g. {@code "example.com"}) match the exact host or a dot-boundary
     *   subdomain (e.g. {@code "https://accounts.example.com"}) when the domain contains a dot.
     *   If the bare query includes an explicit port, the effective port must also match.
     */
    static boolean matchesFetchDomain(String savedOrigin, String rawFetchDomain) {
        if (savedOrigin == null || rawFetchDomain == null) return false;
        final String saved = normalizeOrigin(savedOrigin);
        if (saved.isEmpty()) return false;
        final String trimmed = rawFetchDomain.trim();
        if (trimmed.isEmpty()) return false;
        if (trimmed.contains("://")) {
            return canAutofillInto(saved, trimmed);
        }
        final String queryHost = normalizeDomainQuery(trimmed);
        if (queryHost.isEmpty()) return false;

        final int queryPort = extractExplicitPort(trimmed);
        if (queryPort > 0 && queryPort != effectivePort(saved)) {
            return false;
        }
        final String savedHost = extractHost(saved);
        if (savedHost.isEmpty()) return false;
        if (savedHost.equals(queryHost)) return true;
        return queryHost.indexOf('.') > 0 && savedHost.endsWith("." + queryHost);
    }

    /** Extracts lowercase unbracketed host from a normalized http(s) origin, or "". */
    static String extractHost(String normalizedOrigin) {
        if (normalizedOrigin == null) return "";
        final int schemeIdx = normalizedOrigin.indexOf("://");
        if (schemeIdx <= 0) return "";
        final LocalAddress.Authority a = LocalAddress.parseAuthority(
                normalizedOrigin.substring(schemeIdx + 3));
        if (a == null || a.host == null) return "";
        return stripBrackets(a.host.trim().toLowerCase(Locale.ROOT));
    }

    private static int effectivePort(String normalizedOrigin) {
        final int schemeIdx = normalizedOrigin.indexOf("://");
        if (schemeIdx <= 0) return -1;
        final String scheme = normalizedOrigin.substring(0, schemeIdx).toLowerCase(Locale.ROOT);
        final LocalAddress.Authority a = LocalAddress.parseAuthority(
                normalizedOrigin.substring(schemeIdx + 3));
        if (a != null && a.port > 0) return a.port;
        return "https".equals(scheme) ? 443 : 80;
    }

    private static int extractExplicitPort(String bareAuthority) {
        final LocalAddress.Authority a = LocalAddress.parseAuthority(bareAuthority);
        return (a != null && a.port > 0) ? a.port : -1;
    }

    private static boolean isValidHostLabels(String host) {
        if (host.isEmpty() || host.startsWith(".") || host.endsWith(".") || host.contains("..")) {
            return false;
        }
        return true;
    }

    private static boolean hasUserInfo(String afterScheme) {
        for (int i = 0; i < afterScheme.length(); i++) {
            final char c = afterScheme.charAt(i);
            if (c == '/' || c == '\\' || c == '?' || c == '#') return false;
            if (c == '@') return true;
        }
        return false;
    }

    private static String stripBrackets(String host) {
        if (host.startsWith("[") && host.endsWith("]") && host.length() > 2) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }
}
