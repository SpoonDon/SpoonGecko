package com.spoongecko.browser;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Build;
import android.service.notification.StatusBarNotification;
import android.text.format.Formatter;
import android.util.Log;

/**
 * Notification channel, progress/result notifications, and notification action
 * PendingIntents for {@link DownloadEngine}.
 */
final class DownloadNotifications {

    private static final String TAG = "SpoonGecko";
    private static final int PROGRESS_BASE = 0x100000;
    private static final int DONE_BASE = 0x120000;
    private static final int ID_MASK = 0x0FFFF;
    private static final int MANAGER_PI_CODE = 0x140000;
    private static final int ACTION_BASE = 0x200000;

    private final Context app;
    private final NotificationManager nm;

    DownloadNotifications(Context app, NotificationManager nm) {
        this.app = app;
        this.nm = nm;
    }

    void ensureChannel() {
        final NotificationChannel ch = new NotificationChannel(
                DownloadEngine.CHANNEL_ID, "Downloads", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("Progress and results of file downloads");
        ch.setShowBadge(false);
        if (nm != null) nm.createNotificationChannel(ch);
    }

    static int progressId(long id) {
        return PROGRESS_BASE + (int) (id & ID_MASK);
    }

    static int doneId(long id) {
        return DONE_BASE + (int) (id & ID_MASK);
    }

    void postProgress(DownloadEntry entry) {
        if (nm != null) {
            nm.notify(progressId(entry.id), buildProgress(entry));
        }
    }

    void postCompleted(DownloadEntry entry, String shownName, long finalBytes, Uri uri) {
        if (nm == null) return;
        nm.notify(doneId(entry.id), new Notification.Builder(app, DownloadEngine.CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(shownName)
                .setContentText("Download complete \u00b7 " + Formatter.formatShortFileSize(app, finalBytes))
                .setAutoCancel(true)
                .setContentIntent(openPending(entry, uri))
                .build());
    }

    void postFailed(DownloadEntry entry, String reason) {
        if (nm == null) return;
        final Notification.Builder b = new Notification.Builder(app, DownloadEngine.CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle("Download failed")
                .setContentText(entry.fileName + " \u2013 " + reason)
                .setContentIntent(managerPendingIntent())
                .setAutoCancel(true);
        if (entry.canRetry()) {
            b.addAction(action(android.R.drawable.ic_popup_sync, "Retry",
                    DownloadEngine.ACTION_RETRY, entry.id));
        }
        nm.notify(doneId(entry.id), b.build());
    }

    void cancelProgress(long id) {
        if (nm != null) nm.cancel(progressId(id));
    }

    void cancelDone(long id) {
        if (nm != null) nm.cancel(doneId(id));
    }

    void cancelBoth(long id) {
        if (nm != null) {
            nm.cancel(progressId(id));
            nm.cancel(doneId(id));
        }
    }

    void clearStaleNotifications(boolean hasActiveJobs) {
        if (hasActiveJobs || nm == null) return;
        try {
            for (StatusBarNotification n : nm.getActiveNotifications()) {
                final int id = n.getId();
                if (id >= PROGRESS_BASE && id <= PROGRESS_BASE + ID_MASK) nm.cancel(id);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "clearing stale download notifications failed", e);
        }
    }

    Notification placeholderNotification() {
        return new Notification.Builder(app, DownloadEngine.CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Downloads")
                .setContentIntent(managerPendingIntent())
                .build();
    }

    Notification buildProgress(DownloadEntry e) {
        final boolean known = e.totalBytes > 0;
        final int percent = e.progressPercent();
        final String text;
        if (e.status == DownloadEntry.Status.QUEUED) {
            text = "Queued";
        } else if (e.status == DownloadEntry.Status.SAVING) {
            text = known ? "Saving to Downloads\u2026 " + percent + "%" : "Saving to Downloads\u2026";
        } else if (known) {
            final String speed = e.speedBytesPerSec > 0
                    ? " \u00b7 " + Formatter.formatShortFileSize(app, e.speedBytesPerSec) + "/s"
                    : "";
            text = percent + "% \u00b7 " + Formatter.formatShortFileSize(app, e.bytesDone)
                    + " of " + Formatter.formatShortFileSize(app, e.totalBytes) + speed;
        } else {
            final String speed = e.speedBytesPerSec > 0
                    ? " \u00b7 " + Formatter.formatShortFileSize(app, e.speedBytesPerSec) + "/s"
                    : "";
            text = e.bytesDone > 0
                    ? Formatter.formatShortFileSize(app, e.bytesDone) + speed
                    : "Starting\u2026";
        }

        final Notification.Builder b = new Notification.Builder(app, DownloadEngine.CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(e.fileName)
                .setContentText(text)
                .setContentIntent(managerPendingIntent())
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setProgress(known ? 100 : 0, percent,
                        !known || e.status == DownloadEntry.Status.QUEUED);
        if (e.isPrivate) {
            b.setVisibility(Notification.VISIBILITY_PRIVATE);
            b.setPublicVersion(new Notification.Builder(app, DownloadEngine.CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_sys_download)
                    .setContentTitle("Downloading file")
                    .setOngoing(true)
                    .setShowWhen(false)
                    .build());
        }
        if (e.canPause()) {
            b.addAction(action(android.R.drawable.ic_media_pause, "Pause",
                    DownloadEngine.ACTION_PAUSE, e.id));
        }
        b.addAction(action(android.R.drawable.ic_menu_close_clear_cancel, "Cancel",
                DownloadEngine.ACTION_CANCEL, e.id));
        if (Build.VERSION.SDK_INT >= 31) {
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        return b.build();
    }

    private Notification.Action action(int iconRes, String title, String action, long id) {
        final Intent i = new Intent(app, DownloadService.ActionReceiver.class)
                .setAction(action)
                .putExtra(DownloadEngine.EXTRA_ID, id);
        final int op;
        if (DownloadEngine.ACTION_CANCEL.equals(action)) op = 1;
        else if (DownloadEngine.ACTION_RETRY.equals(action)) op = 2;
        else op = 3;
        final PendingIntent pi = PendingIntent.getBroadcast(
                app,
                ACTION_BASE + (int) ((id & 0xFFFF) * 4 + op),
                i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Action.Builder(Icon.createWithResource(app, iconRes), title, pi).build();
    }

    private PendingIntent managerPendingIntent() {
        final Intent i = new Intent(app, DownloadsActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(app, MANAGER_PI_CODE, i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private PendingIntent openPending(DownloadEntry e, Uri uri) {
        final Intent open;
        if (uri != null) {
            open = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, DownloadFileActions.effectiveViewMime(e))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            open.setClipData(ClipData.newRawUri("", uri));
        } else {
            open = new Intent(app, DownloadsActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        }
        return PendingIntent.getActivity(app, doneId(e.id), open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }
}
