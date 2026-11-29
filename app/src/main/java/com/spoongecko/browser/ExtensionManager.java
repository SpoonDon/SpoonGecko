package com.spoongecko.browser;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;

import org.json.JSONArray;
import org.json.JSONObject;
import org.mozilla.geckoview.AllowOrDeny;
import org.mozilla.geckoview.ContentBlocking;
import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoRuntimeSettings;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoView;
import org.mozilla.geckoview.WebExtension;
import org.mozilla.geckoview.WebExtensionController;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Owns everything related to WebExtensions:
 *  - creates the shared GeckoRuntime (extension settings enabled)
 *  - installs / uninstalls / enables / disables / updates extensions
 *  - shows the install / update / optional-permission prompts
 *  - renders ONE extensions button in the toolbar; it opens a list of the active extensions
 *    (their browser/page actions) and their popups
 *  - backs up and restores the set of installed extensions
 *  - schedules automatic update checks (WorkManager, 12 h period)
 *
 * All GeckoView calls happen on the main thread (GeckoView requires a thread
 * with a Looper, and delegates are called back on the UI thread).
 */
public final class ExtensionManager {

    private static final String TAG = "SpoonGecko";

    /** Implemented by MainActivity: how the manager opens tabs for extensions. */
    public interface Host {
        GeckoSession openExtensionTab(String url);
    }

    /** Implemented by UI components that want to refresh when extensions change. */
    public interface Listener {
        void onExtensionsChanged();
    }

    /** Result of a "check all extensions for updates" run. */
    public interface UpdateSummaryCallback {
        void onUpdateCheckFinished(int updated, int failed, int checked);
    }

    /** Result of a restore-from-backup run. */
    public interface RestoreSummaryCallback {
        void onRestoreFinished(int restored, int failed, String failures);
    }

    private interface PermissionOutcome {
        void onOutcome(boolean allow);
    }

    private static final String PREFS_NAME = "spoongecko_prefs";
    private static final String KEY_AUTO_UPDATE = "ext_autoupdate";
    private static final String KEY_LAST_CHECK = "ext_last_check";
    private static final String KEY_INSTALL_URLS = "ext_install_urls";
    private static final String UNIQUE_WORK_NAME = "spoongecko-extension-updates";
    private static final long STARTUP_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L;
    private static final long BACKGROUND_CHECK_PERIOD_HOURS = 12L;

    private static final ExtensionManager INSTANCE = new ExtensionManager();

    public static ExtensionManager get() { return INSTANCE; }

    private ExtensionManager() {}

    private static final String DROP_HELPER_ID = "dragdrop@spoongecko.internal";
    private static final String DROP_HELPER_ASSET = "resource://android/assets/dragdrop/";
    static final String DROP_HELPER_PORT = "spoongeckoDrop";

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, WebExtension> installed = new LinkedHashMap<>();
    private final Map<String, WebExtension.Action> toolbarActions = new LinkedHashMap<>();
    private final Map<Activity, List<Dialog>> dialogsByActivity = new HashMap<>();
    private final List<Listener> listeners = new ArrayList<>();
    private final Map<GeckoSession, WebExtension.MessageDelegate> dropDelegates = new WeakHashMap<>();

    private Context appContext;
    private GeckoRuntime runtime;
    private WebExtensionController controller;
    private WebExtension dropHelperExtension;
    private boolean installingDropHelper = false;
    private Host host;
    private Activity currentActivity;
    private LinearLayout toolbarContainer;
    private GeckoSession activeSession;
    private int toolbarGeneration = 0;

    /** [EXTMENU] The list of active extensions opened by the toolbar's extensions button (null when closed). */
    private PopupWindow extensionMenu;
    /** [EXTMENU] The rows inside {@link #extensionMenu}, kept so an open list can follow changes. */
    private LinearLayout extensionMenuRows;
    private Runnable extensionMenuRelayout;

    // ------------------------------------------------------------------
    // Runtime
    // ------------------------------------------------------------------

    /**
     * Creates the process-wide GeckoRuntime exactly once. The settings were
     * moved here from MainActivity so that background update checks can create
     * the same runtime without any UI.
     */
    public static synchronized GeckoRuntime ensureRuntime(Context context) {
        ExtensionManager em = INSTANCE;
        if (em.runtime == null) {
            final Context app = context.getApplicationContext();
            GeckoRuntimeSettings settings = new GeckoRuntimeSettings.Builder()
                    .contentBlocking(new ContentBlocking.Settings.Builder()
                            .enhancedTrackingProtectionLevel(BrowserSettings.getTrackingLevel(app).etpLevel)
                            .build())
                    .trustedRecursiveResolverMode(BrowserSettings.getDohMode(app).trrMode)
                    // [PERF] Keep Fission off on mobile: Reddit and other infinite-scroll feeds
                    // embed many cross-origin iframes (RedGIFs, Imgur, YouTube, ads) which spawn
                    // separate child processes and duplicate SurfaceCache/JS heaps when Fission is on.
                    .fissionEnabled(false)
                    .lowMemoryDetection(true)
                    .remoteDebuggingEnabled(false)
                    // --- WebExtensions ---
                    .extensionsWebAPIEnabled(true)   // AMO pages may trigger installs
                    .extensionsProcessEnabled(true)  // run extensions in their own process
                    // [UPLOAD] + [PERF] Runtime-wide Gecko preferences loaded at startup via geckoview.yaml:
                    //  - allow <input type=file> pickers in single-tab GeckoView embeds
                    //  - discard off-screen decoded & animated image frames promptly and unmap shared
                    //    surfaces so infinite-scroll image/GIF feeds don't exhaust memory/shmem
                    //  - suspend off-screen background video decoders (Reddit GIF loops use <video>)
                    //  - cap bfcache retained pages to limit historical DOM/image memory
                    .configFilePath(getGeckoRuntimeConfig(app))
                    .build();
            em.runtime = GeckoRuntime.create(app, settings);
            BrowserSettings.applyDnsPrefs(app);
        }
        return em.runtime;
    }

