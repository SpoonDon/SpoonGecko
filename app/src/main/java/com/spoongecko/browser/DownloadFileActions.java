package com.spoongecko.browser;

import android.app.Activity;
import android.app.DownloadManager;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.util.Log;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.util.Locale;
import java.util.Map;

/**
 * Stateless file open/share/delete actions, MIME/URI inspection, and HTTP header
 * parsing utilities used by {@link DownloadEngine}.
 */
final class DownloadFileActions {

    private static final String TAG = "SpoonGecko";
    private static final String APK_MIME = "application/vnd.android.package-archive";
    private static final String TORRENT_MIME = "application/x-bittorrent";

    private DownloadFileActions() {}

    static boolean isApkEntry(DownloadEntry e) {
        if (e == null) return false;
        if (APK_MIME.equalsIgnoreCase(e.mimeType)) return true;
        return e.fileName != null && e.fileName.toLowerCase(Locale.ROOT).endsWith(".apk");
    }

    static boolean isTorrentEntry(DownloadEntry e) {
        if (e == null) return false;
        if (TORRENT_MIME.equalsIgnoreCase(e.mimeType)) return true;
        return e.fileName != null && e.fileName.toLowerCase(Locale.ROOT).endsWith(".torrent");
    }

    static String effectiveViewMime(DownloadEntry e) {
        if (isApkEntry(e)) return APK_MIME;
        if (isTorrentEntry(e)) return TORRENT_MIME;
        return (e != null && e.mimeType != null && !e.mimeType.isEmpty())
                ? e.mimeType : DownloadNames.GENERIC_MIME;
    }

    static boolean canRequestPackageInstalls(Context ctx) {
        try {
            return ctx.getPackageManager().canRequestPackageInstalls();
        } catch (RuntimeException e) {
            return true;
        }
    }

    static Uri resolveViewUri(Context app, DownloadEntry e) {
        if (e == null) return null;
        if (e.contentUri != null && !e.contentUri.isEmpty()) {
            return Uri.parse(e.contentUri);
        }
        if (e.localPath != null && !e.localPath.isEmpty()) {
            try {
                final File f = new File(e.localPath);
                if (f.exists()) return UploadFileProvider.uriForDownloadFile(app, f);
            } catch (IOException | RuntimeException ignored) {}
        }
        return null;
    }

    static boolean isBackedFilePresent(Context app, DownloadEntry e) {
        final Uri uri = resolveViewUri(app, e);
        if (uri == null) return false;
        try (ParcelFileDescriptor pfd = app.getContentResolver().openFileDescriptor(uri, "r")) {
            return pfd != null;
        } catch (Exception ex) {
            return false;
        }
    }

