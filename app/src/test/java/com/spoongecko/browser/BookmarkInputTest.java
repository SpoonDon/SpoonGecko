package com.spoongecko.browser;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class BookmarkInputTest {

    @Test
    public void normalizeInputUrl_addsHttpsForBareHostsAndPortsButPreservesExplicitSchemes() {
        assertEquals("", BookmarkRepository.normalizeInputUrl(null));
        assertEquals("", BookmarkRepository.normalizeInputUrl("   "));
        assertEquals("https://example.com", BookmarkRepository.normalizeInputUrl("example.com"));
        assertEquals("https://example.com/path", BookmarkRepository.normalizeInputUrl("  example.com/path  "));
        assertEquals("https://localhost:8080/app", BookmarkRepository.normalizeInputUrl("localhost:8080/app"));
        assertEquals("https://localhost:3000?q=1", BookmarkRepository.normalizeInputUrl("localhost:3000?q=1"));
        assertEquals("http://192.168.1.1/", BookmarkRepository.normalizeInputUrl("http://192.168.1.1/"));
        assertEquals("https://github.com/org/repo", BookmarkRepository.normalizeInputUrl("https://github.com/org/repo"));
        assertEquals("HTTP://EXAMPLE.COM", BookmarkRepository.normalizeInputUrl("HTTP://EXAMPLE.COM"));
        assertTrue(BookmarkRepository.isBookmarkable(
                BookmarkRepository.normalizeInputUrl("HTTP://EXAMPLE.COM"), "Example"));

        // Non-numeric text after colon must NOT be misclassified as a port.
        assertEquals("example:123abc", BookmarkRepository.normalizeInputUrl("example:123abc"));
        assertFalse(BookmarkRepository.isBookmarkable(
                BookmarkRepository.normalizeInputUrl("example:123abc"), "bad"));
        assertEquals("http:example.com", BookmarkRepository.normalizeInputUrl("http:example.com"));
        assertFalse(BookmarkRepository.isBookmarkable(
                BookmarkRepository.normalizeInputUrl("http:example.com"), "bad"));
        assertEquals("://missing-scheme", BookmarkRepository.normalizeInputUrl("://missing-scheme"));
        assertFalse(BookmarkRepository.isBookmarkable(
                BookmarkRepository.normalizeInputUrl("://missing-scheme"), "bad"));

        // Explicit non-web schemes stay untouched so isBookmarkable rejects them cleanly.
        assertEquals("javascript:alert(1)", BookmarkRepository.normalizeInputUrl("javascript:alert(1)"));
        assertFalse(BookmarkRepository.isBookmarkable(
                BookmarkRepository.normalizeInputUrl("javascript:alert(1)"), "bad"));
        assertFalse(BookmarkRepository.isBookmarkable(
                BookmarkRepository.normalizeInputUrl("file:///etc/hosts"), "bad"));
        assertTrue(BookmarkRepository.isBookmarkable(
                BookmarkRepository.normalizeInputUrl("example.org"), "Example"));
    }

    @Test
    public void hostLabel_stripsWwwAndHandlesInvalidInput() {
        assertEquals("github.com", HomeBookmarkDialogs.hostLabel("https://www.github.com/explore"));
        assertEquals("example.com", HomeBookmarkDialogs.hostLabel("https://example.com"));
        assertEquals("", HomeBookmarkDialogs.hostLabel(""));
        assertEquals("", HomeBookmarkDialogs.hostLabel(null));
    }

    @Test
    public void isBookmarkable_rejectsUserInfoControlCharsAndOversizedUrls() {
        assertFalse(BookmarkRepository.isBookmarkable("https://user:pass@example.com/", "Auth"));
        assertFalse(BookmarkRepository.isBookmarkable("https://example.com/\npath", "Newline"));
        assertFalse(BookmarkRepository.isBookmarkable("https://example.com/with space", "Space"));
        final StringBuilder huge = new StringBuilder("https://example.com/");
        for (int i = 0; i < 8200; i++) huge.append('a');
        assertFalse(BookmarkRepository.isBookmarkable(huge.toString(), "Huge"));
        assertTrue(BookmarkRepository.isBookmarkable("https://example.com/ok?a=1&b=2", "OK"));
    }

    @Test(expected = IllegalArgumentException.class)
    public void bookmarkSync_rejectsJsonObjectWithoutBookmarksArray() throws Exception {
        BookmarkSync.parseBookmarks("{\"app\":\"SpoonGecko\",\"other\":[{\"url\":\"https://example.com\"}]}");
    }

    @Test
    public void bookmarkSync_htmlParserPreservesEscapedAngleBracketsAndStripsTags() throws Exception {
        final String html = "<DL><DT><A HREF=\"https://example.com/?a=1&amp;b=2\" ADD_DATE=\"1700000000\">"
                + "<b>2 &lt; 3 &amp; 4 &gt; 1</b></A></DL>";
        final java.util.List<BookmarkEntity> parsed = BookmarkSync.parseBookmarks(html);
        assertEquals(1, parsed.size());
        assertEquals("https://example.com/?a=1&b=2", parsed.get(0).url);
        assertEquals("2 < 3 & 4 > 1", parsed.get(0).title);
        assertEquals(1700000000000L, parsed.get(0).createdAt);
    }

    @Test
    public void faviconStore_sampleSizeAndContentTypeGuards() {
        final int sample = FaviconStore.computeSampleSize(50_000, 10);
        assertTrue("Expected downsampling for extreme width, got " + sample, 50_000 / sample <= 2048);
        assertEquals(1, FaviconStore.computeSampleSize(64, 64));

        assertTrue(FaviconStore.isAcceptableIconContentType(null));
        assertTrue(FaviconStore.isAcceptableIconContentType(""));
        assertTrue(FaviconStore.isAcceptableIconContentType("image/png"));
        assertTrue(FaviconStore.isAcceptableIconContentType("image/x-icon"));
        assertTrue(FaviconStore.isAcceptableIconContentType("application/octet-stream"));
        assertFalse(FaviconStore.isAcceptableIconContentType("image/svg+xml"));
        assertFalse(FaviconStore.isAcceptableIconContentType("text/html; charset=utf-8"));
    }
}
