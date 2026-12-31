package com.spoongecko.browser;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

/**
 * Optional, user-enabled silent foreground service that keeps the SpoonGecko
 * process out of aggressive Android/OEM cached and freezer kill buckets.
 *
 * Shows a minimal, privacy-safe notification with a one-tap "Turn off" action.
 * Never includes URLs, page titles, or incognito tab counts.
 */
public final class RamKeepAliveService extends Service {

    private static final String TAG = "SpoonGecko";
    static final String CHANNEL_ID = "spoongecko_ram_keep_alive";
    static final int NOTIFICATION_ID = 4200;
    static final String ACTION_STOP = "com.spoongecko.browser.action.STOP_RAM_KEEP_ALIVE";

    private static volatile RamKeepAliveService instance;

    /** Stops the service and disables the toggle cleanly from notification actions. */
    public static final class ActionReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !ACTION_STOP.equals(intent.getAction())) return;
            BrowserSettings.setRamKeepAliveServiceEnabled(context, false);
            stop(context);
        }
    }

    /** Starts or stops the keep-alive service to match current settings and live windows. */
    static void sync(Context ctx) {
        if (ctx == null) return;
        final Context app = ctx.getApplicationContext();
        final boolean shouldRun = BrowserSettings.isRamKeepAliveServiceEnabled(app)
                && MainActivity.hasLiveWindows();
        if (shouldRun) {
            start(app);
        } else {
            stop(app);
        }
    }

    static void start(Context ctx) {
        if (ctx == null) return;
        final Context app = ctx.getApplicationContext();
        if (!BrowserSettings.isRamKeepAliveServiceEnabled(app)) return;
        if (instance != null) {
            instance.promote();
            return;
        }
        try {
            app.startForegroundService(new Intent(app, RamKeepAliveService.class));
        } catch (RuntimeException e) {
            Log.w(TAG, "could not start RamKeepAliveService", e);
        }
    }

    static void stop(Context ctx) {
        final RamKeepAliveService svc = instance;
        if (svc != null) {
            svc.shutdown();
            return;
        }
        if (ctx == null) return;
        try {
            ctx.getApplicationContext().stopService(
                    new Intent(ctx.getApplicationContext(), RamKeepAliveService.class));
        } catch (RuntimeException ignored) {
        }
    }

    static boolean isRunning() {
        return instance != null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        instance = this;
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            BrowserSettings.setRamKeepAliveServiceEnabled(this, false);
            shutdown();
            return START_NOT_STICKY;
        }
        // Always satisfy startForeground() promptly before deciding whether to stay up.
        promote();
        if (!BrowserSettings.isRamKeepAliveServiceEnabled(this) || !MainActivity.hasLiveWindows()) {
            shutdown();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (!MainActivity.hasLiveWindows()) {
            shutdown();
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void promote() {
        final Notification n = buildNotification(this);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                        NOTIFICATION_ID,
                        n,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIFICATION_ID, n);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "RamKeepAliveService startForeground failed", e);
            try {
                final NotificationManager nm = getSystemService(NotificationManager.class);
                if (nm != null) nm.notify(NOTIFICATION_ID, n);
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void shutdown() {
        instance = null;
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (RuntimeException ignored) {
        }
        try {
            final NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.cancel(NOTIFICATION_ID);
        } catch (RuntimeException ignored) {
        }
        stopSelf();
    }

    private static Notification buildNotification(Context ctx) {
        final Context app = ctx.getApplicationContext();
        final NotificationManager nm = app.getSystemService(NotificationManager.class);
        if (nm != null) {
            ensureChannel(app, nm);
        }
        final Intent openIntent = new Intent(app, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        final PendingIntent contentPi = PendingIntent.getActivity(
                app, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        final Intent stopIntent = new Intent(app, ActionReceiver.class)
                .setAction(ACTION_STOP);
        final PendingIntent stopPi = PendingIntent.getBroadcast(
                app, 1, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        return new Notification.Builder(app, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_globe)
                .setContentTitle(app.getString(R.string.ram_keep_alive_notif_title))
                .setContentText(app.getString(R.string.ram_keep_alive_notif_text))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setContentIntent(contentPi)
                .addAction(new Notification.Action.Builder(
                        null,
                        app.getString(R.string.ram_keep_alive_notif_stop),
                        stopPi).build())
                .build();
    }

    private static void ensureChannel(Context app, NotificationManager nm) {
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return;
        final NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID,
                app.getString(R.string.ram_keep_alive_channel_name),
                NotificationManager.IMPORTANCE_MIN);
        ch.setDescription(app.getString(R.string.ram_keep_alive_channel_desc));
        ch.setShowBadge(false);
        ch.enableLights(false);
        ch.enableVibration(false);
        ch.setSound(null, null);
        nm.createNotificationChannel(ch);
    }
}
