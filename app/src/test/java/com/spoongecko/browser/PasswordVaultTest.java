package com.spoongecko.browser;

import android.content.Context;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.UserNotAuthenticatedException;
import android.view.View;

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
import java.security.KeyPair;
import java.security.KeyPairGenerator;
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
    public void crypto_v2SavesWithoutAuthAndDecryptRequiresCipher() {
        assertNull(PasswordVaultCrypto.unpackEnvelope(null));
        assertNull(PasswordVaultCrypto.unpackEnvelope(new byte[]{2, 0, 1}));

        final char[] secret = "s3cr3t-p@ssw0rd!".toCharArray();

        // Saving uses the v2 RSA public key so it succeeds even when private-key auth is locked.
        backend.requireAuthError = true;
        final PasswordVaultCrypto.CryptoResult<byte[]> enc =
                crypto.encryptPassword("https://example.com", "", "alice", secret);
        assertTrue(enc.isOk());
        assertNotNull(enc.value);
        assertEquals(PasswordVaultCrypto.ENVELOPE_VERSION_V2, enc.value[0]);

        // Decryption MUST fail closed while unauthenticated.
        assertEquals(PasswordVaultCrypto.VaultStatus.AUTH_REQUIRED,
                crypto.initDecryptCipher(enc.value).status);
        backend.requireAuthError = false;

        // Missing/null Cipher from an unauthenticated callback must fail closed.
        assertEquals(PasswordVaultCrypto.VaultStatus.INVALID_INPUT,
                crypto.decryptWithCipher(null, "https://example.com", "", "alice", enc.value).status);

        final PasswordVaultCrypto.CryptoResult<char[]> dec =
                decryptHelper("https://example.com", "", "alice", enc.value);
        assertTrue(dec.isOk());
        assertArrayEquals(secret, dec.value);

        // Changing origin, realm, or username must fail GCM AAD authentication.
        assertEquals(PasswordVaultCrypto.VaultStatus.TAMPERED,
                decryptHelper("http://example.com", "", "alice", enc.value).status);
        assertEquals(PasswordVaultCrypto.VaultStatus.TAMPERED,
                decryptHelper("https://example.com", "realm", "alice", enc.value).status);
        assertEquals(PasswordVaultCrypto.VaultStatus.TAMPERED,
                decryptHelper("https://example.com", "", "bob", enc.value).status);

        // Mutating ciphertext bytes must fail GCM tag verification.
        final byte[] tampered = enc.value.clone();
        tampered[tampered.length - 1] ^= 0x01;
        assertEquals(PasswordVaultCrypto.VaultStatus.TAMPERED,
                decryptHelper("https://example.com", "", "alice", tampered).status);

        // Mutating wrapped DEK bytes must fail RSA-OAEP unwrapping.
        final byte[] tamperedDek = enc.value.clone();
        tamperedDek[10] ^= 0x01;
        assertEquals(PasswordVaultCrypto.VaultStatus.TAMPERED,
                decryptHelper("https://example.com", "", "alice", tamperedDek).status);

        // Fail-closed states.
        backend.deviceSecure = false;
        assertEquals(PasswordVaultCrypto.VaultStatus.DEVICE_NOT_SECURE,
                crypto.encryptPassword("https://example.com", "", "alice", secret).status);
        assertEquals(PasswordVaultCrypto.VaultStatus.DEVICE_NOT_SECURE,
                crypto.initDecryptCipher(enc.value).status);
        backend.deviceSecure = true;

        backend.keyInvalidatedError = true;
        assertEquals(PasswordVaultCrypto.VaultStatus.KEY_INVALIDATED,
                crypto.initDecryptCipher(enc.value).status);
        backend.keyInvalidatedError = false;

        // Buffer zeroization.
        final byte[] b = {1, 2, 3};
        PasswordVaultCrypto.wipe(b);
        assertArrayEquals(new byte[]{0, 0, 0}, b);
        PasswordVaultCrypto.wipe(dec.value);
        for (char c : dec.value) assertEquals('\0', c);
    }

    @Test
    public void crypto_legacyV1EnvelopeStillDecrypts() throws Exception {
        final byte[] iv = new byte[12];
        new SecureRandom().nextBytes(iv);
        final byte[] aad = PasswordVaultCrypto.buildAad(
                "https://legacy.example", "", "bob", PasswordVaultCrypto.ENVELOPE_VERSION_V1);
        final Cipher aes = Cipher.getInstance("AES/GCM/NoPadding");
        aes.init(Cipher.ENCRYPT_MODE, backend.legacyV1Key, new GCMParameterSpec(128, iv));
        aes.updateAAD(aad);
        final byte[] ct = aes.doFinal("legacy-pw".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        final byte[] v1Env = PasswordVaultCrypto.packV1Envelope(iv, ct);

        final PasswordVaultCrypto.CryptoResult<char[]> dec =
                decryptHelper("https://legacy.example", "", "bob", v1Env);
        assertTrue(dec.isOk());
        assertArrayEquals("legacy-pw".toCharArray(), dec.value);
        PasswordVaultCrypto.wipe(dec.value);
    }

    @Test
    public void crypto_gateCipherVerifiesAndRejectsNull() {
        assertFalse(crypto.verifyGateCipher(null));
        final PasswordVaultCrypto.CryptoResult<Cipher> gateCipher = crypto.initGateCipher();
        assertTrue(gateCipher.isOk());
        assertNotNull(gateCipher.value);
        assertTrue(crypto.verifyGateCipher(gateCipher.value));

        backend.deviceSecure = false;
        assertEquals(PasswordVaultCrypto.VaultStatus.DEVICE_NOT_SECURE,
                crypto.initGateCipher().status);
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

        final List<LoginEntity> matchedHttps = repo.findRowsForOriginSync("https://bank.example/dashboard");
        assertEquals(1, matchedHttps.size());
        final PasswordVaultRepository.VaultResult<PasswordVaultRepository.DecryptedLogin> dec =
                decryptRow(matchedHttps.get(0).id);
        assertTrue(dec.isOk());
        assertArrayEquals("second-pw".toCharArray(), dec.value.password);
        dec.value.wipe();

        // http:// and different port must receive zero credentials.
        assertTrue(repo.findRowsForOriginSync("http://bank.example/login").isEmpty());
        assertTrue(repo.findRowsForOriginSync("https://bank.example:8443/login").isEmpty());

        // Row-swap attack: copying row A ciphertext into row B must fail GCM AAD check.
        assertTrue(repo.saveOrUpdateSync(
                "https://other.example", null, "", "bob", "bob-pw".toCharArray(), false).isOk());
        final LoginEntity aliceRow = db.loginDao().findExact("https://bank.example", "", "alice");
        final LoginEntity bobRow = db.loginDao().findExact("https://other.example", "", "bob");
        db.loginDao().updateCiphertext(bobRow.id, "", aliceRow.passwordCiphertext, System.currentTimeMillis());
        assertEquals(PasswordVaultCrypto.VaultStatus.TAMPERED, decryptRow(bobRow.id).status);

        // Never-save exception blocks saving on that exact origin only.
        assertTrue(repo.addExceptionSync("https://nosave.example/login"));
        assertTrue(repo.isExceptionOriginSync("https://nosave.example:443"));
        assertFalse(repo.isExceptionOriginSync("https://nosave.example:8443"));
        assertFalse(repo.saveOrUpdateSync(
                "https://nosave.example", null, "", "eve", "pw".toCharArray(), false).isOk());

        // Full reset removes DB rows and deletes all encryption keys.
        assertEquals(PasswordVaultCrypto.VaultStatus.OK, repo.clearAllSync());
        assertEquals(0, db.loginDao().countAll());
        assertTrue(repo.getAllExceptionsSync().isEmpty());
        assertEquals(1, backend.deleteCount.get());
    }

    @Test
    public void delegate_defaultsOffSavesWithoutUnlockAndRequiresUnlockToAutofill() {
        assertFalse(BrowserSettings.isPasswordSaveEnabled(ctx));
        assertFalse(BrowserSettings.isPasswordAutofillEnabled(ctx));

        final AtomicBoolean shouldApprove = new AtomicBoolean(false);
        final AtomicInteger promptCount = new AtomicInteger(0);
        final PasswordAutocompleteDelegate delegate = new PasswordAutocompleteDelegate(
                ctx, repo, (origin, candidates, callback) -> {
                    promptCount.incrementAndGet();
                    if (!shouldApprove.get()) {
                        callback.onCancelled();
                        return;
                    }
                    final LoginEntity chosen = candidates.get(0);
                    final PasswordVaultRepository.VaultResult<PasswordVaultRepository.DecryptRequest> req =
                            repo.prepareDecryptCipherSync(chosen.id);
                    if (req.isOk()) {
                        callback.onAuthenticated(req.value.row, req.value.cipher);
                    } else {
                        callback.onCancelled();
                    }
                });

        final Autocomplete.LoginEntry entry = new Autocomplete.LoginEntry.Builder()
                .origin("https://example.com")
                .username("alice")
                .password("secret-123")
                .build();

        // While default OFF, saving does nothing and fetching returns empty without prompting.
        delegate.onLoginSave(entry);
        assertEquals(0, db.loginDao().countAll());
        assertEquals(0, valueOf(delegate.onLoginFetch("https://example.com")).length);
        assertEquals(0, promptCount.get());

        // Save enabled -> encrypts and persists immediately even while private-key auth is locked.
        BrowserSettings.setPasswordSaveEnabled(ctx, true);
        backend.requireAuthError = true;
        delegate.onLoginSave(entry);
        assertEquals(1, db.loginDao().countAll());
        backend.requireAuthError = false;

        // Autofill still OFF -> returns empty without prompting (yields completely to extensions).
        assertEquals(0, valueOf(delegate.onLoginFetch("https://example.com")).length);
        assertEquals(0, promptCount.get());

        // Autofill ON + cancelled unlock -> fails closed and engages short cooldown.
        BrowserSettings.setPasswordAutofillEnabled(ctx, true);
        assertEquals(0, valueOf(delegate.onLoginFetch("https://example.com")).length);
        assertEquals(1, promptCount.get());
        assertEquals(0, valueOf(delegate.onLoginFetch("https://example.com")).length);
        assertEquals(1, promptCount.get());

        // Autofill ON + unlocked CryptoObject cipher -> returns entry on another origin, never bulk-dumps.
        final Autocomplete.LoginEntry other = new Autocomplete.LoginEntry.Builder()
                .origin("https://unlock.example")
                .username("carol")
                .password("pw-unlock")
                .build();
        delegate.onLoginSave(other);
        shouldApprove.set(true);
        final Autocomplete.LoginEntry[] fetched = valueOf(delegate.onLoginFetch("https://unlock.example"));
        assertEquals(1, fetched.length);
        assertEquals("carol", fetched[0].username);
        assertEquals("pw-unlock", fetched[0].password);
        assertEquals(0, valueOf(delegate.onLoginFetch()).length);
        assertEquals(2, promptCount.get());

        // Default delegate with no foreground Activity attached fails closed.
        final PasswordAutocompleteDelegate unhosted = new PasswordAutocompleteDelegate(ctx, repo);
        assertEquals(0, valueOf(unhosted.onLoginFetch("https://unlock.example")).length);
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
                decryptRow(alice.id);
        assertTrue(stillAlice.isOk());
        assertEquals("alice", stillAlice.value.username);
        assertArrayEquals("pw-1".toCharArray(), stillAlice.value.password);
        stillAlice.value.wipe();

        // Editing origin, username, and password re-encrypts with matching AAD.
        assertTrue(repo.updateByIdSync(
                alice.id, "https://beta.example:8443/login", "", "",
                "alice2", "pw-updated".toCharArray()).isOk());
        final PasswordVaultRepository.VaultResult<PasswordVaultRepository.DecryptedLogin> updated =
                decryptRow(alice.id);
        assertTrue(updated.isOk());
        assertEquals("https://beta.example:8443", updated.value.origin);
        assertEquals("alice2", updated.value.username);
        assertArrayEquals("pw-updated".toCharArray(), updated.value.password);
        updated.value.wipe();
    }

    @Test
    public void passwordsActivity_setsFlagSecureAndStartsLocked() {
        final org.robolectric.android.controller.ActivityController<PasswordsActivity> ctrl =
                org.robolectric.Robolectric.buildActivity(PasswordsActivity.class).create();
        final PasswordsActivity activity = ctrl.get();
        final int flags = activity.getWindow().getAttributes().flags;
        assertTrue("PasswordsActivity must set FLAG_SECURE",
                (flags & android.view.WindowManager.LayoutParams.FLAG_SECURE) != 0);
        assertEquals(View.VISIBLE, activity.findViewById(R.id.passwords_locked_overlay).getVisibility());
        assertEquals(View.GONE, activity.findViewById(R.id.passwords_content).getVisibility());
        assertNotNull(activity.findViewById(R.id.passwords_toggles_section));
        ctrl.destroy();
    }

    @Test
    public void loginOrigin_matchesBareFetchDomainsSafely() {
        assertTrue(LoginOrigin.matchesFetchDomain("https://example.com", "example.com"));
        assertTrue(LoginOrigin.matchesFetchDomain("https://accounts.example.com", "example.com"));
        assertTrue(LoginOrigin.matchesFetchDomain("https://example.com:8443", "example.com:8443"));

        assertFalse(LoginOrigin.matchesFetchDomain("https://evil-example.com", "example.com"));
        assertFalse(LoginOrigin.matchesFetchDomain("https://example.com", "com"));
        assertFalse(LoginOrigin.matchesFetchDomain("https://example.com", "example.com:8443"));
        assertFalse(LoginOrigin.matchesFetchDomain("http://example.com", "https://example.com"));
        assertFalse(LoginOrigin.matchesFetchDomain("https://example.com", "bad/domain"));
        assertFalse(LoginOrigin.matchesFetchDomain("https://example.com", "user@example.com"));
    }

    @Test
    public void delegate_onLoginFetchMatchesBareGeckoViewDomain() {
        BrowserSettings.setPasswordSaveEnabled(ctx, true);
        BrowserSettings.setPasswordAutofillEnabled(ctx, true);

        final AtomicInteger prompts = new AtomicInteger(0);
        final PasswordAutocompleteDelegate delegate = new PasswordAutocompleteDelegate(
                ctx, repo, (origin, candidates, callback) -> {
                    prompts.incrementAndGet();
                    final LoginEntity chosen = candidates.get(0);
                    final PasswordVaultRepository.VaultResult<PasswordVaultRepository.DecryptRequest> req =
                            repo.prepareDecryptCipherSync(chosen.id);
                    if (req.isOk()) {
                        callback.onAuthenticated(req.value.row, req.value.cipher);
                    } else {
                        callback.onCancelled();
                    }
                });

        final Autocomplete.LoginEntry saved = new Autocomplete.LoginEntry.Builder()
                .origin("https://accounts.example.com")
                .username("alice")
                .password("sub-pw")
                .build();
        delegate.onLoginSave(saved);

        // Unrelated suffix domain must never prompt or match.
        assertEquals(0, valueOf(delegate.onLoginFetch("evil-example.com")).length);
        assertEquals(0, prompts.get());

        // GeckoView passes the bare domain ("example.com") with no scheme.
        final Autocomplete.LoginEntry[] matched = valueOf(delegate.onLoginFetch("example.com"));
        assertEquals(1, prompts.get());
        assertEquals(1, matched.length);
        assertEquals("https://accounts.example.com", matched[0].origin);
        assertEquals("alice", matched[0].username);
        assertEquals("sub-pw", matched[0].password);
    }

    private PasswordVaultCrypto.CryptoResult<char[]> decryptHelper(
            String origin, String realm, String username, byte[] envelope) {
        final PasswordVaultCrypto.CryptoResult<Cipher> cipher = crypto.initDecryptCipher(envelope);
        if (!cipher.isOk()) return PasswordVaultCrypto.CryptoResult.fail(cipher.status);
        return crypto.decryptWithCipher(cipher.value, origin, realm, username, envelope);
    }

    private PasswordVaultRepository.VaultResult<PasswordVaultRepository.DecryptedLogin> decryptRow(long id) {
        final PasswordVaultRepository.VaultResult<PasswordVaultRepository.DecryptRequest> req =
                repo.prepareDecryptCipherSync(id);
        if (!req.isOk()) return PasswordVaultRepository.VaultResult.fail(req.status);
        return repo.decryptWithCipherSync(req.value.cipher, req.value.row);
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
        private KeyPair rsaPair;
        SecretKey legacyV1Key;
        private SecretKey gateKey;
        boolean deviceSecure = true;
        boolean requireAuthError = false;
        boolean keyInvalidatedError = false;
        final AtomicInteger deleteCount = new AtomicInteger(0);

        InMemoryCipherBackend() throws GeneralSecurityException {
            generateKeys();
        }

        private void generateKeys() throws GeneralSecurityException {
            final KeyPairGenerator rsaGen = KeyPairGenerator.getInstance("RSA");
            rsaGen.initialize(2048);
            rsaPair = rsaGen.generateKeyPair();

            final KeyGenerator aesGen = KeyGenerator.getInstance("AES");
            aesGen.init(256);
            legacyV1Key = aesGen.generateKey();
            gateKey = aesGen.generateKey();
        }

        @Override
        public boolean isDeviceSecure() {
            return deviceSecure;
        }

        @Override
        public byte[] wrapDek(byte[] dekBytes) throws GeneralSecurityException {
            if (keyInvalidatedError) throw new KeyPermanentlyInvalidatedException();
            if (rsaPair == null) generateKeys();
            final Cipher rsa = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
            rsa.init(Cipher.ENCRYPT_MODE, rsaPair.getPublic(), PasswordVaultCrypto.OAEP_SPEC);
            return rsa.doFinal(dekBytes);
        }

        @Override
        public Cipher initDecryptCipher(byte envelopeVersion, byte[] iv)
                throws GeneralSecurityException {
            if (requireAuthError) throw new UserNotAuthenticatedException();
            if (keyInvalidatedError) throw new KeyPermanentlyInvalidatedException();
            if (envelopeVersion == PasswordVaultCrypto.ENVELOPE_VERSION_V1) {
                if (legacyV1Key == null) throw new KeyPermanentlyInvalidatedException();
                final Cipher aes = Cipher.getInstance("AES/GCM/NoPadding");
                aes.init(Cipher.DECRYPT_MODE, legacyV1Key, new GCMParameterSpec(128, iv));
                return aes;
            }
            if (rsaPair == null) throw new KeyPermanentlyInvalidatedException();
            final Cipher rsa = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
            rsa.init(Cipher.DECRYPT_MODE, rsaPair.getPrivate(), PasswordVaultCrypto.OAEP_SPEC);
            return rsa;
        }

        @Override
        public Cipher initGateCipher() throws GeneralSecurityException {
            if (requireAuthError) throw new UserNotAuthenticatedException();
            if (keyInvalidatedError) throw new KeyPermanentlyInvalidatedException();
            if (gateKey == null) {
                final KeyGenerator aesGen = KeyGenerator.getInstance("AES");
                aesGen.init(256);
                gateKey = aesGen.generateKey();
            }
            final Cipher aes = Cipher.getInstance("AES/GCM/NoPadding");
            aes.init(Cipher.ENCRYPT_MODE, gateKey);
            return aes;
        }

        @Override
        public void deleteKey() {
            deleteCount.incrementAndGet();
            rsaPair = null;
            legacyV1Key = null;
            gateKey = null;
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
