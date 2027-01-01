package com.spoongecko.browser;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class DataUriAndErrorPageTest {

    @Test
    public void dataUri_decodesBase64PercentEscapesAndPlainText() {
        final byte[] expected = "hello=world".getBytes(StandardCharsets.UTF_8);
        final String encoded = Base64.getEncoder().encodeToString(expected).replace("=", "%3D");
        final DataUri.Parsed b64 = DataUri.parse("DATA:Text/Plain;base64," + encoded);
        assertNotNull(b64);
        assertEquals("text/plain", b64.mime);
        assertArrayEquals(expected, b64.data);

        final DataUri.Parsed plain = DataUri.parse("data:,Hello%20World!");
        assertNotNull(plain);
        assertEquals("text/plain", plain.mime);
        assertEquals("Hello World!", new String(plain.data, StandardCharsets.UTF_8));

        assertFalse(DataUri.isDataUri("https://example.com"));
        assertNull(DataUri.parse("data:text/plain;no-comma"));
        assertNull(DataUri.parse("data:text/plain;base64,!!!invalid!!!"));
        assertNull(DataUri.parse("data:text/plain bad,hello"));
        assertNull(DataUri.parse("data:text/plain\r\nX-Test:1,hello"));
        assertNull(DataUri.parse("data:invalidmime,hello"));
        assertNull(DataUri.parse("data:a/b/c,hello"));
    }

    @Test
    public void errorPageHtml_escapesUntrustedContentAndBlocksUnsafeLinks() {
        assertEquals("&lt;script&gt;&quot;&#39;&amp;",
                ErrorPageHtml.escape("<script>\"'&"));
        assertEquals("", ErrorPageHtml.escape(null));

        assertTrue(ErrorPageHtml.isSafeHttpUrl("https://192.168.1.1/"));
        assertTrue(ErrorPageHtml.isSafeHttpUrl("http://example.com"));
        assertFalse(ErrorPageHtml.isSafeHttpUrl("javascript:alert(1)"));
        assertFalse(ErrorPageHtml.isSafeHttpUrl("https://example.com/\nheader"));

        final ErrorPageHtml.Model m = new ErrorPageHtml.Model();
        m.title = "<b>Error</b>";
        m.failedUrl = "https://bad.test/<img src=x onerror=1>";
        m.lead = "Certificate mismatch";
        m.altUrl = "javascript:alert(1)";
        m.retryUrl = "https://192.168.1.1/status";
        m.offerProceed = true;
        m.proceedHost = "192.168.1.1";

        final String html = ErrorPageHtml.render(m);
        assertTrue(html.contains("&lt;b&gt;Error&lt;/b&gt;"));
        assertFalse(html.contains("<img src=x"));
        assertFalse(html.contains("javascript:alert(1)"));
        assertTrue(html.contains("href=\"https://192.168.1.1/status\""));
        assertTrue(html.contains("Continue to 192.168.1.1 (unsafe)"));
    }

    @Test
    public void errorPageHtml_publicCertErrorUsesCollapsedSessionOnlyOverride() {
        final ErrorPageHtml.Model pub = new ErrorPageHtml.Model();
        pub.title = "Connection isn\u2019t private";
        pub.failedUrl = "https://www.psc.wb.gov.in/";
        pub.offerProceed = true;
        pub.proceedInAdvanced = true;
        pub.proceedAllowRemember = false;
        pub.proceedHost = "www.psc.wb.gov.in";

        final String html = ErrorPageHtml.render(pub);
        assertTrue(html.contains("<details class=\"adv\"><summary>Advanced</summary>"));
        assertTrue(html.contains("Continue to www.psc.wb.gov.in for this session (unsafe)"));
        assertFalse(html.contains("Remember this certificate for this device"));
        assertTrue(html.contains("role=\"dialog\""));
        assertTrue(html.contains("I understand the risks and want to continue"));
        assertTrue(html.contains("id=\"ok\" disabled"));
        assertTrue(html.contains("var temp=k?!k.checked:true;"));
    }

    @Test
    public void errorPageHtml_httpsOnlyConfirmAltRequiresAcknowledgment() {
        final ErrorPageHtml.Model m = new ErrorPageHtml.Model();
        m.title = "Secure connection isn\u2019t available";
        m.altUrl = "http://example.org/";
        m.altLabel = "Continue to HTTP site (unencrypted)";
        m.confirmAlt = true;
        m.confirmTitle = "Open unencrypted HTTP site?";
        m.confirmRisks.add("No encryption <script>alert(1)</script>");

        final String html = ErrorPageHtml.render(m);
        assertTrue(html.contains("id=\"alt\""));
        assertTrue(html.contains("Open unencrypted HTTP site?"));
        assertTrue(html.contains("No encryption &lt;script&gt;alert(1)&lt;/script&gt;"));
        assertFalse(html.contains("<script>alert(1)</script>"));
        assertTrue(html.contains("alt.addEventListener('click',function(ev){ev.preventDefault();openCfm('alt');});"));
        assertTrue(html.contains("location.href=a.getAttribute('data-bypass')||a.getAttribute('href');"));
        assertFalse(html.contains("data-bypass="));

        final String token = "0123456789abcdef0123456789abcdef";
        m.altBypassUrl = ErrorPageHtml.HTTPS_BYPASS_PREFIX + token;
        final String withToken = ErrorPageHtml.render(m);
        assertTrue(withToken.contains("href=\"http://example.org/\""));
        assertTrue(withToken.contains("data-bypass=\"spoongecko-https-bypass://proceed/" + token + "\""));

        // Invalid tokens must never be emitted into data-bypass.
        m.altBypassUrl = ErrorPageHtml.HTTPS_BYPASS_PREFIX + "not-a-valid-token";
        assertFalse(ErrorPageHtml.render(m).contains("data-bypass="));
    }

    @Test
    public void httpsBypassUrl_acceptsOnlyExactLowercaseHexToken() {
        assertTrue(ErrorPageHtml.isSafeHttpsBypassUrl(
                ErrorPageHtml.HTTPS_BYPASS_PREFIX + "0123456789abcdef0123456789abcdef"));
        assertFalse(ErrorPageHtml.isSafeHttpsBypassUrl(
                ErrorPageHtml.HTTPS_BYPASS_PREFIX + "0123456789ABCDEF0123456789ABCDEF"));
        assertFalse(ErrorPageHtml.isSafeHttpsBypassUrl(
                ErrorPageHtml.HTTPS_BYPASS_PREFIX + "short"));
        assertFalse(ErrorPageHtml.isSafeHttpsBypassUrl("http://example.org/"));
    }

    @Test
    public void errorPageHtml_infoBoxRendersEscapedItemsWithoutBypass() {
        final ErrorPageHtml.Model m = new ErrorPageHtml.Model();
        m.title = "Connection isn\u2019t private";
        m.infoTitle = "Ways this might be resolved";
        m.infoItems.add("Check date & time <b>now</b>");

        final String html = ErrorPageHtml.render(m);
        assertTrue(html.contains("<div class=\"bx\"><h2>Ways this might be resolved</h2>"));
        assertTrue(html.contains("<li>Check date &amp; time &lt;b&gt;now&lt;/b&gt;</li>"));
        assertFalse(html.contains("id=\"g\""));
        assertFalse(html.contains("id=\"cfm\""));
    }

    @Test
    public void errorPageHtml_allVisualKindsRenderDistinctIconsAndBadges() {
        final java.util.Set<String> svgs = new java.util.HashSet<>();
        final java.util.Set<String> badges = new java.util.HashSet<>();
        for (ErrorPageHtml.VisualKind kind : ErrorPageHtml.VisualKind.values()) {
            final ErrorPageHtml.Model m = new ErrorPageHtml.Model();
            m.visual = kind;
            m.title = "Test error";
            final String html = ErrorPageHtml.render(m);
            assertTrue("Missing data-kind for " + kind, html.contains("data-kind=\"" + kind.name() + "\""));
            assertTrue("Missing badge for " + kind, html.contains(kind.badge));
            assertTrue("Missing SVG for " + kind, html.contains("<svg "));
            assertTrue("Duplicate SVG for " + kind, svgs.add(kind.svg));
            assertTrue("Duplicate badge for " + kind, badges.add(kind.badge));
        }
    }
}
