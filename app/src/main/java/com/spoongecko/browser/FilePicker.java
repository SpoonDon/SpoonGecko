package com.spoongecko.browser;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.AssetFileDescriptor;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;
import android.widget.Toast;

import org.mozilla.geckoview.GeckoPreferenceController;
import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoSession.PromptDelegate.FilePrompt;
import org.mozilla.geckoview.GeckoSession.PromptDelegate.PromptResponse;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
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
 *  - Delegates dialog UI to {@link FilePickerDialogs}, intent creation to {@link FilePickerIntents},
 *    and cache staging / SAF tree traversal / stream opening to {@link FilePickerStorage}.
 */
final class FilePicker {

    private static final String TAG = "SpoonGecko";
    private static final String PICKER_GATE_PREF = "browser.disable_pickers_background_tabs";
    private static volatile boolean pickerGateRelaxed;

    private static final int REQ_BASE = 0x7110;
    private static final int SLOTS = 16;
    private static final int REQ_CAPTURE_PERM = 0x7120;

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
    private final FilePickerDialogs dialogs;
    private final ExecutorService worker;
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

    private static final class PendingPermissionRequest {
        final FilePrompt prompt;
        final GeckoResult<PromptResponse> result;
        final String[] types;
        final boolean multiple;
        final boolean isPrivate;
        final int captureCategory;

