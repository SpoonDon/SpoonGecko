package com.spoongecko.browser;

import android.content.Context;

import androidx.annotation.WorkerThread;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.crypto.Cipher;

/**
 * Single gateway for all reads and writes to the encrypted local password vault.
 *
 * Keeps no plaintext password cache in memory, rejects private-tab saves, enforces
 * strict full-origin matching, and fails closed whenever the hardware Keystore key
 * cannot encrypt or decrypt.
 */
final class PasswordVaultRepository {

    interface Callback<T> {
        void onComplete(VaultResult<T> result);
    }

    static final class VaultResult<T> {
        final PasswordVaultCrypto.VaultStatus status;
        final T value;

        private VaultResult(PasswordVaultCrypto.VaultStatus status, T value) {
            this.status = status;
            this.value = value;
        }

        static <T> VaultResult<T> ok(T value) {
            return new VaultResult<>(PasswordVaultCrypto.VaultStatus.OK, value);
        }

        static <T> VaultResult<T> fail(PasswordVaultCrypto.VaultStatus status) {
            return new VaultResult<>(status == null ? PasswordVaultCrypto.VaultStatus.ERROR : status, null);
        }

        boolean isOk() {
            return status == PasswordVaultCrypto.VaultStatus.OK;
        }
    }

    static final class DecryptedLogin {
        final long id;
        final String guid;
        final String origin;
        final String formActionOrigin;
        final String httpRealm;
        final String username;
        final char[] password;
        final long updatedAt;
        final long lastUsedAt;
        final int timesUsed;

        DecryptedLogin(long id, String guid, String origin, String formActionOrigin,
                       String httpRealm, String username, char[] password,
                       long updatedAt, long lastUsedAt, int timesUsed) {
            this.id = id;
            this.guid = guid;
            this.origin = origin;
            this.formActionOrigin = formActionOrigin;
            this.httpRealm = httpRealm;
            this.username = username;
            this.password = password;
            this.updatedAt = updatedAt;
            this.lastUsedAt = lastUsedAt;
            this.timesUsed = timesUsed;
        }

        void wipe() {
            PasswordVaultCrypto.wipe(password);
        }
    }

    /** Holds a row's metadata + ciphertext + initialized DECRYPT Cipher for BiometricPrompt. */
    static final class DecryptRequest {
        final LoginEntity row;
        final Cipher cipher;

        DecryptRequest(LoginEntity row, Cipher cipher) {
            this.row = row;
            this.cipher = cipher;
        }
    }

    private static volatile PasswordVaultRepository instance;

    private final LoginDao dao;
    private final PasswordVaultCrypto crypto;
    private final ExecutorService executor;

    static PasswordVaultRepository getInstance(Context context) {
        if (instance == null) {
            synchronized (PasswordVaultRepository.class) {
                if (instance == null) {
                    final Context app = context.getApplicationContext();
                    instance = new PasswordVaultRepository(
                            LoginDatabase.getInstance(app).loginDao(),
                            new PasswordVaultCrypto(app),
                            Executors.newSingleThreadExecutor(r -> {
                                final Thread t = new Thread(r, "sg-vault-io");
                                t.setDaemon(true);
                                return t;
                            }));
                }
            }
        }
        return instance;
    }

    PasswordVaultRepository(LoginDao dao, PasswordVaultCrypto crypto, ExecutorService executor) {
        this.dao = dao;
        this.crypto = crypto;
        this.executor = executor;
    }

    boolean isDeviceSecure() {
        return crypto.isDeviceSecure();
    }

    void prepareEncryptCipherAsync(Callback<Cipher> callback) {
        executor.execute(() -> {
            final PasswordVaultCrypto.CryptoResult<Cipher> res = crypto.initEncryptCipher();
            if (callback != null) {
                callback.onComplete(res.isOk()
                        ? VaultResult.ok(res.value) : VaultResult.fail(res.status));
            }
        });
    }

    void prepareDecryptCipherAsync(long id, Callback<DecryptRequest> callback) {
        executor.execute(() -> {
            final LoginEntity row = dao.findById(id);
            if (row == null) {
                if (callback != null) {
                    callback.onComplete(VaultResult.fail(PasswordVaultCrypto.VaultStatus.INVALID_INPUT));
                }
                return;
            }
            final PasswordVaultCrypto.CryptoResult<Cipher> res =
                    crypto.initDecryptCipher(row.passwordCiphertext);
            if (callback != null) {
                callback.onComplete(res.isOk()
                        ? VaultResult.ok(new DecryptRequest(row, res.value))
                        : VaultResult.fail(res.status));
            }
        });
    }

