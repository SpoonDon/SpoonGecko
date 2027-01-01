package com.spoongecko.browser;

import android.content.Context;
import android.net.Uri;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mozilla.geckoview.GeckoRuntimeSettings;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class BrowserSettingsAndRoutingTest {

    private Context ctx;

    @Before
    public void setUp() {
        ctx = RuntimeEnvironment.getApplication();
        ctx.getSharedPreferences(BrowserSettings.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().clear().commit();
        HttpsOnlyController.clearSessionExceptions();
    }

    @After
    public void tearDown() {
        ctx.getSharedPreferences(BrowserSettings.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().clear().commit();
        HttpsOnlyController.clearSessionExceptions();
    }

    @Test
    public void browserSettings_enumsAndDefaults() {
        assertEquals(BrowserSettings.SearchEngine.BRAVE, BrowserSettings.SearchEngine.fromKey("unknown"));
        assertEquals(BrowserSettings.SearchEngine.DUCKDUCKGO, BrowserSettings.SearchEngine.fromKey("duckduckgo"));
        assertEquals(BrowserSettings.RamPersistenceMode.BALANCED,
                BrowserSettings.RamPersistenceMode.fromKey(null));
        assertEquals(BrowserSettings.RamPersistenceMode.AGGRESSIVE,
                BrowserSettings.RamPersistenceMode.fromKey("aggressive"));
        assertEquals(BrowserSettings.ExternalLinksMode.ASK,
                BrowserSettings.ExternalLinksMode.fromKey("invalid"));
        assertEquals(BrowserSettings.TrackingLevel.STANDARD,
                BrowserSettings.TrackingLevel.fromKey("bogus"));
        assertEquals(BrowserSettings.AutoplayPolicy.ALLOW_MUTED,
                BrowserSettings.AutoplayPolicy.fromKey("missing"));
        assertEquals(BrowserSettings.DohMode.FIRST, BrowserSettings.DohMode.fromKey("nope"));
        assertEquals(BrowserSettings.DnsProvider.DEFAULT, BrowserSettings.DnsProvider.fromKey("nope"));
        assertEquals(BrowserSettings.AppUpdateInterval.DAILY,
                BrowserSettings.AppUpdateInterval.fromKey("nope"));
    }

    @Test
    public void browserSettings_bottomToolbarSearchEngineAndRamMode() {
        assertFalse(BrowserSettings.isBottomToolbar(ctx));
        BrowserSettings.setBottomToolbar(ctx, true);
        assertTrue(BrowserSettings.isBottomToolbar(ctx));

        BrowserSettings.setSearchEngine(ctx, BrowserSettings.SearchEngine.GOOGLE);
        assertEquals(BrowserSettings.SearchEngine.GOOGLE, BrowserSettings.getSearchEngine(ctx));
        assertEquals("https://www.google.com/search?q=hello%20world",
                BrowserSettings.searchUrlForQuery(ctx, "hello world"));
        assertEquals("Search with Google", BrowserSettings.homeSearchHint(ctx));

        BrowserSettings.setRamPersistenceMode(ctx, BrowserSettings.RamPersistenceMode.BATTERY_SAVER);
        assertEquals(BrowserSettings.RamPersistenceMode.BATTERY_SAVER,
                BrowserSettings.getRamPersistenceMode(ctx));
    }

    @Test
    public void browserSettings_dnsValidationAndEffectiveConfig() {
        assertTrue(BrowserSettings.isValidDohUrl("https://dns.quad9.net/dns-query"));
        assertFalse(BrowserSettings.isValidDohUrl("http://dns.quad9.net/dns-query"));
        assertFalse(BrowserSettings.isValidDohUrl("https://user:pass@dns.quad9.net/dns-query"));
        assertFalse(BrowserSettings.isValidDohUrl("https://dns.quad9.net/bad path"));
        assertFalse(BrowserSettings.isValidDohUrl("https://dns.quad9.net/\nquery"));
        assertFalse(BrowserSettings.isValidDohUrl("https://"));
        assertFalse(BrowserSettings.isValidDohUrl(""));
        assertFalse(BrowserSettings.isValidDohUrl(null));

        assertTrue(BrowserSettings.isValidBootstrapIp(""));
        assertTrue(BrowserSettings.isValidBootstrapIp(null));
        assertTrue(BrowserSettings.isValidBootstrapIp("1.1.1.1"));
        assertTrue(BrowserSettings.isValidBootstrapIp("2606:4700:4700::1111"));
        assertFalse(BrowserSettings.isValidBootstrapIp("999.1.1.1"));
        assertFalse(BrowserSettings.isValidBootstrapIp("fe80::1%eth0"));
        assertFalse(BrowserSettings.isValidBootstrapIp("not-an-ip"));

        // Default provider has no built-in URI, so TRR falls back to OFF.
        assertEquals(GeckoRuntimeSettings.TRR_MODE_OFF, BrowserSettings.effectiveTrrMode(ctx));

        BrowserSettings.setDnsConfig(ctx,
                BrowserSettings.DohMode.ONLY,
                BrowserSettings.DnsProvider.CLOUDFLARE,
                "", "", true);
        assertEquals("https://mozilla.cloudflare-dns.com/dns-query", BrowserSettings.effectiveDohUri(ctx));
        assertEquals("1.1.1.1", BrowserSettings.effectiveBootstrapIp(ctx));
        assertEquals(GeckoRuntimeSettings.TRR_MODE_ONLY, BrowserSettings.effectiveTrrMode(ctx));
        assertTrue(BrowserSettings.dohSummary(ctx).contains("Cloudflare"));

        BrowserSettings.setDnsConfig(ctx,
                BrowserSettings.DohMode.FIRST,
                BrowserSettings.DnsProvider.CUSTOM,
                "https://custom.dns.example/dns-query",
                "9.9.9.9",
                false);
        assertEquals("https://custom.dns.example/dns-query", BrowserSettings.effectiveDohUri(ctx));
        assertEquals("9.9.9.9", BrowserSettings.effectiveBootstrapIp(ctx));
        assertEquals(GeckoRuntimeSettings.TRR_MODE_FIRST, BrowserSettings.effectiveTrrMode(ctx));
        assertTrue(BrowserSettings.dohSummary(ctx).contains("custom.dns.example"));
        assertFalse(BrowserSettings.isDnsAllowLocalEnabled(ctx));

        BrowserSettings.setDnsConfig(ctx,
                BrowserSettings.DohMode.FIRST,
                BrowserSettings.DnsProvider.CUSTOM,
                "http://insecure.example/dns-query",
                "",
                true);
        assertEquals("", BrowserSettings.effectiveDohUri(ctx));
        assertEquals(GeckoRuntimeSettings.TRR_MODE_OFF, BrowserSettings.effectiveTrrMode(ctx));

        BrowserSettings.setDnsConfig(ctx,
                BrowserSettings.DohMode.OFF,
                BrowserSettings.DnsProvider.QUAD9,
                "", "", true);
        assertEquals(GeckoRuntimeSettings.TRR_MODE_OFF, BrowserSettings.effectiveTrrMode(ctx));
        assertEquals(BrowserSettings.DohMode.OFF.displayName, BrowserSettings.dohSummary(ctx));
    }

    @Test
    public void browserSettings_updateCacheAndExitSummarySafety() {
        BrowserSettings.saveCachedRelease(ctx, "etag-1", "{\"tag\":\"v1.2.3\"}");
        assertEquals("etag-1", BrowserSettings.getCachedReleaseEtag(ctx));
        assertEquals("{\"tag\":\"v1.2.3\"}", BrowserSettings.getCachedReleaseJson(ctx));
        BrowserSettings.clearCachedRelease(ctx);
        assertEquals("", BrowserSettings.getCachedReleaseEtag(ctx));
        assertEquals("", BrowserSettings.getCachedReleaseJson(ctx));

        BrowserSettings.setLastAppUpdateCheckMs(ctx, -50L);
        assertEquals(0L, BrowserSettings.getLastAppUpdateCheckMs(ctx));

        // Robolectric has no historical exit records; must return null without throwing.
        assertNull(BrowserSettings.lastProcessExitSummary(ctx));
    }

    @Test
    public void httpsOnlyController_upgradesPublicHttpAndIsolatesExceptions() {
        assertTrue(HttpsOnlyController.isPublicHttpUrl("http://example.com/page"));
        assertTrue(HttpsOnlyController.isPublicHttpUrl("http://93.184.216.34/"));
        assertFalse(HttpsOnlyController.isPublicHttpUrl("https://example.com/page"));
        assertFalse(HttpsOnlyController.isPublicHttpUrl("http://192.168.1.10/admin"));
        assertFalse(HttpsOnlyController.isPublicHttpUrl("http://localhost:8080/"));
        assertFalse(HttpsOnlyController.isPublicHttpUrl("http://printer.local/"));

        assertFalse(HttpsOnlyController.shouldUpgrade(ctx, "http://example.com", false));
        BrowserSettings.setHttpsOnlyMode(ctx, true);
        assertTrue(HttpsOnlyController.shouldUpgrade(ctx, "http://example.com", false));
        assertFalse(HttpsOnlyController.shouldUpgrade(ctx, "http://192.168.1.1", false));

        HttpsOnlyController.allowHostForSession("http://Example.COM/foo", false);
        assertFalse(HttpsOnlyController.shouldUpgrade(ctx, "http://example.com/bar", false));
        assertTrue(HttpsOnlyController.shouldUpgrade(ctx, "http://example.com/bar", true));

        HttpsOnlyController.allowHostForSession("private.example", true);
        HttpsOnlyController.clearPrivateSessionExceptions();
        assertFalse(HttpsOnlyController.isHostAllowedForSession("private.example", true));
        assertTrue(HttpsOnlyController.isHostAllowedForSession("example.com", false));

        // Disabling HTTPS-Only mode clears all session exceptions.
        BrowserSettings.setHttpsOnlyMode(ctx, false);
        assertFalse(HttpsOnlyController.isHostAllowedForSession("example.com", false));

        assertEquals("https://example.com/a?b=1", HttpsOnlyController.toHttps("http://example.com/a?b=1"));
        assertEquals("http://example.com/a?b=1", HttpsOnlyController.toHttp("https://example.com/a?b=1"));
        assertTrue(HttpsOnlyController.sameHost("https://EXAMPLE.com/1", "http://example.com:8080/2"));
        assertTrue(HttpsOnlyController.sameHost("https://example.com/1", "example.com:8080"));
        assertFalse(HttpsOnlyController.sameHost("https://a.example", "https://b.example"));

        // Non-default port exceptions must not exempt the bare host or another port.
        HttpsOnlyController.allowHostForSession("http://Example.com:8080/admin", false);
        assertTrue(HttpsOnlyController.isHostAllowedForSession("http://example.com:8080/other", false));
        assertFalse(HttpsOnlyController.isHostAllowedForSession("http://example.com/", false));
        assertFalse(HttpsOnlyController.isHostAllowedForSession("http://example.com:9090/", false));
        assertEquals("example.com", HttpsOnlyController.extractExceptionKey("http://example.com:80/a"));
        assertEquals("example.com", HttpsOnlyController.extractExceptionKey("https://example.com:443/a"));
        assertEquals("example.com:8080", HttpsOnlyController.extractExceptionKey("example.com:8080"));
        assertEquals("[::1]:8080", HttpsOnlyController.extractExceptionKey("http://[::1]:8080/"));
        HttpsOnlyController.disallowHostForSession("http://example.com:8080/x", false);
        assertFalse(HttpsOnlyController.isHostAllowedForSession("example.com:8080", false));

        // Session exception list stays bounded.
        for (int i = 0; i < HttpsOnlyController.MAX_SESSION_EXCEPTIONS + 10; i++) {
            HttpsOnlyController.allowHostForSession("host-" + i + ".example", false);
        }
        assertEquals(HttpsOnlyController.MAX_SESSION_EXCEPTIONS,
                HttpsOnlyController.getAllowedHosts(false).size());
        assertFalse(HttpsOnlyController.isHostAllowedForSession("host-0.example", false));
        assertTrue(HttpsOnlyController.isHostAllowedForSession(
                "host-" + (HttpsOnlyController.MAX_SESSION_EXCEPTIONS + 9) + ".example", false));
    }

    @Test
    public void externalUriRouter_andExternalAppOpener_validateSchemesAndFallbacks() {
        assertEquals("https://example.com/x",
                ExternalUriRouter.safeHttpFallbackUrl("  https://example.com/x  "));
        assertEquals("http://example.com",
                ExternalUriRouter.safeHttpFallbackUrl("http://example.com"));
        assertNull(ExternalUriRouter.safeHttpFallbackUrl("javascript:alert(1)"));
        assertNull(ExternalUriRouter.safeHttpFallbackUrl("intent://example.com"));
        assertNull(ExternalUriRouter.safeHttpFallbackUrl("file:///etc/passwd"));
        assertNull(ExternalUriRouter.safeHttpFallbackUrl("https://"));

        assertEquals("https://play.google.com/store/apps/details?id=com.example.app",
                ExternalUriRouter.browserUrlForContextMenu("market://details?id=com.example.app&evil=1"));
        assertEquals("https://play.google.com/store/search?q=browser",
                ExternalUriRouter.browserUrlForContextMenu("market://search?q=browser"));
        assertNull(ExternalUriRouter.browserUrlForContextMenu("market://details?evil=1"));
        assertNull(ExternalUriRouter.browserUrlForContextMenu("market://unknown?x=1"));
        assertEquals("https://example.org",
                ExternalUriRouter.browserUrlForContextMenu("https://example.org"));

        assertTrue(ExternalAppOpener.isBlockedExternalScheme("javascript"));
        assertTrue(ExternalAppOpener.isBlockedExternalScheme("file"));
        assertTrue(ExternalAppOpener.isBlockedExternalScheme("content"));
        assertTrue(ExternalAppOpener.isBlockedExternalScheme("intent"));
        assertTrue(ExternalAppOpener.isBlockedExternalScheme("jar"));
        assertTrue(ExternalAppOpener.isBlockedExternalScheme("view-source"));
        assertTrue(ExternalAppOpener.isBlockedExternalScheme("filesystem"));
        assertTrue(ExternalAppOpener.isBlockedExternalScheme("chrome"));
        assertTrue(ExternalAppOpener.isBlockedExternalScheme(""));
        assertFalse(ExternalAppOpener.isBlockedExternalScheme("https"));
        assertFalse(ExternalAppOpener.isBlockedExternalScheme("magnet"));

        assertNotNull(ExternalAppOpener.parseSafeExternalUri("magnet:?xt=urn:btih:1234567890"));
        assertTrue(ExternalAppOpener.isMagnetUri(Uri.parse("magnet:?xt=urn:btih:1234567890")));
        assertNull(ExternalAppOpener.parseSafeExternalUri("data:text/html,hi"));
        assertNull(ExternalAppOpener.parseSafeExternalUri("https://user:pass@example.com/"));
        assertNull(ExternalAppOpener.parseSafeExternalUri("https://example.com/\nfoo"));
        assertNull(ExternalAppOpener.parseSafeExternalUri("https://example.com/has space"));
        assertEquals("example.com", ExternalAppOpener.normalizeHost("https://EXAMPLE.com/path"));
        assertTrue(ExternalAppOpener.sameNavigationSite("m.example.com", "example.com"));
        assertFalse(ExternalAppOpener.sameNavigationSite("a.com", "b.com"));
        assertTrue(ExternalAppOpener.isAuthOrOAuthFlow("https://accounts.google.com/o/oauth2/auth", null));
        assertTrue(ExternalAppOpener.isAuthOrOAuthFlow("https://example.com/oauth2/authorize", null));
        assertFalse(ExternalAppOpener.isAuthOrOAuthFlow("https://accounts.evil.example/phish", null));
        assertFalse(ExternalAppOpener.isAuthOrOAuthFlow("https://blog.example/posts/oauth/guide", null));

        assertEquals("http://example.com:8080/login",
                ExternalAppOpener.formatPreviewUrl(ctx, "http://example.com:8080/login",
                        Uri.parse("http://example.com:8080/login")));
        assertEquals("https://example.com/app",
                ExternalAppOpener.formatPreviewUrl(ctx, "https://www.example.com:443/app",
                        Uri.parse("https://www.example.com:443/app")));

        final android.content.Intent dirty = new android.content.Intent(android.content.Intent.ACTION_VIEW);
        dirty.setDataAndType(Uri.parse("https://example.com/x"), "text/html");
        dirty.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                | android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK
                | android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
        dirty.putExtra("evil", "1");
        ExternalUriRouter.sanitizeExternalIntent(dirty, ctx.getPackageName());
        assertEquals(0, dirty.getFlags());
        assertNull(dirty.getType());
        assertEquals(Uri.parse("https://example.com/x"), dirty.getData());
        assertNull(dirty.getExtras());
        assertTrue(dirty.hasCategory(android.content.Intent.CATEGORY_BROWSABLE));
    }

    @Test
    public void clearDataScope_andDownloadPolicy_behaveAsExpected() {
        final long now = 10_000_000L;
        assertEquals(0L, ClearDataScope.TimeRange.ALL_TIME.sinceEpochMs(now));
        assertEquals(now - 15L * 60_000L, ClearDataScope.TimeRange.MIN_15.sinceEpochMs(now));
        assertEquals(1L, ClearDataScope.TimeRange.WEEKS_4.sinceEpochMs(1000L));

        assertTrue(DownloadPolicy.shouldInterceptNavigation(ctx, "https://example.com/a.mp3", true));
        assertFalse(DownloadPolicy.shouldInterceptNavigation(ctx, "https://example.com/a.mp3", false));
        assertFalse(DownloadPolicy.shouldInterceptNavigation(ctx, "https://example.com/page.html", true));

        BrowserSettings.setAutoDownloadLinks(ctx, false);
        assertFalse(DownloadPolicy.shouldInterceptNavigation(ctx, "https://example.com/a.mp3", true));
    }

    @Test
    public void specializedCacheKey_usesNormalizedFullPathCappedAt120() {
        assertEquals("https://example.com/watch/abc",
                ExternalAppOpener.specializedCacheKey(Uri.parse("HTTPS://Example.COM/watch/abc/")));
        assertEquals("https://example.com/watch/xyz",
                ExternalAppOpener.specializedCacheKey(Uri.parse("https://example.com/watch/xyz")));
        assertEquals("https://example.com",
                ExternalAppOpener.specializedCacheKey(Uri.parse("https://example.com/")));
        final StringBuilder longPath = new StringBuilder("/");
        for (int i = 0; i < 160; i++) longPath.append('a');
        final String key = ExternalAppOpener.specializedCacheKey(
                Uri.parse("https://example.com" + longPath));
        assertNotNull(key);
        assertEquals("https://example.com".length() + 120, key.length());
        assertNull(ExternalAppOpener.specializedCacheKey(Uri.parse("javascript:alert(1)")));
    }

    @Test
    public void filePicker_clearPrivateUploads_preservesPublicUploadsAndStagedApks() throws Exception {
        final java.io.File pubDir = UploadFileProvider.stagedRoot(ctx);
        final java.io.File privDir = new java.io.File(pubDir, "private");
        final java.io.File pubCaptureDir = UploadFileProvider.captureRoot(ctx);
        final java.io.File privCaptureDir = new java.io.File(pubCaptureDir, "private");
        assertTrue(pubDir.mkdirs() || pubDir.isDirectory());
        assertTrue(privDir.mkdirs() || privDir.isDirectory());
        assertTrue(pubCaptureDir.mkdirs() || pubCaptureDir.isDirectory());
        assertTrue(privCaptureDir.mkdirs() || privCaptureDir.isDirectory());

        final java.io.File stagedApk = new java.io.File(pubDir, "update.apk");
        final java.io.File pubCapture = new java.io.File(pubCaptureDir, "photo.jpg");
        final java.io.File privUpload = new java.io.File(privDir, "secret.pdf");
        final java.io.File privCapture = new java.io.File(privCaptureDir, "secret.jpg");
        assertTrue(stagedApk.createNewFile() || stagedApk.exists());
        assertTrue(pubCapture.createNewFile() || pubCapture.exists());
        assertTrue(privUpload.createNewFile() || privUpload.exists());
        assertTrue(privCapture.createNewFile() || privCapture.exists());

        FilePicker.clearPrivateUploads(ctx);

        assertTrue(stagedApk.exists());
        assertTrue(pubCapture.exists());
        assertFalse(privUpload.exists());
        assertFalse(privCapture.exists());

        stagedApk.delete();
        pubCapture.delete();
    }

    @Test
    public void pdfSupport_clearPrivatePdfs_preservesPublicPdfs() throws Exception {
        final java.io.File pdfRoot = UploadFileProvider.pdfsRoot(ctx);
        final java.io.File pubFolder = new java.io.File(pdfRoot, "p-100-1");
        final java.io.File privFolder = new java.io.File(new java.io.File(pdfRoot, "private"), "p-100-2");
        assertTrue(pubFolder.mkdirs() || pubFolder.isDirectory());
        assertTrue(privFolder.mkdirs() || privFolder.isDirectory());

        final java.io.File pubPdf = new java.io.File(pubFolder, "public.pdf");
        final java.io.File privPdf = new java.io.File(privFolder, "secret.pdf");
        assertTrue(pubPdf.createNewFile() || pubPdf.exists());
        assertTrue(privPdf.createNewFile() || privPdf.exists());

        PdfSupport.clearPrivatePdfs(ctx);

        final long deadline = System.currentTimeMillis() + 3000L;
        while (privPdf.exists() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20L);
        }

        assertTrue(pubPdf.exists());
        assertFalse(privPdf.exists());
        assertFalse(privFolder.exists());

        pubPdf.delete();
        pubFolder.delete();
    }

    @Test
    public void downloadStore_corruptJsonPreservesPartFiles() throws Exception {
        final DownloadStore store = new DownloadStore(ctx);
        final java.io.File part = store.partFileFor(42L);
        assertTrue(part.createNewFile() || part.exists());
        final java.io.File storeFile = new java.io.File(ctx.getFilesDir(), "downloads_history.json");
        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(storeFile)) {
            fos.write("{not valid json".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }

        final DownloadStore.Loaded loaded = store.load();
        assertTrue(loaded.entries.isEmpty());
        assertTrue(part.exists());

        part.delete();
        storeFile.delete();
    }

    @Test
    public void downloadEntry_persistsHttpMethod() throws Exception {
        final DownloadEntry e = new DownloadEntry(
                7L, "https://example.com/export", null, "application/pdf",
                null, "export.pdf", 1024L, false, 123456L);
        e.method = "POST";
        final DownloadEntry parsed = DownloadEntry.fromJson(e.toJson());
        assertNotNull(parsed);
        assertEquals("POST", parsed.method);
        assertEquals("POST", parsed.copy().method);
    }

    @Test
    public void popupsController_isSafeContextNavScheme_filtersSchemes() {
        assertTrue(PopupsController.isSafeContextNavScheme("https://example.com/a", false));
        assertTrue(PopupsController.isSafeContextNavScheme("http://example.com/a", false));
        assertFalse(PopupsController.isSafeContextNavScheme("javascript:alert(1)", false));
        assertFalse(PopupsController.isSafeContextNavScheme("file:///etc/passwd", false));
        assertFalse(PopupsController.isSafeContextNavScheme("content://com.example/secret", false));
        assertFalse(PopupsController.isSafeContextNavScheme("intent://scan/#Intent;end", false));
        assertFalse(PopupsController.isSafeContextNavScheme("data:text/html,hi", false));
        assertFalse(PopupsController.isSafeContextNavScheme("blob:https://example.com/123", false));
        assertTrue(PopupsController.isSafeContextNavScheme("data:image/png;base64,AAAA", true));
        assertTrue(PopupsController.isSafeContextNavScheme("blob:https://example.com/123", true));
        assertFalse(PopupsController.isSafeContextNavScheme("", true));
        assertFalse(PopupsController.isSafeContextNavScheme(null, false));
    }

    @Test
    public void httpsBypassToken_requiresExactSingleUseWindowNavigation() {
        final Tab tab = new Tab(null);
        final String token = "abcdef0123456789abcdef0123456789";
        final String bypassUri = ErrorPageHtml.HTTPS_BYPASS_PREFIX + token;
        tab.pendingHttpsBypassUrl = "http://example.org/login";
        tab.pendingHttpsBypassHost = "example.org";
        tab.pendingHttpsBypassToken = token;

        // Wrong token, redirect, and non-window navigation must all fail without installing an exception.
        assertNull(BrowserDelegates.consumeHttpsBypass(
                tab, ErrorPageHtml.HTTPS_BYPASS_PREFIX + "00000000000000000000000000000000", true, false));
        assertNull(BrowserDelegates.consumeHttpsBypass(tab, bypassUri, true, true));
        assertNull(BrowserDelegates.consumeHttpsBypass(tab, bypassUri, false, false));
        assertFalse(HttpsOnlyController.isHostAllowedForSession("http://example.org/login", false));

        // Direct navigation to the target HTTP URL is never pre-authorized by pendingHttpsBypassUrl.
        assertTrue(HttpsOnlyController.isPublicHttpUrl("http://example.org/login"));
        assertFalse(HttpsOnlyController.isHostAllowedForSession("http://example.org/login", false));

        // Valid top-level non-redirect navigation consumes the token once and allows the host for the session.
        assertEquals("http://example.org/login",
                BrowserDelegates.consumeHttpsBypass(tab, bypassUri, true, false));
        assertTrue(HttpsOnlyController.isHostAllowedForSession("http://example.org/login", false));
        assertNull(tab.pendingHttpsBypassToken);
        assertNull(tab.pendingHttpsBypassUrl);
        assertNull(tab.pendingHttpsBypassHost);

        // Replay must fail.
        assertNull(BrowserDelegates.consumeHttpsBypass(tab, bypassUri, true, false));
    }

    @Test
    public void httpsBypassToken_privateTabStaysIsolatedFromNormalSession() {
        final Tab privateTab = new Tab(null);
        privateTab.isPrivate = true;
        final String token = "11112222333344445555666677778888";
        final String bypassUri = ErrorPageHtml.HTTPS_BYPASS_PREFIX + token;
        privateTab.pendingHttpsBypassUrl = "http://priv.example/page";
        privateTab.pendingHttpsBypassHost = "priv.example";
        privateTab.pendingHttpsBypassToken = token;

        assertEquals("http://priv.example/page",
                BrowserDelegates.consumeHttpsBypass(privateTab, bypassUri, true, false));
        assertTrue(HttpsOnlyController.isHostAllowedForSession("http://priv.example/page", true));
        assertFalse(HttpsOnlyController.isHostAllowedForSession("http://priv.example/page", false));
    }
}