    /**
     * Writes geckoview.yaml into the cache dir on every startup so Gecko reads
     * upload-picker and memory/media-discard preferences before any page loads.
     * Returns the file path, or null if it could not be written.
     */
    private static String getGeckoRuntimeConfig(Context context) {
        final File dir = new File(context.getCacheDir(), "gecko-config");
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory()) {
            Log.w(TAG, "could not create " + dir);
            return null;
        }
        final File yaml = new File(dir, "geckoview.yaml");
        try (java.io.FileWriter w = new java.io.FileWriter(yaml, false)) {
            w.write("prefs:\n"
                    + "  browser.disable_pickers_background_tabs: false\n"
                    + "  image.mem.discardable: true\n"
                    + "  image.mem.animated.discardable: true\n"
                    + "  image.mem.shared.unmap.force: true\n"
                    + "  image.mem.shared.unmap.min_expiration_ms: 15000\n"
                    + "  image.mem.surfacecache.min_expiration_ms: 15000\n"
                    + "  media.suspend-background-video.enabled: true\n"
                    + "  media.suspend-background-video.delay-ms: 3000\n"
                    + "  browser.sessionhistory.max_total_viewers: 2\n");
        } catch (Exception e) {
            Log.w(TAG, "could not write " + yaml, e);
            return null;
        }
        return yaml.getAbsolutePath();
    }

    public boolean isInitialized() { return controller != null; }

    /** Idempotent: registers all delegates and refreshes the extension list. */
    public synchronized void initialize(Context context) {
        if (appContext == null) appContext = context.getApplicationContext();
        if (controller == null) {
            controller = ensureRuntime(appContext).getWebExtensionController();
            controller.setPromptDelegate(promptDelegate);
            controller.setAddonManagerDelegate(addonManagerDelegate);
            controller.setExtensionProcessDelegate(extensionProcessDelegate);
        }
        ensureDropHelperInstalled();
        refresh();
        applyAutoUpdateSchedule();
    }

    private void ensureDropHelperInstalled() {
        final WebExtensionController c = controller;
        if (c == null || dropHelperExtension != null || installingDropHelper) return;
        installingDropHelper = true;
        try {
            c.installBuiltIn(DROP_HELPER_ASSET).accept(ext -> {
                installingDropHelper = false;
                if (ext != null) {
                    dropHelperExtension = ext;
                    attachPendingDropDelegates();
                }
            }, error -> {
                installingDropHelper = false;
                Log.w(TAG, "built-in dragdrop extension install failed", error);
            });
        } catch (RuntimeException e) {
            installingDropHelper = false;
            Log.w(TAG, "built-in dragdrop extension setup failed", e);
        }
    }

    public void attachDropHelper(GeckoSession session, WebExtension.MessageDelegate delegate) {
        if (session == null || delegate == null) return;
        dropDelegates.put(session, delegate);
        final WebExtension ext = dropHelperExtension;
        if (ext != null) {
            try {
                session.getWebExtensionController().setMessageDelegate(ext, delegate, DROP_HELPER_PORT);
            } catch (RuntimeException e) {
                Log.w(TAG, "setMessageDelegate failed for dragdrop", e);
            }
        } else {
            ensureDropHelperInstalled();
        }
    }

    public void detachDropHelper(GeckoSession session) {
        if (session == null) return;
        dropDelegates.remove(session);
        final WebExtension ext = dropHelperExtension;
        if (ext != null) {
            try {
                session.getWebExtensionController().setMessageDelegate(ext, null, DROP_HELPER_PORT);
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void attachPendingDropDelegates() {
        final WebExtension ext = dropHelperExtension;
        if (ext == null || dropDelegates.isEmpty()) return;
        for (Map.Entry<GeckoSession, WebExtension.MessageDelegate> entry
                : new ArrayList<>(dropDelegates.entrySet())) {
            final GeckoSession session = entry.getKey();
            final WebExtension.MessageDelegate delegate = entry.getValue();
            if (session == null || delegate == null) continue;
            try {
                session.getWebExtensionController().setMessageDelegate(ext, delegate, DROP_HELPER_PORT);
            } catch (RuntimeException e) {
                Log.w(TAG, "re-attaching dragdrop delegate failed", e);
            }
        }
    }

    // ------------------------------------------------------------------
    // List / state
    // ------------------------------------------------------------------

    public void setHost(Host h) { this.host = h; }

    public void addListener(Listener l) { if (l != null) listeners.add(l); }

    public void removeListener(Listener l) { listeners.remove(l); }

    public List<WebExtension> getInstalled() { return new ArrayList<>(installed.values()); }

    public WebExtension find(String id) { return id != null ? installed.get(id) : null; }

    /** Re-reads the extension list from GeckoView and re-attaches delegates. */
    public void refresh() {
        final WebExtensionController c = controller;
        if (c == null) return;
        c.list().accept(extensions -> {
            installed.clear();
            if (extensions != null) {
                for (WebExtension ext : extensions) {
                    if (ext == null) continue;
                    if (DROP_HELPER_ID.equals(ext.id)) {
                        dropHelperExtension = ext;
                        attachPendingDropDelegates();
                        continue;
                    }
                    installed.put(ext.id, ext);
                    attachDelegates(ext);
                }
            }
            rebuildToolbar();
            notifyListeners();
        }, error -> Log.w(TAG, "listing extensions failed", error));
    }

    private void attachDelegates(WebExtension ext) {
        if (ext == null) return;
        try {
            ext.setTabDelegate(tabDelegate);
            ext.setActionDelegate(actionDelegate);
        } catch (Exception e) {
            Log.w(TAG, "attachDelegates failed for " + ext.id, e);
        }
    }

    private void notifyListeners() {
        main.post(() -> {
            for (Listener l : new ArrayList<>(listeners)) {
                try { l.onExtensionsChanged(); } catch (Exception e) {
                    Log.w(TAG, "listener failed", e);
                }
            }
        });
    }

    // ------------------------------------------------------------------
    // Install / uninstall / toggle / update
    // ------------------------------------------------------------------

    public static boolean isHttpUrl(String url) {
        if (url == null) return false;
        final String trimmed = url.trim();
        if (trimmed.isEmpty()) return false;
        final Uri parsed = Uri.parse(trimmed);
        final String scheme = parsed.getScheme();
        if (scheme == null) return false;
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) return false;
        final String host = parsed.getHost();
        return host != null && !host.trim().isEmpty();
    }

    public void installFromUrl(String url, GeckoResult.Consumer<WebExtension> onDone) {
        if (controller == null || url == null || url.trim().isEmpty()) return;
        final String target = url.trim();
        if (!isHttpUrl(target)) {
            toast("Install failed: invalid URL");
            if (onDone != null) onDone.accept(null);
            return;
        }
        controller.install(target, WebExtensionController.INSTALLATION_METHOD_MANAGER)
                .accept(ext -> {
                    if (ext != null) {
                        recordInstallUrl(ext.id, target);
                        attachDelegates(ext);
                    }
                    if (onDone != null) onDone.accept(ext);
                }, error -> {
                    Log.w(TAG, "install failed: " + target, error);
                    toast("Install failed: " + installErrorText(error));
                    if (onDone != null) onDone.accept(null);
                });
    }

    /** Installs a local .xpi copied into the app cache dir (file:// install). */
    public void installFromFile(File xpi, GeckoResult.Consumer<WebExtension> onDone) {
        if (controller == null || xpi == null || !xpi.exists()) return;
        final String uri = Uri.fromFile(xpi).toString();
        controller.install(uri, WebExtensionController.INSTALLATION_METHOD_FROM_FILE)
                .accept(ext -> {
                    if (ext != null) attachDelegates(ext);
                    xpi.delete();
                    if (onDone != null) onDone.accept(ext);
                }, error -> {
                    Log.w(TAG, "install failed: " + uri, error);
                    toast("Install failed: " + installErrorText(error));
                    xpi.delete();
                    if (onDone != null) onDone.accept(null);
                });
    }

    /** Turns an extension on/off (persisted by GeckoView across restarts). */
    public void setExtensionEnabled(WebExtension ext, boolean enabled,
                                    GeckoResult.Consumer<WebExtension> onDone) {
        if (controller == null || ext == null) return;
        GeckoResult<WebExtension> op = enabled
                ? controller.enable(ext, WebExtensionController.EnableSource.USER)
                : controller.disable(ext, WebExtensionController.EnableSource.USER);
        op.accept(updated -> {
            if (updated != null) {
                installed.put(updated.id, updated);
                attachDelegates(updated);
            }
            rebuildToolbar();
            notifyListeners();
            if (onDone != null) onDone.accept(updated);
        }, error -> {
            Log.w(TAG, "enable/disable failed", error);
            toast("Could not change the extension state");
            notifyListeners();
            if (onDone != null) onDone.accept(null);
        });
    }

    public void uninstall(WebExtension ext, GeckoResult.Consumer<Void> onDone) {
        if (controller == null || ext == null) return;
        controller.uninstall(ext).accept(v -> {
            installed.remove(ext.id);
            toolbarActions.remove(ext.id);
            rebuildToolbar();
            notifyListeners();
            if (onDone != null) onDone.accept(v);
        }, error -> {
            Log.w(TAG, "uninstall failed", error);
            toast("Uninstall failed");
            if (onDone != null) onDone.accept(null);
        });
    }

    /** Updates one extension. GeckoResult resolves null when already current. */
    public void updateExtension(WebExtension ext, GeckoResult.Consumer<WebExtension> onDone) {
        if (controller == null || ext == null) return;
        controller.update(ext).accept(updated -> {
            if (updated != null) {
                installed.put(updated.id, updated);
                attachDelegates(updated);
                toast(displayName(updated) + " updated" + versionSuffix(updated));
            } else {
                toast(displayName(ext) + " is up to date");
            }
            notifyListeners();
            if (onDone != null) onDone.accept(updated);
        }, error -> {
            Log.w(TAG, "update failed", error);
            toast("Update failed: " + installErrorText(error));
            if (onDone != null) onDone.accept(null);
        });
    }

    /** Checks every installed extension for updates, one after another. */
    public void checkForUpdatesAll(final UpdateSummaryCallback callback) {
        final WebExtensionController c = controller;
        if (c == null) {
            if (callback != null) callback.onUpdateCheckFinished(0, 0, 0);
            return;
        }
        c.list().accept(extensions -> {
            final List<WebExtension> snapshot = new ArrayList<>();
            if (extensions != null) {
                for (WebExtension ext : extensions) {
                    if (ext != null && !DROP_HELPER_ID.equals(ext.id)) {
                        snapshot.add(ext);
                    }
                }
            }
            updateNext(c, snapshot, 0, 0, 0, callback);
        }, error -> {
            Log.w(TAG, "listing extensions for update failed", error);
            if (callback != null) callback.onUpdateCheckFinished(0, 0, 0);
        });
    }

    private void updateNext(final WebExtensionController c, final List<WebExtension> list,
                            final int index, final int updated, final int failed,
                            final UpdateSummaryCallback callback) {
        if (index >= list.size()) {
            if (appContext != null) {
                prefs().edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply();
            }
            refresh();   // also notifies listeners
            if (callback != null) callback.onUpdateCheckFinished(updated, failed, list.size());
            return;
        }
        final WebExtension ext = list.get(index);
        if (ext.isBuiltIn) {
            updateNext(c, list, index + 1, updated, failed, callback);
            return;
        }
        c.update(ext).accept(res -> {
            if (res != null) {
                attachDelegates(res);
                toast(displayName(res) + " updated" + versionSuffix(res));
            }
            updateNext(c, list, index + 1, res != null ? updated + 1 : updated, failed, callback);
        }, error -> {
            Log.w(TAG, "update failed for " + ext.id, error);
            updateNext(c, list, index + 1, updated, failed + 1, callback);
        });
    }

    // ------------------------------------------------------------------
    // Automatic updates
    // ------------------------------------------------------------------

    /** Silent check at startup, at most every 6 hours. */
    public void maybeCheckForUpdatesOnStartup() {
        if (!isAutoUpdateEnabled() || appContext == null) return;
        long last = prefs().getLong(KEY_LAST_CHECK, 0L);
        if (System.currentTimeMillis() - last < STARTUP_CHECK_INTERVAL_MS) return;
        main.postDelayed(() -> {
            if (controller != null) checkForUpdatesAll(null);
        }, 4000);
    }

    public boolean isAutoUpdateEnabled() {
        if (appContext == null) return true;
        return prefs().getBoolean(KEY_AUTO_UPDATE, true);
    }

    public void setAutoUpdateEnabled(boolean enabled) {
        prefs().edit().putBoolean(KEY_AUTO_UPDATE, enabled).apply();
        applyAutoUpdateSchedule();
        notifyListeners();
    }

    /** Periodic background check every 12 h (like Firefox for Android). */
    private void applyAutoUpdateSchedule() {
        final Context c = appContext;
        if (c == null) return;
        try {
            WorkManager wm = WorkManager.getInstance(c);
            if (isAutoUpdateEnabled()) {
                PeriodicWorkRequest request = new PeriodicWorkRequest.Builder(
                        ExtensionUpdateWorker.class,
                        BACKGROUND_CHECK_PERIOD_HOURS, TimeUnit.HOURS)
                        .build();
                wm.enqueueUniquePeriodicWork(UNIQUE_WORK_NAME,
                        ExistingPeriodicWorkPolicy.KEEP, request);
            } else {
                wm.cancelUniqueWork(UNIQUE_WORK_NAME);
            }
        } catch (Exception e) {
            Log.w(TAG, "scheduling extension updates failed", e);
        }
    }

    // ------------------------------------------------------------------
    // Backup / restore
    // ------------------------------------------------------------------

    /** Serialises the installed set (id, name, version, url, enabled) to JSON. */
    public String buildBackupJson() {
        try {
            JSONArray arr = new JSONArray();
            for (WebExtension ext : installed.values()) {
                if (ext.isBuiltIn) continue;
                JSONObject o = new JSONObject();
                o.put("id", ext.id);
                o.put("name", displayName(ext));
                o.put("version", ext.metaData != null && ext.metaData.version != null
                        ? ext.metaData.version : "");
                o.put("enabled", ext.metaData == null || ext.metaData.enabled);
                String url = getInstallUrl(ext);
                o.put("url", url != null ? url : "");
                arr.put(o);
            }
            JSONObject root = new JSONObject();
            root.put("app", "SpoonGecko");
            root.put("format", 1);
            root.put("created", System.currentTimeMillis());
            root.put("extensions", arr);
            return root.toString(2);
        } catch (Exception e) {
            Log.w(TAG, "buildBackup failed", e);
            return null;
        }
    }

    /** Where to re-download this extension from (recorded URL first, then AMO). */
    public String getInstallUrl(WebExtension ext) {
        try {
            JSONObject map = new JSONObject(prefs().getString(KEY_INSTALL_URLS, "{}"));
            String recorded = map.optString(ext.id, "");
            if (isHttpUrl(recorded)) return recorded;
        } catch (Exception ignored) {}
        if (ext.metaData != null && isHttpUrl(ext.metaData.downloadUrl)) {
            return ext.metaData.downloadUrl;
        }
        return null;
    }

    private void recordInstallUrl(String id, String url) {
        if (id == null || !isHttpUrl(url)) return;  // file:// is not portable
        try {
            JSONObject map = new JSONObject(prefs().getString(KEY_INSTALL_URLS, "{}"));
            map.put(id, url);
            prefs().edit().putString(KEY_INSTALL_URLS, map.toString()).apply();
        } catch (Exception e) {
            Log.w(TAG, "recordInstallUrl failed", e);
        }
    }

    /** Reinstalls the extensions from a backup, restoring the enabled state. */
    public void restoreFromBackup(final JSONArray entries, final RestoreSummaryCallback callback) {
        if (controller == null) {
            if (callback != null) callback.onRestoreFinished(0, 0, "Extensions not initialised");
            return;
        }
        restoreNext(entries, 0, 0, 0, "", callback);
    }

    private void restoreNext(final JSONArray entries, final int index, final int restored,
                             final int failed, final String failures,
                             final RestoreSummaryCallback callback) {
        if (index >= entries.length()) {
            refresh();
            if (callback != null) callback.onRestoreFinished(restored, failed, failures.trim());
            return;
        }
        JSONObject o = entries.optJSONObject(index);
        if (o == null) {
            restoreNext(entries, index + 1, restored, failed, failures, callback);
            return;
        }
        final String id = o.optString("id", "");
        final String url = o.optString("url", "");
        final boolean wantEnabled = o.optBoolean("enabled", true);
        final String name = o.optString("name", id);

        WebExtension existing = installed.get(id);
        if (existing != null) {
            boolean isEnabled = existing.metaData != null && existing.metaData.enabled;
            if (isEnabled != wantEnabled) setExtensionEnabled(existing, wantEnabled, null);
            restoreNext(entries, index + 1, restored + 1, failed, failures, callback);
            return;
        }
        if (!isHttpUrl(url)) {
            restoreNext(entries, index + 1, restored, failed + 1,
                    failures + name + ": no download URL\n", callback);
            return;
        }
        controller.install(url, WebExtensionController.INSTALLATION_METHOD_MANAGER)
                .accept(ext -> {
                    if (ext != null) {
                        recordInstallUrl(ext.id, url);
                        attachDelegates(ext);
                        installed.put(ext.id, ext);
                        if (!wantEnabled) setExtensionEnabled(ext, false, null);
                    }
                    restoreNext(entries, index + 1, ext != null ? restored + 1 : restored,
                            failed, failures, callback);
                }, error -> restoreNext(entries, index + 1, restored, failed + 1,
                        failures + name + ": " + installErrorText(error) + "\n", callback));
    }

    // ------------------------------------------------------------------
    // Delegates: install / update prompts (MUST be registered for installs
    // to work at all — GeckoView fails the install without a prompt delegate)
    // ------------------------------------------------------------------

    private final WebExtensionController.PromptDelegate promptDelegate =
            new WebExtensionController.PromptDelegate() {

        @Override
        public GeckoResult<WebExtension.PermissionPromptResponse> onInstallPromptRequest(
                WebExtension extension, String[] permissions, String[] origins,
                String[] dataCollectionPermissions) {
            Activity activity = currentActivity;
            if (!isUiAvailable(activity)) {
                // Nothing can be shown (e.g. background install attempt):
                // refuse instead of leaving the install hanging forever.
                return GeckoResult.fromValue(
                        new WebExtension.PermissionPromptResponse(false, false, false));
            }
            final GeckoResult<WebExtension.PermissionPromptResponse> result = new GeckoResult<>();
            showPermissionPrompt(activity, extension,
                    "Add " + displayName(extension) + "?", "Add",
                    permissions, origins, dataCollectionPermissions,
                    allow -> result.complete(new WebExtension.PermissionPromptResponse(
                            allow, allow, allow)));
            return result;
        }

        @Override
        public GeckoResult<AllowOrDeny> onUpdatePrompt(
                WebExtension extension, String[] newPermissions, String[] newOrigins,
                String[] newDataCollectionPermissions) {
            Activity activity = currentActivity;
            if (!isUiAvailable(activity)) return GeckoResult.deny();
            final GeckoResult<AllowOrDeny> result = new GeckoResult<>();
            showPermissionPrompt(activity, extension,
                    displayName(extension) + " was updated", "Update",
                    newPermissions, newOrigins, newDataCollectionPermissions,
                    allow -> result.complete(allow ? AllowOrDeny.ALLOW : AllowOrDeny.DENY));
            return result;
        }

        @Override
        public GeckoResult<AllowOrDeny> onOptionalPrompt(
                WebExtension extension, String[] permissions, String[] origins,
                String[] dataCollectionPermissions) {
            Activity activity = currentActivity;
            if (!isUiAvailable(activity)) return GeckoResult.deny();
            final GeckoResult<AllowOrDeny> result = new GeckoResult<>();
            showPermissionPrompt(activity, extension,
                    displayName(extension) + " requests permissions", "Grant",
                    permissions, origins, dataCollectionPermissions,
                    allow -> result.complete(allow ? AllowOrDeny.ALLOW : AllowOrDeny.DENY));
            return result;
        }
    };

    /** Fired for every extension state change (install, update, toggle, ...). */
    private final WebExtensionController.AddonManagerDelegate addonManagerDelegate =
            new WebExtensionController.AddonManagerDelegate() {
        @Override public void onInstalling(WebExtension ext) {}
        @Override public void onInstalled(WebExtension ext) { refresh(); }
        @Override public void onInstallationFailed(WebExtension ext,
                WebExtension.InstallException error) {
            toast("Install failed: " + installErrorText(error));
            refresh();
        }
        @Override public void onReady(WebExtension ext) { refresh(); }
        @Override public void onDisabling(WebExtension ext) {}
        @Override public void onDisabled(WebExtension ext) { refresh(); }
        @Override public void onEnabling(WebExtension ext) {}
        @Override public void onEnabled(WebExtension ext) { refresh(); }
        @Override public void onUninstalling(WebExtension ext) {}
        @Override public void onUninstalled(WebExtension ext) {
            installed.remove(ext.id);
            toolbarActions.remove(ext.id);
            rebuildToolbar();
            notifyListeners();
        }
        @Override public void onOptionalPermissionsChanged(WebExtension ext) { refresh(); }
    };

    /** Extension process crashed too often — offer to re-enable it. */
    private final WebExtensionController.ExtensionProcessDelegate extensionProcessDelegate =
            new WebExtensionController.ExtensionProcessDelegate() {
        @Override public void onDisabledProcessSpawning() {
            Activity activity = currentActivity;
            if (!isUiAvailable(activity) || controller == null) return;
            LinearLayout content = dialogContent(activity, 20);
            TextView title = new TextView(activity);
            title.setText("Extensions disabled");
            title.setTextColor(0xFFFFFFFF);
            title.setTextSize(17);
            title.setGravity(Gravity.CENTER);
            content.addView(title);
            TextView msg = new TextView(activity);
            msg.setText("The extension process was disabled after repeated crashes. "
                    + "Re-enable extensions?");
            msg.setTextColor(0xB3FFFFFF);
            msg.setTextSize(13);
            msg.setPadding(0, dp(activity, 8), 0, 0);
            content.addView(msg);

            TextView reenable = dialogButton(activity, "Re-enable", false, null);
            TextView keep = dialogButton(activity, "Keep disabled", true, null);
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, dp(activity, 44), 1f);
            lp1.topMargin = dp(activity, 12);
            lp1.setMarginEnd(dp(activity, 4));
            LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, dp(activity, 44), 1f);
            lp2.topMargin = dp(activity, 12);
            lp2.setMarginStart(dp(activity, 4));
            row.addView(reenable, lp1);
            row.addView(keep, lp2);
            content.addView(row);

            final AlertDialog dialog = glassDialog(activity, content);
            reenable.setOnClickListener(v -> {
                dialog.dismiss();
                try { controller.enableExtensionProcessSpawning(); } catch (Exception ignored) {}
            });
            keep.setOnClickListener(v -> dialog.dismiss());
        }
    };

    /** Extensions that open tabs (browser.tabs.create) or their options page. */
    private final WebExtension.TabDelegate tabDelegate = new WebExtension.TabDelegate() {
        @Override
        public GeckoResult<GeckoSession> onNewTab(WebExtension extension,
                                                  WebExtension.CreateTabDetails details) {
            GeckoSession session = null;
            Host h = host;
            if (h != null) {
                try { session = h.openExtensionTab(details.url); } catch (Exception e) {
                    Log.w(TAG, "openExtensionTab failed", e);
                }
            }
            // [FIX] GeckoView opens the returned session itself and refuses one that is already
            // open ("Must use an unopened GeckoSession instance"), so there is no fallback for
            // when no window can show the tab. The old one opened a session and loaded the URL
            // in it: GeckoView rejected it, so tabs.create() failed anyway, and the session it
            // had opened stayed open for good, with no tab showing or closing it. Null is what
            // GeckoView documents for "the page will not be opened".
            return session != null ? GeckoResult.fromValue(session) : null;
        }

        @Override
        public void onOpenOptionsPage(WebExtension extension) {
            String url = extension.metaData != null ? extension.metaData.optionsPageUrl : null;
            if (url != null) openInBrowserTab(url);
        }
    };

    /** Toolbar buttons + popups for browser/page actions. */
    private final WebExtension.ActionDelegate actionDelegate = new WebExtension.ActionDelegate() {
        @Override
        public void onBrowserAction(WebExtension extension, GeckoSession session,
                                    WebExtension.Action action) {
            if (action == null) return;
            if (session == null) {
                toolbarActions.put(extension.id, action);
            } else if (session == activeSession) {
                WebExtension.Action merged = action;
                try {
                    WebExtension.Action def = toolbarActions.get(extension.id);
                    if (def != null) merged = action.withDefault(def);
                } catch (IllegalArgumentException ignored) {}
                toolbarActions.put(extension.id, merged);
            }
            rebuildToolbar();
        }

        @Override
        public void onPageAction(WebExtension extension, GeckoSession session,
                                 WebExtension.Action action) {
            if (action == null || session != null) return;
            toolbarActions.put(extension.id, action);
            rebuildToolbar();
        }

        @Override
        public GeckoResult<GeckoSession> onTogglePopup(WebExtension extension,
                                                       WebExtension.Action action) {
            return openActionPopup(extension, action);
        }

        @Override
        public GeckoResult<GeckoSession> onOpenPopup(WebExtension extension,
                                                     WebExtension.Action action) {
            return openActionPopup(extension, action);
        }
    };

    // ------------------------------------------------------------------
    // Toolbar
    // ------------------------------------------------------------------

    public void attachToolbar(LinearLayout container) {
        dismissExtensionMenu();   // an open list belongs to the previous toolbar
        toolbarContainer = container;
        rebuildToolbar();
    }

    /**
     * [EXTMENU] The toolbar shows ONE extensions button (the puzzle-piece icon) instead of one
     * button per extension, so any number of extensions takes the room of a single button. It
     * opens a list of the active extensions (see toggleExtensionMenu). With no active extension
     * the button is hidden, as the old row of buttons was.
     */
    private void rebuildToolbar() {
        final LinearLayout container = toolbarContainer;
        if (container == null) return;
        final int generation = ++toolbarGeneration;
        Runnable rebuild = () -> {
            try {
                Context c = container.getContext();
                container.removeAllViews();
                if (activeToolbarActions().isEmpty()) {
                    dismissExtensionMenu();
                    container.setVisibility(View.GONE);
                    return;
                }
                final ImageButton button = new ImageButton(c);
                button.setBackgroundResource(R.drawable.bg_glass_button);
                button.setScaleType(ImageView.ScaleType.FIT_CENTER);
                button.setPadding(dp(c, 8), dp(c, 8), dp(c, 8), dp(c, 8));
                button.setContentDescription("Extensions");
                button.setImageResource(R.drawable.ic_extension);
                button.setOnClickListener(v -> toggleExtensionMenu(v));
                container.addView(button, new LinearLayout.LayoutParams(dp(c, 40), dp(c, 40)));
                container.setVisibility(View.VISIBLE);
                // A list that is open while an extension changes (new icon, extension turned
                // off ...) follows the change instead of showing stale rows.
                if (extensionMenu != null && extensionMenu.isShowing() && extensionMenuRows != null) {
                    fillExtensionMenu(extensionMenuRows, c, generation);
                    if (extensionMenuRelayout != null) extensionMenuRelayout.run();
                }
            } catch (Exception e) {
                Log.w(TAG, "rebuildToolbar failed", e);
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) rebuild.run();
        else main.post(rebuild);
    }

    /** [EXTMENU] The toolbar actions that are shown: those of extensions that are not turned off. */
    private List<Map.Entry<String, WebExtension.Action>> activeToolbarActions() {
        final List<Map.Entry<String, WebExtension.Action>> out = new ArrayList<>();
        for (Map.Entry<String, WebExtension.Action> entry : toolbarActions.entrySet()) {
            if (entry.getValue() == null) continue;
            WebExtension ext = installed.get(entry.getKey());
            if (ext != null && ext.metaData != null && !ext.metaData.enabled) continue;
            out.add(entry);
        }
        return out;
    }

    /** [EXTMENU] Opens (or closes) the list of active extensions under the extensions button. */
    private void toggleExtensionMenu(View anchor) {
        if (extensionMenu != null && extensionMenu.isShowing()) {
            dismissExtensionMenu();
            return;
        }
        final Context c = anchor.getContext();
        final int pad = dp(c, 6);
        final FrameLayout card = new FrameLayout(c);
        card.setBackgroundResource(R.drawable.bg_glass_dialog);
        card.setPadding(pad, pad, pad, pad);
        card.setClipToOutline(true);

        final ScrollView scroll = new ScrollView(c);
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        scroll.setVerticalScrollBarEnabled(false);
        final int innerRadius = dp(c, 14);
        scroll.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), innerRadius);
            }
        });
        scroll.setClipToOutline(true);

        final LinearLayout rows = new LinearLayout(c);
        rows.setOrientation(LinearLayout.VERTICAL);
        fillExtensionMenu(rows, c, toolbarGeneration);
        if (rows.getChildCount() == 0) return;

        scroll.addView(rows, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        final Activity owner = c instanceof Activity ? (Activity) c : currentActivity;
        final PopupWindow popup = new PopupWindow(card, dp(c, 260),
                ViewGroup.LayoutParams.WRAP_CONTENT, true);
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        popup.setOutsideTouchable(true);
        popup.setElevation(dp(c, 8));
        popup.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING);
        extensionMenu = popup;
        extensionMenuRows = rows;

        final int[] lastPlacement = {-1, -1, -1, -1};
        final Runnable computeAndApply = () -> {
            if (!anchor.isAttachedToWindow()) return;
            if (owner != null && (owner.isFinishing() || owner.isDestroyed())) return;
            final int windowW = owner != null ? DialogFit.windowWidth(owner)
                    : c.getResources().getDisplayMetrics().widthPixels;
            final int windowH = owner != null ? DialogFit.windowHeight(owner)
                    : c.getResources().getDisplayMetrics().heightPixels;
            final Rect visible = owner != null ? DialogFit.visibleBounds(owner)
                    : new Rect(0, 0, windowW, windowH);
            final int safeLeft = Math.max(dp(c, 8), visible.left + dp(c, 8));
            final int safeRight = Math.min(windowW - dp(c, 8), visible.right - dp(c, 8));
            final int safeTop = Math.max(dp(c, 16), visible.top + dp(c, 8));
            final int safeBottom = Math.min(windowH - dp(c, 16), visible.bottom - dp(c, 8));

            final int width = Math.min(dp(c, 260),
                    Math.max(dp(c, 120), Math.min((int) (windowW * 0.92f), safeRight - safeLeft)));
            final int contentW = Math.max(dp(c, 60), width - pad * 2);
            rows.measure(
                    View.MeasureSpec.makeMeasureSpec(contentW, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            final int wanted = rows.getMeasuredHeight() + pad * 2;

            final int[] anchorInWindow = new int[2];
            anchor.getLocationInWindow(anchorInWindow);
            final int spaceBelow = Math.max(0,
                    safeBottom - (anchorInWindow[1] + anchor.getHeight() + dp(c, 8)));
            final int spaceAbove = Math.max(0, anchorInWindow[1] - dp(c, 8) - safeTop);
            final boolean openAbove = spaceBelow < Math.min(wanted, dp(c, 160))
                    && spaceAbove > spaceBelow;
            final int available = Math.max(dp(c, 48), openAbove ? spaceAbove : spaceBelow);
            final int popupH = Math.min(wanted, available);

            final int x = Math.max(safeLeft, Math.min(safeRight - width,
                    anchorInWindow[0] + anchor.getWidth() - width));
            final int y = openAbove
                    ? Math.max(safeTop, anchorInWindow[1] - popupH - dp(c, 8))
                    : Math.max(safeTop, Math.min(safeBottom - popupH,
                            anchorInWindow[1] + anchor.getHeight() + dp(c, 8)));

            if (popupH >= wanted && scroll.getScrollY() != 0) {
                scroll.scrollTo(0, 0);
            }

            try {
                if (!popup.isShowing()) {
                    lastPlacement[0] = x;
                    lastPlacement[1] = y;
                    lastPlacement[2] = width;
                    lastPlacement[3] = popupH;
                    popup.setWidth(width);
                    popup.setHeight(popupH);
                    popup.showAtLocation(anchor, Gravity.TOP | Gravity.LEFT, x, y);
                } else if (x != lastPlacement[0] || y != lastPlacement[1]
                        || width != lastPlacement[2] || popupH != lastPlacement[3]) {
                    lastPlacement[0] = x;
                    lastPlacement[1] = y;
                    lastPlacement[2] = width;
                    lastPlacement[3] = popupH;
                    popup.update(x, y, width, popupH);
                }
            } catch (Exception e) {
                Log.w(TAG, "could not show the extensions list", e);
                dismissExtensionMenu();
            }
        };

        extensionMenuRelayout = computeAndApply;
        computeAndApply.run();
        if (!popup.isShowing()) {
            dismissExtensionMenu();
            return;
        }

        final Runnable stopResizeWatch = owner != null
                ? DialogFit.watch(owner, computeAndApply) : null;
        final Runnable stopAnchorWatch = DialogFit.watchAnchor(anchor, computeAndApply);
        popup.setOnDismissListener(() -> {
            if (stopResizeWatch != null) stopResizeWatch.run();
            stopAnchorWatch.run();
            if (extensionMenu == popup) {
                extensionMenu = null;
                extensionMenuRows = null;
                extensionMenuRelayout = null;
            }
        });
    }

    /** [EXTMENU] (Re)builds the rows of the list: icon + name of every active extension. */
    private void fillExtensionMenu(LinearLayout rows, Context c, int generation) {
        rows.removeAllViews();
        for (Map.Entry<String, WebExtension.Action> entry : activeToolbarActions()) {
            final View row = extensionMenuRow(c, installed.get(entry.getKey()),
                    entry.getValue(), generation);
            final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(c, 2);
            lp.bottomMargin = dp(c, 2);
            rows.addView(row, lp);
        }
    }

    /** [EXTMENU] One row of the list. Tapping it does what the old toolbar button did. */
    private View extensionMenuRow(Context c, WebExtension ext, final WebExtension.Action action,
                                  final int generation) {
        final LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(c, 12), dp(c, 8), dp(c, 14), dp(c, 8));
        row.setBackgroundResource(R.drawable.bg_glass_button);
        row.setClickable(true);
        row.setFocusable(true);
        row.setAlpha(action.enabled == null || action.enabled ? 1f : 0.4f);

        final ImageView icon = new ImageView(c);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        icon.setImageResource(R.drawable.ic_extension);
        row.addView(icon, new LinearLayout.LayoutParams(dp(c, 28), dp(c, 28)));
        if (action.icon != null) {
            action.icon.getBitmap(48).accept(bitmap -> main.post(() -> {
                if (bitmap != null && generation == toolbarGeneration) {
                    icon.setImageBitmap(bitmap);
                }
            }));
        }

        final TextView label = new TextView(c);
        label.setText(extensionLabel(ext, action));
        label.setTextColor(0xFFFFFFFF);
        label.setTextSize(14);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMarginStart(dp(c, 12));
        row.addView(label, lp);

        row.setOnClickListener(v -> {
            dismissExtensionMenu();
            try {
                action.click();   // opens the popup via onTogglePopup if defined
            } catch (Exception e) {
                Log.w(TAG, "action click failed", e);
            }
        });
        return row;
    }

    /** [EXTMENU] The name shown for an extension in the list. */
    private static String extensionLabel(WebExtension ext, WebExtension.Action action) {
        if (ext != null) return displayName(ext);
        if (action != null && action.title != null && !action.title.isEmpty()) return action.title;
        return "Extension";
    }

    private void dismissExtensionMenu() {
        final PopupWindow p = extensionMenu;
        extensionMenu = null;
        extensionMenuRows = null;
        extensionMenuRelayout = null;
        if (p != null) {
            try { p.dismiss(); } catch (Exception ignored) {}
        }
    }

    /**
     * Popup display follows GeckoView's contract: the embedder supplies an
     * already-open GeckoSession; GeckoView then calls loadUri(popupUri) on it.
     */
    private GeckoResult<GeckoSession> openActionPopup(WebExtension extension,
                                                      WebExtension.Action action) {
        final Activity activity = currentActivity;
        if (!isUiAvailable(activity) || runtime == null) return null;
        try {
            final GeckoSession popupSession = new GeckoSession();
            if (activity instanceof MainActivity) {
                final BrowserPrompts prompts = ((MainActivity) activity).getPrompts();
                if (prompts != null) popupSession.setPromptDelegate(prompts);
            }
            final Dialog dialog = new Dialog(activity);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            GeckoView surface = new GeckoView(activity);
            surface.setBackgroundColor(Color.TRANSPARENT);
            dialog.setContentView(surface);
            if (dialog.getWindow() != null) {
                dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            }

            surface.setSession(popupSession);
            popupSession.open(runtime);
            dialog.show();
            // [RESIZE] 340dp x 420dp, but never more than 90% of the app window, and worked out
            // again if the window is resized while the popup is open.
            fitActionPopup(activity, dialog);
            DialogFit.followResize(activity, dialog, () -> fitActionPopup(activity, dialog));
            // [P3] One tracker owns the dismiss event: it closes the popup
            // session AND removes the dialog from dialogsByActivity.
            trackDialog(activity, dialog, () -> {
                try { popupSession.close(); } catch (Exception ignored) {}
            });
            return GeckoResult.fromValue(popupSession);
        } catch (Exception e) {
            Log.w(TAG, "could not open extension popup", e);
            return null;
        }
    }

    /**
     * [RESIZE] Window size of an extension's popup: its usual 340dp x 420dp, but never wider or
     * taller than 90% of the app window, so it still fits after the window has been made smaller.
     */
    private static void fitActionPopup(Activity activity, Dialog dialog) {
        final Window w = dialog.getWindow();
        if (w == null) return;
        final int width = Math.min(dp(activity, 340), (int) (DialogFit.windowWidth(activity) * 0.9f));
        final int height = Math.min(dp(activity, 420), (int) (DialogFit.windowHeight(activity) * 0.9f));
        w.setLayout(width, height);
    }

    /** Notifies extensions about the active tab (tabs.onActivated). */
    public void setActiveSession(GeckoSession session) {
        GeckoSession old = activeSession;
        activeSession = session;
        if (controller == null) return;
        // [KILL] Two separate guards: the previous session may already be closed (a tab that was
        // closed, or whose page process died), and that must not stop the new one being activated.
        if (old != null && old != session) {
            try {
                controller.setTabActive(old, false);
            } catch (Exception e) {
                Log.w(TAG, "setTabActive(false) failed", e);
            }
        }
        if (session != null) {
            try {
                controller.setTabActive(session, true);
            } catch (Exception e) {
                Log.w(TAG, "setTabActive failed", e);
            }
        }
    }

    // ------------------------------------------------------------------
    // Activity / dialog plumbing
    // ------------------------------------------------------------------

    public void setCurrentActivity(Activity a) { this.currentActivity = a; }

    /** Dismiss any dialog owned by a dying activity (prevents window leaks). */
    public void onActivityDestroyed(Activity a) {
        List<Dialog> list = dialogsByActivity.remove(a);
        if (list != null) {
            for (Dialog d : list) {
                try { if (d.isShowing()) d.dismiss(); } catch (Exception ignored) {}
            }
        }
        if (currentActivity == a) currentActivity = null;
        if (toolbarContainer != null && toolbarContainer.getContext() == a) {
            dismissExtensionMenu();   // [EXTMENU] a showing PopupWindow would leak its window
            toolbarContainer = null;
        }
    }

    /**
     * [P3] Tracks a dialog for its owning activity. Dismissed dialogs used to
     * stay in dialogsByActivity until the whole activity died; they are now
     * dropped as soon as they close. The optional runnable runs on dismiss.
     */
    private void trackDialog(Activity owner, Dialog d, Runnable onDismiss) {
        List<Dialog> list = dialogsByActivity.get(owner);
        if (list == null) {
            list = new ArrayList<>();
            dialogsByActivity.put(owner, list);
        }
        list.add(d);
        d.setOnDismissListener(x -> {
            List<Dialog> l = dialogsByActivity.get(owner);
            if (l != null) l.remove(d);
            if (onDismiss != null) onDismiss.run();
        });
    }

    private boolean isUiAvailable(Activity a) {
        return a != null && !a.isFinishing() && !a.isDestroyed();
    }

    /** Opens a URL in a browser tab (or externally for http/https when no browser is alive). */
    public void openInBrowserTab(String url) {
        if (url == null || url.isEmpty()) return;
        Host h = host;
        if (h != null) {
            h.openExtensionTab(url);
        } else if (appContext != null && isHttpUrl(url)) {
            try {
                appContext.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))
                        .addCategory(Intent.CATEGORY_BROWSABLE)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Exception e) {
                Log.w(TAG, "open url failed", e);
            }
        }
    }

    // ------------------------------------------------------------------
    // Dialogs
    // ------------------------------------------------------------------

    private void showPermissionPrompt(final Activity activity, WebExtension extension,
                                     String title, String verb, String[] permissions,
                                     String[] origins, String[] dataCollection,
                                     final PermissionOutcome outcome) {
        Context c = activity;
        LinearLayout content = dialogContent(c, 20);

        TextView titleView = new TextView(c);
        titleView.setText(title);
        titleView.setTextColor(0xFFFFFFFF);
        titleView.setTextSize(17);
        titleView.setGravity(Gravity.CENTER);
        content.addView(titleView);

        TextView meta = new TextView(c);
        meta.setText(displayName(extension) + versionSuffix(extension));
        meta.setTextColor(0x99FFFFFF);
        meta.setTextSize(13);
        meta.setGravity(Gravity.CENTER);
        meta.setPadding(0, dp(c, 4), 0, dp(c, 8));
        content.addView(meta);

        String[] all = concat(permissions, origins, dataCollection);
        if (all.length == 0) {
            TextView none = new TextView(c);
            none.setText("No special permissions required.");
            none.setTextColor(0xB3FFFFFF);
            none.setTextSize(13);
            content.addView(none);
        } else {
            TextView header = new TextView(c);
            header.setText("It would like permission to:");
            header.setTextColor(0xB3FFFFFF);
            header.setTextSize(13);
            content.addView(header);
            for (String p : all) {
                TextView row = new TextView(c);
                row.setText("• " + p);
                row.setTextColor(0x99FFFFFF);
                row.setTextSize(13);
                row.setPadding(dp(c, 8), dp(c, 2), 0, 0);
                content.addView(row);
            }
        }

        TextView cancel = dialogButton(c, "Cancel", false, null);
        TextView confirm = dialogButton(c, verb, false, null);
        confirm.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, dp(c, 44), 1f);
        lp1.topMargin = dp(c, 12);
        lp1.setMarginEnd(dp(c, 4));
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, dp(c, 44), 1f);
        lp2.topMargin = dp(c, 12);
        lp2.setMarginStart(dp(c, 4));
        row.addView(cancel, lp1);
        row.addView(confirm, lp2);
        content.addView(row);

        // [FIX] The request is answered exactly once, however the dialog goes away. Back and a tap
        // outside dismiss it without touching either button; nothing answered the request then,
        // and the GeckoResult GeckoView is waiting on (install, update, optional permission)
        // stayed unresolved for good. The dismiss hook covers those ways; a button answers first.
        final boolean[] answered = {false};
        final AlertDialog dialog = glassDialog(activity, content, () -> {
            if (!answered[0]) {
                answered[0] = true;
                outcome.onOutcome(false);
            }
        });
        cancel.setOnClickListener(v -> {
            answered[0] = true;
            outcome.onOutcome(false);
            dialog.dismiss();
        });
        confirm.setOnClickListener(v -> {
            answered[0] = true;
            outcome.onOutcome(true);
            dialog.dismiss();
        });
    }

    private LinearLayout dialogContent(Context c, int padDp) {
        LinearLayout content = new LinearLayout(c);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setBackgroundResource(R.drawable.bg_glass_dialog);
        int pad = dp(c, padDp);
        content.setPadding(pad, pad, pad, dp(c, 12));
        return content;
    }

    private TextView dialogButton(Context c, String label, boolean red, LayoutParams unused) {
        TextView b = new TextView(c);
        b.setText(label);
        b.setTextColor(red ? 0xFFFF8888 : 0xFFFFFFFF);
        b.setTextSize(14);
        b.setGravity(Gravity.CENTER);
        b.setBackgroundResource(red ? R.drawable.bg_glass_button_red : R.drawable.bg_glass_button);
        b.setClickable(true);
        b.setFocusable(true);
        return b;
    }

    private AlertDialog glassDialog(Activity activity, View content) {
        return glassDialog(activity, content, null);
    }

    /** Same, and onDismiss runs whenever the dialog closes: a button, Back or a tap outside. */
    private AlertDialog glassDialog(Activity activity, View content, Runnable onDismiss) {
        AlertDialog.Builder builder = new AlertDialog.Builder(activity);
        builder.setView(content);
        AlertDialog dialog = builder.create();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }
        dialog.show();
        trackDialog(activity, dialog, onDismiss);
        return dialog;
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private SharedPreferences prefs() {
        return appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    private void toast(final String message) {
        final Context c = appContext;
        if (c == null) return;
        main.post(() -> Toast.makeText(c, message, Toast.LENGTH_LONG).show());
    }

    public static String displayName(WebExtension ext) {
        if (ext == null) return "extension";
        if (ext.metaData != null && ext.metaData.name != null && !ext.metaData.name.isEmpty()) {
            return ext.metaData.name;
        }
        return ext.id != null ? ext.id : "extension";
    }

    private static String versionSuffix(WebExtension ext) {
        if (ext != null && ext.metaData != null && ext.metaData.version != null
                && !ext.metaData.version.isEmpty()) {
            return " to " + ext.metaData.version;
        }
        return "";
    }

    static String[] concat(String[] a, String[] b, String[] c) {
        int n = (a != null ? a.length : 0) + (b != null ? b.length : 0)
                + (c != null ? c.length : 0);
        String[] out = new String[n];
        int i = 0;
        if (a != null) for (String s : a) out[i++] = s;
        if (b != null) for (String s : b) out[i++] = s;
        if (c != null) for (String s : c) out[i++] = s;
        return out;
    }

    public static String installErrorText(Throwable error) {
        if (error instanceof WebExtension.InstallException) {
            switch (((WebExtension.InstallException) error).code) {
                case WebExtension.InstallException.ErrorCodes.ERROR_NETWORK_FAILURE:
                    return "network error";
                case WebExtension.InstallException.ErrorCodes.ERROR_CORRUPT_FILE:
                case WebExtension.InstallException.ErrorCodes.ERROR_INCORRECT_HASH:
                    return "the downloaded file is corrupt";
                case WebExtension.InstallException.ErrorCodes.ERROR_FILE_ACCESS:
                    return "could not read the file";
                case WebExtension.InstallException.ErrorCodes.ERROR_SIGNEDSTATE_REQUIRED:
                    return "only Mozilla-signed add-ons can be installed";
                case WebExtension.InstallException.ErrorCodes.ERROR_INCORRECT_ID:
                    return "the add-on id does not match the download source";
                case WebExtension.InstallException.ErrorCodes.ERROR_INVALID_DOMAIN:
                    return "the add-on may not be installed from this domain";
                case WebExtension.InstallException.ErrorCodes.ERROR_BLOCKLISTED:
                    return "the add-on is blocklisted";
                case WebExtension.InstallException.ErrorCodes.ERROR_SOFT_BLOCKED:
                    return "the add-on is soft-blocked";
                case WebExtension.InstallException.ErrorCodes.ERROR_INCOMPATIBLE:
                    return "the add-on is not compatible with this browser";
                case WebExtension.InstallException.ErrorCodes.ERROR_UNSUPPORTED_ADDON_TYPE:
                case WebExtension.InstallException.ErrorCodes.ERROR_UNEXPECTED_ADDON_TYPE:
                    return "unsupported add-on type";
                case WebExtension.InstallException.ErrorCodes.ERROR_UNEXPECTED_ADDON_VERSION:
                    return "unsupported add-on version";
                case WebExtension.InstallException.ErrorCodes.ERROR_ADMIN_INSTALL_ONLY:
                    return "can only be installed by an administrator";
                case WebExtension.InstallException.ErrorCodes.ERROR_USER_CANCELED:
                    return "cancelled";
                default:
                    return "error " + ((WebExtension.InstallException) error).code;
            }
        }
        String m = error.getMessage();
        return m != null ? m : error.getClass().getSimpleName();
    }

    private static int dp(Context c, int v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    // LayoutParams alias used by dialogButton signature
    private abstract static class LayoutParams { private LayoutParams() {} }
}
