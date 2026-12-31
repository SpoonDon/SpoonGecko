package com.spoongecko.browser;

import android.app.Activity;
import android.app.Application;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;

import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Coordinates optional session-level Incognito Lock (using system biometrics or
 * device screen lock credentials) across backgrounding and activity resume.
 */
final class IncognitoLockController {

    static final int REQ_INCOGNITO_UNLOCK = 4701;

    private static boolean unlockedThisSession = false;
    private static boolean authInProgress = false;
    private static boolean waitingForCredentialActivity = false;
    private static boolean credentialActivityPaused = false;
    private static boolean callbacksRegistered = false;
    private static final Set<Activity> STARTED_ACTIVITIES =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private static WeakReference<Activity> authActivityRef;
    private static CancellationSignal activeSignal;
    private static Runnable pendingCredentialFailCallback;

    private IncognitoLockController() {}

    static void register(Application app) {
        if (app == null || callbacksRegistered) return;
        callbacksRegistered = true;
        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override public void onActivityCreated(Activity activity, Bundle savedInstanceState) {}

            @Override
            public void onActivityStarted(Activity activity) {
                if (activity != null) STARTED_ACTIVITIES.add(activity);
            }

            @Override
            public void onActivityResumed(Activity activity) {
                if (activity == null) return;
                final Activity owner = authActivityRef != null ? authActivityRef.get() : null;
                if (waitingForCredentialActivity && credentialActivityPaused && owner == activity) {
                    final Runnable failCb = pendingCredentialFailCallback;
                    clearPendingAuthState();
                    if (!activity.isFinishing() && !activity.isDestroyed() && failCb != null) {
                        failCb.run();
                    }
                }
            }

            @Override
            public void onActivityPaused(Activity activity) {
                if (activity == null) return;
                final Activity owner = authActivityRef != null ? authActivityRef.get() : null;
                if (waitingForCredentialActivity && owner == activity) {
                    credentialActivityPaused = true;
                }
            }

            @Override
            public void onActivityStopped(Activity activity) {
                if (activity != null) STARTED_ACTIVITIES.remove(activity);
                if (STARTED_ACTIVITIES.isEmpty() && activity != null && !activity.isChangingConfigurations()) {
                    lockIfBackgrounded(activity.getApplicationContext(), false);
                }
            }

            @Override public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}

