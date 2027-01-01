package com.spoongecko.browser;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.util.Log;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Cache staging, SAF directory traversal, stream opening, URI metadata, local-file access
 * checks, and temp capture/upload cleanup helpers for {@link FilePicker}.
 */
final class FilePickerStorage {

    private static final String TAG = "SpoonGecko";
    private static final String UPLOAD_DIR = "uploads";
    private static final String PRIVATE_SUBDIR = "private";
    private static final long KEEP_COPIES_MS = 24L * 60 * 60 * 1000;
    private static final int MAX_FOLDER_DEPTH = 32;
    private static final int MAX_FOLDER_FILES = 2000;
    static final long MAX_FOLDER_BYTES = 512L * 1024 * 1024;
    private static final long MAX_STAGED_FILE_BYTES = 512L * 1024 * 1024;

    private static final class TreeChild {
        final String docId;
        final String name;
        final String mime;
        final long size;

        TreeChild(String docId, String name, String mime, long size) {
            this.docId = docId;
            this.name = name;
            this.mime = mime;
            this.size = size;
        }
    }

    private FilePickerStorage() {}

    static File uploadRoot(Context context) {
        return new File(context.getCacheDir(), UPLOAD_DIR);
    }

    static File uploadRoot(Context context, boolean isPrivate) {
        final File base = uploadRoot(context);
        return isPrivate ? new File(base, PRIVATE_SUBDIR) : base;
    }

    static File privateCaptureRoot(Context context) {
        return new File(UploadFileProvider.captureRoot(context), PRIVATE_SUBDIR);
    }

    static void clearPrivateUploads(Context context) {
        if (context == null) return;
        final Context appContext = context.getApplicationContext();
        final File privUploads = uploadRoot(appContext, true);
        final File privCaptures = privateCaptureRoot(appContext);
        try {
            if (privUploads.exists()) deleteRecursively(privUploads);
        } catch (RuntimeException e) {
            Log.w(TAG, "could not clear private uploads", e);
        }
        try {
            if (privCaptures.exists()) deleteRecursively(privCaptures);
        } catch (RuntimeException e) {
            Log.w(TAG, "could not clear private captures", e);
        }
    }

    static boolean isRestrictedLocalFile(Context context, File file) {
        if (context == null || file == null) return true;
        try {
            final File canon = file.getCanonicalFile();
            final String path = canon.getPath();
            if (isUnderPath(path, "/proc") || isUnderPath(path, "/sys") || isUnderPath(path, "/dev")) {
                return true;
            }
            final File downloads = UploadFileProvider.downloadsRoot(context).getCanonicalFile();
            if (isUnderPath(path, downloads.getPath())) {
                return false;
            }
            if (isUnderContextDir(path, context.getFilesDir())
                    || isUnderContextDir(path, context.getCacheDir())
                    || isUnderContextDir(path, context.getCodeCacheDir())
                    || isUnderContextDir(path, context.getNoBackupFilesDir())
                    || isUnderContextDir(path, context.getExternalFilesDir(null))
                    || isUnderContextDir(path, context.getExternalCacheDir())
                    || isUnderContextDir(path, context.getObbDir())) {
                return true;
            }
            if (isUnderContextDir(path, context.getDataDir())) return true;
            final String pkg = context.getPackageName();
            if (pkg != null && !pkg.isEmpty() && path.contains("/" + pkg + "/")
                    && (path.startsWith("/data/data/")
                    || path.startsWith("/data/user/")
                    || path.startsWith("/data/user_de/"))) {
                return true;
            }
            return false;
        } catch (IOException | SecurityException e) {
            return true;
        }
    }

    private static boolean isUnderContextDir(String canonPath, File dir) throws IOException {
        return dir != null && isUnderPath(canonPath, dir.getCanonicalFile().getPath());
    }

    private static boolean isUnderPath(String canonPath, String dirPath) {
        if (canonPath == null || dirPath == null || dirPath.isEmpty()) return false;
        if ("/".equals(dirPath)) return true;
        return canonPath.equals(dirPath) || canonPath.startsWith(dirPath + File.separator);
    }

