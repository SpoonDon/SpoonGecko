package com.spoongecko.browser;

import androidx.room.Dao;
import androidx.room.Insert;
import androidx.room.Query;
import androidx.room.RawQuery;
import androidx.sqlite.db.SupportSQLiteQuery;

import java.util.List;

/**
 * Room Data Access Object for persistent browser history visits.
 */
@Dao
public interface HistoryDao {

    /**
     * Aggregated per-URL summary computed from recorded visit rows.
     */
    class HistorySummary {
        public String url = "";
        public String title = "";
        public long lastVisited;
        public int visitCount;
    }

    @Insert
    long insert(HistoryEntity entry);

    @Insert
    void insertAll(List<HistoryEntity> entries);

    class HistoryCount {
        public int pages;
        public int visits;
    }

    @Query("SELECT COUNT(*) FROM history_entries")
    int countAll();

    @Query("SELECT COUNT(DISTINCT url) AS pages, COUNT(*) AS visits FROM history_entries")
    HistoryCount countSummaryAll();

    @Query("SELECT COUNT(DISTINCT url) AS pages, COUNT(*) AS visits FROM history_entries WHERE visited_at >= :sinceMs")
    HistoryCount countSummarySince(long sinceMs);

    @Query("SELECT COUNT(*) FROM history_entries WHERE url IN (:urls)")
    int countVisitsByUrls(List<String> urls);

    @Query("SELECT h.url AS url, "
            + "COALESCE((SELECT h2.title FROM history_entries h2 "
            + "WHERE h2.url = h.url ORDER BY h2.visited_at DESC, h2.id DESC LIMIT 1), '') AS title, "
            + "MAX(h.visited_at) AS lastVisited, "
            + "COUNT(*) AS visitCount "
            + "FROM history_entries h "
            + "GROUP BY h.url "
            + "ORDER BY lastVisited DESC "
            + "LIMIT :limit")
    List<HistorySummary> getRecentSummaries(int limit);

    @Query("SELECT h.url AS url, "
            + "COALESCE((SELECT h2.title FROM history_entries h2 "
            + "WHERE h2.url = h.url ORDER BY h2.visited_at DESC, h2.id DESC LIMIT 1), '') AS title, "
            + "MAX(h.visited_at) AS lastVisited, "
            + "COUNT(*) AS visitCount "
            + "FROM history_entries h "
            + "GROUP BY h.url "
            + "ORDER BY lastVisited ASC "
            + "LIMIT :limit")
    List<HistorySummary> getOldestSummaries(int limit);

    @RawQuery
    List<HistorySummary> querySummaries(SupportSQLiteQuery query);

    @Query("DELETE FROM history_entries WHERE url = :url")
    int deleteByUrl(String url);

    @Query("DELETE FROM history_entries WHERE visited_at >= :sinceMs")
    int deleteSince(long sinceMs);

    @Query("DELETE FROM history_entries WHERE url IN (:urls)")
    int deleteByUrls(List<String> urls);

    class CutoffPoint {
        public long id;
        @androidx.room.ColumnInfo(name = "visited_at")
        public long visitedAt;
    }

    @Query("SELECT id, visited_at FROM history_entries "
            + "ORDER BY visited_at DESC, id DESC LIMIT 1 OFFSET :offset")
    CutoffPoint findCutoffAtOffset(int offset);

    @Query("DELETE FROM history_entries "
            + "WHERE visited_at < :cutoffTime OR (visited_at = :cutoffTime AND id <= :cutoffId)")
    int deleteOlderThanOrEqual(long cutoffTime, long cutoffId);

    @Query("DELETE FROM history_entries")
    void deleteAll();
}
