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
import java.security.InvalidKeyException;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.UnrecoverableKeyException;
import java.security.spec.MGF1ParameterSpec;
import java.util.Arrays;

import javax.crypto.BadPaddingException;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;

/**
 * Hardware-backed Android Keystore encryption layer for the password vault.
 *
 * Uses v3 hybrid encryption so saved logins survive screen-lock method changes or disabling
 * and re-enabling the lock screen, while STILL failing closed whenever no screen lock is set
 * and STILL gating all viewing, autofilling, and managing behind a hardware-backed
 * {@link android.hardware.biometrics.BiometricPrompt.CryptoObject} check:
 * - Vault data key (v3): RSA-2048 OAEP keypair in AndroidKeyStore created without
 *   {@code setUserAuthenticationRequired(true)}, because Android permanently destroys
 *   auth-bound keys whenever the device lock screen is disabled. Its private key never
 *   leaves AndroidKeyStore.
 * - Gate key: AES-256-GCM auth-bound key (timeout = 0, {@code setInvalidatedByBiometricEnrollment(false)})
 *   used with BiometricPrompt.CryptoObject to cryptographically verify screen unlock on
 *   every vault open, reveal, copy, edit, and autofill. Because it holds no user data, it
 *   regenerates cleanly whenever the lock screen is changed or re-enabled.
 * - Legacy (v1, v2): read-only decryption support for entries saved before v3.
 */
final class PasswordVaultCrypto {

    static final String KEYSTORE_PROVIDER = "AndroidKeyStore";
    static final String KEY_ALIAS_V1 = "spoongecko_password_vault_v1";
    static final String KEY_ALIAS_V2 = "spoongecko_password_vault_v2";
    static final String KEY_ALIAS_V3 = "spoongecko_password_vault_v3";
    static final String GATE_KEY_ALIAS = "spoongecko_vault_gate_v1";

    static final byte ENVELOPE_VERSION_V1 = 1;
    static final byte ENVELOPE_VERSION_V2 = 2;
    static final byte ENVELOPE_VERSION_V3 = 3;

    static final int DEK_BYTES = 32;
    static final int GCM_TAG_BITS = 128;
    static final int GCM_IV_BYTES = 12;
    static final int MIN_IV_BYTES = 12;
    static final int MAX_IV_BYTES = 16;
    private static final int MAX_WRAPPED_DEK_BYTES = 1024;
    private static final String AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding";
    private static final String RSA_OAEP_TRANSFORMATION = "RSA/ECB/OAEPWithSHA-256AndMGF1Padding";
    // MGF1-SHA1 with SHA-256 main digest matches Android Keymaster across API 26-37 and SunJCE.
    static final OAEPParameterSpec OAEP_SPEC = new OAEPParameterSpec(
            "SHA-256", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT);

    enum VaultStatus {
        OK,
        DEVICE_NOT_SECURE,
        AUTH_REQUIRED,
        KEY_INVALIDATED,
        TAMPERED,
        INVALID_INPUT,
        DUPLICATE,
        BLOCKED_BY_EXCEPTION,
        NOT_FOUND,
        ERROR
    }

    static final class EnvelopeParts {
        final byte version;
        final byte[] wrappedDek; // null for v1
        final byte[] iv;
        final byte[] ciphertext;

        EnvelopeParts(byte version, byte[] wrappedDek, byte[] iv, byte[] ciphertext) {
            this.version = version;
            this.wrappedDek = wrappedDek;
            this.iv = iv;
            this.ciphertext = ciphertext;
        }

        void wipe() {
            PasswordVaultCrypto.wipe(wrappedDek);
            PasswordVaultCrypto.wipe(iv);
            PasswordVaultCrypto.wipe(ciphertext);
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
        /** Wraps a random per-entry DEK with the v3 public key (no user auth required). */
        byte[] wrapDek(byte[] dekBytes) throws GeneralSecurityException;
        /** Initializes a DECRYPT cipher for v1, v2, or v3 envelopes. */
        Cipher initDecryptCipher(byte envelopeVersion, byte[] iv) throws GeneralSecurityException;
        /** Initializes an auth-bound AES-GCM ENCRYPT cipher for the vault unlock gate. */
        Cipher initGateCipher() throws GeneralSecurityException;
        /** Deletes v1, v2, v3, and gate keys from the keystore. */
        void deleteKey() throws GeneralSecurityException;
    }