    static Uri copyLocalFileToCache(Context context, ContentResolver activityCr,
                                    ContentResolver appCr, Uri source,
                                    FilePicker.StreamError errOut, boolean isPrivate) {
        File dir = null;
        try {
            final String path = source.getPath();
            if (path == null) return null;
            final File existing = new File(path);
            if (isRestrictedLocalFile(context, existing)) {
                if (errOut != null) {
                    errOut.stage = "copyLocalFileToCache";
                    errOut.summary = "restricted local file";
                }
                return null;
            }
            final File canonical = existing.getCanonicalFile();
            final File root = uploadRoot(context, isPrivate).getCanonicalFile();
            if (canonical.isFile() && canonical.canRead()) {
                dir = new File(root, UUID.randomUUID().toString());
                if (!dir.mkdirs() && !dir.isDirectory()) return null;
                final File out = new File(dir, UploadFiles.safeFileName(canonical.getName()));
                try (InputStream in = new FileInputStream(canonical);
                     OutputStream os = new FileOutputStream(out)) {
                    copyStream(in, os);
                }
                return Uri.fromFile(out);
            }
            // Fallback via ContentResolver if direct POSIX read fails
            FilePicker.ResolvedStream stream = openBestStreamInternal(context, activityCr, source, errOut, true);
            if (stream == null && activityCr != appCr) {
                stream = openBestStreamInternal(context, appCr, source, errOut, true);
            }
            if (stream != null) {
                return writeStreamToCache(context, stream, existing.getName(), null, errOut, isPrivate);
            }
            return null;
        } catch (Exception | OutOfMemoryError e) {
            Log.w(TAG, "could not copy local file (scheme=" + source.getScheme() + "): "
                    + e.getClass().getSimpleName());
            if (errOut != null) errOut.record("copyLocalFileToCache", e);
            if (dir != null) deleteRecursively(dir);
            return null;
        }
    }

    static Uri writeStreamToCache(Context context, FilePicker.ResolvedStream resolved,
                                  String rawName, String fallbackMime,
                                  FilePicker.StreamError errOut, boolean isPrivate) {
        File dir = null;
        try (FilePicker.ResolvedStream stream = resolved) {
            String name = UploadFiles.safeFileName(rawName);
            final String resolvedMime = resolved.mimeType != null ? resolved.mimeType : fallbackMime;
            if (resolvedMime != null && !"application/octet-stream".equalsIgnoreCase(resolvedMime)) {
                name = UploadFiles.withExtension(name,
                        MimeTypeMap.getSingleton().getExtensionFromMimeType(resolvedMime));
            }
            dir = new File(uploadRoot(context, isPrivate), UUID.randomUUID().toString());
            if (!dir.mkdirs() && !dir.isDirectory()) {
                if (errOut != null) {
                    errOut.stage = "writeStreamToCache";
                    errOut.summary = "cache dir unavailable";
                }
                return null;
            }
            final File out = new File(dir, name);
            try (OutputStream os = new FileOutputStream(out)) {
                copyStream(stream.inputStream, os);
            }
            return Uri.fromFile(out);
        } catch (Exception | OutOfMemoryError e) {
            Log.w(TAG, "could not write stream to cache", e);
            if (errOut != null) errOut.record("writeStreamToCache", e);
            if (dir != null) deleteRecursively(dir);
            return null;
        }
    }

