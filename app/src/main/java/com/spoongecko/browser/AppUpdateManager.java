package com.spoongecko.browser;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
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
import java.net.HttpURLConnection;
import java.lang.ref.WeakReference;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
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
    private static final String CHANNEL_ID = "spoongecko_app_updates";
    private static final String UNIQUE_WORK_NAME = "spoongecko-app-updates";
    private static final int NOTIF_ID = 0x7101;
    private static final String PERM_POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS";
    private static final long MAX_UPDATE_APK_BYTES = 512L * 1024 * 1024;
    private static final String STAGED_UPDATE_PREFIX = "update_verified_";
    private static final String STAGED_PART_PREFIX = "update_downloading_";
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

    private static final class ProgressDialogHolder {
        final Activity activity;
        final AlertDialog dialog;
        final TextView titleView;
        final TextView versionView;
        final TextView statusView;
        final ProgressBar progressBar;
        final TextView statsView;
        final TextView hideBtn;
        final TextView cancelBtn;

        ProgressDialogHolder(Activity activity, AlertDialog dialog, TextView titleView,
                             TextView versionView, TextView statusView, ProgressBar progressBar,
                             TextView statsView, TextView hideBtn, TextView cancelBtn) {
            this.activity = activity;
            this.dialog = dialog;
            this.titleView = titleView;
            this.versionView = versionView;
            this.statusView = statusView;
            this.progressBar = progressBar;
            this.statsView = statsView;
            this.hideBtn = hideBtn;
            this.cancelBtn = cancelBtn;
        }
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

    private static final Map<Activity, List<Dialog>> ACTIVE_DIALOGS = new WeakHashMap<>();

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
    private static ProgressDialogHolder progressHolder;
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
                cleanupStagedUpdates(UploadFileProvider.stagedRoot(app), null);
                cancelNotification(app);
                return CheckOutcome.upToDate(latest, installedVersion);
            }
        }
    }

    // ------------------------------------------------------------------
    // Notifications & permissions
    // ------------------------------------------------------------------

    static boolean hasNotificationPermission(Context ctx) {
        if (Build.VERSION.SDK_INT < 33) return true;
        return ctx.checkSelfPermission(PERM_POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
    }

    static void requestNotificationPermissionIfNeeded(Activity activity, boolean onlyOnce) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        if (Build.VERSION.SDK_INT < 33 || hasNotificationPermission(activity)) return;
        if (onlyOnce) {
            if (BrowserSettings.wasAppUpdateNotificationAsked(activity)) return;
            BrowserSettings.markAppUpdateNotificationAsked(activity);
        }
        try {
            activity.requestPermissions(new String[]{PERM_POST_NOTIFICATIONS}, REQ_POST_NOTIFICATIONS);
        } catch (RuntimeException ignored) {}
    }

    private static NotificationManager ensureChannel(Context ctx) {
        final NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm == null) return null;
        final NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "App updates", NotificationManager.IMPORTANCE_DEFAULT);
        ch.setDescription("Notifications when a new SpoonGecko GitHub release is available or downloading");
        nm.createNotificationChannel(ch);
        return nm;
    }

    private static PendingIntent showUpdateContentIntent(Context ctx) {
        final Intent intent = new Intent(ctx, MainActivity.class)
                .setAction(ACTION_SHOW_UPDATE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(
                ctx, NOTIF_ID, intent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    static boolean postUpdateNotification(Context ctx, AppUpdateClient.ReleaseInfo release,
                                          String installedVersion) {
        if (ctx == null || release == null) return false;
        if (!hasNotificationPermission(ctx)) return false;

        final NotificationManager nm = ensureChannel(ctx);
        if (nm == null) return false;

        final String installedTag = AppVersion.displayTag(installedVersion);
        final String sizePart = release.apkSizeBytes > 0L
                ? " \u00b7 " + Formatter.formatShortFileSize(ctx, release.apkSizeBytes)
                : "";
        final String summary = "Current: " + installedTag + sizePart + " \u00b7 Tap to update";

        final Notification.Builder b = new Notification.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_update)
                .setContentTitle("SpoonGecko " + release.tagName + " available")
                .setContentText(summary)
                .setContentIntent(showUpdateContentIntent(ctx))
                .setAutoCancel(true);

        final String notes = cleanReleaseNotes(release.body);
        if (!notes.isEmpty()) {
            b.setStyle(new Notification.BigTextStyle()
                    .bigText(summary + "\n\n" + notes));
        }

        try {
            nm.notify(NOTIF_ID, b.build());
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "posting update notification failed", e);
            return false;
        }
    }

    private static void postDownloadProgressNotification(Context ctx, String tagName,
                                                         long bytesDone, long totalBytes) {
        if (ctx == null || !hasNotificationPermission(ctx)) return;
        final NotificationManager nm = ensureChannel(ctx);
        if (nm == null) return;

        final boolean determinate = totalBytes > 0L;
        final int pct = determinate
                ? (int) Math.max(0L, Math.min(100L, (bytesDone * 100L) / totalBytes))
                : 0;
        final String text = determinate
                ? pct + "% \u00b7 " + Formatter.formatShortFileSize(ctx, bytesDone)
                + " of " + Formatter.formatShortFileSize(ctx, totalBytes)
                : (bytesDone > 0L ? Formatter.formatShortFileSize(ctx, bytesDone) : "Starting\u2026");

        final Notification.Builder b = new Notification.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_update)
                .setContentTitle(ctx.getString(R.string.app_update_notif_downloading, tagName))
                .setContentText(text)
                .setContentIntent(showUpdateContentIntent(ctx))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setProgress(determinate ? 100 : 0, pct, !determinate);
        try {
            nm.notify(NOTIF_ID, b.build());
        } catch (RuntimeException ignored) {}
    }

    private static void postReadyToInstallNotification(Context ctx, String tagName) {
        if (ctx == null || !hasNotificationPermission(ctx)) return;
        final NotificationManager nm = ensureChannel(ctx);
        if (nm == null) return;

        final Notification.Builder b = new Notification.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_update)
                .setContentTitle(ctx.getString(R.string.app_update_notif_ready_title, tagName))
                .setContentText(ctx.getString(R.string.app_update_notif_ready_text))
                .setContentIntent(showUpdateContentIntent(ctx))
                .setAutoCancel(true);
        try {
            nm.notify(NOTIF_ID, b.build());
        } catch (RuntimeException ignored) {}
    }

    static void cancelNotification(Context ctx) {
        if (ctx == null) return;
        try {
            final NotificationManager nm = ctx.getSystemService(NotificationManager.class);
            if (nm != null) nm.cancel(NOTIF_ID);
        } catch (RuntimeException ignored) {}
    }

    // ------------------------------------------------------------------
    // Lifecycle hooks & notification tap entrypoint
    // ------------------------------------------------------------------

    static boolean handleShowUpdateIntent(Activity activity) {
        if (!isActivityUsable(activity)) return false;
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
        if (!isActivityUsable(activity)) return;
        foregroundActivityRef = new WeakReference<>(activity);
        foregroundActivityResumed = true;

        if (pendingConfirmIntent != null) {
            final Intent confirm = pendingConfirmIntent;
            pendingConfirmIntent = null;
            pendingInstallOnResume = false;
            currentPhase = Phase.IDLE;
            cancelNotification(activity);
            MAIN.post(() -> {
                if (isActivityUsable(activity) && foregroundActivityResumed) {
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
                if (isActivityUsable(activity) && foregroundActivityResumed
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
        if (isActivityUsable(activity)) {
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
            if (!isActivityUsable(act)) return;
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
        if (!isActivityUsable(activity) || release == null) {
            return null;
        }
        foregroundActivityRef = new WeakReference<>(activity);
        foregroundActivityResumed = true;

        if ((currentPhase == Phase.DOWNLOADING || currentPhase == Phase.VERIFYING
                || currentPhase == Phase.INSTALLING)
                && activeRelease != null && release.tagName.equals(activeRelease.tagName)) {
            progressHiddenByUser = false;
            showOrUpdateProgressDialog(activity);
            return progressHolder != null ? progressHolder.dialog : null;
        }

        final LinearLayout content = dialogContent(activity, 20);
        content.addView(text(activity, activity.getString(R.string.app_update_dialog_title),
                0xFFFFFFFF, 17, true));

        final String installedTag = AppVersion.displayTag(installedVersion);
        final TextView versionLine = text(
                activity,
                "SpoonGecko " + installedTag + "  \u2192  " + release.tagName,
                0xFF64B5FF, 13, true);
        versionLine.setPadding(0, dp(activity, 4), 0, 0);
        content.addView(versionLine);

        final StringBuilder meta = new StringBuilder();
        if (release.apkFileName != null) {
            meta.append(release.apkFileName);
        }
        if (release.apkSizeBytes > 0L) {
            if (meta.length() > 0) meta.append(" \u00b7 ");
            meta.append(Formatter.formatShortFileSize(activity, release.apkSizeBytes));
        }
        final String date = shortIsoDate(release.publishedAt);
        if (!date.isEmpty()) {
            if (meta.length() > 0) meta.append(" \u00b7 ");
            meta.append(date);
        }
        if (meta.length() > 0) {
            final TextView metaView = text(activity, meta.toString(), 0x99FFFFFF, 12, false);
            metaView.setPadding(0, dp(activity, 4), 0, 0);
            content.addView(metaView);
        }

        final String notes = cleanReleaseNotes(release.body);
        if (!notes.isEmpty()) {
            final TextView notesHeader = text(activity, "Release notes", 0xCCFFFFFF, 12, true);
            notesHeader.setPadding(0, dp(activity, 12), 0, dp(activity, 4));
            content.addView(notesHeader);

            final TextView notesView = text(activity, notes, 0xCCFFFFFF, 12, false);
            notesView.setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10));
            notesView.setBackgroundResource(R.drawable.bg_glass_input);
            notesView.setMaxLines(10);
            notesView.setEllipsize(TextUtils.TruncateAt.END);
            content.addView(notesView, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        final AlertDialog[] dialogRef = new AlertDialog[1];

        if (release.apkDownloadUrl != null) {
            final boolean alreadyStaged = isStagedApkReadyOnDisk(activity, release);
            final String actionLabel = activity.getString(alreadyStaged
                    ? R.string.app_update_install_ready
                    : R.string.app_update_download_install);
            final TextView downloadBtn = primaryButton(activity, actionLabel);
            final LinearLayout.LayoutParams dlp =
                    (LinearLayout.LayoutParams) downloadBtn.getLayoutParams();
            dlp.topMargin = dp(activity, 12);
            downloadBtn.setLayoutParams(dlp);
            downloadBtn.setOnClickListener(v -> {
                if (dialogRef[0] != null) dialogRef[0].dismiss();
                if (!isActivityUsable(activity)) return;
                startApkUpdateDownload(activity, release, installedVersion, onStateChanged);
            });
            content.addView(downloadBtn);
        }

        final TextView githubBtn = button(
                activity,
                release.apkDownloadUrl != null ? "View release on GitHub" : "Open release on GitHub",
                false);
        if (release.apkDownloadUrl == null) {
            final LinearLayout.LayoutParams glp =
                    (LinearLayout.LayoutParams) githubBtn.getLayoutParams();
            glp.topMargin = dp(activity, 12);
            githubBtn.setLayoutParams(glp);
        }
        githubBtn.setOnClickListener(v -> {
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            if (!isActivityUsable(activity)) return;
            openReleasePage(activity, release.htmlUrl);
        });
        content.addView(githubBtn);

        final TextView skipBtn = button(activity, "Skip this version", false);
        skipBtn.setOnClickListener(v -> {
            BrowserSettings.setSkippedAppVersion(activity, release.tagName);
            cancelNotification(activity);
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            if (onStateChanged != null) onStateChanged.run();
            if (isActivityUsable(activity)) {
                Toast.makeText(activity, "Skipped " + release.tagName, Toast.LENGTH_SHORT).show();
            }
        });
        content.addView(skipBtn);

        final TextView laterBtn = button(activity, "Later", false);
        laterBtn.setOnClickListener(v -> {
            if (dialogRef[0] != null) dialogRef[0].dismiss();
        });
        content.addView(laterBtn);

        dialogRef[0] = showGlassDialog(activity, content);
        return dialogRef[0];
    }

    private static boolean isStagedApkReadyOnDisk(Context ctx, AppUpdateClient.ReleaseInfo release) {
        if (ctx == null || release == null) return false;
        if (verifiedApkFile != null && verifiedApkFile.isFile()
                && release.tagName.equals(verifiedApkTag)
                && (release.apkSizeBytes <= 0L || verifiedApkFile.length() == release.apkSizeBytes)) {
            return true;
        }
        final File candidate = stagedApkFileForRelease(ctx, release);
        if (candidate == null || !candidate.isFile() || candidate.length() <= 0L) return false;
        return release.apkSizeBytes <= 0L || candidate.length() == release.apkSizeBytes;
    }

    private static File stagedApkFileForRelease(Context ctx, AppUpdateClient.ReleaseInfo release) {
        if (ctx == null || release == null) return null;
        final File stagedDir = UploadFileProvider.stagedRoot(ctx);
        final String safeTag = sanitizeTag(release.tagName);
        return new File(stagedDir, STAGED_UPDATE_PREFIX + safeTag + ".apk");
    }

    private static File stagedPartFileForRelease(Context ctx, AppUpdateClient.ReleaseInfo release) {
        final File stagedDir = UploadFileProvider.stagedRoot(ctx);
        final String safeTag = sanitizeTag(release.tagName);
        return new File(stagedDir, STAGED_PART_PREFIX + safeTag + ".apk.part");
    }

    private static String sanitizeTag(String tag) {
        if (tag == null || tag.trim().isEmpty()) return "latest";
        return tag.trim().replaceAll("[^a-zA-Z0-9._-]", "_");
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
        final File finalApk = stagedApkFileForRelease(appCtx, release);
        final File partFile = stagedPartFileForRelease(appCtx, release);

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
                        && verifyApkMatchesInstalledApp(appCtx, finalApk);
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
            cleanupStagedUpdates(stagedDir, null);

            final AppUpdateClient.ApkDownloadResult dlResult = AppUpdateClient.downloadApkToFile(
                    release.apkDownloadUrl,
                    release.apkSizeBytes,
                    MAX_UPDATE_APK_BYTES,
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
                            postDownloadProgressNotification(appCtx, release.tagName, bytesDone, totalBytes);
                        }
                    }));

            if (!dlResult.success) {
                //noinspection ResultOfMethodCallIgnored
                if (partFile != null) partFile.delete();
                MAIN.post(() -> {
                    if (activeCancelFlag != cancelFlag) return;
                    cancelNotification(appCtx);
                    currentPhase = Phase.IDLE;
                    dismissProgressDialog();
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
                    && verifyApkMatchesInstalledApp(appCtx, partFile)
                    && promotePartToFinalApk(partFile, finalApk);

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
                    dismissProgressDialog();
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

            cleanupStagedUpdates(stagedDir, finalApk);
            MAIN.post(() -> {
                if (cancelFlag.get() || activeCancelFlag != cancelFlag) return;
                onApkVerified(appCtx, release, finalApk);
            });
        });
    }

    private static boolean promotePartToFinalApk(File partFile, File finalApk) {
        if (partFile == null || finalApk == null || !partFile.isFile()) return false;
        if (finalApk.exists()) {
            //noinspection ResultOfMethodCallIgnored
            finalApk.delete();
        }
        return partFile.renameTo(finalApk) && finalApk.isFile() && finalApk.length() > 0L;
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
            dismissProgressDialog();
            postReadyToInstallNotification(appCtx, verifiedApkTag);
        }
    }

    private static void proceedWithVerifiedApk(Activity activity, File apkFile) {
        if (!isActivityUsable(activity) || apkFile == null || !apkFile.isFile()) return;
        if (!canRequestPackageInstalls(activity)) {
            currentPhase = Phase.AWAITING_PERMISSION;
            dismissProgressDialog();
            showAllowUnknownAppsDialog(activity, apkFile);
            return;
        }
        beginPackageInstall(activity, apkFile);
    }

    // ------------------------------------------------------------------
    // Progress dialog UI
    // ------------------------------------------------------------------

    private static void showOrUpdateProgressDialog(Activity activity) {
        if (!isActivityUsable(activity)) return;
        if (progressHolder != null) {
            if (progressHolder.activity == activity && progressHolder.dialog.isShowing()) {
                updateProgressUiIfShowing();
                return;
            }
            dismissProgressDialog();
        }

        final LinearLayout content = dialogContent(activity, 20);
        final TextView titleView = text(
                activity, activity.getString(R.string.app_update_downloading_title),
                0xFFFFFFFF, 17, true);
        content.addView(titleView);

        final String targetTag = activeRelease != null ? activeRelease.tagName : "";
        final String installedTag = AppVersion.displayTag(activeInstalledVersion);
        final String verText = installedTag.isEmpty()
                ? "SpoonGecko " + targetTag
                : "SpoonGecko " + installedTag + "  \u2192  " + targetTag;
        final TextView versionView = text(activity, verText, 0xFF64B5FF, 13, true);
        versionView.setPadding(0, dp(activity, 4), 0, 0);
        content.addView(versionView);

        final TextView statusView = text(activity,
                lastStatusText.isEmpty() ? activity.getString(R.string.app_update_status_connecting) : lastStatusText,
                0xCCFFFFFF, 13, false);
        statusView.setPadding(0, dp(activity, 12), 0, dp(activity, 6));
        content.addView(statusView);

        final ProgressBar bar = new ProgressBar(
                activity, null, 0, android.R.style.Widget_Material_ProgressBar_Horizontal);
        bar.setMax(1000);
        bar.setProgressDrawable(activity.getDrawable(R.drawable.bg_glass_progress));
        bar.setIndeterminate(true);
        final LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 6));
        content.addView(bar, barLp);

        final TextView statsView = text(activity, "", 0x99FFFFFF, 12, false);
        statsView.setPadding(0, dp(activity, 6), 0, dp(activity, 10));
        content.addView(statsView);

        final LinearLayout btnRow = new LinearLayout(activity);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        final TextView hideBtn = button(activity, activity.getString(R.string.app_update_btn_hide), false);
        final LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(0, dp(activity, 48), 1f);
        hLp.setMarginEnd(dp(activity, 4));
        btnRow.addView(hideBtn, hLp);

        final TextView cancelBtn = button(activity, activity.getString(R.string.action_cancel), true);
        final LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, dp(activity, 48), 1f);
        cLp.setMarginStart(dp(activity, 4));
        btnRow.addView(cancelBtn, cLp);
        content.addView(btnRow);

        final AlertDialog dialog = new AlertDialog.Builder(activity)
                .setView(DialogFit.wrapGlassScroll(activity, content))
                .create();
        dialog.setCanceledOnTouchOutside(false);
        dialog.setCancelable(true);
        dialog.setOnCancelListener(d -> progressHiddenByUser = true);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }

        final List<Dialog> list = ACTIVE_DIALOGS.computeIfAbsent(activity, k -> new ArrayList<>());
        list.add(dialog);
        dialog.setOnDismissListener(d -> {
            final List<Dialog> tracked = ACTIVE_DIALOGS.get(activity);
            if (tracked != null) tracked.remove(dialog);
            if (progressHolder != null && progressHolder.dialog == dialog) {
                progressHolder = null;
            }
        });

        hideBtn.setOnClickListener(v -> {
            progressHiddenByUser = true;
            dialog.dismiss();
        });
        cancelBtn.setOnClickListener(v -> {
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
            dialog.dismiss();
        });

        progressHolder = new ProgressDialogHolder(
                activity, dialog, titleView, versionView, statusView, bar, statsView, hideBtn, cancelBtn);
        DialogFit.fitAndFollow(activity, dialog, 0.90f, 0f, null);
        dialog.show();
        updateProgressUiIfShowing();
    }

    private static void updateProgressUiIfShowing() {
        final ProgressDialogHolder h = progressHolder;
        if (h == null || !h.dialog.isShowing() || !isActivityUsable(h.activity)) return;

        h.statusView.setText(lastStatusText);
        if (currentPhase == Phase.DOWNLOADING) {
            final boolean determinate = lastTotalBytes > 0L;
            h.progressBar.setIndeterminate(!determinate);
            if (determinate) {
                final int promille = (int) Math.max(0L, Math.min(1000L, (lastBytesDownloaded * 1000L) / lastTotalBytes));
                final int pct = promille / 10;
                h.progressBar.setProgress(promille);
                final StringBuilder stats = new StringBuilder();
                stats.append(pct).append("% \u00b7 ")
                        .append(Formatter.formatShortFileSize(h.activity, lastBytesDownloaded))
                        .append(" of ")
                        .append(Formatter.formatShortFileSize(h.activity, lastTotalBytes));
                if (lastSpeedBytesPerSec > 0L) {
                    stats.append(" \u00b7 ")
                            .append(Formatter.formatShortFileSize(h.activity, lastSpeedBytesPerSec))
                            .append("/s");
                }
                h.statsView.setText(stats.toString());
            } else {
                final StringBuilder stats = new StringBuilder();
                if (lastBytesDownloaded > 0L) {
                    stats.append(Formatter.formatShortFileSize(h.activity, lastBytesDownloaded));
                    if (lastSpeedBytesPerSec > 0L) {
                        stats.append(" \u00b7 ")
                                .append(Formatter.formatShortFileSize(h.activity, lastSpeedBytesPerSec))
                                .append("/s");
                    }
                }
                h.statsView.setText(stats.toString());
            }
            h.cancelBtn.setVisibility(View.VISIBLE);
        } else {
            h.progressBar.setIndeterminate(true);
            h.statsView.setText(lastTotalBytes > 0L
                    ? Formatter.formatShortFileSize(h.activity, lastTotalBytes) : "");
            h.cancelBtn.setVisibility(currentPhase == Phase.VERIFYING ? View.VISIBLE : View.GONE);
        }
    }

    private static void dismissProgressDialog() {
        final ProgressDialogHolder h = progressHolder;
        progressHolder = null;
        if (h != null) {
            try {
                if (h.dialog.isShowing()) h.dialog.dismiss();
            } catch (Exception ignored) {}
        }
    }

    // ------------------------------------------------------------------
    // PackageInstaller auto-install + fallback
    // ------------------------------------------------------------------

    private static void beginPackageInstall(final Activity activity, final File apkFile) {
        if (!isActivityUsable(activity) || apkFile == null || !apkFile.isFile()) return;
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
            final boolean verifyStillValid = verifyApkMatchesInstalledApp(appCtx, apkFile);
            if (installCancelFlag.get() || activeCancelFlag != installCancelFlag) return;
            if (!verifyStillValid) {
                //noinspection ResultOfMethodCallIgnored
                apkFile.delete();
                MAIN.post(() -> {
                    if (activeCancelFlag != installCancelFlag) return;
                    currentPhase = Phase.IDLE;
                    verifiedApkFile = null;
                    dismissProgressDialog();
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
                    dismissProgressDialog();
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
                    dismissProgressDialog();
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
                    postReadyToInstallNotification(appCtx, verifiedApkTag != null ? verifiedApkTag : "");
                }
                return;
            }
            currentPhase = Phase.IDLE;
            activePackageSessionId = -1;
            dismissProgressDialog();
            final Activity act = getUsableForegroundActivity();
            if (act != null && foregroundActivityResumed && apkFile != null && apkFile.isFile()) {
                openVerifiedStagedApk(act, apkFile);
            } else if (apkFile != null && apkFile.isFile()) {
                pendingInstallOnResume = true;
                postReadyToInstallNotification(appCtx, verifiedApkTag != null ? verifiedApkTag : "");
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
                    dismissProgressDialog();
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
                        postReadyToInstallNotification(appCtx,
                                verifiedApkTag != null ? verifiedApkTag : "");
                    }
                    break;
                }
                case PackageInstaller.STATUS_SUCCESS: {
                    activePackageSessionId = -1;
                    currentPhase = Phase.IDLE;
                    pendingConfirmIntent = null;
                    pendingInstallOnResume = false;
                    dismissProgressDialog();
                    cancelNotification(appCtx);
                    cleanupStagedUpdates(UploadFileProvider.stagedRoot(appCtx), null);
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
                    dismissProgressDialog();
                    break;
                }
                default: {
                    activePackageSessionId = -1;
                    currentPhase = Phase.IDLE;
                    dismissProgressDialog();
                    Log.w(TAG, "PackageInstaller status " + status + ": " + message);
                    final Activity act = getUsableForegroundActivity();
                    if (!canRequestPackageInstalls(appCtx)
                            && verifiedApkFile != null && verifiedApkFile.isFile()) {
                        if (act != null && foregroundActivityResumed) {
                            currentPhase = Phase.AWAITING_PERMISSION;
                            showAllowUnknownAppsDialog(act, verifiedApkFile);
                        } else {
                            pendingInstallOnResume = true;
                            postReadyToInstallNotification(appCtx,
                                    verifiedApkTag != null ? verifiedApkTag : "");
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
        if (!isActivityUsable(activity)) return;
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
        if (!isActivityUsable(activity) || stagedApk == null || !stagedApk.isFile()) return;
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
    // APK package & signature verification
    // ------------------------------------------------------------------

    private static boolean verifyApkMatchesInstalledApp(Context appCtx, File apkFile) {
        if (appCtx == null || apkFile == null || !apkFile.isFile()) return false;
        if (apkFile.length() <= 0L || apkFile.length() > MAX_UPDATE_APK_BYTES) return false;
        try {
            final PackageManager pm = appCtx.getPackageManager();
            final String expectedPkg = appCtx.getPackageName();
            final PackageInfo installedInfo = installedSignedPackageInfo(pm, expectedPkg);
            if (installedInfo == null) return false;

            final PackageInfo archiveInfo = archivePackageInfo(pm, apkFile.getAbsolutePath());
            if (archiveInfo == null || !expectedPkg.equals(archiveInfo.packageName)) {
                return false;
            }
            if (packageVersionCode(archiveInfo) < packageVersionCode(installedInfo)) {
                Log.w(TAG, "update APK rejected: versionCode downgrade");
                return false;
            }
            return verifySigningLineageCompatible(installedInfo, archiveInfo);
        } catch (Exception e) {
            Log.w(TAG, "update APK signature check failed", e);
            return false;
        }
    }

    private static boolean verifySigningLineageCompatible(PackageInfo installedInfo,
                                                          PackageInfo archiveInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                && installedInfo.signingInfo != null
                && archiveInfo.signingInfo != null) {
            final SigningInfo instSi = installedInfo.signingInfo;
            final SigningInfo archSi = archiveInfo.signingInfo;
            if (instSi.hasMultipleSigners() || archSi.hasMultipleSigners()) {
                final Set<String> instMulti = digestsOf(instSi.getApkContentsSigners());
                final Set<String> archMulti = digestsOf(archSi.getApkContentsSigners());
                return !instMulti.isEmpty() && instMulti.equals(archMulti);
            }
            final String instCurrent = currentSignerDigest(instSi);
            final List<String> archHistory = orderedDigestsOf(archSi.getSigningCertificateHistory());
            final String archCurrent = archHistory.isEmpty()
                    ? currentSignerDigest(archSi)
                    : archHistory.get(archHistory.size() - 1);
            if (instCurrent == null || archCurrent == null) return false;
            if (instCurrent.equals(archCurrent)) return true;
            // Allow valid forward key rotation when the installed app's current key is in the archive lineage.
            return archHistory.contains(instCurrent);
        }
        final Set<String> installedDigests = extractCertDigests(installedInfo);
        final Set<String> archiveDigests = extractCertDigests(archiveInfo);
        return !installedDigests.isEmpty() && installedDigests.equals(archiveDigests);
    }

    private static String currentSignerDigest(SigningInfo si) {
        if (si == null) return null;
        final Signature[] history = si.getSigningCertificateHistory();
        if (history != null && history.length > 0) {
            return sha256Hex(history[history.length - 1]);
        }
        final Signature[] signers = si.getApkContentsSigners();
        if (signers != null && signers.length > 0) {
            return sha256Hex(signers[signers.length - 1]);
        }
        return null;
    }

    private static Set<String> digestsOf(Signature[] signers) {
        final Set<String> digests = new HashSet<>();
        if (signers == null) return digests;
        for (Signature sig : signers) {
            final String hex = sha256Hex(sig);
            if (hex != null) digests.add(hex);
        }
        return digests;
    }

    private static List<String> orderedDigestsOf(Signature[] signers) {
        final List<String> digests = new ArrayList<>();
        if (signers == null) return digests;
        for (Signature sig : signers) {
            final String hex = sha256Hex(sig);
            if (hex != null) digests.add(hex);
        }
        return digests;
    }

    private static long packageVersionCode(PackageInfo info) {
        if (info == null) return 0L;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return info.getLongVersionCode();
        }
        return legacyVersionCode(info);
    }

    @SuppressWarnings("deprecation")
    private static long legacyVersionCode(PackageInfo info) {
        return info.versionCode;
    }

    private static void cleanupStagedUpdates(File stagedDir, File keepFile) {
        if (stagedDir == null || !stagedDir.isDirectory()) return;
        final File[] files = stagedDir.listFiles();
        if (files == null) return;
        String keepCanonical = null;
        if (keepFile != null) {
            try {
                keepCanonical = keepFile.getCanonicalPath();
            } catch (IOException ignored) {}
        }
        for (File f : files) {
            if (f == null || !f.isFile()) continue;
            final String name = f.getName();
            final boolean isUpdateArtifact =
                    (name.startsWith(STAGED_UPDATE_PREFIX) && name.endsWith(".apk"))
                    || (name.startsWith(STAGED_PART_PREFIX) && name.endsWith(".apk.part"));
            if (!isUpdateArtifact) continue;
            if (keepCanonical != null) {
                try {
                    if (keepCanonical.equals(f.getCanonicalPath())) continue;
                } catch (IOException ignored) {}
            }
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    private static PackageInfo installedSignedPackageInfo(PackageManager pm, String packageName)
            throws PackageManager.NameNotFoundException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES);
        }
        return getLegacySignedPackage(pm, packageName);
    }

    private static PackageInfo archivePackageInfo(PackageManager pm, String apkPath) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return pm.getPackageArchiveInfo(apkPath, PackageManager.GET_SIGNING_CERTIFICATES);
        }
        return getLegacySignedArchive(pm, apkPath);
    }

    @SuppressWarnings("deprecation")
    private static PackageInfo getLegacySignedPackage(PackageManager pm, String packageName)
            throws PackageManager.NameNotFoundException {
        return pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES);
    }

    @SuppressWarnings("deprecation")
    private static PackageInfo getLegacySignedArchive(PackageManager pm, String apkPath) {
        return pm.getPackageArchiveInfo(apkPath, PackageManager.GET_SIGNATURES);
    }

    private static Set<String> extractCertDigests(PackageInfo info) {
        final Set<String> digests = new HashSet<>();
        if (info == null) return digests;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && info.signingInfo != null) {
            final SigningInfo si = info.signingInfo;
            final Signature[] signers = si.hasMultipleSigners()
                    ? si.getApkContentsSigners()
                    : si.getSigningCertificateHistory();
            if (signers != null) {
                for (Signature sig : signers) {
                    final String hex = sha256Hex(sig);
                    if (hex != null) digests.add(hex);
                }
            }
            if (!digests.isEmpty()) return digests;
        }
        final Signature[] legacy = legacySignatures(info);
        if (legacy != null) {
            for (Signature sig : legacy) {
                final String hex = sha256Hex(sig);
                if (hex != null) digests.add(hex);
            }
        }
        return digests;
    }

    @SuppressWarnings("deprecation")
    private static Signature[] legacySignatures(PackageInfo info) {
        return info.signatures;
    }

    private static String sha256Hex(Signature sig) {
        if (sig == null) return null;
        try {
            final byte[] digest = MessageDigest.getInstance("SHA-256").digest(sig.toByteArray());
            final StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // OEM-resilient "Install unknown apps" permission flow
    // ------------------------------------------------------------------

    private static void showAllowUnknownAppsDialog(final Activity activity, final File stagedApk) {
        if (!isActivityUsable(activity) || stagedApk == null || !stagedApk.isFile()) return;
        verifiedApkFile = stagedApk;

        final LinearLayout content = dialogContent(activity, 20);
        content.addView(text(activity, activity.getString(R.string.app_update_perm_title),
                0xFFFFFFFF, 17, true));

        final TextView msg = text(
                activity,
                activity.getString(R.string.app_update_perm_message),
                0xCCFFFFFF, 13, false);
        msg.setPadding(0, dp(activity, 6), 0, dp(activity, 6));
        content.addView(msg);

        final String oemHint = oemInstallHint(activity);
        if (oemHint != null) {
            final TextView hintView = text(activity, oemHint, 0xFF64B5FF, 12, false);
            hintView.setPadding(dp(activity, 12), dp(activity, 8), dp(activity, 12), dp(activity, 8));
            hintView.setBackgroundResource(R.drawable.bg_glass_input);
            final LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            hlp.bottomMargin = dp(activity, 6);
            content.addView(hintView, hlp);
        }

        final AlertDialog[] dialogRef = new AlertDialog[1];

        final TextView settingsBtn = primaryButton(
                activity, activity.getString(R.string.app_update_perm_open_settings));
        settingsBtn.setOnClickListener(v -> {
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            if (!isActivityUsable(activity)) return;
            awaitingPermissionFromSettings = true;
            if (!openUnknownAppSourcesSettings(activity)) {
                awaitingPermissionFromSettings = false;
                openVerifiedStagedApk(activity, stagedApk);
            }
        });
        content.addView(settingsBtn);

        final TextView tryBtn = button(
                activity, activity.getString(R.string.app_update_perm_try_installer), false);
        tryBtn.setOnClickListener(v -> {
            awaitingPermissionFromSettings = false;
            currentPhase = Phase.IDLE;
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            if (!isActivityUsable(activity)) return;
            openVerifiedStagedApk(activity, stagedApk);
        });
        content.addView(tryBtn);

        final TextView cancelBtn = button(activity, "Later", false);
        cancelBtn.setOnClickListener(v -> {
            awaitingPermissionFromSettings = false;
            currentPhase = Phase.IDLE;
            if (dialogRef[0] != null) dialogRef[0].dismiss();
        });
        content.addView(cancelBtn);

        dialogRef[0] = showGlassDialog(activity, content);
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

    private static String oemInstallHint(Context ctx) {
        final String mfr = Build.MANUFACTURER == null
                ? "" : Build.MANUFACTURER.trim().toLowerCase(Locale.ROOT);
        if (mfr.contains("xiaomi") || mfr.contains("redmi") || mfr.contains("poco")) {
            return ctx.getString(R.string.app_update_perm_oem_miui);
        }
        if (mfr.contains("oppo") || mfr.contains("realme") || mfr.contains("oneplus")) {
            return ctx.getString(R.string.app_update_perm_oem_oppo);
        }
        return null;
    }

    static void openReleasePage(Activity activity, String url) {
        if (!isActivityUsable(activity)) return;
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

    // ------------------------------------------------------------------
    // Formatting & glass dialog helpers
    // ------------------------------------------------------------------

    static String cleanReleaseNotes(String raw) {
        if (raw == null) return "";
        final String trimmed = raw.trim();
        if (trimmed.isEmpty()) return "";
        final String[] lines = trimmed.split("\\r?\\n");
        final StringBuilder out = new StringBuilder();
        for (String line : lines) {
            String l = line.trim();
            if (l.isEmpty()) {
                if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') {
                    out.append('\n');
                }
                continue;
            }
            while (l.startsWith("#")) l = l.substring(1).trim();
            if (l.startsWith("* ")) l = "\u2022 " + l.substring(2);
            else if (l.startsWith("- ")) l = "\u2022 " + l.substring(2);
            l = l.replace("**", "").replace("`", "");
            if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') {
                out.append('\n');
            }
            out.append(l);
            if (out.length() >= 800) break;
        }
        String res = out.toString().trim();
        if (res.length() > 800) {
            res = res.substring(0, 797).trim() + "\u2026";
        }
        return res;
    }

    private static String shortIsoDate(String iso) {
        if (iso == null) return "";
        final String trimmed = iso.trim();
        final int t = trimmed.indexOf('T');
        return t > 0 ? trimmed.substring(0, t) : trimmed;
    }

    private static boolean isActivityUsable(Activity activity) {
        return activity != null && !activity.isFinishing() && !activity.isDestroyed();
    }

    private static Activity getUsableForegroundActivity() {
        final Activity a = foregroundActivityRef.get();
        return isActivityUsable(a) ? a : null;
    }

    private static LinearLayout dialogContent(Activity activity, int padDp) {
        final LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        final int pad = dp(activity, Math.max(0, padDp - 6));
        content.setPadding(pad, pad, pad, dp(activity, 6));
        return content;
    }

    private static TextView text(Activity activity, String s, int color, float sizeSp, boolean bold) {
        final TextView t = new TextView(activity);
        t.setText(s);
        t.setTextColor(color);
        t.setTextSize(sizeSp);
        if (bold) t.setTypeface(t.getTypeface(), Typeface.BOLD);
        return t;
    }

    private static TextView primaryButton(Activity activity, String label) {
        final TextView b = text(activity, label, 0xFFFFFFFF, 13.5f, true);
        b.setGravity(Gravity.CENTER);
        b.setBackgroundResource(R.drawable.bg_chip_selected);
        b.setClickable(true);
        b.setFocusable(true);
        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 48));
        lp.topMargin = dp(activity, 6);
        b.setLayoutParams(lp);
        return b;
    }

    private static TextView button(Activity activity, String label, boolean red) {
        final TextView b = text(activity, label, red ? 0xFFFF5E54 : 0xF5FFFFFF, 13, true);
        b.setGravity(Gravity.CENTER);
        b.setBackgroundResource(red ? R.drawable.bg_glass_button_red : R.drawable.bg_glass_button);
        b.setClickable(true);
        b.setFocusable(true);
        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 48));
        lp.topMargin = dp(activity, 6);
        b.setLayoutParams(lp);
        return b;
    }

    static void dismissDialogs(Activity activity) {
        if (activity == null) return;
        if (foregroundActivityRef.get() == activity) {
            foregroundActivityRef.clear();
            foregroundActivityResumed = false;
        }
        if (progressHolder != null && progressHolder.activity == activity) {
            progressHolder = null;
        }
        final List<Dialog> list = ACTIVE_DIALOGS.remove(activity);
        if (list == null) return;
        for (Dialog d : new ArrayList<>(list)) {
            try {
                if (d.isShowing()) d.dismiss();
            } catch (Exception ignored) {}
        }
    }

    private static AlertDialog showGlassDialog(Activity activity, View content) {
        final AlertDialog dialog = new AlertDialog.Builder(activity)
                .setView(DialogFit.wrapGlassScroll(activity, content))
                .create();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }
        final List<Dialog> list = ACTIVE_DIALOGS.computeIfAbsent(activity, k -> new ArrayList<>());
        list.add(dialog);
        dialog.setOnDismissListener(d -> {
            final List<Dialog> tracked = ACTIVE_DIALOGS.get(activity);
            if (tracked != null) tracked.remove(dialog);
        });
        DialogFit.fitAndFollow(activity, dialog, 0.90f, 0f, null);
        dialog.show();
        return dialog;
    }

    private static int dp(Context ctx, int v) {
        return BrowserDialogs.dp(ctx, v);
    }
}
