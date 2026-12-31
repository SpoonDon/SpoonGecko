package com.spoongecko.browser;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Rect;
import android.graphics.Typeface;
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

import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.NetworkType;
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
import org.mozilla.geckoview.GeckoSessionSettings;
import org.mozilla.geckoview.GeckoView;
import org.mozilla.geckoview.WebExtension;
import org.mozilla.geckoview.WebExtensionController;

import java.io.File;
import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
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

    private static final Set<String> POPUP_BROWSER_SCHEMES = new HashSet<>(Arrays.asList(
            "http", "https", "about", "data", "blob", "ws", "wss", "javascript",
            "moz-extension", "extension"));

    private static final String PREFS_NAME = "spoongecko_prefs";
    private static final String KEY_AUTO_UPDATE = "ext_autoupdate";
    private static final String KEY_LAST_CHECK = "ext_last_check";
    private static final String KEY_INSTALL_URLS = "ext_install_urls";
    private static final String KEY_GECKO_YAML_SIG = "gecko_yaml_sig";
    private static final String UNIQUE_WORK_NAME = "spoongecko-extension-updates";
    private static final long STARTUP_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L;
    private static final long BACKGROUND_CHECK_PERIOD_HOURS = 12L;
    private static final long PER_EXT_UPDATE_TIMEOUT_MS = 25_000L;
    private static final long TEMP_XPI_MAX_AGE_MS = 60L * 60L * 1000L;

    private static final ExtensionManager INSTANCE = new ExtensionManager();

    public static ExtensionManager get() { return INSTANCE; }

    private ExtensionManager() {}

    private static final String DROP_HELPER_ID = "dragdrop@spoongecko.internal";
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
    private Activity pendingPopupActivity;
    private final List<LinearLayout> toolbarContainers = new ArrayList<>();
    private GeckoSession activeSession;
    private int toolbarGeneration = 0;

    private Dialog activePopupDialog;
    private GeckoSession activePopupSession;
    private String activePopupExtensionId;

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
                    .trustedRecursiveResolverMode(BrowserSettings.effectiveTrrMode(app))
                    .lowMemoryDetection(BrowserSettings.getRamPersistenceMode(app)
                            == BrowserSettings.RamPersistenceMode.BATTERY_SAVER)
                    .remoteDebuggingEnabled(false)
                    // --- WebExtensions ---
                    .extensionsWebAPIEnabled(true)   // AMO pages may trigger installs
                    .extensionsProcessEnabled(true)  // run extensions in their own process
                    .enterpriseRootsEnabled(true)    // trust root CAs from Android's OS store
                    .configFilePath(getGeckoRuntimeConfig(app))
                    .build();
            em.runtime = GeckoRuntime.create(app, settings);
            BrowserSettings.applyDnsPrefs(app);
            BrowserSettings.applyAutoplayPrefs(app);
            BrowserSettings.applyRamPersistencePrefs(app);
        }
        return em.runtime;
    }

    public static synchronized boolean isRuntimeCreated() {
        return INSTANCE.runtime != null;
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

    private void attachDelegates(WebExtension ext) {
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
        final String scheme = uriScheme(trimmed);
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

    private static String normalizeHttpsInstallUrl(String url) {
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
                        recordInstallUrl(ext.id, target);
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
    // Backup / restore
    // ------------------------------------------------------------------

    /** Serialises the installed set (id, name, version, url, enabled) to JSON. */
    public String buildBackupJson() {
        try {
            final JSONObject urlMap = readInstallUrlMap();
            JSONArray arr = new JSONArray();
            for (WebExtension ext : installed.values()) {
                if (ext.isBuiltIn) continue;
                JSONObject o = new JSONObject();
                o.put("id", ext.id);
                o.put("name", displayName(ext));
                o.put("version", ext.metaData != null && ext.metaData.version != null
                        ? ext.metaData.version : "");
                o.put("enabled", ext.metaData == null || ext.metaData.enabled);
                String url = getInstallUrl(ext, urlMap);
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

    private JSONObject readInstallUrlMap() {
        if (appContext == null) return null;
        try {
            return new JSONObject(prefs().getString(KEY_INSTALL_URLS, "{}"));
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Where to re-download this extension from (recorded URL first, then AMO). */
    public String getInstallUrl(WebExtension ext) {
        return getInstallUrl(ext, readInstallUrlMap());
    }

    private static String getInstallUrl(WebExtension ext, JSONObject map) {
        if (ext == null) return null;
        if (map != null && ext.id != null) {
            final String recorded = normalizeHttpsInstallUrl(map.optString(ext.id, ""));
            if (recorded != null) return recorded;
        }
        if (ext.metaData != null) {
            return normalizeHttpsInstallUrl(ext.metaData.downloadUrl);
        }
        return null;
    }

    private void recordInstallUrl(String id, String url) {
        final String safeUrl = normalizeHttpsInstallUrl(url);
        if (id == null || safeUrl == null) return;  // file:// and non-HTTPS URLs are not portable
        try {
            JSONObject map = new JSONObject(prefs().getString(KEY_INSTALL_URLS, "{}"));
            map.put(id, safeUrl);
            prefs().edit().putString(KEY_INSTALL_URLS, map.toString()).apply();
        } catch (Exception e) {
            Log.w(TAG, "recordInstallUrl failed", e);
        }
    }

    private void removeInstallUrl(String id) {
        if (id == null || appContext == null) return;
        try {
            final SharedPreferences sp = prefs();
            final String raw = sp.getString(KEY_INSTALL_URLS, null);
            if (raw == null || raw.isEmpty()) return;
            final JSONObject map = new JSONObject(raw);
            if (map.has(id)) {
                map.remove(id);
                sp.edit().putString(KEY_INSTALL_URLS, map.toString()).apply();
            }
        } catch (Exception e) {
            Log.w(TAG, "removeInstallUrl failed", e);
        }
    }

    /** Reinstalls the extensions from a backup, restoring the enabled state. */
    public void restoreFromBackup(final JSONArray entries, final RestoreSummaryCallback callback) {
        if (entries == null) {
            if (callback != null) callback.onRestoreFinished(0, 0, "");
            return;
        }
        final WebExtensionController c = controller;
        if (c == null) {
            if (callback != null) callback.onRestoreFinished(0, 0, "Extensions not initialised");
            return;
        }
        c.list().accept(extensions -> {
            if (extensions != null) {
                installed.clear();
                for (WebExtension ext : extensions) {
                    if (ext == null) continue;
                    if (DROP_HELPER_ID.equals(ext.id)) {
                        dropHelperExtension = ext;
                        continue;
                    }
                    installed.put(ext.id, ext);
                    if (!ext.isBuiltIn) {
                        attachDelegates(ext);
                    }
                }
                pruneRemovedExtensionActions();
            }
            restoreNext(entries, 0, 0, 0, "", callback);
        }, error -> {
            Log.w(TAG, "listing extensions before restore failed", error);
            restoreNext(entries, 0, 0, 0, "", callback);
        });
    }

    private void restoreNext(final JSONArray entries, final int index, final int restored,
                             final int failed, final String failures,
                             final RestoreSummaryCallback callback) {
        if (index >= entries.length()) {
            refresh();
            if (callback != null) callback.onRestoreFinished(restored, failed, failures.trim());
            return;
        }
        final WebExtensionController c = controller;
        if (c == null) {
            if (callback != null) {
                callback.onRestoreFinished(restored, failed + (entries.length() - index),
                        (failures + "Extensions not initialised").trim());
            }
            return;
        }
        JSONObject o = entries.optJSONObject(index);
        if (o == null) {
            restoreNext(entries, index + 1, restored, failed, failures, callback);
            return;
        }
        final String id = o.optString("id", "");
        final String url = normalizeHttpsInstallUrl(o.optString("url", ""));
        final boolean wantEnabled = o.optBoolean("enabled", true);
        final String name = o.optString("name", id);

        WebExtension existing = !id.isEmpty() ? installed.get(id) : null;
        if (existing != null) {
            boolean isEnabled = existing.metaData == null || existing.metaData.enabled;
            if (isEnabled != wantEnabled) {
                setExtensionEnabled(existing, wantEnabled, updated ->
                        restoreNext(entries, index + 1, restored + 1, failed, failures, callback));
            } else {
                restoreNext(entries, index + 1, restored + 1, failed, failures, callback);
            }
            return;
        }
        if (url == null) {
            restoreNext(entries, index + 1, restored, failed + 1,
                    failures + name + ": invalid or insecure download URL\n", callback);
            return;
        }
        c.install(url, WebExtensionController.INSTALLATION_METHOD_MANAGER)
                .accept(ext -> {
                    if (ext != null) {
                        recordInstallUrl(ext.id, url);
                        attachDelegates(ext);
                        installed.put(ext.id, ext);
                        if (!wantEnabled) {
                            setExtensionEnabled(ext, false, updated ->
                                    restoreNext(entries, index + 1, restored + 1, failed, failures, callback));
                            return;
                        }
                        restoreNext(entries, index + 1, restored + 1, failed, failures, callback);
                    } else {
                        restoreNext(entries, index + 1, restored, failed + 1,
                                failures + name + ": install returned no extension\n", callback);
                    }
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
            if (extension != null
                    && activePopupDialog != null
                    && activePopupDialog.isShowing()
                    && extension.id.equals(activePopupExtensionId)) {
                dismissActiveActionPopup();
                return null;
            }
            return openActionPopup(extension, action);
        }

        @Override
        public GeckoResult<GeckoSession> onOpenPopup(WebExtension extension,
                                                     WebExtension.Action action) {
            return openActionPopup(extension, action);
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
        removeInstallUrl(id);
        toolbarActions.remove(id);
        defaultBrowserActions.remove(id);
        defaultPageActions.remove(id);
        for (Map<String, WebExtension.Action> map : sessionBrowserActions.values()) {
            if (map != null) map.remove(id);
        }
        for (Map<String, WebExtension.Action> map : sessionPageActions.values()) {
            if (map != null) map.remove(id);
        }
        if (id.equals(activePopupExtensionId)) {
            dismissActiveActionPopup();
        }
    }

    private void pruneRemovedExtensionActions() {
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
    // Toolbar
    // ------------------------------------------------------------------

    public void registerToolbar(LinearLayout container) {
        if (container == null) return;
        pruneToolbarContainers();
        if (!toolbarContainers.contains(container)) {
            toolbarContainers.add(container);
        }
    }

    public void attachToolbar(LinearLayout container) {
        if (container == null) return;
        registerToolbar(container);
        rebuildToolbar();
    }

    private void pruneToolbarContainers() {
        for (int i = toolbarContainers.size() - 1; i >= 0; i--) {
            final LinearLayout c = toolbarContainers.get(i);
            final Activity a = c == null ? null : findActivity(c.getContext());
            if (c == null || (a != null && !isUiAvailable(a))) {
                toolbarContainers.remove(i);
            }
        }
    }

    /**
     * [EXTMENU] The toolbar shows ONE extensions button (the puzzle-piece icon) instead of one
     * button per extension, so any number of extensions takes the room of a single button. It
     * opens a list of the active extensions (see toggleExtensionMenu). With no active extension
     * the button is hidden, as the old row of buttons was.
     */
    private void rebuildToolbar() {
        if (toolbarContainers.isEmpty()) return;
        runOnMain(() -> {
            pruneToolbarContainers();
            if (toolbarContainers.isEmpty()) return;
            final int generation = ++toolbarGeneration;
            final boolean hasActions = !activeToolbarActions().isEmpty();
            if (!hasActions) {
                dismissExtensionMenu();
            }
            for (LinearLayout container : new ArrayList<>(toolbarContainers)) {
                try {
                    final Context c = container.getContext();
                    if (!hasActions) {
                        if (container.getChildCount() > 0) {
                            container.removeAllViews();
                        }
                        if (container.getVisibility() != View.GONE) {
                            container.setVisibility(View.GONE);
                        }
                        continue;
                    }
                    if (container.getChildCount() == 1 && container.getChildAt(0) instanceof ImageButton) {
                        if (container.getVisibility() != View.VISIBLE) {
                            container.setVisibility(View.VISIBLE);
                        }
                        continue;
                    }
                    container.removeAllViews();
                    final ImageButton button = new ImageButton(c);
                    button.setBackgroundResource(R.drawable.bg_glass_button);
                    button.setScaleType(ImageView.ScaleType.FIT_CENTER);
                    button.setPadding(dp(c, 12), dp(c, 12), dp(c, 12), dp(c, 12));
                    button.setMinimumWidth(dp(c, 48));
                    button.setMinimumHeight(dp(c, 48));
                    button.setContentDescription("Extensions");
                    button.setImageResource(R.drawable.ic_extension);
                    button.setOnClickListener(v -> toggleExtensionMenu(v));
                    container.addView(button, new LinearLayout.LayoutParams(
                            dp(c, 48),
                            dp(c, 48)));
                    if (container.getVisibility() != View.VISIBLE) {
                        container.setVisibility(View.VISIBLE);
                    }
                } catch (Exception e) {
                    Log.w(TAG, "rebuildToolbar failed", e);
                }
            }
            // A list that is open while an extension changes (new icon, extension turned
            // off ...) follows the change instead of showing stale rows.
            if (hasActions && extensionMenu != null && extensionMenu.isShowing() && extensionMenuRows != null) {
                fillExtensionMenu(extensionMenuRows, extensionMenuRows.getContext(), generation);
                if (extensionMenuRelayout != null) extensionMenuRelayout.run();
            }
        });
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
        final Activity owner = findActivity(c);
        if (owner instanceof MainActivity) {
            ((MainActivity) owner).ensureActiveForPopup();
        } else if (isUiAvailable(owner)) {
            currentActivity = owner;
        }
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
        row.setMinimumHeight(dp(c, 48));
        row.setPadding(dp(c, 12), dp(c, 10), dp(c, 14), dp(c, 10));
        row.setBackgroundResource(R.drawable.bg_glass_menu_item);
        row.setContentDescription(extensionLabel(ext, action));
        final boolean actionEnabled = !Boolean.FALSE.equals(action.enabled);
        row.setClickable(actionEnabled);
        row.setFocusable(actionEnabled);
        row.setEnabled(actionEnabled);
        row.setAlpha(actionEnabled ? 1f : 0.4f);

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
        label.setTypeface(label.getTypeface(), Typeface.BOLD);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMarginStart(dp(c, 12));
        row.addView(label, lp);

        if (action.badgeText != null && !action.badgeText.isEmpty()) {
            final TextView badge = new TextView(c);
            badge.setText(action.badgeText);
            badge.setTextSize(11);
            badge.setSingleLine(true);
            badge.setPadding(dp(c, 6), dp(c, 2), dp(c, 6), dp(c, 2));
            badge.setTextColor(action.badgeTextColor != null ? action.badgeTextColor : 0xFFFFFFFF);
            final android.graphics.drawable.GradientDrawable bg =
                    new android.graphics.drawable.GradientDrawable();
            bg.setCornerRadius(dp(c, 8));
            bg.setColor(action.badgeBackgroundColor != null
                    ? action.badgeBackgroundColor : 0xFF4A90E2);
            badge.setBackground(bg);
            final LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.setMarginStart(dp(c, 8));
            row.addView(badge, blp);
        }

        if (actionEnabled) {
            row.setOnClickListener(v -> {
                final Activity owner = findActivity(c);
                if (owner instanceof MainActivity) {
                    ((MainActivity) owner).ensureActiveForPopup();
                } else if (isUiAvailable(owner)) {
                    currentActivity = owner;
                }
                if (isUiAvailable(owner)) {
                    pendingPopupActivity = owner;
                    main.post(() -> {
                        if (pendingPopupActivity == owner) pendingPopupActivity = null;
                    });
                }
                dismissExtensionMenu();
                try {
                    action.click();   // opens the popup via onTogglePopup if defined
                } catch (Exception e) {
                    Log.w(TAG, "action click failed", e);
                }
            });
        }
        return row;
    }

    /** [EXTMENU] The name shown for an extension in the list. */
    private static String extensionLabel(WebExtension ext, WebExtension.Action action) {
        if (ext != null) return displayName(ext);
        if (action != null && action.title != null && !action.title.isEmpty()) return action.title;
        return "Extension";
    }

    public void dismissExtensionMenu() {
        final PopupWindow p = extensionMenu;
        extensionMenu = null;
        extensionMenuRows = null;
        extensionMenuRelayout = null;
        if (p != null) {
            try { p.dismiss(); } catch (Exception ignored) {}
        }
    }

    private void dismissActiveActionPopup() {
        final Dialog d = activePopupDialog;
        activePopupDialog = null;
        activePopupSession = null;
        activePopupExtensionId = null;
        if (d != null) {
            try { if (d.isShowing()) d.dismiss(); } catch (Exception ignored) {}
        }
    }

    /**
     * Popup display follows GeckoView's contract: the embedder supplies an
     * already-open GeckoSession; GeckoView then calls loadUri(popupUri) on it.
     */
    private GeckoResult<GeckoSession> openActionPopup(WebExtension extension,
                                                      WebExtension.Action action) {
        Activity candidate = pendingPopupActivity;
        pendingPopupActivity = null;
        if (!isUiAvailable(candidate)) {
            candidate = currentActivity;
        }
        if (!isUiAvailable(candidate) && host instanceof Activity) {
            candidate = (Activity) host;
        }
        if (!isUiAvailable(candidate)) {
            candidate = MainActivity.getTopActiveWindow();
        }
        final Activity activity = candidate;
        if (!isUiAvailable(activity) || runtime == null) return null;
        dismissActiveActionPopup();
        GeckoSession popupSession = null;
        GeckoView surface = null;
        try {
            final boolean tpEnabled =
                    BrowserSettings.getTrackingLevel(activity) != BrowserSettings.TrackingLevel.OFF;
            final boolean isPrivate = isActiveContextPrivate();
            popupSession = new GeckoSession(
                    new GeckoSessionSettings.Builder()
                            .usePrivateMode(isPrivate)
                            .useTrackingProtection(tpEnabled)
                            .build());
            final Dialog dialog = new Dialog(activity);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            attachPopupDelegates(activity, popupSession, dialog, isPrivate);

            surface = new GeckoView(activity);
            surface.setBackgroundColor(Color.TRANSPARENT);
            dialog.setContentView(surface);
            if (dialog.getWindow() != null) {
                dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            }

            final GeckoSession sessionRef = popupSession;
            final GeckoView surfaceRef = surface;
            activePopupDialog = dialog;
            activePopupSession = sessionRef;
            activePopupExtensionId = extension != null ? extension.id : null;

            surfaceRef.setSession(sessionRef);
            sessionRef.open(runtime);
            // [RESIZE] 340dp x 420dp, but never more than 90% of the app window, and worked out
            // again if the window is resized while the popup is open.
            fitActionPopup(activity, dialog);
            DialogFit.followResize(activity, dialog, () -> fitActionPopup(activity, dialog));
            dialog.show();
            // [P3] One tracker owns the dismiss event: releases the view, closes the popup
            // session, AND removes the dialog from dialogsByActivity.
            trackDialog(activity, dialog, () -> {
                if (activePopupDialog == dialog) {
                    activePopupDialog = null;
                    activePopupSession = null;
                    activePopupExtensionId = null;
                }
                try { surfaceRef.releaseSession(); } catch (Exception ignored) {}
                try { sessionRef.close(); } catch (Exception ignored) {}
            });
            return GeckoResult.fromValue(sessionRef);
        } catch (Exception e) {
            Log.w(TAG, "could not open extension popup", e);
            dismissActiveActionPopup();
            if (surface != null) {
                try { surface.releaseSession(); } catch (Exception ignored) {}
            }
            if (popupSession != null) {
                try { popupSession.close(); } catch (Exception ignored) {}
            }
            return null;
        }
    }

    private void attachPopupDelegates(final Activity activity,
                                      final GeckoSession popupSession,
                                      final Dialog dialog,
                                      final boolean isPrivate) {
        if (activity instanceof MainActivity) {
            final MainActivity mainAct = (MainActivity) activity;
            final BrowserPrompts prompts = mainAct.getPrompts();
            if (prompts != null) popupSession.setPromptDelegate(prompts);
            popupSession.setPrintDelegate(PdfSupport.createPrintDelegate(
                    activity, runtime, new PdfSupport.TabInfoProvider() {
                        @Override public String getTitle() { return "Extension"; }
                        @Override public String getUrl() { return null; }
                        @Override public boolean isPrivate() { return isPrivate; }
                    }));
            popupSession.setSelectionActionDelegate(
                    new SearchSelectionDelegate(activity, text -> {
                        final String searchUrl = BrowserSettings.searchUrlForQuery(activity, text);
                        if (activity instanceof Host) {
                            ((Host) activity).openExtensionTab(searchUrl, true);
                        } else {
                            openInBrowserTab(searchUrl);
                        }
                    }));
            popupSession.setPermissionDelegate(new GeckoSession.PermissionDelegate() {
                @Override
                public void onAndroidPermissionsRequest(
                        GeckoSession session, String[] permissions, Callback callback) {
                    mainAct.requestAndroidPermissions(permissions, callback);
                }

                @Override
                public GeckoResult<Integer> onContentPermissionRequest(
                        GeckoSession session, ContentPermission perm) {
                    if (perm == null) {
                        return GeckoResult.fromValue(ContentPermission.VALUE_DENY);
                    }
                    final GeckoResult<Integer> res = new GeckoResult<>();
                    main.post(() -> mainAct.showContentPermissionDialog(perm.uri, perm.permission, res));
                    return res;
                }

                @Override
                public void onMediaPermissionRequest(
                        GeckoSession session, String uri, MediaSource[] video,
                        MediaSource[] audio, MediaCallback callback) {
                    main.post(() -> mainAct.showMediaPermissionDialog(uri, video, audio, callback));
                }
            });
        }

        popupSession.setContentDelegate(new GeckoSession.ContentDelegate() {
            @Override
            public void onCloseRequest(GeckoSession session) {
                main.post(() -> {
                    try { if (dialog.isShowing()) dialog.dismiss(); } catch (Exception ignored) {}
                });
            }

            @Override
            public void onExternalResponse(GeckoSession session, org.mozilla.geckoview.WebResponse response) {
                if (response == null) return;
                main.post(() -> {
                    final Context ctx = appContext != null ? appContext : activity.getApplicationContext();
                    if (ctx != null) {
                        try {
                            DownloadEngine.get(ctx).enqueue(runtime,
                                    DownloadEngine.requestFromResponse(response, null, isPrivate));
                        } catch (Exception e) {
                            Log.w(TAG, "popup external download failed", e);
                        }
                    }
                });
            }

            @Override
            public void onCrash(GeckoSession session) {
                main.post(() -> {
                    try { if (dialog.isShowing()) dialog.dismiss(); } catch (Exception ignored) {}
                });
            }

            @Override
            public void onKill(GeckoSession session) {
                main.post(() -> {
                    try { if (dialog.isShowing()) dialog.dismiss(); } catch (Exception ignored) {}
                });
            }
        });

        popupSession.setNavigationDelegate(new GeckoSession.NavigationDelegate() {
            @Override
            public GeckoResult<AllowOrDeny> onLoadRequest(
                    GeckoSession session, LoadRequest request) {
                final String uri = request != null ? request.uri : null;
                final String scheme = uriScheme(uri);
                if (scheme == null || "file".equals(scheme) || "javascript".equals(scheme)
                        || (request.isRedirect && ("data".equals(scheme) || "blob".equals(scheme)))) {
                    return GeckoResult.deny();
                }
                if (POPUP_BROWSER_SCHEMES.contains(scheme)) {
                    if (LocalNetworkAccess.needsPermissionFor(activity, uri)) {
                        if (activity instanceof MainActivity) {
                            main.post(() -> ((MainActivity) activity).requestLocalNetworkAccess(uri));
                        }
                        return GeckoResult.deny();
                    }
                    return null;
                }
                main.post(() -> {
                    final Host h = (activity instanceof Host) ? (Host) activity : host;
                    if (h != null) h.openExternalUri(uri);
                });
                return GeckoResult.deny();
            }

            @Override
            public GeckoResult<GeckoSession> onNewSession(GeckoSession source, String finalUri) {
                if (!BrowserDelegates.isAllowedNewSessionUri(finalUri)) {
                    return GeckoResult.fromValue(null);
                }
                final GeckoResult<GeckoSession> result = new GeckoResult<>();
                main.post(() -> {
                    final Host h = (activity instanceof Host) ? (Host) activity : host;
                    GeckoSession tabSession = null;
                    if (h != null) {
                        try { tabSession = h.openExtensionTab(null, true); } catch (Exception e) {
                            Log.w(TAG, "popup onNewSession failed", e);
                        }
                    }
                    if (tabSession != null) {
                        result.complete(tabSession);
                        try { if (dialog.isShowing()) dialog.dismiss(); } catch (Exception ignored) {}
                    } else {
                        result.completeExceptionally(new IllegalStateException("No host window"));
                    }
                });
                return result;
            }
        });
    }

    private static String uriScheme(String uri) {
        if (uri == null) return null;
        try {
            final String scheme = Uri.parse(uri).getScheme();
            return scheme == null ? null : scheme.toLowerCase(Locale.ROOT);
        } catch (Exception e) {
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
        if (this.pendingPopupActivity == a) this.pendingPopupActivity = null;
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
        if (pendingPopupActivity == a) pendingPopupActivity = null;
        if (extensionMenu != null && extensionMenu.getContentView() != null) {
            final Activity menuOwner = findActivity(extensionMenu.getContentView().getContext());
            if (menuOwner == a) dismissExtensionMenu();
        }
        for (int i = toolbarContainers.size() - 1; i >= 0; i--) {
            final LinearLayout c = toolbarContainers.get(i);
            if (c == null || findActivity(c.getContext()) == a) {
                toolbarContainers.remove(i);
            }
        }
    }

    private static Activity findActivity(Context c) {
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

    private void runOnMain(Runnable r) {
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

    private boolean isActiveContextPrivate() {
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
    // Extension filter-list subscription links (abp:, ubo:, adguard:)
    // ------------------------------------------------------------------

    private static final List<String> KNOWN_ADBLOCK_IDS = Arrays.asList(
            "uBlock0@raymondhill.net",
            "adguardadblocker@adguard.com",
            "adguardadblockerbeta@adguard.com",
            "{d10d0bf8-f5b5-c8b4-a8b2-2b9879e08c5d}",
            "jid1-NIfFY2CA8fy1tg@jetpack",
            "uBOLite@raymondhill.net",
            "adnauseam@rednoise.org",
            "firefox@ghostery.com");

    private static final class SubscriptionRequest {
        final String rawUri;
        final String scheme;
        final String action;
        final String location;
        final String title;

        SubscriptionRequest(String rawUri, String scheme, String action,
                            String location, String title) {
            this.rawUri = rawUri;
            this.scheme = scheme;
            this.action = action;
            this.location = location;
            this.title = title;
        }
    }

    /**
     * Routes extension subscription links (e.g. {@code abp:subscribe?location=...&title=...},
     * {@code ubo:subscribe?...}, {@code adguard:subscribe?...}) to installed ad-blocking
     * extensions, or explains clearly when none is installed (after allowing native Android
     * apps to handle the link when no browser extension matches).
     *
     * @return {@code true} if handled (dialog shown or invalid subscription handled),
     *         {@code false} if not a subscription URI or if only native Android apps handle it.
     */
    public boolean handleSubscriptionUri(final Activity activity, final String rawUri,
                                         final boolean isPrivate, final Runnable onDone) {
        final SubscriptionRequest sub = parseSubscriptionUri(rawUri);
        if (sub == null) return false;
        if (!isUiAvailable(activity)) {
            if (onDone != null) onDone.run();
            return true;
        }

        final List<ExternalAppOpener.TargetApp> nativeApps = queryNativeApps(activity, sub.rawUri);
        final List<WebExtension> extensions = findAdblockExtensions(sub.scheme);

        if (extensions.isEmpty() && !nativeApps.isEmpty()) {
            // No browser adblock extension installed, but a native Android app handles it.
            return false;
        }

        if (TextUtils.isEmpty(sub.location) || !isHttpUrl(sub.location)) {
            if (!nativeApps.isEmpty()) return false;
            Toast.makeText(activity, R.string.ext_sub_invalid_url, Toast.LENGTH_SHORT).show();
            if (onDone != null) onDone.run();
            return true;
        }

        if (extensions.isEmpty()) {
            showNoAdblockExtensionDialog(activity, sub, onDone);
            return true;
        }

        showSubscriptionChooserDialog(activity, sub, isPrivate, extensions, nativeApps, onDone);
        return true;
    }

    private static SubscriptionRequest parseSubscriptionUri(String rawUri) {
        if (rawUri == null) return null;
        final String trimmed = rawUri.trim();
        if (trimmed.isEmpty()) return null;
        final int colon = trimmed.indexOf(':');
        if (colon <= 0) return null;
        final String scheme = trimmed.substring(0, colon).toLowerCase(Locale.ROOT);
        if (!"abp".equals(scheme) && !"ubo".equals(scheme) && !"adguard".equals(scheme)) {
            return null;
        }
        String rest = trimmed.substring(colon + 1);
        final int hash = rest.indexOf('#');
        if (hash >= 0) rest = rest.substring(0, hash);

        final int q = rest.indexOf('?');
        String actionPart = q >= 0 ? rest.substring(0, q) : rest;
        while (actionPart.startsWith("/")) actionPart = actionPart.substring(1);
        final int slash = actionPart.indexOf('/');
        if (slash >= 0) actionPart = actionPart.substring(0, slash);
        final String action = actionPart.trim().toLowerCase(Locale.ROOT);

        final String query = q >= 0 && q + 1 < rest.length() ? rest.substring(q + 1) : "";
        String location = null;
        String title = null;
        if (!query.isEmpty()) {
            final String[] pairs = query.split("&");
            for (String pair : pairs) {
                if (pair == null || pair.isEmpty()) continue;
                final int eq = pair.indexOf('=');
                final String k = eq >= 0 ? decodeQueryPart(pair.substring(0, eq), false)
                        : decodeQueryPart(pair, false);
                final String v = eq >= 0 && eq + 1 < pair.length()
                        ? pair.substring(eq + 1) : "";
                if ("location".equalsIgnoreCase(k) && (location == null || location.isEmpty())) {
                    location = decodeQueryPart(v, false).trim();
                } else if ("title".equalsIgnoreCase(k) && (title == null || title.isEmpty())) {
                    title = decodeQueryPart(v, true).trim();
                }
            }
        }
        if (!"subscribe".equals(action) && !"sub".equals(action) && TextUtils.isEmpty(location)) {
            return null;
        }
        return new SubscriptionRequest(trimmed, scheme, action, location, title);
    }

    private static String decodeQueryPart(String raw, boolean plusAsSpace) {
        if (raw == null || raw.isEmpty()) return "";
        try {
            if (plusAsSpace) {
                return URLDecoder.decode(raw, StandardCharsets.UTF_8.name());
            }
            return Uri.decode(raw);
        } catch (UnsupportedEncodingException | IllegalArgumentException e) {
            return Uri.decode(raw);
        }
    }

    private List<WebExtension> findAdblockExtensions(String scheme) {
        final List<WebExtension> matches = new ArrayList<>();
        for (WebExtension ext : installed.values()) {
            if (ext == null || ext.isBuiltIn || DROP_HELPER_ID.equals(ext.id)) continue;
            if (isAdblockExtension(ext)) {
                matches.add(ext);
            }
        }
        matches.sort((a, b) -> {
            final int scoreB = extensionPriorityScore(b, scheme);
            final int scoreA = extensionPriorityScore(a, scheme);
            if (scoreA != scoreB) return Integer.compare(scoreB, scoreA);
            return displayName(a).compareToIgnoreCase(displayName(b));
        });
        return matches;
    }

    private static boolean isAdblockExtension(WebExtension ext) {
        if (ext == null) return false;
        if (ext.id != null && KNOWN_ADBLOCK_IDS.contains(ext.id)) return true;
        final String name = displayName(ext).toLowerCase(Locale.ROOT);
        return name.contains("ublock")
                || name.contains("adguard")
                || name.contains("adblock")
                || name.contains("ad blocker")
                || name.contains("adnauseam");
    }

    private static int extensionPriorityScore(WebExtension ext, String scheme) {
        int score = 0;
        final boolean enabled = ext.metaData == null || ext.metaData.enabled;
        if (enabled) score += 100;
        final String id = ext.id != null ? ext.id : "";
        final String name = displayName(ext).toLowerCase(Locale.ROOT);
        if ("ubo".equals(scheme) && ("uBlock0@raymondhill.net".equals(id) || name.contains("ublock"))) {
            score += 50;
        } else if ("adguard".equals(scheme) && (id.startsWith("adguardadblocker") || name.contains("adguard"))) {
            score += 50;
        }
        if ("uBlock0@raymondhill.net".equals(id)) score += 20;
        else if (id.startsWith("adguardadblocker")) score += 18;
        else if ("{d10d0bf8-f5b5-c8b4-a8b2-2b9879e08c5d}".equals(id)) score += 15;
        return score;
    }

    private static List<ExternalAppOpener.TargetApp> queryNativeApps(Context context, String rawUri) {
        try {
            final Uri parsed = Uri.parse(rawUri);
            final Intent intent = new Intent(Intent.ACTION_VIEW, parsed)
                    .addCategory(Intent.CATEGORY_BROWSABLE);
            return ExternalAppOpener.queryAppsForIntent(context, intent);
        } catch (RuntimeException e) {
            return Collections.emptyList();
        }
    }

    private void showSubscriptionChooserDialog(
            final Activity activity,
            final SubscriptionRequest sub,
            final boolean isPrivate,
            final List<WebExtension> extensions,
            final List<ExternalAppOpener.TargetApp> nativeApps,
            final Runnable onDone) {
        final LinearLayout content = BrowserDialogs.glassContent(activity);
        content.addView(BrowserDialogs.glassTitle(
                activity, activity.getString(R.string.ext_sub_dialog_title)));

        if (!TextUtils.isEmpty(sub.title)) {
            final TextView titleTv = new TextView(activity);
            titleTv.setText(activity.getString(R.string.ext_sub_title_label, sub.title));
            titleTv.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
            titleTv.setTextColor(0xE6FFFFFF);
            titleTv.setTextSize(13.5f);
            final LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tlp.topMargin = dp(activity, 6);
            content.addView(titleTv, tlp);
        }

        final TextView urlTv = new TextView(activity);
        urlTv.setText(sub.location);
        urlTv.setTypeface(BrowserDialogs.interTypeface(activity));
        urlTv.setTextColor(0x8CFFFFFF);
        urlTv.setTextSize(12f);
        urlTv.setSingleLine(true);
        urlTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        final LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ulp.topMargin = dp(activity, 4);
        content.addView(urlTv, ulp);

        if (isPrivate) {
            final TextView note = new TextView(activity);
            note.setText(R.string.open_in_app_incognito_note);
            note.setTypeface(BrowserDialogs.interTypeface(activity));
            note.setTextColor(0xFFD8B4FE);
            note.setTextSize(12f);
            note.setBackgroundResource(R.drawable.bg_pill_incognito);
            note.setPadding(dp(activity, 10), dp(activity, 6), dp(activity, 10), dp(activity, 6));
            final LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            nlp.topMargin = dp(activity, 10);
            content.addView(note, nlp);
        }

        final Dialog dialog = BrowserDialogs.createGlassDialog(activity, content, true, 0.88f);
        final boolean[] resolved = {false};

        for (final WebExtension ext : extensions) {
            final LinearLayout row = buildSubscriptionExtensionRow(activity, ext);
            row.setOnClickListener(v -> {
                if (resolved[0]) return;
                resolved[0] = true;
                dialog.dismiss();
                openSubscriptionInExtension(activity, ext, sub);
                if (onDone != null) onDone.run();
            });
            final LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.topMargin = dp(activity, 10);
            content.addView(row, rlp);
        }

        if (!nativeApps.isEmpty()) {
            final TextView hdr = new TextView(activity);
            hdr.setText(R.string.open_in_app_section_supported);
            hdr.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
            hdr.setTextColor(0x99FFFFFF);
            hdr.setTextSize(11.5f);
            final LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            hlp.topMargin = dp(activity, 12);
            content.addView(hdr, hlp);

            for (final ExternalAppOpener.TargetApp app : nativeApps) {
                final LinearLayout appRow = buildNativeAppRow(activity, app);
                appRow.setOnClickListener(v -> {
                    if (resolved[0]) return;
                    resolved[0] = true;
                    dialog.dismiss();
                    if (!ExternalAppOpener.launchInComponent(activity, Uri.parse(sub.rawUri), app.component)) {
                        Toast.makeText(activity, R.string.open_in_app_launch_failed, Toast.LENGTH_SHORT).show();
                    }
                    if (onDone != null) onDone.run();
                });
                final LinearLayout.LayoutParams arp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                arp.topMargin = dp(activity, 8);
                content.addView(appRow, arp);
            }
        }

        final TextView copyBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.ext_sub_copy_url), BrowserDialogs.BTN_NEUTRAL);
        copyBtn.setOnClickListener(v -> {
            copyTextToClipboard(activity, sub.location);
            Toast.makeText(activity, R.string.ext_sub_copied_toast, Toast.LENGTH_SHORT).show();
        });

        final TextView cancelBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
        cancelBtn.setOnClickListener(v -> dialog.dismiss());

        content.addView(BrowserDialogs.glassButtonRow(activity, copyBtn, cancelBtn));

        dialog.setOnDismissListener(d -> {
            if (!resolved[0] && onDone != null) {
                resolved[0] = true;
                onDone.run();
            }
        });
        trackDialog(activity, dialog, null);
        dialog.show();
    }

    private void showNoAdblockExtensionDialog(final Activity activity,
                                              final SubscriptionRequest sub,
                                              final Runnable onDone) {
        final StringBuilder msg = new StringBuilder(
                activity.getString(R.string.ext_sub_none_message));
        if (!TextUtils.isEmpty(sub.title)) {
            msg.append("\n\n").append(activity.getString(R.string.ext_sub_title_label, sub.title));
        }
        msg.append("\n").append(sub.location);

        final Dialog dialog = BrowserDialogs.showGlassMessageDialog(
                activity,
                activity.getString(R.string.ext_sub_none_title),
                msg.toString(),
                activity.getString(R.string.ext_sub_open_extensions),
                BrowserDialogs.BTN_PRIMARY,
                () -> {
                    copyTextToClipboard(activity, sub.location);
                    try {
                        activity.startActivity(new Intent(activity, ExtensionsActivity.class));
                    } catch (RuntimeException e) {
                        Log.w(TAG, "open ExtensionsActivity failed", e);
                    }
                    if (onDone != null) onDone.run();
                },
                activity.getString(R.string.ext_sub_copy_url),
                () -> {
                    copyTextToClipboard(activity, sub.location);
                    Toast.makeText(activity, R.string.ext_sub_copied_toast, Toast.LENGTH_SHORT).show();
                    if (onDone != null) onDone.run();
                },
                onDone);
        trackDialog(activity, dialog, null);
    }

    private LinearLayout buildSubscriptionExtensionRow(Activity activity, WebExtension ext) {
        final LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(activity, 52));
        row.setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10));
        row.setBackgroundResource(R.drawable.bg_chip);
        row.setClickable(true);
        row.setFocusable(true);

        final ImageView icon = new ImageView(activity);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        icon.setImageResource(R.drawable.ic_extension);
        final LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                dp(activity, 32), dp(activity, 32));
        ilp.setMarginEnd(dp(activity, 12));
        row.addView(icon, ilp);
        if (ext.metaData != null && ext.metaData.icon != null) {
            ext.metaData.icon.getBitmap(64).accept(bitmap -> main.post(() -> {
                if (bitmap != null) icon.setImageBitmap(bitmap);
            }));
        }

        final TextView titleView = new TextView(activity);
        titleView.setText(displayName(ext));
        titleView.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
        titleView.setTextColor(0xF5FFFFFF);
        titleView.setTextSize(14f);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(titleView, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final boolean enabled = ext.metaData == null || ext.metaData.enabled;
        final TextView badge = new TextView(activity);
        badge.setText(enabled ? R.string.ext_sub_badge_ready : R.string.ext_sub_badge_disabled);
        badge.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
        badge.setTextSize(10f);
        badge.setTextColor(enabled ? 0xFF64B5FF : 0xFFFFB4AB);
        badge.setBackgroundResource(enabled ? R.drawable.bg_pill_active : R.drawable.bg_glass_button_red);
        badge.setPadding(dp(activity, 8), dp(activity, 2), dp(activity, 8), dp(activity, 2));
        final LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.setMarginStart(dp(activity, 8));
        row.addView(badge, blp);

        return row;
    }

    private LinearLayout buildNativeAppRow(Activity activity, ExternalAppOpener.TargetApp app) {
        final LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(activity, 52));
        row.setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10));
        row.setBackgroundResource(R.drawable.bg_chip);
        row.setClickable(true);
        row.setFocusable(true);

        final ImageView icon = new ImageView(activity);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        if (app.icon != null) icon.setImageDrawable(app.icon);
        else icon.setImageResource(R.drawable.ic_open_in_app);
        final LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                dp(activity, 32), dp(activity, 32));
        ilp.setMarginEnd(dp(activity, 12));
        row.addView(icon, ilp);

        final TextView titleView = new TextView(activity);
        titleView.setText(app.label);
        titleView.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
        titleView.setTextColor(0xF5FFFFFF);
        titleView.setTextSize(14f);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(titleView, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView badge = new TextView(activity);
        badge.setText(R.string.open_in_app_badge_supported);
        badge.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
        badge.setTextSize(10f);
        badge.setTextColor(0xFF64B5FF);
        badge.setBackgroundResource(R.drawable.bg_pill_active);
        badge.setPadding(dp(activity, 8), dp(activity, 2), dp(activity, 8), dp(activity, 2));
        final LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.setMarginStart(dp(activity, 8));
        row.addView(badge, blp);

        return row;
    }

    private void openSubscriptionInExtension(
            final Activity activity, final WebExtension ext, final SubscriptionRequest sub) {
        copyTextToClipboard(activity, sub.location);
        final boolean enabled = ext.metaData == null || ext.metaData.enabled;
        if (!enabled) {
            setExtensionEnabled(ext, true, updated -> {
                if (!isUiAvailable(activity)) return;
                if (updated == null) {
                    toast(activity.getString(R.string.ext_sub_enable_failed, displayName(ext)));
                    return;
                }
                launchExtensionSubscriptionPage(activity, updated, sub);
            });
            return;
        }
        launchExtensionSubscriptionPage(activity, ext, sub);
    }

    private void launchExtensionSubscriptionPage(
            final Activity activity, final WebExtension ext, final SubscriptionRequest sub) {
        final String targetUrl = buildExtensionSubscriptionUrl(ext, sub);
        if (targetUrl == null || !isAllowedExtensionTabUrl(targetUrl, false)) {
            toast(activity.getString(R.string.ext_sub_open_failed, displayName(ext)));
            return;
        }
        openInBrowserTab(targetUrl);
        if (!isDirectSubscribePage(ext)) {
            toast(activity.getString(R.string.ext_sub_copied_hint, displayName(ext)));
        }
    }

    private static boolean isDirectSubscribePage(WebExtension ext) {
        final String id = ext != null && ext.id != null ? ext.id : "";
        return id.startsWith("adguardadblocker");
    }

    private static String buildExtensionSubscriptionUrl(WebExtension ext, SubscriptionRequest sub) {
        if (ext == null || ext.metaData == null) return null;
        final String id = ext.id != null ? ext.id : "";
        String baseUrl = ext.metaData.baseUrl;
        if (baseUrl != null && !baseUrl.isEmpty() && !baseUrl.endsWith("/")) {
            baseUrl = baseUrl + "/";
        }
        final String optionsUrl = ext.metaData.optionsPageUrl;

        if (id.startsWith("adguardadblocker") && baseUrl != null) {
            final StringBuilder sb = new StringBuilder(baseUrl)
                    .append("pages/subscribe.html?location=")
                    .append(Uri.encode(sub.location));
            if (!TextUtils.isEmpty(sub.title)) {
                sb.append("&title=").append(Uri.encode(sub.title));
            }
            return sb.toString();
        }
        if (("uBlock0@raymondhill.net".equals(id) || "adnauseam@rednoise.org".equals(id))
                && baseUrl != null) {
            return baseUrl + "dashboard.html#3p-filters.html";
        }
        if (!TextUtils.isEmpty(optionsUrl)) return optionsUrl;
        return baseUrl;
    }

    private static void copyTextToClipboard(Context context, String text) {
        if (context == null || text == null) return;
        final ClipboardManager cm = (ClipboardManager)
                context.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("Filter list URL", text));
        }
    }

    private static int dp(Context c, int v) {
        return BrowserDialogs.dp(c, v);
    }
}
