package com.spoongecko.browser;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.text.Html;
import android.text.TextUtils;
import android.util.Log;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Local file bookmark sync: exports saved Room bookmarks as JSON and imports bookmarks from
 * SpoonGecko JSON files or standard Netscape HTML bookmark exports via Android SAF pickers.
 */
final class BookmarkSync {

    private static final String TAG = "SpoonGecko";
    private static final int REQ_EXPORT_BOOKMARKS = 4301;
    private static final int REQ_IMPORT_BOOKMARKS = 4302;
    private static final int MAX_IMPORT_BYTES = 8 * 1024 * 1024;

    private static final Pattern HTML_LINK_PATTERN = Pattern.compile(
            "<a\\s+([^>]*)>(.*?)</a>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern HREF_ATTR_PATTERN = Pattern.compile(
            "href\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))", Pattern.CASE_INSENSITIVE);
    private static final Pattern ADD_DATE_ATTR_PATTERN = Pattern.compile(
            "add_date\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))", Pattern.CASE_INSENSITIVE);

    private final Activity activity;
    private final BookmarkRepository repository;
    private final Runnable onBookmarksUpdated;
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "spoongecko-bookmark-sync");
        t.setDaemon(true);
        return t;
    });
    private List<BookmarkEntity> pendingExportSnapshot;

    BookmarkSync(Activity activity, BookmarkRepository repository, Runnable onBookmarksUpdated) {
        this.activity = activity;
        this.repository = repository;
        this.onBookmarksUpdated = onBookmarksUpdated;
    }

    void startExport() {
        repository.loadAll(items -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            if (items == null || items.isEmpty()) {
                pendingExportSnapshot = null;
                toast("No bookmarks to export");
                return;
            }
            pendingExportSnapshot = new ArrayList<>(items);
            final Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            intent.setType("application/json");
            intent.putExtra(Intent.EXTRA_TITLE, "spoongecko-bookmarks.json");
            intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI,
                    DocumentsContract.buildDocumentUri(
                            "com.android.externalstorage.documents", "primary:Download"));
            try {
                activity.startActivityForResult(intent, REQ_EXPORT_BOOKMARKS);
            } catch (Exception e) {
                pendingExportSnapshot = null;
                Log.w(TAG, "bookmark export picker failed", e);
                toast("No file picker available");
            }
        });
    }

    void startImport() {
        final String[] mimeTypes = new String[]{
                "application/json", "text/json", "text/html",
                "application/xhtml+xml", "text/plain", "application/octet-stream"
        };
        if (tryLaunchOpenPicker(Intent.ACTION_OPEN_DOCUMENT, mimeTypes)) return;
        if (!tryLaunchOpenPicker(Intent.ACTION_GET_CONTENT, mimeTypes)) {
            toast("No file picker available");
        }
    }

    private boolean tryLaunchOpenPicker(String action, String[] mimeTypes) {
        final Intent intent = new Intent(action);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        intent.setType("*/*");
        if (mimeTypes != null && mimeTypes.length > 0) {
            intent.putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes);
        }
        if (Intent.ACTION_OPEN_DOCUMENT.equals(action)) {
            intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI,
                    DocumentsContract.buildDocumentUri(
                            "com.android.externalstorage.documents", "primary:Download"));
        }
        try {
            activity.startActivityForResult(intent, REQ_IMPORT_BOOKMARKS);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "bookmark import picker failed for " + action, e);
            return false;
        }
    }

    boolean handleActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != REQ_EXPORT_BOOKMARKS && requestCode != REQ_IMPORT_BOOKMARKS) {
            return false;
        }
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
            if (requestCode == REQ_EXPORT_BOOKMARKS) pendingExportSnapshot = null;
            return true;
        }
        final Uri uri = data.getData();
        if (!isSupportedUri(uri)) {
            if (requestCode == REQ_EXPORT_BOOKMARKS) pendingExportSnapshot = null;
            toast("Unsupported file source");
            return true;
        }
        if (ContentResolver.SCHEME_CONTENT.equalsIgnoreCase(uri.getScheme())) {
            try {
                final int flags = requestCode == REQ_EXPORT_BOOKMARKS
                        ? Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION
                        : Intent.FLAG_GRANT_READ_URI_PERMISSION;
                activity.getContentResolver().takePersistableUriPermission(uri, flags);
            } catch (RuntimeException ignored) {
            }
        }
        if (requestCode == REQ_EXPORT_BOOKMARKS) {
            writeExport(uri);
        } else {
            readImport(uri);
        }
        return true;
    }

    void destroy() {
        pendingExportSnapshot = null;
        ioExecutor.shutdownNow();
    }

    private void writeExport(final Uri uri) {
        final OutputStream os;
        try {
            os = activity.getContentResolver().openOutputStream(uri, "wt");
        } catch (Exception e) {
            final OutputStream fallback = openExportFallback(uri);
            if (fallback == null) {
                Log.w(TAG, "bookmark export open failed", e);
                toast("Export failed");
                return;
            }
            exportWithStream(fallback);
            return;
        }
        if (os == null) {
            toast("Export failed");
            return;
        }
        exportWithStream(os);
    }

    private OutputStream openExportFallback(Uri uri) {
        try {
            return activity.getContentResolver().openOutputStream(uri, "w");
        } catch (Exception e) {
            return null;
        }
    }

    private void exportWithStream(final OutputStream os) {
        final List<BookmarkEntity> cached = pendingExportSnapshot;
        pendingExportSnapshot = null;
        if (cached != null) {
            writeSnapshotToStream(os, cached);
            return;
        }
        repository.loadAll(items -> writeSnapshotToStream(
                os, items != null ? items : new ArrayList<>()));
    }

    private void writeSnapshotToStream(final OutputStream os, final List<BookmarkEntity> snapshot) {
        ioExecutor.execute(() -> {
            try (OutputStream out = os) {
                final String json = buildExportJson(snapshot);
                out.write(json.getBytes(StandardCharsets.UTF_8));
                out.flush();
                final int count = snapshot.size();
                activity.runOnUiThread(() -> {
                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                        toast("Exported " + count + (count == 1 ? " bookmark" : " bookmarks"));
                    }
                });
            } catch (Exception e) {
                Log.w(TAG, "bookmark export write failed", e);
                activity.runOnUiThread(() -> {
                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                        toast("Export failed");
                    }
                });
            }
        });
    }

    private void readImport(final Uri uri) {
        final FilePicker.ResolvedStream opened;
        try {
            opened = openResolvedStream(uri);
        } catch (Exception e) {
            Log.w(TAG, "bookmark import open failed", e);
            toast("Could not read bookmark file");
            return;
        }
        ioExecutor.execute(() -> {
            try (FilePicker.ResolvedStream stream = opened) {
                final String raw = new String(readFully(stream.inputStream), StandardCharsets.UTF_8);
                final List<BookmarkEntity> parsed = parseBookmarks(raw);
                activity.runOnUiThread(() -> {
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    if (parsed.isEmpty()) {
                        toast("No valid bookmarks found in file");
                        return;
                    }
                    repository.importBookmarks(parsed, summary -> {
                        if (activity.isFinishing() || activity.isDestroyed()) return;
                        if (onBookmarksUpdated != null) onBookmarksUpdated.run();
                        toast(formatImportSummary(summary));
                    });
                });
            } catch (Exception e) {
                Log.w(TAG, "bookmark import failed", e);
                activity.runOnUiThread(() -> {
                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                        toast("Import failed: invalid bookmark file");
                    }
                });
            }
        });
    }

    private FilePicker.ResolvedStream openResolvedStream(Uri uri) throws Exception {
        if (ContentResolver.SCHEME_FILE.equalsIgnoreCase(uri.getScheme())) {
            final String path = uri.getPath();
            if (path == null) throw new Exception("could not open file");
            final File file = new File(path);
            if (FilePicker.isRestrictedLocalFile(activity, file)) {
                throw new SecurityException("Restricted local file path");
            }
            return new FilePicker.ResolvedStream(new FileInputStream(file), null, null);
        }
        final FilePicker.ResolvedStream stream = FilePicker.openBestStream(
                activity, activity.getContentResolver(), uri);
        if (stream == null) throw new Exception("could not open file");
        return stream;
    }

    private static boolean isSupportedUri(Uri uri) {
        if (uri == null) return false;
        final String scheme = uri.getScheme();
        if (TextUtils.isEmpty(scheme)) return false;
        final String normalized = scheme.toLowerCase(Locale.ROOT);
        return ContentResolver.SCHEME_CONTENT.equals(normalized)
                || ContentResolver.SCHEME_FILE.equals(normalized);
    }

    private static byte[] readFully(InputStream in) throws Exception {
        final ByteArrayOutputStream bos = new ByteArrayOutputStream();
        final byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > MAX_IMPORT_BYTES) {
                throw new Exception("Bookmark file is too large");
            }
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    static String buildExportJson(List<BookmarkEntity> items) throws Exception {
        final JSONArray arr = new JSONArray();
        if (items != null) {
            for (BookmarkEntity item : items) {
                if (item == null || !BookmarkRepository.isBookmarkable(item.url, item.title)) {
                    continue;
                }
                final JSONObject obj = new JSONObject();
                obj.put("url", item.url);
                obj.put("title", item.title != null ? item.title : "");
                obj.put("createdAt", item.createdAt);
                arr.put(obj);
            }
        }
        final JSONObject root = new JSONObject();
        root.put("app", "SpoonGecko");
        root.put("format", 1);
        root.put("created", System.currentTimeMillis());
        root.put("bookmarks", arr);
        return (items != null && items.size() > 500) ? root.toString() : root.toString(2);
    }

    static List<BookmarkEntity> parseBookmarks(String raw) throws Exception {
        final List<BookmarkEntity> out = new ArrayList<>();
        if (raw == null) return out;
        final String trimmed = raw.trim();
        if (trimmed.isEmpty()) return out;

        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            final JSONArray arr;
            if (trimmed.startsWith("{")) {
                final JSONObject root = new JSONObject(trimmed);
                arr = root.optJSONArray("bookmarks");
            } else {
                arr = new JSONArray(trimmed);
            }
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    final JSONObject obj = arr.optJSONObject(i);
                    if (obj == null) continue;
                    final String url = obj.optString("url", "").trim();
                    final String title = obj.optString("title", "").trim();
                    long createdAt = obj.optLong("createdAt", 0L);
                    if (createdAt <= 0L) createdAt = obj.optLong("created", 0L);
                    if (BookmarkRepository.isBookmarkable(url, title)) {
                        out.add(new BookmarkEntity(url, title, createdAt));
                    }
                }
                return out;
            }
        }

        // Fallback: Netscape HTML bookmark export (<A HREF="...">Title</A>)
        final Matcher linkMatcher = HTML_LINK_PATTERN.matcher(raw);
        while (linkMatcher.find()) {
            final String attrs = linkMatcher.group(1);
            final String body = linkMatcher.group(2);
            final String href = extractAttr(HREF_ATTR_PATTERN, attrs);
            if (href == null) continue;
            final String url = unescapeHtml(href).trim();
            final String title = stripTags(unescapeHtml(body != null ? body : "")).trim();
            long createdAt = 0L;
            final String addDateRaw = extractAttr(ADD_DATE_ATTR_PATTERN, attrs);
            if (addDateRaw != null) {
                try {
                    final long parsedSeconds = Long.parseLong(addDateRaw.trim());
                    createdAt = parsedSeconds > 0 && parsedSeconds < 10_000_000_000L
                            ? parsedSeconds * 1000L : parsedSeconds;
                } catch (NumberFormatException ignored) {
                }
            }
            if (BookmarkRepository.isBookmarkable(url, title)) {
                out.add(new BookmarkEntity(url, title, createdAt));
            }
        }
        return out;
    }

    private static String extractAttr(Pattern pattern, String attrs) {
        if (attrs == null) return null;
        final Matcher m = pattern.matcher(attrs);
        if (!m.find()) return null;
        if (m.group(1) != null) return m.group(1);
        if (m.group(2) != null) return m.group(2);
        return m.group(3);
    }

    private static String stripTags(String html) {
        return html.replaceAll("<[^>]*>", "");
    }

    private static String unescapeHtml(String text) {
        if (text == null || text.isEmpty()) return "";
        return Html.fromHtml(text, Html.FROM_HTML_MODE_LEGACY).toString();
    }

    private static String formatImportSummary(BookmarkRepository.ImportSummary s) {
        if (s == null || (s.added == 0 && s.updated == 0 && s.skipped == 0)) {
            return "No valid bookmarks found in file";
        }
        if (s.added == 0 && s.updated == 0) {
            return "Bookmarks already in sync";
        }
        final StringBuilder sb = new StringBuilder();
        if (s.added > 0) {
            sb.append("Imported ").append(s.added)
                    .append(s.added == 1 ? " bookmark" : " bookmarks");
        }
        if (s.updated > 0) {
            if (sb.length() > 0) sb.append(", ");
            else sb.append("Updated ");
            if (s.added > 0) sb.append("updated ").append(s.updated);
            else sb.append(s.updated).append(s.updated == 1 ? " bookmark" : " bookmarks");
        }
        return sb.toString();
    }

    private void toast(String message) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
    }
}
