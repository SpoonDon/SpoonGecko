package com.spoongecko.browser;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Repository mediating access between UI dialogs/menus and the Room {@link BookmarkDao}.
 * All database operations run on a single serialized background thread and deliver results on
 * the main thread.
 */
public final class BookmarkRepository {

    private static final String TAG = "SpoonGecko";
    private static volatile BookmarkRepository instance;

    private final BookmarkDatabase database;
    private final BookmarkDao dao;
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "spoongecko-bookmarks");
        t.setDaemon(true);
        return t;
    });
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Set<String> cachedUrls = ConcurrentHashMap.newKeySet();

    private BookmarkRepository(Context context) {
        this.database = BookmarkDatabase.getInstance(context);
        this.dao = this.database.bookmarkDao();
        warmCache();
    }

    public static BookmarkRepository get(Context context) {
        if (instance == null) {
            synchronized (BookmarkRepository.class) {
                if (instance == null) {
                    instance = new BookmarkRepository(context.getApplicationContext());
                }
            }
        }
        return instance;
    }

    private void warmCache() {
        io.execute(() -> {
            try {
                final List<String> urls = dao.getAllUrls();
                cachedUrls.clear();
                if (urls != null) {
                    cachedUrls.addAll(urls);
                }
            } catch (Exception e) {
                Log.w(TAG, "bookmark cache warm-up failed", e);
            }
        });
    }

    private static final int MAX_BOOKMARK_URL_LENGTH = 8192;

    public static boolean isBookmarkable(String url, String title) {
        if (url == null) return false;
        final String trimmed = url.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_BOOKMARK_URL_LENGTH) return false;
        if (hasControlOrWhitespace(trimmed) || hasUserInfoInAuthority(trimmed)) return false;
        if ("about:blank".equalsIgnoreCase(trimmed)) return false;
        if (ErrorPages.isErrorPageUri(trimmed)) return false;
        if (ErrorPages.isErrorTitle(title)) return false;
        final Uri parsed = Uri.parse(trimmed);
        final String scheme = parsed.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            return false;
        }
        final String host = parsed.getHost();
        return host != null && !host.trim().isEmpty();
    }

    private static boolean hasControlOrWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            final char c = s.charAt(i);
            if (c <= 0x20 || c == 0x7f) return true;
        }
        return false;
    }

    private static boolean hasUserInfoInAuthority(String url) {
        final int schemeIdx = url.indexOf("://");
        if (schemeIdx < 0) return false;
        final int start = schemeIdx + 3;
        int end = url.length();
        for (int i = start; i < url.length(); i++) {
            final char c = url.charAt(i);
            if (c == '/' || c == '\\' || c == '?' || c == '#') {
                end = i;
                break;
            }
        }
        return url.substring(start, end).indexOf('@') >= 0;
    }

    /**
     * Normalizes user-typed shortcut URLs by trimming whitespace and prepending {@code https://}
     * when no scheme is supplied. Leaves explicit non-http(s) schemes untouched so validation
     * rejects unsafe inputs like {@code javascript:} or {@code file:}.
     */
    public static String normalizeInputUrl(String raw) {
        if (raw == null) return "";
        final String trimmed = raw.trim();
        if (trimmed.isEmpty()) return "";
        if (trimmed.contains("://")) return trimmed;
        final int colon = trimmed.indexOf(':');
        if (colon > 0) {
            int end = trimmed.length();
            for (int i = colon + 1; i < trimmed.length(); i++) {
                final char ch = trimmed.charAt(i);
                if (ch == '/' || ch == '?' || ch == '#') {
                    end = i;
                    break;
                }
            }
            if (end <= colon + 1) return trimmed;
            for (int i = colon + 1; i < end; i++) {
                if (!Character.isDigit(trimmed.charAt(i))) {
                    return trimmed;
                }
            }
        }
        return "https://" + trimmed;
    }

    public enum UpdateResult {
        UPDATED,
        DUPLICATE_URL,
        INVALID,
        FAILED
    }

    public boolean isCachedBookmarked(String url) {
        if (url == null) return false;
        return cachedUrls.contains(url.trim());
    }

    public void loadAll(final Consumer<List<BookmarkEntity>> callback) {
        io.execute(() -> {
            List<BookmarkEntity> items;
            try {
                items = dao.getAllOrdered();
                final Set<String> fresh = new HashSet<>(items.size());
                for (BookmarkEntity item : items) {
                    fresh.add(item.url);
                }
                cachedUrls.clear();
                cachedUrls.addAll(fresh);
            } catch (Exception e) {
                Log.w(TAG, "bookmarks load failed", e);
                items = Collections.emptyList();
            }
            final List<BookmarkEntity> result = items;
            if (callback != null) {
                mainHandler.post(() -> callback.accept(result));
            }
        });
    }

    /** Loads only the newest {@code limit} bookmarks without modifying {@link #cachedUrls}. */
    public void loadTop(final int limit, final Consumer<List<BookmarkEntity>> callback) {
        if (limit <= 0) {
            if (callback != null) mainHandler.post(() -> callback.accept(Collections.emptyList()));
            return;
        }
        io.execute(() -> {
            List<BookmarkEntity> items;
            try {
                final List<BookmarkEntity> loaded = dao.getTopOrdered(limit);
                items = loaded != null ? loaded : Collections.emptyList();
            } catch (Exception e) {
                Log.w(TAG, "top bookmarks load failed", e);
                items = Collections.emptyList();
            }
            final List<BookmarkEntity> result = items;
            if (callback != null) {
                mainHandler.post(() -> callback.accept(result));
            }
        });
    }

    public void countSinceAsync(final long sinceMs, final Consumer<Integer> callback) {
        if (callback == null) return;
        io.execute(() -> {
            int count = 0;
            try {
                count = sinceMs <= 0L ? dao.countAll() : dao.countSince(sinceMs);
            } catch (Exception e) {
                Log.w(TAG, "bookmarks count failed", e);
            }
            final int out = count;
            mainHandler.post(() -> callback.accept(out));
        });
    }

    public void saveBookmark(final String rawUrl, final String rawTitle,
                             final Consumer<Boolean> callback) {
        if (!isBookmarkable(rawUrl, rawTitle)) {
            if (callback != null) mainHandler.post(() -> callback.accept(false));
            return;
        }
        final String url = rawUrl.trim();
        final String title = normalizeTitle(rawTitle, url);
        io.execute(() -> {
            boolean ok = false;
            try {
                dao.insertOrReplace(new BookmarkEntity(url, title, System.currentTimeMillis()));
                cachedUrls.add(url);
                ok = true;
            } catch (Exception e) {
                Log.w(TAG, "saveBookmark failed", e);
            }
            final boolean saved = ok;
            if (callback != null) {
                mainHandler.post(() -> callback.accept(saved));
            }
        });
    }

    /**
     * Atomically adds a new bookmark on the serialized DB thread only if its normalized URL
     * is not already saved, preventing cache-warmup races or accidental overwrites.
     */
    public void addBookmarkIfAbsent(final String rawUrl, final String rawTitle,
                                    final Consumer<UpdateResult> callback) {
        final String normalizedUrl = normalizeInputUrl(rawUrl);
        if (!isBookmarkable(normalizedUrl, rawTitle)) {
            if (callback != null) mainHandler.post(() -> callback.accept(UpdateResult.INVALID));
            return;
        }
        final String title = normalizeTitle(rawTitle, normalizedUrl);
        io.execute(() -> {
            UpdateResult result = UpdateResult.FAILED;
            try {
                if (dao.exists(normalizedUrl)) {
                    cachedUrls.add(normalizedUrl);
                    result = UpdateResult.DUPLICATE_URL;
                } else {
                    dao.insertOrReplace(new BookmarkEntity(normalizedUrl, title, System.currentTimeMillis()));
                    cachedUrls.add(normalizedUrl);
                    result = UpdateResult.UPDATED;
                }
            } catch (Exception e) {
                Log.w(TAG, "addBookmarkIfAbsent failed", e);
                result = UpdateResult.FAILED;
            }
            final UpdateResult finalResult = result;
            if (callback != null) {
                mainHandler.post(() -> callback.accept(finalResult));
            }
        });
    }

    public static final class BookmarkCandidate {
        public final String url;
        public final String title;

        public BookmarkCandidate(String url, String title) {
            this.url = url;
            this.title = title;
        }
    }

    public void saveBookmarks(final List<BookmarkCandidate> candidates,
                              final Consumer<Integer> callback) {
        if (candidates == null || candidates.isEmpty()) {
            if (callback != null) mainHandler.post(() -> callback.accept(0));
            return;
        }
        final List<BookmarkCandidate> snapshot = new ArrayList<>(candidates);
        io.execute(() -> {
            int savedCount = 0;
            try {
                final long baseNow = System.currentTimeMillis();
                final List<BookmarkEntity> valid = new ArrayList<>();
                final Set<String> seen = new HashSet<>();
                for (BookmarkCandidate c : snapshot) {
                    if (c == null || !isBookmarkable(c.url, c.title)) continue;
                    final String url = c.url.trim();
                    if (!seen.add(url)) continue;
                    final String title = normalizeTitle(c.title, url);
                    valid.add(new BookmarkEntity(url, title, baseNow));
                }
                if (!valid.isEmpty()) {
                    database.runInTransaction(() -> {
                        for (BookmarkEntity entity : valid) {
                            dao.insertOrReplace(entity);
                        }
                    });
                    for (BookmarkEntity entity : valid) {
                        cachedUrls.add(entity.url);
                    }
                    savedCount = valid.size();
                }
            } catch (Exception e) {
                Log.w(TAG, "saveBookmarks batch failed", e);
            }
            final int totalSaved = savedCount;
            if (callback != null) {
                mainHandler.post(() -> callback.accept(totalSaved));
            }
        });
    }

    /**
     * Toggles the bookmark state for {@code rawUrl}. Delivers {@code true} if saved,
     * {@code false} if removed, or {@code null} if the URL cannot be bookmarked or failed.
     */
    public void toggleBookmark(final String rawUrl, final String rawTitle,
                               final Consumer<Boolean> callback) {
        if (!isBookmarkable(rawUrl, rawTitle)) {
            if (callback != null) mainHandler.post(() -> callback.accept(null));
            return;
        }
        final String url = rawUrl.trim();
        final String title = normalizeTitle(rawTitle, url);
        io.execute(() -> {
            Boolean resultState = null;
            try {
                if (dao.exists(url)) {
                    dao.deleteByUrl(url);
                    cachedUrls.remove(url);
                    resultState = Boolean.FALSE;
                } else {
                    dao.insertOrReplace(new BookmarkEntity(url, title, System.currentTimeMillis()));
                    cachedUrls.add(url);
                    resultState = Boolean.TRUE;
                }
            } catch (Exception e) {
                Log.w(TAG, "toggleBookmark failed", e);
            }
            final Boolean finalState = resultState;
            if (callback != null) {
                mainHandler.post(() -> callback.accept(finalState));
            }
        });
    }

    public void deleteBookmark(final BookmarkEntity bookmark, final Runnable onDone) {
        if (bookmark == null) {
            if (onDone != null) mainHandler.post(onDone);
            return;
        }
        io.execute(() -> {
            try {
                if (bookmark.id > 0) {
                    dao.deleteById(bookmark.id);
                } else {
                    dao.deleteByUrl(bookmark.url);
                }
                cachedUrls.remove(bookmark.url);
            } catch (Exception e) {
                Log.w(TAG, "deleteBookmark failed", e);
            }
            if (onDone != null) {
                mainHandler.post(onDone);
            }
        });
    }

    /**
     * Updates an existing bookmark's title and/or URL in place, preserving its original
     * {@code id} and {@code created_at} position and rejecting collisions with other bookmarks.
     */
    public void updateBookmark(final BookmarkEntity bookmark,
                               final String rawTitle,
                               final String rawUrl,
                               final Consumer<UpdateResult> callback) {
        final String normalizedUrl = normalizeInputUrl(rawUrl);
        if (bookmark == null || !isBookmarkable(normalizedUrl, rawTitle)) {
            if (callback != null) mainHandler.post(() -> callback.accept(UpdateResult.INVALID));
            return;
        }
        final String title = normalizeTitle(rawTitle, normalizedUrl);
        io.execute(() -> {
            UpdateResult result = UpdateResult.FAILED;
            try {
                final Long existingId = dao.findIdByUrl(normalizedUrl);
                if (existingId != null && (bookmark.id <= 0 || existingId != bookmark.id)) {
                    result = UpdateResult.DUPLICATE_URL;
                } else {
                    final int updated = bookmark.id > 0
                            ? dao.updateById(bookmark.id, normalizedUrl, title)
                            : 0;
                    if (updated > 0) {
                        if (bookmark.url != null && !bookmark.url.equals(normalizedUrl)) {
                            cachedUrls.remove(bookmark.url);
                        }
                        cachedUrls.add(normalizedUrl);
                        result = UpdateResult.UPDATED;
                    } else if (bookmark.id <= 0) {
                        dao.insertOrReplace(new BookmarkEntity(normalizedUrl, title, System.currentTimeMillis()));
                        cachedUrls.add(normalizedUrl);
                        result = UpdateResult.UPDATED;
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "updateBookmark failed", e);
                result = UpdateResult.FAILED;
            }
            final UpdateResult finalResult = result;
            if (callback != null) {
                mainHandler.post(() -> callback.accept(finalResult));
            }
        });
    }

    public void deleteBookmarks(final Collection<BookmarkEntity> targets, final Runnable onDone) {
        if (targets == null || targets.isEmpty()) {
            if (onDone != null) mainHandler.post(onDone);
            return;
        }
        final List<BookmarkEntity> snapshot = new ArrayList<>(targets);
        io.execute(() -> {
            try {
                final List<Long> ids = new ArrayList<>();
                final List<String> fallbackUrls = new ArrayList<>();
                for (BookmarkEntity b : snapshot) {
                    if (b == null) continue;
                    if (b.id > 0) ids.add(b.id);
                    else if (b.url != null && !b.url.isEmpty()) fallbackUrls.add(b.url);
                }
                database.runInTransaction(() -> {
                    final int chunkSize = 400;
                    for (int i = 0; i < ids.size(); i += chunkSize) {
                        dao.deleteByIds(ids.subList(i, Math.min(i + chunkSize, ids.size())));
                    }
                    for (int i = 0; i < fallbackUrls.size(); i += chunkSize) {
                        dao.deleteByUrls(fallbackUrls.subList(i, Math.min(i + chunkSize, fallbackUrls.size())));
                    }
                });
                final List<String> urls = dao.getAllUrls();
                cachedUrls.clear();
                if (urls != null) cachedUrls.addAll(urls);
            } catch (Exception e) {
                Log.w(TAG, "deleteBookmarks failed", e);
            }
            if (onDone != null) {
                mainHandler.post(onDone);
            }
        });
    }

    public void clearSince(final long sinceMs, final Runnable onDone) {
        if (sinceMs <= 0L) {
            clearAll(onDone);
            return;
        }
        io.execute(() -> {
            try {
                dao.deleteSince(sinceMs);
                final List<String> urls = dao.getAllUrls();
                cachedUrls.clear();
                if (urls != null) cachedUrls.addAll(urls);
            } catch (Exception e) {
                Log.w(TAG, "clearSince bookmarks failed", e);
            }
            if (onDone != null) {
                mainHandler.post(onDone);
            }
        });
    }

    public void clearAll(final Runnable onDone) {
        io.execute(() -> {
            try {
                dao.deleteAll();
                cachedUrls.clear();
            } catch (Exception e) {
                Log.w(TAG, "clearAll bookmarks failed", e);
            }
            if (onDone != null) {
                mainHandler.post(onDone);
            }
        });
    }

    public static final class ImportSummary {
        public final int added;
        public final int updated;
        public final int skipped;

        ImportSummary(int added, int updated, int skipped) {
            this.added = added;
            this.updated = updated;
            this.skipped = skipped;
        }
    }

    public void importBookmarks(final List<BookmarkEntity> entries,
                                final Consumer<ImportSummary> callback) {
        if (entries == null || entries.isEmpty()) {
            if (callback != null) mainHandler.post(() -> callback.accept(new ImportSummary(0, 0, 0)));
            return;
        }
        final List<BookmarkEntity> snapshot = new ArrayList<>(entries);
        io.execute(() -> {
            final int[] counts = new int[3];
            final Set<String> pendingCacheAdds = new HashSet<>();
            try {
                database.runInTransaction(() -> {
                    final List<BookmarkEntity> existingList = dao.getAllOrdered();
                    final Map<String, BookmarkEntity> existingByUrl = new HashMap<>();
                    if (existingList != null) {
                        for (BookmarkEntity existing : existingList) {
                            if (existing != null && existing.url != null) {
                                existingByUrl.put(existing.url.trim(), existing);
                            }
                        }
                    }
                    final Set<String> seenInImport = new HashSet<>();
                    final long now = System.currentTimeMillis();
                    for (BookmarkEntity raw : snapshot) {
                        if (raw == null || !isBookmarkable(raw.url, raw.title)) {
                            counts[2]++;
                            continue;
                        }
                        final String url = raw.url.trim();
                        if (!seenInImport.add(url)) {
                            continue;
                        }
                        final String title = normalizeTitle(raw.title, url);
                        final long createdAt = raw.createdAt > 0L ? raw.createdAt : now;
                        final BookmarkEntity existing = existingByUrl.get(url);
                        if (existing == null) {
                            final BookmarkEntity created = new BookmarkEntity(url, title, createdAt);
                            created.id = dao.insertOrReplace(created);
                            existingByUrl.put(url, created);
                            pendingCacheAdds.add(url);
                            counts[0]++;
                        } else if (!title.equals(existing.title)
                                && !title.equals(SuggestionRanker.shortUrl(url))) {
                            if (existing.id > 0) {
                                dao.updateTitleById(existing.id, title);
                                final BookmarkEntity updatedEntity = new BookmarkEntity(url, title, existing.createdAt);
                                updatedEntity.id = existing.id;
                                existingByUrl.put(url, updatedEntity);
                            } else {
                                final long keepCreated = existing.createdAt > 0L ? existing.createdAt : createdAt;
                                final BookmarkEntity replacement = new BookmarkEntity(url, title, keepCreated);
                                replacement.id = dao.insertOrReplace(replacement);
                                existingByUrl.put(url, replacement);
                            }
                            pendingCacheAdds.add(url);
                            counts[1]++;
                        } else {
                            counts[2]++;
                        }
                    }
                });
                cachedUrls.addAll(pendingCacheAdds);
            } catch (Exception e) {
                Log.w(TAG, "importBookmarks failed", e);
                counts[0] = 0;
                counts[1] = 0;
            }
            final ImportSummary summary = new ImportSummary(counts[0], counts[1], counts[2]);
            if (callback != null) {
                mainHandler.post(() -> callback.accept(summary));
            }
        });
    }

    private static String normalizeTitle(String rawTitle, String fallbackUrl) {
        if (rawTitle == null) return SuggestionRanker.shortUrl(fallbackUrl);
        final String trimmed = rawTitle.trim();
        return trimmed.isEmpty() ? SuggestionRanker.shortUrl(fallbackUrl) : trimmed;
    }
}
