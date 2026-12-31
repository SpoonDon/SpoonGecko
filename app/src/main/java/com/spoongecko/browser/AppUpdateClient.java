package com.spoongecko.browser;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Lightweight GitHub Releases API client for SpoonDon/SpoonGecko.
 * Fetches the latest published release metadata without requiring GeckoRuntime.
 */
final class AppUpdateClient {

    static final String GITHUB_OWNER = "SpoonDon";
    static final String GITHUB_REPO = "SpoonGecko";
    static final String GITHUB_LATEST_RELEASE_URL =
            "https://api.github.com/repos/" + GITHUB_OWNER + "/" + GITHUB_REPO + "/releases/latest";
    static final String GITHUB_RELEASES_PAGE_URL =
            "https://github.com/" + GITHUB_OWNER + "/" + GITHUB_REPO + "/releases";

    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 15_000;
    private static final int MAX_RESPONSE_BYTES = 1024 * 1024;

    static final class ReleaseInfo {
        final String tagName;
        final String versionName;
        final String releaseName;
        final String body;
        final String htmlUrl;
        final String publishedAt;
        final String apkDownloadUrl;
        final String apkFileName;
        final long apkSizeBytes;

        ReleaseInfo(String tagName, String versionName, String releaseName, String body,
                    String htmlUrl, String publishedAt, String apkDownloadUrl,
                    String apkFileName, long apkSizeBytes) {
            this.tagName = tagName;
            this.versionName = versionName;
            this.releaseName = releaseName;
            this.body = body;
            this.htmlUrl = htmlUrl;
            this.publishedAt = publishedAt;
            this.apkDownloadUrl = apkDownloadUrl;
            this.apkFileName = apkFileName;
            this.apkSizeBytes = apkSizeBytes;
        }

        String toJsonString() {
            try {
                final JSONObject o = new JSONObject();
                o.put("tagName", tagName);
                o.put("versionName", versionName);
                o.put("releaseName", releaseName);
                o.put("body", body);
                o.put("htmlUrl", htmlUrl);
                o.put("publishedAt", publishedAt);
                if (apkDownloadUrl != null) o.put("apkDownloadUrl", apkDownloadUrl);
                if (apkFileName != null) o.put("apkFileName", apkFileName);
                o.put("apkSizeBytes", apkSizeBytes);
                return o.toString();
            } catch (JSONException e) {
                return null;
            }
        }

        static ReleaseInfo fromJsonString(String json) {
            if (json == null || json.trim().isEmpty()) return null;
            try {
                final JSONObject o = new JSONObject(json);
                final String tagName = o.optString("tagName", "").trim();
                final String versionName = o.optString("versionName", "").trim();
                if (tagName.isEmpty() || versionName.isEmpty()) return null;
                final String rawHtmlUrl = o.optString("htmlUrl", "").trim();
                final String htmlUrl = isTrustedGitHubReleasePageUrl(rawHtmlUrl)
                        ? rawHtmlUrl : GITHUB_RELEASES_PAGE_URL;
                final String rawApkUrl = o.optString("apkDownloadUrl", "").trim();
                final String apkUrl = isTrustedGitHubAssetUrl(rawApkUrl) ? rawApkUrl : null;
                final String apkName = o.optString("apkFileName", "").trim();
                return new ReleaseInfo(
                        tagName,
                        versionName,
                        o.optString("releaseName", tagName),
                        o.optString("body", ""),
                        htmlUrl,
                        o.optString("publishedAt", ""),
                        apkUrl,
                        apkName.isEmpty() ? null : apkName,
                        o.optLong("apkSizeBytes", -1L));
            } catch (JSONException e) {
                return null;
            }
        }
    }

    static final class FetchResult {
        enum Status { OK, NOT_MODIFIED, NO_RELEASES, RATE_LIMITED, ERROR }

        final Status status;
        final ReleaseInfo release;
        final String etag;
        final String errorMessage;

