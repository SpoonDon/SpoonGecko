package com.spoongecko.browser;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import javax.crypto.BadPaddingException;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Passphrase-based encrypted backup envelope (.sgvault) for exporting and importing
 * SpoonGecko password vault entries without ever writing plaintext passwords to disk.
 *
 * Uses PBKDF2-HMAC-SHA256 (310,000 iterations, 32-byte random salt) + AES-256-GCM
 * (12-byte random IV, 128-bit tag) with header metadata authenticated as GCM AAD.
 */
final class PasswordBackupCrypto {

    static final String FORMAT_ID = "spoongecko-vault";
    static final int FORMAT_VERSION = 1;
    static final String KDF_ALGORITHM = "PBKDF2WithHmacSHA256";
    static final int DEFAULT_ITERATIONS = 310_000;
    static final int MIN_ITERATIONS = 100_000;
    static final int MAX_ITERATIONS = 1_000_000;
    static final int MIN_PASSPHRASE_LENGTH = 8;
    static final int MAX_FILE_BYTES = 10 * 1024 * 1024; // 10 MB
    static final int MAX_LOGINS = 10_000;
    static final int MAX_EXCEPTIONS = 5_000;

    private static final int SALT_BYTES = 32;
    private static final int IV_BYTES = 12;
    private static final int KEY_BITS = 256;
    private static final int GCM_TAG_BITS = 128;
    private static final String AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding";
    private static final SecureRandom RANDOM = new SecureRandom();

    enum BackupStatus {
        OK,
        INVALID_PASSPHRASE,
        INVALID_FILE,
        UNSUPPORTED_VERSION,
        WRONG_PASSPHRASE_OR_TAMPERED,
        ERROR
    }

    static final class BackupEntry {
        final String origin;
        final String formActionOrigin;
        final String httpRealm;
        final String username;
        final char[] password;
        final long createdAt;
        final long updatedAt;
        final long lastUsedAt;
        final int timesUsed;

        BackupEntry(String origin, String formActionOrigin, String httpRealm, String username,
                    char[] password, long createdAt, long updatedAt, long lastUsedAt,
                    int timesUsed) {
            this.origin = origin == null ? "" : origin;
            this.formActionOrigin = formActionOrigin == null ? "" : formActionOrigin;
            this.httpRealm = httpRealm == null ? "" : httpRealm;
            this.username = username == null ? "" : username;
            this.password = password;
            this.createdAt = createdAt;
            this.updatedAt = updatedAt;
            this.lastUsedAt = lastUsedAt;
            this.timesUsed = timesUsed;
        }

        void wipe() {
            PasswordVaultCrypto.wipe(password);
        }
    }

    static final class BackupException {
        final String origin;
        final long createdAt;

        BackupException(String origin, long createdAt) {
            this.origin = origin == null ? "" : origin;
            this.createdAt = createdAt;
        }
    }

    static final class BackupPayload {
        final List<BackupEntry> logins;
        final List<BackupException> exceptions;
        final long exportedAt;

        BackupPayload(List<BackupEntry> logins, List<BackupException> exceptions, long exportedAt) {
            this.logins = logins;
            this.exceptions = exceptions;
            this.exportedAt = exportedAt;
        }

        void wipe() {
            if (logins != null) {
                for (BackupEntry e : logins) {
                    if (e != null) e.wipe();
                }
            }
        }
    }

    static final class BackupResult<T> {
        final BackupStatus status;
        final T value;

        private BackupResult(BackupStatus status, T value) {
            this.status = status;
            this.value = value;
        }

        static <T> BackupResult<T> ok(T value) {
            return new BackupResult<>(BackupStatus.OK, value);
        }

        static <T> BackupResult<T> fail(BackupStatus status) {
            return new BackupResult<>(status == null ? BackupStatus.ERROR : status, null);
        }

        boolean isOk() {
            return status == BackupStatus.OK;
        }
    }

