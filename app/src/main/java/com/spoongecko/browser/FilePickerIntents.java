package com.spoongecko.browser;

import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.webkit.MimeTypeMap;

import org.mozilla.geckoview.GeckoSession.PromptDelegate.FilePrompt;

/**
 * Pure intent-building and MIME-type helpers for {@link FilePicker}.
 */
final class FilePickerIntents {

    private FilePickerIntents() {}

    static Intent buildOpenDocumentIntent(String[] types, boolean multiple) {
        return buildOpenDocumentIntent(types, multiple, defaultInitialDocumentUri(types));
    }

    static Intent buildOpenDocumentIntent(String[] types, boolean multiple, Uri initialUri) {
        final Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        applyMimeTypes(intent, types);
        if (multiple) {
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        }
        if (initialUri != null) {
            intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, initialUri);
        }
        return intent;
    }

    static Intent buildOpenDocumentTreeIntent() {
        final Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        return intent;
    }

    static Uri defaultInitialDocumentUri(String[] types) {
        if (types != null && types.length > 0) {
            if (UploadFiles.isVisualMediaOnly(types)) {
                final boolean hasImg = UploadFiles.hasImageTypes(types);
                final boolean hasVid = UploadFiles.hasVideoTypes(types);
                if (hasImg && !hasVid) return mediaDocumentsRootUri("images_root");
                if (hasVid && !hasImg) return mediaDocumentsRootUri("videos_root");
            }
            if (UploadFiles.isAudioOnly(types)) {
                return mediaDocumentsRootUri("audio_root");
            }
        }
        return externalDownloadDocumentUri();
    }

    static Uri mediaDocumentsRootUri(String rootId) {
        return DocumentsContract.buildRootUri("com.android.providers.media.documents", rootId);
    }

    static Uri externalDownloadDocumentUri() {
        return DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents", "primary:Download");
    }

    static Intent buildGetContentIntent(String[] types, boolean multiple) {
        final Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        applyMimeTypes(intent, types);
        if (multiple) {
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        }
        return intent;
    }

    static Intent buildPhotoPickerIntent(String[] types, boolean multiple) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null;
        final Intent intent = new Intent(MediaStore.ACTION_PICK_IMAGES);
        final boolean hasImg = UploadFiles.allowsImage(types);
        final boolean hasVid = UploadFiles.allowsVideo(types);
        if (hasImg && !hasVid) {
            intent.setType("image/*");
        } else if (hasVid && !hasImg) {
            intent.setType("video/*");
        }
        if (multiple) {
            final int max = MediaStore.getPickImagesMaxLimit();
            if (max > 1) {
                intent.putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, max);
            }
        }
        return intent;
    }

    static Intent buildGalleryPickIntent(String[] types, boolean multiple) {
        final boolean hasImg = UploadFiles.allowsImage(types);
        final boolean hasVid = UploadFiles.allowsVideo(types);
        if (!hasImg && !hasVid) return null;
        final Intent intent = new Intent(Intent.ACTION_PICK);
        if (hasImg && !hasVid) {
            intent.setDataAndType(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image/*");
        } else if (hasVid && !hasImg) {
            intent.setDataAndType(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "video/*");
        } else {
            intent.setDataAndType(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image/*");
            intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "video/*"});
        }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (multiple) {
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        }
        return intent;
    }

    static void applyMimeTypes(Intent intent, String[] types) {
        if (types == null || types.length == 0) {
            intent.setType("*/*");
        } else if (types.length == 1) {
            intent.setType(types[0]);
        } else {
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_MIME_TYPES, types);
        }
    }

    static Intent buildImageCaptureIntent(int captureFacing, Uri outputUri) {
        final Intent intent = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
        intent.putExtra(MediaStore.EXTRA_OUTPUT, outputUri);
        intent.setClipData(ClipData.newRawUri("", outputUri));
        intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        applyCameraFacing(intent, captureFacing);
        return intent;
    }

    static Intent buildVideoCaptureIntent(int captureFacing, Uri outputUri) {
        final Intent intent = new Intent(MediaStore.ACTION_VIDEO_CAPTURE);
        intent.putExtra(MediaStore.EXTRA_OUTPUT, outputUri);
        intent.setClipData(ClipData.newRawUri("", outputUri));
        intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        applyCameraFacing(intent, captureFacing);
        return intent;
    }

    private static void applyCameraFacing(Intent intent, int captureFacing) {
        if (captureFacing == FilePrompt.Capture.USER) {
            intent.putExtra("android.intent.extras.CAMERA_FACING", 1);
            intent.putExtra("android.intent.extras.LENS_FACING_FRONT", 1);
            intent.putExtra("android.intent.extra.USE_FRONT_CAMERA", true);
        } else if (captureFacing == FilePrompt.Capture.ENVIRONMENT) {
            intent.putExtra("android.intent.extras.CAMERA_FACING", 0);
            intent.putExtra("android.intent.extras.LENS_FACING_FRONT", 0);
            intent.putExtra("android.intent.extra.USE_FRONT_CAMERA", false);
        }
    }

    static UploadFiles.ExtensionResolver platformResolver() {
        return ext -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
    }
}
