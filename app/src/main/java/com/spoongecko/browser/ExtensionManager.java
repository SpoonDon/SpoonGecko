package com.spoongecko.browser;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.Dialog;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;

import org.json.JSONArray;
import org.mozilla.geckoview.AllowOrDeny;
import org.mozilla.geckoview.ContentBlocking;
import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoRuntimeSettings;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.WebExtension;
import org.mozilla.geckoview.WebExtensionController;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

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

    /** Implemented by MainActivity: how the manager opens, focuses, and closes tabs for extensions. */
    public interface Host {
        GeckoSession openExtensionTab(String url, boolean active);
        boolean activateExtensionTab(GeckoSession session);
        boolean closeExtensionTab(GeckoSession session);
        void openExternalUri(String uri);
        default void onRuntimeShutdown() {}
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
    private static final String KEY_GECKO_YAML_SIG = "gecko_yaml_sig";
    private static final String UNIQUE_WORK_NAME = "spoongecko-extension-updates";
    private static final long STARTUP_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L;
    private static final long BACKGROUND_CHECK_PERIOD_HOURS = 12L;
    private static final long PER_EXT_UPDATE_TIMEOUT_MS = 25_000L;
    private static final long TEMP_XPI_MAX_AGE_MS = 60L * 60L * 1000L;

    private static final ExtensionManager INSTANCE = new ExtensionManager();

    public static ExtensionManager get() { return INSTANCE; }

    private ExtensionManager() {}

    static final String DROP_HELPER_ID = "dragdrop@spoongecko.internal";
    private static final String DROP_HELPER_ASSET = "resource://android/assets/dragdrop/";
    static final String DROP_HELPER_PORT = "spoongeckoDrop";

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, WebExtension> installed = new LinkedHashMap<>();
    private final Map<String, WebExtension.Action> toolbarActions = new LinkedHashMap<>();
    private final Map<String, WebExtension.Action> defaultBrowserActions = new LinkedHashMap<>();
    private final Map<String, WebExtension.Action> defaultPageActions = new LinkedHashMap<>();
    private final Map<GeckoSession, Map<String, WebExtension.Action>> sessionBrowserActions = new WeakHashMap<>();
    private final Map<GeckoSession, Map<String, WebExtension.Action>> sessionPageActions = new WeakHashMap<>();
    private final Set<GeckoSession> trackedSessions = Collections.newSetFromMap(new WeakHashMap<>());
    private final AtomicInteger nextExtDownloadId = new AtomicInteger(1);
    private final Map<Activity, List<Dialog>> dialogsByActivity = new HashMap<>();
    private final List<Listener> listeners = new ArrayList<>();
    private final Map<GeckoSession, WebExtension.MessageDelegate> dropDelegates = new WeakHashMap<>();

    private final ExtensionBackup backup = new ExtensionBackup(this);
    private final ExtensionToolbar toolbar = new ExtensionToolbar(this, main);
    private final ExtensionSubscriptions subscriptions = new ExtensionSubscriptions(this, main);

    private Context appContext;
    private GeckoRuntime runtime;
    private WebExtensionController controller;
    private WebExtension dropHelperExtension;
    private boolean installingDropHelper = false;
    private boolean staleTempXpiCleaned = false;
    private boolean updateCheckInProgress = false;
    private boolean updateCheckSilent = false;
    private int updateCheckGeneration = 0;
    private final List<UpdateSummaryCallback> pendingUpdateCallbacks = new ArrayList<>();
    private Host host;
    private Activity currentActivity;
    private GeckoSession activeSession;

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
                    .trustedRecursiveResolverMode(BrowserSettings.effectiveTrrMode(app))
                    .lowMemoryDetection(BrowserSettings.getRamPersistenceMode(app)
                            == BrowserSettings.RamPersistenceMode.BATTERY_SAVER)
                    .remoteDebuggingEnabled(false)
                    // --- WebExtensions ---
                    .extensionsWebAPIEnabled(true)   // AMO pages may trigger installs
                    .extensionsProcessEnabled(true)  // run extensions in their own process
                    .enterpriseRootsEnabled(true)    // trust root CAs from Android's OS store
                    .loginAutofillEnabled(BrowserSettings.isPasswordAutofillEnabled(app))
                    .configFilePath(getGeckoRuntimeConfig(app))
                    .build();
            em.runtime = GeckoRuntime.create(app, settings);
            em.appContext = app;
            em.runtime.setDelegate(em::handleRuntimeShutdown);
            em.runtime.setAutocompleteStorageDelegate(PasswordAutocompleteDelegate.get(app));
            BrowserSettings.applyDnsPrefs(app);
            BrowserSettings.applyAutoplayPrefs(app);
            BrowserSettings.applyRamPersistencePrefs(app);
        }
        return em.runtime;
    }

    public static synchronized boolean isRuntimeCreated() {
        return INSTANCE.runtime != null;
    }

    private void handleRuntimeShutdown() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post(this::handleRuntimeShutdown);
            return;
        }
        final Context ctx;
        final Host callbackHost;
        synchronized (ExtensionManager.class) {
            if (runtime == null) return;
            Log.e(TAG, "GeckoRuntime shut down unexpectedly; resetting runtime state");
            runtime = null;
            controller = null;
            dropHelperExtension = null;
            installingDropHelper = false;
            ctx = appContext;
            callbackHost = host;
        }
        updateCheckInProgress = false;
        updateCheckSilent = false;
        updateCheckGeneration++;
        final List<UpdateSummaryCallback> callbacks = new ArrayList<>(pendingUpdateCallbacks);
        pendingUpdateCallbacks.clear();
        for (UpdateSummaryCallback cb : callbacks) {
            if (cb != null) cb.onUpdateCheckFinished(0, 0, 0);
        }
        toolbar.dismissExtensionMenu();
        toolbar.dismissActiveActionPopup();
        installed.clear();
        toolbarActions.clear();
        defaultBrowserActions.clear();
        defaultPageActions.clear();
        sessionBrowserActions.clear();
        sessionPageActions.clear();
        trackedSessions.clear();
        dropDelegates.clear();
        if (ctx != null) {
            RamKeepAliveService.stop(ctx);
        }
        if (callbackHost != null) {
            callbackHost.onRuntimeShutdown();
        }
    }

    /**
     * Writes geckoview.yaml into the cache dir on startup so Gecko reads
     * upload-picker and runtime preferences before any page loads.
     * Returns the file path, or null if it could not be written.
     */
    private static String getGeckoRuntimeConfig(Context context) {
        final File dir = new File(context.getCacheDir(), "gecko-config");
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory()) {
            Log.w(TAG, "could not create " + dir);
            return null;
        }
        final File yaml = new File(dir, "geckoview.yaml");
        final BrowserSettings.AutoplayPolicy autoplayPolicy =
                BrowserSettings.getAutoplayPolicy(context);
        final int autoplayDefault;
        final int blockingPolicy;
        final boolean blockUntilForeground;
        switch (autoplayPolicy) {
            case ALLOW_ALL:
                autoplayDefault = 0;
                blockingPolicy = 0;
                blockUntilForeground = false;
                break;
            case BLOCK_ALL:
                autoplayDefault = 5;
                blockingPolicy = 1;
                blockUntilForeground = true;
                break;
            case ALLOW_MUTED:
            default:
                autoplayDefault = 1;
                blockingPolicy = 1;
                blockUntilForeground = true;
                break;
        }
        final BrowserSettings.RamPersistenceMode ramMode =
                BrowserSettings.getRamPersistenceMode(context);
        final boolean unloadOnLowMem = ramMode != BrowserSettings.RamPersistenceMode.AGGRESSIVE;
        final int maxTotalViewers = ramMode == BrowserSettings.RamPersistenceMode.BATTERY_SAVER ? 2 : -1;
        final int maxEntries = ramMode == BrowserSettings.RamPersistenceMode.BATTERY_SAVER ? 25 : 50;
        final String yamlSig = "v5_" + autoplayPolicy.key + "_" + ramMode.key;
        final SharedPreferences yamlPrefs = context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        if (yaml.isFile() && yaml.length() > 0L
                && yamlSig.equals(yamlPrefs.getString(KEY_GECKO_YAML_SIG, ""))) {
            return yaml.getAbsolutePath();
        }
        try (java.io.FileWriter w = new java.io.FileWriter(yaml, false)) {
            w.write("prefs:\n"
                    + "  browser.disable_pickers_background_tabs: false\n"
                    + "  browser.zoom.siteSpecific: false\n"
                    + "  browser.zoom.updateBackgroundTabs: false\n"
                    + "  browser.tabs.unloadOnLowMemory: " + unloadOnLowMem + "\n"
                    + "  browser.sessionhistory.max_total_viewers: " + maxTotalViewers + "\n"
                    + "  browser.sessionhistory.max_entries: " + maxEntries + "\n"
                    + "  media.suspend-background-video.enabled: true\n"
                    + "  media.suspend-background-video.delay-ms: 3000\n"
                    + "  media.autoplay.default: " + autoplayDefault + "\n"
                    + "  media.block-autoplay-until-in-foreground: " + blockUntilForeground + "\n"
                    + "  media.autoplay.blocking_policy: " + blockingPolicy + "\n"
                    + "  datareporting.policy.dataSubmissionEnabled: false\n"
                    + "  datareporting.healthreport.uploadEnabled: false\n"
                    + "  toolkit.telemetry.enabled: false\n"
                    + "  toolkit.telemetry.unified: false\n"
                    + "  toolkit.telemetry.archive.enabled: false\n"
                    + "  toolkit.telemetry.bhrPing.enabled: false\n"
                    + "  toolkit.telemetry.firstShutdownPing.enabled: false\n"
                    + "  toolkit.telemetry.newProfilePing.enabled: false\n"
                    + "  toolkit.telemetry.shutdownPingSender.enabled: false\n"
                    + "  toolkit.telemetry.updatePing.enabled: false\n"
                    + "  toolkit.telemetry.server: \"\"\n"
                    + "  toolkit.telemetry.user_characteristics_ping.opt-out: true\n"
                    + "  app.normandy.enabled: false\n"
                    + "  app.shield.optoutstudies.enabled: false\n"
                    + "  browser.discovery.enabled: false\n"
                    + "  browser.ping-centre.telemetry: false\n"
                    + "  breakpad.reportURL: \"\"\n");
        } catch (Exception e) {
            Log.w(TAG, "could not write " + yaml, e);
            return null;
        }
        yamlPrefs.edit().putString(KEY_GECKO_YAML_SIG, yamlSig).apply();
        return yaml.getAbsolutePath();
    }

    /** Idempotent: registers all delegates and refreshes the extension list. */
    public synchronized void initialize(Context context) {
        initialize(context, true);
    }

    /** Same as {@link #initialize(Context)}, optionally skipping WorkManager rescheduling. */
    public synchronized void initialize(Context context, boolean scheduleUpdates) {
        if (appContext == null) appContext = context.getApplicationContext();
        if (!staleTempXpiCleaned) {
            staleTempXpiCleaned = true;
            cleanStaleTempXpis(appContext);
        }
        if (controller == null) {
            controller = ensureRuntime(appContext).getWebExtensionController();
            controller.setPromptDelegate(promptDelegate);
            controller.setAddonManagerDelegate(addonManagerDelegate);
            controller.setExtensionProcessDelegate(extensionProcessDelegate);
        }
        ensureDropHelperInstalled();
        refresh();
        if (scheduleUpdates) {
            applyAutoUpdateSchedule();
        }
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
                    allowDropHelperInPrivateBrowsing(c, ext);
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

    private void allowDropHelperInPrivateBrowsing(WebExtensionController c, WebExtension ext) {
        if (c == null || ext == null) return;
        if (ext.metaData != null && ext.metaData.allowedInPrivateBrowsing) return;
        try {
            c.setAllowedInPrivateBrowsing(ext, true).accept(updated -> {
                if (updated != null) {
                    dropHelperExtension = updated;
                    attachPendingDropDelegates();
                }
            }, error -> Log.w(TAG, "allowing dragdrop extension in private browsing failed", error));
        } catch (RuntimeException e) {
            Log.w(TAG, "setAllowedInPrivateBrowsing for dragdrop failed", e);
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

    public void addListener(Listener l) {
        if (l != null && !listeners.contains(l)) listeners.add(l);
    }

    public void removeListener(Listener l) { listeners.remove(l); }

    public List<WebExtension> getInstalled() { return new ArrayList<>(installed.values()); }

    public WebExtension find(String id) { return id != null ? installed.get(id) : null; }

    /** Re-reads the extension list from GeckoView and re-attaches delegates. */
    public void refresh() {
        final WebExtensionController c = controller;
        if (c == null) return;
        c.list().accept(extensions -> runOnMain(() -> {
            installed.clear();
            if (extensions != null) {
                for (WebExtension ext : extensions) {
                    if (ext == null) continue;
                    if (DROP_HELPER_ID.equals(ext.id)) {
                        dropHelperExtension = ext;
                        attachPendingDropDelegates();
                        allowDropHelperInPrivateBrowsing(c, ext);
                        continue;
                    }
                    installed.put(ext.id, ext);
                    attachDelegates(ext);
                }
            }
            pruneRemovedExtensionActions();
            syncToolbarActionsForActiveSession();
            if (activeSession != null && activeSession.isOpen()) {
                try {
                    c.setTabActive(activeSession, true);
                } catch (Exception e) {
                    Log.w(TAG, "setTabActive sync in refresh failed", e);
                }
            }
            rebuildToolbar();
            notifyListeners();
        }), error -> Log.w(TAG, "listing extensions failed", error));
    }

    public void registerTabSession(GeckoSession session) {
        if (session == null) return;
        trackedSessions.add(session);
        for (WebExtension ext : new ArrayList<>(installed.values())) {
            attachSessionDelegates(session, ext);
        }
    }

    public void unregisterTabSession(GeckoSession session) {
        if (session == null) return;
        trackedSessions.remove(session);
        sessionBrowserActions.remove(session);
        sessionPageActions.remove(session);
        if (session == activeSession) {
            syncToolbarActionsForActiveSession();
            rebuildToolbar();
        }
    }

    void attachDelegates(WebExtension ext) {
        if (ext == null) return;
        try {
            ext.setTabDelegate(tabDelegate);
            ext.setActionDelegate(actionDelegate);
            ext.setDownloadDelegate(downloadDelegate);
        } catch (Exception e) {
            Log.w(TAG, "attachDelegates failed for " + ext.id, e);
        }
        for (GeckoSession session : new ArrayList<>(trackedSessions)) {
            if (session != null) {
                attachSessionDelegates(session, ext);
            }
        }
    }

    private void attachSessionDelegates(GeckoSession session, WebExtension ext) {
        if (session == null || ext == null || DROP_HELPER_ID.equals(ext.id)) return;
        try {
            final WebExtension.SessionController sc = session.getWebExtensionController();
            sc.setTabDelegate(ext, sessionTabDelegate);
            sc.setActionDelegate(ext, actionDelegate);
        } catch (Exception e) {
            Log.w(TAG, "attachSessionDelegates failed for " + ext.id, e);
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
        if (trimmed.isEmpty() || hasControlOrWhitespace(trimmed)) return false;
        final Uri parsed = Uri.parse(trimmed);
        final String scheme = parsed.getScheme();
        if (scheme == null) return false;
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) return false;
        if (parsed.getUserInfo() != null && !parsed.getUserInfo().isEmpty()) return false;
        final String host = parsed.getHost();
        return host != null && !host.trim().isEmpty();
    }

    public static boolean isHttpsUrl(String url) {
        if (url == null) return false;
        final String trimmed = url.trim();
        if (trimmed.isEmpty() || hasControlOrWhitespace(trimmed)) return false;
        final Uri parsed = Uri.parse(trimmed);
        final String scheme = parsed.getScheme();
        if (!"https".equalsIgnoreCase(scheme)) return false;
        if (parsed.getUserInfo() != null && !parsed.getUserInfo().isEmpty()) return false;
        final String host = parsed.getHost();
        return host != null && !host.trim().isEmpty();
    }

    public static boolean isAllowedExtensionTabUrl(String url, boolean allowAboutBlank) {
        if (url == null) return false;
        final String trimmed = url.trim();
        if (trimmed.isEmpty() || hasControlOrWhitespace(trimmed)) return false;
        if (allowAboutBlank && "about:blank".equalsIgnoreCase(trimmed)) {
            return true;
        }
        final String scheme = ExtensionToolbar.uriScheme(trimmed);
        if (scheme == null) return false;
        if ("https".equals(scheme) || "http".equals(scheme)) {
            final Uri parsed = Uri.parse(trimmed);
            if (parsed.getUserInfo() != null && !parsed.getUserInfo().isEmpty()) return false;
            final String host = parsed.getHost();
            return host != null && !host.trim().isEmpty();
        }
        return "moz-extension".equals(scheme) || "extension".equals(scheme);
    }

    private static boolean hasControlOrWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            final char c = s.charAt(i);
            if (c <= 0x20 || c == 0x7F) return true;
        }
        return false;
    }

    static String normalizeHttpsInstallUrl(String url) {
        if (url == null) return null;
        String trimmed = url.trim();
        if (trimmed.regionMatches(true, 0, "http://addons.mozilla.org/", 0, 26)) {
            trimmed = "https://" + trimmed.substring(7);
        }
        return isHttpsUrl(trimmed) ? trimmed : null;
    }

    private static void deleteTempXpi(File xpi) {
        if (xpi == null || !xpi.exists()) return;
        if (!xpi.delete()) {
            Log.w(TAG, "failed to delete temporary xpi: " + xpi.getName());
        }
    }

    private static void cleanStaleTempXpis(Context context) {
        if (context == null) return;
        final File cacheDir = context.getCacheDir();
        if (cacheDir == null || !cacheDir.isDirectory()) return;
        final File[] files = cacheDir.listFiles();
        if (files == null) return;
        final long cutoff = System.currentTimeMillis() - TEMP_XPI_MAX_AGE_MS;
        for (File f : files) {
            if (f != null && f.isFile()) {
                final String name = f.getName();
                if (name.startsWith("ext-") && name.endsWith(".xpi") && f.lastModified() < cutoff) {
                    deleteTempXpi(f);
                }
            }
        }
    }

    public void installFromUrl(String url, GeckoResult.Consumer<WebExtension> onDone) {
        if (controller == null || url == null || url.trim().isEmpty()) {
            if (onDone != null) onDone.accept(null);
            return;
        }
        final String target = normalizeHttpsInstallUrl(url);
        if (target == null) {
            toast("Only https:// extension URLs are supported");
            if (onDone != null) onDone.accept(null);
            return;
        }
        controller.install(target, WebExtensionController.INSTALLATION_METHOD_MANAGER)
                .accept(ext -> {
                    if (ext != null) {
                        backup.recordInstallUrl(ext.id, target);
                        attachDelegates(ext);
                    }
                    if (onDone != null) onDone.accept(ext);
                }, error -> {
                    Log.w(TAG, "extension install from url failed: " + installErrorText(error));
                    toast("Install failed: " + installErrorText(error));
                    if (onDone != null) onDone.accept(null);
                });
    }

    /** Installs a local .xpi copied into the app cache dir (file:// install). */
    public void installFromFile(File xpi, GeckoResult.Consumer<WebExtension> onDone) {
        if (controller == null || xpi == null || !xpi.exists()) {
            deleteTempXpi(xpi);
            if (onDone != null) onDone.accept(null);
            return;
        }
        final String uri = Uri.fromFile(xpi).toString();
        controller.install(uri, WebExtensionController.INSTALLATION_METHOD_FROM_FILE)
                .accept(ext -> {
                    if (ext != null) attachDelegates(ext);
                    deleteTempXpi(xpi);
                    if (onDone != null) onDone.accept(ext);
                }, error -> {
                    Log.w(TAG, "extension install from file failed: " + installErrorText(error));
                    toast("Install failed: " + installErrorText(error));
                    deleteTempXpi(xpi);
                    if (onDone != null) onDone.accept(null);
                });
    }

    /** Turns an extension on/off (persisted by GeckoView across restarts). */
    public void setExtensionEnabled(WebExtension ext, boolean enabled,
                                    GeckoResult.Consumer<WebExtension> onDone) {
        if (controller == null || ext == null) {
            if (onDone != null) onDone.accept(null);
            return;
        }
        GeckoResult<WebExtension> op = enabled
                ? controller.enable(ext, WebExtensionController.EnableSource.USER)
                : controller.disable(ext, WebExtensionController.EnableSource.USER);
        op.accept(updated -> {
            if (updated != null) {
                installed.put(updated.id, updated);
                attachDelegates(updated);
            }
            syncToolbarActionsForActiveSession();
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

    /** Allows/disallows an extension in Private/Incognito tabs. */
    public void setAllowedInPrivateBrowsing(WebExtension ext, boolean allowed,
                                            GeckoResult.Consumer<WebExtension> onDone) {
        if (controller == null || ext == null) {
            if (onDone != null) onDone.accept(null);
            return;
        }
        controller.setAllowedInPrivateBrowsing(ext, allowed).accept(updated -> {
            if (updated != null) {
                installed.put(updated.id, updated);
                attachDelegates(updated);
            }
            syncToolbarActionsForActiveSession();
            rebuildToolbar();
            notifyListeners();
            if (onDone != null) onDone.accept(updated);
        }, error -> {
            Log.w(TAG, "setAllowedInPrivateBrowsing failed", error);
            toast("Could not change private browsing setting");
            notifyListeners();
            if (onDone != null) onDone.accept(null);
        });
    }

    public void uninstall(WebExtension ext, GeckoResult.Consumer<Void> onDone) {
        if (controller == null || ext == null) {
            if (onDone != null) onDone.accept(null);
            return;
        }
        controller.uninstall(ext).accept(v -> {
            removeExtensionState(ext.id);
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
        if (controller == null || ext == null) {
            if (onDone != null) onDone.accept(null);
            return;
        }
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

    public boolean isUpdateCheckInProgress() {
        return updateCheckInProgress;
    }

    /** Checks every installed extension for updates, one after another. */
    public void checkForUpdatesAll(final UpdateSummaryCallback callback) {
        checkForUpdatesAll(callback, false);
    }

    /** Same as {@link #checkForUpdatesAll(UpdateSummaryCallback)}; suppresses per-extension toasts when {@code silent}. */
    public void checkForUpdatesAll(final UpdateSummaryCallback callback, final boolean silent) {
        runOnMain(() -> {
            final WebExtensionController c = controller;
            if (c == null) {
                if (callback != null) callback.onUpdateCheckFinished(0, 0, 0);
                return;
            }
            if (callback != null) pendingUpdateCallbacks.add(callback);
            if (!silent) updateCheckSilent = false;
            if (updateCheckInProgress) return;
            updateCheckInProgress = true;
            updateCheckSilent = silent;
            final int gen = ++updateCheckGeneration;
            c.list().accept(extensions -> {
                if (gen != updateCheckGeneration) return;
                final List<WebExtension> snapshot = new ArrayList<>();
                if (extensions != null) {
                    for (WebExtension ext : extensions) {
                        if (ext != null && !ext.isBuiltIn && !DROP_HELPER_ID.equals(ext.id)) {
                            snapshot.add(ext);
                        }
                    }
                }
                updateNext(c, snapshot, 0, 0, 0, gen);
            }, error -> {
                if (gen != updateCheckGeneration) return;
                Log.w(TAG, "listing extensions for update failed", error);
                finishUpdateCheck(0, 0, 0);
            });
        });
    }

    private void updateNext(final WebExtensionController c, final List<WebExtension> list,
                            final int index, final int updated, final int failed, final int gen) {
        if (gen != updateCheckGeneration) return;
        if (index >= list.size()) {
            final boolean allFailed = !list.isEmpty() && updated == 0 && failed >= list.size();
            if (appContext != null && !allFailed) {
                prefs().edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply();
            }
            refresh();   // also notifies listeners
            finishUpdateCheck(updated, failed, list.size());
            return;
        }
        final WebExtension ext = list.get(index);
        if (ext == null || ext.isBuiltIn) {
            updateNext(c, list, index + 1, updated, failed, gen);
            return;
        }
        final boolean[] settled = {false};
        final Runnable timeout = () -> {
            if (settled[0] || gen != updateCheckGeneration) return;
            settled[0] = true;
            Log.w(TAG, "update timed out for " + ext.id);
            updateNext(c, list, index + 1, updated, failed + 1, gen);
        };
        main.postDelayed(timeout, PER_EXT_UPDATE_TIMEOUT_MS);
        try {
            c.update(ext).accept(res -> {
                if (settled[0] || gen != updateCheckGeneration) return;
                settled[0] = true;
                main.removeCallbacks(timeout);
                if (res != null) {
                    attachDelegates(res);
                    if (!updateCheckSilent) {
                        toast(displayName(res) + " updated" + versionSuffix(res));
                    }
                }
                updateNext(c, list, index + 1, res != null ? updated + 1 : updated, failed, gen);
            }, error -> {
                if (settled[0] || gen != updateCheckGeneration) return;
                settled[0] = true;
                main.removeCallbacks(timeout);
                Log.w(TAG, "update failed for " + ext.id, error);
                updateNext(c, list, index + 1, updated, failed + 1, gen);
            });
        } catch (Exception e) {
            if (!settled[0] && gen == updateCheckGeneration) {
                settled[0] = true;
                main.removeCallbacks(timeout);
                Log.w(TAG, "update call failed for " + ext.id, e);
                updateNext(c, list, index + 1, updated, failed + 1, gen);
            }
        }
    }

    private void finishUpdateCheck(int updated, int failed, int checked) {
        updateCheckInProgress = false;
        updateCheckSilent = false;
        final List<UpdateSummaryCallback> callbacks = new ArrayList<>(pendingUpdateCallbacks);
        pendingUpdateCallbacks.clear();
        for (UpdateSummaryCallback cb : callbacks) {
            if (cb != null) {
                try { cb.onUpdateCheckFinished(updated, failed, checked); } catch (Exception ignored) {}
            }
        }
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
            if (controller != null) checkForUpdatesAll(null, true);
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
                Constraints constraints = new Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build();
                PeriodicWorkRequest request = new PeriodicWorkRequest.Builder(
                        ExtensionUpdateWorker.class,
                        BACKGROUND_CHECK_PERIOD_HOURS, TimeUnit.HOURS)
                        .setConstraints(constraints)
                        .build();
                wm.enqueueUniquePeriodicWork(UNIQUE_WORK_NAME,
                        ExistingPeriodicWorkPolicy.UPDATE, request);
            } else {
                wm.cancelUniqueWork(UNIQUE_WORK_NAME);
            }
        } catch (Exception e) {
            Log.w(TAG, "scheduling extension updates failed", e);
        }
    }

    // ------------------------------------------------------------------
    // Backup / restore (delegated to ExtensionBackup)
    // ------------------------------------------------------------------

    /** Serialises the installed set (id, name, version, url, enabled) to JSON. */
    public String buildBackupJson() {
        return backup.buildBackupJson(installed);
    }

    /** Where to re-download this extension from (recorded URL first, then AMO). */
    public String getInstallUrl(WebExtension ext) {
        return backup.getInstallUrl(ext);
    }

    /** Reinstalls the extensions from a backup, restoring the enabled state. */
    public void restoreFromBackup(final JSONArray entries, final RestoreSummaryCallback callback) {
        backup.restoreFromBackup(installed, entries, callback);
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
            if (!isUiAvailable(activity) || isActiveContextIncognitoLocked(activity)) {
                // Nothing can be shown (e.g. background install attempt or locked incognito):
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
            if (!isUiAvailable(activity) || isActiveContextIncognitoLocked(activity)) {
                return GeckoResult.deny();
            }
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
            if (!isUiAvailable(activity) || isActiveContextIncognitoLocked(activity)) {
                return GeckoResult.deny();
            }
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
            if (ext != null) removeExtensionState(ext.id);
            rebuildToolbar();
            notifyListeners();
        }
        @Override public void onOptionalPermissionsChanged(WebExtension ext) { refresh(); }
    };

    /** Extension process crashed too often — offer to re-enable it. */
    private final WebExtensionController.ExtensionProcessDelegate extensionProcessDelegate =
            new WebExtensionController.ExtensionProcessDelegate() {
        @Override public void onDisabledProcessSpawning() {
            runOnMain(() -> {
                Activity activity = currentActivity;
                if (!isUiAvailable(activity)) {
                    activity = MainActivity.getTopActiveWindow();
                }
                if (!isUiAvailable(activity) || controller == null) return;
                LinearLayout content = dialogContent(activity, 20);
                TextView title = new TextView(activity);
                title.setText("Extensions disabled");
                title.setTextColor(0xFFFFFFFF);
                title.setTextSize(17);
                title.setTypeface(title.getTypeface(), Typeface.BOLD);
                title.setGravity(Gravity.CENTER);
                content.addView(title);
                TextView msg = new TextView(activity);
                msg.setText("The extension process was disabled after repeated crashes. "
                        + "Re-enable extensions?");
                msg.setTextColor(0xB3FFFFFF);
                msg.setTextSize(13);
                msg.setPadding(0, dp(activity, 8), 0, 0);
                content.addView(msg);

                TextView reenable = dialogButton(activity, "Re-enable", false);
                TextView keep = dialogButton(activity, "Keep disabled", true);
                LinearLayout row = new LinearLayout(activity);
                row.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, dp(activity, 48), 1f);
                lp1.topMargin = dp(activity, 12);
                lp1.setMarginEnd(dp(activity, 4));
                LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, dp(activity, 48), 1f);
                lp2.topMargin = dp(activity, 12);
                lp2.setMarginStart(dp(activity, 4));
                row.addView(reenable, lp1);
                row.addView(keep, lp2);
                content.addView(row);

                final Dialog dialog = glassDialog(activity, content);
                if (dialog == null) return;
                reenable.setOnClickListener(v -> {
                    dialog.dismiss();
                    try { controller.enableExtensionProcessSpawning(); } catch (Exception ignored) {}
                });
                keep.setOnClickListener(v -> dialog.dismiss());
            });
        }
    };

    /** Extensions that open tabs (browser.tabs.create) or their options page. */
    private final WebExtension.TabDelegate tabDelegate = new WebExtension.TabDelegate() {
        @Override
        public GeckoResult<GeckoSession> onNewTab(WebExtension extension,
                                                  WebExtension.CreateTabDetails details) {
            final String url = details != null && details.url != null ? details.url.trim() : null;
            if (url != null && !url.isEmpty() && !isAllowedExtensionTabUrl(url, true)) {
                return null;
            }
            GeckoSession session = null;
            Host h = host;
            if (h != null) {
                final boolean active = details == null || details.active == null || details.active;
                try { session = h.openExtensionTab(url, active); } catch (Exception e) {
                    Log.w(TAG, "openExtensionTab failed", e);
                }
            }
            // [FIX] GeckoView opens the returned session itself and refuses one that is already
            // open ("Must use an unopened GeckoSession instance"), so null when no window can show
            // the tab.
            return session != null ? GeckoResult.fromValue(session) : null;
        }

        @Override
        public void onOpenOptionsPage(WebExtension extension) {
            if (extension == null) return;
            String url = extension.metaData != null ? extension.metaData.optionsPageUrl : null;
            if (isAllowedExtensionTabUrl(url, false)) openInBrowserTab(url);
        }
    };

    /** Extensions that update or close existing tabs (browser.tabs.update / tabs.remove). */
    private final WebExtension.SessionTabDelegate sessionTabDelegate = new WebExtension.SessionTabDelegate() {
        @Override
        public GeckoResult<AllowOrDeny> onUpdateTab(WebExtension extension,
                                                    GeckoSession session,
                                                    WebExtension.UpdateTabDetails details) {
            final GeckoResult<AllowOrDeny> result = new GeckoResult<>();
            runOnMain(() -> {
                if (session == null || details == null) {
                    result.complete(AllowOrDeny.DENY);
                    return;
                }
                if (details.url != null && !details.url.trim().isEmpty()
                        && !isAllowedExtensionTabUrl(details.url, true)) {
                    result.complete(AllowOrDeny.DENY);
                    return;
                }
                try {
                    if (details.url != null && !details.url.trim().isEmpty()) {
                        session.loadUri(details.url.trim());
                    }
                    if (Boolean.TRUE.equals(details.active)) {
                        final Host h = host;
                        if (h != null) h.activateExtensionTab(session);
                    }
                    result.complete(AllowOrDeny.ALLOW);
                } catch (Exception e) {
                    Log.w(TAG, "onUpdateTab failed", e);
                    result.complete(AllowOrDeny.DENY);
                }
            });
            return result;
        }

        @Override
        public GeckoResult<AllowOrDeny> onCloseTab(WebExtension extension, GeckoSession session) {
            final GeckoResult<AllowOrDeny> result = new GeckoResult<>();
            runOnMain(() -> {
                final Host h = host;
                boolean closed = false;
                if (h != null && session != null) {
                    try { closed = h.closeExtensionTab(session); } catch (Exception e) {
                        Log.w(TAG, "closeExtensionTab failed", e);
                    }
                }
                result.complete(closed ? AllowOrDeny.ALLOW : AllowOrDeny.DENY);
            });
            return result;
        }
    };

    /** Toolbar buttons + popups for browser/page actions. */
    private final WebExtension.ActionDelegate actionDelegate = new WebExtension.ActionDelegate() {
        @Override
        public void onBrowserAction(WebExtension extension, GeckoSession session,
                                    WebExtension.Action action) {
            if (extension == null || action == null) return;
            if (session == null) {
                defaultBrowserActions.put(extension.id, action);
            } else {
                Map<String, WebExtension.Action> perTab = sessionBrowserActions.get(session);
                if (perTab == null) {
                    perTab = new LinkedHashMap<>();
                    sessionBrowserActions.put(session, perTab);
                }
                perTab.put(extension.id, action);
            }
            syncToolbarActionsForActiveSession();
            rebuildToolbar();
        }

        @Override
        public void onPageAction(WebExtension extension, GeckoSession session,
                                 WebExtension.Action action) {
            if (extension == null || action == null) return;
            if (session == null) {
                defaultPageActions.put(extension.id, action);
            } else {
                Map<String, WebExtension.Action> perTab = sessionPageActions.get(session);
                if (perTab == null) {
                    perTab = new LinkedHashMap<>();
                    sessionPageActions.put(session, perTab);
                }
                perTab.put(extension.id, action);
            }
            syncToolbarActionsForActiveSession();
            rebuildToolbar();
        }

        @Override
        public GeckoResult<GeckoSession> onTogglePopup(WebExtension extension,
                                                       WebExtension.Action action) {
            return toolbar.toggleActionPopup(extension, action);
        }

        @Override
        public GeckoResult<GeckoSession> onOpenPopup(WebExtension extension,
                                                     WebExtension.Action action) {
            return toolbar.openActionPopup(extension, action);
        }
    };

    /** Extension-initiated downloads (browser.downloads.download). */
    private final WebExtension.DownloadDelegate downloadDelegate = new WebExtension.DownloadDelegate() {
        @Override
        public GeckoResult<WebExtension.DownloadInitData> onDownload(
                WebExtension extension, WebExtension.DownloadRequest request) {
            final GeckoResult<WebExtension.DownloadInitData> result = new GeckoResult<>();
            runOnMain(() -> {
                final WebExtensionController c = controller;
                final Context ctx = appContext;
                final String rawUri = (request != null && request.request != null)
                        ? request.request.uri : null;
                if (c == null || ctx == null || rawUri == null || !isHttpUrl(rawUri)) {
                    result.completeExceptionally(new IllegalArgumentException("Invalid download request"));
                    return;
                }
                try {
                    final boolean isPrivate = isActiveContextPrivate();
                    final int gvId = nextExtDownloadId.getAndIncrement();
                    final WebExtension.Download gvDownload = c.createDownload(gvId);
                    final DownloadEngine engine = DownloadEngine.get(ctx);
                    final DownloadRequest dlReq = DownloadRequest.forWebExtension(request, isPrivate);
                    final boolean[] ready = {false};
                    final DownloadEntry[] pendingSnapshot = {null};
                    final DownloadEngine.DownloadObserver observer = snapshot -> {
                        if (snapshot == null) return;
                        if (ready[0]) {
                            gvDownload.update(toExtensionDownloadInfo(snapshot));
                        } else {
                            pendingSnapshot[0] = snapshot;
                        }
                    };
                    final long engineId = engine.enqueue(runtime, dlReq, observer);
                    final DownloadEntry initial = engine.getEntry(engineId);
                    final WebExtension.Download.Info initInfo = toExtensionDownloadInfo(initial);
                    result.complete(new WebExtension.DownloadInitData(gvDownload, initInfo));
                    ready[0] = true;
                    if (pendingSnapshot[0] != null) {
                        gvDownload.update(toExtensionDownloadInfo(pendingSnapshot[0]));
                        pendingSnapshot[0] = null;
                    }
                } catch (Exception e) {
                    Log.w(TAG, "extension download failed", e);
                    result.completeExceptionally(e);
                }
            });
            return result;
        }
    };

    private static WebExtension.Download.Info toExtensionDownloadInfo(final DownloadEntry e) {
        return new WebExtension.Download.Info() {
            @Override public long bytesReceived() { return e != null ? e.bytesDone : 0L; }
            @Override public boolean canResume() { return e != null && e.canResume(); }
            @Override public Long endTime() {
                if (e == null) return null;
                return (e.status == DownloadEntry.Status.COMPLETED
                        || e.status == DownloadEntry.Status.FAILED
                        || e.status == DownloadEntry.Status.CANCELLED)
                        ? e.updatedAt : null;
            }
            @Override public Integer error() {
                if (e == null) return null;
                if (e.status == DownloadEntry.Status.CANCELLED) {
                    return WebExtension.Download.INTERRUPT_REASON_USER_CANCELED;
                }
                if (e.status == DownloadEntry.Status.FAILED) {
                    return WebExtension.Download.INTERRUPT_REASON_NETWORK_FAILED;
                }
                return null;
            }
            @Override public boolean fileExists() {
                return e != null && e.status == DownloadEntry.Status.COMPLETED;
            }
            @Override public String filename() {
                if (e == null) return "";
                if (e.localPath != null && !e.localPath.isEmpty()) return e.localPath;
                return e.fileName != null ? e.fileName : "";
            }
            @Override public long fileSize() {
                return (e != null && e.status == DownloadEntry.Status.COMPLETED) ? e.bytesDone : -1L;
            }
            @Override public String mime() {
                return e != null && e.mimeType != null ? e.mimeType : "";
            }
            @Override public boolean paused() {
                return e != null && e.status == DownloadEntry.Status.PAUSED;
            }
            @Override public String referrer() {
                return e != null && e.referrer != null ? e.referrer : "";
            }
            @Override public long startTime() {
                return e != null ? e.createdAt : System.currentTimeMillis();
            }
            @Override public int state() {
                if (e == null) return WebExtension.Download.STATE_INTERRUPTED;
                switch (e.status) {
                    case COMPLETED:
                        return WebExtension.Download.STATE_COMPLETE;
                    case FAILED:
                    case CANCELLED:
                        return WebExtension.Download.STATE_INTERRUPTED;
                    default:
                        return WebExtension.Download.STATE_IN_PROGRESS;
                }
            }
            @Override public long totalBytes() {
                return e != null ? e.totalBytes : -1L;
            }
        };
    }

    private void removeExtensionState(String id) {
        if (id == null) return;
        installed.remove(id);
        backup.removeInstallUrl(id);
        toolbarActions.remove(id);
        defaultBrowserActions.remove(id);
        defaultPageActions.remove(id);
        for (Map<String, WebExtension.Action> map : sessionBrowserActions.values()) {
            if (map != null) map.remove(id);
        }
        for (Map<String, WebExtension.Action> map : sessionPageActions.values()) {
            if (map != null) map.remove(id);
        }
        toolbar.dismissPopupIfMatching(id);
    }

    void pruneRemovedExtensionActions() {
        defaultBrowserActions.keySet().retainAll(installed.keySet());
        defaultPageActions.keySet().retainAll(installed.keySet());
        for (Map<String, WebExtension.Action> map : sessionBrowserActions.values()) {
            if (map != null) map.keySet().retainAll(installed.keySet());
        }
        for (Map<String, WebExtension.Action> map : sessionPageActions.values()) {
            if (map != null) map.keySet().retainAll(installed.keySet());
        }
    }

    private static WebExtension.Action resolveAction(WebExtension.Action perTab, WebExtension.Action def) {
        if (perTab != null && def != null) {
            try {
                return perTab.withDefault(def);
            } catch (IllegalArgumentException ignored) {
                return perTab;
            }
        }
        return perTab != null ? perTab : def;
    }

    private void syncToolbarActionsForActiveSession() {
        toolbarActions.clear();
        final Map<String, WebExtension.Action> tabBA =
                activeSession != null ? sessionBrowserActions.get(activeSession) : null;
        final Map<String, WebExtension.Action> tabPA =
                activeSession != null ? sessionPageActions.get(activeSession) : null;
        for (WebExtension ext : installed.values()) {
            if (ext == null) continue;
            if (ext.metaData != null && !ext.metaData.enabled) continue;
            final WebExtension.Action effBA = resolveAction(
                    tabBA != null ? tabBA.get(ext.id) : null,
                    defaultBrowserActions.get(ext.id));
            if (effBA != null) {
                toolbarActions.put(ext.id, effBA);
                continue;
            }
            final WebExtension.Action effPA = resolveAction(
                    tabPA != null ? tabPA.get(ext.id) : null,
                    defaultPageActions.get(ext.id));
            if (effPA != null && !Boolean.FALSE.equals(effPA.enabled)) {
                toolbarActions.put(ext.id, effPA);
            }
        }
    }

    // ------------------------------------------------------------------
    // Toolbar (delegated to ExtensionToolbar)
    // ------------------------------------------------------------------

    public void registerToolbar(LinearLayout container) {
        toolbar.registerToolbar(container);
    }

    public void attachToolbar(LinearLayout container) {
        toolbar.attachToolbar(container);
    }

    private void rebuildToolbar() {
        toolbar.rebuildToolbar();
    }

    public void dismissExtensionMenu() {
        toolbar.dismissExtensionMenu();
    }

    /** Notifies extensions about the active tab (tabs.onActivated). */
    public void setActiveSession(GeckoSession session) {
        updateActiveSession(session, false);
    }

    /** Re-asserts active tab state with GeckoView even if {@code session} matches the cached reference. */
    public void syncActiveSession(GeckoSession session) {
        updateActiveSession(session, true);
    }

    private void updateActiveSession(GeckoSession session, boolean force) {
        final GeckoSession old = activeSession;
        if (!force && old == session) return;
        activeSession = session;
        syncToolbarActionsForActiveSession();
        rebuildToolbar();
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
        if (session != null && (force || old != session) && session.isOpen()) {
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

    public void clearCurrentActivity(Activity a) {
        if (this.currentActivity == a) this.currentActivity = null;
        toolbar.clearPendingPopupActivity(a);
    }

    /** Dismiss any dialog owned by a dying activity (prevents window leaks). */
    public void onActivityDestroyed(Activity a) {
        List<Dialog> list = dialogsByActivity.remove(a);
        if (list != null) {
            for (Dialog d : list) {
                try { if (d.isShowing()) d.dismiss(); } catch (Exception ignored) {}
            }
        }
        if (currentActivity == a) currentActivity = null;
        toolbar.onActivityDestroyed(a);
    }

    static Activity findActivity(Context c) {
        while (c instanceof ContextWrapper) {
            if (c instanceof Activity) return (Activity) c;
            c = ((ContextWrapper) c).getBaseContext();
        }
        return c instanceof Activity ? (Activity) c : null;
    }

    /**
     * [P3] Tracks a dialog for its owning activity. Dismissed dialogs used to
     * stay in dialogsByActivity until the whole activity died; they are now
     * dropped as soon as they close. The optional runnable runs on dismiss.
     */
    void trackDialog(Activity owner, Dialog d, Runnable onDismiss) {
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

    static boolean isUiAvailable(Activity a) {
        return a != null && !a.isFinishing() && !a.isDestroyed();
    }

    Context getAppContext() { return appContext; }
    GeckoRuntime getRuntime() { return runtime; }
    WebExtensionController getController() { return controller; }
    Host getHost() { return host; }
    Activity getCurrentActivity() { return currentActivity; }
    Map<String, WebExtension> getInstalledMap() { return installed; }
    Map<String, WebExtension.Action> getToolbarActions() { return toolbarActions; }
    void setDropHelperExtension(WebExtension ext) { this.dropHelperExtension = ext; }

    /** Opens a URL in a browser tab (or externally for http/https when no browser is alive). */
    public void openInBrowserTab(String url) {
        if (!isAllowedExtensionTabUrl(url, true)) return;
        final String trimmed = url.trim();
        Host h = host;
        if (h != null) {
            h.openExtensionTab(trimmed, true);
        } else if (appContext != null) {
            try {
                final Intent intent = MainActivity.markInternalIntent(
                        new Intent(appContext, MainActivity.class)
                                .putExtra(MainActivity.EXTRA_INITIAL_URL, trimmed)
                                .putExtra(MainActivity.EXTRA_OPEN_MODE, MainActivity.OPEN_MODE_NEW_TAB)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                        | Intent.FLAG_ACTIVITY_CLEAR_TOP
                                        | Intent.FLAG_ACTIVITY_SINGLE_TOP));
                appContext.startActivity(intent);
            } catch (Exception e) {
                Log.w(TAG, "open url failed", e);
            }
        }
    }

    void runOnMain(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) r.run();
        else main.post(r);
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
        titleView.setTypeface(titleView.getTypeface(), Typeface.BOLD);
        titleView.setGravity(Gravity.CENTER);
        content.addView(titleView);

        TextView meta = new TextView(c);
        meta.setText(displayName(extension) + versionSuffix(extension));
        meta.setTextColor(0x99FFFFFF);
        meta.setTextSize(13);
        meta.setGravity(Gravity.CENTER);
        meta.setPadding(0, dp(c, 4), 0, dp(c, 8));
        content.addView(meta);

        final int[] maxPermHeight = {maxPermissionListHeight(activity)};
        final ScrollView[] permScrollRef = {null};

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
            header.setPadding(0, 0, 0, dp(c, 6));
            content.addView(header);

            final ScrollView permScroll = new ScrollView(c) {
                @Override
                protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                    final int maxH = maxPermHeight[0];
                    if (maxH > 0) {
                        final int mode = MeasureSpec.getMode(heightMeasureSpec);
                        final int size = MeasureSpec.getSize(heightMeasureSpec);
                        final int capped = (mode == MeasureSpec.UNSPECIFIED)
                                ? maxH : Math.min(size, maxH);
                        heightMeasureSpec = MeasureSpec.makeMeasureSpec(capped, MeasureSpec.AT_MOST);
                    }
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec);
                }
            };
            permScroll.setBackgroundResource(R.drawable.bg_glass_input);
            permScroll.setClipToOutline(true);
            permScroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
            permScroll.setVerticalScrollBarEnabled(true);
            permScroll.setScrollbarFadingEnabled(false);

            final LinearLayout permList = new LinearLayout(c);
            permList.setOrientation(LinearLayout.VERTICAL);
            permList.setPadding(dp(c, 12), dp(c, 10), dp(c, 12), dp(c, 10));
            for (int i = 0; i < all.length; i++) {
                TextView permRow = new TextView(c);
                permRow.setText("• " + all[i]);
                permRow.setTextColor(0xCCFFFFFF);
                permRow.setTextSize(13);
                permRow.setPadding(0, i == 0 ? 0 : dp(c, 4), 0, 0);
                permList.addView(permRow);
            }
            permScroll.addView(permList, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            content.addView(permScroll, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            permScrollRef[0] = permScroll;
        }

        TextView cancel = dialogButton(c, "Cancel", false);
        TextView confirm = dialogButton(c, verb, false);
        confirm.setTypeface(confirm.getTypeface(), Typeface.BOLD);
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, dp(c, 48), 1f);
        lp1.topMargin = dp(c, 12);
        lp1.setMarginEnd(dp(c, 4));
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, dp(c, 48), 1f);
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
        final Runnable onResize = permScrollRef[0] == null ? null : () -> {
            maxPermHeight[0] = maxPermissionListHeight(activity);
            permScrollRef[0].requestLayout();
        };
        final Dialog dialog = glassDialog(activity, content, () -> {
            if (!answered[0]) {
                answered[0] = true;
                outcome.onOutcome(false);
            }
        }, onResize);
        if (dialog == null) {
            answered[0] = true;
            outcome.onOutcome(false);
            return;
        }
        cancel.setOnClickListener(v -> {
            if (answered[0]) return;
            answered[0] = true;
            outcome.onOutcome(false);
            dialog.dismiss();
        });
        confirm.setOnClickListener(v -> {
            if (answered[0]) return;
            answered[0] = true;
            outcome.onOutcome(true);
            dialog.dismiss();
        });
    }

    private static int maxPermissionListHeight(Activity activity) {
        final int boundsH = DialogFit.visibleBounds(activity).height();
        final int winH = DialogFit.windowHeight(activity);
        final int availH = boundsH > 0 ? Math.min(boundsH, winH) : winH;
        return Math.max(dp(activity, 72), (int) (availH * 0.86f) - dp(activity, 200));
    }

    private LinearLayout dialogContent(Context c, int padDp) {
        LinearLayout content = new LinearLayout(c);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setBackgroundResource(R.drawable.bg_glass_dialog);
        content.setClipToOutline(true);
        int pad = dp(c, padDp);
        content.setPadding(pad, pad, pad, dp(c, 12));
        return content;
    }

    private TextView dialogButton(Context c, String label, boolean red) {
        TextView b = new TextView(c);
        b.setText(label);
        b.setTextColor(red ? 0xFFFF5E54 : 0xF5FFFFFF);
        b.setTextSize(14);
        b.setTypeface(b.getTypeface(), Typeface.BOLD);
        b.setGravity(Gravity.CENTER);
        b.setBackgroundResource(red ? R.drawable.bg_glass_button_red : R.drawable.bg_glass_button);
        b.setClickable(true);
        b.setFocusable(true);
        return b;
    }

    private Dialog glassDialog(Activity activity, View content) {
        return glassDialog(activity, content, null, null);
    }

    /** Same, and onDismiss runs whenever the dialog closes: a button, Back or a tap outside. */
    private Dialog glassDialog(Activity activity, View content, Runnable onDismiss, Runnable onResize) {
        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(content);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            dialog.getWindow().setDimAmount(0.7f);
            dialog.getWindow().setWindowAnimations(R.style.Animation_SpoonGecko_Dialog);
        }
        DialogFit.fitAndFollow(activity, dialog, 0.90f, 0f, onResize);
        try {
            dialog.show();
        } catch (android.view.WindowManager.BadTokenException | IllegalArgumentException e) {
            Log.w(TAG, "could not show extension dialog", e);
            return null;
        }
        trackDialog(activity, dialog, onDismiss);
        return dialog;
    }

    boolean isActiveContextPrivate() {
        final GeckoSession s = activeSession;
        return s != null && s.getSettings() != null && s.getSettings().getUsePrivateMode();
    }

    private boolean isActiveContextIncognitoLocked(Activity activity) {
        return activity != null
                && isActiveContextPrivate()
                && IncognitoLockController.isLocked(activity);
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private SharedPreferences prefs() {
        return appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    SharedPreferences prefsOrNull() {
        return appContext != null ? prefs() : null;
    }

    void toast(final String message) {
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
        if (error == null) return "unknown error";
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

    // ------------------------------------------------------------------
    // Extension filter-list subscription links (delegated to ExtensionSubscriptions)
    // ------------------------------------------------------------------

    public boolean handleSubscriptionUri(final Activity activity, final String rawUri,
                                         final boolean isPrivate, final Runnable onDone) {
        return subscriptions.handleSubscriptionUri(activity, rawUri, isPrivate, onDone);
    }

    private static int dp(Context c, int v) {
        return BrowserDialogs.dp(c, v);
    }
}