    private PasswordBackupCrypto() {}

    /** Fast non-decrypting sniff so import can automatically recognize a SpoonGecko backup file. */
    static boolean looksLikeBackupEnvelope(byte[] data) {
        if (data == null || data.length < 32 || data.length > MAX_FILE_BYTES) return false;
        final int prefixLen = Math.min(data.length, 2048);
        final String prefix = new String(data, 0, prefixLen, StandardCharsets.UTF_8).trim();
        return prefix.startsWith("{") && prefix.contains(FORMAT_ID);
    }

    /** Encrypts {@code payload} into a self-describing JSON backup file using {@code passphrase}. */
    static BackupResult<byte[]> encryptBackup(BackupPayload payload, char[] passphrase) {
        return encryptBackup(payload, passphrase, DEFAULT_ITERATIONS);
    }

    static BackupResult<byte[]> encryptBackup(
            BackupPayload payload, char[] passphrase, int iterations) {
        if (payload == null) return BackupResult.fail(BackupStatus.INVALID_FILE);
        if (passphrase == null || passphrase.length < MIN_PASSPHRASE_LENGTH) {
            return BackupResult.fail(BackupStatus.INVALID_PASSPHRASE);
        }
        if (iterations < MIN_ITERATIONS || iterations > MAX_ITERATIONS) {
            return BackupResult.fail(BackupStatus.ERROR);
        }
        final byte[] salt = new byte[SALT_BYTES];
        final byte[] iv = new byte[IV_BYTES];
        byte[] keyBytes = null;
        byte[] plaintext = null;
        byte[] ciphertext = null;
        try {
            RANDOM.nextBytes(salt);
            RANDOM.nextBytes(iv);
            final String saltB64 = Base64.encodeToString(salt, Base64.NO_WRAP);
            final String ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP);
            final byte[] aad = buildAad(FORMAT_VERSION, KDF_ALGORITHM, iterations, saltB64);

            plaintext = serializePayload(payload).getBytes(StandardCharsets.UTF_8);
            keyBytes = deriveKey(passphrase, salt, iterations);
            final SecretKey key = new SecretKeySpec(keyBytes, "AES");

            final Cipher aes = Cipher.getInstance(AES_GCM_TRANSFORMATION);
            aes.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
            aes.updateAAD(aad);
            ciphertext = aes.doFinal(plaintext);

            final JSONObject env = new JSONObject();
            env.put("format", FORMAT_ID);
            env.put("version", FORMAT_VERSION);
            env.put("kdf", KDF_ALGORITHM);
            env.put("iterations", iterations);
            env.put("salt", saltB64);
            env.put("iv", ivB64);
            env.put("ciphertext", Base64.encodeToString(ciphertext, Base64.NO_WRAP));
            return BackupResult.ok(env.toString().getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException | JSONException e) {
            return BackupResult.fail(BackupStatus.ERROR);
        } finally {
            PasswordVaultCrypto.wipe(salt);
            PasswordVaultCrypto.wipe(iv);
            PasswordVaultCrypto.wipe(keyBytes);
            PasswordVaultCrypto.wipe(plaintext);
            PasswordVaultCrypto.wipe(ciphertext);
        }
    }

