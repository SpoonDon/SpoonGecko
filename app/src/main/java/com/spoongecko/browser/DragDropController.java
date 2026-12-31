package com.spoongecko.browser;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;
import android.view.DragAndDropPermissions;
import android.view.DragEvent;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.MimeTypeMap;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoView;
import org.mozilla.geckoview.WebExtension;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Handles OS-level split-screen / multi-window file drag-and-drop onto GeckoView:
 *  - Requests DragAndDropPermissions during ACTION_DROP and acquires streams immediately
 *    while transient read grants are active;
 *  - Stages dropped files into cache/uploads/ via FilePicker's stream/fallback pipeline;
 *  - Completes an active FilePrompt if one is open, or forwards reconstructed File objects
 *    into the web page (DataTransfer drop events + nearby <input type=file> fallback) via the
 *    built-in WebExtension native messaging port ("spoongeckoDrop").
 */
final class DragDropController {

    private static final String TAG = "SpoonGecko";
    private static final int CHUNK_BYTES = 384 * 1024;
    private static final long MAX_IPC_DROP_BYTES = 48L * 1024 * 1024;
    private static final long DROP_RESULT_TIMEOUT_MS = 2500L;
    private static final long TEXT_SELECT_ARM_TIMEOUT_MS = 500L;

    static final class TextSelectResult {
        final boolean armed;
        final boolean selected;
        final boolean hasExactPoint;
        final float exactXRatio;
        final float exactYRatio;

        TextSelectResult(boolean armed, boolean selected, boolean hasExactPoint,
                         float exactXRatio, float exactYRatio) {
            this.armed = armed;
            this.selected = selected;
            this.hasExactPoint = hasExactPoint;
            this.exactXRatio = exactXRatio;
            this.exactYRatio = exactYRatio;
        }
    }

    interface TextSelectCallback {
        void onResult(TextSelectResult result);
    }

    private static final class PendingTextSelect {
        final TextSelectCallback callback;
        final float fallbackXRatio;
        final float fallbackYRatio;
        final Runnable timeoutTask;

        PendingTextSelect(TextSelectCallback callback, float fallbackXRatio,
                          float fallbackYRatio, Runnable timeoutTask) {
            this.callback = callback;
            this.fallbackXRatio = fallbackXRatio;
            this.fallbackYRatio = fallbackYRatio;
            this.timeoutTask = timeoutTask;
        }
    }

    private static final class PendingDropOutcome {
        final String label;
        final Runnable timeoutTask;

        PendingDropOutcome(String label, Runnable timeoutTask) {
            this.label = label;
            this.timeoutTask = timeoutTask;
        }
    }

    private static final class StagedDropFile {
        final File file;
        final String mime;

        StagedDropFile(File file, String mime) {
            this.file = file;
            this.mime = mime;
        }
    }

    private final Activity activity;
    private final GeckoView geckoView;
    private final FrameLayout contentContainer;
    private final ScreenController screen;
    private final TabManager tabManager;
    private final FilePicker filePicker;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker;

    private final Set<View> activeDragViews = new HashSet<>();
    private final Map<GeckoSession, WebExtension.Port> portsBySession =
            Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<String, PendingDropOutcome> pendingOutcomes = new HashMap<>();
    private final Map<String, PendingTextSelect> pendingTextSelects = new HashMap<>();

    interface FaviconListener {
        void onFaviconMessage(GeckoSession session, String pageUrl, String iconUrl, String fallbackUrl);
    }

    private TextView dropBanner;
    private FaviconListener faviconListener;
    private boolean dropHandledInCurrentDrag;
    private boolean destroyed;

    private final View.OnDragListener dragListener = this::onDragEvent;

    void setFaviconListener(FaviconListener listener) {
        this.faviconListener = listener;
    }

    DragDropController(Activity activity,
                       GeckoView geckoView,
                       FrameLayout contentContainer,
                       ScreenController screen,
                       TabManager tabManager,
                       FilePicker filePicker) {
        this.activity = activity;
        this.geckoView = geckoView;
        this.contentContainer = contentContainer;
        this.screen = screen;
        this.tabManager = tabManager;
        this.filePicker = filePicker;

        final ThreadPoolExecutor exec = new ThreadPoolExecutor(
                1, 1, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
            final Thread t = new Thread(r, "spoongecko-dragdrop");
            t.setDaemon(true);
            return t;
        });
        exec.allowCoreThreadTimeOut(true);
        this.worker = exec;