    static boolean openDownloadedFile(Context app, Context ctx, DownloadEntry e,
                                      boolean alreadyVerified) {
        final Uri uri = resolveViewUri(app, e);
        if (uri == null || (!alreadyVerified && !isBackedFilePresent(app, e))) {
            Toast.makeText(ctx, "File was moved or deleted from device", Toast.LENGTH_SHORT).show();
            return false;
        }
        final String mime = effectiveViewMime(e);
        final int baseFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                | (ctx instanceof Activity ? 0 : Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            final Intent view = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, mime)
                    .addFlags(baseFlags);
            view.setClipData(ClipData.newRawUri("", uri));
            ctx.startActivity(view);
            return true;
        } catch (Exception ex) {
            if (isTorrentEntry(e)) {
                Toast.makeText(ctx, R.string.open_torrent_none, Toast.LENGTH_LONG).show();
                return false;
            }
            try {
                final Intent generic = new Intent(Intent.ACTION_VIEW)
                        .setDataAndType(uri, "*/*")
                        .addFlags(baseFlags);
                generic.setClipData(ClipData.newRawUri("", uri));
                final Intent chooser = Intent.createChooser(generic, "Open with")
                        .addFlags(baseFlags);
                ctx.startActivity(chooser);
                return true;
            } catch (Exception ex2) {
                Toast.makeText(ctx, "No app available to open this file", Toast.LENGTH_SHORT).show();
                return false;
            }
        }
    }

    static boolean shareDownloadedFile(Context app, Context ctx, DownloadEntry e) {
        final Uri uri = resolveViewUri(app, e);
        if (uri == null || !isBackedFilePresent(app, e)) {
            Toast.makeText(ctx, "File was moved or deleted from device", Toast.LENGTH_SHORT).show();
            return false;
        }
        try {
            final Intent share = new Intent(Intent.ACTION_SEND)
                    .setType(effectiveViewMime(e))
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            ctx.startActivity(Intent.createChooser(share, "Share " + e.fileName));
            return true;
        } catch (Exception ex) {
            Toast.makeText(ctx, "No share app available", Toast.LENGTH_SHORT).show();
            return false;
        }
    }

    static void deleteBackedFile(Context app, DownloadEntry e) {
        if (e.contentUri != null && !e.contentUri.isEmpty()) {
            try {
                final Uri uri = Uri.parse(e.contentUri);
                if (ContentResolver.SCHEME_CONTENT.equalsIgnoreCase(uri.getScheme())) {
                    app.getContentResolver().delete(uri, null, null);
                }
            } catch (RuntimeException ex) {
                Log.w(TAG, "could not delete MediaStore file", ex);
            }
        }
        if (e.localPath != null && !e.localPath.isEmpty()) {
            try {
                //noinspection ResultOfMethodCallIgnored
                new File(e.localPath).delete();
            } catch (RuntimeException ignored) {}
        }
    }

    static void openDownloadsFolder(Context ctx) {
        final String docId;
        if (Build.VERSION.SDK_INT >= 29) {
            docId = "primary:" + Environment.DIRECTORY_DOWNLOADS;
        } else {
            final File dir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
            docId = dir == null
                    ? "primary:" + Environment.DIRECTORY_DOWNLOADS
                    : "primary:Android/data/" + ctx.getPackageName()
                    + "/files/" + Environment.DIRECTORY_DOWNLOADS;
        }
        try {
            ctx.startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(
                    DocumentsContract.buildDocumentUri(
                            "com.android.externalstorage.documents", docId),
                    DocumentsContract.Document.MIME_TYPE_DIR));
            return;
        } catch (Exception ignored) {}
        try {
            ctx.startActivity(new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS));
        } catch (Exception e) {
            Toast.makeText(ctx, "No app can open the Downloads folder", Toast.LENGTH_SHORT).show();
        }
    }

    // ------------------------------------------------------------------
    // Small helpers
    // ------------------------------------------------------------------

    static boolean isHttpUrl(String url) {
        if (url == null) return false;
        final String trimmed = url.trim();
        if (trimmed.isEmpty()) return false;
        for (int i = 0; i < trimmed.length(); i++) {
            final char c = trimmed.charAt(i);
            if (c <= 0x20 || c == 0x7f) return false;
        }
        final Uri parsed = Uri.parse(trimmed);
        final String scheme = parsed.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) return false;
        final String host = parsed.getHost();
        return host != null && !host.trim().isEmpty();
    }

    static String header(Map<String, String> headers, String lowerCaseName) {
        if (headers == null) return null;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey() != null && e.getKey().toLowerCase(Locale.ROOT).equals(lowerCaseName)) {
                return e.getValue();
            }
        }
        return null;
    }

    static long parseLong(String s) {
        if (s == null) return -1;
        try {
            final long v = Long.parseLong(s.trim());
            return v >= 0 ? v : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    static String describe(Throwable t) {
        final String m = t == null ? null : t.getMessage();
        if (m != null && !m.trim().isEmpty()) return m.trim();
        return t == null ? "unknown error" : t.getClass().getSimpleName();
    }
}
