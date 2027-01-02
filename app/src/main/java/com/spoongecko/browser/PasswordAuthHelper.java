package com.spoongecko.browser;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;

/**
 * Dedicated biometric / device-credential prompt helper for the password vault.
 *
 * Intentionally separate from {@link IncognitoLockController} so unlocking
 * private tabs never grants access to saved passwords, and relies on the
 * hardware AndroidKeyStore auth window rather than an in-memory unlocked flag.
 */
final class PasswordAuthHelper {

    private PasswordAuthHelper() {}

    static boolean isDeviceSecure(Context context) {
        if (context == null) return false;
        final KeyguardManager km = context.getSystemService(KeyguardManager.class);
        return km != null && km.isDeviceSecure();
    }

    static boolean canAuthenticateStrong(Context context) {
        if (context == null || !isDeviceSecure(context)) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            final BiometricManager bm = context.getSystemService(BiometricManager.class);
            if (bm == null) return false;
            return bm.canAuthenticate(
                    BiometricManager.Authenticators.BIOMETRIC_STRONG
                            | BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                    == BiometricManager.BIOMETRIC_SUCCESS;
        }
        return true;
    }

    /**
     * Prompts the user for strong biometric or device PIN/pattern/password to open
     * the hardware Keystore authentication window. Calls {@code onFailure} immediately
     * when the device has no screen lock configured.
     */
    static CancellationSignal authenticate(
            Activity activity,
            CharSequence title,
            CharSequence subtitle,
            Runnable onSuccess,
            Runnable onFailure) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()
                || !isDeviceSecure(activity)) {
            if (onFailure != null) onFailure.run();
            return null;
        }
        final Handler mainHandler = new Handler(Looper.getMainLooper());
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            if (onFailure != null) onFailure.run();
            return null;
        }
        final BiometricPrompt.Builder builder = new BiometricPrompt.Builder(activity)
                .setTitle(title)
                .setSubtitle(subtitle);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_STRONG
                            | BiometricManager.Authenticators.DEVICE_CREDENTIAL);
        } else {
            applyLegacyDeviceCredential(builder);
        }
        final CancellationSignal signal = new CancellationSignal();
        try {
            builder.build().authenticate(signal, activity.getMainExecutor(),
                    new BiometricPrompt.AuthenticationCallback() {
                        @Override
                        public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                            mainHandler.post(() -> {
                                if (!activity.isFinishing() && !activity.isDestroyed() && onSuccess != null) {
                                    onSuccess.run();
                                }
                            });
                        }

                        @Override
                        public void onAuthenticationError(int errorCode, CharSequence errString) {
                            mainHandler.post(() -> {
                                if (onFailure != null) onFailure.run();
                            });
                        }
                    });
            return signal;
        } catch (RuntimeException e) {
            if (onFailure != null) onFailure.run();
            return null;
        }
    }

    @SuppressWarnings("deprecation")
    private static void applyLegacyDeviceCredential(BiometricPrompt.Builder builder) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setDeviceCredentialAllowed(true);
        }
    }
}
