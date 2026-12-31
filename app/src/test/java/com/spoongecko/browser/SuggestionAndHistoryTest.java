package com.spoongecko.browser;

import org.junit.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class SuggestionAndHistoryTest {

    @Test
    public void suggestionRanker_parsesEscapesAndNormalizesUrls() {
        assertNull(SuggestionRanker.parse("   "));
        assertNull(SuggestionRanker.parse("https://www."));
        final SuggestionRanker.Query q = SuggestionRanker.parse("https://www.GitHub.com  spoon  gecko  one  two  extra");
        assertNotNull(q);
        assertEquals(SuggestionRanker.MAX_TOKENS, q.tokens.size());
        assertEquals("github.com", q.tokens.get(0));
        assertEquals("my\\_site\\%100\\\\", SuggestionRanker.escapeLike("my_site%100\\"));

        assertEquals("example.com/a", SuggestionRanker.shortUrl("https://www.example.com/a///"));
        assertEquals("example.com:8080", SuggestionRanker.hostOf("https://user@Example.com:8080/path"));
        assertEquals("www.example.com:8080", SuggestionRanker.hostOf("https://user@www.Example.com:8080/path"));
        assertEquals("", SuggestionRanker.hostOf("about:blank"));
        assertEquals(
                SuggestionRanker.key("https://www.example.com/page/"),
                SuggestionRanker.key("http://example.com/page"));
    }

    @Test
    public void suggestionRanker_ordersByMatchQualityAndDeduplicates() {
        final long now = 1_700_000_000_000L;
        final List<HistoryStore.Entry> items = Arrays.asList(
                new HistoryStore.Entry("https://news.example.com/git-guide", "Git Guide", now, 100),
                new HistoryStore.Entry("https://github.com/spoon", "SpoonGecko", now - 10_000L, 1),
                new HistoryStore.Entry("http://www.github.com/spoon/", "SpoonGecko Dup", now, 50),
                new HistoryStore.Entry("https://unrelated.org", "Nothing here", now, 999)
        );
        final List<HistoryStore.Entry> ranked =
                SuggestionRanker.rank(items, SuggestionRanker.parse("git"), 5, now);

        assertEquals(2, ranked.size());
        // Host match beats title/path match even with lower visit count; higher-frecency duplicate wins.
        assertEquals("http://www.github.com/spoon/", ranked.get(0).url);
        assertEquals("https://news.example.com/git-guide", ranked.get(1).url);

        // When frecency ties, HTTPS wins over HTTP during deduplication.
        final List<HistoryStore.Entry> tied = Arrays.asList(
                new HistoryStore.Entry("http://www.github.com/spoon/", "HTTP", now, 10),
                new HistoryStore.Entry("https://github.com/spoon", "HTTPS", now, 10)
        );
        final List<HistoryStore.Entry> tiedRanked =
                SuggestionRanker.rank(tied, SuggestionRanker.parse("git"), 5, now);
        assertEquals(1, tiedRanked.size());
        assertEquals("https://github.com/spoon", tiedRanked.get(0).url);
    }

    @Test
    public void historyRows_groupsByDayAndSiteWithNoSiteLast() {
        final long now = Instant.parse("2026-12-24T12:00:00Z").toEpochMilli();
        final long yesterday = LocalDate.of(2026, 12, 23).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
        final List<HistoryStore.Entry> entries = Arrays.asList(
                new HistoryStore.Entry("about:blank", "Blank", 0L, 1),
                new HistoryStore.Entry("https://b.example.com/1", "B1", yesterday, 1),
                new HistoryStore.Entry("https://a.example.com/1", "A1", now - 60_000L, 1),
                new HistoryStore.Entry("https://a.example.com/2", "A2", now - 120_000L, 1)
        );

        final List<HistoryRows.Row> newest =
                HistoryRows.build(entries, HistoryRows.Mode.NEWEST, now, ZoneOffset.UTC, Locale.US);
        assertEquals("Today", newest.get(0).header);
        assertEquals("https://a.example.com/1", newest.get(1).entry.url);
        assertEquals("Yesterday", newest.get(3).header);
        assertEquals("Earlier", newest.get(5).header);

        final List<HistoryRows.Row> bySite =
                HistoryRows.build(entries, HistoryRows.Mode.SITE, now, ZoneOffset.UTC, Locale.US);
        assertTrue(bySite.get(0).header.startsWith("a.example.com"));
        assertTrue(bySite.get(0).header.endsWith("2"));
        assertTrue(bySite.get(3).header.startsWith("b.example.com"));
        assertTrue(bySite.get(5).header.startsWith("Other"));
    }

    @Test
    public void historyRepository_rejectsNonTrackableSchemes() {
        assertTrue(!HistoryRepository.isTrackableUrl("blob:https://example.com/1234", "Blob"));
        assertTrue(!HistoryRepository.isTrackableUrl("BLOB:https://example.com/1234", "Blob"));
        assertTrue(!HistoryRepository.isTrackableUrl("moz-extension://abc/options.html", "Ext"));
        assertTrue(!HistoryRepository.isTrackableUrl("about:blank", "Blank"));
        assertTrue(!HistoryRepository.isTrackableUrl("file:///sdcard/a.html", "Local"));
        assertTrue(!HistoryRepository.isTrackableUrl("data:text/html,hi", "Data"));
        assertTrue(!HistoryRepository.isTrackableUrl("javascript:void(0)", "JS"));
        assertTrue(!HistoryRepository.isTrackableUrl("intent://scan/#Intent;scheme=zxing;end", "Intent"));
        assertTrue(!HistoryRepository.isTrackableUrl("content://com.example/secret", "Content"));
        assertTrue(!HistoryRepository.isTrackableUrl("tel:+15551234567", "Tel"));
        assertTrue(!HistoryRepository.isTrackableUrl("mailto:test@example.com", "Mail"));
        assertTrue(!HistoryRepository.isTrackableUrl("market://details?id=com.example", "Market"));
        assertTrue(!HistoryRepository.isTrackableUrl("https://example.com/\nbad", "Bad"));
        assertTrue(HistoryRepository.isTrackableUrl("http://example.com/page", "Example"));
        assertTrue(HistoryRepository.isTrackableUrl("https://example.com/page", "Example"));
    }

    @Test
    public void suggestionRanker_keyStripsUserinfoAndDefaultPorts_andClampsFutureTimestamps() {
        assertEquals("example.com/path",
                SuggestionRanker.key("https://example.com@example.com/path"));
        assertEquals(
                SuggestionRanker.key("http://example.com/a"),
                SuggestionRanker.key("http://example.com:80/a"));
        assertEquals(
                SuggestionRanker.key("https://example.com/a"),
                SuggestionRanker.key("https://example.com:443/a"));
        assertEquals("example.com:8080/a",
                SuggestionRanker.key("https://example.com:8080/a"));

        final long now = 1_700_000_000_000L;
        final List<HistoryStore.Entry> ranked = SuggestionRanker.rank(
                Arrays.asList(
                        new HistoryStore.Entry("https://future.example", "Example Future", now + 86_400_000L, 1),
                        new HistoryStore.Entry("https://now.example", "Example Now", now, 1)
                ),
                SuggestionRanker.parse("example"), 5, now);
        assertEquals(2, ranked.size());
        assertEquals("Expected just-visited entry to outrank future timestamp",
                "https://now.example", ranked.get(0).url);
    }

    @Test
    public void listSearchFilter_tokenizeCapsFallbackTokens() {
        final String longText = "one two three four five six seven eight nine ten eleven twelve";
        final List<String> tokens = ListSearchFilter.tokenize(longText);
        assertEquals(ListSearchFilter.MAX_TOKENS, tokens.size());
        assertEquals("one", tokens.get(0));
        assertEquals("five", tokens.get(4));
    }

    @Test
    public void searchSelectionDelegate_toQuerySanitizesAndPreservesSurrogates() {
        assertEquals("hello world", SearchSelectionDelegate.toQuery("  hello\t\r\n\u0007  world  "));
        final StringBuilder longText = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            longText.append("word").append(i).append(' ');
        }
        final String truncated = SearchSelectionDelegate.toQuery(longText.toString());
        assertTrue(truncated.length() <= 400);
        assertFalse(truncated.endsWith(" "));

        // Place a surrogate pair right across the 400-char boundary with no spaces.
        final StringBuilder noSpace = new StringBuilder();
        for (int i = 0; i < 399; i++) noSpace.append('a');
        noSpace.append("\uD83D\uDE00").append("tail");
        final String surr = SearchSelectionDelegate.toQuery(noSpace.toString());
        assertTrue(surr.length() <= 400);
        final char last = surr.charAt(surr.length() - 1);
        assertFalse("Must not leave dangling high surrogate", Character.isHighSurrogate(last));
    }

    @Test
    public void searchSuggestionsClient_blocksSensitiveQueriesAndSanitizesResults() {
        assertFalse(SearchSuggestionsClient.shouldFetchRemote("blob:https://example.com/123"));
        assertFalse(SearchSuggestionsClient.shouldFetchRemote("content://com.example/item"));
        assertFalse(SearchSuggestionsClient.shouldFetchRemote("intent://scan/#Intent;end"));
        assertFalse(SearchSuggestionsClient.shouldFetchRemote("mailto:user@example.com"));
        assertFalse(SearchSuggestionsClient.shouldFetchRemote("printer.local"));
        assertFalse(SearchSuggestionsClient.shouldFetchRemote("nas.lan"));
        assertFalse(SearchSuggestionsClient.shouldFetchRemote("user:pass@host"));
        assertFalse(SearchSuggestionsClient.shouldFetchRemote("alice@example.com"));
        assertTrue(SearchSuggestionsClient.shouldFetchRemote("weather"));
        assertTrue(SearchSuggestionsClient.shouldFetchRemote("cats wikipedia"));

        assertEquals("hello world", SearchSuggestionsClient.sanitizeSuggestion("  hello\r\n\u0001  world\u007f "));
        final StringBuilder overlong = new StringBuilder();
        for (int i = 0; i < SuggestionRanker.MAX_QUERY_CHARS + 50; i++) overlong.append('x');
        assertEquals(SuggestionRanker.MAX_QUERY_CHARS,
                SearchSuggestionsClient.sanitizeSuggestion(overlong.toString()).length());
    }
}
