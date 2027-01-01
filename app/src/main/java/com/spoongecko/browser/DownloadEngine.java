package com.spoongecko.browser;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.webkit.MimeTypeMap;
import android.widget.Toast;

import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoWebExecutor;
import org.mozilla.geckoview.WebRequest;
import org.mozilla.geckoview.WebResponse;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Persistent Download Manager engine: owns queued/active/paused/completed/failed records,
 * staged partial files with HTTP Range resume, wake lock, and DownloadService coordination.
 *
 * <p>Notification builders live in {@link DownloadNotifications}, storage sinks in
 * {@link DownloadSinks}, and file open/share/delete/MIME utilities in {@link DownloadFileActions}.
 */
final class DownloadEngine {

    private static final String TAG = "SpoonGecko";

    static final String CHANNEL_ID = "spoongecko_downloads";
    static final String ACTION_PAUSE = "com.spoongecko.browser.action.DOWNLOAD_PAUSE";
    static final String ACTION_CANCEL = "com.spoongecko.browser.action.DOWNLOAD_CANCEL";
    static final String ACTION_RETRY = "com.spoongecko.browser.action.DOWNLOAD_RETRY";
    static final String EXTRA_ID = "download_id";

    private static final int MAX_PARALLEL = 3;
    private static final int MAX_IN_MEMORY_ENTRIES = 250;
    private static final long MAX_RETRY_BODY_BYTES = 1024L * 1024L;
    private static final long WAKE_TIMEOUT_MS = 3L * 60 * 60 * 1000;
    private static final long PROGRESS_INTERVAL_MS = 500;
    private static final long PERSIST_INTERVAL_MS = 3000;

    interface Listener {
        void onDownloadsChanged();
    }

    interface DownloadObserver {
        void onUpdated(DownloadEntry snapshot);
    }

    private static final DownloadNames.MimeLookup LOOKUP = new DownloadNames.MimeLookup() {
        @Override public String mimeForExtension(String ext) {
            return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        }
        @Override public String extensionForMime(String mime) {
            return MimeTypeMap.getSingleton().getExtensionFromMimeType(mime);
        }
    };

    private static DownloadEngine instance;

    static synchronized DownloadEngine get(Context ctx) {
        if (instance == null) instance = new DownloadEngine(ctx.getApplicationContext());
        return instance;
    }

    static synchronized DownloadEngine getIfCreated() {
        return instance;
    }

    private static final class ActiveJob {
        final DownloadEntry entry;
        final DownloadRequest request;
        final GeckoRuntime runtime;
        volatile InputStream stream;
        final AtomicBoolean paused = new AtomicBoolean();
        final AtomicBoolean cancelled = new AtomicBoolean();
        final AtomicBoolean removed = new AtomicBoolean();
        final AtomicBoolean streamDonePosted = new AtomicBoolean();
        boolean pinned;
        boolean resetRangeRetried;
        long lastSpeedTimeMs;
        long lastSpeedBytes;
        long lastPersistMs;

        ActiveJob(DownloadEntry entry, DownloadRequest request, GeckoRuntime runtime) {
            this.entry = entry;
            this.request = request;
            this.runtime = runtime;
            this.stream = request != null ? request.stream : null;
            this.lastSpeedTimeMs = SystemClock.elapsedRealtime();
            this.lastSpeedBytes = entry.bytesDone;
            this.lastPersistMs = this.lastSpeedTimeMs;
        }
    }

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final DownloadNotifications notifications;
    private final ExecutorService pool;
    private final DownloadStore store;
    private final Map<Long, DownloadEntry> entries = new LinkedHashMap<>();
    private final Map<Long, ActiveJob> activeJobs = new LinkedHashMap<>();
    private final Map<Long, DownloadRequest> retryRequests = new LinkedHashMap<>();
    private final Queue<ActiveJob> waitingQueue = new ArrayDeque<>();
    private final List<Listener> listeners = new ArrayList<>();
    private final Map<Long, DownloadObserver> observers = new LinkedHashMap<>();

    private long nextId;
    private PowerManager.WakeLock wakeLock;
    private GeckoRuntime cachedRuntime;
    private GeckoWebExecutor cachedExecutor;

    private DownloadEngine(Context app) {
        this.app = app;
        this.notifications = new DownloadNotifications(app, app.getSystemService(NotificationManager.class));
        this.store = new DownloadStore(app);

        final DownloadStore.Loaded loaded = store.load();
        this.nextId = loaded.nextId;
        for (DownloadEntry e : loaded.entries) {
            entries.put(e.id, e);
        }

        final ThreadPoolExecutor exec = new ThreadPoolExecutor(
                MAX_PARALLEL, MAX_PARALLEL + 2, 30L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), r -> {
            final Thread t = new Thread(r, "spoongecko-download");
            t.setDaemon(true);
            return t;
        });
        exec.allowCoreThreadTimeOut(true);
        this.pool = exec;