        private FetchResult(Status status, ReleaseInfo release, String etag, String errorMessage) {
            this.status = status;
            this.release = release;
            this.etag = etag;
            this.errorMessage = errorMessage;
        }

        static FetchResult ok(ReleaseInfo release, String etag) {
            return new FetchResult(Status.OK, release, etag, null);
        }

        static FetchResult notModified(String etag) {
            return new FetchResult(Status.NOT_MODIFIED, null, etag, null);
        }

        static FetchResult noReleases() {
            return new FetchResult(Status.NO_RELEASES, null, null, null);
        }

        static FetchResult rateLimited() {
            return new FetchResult(Status.RATE_LIMITED, null, null,
                    "GitHub API rate limit reached. Try again later.");
        }

        static FetchResult error(String message) {
            return new FetchResult(Status.ERROR, null, null, message);
        }
    }

    interface ApkProgressListener {
        void onProgress(long bytesDownloaded, long totalBytes, long speedBytesPerSec);
    }

    static final class ApkDownloadResult {
        final boolean success;
        final boolean cancelled;
        final String errorMessage;

        private ApkDownloadResult(boolean success, boolean cancelled, String errorMessage) {
            this.success = success;
            this.cancelled = cancelled;
            this.errorMessage = errorMessage;
        }

        static ApkDownloadResult ok() {
            return new ApkDownloadResult(true, false, null);
        }

        static ApkDownloadResult cancelled() {
            return new ApkDownloadResult(false, true, null);
        }

        static ApkDownloadResult error(String message) {
            return new ApkDownloadResult(false, false, message);
        }
    }

    private static final int APK_READ_TIMEOUT_MS = 30_000;
    private static final int MAX_REDIRECTS = 8;

    private AppUpdateClient() {}

