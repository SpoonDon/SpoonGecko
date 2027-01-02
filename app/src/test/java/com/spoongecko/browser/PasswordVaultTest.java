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
    public void crypto_v3SurvivesLockScreenResetWhileRequiringLockPresenceAndGateProof() {
        assertNull(PasswordVaultCrypto.unpackEnvelope(null));
        assertNull(PasswordVaultCrypto.unpackEnvelope(new byte[]{3, 0, 1}));

        final char[] secret = "s3cr3t-p@ssw0rd!".toCharArray();

        // Saving uses v3 RSA public key even while gate auth is locked.
        backend.requireAuthError = true;
        final PasswordVaultCrypto.CryptoResult<byte[]> enc =
                crypto.encryptPassword("https://example.com", "", "alice", secret);
        assertTrue(enc.isOk());
        assertNotNull(enc.value);
        assertEquals(PasswordVaultCrypto.ENVELOPE_VERSION_V3, enc.value[0]);
        assertFalse(PasswordVaultCrypto.requiresLegacyDirectCipher(enc.value));

        // Gate auth fails closed while unauthenticated.
        assertEquals(PasswordVaultCrypto.VaultStatus.AUTH_REQUIRED, crypto.initGateCipher().status);
        backend.requireAuthError = false;

        // Disabling screen lock locks everything (DEVICE_NOT_SECURE).
        backend.deviceSecure = false;
        assertEquals(PasswordVaultCrypto.VaultStatus.DEVICE_NOT_SECURE,
                crypto.encryptPassword("https://example.com", "", "alice", secret).status);
        assertEquals(PasswordVaultCrypto.VaultStatus.DEVICE_NOT_SECURE,
                crypto.initGateCipher().status);
        assertEquals(PasswordVaultCrypto.VaultStatus.DEVICE_NOT_SECURE,
                crypto.initDecryptCipher(enc.value).status);

        // Simulate Android OS wiping the auth-bound gate key when the lock screen was removed,
        // then the user re-enabling a screen lock: gate key regenerates and v3 login still decrypts!
        backend.gateKey = null;
        backend.legacyV2RsaPair = null; // OS wipes auth-bound v2 key on lock removal too.
        backend.deviceSecure = true;
        final PasswordVaultCrypto.CryptoResult<Cipher> regeneratedGate = crypto.initGateCipher();
        assertTrue(regeneratedGate.isOk());
        assertTrue(crypto.verifyGateCipher(regeneratedGate.value));

        // Missing/null Cipher must fail closed.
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

        // Mutating ciphertext or wrapped DEK bytes must fail verification.
        final byte[] tampered = enc.value.clone();
        tampered[tampered.length - 1] ^= 0x01;
        assertEquals(PasswordVaultCrypto.VaultStatus.TAMPERED,
                decryptHelper("https://example.com", "", "alice", tampered).status);
        final byte[] tamperedDek = enc.value.clone();
        tamperedDek[10] ^= 0x01;
        assertEquals(PasswordVaultCrypto.VaultStatus.TAMPERED,
                decryptHelper("https://example.com", "", "alice", tamperedDek).status);

        // Buffer zeroization.
        final byte[] b = {1, 2, 3};
        PasswordVaultCrypto.wipe(b);
        assertArrayEquals(new byte[]{0, 0, 0}, b);
        PasswordVaultCrypto.wipe(dec.value);
        for (char c : dec.value) assertEquals('\0', c);
    }

    @Test
    public void crypto_legacyV1AndV2EnvelopesStillDecrypt() throws Exception {
        // Legacy v1
        final byte[] iv1 = new byte[12];
        new SecureRandom().nextBytes(iv1);
        final byte[] aad1 = PasswordVaultCrypto.buildAad(
                "https://legacy1.example", "", "bob", PasswordVaultCrypto.ENVELOPE_VERSION_V1);
        final Cipher aes1 = Cipher.getInstance("AES/GCM/NoPadding");
        aes1.init(Cipher.ENCRYPT_MODE, backend.legacyV1Key, new GCMParameterSpec(128, iv1));
        aes1.updateAAD(aad1);
        final byte[] ct1 = aes1.doFinal("legacy-v1-pw".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        final byte[] v1Env = PasswordVaultCrypto.packV1Envelope(iv1, ct1);
        assertTrue(PasswordVaultCrypto.requiresLegacyDirectCipher(v1Env));
        final PasswordVaultCrypto.CryptoResult<char[]> dec1 =
                decryptHelper("https://legacy1.example", "", "bob", v1Env);
        assertTrue(dec1.isOk());
        assertArrayEquals("legacy-v1-pw".toCharArray(), dec1.value);
        PasswordVaultCrypto.wipe(dec1.value);

        // Legacy v2
        final byte[] dek = new byte[32];
        final byte[] iv2 = new byte[12];
        new SecureRandom().nextBytes(dek);
        new SecureRandom().nextBytes(iv2);
        final Cipher aes2 = Cipher.getInstance("AES/GCM/NoPadding");
        aes2.init(Cipher.ENCRYPT_MODE, new javax.crypto.spec.SecretKeySpec(dek, "AES"),
                new GCMParameterSpec(128, iv2));
        aes2.updateAAD(PasswordVaultCrypto.buildAad(
                "https://legacy2.example", "", "eve", PasswordVaultCrypto.ENVELOPE_VERSION_V2));
        final byte[] ct2 = aes2.doFinal("legacy-v2-pw".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        final Cipher rsa2 = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
        rsa2.init(Cipher.ENCRYPT_MODE, backend.legacyV2RsaPair.getPublic(), PasswordVaultCrypto.OAEP_SPEC);
        final byte[] v2Env = PasswordVaultCrypto.packHybridEnvelope(
                PasswordVaultCrypto.ENVELOPE_VERSION_V2, rsa2.doFinal(dek), iv2, ct2);
        assertTrue(PasswordVaultCrypto.requiresLegacyDirectCipher(v2Env));
        final PasswordVaultCrypto.CryptoResult<char[]> dec2 =
                decryptHelper("https://legacy2.example", "", "eve", v2Env);
        assertTrue(dec2.isOk());
        assertArrayEquals("legacy-v2-pw".toCharArray(), dec2.value);
        PasswordVaultCrypto.wipe(dec2.value);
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

        // Update existing credential updates ciphertext in place and preserves GUID.
        final PasswordVaultRepository.VaultResult<String> updated = repo.saveOrUpdateSync(
                "https://bank.example:443", null, "", "alice", "second-pw".toCharArray(), false);
        assertTrue(updated.isOk());
        assertEquals(saved.value, updated.value);
        assertEquals(1, db.loginDao().countAll());

        final List<LoginEntity> matchedHttps = repo.findRowsForOriginSync("https://bank.example/dashboard");
        assertEquals(1, matchedHttps.size());
        final PasswordVaultRepository.VaultResult<PasswordVaultRepository.DecryptedLogin> dec =
                decryptRowViaGate(matchedHttps.get(0).id);
        assertTrue(dec.isOk());
        assertArrayEquals("second-pw".toCharArray(), dec.value.password);
        dec.value.wipe();

        // Missing/null auth cipher must fail closed even for v3 entries.
        final PasswordVaultRepository.VaultResult<PasswordVaultRepository.DecryptRequest> req =
                repo.prepareDecryptCipherSync(matchedHttps.get(0).id);
        assertTrue(req.isOk());
        assertTrue(req.value.useGateAuth);
        assertEquals(PasswordVaultCrypto.VaultStatus.INVALID_INPUT,
                repo.finishDecryptWithAuthCipherSync(null, req.value).status);

        // Disabling lock screen prevents decrypting saved entries, re-enabling restores access.
        backend.deviceSecure = false;
        assertEquals(PasswordVaultCrypto.VaultStatus.DEVICE_NOT_SECURE,
                repo.prepareDecryptCipherSync(matchedHttps.get(0).id).status);
        backend.gateKey = null; // Simulate OS wiping auth-bound gate key.
        backend.deviceSecure = true;
        final PasswordVaultRepository.VaultResult<PasswordVaultRepository.DecryptedLogin> restored =
                decryptRowViaGate(matchedHttps.get(0).id);
        assertTrue(restored.isOk());
        assertArrayEquals("second-pw".toCharArray(), restored.value.password);
        restored.value.wipe();

        // Row-swap attack: copying row A ciphertext into row B must fail GCM AAD check.
        assertTrue(repo.saveOrUpdateSync(
                "https://other.example", null, "", "bob", "bob-pw".toCharArray(), false).isOk());
        final LoginEntity aliceRow = db.loginDao().findExact("https://bank.example", "", "alice");
        final LoginEntity bobRow = db.loginDao().findExact("https://other.example", "", "bob");
        db.loginDao().updateCiphertext(bobRow.id, "", aliceRow.passwordCiphertext, System.currentTimeMillis());
        assertEquals(PasswordVaultCrypto.VaultStatus.TAMPERED, decryptRowViaGate(bobRow.id).status);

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
                        callback.onAuthenticated(req.value, req.value.cipher);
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

        // Save enabled -> encrypts and persists immediately even while gate auth is locked.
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

        // Autofill ON + unlocked gate cipher -> returns entry on another origin, survives lock reset.
        final Autocomplete.LoginEntry other = new Autocomplete.LoginEntry.Builder()
                .origin("https://unlock.example")
                .username("carol")
                .password("pw-unlock")
                .build();
        delegate.onLoginSave(other);
        backend.deviceSecure = false;
        assertEquals(0, valueOf(delegate.onLoginFetch("https://unlock.example")).length);
        backend.gateKey = null;
        backend.deviceSecure = true;

        shouldApprove.set(true);
        final Autocomplete.LoginEntry[] fetched = valueOf(delegate.onLoginFetch("unlock.example"));
        assertEquals(1, fetched.length);
        assertEquals("carol", fetched[0].username);
        assertEquals("pw-unlock", fetched[0].password);
        assertEquals(0, valueOf(delegate.onLoginFetch()).length);
        assertEquals(2, promptCount.get());

        // Default delegate with no foreground Activity attached fails closed.
        final PasswordAutocompleteDelegate unhosted = new PasswordAutocompleteDelegate(ctx, repo);
        assertEquals(0, valueOf(unhosted.onLoginFetch("unlock.example")).length);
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

        assertFalse(repo.updateByIdSync(
                alice.id, "https://alpha.example", "", "", "bob", "pw-new".toCharArray()).isOk());
        final PasswordVaultRepository.VaultResult<PasswordVaultRepository.DecryptedLogin> stillAlice =
                decryptRowViaGate(alice.id);
        assertTrue(stillAlice.isOk());
        assertEquals("alice", stillAlice.value.username);
        assertArrayEquals("pw-1".toCharArray(), stillAlice.value.password);
        stillAlice.value.wipe();

        assertTrue(repo.updateByIdSync(
                alice.id, "https://beta.example:8443/login", "", "",
                "alice2", "pw-updated".toCharArray()).isOk());
        final PasswordVaultRepository.VaultResult<PasswordVaultRepository.DecryptedLogin> updated =
                decryptRowViaGate(alice.id);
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
                        callback.onAuthenticated(req.value, req.value.cipher);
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

        assertEquals(0, valueOf(delegate.onLoginFetch("evil-example.com")).length);
        assertEquals(0, prompts.get());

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

    private PasswordVaultRepository.VaultResult<PasswordVaultRepository.DecryptedLogin> decryptRowViaGate(long id) {
        final PasswordVaultRepository.VaultResult<PasswordVaultRepository.DecryptRequest> req =
                repo.prepareDecryptCipherSync(id);
        if (!req.isOk()) return PasswordVaultRepository.VaultResult.fail(req.status);
        return repo.finishDecryptWithAuthCipherSync(req.value.cipher, req.value);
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
        private KeyPair v3RsaPair;
        KeyPair legacyV2RsaPair;
        SecretKey legacyV1Key;
        SecretKey gateKey;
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
            v3RsaPair = rsaGen.generateKeyPair();
            legacyV2RsaPair = rsaGen.generateKeyPair();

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
            if (v3RsaPair == null) {
                final KeyPairGenerator rsaGen = KeyPairGenerator.getInstance("RSA");
                rsaGen.initialize(2048);
                v3RsaPair = rsaGen.generateKeyPair();
            }
            final Cipher rsa = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
            rsa.init(Cipher.ENCRYPT_MODE, v3RsaPair.getPublic(), PasswordVaultCrypto.OAEP_SPEC);
            return rsa.doFinal(dekBytes);
        }

        @Override
        public Cipher initDecryptCipher(byte envelopeVersion, byte[] iv)
                throws GeneralSecurityException {
            if (keyInvalidatedError) throw new KeyPermanentlyInvalidatedException();
            if (envelopeVersion == PasswordVaultCrypto.ENVELOPE_VERSION_V1) {
                if (requireAuthError) throw new UserNotAuthenticatedException();
                if (legacyV1Key == null) throw new KeyPermanentlyInvalidatedException();
                final Cipher aes = Cipher.getInstance("AES/GCM/NoPadding");
                aes.init(Cipher.DECRYPT_MODE, legacyV1Key, new GCMParameterSpec(128, iv));
                return aes;
            }
            if (envelopeVersion == PasswordVaultCrypto.ENVELOPE_VERSION_V2) {
                if (requireAuthError) throw new UserNotAuthenticatedException();
                if (legacyV2RsaPair == null) throw new KeyPermanentlyInvalidatedException();
                final Cipher rsa = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
                rsa.init(Cipher.DECRYPT_MODE, legacyV2RsaPair.getPrivate(), PasswordVaultCrypto.OAEP_SPEC);
                return rsa;
            }
            if (v3RsaPair == null) throw new KeyPermanentlyInvalidatedException();
            final Cipher rsa = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
            rsa.init(Cipher.DECRYPT_MODE, v3RsaPair.getPrivate(), PasswordVaultCrypto.OAEP_SPEC);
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
            v3RsaPair = null;
            legacyV2RsaPair = null;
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