        notifications.ensureChannel();
    }

    // ------------------------------------------------------------------
    // Listeners & Queries (UI thread)
    // ------------------------------------------------------------------

    void addListener(Listener l) {
        if (l != null && !listeners.contains(l)) listeners.add(l);
    }

    void removeListener(Listener l) {
        listeners.remove(l);
    }

    private void notifyListeners() {
        for (Listener l : new ArrayList<>(listeners)) {
            try { l.onDownloadsChanged(); } catch (RuntimeException ignored) {}
        }
    }

    private void notifyObserver(DownloadEntry e) {
        if (e == null) return;
        final DownloadObserver observer = observers.get(e.id);
        if (observer != null) {
            try { observer.onUpdated(e.copy()); } catch (RuntimeException ignored) {}
        }
    }

    DownloadEntry getEntry(long id) {
        final DownloadEntry e = entries.get(id);
        return e != null ? e.copy() : null;
    }

    List<DownloadEntry> getEntries() {
        final List<DownloadEntry> list = new ArrayList<>(entries.size());
        for (DownloadEntry e : entries.values()) list.add(e.copy());
        // Show newest first, keeping active/paused items easy to find at top if updated recently
        Collections.sort(list, (a, b) -> {
            final boolean aActive = a.status.isInProgressOrPaused();
            final boolean bActive = b.status.isInProgressOrPaused();
            if (aActive != bActive) return aActive ? -1 : 1;
            return Long.compare(b.createdAt, a.createdAt);
        });
        return list;
    }

    int getActiveCount() {
        int count = 0;
        for (DownloadEntry e : entries.values()) {
            if (e.status.isActive()) count++;
        }
        return count;
    }

    boolean hasActiveJobs() {
        return !activeJobs.isEmpty();
    }

    void onForegroundServiceTimeout() {
        for (ActiveJob j : activeJobs.values()) {
            j.pinned = false;
        }
    }

    int firstPinnedNotificationId() {
        final ActiveJob j = firstRunningJob();
        return j != null
                ? DownloadNotifications.progressId(j.entry.id)
                : DownloadNotifications.progressId(0L);
    }

    Notification firstPinnedNotification() {
        final ActiveJob j = firstRunningJob();
        return j != null ? notifications.buildProgress(j.entry) : null;
    }

    private boolean isCurrentJob(ActiveJob job) {
        return job != null && activeJobs.get(job.entry.id) == job;
    }

    private static void closeStreamAsync(final InputStream stream) {
        if (stream == null) return;
        final Thread t = new Thread(() -> DownloadCore.closeQuietly(stream), "spoongecko-dl-close");
        t.setDaemon(true);
        t.start();
    }

    // ------------------------------------------------------------------
    // Entry points (UI thread)
    // ------------------------------------------------------------------

    static DownloadRequest requestFromResponse(WebResponse r, Runnable onStreamDone) {
        return requestFromResponse(r, onStreamDone, false);
    }

    static DownloadRequest requestFromResponse(WebResponse r, Runnable onStreamDone, boolean isPrivate) {
        final String encoding = DownloadFileActions.header(r.headers, "content-encoding");
        long length = -1;
        if (encoding == null || encoding.trim().isEmpty() || encoding.trim().equalsIgnoreCase("identity")) {
            length = DownloadFileActions.parseLong(DownloadFileActions.header(r.headers, "content-length"));
        }
        return new DownloadRequest(r.uri, null,
                DownloadFileActions.header(r.headers, "content-type"),
                DownloadFileActions.header(r.headers, "content-disposition"),
                length, r.body, onStreamDone, isPrivate);
    }

    long enqueue(GeckoRuntime runtime, DownloadRequest request) {
        return enqueue(runtime, request, null);
    }

    long enqueue(GeckoRuntime runtime, DownloadRequest request, DownloadObserver observer) {
        final long id = nextId++;
        final long now = System.currentTimeMillis();
        final String name = request.suggestedFileName != null
                ? DownloadNames.sanitize(request.suggestedFileName)
                : DownloadNames.fileName(
                        request.url, request.dispositionHint, request.mimeHint, LOOKUP);
        final String mime = DownloadNames.effectiveMime(name, request.mimeHint, LOOKUP);
        final boolean resumable = request.stream == null
                && request.body == null
                && (request.method == null || "GET".equalsIgnoreCase(request.method))
                && DownloadFileActions.isHttpUrl(request.url);

        final DownloadEntry entry = new DownloadEntry(
                id, request.url, request.referrer, mime, request.dispositionHint,
                name, request.length, resumable, now);
        entry.method = request.method != null ? request.method.toUpperCase(Locale.ROOT) : null;
        entry.isPrivate = request.isPrivate;
        entries.put(id, entry);
        final boolean smallBody = request.body == null || request.body.remaining() <= MAX_RETRY_BODY_BYTES;
        if (request.stream == null && smallBody) {
            retryRequests.put(id, request.copyForRetry());
        }
        if (observer != null) observers.put(id, observer);

        final ActiveJob job = new ActiveJob(entry, request, runtime);
        toast("Downloading " + entry.fileName);
        scheduleOrStart(job, request.stream != null);
        return id;
    }

    void pause(long id) {
        final DownloadEntry entry = entries.get(id);
        if (entry == null || !entry.canPause()) return;
        final ActiveJob job = activeJobs.get(id);
        if (job == null) return;
        if (waitingQueue.remove(job)) {
            if (!activeJobs.remove(id, job)) return;
            entry.status = DownloadEntry.Status.PAUSED;
            entry.speedBytesPerSec = 0;
            entry.errorMessage = null;
            entry.updatedAt = System.currentTimeMillis();
            leave(job);
            persistNow();
            notifyObserver(entry);
            notifyListeners();
            return;
        }
        job.paused.set(true);
        final InputStream s = job.stream;
        if (s != null) {
            closeStreamAsync(s);
        } else {
            finishPaused(job, entry.bytesDone);
        }
    }

    void resumeOrRetry(GeckoRuntime runtime, long id) {
        final DownloadEntry entry = entries.get(id);
        if (entry == null) return;
        if (activeJobs.containsKey(id)) return;
        if (!entry.canResume() && !entry.canRetry()) return;
        notifications.cancelDone(id);

        final boolean saveOnlyRetry = entry.status == DownloadEntry.Status.FAILED
                && entry.resumable && entry.totalBytes > 0;
        final File existingPart = store.partFileFor(id);
        final boolean partAlreadyComplete = saveOnlyRetry
                && existingPart.exists() && existingPart.length() == entry.totalBytes;

        // If cancelled or non-resumable, ensure clean start
        if (entry.status == DownloadEntry.Status.CANCELLED) {
            store.deletePartFile(id);
            entry.bytesDone = 0;
            entry.eTag = null;
        } else {
            entry.bytesDone = (entry.resumable && existingPart.exists()) ? existingPart.length() : 0L;
        }
        entry.status = DownloadEntry.Status.QUEUED;
        entry.errorMessage = null;
        entry.speedBytesPerSec = 0;
        entry.updatedAt = System.currentTimeMillis();

        final DownloadRequest saved = retryRequests.get(id);
        if (entry.method != null && !"GET".equalsIgnoreCase(entry.method) && saved == null) {
            toast("Cannot retry this download after restart");
            return;
        }
        final DownloadRequest req = saved != null
                ? saved.copyForRetry()
                : DownloadRequest.forUrl(entry.url, entry.referrer, entry.isPrivate);
        final ActiveJob job = new ActiveJob(entry, req, runtime != null ? runtime : cachedRuntime);
        if (partAlreadyComplete) {
            activeJobs.put(entry.id, job);
            entry.status = DownloadEntry.Status.SAVING;
            entry.updatedAt = System.currentTimeMillis();
            notifications.postProgress(entry);
            pinIfNeeded(job);
            updateWakeLock();
            persistNow();
            notifyObserver(entry);
            notifyListeners();
            final String targetName = entry.fileName;
            final String targetMime = entry.mimeType;
            final long targetBytes = entry.totalBytes;
            pool.execute(() -> saveCompletedPart(job, existingPart, targetBytes, targetName, targetMime));
            return;
        }
        scheduleOrStart(job, false);
    }

    void cancel(long id) {
        final DownloadEntry entry = entries.get(id);
        if (entry == null) return;
        final ActiveJob job = activeJobs.get(id);
        if (job != null) {
            if (waitingQueue.remove(job)) {
                finishCancelled(job);
                return;
            }
            job.cancelled.set(true);
            final InputStream s = job.stream;
            if (s != null) {
                closeStreamAsync(s);
            } else {
                finishCancelled(job);
            }
        } else if (entry.status == DownloadEntry.Status.PAUSED) {
            store.deletePartFile(id);
            entry.bytesDone = 0;
            entry.eTag = null;
            entry.status = DownloadEntry.Status.CANCELLED;
            entry.speedBytesPerSec = 0;
            entry.errorMessage = null;
            entry.updatedAt = System.currentTimeMillis();
            notifications.cancelProgress(id);
            persistNow();
            notifyObserver(entry);
            notifyListeners();
            toast("Download cancelled");
        }
    }

    void pauseAll() {
        for (Long id : new ArrayList<>(activeJobs.keySet())) {
            pause(id);
        }
    }

    void resumeAll(GeckoRuntime runtime) {
        for (DownloadEntry e : getEntries()) {
            if (e.canResume()) resumeOrRetry(runtime, e.id);
        }
    }

    void removeEntry(long id, boolean deleteFile) {
        final DownloadEntry entry = entries.get(id);
        if (entry == null) return;
        final ActiveJob job = activeJobs.get(id);
        if (job != null) {
            job.removed.set(true);
            cancel(id);
        } else if (entry.status == DownloadEntry.Status.PAUSED) {
            cancel(id);
        }
        final DownloadEntry entryCopy = entry.copy();
        try {
            pool.execute(() -> {
                if (deleteFile) {
                    DownloadFileActions.deleteBackedFile(app, entryCopy);
                }
                store.deletePartFile(id);
            });
        } catch (RuntimeException ignored) {
            if (deleteFile) DownloadFileActions.deleteBackedFile(app, entryCopy);
            store.deletePartFile(id);
        }
        entries.remove(id);
        retryRequests.remove(id);
        observers.remove(id);
        notifications.cancelBoth(id);
        persistNow();
        notifyListeners();
    }

    void clearFinished() {
        clearFinishedSince(0L);
    }

    void clearPrivateFinishedEntries() {
        boolean changed = false;
        for (Long id : new ArrayList<>(entries.keySet())) {
            final DownloadEntry e = entries.get(id);
            if (e != null && e.isPrivate && !e.status.isInProgressOrPaused()) {
                store.deletePartFile(id);
                entries.remove(id);
                retryRequests.remove(id);
                observers.remove(id);
                notifications.cancelDone(id);
                changed = true;
            }
        }
        if (changed) {
            persistNow();
            notifyListeners();
        }
    }

    /**
     * Cancels active or paused private downloads (silently, without cancel toasts) and removes
     * all private entries and staging .part files when the last private tab closes.
     */
    void clearPrivateEntries() {
        boolean changed = false;
        for (Long id : new ArrayList<>(entries.keySet())) {
            final DownloadEntry e = entries.get(id);
            if (e == null || !e.isPrivate) continue;
            final ActiveJob job = activeJobs.get(id);
            if (job != null) {
                job.removed.set(true);
                if (waitingQueue.remove(job)) {
                    finishCancelled(job);
                } else {
                    job.cancelled.set(true);
                    final InputStream s = job.stream;
                    if (s != null) {
                        closeStreamAsync(s);
                    } else {
                        finishCancelled(job);
                    }
                }
            }
            store.deletePartFile(id);
            entries.remove(id);
            retryRequests.remove(id);
            observers.remove(id);
            notifications.cancelBoth(id);
            changed = true;
        }
        if (changed) {
            persistNow();
            notifyListeners();
        }
    }

    void clearFinishedSince(long sinceMs) {
        boolean changed = false;
        for (Long id : new ArrayList<>(entries.keySet())) {
            final DownloadEntry e = entries.get(id);
            if (e != null && !e.status.isInProgressOrPaused()) {
                final long ts = e.updatedAt > 0L ? e.updatedAt : e.createdAt;
                if (sinceMs > 0L && ts < sinceMs) continue;
                store.deletePartFile(id);
                entries.remove(id);
                retryRequests.remove(id);
                observers.remove(id);
                notifications.cancelDone(id);
                changed = true;
            }
        }
        if (changed) {
            persistNow();
            notifyListeners();
        }
    }

    int countFinishedSince(long sinceMs) {
        int count = 0;
        for (DownloadEntry e : entries.values()) {
            if (e != null && !e.status.isInProgressOrPaused()) {
                final long ts = e.updatedAt > 0L ? e.updatedAt : e.createdAt;
                if (sinceMs > 0L && ts < sinceMs) continue;
                count++;
            }
        }
        return count;
    }

    void clearStaleNotifications() {
        notifications.clearStaleNotifications(!activeJobs.isEmpty());
    }

    Notification placeholderNotification() {
        return notifications.placeholderNotification();
    }

    // ------------------------------------------------------------------
    // Queue & Job execution
    // ------------------------------------------------------------------

    private void scheduleOrStart(ActiveJob job, boolean immediateStream) {
        activeJobs.put(job.entry.id, job);
        if (immediateStream || runningCount() < MAX_PARALLEL) {
            job.entry.status = DownloadEntry.Status.RUNNING;
            job.entry.updatedAt = System.currentTimeMillis();
            notifications.postProgress(job.entry);
            pinIfNeeded(job);
            updateWakeLock();
            persistNow();
            notifyObserver(job.entry);
            notifyListeners();
            start(job);
        } else {
            job.entry.status = DownloadEntry.Status.QUEUED;
            job.entry.updatedAt = System.currentTimeMillis();
            waitingQueue.add(job);
            notifications.postProgress(job.entry);
            updateWakeLock();
            persistNow();
            notifyObserver(job.entry);
            notifyListeners();
        }
    }

    private int runningCount() {
        int count = 0;
        for (ActiveJob j : activeJobs.values()) {
            if (j.entry.status == DownloadEntry.Status.RUNNING
                    || j.entry.status == DownloadEntry.Status.SAVING) {
                count++;
            }
        }
        return count;
    }

    private void pumpQueue() {
        while (runningCount() < MAX_PARALLEL && !waitingQueue.isEmpty()) {
            final ActiveJob next = waitingQueue.poll();
            if (next == null || next.cancelled.get() || next.paused.get()) continue;
            if (!isCurrentJob(next)) continue;
            next.entry.status = DownloadEntry.Status.RUNNING;
            next.entry.updatedAt = System.currentTimeMillis();
            next.lastSpeedTimeMs = SystemClock.elapsedRealtime();
            next.lastSpeedBytes = next.entry.bytesDone;
            notifications.postProgress(next.entry);
            pinIfNeeded(next);
            updateWakeLock();
            persistNow();
            notifyObserver(next.entry);
            notifyListeners();
            start(next);
        }
    }

    private void start(final ActiveJob job) {
        final DownloadRequest r = job.request;
        final DownloadEntry e = job.entry;
        if (r.stream != null) {
            submitDirectStream(job, r.stream, r.length, e.fileName, e.mimeType);
        } else if (DataUri.isDataUri(r.url)) {
            pool.execute(() -> {
                final DataUri.Parsed p = DataUri.parse(r.url);
                if (p == null) {
                    main.post(() -> fail(job, "The data in this address is not valid"));
                    return;
                }
                final String fileName = DownloadNames.fileName(r.url, null, p.mime, LOOKUP);
                final String mimeType = DownloadNames.effectiveMime(fileName, p.mime, LOOKUP);
                final long totalBytes = p.data.length;
                main.post(() -> {
                    if (!isCurrentJob(job)) return;
                    e.fileName = fileName;
                    e.mimeType = mimeType;
                    e.totalBytes = totalBytes;
                    notifications.postProgress(e);
                    notifyObserver(e);
                    notifyListeners();
                });
                workDirect(job, new ByteArrayInputStream(p.data), totalBytes, fileName, mimeType);
            });
        } else {
            fetch(job);
        }
    }

    private GeckoWebExecutor executorFor(GeckoRuntime runtime) {
        final GeckoRuntime rt = runtime != null ? runtime : ExtensionManager.ensureRuntime(app);
        if (cachedExecutor == null || cachedRuntime != rt) {
            cachedRuntime = rt;
            cachedExecutor = new GeckoWebExecutor(rt);
        }
        return cachedExecutor;
    }

    private void fetch(final ActiveJob job) {
        final DownloadEntry e = job.entry;
        if (job.request == null || !DownloadFileActions.isHttpUrl(job.request.url)) {
            fail(job, "Unsupported download URL");
            return;
        }
        final File partFile = store.partFileFor(e.id);
        final long existingBytes = (e.resumable && partFile.exists()) ? partFile.length() : 0L;
        e.bytesDone = existingBytes;

        try {
            final WebRequest.Builder b = new WebRequest.Builder(job.request.url);
            if (job.request.referrer != null && !job.request.referrer.isEmpty()) {
                b.referrer(job.request.referrer);
            }
            if (job.request.method != null && !job.request.method.isEmpty()) {
                b.method(job.request.method);
            }
            if (job.request.body != null) {
                b.body(job.request.body);
            }
            if (job.request.headers != null && !job.request.headers.isEmpty()) {
                for (Map.Entry<String, String> h : job.request.headers.entrySet()) {
                    if (h.getKey() == null || h.getValue() == null) continue;
                    if (existingBytes > 0 && ("range".equalsIgnoreCase(h.getKey())
                            || "if-range".equalsIgnoreCase(h.getKey()))) {
                        continue;
                    }
                    b.addHeader(h.getKey(), h.getValue());
                }
            }
            if (existingBytes > 0) {
                b.addHeader("Range", "bytes=" + existingBytes + "-");
                if (e.eTag != null && !e.eTag.isEmpty()) {
                    b.addHeader("If-Range", e.eTag);
                }
            }
            final int flags = e.isPrivate
                    ? GeckoWebExecutor.FETCH_FLAGS_PRIVATE
                    : GeckoWebExecutor.FETCH_FLAGS_NONE;
            executorFor(job.runtime).fetch(b.build(), flags).accept(
                    resp -> {
                        if (resp == null) {
                            if (isCurrentJob(job)) fail(job, "No response");
                            return;
                        }
                        if (!isCurrentJob(job)) {
                            closeStreamAsync(resp.body);
                            return;
                        }
                        if (job.cancelled.get()) {
                            closeStreamAsync(resp.body);
                            finishCancelled(job);
                            return;
                        }
                        if (job.paused.get()) {
                            closeStreamAsync(resp.body);
                            finishPaused(job, existingBytes);
                            return;
                        }
                        if (resp.statusCode == 416 && existingBytes > 0 && !job.resetRangeRetried) {
                            closeStreamAsync(resp.body);
                            job.resetRangeRetried = true;
                            store.deletePartFile(e.id);
                            e.bytesDone = 0L;
                            e.eTag = null;
                            fetch(job);
                            return;
                        }
                        if (!job.request.allowHttpErrors && resp.statusCode >= 400) {
                            closeStreamAsync(resp.body);
                            fail(job, "The server answered HTTP " + resp.statusCode);
                            return;
                        }
                        if (resp.body == null) {
                            fail(job, "The server sent no data");
                            return;
                        }

                        final boolean isPartial = resp.statusCode == 206 && existingBytes > 0;
                        long initialDone = 0L;
                        boolean append = false;
                        long totalLength = -1L;

                        final String encoding = DownloadFileActions.header(resp.headers, "content-encoding");
                        final boolean identityEncoding = encoding == null || encoding.trim().isEmpty()
                                || encoding.trim().equalsIgnoreCase("identity");
                        final long contentLen = identityEncoding
                                ? DownloadFileActions.parseLong(
                                        DownloadFileActions.header(resp.headers, "content-length"))
                                : -1L;

                        if (isPartial) {
                            final DownloadCore.ContentRange cr = DownloadCore.parseContentRange(
                                    DownloadFileActions.header(resp.headers, "content-range"));
                            if (cr != null && cr.start == existingBytes) {
                                append = true;
                                initialDone = existingBytes;
                                if (cr.total > 0) {
                                    totalLength = cr.total;
                                } else if (contentLen > 0) {
                                    totalLength = existingBytes + contentLen;
                                } else if (e.totalBytes > 0) {
                                    totalLength = e.totalBytes;
                                }
                            } else {
                                // Missing, malformed, or mismatched Content-Range: restart cleanly
                                totalLength = (cr != null && cr.total > 0) ? cr.total : contentLen;
                            }
                        } else {
                            totalLength = contentLen;
                            final String acceptRanges = DownloadFileActions.header(resp.headers, "accept-ranges");
                            if (acceptRanges != null && "none".equalsIgnoreCase(acceptRanges.trim())) {
                                e.resumable = false;
                            }
                        }

                        final String mimeHint = DownloadFileActions.header(resp.headers, "content-type");
                        final String disp = DownloadFileActions.header(resp.headers, "content-disposition");
                        final String etag = DownloadFileActions.header(resp.headers, "etag");
                        if (!append) {
                            if (job.request.suggestedFileName == null) {
                                e.fileName = DownloadNames.fileName(
                                        resp.uri != null ? resp.uri : job.request.url, disp, mimeHint, LOOKUP);
                            }
                            e.mimeType = DownloadNames.effectiveMime(e.fileName, mimeHint, LOOKUP);
                            e.eTag = (etag != null && !etag.trim().isEmpty()) ? etag.trim() : null;
                        } else if (etag != null && !etag.trim().isEmpty()) {
                            e.eTag = etag.trim();
                        }
                        e.bytesDone = initialDone;
                        if (totalLength > 0) e.totalBytes = totalLength;
                        job.stream = resp.body;
                        job.lastSpeedTimeMs = SystemClock.elapsedRealtime();
                        job.lastSpeedBytes = initialDone;
                        try { resp.setReadTimeoutMillis(120_000); } catch (RuntimeException ignored) {}
                        notifications.postProgress(e);
                        persistAsync();
                        notifyObserver(e);
                        notifyListeners();
                        submitStagedPart(job, resp.body, partFile, append, initialDone, e.totalBytes,
                                e.fileName, e.mimeType);
                    },
                    error -> {
                        if (!isCurrentJob(job)) return;
                        if (job.cancelled.get()) {
                            finishCancelled(job);
                        } else if (job.paused.get()) {
                            finishPaused(job, existingBytes);
                        } else {
                            fail(job, DownloadFileActions.describe(error));
                        }
                    });
        } catch (RuntimeException ex) {
            fail(job, DownloadFileActions.describe(ex));
        }
    }

    private void submitDirectStream(final ActiveJob job, final InputStream in, final long total,
                                    final String fileName, final String mimeType) {
        pool.execute(() -> workDirect(job, in, total, fileName, mimeType));
    }

    private void submitStagedPart(final ActiveJob job, final InputStream in, final File partFile,
                                  final boolean append, final long initialDone, final long total,
                                  final String targetName, final String targetMime) {
        pool.execute(() -> workStaged(job, in, partFile, append, initialDone, total, targetName, targetMime));
    }

    // ------------------------------------------------------------------
    // Transfers (worker thread)
    // ------------------------------------------------------------------

    private void workDirect(final ActiveJob job, final InputStream in, final long total,
                            final String targetName, final String targetMime) {
        final DownloadSinks.AndroidSink sink;
        try {
            sink = DownloadSinks.createSink(app, targetName, targetMime);
        } catch (RuntimeException ex) {
            DownloadCore.closeQuietly(in);
            main.post(() -> fail(job, DownloadFileActions.describe(ex)));
            postStreamDone(job);
            return;
        }
        try {
            final DownloadCore.Result r = DownloadCore.run(
                    in, sink, 0L, total, job.paused, job.cancelled, true,
                    new DownloadCore.Throttle(PROGRESS_INTERVAL_MS, SystemClock::elapsedRealtime),
                    (done, tot) -> main.post(() -> onProgress(job, done, tot)));
            if (job.cancelled.get() || job.removed.get()) {
                sink.abort();
                main.post(() -> finishCancelled(job));
                return;
            }
            final Uri uri = sink.viewUri(app);
            final String localPath = sink.localPath();
            main.post(() -> finishOk(job, r.finalName, r.bytes, uri, localPath, sink::abort));
        } catch (DownloadCore.CancelledException ex) {
            main.post(() -> finishCancelled(job));
        } catch (DownloadCore.PausedException ex) {
            main.post(() -> finishCancelled(job));
        } catch (IOException | RuntimeException ex) {
            if (job.cancelled.get()) main.post(() -> finishCancelled(job));
            else main.post(() -> fail(job, DownloadFileActions.describe(ex)));
        } finally {
            postStreamDone(job);
        }
    }

    private void workStaged(final ActiveJob job, final InputStream in, final File partFile,
                            final boolean append, final long initialDone, final long total,
                            final String targetName, final String targetMime) {
        final DownloadEntry e = job.entry;
        final DownloadSinks.PartFileSink partSink = new DownloadSinks.PartFileSink(partFile, append);
        final DownloadCore.Result r;
        try {
            r = DownloadCore.run(
                    in, partSink, initialDone, total, job.paused, job.cancelled, false,
                    new DownloadCore.Throttle(PROGRESS_INTERVAL_MS, SystemClock::elapsedRealtime),
                    (done, tot) -> main.post(() -> onProgress(job, done, tot)));
        } catch (DownloadCore.PausedException ex) {
            main.post(() -> finishPaused(job, ex.bytesDone));
            return;
        } catch (DownloadCore.CancelledException ex) {
            main.post(() -> finishCancelled(job));
            return;
        } catch (IOException | RuntimeException ex) {
            if (job.cancelled.get()) {
                partSink.abort();
                main.post(() -> finishCancelled(job));
            } else if (job.paused.get()) {
                main.post(() -> finishPaused(job, partFile.exists() ? partFile.length() : initialDone));
            } else {
                main.post(() -> fail(job, DownloadFileActions.describe(ex)));
            }
            return;
        }

        // Move completed partial file into final Downloads storage
        main.post(() -> {
            if (isCurrentJob(job)) {
                e.status = DownloadEntry.Status.SAVING;
                e.speedBytesPerSec = 0;
                e.bytesDone = r.bytes;
                if (e.totalBytes <= 0) e.totalBytes = r.bytes;
                notifyObserver(e);
                notifyListeners();
            }
        });

        saveCompletedPart(job, partFile, r.bytes, targetName, targetMime);
    }

    private void saveCompletedPart(final ActiveJob job, final File partFile, final long expectedBytes,
                                   final String targetName, final String targetMime) {
        try {
            final DownloadSinks.AndroidSink dest = DownloadSinks.createSink(app, targetName, targetMime);
            final DownloadCore.Result saved;
            try (InputStream partIn = new FileInputStream(partFile)) {
                saved = DownloadCore.run(
                        partIn, dest, 0L, expectedBytes, null, job.cancelled, true,
                        new DownloadCore.Throttle(PROGRESS_INTERVAL_MS, SystemClock::elapsedRealtime),
                        (done, tot) -> main.post(() -> onSaveProgress(job, done, tot)));
            }
            if (job.cancelled.get() || job.removed.get()) {
                dest.abort();
                if (partFile.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    partFile.delete();
                }
                main.post(() -> finishCancelled(job));
                return;
            }
            //noinspection ResultOfMethodCallIgnored
            partFile.delete();
            final Uri uri = dest.viewUri(app);
            final String localPath = dest.localPath();
            main.post(() -> finishOk(job, saved.finalName, saved.bytes, uri, localPath, dest::abort));
        } catch (DownloadCore.CancelledException ex) {
            if (partFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                partFile.delete();
            }
            main.post(() -> finishCancelled(job));
        } catch (IOException | RuntimeException ex) {
            main.post(() -> fail(job, DownloadFileActions.describe(ex)));
        }
    }

    private void postStreamDone(ActiveJob job) {
        if (job == null || !job.streamDonePosted.compareAndSet(false, true)) return;
        final Runnable done = job.request == null ? null : job.request.onStreamDone;
        if (done != null) main.post(done);
    }

    // ------------------------------------------------------------------
    // Outcomes (UI thread)
    // ------------------------------------------------------------------

    private void onProgress(ActiveJob job, long done, long total) {
        if (!isCurrentJob(job)) return;
        final DownloadEntry e = job.entry;
        final long nowMono = SystemClock.elapsedRealtime();
        final long dt = nowMono - job.lastSpeedTimeMs;
        if (dt >= 400) {
            final long deltaBytes = Math.max(0L, done - job.lastSpeedBytes);
            final long instantSpeed = (deltaBytes * 1000L) / dt;
            e.speedBytesPerSec = e.speedBytesPerSec == 0
                    ? instantSpeed
                    : (e.speedBytesPerSec * 2L + instantSpeed) / 3L;
            job.lastSpeedTimeMs = nowMono;
            job.lastSpeedBytes = done;
        }
        e.bytesDone = done;
        if (total > 0) e.totalBytes = total;
        e.updatedAt = System.currentTimeMillis();
        notifications.postProgress(e);
        if (nowMono - job.lastPersistMs >= PERSIST_INTERVAL_MS) {
            job.lastPersistMs = nowMono;
            persistAsync();
        }
        notifyObserver(e);
        notifyListeners();
    }

    private void onSaveProgress(ActiveJob job, long done, long total) {
        if (!isCurrentJob(job)) return;
        final DownloadEntry e = job.entry;
        e.bytesDone = done;
        if (total > 0) e.totalBytes = total;
        e.updatedAt = System.currentTimeMillis();
        notifications.postProgress(e);
        notifyObserver(e);
        notifyListeners();
    }

    private void finishOk(ActiveJob job, String finalName, long finalBytes, Uri uri, String localPath,
                          Runnable abortIfDiscarded) {
        final DownloadEntry e = job.entry;
        if (!activeJobs.remove(e.id, job)) {
            if (abortIfDiscarded != null) {
                try { pool.execute(abortIfDiscarded); } catch (RuntimeException ignored) { abortIfDiscarded.run(); }
            }
            return;
        }
        retryRequests.remove(e.id);
        leave(job);

        final String shown = finalName == null || finalName.isEmpty() ? e.fileName : finalName;
        e.fileName = shown;
        e.bytesDone = finalBytes;
        e.totalBytes = finalBytes;
        e.speedBytesPerSec = 0;
        e.status = DownloadEntry.Status.COMPLETED;
        e.errorMessage = null;
        e.contentUri = uri != null ? uri.toString() : null;
        e.localPath = localPath;
        e.updatedAt = System.currentTimeMillis();
        if (e.isPrivate) {
            removePrivateEntryAfterFinish(e, "Downloaded " + shown);
            return;
        }
        pruneMemoryEntries();
        persistNow();
        notifyObserver(e);
        notifyListeners();

        notifications.postCompleted(e, shown, finalBytes, uri);
        toast("Downloaded " + shown);
        pumpQueue();
    }

    private void finishPaused(ActiveJob job, long bytesDone) {
        final DownloadEntry e = job.entry;
        if (!activeJobs.remove(e.id, job)) return;
        leave(job);
        if (job.removed.get()) {
            pumpQueue();
            return;
        }
        e.bytesDone = Math.max(0L, bytesDone);
        e.speedBytesPerSec = 0;
        e.status = DownloadEntry.Status.PAUSED;
        e.errorMessage = null;
        e.updatedAt = System.currentTimeMillis();
        persistNow();
        notifyObserver(e);
        notifyListeners();
        pumpQueue();
    }

    private void fail(ActiveJob job, String reason) {
        final DownloadEntry e = job.entry;
        if (!activeJobs.remove(e.id, job)) return;
        leave(job);
        if (job.removed.get()) {
            pumpQueue();
            return;
        }

        e.speedBytesPerSec = 0;
        e.status = DownloadEntry.Status.FAILED;
        e.errorMessage = reason;
        e.updatedAt = System.currentTimeMillis();
        if (e.isPrivate) {
            removePrivateEntryAfterFinish(e, "Download failed: " + reason);
            return;
        }
        pruneMemoryEntries();
        persistNow();
        notifyObserver(e);
        notifyListeners();

        notifications.postFailed(e, reason);
        toast("Download failed: " + reason);
        pumpQueue();
    }

    private void finishCancelled(ActiveJob job) {
        final DownloadEntry e = job.entry;
        if (!activeJobs.remove(e.id, job)) return;
        leave(job);

        store.deletePartFile(e.id);
        if (job.removed.get()) {
            pumpQueue();
            return;
        }
        e.bytesDone = 0;
        e.eTag = null;
        e.speedBytesPerSec = 0;
        e.status = DownloadEntry.Status.CANCELLED;
        e.errorMessage = null;
        e.updatedAt = System.currentTimeMillis();
        if (e.isPrivate) {
            removePrivateEntryAfterFinish(e, "Download cancelled");
            return;
        }
        pruneMemoryEntries();
        persistNow();
        notifyObserver(e);
        notifyListeners();
        toast("Download cancelled");
        pumpQueue();
    }

    private void removePrivateEntryAfterFinish(DownloadEntry e, String toastMessage) {
        notifyObserver(e);
        store.deletePartFile(e.id);
        entries.remove(e.id);
        retryRequests.remove(e.id);
        observers.remove(e.id);
        notifications.cancelBoth(e.id);
        notifyListeners();
        toast(toastMessage);
        pumpQueue();
    }

    private void pruneMemoryEntries() {
        while (entries.size() > MAX_IN_MEMORY_ENTRIES) {
            DownloadEntry oldest = null;
            for (DownloadEntry candidate : entries.values()) {
                if (candidate == null || candidate.status.isInProgressOrPaused()) continue;
                final long candTs = candidate.updatedAt > 0L ? candidate.updatedAt : candidate.createdAt;
                final long oldTs = oldest == null ? Long.MAX_VALUE
                        : (oldest.updatedAt > 0L ? oldest.updatedAt : oldest.createdAt);
                if (oldest == null || candTs < oldTs) {
                    oldest = candidate;
                }
            }
            if (oldest == null) break;
            entries.remove(oldest.id);
            retryRequests.remove(oldest.id);
            observers.remove(oldest.id);
        }
    }

    private void leave(ActiveJob job) {
        if (job.pinned) {
            job.pinned = false;
            final ActiveJob next = firstRunningJob();
            if (next != null) pin(next);
            else DownloadService.release();
        }
        notifications.cancelProgress(job.entry.id);
        postStreamDone(job);
        updateWakeLock();
    }

    private void persistNow() {
        store.saveAsync(nextId, new ArrayList<>(entries.values()));
    }

    private void persistAsync() {
        store.saveAsync(nextId, new ArrayList<>(entries.values()));
    }

    // ------------------------------------------------------------------
    // Foreground service and wake lock
    // ------------------------------------------------------------------

    private void pinIfNeeded(ActiveJob job) {
        for (ActiveJob other : activeJobs.values()) if (other.pinned) return;
        pin(job);
    }

    private void pin(ActiveJob job) {
        job.pinned = true;
        DownloadService.pin(app, DownloadNotifications.progressId(job.entry.id),
                notifications.buildProgress(job.entry));
    }

    private ActiveJob firstRunningJob() {
        for (ActiveJob j : activeJobs.values()) {
            if (j.entry.status == DownloadEntry.Status.RUNNING
                    || j.entry.status == DownloadEntry.Status.SAVING) {
                return j;
            }
        }
        return null;
    }

    private void updateWakeLock() {
        try {
            if (activeJobs.isEmpty()) {
                if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
            } else {
                if (wakeLock == null) {
                    final PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
                    if (pm != null) {
                        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SpoonGecko:download");
                        wakeLock.setReferenceCounted(false);
                    }
                }
                if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire(WAKE_TIMEOUT_MS);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "download wake lock failed", e);
        }
    }

    // ------------------------------------------------------------------
    // Forwarding helpers (preserve caller signatures)
    // ------------------------------------------------------------------

    static boolean isApkEntry(DownloadEntry e) {
        return DownloadFileActions.isApkEntry(e);
    }

    static boolean isTorrentEntry(DownloadEntry e) {
        return DownloadFileActions.isTorrentEntry(e);
    }

    static String effectiveViewMime(DownloadEntry e) {
        return DownloadFileActions.effectiveViewMime(e);
    }

    static boolean canRequestPackageInstalls(Context ctx) {
        return DownloadFileActions.canRequestPackageInstalls(ctx);
    }

    Uri resolveViewUri(DownloadEntry e) {
        return DownloadFileActions.resolveViewUri(app, e);
    }

    boolean isBackedFilePresent(DownloadEntry e) {
        return DownloadFileActions.isBackedFilePresent(app, e);
    }

    void checkBackedFilePresentAsync(DownloadEntry e, Consumer<Boolean> callback) {
        if (callback == null) return;
        final DownloadEntry copy = e != null ? e.copy() : null;
        if (copy == null) {
            main.post(() -> callback.accept(Boolean.FALSE));
            return;
        }
        try {
            pool.execute(() -> {
                final boolean present = DownloadFileActions.isBackedFilePresent(app, copy);
                main.post(() -> callback.accept(present));
            });
        } catch (RuntimeException ignored) {
            main.post(() -> callback.accept(Boolean.FALSE));
        }
    }

    boolean openDownloadedFile(Context ctx, DownloadEntry e) {
        return DownloadFileActions.openDownloadedFile(app, ctx, e, false);
    }

    boolean openDownloadedFileVerified(Context ctx, DownloadEntry e) {
        return DownloadFileActions.openDownloadedFile(app, ctx, e, true);
    }

    boolean shareDownloadedFile(Context ctx, DownloadEntry e) {
        return DownloadFileActions.shareDownloadedFile(app, ctx, e);
    }

    static void openDownloadsFolder(Context ctx) {
        DownloadFileActions.openDownloadsFolder(ctx);
    }

    static File uniqueFile(File dir, String name) {
        return DownloadSinks.uniqueFile(dir, name);
    }

    static boolean isHttpUrl(String url) {
        return DownloadFileActions.isHttpUrl(url);
    }

    private void toast(String message) {
        try {
            Toast.makeText(app, message, Toast.LENGTH_SHORT).show();
        } catch (RuntimeException e) {
            Log.w(TAG, "toast failed", e);
        }
    }
}
