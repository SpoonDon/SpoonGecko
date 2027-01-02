package com.spoongecko.browser;

import android.app.KeyguardManager;
import android.content.Context;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.KeyProperties;
import android.security.keystore.UserNotAuthenticatedException;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.Arrays;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Hardware-backed Android Keystore AES-256-GCM encryption layer for the password vault.
 *
 * Security invariants:
 * - No plaintext passwords or encryption keys are ever written to disk outside AndroidKeyStore.
 * - Key requires user authentication (strong biometric or device credential) via a short
 *   hardware-enforced validity window; unauthenticated callers fail closed with AUTH_REQUIRED.
 * - Every password blob is authenticated with AAD binding (origin, httpRealm, username, version)
 *   so swapping or altering metadata/ciphertext rows in SQLite fails GCM tag verification.
 * - Devices without a screen lock fail closed (DEVICE_NOT_SECURE) instead of degrading encryption.
 */
final class PasswordVaultCrypto {

    static final String KEYSTORE_PROVIDER = "AndroidKeyStore";
    static final String KEY_ALIAS = "spoongecko_password_vault_v1";
    static final byte ENVELOPE_VERSION = 1;
    static final int GCM_TAG_BITS = 128;
    static final int MIN_IV_BYTES = 12;
    static final int MAX_IV_BYTES = 16;
    static final int AUTH_WINDOW_SECONDS = 30;
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";

    enum VaultStatus {
        OK,
        DEVICE_NOT_SECURE,
        AUTH_REQUIRED,
        KEY_INVALIDATED,
        TAMPERED,
        INVALID_INPUT,
        ERROR
    }

    static final class EncryptedPayload {
        final byte[] iv;
        final byte[] ciphertext;

        EncryptedPayload(byte[] iv, byte[] ciphertext) {
            this.iv = iv;
            this.ciphertext = ciphertext;
        }
    }

    static final class CryptoResult<T> {
        final VaultStatus status;
        final T value;

        private CryptoResult(VaultStatus status, T value) {
            this.status = status;
            this.value = value;
        }

        static <T> CryptoResult<T> ok(T value) {
            return new CryptoResult<>(VaultStatus.OK, value);
        }

        static <T> CryptoResult<T> fail(VaultStatus status) {
            return new CryptoResult<>(status == null ? VaultStatus.ERROR : status, null);
        }

        boolean isOk() {
            return status == VaultStatus.OK;
        }
    }

    /** Pluggable backend allowing unit tests to verify envelope & AAD logic without TEE hardware. */
    interface CipherBackend {
        boolean isDeviceSecure();
        EncryptedPayload encrypt(byte[] plaintext, byte[] aad) throws GeneralSecurityException;
        byte[] decrypt(byte[] iv, byte[] ciphertext, byte[] aad) throws GeneralSecurityException;
        void deleteKey() throws GeneralSecurityException;
    }

    private final CipherBackend backend;

    PasswordVaultCrypto(Context context) {
        this(new AndroidKeyStoreBackend(context.getApplicationContext()));
    }

    PasswordVaultCrypto(CipherBackend backend) {
        this.backend = backend;
    }

    boolean isDeviceSecure() {
        return backend.isDeviceSecure();
    }

    /** Builds the authenticated additional data binding a ciphertext blob to its owning row. */
    static byte[] buildAad(String origin, String httpRealm, String username) {
        final String safeOrigin = origin == null ? "" : origin;
        final String safeRealm = httpRealm == null ? "" : httpRealm;
        final String safeUser = username == null ? "" : username;
        return (safeOrigin + "\u0000" + safeRealm + "\u0000" + safeUser + "\u0000v" + ENVELOPE_VERSION)
                .getBytes(StandardCharsets.UTF_8);
    }