    /** Decrypts and validates a SpoonGecko encrypted backup envelope. */
    static BackupResult<BackupPayload> decryptBackup(byte[] fileBytes, char[] passphrase) {
        if (fileBytes == null || fileBytes.length == 0 || fileBytes.length > MAX_FILE_BYTES) {
            return BackupResult.fail(BackupStatus.INVALID_FILE);
        }
        if (passphrase == null || passphrase.length == 0) {
            return BackupResult.fail(BackupStatus.INVALID_PASSPHRASE);
        }
        byte[] salt = null;
        byte[] iv = null;
        byte[] ciphertext = null;
        byte[] keyBytes = null;
        byte[] plaintext = null;
        try {
            final JSONObject env = new JSONObject(new String(fileBytes, StandardCharsets.UTF_8));
            if (!FORMAT_ID.equals(env.optString("format", ""))) {
                return BackupResult.fail(BackupStatus.INVALID_FILE);
            }
            final int version = env.optInt("version", -1);
            if (version != FORMAT_VERSION) {
                return BackupResult.fail(BackupStatus.UNSUPPORTED_VERSION);
            }
            final String kdf = env.optString("kdf", "");
            if (!KDF_ALGORITHM.equals(kdf)) {
                return BackupResult.fail(BackupStatus.UNSUPPORTED_VERSION);
            }
            final int iterations = env.optInt("iterations", -1);
            if (iterations < MIN_ITERATIONS || iterations > MAX_ITERATIONS) {
                return BackupResult.fail(BackupStatus.INVALID_FILE);
            }
            final String saltB64 = env.optString("salt", "");
            final String ivB64 = env.optString("iv", "");
            final String ctB64 = env.optString("ciphertext", "");
            if (saltB64.isEmpty() || ivB64.isEmpty() || ctB64.isEmpty()) {
                return BackupResult.fail(BackupStatus.INVALID_FILE);
            }
            salt = Base64.decode(saltB64, Base64.DEFAULT);
            iv = Base64.decode(ivB64, Base64.DEFAULT);
            ciphertext = Base64.decode(ctB64, Base64.DEFAULT);
            if (salt.length < 16 || salt.length > 64
                    || iv.length < 12 || iv.length > 16
                    || ciphertext.length < (GCM_TAG_BITS / 8)) {
                return BackupResult.fail(BackupStatus.INVALID_FILE);
            }

            keyBytes = deriveKey(passphrase, salt, iterations);
            final Cipher aes = Cipher.getInstance(AES_GCM_TRANSFORMATION);
            aes.init(Cipher.DECRYPT_MODE, new SecretKeySpec(keyBytes, "AES"),
                    new GCMParameterSpec(GCM_TAG_BITS, iv));
            aes.updateAAD(buildAad(version, kdf, iterations, saltB64));
            plaintext = aes.doFinal(ciphertext);

            final BackupPayload payload = parsePayload(plaintext);
            return payload != null
                    ? BackupResult.ok(payload)
                    : BackupResult.fail(BackupStatus.INVALID_FILE);
        } catch (BadPaddingException e) {
            return BackupResult.fail(BackupStatus.WRONG_PASSPHRASE_OR_TAMPERED);
        } catch (JSONException | IllegalArgumentException e) {
            return BackupResult.fail(BackupStatus.INVALID_FILE);
        } catch (GeneralSecurityException e) {
            return BackupResult.fail(BackupStatus.ERROR);
        } finally {
            PasswordVaultCrypto.wipe(salt);
            PasswordVaultCrypto.wipe(iv);
            PasswordVaultCrypto.wipe(ciphertext);
            PasswordVaultCrypto.wipe(keyBytes);
            PasswordVaultCrypto.wipe(plaintext);
        }
    }

    private static byte[] deriveKey(char[] passphrase, byte[] salt, int iterations)
            throws GeneralSecurityException {
        final PBEKeySpec spec = new PBEKeySpec(passphrase, salt, iterations, KEY_BITS);
        try {
            final SecretKeyFactory skf = SecretKeyFactory.getInstance(KDF_ALGORITHM);
            return skf.generateSecret(spec).getEncoded();
        } finally {
            spec.clearPassword();
        }
    }

    private static byte[] buildAad(int version, String kdf, int iterations, String saltB64) {
        return (FORMAT_ID + "|v" + version + "|" + kdf + "|" + iterations + "|" + saltB64)
                .getBytes(StandardCharsets.UTF_8);
    }

