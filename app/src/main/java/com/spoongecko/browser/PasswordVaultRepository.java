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
 * Saving (add/update) encrypts immediately with the v2 hardware-backed public key without
 * prompting for screen unlock. Decryption has no unauthenticated helper: callers must supply
 * a {@link Cipher} unlocked by {@link android.hardware.biometrics.BiometricPrompt.CryptoObject}.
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

    /** Holds a row's metadata + ciphertext + initialized CryptoObject Cipher for BiometricPrompt. */
    static final class DecryptRequest {
        final LoginEntity row;
        final Cipher cipher;
        /** True for v3 entries (gate key verified via CryptoObject before unwrapping v3 DEK). */
        final boolean useGateAuth;

        DecryptRequest(LoginEntity row, Cipher cipher, boolean useGateAuth) {
            this.row = row;
            this.cipher = cipher;
            this.useGateAuth = useGateAuth;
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

    PasswordVaultCrypto getCrypto() {
        return crypto;
    }

    boolean isDeviceSecure() {
        return crypto.isDeviceSecure();
    }

    void prepareDecryptCipherAsync(long id, Callback<DecryptRequest> callback) {
        executor.execute(() -> {
            final VaultResult<DecryptRequest> res = prepareDecryptCipherSync(id);
            if (callback != null) callback.onComplete(res);
        });
    }

    @WorkerThread
    VaultResult<DecryptRequest> prepareDecryptCipherSync(long id) {
        if (!crypto.isDeviceSecure()) {
            return VaultResult.fail(PasswordVaultCrypto.VaultStatus.DEVICE_NOT_SECURE);
        }
        final LoginEntity row = dao.findById(id);
        if (row == null) {
            return VaultResult.fail(PasswordVaultCrypto.VaultStatus.INVALID_INPUT);
        }
        if (PasswordVaultCrypto.requiresLegacyDirectCipher(row.passwordCiphertext)) {
            final PasswordVaultCrypto.CryptoResult<Cipher> res =
                    crypto.initDecryptCipher(row.passwordCiphertext);
            return res.isOk()
                    ? VaultResult.ok(new DecryptRequest(row, res.value, false))
                    : VaultResult.fail(res.status);
        }
        final PasswordVaultCrypto.CryptoResult<Cipher> gateRes = crypto.initGateCipher();
        return gateRes.isOk()
                ? VaultResult.ok(new DecryptRequest(row, gateRes.value, true))
                : VaultResult.fail(gateRes.status);
    }

    void finishDecryptWithAuthCipherAsync(Cipher authenticatedCipher, DecryptRequest request,
                                          Callback<DecryptedLogin> callback) {
        executor.execute(() -> {
            final VaultResult<DecryptedLogin> res =
                    finishDecryptWithAuthCipherSync(authenticatedCipher, request);
            if (callback != null) callback.onComplete(res);
        });
    }

    @WorkerThread
    VaultResult<DecryptedLogin> finishDecryptWithAuthCipherSync(
            Cipher authenticatedCipher, DecryptRequest request) {
        if (request == null || request.row == null || authenticatedCipher == null) {
            return VaultResult.fail(PasswordVaultCrypto.VaultStatus.INVALID_INPUT);
        }
        if (!crypto.isDeviceSecure()) {
            return VaultResult.fail(PasswordVaultCrypto.VaultStatus.DEVICE_NOT_SECURE);
        }
        if (!request.useGateAuth) {
            return decryptWithCipherSync(authenticatedCipher, request.row);
        }
        // Cryptographically verify the unlocked BiometricPrompt.CryptoObject gate cipher first.
        if (!crypto.verifyGateCipher(authenticatedCipher)) {
            return VaultResult.fail(PasswordVaultCrypto.VaultStatus.AUTH_REQUIRED);
        }
        final PasswordVaultCrypto.CryptoResult<Cipher> decCipherRes =
                crypto.initDecryptCipher(request.row.passwordCiphertext);
        if (!decCipherRes.isOk() || decCipherRes.value == null) {
            return VaultResult.fail(decCipherRes.status);
        }
        return decryptWithCipherSync(decCipherRes.value, request.row);
    }

    void decryptWithCipherAsync(Cipher authenticatedCipher, LoginEntity row,
                                Callback<DecryptedLogin> callback) {
        executor.execute(() -> {
            final VaultResult<DecryptedLogin> res = decryptWithCipherSync(authenticatedCipher, row);
            if (callback != null) callback.onComplete(res);
        });
    }

    @WorkerThread
    VaultResult<DecryptedLogin> decryptWithCipherSync(Cipher authenticatedCipher, LoginEntity row) {
        if (row == null || authenticatedCipher == null) {
            return VaultResult.fail(PasswordVaultCrypto.VaultStatus.INVALID_INPUT);
        }
        final PasswordVaultCrypto.CryptoResult<char[]> decrypted = crypto.decryptWithCipher(
                authenticatedCipher, row.origin, row.httpRealm, row.username,
                row.passwordCiphertext);
        if (!decrypted.isOk()) {
            return VaultResult.fail(decrypted.status);
        }
        return VaultResult.ok(new DecryptedLogin(
                row.id, row.guid, row.origin, row.formActionOrigin, row.httpRealm,
                row.username, decrypted.value, row.updatedAt, row.lastUsedAt, row.timesUsed));
    }

    void findRowsForOriginAsync(String rawUrl, Callback<List<LoginEntity>> callback) {
        executor.execute(() -> {
            final List<LoginEntity> rows = findRowsForOriginSync(rawUrl);
            if (callback != null) callback.onComplete(VaultResult.ok(rows));
        });
    }

    @WorkerThread
    List<LoginEntity> findRowsForOriginSync(String rawUrl) {
        final String origin = LoginOrigin.normalizeOrigin(rawUrl);
        if (origin.isEmpty()) return Collections.emptyList();
        final List<LoginEntity> rows = dao.findByOrigin(origin);
        if (rows == null || rows.isEmpty()) return Collections.emptyList();
        final List<LoginEntity> matched = new ArrayList<>(rows.size());
        for (LoginEntity row : rows) {
            if (LoginOrigin.canAutofillInto(row.origin, origin)) {
                matched.add(row);
            }
        }
        return matched;
    }

    void findRowsForDomainAsync(String rawDomain, Callback<List<LoginEntity>> callback) {
        executor.execute(() -> {
            final List<LoginEntity> rows = findRowsForDomainSync(rawDomain);
            if (callback != null) callback.onComplete(VaultResult.ok(rows));
        });
    }

    @WorkerThread
    List<LoginEntity> findRowsForDomainSync(String rawDomain) {
        if (rawDomain == null) return Collections.emptyList();
        final String trimmed = rawDomain.trim();
        if (trimmed.isEmpty()) return Collections.emptyList();
        if (trimmed.contains("://")) {
            return findRowsForOriginSync(trimmed);
        }
        if (LoginOrigin.normalizeDomainQuery(trimmed).isEmpty()) {
            return Collections.emptyList();
        }
        final List<LoginEntity> all = dao.getAll();
        if (all == null || all.isEmpty()) return Collections.emptyList();
        final List<LoginEntity> matched = new ArrayList<>();
        for (LoginEntity row : all) {
            if (LoginOrigin.matchesFetchDomain(row.origin, trimmed)) {
                matched.add(row);
            }
        }
        return matched;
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
            return VaultResult.fail(PasswordVaultCrypto.VaultStatus.BLOCKED_BY_EXCEPTION);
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
            return VaultResult.fail(PasswordVaultCrypto.VaultStatus.NOT_FOUND);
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
            return VaultResult.fail(PasswordVaultCrypto.VaultStatus.DUPLICATE);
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

    /** Deletes all saved logins, exceptions, and destroys all Keystore vault keys. */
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

    enum DuplicateStrategy {
        SKIP,
        UPDATE
    }

    static final class ExportBundle {
        final PasswordBackupCrypto.BackupPayload payload;
        final int skippedLegacy;
        final int skippedFailed;

        ExportBundle(PasswordBackupCrypto.BackupPayload payload,
                     int skippedLegacy, int skippedFailed) {
            this.payload = payload;
            this.skippedLegacy = skippedLegacy;
            this.skippedFailed = skippedFailed;
        }

        void wipe() {
            if (payload != null) payload.wipe();
        }
    }

    static final class ImportSummary {
        final int imported;
        final int updated;
        final int skipped;
        final int exceptionsAdded;
        final int failed;

        ImportSummary(int imported, int updated, int skipped, int exceptionsAdded, int failed) {
            this.imported = imported;
            this.updated = updated;
            this.skipped = skipped;
            this.exceptionsAdded = exceptionsAdded;
            this.failed = failed;
        }
    }

    void exportAllWithGateCipherAsync(Cipher gateCipher, Callback<ExportBundle> callback) {
        executor.execute(() -> {
            final VaultResult<ExportBundle> res = exportAllWithGateCipherSync(gateCipher);
            if (callback != null) callback.onComplete(res);
        });
    }

    @WorkerThread
    VaultResult<ExportBundle> exportAllWithGateCipherSync(Cipher gateCipher) {
        if (!crypto.isDeviceSecure()) {
            return VaultResult.fail(PasswordVaultCrypto.VaultStatus.DEVICE_NOT_SECURE);
        }
        if (gateCipher == null || !crypto.verifyGateCipher(gateCipher)) {
            return VaultResult.fail(PasswordVaultCrypto.VaultStatus.AUTH_REQUIRED);
        }
        final List<LoginEntity> rows = dao.getAll();
        final List<PasswordBackupCrypto.BackupEntry> entries = new ArrayList<>();
        int skippedLegacy = 0;
        int skippedFailed = 0;
        if (rows != null) {
            for (LoginEntity row : rows) {
                if (row == null) continue;
                if (PasswordVaultCrypto.requiresLegacyDirectCipher(row.passwordCiphertext)) {
                    skippedLegacy++;
                    continue;
                }
                final PasswordVaultCrypto.CryptoResult<Cipher> decRes =
                        crypto.initDecryptCipher(row.passwordCiphertext);
                if (!decRes.isOk() || decRes.value == null) {
                    skippedFailed++;
                    continue;
                }
                final PasswordVaultCrypto.CryptoResult<char[]> pwdRes = crypto.decryptWithCipher(
                        decRes.value, row.origin, row.httpRealm, row.username,
                        row.passwordCiphertext);
                if (!pwdRes.isOk() || pwdRes.value == null || pwdRes.value.length == 0) {
                    skippedFailed++;
                    continue;
                }
                entries.add(new PasswordBackupCrypto.BackupEntry(
                        row.origin, row.formActionOrigin, row.httpRealm, row.username,
                        pwdRes.value, row.createdAt, row.updatedAt, row.lastUsedAt, row.timesUsed));
            }
        }
        final List<LoginExceptionEntity> rawExceptions = dao.getAllExceptions();
        final List<PasswordBackupCrypto.BackupException> exceptions = new ArrayList<>();
        if (rawExceptions != null) {
            for (LoginExceptionEntity ex : rawExceptions) {
                if (ex != null && ex.origin != null && !ex.origin.isEmpty()) {
                    exceptions.add(new PasswordBackupCrypto.BackupException(
                            ex.origin, ex.createdAt));
                }
            }
        }
        return VaultResult.ok(new ExportBundle(
                new PasswordBackupCrypto.BackupPayload(entries, exceptions, System.currentTimeMillis()),
                skippedLegacy,
                skippedFailed));
    }

    void importEntriesAsync(
            List<PasswordBackupCrypto.BackupEntry> entries,
            List<PasswordBackupCrypto.BackupException> exceptions,
            DuplicateStrategy strategy,
            Callback<ImportSummary> callback) {
        executor.execute(() -> {
            try {
                final VaultResult<ImportSummary> res =
                        importEntriesSync(entries, exceptions, strategy);
                if (callback != null) callback.onComplete(res);
            } finally {
                if (entries != null) {
                    for (PasswordBackupCrypto.BackupEntry e : entries) {
                        if (e != null) e.wipe();
                    }
                }
            }
        });
    }

    @WorkerThread
    VaultResult<ImportSummary> importEntriesSync(
            List<PasswordBackupCrypto.BackupEntry> entries,
            List<PasswordBackupCrypto.BackupException> exceptions,
            DuplicateStrategy strategy) {
        if (!crypto.isDeviceSecure()) {
            return VaultResult.fail(PasswordVaultCrypto.VaultStatus.DEVICE_NOT_SECURE);
        }
        final DuplicateStrategy mode = strategy == null ? DuplicateStrategy.SKIP : strategy;
        int imported = 0;
        int updated = 0;
        int skipped = 0;
        int failed = 0;
        int exceptionsAdded = 0;
        final long now = System.currentTimeMillis();

        if (entries != null) {
            for (PasswordBackupCrypto.BackupEntry e : entries) {
                if (e == null || e.password == null || e.password.length == 0) {
                    failed++;
                    continue;
                }
                final String origin = LoginOrigin.normalizeOrigin(e.origin);
                if (origin.isEmpty()) {
                    failed++;
                    continue;
                }
                final String formAction = LoginOrigin.normalizeFormActionOrigin(e.formActionOrigin);
                final String realm = LoginOrigin.normalizeRealm(e.httpRealm);
                final String safeUser = e.username == null ? "" : e.username;

                final LoginEntity existing = dao.findExact(origin, realm, safeUser);
                if (existing != null && mode == DuplicateStrategy.SKIP) {
                    skipped++;
                    continue;
                }
                final PasswordVaultCrypto.CryptoResult<byte[]> encrypted =
                        crypto.encryptPassword(origin, realm, safeUser, e.password);
                if (!encrypted.isOk() || encrypted.value == null) {
                    failed++;
                    continue;
                }
                if (existing != null) {
                    final String preservedFormAction = formAction.isEmpty()
                            ? existing.formActionOrigin : formAction;
                    dao.updateCiphertext(existing.id, preservedFormAction, encrypted.value,
                            e.updatedAt > 0 ? e.updatedAt : now);
                    updated++;
                } else {
                    final long createdAt = e.createdAt > 0 ? e.createdAt : now;
                    final long updatedAt = e.updatedAt > 0 ? e.updatedAt : createdAt;
                    dao.insert(new LoginEntity(
                            UUID.randomUUID().toString(), origin, formAction, realm, safeUser,
                            encrypted.value, createdAt, updatedAt,
                            Math.max(0L, e.lastUsedAt), Math.max(0, e.timesUsed)));
                    imported++;
                }
            }
        }

        if (exceptions != null) {
            for (PasswordBackupCrypto.BackupException ex : exceptions) {
                if (ex == null) continue;
                final String origin = LoginOrigin.normalizeExceptionOrigin(ex.origin);
                if (origin.isEmpty() || dao.isExceptionOrigin(origin)) continue;
                dao.insertException(new LoginExceptionEntity(
                        origin, ex.createdAt > 0 ? ex.createdAt : now));
                exceptionsAdded++;
            }
        }

        return VaultResult.ok(new ImportSummary(imported, updated, skipped, exceptionsAdded, failed));
    }

    static void wipeAll(List<DecryptedLogin> logins) {
        if (logins == null) return;
        for (DecryptedLogin l : logins) {
            if (l != null) l.wipe();
        }
    }
}
