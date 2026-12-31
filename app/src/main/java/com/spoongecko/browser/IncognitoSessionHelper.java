package com.spoongecko.browser;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;

/**
 * Manages the silent, ongoing Incognito session notification (showing only while
 * at least one private tab is open) with a one-tap "Close all private tabs" action.
 */
final class IncognitoSessionHelper {

    static final String CHANNEL_ID = "spoongecko_incognito_session";
    static final int NOTIFICATION_ID = 4100;
    static final String ACTION_CLOSE_ALL_INCOGNITO =
            "com.spoongecko.browser.action.CLOSE_INCOGNITO_TABS";

    private IncognitoSessionHelper() {}

    static void updateNotification(Context ctx, int openPrivateTabCount) {
        if (ctx == null) return;
        final Context app = ctx.getApplicationContext();
        final NotificationManager nm = app.getSystemService(NotificationManager.class);
        if (nm == null) return;

        if (openPrivateTabCount <= 0) {
            nm.cancel(NOTIFICATION_ID);
            return;
        }

        if (Build.VERSION.SDK_INT >= 33
                && app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            return;
        }

        ensureChannel(app, nm);

        final Intent openIntent = new Intent(app, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        final PendingIntent contentPi = PendingIntent.getActivity(
                app, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        final Intent closeIntent = new Intent(app, IncognitoActionReceiver.class)
                .setAction(ACTION_CLOSE_ALL_INCOGNITO);
        final PendingIntent closePi = PendingIntent.getBroadcast(
                app, 1, closeIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        final String title = openPrivateTabCount == 1
                ? app.getString(R.string.incognito_notif_title_one)
                : app.getString(R.string.incognito_notif_title_many, openPrivateTabCount);

        final Notification notif = new Notification.Builder(app, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_lock)
                .setColor(0xFFA78BFA)
                .setContentTitle(title)
                .setContentText(app.getString(R.string.incognito_notif_text))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setContentIntent(contentPi)
                .addAction(new Notification.Action.Builder(
                        null,
                        app.getString(R.string.incognito_notif_close_all),
                        closePi).build())
                .build();

        try {
            nm.notify(NOTIFICATION_ID, notif);
        } catch (SecurityException ignored) {
        }
    }

    static void cancel(Context ctx) {
        if (ctx == null) return;
        final NotificationManager nm = ctx.getApplicationContext()
                .getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(NOTIFICATION_ID);
    }

    private static void ensureChannel(Context ctx, NotificationManager nm) {
        final NotificationChannel existing = nm.getNotificationChannel(CHANNEL_ID);
        if (existing != null) {
            if (existing.getLockscreenVisibility() == Notification.VISIBILITY_SECRET
                    || existing.getImportance() == NotificationManager.IMPORTANCE_NONE) {
                return;
            }
            try {
                nm.deleteNotificationChannel(CHANNEL_ID);
            } catch (RuntimeException ignored) {
            }
        }
        final NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                ctx.getString(R.string.incognito_notif_channel_name),
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription(ctx.getString(R.string.incognito_notif_channel_desc));
        channel.setSound(null, null);
        channel.enableVibration(false);
        channel.setShowBadge(false);
        channel.setLockscreenVisibility(Notification.VISIBILITY_SECRET);
        nm.createNotificationChannel(channel);
    }
}
