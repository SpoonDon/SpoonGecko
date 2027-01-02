package com.spoongecko.browser;

import android.content.Context;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.UserNotAuthenticatedException;

import androidx.room.Room;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mozilla.geckoview.Autocomplete;
import org.mozilla.geckoview.GeckoResult;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class PasswordVaultTest {

    private Context ctx;
    private LoginDatabase db;
    private InMemoryCipherBackend backend;
    private PasswordVaultCrypto crypto;
    private PasswordVaultRepository repo;
    private ExecutorService directExecutor;

    @Before
    public void setUp() throws Exception {
        ctx = RuntimeEnvironment.getApplication();
        ctx.getSharedPreferences(BrowserSettings.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().clear().commit();
        db = Room.inMemoryDatabaseBuilder(ctx, LoginDatabase.class)
                .allowMainThreadQueries()
                .build();
        backend = new InMemoryCipherBackend();
        crypto = new PasswordVaultCrypto(backend);
        directExecutor = new DirectExecutorService();
        repo = new PasswordVaultRepository(db.loginDao(), crypto, directExecutor);
    }

    @After
    public void tearDown() {
        db.close();
        ctx.getSharedPreferences(BrowserSettings.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().clear().commit();
    }

    @Test
    public void loginOrigin_normalizesAndStrictlyIsolatesOrigins() {
        assertEquals("https://example.com", LoginOrigin.normalizeOrigin("https://Example.COM:443/login"));
        assertEquals("https://example.com:8443", LoginOrigin.normalizeOrigin("https://Example.COM:8443/login"));
        assertEquals("http://example.com", LoginOrigin.normalizeOrigin("http://Example.COM:80/login"));
        assertEquals("https://[::1]:8443", LoginOrigin.normalizeOrigin("https://[::1]:8443/a"));
        assertEquals("https://[::1]", LoginOrigin.normalizeOrigin("https://[::1]:443/a"));

        assertEquals("", LoginOrigin.normalizeOrigin("http://user:pass@example.com/"));
        assertEquals("", LoginOrigin.normalizeOrigin("https://example.com:0/"));
        assertEquals("", LoginOrigin.normalizeOrigin("file:///sdcard/login.html"));
        assertEquals("", LoginOrigin.normalizeOrigin("data:text/html,hi"));
        assertEquals("", LoginOrigin.normalizeOrigin("blob:https://example.com/123"));
        assertEquals("", LoginOrigin.normalizeOrigin("javascript:alert(1)"));
        assertEquals("", LoginOrigin.normalizeOrigin("about:blank"));
        assertEquals("", LoginOrigin.normalizeOrigin("moz-extension://id/popup.html"));
        assertEquals("", LoginOrigin.normalizeOrigin("example.com"));

        assertTrue(LoginOrigin.canAutofillInto("https://example.com", "https://example.com:443/signin"));
        assertFalse(LoginOrigin.canAutofillInto("https://example.com", "http://example.com/signin"));
        assertFalse(LoginOrigin.canAutofillInto("https://example.com", "https://example.com:8443/signin"));
        assertFalse(LoginOrigin.canAutofillInto("https://example.com", "https://sub.example.com/signin"));

        assertTrue(LoginOrigin.canSaveFor("https://example.com/login", false));
        assertFalse(LoginOrigin.canSaveFor("https://example.com/login", true));
        assertFalse(LoginOrigin.canSaveFor("moz-extension://abc/page.html", false));
    }

    @Test
    public void crypto_roundTripTamperAndFailClosedStates() {
        assertNull(PasswordVaultCrypto.unpackEnvelope(null));
        assertNull(PasswordVaultCrypto.unpackEnvelope(new byte[]{1, 12, 0}));

        final char[] secret = "s3cr3t-p@ssw0rd!".toCharArray();
        final PasswordVaultCrypto.CryptoResult<byte[]> enc =
                crypto.encryptPassword("https://example.com", "", "alice", secret);
        assertTrue(enc.isOk());
        assertNotNull(enc.value);

        final PasswordVaultCrypto.CryptoResult<char[]> dec =
                crypto.decryptPassword("https://example.com", "", "alice", enc.value);
        assertTrue(dec.isOk());
        assertArrayEquals(secret, dec.value);

        // Changing origin, realm, or username must fail GCM AAD authentication.
        assertEquals(PasswordVaultCrypto.VaultStatus.TAMPERED,
                crypto.decryptPassword("http://example.com", "", "alice", enc.value).status);
        assertEquals(PasswordVaultCrypto.VaultStatus.TAMPERED,
                crypto.decryptPassword("https://example.com", "realm", "alice", enc.value).status);
        assertEquals(PasswordVaultCrypto.VaultStatus.TAMPERED,
                crypto.decryptPassword("https://example.com", "", "bob", enc.value).status);

        // Mutating ciphertext bytes must fail GCM tag verification.
        final byte[] tampered = enc.value.clone();
        tampered[tampered.length - 1] ^= 0x01;
        assertEquals(PasswordVaultCrypto.VaultStatus.TAMPERED,
                crypto.decryptPassword("https://example.com", "", "alice", tampered).status);

        // Fail-closed states.
        backend.deviceSecure = false;
        assertEquals(PasswordVaultCrypto.VaultStatus.DEVICE_NOT_SECURE,
                crypto.encryptPassword("https://example.com", "", "alice", secret).status);
        backend.deviceSecure = true;

        backend.requireAuthError = true;
        assertEquals(PasswordVaultCrypto.VaultStatus.AUTH_REQUIRED,
                crypto.decryptPassword("https://example.com", "", "alice", enc.value).status);
        backend.requireAuthError = false;

        backend.keyInvalidatedError = true;
        assertEquals(PasswordVaultCrypto.VaultStatus.KEY_INVALIDATED,
                crypto.decryptPassword("https://example.com", "", "alice", enc.value).status);

        // Buffer zeroization.
        final byte[] b = {1, 2, 3};
        PasswordVaultCrypto.wipe(b);
        assertArrayEquals(new byte[]{0, 0, 0}, b);
        PasswordVaultCrypto.wipe(dec.value);
        for (char c : dec.value) assertEquals('\0', c);
    }

    @Test
    public void repository_enforcesOriginIsolationPrivateBlockExceptionsAndRowSwapDetection() {
        // Private tabs must never save.
        assertFalse(repo.saveOrUpdateSync(
                "https://bank.example", null, "", "alice", "pw".toCharArray(), true).isOk());
        assertEquals(0, db.loginDao().countAll());

        // Save on https://bank.example and verify visible username summary.
        final PasswordVaultRepository.VaultResult<String> saved = repo.saveOrUpdateSync(
                "https://bank.example/login", "https://bank.example/auth", "",
                "alice", "first-pw".toCharArray(), false);
        assertTrue(saved.isOk());

        final List<LoginDao.LoginSummary> summaries = repo.listSummariesSync();
        assertEquals(1, summaries.size());
        assertEquals("https://bank.example", summaries.get(0).origin);
        assertEquals("alice", summaries.get(0).username);

        // Update existing credential updates ciphertext in place and preserves GUID.
        final PasswordVaultRepository.VaultResult<String> updated = repo.saveOrUpdateSync(
                "https://bank.example:443", null, "", "alice", "second-pw".toCharArray(), false);
        assertTrue(updated.isOk());
        assertEquals(saved.value, updated.value);
        assertEquals(1, db.loginDao().countAll());

        final PasswordVaultRepository.VaultResult<List<PasswordVaultRepository.DecryptedLogin>> fetchedHttps =
                repo.fetchDecryptedForOriginSync("https://bank.example/dashboard");
        assertTrue(fetchedHttps.isOk());
        assertEquals(1, fetchedHttps.value.size());
        assertArrayEquals("second-pw".toCharArray(), fetchedHttps.value.get(0).password);
        PasswordVaultRepository.wipeAll(fetchedHttps.value);

        // http:// and different port must receive zero credentials.
        assertTrue(repo.fetchDecryptedForOriginSync("http://bank.example/login").value.isEmpty());
        assertTrue(repo.fetchDecryptedForOriginSync("https://bank.example:8443/login").value.isEmpty());

        // Row-swap attack: copying row A ciphertext into row B must fail GCM AAD check.
        assertTrue(repo.saveOrUpdateSync(
                "https://other.example", null, "", "bob", "bob-pw".toCharArray(), false).isOk());
        final LoginEntity aliceRow = db.loginDao().findExact("https://bank.example", "", "alice");
        final LoginEntity bobRow = db.loginDao().findExact("https://other.example", "", "bob");
        db.loginDao().updateCiphertext(bobRow.id, "", aliceRow.passwordCiphertext, System.currentTimeMillis());
        assertEquals(PasswordVaultCrypto.VaultStatus.TAMPERED,
                repo.decryptByIdSync(bobRow.id).status);

        // Never-save exception blocks saving on that exact origin only.
        assertTrue(repo.addExceptionSync("https://nosave.example/login"));
        assertTrue(repo.isExceptionOriginSync("https://nosave.example:443"));
        assertFalse(repo.isExceptionOriginSync("https://nosave.example:8443"));
        assertFalse(repo.saveOrUpdateSync(
                "https://nosave.example", null, "", "eve", "pw".toCharArray(), false).isOk());

        // Full reset removes DB rows and deletes encryption key.
        assertEquals(PasswordVaultCrypto.VaultStatus.OK, repo.clearAllSync());
        assertEquals(0, db.loginDao().countAll());
        assertTrue(repo.getAllExceptionsSync().isEmpty());
        assertEquals(1, backend.deleteCount.get());
    }

    @Test
    public void delegate_defaultsOffAndFailsClosed() {
        assertFalse(BrowserSettings.isPasswordSaveEnabled(ctx));
        assertFalse(BrowserSettings.isPasswordAutofillEnabled(ctx));

        final PasswordAutocompleteDelegate delegate = new PasswordAutocompleteDelegate(ctx, repo);
        final Autocomplete.LoginEntry entry = new Autocomplete.LoginEntry.Builder()
                .origin("https://example.com")
                .username("alice")
                .password("secret-123")
                .build();

        // While default OFF, saving does nothing and fetching returns empty.
        delegate.onLoginSave(entry);
        assertEquals(0, db.loginDao().countAll());
        assertEquals(0, valueOf(delegate.onLoginFetch("https://example.com")).length);

        // Save enabled -> persists encrypted entry.
        BrowserSettings.setPasswordSaveEnabled(ctx, true);
        delegate.onLoginSave(entry);
        assertEquals(1, db.loginDao().countAll());

        // Autofill still OFF -> returns empty (yields completely to extensions).
        assertEquals(0, valueOf(delegate.onLoginFetch("https://example.com")).length);

        // Autofill ON -> returns matching login, never bulk-dumps via no-arg onLoginFetch().
        BrowserSettings.setPasswordAutofillEnabled(ctx, true);
        final Autocomplete.LoginEntry[] fetched = valueOf(delegate.onLoginFetch("https://example.com"));
        assertEquals(1, fetched.length);
        assertEquals("alice", fetched[0].username);
        assertEquals("secret-123", fetched[0].password);
        assertEquals(0, valueOf(delegate.onLoginFetch()).length);

        // Unauthenticated Keystore state -> fails closed with empty result.
        backend.requireAuthError = true;
        assertEquals(0, valueOf(delegate.onLoginFetch("https://example.com")).length);
    }

    @Test
    public void repository_updateByIdReencryptsWithNewAadAndBlocksDuplicates() {
        final PasswordVaultRepository.VaultResult<String> r1 = repo.saveOrUpdateSync(
                "https://alpha.example", null, "", "alice", "pw-1".toCharArray(), false);
        final PasswordVaultRepository.VaultResult<String> r2 = repo.saveOrUpdateSync(
                "https://alpha.example", null, "", "bob", "pw-2".toCharArray(), false);
        assertTrue(r1.isOk() && r2.isOk());

        final LoginEntity alice = db.loginDao().findExact("https://alpha.example", "", "alice");
        assertNotNull(alice);

        // Renaming alice -> bob must fail cleanly without altering either row.
        assertFalse(repo.updateByIdSync(
                alice.id, "https://alpha.example", "", "", "bob", "pw-new".toCharArray()).isOk());
        final PasswordVaultRepository.VaultResult<PasswordVaultRepository.DecryptedLogin> stillAlice =
                repo.decryptByIdSync(alice.id);
        assertTrue(stillAlice.isOk());
        assertEquals("alice", stillAlice.value.username);
        assertArrayEquals("pw-1".toCharArray(), stillAlice.value.password);
        stillAlice.value.wipe();

        // Editing origin, username, and password re-encrypts with matching AAD.
        assertTrue(repo.updateByIdSync(
                alice.id, "https://beta.example:8443/login", "", "",
                "alice2", "pw-updated".toCharArray()).isOk());
        final PasswordVaultRepository.VaultResult<PasswordVaultRepository.DecryptedLogin> updated =
                repo.decryptByIdSync(alice.id);
        assertTrue(updated.isOk());
        assertEquals("https://beta.example:8443", updated.value.origin);
        assertEquals("alice2", updated.value.username);
        assertArrayEquals("pw-updated".toCharArray(), updated.value.password);
        updated.value.wipe();
    }

    @Test
    public void passwordsActivity_setsFlagSecure() {
        final org.robolectric.android.controller.ActivityController<PasswordsActivity> ctrl =
                org.robolectric.Robolectric.buildActivity(PasswordsActivity.class).create();
        final PasswordsActivity activity = ctrl.get();
        final int flags = activity.getWindow().getAttributes().flags;
        assertTrue("PasswordsActivity must set FLAG_SECURE",
                (flags & android.view.WindowManager.LayoutParams.FLAG_SECURE) != 0);
        ctrl.destroy();
    }

    @Test
    public void cryptoObjectFlow_roundTripsAndRejectsMissingCipher() {
        final PasswordVaultCrypto.CryptoResult<javax.crypto.Cipher> encCipher =
                crypto.initEncryptCipher();
        assertTrue(encCipher.isOk());
        assertNotNull(encCipher.value);

        // Missing/null Cipher from an unauthenticated callback must fail closed.
        assertEquals(PasswordVaultCrypto.VaultStatus.INVALID_INPUT,
                crypto.encryptWithCipher(null, "https://example.com", "", "alice",
                        "pw".toCharArray()).status);

        final PasswordVaultRepository.VaultResult<String> saved = repo.saveOrUpdateWithCipherSync(
                encCipher.value, "https://example.com", null, "", "alice",
                "cipher-bound-pw".toCharArray(), false);
        assertTrue(saved.isOk());

        final LoginEntity row = db.loginDao().findExact("https://example.com", "", "alice");
        assertNotNull(row);
        final PasswordVaultCrypto.CryptoResult<javax.crypto.Cipher> decCipher =
                crypto.initDecryptCipher(row.passwordCiphertext);
        assertTrue(decCipher.isOk());
        final PasswordVaultCrypto.CryptoResult<char[]> decrypted =
                crypto.decryptWithCipher(decCipher.value, row.origin, row.httpRealm,
                        row.username, row.passwordCiphertext);
        assertTrue(decrypted.isOk());
        assertArrayEquals("cipher-bound-pw".toCharArray(), decrypted.value);
        PasswordVaultCrypto.wipe(decrypted.value);
    }

    private static Autocomplete.LoginEntry[] valueOf(GeckoResult<Autocomplete.LoginEntry[]> result) {
        final Autocomplete.LoginEntry[][] holder = new Autocomplete.LoginEntry[1][];
        final AtomicBoolean done = new AtomicBoolean(false);
        result.accept(v -> {
            holder[0] = v;
            done.set(true);
        });
        org.robolectric.shadows.ShadowLooper.idleMainLooper();
        assertTrue("Expected GeckoResult completion", done.get());
        return holder[0] == null ? new Autocomplete.LoginEntry[0] : holder[0];
    }

    private static final class InMemoryCipherBackend implements PasswordVaultCrypto.CipherBackend {
        private final SecureRandom rng = new SecureRandom();
        private SecretKey key;
        boolean deviceSecure = true;
        boolean requireAuthError = false;
        boolean keyInvalidatedError = false;
        final AtomicInteger deleteCount = new AtomicInteger(0);

        InMemoryCipherBackend() throws GeneralSecurityException {
            generateKey();
        }

        private void generateKey() throws GeneralSecurityException {
            final KeyGenerator gen = KeyGenerator.getInstance("AES");
            gen.init(256);
            key = gen.generateKey();
        }

        @Override
        public boolean isDeviceSecure() {
            return deviceSecure;
        }

        @Override
        public Cipher initEncryptCipher() throws GeneralSecurityException {
            if (requireAuthError) throw new UserNotAuthenticatedException();
            if (keyInvalidatedError) throw new KeyPermanentlyInvalidatedException();
            if (key == null) generateKey();
            final byte[] iv = new byte[12];
            rng.nextBytes(iv);
            final Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
            return cipher;
        }

        @Override
        public Cipher initDecryptCipher(byte[] iv) throws GeneralSecurityException {
            if (requireAuthError) throw new UserNotAuthenticatedException();
            if (keyInvalidatedError || key == null) throw new KeyPermanentlyInvalidatedException();
            final Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
            return cipher;
        }

        @Override
        public PasswordVaultCrypto.EncryptedPayload encrypt(byte[] plaintext, byte[] aad)
                throws GeneralSecurityException {
            final Cipher cipher = initEncryptCipher();
            if (aad != null && aad.length > 0) cipher.updateAAD(aad);
            return new PasswordVaultCrypto.EncryptedPayload(cipher.getIV(), cipher.doFinal(plaintext));
        }

        @Override
        public byte[] decrypt(byte[] iv, byte[] ciphertext, byte[] aad)
                throws GeneralSecurityException {
            final Cipher cipher = initDecryptCipher(iv);
            if (aad != null && aad.length > 0) cipher.updateAAD(aad);
            return cipher.doFinal(ciphertext);
        }

        @Override
        public void deleteKey() {
            deleteCount.incrementAndGet();
            key = null;
        }
    }

    private static final class DirectExecutorService extends AbstractExecutorService {
        private volatile boolean shutdown;

        @Override public void shutdown() { shutdown = true; }
        @Override public List<Runnable> shutdownNow() { shutdown = true; return List.of(); }
        @Override public boolean isShutdown() { return shutdown; }
        @Override public boolean isTerminated() { return shutdown; }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
        @Override public void execute(Runnable command) { command.run(); }
    }
}
