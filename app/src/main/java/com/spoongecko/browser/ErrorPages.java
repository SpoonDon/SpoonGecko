package com.spoongecko.browser;

import android.util.Base64;

import org.mozilla.geckoview.WebRequestError;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

/**
 * Builds the page GeckoView shows when a load fails.
 *
 * GeckoSession.NavigationDelegate.onLoadError() must return a URI to display;
 * returning null "halts the load entirely", i.e. the user used to get a blank
 * page for every failure — including a router with a self-signed certificate.
 * The page returned here is a data: URI, which GeckoView treats as a trusted
 * error page and exposes document.addCertException() to (see the contract in
 * the onLoadError Javadoc). Local devices offer a direct override with an option
 * to remember it; public non-HSTS certificate errors tuck a temporary session-only
 * override behind a collapsed Advanced section, and HSTS errors are never bypassable.
 */
final class ErrorPages {

    private ErrorPages() {}

    static final String TITLE_CERT = "Connection isn\u2019t private";
    static final String TITLE_SSL = "Secure connection failed";
    static final String TITLE_LOCAL_BLOCKED = "Local network access is off";
    static final String TITLE_UNREACHABLE = "Can\u2019t reach this page";
    static final String TITLE_HTTPS_ONLY = "Secure connection isn\u2019t available";
    static final String TITLE_GENERIC = "Can\u2019t open this page";

    /** Titles of our own error pages (used to keep them out of the history). */
    private static final Set<String> TITLES = new HashSet<>(Arrays.asList(
            TITLE_CERT, TITLE_SSL, TITLE_LOCAL_BLOCKED, TITLE_UNREACHABLE,
            TITLE_HTTPS_ONLY, TITLE_GENERIC));

