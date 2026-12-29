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
        assertEquals("http://192.168.1.1/", BookmarkRepository.normalizeInputUrl("http://192.168.1.1/"));
        assertEquals("https://github.com/org/repo", BookmarkRepository.normalizeInputUrl("https://github.com/org/repo"));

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
}