    static FetchResult fetchLatestRelease(String installedVersion, String ifNoneMatchEtag,
                                            String[] deviceAbis) {
        final String cleanVer = sanitizeHeaderValue(installedVersion);
        final String uaVer = cleanVer.isEmpty() ? "0.0.1" : cleanVer;
        final String trimmedEtag = sanitizeHeaderValue(ifNoneMatchEtag);
        HttpURLConnection conn = null;
        try {
            URL currentUrl = new URL(GITHUB_LATEST_RELEASE_URL);
            int redirects = 0;
            int code;
            while (true) {
                if (!isTrustedGitHubApiUrl(currentUrl.toString())) {
                    return FetchResult.error("Untrusted release update URL rejected");
                }
                conn = (HttpURLConnection) currentUrl.openConnection();
                conn.setRequestMethod("GET");
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setUseCaches(false);
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
                conn.setRequestProperty("User-Agent", "SpoonGecko/" + uaVer + " (Android)");
                if (!trimmedEtag.isEmpty()) {
                    conn.setRequestProperty("If-None-Match", trimmedEtag);
                }

                code = conn.getResponseCode();
                if (code == HttpURLConnection.HTTP_MOVED_PERM
                        || code == HttpURLConnection.HTTP_MOVED_TEMP
                        || code == HttpURLConnection.HTTP_SEE_OTHER
                        || code == 307 || code == 308) {
                    final String location = conn.getHeaderField("Location");
                    conn.disconnect();
                    conn = null;
                    if (location == null || location.trim().isEmpty() || redirects >= 5) {
                        return FetchResult.error("Invalid release redirect");
                    }
                    final URL nextUrl = new URL(currentUrl, location.trim());
                    if (!isTrustedGitHubApiUrl(nextUrl.toString())) {
                        return FetchResult.error("Untrusted release redirect rejected");
                    }
                    currentUrl = nextUrl;
                    redirects++;
                    continue;
                }
                break;
            }

            final String responseEtag = conn.getHeaderField("ETag");

            if (code == HttpURLConnection.HTTP_NOT_MODIFIED) {
                return FetchResult.notModified(responseEtag != null ? responseEtag : ifNoneMatchEtag);
            }
            if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                return FetchResult.noReleases();
            }
            if (code == 403 || code == 429) {
                final String remaining = conn.getHeaderField("X-RateLimit-Remaining");
                if (code == 429 || "0".equals(remaining)) {
                    return FetchResult.rateLimited();
                }
                return FetchResult.error("GitHub returned HTTP " + code);
            }
            if (code < 200 || code >= 300) {
                return FetchResult.error("GitHub returned HTTP " + code);
            }

            final String body = readFully(conn.getInputStream());
            final ReleaseInfo info = parseReleaseJson(body, deviceAbis);
            if (info == null) {
                return FetchResult.error("Invalid release response from GitHub");
            }
            return FetchResult.ok(info, responseEtag);
        } catch (IOException e) {
            final String msg = e.getMessage();
            return FetchResult.error(msg != null && !msg.trim().isEmpty()
                    ? msg.trim() : "Network error");
        } catch (RuntimeException e) {
            return FetchResult.error("Update check failed");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    static ReleaseInfo parseReleaseJson(String json, String[] deviceAbis) {
        if (json == null || json.trim().isEmpty()) return null;
        try {
            final JSONObject root = new JSONObject(json);
            if (root.optBoolean("draft", false)) return null;

            final String tagName = root.optString("tag_name", "").trim();
            if (tagName.isEmpty()) return null;
            final String versionName = AppVersion.stripLeadingV(tagName);
            if (AppVersion.parse(versionName) == null) return null;

            String releaseName = root.optString("name", "").trim();
            if (releaseName.isEmpty()) releaseName = tagName;

            final String body = root.optString("body", "").trim();
            String htmlUrl = root.optString("html_url", "").trim();
            if (!isTrustedGitHubReleasePageUrl(htmlUrl)) htmlUrl = GITHUB_RELEASES_PAGE_URL;
            final String publishedAt = root.optString("published_at", "").trim();

            String bestApkUrl = null;
            String bestApkName = null;
            long bestApkSize = -1L;
            int bestScore = Integer.MIN_VALUE;

            final JSONArray assets = root.optJSONArray("assets");
            if (assets != null) {
                for (int i = 0; i < assets.length(); i++) {
                    final JSONObject asset = assets.optJSONObject(i);
                    if (asset == null) continue;
                    final String name = asset.optString("name", "").trim();
                    final String dlUrl = asset.optString("browser_download_url", "").trim();
                    if (!name.toLowerCase(Locale.ROOT).endsWith(".apk") || !isTrustedGitHubAssetUrl(dlUrl)) {
                        continue;
                    }
                    final int score = scoreApkAsset(name, deviceAbis);
                    if (score > bestScore) {
                        bestScore = score;
                        bestApkUrl = dlUrl;
                        bestApkName = name;
                        final long sz = asset.optLong("size", -1L);
                        bestApkSize = sz > 0L ? sz : -1L;
                    }
                }
            }

            return new ReleaseInfo(tagName, versionName, releaseName, body, htmlUrl,
                    publishedAt, bestApkUrl, bestApkName, bestApkSize);
        } catch (JSONException e) {
            return null;
        }
    }

    static int scoreApkAsset(String fileName, String[] deviceAbis) {
        final String lower = fileName.toLowerCase(Locale.ROOT);
        int score = 100;
        if (lower.contains("unsigned")) score -= 80;
        if (lower.contains("debug")) score -= 60;

        boolean mentionsKnownAbi = false;
        if (deviceAbis != null) {
            for (int i = 0; i < deviceAbis.length; i++) {
                final String abi = deviceAbis[i] == null ? "" : deviceAbis[i].toLowerCase(Locale.ROOT);
                if (!abi.isEmpty() && matchesAbiToken(lower, abi)) {
                    score += (50 - i * 10);
                    mentionsKnownAbi = true;
                    break;
                }
            }
        }
        if (!mentionsKnownAbi) {
            if (lower.contains("arm64-v8a") || lower.contains("armeabi-v7a")
                    || lower.contains("x86_64") || matchesAbiToken(lower, "x86")) {
                score -= 30;
            } else {
                // Universal / single-ABI release APK such as SpoonGecko-v1.2.3.apk
                score += 20;
            }
        }
        return score;
    }

    static boolean matchesAbiToken(String lowerName, String abi) {
        if (lowerName == null || abi == null || abi.isEmpty()) return false;
        int from = 0;
        while (true) {
            final int idx = lowerName.indexOf(abi, from);
            if (idx < 0) return false;
            final boolean startOk = idx == 0 || !isAsciiAlphaNum(lowerName.charAt(idx - 1));
            final int after = idx + abi.length();
            final boolean endOk = after >= lowerName.length() || !isAsciiAlphaNum(lowerName.charAt(after));
            boolean is64BitSuffix = false;
            if (startOk && endOk && "x86".equals(abi) && after + 3 <= lowerName.length()) {
                final char sep = lowerName.charAt(after);
                if ((sep == '_' || sep == '-')
                        && lowerName.startsWith("64", after + 1)
                        && (after + 3 >= lowerName.length() || !isAsciiAlphaNum(lowerName.charAt(after + 3)))) {
                    is64BitSuffix = true;
                }
            }
            if (startOk && endOk && !is64BitSuffix) {
                return true;
            }
            from = idx + 1;
        }
    }

    private static boolean isAsciiAlphaNum(char c) {
        return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
    }

    static boolean isHttpsUrl(String url) {
        return parseHttpsHost(url) != null;
    }

    private static final String REPO_PATH_PREFIX =
            "/" + GITHUB_OWNER.toLowerCase(Locale.ROOT) + "/" + GITHUB_REPO.toLowerCase(Locale.ROOT);
    private static final String API_REPO_PATH_PREFIX = "/repos" + REPO_PATH_PREFIX + "/";

    static boolean isTrustedGitHubUrl(String url) {
        return isTrustedGitHubReleasePageUrl(url)
                || isTrustedGitHubAssetUrl(url)
                || isTrustedGitHubApiUrl(url);
    }

    static boolean isTrustedGitHubApiUrl(String url) {
        final URL parsed = parseHttpsUrl(url);
        if (parsed == null) return false;
        final String host = parsed.getHost().trim().toLowerCase(Locale.ROOT);
        final String path = normalizedPath(parsed);
        return "api.github.com".equals(host) && path.startsWith(API_REPO_PATH_PREFIX);
    }

    static boolean isTrustedGitHubReleasePageUrl(String url) {
        final URL parsed = parseHttpsUrl(url);
        if (parsed == null) return false;
        final String host = parsed.getHost().trim().toLowerCase(Locale.ROOT);
        final String path = normalizedPath(parsed);
        return "github.com".equals(host)
                && (path.equals(REPO_PATH_PREFIX) || path.startsWith(REPO_PATH_PREFIX + "/"));
    }

    static boolean isTrustedGitHubAssetUrl(String url) {
        final URL parsed = parseHttpsUrl(url);
        if (parsed == null) return false;
        final String host = parsed.getHost().trim().toLowerCase(Locale.ROOT);
        final String path = normalizedPath(parsed);
        if ("github.com".equals(host)) {
            return path.startsWith(REPO_PATH_PREFIX + "/");
        }
        return "objects.githubusercontent.com".equals(host)
                || "release-assets.githubusercontent.com".equals(host);
    }

    private static String normalizedPath(URL parsed) {
        final String p = parsed.getPath();
        return p == null ? "" : p.toLowerCase(Locale.ROOT);
    }

    private static String parseHttpsHost(String url) {
        final URL parsed = parseHttpsUrl(url);
        return parsed == null ? null : parsed.getHost().trim().toLowerCase(Locale.ROOT);
    }

    private static URL parseHttpsUrl(String url) {
        if (url == null) return null;
        final String trimmed = url.trim();
        if (trimmed.isEmpty()) return null;
        for (int i = 0; i < trimmed.length(); i++) {
            final char c = trimmed.charAt(i);
            if (c <= 0x20 || c == 0x7F) return null;
        }
        try {
            final URL parsed = new URL(trimmed);
            if (!"https".equalsIgnoreCase(parsed.getProtocol())) return null;
            if (parsed.getUserInfo() != null && !parsed.getUserInfo().isEmpty()) return null;
            final String host = parsed.getHost();
            if (host == null) return null;
            final String lower = host.trim().toLowerCase(Locale.ROOT);
            if (lower.isEmpty() || lower.endsWith(".")) return null;
            return parsed;
        } catch (Exception e) {
            return null;
        }
    }

    private static String sanitizeHeaderValue(String raw) {
        if (raw == null) return "";
        final StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            final char c = raw.charAt(i);
            if (c <= 0x1F || c == 0x7F) continue;
            sb.append(c);
        }
        return sb.toString().trim();
    }