        PendingPermissionRequest(FilePrompt prompt, GeckoResult<PromptResponse> result,
                                 String[] types, boolean multiple, boolean isPrivate,
                                 int captureCategory) {
            this.prompt = prompt;
            this.result = result;
            this.types = types;
            this.multiple = multiple;
            this.isPrivate = isPrivate;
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

    static final class UriMeta {
        final String name;
        final long size;

        UriMeta(String name, long size) {
            this.name = name;
            this.size = size;
        }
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

    FilePicker(Activity activity) {
        this.activity = activity;
        this.dialogs = new FilePickerDialogs(this, activity);
        final ThreadPoolExecutor exec = new ThreadPoolExecutor(
                1, 1, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
            final Thread t = new Thread(r, "spoongecko-upload");
            t.setDaemon(true);
            return t;
        });
        exec.allowCoreThreadTimeOut(true);
        this.worker = exec;
        this.lastCleanupMs = SystemClock.elapsedRealtime();
        final Context appContext = activity.getApplicationContext();
        worker.execute(() -> FilePickerStorage.deleteOldUploads(appContext));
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
        dialogs.handoffAndDismissAll();
        FilePickerStorage.deleteQuietly(pendingImageFile);
        FilePickerStorage.deleteQuietly(pendingVideoFile);
        clearPendingRefs();
        deliverOrQueue(prompt, result, types, multiple, isPrivate, PickerMode.DRAG_DROP, 0,
                localUris, failed, diagnostic);
        return true;
    }

    void showStandaloneDropError(AttachmentDiagnostic diagnostic) {
        dialogs.showStandaloneDropError(diagnostic);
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
            final Context appContext = activity.getApplicationContext();
            try {
                worker.execute(() -> FilePickerStorage.deleteOldUploads(appContext));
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
        final String[] types = UploadFiles.acceptedTypes(
                prompt.mimeTypes, FilePickerIntents.platformResolver());

        if (prompt.capture != FilePrompt.Capture.NONE) {
            final int category = UploadFiles.captureCategory(types);
            final String neededPerm = permissionForCapture(category);
            if (neededPerm != null && !hasPermission(neededPerm)) {
                pendingPermissionRequest = new PendingPermissionRequest(
                        prompt, result, types, multiple, isPrivate, category);
                activity.requestPermissions(new String[]{neededPerm}, REQ_CAPTURE_PERM);
                return result;
            }
            if (launchDirectCapture(prompt, result, types, multiple, isPrivate, category)) {
                return result;
            }
        }

        if (!dialogs.showSourceChooserDialog(prompt, result, types, multiple, isPrivate)) {
            launchPrimaryDocumentPicker(prompt, result, types, multiple, isPrivate);
        }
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

    void startCaptureFromMenu(FilePrompt prompt, GeckoResult<PromptResponse> result,
                              String[] types, boolean multiple, boolean isPrivate,
                              int category) {
        final String perm = permissionForCapture(category);
        if (perm != null && !hasPermission(perm)) {
            pendingPermissionRequest = new PendingPermissionRequest(
                    prompt, result, types, multiple, isPrivate, category);
            activity.requestPermissions(new String[]{perm}, REQ_CAPTURE_PERM);
            return;
        }
        if (!launchDirectCapture(prompt, result, types, multiple, isPrivate, category)) {
            toast("Capture app unavailable \u2014 choosing an existing file instead");
            launchPrimaryDocumentPicker(prompt, result, types, multiple, isPrivate);
        }
    }

    void launchPrimaryDocumentPicker(FilePrompt prompt, GeckoResult<PromptResponse> result,
                                     String[] types, boolean multiple, boolean isPrivate) {
        if (launchOpenDocument(prompt, result, types, multiple, isPrivate,
                FilePickerIntents.defaultInitialDocumentUri(types))) {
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
                vidFile = FilePickerStorage.createCaptureFile(
                        appContext, "video-" + UUID.randomUUID() + ".mp4", isPrivate);
                vidUri = UploadFileProvider.uriForCaptureFile(appContext, vidFile);
            } catch (IOException | SecurityException e) {
                Log.w(TAG, "could not prepare video capture file", e);
                FilePickerStorage.deleteQuietly(vidFile);
                return false;
            }
            intent = FilePickerIntents.buildVideoCaptureIntent(prompt.capture, vidUri);
            mode = PickerMode.CAPTURE_VIDEO;
        } else {
            try {
                imgFile = FilePickerStorage.createCaptureFile(
                        appContext, "photo-" + UUID.randomUUID() + ".jpg", isPrivate);
                imgUri = UploadFileProvider.uriForCaptureFile(appContext, imgFile);
            } catch (IOException | SecurityException e) {
                Log.w(TAG, "could not prepare image capture file", e);
                FilePickerStorage.deleteQuietly(imgFile);
                return false;
            }
            intent = FilePickerIntents.buildImageCaptureIntent(prompt.capture, imgUri);
            mode = PickerMode.CAPTURE_IMAGE;
        }

        if (!launch(intent, slot)) {
            FilePickerStorage.deleteQuietly(imgFile);
            FilePickerStorage.deleteQuietly(vidFile);
            return false;
        }
        setPendingPicker(prompt, result, types, multiple, isPrivate, mode, slot,
                imgFile, imgUri, vidFile, vidUri);
        return true;
    }

    boolean launchOpenDocument(FilePrompt prompt, GeckoResult<PromptResponse> result,
                               String[] types, boolean multiple, boolean isPrivate,
                               Uri initialUri) {
        final int slot = nextSlot();
        final Intent intent = FilePickerIntents.buildOpenDocumentIntent(types, multiple, initialUri);
        if (!launch(intent, slot)) {
            return false;
        }
        setPendingPicker(prompt, result, types, multiple, isPrivate, PickerMode.OPEN_DOCUMENT, slot,
                null, null, null, null);
        return true;
    }

    boolean launchFolderPicker(FilePrompt prompt, GeckoResult<PromptResponse> result,
                               boolean isPrivate) {
        final int slot = nextSlot();
        final Intent intent = FilePickerIntents.buildOpenDocumentTreeIntent();
        if (!launch(intent, slot)) {
            return false;
        }
        setPendingPicker(prompt, result, null, false, isPrivate, PickerMode.OPEN_DOCUMENT_TREE, slot,
                null, null, null, null);
        return true;
    }

    boolean launchPickerMode(FilePrompt prompt, GeckoResult<PromptResponse> result,
                             String[] types, boolean multiple, boolean isPrivate,
                             PickerMode mode) {
        final int slot = nextSlot();
        final Intent intent;
        switch (mode) {
            case OPEN_DOCUMENT:
                intent = FilePickerIntents.buildOpenDocumentIntent(
                        types, multiple, FilePickerIntents.defaultInitialDocumentUri(types));
                break;
            case OPEN_DOCUMENT_TREE:
                intent = FilePickerIntents.buildOpenDocumentTreeIntent();
                break;
            case PICK_IMAGES:
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false;
                intent = FilePickerIntents.buildPhotoPickerIntent(types, multiple);
                if (intent == null) return false;
                break;
            case GALLERY_PICK:
                intent = FilePickerIntents.buildGalleryPickIntent(types, multiple);
                if (intent == null) return false;
                break;
            case GET_CONTENT:
                intent = FilePickerIntents.buildGetContentIntent(types, multiple);
                break;
            case SYSTEM_CHOOSER: {
                final CharSequence title = (prompt.title != null && !prompt.title.trim().isEmpty())
                        ? prompt.title : null;
                intent = Intent.createChooser(FilePickerIntents.buildGetContentIntent(types, multiple), title);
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

    void setPendingPromptMeta(FilePrompt prompt, GeckoResult<PromptResponse> result,
                              String[] types, boolean multiple, boolean isPrivate) {
        pendingPrompt = prompt;
        pendingResult = result;
        pendingTypes = types;
        pendingMultiple = multiple;
        pendingIsPrivate = isPrivate;
    }

    private void setPendingPicker(FilePrompt prompt, GeckoResult<PromptResponse> result,
                                  String[] types, boolean multiple, boolean isPrivate,
                                  PickerMode mode, int slot,
                                  File imgFile, Uri imgUri, File vidFile, Uri vidUri) {
        setPendingPromptMeta(prompt, result, types, multiple, isPrivate);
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

    boolean canResolve(Intent intent) {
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
            FilePickerStorage.deleteQuietly(imgFile);
            FilePickerStorage.deleteQuietly(vidFile);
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

        if (!usedImgCapture) FilePickerStorage.deleteQuietly(imgFile);
        if (!usedVidCapture) FilePickerStorage.deleteQuietly(vidFile);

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
                                pickerMode, intentFlags, FilePickerStorage.MAX_FOLDER_BYTES, isPrivate);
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
        if (prompt.isComplete()) return;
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
        if (prompt.isComplete()) return;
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
            dialogs.showErrorAndFallbackDialog(prompt, result, types, multiple, isPrivate, report);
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
            dialogs.showErrorAndFallbackDialog(prompt, result, types, multiple, isPrivate, report);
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
            dialogs.showErrorAndFallbackDialog(prompt, result, types, multiple, isPrivate, report);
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
                    dialogs.showErrorAndFallbackDialog(prompt, result, types, multiple, isPrivate, report);
                    return;
                }
            }
            final AttachmentDiagnostic report = new AttachmentDiagnostic(
                    "FilePrompt.confirm", pickerMode, localUris.get(0), intentFlags,
                    primaryError.getClass().getSimpleName(), primaryError);
            dialogs.showErrorAndFallbackDialog(prompt, result, types, multiple, isPrivate, report);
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

    static void completeDismissed(FilePrompt prompt, GeckoResult<PromptResponse> result) {
        try {
            if (!prompt.isComplete()) {
                result.complete(prompt.dismiss());
            }
        } catch (RuntimeException ignored) {
        }
    }

    void clearPendingRefs() {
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
        dialogs.dismissAll();

        final FilePrompt prompt = pendingPrompt;
        final GeckoResult<PromptResponse> result = pendingResult;
        FilePickerStorage.deleteQuietly(pendingImageFile);
        FilePickerStorage.deleteQuietly(pendingVideoFile);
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
    // Static storage & stream delegates (preserves existing caller API)
    // ------------------------------------------------------------------

    static File uploadRoot(Context context, boolean isPrivate) {
        return FilePickerStorage.uploadRoot(context, isPrivate);
    }

    static void clearPrivateUploads(Context context) {
        FilePickerStorage.clearPrivateUploads(context);
    }

    static boolean isRestrictedLocalFile(Context context, File file) {
        return FilePickerStorage.isRestrictedLocalFile(context, file);
    }

    static Uri copyLocalFileToCache(Context context, ContentResolver activityCr,
                                    ContentResolver appCr, Uri source, StreamError errOut) {
        return FilePickerStorage.copyLocalFileToCache(context, activityCr, appCr, source, errOut, false);
    }

    static Uri copyLocalFileToCache(Context context, ContentResolver activityCr,
                                    ContentResolver appCr, Uri source,
                                    StreamError errOut, boolean isPrivate) {
        return FilePickerStorage.copyLocalFileToCache(context, activityCr, appCr, source, errOut, isPrivate);
    }

    static Uri writeStreamToCache(Context context, ResolvedStream resolved,
                                  String rawName, String fallbackMime, StreamError errOut) {
        return FilePickerStorage.writeStreamToCache(context, resolved, rawName, fallbackMime, errOut, false);
    }

    static Uri writeStreamToCache(Context context, ResolvedStream resolved,
                                  String rawName, String fallbackMime,
                                  StreamError errOut, boolean isPrivate) {
        return FilePickerStorage.writeStreamToCache(context, resolved, rawName, fallbackMime, errOut, isPrivate);
    }

    static boolean isFastDirectoryUri(Uri u) {
        return FilePickerStorage.isFastDirectoryUri(u);
    }

    static boolean isDirectoryUri(Context context, ContentResolver cr1, ContentResolver cr2, Uri u) {
        return FilePickerStorage.isDirectoryUri(cr1, cr2, u);
    }

    static StagedFolder stageFolderFromUri(Context appContext, ContentResolver activityCr,
                                           ContentResolver appCr, Uri sourceUri,
                                           PickerMode mode, int intentFlags,
                                           long maxTotalBytes) {
        return FilePickerStorage.stageFolderFromUri(
                appContext, activityCr, appCr, sourceUri, mode, intentFlags, maxTotalBytes, false);
    }

    static StagedFolder stageFolderFromUri(Context appContext, ContentResolver activityCr,
                                           ContentResolver appCr, Uri sourceUri,
                                           PickerMode mode, int intentFlags,
                                           long maxTotalBytes, boolean isPrivate) {
        return FilePickerStorage.stageFolderFromUri(
                appContext, activityCr, appCr, sourceUri, mode, intentFlags, maxTotalBytes, isPrivate);
    }

    static UriMeta queryMeta(ContentResolver cr, Uri uri) {
        return FilePickerStorage.queryMeta(cr, uri);
    }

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
        return FilePickerStorage.openBestStreamInternal(context, cr, source, errOut, true);
    }

    static ResolvedStream openBestStreamInternal(Context context, ContentResolver cr, Uri source,
                                                 StreamError errOut, boolean allowDataQuery) {
        return FilePickerStorage.openBestStreamInternal(context, cr, source, errOut, allowDataQuery);
    }

    void toast(String message) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
    }
}
