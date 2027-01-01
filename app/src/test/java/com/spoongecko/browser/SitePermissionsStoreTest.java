package com.spoongecko.browser;

import android.content.Context;
import android.content.SharedPreferences;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mozilla.geckoview.GeckoSession;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class SitePermissionsStoreTest {

    private static final String PREFS_NAME = "spoongecko_site_prefs";

    private Context ctx;

    @Before
    public void setUp() {
        ctx = RuntimeEnvironment.getApplication();
        SitePermissionsStore.clearAll(ctx);
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit();
    }

    @After
    public void tearDown() {
        SitePermissionsStore.clearAll(ctx);
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit();
    }

    @Test
    public void normalizeHost_handlesUrlsPortsCaseAndIpv6Brackets() {
        assertEquals("example.com", SitePermissionsStore.normalizeHost("https://Example.COM:8443/path?q=1"));
        assertEquals("example.com", SitePermissionsStore.normalizeHost("Example.COM:8080"));
        assertEquals("::1", SitePermissionsStore.normalizeHost("  [::1]  "));
        assertEquals("::1", SitePermissionsStore.normalizeHost("[::1]:8080"));
        assertEquals("", SitePermissionsStore.normalizeHost(null));
        assertEquals("", SitePermissionsStore.normalizeHost("   "));
    }

    @Test
    public void normalizePermissionScope_preservesSchemeAndNonDefaultPort() {
        assertEquals("https://example.com", SitePermissionsStore.normalizePermissionScope("https://Example.COM/path?q=1"));
        assertEquals("https://example.com", SitePermissionsStore.normalizePermissionScope("https://Example.COM:443/path"));
        assertEquals("https://example.com:8443", SitePermissionsStore.normalizePermissionScope("https://Example.COM:8443/path"));
        assertEquals("http://example.com", SitePermissionsStore.normalizePermissionScope("http://Example.COM:80/path"));
        assertEquals("http://example.com:8080", SitePermissionsStore.normalizePermissionScope("http://Example.COM:8080/path"));
        assertEquals("https://example.com:80", SitePermissionsStore.normalizePermissionScope("https://Example.COM:80/path"));
        assertEquals("http://example.com:443", SitePermissionsStore.normalizePermissionScope("http://Example.COM:443/path"));
        assertEquals("https://[::1]:8443", SitePermissionsStore.normalizePermissionScope("https://[::1]:8443/x"));
        assertEquals("https://[::1]", SitePermissionsStore.normalizePermissionScope("https://[::1]:443/x"));
        assertEquals("example.com", SitePermissionsStore.normalizePermissionScope("Example.COM"));
        assertEquals("example.com:8080", SitePermissionsStore.normalizePermissionScope("Example.COM:8080"));
        assertEquals("[::1]:8080", SitePermissionsStore.normalizePermissionScope("[::1]:8080"));
        assertEquals("::1", SitePermissionsStore.normalizePermissionScope("  [::1]  "));
        assertEquals("", SitePermissionsStore.normalizePermissionScope("about:blank"));
        assertEquals("", SitePermissionsStore.normalizePermissionScope("javascript:alert(1)"));
        assertEquals("", SitePermissionsStore.normalizePermissionScope("file:///sdcard/a.html"));
        assertEquals("", SitePermissionsStore.normalizePermissionScope("moz-extension://abc/page.html"));
        assertEquals("", SitePermissionsStore.normalizePermissionScope(null));
        assertEquals("", SitePermissionsStore.normalizePermissionScope("   "));
    }

    @Test
    public void contentKey_mapsKnownTypesAndRejectsUnknown() {
        assertEquals("geo", SitePermissionsStore.contentKey(GeckoSession.PermissionDelegate.PERMISSION_GEOLOCATION));
        assertEquals("notif", SitePermissionsStore.contentKey(GeckoSession.PermissionDelegate.PERMISSION_DESKTOP_NOTIFICATION));
        assertEquals("autoplay_audio", SitePermissionsStore.contentKey(GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE));
        assertEquals("autoplay_video", SitePermissionsStore.contentKey(GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE));
        assertEquals("drm", SitePermissionsStore.contentKey(GeckoSession.PermissionDelegate.PERMISSION_MEDIA_KEY_SYSTEM_ACCESS));
        assertEquals("local_network", SitePermissionsStore.contentKey(GeckoSession.PermissionDelegate.PERMISSION_LOCAL_NETWORK_ACCESS));
        assertNull(SitePermissionsStore.contentKey(-999));
    }

    @Test
    public void persistentDecision_roundTripAndRevertCleansHostIndex() {
        final String url = "https://Example.COM/app";
        assertEquals(SitePermissionsStore.Decision.ASK,
                SitePermissionsStore.getDecision(ctx, url, SitePermissionsStore.KEY_CAMERA, false));
        assertEquals(0, SitePermissionsStore.countConfiguredHosts(ctx));

        SitePermissionsStore.setDecision(ctx, url, SitePermissionsStore.KEY_CAMERA,
                SitePermissionsStore.Decision.ALLOW, false);
        assertEquals(SitePermissionsStore.Decision.ALLOW,
                SitePermissionsStore.getDecision(ctx, "https://example.com:443/other", SitePermissionsStore.KEY_CAMERA, false));
        // Different scheme, port, or bare hostname must NOT inherit the grant.
        assertEquals(SitePermissionsStore.Decision.ASK,
                SitePermissionsStore.getDecision(ctx, "http://example.com/app", SitePermissionsStore.KEY_CAMERA, false));
        assertEquals(SitePermissionsStore.Decision.ASK,
                SitePermissionsStore.getDecision(ctx, "https://example.com:8443/app", SitePermissionsStore.KEY_CAMERA, false));
        assertEquals(SitePermissionsStore.Decision.ASK,
                SitePermissionsStore.getDecision(ctx, "example.com", SitePermissionsStore.KEY_CAMERA, false));
        assertEquals(Collections.singletonList("https://example.com"),
                SitePermissionsStore.getConfiguredHosts(ctx));
        assertEquals(1, SitePermissionsStore.countConfiguredHosts(ctx));

        // Reverting the only setting back to ASK must prune the host index.
        SitePermissionsStore.setDecision(ctx, "https://example.com", SitePermissionsStore.KEY_CAMERA,
                SitePermissionsStore.Decision.ASK, false);
        assertEquals(SitePermissionsStore.Decision.ASK,
                SitePermissionsStore.getDecision(ctx, url, SitePermissionsStore.KEY_CAMERA, false));
        assertEquals(0, SitePermissionsStore.countConfiguredHosts(ctx));
        assertTrue(SitePermissionsStore.getConfiguredHosts(ctx).isEmpty());
    }

    @Test
    public void desktopPref_roundTripAndRevertCleansHostIndex() {
        SitePermissionsStore.setDesktopPref(ctx, "https://docs.example.org/a",
                SitePermissionsStore.DesktopPref.DESKTOP, false);
        assertEquals(SitePermissionsStore.DesktopPref.DESKTOP,
                SitePermissionsStore.getDesktopPref(ctx, "docs.example.org", false));
        assertEquals(1, SitePermissionsStore.countConfiguredHosts(ctx));

        SitePermissionsStore.setDesktopPref(ctx, "docs.example.org",
                SitePermissionsStore.DesktopPref.MOBILE, false);
        assertEquals(SitePermissionsStore.DesktopPref.MOBILE,
                SitePermissionsStore.getDesktopPref(ctx, "docs.example.org", false));

        SitePermissionsStore.setDesktopPref(ctx, "docs.example.org",
                SitePermissionsStore.DesktopPref.DEFAULT, false);
        assertEquals(SitePermissionsStore.DesktopPref.DEFAULT,
                SitePermissionsStore.getDesktopPref(ctx, "docs.example.org", false));
        assertEquals(0, SitePermissionsStore.countConfiguredHosts(ctx));
    }

    @Test
    public void privateOverrides_neverPersistToDiskAndStayIsolated() {
        final SharedPreferences sp = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);

        SitePermissionsStore.setDecision(ctx, "https://secret.example", SitePermissionsStore.KEY_MIC,
                SitePermissionsStore.Decision.ALLOW, true);
        SitePermissionsStore.setDesktopPref(ctx, "secret.example",
                SitePermissionsStore.DesktopPref.DESKTOP, true);

        // Private view sees the override only on the exact origin.
        assertEquals(SitePermissionsStore.Decision.ALLOW,
                SitePermissionsStore.getDecision(ctx, "https://secret.example:443/mic", SitePermissionsStore.KEY_MIC, true));
        assertEquals(SitePermissionsStore.Decision.ASK,
                SitePermissionsStore.getDecision(ctx, "https://secret.example:8443/mic", SitePermissionsStore.KEY_MIC, true));
        assertEquals(SitePermissionsStore.Decision.ASK,
                SitePermissionsStore.getDecision(ctx, "http://secret.example/mic", SitePermissionsStore.KEY_MIC, true));
        assertEquals(SitePermissionsStore.Decision.ASK,
                SitePermissionsStore.getDecision(ctx, "secret.example", SitePermissionsStore.KEY_MIC, true));
        assertEquals(SitePermissionsStore.DesktopPref.DESKTOP,
                SitePermissionsStore.getDesktopPref(ctx, "secret.example", true));

        // Normal view and disk prefs remain untouched.
        assertEquals(SitePermissionsStore.Decision.ASK,
                SitePermissionsStore.getDecision(ctx, "https://secret.example", SitePermissionsStore.KEY_MIC, false));
        assertEquals(SitePermissionsStore.DesktopPref.DEFAULT,
                SitePermissionsStore.getDesktopPref(ctx, "secret.example", false));
        assertTrue(SitePermissionsStore.getConfiguredHosts(ctx).isEmpty());
        assertTrue(sp.getAll().isEmpty());

        // Clearing private overrides drops them without affecting persistent rules.
        SitePermissionsStore.setDecision(ctx, "https://normal.example", SitePermissionsStore.KEY_CAMERA,
                SitePermissionsStore.Decision.BLOCK, false);
        SitePermissionsStore.clearPrivateSessionOverrides();

        assertEquals(SitePermissionsStore.Decision.ASK,
                SitePermissionsStore.getDecision(ctx, "https://secret.example", SitePermissionsStore.KEY_MIC, true));
        assertEquals(SitePermissionsStore.DesktopPref.DEFAULT,
                SitePermissionsStore.getDesktopPref(ctx, "secret.example", true));
        assertEquals(SitePermissionsStore.Decision.BLOCK,
                SitePermissionsStore.getDecision(ctx, "https://normal.example", SitePermissionsStore.KEY_CAMERA, false));
    }

    @Test
    public void getConfiguredHosts_includesSortedPersistentAndHttpsOnlyHosts() {
        SitePermissionsStore.setDecision(ctx, "zeta.example", SitePermissionsStore.KEY_CAMERA,
                SitePermissionsStore.Decision.BLOCK, false);
        HttpsOnlyController.allowHostForSession("http://alpha.example/page", false);
        HttpsOnlyController.allowHostForSession("http://private-only.example/", true);

        assertEquals(Arrays.asList("alpha.example", "zeta.example"),
                SitePermissionsStore.getConfiguredHosts(ctx));
    }

    @Test
    public void summaryForHost_reportsDesktopHttpsExceptionAndCounts() {
        SitePermissionsStore.setDesktopPref(ctx, "site.example",
                SitePermissionsStore.DesktopPref.DESKTOP, false);
        HttpsOnlyController.allowHostForSession("site.example", false);
        SitePermissionsStore.setDecision(ctx, "site.example", SitePermissionsStore.KEY_CAMERA,
                SitePermissionsStore.Decision.ALLOW, false);
        SitePermissionsStore.setDecision(ctx, "site.example", SitePermissionsStore.KEY_MIC,
                SitePermissionsStore.Decision.BLOCK, false);
        SitePermissionsStore.setContentDecision(ctx, "site.example",
                GeckoSession.PermissionDelegate.PERMISSION_GEOLOCATION,
                SitePermissionsStore.Decision.BLOCK, false);

        final String summary = SitePermissionsStore.summaryForHost(ctx, "site.example", false);
        assertTrue(summary.contains(ctx.getString(R.string.site_settings_desktop_desktop)));
        assertTrue(summary.contains(ctx.getString(R.string.site_settings_https_exception_short)));
        assertTrue(summary.contains(ctx.getString(R.string.site_settings_summary_allowed, 1)));
        assertTrue(summary.contains(ctx.getString(R.string.site_settings_summary_blocked, 2)));
    }

    @Test
    public void clearHost_clearsOnlyTargetOriginAndItsHttpsException() {
        SitePermissionsStore.setDecision(ctx, "https://one.example", SitePermissionsStore.KEY_CAMERA,
                SitePermissionsStore.Decision.ALLOW, false);
        SitePermissionsStore.setDecision(ctx, "https://one.example:8443", SitePermissionsStore.KEY_CAMERA,
                SitePermissionsStore.Decision.ALLOW, false);
        SitePermissionsStore.setDecision(ctx, "http://one.example", SitePermissionsStore.KEY_MIC,
                SitePermissionsStore.Decision.BLOCK, false);
        HttpsOnlyController.allowHostForSession("one.example", false);
        SitePermissionsStore.setDecision(ctx, "two.example", SitePermissionsStore.KEY_MIC,
                SitePermissionsStore.Decision.BLOCK, false);

        SitePermissionsStore.clearHost(ctx, "https://one.example/page", false);

        assertEquals(SitePermissionsStore.Decision.ASK,
                SitePermissionsStore.getDecision(ctx, "https://one.example", SitePermissionsStore.KEY_CAMERA, false));
        assertEquals(SitePermissionsStore.Decision.ALLOW,
                SitePermissionsStore.getDecision(ctx, "https://one.example:8443", SitePermissionsStore.KEY_CAMERA, false));
        assertEquals(SitePermissionsStore.Decision.BLOCK,
                SitePermissionsStore.getDecision(ctx, "http://one.example", SitePermissionsStore.KEY_MIC, false));
        assertTrue(!HttpsOnlyController.isHostAllowedForSession("one.example", false));
        assertEquals(SitePermissionsStore.Decision.BLOCK,
                SitePermissionsStore.getDecision(ctx, "two.example", SitePermissionsStore.KEY_MIC, false));
        assertEquals(Arrays.asList("http://one.example", "https://one.example:8443", "two.example"),
                SitePermissionsStore.getConfiguredHosts(ctx));
    }

    @Test
    public void countConfiguredHostsFast_andPortScopedClearHost() {
        SitePermissionsStore.setDecision(ctx, "https://one.example", SitePermissionsStore.KEY_CAMERA,
                SitePermissionsStore.Decision.ALLOW, false);
        SitePermissionsStore.setDecision(ctx, "http://one.example:8080/app", SitePermissionsStore.KEY_MIC,
                SitePermissionsStore.Decision.BLOCK, false);
        HttpsOnlyController.allowHostForSession("http://one.example:8080/app", false);
        HttpsOnlyController.allowHostForSession("http://only-https.example/", false);

        assertEquals(SitePermissionsStore.countConfiguredHosts(ctx),
                SitePermissionsStore.countConfiguredHostsFast(ctx));
        assertEquals(4, SitePermissionsStore.countConfiguredHostsFast(ctx));

        SitePermissionsStore.clearHost(ctx, "http://one.example:8080/other", false);
        assertTrue(!HttpsOnlyController.isHostAllowedForSession("http://one.example:8080/", false));
        assertEquals(SitePermissionsStore.Decision.ASK,
                SitePermissionsStore.getDecision(ctx, "http://one.example:8080", SitePermissionsStore.KEY_MIC, false));
        assertEquals(SitePermissionsStore.Decision.ALLOW,
                SitePermissionsStore.getDecision(ctx, "https://one.example", SitePermissionsStore.KEY_CAMERA, false));

        // Stale index key with no actual settings must not inflate countConfiguredHostsFast.
        final SharedPreferences sp = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        final java.util.Set<String> stale = new java.util.HashSet<>(
                sp.getStringSet("configured_hosts", Collections.emptySet()));
        stale.add("ghost.example");
        sp.edit().putStringSet("configured_hosts", stale).commit();
        assertEquals(SitePermissionsStore.countConfiguredHosts(ctx),
                SitePermissionsStore.countConfiguredHostsFast(ctx));

        final java.util.Map<String, String> summaries = SitePermissionsStore.summariesForHosts(
                ctx, Arrays.asList("https://one.example", "only-https.example"), false);
        assertTrue(summaries.get("https://one.example").contains(ctx.getString(R.string.site_settings_summary_allowed, 1)));
        assertTrue(summaries.get("only-https.example").contains(ctx.getString(R.string.site_settings_https_exception_short)));
    }
}
