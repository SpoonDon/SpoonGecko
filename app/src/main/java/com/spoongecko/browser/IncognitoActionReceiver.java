package com.spoongecko.browser;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Handles the "Close all private tabs" notification action button.
 */
public final class IncognitoActionReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        if (IncognitoSessionHelper.ACTION_CLOSE_ALL_INCOGNITO.equals(intent.getAction())) {
            MainActivity.closeAllPrivateTabsAcrossWindows();
            IncognitoSessionHelper.cancel(context);
        }
    }
}