    static final String DATA_PREFIX = "data:text/html;charset=utf-8;base64,";
    static final String HTTPS_BYPASS_SCHEME = ErrorPageHtml.HTTPS_BYPASS_SCHEME;
    static final String HTTPS_BYPASS_PREFIX = ErrorPageHtml.HTTPS_BYPASS_PREFIX;
    private static final int MAX_ISSUED_URIS = 64;
    private static final SecureRandom NONCE_RNG = new SecureRandom();
    private static final Map<String, Boolean> ISSUED_URI_DIGESTS =
            new LinkedHashMap<String, Boolean>(MAX_ISSUED_URIS, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > MAX_ISSUED_URIS;
                }
            };

    /**
     * ERROR_LOCAL_NETWORK_ACCESS_DENIED only exists in newer GeckoView builds.
     * Read it reflectively so this compiles — and degrades gracefully — on a
     * build that doesn't have it yet.
     */
    private static final int LNP_CODE = lookupLocalNetworkDeniedCode();

    private static int lookupLocalNetworkDeniedCode() {
        try {
            return WebRequestError.class.getField("ERROR_LOCAL_NETWORK_ACCESS_DENIED").getInt(null);
        } catch (Throwable t) {
            return Integer.MIN_VALUE;
        }
    }

    static boolean isErrorTitle(String title) {
        return title != null && TITLES.contains(title);
    }

    static boolean isErrorPageUri(String uri) {
        if (uri == null || !uri.startsWith(DATA_PREFIX)) return false;
        final String digest = sha256Hex(uri);
        if (digest == null) return false;
        synchronized (ISSUED_URI_DIGESTS) {
            return ISSUED_URI_DIGESTS.containsKey(digest);
        }
    }

    /**
     * True when this failure is Android's Local Network Protection refusing
     * the connection because the app lacks the permission. permissionMissing
     * must be (Android 17+ && permission not granted): with the permission
     * granted a failure is just a failure and must never trigger a prompt.
     */
    static boolean isLocalNetworkBlocked(boolean permissionMissing, String uri, WebRequestError e) {
        if (!permissionMissing || e == null) return false;
        if (LNP_CODE != Integer.MIN_VALUE && e.code == LNP_CODE) return true;
        // Builds without the dedicated code report a plain network error; towards an
        // address Android gates behind the permission that is almost certainly this.
        return e.category == WebRequestError.ERROR_CATEGORY_NETWORK
                && LocalAddress.needsLocalNetworkPermission(LocalAddress.hostOf(uri));
    }

    static String generateHttpsBypassToken() {
        final byte[] token = new byte[16];
        NONCE_RNG.nextBytes(token);
        return toHex(token);
    }

    /** The data: URI to hand back from onLoadError(). */
    static String build(String uri, WebRequestError e, boolean localNetworkBlocked) {
        return build(uri, e, localNetworkBlocked, null, null);
    }

    static String build(String uri, WebRequestError e, boolean localNetworkBlocked,
                        String httpFallbackUrl) {
        return build(uri, e, localNetworkBlocked, httpFallbackUrl, null);
    }

    static String build(String uri, WebRequestError e, boolean localNetworkBlocked,
                        String httpFallbackUrl, String httpsBypassToken) {
        final byte[] nonce = new byte[16];
        NONCE_RNG.nextBytes(nonce);
        final String html = ErrorPageHtml.render(
                model(uri, e, localNetworkBlocked, httpFallbackUrl, httpsBypassToken))
                + "\n<!-- sg-err:" + toHex(nonce) + " -->";
        return dataUri(html);
    }

    static String buildHttpsOnly(String httpUrl) {
        return buildHttpsOnly(httpUrl, null, null);
    }

    static String buildHttpsOnly(String httpUrl, String retryHttpsUrl) {
        return buildHttpsOnly(httpUrl, retryHttpsUrl, null);
    }

    static String buildHttpsOnly(String httpUrl, String retryHttpsUrl, String httpsBypassToken) {
        final byte[] nonce = new byte[16];
        NONCE_RNG.nextBytes(nonce);
        final String html = ErrorPageHtml.render(httpsOnlyModel(httpUrl, retryHttpsUrl, null, httpsBypassToken))
                + "\n<!-- sg-err:" + toHex(nonce) + " -->";
        return dataUri(html);
    }

    static String dataUri(String html) {
        final String uri = DATA_PREFIX
                + Base64.encodeToString(html.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        final String digest = sha256Hex(uri);
        if (digest != null) {
            synchronized (ISSUED_URI_DIGESTS) {
                ISSUED_URI_DIGESTS.put(digest, Boolean.TRUE);
            }
        }
        return uri;
    }

    private static String sha256Hex(String value) {
        try {
            final byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return toHex(hash);
        } catch (Exception e) {
            return null;
        }
    }

    private static String toHex(byte[] bytes) {
        final StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // What to say
    // ------------------------------------------------------------------

    static ErrorPageHtml.Model model(String uri, WebRequestError e, boolean localNetworkBlocked) {
        return model(uri, e, localNetworkBlocked, null, null);
    }

    static ErrorPageHtml.Model model(String uri, WebRequestError e, boolean localNetworkBlocked,
                                     String httpFallbackUrl) {
        return model(uri, e, localNetworkBlocked, httpFallbackUrl, null);
    }

    static ErrorPageHtml.Model model(String uri, WebRequestError e, boolean localNetworkBlocked,
                                     String httpFallbackUrl, String httpsBypassToken) {
        if (!localNetworkBlocked
                && ((e != null && e.code == WebRequestError.ERROR_HTTPS_ONLY)
                    || (httpFallbackUrl != null && !httpFallbackUrl.isEmpty()))) {
            final String targetHttp = (httpFallbackUrl != null && !httpFallbackUrl.isEmpty())
                    ? httpFallbackUrl
                    : HttpsOnlyController.toHttp(uri == null ? "" : uri);
            return httpsOnlyModel(targetHttp, uri, e, httpsBypassToken);
        }
        final ErrorPageHtml.Model m = new ErrorPageHtml.Model();
        final String url = uri == null ? "" : uri;
        m.failedUrl = url.length() > 500 ? url.substring(0, 500) + "\u2026" : url;
        m.retryUrl = retryableHttpUrl(url);

        final String host = LocalAddress.hostOf(url);
        final String shownHost = host == null || host.isEmpty() ? "this address" : host;
        final boolean eligible = LocalAddress.isOverrideEligible(host);   // IP literal / local name
        final boolean https = url.regionMatches(true, 0, "https://", 0, 8);
        final int code = e == null ? WebRequestError.ERROR_UNKNOWN : e.code;
        final int category = e == null ? WebRequestError.ERROR_CATEGORY_UNKNOWN : e.category;
        final String alt = eligible ? LocalAddress.alternateScheme(url) : null;
        final String altLabel = alt == null ? null
                : (https ? "Try the unencrypted http:// address" : "Try the secure https:// address");

        if (localNetworkBlocked) {
            m.visual = ErrorPageHtml.VisualKind.LOCAL_NETWORK;
            m.title = TITLE_LOCAL_BLOCKED;
            m.lead = "Android is blocking SpoonGecko from reaching devices on your local network, "
                    + "such as your router.";
            m.paragraphs.add("Turn on \u201cNearby devices\u201d for SpoonGecko in Settings \u203a Apps "
                    + "\u203a SpoonGecko \u203a Permissions, then try again.");
        } else if (code == WebRequestError.ERROR_BAD_HSTS_CERT) {
            m.visual = ErrorPageHtml.VisualKind.HSTS_ERROR;
            m.title = TITLE_CERT;
            m.lead = "SpoonGecko couldn\u2019t verify the security certificate of " + shownHost + ".";
            m.paragraphs.add(shownHost + " uses HTTP Strict Transport Security (HSTS), which tells browsers "
                    + "to refuse any unverified connection. For your protection against impersonation and "
                    + "interception, browsers cannot bypass this warning.");
            m.infoTitle = "Ways this might be resolved";
            m.infoItems.add("Check your device date and time: enable automatic date & time in Android settings, then try again.");
            m.infoItems.add("Switch networks: public Wi\u2011Fi, captive portals, or ISP filters can intercept HTTPS. Try mobile data or another network.");
            m.infoItems.add("Pause VPN, proxy, or security apps: some tools filter HTTPS traffic using untrusted certificates.");
            m.infoItems.add("Wait for the site owner: if the same error appears on other devices and networks, the site\u2019s certificate may be expired or misconfigured.");
            addCertificateDetails(m, e, host);
        } else if (code == WebRequestError.ERROR_SECURITY_BAD_CERT) {
            m.visual = ErrorPageHtml.VisualKind.CERT_ERROR;
            m.title = TITLE_CERT;
            m.lead = "SpoonGecko couldn\u2019t verify that the connection to " + shownHost + " is private.";
            if (eligible) {
                m.paragraphs.add("Routers, modems and other devices on a home network usually use a "
                        + "self-signed certificate, which a browser can\u2019t verify. If this is your own "
                        + "device and you trust the network you\u2019re on, you can continue.");
                m.paragraphs.add("Other people on the same network may be able to read what you send, "
                        + "so don\u2019t enter passwords for other accounts here.");
                m.offerProceed = true;
                m.proceedHost = shownHost;
                m.confirmTitle = "Continue to " + shownHost + "?";
                m.confirmActionLabel = "Open anyway";
                m.confirmRisks.add("Self-signed certificates cannot confirm this device\u2019s identity.");
                m.confirmRisks.add("Other people on the same network may be able to read or alter traffic.");
                m.confirmRisks.add("Do not reuse passwords from other accounts on this page.");
            } else {
                m.paragraphs.add("This can happen if the site didn\u2019t send its full certificate chain "
                        + "(some other browsers fill in missing intermediate certificates automatically), "
                        + "if the certificate is expired or mismatched, or if something on your network "
                        + "is interfering.");
                m.paragraphs.add("Avoid entering passwords, payment details, or sensitive information "
                        + "if you aren\u2019t sure this connection is genuine.");
                m.offerProceed = true;
                m.proceedInAdvanced = true;
                m.proceedAllowRemember = false;
                m.proceedHost = shownHost;
                m.confirmTitle = "Continue to " + shownHost + "?";
                m.confirmActionLabel = "Open anyway";
                m.confirmRisks.add("Identity not verified: this site may be impersonated or spoofed.");
                m.confirmRisks.add("Data interception: someone on your network could read or modify what you send.");
                m.confirmRisks.add("Do not enter passwords, banking details, OTPs, or other sensitive information.");
                m.confirmRisks.add("This exception is temporary and lasts for the current session only.");
            }
            addCertificateDetails(m, e, host);
        } else if (code == WebRequestError.ERROR_SECURITY_SSL) {
            m.visual = ErrorPageHtml.VisualKind.SSL_ERROR;
            m.title = TITLE_SSL;
            m.lead = "A secure connection to " + shownHost + " couldn\u2019t be set up.";
            m.paragraphs.add(eligible
                    ? "Many routers only support unencrypted http://, or use security settings that are too "
                      + "old for a modern browser."
                    : "The site may be misconfigured, or something on the network is interfering.");
            if (https) { m.altUrl = alt; m.altLabel = altLabel; }
        } else if (category == WebRequestError.ERROR_CATEGORY_NETWORK) {
            m.title = TITLE_UNREACHABLE;
            final boolean mayBeWrongScheme = code == WebRequestError.ERROR_CONNECTION_REFUSED
                    || code == WebRequestError.ERROR_NET_RESET
                    || code == WebRequestError.ERROR_NET_INTERRUPT;
            if (code == WebRequestError.ERROR_UNKNOWN_HOST) {
                m.visual = ErrorPageHtml.VisualKind.DNS_NOT_FOUND;
                m.lead = "SpoonGecko couldn\u2019t find " + shownHost + ".";
                if (!eligible) {
                    m.paragraphs.add("Check the spelling of the address, or try again after switching Wi\u2011Fi, mobile data, or DNS settings.");
                }
            } else if (code == WebRequestError.ERROR_OFFLINE) {
                m.visual = ErrorPageHtml.VisualKind.OFFLINE;
                m.lead = "This device isn\u2019t connected to a network.";
                m.paragraphs.add("Turn on Wi\u2011Fi or mobile data, or check if airplane mode is enabled, then try again.");
            } else if (code == WebRequestError.ERROR_CONNECTION_REFUSED) {
                m.visual = ErrorPageHtml.VisualKind.CONNECTION_REFUSED;
                m.lead = shownHost + " refused the connection.";
                if (!eligible) {
                    m.paragraphs.add("The server may be offline, restarting, or blocking incoming connections right now.");
                }
            } else if (code == WebRequestError.ERROR_NET_TIMEOUT) {
                m.visual = ErrorPageHtml.VisualKind.TIMEOUT;
                m.lead = shownHost + " took too long to respond.";
                if (!eligible) {
                    m.paragraphs.add("The site could be busy, or your connection may be slow or unstable. Wait a moment and try again.");
                }
            } else if (code == WebRequestError.ERROR_PORT_BLOCKED) {
                m.visual = ErrorPageHtml.VisualKind.PORT_BLOCKED;
                m.lead = "SpoonGecko doesn\u2019t allow connections to this port.";
                m.paragraphs.add("This port is restricted for security because it is normally used for non-web services.");
            } else if (mayBeWrongScheme) {
                m.visual = ErrorPageHtml.VisualKind.CONNECTION_RESET;
                m.lead = "The connection to " + shownHost + " was interrupted.";
                if (!eligible) {
                    m.paragraphs.add("Your network may have switched, or the server closed the connection unexpectedly.");
                }
            } else {
                m.visual = ErrorPageHtml.VisualKind.CONNECTION_RESET;
                m.lead = "Something went wrong while connecting to " + shownHost + ".";
            }
            if (eligible) {
                m.paragraphs.add("Check that you\u2019re connected to the same Wi\u2011Fi network as the device "
                        + "and that the address is correct.");
                if (mayBeWrongScheme) { m.altUrl = alt; m.altLabel = altLabel; }
            }
        } else {
            m.visual = ErrorPageHtml.VisualKind.GENERIC;
            m.title = TITLE_GENERIC;
            m.lead = "SpoonGecko couldn\u2019t open this page.";
            m.paragraphs.add("The site returned an unexpected response or encountered an error while loading.");
        }

        m.details.add("Error: category " + category + ", code " + code);
        return m;
    }

    private static ErrorPageHtml.Model httpsOnlyModel(String httpUrl, String retryHttpsUrl,
                                                      WebRequestError e, String httpsBypassToken) {
        final ErrorPageHtml.Model m = new ErrorPageHtml.Model();
        m.visual = ErrorPageHtml.VisualKind.HTTPS_ONLY;
        final String safeUrl = httpUrl == null ? "" : httpUrl;
        final String host = LocalAddress.hostOf(safeUrl);
        final String shownHost = host == null || host.isEmpty() ? "this site" : host;
        m.title = TITLE_HTTPS_ONLY;
        m.failedUrl = safeUrl.length() > 500 ? safeUrl.substring(0, 500) + "\u2026" : safeUrl;
        m.lead = shownHost + " doesn\u2019t support an encrypted HTTPS connection, or the HTTPS upgrade failed.";
        m.paragraphs.add("HTTPS-Only mode is turned on. If you continue without encryption, others on the network could see or modify information you send or receive.");
        if (!safeUrl.isEmpty()) {
            m.altUrl = safeUrl;
            if (httpsBypassToken != null && !httpsBypassToken.isEmpty()) {
                final String candidate = HTTPS_BYPASS_PREFIX + httpsBypassToken;
                if (ErrorPageHtml.isSafeHttpsBypassUrl(candidate)) {
                    m.altBypassUrl = candidate;
                }
            }
            m.altLabel = "Continue to HTTP site (unencrypted)";
            m.confirmAlt = true;
            m.confirmTitle = "Open unencrypted HTTP site?";
            m.confirmActionLabel = "Open anyway";
            m.confirmRisks.add("No encryption: anyone on your network can see pages you visit and data you send.");
            m.confirmRisks.add("Tampering risk: attackers or proxies could inject ads, redirects, or malware.");
            m.confirmRisks.add("Do not enter passwords, payment details, or personal information.");
            m.confirmRisks.add("HTTP access will be allowed for " + shownHost + " for this session only.");
        }
        final String retryCandidate = (retryHttpsUrl != null && !retryHttpsUrl.isEmpty())
                ? retryHttpsUrl
                : HttpsOnlyController.toHttps(safeUrl);
        m.retryUrl = retryableHttpUrl(retryCandidate);
        if (e != null) {
            m.details.add("Error: category " + e.category + ", code " + e.code);
        }
        return m;
    }

    private static String retryableHttpUrl(String url) {
        if (url == null) return null;
        if (url.regionMatches(true, 0, "http://", 0, 7)
                || url.regionMatches(true, 0, "https://", 0, 8)) {
            return url;
        }
        return null;
    }

    // ------------------------------------------------------------------
    // Certificate facts (what the server presented — not a verdict)
    // ------------------------------------------------------------------

    private static void addCertificateDetails(ErrorPageHtml.Model m, WebRequestError e, String host) {
        if (e == null || e.certificate == null) return;
        m.details.addAll(describeCertificate(e.certificate, host));
    }

    static List<String> describeCertificate(X509Certificate c, String host) {
        final List<String> out = new ArrayList<>();
        try {
            final String subject = c.getSubjectX500Principal().getName();
            final String issuer = c.getIssuerX500Principal().getName();
            out.add("Issued to: " + subject);
            out.add("Issued by: " + issuer + (subject.equals(issuer) ? "  (self-signed)" : ""));
        } catch (Exception ignored) { /* skip line */ }
        try {
            final SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT);
            f.setTimeZone(TimeZone.getTimeZone("UTC"));
            final Date now = new Date();
            String status = "";
            if (now.after(c.getNotAfter())) status = "  (expired)";
            else if (now.before(c.getNotBefore())) status = "  (not valid yet)";
            out.add("Valid: " + f.format(c.getNotBefore()) + " to " + f.format(c.getNotAfter()) + " UTC" + status);
        } catch (Exception ignored) { /* skip line */ }
        try {
            final Collection<List<?>> sans = c.getSubjectAlternativeNames();
            if (sans != null && !sans.isEmpty()) {
                final StringBuilder names = new StringBuilder();
                boolean listed = false;
                final byte[] hostIp = LocalAddress.ipBytes(host);
                for (List<?> san : sans) {
                    if (san == null || san.size() < 2 || !(san.get(0) instanceof Integer)) continue;
                    final int type = (Integer) san.get(0);
                    final String v = String.valueOf(san.get(1));
                    if (type != 2 && type != 7) continue;               // DNS name / IP address
                    if (names.length() > 0) names.append(", ");
                    names.append(type == 2 ? "DNS:" : "IP:").append(v);
                    if (host != null) {
                        if (type == 2 && v.equalsIgnoreCase(host)) listed = true;
                        if (type == 7 && hostIp != null && Arrays.equals(hostIp, LocalAddress.ipBytes(v.toLowerCase(Locale.ROOT)))) listed = true;
                    }
                }
                if (names.length() > 0) {
                    out.add("Names: " + names);
                    if (host != null && !listed) out.add("This certificate doesn\u2019t list " + host);
                }
            }
        } catch (Exception ignored) { /* skip line */ }
        try {
            final byte[] d = MessageDigest.getInstance("SHA-256").digest(c.getEncoded());
            final StringBuilder fp = new StringBuilder();
            for (int i = 0; i < d.length; i++) {
                if (i > 0) fp.append(':');
                fp.append(String.format(Locale.ROOT, "%02X", d[i] & 0xff));
            }
            out.add("SHA-256: " + fp);
        } catch (Exception ignored) { /* skip line */ }
        return out;
    }
}
