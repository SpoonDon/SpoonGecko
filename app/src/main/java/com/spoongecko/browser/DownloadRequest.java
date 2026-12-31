package com.spoongecko.browser;

import org.mozilla.geckoview.WebExtension;
import org.mozilla.geckoview.WebRequest;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Everything needed to start one download.
 *
 * Two sources:
 *   - stream mode ({@code stream != null}): the page's own response, already
 *     open and authenticated by Gecko. Works for POST results, blob: files and
 *     anything behind a login. It can only be read once, so it can't be retried.
 *   - address mode ({@code stream == null}): the file is fetched from
 *     {@code url} through Gecko's network stack (same cookies as the browser)
 *     or, for data: URIs, decoded locally. Can be retried.
 */
final class DownloadRequest {

    final String url;
    final String referrer;            // may be null
    final String mimeHint;            // may be null
    final String dispositionHint;     // Content-Disposition header, may be null
    final String suggestedFileName;   // may be null; preferred over URL/disposition when supplied by extension
    final String method;              // may be null; defaults to GET
    final Map<String, String> headers; // may be empty/null
    final ByteBuffer body;            // may be null
    final boolean allowHttpErrors;
    final long length;                // bytes, or -1 if unknown
    final InputStream stream;         // null in address mode
    final Runnable onStreamDone;      // may be null; runs on the UI thread when the stream is no longer needed
    final boolean isPrivate;

    DownloadRequest(String url, String referrer, String mimeHint, String dispositionHint,
                    long length, InputStream stream, Runnable onStreamDone) {
        this(url, referrer, mimeHint, dispositionHint, length, stream, onStreamDone, false);
    }

    DownloadRequest(String url, String referrer, String mimeHint, String dispositionHint,
                    long length, InputStream stream, Runnable onStreamDone, boolean isPrivate) {
        this(url, referrer, mimeHint, dispositionHint, null, null, null, null, false,
                length, stream, onStreamDone, isPrivate);
    }

    DownloadRequest(String url, String referrer, String mimeHint, String dispositionHint,
                    String suggestedFileName, String method, Map<String, String> headers,
                    ByteBuffer body, boolean allowHttpErrors, long length,
                    InputStream stream, Runnable onStreamDone) {
        this(url, referrer, mimeHint, dispositionHint, suggestedFileName, method, headers,
                body, allowHttpErrors, length, stream, onStreamDone, false);
    }

    DownloadRequest(String url, String referrer, String mimeHint, String dispositionHint,
                    String suggestedFileName, String method, Map<String, String> headers,
                    ByteBuffer body, boolean allowHttpErrors, long length,
                    InputStream stream, Runnable onStreamDone, boolean isPrivate) {
        this.url = url == null ? "" : url;
        this.referrer = referrer;
        this.mimeHint = mimeHint;
        this.dispositionHint = dispositionHint;
        this.suggestedFileName = (suggestedFileName != null && !suggestedFileName.trim().isEmpty())
                ? suggestedFileName.trim() : null;
        this.method = (method != null && !method.trim().isEmpty()) ? method.trim() : null;
        this.headers = headers == null || headers.isEmpty()
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(headers));
        this.body = body;
        this.allowHttpErrors = allowHttpErrors;
        this.length = length;
        this.stream = stream;
        this.onStreamDone = onStreamDone;
        this.isPrivate = isPrivate;
    }

    static DownloadRequest forUrl(String url, String referrer) {
        return forUrl(url, referrer, false);
    }

    static DownloadRequest forUrl(String url, String referrer, boolean isPrivate) {
        return new DownloadRequest(url, referrer, null, null, -1, null, null, isPrivate);
    }

    static DownloadRequest forWebExtension(WebExtension.DownloadRequest extRequest) {
        return forWebExtension(extRequest, false);
    }

    static DownloadRequest forWebExtension(WebExtension.DownloadRequest extRequest, boolean isPrivate) {
        final WebRequest wr = extRequest != null ? extRequest.request : null;
        final String uri = wr != null ? wr.uri : "";
        final String referrer = wr != null ? wr.referrer : null;
        final String method = wr != null ? wr.method : null;
        final Map<String, String> headers = wr != null ? wr.headers : null;
        final ByteBuffer body = wr != null ? wr.body : null;
        final String filename = extRequest != null ? extRequest.filename : null;
        final boolean allowHttpErrors = extRequest != null && extRequest.allowHttpErrors;
        return new DownloadRequest(uri, referrer, null, null, filename, method, headers,
                body, allowHttpErrors, -1L, null, null, isPrivate);
    }

    /** Returns a replayable copy for retries (no one-shot stream/callback; duplicates body buffer). */
    DownloadRequest copyForRetry() {
        final ByteBuffer bodyCopy = body != null ? body.duplicate() : null;
        return new DownloadRequest(url, referrer, mimeHint, dispositionHint, suggestedFileName,
                method, headers, bodyCopy, allowHttpErrors, length, null, null, isPrivate);
    }
}
