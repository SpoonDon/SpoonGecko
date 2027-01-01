package com.spoongecko.browser;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;

import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Coordinates automatic & manual GitHub Release update checks, WorkManager
 * scheduling, internal APK update downloads, signature verification, OEM-safe
 * unknown-apps permission recovery, and automatic PackageInstaller prompts.
 *
 * <p>Stateless APK/verification/formatting helpers live in {@link AppUpdateApkUtils},
 * notifications in {@link AppUpdateNotifications}, and glass dialog UI in
 * {@link AppUpdateDialogs}.
 */
public final class AppUpdateManager {

    /**
     * Unexported receiver for Android {@link PackageInstaller} session commit callbacks
     * during SpoonGecko's in-app self-update installation. Embedded here so builds do not
     * depend on an extra top-level receiver file.
     */
    public static final class InstallReceiver extends BroadcastReceiver {

        @Override
        public void onReceive(Context context, Intent intent) {
            if (context == null || intent == null) return;
            if (!ACTION_INSTALL_STATUS.equals(intent.getAction())) return;

            final int sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);
            final int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            final String message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            final Intent confirmIntent = extractConfirmIntent(intent);

            onPackageInstallerStatus(context, sessionId, status, message, confirmIntent);
        }

        private static Intent extractConfirmIntent(Intent intent) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                return intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
            }
            return extractLegacyConfirmIntent(intent);
        }

        @SuppressWarnings("deprecation")
        private static Intent extractLegacyConfirmIntent(Intent intent) {
            return intent.getParcelableExtra(Intent.EXTRA_INTENT);
        }
    }

    private static final String TAG = "SpoonGecko";
    private static final String UNIQUE_WORK_NAME = "spoongecko-app-updates";
    private static final long INSTALL_CALLBACK_WATCHDOG_MS = 15_000L;

    static final String ACTION_SHOW_UPDATE = "com.spoongecko.browser.action.SHOW_APP_UPDATE";
    static final String ACTION_INSTALL_STATUS = "com.spoongecko.browser.action.APP_UPDATE_INSTALL_STATUS";
    static final int REQ_UNKNOWN_APP_SOURCES = 0x7102;
    static final int REQ_POST_NOTIFICATIONS = 0x7103;

    private enum Phase {
        IDLE,
        DOWNLOADING,
        VERIFYING,
        AWAITING_PERMISSION,
        INSTALLING,
        AWAITING_USER_CONFIRM
    }

    private static final Object CHECK_LOCK = new Object();
    private static final int MAX_WATCHDOG_RETRIES = 4;
    private static final AtomicReference<HttpURLConnection> ACTIVE_DOWNLOAD_CONN =
            new AtomicReference<>();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService CHECK_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "spoongecko-app-update-check");
        t.setDaemon(true);
        return t;
    });
    private static final ExecutorService DOWNLOAD_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "spoongecko-app-update-dl");
        t.setDaemon(true);
        return t;
    });

    // Self-update pipeline state (volatile for safe visibility across background/UI threads)
    private static volatile Phase currentPhase = Phase.IDLE;
    private static volatile AppUpdateClient.ReleaseInfo activeRelease;
    private static volatile String activeInstalledVersion = "";
    private static volatile AtomicBoolean activeCancelFlag;
    private static long lastBytesDownloaded = 0L;
    private static long lastTotalBytes = -1L;
    private static long lastSpeedBytesPerSec = 0L;
    private static String lastStatusText = "";
    private static boolean progressHiddenByUser = false;

    private static volatile File verifiedApkFile;
    private static volatile String verifiedApkTag;
    private static volatile Intent pendingConfirmIntent;
    private static volatile boolean awaitingPermissionFromSettings = false;
    private static volatile boolean pendingInstallOnResume = false;
    private static volatile int activePackageSessionId = -1;
    private static volatile boolean fallbackUsedForCurrentInstall = false;

    private static WeakReference<Activity> foregroundActivityRef = new WeakReference<>(null);
    private static boolean foregroundActivityResumed = false;
    private static Runnable installWatchdogRunnable;
    private static long lastNotifProgressMs = 0L;

    static final class CheckOutcome {
        enum Type { UPDATE_AVAILABLE, UP_TO_DATE, NO_RELEASES, ERROR }

        final Type type;
        final AppUpdateClient.ReleaseInfo release;
        final String installedVersion;
        final String errorMessage;

        private CheckOutcome(Type type, AppUpdateClient.ReleaseInfo release,
                             String installedVersion, String errorMessage) {
            this.type = type;
            this.release = release;
            this.installedVersion = installedVersion;
            this.errorMessage = errorMessage;
        }

        static CheckOutcome updateAvailable(AppUpdateClient.ReleaseInfo release, String installed) {
            return new CheckOutcome(Type.UPDATE_AVAILABLE, release, installed, null);
        }

        static CheckOutcome upToDate(AppUpdateClient.ReleaseInfo release, String installed) {
            return new CheckOutcome(Type.UP_TO_DATE, release, installed, null);
        }

        static CheckOutcome noReleases(String installed) {
            return new CheckOutcome(Type.NO_RELEASES, null, installed, null);
        }

        static CheckOutcome error(String installed, String errorMessage) {
            return new CheckOutcome(Type.ERROR, null, installed, errorMessage);
        }
    }

    private static final AppUpdateDialogs.UpdateDialogCallbacks UPDATE_DIALOG_CALLBACKS =
            new AppUpdateDialogs.UpdateDialogCallbacks() {
                @Override
                public void onStartDownload(Activity activity, AppUpdateClient.ReleaseInfo release,
                                            String installedVersion, Runnable onStateChanged) {
                    startApkUpdateDownload(activity, release, installedVersion, onStateChanged);
                }

                @Override
                public void onOpenReleasePage(Activity activity, String url) {
                    openReleasePage(activity, url);
                }
            };

    private static final AppUpdateDialogs.ProgressCallbacks PROGRESS_CALLBACKS =
            new AppUpdateDialogs.ProgressCallbacks() {
                @Override
                public void onHidden() {
                    progressHiddenByUser = true;
                }

                @Override
                public void onCancelled(Activity activity) {
                    if (activeCancelFlag != null) activeCancelFlag.set(true);
                    disconnectActiveDownloadAsync();
                    cancelInstallCallbackWatchdog();
                    currentPhase = Phase.IDLE;
                    progressHiddenByUser = false;
                    verifiedApkFile = null;
                    verifiedApkTag = null;
                    pendingConfirmIntent = null;
                    pendingInstallOnResume = false;
                    activeRelease = null;
                    cancelNotification(activity);
                }
            };

    private static final AppUpdateDialogs.UnknownAppsCallbacks UNKNOWN_APPS_CALLBACKS =
            new AppUpdateDialogs.UnknownAppsCallbacks() {
                @Override
                public void onOpenSettings(Activity activity, File stagedApk) {
                    awaitingPermissionFromSettings = true;
                    if (!openUnknownAppSourcesSettings(activity)) {
                        awaitingPermissionFromSettings = false;
                        openVerifiedStagedApk(activity, stagedApk);
                    }
                }

                @Override
                public void onTryInstaller(Activity activity, File stagedApk) {
                    awaitingPermissionFromSettings = false;
                    currentPhase = Phase.IDLE;
                    if (!AppUpdateDialogs.isActivityUsable(activity)) return;
                    openVerifiedStagedApk(activity, stagedApk);
                }

                @Override
                public void onCancelled() {
                    awaitingPermissionFromSettings = false;
                    currentPhase = Phase.IDLE;
                }
            };

    private AppUpdateManager() {}

    // ------------------------------------------------------------------
    // Version & cached release helpers
    // ------------------------------------------------------------------

    static String getInstalledVersionName(Context ctx) {
        try {
            final PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            if (pi.versionName != null && !pi.versionName.trim().isEmpty()) {
                return pi.versionName.trim();
            }
        } catch (Exception ignored) {}
        return "0.0.1";
    }

    static AppUpdateClient.ReleaseInfo getCachedAvailableUpdate(Context ctx) {
        final AppUpdateClient.ReleaseInfo cached =
                AppUpdateClient.ReleaseInfo.fromJsonString(BrowserSettings.getCachedReleaseJson(ctx));
        if (cached == null) return null;
        final String installed = getInstalledVersionName(ctx);
        return AppVersion.isNewer(cached.versionName, installed) ? cached : null;
    }

    static boolean canRequestPackageInstalls(Context ctx) {
        if (ctx == null) return false;
        try {
            return ctx.getPackageManager().canRequestPackageInstalls();
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // WorkManager scheduling
    // ------------------------------------------------------------------

    static void ensureScheduled(Context ctx) {
        scheduleInternal(ctx, false);
    }

    static void reschedule(Context ctx) {
        scheduleInternal(ctx, true);
    }

    private static void scheduleInternal(Context ctx, boolean replaceExisting) {
        if (ctx == null) return;
        final Context app = ctx.getApplicationContext();
        final BrowserSettings.AppUpdateInterval interval = BrowserSettings.getAppUpdateInterval(app);
        try {
            final WorkManager wm = WorkManager.getInstance(app);
            if (interval == BrowserSettings.AppUpdateInterval.NEVER || interval.days <= 0L) {
                wm.cancelUniqueWork(UNIQUE_WORK_NAME);
                return;
            }
            final Constraints constraints = new Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build();
            final PeriodicWorkRequest request = new PeriodicWorkRequest.Builder(
                    AppUpdateWorker.class,
                    interval.days, TimeUnit.DAYS)
                    .setConstraints(constraints)
                    .build();
            wm.enqueueUniquePeriodicWork(
                    UNIQUE_WORK_NAME,
                    replaceExisting ? ExistingPeriodicWorkPolicy.UPDATE : ExistingPeriodicWorkPolicy.KEEP,
                    request);
        } catch (RuntimeException e) {
            Log.w(TAG, "scheduling app updates failed", e);
        }
    }

    // ------------------------------------------------------------------
    // Update check execution
    // ------------------------------------------------------------------

    static void maybeAutoCheckIfDue(Context ctx) {
        if (ctx == null) return;
        final Context app = ctx.getApplicationContext();
        final BrowserSettings.AppUpdateInterval interval = BrowserSettings.getAppUpdateInterval(app);
        if (interval == BrowserSettings.AppUpdateInterval.NEVER || interval.days <= 0L) return;

        final long last = BrowserSettings.getLastAppUpdateCheckMs(app);
        final long periodMs = TimeUnit.DAYS.toMillis(interval.days);
        if (last > 0L && System.currentTimeMillis() - last < periodMs) return;

        checkAsync(app, true, null);
    }

    static void checkAsync(Context ctx, boolean isBackground, Consumer<CheckOutcome> callback) {
        final Context app = ctx.getApplicationContext();
        CHECK_EXECUTOR.execute(() -> {
            final CheckOutcome outcome = checkNowSync(app, isBackground);
            if (callback != null) {
                MAIN.post(() -> callback.accept(outcome));
            }
        });
    }

    static CheckOutcome checkNowSync(Context ctx, boolean isBackground) {
        final Context app = ctx.getApplicationContext();
        final String installedVersion = getInstalledVersionName(app);
        final AppUpdateClient.ReleaseInfo cachedRelease;
        final String etag;
        synchronized (CHECK_LOCK) {
            cachedRelease = AppUpdateClient.ReleaseInfo.fromJsonString(
                    BrowserSettings.getCachedReleaseJson(app));
            etag = cachedRelease != null ? BrowserSettings.getCachedReleaseEtag(app) : "";
        }

        AppUpdateClient.FetchResult fetch = AppUpdateClient.fetchLatestRelease(
                installedVersion, etag, Build.SUPPORTED_ABIS);

        AppUpdateClient.ReleaseInfo latest = null;
        if (fetch.status == AppUpdateClient.FetchResult.Status.NOT_MODIFIED) {
            latest = cachedRelease;
            if (latest == null) {
                fetch = AppUpdateClient.fetchLatestRelease(
                        installedVersion, null, Build.SUPPORTED_ABIS);
            }
        }

        synchronized (CHECK_LOCK) {
            if (fetch.status == AppUpdateClient.FetchResult.Status.OK && fetch.release != null) {
                latest = fetch.release;
                final String serialized = latest.toJsonString();
                if (serialized != null) {
                    BrowserSettings.saveCachedRelease(app, fetch.etag, serialized);
                }
            } else if (fetch.status == AppUpdateClient.FetchResult.Status.NO_RELEASES) {
                BrowserSettings.clearCachedRelease(app);
                BrowserSettings.setLastAppUpdateCheckMs(app, System.currentTimeMillis());
                cancelNotification(app);
                return CheckOutcome.noReleases(installedVersion);
            } else if (fetch.status != AppUpdateClient.FetchResult.Status.NOT_MODIFIED) {
                return CheckOutcome.error(installedVersion, fetch.errorMessage);
            }

            if (latest == null) {
                return CheckOutcome.error(installedVersion, "No release metadata available");
            }

            BrowserSettings.setLastAppUpdateCheckMs(app, System.currentTimeMillis());

            if (AppVersion.isNewer(latest.versionName, installedVersion)) {
                if (isBackground && currentPhase == Phase.IDLE) {
                    final String lastNotified = BrowserSettings.getLastNotifiedAppVersion(app);
                    final String skipped = BrowserSettings.getSkippedAppVersion(app);
                    if (!latest.tagName.equals(lastNotified) && !latest.tagName.equals(skipped)) {
                        if (postUpdateNotification(app, latest, installedVersion)) {
                            BrowserSettings.setLastNotifiedAppVersion(app, latest.tagName);
                        }
                    }
                }
                return CheckOutcome.updateAvailable(latest, installedVersion);
            } else {
                AppUpdateApkUtils.cleanupStagedUpdates(UploadFileProvider.stagedRoot(app), null);
                cancelNotification(app);
                return CheckOutcome.upToDate(latest, installedVersion);
            }
        }
    }

    // ------------------------------------------------------------------
    // Forwarding helpers (preserve caller signatures)
    // ------------------------------------------------------------------

    static boolean hasNotificationPermission(Context ctx) {
        return AppUpdateNotifications.hasNotificationPermission(ctx);
    }

    static void requestNotificationPermissionIfNeeded(Activity activity, boolean onlyOnce) {
        AppUpdateNotifications.requestNotificationPermissionIfNeeded(activity, onlyOnce);
    }

    static boolean postUpdateNotification(Context ctx, AppUpdateClient.ReleaseInfo release,
                                          String installedVersion) {
        return AppUpdateNotifications.postUpdateNotification(ctx, release, installedVersion);
    }

    static void cancelNotification(Context ctx) {
        AppUpdateNotifications.cancelNotification(ctx);
    }

    static String cleanReleaseNotes(String raw) {
        return AppUpdateApkUtils.cleanReleaseNotes(raw);
    }

    static void dismissDialogs(Activity activity) {
        if (activity == null) return;
        if (foregroundActivityRef.get() == activity) {
            foregroundActivityRef.clear();
            foregroundActivityResumed = false;
        }
        AppUpdateDialogs.dismissDialogs(activity);
    }

    // ------------------------------------------------------------------
    // Lifecycle hooks & notification tap entrypoint
    // ------------------------------------------------------------------

    static boolean handleShowUpdateIntent(Activity activity) {
        if (!AppUpdateDialogs.isActivityUsable(activity)) return false;
        foregroundActivityRef = new WeakReference<>(activity);
        foregroundActivityResumed = true;

        if (pendingConfirmIntent != null) {
            final Intent confirm = pendingConfirmIntent;
            pendingConfirmIntent = null;
            pendingInstallOnResume = false;
            currentPhase = Phase.IDLE;
            cancelNotification(activity);
            launchConfirmIntentOrFallback(activity, confirm);
            return true;
        }

        if (currentPhase == Phase.DOWNLOADING || currentPhase == Phase.VERIFYING
                || currentPhase == Phase.INSTALLING) {
            progressHiddenByUser = false;
            showOrUpdateProgressDialog(activity);
            return true;
        }

        if ((currentPhase == Phase.AWAITING_PERMISSION || pendingInstallOnResume)
                && verifiedApkFile != null && verifiedApkFile.isFile()) {
            pendingInstallOnResume = false;
            cancelNotification(activity);
            proceedWithVerifiedApk(activity, verifiedApkFile);
            return true;
        }
        return false;
    }

    static void onActivityResumed(Activity activity) {
        if (!AppUpdateDialogs.isActivityUsable(activity)) return;
        foregroundActivityRef = new WeakReference<>(activity);
        foregroundActivityResumed = true;

        if (pendingConfirmIntent != null) {
            final Intent confirm = pendingConfirmIntent;
            pendingConfirmIntent = null;
            pendingInstallOnResume = false;
            currentPhase = Phase.IDLE;
            cancelNotification(activity);
            MAIN.post(() -> {
                if (AppUpdateDialogs.isActivityUsable(activity) && foregroundActivityResumed) {
                    launchConfirmIntentOrFallback(activity, confirm);
                } else {
                    pendingConfirmIntent = confirm;
                    currentPhase = Phase.AWAITING_USER_CONFIRM;
                }
            });
            return;
        }

        if (awaitingPermissionFromSettings) {
            awaitingPermissionFromSettings = false;
            schedulePermissionReturnCheck(activity);
            return;
        }

        if (pendingInstallOnResume && verifiedApkFile != null && verifiedApkFile.isFile()) {
            pendingInstallOnResume = false;
            cancelNotification(activity);
            MAIN.post(() -> {
                if (AppUpdateDialogs.isActivityUsable(activity) && foregroundActivityResumed
                        && verifiedApkFile != null && verifiedApkFile.isFile()) {
                    proceedWithVerifiedApk(activity, verifiedApkFile);
                }
            });
        }
    }

    static void onActivityPaused(Activity activity) {
        if (foregroundActivityRef.get() == activity) {
            foregroundActivityResumed = false;
        }
    }

    static boolean handleActivityResult(Activity activity, int requestCode) {
        if (requestCode != REQ_UNKNOWN_APP_SOURCES) return false;
        if (AppUpdateDialogs.isActivityUsable(activity)) {
            foregroundActivityRef = new WeakReference<>(activity);
            foregroundActivityResumed = true;
        }
        if (awaitingPermissionFromSettings) {
            awaitingPermissionFromSettings = false;
            schedulePermissionReturnCheck(activity);
        }
        return true;
    }

    private static void schedulePermissionReturnCheck(Activity activity) {
        final WeakReference<Activity> ref = new WeakReference<>(activity);
        MAIN.postDelayed(() -> {
            final Activity act = ref.get();
            if (!AppUpdateDialogs.isActivityUsable(act)) return;
            final File apk = verifiedApkFile;
            if (apk == null || !apk.isFile()) return;
            if (canRequestPackageInstalls(act)) {
                beginPackageInstall(act, apk);
            } else {
                currentPhase = Phase.IDLE;
                Toast.makeText(act,
                        act.getString(R.string.app_update_perm_still_denied),
                        Toast.LENGTH_LONG).show();
            }
        }, 150L);
    }

    // ------------------------------------------------------------------
    // Update dialog & internal self-update download
    // ------------------------------------------------------------------

    static AlertDialog showUpdateDialog(final Activity activity,
                                        final AppUpdateClient.ReleaseInfo release,
                                        final String installedVersion,
                                        final Runnable onStateChanged) {
        if (!AppUpdateDialogs.isActivityUsable(activity) || release == null) {
            return null;
        }
        foregroundActivityRef = new WeakReference<>(activity);
        foregroundActivityResumed = true;

        if ((currentPhase == Phase.DOWNLOADING || currentPhase == Phase.VERIFYING
                || currentPhase == Phase.INSTALLING)
                && activeRelease != null && release.tagName.equals(activeRelease.tagName)) {
            progressHiddenByUser = false;
            showOrUpdateProgressDialog(activity);
            return AppUpdateDialogs.getProgressDialog();
        }

        final boolean alreadyStaged = isStagedApkReadyOnDisk(activity, release);
        return AppUpdateDialogs.showUpdateDialog(
                activity, release, installedVersion, alreadyStaged, onStateChanged,
                UPDATE_DIALOG_CALLBACKS);
    }

    private static boolean isStagedApkReadyOnDisk(Context ctx, AppUpdateClient.ReleaseInfo release) {
        if (ctx == null || release == null) return false;
        if (verifiedApkFile != null && verifiedApkFile.isFile()
                && release.tagName.equals(verifiedApkTag)
                && (release.apkSizeBytes <= 0L || verifiedApkFile.length() == release.apkSizeBytes)) {
            return true;
        }
        final File candidate = AppUpdateApkUtils.stagedApkFileForRelease(ctx, release);
        if (candidate == null || !candidate.isFile() || candidate.length() <= 0L) return false;
        return release.apkSizeBytes <= 0L || candidate.length() == release.apkSizeBytes;
    }

    private static void startApkUpdateDownload(final Activity activity,
                                               final AppUpdateClient.ReleaseInfo release,
                                               final String installedVersion,
                                               final Runnable onStateChanged) {
        if (release == null || release.apkDownloadUrl == null) {
            openReleasePage(activity, release != null ? release.htmlUrl : AppUpdateClient.GITHUB_RELEASES_PAGE_URL);
            return;
        }
        if (release.tagName.equals(BrowserSettings.getSkippedAppVersion(activity))) {
            BrowserSettings.setSkippedAppVersion(activity, "");
        }
        cancelNotification(activity);
        requestNotificationPermissionIfNeeded(activity, true);
        if (onStateChanged != null) onStateChanged.run();

        foregroundActivityRef = new WeakReference<>(activity);
        foregroundActivityResumed = true;
        activeRelease = release;
        final String installedVerSnapshot = installedVersion == null || installedVersion.trim().isEmpty()
                ? getInstalledVersionName(activity) : installedVersion.trim();
        activeInstalledVersion = installedVerSnapshot;
        progressHiddenByUser = false;
        pendingConfirmIntent = null;
        pendingInstallOnResume = false;
        awaitingPermissionFromSettings = false;
        fallbackUsedForCurrentInstall = false;
        lastBytesDownloaded = 0L;
        lastTotalBytes = release.apkSizeBytes;
        lastSpeedBytesPerSec = 0L;
        lastNotifProgressMs = 0L;

        final Context appCtx = activity.getApplicationContext();
        final File finalApk = AppUpdateApkUtils.stagedApkFileForRelease(appCtx, release);
        final File partFile = AppUpdateApkUtils.stagedPartFileForRelease(appCtx, release);

        // Reuse an already-downloaded & intact APK if present for this exact release.
        if (finalApk != null && finalApk.isFile() && finalApk.length() > 0L
                && (release.apkSizeBytes <= 0L || finalApk.length() == release.apkSizeBytes)) {
            if (activeCancelFlag != null) {
                activeCancelFlag.set(true);
            }
            final AtomicBoolean verifyCancelFlag = new AtomicBoolean(false);
            activeCancelFlag = verifyCancelFlag;
            currentPhase = Phase.VERIFYING;
            lastStatusText = activity.getString(R.string.app_update_status_verifying);
            showOrUpdateProgressDialog(activity);
            DOWNLOAD_EXECUTOR.execute(() -> {
                final boolean valid = !verifyCancelFlag.get()
                        && AppUpdateApkUtils.verifyApkMatchesInstalledApp(appCtx, finalApk);
                MAIN.post(() -> {
                    if (verifyCancelFlag.get() || activeCancelFlag != verifyCancelFlag
                            || currentPhase != Phase.VERIFYING) {
                        return;
                    }
                    if (valid) {
                        onApkVerified(appCtx, release, finalApk);
                    } else {
                        // Corrupt or mismatched cache: delete and download fresh.
                        //noinspection ResultOfMethodCallIgnored
                        finalApk.delete();
                        beginInternalHttpDownload(appCtx, release, installedVerSnapshot, finalApk, partFile);
                    }
                });
            });
            return;
        }

        beginInternalHttpDownload(appCtx, release, installedVerSnapshot, finalApk, partFile);
    }

    private static void beginInternalHttpDownload(Context appCtx,
                                                  AppUpdateClient.ReleaseInfo release,
                                                  String installedVersionSnapshot,
                                                  File finalApk,
                                                  File partFile) {
        if (activeCancelFlag != null) {
            activeCancelFlag.set(true);
        }
        final AtomicBoolean cancelFlag = new AtomicBoolean(false);
        activeCancelFlag = cancelFlag;
        currentPhase = Phase.DOWNLOADING;
        lastBytesDownloaded = 0L;
        lastTotalBytes = release.apkSizeBytes;
        lastSpeedBytesPerSec = 0L;
        lastStatusText = appCtx.getString(R.string.app_update_status_connecting);

        final Activity fg = getUsableForegroundActivity();
        if (fg != null && !progressHiddenByUser) {
            showOrUpdateProgressDialog(fg);
        }

        DOWNLOAD_EXECUTOR.execute(() -> {
            final File stagedDir = UploadFileProvider.stagedRoot(appCtx);
            AppUpdateApkUtils.cleanupStagedUpdates(stagedDir, null);

            final AppUpdateClient.ApkDownloadResult dlResult = AppUpdateClient.downloadApkToFile(
                    release.apkDownloadUrl,
                    release.apkSizeBytes,
                    AppUpdateApkUtils.MAX_UPDATE_APK_BYTES,
                    installedVersionSnapshot,
                    partFile,
                    cancelFlag,
                    ACTIVE_DOWNLOAD_CONN,
                    (bytesDone, totalBytes, speedBps) -> MAIN.post(() -> {
                        if (cancelFlag.get() || activeCancelFlag != cancelFlag) return;
                        currentPhase = Phase.DOWNLOADING;
                        lastBytesDownloaded = bytesDone;
                        lastTotalBytes = totalBytes;
                        lastSpeedBytesPerSec = speedBps;
                        lastStatusText = appCtx.getString(R.string.app_update_status_downloading);
                        updateProgressUiIfShowing();
                        final long now = android.os.SystemClock.elapsedRealtime();
                        if (now - lastNotifProgressMs >= 650L) {
                            lastNotifProgressMs = now;
                            AppUpdateNotifications.postDownloadProgressNotification(
                                    appCtx, release.tagName, bytesDone, totalBytes);
                        }
                    }));

            if (!dlResult.success) {
                //noinspection ResultOfMethodCallIgnored
                if (partFile != null) partFile.delete();
                MAIN.post(() -> {
                    if (activeCancelFlag != cancelFlag) return;
                    cancelNotification(appCtx);
                    currentPhase = Phase.IDLE;
                    AppUpdateDialogs.dismissProgressDialog();
                    if (!dlResult.cancelled) {
                        final Activity act = getUsableForegroundActivity();
                        if (act != null) {
                            final String msg = dlResult.errorMessage != null && !dlResult.errorMessage.isEmpty()
                                    ? dlResult.errorMessage : "Update download failed";
                            Toast.makeText(act, msg, Toast.LENGTH_LONG).show();
                        }
                    }
                });
                return;
            }

            MAIN.post(() -> {
                if (cancelFlag.get() || activeCancelFlag != cancelFlag) return;
                currentPhase = Phase.VERIFYING;
                lastStatusText = appCtx.getString(R.string.app_update_status_verifying);
                updateProgressUiIfShowing();
            });

            final boolean verified = !cancelFlag.get()
                    && AppUpdateApkUtils.verifyApkMatchesInstalledApp(appCtx, partFile)
                    && AppUpdateApkUtils.promotePartToFinalApk(partFile, finalApk);

            if (cancelFlag.get() || activeCancelFlag != cancelFlag) {
                //noinspection ResultOfMethodCallIgnored
                if (partFile != null) partFile.delete();
                //noinspection ResultOfMethodCallIgnored
                if (finalApk != null) finalApk.delete();
                return;
            }

            if (!verified) {
                //noinspection ResultOfMethodCallIgnored
                if (partFile != null) partFile.delete();
                //noinspection ResultOfMethodCallIgnored
                if (finalApk != null) finalApk.delete();
                MAIN.post(() -> {
                    if (activeCancelFlag != cancelFlag) return;
                    cancelNotification(appCtx);
                    currentPhase = Phase.IDLE;
                    AppUpdateDialogs.dismissProgressDialog();
                    if (!cancelFlag.get()) {
                        final Activity act = getUsableForegroundActivity();
                        if (act != null) {
                            Toast.makeText(act,
                                    act.getString(R.string.app_update_verify_failed),
                                    Toast.LENGTH_LONG).show();
                        }
                    }
                });
                return;
            }

            AppUpdateApkUtils.cleanupStagedUpdates(stagedDir, finalApk);
            MAIN.post(() -> {
                if (cancelFlag.get() || activeCancelFlag != cancelFlag) return;
                onApkVerified(appCtx, release, finalApk);
            });
        });
    }

    private static void onApkVerified(Context appCtx, AppUpdateClient.ReleaseInfo release, File apkFile) {
        verifiedApkFile = apkFile;
        verifiedApkTag = release != null ? release.tagName : "";

        final Activity fg = getUsableForegroundActivity();
        if (fg != null && foregroundActivityResumed) {
            cancelNotification(appCtx);
            proceedWithVerifiedApk(fg, apkFile);
        } else {
            // App is backgrounded right now: hold until user resumes or taps notification.
            currentPhase = Phase.AWAITING_USER_CONFIRM;
            pendingInstallOnResume = true;
            AppUpdateDialogs.dismissProgressDialog();
            AppUpdateNotifications.postReadyToInstallNotification(appCtx, verifiedApkTag);
        }
    }

    private static void proceedWithVerifiedApk(Activity activity, File apkFile) {
        if (!AppUpdateDialogs.isActivityUsable(activity) || apkFile == null || !apkFile.isFile()) return;
        if (!canRequestPackageInstalls(activity)) {
            currentPhase = Phase.AWAITING_PERMISSION;
            AppUpdateDialogs.dismissProgressDialog();
            showAllowUnknownAppsDialog(activity, apkFile);
            return;
        }
        beginPackageInstall(activity, apkFile);
    }

    private static AppUpdateDialogs.ProgressSnapshot progressSnapshot() {
        return new AppUpdateDialogs.ProgressSnapshot(
                currentPhase == Phase.DOWNLOADING,
                currentPhase == Phase.VERIFYING,
                activeRelease != null ? activeRelease.tagName : "",
                activeInstalledVersion,
                lastStatusText,
                lastBytesDownloaded,
                lastTotalBytes,
                lastSpeedBytesPerSec);
    }

    private static void showOrUpdateProgressDialog(Activity activity) {
        AppUpdateDialogs.showOrUpdateProgressDialog(activity, progressSnapshot(), PROGRESS_CALLBACKS);
    }

    private static void updateProgressUiIfShowing() {
        AppUpdateDialogs.updateProgressUiIfShowing(progressSnapshot());
    }

    // ------------------------------------------------------------------
    // PackageInstaller auto-install + fallback
    // ------------------------------------------------------------------

    private static void beginPackageInstall(final Activity activity, final File apkFile) {
        if (!AppUpdateDialogs.isActivityUsable(activity) || apkFile == null || !apkFile.isFile()) return;
        final Context appCtx = activity.getApplicationContext();

        if (activeCancelFlag != null) {
            activeCancelFlag.set(true);
        }
        final AtomicBoolean installCancelFlag = new AtomicBoolean(false);
        activeCancelFlag = installCancelFlag;
        currentPhase = Phase.INSTALLING;
        lastStatusText = activity.getString(R.string.app_update_status_installing);
        fallbackUsedForCurrentInstall = false;
        if (!progressHiddenByUser) {
            showOrUpdateProgressDialog(activity);
        }

        DOWNLOAD_EXECUTOR.execute(() -> {
            if (installCancelFlag.get() || activeCancelFlag != installCancelFlag) return;
            final boolean verifyStillValid = AppUpdateApkUtils.verifyApkMatchesInstalledApp(appCtx, apkFile);
            if (installCancelFlag.get() || activeCancelFlag != installCancelFlag) return;
            if (!verifyStillValid) {
                //noinspection ResultOfMethodCallIgnored
                apkFile.delete();
                MAIN.post(() -> {
                    if (activeCancelFlag != installCancelFlag) return;
                    currentPhase = Phase.IDLE;
                    verifiedApkFile = null;
                    AppUpdateDialogs.dismissProgressDialog();
                    final Activity act = getUsableForegroundActivity();
                    if (act != null) {
                        Toast.makeText(act,
                                act.getString(R.string.app_update_verify_failed),
                                Toast.LENGTH_LONG).show();
                    }
                });
                return;
            }

            try {
                commitPackageInstallerSession(appCtx, apkFile);
                MAIN.post(() -> {
                    if (activeCancelFlag != installCancelFlag) return;
                    armInstallCallbackWatchdog(appCtx, apkFile);
                });
            } catch (SecurityException se) {
                Log.w(TAG, "PackageInstaller permission denied", se);
                MAIN.post(() -> {
                    if (activeCancelFlag != installCancelFlag) return;
                    AppUpdateDialogs.dismissProgressDialog();
                    final Activity act = getUsableForegroundActivity();
                    if (act != null && !canRequestPackageInstalls(act)) {
                        currentPhase = Phase.AWAITING_PERMISSION;
                        showAllowUnknownAppsDialog(act, apkFile);
                    } else {
                        currentPhase = Phase.IDLE;
                        if (act != null) openVerifiedStagedApk(act, apkFile);
                    }
                });
            } catch (Exception e) {
                Log.w(TAG, "PackageInstaller session failed, falling back to VIEW intent", e);
                MAIN.post(() -> {
                    if (activeCancelFlag != installCancelFlag) return;
                    currentPhase = Phase.IDLE;
                    AppUpdateDialogs.dismissProgressDialog();
                    final Activity act = getUsableForegroundActivity();
                    if (act != null) {
                        openVerifiedStagedApk(act, apkFile);
                    }
                });
            }
        });
    }

    private static void commitPackageInstallerSession(Context appCtx, File apkFile) throws IOException {
        final PackageInstaller pi = appCtx.getPackageManager().getPackageInstaller();
        try {
            final int prevSessionId = activePackageSessionId;
            for (PackageInstaller.SessionInfo info : pi.getMySessions()) {
                if (info == null) continue;
                if (info.getSessionId() == prevSessionId || !info.isActive()) {
                    try {
                        pi.abandonSession(info.getSessionId());
                    } catch (Exception ignored) {}
                }
            }
        } catch (Exception ignored) {}

        final PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(appCtx.getPackageName());
        if (apkFile.length() > 0L) {
            params.setSize(apkFile.length());
        }

        final int sessionId = pi.createSession(params);
        activePackageSessionId = sessionId;
        PackageInstaller.Session session = null;
        try {
            session = pi.openSession(sessionId);
            try (InputStream in = new FileInputStream(apkFile);
                 OutputStream out = session.openWrite("base.apk", 0L, apkFile.length())) {
                final byte[] buf = new byte[32768];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                session.fsync(out);
            }

            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                piFlags |= PendingIntent.FLAG_MUTABLE;
            }
            final Intent statusIntent = new Intent(appCtx, InstallReceiver.class)
                    .setAction(ACTION_INSTALL_STATUS)
                    .setPackage(appCtx.getPackageName());
            final PendingIntent callback = PendingIntent.getBroadcast(
                    appCtx, sessionId, statusIntent, piFlags);
            session.commit(callback.getIntentSender());
            session.close();
            session = null;
        } catch (Exception e) {
            if (session != null) {
                try { session.abandon(); } catch (Exception ignored) {}
                try { session.close(); } catch (Exception ignored) {}
            } else {
                try { pi.abandonSession(sessionId); } catch (Exception ignored) {}
            }
            activePackageSessionId = -1;
            throw e;
        }
    }

    private static void disconnectActiveDownloadAsync() {
        final HttpURLConnection conn = ACTIVE_DOWNLOAD_CONN.getAndSet(null);
        if (conn == null) return;
        final Thread t = new Thread(() -> {
            try { conn.disconnect(); } catch (Exception ignored) {}
        }, "spoongecko-app-update-abort");
        t.setDaemon(true);
        t.start();
    }

    private static void armInstallCallbackWatchdog(Context appCtx, File apkFile) {
        armInstallCallbackWatchdog(appCtx, apkFile, 0);
    }

    private static void armInstallCallbackWatchdog(Context appCtx, File apkFile, int attempt) {
        cancelInstallCallbackWatchdog();
        installWatchdogRunnable = () -> {
            installWatchdogRunnable = null;
            if (currentPhase != Phase.INSTALLING) return;
            final int sid = activePackageSessionId;
            boolean sessionStillAlive = false;
            if (sid != -1 && appCtx != null) {
                try {
                    sessionStillAlive = appCtx.getPackageManager()
                            .getPackageInstaller().getSessionInfo(sid) != null;
                } catch (Exception ignored) {}
            }
            if (sessionStillAlive && attempt < MAX_WATCHDOG_RETRIES) {
                armInstallCallbackWatchdog(appCtx, apkFile, attempt + 1);
                return;
            }
            if (sessionStillAlive) {
                // Keep activePackageSessionId intact so late InstallReceiver callbacks still complete;
                // notify user without launching a competing installer dialog on top of the active session.
                if (apkFile != null && apkFile.isFile()) {
                    pendingInstallOnResume = true;
                    AppUpdateNotifications.postReadyToInstallNotification(
                            appCtx, verifiedApkTag != null ? verifiedApkTag : "");
                }
                return;
            }
            currentPhase = Phase.IDLE;
            activePackageSessionId = -1;
            AppUpdateDialogs.dismissProgressDialog();
            final Activity act = getUsableForegroundActivity();
            if (act != null && foregroundActivityResumed && apkFile != null && apkFile.isFile()) {
                openVerifiedStagedApk(act, apkFile);
            } else if (apkFile != null && apkFile.isFile()) {
                pendingInstallOnResume = true;
                AppUpdateNotifications.postReadyToInstallNotification(
                        appCtx, verifiedApkTag != null ? verifiedApkTag : "");
            }
        };
        MAIN.postDelayed(installWatchdogRunnable, INSTALL_CALLBACK_WATCHDOG_MS);
    }

    private static void cancelInstallCallbackWatchdog() {
        if (installWatchdogRunnable != null) {
            MAIN.removeCallbacks(installWatchdogRunnable);
            installWatchdogRunnable = null;
        }
    }

    static void onPackageInstallerStatus(Context context, int sessionId, int status,
                                         String message, Intent confirmIntent) {
        if (context == null) return;
        final Context appCtx = context.getApplicationContext();
        MAIN.post(() -> {
            if (sessionId == -1 || activePackageSessionId == -1 || sessionId != activePackageSessionId) {
                return;
            }
            cancelInstallCallbackWatchdog();

            switch (status) {
                case PackageInstaller.STATUS_PENDING_USER_ACTION: {
                    currentPhase = Phase.AWAITING_USER_CONFIRM;
                    AppUpdateDialogs.dismissProgressDialog();
                    cancelNotification(appCtx);
                    if (confirmIntent == null) {
                        currentPhase = Phase.IDLE;
                        activePackageSessionId = -1;
                        final Activity act = getUsableForegroundActivity();
                        if (act != null && verifiedApkFile != null && verifiedApkFile.isFile()) {
                            openVerifiedStagedApk(act, verifiedApkFile);
                        }
                        return;
                    }
                    final Activity act = getUsableForegroundActivity();
                    if (act != null && foregroundActivityResumed) {
                        launchConfirmIntentOrFallback(act, confirmIntent);
                    } else {
                        pendingConfirmIntent = confirmIntent;
                        AppUpdateNotifications.postReadyToInstallNotification(
                                appCtx, verifiedApkTag != null ? verifiedApkTag : "");
                    }
                    break;
                }
                case PackageInstaller.STATUS_SUCCESS: {
                    activePackageSessionId = -1;
                    currentPhase = Phase.IDLE;
                    pendingConfirmIntent = null;
                    pendingInstallOnResume = false;
                    AppUpdateDialogs.dismissProgressDialog();
                    cancelNotification(appCtx);
                    AppUpdateApkUtils.cleanupStagedUpdates(UploadFileProvider.stagedRoot(appCtx), null);
                    verifiedApkFile = null;
                    final Activity act = getUsableForegroundActivity();
                    if (act != null) {
                        Toast.makeText(act, "SpoonGecko updated", Toast.LENGTH_SHORT).show();
                    }
                    break;
                }
                case PackageInstaller.STATUS_FAILURE_ABORTED: {
                    activePackageSessionId = -1;
                    currentPhase = Phase.IDLE;
                    AppUpdateDialogs.dismissProgressDialog();
                    break;
                }
                default: {
                    activePackageSessionId = -1;
                    currentPhase = Phase.IDLE;
                    AppUpdateDialogs.dismissProgressDialog();
                    Log.w(TAG, "PackageInstaller status " + status + ": " + message);
                    final Activity act = getUsableForegroundActivity();
                    if (!canRequestPackageInstalls(appCtx)
                            && verifiedApkFile != null && verifiedApkFile.isFile()) {
                        if (act != null && foregroundActivityResumed) {
                            currentPhase = Phase.AWAITING_PERMISSION;
                            showAllowUnknownAppsDialog(act, verifiedApkFile);
                        } else {
                            pendingInstallOnResume = true;
                            AppUpdateNotifications.postReadyToInstallNotification(
                                    appCtx, verifiedApkTag != null ? verifiedApkTag : "");
                        }
                        return;
                    }
                    if (status == PackageInstaller.STATUS_FAILURE_CONFLICT
                            || status == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE
                            || status == PackageInstaller.STATUS_FAILURE_STORAGE) {
                        if (act != null) {
                            final String detail = message != null && !message.trim().isEmpty()
                                    ? message.trim() : act.getString(R.string.app_update_install_failed);
                            Toast.makeText(act, detail, Toast.LENGTH_LONG).show();
                        }
                        return;
                    }
                    if (!fallbackUsedForCurrentInstall && act != null && foregroundActivityResumed
                            && verifiedApkFile != null && verifiedApkFile.isFile()) {
                        fallbackUsedForCurrentInstall = true;
                        openVerifiedStagedApk(act, verifiedApkFile);
                    } else if (act != null) {
                        Toast.makeText(act,
                                act.getString(R.string.app_update_install_failed),
                                Toast.LENGTH_LONG).show();
                    }
                    break;
                }
            }
        });
    }

    private static void launchConfirmIntentOrFallback(Activity activity, Intent confirmIntent) {
        if (!AppUpdateDialogs.isActivityUsable(activity)) return;
        try {
            activity.startActivity(confirmIntent);
        } catch (Exception e) {
            Log.w(TAG, "could not start PackageInstaller confirmation activity", e);
            currentPhase = Phase.IDLE;
            activePackageSessionId = -1;
            if (verifiedApkFile != null && verifiedApkFile.isFile()) {
                openVerifiedStagedApk(activity, verifiedApkFile);
            } else {
                Toast.makeText(activity,
                        activity.getString(R.string.app_update_install_failed),
                        Toast.LENGTH_SHORT).show();
            }
        }
    }

    private static void openVerifiedStagedApk(Activity activity, File stagedApk) {
        if (!AppUpdateDialogs.isActivityUsable(activity) || stagedApk == null || !stagedApk.isFile()) return;
        try {
            final Uri uri = UploadFileProvider.uriForStagedFile(activity, stagedApk);
            final Intent install = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            install.setClipData(ClipData.newRawUri("", uri));
            activity.startActivity(install);
        } catch (Exception e) {
            Log.w(TAG, "could not open verified update APK", e);
            Toast.makeText(activity,
                    activity.getString(R.string.app_update_install_failed),
                    Toast.LENGTH_SHORT).show();
        }
    }

    // ------------------------------------------------------------------
    // OEM-resilient "Install unknown apps" permission flow & release link
    // ------------------------------------------------------------------

    private static void showAllowUnknownAppsDialog(final Activity activity, final File stagedApk) {
        if (!AppUpdateDialogs.isActivityUsable(activity) || stagedApk == null || !stagedApk.isFile()) return;
        verifiedApkFile = stagedApk;
        AppUpdateDialogs.showAllowUnknownAppsDialog(activity, stagedApk, UNKNOWN_APPS_CALLBACKS);
    }

    private static boolean openUnknownAppSourcesSettings(Activity activity) {
        final String pkg = activity.getPackageName();
        try {
            final Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.fromParts("package", pkg, null));
            activity.startActivityForResult(intent, REQ_UNKNOWN_APP_SOURCES);
            return true;
        } catch (Exception ignored) {}
        try {
            final Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES);
            activity.startActivityForResult(intent, REQ_UNKNOWN_APP_SOURCES);
            return true;
        } catch (Exception ignored) {}
        try {
            final Intent appInfo = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", pkg, null));
            activity.startActivityForResult(appInfo, REQ_UNKNOWN_APP_SOURCES);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    static void openReleasePage(Activity activity, String url) {
        if (!AppUpdateDialogs.isActivityUsable(activity)) return;
        final String raw = url == null ? "" : url.trim();
        final String target = AppUpdateClient.isTrustedGitHubReleasePageUrl(raw)
                ? raw : AppUpdateClient.GITHUB_RELEASES_PAGE_URL;
        if (activity instanceof MainActivity) {
            ((MainActivity) activity).onOpenInNewTab(target);
            return;
        }
        final int sourceId = activity.getIntent() != null
                ? activity.getIntent().getIntExtra(MainActivity.EXTRA_SOURCE_WINDOW_ID, -1)
                : -1;
        final MainActivity sourceWindow = MainActivity.findWindowById(sourceId);
        if (sourceWindow != null) {
            sourceWindow.openFromSettings(target, MainActivity.OPEN_MODE_NEW_TAB);
            activity.finish();
            return;
        }
        final Intent intent = MainActivity.markInternalIntent(new Intent(activity, MainActivity.class)
                .setAction(Intent.ACTION_VIEW)
                .setData(Uri.parse(target))
                .putExtra(MainActivity.EXTRA_OPEN_MODE, MainActivity.OPEN_MODE_NEW_TAB)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        activity.startActivity(intent);
        activity.finish();
    }

    private static Activity getUsableForegroundActivity() {
        final Activity a = foregroundActivityRef.get();
        return AppUpdateDialogs.isActivityUsable(a) ? a : null;
    }
}
