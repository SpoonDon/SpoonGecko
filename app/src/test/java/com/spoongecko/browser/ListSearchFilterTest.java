package com.spoongecko.browser;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ListSearchFilterTest {

    @Test
    public void tokenize_stripsSchemeWwwAndHandlesEdgeCases() {
        assertTrue(ListSearchFilter.tokenize(null).isEmpty());
        assertTrue(ListSearchFilter.tokenize("   ").isEmpty());

        final List<String> tokens = ListSearchFilter.tokenize("https://www.GitHub.com  spoon  gecko");
        assertEquals(Arrays.asList("github.com", "spoon", "gecko"), tokens);

        // Fallback still filters bare "www." instead of silently returning everything.
        assertEquals(Collections.singletonList("www."), ListSearchFilter.tokenize("www."));
        assertEquals(ListSearchFilter.MAX_TOKENS,
                ListSearchFilter.tokenize("one two three four five six seven").size());
    }

    @Test
    public void matches_requiresAllTokensAcrossTitleOrUrl() {
        final List<String> tokens = ListSearchFilter.tokenize("wiki cats");
        assertTrue(ListSearchFilter.matches(tokens, "Cats - Wikipedia", "https://en.wikipedia.org/wiki/Cat"));
        assertTrue(ListSearchFilter.matches(tokens, "Feline guide", "https://wiki.example.com/cats"));
        assertFalse(ListSearchFilter.matches(tokens, "Dogs - Wikipedia", "https://en.wikipedia.org/wiki/Dog"));
        assertTrue(ListSearchFilter.matches(Collections.emptyList(), null, null));
    }

    @Test
    public void filterBookmarks_filtersByTitleAndUrlCaseInsensitively() {
        final List<BookmarkEntity> items = Arrays.asList(
                new BookmarkEntity("https://github.com/SpoonDon/SpoonGecko", "SpoonGecko Repo", 10L),
                new BookmarkEntity("https://developer.android.com/docs", "Android Docs", 20L),
                new BookmarkEntity("https://www.mozilla.org/en-US/", "Mozilla", 30L)
        );

        assertEquals(3, ListSearchFilter.filterBookmarks(items, "").size());
        final List<BookmarkEntity> gh = ListSearchFilter.filterBookmarks(items, "SPOON repo");
        assertEquals(1, gh.size());
        assertEquals("https://github.com/SpoonDon/SpoonGecko", gh.get(0).url);

        final List<BookmarkEntity> moz = ListSearchFilter.filterBookmarks(items, "mozilla.org");
        assertEquals(1, moz.size());
        assertEquals("Mozilla", moz.get(0).title);

        assertTrue(ListSearchFilter.filterBookmarks(items, "nonexistent").isEmpty());
    }

    @Test
    public void filterHistory_filtersEntriesAndHandlesNulls() {
        final List<HistoryStore.Entry> entries = Arrays.asList(
                new HistoryStore.Entry("https://news.ycombinator.com", "Hacker News", 100L, 5),
                new HistoryStore.Entry("https://en.wikipedia.org/wiki/Gecko", "Gecko", 200L, 2),
                null
        );

        final List<HistoryStore.Entry> res = ListSearchFilter.filterHistory(entries, "ycombinator hacker");
        assertEquals(1, res.size());
        assertEquals("https://news.ycombinator.com", res.get(0).url);

        assertEquals(2, ListSearchFilter.filterHistory(entries, "  ").size());
        assertTrue(ListSearchFilter.filterHistory(null, "abc").isEmpty());
    }
}
