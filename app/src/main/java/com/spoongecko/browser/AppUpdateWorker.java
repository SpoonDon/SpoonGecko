package com.spoongecko.browser;

import android.content.Context;
import android.util.Log;

import androidx.work.Worker;
import androidx.work.WorkerParameters;

/**
 * Periodic background app update check synced with GitHub Releases.
 * Respects the user's configured auto-update interval (Daily / Weekly / Monthly / Never).
 */
public final class AppUpdateWorker extends Worker {

    private static final String TAG = "SpoonGecko";
    private static final int MAX_RETRIES = 3;

    public AppUpdateWorker(Context context, WorkerParameters params) {
        super(context, params);
    }

    @Override
    public Result doWork() {
        final Context ctx = getApplicationContext();
        if (BrowserSettings.getAppUpdateInterval(ctx) == BrowserSettings.AppUpdateInterval.NEVER) {
            return Result.success();
        }
        if (isStopped()) {
            return Result.retry();
        }
        try {
            final AppUpdateManager.CheckOutcome outcome = AppUpdateManager.checkNowSync(ctx, true);
            if (outcome.type == AppUpdateManager.CheckOutcome.Type.ERROR
                    && getRunAttemptCount() < MAX_RETRIES) {
                return Result.retry();
            }
            return Result.success();
        } catch (RuntimeException e) {
            Log.w(TAG, "background app update check failed", e);
            return getRunAttemptCount() < MAX_RETRIES ? Result.retry() : Result.success();
        }
    }
}