    void decryptWithCipherAsync(Cipher authenticatedCipher, LoginEntity row,
                                Callback<DecryptedLogin> callback) {
        executor.execute(() -> {
            if (row == null || authenticatedCipher == null) {
                if (callback != null) {
                    callback.onComplete(VaultResult.fail(PasswordVaultCrypto.VaultStatus.INVALID_INPUT));
                }
                return;
            }
            final PasswordVaultCrypto.CryptoResult<char[]> decrypted = crypto.decryptWithCipher(
                    authenticatedCipher, row.origin, row.httpRealm, row.username,
                    row.passwordCiphertext);
            if (callback != null) {
                if (!decrypted.isOk()) {
                    callback.onComplete(VaultResult.fail(decrypted.status));
                } else {
                    callback.onComplete(VaultResult.ok(new DecryptedLogin(
                            row.id, row.guid, row.origin, row.formActionOrigin, row.httpRealm,
                            row.username, decrypted.value, row.updatedAt, row.lastUsedAt, row.timesUsed)));
                }
            }
        });
    }

    void saveOrUpdateWithCipherAsync(
            Cipher authenticatedCipher,
            String rawOrigin,
            String rawFormActionOrigin,
            String rawRealm,
            String username,
            char[] password,
            boolean isPrivate,
            Callback<String> callback) {
        final char[] copy = password == null ? null : password.clone();
        executor.execute(() -> {
            try {
                final VaultResult<String> res = saveOrUpdateWithCipherSync(
                        authenticatedCipher, rawOrigin, rawFormActionOrigin, rawRealm,
                        username, copy, isPrivate);
                if (callback != null) callback.onComplete(res);
            } finally {
                PasswordVaultCrypto.wipe(copy);
            }
        });
    }

    @WorkerThread
    VaultResult<String> saveOrUpdateWithCipherSync(
            Cipher authenticatedCipher,
            String rawOrigin,
            String rawFormActionOrigin,
            String rawRealm,
            String username,
            char[] password,
            boolean isPrivate) {
        if (isPrivate) {
            return VaultResult.fail(PasswordVaultCrypto.VaultStatus.INVALID_INPUT);
        }
        final String origin = LoginOrigin.normalizeOrigin(rawOrigin);
        if (origin.isEmpty() || password == null || password.length == 0) {
            return VaultResult.fail(PasswordVaultCrypto.VaultStatus.INVALID_INPUT);
        }
        if (dao.isExceptionOrigin(origin)) {
            return VaultResult.fail(PasswordVaultCrypto.VaultStatus.INVALID_INPUT);
        }
        final String formAction = LoginOrigin.normalizeFormActionOrigin(rawFormActionOrigin);
        final String realm = LoginOrigin.normalizeRealm(rawRealm);
        final String safeUser = username == null ? "" : username;

        final PasswordVaultCrypto.CryptoResult<byte[]> encrypted =
                crypto.encryptWithCipher(authenticatedCipher, origin, realm, safeUser, password);
        if (!encrypted.isOk()) {
            return VaultResult.fail(encrypted.status);
        }
        final long now = System.currentTimeMillis();
        final LoginEntity existing = dao.findExact(origin, realm, safeUser);
        if (existing != null) {
            dao.updateCiphertext(existing.id, formAction, encrypted.value, now);
            return VaultResult.ok(existing.guid);
        }
        final String guid = UUID.randomUUID().toString();
        dao.insert(new LoginEntity(guid, origin, formAction, realm, safeUser,
                encrypted.value, now, now, 0L, 0));
        return VaultResult.ok(guid);
    }

    void updateByIdWithCipherAsync(
            Cipher authenticatedCipher,
            long id,
            String rawOrigin,
            String rawFormActionOrigin,
            String rawRealm,
            String username,
            char[] password,
            Callback<Void> callback) {
        final char[] copy = password == null ? null : password.clone();
        executor.execute(() -> {
            try {
                final VaultResult<Void> res = updateByIdWithCipherSync(
                        authenticatedCipher, id, rawOrigin, rawFormActionOrigin,
                        rawRealm, username, copy);
                if (callback != null) callback.onComplete(res);
            } finally {
                PasswordVaultCrypto.wipe(copy);
            }
        });
    }

