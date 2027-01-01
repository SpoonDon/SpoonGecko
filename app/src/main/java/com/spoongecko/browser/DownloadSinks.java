package com.spoongecko.browser;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
 * Storage sink implementations (staging .part files, MediaStore Downloads on API 29+,
 * and legacy app-scoped Downloads directory) used by {@link DownloadEngine}.
 */
final class DownloadSinks {

    private DownloadSinks() {}

    static AndroidSink createSink(Context app, String name, String mime) {
        if (Build.VERSION.SDK_INT >= 29) {
            return new MediaStoreSink(app.getContentResolver(), name, mime);
        }
        return new LegacySink(UploadFileProvider.downloadsRoot(app), name);
    }

    static File uniqueFile(File dir, String name) {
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

    static final class PartFileSink implements DownloadCore.Sink {
        private final File partFile;
        private final boolean append;

        PartFileSink(File partFile, boolean append) {
            this.partFile = partFile;
            this.append = append;
        }

        @Override public OutputStream open() throws IOException {
            final File parent = partFile.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                throw new IOException("Could not create partial downloads folder");
            }
            return new FileOutputStream(partFile, append);
        }

        @Override public String commit() {
            return partFile.getName();
        }

        @Override public void abort() {
            if (partFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                partFile.delete();
            }
        }
    }

    abstract static class AndroidSink implements DownloadCore.Sink {
        abstract Uri viewUri(Context ctx);
        String localPath() { return null; }
    }

    @android.annotation.TargetApi(29)
    static final class MediaStoreSink extends AndroidSink {
        private final ContentResolver resolver;
        private final String name;
        private final String mime;
        private Uri uri;

        MediaStoreSink(ContentResolver resolver, String name, String mime) {
            this.resolver = resolver;
            this.name = name;
            this.mime = mime;
        }

        @Override public OutputStream open() throws IOException {
            final ContentValues v = new ContentValues();
            v.put(MediaStore.Downloads.DISPLAY_NAME, name);
            v.put(MediaStore.Downloads.MIME_TYPE, mime);
            v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            v.put(MediaStore.Downloads.IS_PENDING, 1);
            uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new IOException("Could not create the file in Downloads");
            final OutputStream out = resolver.openOutputStream(uri);
            if (out == null) throw new IOException("Could not open the file for writing");
            return out;
        }

        @Override public String commit() {
            final ContentValues v = new ContentValues();
            v.put(MediaStore.Downloads.IS_PENDING, 0);
            resolver.update(uri, v, null, null);
            try (Cursor c = resolver.query(uri,
                    new String[]{MediaStore.Downloads.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) return c.getString(0);
            } catch (RuntimeException ignored) {}
            return name;
        }

        @Override public void abort() {
            if (uri == null) return;
            try { resolver.delete(uri, null, null); } catch (RuntimeException ignored) {}
        }

        @Override Uri viewUri(Context ctx) {
            return uri;
        }
    }

    static final class LegacySink extends AndroidSink {
        private final File dir;
        private final String name;
        private File file;

        LegacySink(File dir, String name) {
            this.dir = dir;
            this.name = name;
        }

        @Override public OutputStream open() throws IOException {
            if (!dir.isDirectory() && !dir.mkdirs()) {
                throw new IOException("Could not create the Downloads folder");
            }
            file = uniqueFile(dir, name);
            return new FileOutputStream(file);
        }

        @Override public String commit() {
            return file.getName();
        }

        @Override public void abort() {
            if (file != null) //noinspection ResultOfMethodCallIgnored
                file.delete();
        }

        @Override Uri viewUri(Context ctx) {
            if (file == null) return null;
            try {
                return UploadFileProvider.uriForDownloadFile(ctx, file);
            } catch (IOException | RuntimeException e) {
                return null;
            }
        }

        @Override String localPath() {
            return file == null ? null : file.getAbsolutePath();
        }
    }
}
