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
}