    @WorkerThread
    VaultResult<Void> updateByIdWithCipherSync(
            Cipher authenticatedCipher,
            long id,
            String rawOrigin,
            String rawFormActionOrigin,
            String rawRealm,
            String username,
            char[] password) {
        final LoginEntity existing = dao.findById(id);
        if (existing == null) {
            return VaultResult.fail(PasswordVaultCrypto.VaultStatus.INVALID_INPUT);
        }
        final String origin = LoginOrigin.normalizeOrigin(rawOrigin);
        if (origin.isEmpty() || password == null || password.length == 0) {
            return VaultResult.fail(PasswordVaultCrypto.VaultStatus.INVALID_INPUT);
        }
        final String formAction = LoginOrigin.normalizeFormActionOrigin(rawFormActionOrigin);
        final String realm = LoginOrigin.normalizeRealm(rawRealm);
        final String safeUser = username == null ? "" : username;

        final LoginEntity clash = dao.findExact(origin, realm, safeUser);
        if (clash != null && clash.id != id) {
            return VaultResult.fail(PasswordVaultCrypto.VaultStatus.INVALID_INPUT);
        }
        final PasswordVaultCrypto.CryptoResult<byte[]> encrypted =
                crypto.encryptWithCipher(authenticatedCipher, origin, realm, safeUser, password);
        if (!encrypted.isOk()) {
            return VaultResult.fail(encrypted.status);
        }
        dao.updateEntry(id, origin, formAction, realm, safeUser, encrypted.value,
                System.currentTimeMillis());
        return VaultResult.ok(null);
    }

    void saveOrUpdateAsync(
            String rawOrigin,
            String rawFormActionOrigin,
            String rawRealm,
            String username,
            char[] password,
            boolean isPrivate,
            Callback<String> callback) {
        final char[] copy = password == null ? null : password.clone();
        executor.execute(() -> {
            try {
                final VaultResult<String> result = saveOrUpdateSync(
                        rawOrigin, rawFormActionOrigin, rawRealm, username, copy, isPrivate);
                if (callback != null) callback.onComplete(result);
            } finally {
                PasswordVaultCrypto.wipe(copy);
            }
        });
    }

    @WorkerThread
    VaultResult<String> saveOrUpdateSync(
            String rawOrigin,
            String rawFormActionOrigin,
            String rawRealm,
            String username,
            char[] password,
            boolean isPrivate) {
        if (isPrivate) {
            return VaultResult.fail(PasswordVaultCrypto.VaultStatus.INVALID_INPUT);
        }
        final String origin = LoginOrigin.normalizeOrigin(rawOrigin);
        if (origin.isEmpty() || password == null || password.length == 0) {
            return VaultResult.fail(PasswordVaultCrypto.VaultStatus.INVALID_INPUT);
        }
        if (dao.isExceptionOrigin(origin)) {
            return VaultResult.fail(PasswordVaultCrypto.VaultStatus.INVALID_INPUT);
        }
        final String formAction = LoginOrigin.normalizeFormActionOrigin(rawFormActionOrigin);
        final String realm = LoginOrigin.normalizeRealm(rawRealm);
        final String safeUser = username == null ? "" : username;

        final PasswordVaultCrypto.CryptoResult<byte[]> encrypted =
                crypto.encryptPassword(origin, realm, safeUser, password);
        if (!encrypted.isOk()) {
            return VaultResult.fail(encrypted.status);
        }

        final long now = System.currentTimeMillis();
        final LoginEntity existing = dao.findExact(origin, realm, safeUser);
        if (existing != null) {
            dao.updateCiphertext(existing.id, formAction, encrypted.value, now);
            return VaultResult.ok(existing.guid);
        }
        final String guid = UUID.randomUUID().toString();
        final LoginEntity entity = new LoginEntity(
                guid, origin, formAction, realm, safeUser,
                encrypted.value, now, now, 0L, 0);
        dao.insert(entity);
        return VaultResult.ok(guid);
    }

    void fetchDecryptedForOriginAsync(String rawUrl, Callback<List<DecryptedLogin>> callback) {
        executor.execute(() -> {
            final VaultResult<List<DecryptedLogin>> res = fetchDecryptedForOriginSync(rawUrl);
            if (callback != null) callback.onComplete(res);
        });
    }