    private final CipherBackend backend;
    private final SecureRandom secureRandom = new SecureRandom();

    PasswordVaultCrypto(Context context) {
        this(new AndroidKeyStoreBackend(context.getApplicationContext()));
    }

    PasswordVaultCrypto(CipherBackend backend) {
        this.backend = backend;
    }

    boolean isDeviceSecure() {
        return backend.isDeviceSecure();
    }

    /**
     * True for legacy v1/v2 envelopes whose Keystore keys were directly auth-bound and therefore
     * must be passed straight into BiometricPrompt.CryptoObject. False for v3 envelopes, which
     * authenticate via the ephemeral regenerable gate key first.
     */
    static boolean requiresLegacyDirectCipher(byte[] envelope) {
        if (envelope == null || envelope.length == 0) return false;
        return envelope[0] == ENVELOPE_VERSION_V1 || envelope[0] == ENVELOPE_VERSION_V2;
    }

    /** Builds the authenticated additional data binding a ciphertext blob to its owning row. */
    static byte[] buildAad(String origin, String httpRealm, String username, byte version) {
        final String safeOrigin = origin == null ? "" : origin;
        final String safeRealm = httpRealm == null ? "" : httpRealm;
        final String safeUser = username == null ? "" : username;
        return (safeOrigin + "\u0000" + safeRealm + "\u0000" + safeUser + "\u0000v" + version)
                .getBytes(StandardCharsets.UTF_8);
    }

    /** Packs a hybrid envelope (v2 or v3): [ver][dekLenHi][dekLenLo][wrappedDek][ivLen][iv][ciphertext]. */
    static byte[] packHybridEnvelope(byte version, byte[] wrappedDek, byte[] iv, byte[] ciphertext) {
        if ((version != ENVELOPE_VERSION_V2 && version != ENVELOPE_VERSION_V3)
                || wrappedDek == null || wrappedDek.length == 0 || wrappedDek.length > MAX_WRAPPED_DEK_BYTES
                || iv == null || iv.length < MIN_IV_BYTES || iv.length > MAX_IV_BYTES
                || ciphertext == null || ciphertext.length < (GCM_TAG_BITS / 8)) {
            throw new IllegalArgumentException("Invalid hybrid envelope payload");
        }
        final int total = 1 + 2 + wrappedDek.length + 1 + iv.length + ciphertext.length;
        final byte[] out = new byte[total];
        int p = 0;
        out[p++] = version;
        out[p++] = (byte) ((wrappedDek.length >>> 8) & 0xFF);
        out[p++] = (byte) (wrappedDek.length & 0xFF);
        System.arraycopy(wrappedDek, 0, out, p, wrappedDek.length);
        p += wrappedDek.length;
        out[p++] = (byte) iv.length;
        System.arraycopy(iv, 0, out, p, iv.length);
        p += iv.length;
        System.arraycopy(ciphertext, 0, out, p, ciphertext.length);
        return out;
    }

    /** Packs a legacy v1 envelope (used by tests to verify backward-compatible decryption). */
    static byte[] packV1Envelope(byte[] iv, byte[] ciphertext) {
        if (iv == null || iv.length < MIN_IV_BYTES || iv.length > MAX_IV_BYTES
                || ciphertext == null || ciphertext.length == 0) {
            throw new IllegalArgumentException("Invalid v1 GCM payload");
        }
        final byte[] out = new byte[2 + iv.length + ciphertext.length];
        out[0] = ENVELOPE_VERSION_V1;
        out[1] = (byte) iv.length;
        System.arraycopy(iv, 0, out, 2, iv.length);
        System.arraycopy(ciphertext, 0, out, 2 + iv.length, ciphertext.length);
        return out;
    }

