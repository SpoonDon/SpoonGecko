package com.spoongecko.browser;

import androidx.annotation.NonNull;
import androidx.room.ColumnInfo;
import androidx.room.Entity;
import androidx.room.Ignore;
import androidx.room.Index;
import androidx.room.PrimaryKey;

/**
 * Room entity storing origins where the user chose "Never save passwords".
 */
@Entity(
        tableName = "login_exceptions",
        indices = {@Index(value = "origin", unique = true)}
)
public class LoginExceptionEntity {

    @PrimaryKey(autoGenerate = true)
    public long id;

    @NonNull
    @ColumnInfo(name = "origin")
    public String origin = "";

    @ColumnInfo(name = "created_at")
    public long createdAt;

    public LoginExceptionEntity() {}

    @Ignore
    public LoginExceptionEntity(@NonNull String origin, long createdAt) {
        this.origin = origin;
        this.createdAt = createdAt;
    }
}
