package com.spoongecko.browser;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class TranslationAndMediaTest {

    @Test
    public void translationLanguages_normalizesLegacyCodesAndFallbacks() {
        assertEquals("he", TranslationLanguages.primaryOf("iw-IL"));
        assertEquals("id", TranslationLanguages.primaryOf("in_ID"));
        assertEquals("yi", TranslationLanguages.primaryOf("ji"));
        assertEquals("nb", TranslationLanguages.primaryOf("no-NO"));
        assertTrue(TranslationLanguages.sameLanguage("pt-BR", "pt"));
        assertFalse(TranslationLanguages.sameLanguage("fr", "de"));

        final List<String> supported = Arrays.asList("en", "zh-Hant", "es", "he");
        assertEquals("zh-Hant", TranslationLanguages.match("zh-Hant-TW", supported));
        assertEquals("he", TranslationLanguages.match("iw-IL", supported));
        assertNull(TranslationLanguages.match("ja-JP", supported));

        assertEquals("es", TranslationLanguages.pickTarget("es-MX", null, supported, "en-US"));
        assertEquals("he", TranslationLanguages.pickTarget(null, Arrays.asList("ja", "iw"), supported, "en"));
        assertEquals("en", TranslationLanguages.pickTarget(null, null, supported, "de"));
        assertEquals("en", TranslationLanguages.pickTarget("   ", null, Collections.emptyList(), "en-US"));
    }

    @Test
    public void translationLanguages_sortsDeduplicatesAndFilters() {
        final List<TranslationLanguages.Lang> list = TranslationLanguages.sorted(Arrays.asList(
                new TranslationLanguages.Lang("es", "Spanish"),
                new TranslationLanguages.Lang("fr", "French"),
                new TranslationLanguages.Lang("es", "Spanish Dup")
        ));
        assertEquals(2, list.size());
        assertEquals("fr", list.get(0).code);
        assertEquals("es", list.get(1).code);
        assertEquals(1, TranslationLanguages.filter(list, "span").size());
        assertEquals(1, TranslationLanguages.filter(list, "FR").size());
        assertEquals(2, TranslationLanguages.filter(list, "   ").size());
    }

    @Test
    public void mediaTracker_prefersPlayingAndProtectsAgainstIdleActivation() {
        final MediaTracker<String> tracker = new MediaTracker<>();
        tracker.activated("music");
        tracker.play("music");
        tracker.metadata("music", "Track 1", "Artist", "Album");
        tracker.pause("music");
        tracker.activated("idle-video");

        assertEquals("music", tracker.current().key);
        assertEquals("music", tracker.lastPlayed().key);
        assertFalse(tracker.anyPlaying());

        tracker.play("video");
        assertEquals("video", tracker.current().key);
        assertTrue(tracker.anyPlaying());

        tracker.stop("video");
        assertEquals("video", tracker.latest().key);
        assertEquals("music", tracker.current().key);

        tracker.deactivated("ghost");
        assertNull(tracker.pause("ghost"));
        assertNull(tracker.stop("ghost"));

        assertTrue(tracker.prune(k -> "video".equals(k)));
        assertNull(tracker.get("music"));

        assertEquals("Song", MediaTracker.displayTitle(" Song ", "Page", "example.com"));
        assertEquals("Page", MediaTracker.displayTitle(" ", "Page", "example.com"));
        assertEquals("example.com", MediaTracker.displayTitle("New tab", "", "example.com"));
        assertEquals("Playing media", MediaTracker.displayTitle("", "New tab", " "));
    }
}