    /** Unpacks and validates a v1, v2, or v3 envelope BLOB; returns null when malformed. */
    static EnvelopeParts unpackEnvelope(byte[] envelope) {
        if (envelope == null || envelope.length < 2) return null;
        final byte version = envelope[0];
        if (version == ENVELOPE_VERSION_V1) {
            if (envelope.length < 2 + MIN_IV_BYTES + (GCM_TAG_BITS / 8)) return null;
            final int ivLen = envelope[1] & 0xFF;
            if (ivLen < MIN_IV_BYTES || ivLen > MAX_IV_BYTES) return null;
            final int cipherLen = envelope.length - 2 - ivLen;
            if (cipherLen < (GCM_TAG_BITS / 8)) return null;
            final byte[] iv = Arrays.copyOfRange(envelope, 2, 2 + ivLen);
            final byte[] ciphertext = Arrays.copyOfRange(envelope, 2 + ivLen, envelope.length);
            return new EnvelopeParts(ENVELOPE_VERSION_V1, null, iv, ciphertext);
        }
        if (version == ENVELOPE_VERSION_V2 || version == ENVELOPE_VERSION_V3) {
            if (envelope.length < 4 + MIN_IV_BYTES + (GCM_TAG_BITS / 8)) return null;
            final int wrappedLen = ((envelope[1] & 0xFF) << 8) | (envelope[2] & 0xFF);
            if (wrappedLen <= 0 || wrappedLen > MAX_WRAPPED_DEK_BYTES) return null;
            final int ivLenIdx = 3 + wrappedLen;
            if (ivLenIdx >= envelope.length) return null;
            final int ivLen = envelope[ivLenIdx] & 0xFF;
            if (ivLen < MIN_IV_BYTES || ivLen > MAX_IV_BYTES) return null;
            final int ivStart = ivLenIdx + 1;
            final int cipherStart = ivStart + ivLen;
            if (cipherStart >= envelope.length) return null;
            final int cipherLen = envelope.length - cipherStart;
            if (cipherLen < (GCM_TAG_BITS / 8)) return null;
            final byte[] wrappedDek = Arrays.copyOfRange(envelope, 3, ivLenIdx);
            final byte[] iv = Arrays.copyOfRange(envelope, ivStart, cipherStart);
            final byte[] ciphertext = Arrays.copyOfRange(envelope, cipherStart, envelope.length);
            return new EnvelopeParts(version, wrappedDek, iv, ciphertext);
        }
        return null;
    }

