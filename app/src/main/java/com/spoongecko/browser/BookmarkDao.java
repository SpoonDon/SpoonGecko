package com.spoongecko.browser;

import androidx.room.Dao;
import androidx.room.Insert;
import androidx.room.OnConflictStrategy;
import androidx.room.Query;

import java.util.List;

/**
 * Room Data Access Object for persistent bookmarks.
 */
@Dao
public interface BookmarkDao {

    @Query("SELECT * FROM bookmarks ORDER BY created_at DESC, id DESC")
    List<BookmarkEntity> getAllOrdered();

    @Query("SELECT * FROM bookmarks ORDER BY created_at DESC, id DESC LIMIT :limit")
    List<BookmarkEntity> getTopOrdered(int limit);

    @Query("SELECT url FROM bookmarks")
    List<String> getAllUrls();

    @Query("SELECT EXISTS(SELECT 1 FROM bookmarks WHERE url = :url)")
    boolean exists(String url);

    @Query("SELECT COUNT(*) FROM bookmarks")
    int countAll();

    @Query("SELECT COUNT(*) FROM bookmarks WHERE created_at >= :sinceMs")
    int countSince(long sinceMs);

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    long insertOrReplace(BookmarkEntity bookmark);

    @Query("DELETE FROM bookmarks WHERE id = :id")
    int deleteById(long id);

    @Query("DELETE FROM bookmarks WHERE id IN (:ids)")
    int deleteByIds(List<Long> ids);

    @Query("DELETE FROM bookmarks WHERE url = :url")
    int deleteByUrl(String url);

    @Query("DELETE FROM bookmarks WHERE url IN (:urls)")
    int deleteByUrls(List<String> urls);

    @Query("DELETE FROM bookmarks WHERE created_at >= :sinceMs")
    int deleteSince(long sinceMs);

    @Query("SELECT id FROM bookmarks WHERE url = :url LIMIT 1")
    Long findIdByUrl(String url);

    @Query("UPDATE bookmarks SET url = :newUrl, title = :newTitle WHERE id = :id")
    int updateById(long id, String newUrl, String newTitle);

    @Query("UPDATE bookmarks SET title = :newTitle WHERE id = :id")
    int updateTitleById(long id, String newTitle);

    @Query("DELETE FROM bookmarks")
    void deleteAll();
}
