package com.spoongecko.browser;

import androidx.annotation.NonNull;
import androidx.room.ColumnInfo;
import androidx.room.Dao;
import androidx.room.Insert;
import androidx.room.OnConflictStrategy;
import androidx.room.Query;

import java.util.List;

/**
 * Room Data Access Object for the encrypted local password vault.
 */
@Dao
public interface LoginDao {

    /** Metadata-only projection used to display saved accounts without reading ciphertext. */
    class LoginSummary {
        @ColumnInfo(name = "id")
        public long id;

        @NonNull
        @ColumnInfo(name = "guid")
        public String guid = "";

        @NonNull
        @ColumnInfo(name = "origin")
        public String origin = "";

        @NonNull
        @ColumnInfo(name = "form_action_origin")
        public String formActionOrigin = "";

        @NonNull
        @ColumnInfo(name = "http_realm")
        public String httpRealm = "";

        @NonNull
        @ColumnInfo(name = "username")
        public String username = "";

        @ColumnInfo(name = "updated_at")
        public long updatedAt;

        @ColumnInfo(name = "last_used_at")
        public long lastUsedAt;

        @ColumnInfo(name = "times_used")
        public int timesUsed;
    }

    @Query("SELECT id, guid, origin, form_action_origin, http_realm, username, updated_at, last_used_at, times_used "
            + "FROM logins ORDER BY origin ASC, username ASC")
    List<LoginSummary> getAllSummaries();

    @Query("SELECT * FROM logins WHERE origin = :origin ORDER BY last_used_at DESC, updated_at DESC")
    List<LoginEntity> findByOrigin(String origin);

    @Query("SELECT * FROM logins ORDER BY last_used_at DESC, updated_at DESC")
    List<LoginEntity> getAll();

    @Query("SELECT * FROM logins WHERE id = :id LIMIT 1")
    LoginEntity findById(long id);

    @Query("SELECT * FROM logins WHERE guid = :guid LIMIT 1")
    LoginEntity findByGuid(String guid);

    @Query("SELECT * FROM logins WHERE origin = :origin AND http_realm = :httpRealm AND username = :username LIMIT 1")
    LoginEntity findExact(String origin, String httpRealm, String username);

    @Query("SELECT COUNT(*) FROM logins WHERE origin = :origin")
    int countByOrigin(String origin);

    @Query("SELECT COUNT(*) FROM logins")
    int countAll();

    @Insert(onConflict = OnConflictStrategy.ABORT)
    long insert(LoginEntity entity);

    @Query("UPDATE logins SET form_action_origin = :formActionOrigin, password_ciphertext = :ciphertext, "
            + "updated_at = :updatedAt WHERE id = :id")
    int updateCiphertext(long id, String formActionOrigin, byte[] ciphertext, long updatedAt);

    @Query("UPDATE logins SET origin = :origin, form_action_origin = :formActionOrigin, "
            + "http_realm = :httpRealm, username = :username, password_ciphertext = :ciphertext, "
            + "updated_at = :updatedAt WHERE id = :id")
    int updateEntry(long id, String origin, String formActionOrigin, String httpRealm,
                    String username, byte[] ciphertext, long updatedAt);

    @Query("UPDATE logins SET last_used_at = :usedAt, times_used = times_used + 1 WHERE guid = :guid")
    int recordUsageByGuid(String guid, long usedAt);

    @Query("DELETE FROM logins WHERE id = :id")
    int deleteById(long id);

    @Query("DELETE FROM logins WHERE guid = :guid")
    int deleteByGuid(String guid);

    @Query("DELETE FROM logins")
    void deleteAll();

    // Never-save exceptions
    @Query("SELECT * FROM login_exceptions ORDER BY origin ASC")
    List<LoginExceptionEntity> getAllExceptions();

    @Query("SELECT EXISTS(SELECT 1 FROM login_exceptions WHERE origin = :origin)")
    boolean isExceptionOrigin(String origin);

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    long insertException(LoginExceptionEntity entity);

    @Query("DELETE FROM login_exceptions WHERE origin = :origin")
    int deleteExceptionByOrigin(String origin);

    @Query("DELETE FROM login_exceptions")
    void deleteAllExceptions();
}
