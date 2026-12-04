package com.spoongecko.browser;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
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
import android.widget.TextView;
import android.widget.Toast;

import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Coordinates automatic & manual GitHub Release update checks, WorkManager
 * scheduling, update notifications, and in-app APK download/install prompts.
 */
final class AppUpdateManager {

    private static final String TAG = "SpoonGecko";
    private static final String CHANNEL_ID = "spoongecko_app_updates";
    private static final String UNIQUE_WORK_NAME = "spoongecko-app-updates";
    private static final int NOTIF_ID = 0x7101;
    private static final String PERM_POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS";
    private static final long MAX_UPDATE_APK_BYTES = 512L * 1024 * 1024;
    private static final String STAGED_UPDATE_PREFIX = "update_verified_";

    static final String ACTION_SHOW_UPDATE = "com.spoongecko.browser.action.SHOW_APP_UPDATE";
    static final int REQ_UNKNOWN_APP_SOURCES = 0x7102;
    static final int REQ_POST_NOTIFICATIONS = 0x7103;

    private static final Object CHECK_LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "spoongecko-app-update");
        t.setDaemon(true);
        return t;
    });

    private static final Map<Activity, List<Dialog>> ACTIVE_DIALOGS = new WeakHashMap<>();
    private static DownloadEntry pendingInstallEntry;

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
        EXECUTOR.execute(() -> {
            final CheckOutcome outcome = checkNowSync(app, isBackground);
            if (callback != null) {
                MAIN.post(() -> callback.accept(outcome));
            }
        });
    }

    static CheckOutcome checkNowSync(Context ctx, boolean isBackground) {
        final Context app = ctx.getApplicationContext();
        synchronized (CHECK_LOCK) {
            final String installedVersion = getInstalledVersionName(app);
            final AppUpdateClient.ReleaseInfo cachedRelease =
                    AppUpdateClient.ReleaseInfo.fromJsonString(BrowserSettings.getCachedReleaseJson(app));
            final String etag = cachedRelease != null ? BrowserSettings.getCachedReleaseEtag(app) : "";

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
                if (isBackground) {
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
        ch.setDescription("Notifications when a new SpoonGecko GitHub release is available");
        nm.createNotificationChannel(ch);
        return nm;
    }

    static boolean postUpdateNotification(Context ctx, AppUpdateClient.ReleaseInfo release,
                                          String installedVersion) {
        if (ctx == null || release == null) return false;
        if (!hasNotificationPermission(ctx)) return false;

        final NotificationManager nm = ensureChannel(ctx);
        if (nm == null) return false;

        final Intent intent = new Intent(ctx, MainActivity.class)
                .setAction(ACTION_SHOW_UPDATE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        final PendingIntent pi = PendingIntent.getActivity(
                ctx, NOTIF_ID, intent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        final String installedTag = AppVersion.displayTag(installedVersion);
        final String sizePart = release.apkSizeBytes > 0L
                ? " \u00b7 " + Formatter.formatShortFileSize(ctx, release.apkSizeBytes)
                : "";
        final String summary = "Current: " + installedTag + sizePart + " \u00b7 Tap to download";

        final Notification.Builder b = new Notification.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_update)
                .setContentTitle("SpoonGecko " + release.tagName + " available")
                .setContentText(summary)
                .setContentIntent(pi)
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

    static void cancelNotification(Context ctx) {
        if (ctx == null) return;
        try {
            final NotificationManager nm = ctx.getSystemService(NotificationManager.class);
            if (nm != null) nm.cancel(NOTIF_ID);
        } catch (RuntimeException ignored) {}
    }

    // ------------------------------------------------------------------
    // Update dialog & APK installation flow
    // ------------------------------------------------------------------

    static AlertDialog showUpdateDialog(final Activity activity,
                                      final AppUpdateClient.ReleaseInfo release,
                                      final String installedVersion,
                                      final Runnable onStateChanged) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed() || release == null) {
            return null;
        }

        final LinearLayout content = dialogContent(activity, 20);
        content.addView(text(activity, "Update available", 0xFFFFFFFF, 17, true));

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
            final TextView downloadBtn = button(activity, "Download & install", false);
            final LinearLayout.LayoutParams dlp =
                    (LinearLayout.LayoutParams) downloadBtn.getLayoutParams();
            dlp.topMargin = dp(activity, 12);
            downloadBtn.setLayoutParams(dlp);
            downloadBtn.setOnClickListener(v -> {
                dialogRef[0].dismiss();
                startApkUpdateDownload(activity, release, onStateChanged);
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
            dialogRef[0].dismiss();
            openReleasePage(activity, release.htmlUrl);
        });
        content.addView(githubBtn);

        final TextView skipBtn = button(activity, "Skip this version", false);
        skipBtn.setOnClickListener(v -> {
            BrowserSettings.setSkippedAppVersion(activity, release.tagName);
            cancelNotification(activity);
            dialogRef[0].dismiss();
            if (onStateChanged != null) onStateChanged.run();
            Toast.makeText(activity, "Skipped " + release.tagName, Toast.LENGTH_SHORT).show();
        });
        content.addView(skipBtn);

        final TextView laterBtn = button(activity, "Later", false);
        laterBtn.setOnClickListener(v -> dialogRef[0].dismiss());
        content.addView(laterBtn);

        dialogRef[0] = showGlassDialog(activity, content);
        return dialogRef[0];
    }

    private static void startApkUpdateDownload(final Activity activity,
                                               final AppUpdateClient.ReleaseInfo release,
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

        final String fileName = (release.apkFileName != null && !release.apkFileName.isEmpty())
                ? release.apkFileName
                : ("SpoonGecko-" + release.tagName + ".apk");
        final DownloadRequest req = new DownloadRequest(
                release.apkDownloadUrl,
                release.htmlUrl,
                "application/vnd.android.package-archive",
                null,
                fileName,
                null,
                null,
                null,
                false,
                release.apkSizeBytes,
                null,
                null);

        final WeakReference<Activity> activityRef = new WeakReference<>(activity);
        final DownloadEngine engine = DownloadEngine.get(activity);
        engine.enqueue(ExtensionManager.ensureRuntime(activity), req, new DownloadEngine.DownloadObserver() {
            private boolean installPrompted = false;

            @Override
            public void onUpdated(DownloadEntry snapshot) {
                if (installPrompted || snapshot == null) return;
                if (snapshot.status == DownloadEntry.Status.COMPLETED) {
                    installPrompted = true;
                    final Activity act = activityRef.get();
                    if (act != null && !act.isFinishing() && !act.isDestroyed()) {
                        promptOrInstallApk(act, snapshot);
                    }
                }
            }
        });
    }

    static void promptOrInstallApk(final Activity activity, final DownloadEntry entry) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed() || entry == null) {
            return;
        }
        final DownloadEngine engine = DownloadEngine.get(activity);
        if (!engine.isBackedFilePresent(entry)) return;

        verifyApkAsync(activity, entry, stagedApk -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    && !DownloadEngine.canRequestPackageInstalls(activity)) {
                showAllowUnknownAppsDialog(activity, entry);
                return;
            }
            openVerifiedStagedApk(activity, stagedApk);
        });
    }

    private static void verifyAndOpenApk(final Activity activity, final DownloadEntry entry) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed() || entry == null) {
            return;
        }
        verifyApkAsync(activity, entry, stagedApk -> openVerifiedStagedApk(activity, stagedApk));
    }

    private static void openVerifiedStagedApk(Activity activity, File stagedApk) {
        try {
            final Uri uri = UploadFileProvider.uriForStagedFile(activity, stagedApk);
            final Intent install = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            install.setClipData(ClipData.newRawUri("", uri));
            activity.startActivity(install);
        } catch (Exception e) {
            Log.w(TAG, "could not open verified update APK", e);
            Toast.makeText(activity, "Could not launch update installer", Toast.LENGTH_SHORT).show();
        }
    }

    private interface VerifiedApkCallback {
        void onVerified(File stagedApk);
    }

    private static void verifyApkAsync(final Activity activity, final DownloadEntry entry,
                                       final VerifiedApkCallback onVerified) {
        final WeakReference<Activity> actRef = new WeakReference<>(activity);
        final Context appCtx = activity.getApplicationContext();
        EXECUTOR.execute(() -> {
            final File stagedApk = stageAndVerifyApkMatchesAppSignature(appCtx, entry);
            MAIN.post(() -> {
                final Activity act = actRef.get();
                if (act == null || act.isFinishing() || act.isDestroyed()) return;
                if (stagedApk == null) {
                    Toast.makeText(act,
                            "Update verification failed: untrusted or mismatched APK",
                            Toast.LENGTH_LONG).show();
                    return;
                }
                onVerified.onVerified(stagedApk);
            });
        });
    }

    private static File stageAndVerifyApkMatchesAppSignature(Context appCtx, DownloadEntry entry) {
        File stagedCopy = null;
        boolean verified = false;
        try {
            final File stagedDir = UploadFileProvider.stagedRoot(appCtx);
            if (!stagedDir.isDirectory() && !stagedDir.mkdirs()) return null;
            cleanupOldStagedUpdates(stagedDir);

            stagedCopy = File.createTempFile(STAGED_UPDATE_PREFIX, ".apk", stagedDir);
            if (entry.localPath != null && !entry.localPath.isEmpty()) {
                final File local = new File(entry.localPath).getCanonicalFile();
                if (!local.isFile() || !local.canRead()) return null;
                try (InputStream in = new java.io.FileInputStream(local);
                     FileOutputStream out = new FileOutputStream(stagedCopy)) {
                    copyBoundedApk(in, out);
                }
            } else if (entry.contentUri != null && !entry.contentUri.isEmpty()) {
                final Uri uri = Uri.parse(entry.contentUri);
                try (InputStream in = appCtx.getContentResolver().openInputStream(uri);
                     FileOutputStream out = new FileOutputStream(stagedCopy)) {
                    if (in == null) return null;
                    copyBoundedApk(in, out);
                }
            } else {
                return null;
            }

            final PackageManager pm = appCtx.getPackageManager();
            final String expectedPkg = appCtx.getPackageName();
            final Set<String> installedDigests = installedCertDigests(pm, expectedPkg);
            if (installedDigests.isEmpty()) return null;

            final PackageInfo archiveInfo = archivePackageInfo(pm, stagedCopy.getAbsolutePath());
            if (archiveInfo == null || !expectedPkg.equals(archiveInfo.packageName)) {
                return null;
            }
            final Set<String> archiveDigests = extractCertDigests(archiveInfo);
            verified = !archiveDigests.isEmpty() && installedDigests.equals(archiveDigests);
            return verified ? stagedCopy : null;
        } catch (Exception e) {
            Log.w(TAG, "update APK signature check failed", e);
            return null;
        } finally {
            if (!verified && stagedCopy != null) {
                //noinspection ResultOfMethodCallIgnored
                stagedCopy.delete();
            }
        }
    }

    private static void copyBoundedApk(InputStream in, FileOutputStream out) throws java.io.IOException {
        final byte[] buf = new byte[16384];
        long total = 0L;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > MAX_UPDATE_APK_BYTES) {
                throw new java.io.IOException("Update APK exceeds maximum allowed size");
            }
            out.write(buf, 0, n);
        }
        out.flush();
    }

    private static void cleanupOldStagedUpdates(File stagedDir) {
        final File[] files = stagedDir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f != null && f.isFile() && f.getName().startsWith(STAGED_UPDATE_PREFIX)
                    && f.getName().endsWith(".apk")) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    private static Set<String> installedCertDigests(PackageManager pm, String packageName)
            throws PackageManager.NameNotFoundException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return extractCertDigests(pm.getPackageInfo(
                    packageName, PackageManager.GET_SIGNING_CERTIFICATES));
        }
        return extractCertDigests(getLegacySignedPackage(pm, packageName));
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

    private static void showAllowUnknownAppsDialog(final Activity activity, final DownloadEntry entry) {
        final LinearLayout content = dialogContent(activity, 20);
        content.addView(text(activity, "Allow app installs?", 0xFFFFFFFF, 17, true));

        final TextView msg = text(
                activity,
                "To install the SpoonGecko update APK, allow SpoonGecko under \"Install unknown apps\" in Android Settings.",
                0xCCFFFFFF, 13, false);
        msg.setPadding(0, dp(activity, 6), 0, dp(activity, 8));
        content.addView(msg);

        final AlertDialog[] dialogRef = new AlertDialog[1];

        final TextView settingsBtn = button(activity, "Open Settings", false);
        settingsBtn.setOnClickListener(v -> {
            dialogRef[0].dismiss();
            pendingInstallEntry = entry;
            try {
                final Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.fromParts("package", activity.getPackageName(), null));
                activity.startActivityForResult(intent, REQ_UNKNOWN_APP_SOURCES);
            } catch (Exception e) {
                pendingInstallEntry = null;
                verifyAndOpenApk(activity, entry);
            }
        });
        content.addView(settingsBtn);

        final TextView tryBtn = button(activity, "Open APK anyway", false);
        tryBtn.setOnClickListener(v -> {
            dialogRef[0].dismiss();
            verifyAndOpenApk(activity, entry);
        });
        content.addView(tryBtn);

        final TextView cancelBtn = button(activity, "Later", false);
        cancelBtn.setOnClickListener(v -> dialogRef[0].dismiss());
        content.addView(cancelBtn);

        dialogRef[0] = showGlassDialog(activity, content);
    }

    static boolean handleActivityResult(Activity activity, int requestCode) {
        if (requestCode != REQ_UNKNOWN_APP_SOURCES) return false;
        final DownloadEntry entry = pendingInstallEntry;
        pendingInstallEntry = null;
        if (entry != null && activity != null && !activity.isFinishing() && !activity.isDestroyed()
                && DownloadEngine.canRequestPackageInstalls(activity)) {
            verifyAndOpenApk(activity, entry);
        }
        return true;
    }

    static void openReleasePage(Activity activity, String url) {
        final String raw = url == null ? "" : url.trim();
        final String target = AppUpdateClient.isTrustedGitHubUrl(raw)
                ? raw : AppUpdateClient.GITHUB_RELEASES_PAGE_URL;
        if (activity instanceof MainActivity) {
            ((MainActivity) activity).onOpenInNewTab(target);
            return;
        }
        final int sourceId = activity != null && activity.getIntent() != null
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
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }
}
