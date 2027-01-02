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

import javax.crypto.Cipher;

/**
 * Hardware-bound BiometricPrompt helper for the password vault.
 *
 * Every authentication binds directly to a {@link BiometricPrompt.CryptoObject} wrapping
 * the exact AndroidKeyStore AES-256-GCM {@link Cipher} used for the encrypt/decrypt
 * operation, and fails closed if {@link BiometricPrompt.AuthenticationResult#getCryptoObject()}
 * does not return a usable Cipher. Intentionally separate from {@link IncognitoLockController}.
 */
final class PasswordAuthHelper {

    interface CipherCallback {
        void onAuthenticated(Cipher authenticatedCipher);
    }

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
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.P;
    }

    /**
     * Authenticates using a {@link BiometricPrompt.CryptoObject} wrapping {@code cipher}
     * and delivers the hardware-unlocked {@link Cipher} from {@code result.getCryptoObject()}.
     * Fails closed on insecure devices, missing CryptoObject, or API &lt; 28.
     */
    static CancellationSignal authenticateWithCipher(
            Activity activity,
            Cipher cipher,
            CharSequence title,
            CharSequence subtitle,
            CipherCallback onSuccess,
            Runnable onFailure) {
        if (activity == null || cipher == null || onSuccess == null
                || activity.isFinishing() || activity.isDestroyed()
                || !isDeviceSecure(activity)
                || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            if (onFailure != null) onFailure.run();
            return null;
        }

        final Handler mainHandler = new Handler(Looper.getMainLooper());
        final BiometricPrompt.Builder builder = new BiometricPrompt.Builder(activity)
                .setTitle(title)
                .setSubtitle(subtitle);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_STRONG
                            | BiometricManager.Authenticators.DEVICE_CREDENTIAL);
        } else {
            // API 28-29 CryptoObject prompts require BIOMETRIC_STRONG and a negative button
            // (cannot combine setDeviceCredentialAllowed with CryptoObject).
            builder.setNegativeButton(
                    activity.getString(R.string.action_cancel),
                    activity.getMainExecutor(),
                    (dialog, which) -> mainHandler.post(() -> {
                        if (onFailure != null) onFailure.run();
                    }));
        }

        final CancellationSignal signal = new CancellationSignal();
        try {
            final BiometricPrompt.CryptoObject cryptoObject = new BiometricPrompt.CryptoObject(cipher);
            builder.build().authenticate(cryptoObject, signal, activity.getMainExecutor(),
                    new BiometricPrompt.AuthenticationCallback() {
                        @Override
                        public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                            final BiometricPrompt.CryptoObject resCrypto =
                                    result != null ? result.getCryptoObject() : null;
                            final Cipher unlockedCipher =
                                    resCrypto != null ? resCrypto.getCipher() : null;
                            mainHandler.post(() -> {
                                if (activity.isFinishing() || activity.isDestroyed()) {
                                    return;
                                }
                                if (unlockedCipher == null) {
                                    if (onFailure != null) onFailure.run();
                                    return;
                                }
                                onSuccess.onAuthenticated(unlockedCipher);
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

    /**
     * Authenticates vault-management access using a {@link BiometricPrompt.CryptoObject} bound
     * to the ephemeral gate AES-256-GCM key and executes {@code doFinal} on the returned Cipher
     * before invoking {@code onSuccess}.
     */
    static CancellationSignal authenticateGate(
            Activity activity,
            PasswordVaultCrypto crypto,
            CharSequence title,
            CharSequence subtitle,
            Runnable onSuccess,
            Runnable onFailure) {
        if (activity == null || crypto == null || onSuccess == null
                || activity.isFinishing() || activity.isDestroyed()
                || !isDeviceSecure(activity)
                || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            if (onFailure != null) onFailure.run();
            return null;
        }
        final PasswordVaultCrypto.CryptoResult<Cipher> cipherRes = crypto.initGateCipher();
        if (!cipherRes.isOk() || cipherRes.value == null) {
            if (onFailure != null) onFailure.run();
            return null;
        }
        return authenticateWithCipher(
                activity,
                cipherRes.value,
                title,
                subtitle,
                unlockedCipher -> {
                    if (crypto.verifyGateCipher(unlockedCipher)) {
                        onSuccess.run();
                    } else if (onFailure != null) {
                        onFailure.run();
                    }
                },
                onFailure);
    }
}

