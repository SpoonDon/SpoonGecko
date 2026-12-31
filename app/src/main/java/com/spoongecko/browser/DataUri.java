package com.spoongecko.browser;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Decoder for data: URIs ("data:image/png;base64,....").
 *
 * Needed because such an address can't be fetched over the network: a page
 * that shows an inline image or generates a file client-side hands the browser
 * the bytes inside the URL itself.
 */
final class DataUri {

    static final int MAX_DECODED_BYTES = 16 * 1024 * 1024;
    static final int MAX_URI_CHARS = 24 * 1024 * 1024;

    private DataUri() {}

    static final class Parsed {
        final String mime;
        final byte[] data;

        Parsed(String mime, byte[] data) {
            this.mime = mime;
            this.data = data;
        }
    }

    static boolean isDataUri(String uri) {
        return uri != null && uri.regionMatches(true, 0, "data:", 0, 5);
    }

    /** @return the media type and the bytes, or null if this is not a well-formed data: URI. */
    static Parsed parse(String uri) {
        if (!isDataUri(uri) || uri.length() > MAX_URI_CHARS) return null;
        final int comma = uri.indexOf(',');
        if (comma < 0) return null;
        final String meta = uri.substring(5, comma);
        final String payload = uri.substring(comma + 1);

        boolean base64 = false;
        String mime = null;
        final String[] parts = meta.split(";", -1);
        for (int i = 0; i < parts.length; i++) {
            final String p = parts[i].trim();
            if (i == 0) {
                if (!p.isEmpty()) {
                    if (!isValidMimeType(p)) return null;
                    mime = p.toLowerCase(Locale.ROOT);
                }
            } else if (p.equalsIgnoreCase("base64")) {
                base64 = true;
            }
        }
        if (mime == null) mime = "text/plain";

        try {
            final byte[] data;
            if (base64) {
                // Percent-escapes can appear inside (e.g. %3D for '='); undo them only when present.
                // Whitespace is allowed inside; anything else outside the alphabet is an error.
                final String source = payload.indexOf('%') >= 0
                        ? new String(DownloadNames.percentDecodeBytes(payload), StandardCharsets.ISO_8859_1)
                        : payload;
                final String clean = stripWhitespace(source);
                if (clean.length() > 4 && ((long) (clean.length() / 4) * 3L) > (MAX_DECODED_BYTES + 3L)) {
                    return null;
                }
                data = java.util.Base64.getDecoder().decode(clean);
            } else {
                data = DownloadNames.percentDecodeBytes(payload);
            }
            if (data.length > MAX_DECODED_BYTES) return null;
            return new Parsed(mime, data);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String stripWhitespace(String s) {
        final StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            final char c = s.charAt(i);
            if (c != ' ' && c != '\t' && c != '\r' && c != '\n' && c != '\f') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static boolean isValidMimeType(String mime) {
        final int slash = mime.indexOf('/');
        if (slash <= 0 || slash >= mime.length() - 1) return false;
        if (mime.indexOf('/', slash + 1) >= 0) return false;
        for (int i = 0; i < mime.length(); i++) {
            if (i == slash) continue;
            if (!isTokenChar(mime.charAt(i))) return false;
        }
        return true;
    }

    private static boolean isTokenChar(char c) {
        if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) {
            return true;
        }
        switch (c) {
            case '!': case '#': case '$': case '%': case '&':
            case '\'': case '*': case '+': case '-': case '.':
            case '^': case '_': case '`': case '|': case '~':
                return true;
            default:
                return false;
        }
    }
}