    @WorkerThread
    VaultResult<List<DecryptedLogin>> fetchDecryptedForOriginSync(String rawUrl) {
        final String origin = LoginOrigin.normalizeOrigin(rawUrl);
        if (origin.isEmpty()) {
            return VaultResult.ok(Collections.emptyList());
        }
        final List<LoginEntity> rows = dao.findByOrigin(origin);
        if (rows == null || rows.isEmpty()) {
            return VaultResult.ok(Collections.emptyList());
        }
        final List<DecryptedLogin> out = new ArrayList<>(rows.size());
        for (LoginEntity row : rows) {
            if (!LoginOrigin.canAutofillInto(row.origin, origin)) continue;
            final PasswordVaultCrypto.CryptoResult<char[]> decrypted = crypto.decryptPassword(
                    row.origin, row.httpRealm, row.username, row.passwordCiphertext);
            if (!decrypted.isOk()) {
                wipeAll(out);
                return VaultResult.fail(decrypted.status);
            }
            out.add(new DecryptedLogin(
                    row.id, row.guid, row.origin, row.formActionOrigin, row.httpRealm,
                    row.username, decrypted.value, row.updatedAt, row.lastUsedAt, row.timesUsed));
        }
        return VaultResult.ok(out);
    }

    void decryptByIdAsync(long id, Callback<DecryptedLogin> callback) {
        executor.execute(() -> {
            final VaultResult<DecryptedLogin> res = decryptByIdSync(id);
            if (callback != null) callback.onComplete(res);
        });
    }

    @WorkerThread
    VaultResult<DecryptedLogin> decryptByIdSync(long id) {
        final LoginEntity row = dao.findById(id);
        if (row == null) return VaultResult.fail(PasswordVaultCrypto.VaultStatus.INVALID_INPUT);
        final PasswordVaultCrypto.CryptoResult<char[]> decrypted = crypto.decryptPassword(
                row.origin, row.httpRealm, row.username, row.passwordCiphertext);
        if (!decrypted.isOk()) {
            return VaultResult.fail(decrypted.status);
        }
        return VaultResult.ok(new DecryptedLogin(
                row.id, row.guid, row.origin, row.formActionOrigin, row.httpRealm,
                row.username, decrypted.value, row.updatedAt, row.lastUsedAt, row.timesUsed));
    }

    void listSummariesAsync(Callback<List<LoginDao.LoginSummary>> callback) {
        executor.execute(() -> {
            final List<LoginDao.LoginSummary> list = dao.getAllSummaries();
            if (callback != null) {
                callback.onComplete(VaultResult.ok(
                        list == null ? Collections.emptyList() : list));
            }
        });
    }

    @WorkerThread
    List<LoginDao.LoginSummary> listSummariesSync() {
        final List<LoginDao.LoginSummary> list = dao.getAllSummaries();
        return list == null ? Collections.emptyList() : list;
    }

    @WorkerThread
    boolean hasSavedLoginsForOriginSync(String rawUrl) {
        final String origin = LoginOrigin.normalizeOrigin(rawUrl);
        return !origin.isEmpty() && dao.countByOrigin(origin) > 0;
    }

    void countAllAsync(Callback<Integer> callback) {
        executor.execute(() -> {
            final int count = dao.countAll();
            if (callback != null) callback.onComplete(VaultResult.ok(count));
        });
    }

    @WorkerThread
    VaultResult<Void> updateByIdSync(
            long id,
            String rawOrigin,
            String rawFormActionOrigin,
            String rawRealm,
            String username,
            char[] password) {
        final LoginEntity existing = dao.findById(id);
        if (existing == null) {
            return VaultResult.fail(PasswordVaultCrypto.VaultStatus.INVALID_INPUT);
        }
        final String origin = LoginOrigin.normalizeOrigin(rawOrigin);
        if (origin.isEmpty() || password == null || password.length == 0) {
            return VaultResult.fail(PasswordVaultCrypto.VaultStatus.INVALID_INPUT);
        }
        final String formAction = LoginOrigin.normalizeFormActionOrigin(rawFormActionOrigin);
        final String realm = LoginOrigin.normalizeRealm(rawRealm);
        final String safeUser = username == null ? "" : username;

        final LoginEntity clash = dao.findExact(origin, realm, safeUser);
        if (clash != null && clash.id != id) {
            return VaultResult.fail(PasswordVaultCrypto.VaultStatus.INVALID_INPUT);
        }

        final PasswordVaultCrypto.CryptoResult<byte[]> encrypted =
                crypto.encryptPassword(origin, realm, safeUser, password);
        if (!encrypted.isOk()) {
            return VaultResult.fail(encrypted.status);
        }
        dao.updateEntry(id, origin, formAction, realm, safeUser, encrypted.value,
                System.currentTimeMillis());
        return VaultResult.ok(null);
    }

