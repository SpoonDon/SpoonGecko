package com.spoongecko.browser;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.webkit.MimeTypeMap;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.mozilla.geckoview.GeckoPreferenceController;
import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoSession.PromptDelegate.FilePrompt;
import org.mozilla.geckoview.GeckoSession.PromptDelegate.PromptResponse;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * [UPLOAD] Attaching local or captured files to a web page ({@code <input type=file>}):
 *  - Launches Storage Access Framework ({@link Intent#ACTION_OPEN_DOCUMENT}) and Android 13+
 *    Photo Picker ({@link MediaStore#ACTION_PICK_IMAGES}) directly without wrapping in
 *    {@link Intent#createChooser} / {@code EXTRA_INITIAL_INTENTS}, avoiding cross-process
 *    {@code IntentResolver} grant drops on Android 16/17 ({@code targetSdk 37});
 *  - Uses an in-app glass source menu when media capture (camera/camcorder/audio) or Photo
 *    Picker options are eligible alongside document browsing;
 *  - Acquires selected {@code content://} streams synchronously inside {@link #handleActivityResult}
 *    while transient Intent read grants are active (trying both Activity and Application
 *    {@link ContentResolver}s), copies them off the UI thread into {@code cache/uploads/<uuid>/},
 *    and confirms {@link FilePrompt} with staged {@code file://} URIs (with an internal
 *    {@link UploadFileProvider} {@code content://} fallback if {@code confirm} rejects {@code file://});
 *  - Preserves the pending prompt on permission/read failures and shows an interactive glass
 *    recovery dialog with one-tap fallback pickers and copyable diagnostic details.
 */
final class FilePicker {

    private static final String TAG = "SpoonGecko";
    private static final String PICKER_GATE_PREF = "browser.disable_pickers_background_tabs";
    private static volatile boolean pickerGateRelaxed;

    private static final int REQ_BASE = 0x7110;
    private static final int SLOTS = 16;
    private static final int REQ_CAPTURE_PERM = 0x7120;

    private static final String UPLOAD_DIR = "uploads";
    private static final String PRIVATE_SUBDIR = "private";
    private static final long KEEP_COPIES_MS = 24L * 60 * 60 * 1000;
    private static final long CLEANUP_INTERVAL_MS = 60L * 60 * 1000;
    static final long BIG_FILE_BYTES = 8L * 1024 * 1024;

    enum PickerMode {
        OPEN_DOCUMENT("ACTION_OPEN_DOCUMENT"),
        OPEN_DOCUMENT_TREE("ACTION_OPEN_DOCUMENT_TREE"),
        PICK_IMAGES("ACTION_PICK_IMAGES"),
        GALLERY_PICK("ACTION_PICK"),
        GET_CONTENT("ACTION_GET_CONTENT"),
        SYSTEM_CHOOSER("ACTION_CHOOSER"),
        DRAG_DROP("DRAG_AND_DROP"),
        CAPTURE_IMAGE("ACTION_IMAGE_CAPTURE"),
        CAPTURE_VIDEO("ACTION_VIDEO_CAPTURE"),
        CAPTURE_AUDIO("RECORD_SOUND_ACTION");

        final String label;

        PickerMode(String label) {
            this.label = label;
        }
    }

    private final Activity activity;
    private final ExecutorService worker;
    private final List<Dialog> activeDialogs = new ArrayList<>();
    private long lastCleanupMs;

    // UI thread only.
    private boolean activityResumed = true;
    private FilePrompt pendingPrompt;
    private GeckoResult<PromptResponse> pendingResult;
    private String[] pendingTypes;
    private boolean pendingMultiple;
    private boolean pendingIsPrivate;
    private PickerMode pendingPickerMode;
    private int pendingSlot;
    private int nextSlot;
    private File pendingImageFile;
    private Uri pendingImageUri;
    private File pendingVideoFile;
    private Uri pendingVideoUri;
    private PendingPermissionRequest pendingPermissionRequest;
    private PendingDelivery pendingDelivery;
    private boolean[] activeDialogHandedOff;

    private static final class PendingPermissionRequest {
        final FilePrompt prompt;
        final GeckoResult<PromptResponse> result;
        final String[] types;
        final boolean multiple;
        final boolean isPrivate;
        final boolean directCapture;
        final int captureCategory;

        PendingPermissionRequest(FilePrompt prompt, GeckoResult<PromptResponse> result,
                                 String[] types, boolean multiple, boolean isPrivate,
                                 boolean directCapture, int captureCategory) {
            this.prompt = prompt;
            this.result = result;
            this.types = types;
            this.multiple = multiple;
            this.isPrivate = isPrivate;
            this.directCapture = directCapture;
            this.captureCategory = captureCategory;
        }
    }

    private static final class PendingDelivery {
        final FilePrompt prompt;
        final GeckoResult<PromptResponse> result;
        final String[] types;
        final boolean multiple;
        final boolean isPrivate;
        final PickerMode pickerMode;
        final int intentFlags;
        final Uri folderUri;
        final List<Uri> localUris;
        final int failed;
        final AttachmentDiagnostic diagnostic;

        PendingDelivery(FilePrompt prompt, GeckoResult<PromptResponse> result,
                        String[] types, boolean multiple, boolean isPrivate, PickerMode pickerMode,
                        int intentFlags, Uri folderUri, List<Uri> localUris, int failed,
                        AttachmentDiagnostic diagnostic) {
            this.prompt = prompt;
            this.result = result;
            this.types = types;
            this.multiple = multiple;
            this.isPrivate = isPrivate;
            this.pickerMode = pickerMode;
            this.intentFlags = intentFlags;
            this.folderUri = folderUri;
            this.localUris = localUris;
            this.failed = failed;
            this.diagnostic = diagnostic;
        }
    }

    static final class StreamError {
        String stage;
        String summary;
        Throwable cause;

        void record(String stage, Throwable cause) {
            if (this.cause instanceof SecurityException && !(cause instanceof SecurityException)) {
                return;
            }
            this.stage = stage;
            this.cause = cause;
            this.summary = cause != null ? cause.getClass().getSimpleName() : null;
        }
    }

    static final class AttachmentDiagnostic {
        final String stage;
        final PickerMode pickerMode;
        final Uri sourceUri;
        final int intentFlags;
        final String summary;
        final Throwable cause;

        AttachmentDiagnostic(String stage, PickerMode pickerMode, Uri sourceUri,
                             int intentFlags, String summary, Throwable cause) {
            this.stage = stage;
            this.pickerMode = pickerMode;
            this.sourceUri = sourceUri;
            this.intentFlags = intentFlags;
            this.summary = summary;
            this.cause = cause;
        }

        boolean isSecurityError() {
            if (cause instanceof SecurityException) return true;
            return "SecurityException".equals(summary);
        }

        boolean isDownloadsProviderSecurityError() {
            if (!isSecurityError() || sourceUri == null) return false;
            return "com.android.providers.downloads.documents".equals(sourceUri.getAuthority());
        }

        boolean causeMentionsMediaUri() {
            if (cause == null) return false;
            final String msg = cause.getMessage();
            return msg != null && msg.contains("content://media/");
        }

        boolean causeMentionsImage() {
            if (cause == null) return false;
            final String msg = cause.getMessage();
            return msg != null && msg.contains("content://media/") && msg.contains("/images/");
        }

        boolean causeMentionsVideo() {
            if (cause == null) return false;
            final String msg = cause.getMessage();
            return msg != null && msg.contains("content://media/") && msg.contains("/video/");
        }

        String formatReport(Context context) {
            final StringBuilder sb = new StringBuilder();
            sb.append("SpoonGecko attachment diagnostic\n");
            sb.append("time:      ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                    Locale.US).format(new Date())).append('\n');
            sb.append("stage:     ").append(stage != null ? stage : "unknown").append('\n');
            sb.append("picker:    ").append(pickerMode != null ? pickerMode.label : "unknown").append('\n');
            sb.append("flags:     0x").append(Integer.toHexString(intentFlags)).append('\n');
            if (sourceUri != null) {
                sb.append("scheme:    ").append(nullSafe(sourceUri.getScheme())).append('\n');
                sb.append("authority: ").append(nullSafe(sourceUri.getAuthority())).append('\n');
            }
            final int targetSdk = context.getApplicationInfo().targetSdkVersion;
            sb.append("device:    ").append(Build.MANUFACTURER).append(' ')
                    .append(Build.MODEL).append(" (Android ").append(Build.VERSION.RELEASE)
                    .append(", API ").append(Build.VERSION.SDK_INT)
                    .append(", targetSdk ").append(targetSdk).append(")\n");
            if (summary != null && !summary.isEmpty()) {
                sb.append("error:     ").append(summary).append('\n');
            }
            if (cause != null) {
                final StringWriter sw = new StringWriter();
                cause.printStackTrace(new PrintWriter(sw));
                sb.append("\n----- stack trace -----\n").append(sw);
            }
            return sb.toString();
        }

        private static String nullSafe(String s) {
            return s != null && !s.isEmpty() ? s : "(none)";
        }
    }

    static final class OpenedSource {
        final Uri source;
        final Uri readyLocalUri;
        final ResolvedStream stream;
        final String name;
        final String mime;
        final String openStage;
        final String openError;
        final Throwable openCause;

        OpenedSource(Uri source, Uri readyLocalUri, ResolvedStream stream,
                     String name, String mime, String openStage,
                     String openError, Throwable openCause) {
            this.source = source;
            this.readyLocalUri = readyLocalUri;
            this.stream = stream;
            this.name = name;
            this.mime = mime;
            this.openStage = openStage;
            this.openError = openError;
            this.openCause = openCause;
        }
    }

    FilePicker(Activity activity) {
        this.activity = activity;
        final ThreadPoolExecutor exec = new ThreadPoolExecutor(
                1, 1, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
            final Thread t = new Thread(r, "spoongecko-upload");
            t.setDaemon(true);
            return t;
        });
        exec.allowCoreThreadTimeOut(true);
        this.worker = exec;
        this.lastCleanupMs = SystemClock.elapsedRealtime();
        worker.execute(this::deleteOldUploads);
        relaxPickerGate();
    }

    void onResume() {
        activityResumed = true;
        flushPendingDeliveryIfReady();
    }

    void onIncognitoUnlocked() {
        flushPendingDeliveryIfReady();
    }

    private void flushPendingDeliveryIfReady() {
        if (!activityResumed) return;
        final PendingDelivery delivery = pendingDelivery;
        if (delivery == null) return;
        if (delivery.isPrivate && IncognitoLockController.isLocked(activity)) {
            return;
        }
        pendingDelivery = null;
        if (delivery.folderUri != null) {
            deliverFolder(delivery.prompt, delivery.result, delivery.types, delivery.multiple,
                    delivery.isPrivate, delivery.pickerMode, delivery.intentFlags,
                    delivery.folderUri, delivery.localUris, delivery.failed, delivery.diagnostic);
        } else {
            deliver(delivery.prompt, delivery.result, delivery.types, delivery.multiple,
                    delivery.isPrivate, delivery.pickerMode, delivery.intentFlags,
                    delivery.localUris, delivery.failed, delivery.diagnostic);
        }
    }

    void onPause() {
        activityResumed = false;
    }

    boolean hasPendingPrompt() {
        return pendingPrompt != null && pendingResult != null && !pendingPrompt.isComplete();
    }

    boolean isPendingPrivate() {
        return hasPendingPrompt() && pendingIsPrivate;
    }

    boolean deliverExternalFiles(List<Uri> localUris, int failed, AttachmentDiagnostic diagnostic) {
        if (!hasPendingPrompt()) return false;
        final FilePrompt prompt = pendingPrompt;
        final GeckoResult<PromptResponse> result = pendingResult;
        final String[] types = pendingTypes;
        final boolean multiple = pendingMultiple;
        final boolean isPrivate = pendingIsPrivate;
        if (activeDialogHandedOff != null) {
            activeDialogHandedOff[0] = true;
            activeDialogHandedOff = null;
        }
        for (Dialog d : new ArrayList<>(activeDialogs)) {
            try {
                if (d.isShowing()) d.dismiss();
            } catch (Exception ignored) {
            }
        }
        activeDialogs.clear();
        deleteQuietly(pendingImageFile);
        deleteQuietly(pendingVideoFile);
        clearPendingRefs();
        deliverOrQueue(prompt, result, types, multiple, isPrivate, PickerMode.DRAG_DROP, 0,
                localUris, failed, diagnostic);
        return true;
    }

    private static void relaxPickerGate() {
        if (pickerGateRelaxed) return;
        final Handler main = new Handler(Looper.getMainLooper());
        main.post(FilePicker::setPickerGatePref);
        main.postDelayed(FilePicker::setPickerGatePref, 3000);
    }

    private static void setPickerGatePref() {
        try {
            GeckoPreferenceController.setGeckoPref(
                    PICKER_GATE_PREF, Boolean.FALSE, GeckoPreferenceController.PREF_BRANCH_USER);
            pickerGateRelaxed = true;
        } catch (Throwable t) {
            Log.w(TAG, "could not switch off the engine's file-picker rule", t);
        }
    }

    // ------------------------------------------------------------------
    // The page asks for a file
    // ------------------------------------------------------------------

    GeckoResult<PromptResponse> onFilePrompt(final FilePrompt prompt) {
        return onFilePrompt(prompt, false);
    }

    GeckoResult<PromptResponse> onFilePrompt(final FilePrompt prompt, final boolean isPrivate) {
        final GeckoResult<PromptResponse> result = new GeckoResult<>();
        Log.i(TAG, "file prompt: type=" + prompt.type
                + " capture=" + prompt.capture
                + " private=" + isPrivate
                + " accept=" + Arrays.toString(prompt.mimeTypes));
        if (activity.isFinishing() || activity.isDestroyed()) {
            completeDismissed(prompt, result);
            return result;
        }
        dismissPending();
        final long nowMs = SystemClock.elapsedRealtime();
        if (nowMs - lastCleanupMs >= CLEANUP_INTERVAL_MS) {
            lastCleanupMs = nowMs;
            try {
                worker.execute(this::deleteOldUploads);
            } catch (RejectedExecutionException ignored) {
            }
        }

        if (prompt.type == FilePrompt.Type.FOLDER) {
            if (!launchFolderPicker(prompt, result, isPrivate)) {
                toast("No folder picker available on this device");
                completeDismissed(prompt, result);
            }
            return result;
        }

        final boolean multiple = prompt.type == FilePrompt.Type.MULTIPLE;
        final String[] types = UploadFiles.acceptedTypes(prompt.mimeTypes, platformResolver());

        if (prompt.capture != FilePrompt.Capture.NONE) {
            final int category = UploadFiles.captureCategory(types);
            final String neededPerm = permissionForCapture(category);
            if (neededPerm != null && !hasPermission(neededPerm)) {
                pendingPermissionRequest = new PendingPermissionRequest(
                        prompt, result, types, multiple, isPrivate, true, category);
                activity.requestPermissions(new String[]{neededPerm}, REQ_CAPTURE_PERM);
                return result;
            }
            if (launchDirectCapture(prompt, result, types, multiple, isPrivate, category)) {
                return result;
            }
        }

        launchInitialPickerOrMenu(prompt, result, types, multiple, isPrivate);
        return result;
    }

    boolean handleRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode != REQ_CAPTURE_PERM) return false;
        final PendingPermissionRequest req = pendingPermissionRequest;
        pendingPermissionRequest = null;
        if (req == null) return true;
        if (activity.isFinishing() || activity.isDestroyed()) {
            completeDismissed(req.prompt, req.result);
            return true;
        }
        final boolean granted = grantResults != null && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (granted && launchDirectCapture(req.prompt, req.result, req.types, req.multiple,
                req.isPrivate, req.captureCategory)) {
            return true;
        }
        if (!granted) {
            toast("Permission denied \u2014 choosing an existing file instead");
        }
        launchPrimaryDocumentPicker(req.prompt, req.result, req.types, req.multiple, req.isPrivate);
        return true;
    }

    private boolean hasPermission(String perm) {
        return activity.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
    }

    private static String permissionForCapture(int category) {
        if (category == UploadFiles.CAPTURE_AUDIO) return Manifest.permission.RECORD_AUDIO;
        return Manifest.permission.CAMERA;
    }

    private void launchInitialPickerOrMenu(FilePrompt prompt, GeckoResult<PromptResponse> result,
                                           String[] types, boolean multiple, boolean isPrivate) {
        if (showSourceChooserDialog(prompt, result, types, multiple, isPrivate)) {
            return;
        }
        launchPrimaryDocumentPicker(prompt, result, types, multiple, isPrivate);
    }

    private void launchPrimaryDocumentPicker(FilePrompt prompt, GeckoResult<PromptResponse> result,
                                             String[] types, boolean multiple, boolean isPrivate) {
        if (launchOpenDocument(prompt, result, types, multiple, isPrivate,
                defaultInitialDocumentUri(types))) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && UploadFiles.isVisualMediaOnly(types)
                && launchPickerMode(prompt, result, types, multiple, isPrivate, PickerMode.PICK_IMAGES)) {
            return;
        }
        if (launchPickerMode(prompt, result, types, multiple, isPrivate, PickerMode.GET_CONTENT)) return;
        if (launchPickerMode(prompt, result, types, multiple, isPrivate, PickerMode.SYSTEM_CHOOSER)) return;
        toast("No app available to choose files");
        completeDismissed(prompt, result);
    }

    private boolean launchDirectCapture(FilePrompt prompt, GeckoResult<PromptResponse> result,
                                        String[] types, boolean multiple, boolean isPrivate,
                                        int category) {
        final int slot = nextSlot();
        final Context appContext = activity.getApplicationContext();
        File imgFile = null;
        Uri imgUri = null;
        File vidFile = null;
        Uri vidUri = null;
        final Intent intent;
        final PickerMode mode;

        if (category == UploadFiles.CAPTURE_AUDIO) {
            intent = new Intent(MediaStore.Audio.Media.RECORD_SOUND_ACTION);
            mode = PickerMode.CAPTURE_AUDIO;
        } else if (category == UploadFiles.CAPTURE_VIDEO) {
            try {
                vidFile = createCaptureFile(appContext, "video-" + UUID.randomUUID() + ".mp4", isPrivate);
                vidUri = UploadFileProvider.uriForCaptureFile(appContext, vidFile);
            } catch (IOException | SecurityException e) {
                Log.w(TAG, "could not prepare video capture file", e);
                deleteQuietly(vidFile);
                return false;
            }
            intent = buildVideoCaptureIntent(prompt.capture, vidUri);
            mode = PickerMode.CAPTURE_VIDEO;
        } else {
            try {
                imgFile = createCaptureFile(appContext, "photo-" + UUID.randomUUID() + ".jpg", isPrivate);
                imgUri = UploadFileProvider.uriForCaptureFile(appContext, imgFile);
            } catch (IOException | SecurityException e) {
                Log.w(TAG, "could not prepare image capture file", e);
                deleteQuietly(imgFile);
                return false;
            }
            intent = buildImageCaptureIntent(prompt.capture, imgUri);
            mode = PickerMode.CAPTURE_IMAGE;
        }

        if (!launch(intent, slot)) {
            deleteQuietly(imgFile);
            deleteQuietly(vidFile);
            return false;
        }
        setPendingPicker(prompt, result, types, multiple, isPrivate, mode, slot,
                imgFile, imgUri, vidFile, vidUri);
        return true;
    }

    private boolean launchOpenDocument(FilePrompt prompt, GeckoResult<PromptResponse> result,
                                       String[] types, boolean multiple, boolean isPrivate,
                                       Uri initialUri) {
        final int slot = nextSlot();
        final Intent intent = buildOpenDocumentIntent(types, multiple, initialUri);
        if (!launch(intent, slot)) {
            return false;
        }
        setPendingPicker(prompt, result, types, multiple, isPrivate, PickerMode.OPEN_DOCUMENT, slot,
                null, null, null, null);
        return true;
    }

    private boolean launchFolderPicker(FilePrompt prompt, GeckoResult<PromptResponse> result,
                                       boolean isPrivate) {
        final int slot = nextSlot();
        final Intent intent = buildOpenDocumentTreeIntent();
        if (!launch(intent, slot)) {
            return false;
        }
        setPendingPicker(prompt, result, null, false, isPrivate, PickerMode.OPEN_DOCUMENT_TREE, slot,
                null, null, null, null);
        return true;
    }

    private boolean launchPickerMode(FilePrompt prompt, GeckoResult<PromptResponse> result,
                                     String[] types, boolean multiple, boolean isPrivate,
                                     PickerMode mode) {
        final int slot = nextSlot();
        final Intent intent;
        switch (mode) {
            case OPEN_DOCUMENT:
                intent = buildOpenDocumentIntent(types, multiple, defaultInitialDocumentUri(types));
                break;
            case OPEN_DOCUMENT_TREE:
                intent = buildOpenDocumentTreeIntent();
                break;
            case PICK_IMAGES:
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false;
                intent = buildPhotoPickerIntent(types, multiple);
                if (intent == null) return false;
                break;
            case GALLERY_PICK:
                intent = buildGalleryPickIntent(types, multiple);
                if (intent == null) return false;
                break;
            case GET_CONTENT:
                intent = buildGetContentIntent(types, multiple);
                break;
            case SYSTEM_CHOOSER: {
                final CharSequence title = (prompt.title != null && !prompt.title.trim().isEmpty())
                        ? prompt.title : null;
                intent = Intent.createChooser(buildGetContentIntent(types, multiple), title);
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                break;
            }
            default:
                return false;
        }

        if (!launch(intent, slot)) {
            return false;
        }
        setPendingPicker(prompt, result, types, multiple, isPrivate, mode, slot,
                null, null, null, null);
        return true;
    }

    private void setPendingPicker(FilePrompt prompt, GeckoResult<PromptResponse> result,
                                  String[] types, boolean multiple, boolean isPrivate,
                                  PickerMode mode, int slot,
                                  File imgFile, Uri imgUri, File vidFile, Uri vidUri) {
        pendingPrompt = prompt;
        pendingResult = result;
        pendingTypes = types;
        pendingMultiple = multiple;
        pendingIsPrivate = isPrivate;
        pendingPickerMode = mode;
        pendingSlot = slot;
        pendingImageFile = imgFile;
        pendingImageUri = imgUri;
        pendingVideoFile = vidFile;
        pendingVideoUri = vidUri;
    }

    private int nextSlot() {
        final int slot = nextSlot;
        nextSlot = (nextSlot + 1) % SLOTS;
        return slot;
    }

    private static Intent buildOpenDocumentIntent(String[] types, boolean multiple) {
        return buildOpenDocumentIntent(types, multiple, defaultInitialDocumentUri(types));
    }

    private static Intent buildOpenDocumentIntent(String[] types, boolean multiple, Uri initialUri) {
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

    private static Intent buildOpenDocumentTreeIntent() {
        final Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        return intent;
    }

    private static Uri defaultInitialDocumentUri(String[] types) {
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

    private static Uri mediaDocumentsRootUri(String rootId) {
        return DocumentsContract.buildRootUri("com.android.providers.media.documents", rootId);
    }

    private static Uri externalDownloadDocumentUri() {
        return DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents", "primary:Download");
    }

    private static Intent buildGetContentIntent(String[] types, boolean multiple) {
        final Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        applyMimeTypes(intent, types);
        if (multiple) {
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        }
        return intent;
    }

    private static Intent buildPhotoPickerIntent(String[] types, boolean multiple) {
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

    private static Intent buildGalleryPickIntent(String[] types, boolean multiple) {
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

    private static void applyMimeTypes(Intent intent, String[] types) {
        if (types == null || types.length == 0) {
            intent.setType("*/*");
        } else if (types.length == 1) {
            intent.setType(types[0]);
        } else {
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_MIME_TYPES, types);
        }
    }

    private static Intent buildImageCaptureIntent(int captureFacing, Uri outputUri) {
        final Intent intent = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
        intent.putExtra(MediaStore.EXTRA_OUTPUT, outputUri);
        intent.setClipData(ClipData.newRawUri("", outputUri));
        intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        applyCameraFacing(intent, captureFacing);
        return intent;
    }

    private static Intent buildVideoCaptureIntent(int captureFacing, Uri outputUri) {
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

    private boolean canResolve(Intent intent) {
        if (intent == null) return false;
        try {
            return intent.resolveActivity(activity.getPackageManager()) != null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private boolean launch(Intent intent, int slot) {
        try {
            activity.startActivityForResult(intent, REQ_BASE + slot);
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            Log.w(TAG, "file picker could not start: " + intent.getAction(), e);
            return false;
        }
    }

    private static UploadFiles.ExtensionResolver platformResolver() {
        return ext -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
    }

    // ------------------------------------------------------------------
    // In-app glass source chooser dialog (avoids Intent.createChooser middleman)
    // ------------------------------------------------------------------

    private static final class SourceOption {
        final String label;
        final boolean dismissDialog;
        final Runnable action;

        SourceOption(String label, Runnable action) {
            this(label, true, action);
        }

        SourceOption(String label, boolean dismissDialog, Runnable action) {
            this.label = label;
            this.dismissDialog = dismissDialog;
            this.action = action;
        }
    }

    private boolean showSourceChooserDialog(final FilePrompt prompt,
                                            final GeckoResult<PromptResponse> result,
                                            final String[] types,
                                            final boolean multiple,
                                            final boolean isPrivate) {
        if (activity.isFinishing() || activity.isDestroyed()) return false;

        final List<SourceOption> options = new ArrayList<>();
        final boolean[] handedOff = {false};

        final boolean preferVisualFirst = types != null
                && (UploadFiles.hasImageTypes(types) || UploadFiles.hasVideoTypes(types));

        final boolean canPhotoPicker = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && (UploadFiles.allowsImage(types) || UploadFiles.allowsVideo(types))
                && canResolve(buildPhotoPickerIntent(types, multiple));
        final SourceOption photoPickerOption = canPhotoPicker
                ? new SourceOption("Photos & videos (Photo Picker)", () -> {
                    handedOff[0] = true;
                    if (!launchPickerMode(prompt, result, types, multiple, isPrivate, PickerMode.PICK_IMAGES)) {
                        launchPrimaryDocumentPicker(prompt, result, types, multiple, isPrivate);
                    }
                })
                : null;

        final boolean canOpenDocument = canResolve(buildOpenDocumentIntent(types, multiple));
        final SourceOption systemFilesOption = canOpenDocument
                ? new SourceOption("Browse files (System Files)", () -> {
                    handedOff[0] = true;
                    launchPrimaryDocumentPicker(prompt, result, types, multiple, isPrivate);
                })
                : null;

        if (preferVisualFirst) {
            if (photoPickerOption != null) options.add(photoPickerOption);
            if (systemFilesOption != null) options.add(systemFilesOption);
        } else {
            if (systemFilesOption != null) options.add(systemFilesOption);
            if (photoPickerOption != null) options.add(photoPickerOption);
        }

        if (canResolve(buildGetContentIntent(types, multiple))) {
            options.add(new SourceOption("Other file apps (Gallery, File Manager)", () -> {
                handedOff[0] = true;
                if (!launchPickerMode(prompt, result, types, multiple, isPrivate, PickerMode.SYSTEM_CHOOSER)
                        && !launchPickerMode(prompt, result, types, multiple, isPrivate, PickerMode.GET_CONTENT)) {
                    launchPrimaryDocumentPicker(prompt, result, types, multiple, isPrivate);
                }
            }));
        }

        if (multiple && canResolve(buildOpenDocumentTreeIntent())) {
            options.add(new SourceOption("Browse folder (all files inside)", () -> {
                handedOff[0] = true;
                if (!launchFolderPicker(prompt, result, isPrivate)) {
                    toast("Folder picker unavailable");
                    launchPrimaryDocumentPicker(prompt, result, types, multiple, isPrivate);
                }
            }));
        }

        if (UploadFiles.allowsImage(types)
                && canResolve(new Intent(MediaStore.ACTION_IMAGE_CAPTURE))) {
            options.add(new SourceOption("Take photo", () -> {
                handedOff[0] = true;
                startCaptureFromMenu(prompt, result, types, multiple, isPrivate, UploadFiles.CAPTURE_IMAGE);
            }));
        }

        if (UploadFiles.allowsVideo(types)
                && canResolve(new Intent(MediaStore.ACTION_VIDEO_CAPTURE))) {
            options.add(new SourceOption("Record video", () -> {
                handedOff[0] = true;
                startCaptureFromMenu(prompt, result, types, multiple, isPrivate, UploadFiles.CAPTURE_VIDEO);
            }));
        }

        if (UploadFiles.allowsAudio(types)
                && canResolve(new Intent(MediaStore.Audio.Media.RECORD_SOUND_ACTION))) {
            options.add(new SourceOption("Record audio", () -> {
                handedOff[0] = true;
                startCaptureFromMenu(prompt, result, types, multiple, isPrivate, UploadFiles.CAPTURE_AUDIO);
            }));
        }

        // If only a single non-capture option exists, launch directly without an extra dialog.
        if (options.size() <= 1) return false;

        final Dialog dialog = createGlassDialog();
        final LinearLayout root = dialogContainer();
        final String heading = (prompt.title != null && !prompt.title.trim().isEmpty())
                ? prompt.title.trim() : "Attach file";
        root.addView(dialogTitleView(heading));

        pendingPrompt = prompt;
        pendingResult = result;
        pendingTypes = types;
        pendingMultiple = multiple;
        pendingIsPrivate = isPrivate;
        activeDialogHandedOff = handedOff;

        for (int i = 0; i < options.size(); i++) {
            final SourceOption opt = options.get(i);
            final TextView btn = chipButton(opt.label, i == 0 ? dp(4) : dp(8));
            btn.setOnClickListener(v -> {
                opt.action.run();
                if (opt.dismissDialog) dialog.dismiss();
            });
            root.addView(btn);
        }

        final TextView cancel = actionButton("Cancel", dp(14));
        cancel.setOnClickListener(v -> dialog.dismiss());
        root.addView(cancel);

        dialog.setContentView(root);
        dialog.setOnDismissListener(d -> {
            activeDialogs.remove(dialog);
            if (activeDialogHandedOff == handedOff) activeDialogHandedOff = null;
            if (!handedOff[0]) {
                clearPendingRefs();
                completeDismissed(prompt, result);
            }
        });
        dialog.setOnCancelListener(d -> {
            if (!handedOff[0]) {
                clearPendingRefs();
                completeDismissed(prompt, result);
            }
        });
        showTrackedDialog(dialog, 0.88f);
        return true;
    }

    private void startCaptureFromMenu(FilePrompt prompt, GeckoResult<PromptResponse> result,
                                      String[] types, boolean multiple, boolean isPrivate,
                                      int category) {
        final String perm = permissionForCapture(category);
        if (perm != null && !hasPermission(perm)) {
            pendingPermissionRequest = new PendingPermissionRequest(
                    prompt, result, types, multiple, isPrivate, true, category);
            activity.requestPermissions(new String[]{perm}, REQ_CAPTURE_PERM);
            return;
        }
        if (!launchDirectCapture(prompt, result, types, multiple, isPrivate, category)) {
            toast("Capture app unavailable \u2014 choosing an existing file instead");
            launchPrimaryDocumentPicker(prompt, result, types, multiple, isPrivate);
        }
    }

    // ------------------------------------------------------------------
    // The user chose (or cancelled)
    // ------------------------------------------------------------------

    boolean handleActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode < REQ_BASE || requestCode >= REQ_BASE + SLOTS) return false;

        if (pendingPrompt == null || pendingResult == null) {
            if (resultCode == Activity.RESULT_OK && data != null
                    && (data.getData() != null || data.getClipData() != null)) {
                toast("Browser restarted while choosing the file \u2014 please attach it again");
            }
            return true;
        }
        if (requestCode != REQ_BASE + pendingSlot) return true;

        final FilePrompt prompt = pendingPrompt;
        final GeckoResult<PromptResponse> result = pendingResult;
        final String[] types = pendingTypes;
        final boolean multiple = pendingMultiple;
        final boolean isPrivate = pendingIsPrivate;
        final PickerMode pickerMode = pendingPickerMode;
        final File imgFile = pendingImageFile;
        final Uri imgUri = pendingImageUri;
        final File vidFile = pendingVideoFile;
        final Uri vidUri = pendingVideoUri;
        clearPendingRefs();

        if (resultCode != Activity.RESULT_OK) {
            deleteQuietly(imgFile);
            deleteQuietly(vidFile);
            completeDismissed(prompt, result);
            return true;
        }

        final Context appContext = activity.getApplicationContext();
        final List<Uri> picked = new ArrayList<>();

        if (data != null) {
            final ClipData clip = data.getClipData();
            if (clip != null && clip.getItemCount() > 0) {
                for (int i = 0; i < clip.getItemCount(); i++) {
                    final Uri u = clip.getItemAt(i).getUri();
                    if (u != null && !picked.contains(u)) picked.add(u);
                }
            }
            if (picked.isEmpty() && data.getData() != null) {
                picked.add(data.getData());
            }
        }

        // Camera / camcorder apps writing to EXTRA_OUTPUT often return data == null or data.getData() == null.
        boolean usedImgCapture = false;
        boolean usedVidCapture = false;
        if (picked.isEmpty()) {
            if (imgFile != null && imgFile.isFile() && imgFile.length() > 0 && imgUri != null) {
                picked.add(imgUri);
                usedImgCapture = true;
            } else if (vidFile != null && vidFile.isFile() && vidFile.length() > 0 && vidUri != null) {
                picked.add(vidUri);
                usedVidCapture = true;
            }
        } else {
            if (imgUri != null && picked.contains(imgUri)
                    && imgFile != null && imgFile.isFile() && imgFile.length() > 0) {
                usedImgCapture = true;
            }
            if (vidUri != null && picked.contains(vidUri)
                    && vidFile != null && vidFile.isFile() && vidFile.length() > 0) {
                usedVidCapture = true;
            }
        }

        if (!usedImgCapture) deleteQuietly(imgFile);
        if (!usedVidCapture) deleteQuietly(vidFile);

        if (picked.isEmpty()) {
            completeDismissed(prompt, result);
            return true;
        }

        if (prompt.type != FilePrompt.Type.MULTIPLE && picked.size() > 1) {
            picked.subList(1, picked.size()).clear();
        }

        final int intentFlags = data != null ? data.getFlags() : 0;
        final ContentResolver activityCr = activity.getContentResolver();
        final ContentResolver appCr = appContext.getContentResolver();
        final List<OpenedSource> openedSources = new ArrayList<>(picked.size());
        final List<Uri> folderUris = new ArrayList<>();
        boolean big = picked.size() >= 3;

        // Acquire source streams synchronously inside onActivityResult while transient Intent URI
        // read grants are active, avoiding slow metadata/directory IPC queries on the UI thread.
        for (Uri u : picked) {
            Log.i(TAG, "picked URI mode=" + pickerMode + " scheme=" + u.getScheme()
                    + " authority=" + u.getAuthority()
                    + " flags=0x" + Integer.toHexString(intentFlags));

            if (usedImgCapture && u.equals(imgUri) && imgFile != null && imgFile.canRead()) {
                if (imgFile.length() >= BIG_FILE_BYTES) big = true;
                openedSources.add(new OpenedSource(
                        u, Uri.fromFile(imgFile), null, null, null, null, null, null));
                continue;
            }
            if (usedVidCapture && u.equals(vidUri) && vidFile != null && vidFile.canRead()) {
                if (vidFile.length() >= BIG_FILE_BYTES) big = true;
                openedSources.add(new OpenedSource(
                        u, Uri.fromFile(vidFile), null, null, null, null, null, null));
                continue;
            }

            if (pickerMode == PickerMode.OPEN_DOCUMENT_TREE || isFastDirectoryUri(u)) {
                folderUris.add(u);
                continue;
            }

            if (ContentResolver.SCHEME_FILE.equalsIgnoreCase(u.getScheme())) {
                final String path = u.getPath();
                final File f = path != null ? new File(path) : null;
                if (f != null && f.isFile() && f.length() >= BIG_FILE_BYTES) big = true;
                openedSources.add(new OpenedSource(u, null, null, null, null, null, null, null));
            } else {
                final StreamError streamErr = new StreamError();
                ResolvedStream stream = openBestStreamInternal(
                        appContext, activityCr, u, streamErr, false);
                if (stream == null && activityCr != appCr) {
                    stream = openBestStreamInternal(appContext, appCr, u, streamErr, false);
                }
                openedSources.add(new OpenedSource(
                        u, null, stream, null, null,
                        streamErr.stage, streamErr.summary, streamErr.cause));
            }
        }

        if (!folderUris.isEmpty()) {
            toast("Preparing folder\u2026");
        } else if (big) {
            toast("Preparing file\u2026");
        }

        final Runnable copyTask = () -> {
            final List<Uri> extraFolderUris = new ArrayList<>(folderUris);
            final List<OpenedSource> fileSources = new ArrayList<>(openedSources.size());
            final List<Uri> stagedFileUris = new ArrayList<>();
            File primaryStagedDir = null;
            int failed = 0;
            AttachmentDiagnostic lastDiag = null;
            boolean singleFolderRejected = false;

            try {
                // Finish deferred directory classification & metadata lookup off the UI thread.
                for (OpenedSource src : openedSources) {
                    if (src.readyLocalUri == null
                            && src.stream == null
                            && !ContentResolver.SCHEME_FILE.equalsIgnoreCase(src.source.getScheme())
                            && isDirectoryUri(appContext, activityCr, appCr, src.source)) {
                        extraFolderUris.add(src.source);
                    } else {
                        fileSources.add(src);
                    }
                }

                if (!extraFolderUris.isEmpty()) {
                    for (Uri dirUri : extraFolderUris) {
                        final StagedFolder staged = stageFolderFromUri(
                                appContext, activityCr, appCr, dirUri,
                                pickerMode, intentFlags, MAX_FOLDER_BYTES, isPrivate);
                        if (primaryStagedDir == null && staged.rootDir != null) {
                            primaryStagedDir = staged.rootDir;
                        }
                        stagedFileUris.addAll(staged.fileUris);
                        failed += staged.failed;
                        if (staged.diagnostic != null) {
                            lastDiag = staged.diagnostic;
                        }
                        if (prompt.type == FilePrompt.Type.SINGLE && stagedFileUris.size() > 1) {
                            singleFolderRejected = true;
                            break;
                        }
                    }

                    if (singleFolderRejected) {
                        final AttachmentDiagnostic singleErr = new AttachmentDiagnostic(
                                "FilePicker.folderToSingleInput",
                                pickerMode, extraFolderUris.get(0), intentFlags,
                                "This upload field only accepts a single file, not a folder", null);
                        stagedFileUris.clear();
                        activity.runOnUiThread(() -> deliverOrQueue(
                                prompt, result, types, multiple, isPrivate, pickerMode, intentFlags,
                                stagedFileUris, 1, singleErr));
                        return;
                    }
                }

                for (OpenedSource src : fileSources) {
                    final StreamError err = new StreamError();
                    Uri copy = null;
                    if (src.readyLocalUri != null) {
                        copy = src.readyLocalUri;
                    } else if (ContentResolver.SCHEME_FILE.equalsIgnoreCase(src.source.getScheme())) {
                        copy = copyLocalFileToCache(
                                appContext, activityCr, appCr, src.source, err, isPrivate);
                    } else {
                        ResolvedStream stream = src.stream;
                        if (stream == null) {
                            stream = openBestStreamInternal(appContext, activityCr, src.source, err, true);
                            if (stream == null && activityCr != appCr) {
                                stream = openBestStreamInternal(appContext, appCr, src.source, err, true);
                            }
                        }
                        if (stream != null) {
                            UriMeta meta = queryMeta(activityCr, src.source);
                            if (meta.name == null && meta.size < 0 && activityCr != appCr) {
                                meta = queryMeta(appCr, src.source);
                            }
                            String mime = null;
                            try {
                                mime = activityCr.getType(src.source);
                            } catch (RuntimeException ignored) {
                            }
                            if (mime == null && activityCr != appCr) {
                                try {
                                    mime = appCr.getType(src.source);
                                } catch (RuntimeException ignored) {
                                }
                            }
                            copy = writeStreamToCache(
                                    appContext, stream, meta.name, mime, err, isPrivate);
                        }
                    }
                    if (copy != null) {
                        stagedFileUris.add(copy);
                    } else {
                        failed++;
                        lastDiag = new AttachmentDiagnostic(
                                err.stage != null ? err.stage
                                        : (src.openStage != null ? src.openStage : "openBestStream"),
                                pickerMode, src.source, intentFlags,
                                err.summary != null ? err.summary
                                        : (src.openError != null ? src.openError : "could not open file"),
                                err.cause != null ? err.cause : src.openCause);
                    }
                }
            } finally {
                closeOpenedSources(openedSources);
            }

            final int failedCount = failed;
            final AttachmentDiagnostic diag = lastDiag;
            if (!extraFolderUris.isEmpty() && prompt.type == FilePrompt.Type.FOLDER) {
                final Uri folderFileUri = primaryStagedDir != null ? Uri.fromFile(primaryStagedDir) : null;
                activity.runOnUiThread(() -> deliverFolderOrQueue(
                        prompt, result, types, multiple, isPrivate, pickerMode, intentFlags,
                        folderFileUri, stagedFileUris, failedCount, diag));
            } else if (!extraFolderUris.isEmpty()
                    && prompt.type == FilePrompt.Type.SINGLE
                    && stagedFileUris.size() > 1) {
                final AttachmentDiagnostic singleErr = new AttachmentDiagnostic(
                        "FilePicker.folderToSingleInput",
                        pickerMode, extraFolderUris.get(0), intentFlags,
                        "This upload field only accepts a single file, not a folder", null);
                stagedFileUris.clear();
                activity.runOnUiThread(() -> deliverOrQueue(
                        prompt, result, types, multiple, isPrivate, pickerMode, intentFlags,
                        stagedFileUris, 1, singleErr));
            } else {
                activity.runOnUiThread(() -> deliverOrQueue(
                        prompt, result, types, multiple, isPrivate, pickerMode, intentFlags,
                        stagedFileUris, failedCount, diag));
            }
        };

        try {
            worker.execute(copyTask);
        } catch (RejectedExecutionException e) {
            closeOpenedSources(openedSources);
            completeDismissed(prompt, result);
        }
        return true;
    }

    static void closeOpenedSources(List<OpenedSource> sources) {
        if (sources == null) return;
        for (OpenedSource src : sources) {
            if (src != null && src.stream != null) {
                try {
                    src.stream.close();
                } catch (IOException | RuntimeException ignored) {
                }
            }
        }
    }

    private void deliverOrQueue(FilePrompt prompt, GeckoResult<PromptResponse> result,
                                String[] types, boolean multiple, boolean isPrivate,
                                PickerMode pickerMode, int intentFlags, List<Uri> localUris,
                                int failed, AttachmentDiagnostic diagnostic) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            completeDismissed(prompt, result);
            return;
        }
        if (prompt.isComplete()) {
            return;
        }
        if (!activityResumed || (isPrivate && IncognitoLockController.isLocked(activity))) {
            pendingDelivery = new PendingDelivery(
                    prompt, result, types, multiple, isPrivate, pickerMode,
                    intentFlags, null, localUris, failed, diagnostic);
            return;
        }
        deliver(prompt, result, types, multiple, isPrivate, pickerMode, intentFlags,
                localUris, failed, diagnostic);
    }

    private void deliverFolderOrQueue(FilePrompt prompt, GeckoResult<PromptResponse> result,
                                      String[] types, boolean multiple, boolean isPrivate,
                                      PickerMode pickerMode, int intentFlags, Uri folderUri,
                                      List<Uri> stagedFileUris, int failed,
                                      AttachmentDiagnostic diagnostic) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            completeDismissed(prompt, result);
            return;
        }
        if (prompt.isComplete()) {
            return;
        }
        if (!activityResumed || (isPrivate && IncognitoLockController.isLocked(activity))) {
            pendingDelivery = new PendingDelivery(
                    prompt, result, types, multiple, isPrivate, pickerMode,
                    intentFlags, folderUri, stagedFileUris, failed, diagnostic);
            return;
        }
        deliverFolder(prompt, result, types, multiple, isPrivate, pickerMode, intentFlags,
                folderUri, stagedFileUris, failed, diagnostic);
    }

    private void deliverFolder(FilePrompt prompt, GeckoResult<PromptResponse> result,
                               String[] types, boolean multiple, boolean isPrivate,
                               PickerMode pickerMode, int intentFlags, Uri folderUri,
                               List<Uri> stagedFileUris, int failed,
                               AttachmentDiagnostic diagnostic) {
        if (prompt.isComplete()) return;
        if (folderUri == null || (stagedFileUris.isEmpty() && failed > 0)) {
            final AttachmentDiagnostic report = diagnostic != null
                    ? diagnostic
                    : new AttachmentDiagnostic("attachFolder", pickerMode, folderUri, intentFlags,
                    "No readable folder returned", null);
            showErrorAndFallbackDialog(prompt, result, types, multiple, isPrivate, report);
            return;
        }

        final Context appContext = activity.getApplicationContext();
        try {
            Log.i(TAG, "file picker confirming folder URI scheme=" + folderUri.getScheme());
            result.complete(prompt.confirm(appContext, folderUri));
            if (failed > 0) {
                toast(failed == 1 ? "1 file in folder couldn't be attached"
                        : failed + " files in folder couldn't be attached");
            }
        } catch (RuntimeException primaryError) {
            Log.w(TAG, "FilePrompt.confirm with folder URI failed, trying staged files", primaryError);
            if (!stagedFileUris.isEmpty()) {
                try {
                    result.complete(prompt.confirm(appContext, stagedFileUris.toArray(new Uri[0])));
                    if (failed > 0) {
                        toast(failed == 1 ? "1 file in folder couldn't be attached"
                                : failed + " files in folder couldn't be attached");
                    }
                    return;
                } catch (RuntimeException fallbackError) {
                    Log.w(TAG, "FilePrompt.confirm folder file-list fallback failed", fallbackError);
                }
            }
            final AttachmentDiagnostic report = new AttachmentDiagnostic(
                    "FilePrompt.confirm (folder)", pickerMode, folderUri, intentFlags,
                    primaryError.getClass().getSimpleName(), primaryError);
            showErrorAndFallbackDialog(prompt, result, types, multiple, isPrivate, report);
        }
    }

    private void deliver(FilePrompt prompt, GeckoResult<PromptResponse> result,
                         String[] types, boolean multiple, boolean isPrivate,
                         PickerMode pickerMode, int intentFlags, List<Uri> localUris,
                         int failed, AttachmentDiagnostic diagnostic) {
        if (prompt.isComplete()) return;
        if (localUris.isEmpty()) {
            final AttachmentDiagnostic report = diagnostic != null
                    ? diagnostic
                    : new AttachmentDiagnostic("attach", pickerMode, null, intentFlags,
                    "No readable file returned", null);
            showErrorAndFallbackDialog(prompt, result, types, multiple, isPrivate, report);
            return;
        }

        final Context appContext = activity.getApplicationContext();
        try {
            confirmPromptWithUris(prompt, result, appContext, localUris);
            if (failed > 0) {
                toast(failed == 1 ? "1 file couldn't be attached"
                        : failed + " files couldn't be attached");
            }
        } catch (RuntimeException primaryError) {
            Log.w(TAG, "FilePrompt.confirm with file:// failed, trying UploadFileProvider", primaryError);
            final List<Uri> providerUris = toStagedContentUris(appContext, localUris);
            if (!providerUris.isEmpty()) {
                try {
                    confirmPromptWithUris(prompt, result, appContext, providerUris);
                    if (failed > 0) {
                        toast(failed == 1 ? "1 file couldn't be attached"
                                : failed + " files couldn't be attached");
                    }
                    return;
                } catch (RuntimeException fallbackError) {
                    Log.w(TAG, "FilePrompt.confirm fallback failed", fallbackError);
                    final AttachmentDiagnostic report = new AttachmentDiagnostic(
                            "FilePrompt.confirm (file:// + content:// fallback)",
                            pickerMode, localUris.get(0), intentFlags,
                            fallbackError.getClass().getSimpleName(), fallbackError);
                    showErrorAndFallbackDialog(prompt, result, types, multiple, isPrivate, report);
                    return;
                }
            }
            final AttachmentDiagnostic report = new AttachmentDiagnostic(
                    "FilePrompt.confirm", pickerMode, localUris.get(0), intentFlags,
                    primaryError.getClass().getSimpleName(), primaryError);
            showErrorAndFallbackDialog(prompt, result, types, multiple, isPrivate, report);
        }
    }

    private static void confirmPromptWithUris(FilePrompt prompt, GeckoResult<PromptResponse> result,
                                              Context appContext, List<Uri> uris) {
        Log.i(TAG, "file picker confirming " + uris.size() + " URI(s)");
        if (prompt.type == FilePrompt.Type.MULTIPLE) {
            result.complete(prompt.confirm(appContext, uris.toArray(new Uri[0])));
        } else {
            result.complete(prompt.confirm(appContext, uris.get(0)));
        }
    }

    private static List<Uri> toStagedContentUris(Context appContext, List<Uri> fileUris) {
        final List<Uri> out = new ArrayList<>(fileUris.size());
        final String pkg = appContext.getPackageName();
        for (Uri u : fileUris) {
            if (!ContentResolver.SCHEME_FILE.equalsIgnoreCase(u.getScheme()) || u.getPath() == null) {
                continue;
            }
            try {
                final File f = new File(u.getPath());
                final Uri contentUri = UploadFileProvider.uriForStagedFile(appContext, f);
                appContext.grantUriPermission(pkg, contentUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                out.add(contentUri);
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "could not expose staged file via UploadFileProvider", e);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------
    // Interactive Error & Fallback Recovery Dialog
    // ------------------------------------------------------------------

    private void showErrorAndFallbackDialog(final FilePrompt prompt,
                                            final GeckoResult<PromptResponse> result,
                                            final String[] types,
                                            final boolean multiple,
                                            final boolean isPrivate,
                                            final AttachmentDiagnostic diagnostic) {
        if (activity.isFinishing() || activity.isDestroyed() || prompt.isComplete()) {
            completeDismissed(prompt, result);
            return;
        }
        if (isPrivate && IncognitoLockController.isLocked(activity)) {
            completeDismissed(prompt, result);
            return;
        }

        final String reportText = diagnostic.formatReport(activity.getApplicationContext());
        final Dialog dialog = createGlassDialog();
        final LinearLayout root = dialogContainer();
        final boolean[] handedOff = {false};

        root.addView(dialogTitleView(prompt.type == FilePrompt.Type.FOLDER
                ? "Couldn't attach folder" : "Couldn't attach file"));

        final TextView subtitle = new TextView(activity);
        final String subtitleText;
        if (diagnostic.pickerMode == PickerMode.OPEN_DOCUMENT_TREE
                || prompt.type == FilePrompt.Type.FOLDER) {
            subtitleText = diagnostic.isSecurityError()
                    ? "Android denied permission to read that folder. Note that Android blocks selecting "
                    + "the top-level Internal Storage or Download folder itself \u2014 pick a subfolder "
                    + "inside Download or Documents instead."
                    : "The selected folder couldn't be attached ("
                    + (diagnostic.summary != null ? diagnostic.summary : "error")
                    + "). Try picking another folder below.";
        } else if (diagnostic.isDownloadsProviderSecurityError()) {
            subtitleText = diagnostic.causeMentionsMediaUri()
                    ? "Android's Downloads/Recent picker couldn't read that media file "
                    + "(system Downloads provider permission bug).\n\n"
                    + "Use Photo Picker below, choose another Gallery/File Manager app, or in "
                    + "System Files open \u2630 and pick from Images or Internal storage \u2192 Download."
                    : "Android's Downloads/Recent picker denied permission to read that file.\n\n"
                    + "Try Photo Picker, another app, or browse Internal storage \u2192 Download instead of Downloads/Recent.";
        } else if (diagnostic.isSecurityError()) {
            subtitleText = "Android denied permission to read the selected file from that picker. "
                    + "Try a fallback picker below or copy the details.";
        } else {
            subtitleText = "The selected file couldn't be attached ("
                    + (diagnostic.summary != null ? diagnostic.summary : "error")
                    + "). Try a fallback picker below or copy the details.";
        }
        subtitle.setText(subtitleText);
        subtitle.setTextColor(0xCCFFFFFF);
        subtitle.setTextSize(13f);
        subtitle.setPadding(0, dp(4), 0, dp(10));
        root.addView(subtitle);

        pendingPrompt = prompt;
        pendingResult = result;
        pendingTypes = types;
        pendingMultiple = multiple;
        pendingIsPrivate = isPrivate;
        activeDialogHandedOff = handedOff;

        final List<SourceOption> fallbacks = buildFallbackOptions(
                prompt, result, types, multiple, isPrivate, diagnostic, handedOff);
        for (int i = 0; i < fallbacks.size(); i++) {
            final SourceOption opt = fallbacks.get(i);
            final TextView btn = chipButton(opt.label, i == 0 ? dp(2) : dp(8));
            btn.setOnClickListener(v -> {
                opt.action.run();
                if (opt.dismissDialog) dialog.dismiss();
            });
            root.addView(btn);
        }

        final TextView detailsLabel = new TextView(activity);
        detailsLabel.setText("Diagnostic details");
        detailsLabel.setTextColor(0x99FFFFFF);
        detailsLabel.setTextSize(12f);
        detailsLabel.setPadding(0, dp(12), 0, dp(4));
        root.addView(detailsLabel);

        final TextView detailsText = new TextView(activity);
        detailsText.setText(reportText);
        detailsText.setTextIsSelectable(true);
        detailsText.setTypeface(Typeface.MONOSPACE);
        detailsText.setTextSize(10f);
        detailsText.setTextColor(0xDDFFFFFF);
        final int boxPad = dp(10);
        detailsText.setPadding(boxPad, boxPad, boxPad, boxPad);

        final ScrollView detailsScroll = new ScrollView(activity);
        detailsScroll.setBackgroundColor(0x44000000);
        detailsScroll.addView(detailsText, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        final LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(130));
        root.addView(detailsScroll, slp);

        final LinearLayout bottomRow = new LinearLayout(activity);
        bottomRow.setOrientation(LinearLayout.HORIZONTAL);
        final LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(12);

        final TextView cancel = new TextView(activity);
        cancel.setText("Cancel");
        cancel.setTextColor(0xFFFFFFFF);
        cancel.setTextSize(14f);
        cancel.setGravity(Gravity.CENTER);
        cancel.setBackgroundResource(R.drawable.bg_glass_button);
        cancel.setClickable(true);
        cancel.setFocusable(true);
        cancel.setOnClickListener(v -> dialog.dismiss());
        final LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, dp(44), 1f);
        clp.setMarginEnd(dp(6));
        bottomRow.addView(cancel, clp);

        final TextView copy = new TextView(activity);
        copy.setText("Copy details");
        copy.setTextColor(0xFFFFFFFF);
        copy.setTextSize(14f);
        copy.setGravity(Gravity.CENTER);
        copy.setBackgroundResource(R.drawable.bg_glass_button);
        copy.setClickable(true);
        copy.setFocusable(true);
        copy.setOnClickListener(v -> {
            final ClipboardManager cm = (ClipboardManager)
                    activity.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("attachment_error", reportText));
            }
            toast("Error details copied");
        });
        final LinearLayout.LayoutParams colp = new LinearLayout.LayoutParams(0, dp(44), 1f);
        colp.setMarginStart(dp(6));
        bottomRow.addView(copy, colp);

        root.addView(bottomRow, blp);

        final ScrollView outerScroll = new ScrollView(activity);
        outerScroll.setVerticalScrollBarEnabled(false);
        outerScroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        dialog.setContentView(outerScroll);
        dialog.setOnDismissListener(d -> {
            activeDialogs.remove(dialog);
            if (activeDialogHandedOff == handedOff) activeDialogHandedOff = null;
            if (!handedOff[0]) {
                clearPendingRefs();
                completeDismissed(prompt, result);
            }
        });
        dialog.setOnCancelListener(d -> {
            if (!handedOff[0]) {
                clearPendingRefs();
                completeDismissed(prompt, result);
            }
        });
        showTrackedDialog(dialog, 0.92f);
    }

    void showStandaloneDropError(final AttachmentDiagnostic diagnostic) {
        if (activity.isFinishing() || activity.isDestroyed() || diagnostic == null) return;

        final String reportText = diagnostic.formatReport(activity.getApplicationContext());
        final Dialog dialog = createGlassDialog();
        final LinearLayout root = dialogContainer();
        root.addView(dialogTitleView("Couldn't drop file"));

        final TextView subtitle = new TextView(activity);
        if (diagnostic.isDownloadsProviderSecurityError()) {
            subtitle.setText(
                    "Android's Downloads/Recent provider denied permission to read the dropped file.\n\n"
                    + "Try dragging from Gallery/Photos or Internal storage \u2192 Download, or tap the "
                    + "page's upload button to use Photo Picker.");
        } else {
            subtitle.setText("The dropped file couldn't be read ("
                    + (diagnostic.summary != null ? diagnostic.summary : "error")
                    + "). Try using the site's upload button or copy the details below.");
        }
        subtitle.setTextColor(0xCCFFFFFF);
        subtitle.setTextSize(13f);
        subtitle.setPadding(0, dp(4), 0, dp(10));
        root.addView(subtitle);

        final String downloadsSettingsPkg = diagnostic.isDownloadsProviderSecurityError()
                ? findSystemDownloadsSettingsPackage() : null;
        if (downloadsSettingsPkg != null) {
            final TextView permBtn = chipButton("System Downloads app permissions", dp(2));
            permBtn.setOnClickListener(v -> openAppSettingsPackage(downloadsSettingsPkg));
            root.addView(permBtn);
        }

        final TextView detailsLabel = new TextView(activity);
        detailsLabel.setText("Diagnostic details");
        detailsLabel.setTextColor(0x99FFFFFF);
        detailsLabel.setTextSize(12f);
        detailsLabel.setPadding(0, dp(12), 0, dp(4));
        root.addView(detailsLabel);

        final TextView detailsText = new TextView(activity);
        detailsText.setText(reportText);
        detailsText.setTextIsSelectable(true);
        detailsText.setTypeface(Typeface.MONOSPACE);
        detailsText.setTextSize(10f);
        detailsText.setTextColor(0xDDFFFFFF);
        final int boxPad = dp(10);
        detailsText.setPadding(boxPad, boxPad, boxPad, boxPad);

        final ScrollView detailsScroll = new ScrollView(activity);
        detailsScroll.setBackgroundColor(0x44000000);
        detailsScroll.addView(detailsText, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        final LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(130));
        root.addView(detailsScroll, slp);

        final LinearLayout bottomRow = new LinearLayout(activity);
        bottomRow.setOrientation(LinearLayout.HORIZONTAL);
        final LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(12);

        final TextView closeBtn = new TextView(activity);
        closeBtn.setText("Close");
        closeBtn.setTextColor(0xFFFFFFFF);
        closeBtn.setTextSize(14f);
        closeBtn.setGravity(Gravity.CENTER);
        closeBtn.setBackgroundResource(R.drawable.bg_glass_button);
        closeBtn.setClickable(true);
        closeBtn.setFocusable(true);
        closeBtn.setOnClickListener(v -> dialog.dismiss());
        final LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, dp(44), 1f);
        clp.setMarginEnd(dp(6));
        bottomRow.addView(closeBtn, clp);

        final TextView copyBtn = new TextView(activity);
        copyBtn.setText("Copy details");
        copyBtn.setTextColor(0xFFFFFFFF);
        copyBtn.setTextSize(14f);
        copyBtn.setGravity(Gravity.CENTER);
        copyBtn.setBackgroundResource(R.drawable.bg_glass_button);
        copyBtn.setClickable(true);
        copyBtn.setFocusable(true);
        copyBtn.setOnClickListener(v -> {
            final ClipboardManager cm = (ClipboardManager)
                    activity.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("attachment_error", reportText));
            }
            toast("Error details copied");
        });
        final LinearLayout.LayoutParams colp = new LinearLayout.LayoutParams(0, dp(44), 1f);
        colp.setMarginStart(dp(6));
        bottomRow.addView(copyBtn, colp);

        root.addView(bottomRow, blp);

        final ScrollView outerScroll = new ScrollView(activity);
        outerScroll.setVerticalScrollBarEnabled(false);
        outerScroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        dialog.setContentView(outerScroll);
        dialog.setOnDismissListener(d -> activeDialogs.remove(dialog));
        showTrackedDialog(dialog, 0.92f);
    }

    private List<SourceOption> buildFallbackOptions(final FilePrompt prompt,
                                                    final GeckoResult<PromptResponse> result,
                                                    final String[] types,
                                                    final boolean multiple,
                                                    final boolean isPrivate,
                                                    final AttachmentDiagnostic diagnostic,
                                                    final boolean[] handedOff) {
        final List<SourceOption> out = new ArrayList<>();
        final PickerMode failedMode = diagnostic.pickerMode;
        if (prompt.type == FilePrompt.Type.FOLDER) {
            if (canResolve(buildOpenDocumentTreeIntent())) {
                out.add(new SourceOption("Choose another folder (System Files)", () -> {
                    handedOff[0] = true;
                    if (!launchFolderPicker(prompt, result, isPrivate)) {
                        toast("Folder picker unavailable");
                        completeDismissed(prompt, result);
                    }
                }));
            }
            return out;
        }
        final boolean downloadsBug = diagnostic.isDownloadsProviderSecurityError();
        final boolean canPhotoPicker = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && (UploadFiles.allowsImage(types) || UploadFiles.allowsVideo(types))
                && canResolve(buildPhotoPickerIntent(types, multiple));

        final SourceOption photoPickerOption = canPhotoPicker
                ? new SourceOption(
                failedMode == PickerMode.PICK_IMAGES
                        ? "Retry Photo Picker"
                        : "Use Photo Picker (Photos & videos)",
                () -> {
                    handedOff[0] = true;
                    if (!launchPickerMode(prompt, result, types, multiple, isPrivate, PickerMode.PICK_IMAGES)) {
                        toast("Photo Picker unavailable");
                        completeDismissed(prompt, result);
                    }
                })
                : null;

        final boolean prioritizePhotoPicker = photoPickerOption != null
                && (downloadsBug || UploadFiles.isVisualMediaOnly(types));
        if (prioritizePhotoPicker) {
            out.add(photoPickerOption);
        }

        if (downloadsBug && canResolve(buildOpenDocumentIntent(types, multiple))) {
            if (diagnostic.causeMentionsImage() && UploadFiles.allowsImage(types)) {
                out.add(new SourceOption("System Files \u2014 Images folder", () -> {
                    handedOff[0] = true;
                    if (!launchOpenDocument(prompt, result, types, multiple, isPrivate,
                            mediaDocumentsRootUri("images_root"))) {
                        toast("System Files app unavailable");
                        completeDismissed(prompt, result);
                    }
                }));
            } else if (diagnostic.causeMentionsVideo() && UploadFiles.allowsVideo(types)) {
                out.add(new SourceOption("System Files \u2014 Videos folder", () -> {
                    handedOff[0] = true;
                    if (!launchOpenDocument(prompt, result, types, multiple, isPrivate,
                            mediaDocumentsRootUri("videos_root"))) {
                        toast("System Files app unavailable");
                        completeDismissed(prompt, result);
                    }
                }));
            }
            out.add(new SourceOption("System Files \u2014 Internal Storage (Download)", () -> {
                handedOff[0] = true;
                if (!launchOpenDocument(prompt, result, types, multiple, isPrivate,
                        externalDownloadDocumentUri())) {
                    toast("System Files app unavailable");
                    completeDismissed(prompt, result);
                }
            }));
        } else if (canResolve(buildOpenDocumentIntent(types, multiple))) {
            final String label = failedMode == PickerMode.OPEN_DOCUMENT
                    ? "Retry System Files (SAF)" : "Try System Files (SAF)";
            out.add(new SourceOption(label, () -> {
                handedOff[0] = true;
                if (!launchOpenDocument(prompt, result, types, multiple, isPrivate,
                        defaultInitialDocumentUri(types))) {
                    toast("System Files app unavailable");
                    completeDismissed(prompt, result);
                }
            }));
        }

        if (!prioritizePhotoPicker && photoPickerOption != null) {
            out.add(photoPickerOption);
        }

        if (failedMode != PickerMode.GALLERY_PICK && canResolve(buildGalleryPickIntent(types, multiple))) {
            out.add(new SourceOption("Gallery / Media Picker", () -> {
                handedOff[0] = true;
                if (!launchPickerMode(prompt, result, types, multiple, isPrivate, PickerMode.GALLERY_PICK)) {
                    toast("Gallery picker unavailable");
                    completeDismissed(prompt, result);
                }
            }));
        }

        if (failedMode != PickerMode.SYSTEM_CHOOSER && canResolve(buildGetContentIntent(types, multiple))) {
            out.add(new SourceOption("Choose another app (Gallery, File Manager)", () -> {
                handedOff[0] = true;
                if (!launchPickerMode(prompt, result, types, multiple, isPrivate, PickerMode.SYSTEM_CHOOSER)) {
                    toast("No file chooser available");
                    completeDismissed(prompt, result);
                }
            }));
        }

        if (failedMode != PickerMode.GET_CONTENT && canResolve(buildGetContentIntent(types, multiple))) {
            out.add(new SourceOption("Try File Chooser (Direct)", () -> {
                handedOff[0] = true;
                if (!launchPickerMode(prompt, result, types, multiple, isPrivate, PickerMode.GET_CONTENT)) {
                    toast("No file chooser available");
                    completeDismissed(prompt, result);
                }
            }));
        }

        if (multiple && canResolve(buildOpenDocumentTreeIntent())) {
            out.add(new SourceOption("Browse folder (all files inside)", () -> {
                handedOff[0] = true;
                if (!launchFolderPicker(prompt, result, isPrivate)) {
                    toast("Folder picker unavailable");
                    completeDismissed(prompt, result);
                }
            }));
        }

        if (downloadsBug) {
            final String sysPkg = findSystemDownloadsSettingsPackage();
            if (sysPkg != null) {
                out.add(new SourceOption("System Downloads app permissions", false,
                        () -> openAppSettingsPackage(sysPkg)));
            }
        }

        return out;
    }

    private String findSystemDownloadsSettingsPackage() {
        final PackageManager pm = activity.getPackageManager();
        final String[] candidates = new String[]{
                "com.android.providers.downloads",
                "com.google.android.documentsui",
                "com.android.documentsui"
        };
        for (String pkg : candidates) {
            try {
                pm.getPackageInfo(pkg, 0);
                final Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", pkg, null));
                if (intent.resolveActivity(pm) != null) {
                    return pkg;
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private void openAppSettingsPackage(String packageName) {
        try {
            startActivitySettings(packageName);
        } catch (Exception e) {
            toast("Could not open system Downloads app settings");
        }
    }

    private void startActivitySettings(String packageName) {
        final Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", packageName, null));
        activity.startActivity(intent);
    }

    // ------------------------------------------------------------------
    // Glass dialog helpers
    // ------------------------------------------------------------------

    private Dialog createGlassDialog() {
        final Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        return dialog;
    }

    private void showTrackedDialog(Dialog dialog, float widthFraction) {
        final Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setDimAmount(0.7f);
            DialogFit.fitAndFollow(activity, dialog, widthFraction, 0f, null);
        }
        activeDialogs.add(dialog);
        dialog.show();
    }

    private LinearLayout dialogContainer() {
        final LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.bg_glass_dialog);
        final int pad = dp(20);
        root.setPadding(pad, pad, pad, pad);
        return root;
    }

    private TextView dialogTitleView(String title) {
        final TextView tv = new TextView(activity);
        tv.setText(title);
        tv.setTextColor(0xFFFFFFFF);
        tv.setTextSize(17f);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setPadding(0, 0, 0, dp(8));
        return tv;
    }

    private TextView chipButton(String label, int topMarginPx) {
        final TextView tv = new TextView(activity);
        tv.setText(label);
        tv.setTextColor(0xFFFFFFFF);
        tv.setTextSize(14f);
        tv.setGravity(Gravity.CENTER);
        tv.setBackgroundResource(R.drawable.bg_chip);
        tv.setClickable(true);
        tv.setFocusable(true);
        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        lp.topMargin = topMarginPx;
        tv.setLayoutParams(lp);
        return tv;
    }

    private TextView actionButton(String label, int topMarginPx) {
        final TextView tv = new TextView(activity);
        tv.setText(label);
        tv.setTextColor(0xFFFFFFFF);
        tv.setTextSize(14f);
        tv.setGravity(Gravity.CENTER);
        tv.setBackgroundResource(R.drawable.bg_glass_button);
        tv.setClickable(true);
        tv.setFocusable(true);
        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        lp.topMargin = topMarginPx;
        tv.setLayoutParams(lp);
        return tv;
    }

    private int dp(int v) {
        return BrowserDialogs.dp(activity, v);
    }

    private static void completeDismissed(FilePrompt prompt, GeckoResult<PromptResponse> result) {
        try {
            if (!prompt.isComplete()) {
                result.complete(prompt.dismiss());
            }
        } catch (RuntimeException ignored) {
        }
    }

    private void clearPendingRefs() {
        pendingPrompt = null;
        pendingResult = null;
        pendingTypes = null;
        pendingMultiple = false;
        pendingIsPrivate = false;
        pendingPickerMode = null;
        pendingImageFile = null;
        pendingImageUri = null;
        pendingVideoFile = null;
        pendingVideoUri = null;
    }

    void destroy() {
        dismissPending();
        worker.shutdownNow();
    }

    void dismissPending() {
        for (Dialog d : new ArrayList<>(activeDialogs)) {
            try {
                if (d.isShowing()) d.dismiss();
            } catch (Exception ignored) {
            }
        }
        activeDialogs.clear();

        final FilePrompt prompt = pendingPrompt;
        final GeckoResult<PromptResponse> result = pendingResult;
        deleteQuietly(pendingImageFile);
        deleteQuietly(pendingVideoFile);
        clearPendingRefs();

        final PendingPermissionRequest permReq = pendingPermissionRequest;
        pendingPermissionRequest = null;
        if (permReq != null) completeDismissed(permReq.prompt, permReq.result);

        final PendingDelivery queued = pendingDelivery;
        pendingDelivery = null;
        if (queued != null) completeDismissed(queued.prompt, queued.result);

        if (prompt != null && result != null) completeDismissed(prompt, result);
    }

    // ------------------------------------------------------------------
    // Cache copies for GeckoView FilePrompt (requires readable POSIX paths)
    // ------------------------------------------------------------------

    private static File uploadRoot(Context context) {
        return new File(context.getCacheDir(), UPLOAD_DIR);
    }

    static File uploadRoot(Context context, boolean isPrivate) {
        final File base = uploadRoot(context);
        return isPrivate ? new File(base, PRIVATE_SUBDIR) : base;
    }

    private static File privateCaptureRoot(Context context) {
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
                                    StreamError errOut) {
        return copyLocalFileToCache(context, activityCr, appCr, source, errOut, false);
    }

    static Uri copyLocalFileToCache(Context context, ContentResolver activityCr,
                                    ContentResolver appCr, Uri source,
                                    StreamError errOut, boolean isPrivate) {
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
            ResolvedStream stream = openBestStreamInternal(context, activityCr, source, errOut, true);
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

    static Uri writeStreamToCache(Context context, ResolvedStream resolved,
                                  String rawName, String fallbackMime,
                                  StreamError errOut) {
        return writeStreamToCache(context, resolved, rawName, fallbackMime, errOut, false);
    }

    static Uri writeStreamToCache(Context context, ResolvedStream resolved,
                                  String rawName, String fallbackMime,
                                  StreamError errOut, boolean isPrivate) {
        File dir = null;
        try (ResolvedStream stream = resolved) {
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

    private static final int MAX_FOLDER_DEPTH = 32;
    private static final int MAX_FOLDER_FILES = 2000;
    private static final long MAX_FOLDER_BYTES = 512L * 1024 * 1024;

    static final class StagedFolder {
        final File rootDir;
        final List<Uri> fileUris;
        final List<String> fileMimes;
        final int failed;
        final AttachmentDiagnostic diagnostic;

        StagedFolder(File rootDir, List<Uri> fileUris, List<String> fileMimes,
                     int failed, AttachmentDiagnostic diagnostic) {
            this.rootDir = rootDir;
            this.fileUris = fileUris;
            this.fileMimes = fileMimes;
            this.failed = failed;
            this.diagnostic = diagnostic;
        }
    }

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

    static boolean isDirectoryUri(Context context, ContentResolver cr1, ContentResolver cr2, Uri u) {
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

    static StagedFolder stageFolderFromUri(Context appContext, ContentResolver activityCr,
                                           ContentResolver appCr, Uri sourceUri,
                                           PickerMode mode, int intentFlags,
                                           long maxTotalBytes) {
        return stageFolderFromUri(appContext, activityCr, appCr, sourceUri, mode, intentFlags,
                maxTotalBytes, false);
    }

    static StagedFolder stageFolderFromUri(Context appContext, ContentResolver activityCr,
                                           ContentResolver appCr, Uri sourceUri,
                                           PickerMode mode, int intentFlags,
                                           long maxTotalBytes, boolean isPrivate) {
        final List<Uri> fileUris = new ArrayList<>();
        final List<String> fileMimes = new ArrayList<>();
        final StreamError err = new StreamError();

        if (sourceUri == null) {
            return new StagedFolder(null, fileUris, fileMimes, 1,
                    new AttachmentDiagnostic("stageFolder", mode, null, intentFlags,
                            "null folder URI", null));
        }

        if (ContentResolver.SCHEME_FILE.equalsIgnoreCase(sourceUri.getScheme())) {
            final String path = sourceUri.getPath();
            final File srcDir = path != null ? new File(path) : null;
            if (srcDir == null || !srcDir.isDirectory() || isRestrictedLocalFile(appContext, srcDir)) {
                return new StagedFolder(null, fileUris, fileMimes, 1,
                        new AttachmentDiagnostic("stageLocalDirectory", mode, sourceUri, intentFlags,
                                "restricted or unreadable folder", null));
            }
            final File batchDir = new File(uploadRoot(appContext, isPrivate), UUID.randomUUID().toString());
            final File stagedDir = new File(batchDir, UploadFiles.safeFileName(srcDir.getName()));
            if (!stagedDir.mkdirs() && !stagedDir.isDirectory()) {
                return new StagedFolder(null, fileUris, fileMimes, 1,
                        new AttachmentDiagnostic("stageLocalDirectory", mode, sourceUri, intentFlags,
                                "cache dir unavailable", null));
            }
            final long[] bytesUsed = {0L};
            final int[] failed = {0};
            final Set<String> visitedCanon = new HashSet<>();
            copyLocalDirRecursive(appContext, srcDir, stagedDir, 0, maxTotalBytes,
                    bytesUsed, visitedCanon, fileUris, fileMimes, failed, err);
            final AttachmentDiagnostic diag = err.cause != null || err.summary != null
                    ? new AttachmentDiagnostic(
                    err.stage != null ? err.stage : "stageLocalDirectory",
                    mode, sourceUri, intentFlags,
                    err.summary != null ? err.summary : "could not copy folder",
                    err.cause)
                    : null;
            return new StagedFolder(stagedDir, fileUris, fileMimes, failed[0], diag);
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
                return new StagedFolder(null, fileUris, fileMimes, 1,
                        new AttachmentDiagnostic("DocumentsContract.getTreeDocumentId", mode,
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
                return new StagedFolder(null, fileUris, fileMimes, 1,
                        new AttachmentDiagnostic("stageDocumentTree", mode, sourceUri, intentFlags,
                                "cache dir unavailable", null));
            }
            final long[] bytesUsed = {0L};
            final int[] failed = {0};
            final Set<String> visitedDocIds = new HashSet<>();
            visitedDocIds.add(rootDocId);
            copyTreeRecursive(appContext, activityCr, appCr, sourceUri, rootDocId, stagedDir,
                    0, maxTotalBytes, bytesUsed, visitedDocIds, fileUris, fileMimes, failed, err);
            final AttachmentDiagnostic diag = err.cause != null || err.summary != null
                    ? new AttachmentDiagnostic(
                    err.stage != null ? err.stage : "stageDocumentTree",
                    mode, sourceUri, intentFlags,
                    err.summary != null ? err.summary : "could not read folder",
                    err.cause)
                    : null;
            return new StagedFolder(stagedDir, fileUris, fileMimes, failed[0], diag);
        }

        // Non-tree document directory URI (e.g., returned by a file manager or drag-and-drop)
        String docId = null;
        try {
            docId = DocumentsContract.getDocumentId(sourceUri);
        } catch (RuntimeException ignored) {
        }
        if (docId == null || sourceUri.getAuthority() == null) {
            return new StagedFolder(null, fileUris, fileMimes, 1,
                    new AttachmentDiagnostic("stageDocumentDirectory", mode, sourceUri, intentFlags,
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
            return new StagedFolder(null, fileUris, fileMimes, 1,
                    new AttachmentDiagnostic(
                            err.stage != null ? err.stage : "DocumentsContract.queryChildren",
                            mode, sourceUri, intentFlags,
                            err.summary != null ? err.summary
                                    : "Permission denied for folder; use Browse folder instead",
                            err.cause));
        }

        final File batchDir = new File(uploadRoot(appContext, isPrivate), UUID.randomUUID().toString());
        final File stagedDir = new File(batchDir, UploadFiles.safeFileName(folderName));
        if (!stagedDir.mkdirs() && !stagedDir.isDirectory()) {
            return new StagedFolder(null, fileUris, fileMimes, 1,
                    new AttachmentDiagnostic("stageDocumentDirectory", mode, sourceUri, intentFlags,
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
            ResolvedStream stream = openBestStreamInternal(appContext, activityCr, childUri, err);
            if (stream == null && activityCr != appCr) {
                stream = openBestStreamInternal(appContext, appCr, childUri, err);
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
        final AttachmentDiagnostic diag = err.cause != null || err.summary != null
                ? new AttachmentDiagnostic(
                err.stage != null ? err.stage : "stageDocumentDirectory",
                mode, sourceUri, intentFlags, err.summary, err.cause)
                : null;
        return new StagedFolder(stagedDir, fileUris, fileMimes, failed, diag);
    }

    private static void copyLocalDirRecursive(Context appContext, File srcDir, File destDir,
                                              int depth, long maxTotalBytes, long[] bytesUsed,
                                              Set<String> visitedCanon, List<Uri> fileUris,
                                              List<String> fileMimes, int[] failed,
                                              StreamError errOut) {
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
                                          int[] failed, StreamError errOut) {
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
                ResolvedStream stream = openBestStreamInternal(appContext, activityCr, childDocUri, errOut);
                if (stream == null && activityCr != appCr) {
                    stream = openBestStreamInternal(appContext, appCr, childDocUri, errOut);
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
                                                 Uri childrenUri, StreamError errOut) {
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
                                                       String[] cols, StreamError errOut) {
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

    private static File writeStreamIntoDirectory(File destDir, ResolvedStream resolved,
                                                 String rawName, String fallbackMime,
                                                 StreamError errOut) {
        File out = null;
        try (ResolvedStream stream = resolved) {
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

    private static final long MAX_STAGED_FILE_BYTES = 512L * 1024 * 1024;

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

    static final class UriMeta {
        final String name;
        final long size;

        UriMeta(String name, long size) {
            this.name = name;
            this.size = size;
        }
    }

    static UriMeta queryMeta(ContentResolver cr, Uri uri) {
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
        return new UriMeta(name, size);
    }

    // ------------------------------------------------------------------
    // Shared stream helper (also used by ExtensionsActivity for .xpi / JSON)
    // ------------------------------------------------------------------

    static ResolvedStream openBestStream(Context context, ContentResolver cr, Uri source) {
        return openBestStream(context, cr, source, null);
    }

    static ResolvedStream openBestStream(Context context, ContentResolver cr, Uri source, String[] errOut) {
        final StreamError err = new StreamError();
        final ResolvedStream resolved = openBestStreamInternal(context, cr, source, err);
        if (resolved == null && errOut != null && err.summary != null) {
            errOut[0] = err.summary;
        }
        return resolved;
    }

    static ResolvedStream openBestStreamInternal(Context context, ContentResolver cr, Uri source,
                                                 StreamError errOut) {
        return openBestStreamInternal(context, cr, source, errOut, true);
    }

    static ResolvedStream openBestStreamInternal(Context context, ContentResolver cr, Uri source,
                                                 StreamError errOut, boolean allowDataQuery) {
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
            if (direct != null) return new ResolvedStream(direct, null, null);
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
                                return new ResolvedStream(in,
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
                return new ResolvedStream(new ParcelFileDescriptor.AutoCloseInputStream(pfd), null, null);
            }
        } catch (Throwable e) {
            if (errOut != null) errOut.record("ContentResolver.openFileDescriptor", e);
            Log.w(TAG, "openFileDescriptor failed: " + e.getClass().getSimpleName());
        }

        if (allowDataQuery) {
            final ResolvedStream localFallback = tryReadableLocalPathFallback(context, cr, source);
            if (localFallback != null) {
                return localFallback;
            }
        }

        return null;
    }

    private static ResolvedStream tryReadableLocalPathFallback(Context context, ContentResolver cr,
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
            final ResolvedStream rs = openLocalPathIfReadable(context, docId.substring(4));
            if (rs != null) return rs;
        }
        Cursor c = null;
        try {
            c = cr.query(source, new String[]{"_data"}, null, null, null);
            if (c != null && c.moveToFirst() && !c.isNull(0)) {
                final ResolvedStream rs = openLocalPathIfReadable(context, c.getString(0));
                if (rs != null) return rs;
            }
        } catch (RuntimeException ignored) {
        } finally {
            if (c != null) c.close();
        }
        return null;
    }

    private static ResolvedStream openLocalPathIfReadable(Context context, String path) {
        if (path == null || path.isEmpty()) return null;
        try {
            final File f = new File(path);
            if (isRestrictedLocalFile(context, f)) return null;
            if (f.isFile() && f.canRead()) {
                return new ResolvedStream(new FileInputStream(f), null, null);
            }
        } catch (IOException | SecurityException ignored) {
        }
        return null;
    }

    static final class ResolvedStream implements AutoCloseable {
        final InputStream inputStream;
        final String mimeType;
        private final AssetFileDescriptor afd;

        ResolvedStream(InputStream inputStream, String mimeType, AssetFileDescriptor afd) {
            this.inputStream = inputStream;
            this.mimeType = mimeType;
            this.afd = afd;
        }

        @Override
        public void close() throws IOException {
            try {
                inputStream.close();
            } finally {
                if (afd != null) afd.close();
            }
        }
    }

    // ------------------------------------------------------------------
    // Temporary capture & upload cleanup
    // ------------------------------------------------------------------

    private static File createCaptureFile(Context context, String fileName, boolean isPrivate)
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

    private void deleteOldUploads() {
        final Context appContext = activity.getApplicationContext();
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

    private static void deleteQuietly(File f) {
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

    private void toast(String message) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
    }
}
