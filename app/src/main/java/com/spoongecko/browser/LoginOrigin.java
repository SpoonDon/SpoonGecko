package com.spoongecko.browser;

import java.util.Locale;

/**
 * Pure-Java origin normalization and matching rules for the local password vault.
 *
 * Strictly isolates credentials by scheme, host, and non-default port so an
 * http:// page or another port on the same hostname can never receive or overwrite
 * credentials saved for an https:// origin. Non-http(s) schemes (file, data,
 * blob, javascript, about, moz-extension, etc.) are rejected.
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
