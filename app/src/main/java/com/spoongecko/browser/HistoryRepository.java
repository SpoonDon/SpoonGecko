package com.spoongecko.browser;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.sqlite.db.SimpleSQLiteQuery;

import java.io.File;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Repository mediating access between browser navigation/UI and the Room {@link HistoryDao}.
 * All database writes are serialized on a single background thread and reads execute off the
 * main thread, delivering async results on the main thread.
 */
public final class HistoryRepository {

    private static final String TAG = "SpoonGecko";
    private static final String LEGACY_DB_NAME = "spoongecko_history.db";
    private static final String MIGRATION_PREFS = "spoongecko_history_room_prefs";
    private static final String KEY_MIGRATED_LEGACY = "migrated_legacy_v1";
    private static final int SUGGEST_CANDIDATES = 400;
    static final int MAX_HISTORY_ROWS = 20_000;
    private static final int PRUNE_EVERY_INSERTS = 100;

    private static volatile HistoryRepository instance;

    private final Context appContext;
    private final HistoryDatabase database;
    private final HistoryDao dao;

    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "spoongecko-history");
        t.setDaemon(true);
        return t;
    });

    private final ExecutorService reader = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "spoongecko-history-read");
        t.setDaemon(true);
        return t;
    });

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private int insertsSincePrune = 0;

    private HistoryRepository(Context context) {
        this.appContext = context.getApplicationContext();
        this.database = HistoryDatabase.getInstance(this.appContext);
        this.dao = this.database.historyDao();
        scheduleLegacyMigration();
    }

    public static HistoryRepository get(Context context) {
        if (instance == null) {
            synchronized (HistoryRepository.class) {
                if (instance == null) {
                    instance = new HistoryRepository(context.getApplicationContext());
                }
            }
        }
        return instance;
    }

    private void scheduleLegacyMigration() {
        io.execute(() -> {
            final SharedPreferences prefs =
                    appContext.getSharedPreferences(MIGRATION_PREFS, Context.MODE_PRIVATE);
            if (!prefs.getBoolean(KEY_MIGRATED_LEGACY, false)) {
                try {
                    final File legacyFile = appContext.getDatabasePath(LEGACY_DB_NAME);
                    if (legacyFile != null && legacyFile.exists() && dao.countAll() == 0) {
                        final List<HistoryEntity> imported = readLegacyEntries(legacyFile);
                        if (!imported.isEmpty()) {
                            database.runInTransaction(() -> dao.insertAll(imported));
                        }
                    }
                    prefs.edit().putBoolean(KEY_MIGRATED_LEGACY, true).apply();
                } catch (Exception e) {
                    Log.w(TAG, "legacy history migration failed", e);
                }
            }
            pruneOldEntries();
        });
    }

    private void pruneOldEntries() {
        try {
            final HistoryDao.CutoffPoint cutoff = dao.findCutoffAtOffset(MAX_HISTORY_ROWS);
            if (cutoff != null) {
                dao.deleteOlderThanOrEqual(cutoff.visitedAt, cutoff.id);
            }
            insertsSincePrune = 0;
        } catch (Exception e) {
            Log.w(TAG, "history pruning failed", e);
        }
    }

    private static List<HistoryEntity> readLegacyEntries(File legacyFile) throws Exception {
        final List<HistoryEntity> out = new ArrayList<>();
        SQLiteDatabase legacyDb = null;
        Cursor cursor = null;
        try {
            legacyDb = SQLiteDatabase.openDatabase(
                    legacyFile.getPath(), null, SQLiteDatabase.OPEN_READONLY);
            cursor = legacyDb.rawQuery(
                    "SELECT url, title, last_visited FROM history", null);
            while (cursor.moveToNext()) {
                final String url = cursor.getString(0);
                if (!isTrackableUrl(url, null)) continue;
                final String title = cursor.isNull(1) ? "" : cursor.getString(1);
                final long lastVisited = cursor.isNull(2) ? 0L : cursor.getLong(2);
                out.add(new HistoryEntity(
                        url.trim(),
                        title == null ? "" : title,
                        lastVisited));
            }
        } finally {
            if (cursor != null) {
                try {
                    cursor.close();
                } catch (Exception ignored) {
                }
            }
            if (legacyDb != null) {
                try {
                    legacyDb.close();
                } catch (Exception ignored) {
                }
            }
        }
        return out;
    }

    public static boolean isTrackableUrl(String url, String title) {
        if (url == null) return false;
        final String trimmed = url.trim();
        if (trimmed.isEmpty()) return false;
        for (int i = 0; i < trimmed.length(); i++) {
            final char c = trimmed.charAt(i);
            if (c <= 0x20 || c == 0x7f) return false;
        }
        final String lower = trimmed.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return false;
        }
        final String host = LocalAddress.hostOf(trimmed);
        if (host == null || host.isEmpty()) return false;
        if (ErrorPages.isErrorPageUri(trimmed)) return false;
        return !ErrorPages.isErrorTitle(title);
    }

    public void recordVisit(String url, String title) {
        recordVisit(url, title, System.currentTimeMillis());
    }

    public void recordVisit(final String url, final String title, final long visitedAt) {
        if (!isTrackableUrl(url, title)) return;
        final String cleanUrl = url.trim();
        final String safeTitle = title == null ? "" : title;
        final long timestamp = visitedAt > 0L ? visitedAt : System.currentTimeMillis();
        io.execute(() -> {
            try {
                dao.insert(new HistoryEntity(cleanUrl, safeTitle, timestamp));
                insertsSincePrune++;
                if (insertsSincePrune >= PRUNE_EVERY_INSERTS) {
                    pruneOldEntries();
                }
            } catch (Exception e) {
                Log.w(TAG, "recordVisit failed", e);
            }
        });
    }

    public List<HistoryStore.Entry> suggest(String query, int limit) {
        final SuggestionRanker.Query q = SuggestionRanker.parse(query);
        if (q == null || limit <= 0) return new ArrayList<>();

        final StringBuilder where = new StringBuilder();
        final List<Object> args = new ArrayList<>();
        for (String token : q.tokens) {
            if (where.length() > 0) where.append(" AND ");
            where.append("(h.url LIKE ? ESCAPE '\\' OR h.title LIKE ? ESCAPE '\\')");
            final String like = "%" + SuggestionRanker.escapeLike(token) + "%";
            args.add(like);
            args.add(like);
        }
        args.add(SUGGEST_CANDIDATES);

        final String sql = "SELECT h.url AS url, "
                + "COALESCE((SELECT h2.title FROM history_entries h2 "
                + "WHERE h2.url = h.url ORDER BY h2.visited_at DESC, h2.id DESC LIMIT 1), '') AS title, "
                + "MAX(h.visited_at) AS lastVisited, "
                + "COUNT(*) AS visitCount "
                + "FROM history_entries h "
                + "WHERE " + where + " "
                + "GROUP BY h.url "
                + "ORDER BY visitCount DESC, lastVisited DESC "
                + "LIMIT ?";

        final List<HistoryDao.HistorySummary> summaries =
                dao.querySummaries(new SimpleSQLiteQuery(sql, args.toArray()));
        final List<HistoryStore.Entry> candidates = toEntries(summaries);
        return SuggestionRanker.rank(candidates, q, limit, System.currentTimeMillis());
    }

    public void suggestAsync(final String query, final int limit,
                             final HistoryStore.SuggestCallback callback) {
        if (callback == null) return;
        reader.execute(() -> {
            List<HistoryStore.Entry> results;
            try {
                results = suggest(query, limit);
            } catch (Exception e) {
                Log.w(TAG, "suggest failed", e);
                results = Collections.emptyList();
            }
            final List<HistoryStore.Entry> finalResults = results;
            mainHandler.post(() -> callback.onResult(finalResults));
        });
    }

    public List<HistoryStore.Entry> recent(int limit) {
        if (limit <= 0) return Collections.emptyList();
        return toEntries(dao.getRecentSummaries(limit));
    }

    public List<HistoryStore.Entry> oldest(int limit) {
        if (limit <= 0) return Collections.emptyList();
        return toEntries(dao.getOldestSummaries(limit));
    }

    public List<HistoryStore.Entry> search(String query, int limit, HistoryRows.Mode mode) {
        if (limit <= 0) return Collections.emptyList();
        final List<String> tokens = ListSearchFilter.tokenize(query);
        if (tokens.isEmpty()) {
            return mode == HistoryRows.Mode.OLDEST ? oldest(limit) : recent(limit);
        }
        final StringBuilder where = new StringBuilder();
        final List<Object> args = new ArrayList<>();
        for (String token : tokens) {
            if (where.length() > 0) where.append(" AND ");
            where.append("(h.url LIKE ? ESCAPE '\\' OR h.title LIKE ? ESCAPE '\\')");
            final String like = "%" + SuggestionRanker.escapeLike(token) + "%";
            args.add(like);
            args.add(like);
        }
        args.add(limit);

        final String order = mode == HistoryRows.Mode.OLDEST ? "ASC" : "DESC";
        final String sql = "SELECT h.url AS url, "
                + "COALESCE((SELECT h2.title FROM history_entries h2 "
                + "WHERE h2.url = h.url ORDER BY h2.visited_at DESC, h2.id DESC LIMIT 1), '') AS title, "
                + "MAX(h.visited_at) AS lastVisited, "
                + "COUNT(*) AS visitCount "
                + "FROM history_entries h "
                + "WHERE " + where + " "
                + "GROUP BY h.url "
                + "ORDER BY lastVisited " + order + " "
                + "LIMIT ?";

        return toEntries(dao.querySummaries(new SimpleSQLiteQuery(sql, args.toArray())));
    }

    public void loadRowsAsync(final HistoryRows.Mode mode, final int limit,
                              final Set<String> removedSnapshot, final ZoneId zone,
                              final Locale locale, final Consumer<List<HistoryRows.Row>> callback) {
        loadRowsAsync(mode, null, limit, removedSnapshot, zone, locale, callback);
    }

    public void loadRowsAsync(final HistoryRows.Mode mode, final String query, final int limit,
                              final Set<String> removedSnapshot, final ZoneId zone,
                              final Locale locale, final Consumer<List<HistoryRows.Row>> callback) {
        if (callback == null) return;
        final List<String> tokens = ListSearchFilter.tokenize(query);
        reader.execute(() -> {
            List<HistoryRows.Row> rows;
            try {
                final int removedPad = removedSnapshot == null ? 0 : Math.min(removedSnapshot.size(), 500);
                final int fetchLimit = (limit > 0 && removedPad > 0)
                        ? (limit <= Integer.MAX_VALUE - removedPad ? limit + removedPad : Integer.MAX_VALUE)
                        : limit;
                List<HistoryStore.Entry> source = tokens.isEmpty()
                        ? (mode == HistoryRows.Mode.OLDEST ? oldest(fetchLimit) : recent(fetchLimit))
                        : search(query, fetchLimit, mode);
                if (removedSnapshot != null && !removedSnapshot.isEmpty()) {
                    final List<HistoryStore.Entry> kept = new ArrayList<>(Math.min(source.size(), limit));
                    for (HistoryStore.Entry e : source) {
                        if (e == null || e.url == null || !removedSnapshot.contains(e.url)) {
                            kept.add(e);
                            if (kept.size() >= limit) break;
                        }
                    }
                    source = kept;
                }
                rows = HistoryRows.build(source, mode, System.currentTimeMillis(), zone, locale);
            } catch (Exception e) {
                Log.w(TAG, "history could not be read", e);
                rows = Collections.emptyList();
            }
            final List<HistoryRows.Row> result = rows;
            mainHandler.post(() -> callback.accept(result));
        });
    }

    public void loadRecentAsync(final int limit, final Consumer<List<HistoryStore.Entry>> callback) {
        if (callback == null) return;
        reader.execute(() -> {
            List<HistoryStore.Entry> entries;
            try {
                entries = recent(limit);
            } catch (Exception e) {
                Log.w(TAG, "recent history read failed", e);
                entries = Collections.emptyList();
            }
            final List<HistoryStore.Entry> result = entries;
            mainHandler.post(() -> callback.accept(result));
        });
    }

    public void countSinceAsync(final long sinceMs, final Consumer<HistoryDao.HistoryCount> callback) {
        if (callback == null) return;
        reader.execute(() -> {
            HistoryDao.HistoryCount result;
            try {
                result = sinceMs <= 0L ? dao.countSummaryAll() : dao.countSummarySince(sinceMs);
            } catch (Exception e) {
                Log.w(TAG, "history count failed", e);
                result = null;
            }
            final HistoryDao.HistoryCount out = result != null ? result : new HistoryDao.HistoryCount();
            mainHandler.post(() -> callback.accept(out));
        });
    }

    public void countVisitsForUrlsAsync(final Collection<String> urls, final Consumer<Integer> callback) {
        if (callback == null) return;
        if (urls == null || urls.isEmpty()) {
            mainHandler.post(() -> callback.accept(0));
            return;
        }
        final List<String> snapshot = new ArrayList<>();
        for (String u : urls) {
            if (u != null && !u.isEmpty()) snapshot.add(u);
        }
        if (snapshot.isEmpty()) {
            mainHandler.post(() -> callback.accept(0));
            return;
        }
        reader.execute(() -> {
            int total = 0;
            try {
                final int chunkSize = 400;
                for (int i = 0; i < snapshot.size(); i += chunkSize) {
                    total += dao.countVisitsByUrls(
                            snapshot.subList(i, Math.min(i + chunkSize, snapshot.size())));
                }
            } catch (Exception e) {
                Log.w(TAG, "history count by urls failed", e);
            }
            final int out = total;
            mainHandler.post(() -> callback.accept(out));
        });
    }

    public void remove(final String url) {
        if (url == null) return;
        io.execute(() -> {
            try {
                dao.deleteByUrl(url);
            } catch (Exception e) {
                Log.w(TAG, "remove failed", e);
            }
        });
    }

    public void removeBatch(final Collection<String> urls, final Runnable onDone) {
        if (urls == null || urls.isEmpty()) {
            if (onDone != null) mainHandler.post(onDone);
            return;
        }
        final List<String> snapshot = new ArrayList<>();
        for (String u : urls) {
            if (u != null && !u.isEmpty()) snapshot.add(u);
        }
        if (snapshot.isEmpty()) {
            if (onDone != null) mainHandler.post(onDone);
            return;
        }
        io.execute(() -> {
            try {
                database.runInTransaction(() -> {
                    final int chunkSize = 400;
                    for (int i = 0; i < snapshot.size(); i += chunkSize) {
                        dao.deleteByUrls(snapshot.subList(i, Math.min(i + chunkSize, snapshot.size())));
                    }
                });
            } catch (Exception e) {
                Log.w(TAG, "removeBatch failed", e);
            }
            if (onDone != null) {
                mainHandler.post(onDone);
            }
        });
    }

    public void clear() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            clearAsync();
            return;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        io.execute(() -> {
            try {
                dao.deleteAll();
                insertsSincePrune = 0;
            } catch (Exception e) {
                Log.w(TAG, "clear failed", e);
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(10L, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public void clearAsync() {
        clearSince(0L, null);
    }

    public void clearSince(final long sinceMs, final Runnable onDone) {
        io.execute(() -> {
            try {
                if (sinceMs <= 0L) {
                    dao.deleteAll();
                    insertsSincePrune = 0;
                } else {
                    dao.deleteSince(sinceMs);
                }
            } catch (Exception e) {
                Log.w(TAG, "clearSince failed", e);
            }
            if (onDone != null) {
                mainHandler.post(onDone);
            }
        });
    }

    /**
     * Waits briefly for already-queued history writes to finish without shutting down the
     * process-wide singleton executors.
     */
    public void flush(long timeoutMs) {
        final CountDownLatch latch = new CountDownLatch(1);
        io.execute(latch::countDown);
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static List<HistoryStore.Entry> toEntries(List<HistoryDao.HistorySummary> summaries) {
        if (summaries == null || summaries.isEmpty()) return new ArrayList<>();
        final List<HistoryStore.Entry> out = new ArrayList<>(summaries.size());
        for (HistoryDao.HistorySummary s : summaries) {
            if (s == null || s.url == null) continue;
            out.add(new HistoryStore.Entry(
                    s.url,
                    s.title == null ? "" : s.title,
                    s.lastVisited,
                    s.visitCount));
        }
        return out;
    }
}