    private static String readFully(InputStream in) throws IOException {
        if (in == null) return "";
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final byte[] buf = new byte[8192];
        int total = 0;
        try (InputStream stream = in) {
            int n;
            while ((n = stream.read(buf)) != -1) {
                total += n;
                if (total > MAX_RESPONSE_BYTES) {
                    throw new IOException("Release metadata response too large");
                }
                out.write(buf, 0, n);
            }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    static ApkDownloadResult downloadApkToFile(
            String apkUrl,
            long expectedSizeBytes,
            long maxBytes,
            String installedVersion,
            File destPartFile,
            AtomicBoolean cancelled,
            ApkProgressListener progressListener) {
        return downloadApkToFile(apkUrl, expectedSizeBytes, maxBytes, installedVersion,
                destPartFile, cancelled, null, progressListener);
    }

    static ApkDownloadResult downloadApkToFile(
            String apkUrl,
            long expectedSizeBytes,
            long maxBytes,
            String installedVersion,
            File destPartFile,
            AtomicBoolean cancelled,
            AtomicReference<HttpURLConnection> activeConnRef,
            ApkProgressListener progressListener) {
        if (!isTrustedGitHubAssetUrl(apkUrl)) {
            return ApkDownloadResult.error("Untrusted update download URL rejected");
        }
        if (destPartFile == null) {
            return ApkDownloadResult.error("Invalid update file destination");
        }

        final String cleanVer = sanitizeHeaderValue(installedVersion);
        final String uaVer = cleanVer.isEmpty() ? "0.0.1" : cleanVer;
        HttpURLConnection conn = null;
        try {
            URL currentUrl = new URL(apkUrl.trim());
            int redirects = 0;
            int code;
            while (true) {
                if (cancelled != null && cancelled.get()) {
                    return ApkDownloadResult.cancelled();
                }
                if (!isTrustedGitHubAssetUrl(currentUrl.toString())) {
                    return ApkDownloadResult.error("Untrusted update download redirect rejected");
                }
                conn = (HttpURLConnection) currentUrl.openConnection();
                if (activeConnRef != null) activeConnRef.set(conn);
                conn.setRequestMethod("GET");
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(APK_READ_TIMEOUT_MS);
                conn.setUseCaches(false);
                conn.setRequestProperty("Accept", "*/*");
                conn.setRequestProperty("Accept-Encoding", "identity");
                conn.setRequestProperty("User-Agent", "SpoonGecko/" + uaVer + " (Android)");

                code = conn.getResponseCode();
                if (code == HttpURLConnection.HTTP_MOVED_PERM
                        || code == HttpURLConnection.HTTP_MOVED_TEMP
                        || code == HttpURLConnection.HTTP_SEE_OTHER
                        || code == 307 || code == 308) {
                    final String location = conn.getHeaderField("Location");
                    if (activeConnRef != null) activeConnRef.compareAndSet(conn, null);
                    conn.disconnect();
                    conn = null;
                    if (location == null || location.trim().isEmpty() || redirects >= MAX_REDIRECTS) {
                        return ApkDownloadResult.error("Invalid update download redirect");
                    }
                    final URL nextUrl = new URL(currentUrl, location.trim());
                    if (!isTrustedGitHubAssetUrl(nextUrl.toString())) {
                        return ApkDownloadResult.error("Untrusted update download redirect rejected");
                    }
                    currentUrl = nextUrl;
                    redirects++;
                    continue;
                }
                break;
            }

            if (cancelled != null && cancelled.get()) {
                return ApkDownloadResult.cancelled();
            }
            if (code < 200 || code >= 300) {
                return ApkDownloadResult.error("Download failed (HTTP " + code + ")");
            }
            final String contentType = conn.getContentType();
            if (contentType != null) {
                final String lowerType = contentType.trim().toLowerCase(Locale.ROOT);
                if (lowerType.startsWith("text/") || lowerType.startsWith("application/json")) {
                    return ApkDownloadResult.error("Server did not return an APK file");
                }
            }

            final long contentLength = conn.getContentLengthLong();
            final long totalBytes = contentLength > 0L ? contentLength : expectedSizeBytes;
            if (maxBytes > 0L && totalBytes > maxBytes) {
                return ApkDownloadResult.error("Update APK exceeds maximum allowed size");
            }

            final File parent = destPartFile.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                return ApkDownloadResult.error("Could not prepare internal update folder");
            }

            long downloaded = 0L;
            long lastReportMs = 0L;
            long speedWindowStartMs = android.os.SystemClock.elapsedRealtime();
            long speedWindowBytes = 0L;
            long currentSpeed = 0L;

            if (progressListener != null) {
                progressListener.onProgress(0L, totalBytes, 0L);
            }

            try (InputStream in = conn.getInputStream();
                 FileOutputStream out = new FileOutputStream(destPartFile, false)) {
                final byte[] buf = new byte[32768];
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (cancelled != null && cancelled.get()) {
                        return ApkDownloadResult.cancelled();
                    }
                    downloaded += n;
                    if (maxBytes > 0L && downloaded > maxBytes) {
                        return ApkDownloadResult.error("Update APK exceeds maximum allowed size");
                    }
                    out.write(buf, 0, n);

                    final long now = android.os.SystemClock.elapsedRealtime();
                    final long elapsedWindow = now - speedWindowStartMs;
                    if (elapsedWindow >= 500L) {
                        currentSpeed = ((downloaded - speedWindowBytes) * 1000L) / elapsedWindow;
                        speedWindowStartMs = now;
                        speedWindowBytes = downloaded;
                    }
                    if (progressListener != null && (now - lastReportMs >= 150L)) {
                        lastReportMs = now;
                        progressListener.onProgress(downloaded, totalBytes, currentSpeed);
                    }
                }
                out.flush();
            }

            if (cancelled != null && cancelled.get()) {
                return ApkDownloadResult.cancelled();
            }
            if (downloaded <= 0L) {
                return ApkDownloadResult.error("Downloaded update file is empty");
            }
            final long expectedBytes = contentLength > 0L ? contentLength : expectedSizeBytes;
            if (expectedBytes > 0L && downloaded != expectedBytes) {
                return ApkDownloadResult.error("Incomplete update download");
            }
            if (progressListener != null) {
                progressListener.onProgress(downloaded, totalBytes > 0L ? totalBytes : downloaded, currentSpeed);
            }
            return ApkDownloadResult.ok();
        } catch (IOException e) {
            if (cancelled != null && cancelled.get()) {
                return ApkDownloadResult.cancelled();
            }
            final String msg = e.getMessage();
            return ApkDownloadResult.error(msg != null && !msg.trim().isEmpty()
                    ? msg.trim() : "Network error during update download");
        } catch (RuntimeException e) {
            if (cancelled != null && cancelled.get()) {
                return ApkDownloadResult.cancelled();
            }
            return ApkDownloadResult.error("Update download failed");
        } finally {
            if (activeConnRef != null && conn != null) activeConnRef.compareAndSet(conn, null);
            if (conn != null) conn.disconnect();
        }
    }
}
