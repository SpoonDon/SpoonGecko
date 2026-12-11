package com.spoongecko.browser;

import android.os.Build;

import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoSessionSettings;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "Desktop site" for a single tab.
 *
 * Desktop mode needs BOTH halves GeckoView offers, and they do different
 * things:
 *   - the user agent: what the server sees. Sites like YouTube pick their
 *     whole layout (and whether to pause in the background) from it; the
 *     desktop mode UA drops the "Android"/"Mobile" tokens, so www.youtube.com
 *     is served instead of m.youtube.com.
 *   - the viewport: what the page is laid out against. Desktop mode makes
 *     Gecko ignore the page's mobile {@code <meta viewport>} and lay it out at
 *     a 980 CSS px width, which is what desktop layouts expect.
 * Setting only the user agent gives desktop HTML squeezed into a phone-width
 * layout; setting only the viewport gives the mobile site, just zoomed out.
 *
 * Both settings take effect for the NEXT load, so callers reload afterwards.
 */
final class DesktopMode {

    private static final String FALLBACK_FIREFOX_VERSION = "138.0";
    private static final Pattern RV_MAJOR_PATTERN = Pattern.compile("rv:(\\d+)(?:\\.\\d+)?");

    private DesktopMode() {}

    static void apply(GeckoSession session, boolean desktop) {
        if (session == null) return;
        final GeckoSessionSettings s = session.getSettings();
        s.setUserAgentMode(desktop
                ? GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                : GeckoSessionSettings.USER_AGENT_MODE_MOBILE);
        s.setViewportMode(desktop
                ? GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
                : GeckoSessionSettings.VIEWPORT_MODE_MOBILE);
        s.setUserAgentOverride(buildUserAgent(desktop));
    }

    private static String buildUserAgent(boolean desktop) {
        final String ffVersion = extractCleanFirefoxVersion();
        if (desktop) {
            return "Mozilla/5.0 (X11; Linux x86_64; rv:" + ffVersion
                    + ") Gecko/20100101 Firefox/" + ffVersion;
        }
        return "Mozilla/5.0 (Android " + sanitizedAndroidRelease()
                + "; Mobile; rv:" + ffVersion
                + ") Gecko/" + ffVersion
                + " Firefox/" + ffVersion;
    }

    private static String extractCleanFirefoxVersion() {
        try {
            final String def = GeckoSession.getDefaultUserAgent();
            if (def != null && !def.isEmpty()) {
                final Matcher m = RV_MAJOR_PATTERN.matcher(def);
                if (m.find()) {
                    final int major = Integer.parseInt(m.group(1));
                    if (major >= 100 && major <= 250) {
                        return major + ".0";
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return FALLBACK_FIREFOX_VERSION;
    }

    private static String sanitizedAndroidRelease() {
        final String rel = Build.VERSION.RELEASE;
        if (rel == null) return "14";
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < rel.length(); i++) {
            final char c = rel.charAt(i);
            if ((c >= '0' && c <= '9') || c == '.') {
                sb.append(c);
            } else {
                break;
            }
        }
        final String cleaned = sb.toString();
        return cleaned.isEmpty() ? "14" : cleaned;
    }

    /**
     * Loads {@code url} again under the tab's new user agent.
     *
     * Not GeckoSession.reload(): reload with cache flags is unreliable in
     * GeckoView (Bug 1623712), so this is a normal load of the same address.
     *   - BYPASS_CACHE: servers rarely send "Vary: User-Agent", so without it
     *     the cached copy for the OLD user agent would be shown again.
     *   - REPLACE_HISTORY: the switch must not add a second back-button entry
     *     for the same page. (Both flags are what Firefox for Android itself
     *     used for this toggle.)
     */
    static void reloadWithNewAgent(GeckoSession session, String url) {
        session.load(new GeckoSession.Loader().uri(url).flags(
                GeckoSession.LOAD_FLAGS_BYPASS_CACHE | GeckoSession.LOAD_FLAGS_REPLACE_HISTORY));
    }

    /**
     * YouTube treats "?app=desktop" as "show the desktop site whatever the
     * browser is", and keeps that parameter on the URLs it hands out. If it
     * were left in place, switching a tab back to the mobile site would reload
     * the same desktop page and the toggle would look broken.
     *
     * @return the URL to LOAD instead of reloading, or null when a plain
     *         reload is right (any other site, or no such parameter).
     */
    static String mobileReloadTarget(String url) {
        if (url == null) return null;
        final String host = LocalAddress.hostOf(url);
        if (host == null || !(host.equals("youtube.com") || host.endsWith(".youtube.com"))) {
            return null;
        }
        final int hashAt = url.indexOf('#');
        final String beforeFragment = hashAt < 0 ? url : url.substring(0, hashAt);
        final String fragment = hashAt < 0 ? "" : url.substring(hashAt);
        final int q = beforeFragment.indexOf('?');
        if (q < 0) return null;

        final String base = beforeFragment.substring(0, q);
        final StringBuilder kept = new StringBuilder();
        boolean removed = false;
        for (String part : beforeFragment.substring(q + 1).split("&", -1)) {
            if (part.equalsIgnoreCase("app=desktop")) { removed = true; continue; }
            if (part.isEmpty()) continue;
            if (kept.length() > 0) kept.append('&');
            kept.append(part);
        }
        if (!removed) return null;
        return base + (kept.length() > 0 ? "?" + kept : "") + fragment;
    }
}
