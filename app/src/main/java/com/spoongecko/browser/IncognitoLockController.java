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
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.KeyProperties;

import java.lang.ref.WeakReference;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

/**
 * Coordinates optional session-level Incognito Lock (using system biometrics or
 * device screen lock credentials) across backgrounding and activity resume.
 */
final class IncognitoLockController {

    static final int REQ_INCOGNITO_UNLOCK = 4701;
    private static final String LOCK_KEY_ALIAS = "spoongecko_incognito_lock_v1";
    private static final String KEYSTORE_PROVIDER = "AndroidKeyStore";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";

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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                final BiometricManager bm = activity.getSystemService(BiometricManager.class);
                final int canAuth = bm != null
                        ? bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG
                                | BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                        : BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE;
                if (canAuth == BiometricManager.BIOMETRIC_SUCCESS) {
                    final Cipher proofCipher = initIncognitoProofCipher();
                    if (proofCipher != null) {
                        showBiometricPrompt(activity, proofCipher, onSuccess, onCancelOrFail, mainHandler);
                        return;
                    }
                }
            } catch (Exception ignored) {
            }
        }

        launchConfirmCredentialIntent(activity, onCancelOrFail);
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private static Cipher initIncognitoProofCipher() throws GeneralSecurityException {
        try {
            return createEncryptProofCipher(getOrCreateIncognitoKey());
        } catch (KeyPermanentlyInvalidatedException e) {
            // Ephemeral lock-proof key protects no user data; regenerate safely after enrollment changes.
            final KeyStore ks = loadKeyStore();
            if (ks.containsAlias(LOCK_KEY_ALIAS)) {
                ks.deleteEntry(LOCK_KEY_ALIAS);
            }
            return createEncryptProofCipher(getOrCreateIncognitoKey());
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private static Cipher createEncryptProofCipher(SecretKey key) throws GeneralSecurityException {
        final Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.ENCRYPT_MODE, key);
        return cipher;
    }

    private static KeyStore loadKeyStore() throws GeneralSecurityException {
        try {
            final KeyStore ks = KeyStore.getInstance(KEYSTORE_PROVIDER);
            ks.load(null);
            return ks;
        } catch (java.io.IOException e) {
            throw new GeneralSecurityException("Failed to load AndroidKeyStore", e);
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private static SecretKey getOrCreateIncognitoKey() throws GeneralSecurityException {
        final KeyStore ks = loadKeyStore();
        final KeyStore.Entry entry = ks.getEntry(LOCK_KEY_ALIAS, null);
        if (entry instanceof KeyStore.SecretKeyEntry) {
            return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
        }
        final KeyGenerator gen = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER);
        final KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                LOCK_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(
                        0,
                        KeyProperties.AUTH_BIOMETRIC_STRONG | KeyProperties.AUTH_DEVICE_CREDENTIAL)
                .build();
        gen.init(spec);
        return gen.generateKey();
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private static void showBiometricPrompt(
            Activity activity,
            Cipher proofCipher,
            Runnable onSuccess,
            Runnable onCancelOrFail,
            Handler mainHandler) {
        final byte[] challenge = new byte[16];
        new SecureRandom().nextBytes(challenge);

        final BiometricPrompt.Builder builder = new BiometricPrompt.Builder(activity)
                .setTitle(activity.getString(R.string.incognito_lock_prompt_title))
                .setSubtitle(activity.getString(R.string.incognito_lock_prompt_subtitle))
                .setAllowedAuthenticators(
                        BiometricManager.Authenticators.BIOMETRIC_STRONG
                                | BiometricManager.Authenticators.DEVICE_CREDENTIAL);

        final CancellationSignal signal = new CancellationSignal();
        activeSignal = signal;
        final BiometricPrompt.CryptoObject cryptoObject = new BiometricPrompt.CryptoObject(proofCipher);
        builder.build().authenticate(cryptoObject, signal, activity.getMainExecutor(),
                new BiometricPrompt.AuthenticationCallback() {
                    @Override
                    public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                        final BiometricPrompt.CryptoObject resCrypto =
                                result != null ? result.getCryptoObject() : null;
                        final Cipher unlockedCipher =
                                resCrypto != null ? resCrypto.getCipher() : null;
                        boolean verified = false;
                        if (unlockedCipher != null) {
                            try {
                                final byte[] proof = unlockedCipher.doFinal(challenge);
                                verified = proof != null && proof.length > challenge.length;
                            } catch (GeneralSecurityException | IllegalStateException ignored) {
                                verified = false;
                            }
                        }
                        final boolean authVerified = verified;
                        mainHandler.post(() -> {
                            if (activeSignal != signal) {
                                return;
                            }
                            if (activity.isFinishing() || activity.isDestroyed()) {
                                clearPendingAuthState();
                                return;
                            }
                            if (!authVerified) {
                                clearPendingAuthState();
                                if (onCancelOrFail != null) onCancelOrFail.run();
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