            @Override
            public void onActivityDestroyed(Activity activity) {
                if (activity != null) STARTED_ACTIVITIES.remove(activity);
                cancelPendingAuthIfOwnedBy(activity);
            }
        });
    }

    private static void clearPendingAuthState() {
        final CancellationSignal signal = activeSignal;
        activeSignal = null;
        authActivityRef = null;
        authInProgress = false;
        waitingForCredentialActivity = false;
        credentialActivityPaused = false;
        pendingCredentialFailCallback = null;
        if (signal != null) {
            try {
                if (!signal.isCanceled()) signal.cancel();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private static void cancelPendingAuthIfOwnedBy(Activity activity) {
        if (activity == null) return;
        final Activity owner = authActivityRef != null ? authActivityRef.get() : null;
        if (owner == activity) {
            clearPendingAuthState();
        }
    }

    static boolean isDeviceSecure(Context ctx) {
        final KeyguardManager km = ctx.getSystemService(KeyguardManager.class);
        return km != null && km.isDeviceSecure();
    }

    static boolean isLocked(Context ctx) {
        if (!BrowserSettings.isLockIncognitoEnabled(ctx)) {
            return false;
        }
        if (!isDeviceSecure(ctx)) {
            // Device screen lock was removed externally; do not trap user out of tabs.
            return false;
        }
        return !unlockedThisSession;
    }

    static boolean isAuthInProgress() {
        if (authInProgress) {
            final Activity owner = authActivityRef != null ? authActivityRef.get() : null;
            if (owner == null || owner.isFinishing() || owner.isDestroyed()) {
                clearPendingAuthState();
            }
        }
        return authInProgress;
    }

    static void unlockForSession() {
        clearPendingAuthState();
        unlockedThisSession = true;
    }

    static void lockIfBackgrounded(Context ctx, boolean anyForegroundWindow) {
        if (anyForegroundWindow || !STARTED_ACTIVITIES.isEmpty()) return;
        if (isAuthInProgress()) {
            if (waitingForCredentialActivity) return;
            clearPendingAuthState();
        }
        if (BrowserSettings.isLockIncognitoEnabled(ctx)) {
            unlockedThisSession = false;
            MediaPlaybackController.get().stallPrivateMedia();
            FilePicker.clearPrivateUploads(ctx);
            PdfSupport.clearPrivatePdfs(ctx);
        }
    }

    static boolean handleActivityResult(int requestCode, int resultCode) {
        if (requestCode != REQ_INCOGNITO_UNLOCK) return false;
        final Activity owner = authActivityRef != null ? authActivityRef.get() : null;
        final Runnable failCb = pendingCredentialFailCallback;
        clearPendingAuthState();
        if (resultCode == Activity.RESULT_OK) {
            unlockedThisSession = true;
        } else if (failCb != null && owner != null && !owner.isFinishing() && !owner.isDestroyed()) {
            failCb.run();
        }
        return true;
    }

    static void requestUnlock(Activity activity, Runnable onSuccess, Runnable onCancelOrFail) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        if (!isLocked(activity)) {
            clearPendingAuthState();
            if (onSuccess != null) onSuccess.run();
            return;
        }
        if (isAuthInProgress()) return;
        authInProgress = true;
        authActivityRef = new WeakReference<>(activity);
        activeSignal = null;

        final Handler mainHandler = new Handler(Looper.getMainLooper());
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                final BiometricManager bm = activity.getSystemService(BiometricManager.class);
                final int canAuth = bm != null
                        ? bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK
                                | BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                        : BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE;
                if (canAuth == BiometricManager.BIOMETRIC_SUCCESS) {
                    showBiometricPrompt(activity, true, onSuccess, onCancelOrFail, mainHandler);
                    return;
                }
            } catch (Exception ignored) {
            }
        } else if (Build.VERSION.SDK_INT == 29) {
            try {
                showBiometricPrompt(activity, false, onSuccess, onCancelOrFail, mainHandler);
                return;
            } catch (Exception ignored) {
            }
        }

        launchConfirmCredentialIntent(activity, onCancelOrFail);
    }

    @androidx.annotation.RequiresApi(28)
    @SuppressWarnings("deprecation")
    private static void showBiometricPrompt(
            Activity activity,
            boolean api30Plus,
            Runnable onSuccess,
            Runnable onCancelOrFail,
            Handler mainHandler) {
        final BiometricPrompt.Builder builder = new BiometricPrompt.Builder(activity)
                .setTitle(activity.getString(R.string.incognito_lock_prompt_title))
                .setSubtitle(activity.getString(R.string.incognito_lock_prompt_subtitle));
        if (api30Plus && Build.VERSION.SDK_INT >= 30) {
            builder.setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_WEAK
                            | BiometricManager.Authenticators.DEVICE_CREDENTIAL);
        } else if (Build.VERSION.SDK_INT >= 29) {
            builder.setDeviceCredentialAllowed(true);
        }

        final CancellationSignal signal = new CancellationSignal();
        activeSignal = signal;
        builder.build().authenticate(signal, activity.getMainExecutor(),
                new BiometricPrompt.AuthenticationCallback() {
                    @Override
                    public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                        mainHandler.post(() -> {
                            if (activeSignal != signal) {
                                return;
                            }
                            if (activity.isFinishing() || activity.isDestroyed()) {
                                clearPendingAuthState();
                                return;
                            }
                            unlockForSession();
                            if (onSuccess != null) onSuccess.run();
                        });
                    }

                    @Override
                    public void onAuthenticationError(int errorCode, CharSequence errString) {
                        mainHandler.post(() -> {
                            if (activeSignal == signal) {
                                clearPendingAuthState();
                            }
                            if (!activity.isFinishing() && !activity.isDestroyed()
                                    && onCancelOrFail != null) {
                                onCancelOrFail.run();
                            }
                        });
                    }

                    @Override
                    public void onAuthenticationFailed() {
                        // Prompt remains visible for retry.
                    }
                });
    }

    @SuppressWarnings("deprecation")
    private static void launchConfirmCredentialIntent(Activity activity, Runnable onFail) {
        final KeyguardManager km = activity.getSystemService(KeyguardManager.class);
        if (km == null) {
            clearPendingAuthState();
            if (onFail != null) onFail.run();
            return;
        }
        final Intent intent = km.createConfirmDeviceCredentialIntent(
                activity.getString(R.string.incognito_lock_prompt_title),
                activity.getString(R.string.incognito_lock_prompt_subtitle));
        if (intent == null) {
            clearPendingAuthState();
            if (onFail != null) onFail.run();
            return;
        }
        waitingForCredentialActivity = true;
        credentialActivityPaused = false;
        pendingCredentialFailCallback = onFail;
        try {
            activity.startActivityForResult(intent, REQ_INCOGNITO_UNLOCK);
        } catch (Exception e) {
            clearPendingAuthState();
            if (onFail != null) onFail.run();
        }
    }
}
