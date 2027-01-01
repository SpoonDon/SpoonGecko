package com.spoongecko.browser;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.text.format.Formatter;
import android.util.Log;

/**
 * Notification channel management, permission requests, and status/progress
 * notifications for SpoonGecko app updates.
 */
final class AppUpdateNotifications {

    private static final String TAG = "SpoonGecko";
    private static final String CHANNEL_ID = "spoongecko_app_updates";
    private static final int NOTIF_ID = 0x7101;
    private static final String PERM_POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS";

    private AppUpdateNotifications() {}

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
            activity.requestPermissions(
                    new String[]{PERM_POST_NOTIFICATIONS},
                    AppUpdateManager.REQ_POST_NOTIFICATIONS);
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
                .setAction(AppUpdateManager.ACTION_SHOW_UPDATE)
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

        final String notes = AppUpdateApkUtils.cleanReleaseNotes(release.body);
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

    static void postDownloadProgressNotification(Context ctx, String tagName,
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

    static void postReadyToInstallNotification(Context ctx, String tagName) {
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
}
