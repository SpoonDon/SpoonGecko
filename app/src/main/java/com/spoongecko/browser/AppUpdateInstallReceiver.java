package com.spoongecko.browser;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;

/**
 * Unexported receiver for Android {@link PackageInstaller} session commit callbacks
 * during SpoonGecko's in-app self-update installation.
 */
public final class AppUpdateInstallReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        if (!AppUpdateManager.ACTION_INSTALL_STATUS.equals(intent.getAction())) return;

        final int sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);
        final int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        final String message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        final Intent confirmIntent = extractConfirmIntent(intent);

        AppUpdateManager.onPackageInstallerStatus(context, sessionId, status, message, confirmIntent);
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
