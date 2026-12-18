package com.spoongecko.browser;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Which navigations should download a file instead of opening it.
 *
 * GeckoView only hands the app a download when the SERVER marks the response
 * as an attachment or the type is one it can't show (such as archives,
 * installers, disk images, or Office/e-book files). A direct link to
 * "song.mp3", "notes.txt", or "movie.mp4" is neither: Gecko happily opens it in
 * its text viewer or media player. Only those previewable media and text
 * extensions are intercepted here (and still verified via response headers so
 * HTML landing pages like datanodes.to/.../file.zip or .../movie.mp4 open
 * normally in the tab instead of saving an HTML file).
 *
 * The rule is intentionally narrow, to leave everything that already works
 * alone:
 *   - only navigations started by a PAGE (a tapped link, a script). Anything
 *     the user typed, picked from history or opened explicitly stays as it is,
 *     so a file can still be viewed on purpose;
 *   - only http(s) URLs whose last path segment ends in a previewable media or
 *     text file extension;
 *   - archives, installers, Office/e-book documents, PDFs, and images are NOT
 *     in the list: non-previewable files already trigger Gecko's download
 *     delegate with the real server headers/cookies, while landing pages whose
 *     URLs happen to end in ".zip" or ".apk" load normally in the browser.
 */
final class DownloadPolicy {

    private DownloadPolicy() {}

    private static final Set<String> FILE_EXTENSIONS = new HashSet<>(Arrays.asList(
            // audio supported inline by Gecko
            "mp3", "m4a", "m4b", "aac", "ogg", "oga", "opus", "wav", "flac",
            // video supported inline by Gecko
            "mp4", "m4v", "webm", "ogv", "mov",
            // text-based files that otherwise open in the text viewer
            "txt", "csv", "tsv", "log", "md", "json", "xml", "yaml", "yml", "ini", "cfg", "conf",
            "srt", "vtt", "sql", "tex", "bib", "ics", "vcf"));

    /** Whether this navigation should be checked for auto-download. */
    static boolean shouldInterceptNavigation(android.content.Context context, String url, boolean initiatedByPage) {
        return BrowserSettings.isAutoDownloadLinks(context) && initiatedByPage && isDownloadLinkUrl(url);
    }

    /** True when response headers indicate an HTML webpage rather than a downloadable file. */
    static boolean isHtmlPageResponse(String contentType, String contentDisposition) {
        if (contentDisposition != null
                && contentDisposition.toLowerCase(Locale.ROOT).contains("attachment")) {
            return false;
        }
        final String mime = DownloadNames.normalizeMime(contentType);
        return mime == null || "text/html".equals(mime) || "application/xhtml+xml".equals(mime);
    }

    /** http(s) URL whose last path segment ends in a file extension from the list above. */
    static boolean isDownloadLinkUrl(String url) {
        if (url == null) return false;
        final String lower = url.toLowerCase(Locale.ROOT);
        if (!(lower.startsWith("http://") || lower.startsWith("https://"))) return false;
        int cut = url.length();
        final int q = url.indexOf('?');
        final int h = url.indexOf('#');
        if (q >= 0) cut = Math.min(cut, q);
        if (h >= 0) cut = Math.min(cut, h);
        final String base = url.substring(0, cut);
        final int slash = base.indexOf('/', base.indexOf("://") + 3);
        if (slash < 0) return false;                               // bare host: a page
        String seg = base.substring(base.lastIndexOf('/') + 1);
        final int semi = seg.indexOf(';');
        if (semi >= 0) seg = seg.substring(0, semi);               // ;jsessionid=...
        final String ext = DownloadNames.extensionOf(
                new String(DownloadNames.percentDecodeBytes(seg), java.nio.charset.StandardCharsets.UTF_8));
        return !ext.isEmpty() && FILE_EXTENSIONS.contains(ext);
    }
}