    private static String serializePayload(BackupPayload payload) throws JSONException {
        final JSONObject root = new JSONObject();
        root.put("exportedAt", payload.exportedAt);

        final JSONArray loginsArr = new JSONArray();
        if (payload.logins != null) {
            for (BackupEntry e : payload.logins) {
                if (e == null || e.password == null || e.password.length == 0) continue;
                final JSONObject obj = new JSONObject();
                obj.put("origin", e.origin);
                obj.put("formActionOrigin", e.formActionOrigin);
                obj.put("httpRealm", e.httpRealm);
                obj.put("username", e.username);
                obj.put("password", new String(e.password));
                obj.put("createdAt", e.createdAt);
                obj.put("updatedAt", e.updatedAt);
                obj.put("lastUsedAt", e.lastUsedAt);
                obj.put("timesUsed", e.timesUsed);
                loginsArr.put(obj);
            }
        }
        root.put("logins", loginsArr);

        final JSONArray exArr = new JSONArray();
        if (payload.exceptions != null) {
            for (BackupException ex : payload.exceptions) {
                if (ex == null || ex.origin.isEmpty()) continue;
                final JSONObject obj = new JSONObject();
                obj.put("origin", ex.origin);
                obj.put("createdAt", ex.createdAt);
                exArr.put(obj);
            }
        }
        root.put("exceptions", exArr);
        return root.toString();
    }

    private static BackupPayload parsePayload(byte[] plaintext) throws JSONException {
        final CharBuffer cb = StandardCharsets.UTF_8.decode(ByteBuffer.wrap(plaintext));
        final String jsonText = cb.toString();
        if (cb.hasArray()) Arrays.fill(cb.array(), '\0');

        final JSONObject root = new JSONObject(jsonText);
        final long exportedAt = root.optLong("exportedAt", 0L);

        final JSONArray loginsArr = root.optJSONArray("logins");
        final List<BackupEntry> logins = new ArrayList<>();
        if (loginsArr != null) {
            if (loginsArr.length() > MAX_LOGINS) return null;
            for (int i = 0; i < loginsArr.length(); i++) {
                final JSONObject obj = loginsArr.optJSONObject(i);
                if (obj == null) continue;
                final String origin = LoginOrigin.normalizeOrigin(obj.optString("origin", ""));
                final String pwdStr = obj.optString("password", "");
                if (origin.isEmpty() || pwdStr.isEmpty()) continue;
                final String formAction = LoginOrigin.normalizeFormActionOrigin(
                        obj.optString("formActionOrigin", ""));
                final String realm = LoginOrigin.normalizeRealm(obj.optString("httpRealm", ""));
                final String username = obj.optString("username", "");
                final long createdAt = Math.max(0L, obj.optLong("createdAt", 0L));
                final long updatedAt = Math.max(0L, obj.optLong("updatedAt", createdAt));
                final long lastUsedAt = Math.max(0L, obj.optLong("lastUsedAt", 0L));
                final int timesUsed = Math.max(0, obj.optInt("timesUsed", 0));
                logins.add(new BackupEntry(
                        origin, formAction, realm, username, pwdStr.toCharArray(),
                        createdAt, updatedAt, lastUsedAt, timesUsed));
            }
        }

        final JSONArray exArr = root.optJSONArray("exceptions");
        final List<BackupException> exceptions = new ArrayList<>();
        if (exArr != null) {
            if (exArr.length() > MAX_EXCEPTIONS) return null;
            for (int i = 0; i < exArr.length(); i++) {
                final JSONObject obj = exArr.optJSONObject(i);
                if (obj == null) continue;
                final String origin = LoginOrigin.normalizeExceptionOrigin(
                        obj.optString("origin", ""));
                if (origin.isEmpty()) continue;
                final long createdAt = Math.max(0L, obj.optLong("createdAt", 0L));
                exceptions.add(new BackupException(origin, createdAt));
            }
        }

        return new BackupPayload(logins, exceptions, exportedAt);
    }
}
