package com.spoongecko.browser;

import androidx.annotation.NonNull;
import androidx.room.ColumnInfo;
import androidx.room.Entity;
import androidx.room.Ignore;
import androidx.room.Index;
import androidx.room.PrimaryKey;

/**
 * Room entity for a locally stored login entry.
 *
 * Usernames remain visible per configuration; passwords are stored exclusively as
 * AES-256-GCM ciphertext envelopes authenticated against origin, http_realm, and username.
 */
@Entity(
        tableName = "logins",
        indices = {
                @Index(value = {"origin", "http_realm", "username"}, unique = true),
                @Index(value = "origin"),
                @Index(value = "guid", unique = true)
        }
)
public class LoginEntity {

    @PrimaryKey(autoGenerate = true)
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

    @NonNull
    @ColumnInfo(name = "password_ciphertext", typeAffinity = ColumnInfo.BLOB)
    public byte[] passwordCiphertext = new byte[0];

    @ColumnInfo(name = "created_at")
    public long createdAt;

    @ColumnInfo(name = "updated_at")
    public long updatedAt;

    @ColumnInfo(name = "last_used_at")
    public long lastUsedAt;

    @ColumnInfo(name = "times_used")
    public int timesUsed;

    public LoginEntity() {}

    @Ignore
    public LoginEntity(
            @NonNull String guid,
            @NonNull String origin,
            @NonNull String formActionOrigin,
            @NonNull String httpRealm,
            @NonNull String username,
            @NonNull byte[] passwordCiphertext,
            long createdAt,
            long updatedAt,
            long lastUsedAt,
            int timesUsed) {
        this.guid = guid;
        this.origin = origin;
        this.formActionOrigin = formActionOrigin;
        this.httpRealm = httpRealm;
        this.username = username;
        this.passwordCiphertext = passwordCiphertext;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
        this.lastUsedAt = lastUsedAt;
        this.timesUsed = timesUsed;
    }
}