    /** Packs version + ivLength + iv + ciphertext(+tag) into a single DB BLOB envelope. */
    static byte[] packEnvelope(byte[] iv, byte[] ciphertext) {
        if (iv == null || iv.length < MIN_IV_BYTES || iv.length > MAX_IV_BYTES
                || ciphertext == null || ciphertext.length == 0) {
            throw new IllegalArgumentException("Invalid GCM payload");
        }
        final byte[] out = new byte[2 + iv.length + ciphertext.length];
        out[0] = ENVELOPE_VERSION;
        out[1] = (byte) iv.length;
        System.arraycopy(iv, 0, out, 2, iv.length);
        System.arraycopy(ciphertext, 0, out, 2 + iv.length, ciphertext.length);
        return out;
    }

    /** Unpacks and validates an envelope BLOB; returns null when malformed or wrong version. */
    static EncryptedPayload unpackEnvelope(byte[] envelope) {
        if (envelope == null || envelope.length < 2 + MIN_IV_BYTES + (GCM_TAG_BITS / 8)) {
            return null;
        }
        if (envelope[0] != ENVELOPE_VERSION) return null;
        final int ivLen = envelope[1] & 0xFF;
        if (ivLen < MIN_IV_BYTES || ivLen > MAX_IV_BYTES) return null;
        final int cipherLen = envelope.length - 2 - ivLen;
        if (cipherLen < (GCM_TAG_BITS / 8)) return null;
        final byte[] iv = Arrays.copyOfRange(envelope, 2, 2 + ivLen);
        final byte[] ciphertext = Arrays.copyOfRange(envelope, 2 + ivLen, envelope.length);
        return new EncryptedPayload(iv, ciphertext);
    }

    CryptoResult<byte[]> encryptPassword(String origin, String httpRealm, String username,
                                         char[] password) {
        if (!backend.isDeviceSecure()) {
            return CryptoResult.fail(VaultStatus.DEVICE_NOT_SECURE);
        }
        if (origin == null || origin.isEmpty() || password == null || password.length == 0) {
            return CryptoResult.fail(VaultStatus.INVALID_INPUT);
        }
        final byte[] plaintext = toUtf8Bytes(password);
        final byte[] aad = buildAad(origin, httpRealm, username);
        try {
            final EncryptedPayload payload = backend.encrypt(plaintext, aad);
            if (payload == null) return CryptoResult.fail(VaultStatus.ERROR);
            return CryptoResult.ok(packEnvelope(payload.iv, payload.ciphertext));
        } catch (UserNotAuthenticatedException e) {
            return CryptoResult.fail(VaultStatus.AUTH_REQUIRED);
        } catch (KeyPermanentlyInvalidatedException e) {
            return CryptoResult.fail(VaultStatus.KEY_INVALIDATED);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return CryptoResult.fail(VaultStatus.ERROR);
        } finally {
            wipe(plaintext);
            wipe(aad);
        }
    }

    CryptoResult<char[]> decryptPassword(String origin, String httpRealm, String username,
                                         byte[] envelope) {
        if (!backend.isDeviceSecure()) {
            return CryptoResult.fail(VaultStatus.DEVICE_NOT_SECURE);
        }
        if (origin == null || origin.isEmpty()) {
            return CryptoResult.fail(VaultStatus.INVALID_INPUT);
        }
        final EncryptedPayload payload = unpackEnvelope(envelope);
        if (payload == null) {
            return CryptoResult.fail(VaultStatus.TAMPERED);
        }
        final byte[] aad = buildAad(origin, httpRealm, username);
        byte[] plaintext = null;
        try {
            plaintext = backend.decrypt(payload.iv, payload.ciphertext, aad);
            if (plaintext == null) return CryptoResult.fail(VaultStatus.TAMPERED);
            return CryptoResult.ok(fromUtf8Bytes(plaintext));
        } catch (UserNotAuthenticatedException e) {
            return CryptoResult.fail(VaultStatus.AUTH_REQUIRED);
        } catch (KeyPermanentlyInvalidatedException e) {
            return CryptoResult.fail(VaultStatus.KEY_INVALIDATED);
        } catch (AEADBadTagException e) {
            return CryptoResult.fail(VaultStatus.TAMPERED);
        } catch (GeneralSecurityException e) {
            return CryptoResult.fail(VaultStatus.ERROR);
        } finally {
            wipe(plaintext);
            wipe(aad);
            wipe(payload.iv);
            wipe(payload.ciphertext);
        }
    }