        installBanner();
        if (geckoView != null) geckoView.setOnDragListener(dragListener);
        if (contentContainer != null) contentContainer.setOnDragListener(dragListener);
    }

    void attachSession(final GeckoSession session) {
        if (destroyed || session == null) return;
        final WeakReference<GeckoSession> sessionRef = new WeakReference<>(session);
        final WebExtension.MessageDelegate delegate = new WebExtension.MessageDelegate() {
            @Override
            public void onConnect(WebExtension.Port port) {
                final GeckoSession s = sessionRef.get();
                if (destroyed || port == null || s == null) return;
                portsBySession.put(s, port);
                port.setDelegate(new WebExtension.PortDelegate() {
                    @Override
                    public void onPortMessage(Object message, WebExtension.Port p) {
                        handlePortMessage(sessionRef.get(), message);
                    }

                    @Override
                    public void onDisconnect(WebExtension.Port p) {
                        final GeckoSession curSession = sessionRef.get();
                        if (curSession != null && portsBySession.get(curSession) == p) {
                            portsBySession.remove(curSession);
                        }
                    }
                });
            }
        };
        ExtensionManager.get().attachDropHelper(session, delegate);
    }

    void destroy() {
        destroyed = true;
        if (geckoView != null) geckoView.setOnDragListener(null);
        if (contentContainer != null) contentContainer.setOnDragListener(null);
        activeDragViews.clear();
        for (PendingDropOutcome out : new ArrayList<>(pendingOutcomes.values())) {
            main.removeCallbacks(out.timeoutTask);
        }
        pendingOutcomes.clear();
        for (PendingTextSelect pts : new ArrayList<>(pendingTextSelects.values())) {
            main.removeCallbacks(pts.timeoutTask);
        }
        pendingTextSelects.clear();
        final List<GeckoSession> sessions;
        synchronized (portsBySession) {
            sessions = new ArrayList<>(portsBySession.keySet());
        }
        for (GeckoSession s : sessions) {
            ExtensionManager.get().detachDropHelper(s);
        }
        portsBySession.clear();
        worker.shutdownNow();
    }

    void prepareTextSelect(GeckoSession session, float xRatio, float yRatio,
                           boolean selectWord, TextSelectCallback callback) {
        if (callback == null) return;
        final TextSelectResult fail = new TextSelectResult(false, false, false, xRatio, yRatio);
        if (destroyed || session == null) {
            callback.onResult(fail);
            return;
        }
        final WebExtension.Port port = portsBySession.get(session);
        if (port == null) {
            callback.onResult(fail);
            return;
        }
        final String reqId = UUID.randomUUID().toString();
        final JSONObject msg = new JSONObject();
        try {
            msg.put("type", "prepareTextSelect");
            msg.put("reqId", reqId);
            msg.put("xRatio", xRatio);
            msg.put("yRatio", yRatio);
            msg.put("selectWord", selectWord);
        } catch (Exception e) {
            callback.onResult(fail);
            return;
        }
        final Runnable timeout = () -> {
            final PendingTextSelect removed = pendingTextSelects.remove(reqId);
            if (removed != null && !destroyed) {
                removed.callback.onResult(new TextSelectResult(
                        false, false, false, removed.fallbackXRatio, removed.fallbackYRatio));
            }
        };
        pendingTextSelects.put(reqId, new PendingTextSelect(callback, xRatio, yRatio, timeout));
        main.postDelayed(timeout, TEXT_SELECT_ARM_TIMEOUT_MS);
        try {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                port.postMessage(msg);
            } else {
                postOnMain(port, msg);
            }
        } catch (RuntimeException e) {
            final PendingTextSelect removed = pendingTextSelects.remove(reqId);
            if (removed != null) {
                main.removeCallbacks(removed.timeoutTask);
                removed.callback.onResult(fail);
            }
        }
    }

    void clearTextSelection(GeckoSession session) {
        if (destroyed || session == null) return;
        final WebExtension.Port port = portsBySession.get(session);
        if (port == null) return;
        final JSONObject msg = new JSONObject();
        try {
            msg.put("type", "clearTextSelection");
            if (Looper.myLooper() == Looper.getMainLooper()) {
                port.postMessage(msg);
            } else {
                postOnMain(port, msg);
            }
        } catch (Exception ignored) {
        }
    }

    private void installBanner() {
        if (contentContainer == null) return;
        final TextView banner = new TextView(activity);
        banner.setText("Drop file to attach");
        banner.setTextColor(0xFFFFFFFF);
        banner.setTextSize(14f);
        banner.setTypeface(null, Typeface.BOLD);
        banner.setGravity(Gravity.CENTER);
        banner.setBackgroundResource(R.drawable.bg_glass_dialog);
        banner.setPadding(dp(20), dp(10), dp(20), dp(10));
        banner.setElevation(dp(8));
        banner.setClickable(false);
        banner.setFocusable(false);
        banner.setVisibility(View.GONE);

        final FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        lp.topMargin = dp(18);
        contentContainer.addView(banner, lp);
        this.dropBanner = banner;
    }

    private void showDropBanner(boolean visible) {
        if (dropBanner == null || destroyed) return;
        final int target = visible ? View.VISIBLE : View.GONE;
        if (dropBanner.getVisibility() != target) {
            dropBanner.setVisibility(target);
        }
    }

    private boolean onDragEvent(View v, DragEvent event) {
        if (destroyed || event == null) return false;
        switch (event.getAction()) {
            case DragEvent.ACTION_DRAG_STARTED: {
                dropHandledInCurrentDrag = false;
                activeDragViews.clear();
                showDropBanner(false);
                if (event.getLocalState() != null) return false;
                if (screen != null && screen.isHomePanelVisible()
                        && (filePicker == null || !filePicker.hasPendingPrompt())) {
                    return false;
                }
                return true;
            }
            case DragEvent.ACTION_DRAG_ENTERED: {
                activeDragViews.add(v);
                final ClipDescription desc = event.getClipDescription();
                if (desc == null || !isPlainTextOnlyDrag(desc)) {
                    showDropBanner(true);
                }
                return true;
            }

            case DragEvent.ACTION_DRAG_LOCATION:
                return true;

            case DragEvent.ACTION_DRAG_EXITED:
                activeDragViews.remove(v);
                if (activeDragViews.isEmpty()) showDropBanner(false);
                return true;

            case DragEvent.ACTION_DRAG_ENDED:
                dropHandledInCurrentDrag = false;
                activeDragViews.clear();
                showDropBanner(false);
                return true;

            case DragEvent.ACTION_DROP: {
                activeDragViews.clear();
                showDropBanner(false);
                if (dropHandledInCurrentDrag) return true;
                final boolean handled = handleDrop(v, event);
                if (handled) dropHandledInCurrentDrag = true;
                return handled;
            }

            default:
                return false;
        }
    }

    private static boolean isPlainTextOnlyDrag(ClipDescription desc) {
        final int count = desc.getMimeTypeCount();
        if (count <= 0) return false;
        for (int i = 0; i < count; i++) {
            final String mime = desc.getMimeType(i);
            if (!ClipDescription.MIMETYPE_TEXT_PLAIN.equalsIgnoreCase(mime)
                    && !ClipDescription.MIMETYPE_TEXT_HTML.equalsIgnoreCase(mime)) {
                return false;
            }
        }
        return true;
    }

    private boolean handleDrop(View targetView, DragEvent event) {
        final ClipData clip = event.getClipData();
        if (clip == null || clip.getItemCount() == 0) return false;

        final List<Uri> uris = new ArrayList<>();
        for (int i = 0; i < clip.getItemCount(); i++) {
            final ClipData.Item item = clip.getItemAt(i);
            if (item == null) continue;
            Uri u = item.getUri();
            if (u == null && item.getIntent() != null) {
                u = item.getIntent().getData();
            }
            if (u != null && !uris.contains(u)) {
                uris.add(u);
            }
        }
        if (uris.isEmpty()) return false;

        float gx = event.getX();
        float gy = event.getY();
        if (geckoView != null && targetView != null && targetView != geckoView) {
            final int[] targetLoc = new int[2];
            final int[] geckoLoc = new int[2];
            targetView.getLocationInWindow(targetLoc);
            geckoView.getLocationInWindow(geckoLoc);
            gx += targetLoc[0] - geckoLoc[0];
            gy += targetLoc[1] - geckoLoc[1];
        }
        final int gw = geckoView != null ? Math.max(1, geckoView.getWidth()) : 1;
        final int gh = geckoView != null ? Math.max(1, geckoView.getHeight()) : 1;
        final float xRatio = Math.max(0f, Math.min(1f, gx / gw));
        final float yRatio = Math.max(0f, Math.min(1f, gy / gh));

        DragAndDropPermissions dropPerms = null;
        try {
            dropPerms = activity.requestDragAndDropPermissions(event);
        } catch (RuntimeException e) {
            Log.w(TAG, "requestDragAndDropPermissions failed", e);
        }
        final DragAndDropPermissions finalPerms = dropPerms;

        final Tab targetTab = tabManager != null ? tabManager.getActiveTab() : null;
        final GeckoSession targetSession = targetTab != null ? targetTab.session : null;
        final String targetOrigin = originOf(targetTab != null ? targetTab.url : null);
        final boolean hadPendingPrompt = filePicker != null && filePicker.hasPendingPrompt();
        final boolean isPrivate = hadPendingPrompt
                ? filePicker.isPendingPrivate()
                : (targetTab != null && targetTab.isPrivate);

        final Context appContext = activity.getApplicationContext();
        final ContentResolver activityCr = activity.getContentResolver();
        final ContentResolver appCr = appContext.getContentResolver();
        final List<FilePicker.OpenedSource> openedSources = new ArrayList<>(uris.size());
        boolean big = uris.size() >= 3;

        final String ownUploadAuthority = UploadFileProvider.authority(appContext);
        final List<Uri> folderUris = new ArrayList<>();
        for (Uri u : uris) {
            Log.i(TAG, "drag drop URI scheme=" + u.getScheme());
            if (ContentResolver.SCHEME_CONTENT.equalsIgnoreCase(u.getScheme())
                    && ownUploadAuthority.equalsIgnoreCase(u.getAuthority())) {
                openedSources.add(new FilePicker.OpenedSource(
                        u, null, null, null, null,
                        "dragDrop", "internal upload URI blocked", null));
                continue;
            }
            if (FilePicker.isFastDirectoryUri(u)) {
                folderUris.add(u);
                big = true;
                continue;
            }
            if (ContentResolver.SCHEME_FILE.equalsIgnoreCase(u.getScheme())) {
                final String path = u.getPath();
                final File f = path != null ? new File(path) : null;
                if (f != null && !FilePicker.isRestrictedLocalFile(appContext, f)
                        && f.isFile() && f.length() >= FilePicker.BIG_FILE_BYTES) {
                    big = true;
                }
                openedSources.add(new FilePicker.OpenedSource(
                        u, null, null, null, guessMimeFromUri(u), null, null, null));
            } else {
                final FilePicker.StreamError streamErr = new FilePicker.StreamError();
                FilePicker.ResolvedStream stream =
                        FilePicker.openBestStreamInternal(appContext, activityCr, u, streamErr, false);
                if (stream == null && activityCr != appCr) {
                    stream = FilePicker.openBestStreamInternal(appContext, appCr, u, streamErr, false);
                }
                openedSources.add(new FilePicker.OpenedSource(
                        u, null, stream, null, null,
                        streamErr.stage, streamErr.summary, streamErr.cause));
            }
        }

        if (big) toast("Preparing dropped file\u2026");

        try {
            worker.execute(() -> {
                final List<Uri> localUris = new ArrayList<>(openedSources.size());
                final List<String> localMimes = new ArrayList<>(openedSources.size());
                final List<Uri> extraFolderUris = new ArrayList<>();
                final List<FilePicker.OpenedSource> fileSources = new ArrayList<>(openedSources.size());
                int failed = 0;
                FilePicker.AttachmentDiagnostic lastDiag = null;

                try {
                    for (FilePicker.OpenedSource src : openedSources) {
                        if (src.stream == null
                                && !ContentResolver.SCHEME_FILE.equalsIgnoreCase(src.source.getScheme())
                                && !(ContentResolver.SCHEME_CONTENT.equalsIgnoreCase(src.source.getScheme())
                                        && ownUploadAuthority.equalsIgnoreCase(src.source.getAuthority()))
                                && FilePicker.isDirectoryUri(appContext, activityCr, appCr, src.source)) {
                            extraFolderUris.add(src.source);
                            continue;
                        }
                        fileSources.add(src);
                    }

                    final List<Uri> allFolderUris = new ArrayList<>(folderUris.size() + extraFolderUris.size());
                    allFolderUris.addAll(folderUris);
                    allFolderUris.addAll(extraFolderUris);
                    for (Uri dirUri : allFolderUris) {
                        final FilePicker.StagedFolder staged = FilePicker.stageFolderFromUri(
                                appContext, activityCr, appCr, dirUri,
                                FilePicker.PickerMode.DRAG_DROP, 0, MAX_IPC_DROP_BYTES, isPrivate);
                        localUris.addAll(staged.fileUris);
                        localMimes.addAll(staged.fileMimes);
                        failed += staged.failed;
                        if (staged.diagnostic != null) {
                            lastDiag = staged.diagnostic;
                        }
                    }

                    for (FilePicker.OpenedSource src : fileSources) {
                        if (ContentResolver.SCHEME_FILE.equalsIgnoreCase(src.source.getScheme())) {
                            final FilePicker.StreamError localErr = new FilePicker.StreamError();
                            final Uri copy = FilePicker.copyLocalFileToCache(
                                    appContext, activityCr, appCr, src.source, localErr, isPrivate);
                            if (copy != null) {
                                localUris.add(copy);
                                localMimes.add(src.mime != null ? src.mime : guessMimeFromUri(copy));
                            } else {
                                failed++;
                                lastDiag = new FilePicker.AttachmentDiagnostic(
                                        localErr.stage != null ? localErr.stage : "copyLocalFile",
                                        FilePicker.PickerMode.DRAG_DROP, src.source, 0,
                                        localErr.summary != null ? localErr.summary : "unreadable local file",
                                        localErr.cause);
                            }
                        } else {
                            FilePicker.ResolvedStream stream = src.stream;
                            String stage = src.openStage;
                            String error = src.openError;
                            Throwable cause = src.openCause;
                            if (stream == null
                                    && !(ContentResolver.SCHEME_CONTENT.equalsIgnoreCase(src.source.getScheme())
                                            && ownUploadAuthority.equalsIgnoreCase(src.source.getAuthority()))) {
                                final FilePicker.StreamError fallbackErr = new FilePicker.StreamError();
                                stream = FilePicker.openBestStreamInternal(
                                        appContext, activityCr, src.source, fallbackErr, true);
                                if (stream == null && activityCr != appCr) {
                                    stream = FilePicker.openBestStreamInternal(
                                            appContext, appCr, src.source, fallbackErr, true);
                                }
                                if (stream == null) {
                                    stage = fallbackErr.stage != null ? fallbackErr.stage : stage;
                                    error = fallbackErr.summary != null ? fallbackErr.summary : error;
                                    cause = fallbackErr.cause != null ? fallbackErr.cause : cause;
                                }
                            }
                            if (stream == null) {
                                failed++;
                                lastDiag = new FilePicker.AttachmentDiagnostic(
                                        stage != null ? stage : "openBestStream",
                                        FilePicker.PickerMode.DRAG_DROP, src.source, 0,
                                        error != null ? error : "could not open dropped file",
                                        cause);
                            } else {
                                FilePicker.UriMeta meta = FilePicker.queryMeta(activityCr, src.source);
                                if (meta.name == null && meta.size < 0 && activityCr != appCr) {
                                    meta = FilePicker.queryMeta(appCr, src.source);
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
                                if (mime == null) {
                                    mime = guessMimeFromName(meta.name);
                                }

                                final FilePicker.StreamError writeErr = new FilePicker.StreamError();
                                final Uri copy = FilePicker.writeStreamToCache(
                                        appContext, stream, meta.name, mime, writeErr, isPrivate);
                                if (copy != null) {
                                    localUris.add(copy);
                                    final String resolvedMime = mime != null ? mime : guessMimeFromUri(copy);
                                    localMimes.add(resolvedMime != null ? resolvedMime : "application/octet-stream");
                                } else {
                                    failed++;
                                    lastDiag = new FilePicker.AttachmentDiagnostic(
                                            writeErr.stage != null ? writeErr.stage : "writeStreamToCache",
                                            FilePicker.PickerMode.DRAG_DROP, src.source, 0,
                                            writeErr.summary != null ? writeErr.summary : "could not copy dropped file",
                                            writeErr.cause);
                                }
                            }
                        }
                    }
                } finally {
                    FilePicker.closeOpenedSources(openedSources);
                    releaseDropPermissions(finalPerms);
                }

                final int failedCount = failed;
                final FilePicker.AttachmentDiagnostic diag = lastDiag;

                if (hadPendingPrompt) {
                    main.post(() -> {
                        if (destroyed) return;
                        if (filePicker != null) {
                            filePicker.deliverExternalFiles(localUris, failedCount, diag);
                        }
                    });
                    return;
                }

                if (localUris.isEmpty()) {
                    main.post(() -> {
                        if (destroyed || activity.isFinishing() || activity.isDestroyed()) return;
                        if (filePicker != null && diag != null) {
                            filePicker.showStandaloneDropError(diag);
                        } else {
                            toast("Couldn't read the dropped file");
                        }
                    });
                    return;
                }

                main.post(() -> {
                    if (destroyed) return;
                    final Tab currentTab = tabManager != null ? tabManager.getActiveTab() : null;
                    if (currentTab == null
                            || currentTab != targetTab
                            || currentTab.session != targetSession
                            || !sameOrigin(targetOrigin, currentTab.url)) {
                        toast("Tab changed before dropped file was ready");
                        return;
                    }
                    try {
                        worker.execute(() -> dispatchStagedFilesToPage(targetSession, xRatio, yRatio,
                                localUris, localMimes, failedCount, diag, 0));
                    } catch (RejectedExecutionException ignored) {
                    }
                });
            });
        } catch (RejectedExecutionException e) {
            FilePicker.closeOpenedSources(openedSources);
            releaseDropPermissions(finalPerms);
            return false;
        }

        return true;
    }

    private void releaseDropPermissions(DragAndDropPermissions perms) {
        if (perms == null) return;
        main.post(() -> {
            try {
                perms.release();
            } catch (RuntimeException ignored) {
            }
        });
    }

    private static String originOf(String url) {
        if (url == null || url.trim().isEmpty()) return "";
        try {
            final Uri u = Uri.parse(url.trim());
            final String scheme = u.getScheme();
            final String host = u.getHost();
            if (scheme == null || host == null) return "";
            final int port = u.getPort();
            return scheme.toLowerCase(Locale.ROOT) + "://" + host.toLowerCase(Locale.ROOT)
                    + (port > 0 ? ":" + port : "");
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static boolean sameOrigin(String expectedOrigin, String currentUrl) {
        if (expectedOrigin == null || expectedOrigin.isEmpty()) return false;
        return expectedOrigin.equals(originOf(currentUrl));
    }

    private void dispatchStagedFilesToPage(GeckoSession session,
                                           float xRatio,
                                           float yRatio,
                                           List<Uri> localUris,
                                           List<String> localMimes,
                                           int failedCount,
                                           FilePicker.AttachmentDiagnostic diag,
                                           int attempt) {
        if (destroyed || localUris.isEmpty()) return;
        final WebExtension.Port port = session != null ? portsBySession.get(session) : null;
        if (port == null) {
            if (session != null && attempt < 1) {
                main.postDelayed(() -> {
                    if (destroyed) return;
                    try {
                        worker.execute(() -> dispatchStagedFilesToPage(
                                session, xRatio, yRatio, localUris, localMimes, failedCount, diag, attempt + 1));
                    } catch (RejectedExecutionException ignored) {
                    }
                }, 500L);
                return;
            }
            main.post(() -> {
                if (destroyed) return;
                if (failedCount > 0 && diag != null && filePicker != null) {
                    filePicker.showStandaloneDropError(diag);
                } else {
                    toast("Drop isn't supported on this page \u2014 use the site's upload button");
                }
            });
            return;
        }

        final List<StagedDropFile> staged = new ArrayList<>(localUris.size());
        long totalBytes = 0L;
        for (int i = 0; i < localUris.size(); i++) {
            final Uri u = localUris.get(i);
            final String path = u.getPath();
            if (path == null) continue;
            final File f = new File(path);
            if (!f.isFile() || !f.canRead()) continue;
            totalBytes += f.length();
            final String mime = i < localMimes.size() && localMimes.get(i) != null
                    ? localMimes.get(i) : "application/octet-stream";
            staged.add(new StagedDropFile(f, mime));
        }

        if (staged.isEmpty()) {
            main.post(() -> toast("Couldn't prepare the dropped file"));
            return;
        }
        if (totalBytes > MAX_IPC_DROP_BYTES) {
            main.post(() -> toast("File too large for drag & drop \u2014 tap the upload button instead"));
            return;
        }

        final String dropId = UUID.randomUUID().toString();
        final String label = staged.size() == 1
                ? staged.get(0).file.getName()
                : staged.size() + " files";

        try {
            final JSONArray filesJson = new JSONArray();
            final byte[] buf = new byte[CHUNK_BYTES];

            for (int i = 0; i < staged.size(); i++) {
                final StagedDropFile item = staged.get(i);
                final JSONObject meta = new JSONObject();
                meta.put("name", item.file.getName());
                meta.put("mime", item.mime);
                filesJson.put(meta);

                try (InputStream in = new FileInputStream(item.file)) {
                    int read;
                    int sentChunks = 0;
                    while ((read = in.read(buf)) > 0) {
                        if (destroyed) {
                            throw new IllegalStateException("controller destroyed");
                        }
                        final String b64 = Base64.encodeToString(buf, 0, read, Base64.NO_WRAP);
                        final JSONObject chunkMsg = new JSONObject();
                        chunkMsg.put("type", "chunk");
                        chunkMsg.put("dropId", dropId);
                        chunkMsg.put("fileIndex", i);
                        chunkMsg.put("data", b64);
                        if ((++sentChunks & 3) == 0) {
                            postOnMainSync(port, chunkMsg);
                        } else {
                            postOnMain(port, chunkMsg);
                        }
                    }
                }
            }

            final JSONObject commitMsg = new JSONObject();
            commitMsg.put("type", "commit");
            commitMsg.put("dropId", dropId);
            commitMsg.put("xRatio", xRatio);
            commitMsg.put("yRatio", yRatio);
            commitMsg.put("files", filesJson);
            main.post(() -> {
                if (destroyed) return;
                final Runnable timeout = () -> {
                    final PendingDropOutcome expired = pendingOutcomes.remove(dropId);
                    if (expired != null && !destroyed) {
                        toast("Page didn't accept the dropped file \u2014 try tapping the upload button");
                    }
                };
                pendingOutcomes.put(dropId, new PendingDropOutcome(label, timeout));
                main.postDelayed(timeout, DROP_RESULT_TIMEOUT_MS);
                try {
                    port.postMessage(commitMsg);
                } catch (RuntimeException e) {
                    Log.w(TAG, "port.postMessage failed", e);
                    main.removeCallbacks(timeout);
                    pendingOutcomes.remove(dropId);
                }
            });

            if (failedCount > 0) {
                main.post(() -> toast(failedCount == 1
                        ? "1 dropped file couldn't be read"
                        : failedCount + " dropped files couldn't be read"));
            }
        } catch (Exception e) {
            Log.w(TAG, "failed sending dropped files to page", e);
            try {
                final JSONObject abortMsg = new JSONObject();
                abortMsg.put("type", "abort");
                abortMsg.put("dropId", dropId);
                postOnMain(port, abortMsg);
            } catch (Exception ignored) {
            }
            main.post(() -> {
                final PendingDropOutcome out = pendingOutcomes.remove(dropId);
                if (out != null) main.removeCallbacks(out.timeoutTask);
                toast("Couldn't forward dropped file to page");
            });
        }
    }

    private void postOnMain(WebExtension.Port port, JSONObject msg) {
        main.post(() -> {
            if (destroyed) return;
            try {
                port.postMessage(msg);
            } catch (RuntimeException e) {
                Log.w(TAG, "port.postMessage failed", e);
            }
        });
    }

    private void postOnMainSync(WebExtension.Port port, JSONObject msg) {
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        main.post(() -> {
            try {
                if (!destroyed) {
                    port.postMessage(msg);
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "port.postMessage failed", e);
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(2000L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void handlePortMessage(GeckoSession session, Object raw) {
        if (!(raw instanceof JSONObject)) return;
        final JSONObject obj = (JSONObject) raw;
        final String type = obj.optString("type");
        if ("favicon".equals(type)) {
            final String pageUrl = obj.optString("pageUrl", "");
            final String iconUrl = obj.optString("iconUrl", "");
            final String fallbackUrl = obj.optString("fallbackUrl", "");
            if (session != null && !pageUrl.isEmpty()) {
                main.post(() -> {
                    if (!destroyed && faviconListener != null) {
                        faviconListener.onFaviconMessage(session, pageUrl, iconUrl, fallbackUrl);
                    }
                });
            }
            return;
        }
        if ("textSelectArmed".equals(type)) {
            final String reqId = obj.optString("reqId", "");
            final boolean armed = obj.optBoolean("armed", false);
            final boolean selected = obj.optBoolean("selected", false);
            final boolean hasExactPoint = obj.optBoolean("hasExactPoint", false);
            final double rawExactX = obj.optDouble("exactXRatio", Double.NaN);
            final double rawExactY = obj.optDouble("exactYRatio", Double.NaN);
            main.post(() -> {
                final PendingTextSelect pending = pendingTextSelects.remove(reqId);
                if (pending == null) return;
                main.removeCallbacks(pending.timeoutTask);
                if (!destroyed) {
                    final float exactX = Double.isFinite(rawExactX)
                            ? (float) Math.max(0.0, Math.min(1.0, rawExactX))
                            : pending.fallbackXRatio;
                    final float exactY = Double.isFinite(rawExactY)
                            ? (float) Math.max(0.0, Math.min(1.0, rawExactY))
                            : pending.fallbackYRatio;
                    pending.callback.onResult(new TextSelectResult(
                            armed, selected, hasExactPoint && Double.isFinite(rawExactX)
                            && Double.isFinite(rawExactY), exactX, exactY));
                }
            });
            return;
        }
        if (!"dropResult".equals(type)) return;
        final String dropId = obj.optString("dropId", "");
        final boolean handled = obj.optBoolean("handled", false);
        main.post(() -> {
            final PendingDropOutcome outcome = pendingOutcomes.remove(dropId);
            if (outcome == null) return;
            main.removeCallbacks(outcome.timeoutTask);
            if (destroyed) return;
            if (handled) {
                toast("Attached " + outcome.label);
            } else {
                toast("No drop zone or file input found there");
            }
        });
    }

    private static String guessMimeFromUri(Uri u) {
        if (u == null) return null;
        return guessMimeFromName(u.getLastPathSegment());
    }

    private static String guessMimeFromName(String name) {
        if (name == null) return null;
        final int dot = name.lastIndexOf('.');
        if (dot < 0 || dot + 1 >= name.length()) return null;
        final String ext = name.substring(dot + 1).toLowerCase(Locale.ROOT);
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
    }

    private void toast(String message) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (!destroyed) Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
        } else {
            main.post(() -> {
                if (!destroyed) Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
            });
        }
    }

    private int dp(int v) {
        return BrowserDialogs.dp(activity, v);
    }
}
