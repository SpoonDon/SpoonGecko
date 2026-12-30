package com.spoongecko.browser;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class PdfAndTabGroupPureTest {

    @Test
    public void pdfSupport_detectsResponsesAndBuildsSafeNames() {
        assertTrue(PdfSupport.looksLikePdfUrl("https://example.com/files/doc%201.pdf?dl=1#p2"));
        assertFalse(PdfSupport.looksLikePdfUrl("https://example.com/.pdf"));
        assertFalse(PdfSupport.looksLikePdfUrl("https://example.com/page.html"));

        assertTrue(PdfSupport.isPdfResponse("https://example.com/get", "application/pdf; charset=binary", null));
        assertTrue(PdfSupport.isPdfResponse("https://example.com/get", "application/octet-stream", "attachment; filename=\"a.pdf\""));
        assertFalse(PdfSupport.isPdfResponse("https://example.com/get", "text/html", null));

        assertTrue(PdfSupport.isAttachmentDisposition("ATTACHMENT; filename=\"a.pdf\""));
        assertFalse(PdfSupport.isAttachmentDisposition("inline; filename=\"a.pdf\""));

        assertEquals("doc 1.pdf", PdfSupport.fileNameFor("Ignored Title", "https://example.com/doc%201.pdf"));
        assertEquals("My_Report.pdf", PdfSupport.fileNameFor("My:Report", "https://example.com/page"));
        assertEquals("example.com.pdf", PdfSupport.fileNameFor("", "https://example.com/page"));
        assertEquals("page.pdf", PdfSupport.fileNameFor("", ""));

        final String cd = PdfSupport.contentDisposition("my report.pdf");
        assertTrue(cd.startsWith("attachment; filename*=UTF-8''my%20report.pdf"));
    }

    @Test
    public void pdfSupport_mapsHeadersFootersPrefsForHideAndShow() {
        final java.util.Map<String, String> hidden = PdfSupport.headersFootersPrefMap(false);
        assertEquals(6, hidden.size());
        assertEquals("", hidden.get(PdfSupport.PREF_PRINT_HEADER_LEFT));
        assertEquals("", hidden.get(PdfSupport.PREF_PRINT_HEADER_CENTER));
        assertEquals("", hidden.get(PdfSupport.PREF_PRINT_HEADER_RIGHT));
        assertEquals("", hidden.get(PdfSupport.PREF_PRINT_FOOTER_LEFT));
        assertEquals("", hidden.get(PdfSupport.PREF_PRINT_FOOTER_CENTER));
        assertEquals("", hidden.get(PdfSupport.PREF_PRINT_FOOTER_RIGHT));

        final java.util.Map<String, String> shown = PdfSupport.headersFootersPrefMap(true);
        assertEquals(6, shown.size());
        assertEquals("&T", shown.get(PdfSupport.PREF_PRINT_HEADER_LEFT));
        assertEquals("", shown.get(PdfSupport.PREF_PRINT_HEADER_CENTER));
        assertEquals("&U", shown.get(PdfSupport.PREF_PRINT_HEADER_RIGHT));
        assertEquals("&PT", shown.get(PdfSupport.PREF_PRINT_FOOTER_LEFT));
        assertEquals("", shown.get(PdfSupport.PREF_PRINT_FOOTER_CENTER));
        assertEquals("&D", shown.get(PdfSupport.PREF_PRINT_FOOTER_RIGHT));
    }

    @Test
    public void tabGroup_clampsColorsSanitizesTitlesAndSuggestsHosts() {
        assertEquals(0, TabGroup.clampColorIndex(-1));
        assertEquals(0, TabGroup.clampColorIndex(99));
        assertEquals(3, TabGroup.clampColorIndex(3));

        final String longTitle = new String(new char[80]).replace('\0', 'X');
        assertEquals(48, TabGroup.sanitizeTitle(longTitle).length());
        assertEquals("", TabGroup.sanitizeTitle(null));

        final TabGroup g = new TabGroup("", "  Work  ", 2, true, false);
        assertFalse(g.id.isEmpty());
        assertEquals("Work", g.title);
        assertEquals(TabGroup.PALETTE[2], g.accentColor());
        assertEquals((TabGroup.PALETTE[2] & 0x00FFFFFF) | 0x44000000, g.fillColor(0x44));
        assertEquals("Work", g.displayTitle("Fallback"));

        final TabGroup copy = g.copy();
        assertEquals(g.id, copy.id);
        assertEquals(g.colorIndex, copy.colorIndex);
        assertEquals(g.collapsed, copy.collapsed);

        assertEquals("github.com", TabGroup.suggestTitleForUrl("https://www.github.com/repo"));
        assertEquals("wikipedia.org", TabGroup.suggestTitleForUrl("https://m.wikipedia.org/wiki/Java"));
        assertEquals("", TabGroup.suggestTitleForUrl("about:blank"));
    }

    @Test
    public void pdfSupport_truncatesLongFileNameWhilePreservingExtension() {
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 160; i++) sb.append('a');
        sb.append(".pdf");
        final String truncated = PdfSupport.truncateFileName(sb.toString(), 120);
        assertEquals(120, truncated.length());
        assertTrue(truncated.endsWith(".pdf"));
        assertEquals("report.pdf", PdfSupport.truncateFileName("report.pdf", 120));
        assertEquals("document.pdf", PdfSupport.truncateFileName("", 120));
    }

    @Test
    public void browserPrompts_parseDateBoundsMsSupportsPre1970Dates() {
        final long pre1970 = BrowserPrompts.parseDateBoundsMs("1900-01-01");
        assertTrue(pre1970 != Long.MIN_VALUE);
        assertTrue(pre1970 < 0L);

        final long post1970 = BrowserPrompts.parseDateBoundsMs("2025-05-15T10:30");
        assertTrue(post1970 != Long.MIN_VALUE);
        assertTrue(post1970 > 0L);

        assertEquals(Long.MIN_VALUE, BrowserPrompts.parseDateBoundsMs(""));
        assertEquals(Long.MIN_VALUE, BrowserPrompts.parseDateBoundsMs(null));
        assertEquals(Long.MIN_VALUE, BrowserPrompts.parseDateBoundsMs("not-a-date"));
        assertEquals(Long.MIN_VALUE, BrowserPrompts.parseDateBoundsMs("2024-02-30"));
    }

    @Test
    public void tabGroup_sanitizeTitlePreservesSurrogatePairs() {
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 47; i++) sb.append('a');
        sb.append("\uD83D\uDE00"); // 49 UTF-16 chars, high surrogate at index 47
        final String sanitized = TabGroup.sanitizeTitle(sb.toString());
        assertEquals(47, sanitized.length());
        assertFalse(Character.isHighSurrogate(sanitized.charAt(sanitized.length() - 1)));
    }

    @Test
    public void sessionAdoption_cancelStopsPollingAndSkipsCallbacks() {
        final java.util.List<Runnable> queue = new java.util.ArrayList<>();
        final int[] callbacks = {0};
        final SessionAdoption.Scheduler scheduler = new SessionAdoption.Scheduler() {
            @Override public void post(Runnable r) { queue.add(r); }
            @Override public void postDelayed(Runnable r, long delayMs) { queue.add(r); }
        };
        final SessionAdoption.Handle handle = SessionAdoption.await(scheduler, new SessionAdoption.Target() {
            @Override public boolean isGone() { return false; }
            @Override public boolean isOpen() { return true; }
            @Override public void adopted() { callbacks[0]++; }
            @Override public void openItself() { callbacks[0]++; }
            @Override public void dropped() { callbacks[0]++; }
        }, false);
        handle.cancel();
        while (!queue.isEmpty()) {
            queue.remove(0).run();
        }
        assertEquals(0, callbacks[0]);
        assertTrue(handle.isCancelled());
    }
}
