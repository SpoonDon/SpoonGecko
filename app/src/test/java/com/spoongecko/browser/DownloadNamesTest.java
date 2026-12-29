package com.spoongecko.browser;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class DownloadNamesTest {

    private static final DownloadNames.MimeLookup TEST_MIMES = new DownloadNames.MimeLookup() {
        private final Map<String, String> extToMime = new HashMap<>();
        private final Map<String, String> mimeToExt = new HashMap<>();
        {
            put("zip", "application/zip");
            put("pdf", "application/pdf");
            put("mp3", "audio/mpeg");
            put("txt", "text/plain");
            put("csv", "text/csv");
        }
        private void put(String ext, String mime) {
            extToMime.put(ext, mime);
            mimeToExt.put(mime, ext);
        }
        @Override public String mimeForExtension(String ext) { return extToMime.get(ext); }
        @Override public String extensionForMime(String mime) { return mimeToExt.get(mime); }
    };

    @Test
    public void fromContentDisposition_prefersExtendedAndDecodesRfc2047() {
        final String header = "attachment; filename=\"fallback;name.txt\"; filename*=UTF-8''%E2%82%AC%20rates.csv";
        assertEquals("\u20AC rates.csv", DownloadNames.fromContentDisposition(header));

        final String b64 = Base64.getEncoder().encodeToString("hello world.pdf".getBytes(StandardCharsets.UTF_8));
        assertEquals("hello world.pdf",
                DownloadNames.fromContentDisposition("attachment; filename=\"=?UTF-8?B?" + b64 + "?=\""));
        assertEquals("report Q1.txt",
                DownloadNames.fromContentDisposition("attachment; filename=\"=?UTF-8?Q?report_Q1.txt?=\""));
        assertEquals("a\"b.zip",
                DownloadNames.fromContentDisposition("attachment; filename=\"a\\\"b.zip\""));
        assertNull(DownloadNames.fromContentDisposition(null));
    }

    @Test
    public void urlFileName_stripsQueryFragmentAndMatrixParams() {
        assertEquals("song name.mp3",
                DownloadNames.urlFileName("https://example.com/dl/song%20name.mp3;jsessionid=123?token=x#top"));
        assertNull(DownloadNames.urlFileName("https://example.com/"));
        assertNull(DownloadNames.urlFileName("data:text/plain,hello"));
        assertNull(DownloadNames.urlFileName(null));
    }

    @Test
    public void sanitize_blocksTraversalIllegalCharsLeadingDotsAndLongNames() {
        assertEquals("secret.txt", DownloadNames.sanitize("../../dir\\secret.txt"));
        assertEquals("file_name_.zip", DownloadNames.sanitize("  .file:name?.zip.  "));
        assertEquals(DownloadNames.FALLBACK_NAME, DownloadNames.sanitize("...   ..."));
        assertEquals(DownloadNames.FALLBACK_NAME, DownloadNames.sanitize(null));

        final String longBase = new String(new char[180]).replace('\0', 'a');
        final String sanitized = DownloadNames.sanitize(longBase + ".pdf");
        assertTrue(sanitized.length() <= 120);
        assertTrue(sanitized.endsWith(".pdf"));

        // 90 CJK chars (270 UTF-8 bytes) + ".pdf" must stay <= 240 UTF-8 bytes.
        final String longCjk = new String(new char[90]).replace('\0', '\u4e2d');
        final String sanitizedCjk = DownloadNames.sanitize(longCjk + ".pdf");
        assertTrue(sanitizedCjk.getBytes(StandardCharsets.UTF_8).length <= 240);
        assertTrue(sanitizedCjk.endsWith(".pdf"));

        // Emoji surrogate pairs must never be split into lone surrogates.
        final StringBuilder emojis = new StringBuilder();
        for (int i = 0; i < 80; i++) emojis.append("\uD83D\uDE00");
        final String sanitizedEmoji = DownloadNames.sanitize(emojis + ".png");
        assertTrue(sanitizedEmoji.length() <= 120);
        assertTrue(sanitizedEmoji.getBytes(StandardCharsets.UTF_8).length <= 240);
        assertTrue(sanitizedEmoji.endsWith(".png"));
        for (int i = 0; i < sanitizedEmoji.length(); i++) {
            final char c = sanitizedEmoji.charAt(i);
            if (Character.isHighSurrogate(c)) {
                assertTrue(i + 1 < sanitizedEmoji.length() && Character.isLowSurrogate(sanitizedEmoji.charAt(i + 1)));
                i++;
            } else {
                assertFalse(Character.isLowSurrogate(c));
            }
        }
    }

    @Test
    public void fileName_addsMimeExtensionAndReplacesDynamicScriptExtension() {
        assertEquals("get.zip",
                DownloadNames.fileName("https://example.com/get.php?id=5", null, "application/zip", TEST_MIMES));
        assertEquals("download.pdf",
                DownloadNames.fileName("https://example.com/download", null, "application/pdf; charset=binary", TEST_MIMES));
        // When Content-Disposition explicitly names a file, keep its extension.
        assertEquals("script.php",
                DownloadNames.fileName("https://example.com/x", "attachment; filename=\"script.php\"", "application/zip", TEST_MIMES));
    }

    @Test
    public void effectiveMime_and_helpers_keepExtensionAndMimeAligned() {
        assertEquals("text/csv", DownloadNames.effectiveMime("report.csv", "text/plain", TEST_MIMES));
        assertEquals(DownloadNames.GENERIC_MIME, DownloadNames.effectiveMime("data.unknownext", "text/plain", TEST_MIMES));
        assertEquals("application/pdf", DownloadNames.effectiveMime("noext", "APPLICATION/PDF; charset=utf-8", TEST_MIMES));
        assertEquals(DownloadNames.GENERIC_MIME, DownloadNames.effectiveMime("noext", "application/force-download", TEST_MIMES));

        assertTrue(DownloadNames.isGeneric("application/octet-stream"));
        assertTrue(DownloadNames.isGeneric(null));
        assertFalse(DownloadNames.isGeneric("application/zip"));

        assertEquals("gz", DownloadNames.extensionOf("archive.tar.GZ"));
        assertEquals("", DownloadNames.extensionOf(".hidden"));
        assertEquals("", DownloadNames.extensionOf("trailing."));
        assertEquals("", DownloadNames.extensionOf("bad.ext!"));
    }

    @Test
    public void downloadPolicy_checksUrlsAndHtmlLandingPages() {
        assertTrue(DownloadPolicy.isDownloadLinkUrl("https://example.com/audio/track%201.mp3?dl=1"));
        assertTrue(DownloadPolicy.isDownloadLinkUrl("http://example.com/notes.txt;v=2#line1"));
        assertFalse(DownloadPolicy.isDownloadLinkUrl("https://example.com/file.zip"));
        assertFalse(DownloadPolicy.isDownloadLinkUrl("https://example.com/file.apk"));
        assertFalse(DownloadPolicy.isDownloadLinkUrl("https://example.com"));
        assertFalse(DownloadPolicy.isDownloadLinkUrl("file:///sdcard/song.mp3"));

        assertTrue(DownloadPolicy.isHtmlPageResponse("text/html; charset=utf-8", null));
        assertTrue(DownloadPolicy.isHtmlPageResponse("application/xhtml+xml", "inline"));
        assertTrue(DownloadPolicy.isHtmlPageResponse(null, null));
        assertFalse(DownloadPolicy.isHtmlPageResponse("text/html", "attachment; filename=\"page.html\""));
        assertFalse(DownloadPolicy.isHtmlPageResponse("audio/mpeg", null));
    }
}