    /**
     * Encrypts a password without requiring screen unlock using v3 hybrid encryption:
     * random per-entry AES-256-GCM DEK wrapped by the AndroidKeyStore RSA-2048 public key
     * (survives lock-screen changes and disable/re-enable while still requiring screen lock
     * presence via {@link #isDeviceSecure()}).
     */
    CryptoResult<byte[]> encryptPassword(String origin, String httpRealm, String username,
                                         char[] password) {
        if (!backend.isDeviceSecure()) {
            return CryptoResult.fail(VaultStatus.DEVICE_NOT_SECURE);
        }
        if (origin == null || origin.isEmpty() || password == null || password.length == 0) {
            return CryptoResult.fail(VaultStatus.INVALID_INPUT);
        }
        final byte[] plaintext = toUtf8Bytes(password);
        final byte[] aad = buildAad(origin, httpRealm, username, ENVELOPE_VERSION_V3);
        final byte[] dek = new byte[DEK_BYTES];
        final byte[] iv = new byte[GCM_IV_BYTES];
        byte[] wrappedDek = null;
        byte[] ciphertext = null;
        try {
            secureRandom.nextBytes(dek);
            secureRandom.nextBytes(iv);
            final SecretKey dekKey = new SecretKeySpec(dek, "AES");
            final Cipher aes = Cipher.getInstance(AES_GCM_TRANSFORMATION);
            aes.init(Cipher.ENCRYPT_MODE, dekKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
            aes.updateAAD(aad);
            ciphertext = aes.doFinal(plaintext);

            wrappedDek = backend.wrapDek(dek);
            if (wrappedDek == null || wrappedDek.length == 0) {
                return CryptoResult.fail(VaultStatus.ERROR);
            }
            return CryptoResult.ok(packHybridEnvelope(ENVELOPE_VERSION_V3, wrappedDek, iv, ciphertext));
        } catch (KeyPermanentlyInvalidatedException e) {
            return CryptoResult.fail(VaultStatus.KEY_INVALIDATED);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return CryptoResult.fail(VaultStatus.ERROR);
        } finally {
            wipe(dek);
            wipe(iv);
            wipe(plaintext);
            wipe(aad);
            wipe(wrappedDek);
            wipe(ciphertext);
        }
    }

    /** Initializes a DECRYPT cipher for the given v1, v2, or v3 envelope. */
    CryptoResult<Cipher> initDecryptCipher(byte[] envelope) {
        if (!backend.isDeviceSecure()) {
            return CryptoResult.fail(VaultStatus.DEVICE_NOT_SECURE);
        }
        final EnvelopeParts parts = unpackEnvelope(envelope);
        if (parts == null) {
            return CryptoResult.fail(VaultStatus.TAMPERED);
        }
        try {
            final Cipher cipher = backend.initDecryptCipher(parts.version, parts.iv);
            if (cipher == null) return CryptoResult.fail(VaultStatus.ERROR);
            return CryptoResult.ok(cipher);
        } catch (UserNotAuthenticatedException e) {
            return CryptoResult.fail(VaultStatus.AUTH_REQUIRED);
        } catch (KeyPermanentlyInvalidatedException e) {
            return CryptoResult.fail(VaultStatus.KEY_INVALIDATED);
        } catch (GeneralSecurityException e) {
            return CryptoResult.fail(VaultStatus.ERROR);
        } finally {
            parts.wipe();
        }
    }

    /** Decrypts a v1, v2, or v3 password envelope using an initialized decrypt Cipher. */
    CryptoResult<char[]> decryptWithCipher(Cipher decryptCipher,
                                           String origin, String httpRealm, String username,
                                           byte[] envelope) {
        if (!backend.isDeviceSecure()) {
            return CryptoResult.fail(VaultStatus.DEVICE_NOT_SECURE);
        }
        if (decryptCipher == null || origin == null || origin.isEmpty()) {
            return CryptoResult.fail(VaultStatus.INVALID_INPUT);
        }
        final EnvelopeParts parts = unpackEnvelope(envelope);
        if (parts == null) {
            return CryptoResult.fail(VaultStatus.TAMPERED);
        }
        final byte[] aad = buildAad(origin, httpRealm, username, parts.version);
        byte[] dek = null;
        byte[] plaintext = null;
        try {
            if (parts.version == ENVELOPE_VERSION_V2 || parts.version == ENVELOPE_VERSION_V3) {
                dek = decryptCipher.doFinal(parts.wrappedDek);
                if (dek == null || dek.length != DEK_BYTES) {
                    return CryptoResult.fail(VaultStatus.TAMPERED);
                }
                final Cipher aes = Cipher.getInstance(AES_GCM_TRANSFORMATION);
                aes.init(Cipher.DECRYPT_MODE, new SecretKeySpec(dek, "AES"),
                        new GCMParameterSpec(GCM_TAG_BITS, parts.iv));
                aes.updateAAD(aad);
                plaintext = aes.doFinal(parts.ciphertext);
            } else {
                decryptCipher.updateAAD(aad);
                plaintext = decryptCipher.doFinal(parts.ciphertext);
            }
            if (plaintext == null) return CryptoResult.fail(VaultStatus.TAMPERED);
            return CryptoResult.ok(fromUtf8Bytes(plaintext));
        } catch (BadPaddingException e) {
            return CryptoResult.fail(VaultStatus.TAMPERED);
        } catch (GeneralSecurityException | IllegalStateException e) {
            if (isCause(e, UserNotAuthenticatedException.class)) {
                return CryptoResult.fail(VaultStatus.AUTH_REQUIRED);
            }
            if (isCause(e, KeyPermanentlyInvalidatedException.class)) {
                return CryptoResult.fail(VaultStatus.KEY_INVALIDATED);
            }
            return CryptoResult.fail(VaultStatus.ERROR);
        } finally {
            wipe(dek);
            wipe(plaintext);
            wipe(aad);
            parts.wipe();
        }
    }

    /** Initializes an auth-bound AES-256-GCM cipher to gate vault access and v3 decryption. */
    CryptoResult<Cipher> initGateCipher() {
        if (!backend.isDeviceSecure()) {
            return CryptoResult.fail(VaultStatus.DEVICE_NOT_SECURE);
        }
        try {
            final Cipher cipher = backend.initGateCipher();
            if (cipher == null) return CryptoResult.fail(VaultStatus.ERROR);
            return CryptoResult.ok(cipher);
        } catch (UserNotAuthenticatedException e) {
            return CryptoResult.fail(VaultStatus.AUTH_REQUIRED);
        } catch (KeyPermanentlyInvalidatedException e) {
            return CryptoResult.fail(VaultStatus.KEY_INVALIDATED);
        } catch (GeneralSecurityException e) {
            return CryptoResult.fail(VaultStatus.ERROR);
        }
    }

    /** Executes a real cryptographic operation on the unlocked gate Cipher from BiometricPrompt. */
    boolean verifyGateCipher(Cipher authenticatedCipher) {
        if (authenticatedCipher == null || !backend.isDeviceSecure()) return false;
        final byte[] challenge = new byte[16];
        byte[] proof = null;
        try {
            secureRandom.nextBytes(challenge);
            proof = authenticatedCipher.doFinal(challenge);
            return proof != null && proof.length > challenge.length;
        } catch (GeneralSecurityException | IllegalStateException e) {
            return false;
        } finally {
            wipe(challenge);
            wipe(proof);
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

    private static boolean isCause(Throwable err, Class<? extends Throwable> type) {
        Throwable cur = err;
        for (int i = 0; cur != null && i < 6; i++) {
            if (type.isInstance(cur)) return true;
            cur = cur.getCause();
        }
        return false;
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
        public byte[] wrapDek(byte[] dekBytes) throws GeneralSecurityException {
            final PublicKey publicKey = getOrCreateV3PublicKey();
            final Cipher rsa = Cipher.getInstance(RSA_OAEP_TRANSFORMATION);
            rsa.init(Cipher.ENCRYPT_MODE, publicKey, OAEP_SPEC);
            return rsa.doFinal(dekBytes);
        }

        @Override
        public Cipher initDecryptCipher(byte envelopeVersion, byte[] iv)
                throws GeneralSecurityException {
            if (envelopeVersion == ENVELOPE_VERSION_V1) {
                final SecretKey legacyKey = getExistingSecretKey(KEY_ALIAS_V1);
                if (legacyKey == null) {
                    throw new KeyPermanentlyInvalidatedException("Legacy v1 vault key missing");
                }
                final Cipher aes = Cipher.getInstance(AES_GCM_TRANSFORMATION);
                aes.init(Cipher.DECRYPT_MODE, legacyKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
                return aes;
            }
            if (envelopeVersion == ENVELOPE_VERSION_V2) {
                final PrivateKey privateKey = getExistingPrivateKey(KEY_ALIAS_V2);
                if (privateKey == null) {
                    throw new KeyPermanentlyInvalidatedException("Legacy v2 vault key missing");
                }
                final Cipher rsa = Cipher.getInstance(RSA_OAEP_TRANSFORMATION);
                rsa.init(Cipher.DECRYPT_MODE, privateKey, OAEP_SPEC);
                return rsa;
            }
            if (envelopeVersion == ENVELOPE_VERSION_V3) {
                final PrivateKey privateKey = getExistingPrivateKey(KEY_ALIAS_V3);
                if (privateKey == null) {
                    throw new KeyPermanentlyInvalidatedException("Vault v3 private key missing");
                }
                final Cipher rsa = Cipher.getInstance(RSA_OAEP_TRANSFORMATION);
                rsa.init(Cipher.DECRYPT_MODE, privateKey, OAEP_SPEC);
                return rsa;
            }
            throw new GeneralSecurityException("Unsupported envelope version: " + envelopeVersion);
        }

        @Override
        public Cipher initGateCipher() throws GeneralSecurityException {
            try {
                final Cipher cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
                cipher.init(Cipher.ENCRYPT_MODE, getOrCreateGateKey());
                return cipher;
            } catch (UnrecoverableKeyException | InvalidKeyException e) {
                // Gate key holds no user data; regenerate cleanly after any lock-screen or biometric change.
                deleteAlias(GATE_KEY_ALIAS);
                final Cipher fresh = Cipher.getInstance(AES_GCM_TRANSFORMATION);
                fresh.init(Cipher.ENCRYPT_MODE, getOrCreateGateKey());
                return fresh;
            }
        }

        @Override
        public void deleteKey() throws GeneralSecurityException {
            deleteAlias(KEY_ALIAS_V3);
            deleteAlias(KEY_ALIAS_V2);
            deleteAlias(KEY_ALIAS_V1);
            deleteAlias(GATE_KEY_ALIAS);
        }

        private void deleteAlias(String alias) throws GeneralSecurityException {
            final KeyStore ks = loadKeyStore();
            if (ks.containsAlias(alias)) {
                ks.deleteEntry(alias);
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

        private SecretKey getExistingSecretKey(String alias) throws GeneralSecurityException {
            final KeyStore ks = loadKeyStore();
            final KeyStore.Entry entry = ks.getEntry(alias, null);
            if (entry instanceof KeyStore.SecretKeyEntry) {
                return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
            }
            return null;
        }

        private PrivateKey getExistingPrivateKey(String alias) throws GeneralSecurityException {
            final KeyStore ks = loadKeyStore();
            final KeyStore.Entry entry = ks.getEntry(alias, null);
            if (entry instanceof KeyStore.PrivateKeyEntry) {
                return ((KeyStore.PrivateKeyEntry) entry).getPrivateKey();
            }
            return null;
        }

        private PublicKey getOrCreateV3PublicKey() throws GeneralSecurityException {
            final KeyStore ks = loadKeyStore();
            if (ks.containsAlias(KEY_ALIAS_V3)) {
                final java.security.cert.Certificate cert = ks.getCertificate(KEY_ALIAS_V3);
                if (cert != null && cert.getPublicKey() != null) {
                    return cert.getPublicKey();
                }
            }
            // Intentionally NOT auth-bound so Android does not destroy saved passwords when the
            // user changes, removes, or re-enables their screen lock. Access is still gated by
            // isDeviceSecure() and the regenerable auth-bound GATE_KEY_ALIAS CryptoObject check.
            final KeyPairGenerator gen = KeyPairGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_RSA, KEYSTORE_PROVIDER);
            final KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                    KEY_ALIAS_V3,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA1)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
                    .setKeySize(2048)
                    .build();
            gen.initialize(spec);
            return gen.generateKeyPair().getPublic();
        }

        private SecretKey getOrCreateGateKey() throws GeneralSecurityException {
            try {
                final SecretKey existing = getExistingSecretKey(GATE_KEY_ALIAS);
                if (existing != null) return existing;
            } catch (KeyPermanentlyInvalidatedException | UnrecoverableKeyException e) {
                deleteAlias(GATE_KEY_ALIAS);
            }
            final KeyGenerator gen = KeyGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER);
            final KeyGenParameterSpec.Builder spec = new KeyGenParameterSpec.Builder(
                    GATE_KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .setUserAuthenticationRequired(true)
                    .setInvalidatedByBiometricEnrollment(false);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // timeout = 0 requires per-operation CryptoObject authentication.
                spec.setUserAuthenticationParameters(
                        0,
                        KeyProperties.AUTH_BIOMETRIC_STRONG | KeyProperties.AUTH_DEVICE_CREDENTIAL);
            }
            gen.init(spec.build());
            return gen.generateKey();
        }
    }
}