    static boolean isFastDirectoryUri(Uri u) {
        if (u == null) return false;
        if (ContentResolver.SCHEME_FILE.equalsIgnoreCase(u.getScheme())) {
            final String path = u.getPath();
            return path != null && new File(path).isDirectory();
        }
        if (!ContentResolver.SCHEME_CONTENT.equalsIgnoreCase(u.getScheme())) {
            return false;
        }
        try {
            return DocumentsContract.isTreeUri(u);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    static boolean isDirectoryUri(ContentResolver cr1, ContentResolver cr2, Uri u) {
        if (u == null) return false;
        if (isFastDirectoryUri(u)) return true;
        if (!ContentResolver.SCHEME_CONTENT.equalsIgnoreCase(u.getScheme())) {
            return false;
        }
        String mime = null;
        if (cr1 != null) {
            try { mime = cr1.getType(u); } catch (RuntimeException ignored) {}
        }
        if (mime == null && cr2 != null && cr2 != cr1) {
            try { mime = cr2.getType(u); } catch (RuntimeException ignored) {}
        }
        if (DocumentsContract.Document.MIME_TYPE_DIR.equalsIgnoreCase(mime)) return true;
        final ContentResolver cr = cr1 != null ? cr1 : cr2;
        if (cr != null) {
            try (Cursor c = cr.query(u, new String[]{DocumentsContract.Document.COLUMN_MIME_TYPE},
                    null, null, null)) {
                if (c != null && c.moveToFirst() && !c.isNull(0)) {
                    return DocumentsContract.Document.MIME_TYPE_DIR.equalsIgnoreCase(c.getString(0));
                }
            } catch (RuntimeException ignored) {
            }
        }
        return false;
    }

    static FilePicker.StagedFolder stageFolderFromUri(Context appContext, ContentResolver activityCr,
                                                      ContentResolver appCr, Uri sourceUri,
                                                      FilePicker.PickerMode mode, int intentFlags,
                                                      long maxTotalBytes, boolean isPrivate) {
        final List<Uri> fileUris = new ArrayList<>();
        final List<String> fileMimes = new ArrayList<>();
        final FilePicker.StreamError err = new FilePicker.StreamError();

        if (sourceUri == null) {
            return new FilePicker.StagedFolder(null, fileUris, fileMimes, 1,
                    new FilePicker.AttachmentDiagnostic("stageFolder", mode, null, intentFlags,
                            "null folder URI", null));
        }

        if (ContentResolver.SCHEME_FILE.equalsIgnoreCase(sourceUri.getScheme())) {
            final String path = sourceUri.getPath();
            final File srcDir = path != null ? new File(path) : null;
            if (srcDir == null || !srcDir.isDirectory() || isRestrictedLocalFile(appContext, srcDir)) {
                return new FilePicker.StagedFolder(null, fileUris, fileMimes, 1,
                        new FilePicker.AttachmentDiagnostic("stageLocalDirectory", mode, sourceUri, intentFlags,
                                "restricted or unreadable folder", null));
            }
            final File batchDir = new File(uploadRoot(appContext, isPrivate), UUID.randomUUID().toString());
            final File stagedDir = new File(batchDir, UploadFiles.safeFileName(srcDir.getName()));
            if (!stagedDir.mkdirs() && !stagedDir.isDirectory()) {
                return new FilePicker.StagedFolder(null, fileUris, fileMimes, 1,
                        new FilePicker.AttachmentDiagnostic("stageLocalDirectory", mode, sourceUri, intentFlags,
                                "cache dir unavailable", null));
            }
            final long[] bytesUsed = {0L};
            final int[] failed = {0};
            final Set<String> visitedCanon = new HashSet<>();
            copyLocalDirRecursive(appContext, srcDir, stagedDir, 0, maxTotalBytes,
                    bytesUsed, visitedCanon, fileUris, fileMimes, failed, err);
            final FilePicker.AttachmentDiagnostic diag = err.cause != null || err.summary != null
                    ? new FilePicker.AttachmentDiagnostic(
                    err.stage != null ? err.stage : "stageLocalDirectory",
                    mode, sourceUri, intentFlags,
                    err.summary != null ? err.summary : "could not copy folder",
                    err.cause)
                    : null;
            return new FilePicker.StagedFolder(stagedDir, fileUris, fileMimes, failed[0], diag);
        }

        boolean isTree = false;
        try {
            isTree = DocumentsContract.isTreeUri(sourceUri);
        } catch (RuntimeException ignored) {
        }

        if (isTree) {
            final String rootDocId;
            try {
                rootDocId = DocumentsContract.getTreeDocumentId(sourceUri);
            } catch (RuntimeException e) {
                return new FilePicker.StagedFolder(null, fileUris, fileMimes, 1,
                        new FilePicker.AttachmentDiagnostic("DocumentsContract.getTreeDocumentId", mode,
                                sourceUri, intentFlags, e.getClass().getSimpleName(), e));
            }
            final Uri rootDocUri = DocumentsContract.buildDocumentUriUsingTree(sourceUri, rootDocId);
            String folderName = queryDocumentDisplayName(activityCr, rootDocUri);
            if (folderName == null && appCr != activityCr) {
                folderName = queryDocumentDisplayName(appCr, rootDocUri);
            }
            if (folderName == null || folderName.trim().isEmpty()) {
                folderName = "folder";
            }
            final File batchDir = new File(uploadRoot(appContext, isPrivate), UUID.randomUUID().toString());
            final File stagedDir = new File(batchDir, UploadFiles.safeFileName(folderName));
            if (!stagedDir.mkdirs() && !stagedDir.isDirectory()) {
                return new FilePicker.StagedFolder(null, fileUris, fileMimes, 1,
                        new FilePicker.AttachmentDiagnostic("stageDocumentTree", mode, sourceUri, intentFlags,
                                "cache dir unavailable", null));
            }
            final long[] bytesUsed = {0L};
            final int[] failed = {0};
            final Set<String> visitedDocIds = new HashSet<>();
            visitedDocIds.add(rootDocId);
            copyTreeRecursive(appContext, activityCr, appCr, sourceUri, rootDocId, stagedDir,
                    0, maxTotalBytes, bytesUsed, visitedDocIds, fileUris, fileMimes, failed, err);
            final FilePicker.AttachmentDiagnostic diag = err.cause != null || err.summary != null
                    ? new FilePicker.AttachmentDiagnostic(
                    err.stage != null ? err.stage : "stageDocumentTree",
                    mode, sourceUri, intentFlags,
                    err.summary != null ? err.summary : "could not read folder",
                    err.cause)
                    : null;
            return new FilePicker.StagedFolder(stagedDir, fileUris, fileMimes, failed[0], diag);
        }

        // Non-tree document directory URI (e.g., returned by a file manager or drag-and-drop)
        String docId = null;
        try {
            docId = DocumentsContract.getDocumentId(sourceUri);
        } catch (RuntimeException ignored) {
        }
        if (docId == null || sourceUri.getAuthority() == null) {
            return new FilePicker.StagedFolder(null, fileUris, fileMimes, 1,
                    new FilePicker.AttachmentDiagnostic("stageDocumentDirectory", mode, sourceUri, intentFlags,
                            "Android only allows reading folders chosen via Browse folder", null));
        }

        String folderName = queryDocumentDisplayName(activityCr, sourceUri);
        if (folderName == null && appCr != activityCr) {
            folderName = queryDocumentDisplayName(appCr, sourceUri);
        }
        if (folderName == null || folderName.trim().isEmpty()) folderName = "folder";

        final Uri childrenUri = DocumentsContract.buildChildDocumentsUri(
                sourceUri.getAuthority(), docId);
        final List<TreeChild> children = queryChildren(activityCr, appCr, childrenUri, err);
        if (children == null) {
            return new FilePicker.StagedFolder(null, fileUris, fileMimes, 1,
                    new FilePicker.AttachmentDiagnostic(
                            err.stage != null ? err.stage : "DocumentsContract.queryChildren",
                            mode, sourceUri, intentFlags,
                            err.summary != null ? err.summary
                                    : "Permission denied for folder; use Browse folder instead",
                            err.cause));
        }

        final File batchDir = new File(uploadRoot(appContext, isPrivate), UUID.randomUUID().toString());
        final File stagedDir = new File(batchDir, UploadFiles.safeFileName(folderName));
        if (!stagedDir.mkdirs() && !stagedDir.isDirectory()) {
            return new FilePicker.StagedFolder(null, fileUris, fileMimes, 1,
                    new FilePicker.AttachmentDiagnostic("stageDocumentDirectory", mode, sourceUri, intentFlags,
                            "cache dir unavailable", null));
        }
        long bytesUsed = 0L;
        int failed = 0;
        for (TreeChild child : children) {
            if (fileUris.size() >= MAX_FOLDER_FILES) break;
            if (".nomedia".equalsIgnoreCase(child.name)) continue;
            if (DocumentsContract.Document.MIME_TYPE_DIR.equalsIgnoreCase(child.mime)) continue;
            final Uri childUri = DocumentsContract.buildDocumentUri(
                    sourceUri.getAuthority(), child.docId);
            if (child.size > 0 && bytesUsed + child.size > maxTotalBytes) {
                failed++;
                continue;
            }
            FilePicker.ResolvedStream stream = openBestStreamInternal(appContext, activityCr, childUri, err, true);
            if (stream == null && activityCr != appCr) {
                stream = openBestStreamInternal(appContext, appCr, childUri, err, true);
            }
            if (stream == null) {
                failed++;
                continue;
            }
            final File written = writeStreamIntoDirectory(
                    stagedDir, stream, child.name, child.mime, err);
            if (written != null) {
                bytesUsed += written.length();
                fileUris.add(Uri.fromFile(written));
                fileMimes.add(child.mime != null ? child.mime : "application/octet-stream");
            } else {
                failed++;
            }
        }
        final FilePicker.AttachmentDiagnostic diag = err.cause != null || err.summary != null
                ? new FilePicker.AttachmentDiagnostic(
                err.stage != null ? err.stage : "stageDocumentDirectory",
                mode, sourceUri, intentFlags, err.summary, err.cause)
                : null;
        return new FilePicker.StagedFolder(stagedDir, fileUris, fileMimes, failed, diag);
    }

    private static void copyLocalDirRecursive(Context appContext, File srcDir, File destDir,
                                              int depth, long maxTotalBytes, long[] bytesUsed,
                                              Set<String> visitedCanon, List<Uri> fileUris,
                                              List<String> fileMimes, int[] failed,
                                              FilePicker.StreamError errOut) {
        try {
            if (!visitedCanon.add(srcDir.getCanonicalPath())) return;
        } catch (IOException e) {
            return;
        }
        final File[] children = srcDir.listFiles();
        if (children == null) {
            failed[0]++;
            errOut.stage = "File.listFiles";
            errOut.summary = "Permission denied";
            return;
        }
        for (File child : children) {
            if (fileUris.size() >= MAX_FOLDER_FILES) break;
            if (isRestrictedLocalFile(appContext, child)) continue;
            final String safeName = UploadFiles.safeFileName(child.getName());
            if (child.isDirectory()) {
                if (depth < MAX_FOLDER_DEPTH) {
                    final File subDir = uniqueDirInDir(destDir, safeName);
                    if (subDir.isDirectory() || subDir.mkdirs()) {
                        copyLocalDirRecursive(appContext, child, subDir, depth + 1,
                                maxTotalBytes, bytesUsed, visitedCanon,
                                fileUris, fileMimes, failed, errOut);
                    }
                }
            } else if (child.isFile()) {
                if (".nomedia".equalsIgnoreCase(child.getName())) continue;
                final long len = child.length();
                if (len > 0 && bytesUsed[0] + len > maxTotalBytes) {
                    failed[0]++;
                    errOut.stage = "stageFolder";
                    errOut.summary = "folder size limit exceeded";
                    continue;
                }
                final File outFile = uniqueFileInDir(destDir, safeName);
                try (InputStream in = new FileInputStream(child);
                     OutputStream os = new FileOutputStream(outFile)) {
                    copyStream(in, os);
                    bytesUsed[0] += outFile.length();
                    fileUris.add(Uri.fromFile(outFile));
                    final String ext = UploadFiles.extensionOf(outFile.getName());
                    final String mime = ext.isEmpty() ? null
                            : MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
                    fileMimes.add(mime != null ? mime : "application/octet-stream");
                } catch (Exception | OutOfMemoryError e) {
                    failed[0]++;
                    errOut.record("copyLocalFile", e);
                    //noinspection ResultOfMethodCallIgnored
                    outFile.delete();
                }
            }
        }
    }

    private static void copyTreeRecursive(Context appContext, ContentResolver activityCr,
                                          ContentResolver appCr, Uri treeUri, String parentDocId,
                                          File destDir, int depth, long maxTotalBytes,
                                          long[] bytesUsed, Set<String> visitedDocIds,
                                          List<Uri> fileUris, List<String> fileMimes,
                                          int[] failed, FilePicker.StreamError errOut) {
        final Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri, parentDocId);
        final List<TreeChild> children = queryChildren(activityCr, appCr, childrenUri, errOut);
        if (children == null) {
            failed[0]++;
            return;
        }
        for (TreeChild child : children) {
            if (fileUris.size() >= MAX_FOLDER_FILES) break;
            if (child.docId == null || !visitedDocIds.add(child.docId)) continue;
            final String safeName = UploadFiles.safeFileName(child.name);
            if (DocumentsContract.Document.MIME_TYPE_DIR.equalsIgnoreCase(child.mime)) {
                if (depth < MAX_FOLDER_DEPTH) {
                    final File subDir = uniqueDirInDir(destDir, safeName);
                    if (subDir.isDirectory() || subDir.mkdirs()) {
                        copyTreeRecursive(appContext, activityCr, appCr, treeUri, child.docId,
                                subDir, depth + 1, maxTotalBytes, bytesUsed,
                                visitedDocIds, fileUris, fileMimes, failed, errOut);
                    }
                }
            } else {
                if (".nomedia".equalsIgnoreCase(child.name)) continue;
                if (child.size > 0 && bytesUsed[0] + child.size > maxTotalBytes) {
                    failed[0]++;
                    errOut.stage = "stageFolder";
                    errOut.summary = "folder size limit exceeded";
                    continue;
                }
                final Uri childDocUri = DocumentsContract.buildDocumentUriUsingTree(
                        treeUri, child.docId);
                FilePicker.ResolvedStream stream = openBestStreamInternal(appContext, activityCr, childDocUri, errOut, true);
                if (stream == null && activityCr != appCr) {
                    stream = openBestStreamInternal(appContext, appCr, childDocUri, errOut, true);
                }
                if (stream == null) {
                    failed[0]++;
                    continue;
                }
                final File outFile = writeStreamIntoDirectory(
                        destDir, stream, child.name, child.mime, errOut);
                if (outFile != null) {
                    bytesUsed[0] += outFile.length();
                    fileUris.add(Uri.fromFile(outFile));
                    final String resolvedMime = child.mime != null ? child.mime : stream.mimeType;
                    fileMimes.add(resolvedMime != null ? resolvedMime : "application/octet-stream");
                } else {
                    failed[0]++;
                }
            }
        }
    }

    private static List<TreeChild> queryChildren(ContentResolver cr1, ContentResolver cr2,
                                                 Uri childrenUri, FilePicker.StreamError errOut) {
        final String[] cols = new String[]{
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE
        };
        List<TreeChild> result = queryChildrenSingle(cr1, childrenUri, cols, errOut);
        if (result == null && cr2 != null && cr2 != cr1) {
            result = queryChildrenSingle(cr2, childrenUri, cols, errOut);
        }
        return result;
    }

    private static List<TreeChild> queryChildrenSingle(ContentResolver cr, Uri childrenUri,
                                                       String[] cols, FilePicker.StreamError errOut) {
        if (cr == null) return null;
        try (Cursor c = cr.query(childrenUri, cols, null, null, null)) {
            if (c == null) return null;
            final int idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID);
            final int nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME);
            final int mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE);
            final int sizeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE);
            final List<TreeChild> out = new ArrayList<>();
            while (c.moveToNext()) {
                final String id = idIdx >= 0 && !c.isNull(idIdx) ? c.getString(idIdx) : null;
                final String name = nameIdx >= 0 && !c.isNull(nameIdx) ? c.getString(nameIdx) : "file";
                final String mime = mimeIdx >= 0 && !c.isNull(mimeIdx) ? c.getString(mimeIdx) : null;
                final long size = sizeIdx >= 0 && !c.isNull(sizeIdx) ? c.getLong(sizeIdx) : -1L;
                if (id != null) out.add(new TreeChild(id, name, mime, size));
            }
            return out;
        } catch (Throwable t) {
            if (errOut != null) errOut.record("DocumentsContract.queryChildren", t);
            Log.w(TAG, "could not list folder children: " + t.getClass().getSimpleName());
            return null;
        }
    }

    private static String queryDocumentDisplayName(ContentResolver cr, Uri docUri) {
        if (cr == null || docUri == null) return null;
        try (Cursor c = cr.query(docUri,
                new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME},
                null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) {
                return c.getString(0);
            }
        } catch (RuntimeException ignored) {
        }
        return null;
    }

    private static File writeStreamIntoDirectory(File destDir, FilePicker.ResolvedStream resolved,
                                                 String rawName, String fallbackMime,
                                                 FilePicker.StreamError errOut) {
        File out = null;
        try (FilePicker.ResolvedStream stream = resolved) {
            String name = UploadFiles.safeFileName(rawName);
            final String resolvedMime = resolved.mimeType != null ? resolved.mimeType : fallbackMime;
            if (resolvedMime != null
                    && !"application/octet-stream".equalsIgnoreCase(resolvedMime)
                    && !DocumentsContract.Document.MIME_TYPE_DIR.equalsIgnoreCase(resolvedMime)) {
                name = UploadFiles.withExtension(name,
                        MimeTypeMap.getSingleton().getExtensionFromMimeType(resolvedMime));
            }
            out = uniqueFileInDir(destDir, name);
            try (OutputStream os = new FileOutputStream(out)) {
                copyStream(stream.inputStream, os);
            }
            return out;
        } catch (Exception | OutOfMemoryError e) {
            Log.w(TAG, "could not write folder file to cache", e);
            if (errOut != null) errOut.record("writeStreamIntoDirectory", e);
            if (out != null) //noinspection ResultOfMethodCallIgnored
                out.delete();
            return null;
        }
    }

    private static File uniqueFileInDir(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        final int dot = name.lastIndexOf('.');
        final String stem = dot > 0 ? name.substring(0, dot) : name;
        final String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; i < 1000; i++) {
            f = new File(dir, stem + " (" + i + ")" + ext);
            if (!f.exists()) return f;
        }
        return new File(dir, stem + " (" + System.currentTimeMillis() + ")" + ext);
    }

    private static File uniqueDirInDir(File parent, String name) {
        File d = new File(parent, name);
        if (!d.exists()) return d;
        for (int i = 1; i < 1000; i++) {
            d = new File(parent, name + " (" + i + ")");
            if (!d.exists()) return d;
        }
        return new File(parent, name + " (" + System.currentTimeMillis() + ")");
    }

    private static void copyStream(InputStream in, OutputStream os) throws IOException {
        final byte[] buf = new byte[64 * 1024];
        long total = 0L;
        int n;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > MAX_STAGED_FILE_BYTES) {
                throw new IOException("Selected file exceeds maximum staged size");
            }
            os.write(buf, 0, n);
        }
        os.flush();
    }

    static FilePicker.UriMeta queryMeta(ContentResolver cr, Uri uri) {
        String name = null;
        long size = -1L;
        Cursor c = null;
        try {
            c = cr.query(uri, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE},
                    null, null, null);
            if (c != null && c.moveToFirst()) {
                final int nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (nameIdx >= 0 && !c.isNull(nameIdx)) {
                    final String candidate = c.getString(nameIdx);
                    if (candidate != null && !candidate.trim().isEmpty()) {
                        name = candidate;
                    }
                }
                final int sizeIdx = c.getColumnIndex(OpenableColumns.SIZE);
                if (sizeIdx >= 0 && !c.isNull(sizeIdx)) {
                    size = c.getLong(sizeIdx);
                }
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "could not query metadata for chosen file", e);
        } finally {
            if (c != null) c.close();
        }
        if (name == null) {
            name = uri.getLastPathSegment();
        }
        return new FilePicker.UriMeta(name, size);
    }

    static FilePicker.ResolvedStream openBestStreamInternal(Context context, ContentResolver cr,
                                                            Uri source, FilePicker.StreamError errOut,
                                                            boolean allowDataQuery) {
        if (source == null || cr == null) return null;
        if (context != null && ContentResolver.SCHEME_CONTENT.equalsIgnoreCase(source.getScheme())
                && UploadFileProvider.authority(context).equalsIgnoreCase(source.getAuthority())) {
            if (errOut != null) {
                errOut.stage = "openBestStream";
                errOut.summary = "internal upload URI blocked";
            }
            return null;
        }
        if (ContentResolver.SCHEME_FILE.equalsIgnoreCase(source.getScheme())) {
            final String path = source.getPath();
            if (path == null || isRestrictedLocalFile(context, new File(path))) {
                if (errOut != null) {
                    errOut.stage = "openBestStream";
                    errOut.summary = "restricted local file";
                }
                return null;
            }
        }
        try {
            final InputStream direct = cr.openInputStream(source);
            if (direct != null) return new FilePicker.ResolvedStream(direct, null, null);
        } catch (Throwable e) {
            if (errOut != null) errOut.record("ContentResolver.openInputStream", e);
            Log.w(TAG, "openInputStream failed (scheme=" + source.getScheme()
                    + "), trying typed/PFD fallback: " + e.getClass().getSimpleName());
        }

        try {
            final String[] streamTypes = cr.getStreamTypes(source, "*/*");
            final String[] candidates = (streamTypes != null && streamTypes.length > 0)
                    ? streamTypes : new String[]{"*/*"};
            for (String targetMime : candidates) {
                if (targetMime == null || targetMime.isEmpty()) continue;
                try {
                    final AssetFileDescriptor afd =
                            cr.openTypedAssetFileDescriptor(source, targetMime, null);
                    if (afd != null) {
                        boolean handedOff = false;
                        try {
                            final InputStream in = afd.createInputStream();
                            if (in != null) {
                                handedOff = true;
                                return new FilePicker.ResolvedStream(in,
                                        "*/*".equals(targetMime) ? null : targetMime, afd);
                            }
                        } finally {
                            if (!handedOff) {
                                try { afd.close(); } catch (IOException ignored) {}
                            }
                        }
                    }
                } catch (Throwable e) {
                    if (errOut != null) errOut.record("ContentResolver.openTypedAssetFileDescriptor", e);
                    Log.w(TAG, "openTypedAssetFileDescriptor failed (" + targetMime + "): "
                            + e.getClass().getSimpleName());
                }
            }
        } catch (Throwable e) {
            if (errOut != null) errOut.record("ContentResolver.getStreamTypes", e);
            Log.w(TAG, "getStreamTypes failed: " + e.getClass().getSimpleName());
        }

        try {
            final ParcelFileDescriptor pfd = cr.openFileDescriptor(source, "r");
            if (pfd != null) {
                return new FilePicker.ResolvedStream(
                        new ParcelFileDescriptor.AutoCloseInputStream(pfd), null, null);
            }
        } catch (Throwable e) {
            if (errOut != null) errOut.record("ContentResolver.openFileDescriptor", e);
            Log.w(TAG, "openFileDescriptor failed: " + e.getClass().getSimpleName());
        }

        if (allowDataQuery) {
            final FilePicker.ResolvedStream localFallback = tryReadableLocalPathFallback(context, cr, source);
            if (localFallback != null) {
                return localFallback;
            }
        }

        return null;
    }

    private static FilePicker.ResolvedStream tryReadableLocalPathFallback(Context context,
                                                                          ContentResolver cr,
                                                                          Uri source) {
        if (source == null || !ContentResolver.SCHEME_CONTENT.equalsIgnoreCase(source.getScheme())) {
            return null;
        }
        String docId = null;
        try {
            docId = DocumentsContract.getDocumentId(source);
        } catch (RuntimeException ignored) {
        }
        if (docId != null && docId.startsWith("raw:")) {
            final FilePicker.ResolvedStream rs = openLocalPathIfReadable(context, docId.substring(4));
            if (rs != null) return rs;
        }
        Cursor c = null;
        try {
            c = cr.query(source, new String[]{"_data"}, null, null, null);
            if (c != null && c.moveToFirst() && !c.isNull(0)) {
                final FilePicker.ResolvedStream rs = openLocalPathIfReadable(context, c.getString(0));
                if (rs != null) return rs;
            }
        } catch (RuntimeException ignored) {
        } finally {
            if (c != null) c.close();
        }
        return null;
    }

    private static FilePicker.ResolvedStream openLocalPathIfReadable(Context context, String path) {
        if (path == null || path.isEmpty()) return null;
        try {
            final File f = new File(path);
            if (isRestrictedLocalFile(context, f)) return null;
            if (f.isFile() && f.canRead()) {
                return new FilePicker.ResolvedStream(new FileInputStream(f), null, null);
            }
        } catch (IOException | SecurityException ignored) {
        }
        return null;
    }

    static File createCaptureFile(Context context, String fileName, boolean isPrivate)
            throws IOException {
        final File root = isPrivate
                ? privateCaptureRoot(context)
                : UploadFileProvider.captureRoot(context);
        final File dir = new File(root, UUID.randomUUID().toString());
        if (!dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("Could not create capture directory: " + dir);
        }
        final File file = new File(dir, fileName);
        if (!file.exists()) {
            //noinspection ResultOfMethodCallIgnored
            file.createNewFile();
        }
        return file;
    }

    static void deleteOldUploads(Context appContext) {
        final long cutoff = System.currentTimeMillis() - KEEP_COPIES_MS;
        deleteExpiredChildren(uploadRoot(appContext), "capture", PRIVATE_SUBDIR, cutoff);
        deleteExpiredChildren(uploadRoot(appContext, true), null, null, cutoff);
        deleteExpiredChildren(UploadFileProvider.captureRoot(appContext), PRIVATE_SUBDIR, null, cutoff);
        deleteExpiredChildren(privateCaptureRoot(appContext), null, null, cutoff);
    }

    private static void deleteExpiredChildren(File dir, String skipName1, String skipName2, long cutoff) {
        try {
            final File[] children = dir.listFiles();
            if (children == null) return;
            for (File f : children) {
                final String name = f.getName();
                if (skipName1 != null && skipName1.equals(name)) continue;
                if (skipName2 != null && skipName2.equals(name)) continue;
                if (f.lastModified() < cutoff) deleteRecursively(f);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "old upload files could not be cleaned up", e);
        }
    }

    static void deleteQuietly(File f) {
        if (f == null) return;
        final File parent = f.getParentFile();
        if (!f.delete() && f.exists()) Log.w(TAG, "could not delete temp upload file");
        if (parent != null && parent.isDirectory()) {
            final String[] remaining = parent.list();
            if (remaining != null && remaining.length == 0) parent.delete();
        }
    }

    private static void deleteRecursively(File f) {
        final File[] children = f.listFiles();
        if (children != null) for (File c : children) deleteRecursively(c);
        if (!f.delete()) Log.w(TAG, "could not delete temp upload entry");
    }
}
