package com.spoongecko.browser;

import android.content.Context;

import androidx.room.Room;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class PasswordImportExportTest {

    private Context ctx;
    private LoginDatabase db;
    private TestCipherBackend backend;
    private PasswordVaultCrypto crypto;
    private PasswordVaultRepository repo;

    @Before
    public void setUp() throws Exception {
        ctx = RuntimeEnvironment.getApplication();
        db = Room.inMemoryDatabaseBuilder(ctx, LoginDatabase.class)
                .allowMainThreadQueries()
                .build();
        backend = new TestCipherBackend();
        crypto = new PasswordVaultCrypto(backend);
        repo = new PasswordVaultRepository(db.loginDao(), crypto, new DirectExecutor());
    }

    @After
    public void tearDown() {
        db.close();
    }

    @Test
    public void backup_roundTripPreservesLoginsAndExceptions() {
        final PasswordBackupCrypto.BackupPayload payload = new PasswordBackupCrypto.BackupPayload(
                Arrays.asList(
                        new PasswordBackupCrypto.BackupEntry(
                                "https://example.com", "https://auth.example.com", "main",
                                "alice@example.com", "P@ssw0rd!🔑".toCharArray(),
                                100L, 200L, 300L, 5),
                        new PasswordBackupCrypto.BackupEntry(
                                "http://localhost:8080", "", "",
                                "", "localpass".toCharArray(),
                                10L, 20L, 0L, 0)),
                Collections.singletonList(
                        new PasswordBackupCrypto.BackupException("https://never.example.com", 42L)),
                999L);

        final char[] pass = "StrongPassphrase!42".toCharArray();
        final PasswordBackupCrypto.BackupResult<byte[]> enc =
                PasswordBackupCrypto.encryptBackup(payload, pass, PasswordBackupCrypto.MIN_ITERATIONS);
        assertTrue(enc.isOk());
        assertNotNull(enc.value);
        assertTrue(PasswordBackupCrypto.looksLikeBackupEnvelope(enc.value));
        assertFalse(PasswordBackupCrypto.looksLikeBackupEnvelope(
                "url,username,password\nhttps://a.com,u,p".getBytes(StandardCharsets.UTF_8)));

        final PasswordBackupCrypto.BackupResult<PasswordBackupCrypto.BackupPayload> dec =
                PasswordBackupCrypto.decryptBackup(enc.value, pass);
        assertTrue(dec.isOk());
        assertNotNull(dec.value);
        assertEquals(2, dec.value.logins.size());
        assertEquals("https://example.com", dec.value.logins.get(0).origin);
        assertEquals("https://auth.example.com", dec.value.logins.get(0).formActionOrigin);
        assertEquals("main", dec.value.logins.get(0).httpRealm);
        assertEquals("alice@example.com", dec.value.logins.get(0).username);
        assertArrayEquals("P@ssw0rd!🔑".toCharArray(), dec.value.logins.get(0).password);
        assertEquals(5, dec.value.logins.get(0).timesUsed);
        assertEquals("", dec.value.logins.get(1).username);
        assertEquals(1, dec.value.exceptions.size());
        assertEquals("https://never.example.com", dec.value.exceptions.get(0).origin);
        dec.value.wipe();
        payload.wipe();
    }

    @Test
    public void backup_rejectsWrongPassphraseTamperedHeaderAndWeakPassphrase() throws Exception {
        final PasswordBackupCrypto.BackupPayload payload = new PasswordBackupCrypto.BackupPayload(
                Collections.singletonList(new PasswordBackupCrypto.BackupEntry(
                        "https://example.com", "", "", "alice", "secret".toCharArray(),
                        1L, 1L, 0L, 0)),
                Collections.emptyList(),
                1L);

        assertEquals(PasswordBackupCrypto.BackupStatus.INVALID_PASSPHRASE,
                PasswordBackupCrypto.encryptBackup(payload, "short".toCharArray()).status);

        final byte[] encrypted = PasswordBackupCrypto.encryptBackup(
                payload, "correct-horse-battery".toCharArray(),
                PasswordBackupCrypto.MIN_ITERATIONS).value;
        assertNotNull(encrypted);

        assertEquals(PasswordBackupCrypto.BackupStatus.WRONG_PASSPHRASE_OR_TAMPERED,
                PasswordBackupCrypto.decryptBackup(encrypted, "wrong-passphrase".toCharArray()).status);

        // Tamper AAD-authenticated iterations count
        final JSONObject env = new JSONObject(new String(encrypted, StandardCharsets.UTF_8));
        env.put("iterations", PasswordBackupCrypto.MIN_ITERATIONS + 1);
        final byte[] tamperedAad = env.toString().getBytes(StandardCharsets.UTF_8);
        assertEquals(PasswordBackupCrypto.BackupStatus.WRONG_PASSPHRASE_OR_TAMPERED,
                PasswordBackupCrypto.decryptBackup(
                        tamperedAad, "correct-horse-battery".toCharArray()).status);

        // Out-of-range iterations rejected before key derivation
        env.put("iterations", 1000);
        final byte[] weakIter = env.toString().getBytes(StandardCharsets.UTF_8);
        assertEquals(PasswordBackupCrypto.BackupStatus.INVALID_FILE,
                PasswordBackupCrypto.decryptBackup(
                        weakIter, "correct-horse-battery".toCharArray()).status);

        payload.wipe();
    }

    @Test
    public void csv_parsesFirefoxChromeSafariBitwardenAndLastPassFormats() {
        final String firefox = "\uFEFF\"url\",\"username\",\"password\",\"httpRealm\",\"formActionOrigin\",\"guid\",\"timeCreated\"\r\n"
                + "\"https://example.com\",\"alice\",\"p,a\"\"ss\",\"realm1\",\"https://auth.example.com\",\"g1\",\"100\"\r\n";
        final PasswordCsvParser.ParseResult ff = PasswordCsvParser.parseText(firefox);
        assertEquals(PasswordCsvParser.ParseStatus.OK, ff.status);
        assertEquals("Firefox CSV", ff.detectedFormat);
        assertEquals(1, ff.entries.size());
        assertEquals("https://example.com", ff.entries.get(0).origin);
        assertEquals("realm1", ff.entries.get(0).httpRealm);
        assertArrayEquals("p,a\"ss".toCharArray(), ff.entries.get(0).password);
        ff.wipe();

        final String chrome = "name,url,username,password,note\n"
                + "GitHub,https://github.com/login,octo,ghp_123,my note\n"
                + "AndroidApp,android://hash@com.example.app,u,p,\n";
        final PasswordCsvParser.ParseResult ch = PasswordCsvParser.parseText(chrome);
        assertEquals(PasswordCsvParser.ParseStatus.OK, ch.status);
        assertEquals("Chrome / Chromium CSV", ch.detectedFormat);
        assertEquals(1, ch.entries.size());
        assertEquals("https://github.com", ch.entries.get(0).origin);
        assertEquals(1, ch.skippedInvalid);
        ch.wipe();

        final String safari = "Title,URL,Username,Password,Notes,OTPAuth\n"
                + "Apple,https://appleid.apple.com,user@icloud.com,s3cr3t,,\n";
        final PasswordCsvParser.ParseResult sf = PasswordCsvParser.parseText(safari);
        assertEquals("Safari / iCloud CSV", sf.detectedFormat);
        assertEquals(1, sf.entries.size());
        sf.wipe();

        final String bitwarden = "folder,favorite,type,name,notes,fields,reprompt,login_uri,login_username,login_password,login_totp\n"
                + ",,login,Mail,,\"\",0,\"https://mail.example.com\",bob,pw1,\n"
                + ",,card,Visa,,\"\",0,,, ,\n"
                + ",,note,SecretNote,\"hello\",\"\",0,,,,\n";
        final PasswordCsvParser.ParseResult bw = PasswordCsvParser.parseText(bitwarden);
        assertEquals("Bitwarden CSV", bw.detectedFormat);
        assertEquals(1, bw.entries.size());
        assertEquals(2, bw.skippedNonLogin);
        bw.wipe();

        final String lastpass = "url,username,password,totp,extra,name,grouping,fav\n"
                + "http://sn,,note-body,,extra,My Note,Notes,0\n"
                + "https://news.example.com,reader,newsPw,,\"line1\nline2\",News,Media,0\n";
        final PasswordCsvParser.ParseResult lp = PasswordCsvParser.parseText(lastpass);
        assertEquals("LastPass CSV", lp.detectedFormat);
        assertEquals(1, lp.entries.size());
        assertEquals(1, lp.skippedNonLogin);
        lp.wipe();
    }

    @Test
    public void csv_parsesDashlaneProtonRoboFormKeepassSemicolonTsvAndUtf16() {
        final String dashlane = "username,username2,username3,title,password,note,url,category\n"
                + ",backup@example.com,,Site,dlPass,,example.org,\n";
        final PasswordCsvParser.ParseResult dl = PasswordCsvParser.parseText(dashlane);
        assertEquals("Dashlane CSV", dl.detectedFormat);
        assertEquals(1, dl.entries.size());
        assertEquals("https://example.org", dl.entries.get(0).origin);
        assertEquals("backup@example.com", dl.entries.get(0).username);
        dl.wipe();

        final String proton = "name,url,email,username,password,note,totp,vault\n"
                + "Site,\"android://pkg;https://portal.example.com/login\",me@pm.me,,ppPass,,,Personal\n";
        final PasswordCsvParser.ParseResult pr = PasswordCsvParser.parseText(proton);
        assertEquals("Proton Pass CSV", pr.detectedFormat);
        assertEquals(1, pr.entries.size());
        assertEquals("https://portal.example.com", pr.entries.get(0).origin);
        assertEquals("me@pm.me", pr.entries.get(0).username);
        pr.wipe();

        final String roboform = "Name,Url,MatchUrl,Login,Pwd,Note,Folder\n"
                + "Bank,https://bank.example.com,bank.example.com,buser,bpwd,,Finance\n";
        final PasswordCsvParser.ParseResult rf = PasswordCsvParser.parseText(roboform);
        assertEquals("RoboForm CSV", rf.detectedFormat);
        assertEquals(1, rf.entries.size());
        assertEquals("buser", rf.entries.get(0).username);
        rf.wipe();

        final String keepassSemi = "# exported by KeePassXC\n"
                + "Group;Title;Username;Password;URL;Notes;TOTP\n"
                + "Root;Wiki;wikiuser;\"semi;pass\";https://wiki.example.com;\"multi\nline\";\n";
        final PasswordCsvParser.ParseResult kp = PasswordCsvParser.parseText(keepassSemi);
        assertEquals(';', kp.delimiter);
        assertEquals("KeePass CSV", kp.detectedFormat);
        assertEquals(1, kp.entries.size());
        assertArrayEquals("semi;pass".toCharArray(), kp.entries.get(0).password);
        kp.wipe();

        final String tsv = "Site\tUser ID\tPass\n"
                + "https://tsv.example.com\ttsv_user\ttsv_pass\n";
        final byte[] utf16 = ("\uFEFF" + tsv).getBytes(StandardCharsets.UTF_16LE);
        final PasswordCsvParser.ParseResult tsvRes = PasswordCsvParser.parseBytes(utf16);
        assertEquals(PasswordCsvParser.ParseStatus.OK, tsvRes.status);
        assertEquals('\t', tsvRes.delimiter);
        assertEquals(1, tsvRes.entries.size());
        assertEquals("tsv_user", tsvRes.entries.get(0).username);
        assertArrayEquals("tsv_pass".toCharArray(), tsvRes.entries.get(0).password);
        tsvRes.wipe();
    }

    @Test
    public void csv_unknownHeadersRequireManualMappingAndWorkWithMapping() {
        final String weird = "col_a,col_b,col_c\n"
                + "alpha.example.com,alice,s1\n"
                + "beta.example.com,bob,s2\n";
        final PasswordCsvParser.ParseResult initial = PasswordCsvParser.parseText(weird);
        assertEquals(PasswordCsvParser.ParseStatus.NEEDS_MAPPING, initial.status);
        assertNotNull(initial.rawTable);

        final PasswordCsvParser.ParseResult mapped = PasswordCsvParser.parseWithMapping(
                initial.rawTable, 0, 1, 2, -1, true);
        assertEquals(PasswordCsvParser.ParseStatus.OK, mapped.status);
        assertEquals(2, mapped.entries.size());
        assertEquals("https://alpha.example.com", mapped.entries.get(0).origin);
        assertEquals("bob", mapped.entries.get(1).username);
        mapped.wipe();
        initial.rawTable.wipe();
    }

    @Test
    public void repository_exportAndImportRespectGateAndDuplicateStrategies() {
        assertTrue(repo.saveOrUpdateSync(
                "https://example.com", "", "", "alice", "v1pass".toCharArray(), false).isOk());
        assertTrue(repo.addExceptionSync("https://blocked.example.com"));

        // Export fails closed without valid gate cipher
        assertEquals(PasswordVaultCrypto.VaultStatus.AUTH_REQUIRED,
                repo.exportAllWithGateCipherSync(null).status);

        // Export fails closed when device is insecure
        backend.deviceSecure = false;
        assertEquals(PasswordVaultCrypto.VaultStatus.DEVICE_NOT_SECURE,
                repo.exportAllWithGateCipherSync(null).status);
        backend.deviceSecure = true;

        final Cipher gate = crypto.initGateCipher().value;
        assertNotNull(gate);
        final PasswordVaultRepository.VaultResult<PasswordVaultRepository.ExportBundle> exp =
                repo.exportAllWithGateCipherSync(gate);
        assertTrue(exp.isOk());
        assertEquals(1, exp.value.payload.logins.size());
        assertArrayEquals("v1pass".toCharArray(), exp.value.payload.logins.get(0).password);
        assertEquals(1, exp.value.payload.exceptions.size());
        exp.value.wipe();

        // Import SKIP preserves existing password and adds new row
        final List<PasswordBackupCrypto.BackupEntry> incoming = Arrays.asList(
                new PasswordBackupCrypto.BackupEntry(
                        "https://example.com", "", "", "alice", "newpass".toCharArray(),
                        0L, 0L, 0L, 0),
                new PasswordBackupCrypto.BackupEntry(
                        "https://second.example.com", "", "", "bob", "bobpass".toCharArray(),
                        0L, 0L, 0L, 0));
        final PasswordVaultRepository.ImportSummary skipRes = repo.importEntriesSync(
                incoming,
                Collections.singletonList(
                        new PasswordBackupCrypto.BackupException("https://exc2.example.com", 0L)),
                PasswordVaultRepository.DuplicateStrategy.SKIP).value;
        assertEquals(1, skipRes.imported);
        assertEquals(0, skipRes.updated);
        assertEquals(1, skipRes.skipped);
        assertEquals(1, skipRes.exceptionsAdded);

        // Import UPDATE overwrites existing password
        final PasswordVaultRepository.ImportSummary updRes = repo.importEntriesSync(
                Collections.singletonList(new PasswordBackupCrypto.BackupEntry(
                        "https://example.com", "", "", "alice", "updatedPass".toCharArray(),
                        0L, 0L, 0L, 0)),
                Collections.emptyList(),
                PasswordVaultRepository.DuplicateStrategy.UPDATE).value;
        assertEquals(0, updRes.imported);
        assertEquals(1, updRes.updated);

        final LoginEntity updatedRow = db.loginDao().findExact("https://example.com", "", "alice");
        final PasswordVaultRepository.DecryptRequest req =
                repo.prepareDecryptCipherSync(updatedRow.id).value;
        final PasswordVaultRepository.DecryptedLogin dec =
                repo.finishDecryptWithAuthCipherSync(req.cipher, req).value;
        assertArrayEquals("updatedPass".toCharArray(), dec.password);
        dec.wipe();
    }

    @Test
    public void edgeCases_statusesFormActionMultiUriIpv6AndPaddedBackup() {
        // Specific error statuses instead of generic INVALID_INPUT
        assertTrue(repo.addExceptionSync("https://blocked.example.com"));
        assertEquals(PasswordVaultCrypto.VaultStatus.BLOCKED_BY_EXCEPTION,
                repo.saveOrUpdateSync("https://blocked.example.com", "", "",
                        "u", "p".toCharArray(), false).status);

        assertEquals(PasswordVaultCrypto.VaultStatus.NOT_FOUND,
                repo.updateByIdSync(99999L, "https://example.com", "", "",
                        "u", "p".toCharArray()).status);

        assertTrue(repo.saveOrUpdateSync("https://dup.example.com", "https://sso.dup.example.com",
                "", "u1", "p1".toCharArray(), false).isOk());
        assertTrue(repo.saveOrUpdateSync("https://dup.example.com", "",
                "", "u2", "p2".toCharArray(), false).isOk());
        final LoginEntity u2 = db.loginDao().findExact("https://dup.example.com", "", "u2");
        assertEquals(PasswordVaultCrypto.VaultStatus.DUPLICATE,
                repo.updateByIdSync(u2.id, "https://dup.example.com", "", "",
                        "u1", "p2".toCharArray()).status);

        // UPDATE import without formActionOrigin preserves existing formActionOrigin
        repo.importEntriesSync(
                Collections.singletonList(new PasswordBackupCrypto.BackupEntry(
                        "https://dup.example.com", "", "", "u1", "p1new".toCharArray(),
                        0L, 0L, 0L, 0)),
                Collections.emptyList(),
                PasswordVaultRepository.DuplicateStrategy.UPDATE);
        final LoginEntity u1 = db.loginDao().findExact("https://dup.example.com", "", "u1");
        assertEquals("https://sso.dup.example.com", u1.formActionOrigin);

        // Whitespace-separated multi-URI, bare IPv6, and NordPass personalinfo skip
        final String csv = "url,username,password,type\n"
                + "\"android://app https://multi.example.com/signin\",muser,mpass,password\n"
                + "[::1]:8443/login,v6user,v6pass,password\n"
                + "https://skip.example.com,puser,ppass,personal_info\n";
        final PasswordCsvParser.ParseResult parsed = PasswordCsvParser.parseText(csv);
        assertEquals(PasswordCsvParser.ParseStatus.OK, parsed.status);
        assertEquals(2, parsed.entries.size());
        assertEquals(1, parsed.skippedNonLogin);
        assertEquals("https://multi.example.com", parsed.entries.get(0).origin);
        assertEquals("https://[::1]:8443", parsed.entries.get(1).origin);
        parsed.wipe();

        // Padded backup envelope (>512 leading whitespace bytes) is still detected
        final StringBuilder padded = new StringBuilder();
        for (int i = 0; i < 600; i++) padded.append(' ');
        padded.append("{\"format\":\"spoongecko-vault\",\"version\":1}");
        assertTrue(PasswordBackupCrypto.looksLikeBackupEnvelope(
                padded.toString().getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    public void csv_exportRoundTripsFirefoxChromeFormat() {
        final PasswordBackupCrypto.BackupPayload payload = new PasswordBackupCrypto.BackupPayload(
                Arrays.asList(
                        new PasswordBackupCrypto.BackupEntry(
                                "https://example.com", "https://sso.example.com", "corp",
                                "alice,dev", "=p\"a,ss\nline2 🔑".toCharArray(),
                                1000L, 3000L, 2000L, 4),
                        new PasswordBackupCrypto.BackupEntry(
                                "http://localhost:8080", "", "",
                                "", " leadingAndTrailing ".toCharArray(),
                                10L, 20L, 0L, 0)),
                Collections.emptyList(),
                9999L);

        final byte[] csvBytes = PasswordCsvParser.exportToCsvBytes(payload);
        final String csvText = new String(csvBytes, StandardCharsets.UTF_8);
        assertTrue(csvText.startsWith(
                "name,url,username,password,httpRealm,formActionOrigin,timeCreated,timeLastUsed,timePasswordChanged\n"));
        assertTrue(csvText.contains("example.com,https://example.com,\"alice,dev\",\"=p\"\"a,ss\nline2 🔑\",corp,https://sso.example.com,1000,2000,3000\n"));

        final PasswordCsvParser.ParseResult reimported = PasswordCsvParser.parseBytes(csvBytes);
        assertEquals(PasswordCsvParser.ParseStatus.OK, reimported.status);
        assertEquals(2, reimported.entries.size());
        assertEquals("https://example.com", reimported.entries.get(0).origin);
        assertEquals("alice,dev", reimported.entries.get(0).username);
        assertArrayEquals("=p\"a,ss\nline2 🔑".toCharArray(), reimported.entries.get(0).password);
        assertEquals("corp", reimported.entries.get(0).httpRealm);
        assertEquals("https://sso.example.com", reimported.entries.get(0).formActionOrigin);
        assertEquals("", reimported.entries.get(1).username);
        assertArrayEquals(" leadingAndTrailing ".toCharArray(), reimported.entries.get(1).password);

        reimported.wipe();
        payload.wipe();
    }

    private static final class DirectExecutor extends AbstractExecutorService {
        @Override public void shutdown() {}
        @Override public List<Runnable> shutdownNow() { return Collections.emptyList(); }
        @Override public boolean isShutdown() { return false; }
        @Override public boolean isTerminated() { return false; }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
        @Override public void execute(Runnable command) { command.run(); }
    }

    private static final class TestCipherBackend implements PasswordVaultCrypto.CipherBackend {
        boolean deviceSecure = true;
        private final KeyPair rsaPair;
        private final SecretKey gateKey;
        private final SecureRandom random = new SecureRandom();

        TestCipherBackend() throws GeneralSecurityException {
            final KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(2048, random);
            rsaPair = kpg.generateKeyPair();
            final KeyGenerator kg = KeyGenerator.getInstance("AES");
            kg.init(256, random);
            gateKey = kg.generateKey();
        }

        @Override public boolean isDeviceSecure() { return deviceSecure; }

        @Override
        public byte[] wrapDek(byte[] dekBytes) throws GeneralSecurityException {
            final Cipher rsa = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
            rsa.init(Cipher.ENCRYPT_MODE, rsaPair.getPublic(), PasswordVaultCrypto.OAEP_SPEC);
            return rsa.doFinal(dekBytes);
        }

        @Override
        public Cipher initDecryptCipher(byte envelopeVersion, byte[] iv)
                throws GeneralSecurityException {
            final Cipher rsa = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
            rsa.init(Cipher.DECRYPT_MODE, rsaPair.getPrivate(), PasswordVaultCrypto.OAEP_SPEC);
            return rsa;
        }

        @Override
        public Cipher initGateCipher() throws GeneralSecurityException {
            final Cipher aes = Cipher.getInstance("AES/GCM/NoPadding");
            final byte[] iv = new byte[12];
            random.nextBytes(iv);
            aes.init(Cipher.ENCRYPT_MODE, gateKey, new GCMParameterSpec(128, iv));
            return aes;
        }

        @Override public void deleteKey() {}
    }
}