    VaultStatus deleteKey() {
        try {
            backend.deleteKey();
            return VaultStatus.OK;
        } catch (GeneralSecurityException e) {
            return VaultStatus.ERROR;
        }
    }

    static void wipe(byte[] buf) {
        if (buf != null) Arrays.fill(buf, (byte) 0);
    }

    static void wipe(char[] buf) {
        if (buf != null) Arrays.fill(buf, '\0');
    }

    private static byte[] toUtf8Bytes(char[] chars) {
        final java.nio.ByteBuffer bb = StandardCharsets.UTF_8.encode(java.nio.CharBuffer.wrap(chars));
        final byte[] out = new byte[bb.remaining()];
        bb.get(out);
        if (bb.hasArray()) Arrays.fill(bb.array(), (byte) 0);
        return out;
    }

    private static char[] fromUtf8Bytes(byte[] bytes) {
        final java.nio.CharBuffer cb = StandardCharsets.UTF_8.decode(java.nio.ByteBuffer.wrap(bytes));
        final char[] out = new char[cb.remaining()];
        cb.get(out);
        if (cb.hasArray()) Arrays.fill(cb.array(), '\0');
        return out;
    }

    private static final class AndroidKeyStoreBackend implements CipherBackend {
        private final Context appContext;

        AndroidKeyStoreBackend(Context appContext) {
            this.appContext = appContext;
        }

        @Override
        public boolean isDeviceSecure() {
            if (appContext == null) return false;
            final KeyguardManager km = appContext.getSystemService(KeyguardManager.class);
            return km != null && km.isDeviceSecure();
        }

        @Override
        public EncryptedPayload encrypt(byte[] plaintext, byte[] aad) throws GeneralSecurityException {
            final SecretKey key = getOrCreateKey();
            final Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key);
            if (aad != null && aad.length > 0) {
                cipher.updateAAD(aad);
            }
            final byte[] ciphertext = cipher.doFinal(plaintext);
            return new EncryptedPayload(cipher.getIV(), ciphertext);
        }

        @Override
        public byte[] decrypt(byte[] iv, byte[] ciphertext, byte[] aad) throws GeneralSecurityException {
            final SecretKey key = getExistingKey();
            if (key == null) {
                throw new KeyPermanentlyInvalidatedException("Vault key missing");
            }
            final Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
            if (aad != null && aad.length > 0) {
                cipher.updateAAD(aad);
            }
            return cipher.doFinal(ciphertext);
        }

        @Override
        public void deleteKey() throws GeneralSecurityException {
            final KeyStore ks = loadKeyStore();
            if (ks.containsAlias(KEY_ALIAS)) {
                ks.deleteEntry(KEY_ALIAS);
            }
        }

        private KeyStore loadKeyStore() throws GeneralSecurityException {
            try {
                final KeyStore ks = KeyStore.getInstance(KEYSTORE_PROVIDER);
                ks.load(null);
                return ks;
            } catch (java.io.IOException e) {
                throw new GeneralSecurityException("Failed to load AndroidKeyStore", e);
            }
        }

        private SecretKey getExistingKey() throws GeneralSecurityException {
            final KeyStore ks = loadKeyStore();
            final KeyStore.Entry entry = ks.getEntry(KEY_ALIAS, null);
            if (entry instanceof KeyStore.SecretKeyEntry) {
                return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
            }
            return null;
        }

        @SuppressWarnings("deprecation")
        private SecretKey getOrCreateKey() throws GeneralSecurityException {
            final SecretKey existing = getExistingKey();
            if (existing != null) return existing;
            final KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER);
            final KeyGenParameterSpec.Builder spec = new KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .setUserAuthenticationRequired(true);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                spec.setUserAuthenticationParameters(
                        AUTH_WINDOW_SECONDS,
                        KeyProperties.AUTH_BIOMETRIC_STRONG | KeyProperties.AUTH_DEVICE_CREDENTIAL);
            } else {
                spec.setUserAuthenticationValidityDurationSeconds(AUTH_WINDOW_SECONDS);
            }
            gen.init(spec.build());
            return gen.generateKey();
        }
    }
}
