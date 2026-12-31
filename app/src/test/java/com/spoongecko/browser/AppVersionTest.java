package com.spoongecko.browser;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class AppVersionTest {

    @Test
    public void stripLeadingV_and_displayTag() {
        assertEquals("1.2.3", AppVersion.stripLeadingV("  v1.2.3  "));
        assertEquals("2.0.0-beta.1", AppVersion.stripLeadingV("V2.0.0-beta.1"));
        assertEquals("verbose", AppVersion.stripLeadingV("verbose"));
        assertEquals("v1.2.3", AppVersion.displayTag("1.2.3"));
        assertEquals("v1.2.3", AppVersion.displayTag("v1.2.3"));
        assertEquals("", AppVersion.displayTag("   "));
    }

    @Test
    public void parse_handlesMetadataPrereleaseAndInvalidInputs() {
        final AppVersion v = AppVersion.parse("v1.4.2-beta.3+build.99");
        assertNotNull(v);
        assertEquals(Integer.valueOf(1), v.core.get(0));
        assertEquals(Integer.valueOf(4), v.core.get(1));
        assertEquals(Integer.valueOf(2), v.core.get(2));
        assertEquals("beta", v.preRelease[0]);
        assertEquals("3", v.preRelease[1]);

        assertNull(AppVersion.parse(null));
        assertNull(AppVersion.parse(""));
        assertNull(AppVersion.parse("alpha"));
        assertNull(AppVersion.parse("1..2"));
        assertNull(AppVersion.parse("1. 2.3"));
        assertNull(AppVersion.parse("1.2.3-"));
        assertNull(AppVersion.parse("1.2.3-alpha..1"));
        assertNull(AppVersion.parse("99999999999999.0.0"));
    }

    @Test
    public void compareVersions_followsSemVerPrecedence() {
        assertEquals(0, AppVersion.compareVersions("v1.2", "1.2.0"));
        assertTrue(AppVersion.compareVersions("1.10.0", "1.2.9") > 0);
        assertTrue(AppVersion.compareVersions("1.0.0", "1.0.0-beta.1") > 0);
        assertTrue(AppVersion.compareVersions("1.0.0-alpha.2", "1.0.0-alpha.10") < 0);
        assertTrue(AppVersion.compareVersions("1.0.0-alpha.1", "1.0.0-alpha.beta") < 0);
        assertTrue(AppVersion.compareVersions("1.0.0-alpha", "1.0.0-alpha.1") < 0);
        assertTrue(AppVersion.compareVersions(
                "1.0.0-99999999999999999999",
                "1.0.0-100000000000000000000") < 0);
    }

    @Test
    public void isNewer_handlesDevAndInvalidCandidates() {
        assertTrue(AppVersion.isNewer("v1.0.0", "0.9.9"));
        assertTrue(AppVersion.isNewer("v0.0.1", "0.0.0-dev.abc1234"));
        assertFalse(AppVersion.isNewer("v1.0.0", "1.0.0"));
        assertFalse(AppVersion.isNewer("v0.9.0", "1.0.0"));
        assertFalse(AppVersion.isNewer("not-a-version", "1.0.0"));
        assertTrue(AppVersion.isNewer("1.0.0", ""));
    }

    @Test
    public void matchesAbiToken_and_scoreApkAsset_doNotConfuseX86WithX86_64() {
        assertFalse(AppUpdateClient.matchesAbiToken("spoongecko-x86_64.apk", "x86"));
        assertFalse(AppUpdateClient.matchesAbiToken("spoongecko-x86-64.apk", "x86"));
        assertTrue(AppUpdateClient.matchesAbiToken("spoongecko-x86_64.apk", "x86_64"));
        assertTrue(AppUpdateClient.matchesAbiToken("spoongecko-x86-release.apk", "x86"));
        assertTrue(AppUpdateClient.matchesAbiToken("spoongecko_x86.apk", "x86"));
        assertTrue(AppUpdateClient.matchesAbiToken("spoongecko-arm64-v8a.apk", "arm64-v8a"));

        final String[] x86Only = new String[]{"x86"};
        final int x86Match = AppUpdateClient.scoreApkAsset("SpoonGecko-v1.0.0-x86.apk", x86Only);
        final int universal = AppUpdateClient.scoreApkAsset("SpoonGecko-v1.0.0.apk", x86Only);
        final int x64Mismatch = AppUpdateClient.scoreApkAsset("SpoonGecko-v1.0.0-x86_64.apk", x86Only);
        assertTrue(x86Match > universal);
        assertTrue(universal > x64Mismatch);
    }

    @Test
    public void trustedGitHubUrls_arePinnedToSpoonGeckoRepoAndAssetHosts() {
        assertTrue(AppUpdateClient.isTrustedGitHubApiUrl(
                "https://api.github.com/repos/SpoonDon/SpoonGecko/releases/latest"));
        assertFalse(AppUpdateClient.isTrustedGitHubApiUrl(
                "https://api.github.com/repos/attacker/other/releases/latest"));
        assertTrue(AppUpdateClient.isTrustedGitHubReleasePageUrl(
                "https://github.com/SpoonDon/SpoonGecko/releases/tag/v1.0.0"));
        assertFalse(AppUpdateClient.isTrustedGitHubReleasePageUrl(
                "https://github.com/attacker/SpoonGecko/releases/tag/v1.0.0"));
        assertFalse(AppUpdateClient.isTrustedGitHubUrl(
                "https://attacker.github.com/SpoonDon/SpoonGecko/releases"));
        assertTrue(AppUpdateClient.isTrustedGitHubAssetUrl(
                "https://github.com/SpoonDon/SpoonGecko/releases/download/v1.0.0/app.apk"));
        assertTrue(AppUpdateClient.isTrustedGitHubAssetUrl(
                "https://objects.githubusercontent.com/github-production-release-asset/123"));
        assertTrue(AppUpdateClient.isTrustedGitHubAssetUrl(
                "https://release-assets.githubusercontent.com/github-production-release-asset/123"));
        assertFalse(AppUpdateClient.isTrustedGitHubAssetUrl(
                "https://raw.githubusercontent.com/attacker/repo/main/evil.apk"));
    }
}
