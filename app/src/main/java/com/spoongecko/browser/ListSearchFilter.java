package com.spoongecko.browser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Pure-Java multi-token search matcher for History and Bookmarks lists.
 * Every whitespace-separated token must appear (case-insensitively) in the item's
 * title or URL (including scheme/www-stripped short URL).
 */
final class ListSearchFilter {

    static final int MAX_TOKENS = SuggestionRanker.MAX_TOKENS;

    private ListSearchFilter() { }

    static List<String> tokenize(String rawQuery) {
        final SuggestionRanker.Query q = SuggestionRanker.parse(rawQuery);
        if (q != null) {
            return q.tokens;
        }
        if (rawQuery == null) {
            return Collections.emptyList();
        }
        // Fallback when SuggestionRanker returns null (e.g. very long pasted string or bare "www.")
        // so typing/pasting never unexpectedly stops filtering.
        final String trimmed = rawQuery.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty()) {
            return Collections.emptyList();
        }
        final List<String> tokens = new ArrayList<>();
        for (String part : trimmed.split("\\s+", MAX_TOKENS + 1)) {
            if (!part.isEmpty()) {
                tokens.add(part);
                if (tokens.size() == MAX_TOKENS) break;
            }
        }
        return tokens;
    }

    static boolean matches(List<String> tokens, String title, String url) {
        if (tokens == null || tokens.isEmpty()) return true;
        final String safeTitle = title == null ? "" : title.toLowerCase(Locale.ROOT);
        final String safeUrl = url == null ? "" : url.toLowerCase(Locale.ROOT);
        final String shortUrl = SuggestionRanker.shortUrl(url).toLowerCase(Locale.ROOT);
        for (String token : tokens) {
            if (token == null || token.isEmpty()) continue;
            if (!safeTitle.contains(token)
                    && !safeUrl.contains(token)
                    && !shortUrl.contains(token)) {
                return false;
            }
        }
        return true;
    }

    static List<BookmarkEntity> filterBookmarks(List<BookmarkEntity> items, String query) {
        if (items == null || items.isEmpty()) return new ArrayList<>();
        final List<String> tokens = tokenize(query);
        final List<BookmarkEntity> out = new ArrayList<>(items.size());
        for (BookmarkEntity item : items) {
            if (item == null) continue;
            if (tokens.isEmpty() || matches(tokens, item.title, item.url)) {
                out.add(item);
            }
        }
        return out;
    }

    static List<HistoryStore.Entry> filterHistory(List<HistoryStore.Entry> entries, String query) {
        if (entries == null || entries.isEmpty()) return new ArrayList<>();
        final List<String> tokens = tokenize(query);
        final List<HistoryStore.Entry> out = new ArrayList<>(entries.size());
        for (HistoryStore.Entry entry : entries) {
            if (entry == null) continue;
            if (tokens.isEmpty() || matches(tokens, entry.title, entry.url)) {
                out.add(entry);
            }
        }
        return out;
    }
}
