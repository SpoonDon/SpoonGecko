# ------------------------------------------------------------
# Safe shrink-only mode for no-PC GeckoView releases
# ------------------------------------------------------------
# If minifyEnabled is turned on in the future, skip obfuscation and
# aggressive bytecode optimization so JNI, reflection, and crash stack
# traces stay intact across nightly GeckoView bumps.
-dontobfuscate
-dontoptimize

-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,Exceptions,SourceFile,LineNumberTable

# ------------------------------------------------------------
# SpoonGecko + GeckoView
# ------------------------------------------------------------
# GeckoView ships its own consumer rules (JNI surface, annotations),
# but these duplicate the critical parts so nightly bumps stay safe.
-keep class org.mozilla.geckoview.** { *; }
-keepclassmembers class org.mozilla.geckoview.** { *; }
-keep interface org.mozilla.geckoview.** { *; }
-dontwarn org.mozilla.geckoview.**

# org.mozilla.gecko.* classes, interfaces, and members are reached
# from native code (libxul.so) by name.
-keep class org.mozilla.gecko.** { *; }
-keepclassmembers class org.mozilla.gecko.** { *; }
-keep interface org.mozilla.gecko.** { *; }
-dontwarn org.mozilla.gecko.**

# Keep any class and member name that declares a native method (JNI).
-keepclasseswithmembernames class * {
    native <methods>;
}

# ------------------------------------------------------------
# WorkManager instantiates Worker subclasses reflectively by class name.
# ------------------------------------------------------------
-keep class * extends androidx.work.ListenableWorker {
    public <init>(...);
}
-keep class com.spoongecko.browser.ExtensionUpdateWorker { *; }
-keep class com.spoongecko.browser.AppUpdateWorker { *; }
-dontwarn androidx.work.**

# ------------------------------------------------------------
# Room databases, generated *_Impl classes, DAOs, and entities
# ------------------------------------------------------------
-keep class * extends androidx.room.RoomDatabase {
    public <init>();
    *;
}
-keep class com.spoongecko.browser.BookmarkDatabase_Impl { *; }
-keep class com.spoongecko.browser.HistoryDatabase_Impl { *; }
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao interface * { *; }
-keepclassmembers class * {
    @androidx.room.Ignore <init>(...);
}

# ------------------------------------------------------------
# SnakeYAML (transitive dependency of GeckoView)
# ------------------------------------------------------------
-keep class org.yaml.snakeyaml.** { *; }
-keepclassmembers class org.yaml.snakeyaml.** { *; }
-keep interface org.yaml.snakeyaml.** { *; }
-dontwarn org.yaml.snakeyaml.**

# java.beans is not available on Android but SnakeYAML references it.
-dontwarn java.beans.**

# Kotlin metadata warnings from the GeckoView artifact — safe to ignore.
-dontwarn kotlin.**
-dontwarn kotlinx.**

# ------------------------------------------------------------
# AndroidManifest entry points
# ------------------------------------------------------------
-keep class com.spoongecko.browser.App { *; }
-keep class com.spoongecko.browser.MainActivity { *; }
-keep class com.spoongecko.browser.BrowserWindowActivity { *; }
-keep class com.spoongecko.browser.ExtensionsActivity { *; }
-keep class com.spoongecko.browser.DownloadsActivity { *; }
-keep class com.spoongecko.browser.SettingsActivity { *; }
-keep class com.spoongecko.browser.UploadFileProvider { *; }
-keep class com.spoongecko.browser.MediaPlaybackService { *; }
-keep class com.spoongecko.browser.DownloadService { *; }
-keep class com.spoongecko.browser.IncognitoActionReceiver { *; }
-keep class com.spoongecko.browser.AppUpdateManager$InstallReceiver { *; }

# Keep reflective helper target used by SettingsActivity / ErrorPages
-keep class com.spoongecko.browser.ErrorPages { *; }
