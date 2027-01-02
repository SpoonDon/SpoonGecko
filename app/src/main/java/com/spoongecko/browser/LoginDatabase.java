package com.spoongecko.browser;

import android.content.Context;

import androidx.room.Database;
import androidx.room.Room;
import androidx.room.RoomDatabase;

/**
 * Process-wide Room database storing encrypted login records and never-save exceptions.
 */
@Database(entities = {LoginEntity.class, LoginExceptionEntity.class}, version = 1, exportSchema = false)
public abstract class LoginDatabase extends RoomDatabase {

    static final String DB_NAME = "spoongecko_logins.db";
    private static volatile LoginDatabase instance;

    public abstract LoginDao loginDao();

    public static LoginDatabase getInstance(Context context) {
        if (instance == null) {
            synchronized (LoginDatabase.class) {
                if (instance == null) {
                    instance = Room.databaseBuilder(
                            context.getApplicationContext(),
                            LoginDatabase.class,
                            DB_NAME
                    ).build();
                }
            }
        }
        return instance;
    }
}