    void updateByIdAsync(
            long id,
            String rawOrigin,
            String rawFormActionOrigin,
            String rawRealm,
            String username,
            char[] password,
            Callback<Void> callback) {
        final char[] copy = password == null ? null : password.clone();
        executor.execute(() -> {
            try {
                final VaultResult<Void> res = updateByIdSync(
                        id, rawOrigin, rawFormActionOrigin, rawRealm, username, copy);
                if (callback != null) callback.onComplete(res);
            } finally {
                PasswordVaultCrypto.wipe(copy);
            }
        });
    }

    void recordUsageByGuidAsync(String guid) {
        if (guid == null || guid.isEmpty()) return;
        executor.execute(() -> dao.recordUsageByGuid(guid, System.currentTimeMillis()));
    }

    @WorkerThread
    void deleteByIdSync(long id) {
        dao.deleteById(id);
    }

    void deleteByIdAsync(long id, Runnable onDone) {
        executor.execute(() -> {
            dao.deleteById(id);
            if (onDone != null) onDone.run();
        });
    }

    @WorkerThread
    boolean addExceptionSync(String rawOrigin) {
        final String origin = LoginOrigin.normalizeExceptionOrigin(rawOrigin);
        if (origin.isEmpty()) return false;
        dao.insertException(new LoginExceptionEntity(origin, System.currentTimeMillis()));
        return true;
    }

    void addExceptionAsync(String rawOrigin, Callback<Boolean> callback) {
        executor.execute(() -> {
            final boolean added = addExceptionSync(rawOrigin);
            if (callback != null) callback.onComplete(VaultResult.ok(added));
        });
    }

    @WorkerThread
    boolean isExceptionOriginSync(String rawOrigin) {
        final String origin = LoginOrigin.normalizeExceptionOrigin(rawOrigin);
        return !origin.isEmpty() && dao.isExceptionOrigin(origin);
    }

    void isExceptionOriginAsync(String rawOrigin, Callback<Boolean> callback) {
        executor.execute(() -> {
            final boolean excepted = isExceptionOriginSync(rawOrigin);
            if (callback != null) callback.onComplete(VaultResult.ok(excepted));
        });
    }

    @WorkerThread
    void removeExceptionSync(String rawOrigin) {
        final String origin = LoginOrigin.normalizeExceptionOrigin(rawOrigin);
        if (!origin.isEmpty()) dao.deleteExceptionByOrigin(origin);
    }

    void removeExceptionAsync(String rawOrigin, Runnable onDone) {
        executor.execute(() -> {
            removeExceptionSync(rawOrigin);
            if (onDone != null) onDone.run();
        });
    }

    @WorkerThread
    List<LoginExceptionEntity> getAllExceptionsSync() {
        final List<LoginExceptionEntity> list = dao.getAllExceptions();
        return list == null ? Collections.emptyList() : list;
    }

    void listExceptionsAsync(Callback<List<LoginExceptionEntity>> callback) {
        executor.execute(() -> {
            final List<LoginExceptionEntity> list = getAllExceptionsSync();
            if (callback != null) callback.onComplete(VaultResult.ok(list));
        });
    }

    /** Deletes all saved logins, exceptions, and destroys the Keystore encryption key. */
    @WorkerThread
    PasswordVaultCrypto.VaultStatus clearAllSync() {
        dao.deleteAll();
        dao.deleteAllExceptions();
        return crypto.deleteKey();
    }

    void clearAllAsync(Callback<Void> callback) {
        executor.execute(() -> {
            final PasswordVaultCrypto.VaultStatus status = clearAllSync();
            if (callback != null) {
                callback.onComplete(status == PasswordVaultCrypto.VaultStatus.OK
                        ? VaultResult.ok(null) : VaultResult.fail(status));
            }
        });
    }

    static void wipeAll(List<DecryptedLogin> logins) {
        if (logins == null) return;
        for (DecryptedLogin l : logins) {
            if (l != null) l.wipe();
        }
    }
}
