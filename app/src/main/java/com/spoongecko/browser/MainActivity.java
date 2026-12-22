package com.spoongecko.browser;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.Dialog;
import android.app.DownloadManager;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.TouchDelegate;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.webkit.URLUtil;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import org.mozilla.geckoview.AllowOrDeny;
import org.mozilla.geckoview.CompositorController;
import org.mozilla.geckoview.GeckoPreferenceController;
import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoView;
import org.mozilla.geckoview.GeckoWebExecutor;
import org.mozilla.geckoview.StorageController;
import org.mozilla.geckoview.WebRequest;
import org.mozilla.geckoview.WebResponse;

import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends Activity
        implements ComponentCallbacks2, TabManager.Listener,
                   BrowserDelegates.Host, PopupsController.Host,
                   SuggestionsController.Listener, ExtensionManager.Host,
                   FindInPageController.Host {

    private static final String TAG = "SpoonGecko";
    /**
     * [SELECT] Background of selected text. On Android Gecko draws the selection as the app's
     * colorAccent at only ~31% opacity, which is invisible on a black page when the accent is
     * dark. Gecko reads this "ui.highlight" override first, so the highlight is a clear blue on
     * every page (the text keeps its own colour). Alpha: see applySelectionColor().
     */
    private static final String SELECTION_HIGHLIGHT_COLOR = "rgba(10, 132, 255, 0.55)";
    private static final int REQ_ANDROID_PERMS = 0x5151;
    private static final int REQ_LOCAL_NETWORK = 0x5152;   // [LAN] Android 17 local network access
    // [F13] Keys for the saved-instance-state Bundle (string lists only —
    // parceling SessionState through a Bundle would hit the broken CREATOR).
    private static final String KEY_TAB_STATES = "tabs_states_v2";
    private static final String KEY_TAB_URLS = "tabs_urls_v2";
    private static final String KEY_TAB_TITLES = "tabs_titles_v2";
    private static final String KEY_ACTIVE_TAB = "tabs_active_v2";
    private static final String KEY_TAB_DESKTOP = "tabs_desktop_v2";    // [DESKTOP] boolean[] per tab
    private static final String KEY_TAB_GROUP_IDS = "tabs_group_ids_v3";
    private static final String KEY_GROUPS_ID = "tab_groups_id_v3";
    private static final String KEY_GROUPS_TITLE = "tab_groups_title_v3";
    private static final String KEY_GROUPS_COLOR = "tab_groups_color_v3";
    private static final String KEY_GROUPS_COLLAPSED = "tab_groups_collapsed_v3";
    /**
     * [TTLE] A saved-instance Bundle is shipped through a Binder transaction
     * when the activity stops ("activityStopped"), and that transaction is
     * rejected — TransactionTooLargeException, a real crash on minimizing —
     * once the parcel approaches the ~1 MB shared Binder buffer (a 609 KB
     * Bundle was observed crashing exactly there). Session data whose
     * estimated parcel size exceeds this budget stays OUT of the Bundle and
     * is saved to disk instead (TabPersistence holds the same tabs, so the
     * restore is identical); smaller sessions keep the instant in-memory
     * Bundle restore, byte for byte as before. The budget leaves a wide
     * margin: 1/3 of the observed crashing size, 1/5 of the buffer itself.
     */
    private static final long MAX_SAVED_STATE_BUNDLE_BYTES = 200 * 1024;
    private static final int REQ_POST_NOTIFICATIONS = 0x5153;           // [MEDIA] media notification (Android 13+)
    private static final String PREFS_NAME = "spoongecko_prefs";
    private static final String PREF_MEDIA_NOTIF_ASKED = "media_notif_asked";

    /**
     * [PERF] When true, only the selected tab's session is opened (and its
     * page loaded) while restoring tabs after a restart; every other restored
     * tab keeps its saved state and is opened the first time it is selected.
     * Set to false to restore exactly like before (all tabs opened at launch).
     */
    private static final boolean LAZY_TAB_RESTORE = true;

    /**
     * [KILL] A tab whose page process dies is brought back (see onSessionGone). A page that keeps
     * killing its process must not be reloaded for ever: when the same tab dies more than
     * MAX_QUICK_DEATHS times within DEATH_WINDOW_MS the tab is closed, as it always used to be.
     */
    private static final int MAX_QUICK_DEATHS = 3;
    private static final long DEATH_WINDOW_MS = 30_000L;

    private static GeckoRuntime sRuntime;

    /** [INCOGNITO] Intent extra of a new window: its first tab is an incognito tab. */
    static final String EXTRA_START_PRIVATE = "com.spoongecko.browser.START_PRIVATE";
    static final String EXTRA_INITIAL_URL = "com.spoongecko.browser.INITIAL_URL";
    static final String EXTRA_OPEN_MODE = "com.spoongecko.browser.OPEN_MODE";
    static final String EXTRA_SOURCE_WINDOW_ID = "com.spoongecko.browser.SOURCE_WINDOW_ID";
    static final String EXTRA_INTERNAL_TOKEN = "com.spoongecko.browser.INTERNAL_TOKEN";
    static final String OPEN_MODE_HISTORY_DEFAULT = "history_default";
    static final String OPEN_MODE_NEW_TAB = "new_tab";
    static final String OPEN_MODE_NEW_INCOGNITO_TAB = "new_incognito_tab";

    private static final String INTERNAL_INTENT_TOKEN = java.util.UUID.randomUUID().toString();

    static Intent markInternalIntent(Intent intent) {
        if (intent != null) {
            intent.putExtra(EXTRA_INTERNAL_TOKEN, INTERNAL_INTENT_TOKEN);
        }
        return intent;
    }

    private static boolean hasTrustedInternalToken(Intent intent) {
        return intent != null
                && INTERNAL_INTENT_TOKEN.equals(intent.getStringExtra(EXTRA_INTERNAL_TOKEN));
    }

    private static final java.util.concurrent.atomic.AtomicInteger NEXT_WINDOW_ID =
            new java.util.concurrent.atomic.AtomicInteger(1);

    /**
     * [WINDOW] Every browser window that exists: the MainActivity and any BrowserWindowActivity
     * opened with "New window". They share one engine (GeckoRuntime) but each has its own tabs.
     * Main thread only.
     */
    private static final List<MainActivity> WINDOWS = new ArrayList<>();
    /**
     * [WINDOW] The window that the translation banner and the extension buttons are currently set
     * up for. Each of those exists once for the whole app, so they follow the window that was
     * last in front (see onResume / onWindowFocusChanged); a window that is destroyed gives them up.
     */
    private static MainActivity translatorOwner;
    private static MainActivity extensionOwner;
    private final int windowId = NEXT_WINDOW_ID.getAndIncrement();

    private TabManager tabManager;
    private GeckoView geckoView;
    private PullToRefreshLayout pullRefresh;
    private HistoryStore history;

    private View urlBarPanel;
    private View urlInputContainer;
    private EditText urlBar;
    private ImageView urlFavicon;
    private ImageView urlSecurityIcon;
    private ImageButton urlActionButton;
    private EditText searchBar;
    private TextView searchBarHint;
    private boolean searchBarCentered = false;
    private View homePanelView;
    private TextView homeModeBadge;
    private View homeBookmarksSection;
    private GridLayout homeBookmarksGrid;
    private List<BookmarkEntity> homeBookmarksCache = new ArrayList<>();
    private FrameLayout tabButton;
    private TextView tabCountText;
    private ImageButton forwardButton;
    private LinearLayout extensionActions;
    private ImageButton menuButton;
    private View tabGroupBar;
    private View tabGroupBarBadge;
    private View tabGroupBarDot;
    private TextView tabGroupBarTitle;
    private android.widget.HorizontalScrollView tabGroupBarScroll;
    private LinearLayout tabGroupBarTabs;
    private ImageButton tabGroupBarAdd;
    private View tabGroupUndoBar;
    private TextView tabGroupUndoText;
    private TextView tabGroupUndoBtn;
    private Dialog activeGroupDialog;
    private TabManager.ClosedGroupUndo pendingMainGroupUndo;
    private final Runnable mainGroupUndoTimeout = this::hideMainGroupUndoBanner;
    private boolean lastTabButtonGroupApplied = false;
    private int lastTabButtonGroupColor = 0;
    private boolean lastTabButtonPrivate = false;

    private ScreenController screen;
    private SuggestionsController suggestions;
    private PopupsController popups;
    private BrowserDialogs dialogs;
    private SiteSettingsDialogs siteSettingsDialogs;
    private BrowserPrompts prompts;
    private BrowserDelegates delegates;
    private DragDropController dragDrop;

    BrowserPrompts getPrompts() { return prompts; }
    private FindInPageController findInPage; // [FIND] the find-in-page bar
    private TabSwitcher tabSwitcher; // [TABS] Chrome-style tab switcher
    private HistoryDialog historyDialog;   // [HISTORY] history with Newest / Oldest / Site order
    private BookmarkRepository bookmarks;  // [BOOKMARKS] Room-backed persistent bookmarks
    private BookmarksDialog bookmarksDialog;
    private BookmarkSync bookmarkSync;
    /** [TABS] Set once the last tab was closed from the tab switcher and the browser is exiting. */
    private boolean leavingWithNoTabs = false;
    private GeckoSession.PermissionDelegate.Callback pendingPermissionCallback;

    private View incognitoLockOverlay;
    private boolean pendingSwitcherAfterUnlock = false;
    private boolean autoPromptedForCurrentLock = false;
    private int lastSecIconVis = -1;
    private int lastActionBtnVis = -1;
    private int lastUrlActionIconRes = 0;
    private int lastSecBadgeState = -1;
    private Boolean lastCompactToolbar = null;
    private Boolean lastCrampedUrlBar = null;
    private Boolean lastCompactGroupBar = null;
    private int lastToolbarPanelWidthPx = -1;
    private int lastUrlContainerWidthPx = -1;
    private boolean lastExtensionBarVisible = false;
    private boolean lastExtensionTouchVis = false;
    private int lastExtensionSyncWidthPx = -1;
    private int lastExtensionExpectedWidthPx = -1;
    private Runnable pendingToolbarTouchDelegateRunnable;
    private Runnable pendingUrlTouchDelegateRunnable;
    private Object backInvokedCallback;
    private boolean skipNextUrlRevertOnBlur = false;
    private boolean lastTypedUrlEmpty = true;
    private String lastTabGroupBarSignature = null;

    /** [LAN] Address waiting for the local-network permission prompt (null = none showing). */
    private String pendingLocalNetworkUrl;
    /** [LAN] Address to load when the user returns from Settings with access granted. */
    private String retryAfterSettingsUrl;
    /** [LAN] & Site Info dialogs while up: onDestroy() closes them cleanly. */
    private Dialog localNetworkPrompt;
    private Dialog localNetworkDenied;
    private Dialog siteInfoDialog;
    private Dialog externalAppDialog;

    /** True while this activity is being destroyed — blocks tab revival below. */
    private boolean destroying = false;

    /** [MEDIA] True between onResume and onPause. */
    private boolean resumed = false;
    /** [WINDOW] True between onStart and onStop so visible split-screen windows stay active. */
    private boolean started = false;
    /**
     * [PERF] Retain PRIORITY_HIGH on the active tab across minimizing/Recents with no
     * fixed timer, relying on setActive(false), device-tier cache bounds, background tab
     * hibernation, and OS trim/low-memory signals to release priority only under pressure.
     */
    private static Boolean sLowRamTier;
    private boolean backgroundPriorityRetained = false;
    private static final String PREF_SCRIPT_CHANGE_UPDATE_MODE =
            "layout.accessiblecaret.script_change_update_mode";
    private Runnable pendingSyntheticLongPressStart;
    private Runnable pendingSyntheticLongPressUp;
    private Runnable pendingSelectTextStep;
    private Runnable pendingSelectTextFallback;
    private Runnable pendingRestoreCaretPrefTask;
    private long selectTextAttemptSeq = 0L;
    private long waitingSelectionAttemptId = 0L;
    private GeckoSession waitingSelectionSession;
    private boolean scriptCaretPrefModified = false;
    private boolean dispatchingSyntheticTouch = false;
    private boolean syntheticTouchDown = false;
    private long syntheticTouchDownTime = 0L;
    private float syntheticTouchX = 0f;
    private float syntheticTouchY = 0f;
    /** [PERF] Cached toolbar chrome state to avoid re-applying identical insets/backgrounds on resume. */
    private Boolean appliedBottomToolbar;
    private Boolean appliedPrivateChrome;
    /** [MEDIA] The tab that was active before the current one (its priority is lowered on a switch). */
    private Tab lastActiveTab;

    /**
     * [FULLSCREEN] The tab whose page is in fullscreen (a manga reader, a video), or null.
     * While it is set the toolbar is hidden, and Back must take the page out of fullscreen
     * instead of navigating: see leaveFullScreen().
     */
    private Tab fullScreenTab;

    private static synchronized GeckoRuntime ensureRuntime(Activity activity) {
        if (sRuntime == null) {
            // Runtime creation (and its settings) lives in ExtensionManager so
            // background update checks can create the same runtime without a UI.
            sRuntime = ExtensionManager.get().ensureRuntime(activity.getApplicationContext());
        }
        return sRuntime;
    }

    /**
     * [WINDOW] Whether this window's tabs are the ones kept on the device, to be brought back at
     * the next start. True for the main window. A window opened with "New window"
     * (BrowserWindowActivity) overrides it: it must neither read the saved tabs (they belong to
     * the main window and would open twice) nor write them (it would replace the main window's).
     * Its tabs still survive being re-created by Android; they just are not kept across a restart.
     */
    protected boolean ownsSavedTabs() {
        return true;
    }

    static MainActivity findWindowById(int id) {
        if (id <= 0) return null;
        for (int i = WINDOWS.size() - 1; i >= 0; i--) {
            final MainActivity w = WINDOWS.get(i);
            if (w != null && w.windowId == id && !w.destroying && !w.isFinishing() && !w.isDestroyed()) {
                return w;
            }
        }
        return null;
    }

    static MainActivity getTopActiveWindow() {
        for (int i = WINDOWS.size() - 1; i >= 0; i--) {
            final MainActivity w = WINDOWS.get(i);
            if (w != null && !w.destroying && !w.isFinishing() && !w.isDestroyed() && w.hasWindowFocus()) {
                return w;
            }
        }
        for (int i = WINDOWS.size() - 1; i >= 0; i--) {
            final MainActivity w = WINDOWS.get(i);
            if (w != null && !w.destroying && !w.isFinishing() && !w.isDestroyed() && w.resumed) {
                return w;
            }
        }
        for (int i = WINDOWS.size() - 1; i >= 0; i--) {
            final MainActivity w = WINDOWS.get(i);
            if (w != null && !w.destroying && !w.isFinishing() && !w.isDestroyed() && w.started) {
                return w;
            }
        }
        for (int i = WINDOWS.size() - 1; i >= 0; i--) {
            final MainActivity w = WINDOWS.get(i);
            if (w != null && !w.destroying && !w.isFinishing() && !w.isDestroyed()) {
                return w;
            }
        }
        return null;
    }

    void openFromSettings(String url, String openMode) {
        if (destroying || tabManager == null || url == null || url.trim().isEmpty()) return;
        if (tabSwitcher != null) tabSwitcher.dismiss();
        if (popups != null) popups.dismissAll();
        if (historyDialog != null) historyDialog.dismiss();
        if (bookmarksDialog != null) bookmarksDialog.dismiss();
        final String trimmed = url.trim();
        final String lower = trimmed.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            if (ExtensionManager.isAllowedExtensionTabUrl(trimmed, true)) {
                openExtensionTab(trimmed, true);
            }
            return;
        }
        if (OPEN_MODE_NEW_TAB.equals(openMode)) {
            openUrlInNewTab(trimmed, false);
        } else if (OPEN_MODE_NEW_INCOGNITO_TAB.equals(openMode)) {
            openUrlInNewTab(trimmed, true);
        } else if (OPEN_MODE_HISTORY_DEFAULT.equals(openMode)) {
            openUrlFromHistory(trimmed);
        } else {
            openUrlFromHistory(trimmed);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // [WINDOW] Written down before anything else, so every later step can tell whether this is
        // the first window of the process (the only one that tidies up after a previous run).
        final boolean firstWindow = WINDOWS.isEmpty();
        WINDOWS.add(this);

        // [C5] If the previous run crashed, show its stack trace first so it
        // can be copied/shared from the phone (no adb available in this setup).
        App.showLastCrashIfAny(this);

        // Fix for the startup crash (C2): content must be attached BEFORE any
        // controller looks up views; ScreenController is created exactly once.
        setContentView(R.layout.activity_main);

        geckoView = findViewById(R.id.geckoview);
        if (geckoView != null) geckoView.setAutofillEnabled(true);
        pullRefresh = findViewById(R.id.pull_refresh);
        urlBar = findViewById(R.id.url_bar);
        urlFavicon = findViewById(R.id.url_favicon);
        if (urlFavicon != null) FaviconStore.applyRoundedOutline(urlFavicon, 4f);
        urlSecurityIcon = findViewById(R.id.url_security_icon);
        urlActionButton = findViewById(R.id.url_action_button);
        searchBar = findViewById(R.id.search_bar);
        searchBarHint = findViewById(R.id.search_bar_hint);
        homePanelView = findViewById(R.id.home_panel);
        homeModeBadge = findViewById(R.id.home_mode_badge);
        homeBookmarksSection = findViewById(R.id.home_bookmarks_section);
        homeBookmarksGrid = findViewById(R.id.home_bookmarks_grid);
        final View manageBookmarks = findViewById(R.id.home_bookmarks_manage);
        if (manageBookmarks != null) {
            manageBookmarks.setOnClickListener(v -> onShowBookmarks());
        }
        final String searchHint = BrowserSettings.homeSearchHint(this);
        if (searchBarHint != null) {
            searchBarHint.setText(searchHint);
        } else {
            searchBar.setHint(searchHint);
        }
        searchBar.setContentDescription(searchHint);
        syncSearchBarAlignment();
        tabButton = findViewById(R.id.tab_button);
        tabCountText = findViewById(R.id.tab_count_text);
        forwardButton = findViewById(R.id.forward_button);
        menuButton = findViewById(R.id.menu_button);
        urlBarPanel = findViewById(R.id.url_bar_panel);
        urlInputContainer = findViewById(R.id.url_input_container);
        ListView suggestionsList = findViewById(R.id.suggestions_list);
        extensionActions = findViewById(R.id.extension_actions);
        incognitoLockOverlay = findViewById(R.id.incognito_lock_overlay);
        tabGroupBar = findViewById(R.id.tab_group_bar);
        tabGroupBarBadge = findViewById(R.id.tab_group_bar_badge);
        tabGroupBarDot = findViewById(R.id.tab_group_bar_dot);
        tabGroupBarTitle = findViewById(R.id.tab_group_bar_title);
        tabGroupBarScroll = findViewById(R.id.tab_group_bar_scroll);
        tabGroupBarTabs = findViewById(R.id.tab_group_bar_tabs);
        tabGroupBarAdd = findViewById(R.id.tab_group_bar_add);
        tabGroupUndoBar = findViewById(R.id.tab_group_undo_bar);
        tabGroupUndoText = findViewById(R.id.tab_group_undo_text);
        tabGroupUndoBtn = findViewById(R.id.tab_group_undo_btn);
        setupTabGroupBarControls();

        DialogFit.capContentWidth(findViewById(R.id.home_content_column), 560, 24);
        DialogFit.capContentWidth(incognitoLockOverlay, 436, 28);

        if (urlBarPanel != null) {
            urlBarPanel.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
                final int w = r - l;
                if (w > 0 && w != lastToolbarPanelWidthPx) {
                    lastToolbarPanelWidthPx = w;
                    v.post(() -> {
                        if (destroying || isFinishing()) return;
                        applyResponsiveToolbarLayout();
                        updateToolbarState();
                        if (tabGroupBar != null && tabGroupBar.getVisibility() == View.VISIBLE) {
                            updateTabGroupBar();
                        }
                    });
                }
            });
        }
        if (extensionActions != null) {
            extensionActions.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
                final int w = r - l;
                final boolean vis = v.getVisibility() == View.VISIBLE && w > 0;
                final float density = getResources().getDisplayMetrics().density;
                final int expectedExtW = Math.round((isCompactToolbarWidth() ? 38f : 40f) * density);
                final boolean visChanged = vis != lastExtensionBarVisible;
                final boolean singleChild = v instanceof ViewGroup && ((ViewGroup) v).getChildCount() == 1;
                final boolean sizeMismatchNeedsSync = vis
                        && singleChild
                        && Math.abs(w - expectedExtW) > 2
                        && (w != lastExtensionSyncWidthPx || expectedExtW != lastExtensionExpectedWidthPx);
                if (visChanged || sizeMismatchNeedsSync) {
                    lastExtensionBarVisible = vis;
                    lastExtensionSyncWidthPx = w;
                    lastExtensionExpectedWidthPx = expectedExtW;
                    v.post(() -> {
                        if (destroying || isFinishing()) return;
                        applyResponsiveToolbarLayout();
                        if (visChanged) {
                            updateToolbarState();
                        }
                    });
                }
            });
        }
        if (urlInputContainer != null) {
            urlInputContainer.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
                final int w = r - l;
                final int h = b - t;
                if (w != (or - ol) || h != (ob - ot)) {
                    if (w > 0 && w != lastUrlContainerWidthPx) {
                        lastUrlContainerWidthPx = w;
                        v.post(() -> {
                            if (destroying || isFinishing()) return;
                            updateUrlBarDecorations();
                        });
                    }
                    refreshUrlContainerTouchDelegates();
                }
            });
        }
        if (urlSecurityIcon != null) {
            urlSecurityIcon.setOnClickListener(v -> showSiteInfoDialog());
        }
        final View unlockBtn = findViewById(R.id.btn_unlock_incognito);
        if (unlockBtn != null) {
            unlockBtn.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                IncognitoLockController.requestUnlock(this, this::onIncognitoUnlocked, null);
            });
        }
        final View openNormalBtn = findViewById(R.id.btn_incognito_open_normal);
        if (openNormalBtn != null) {
            openNormalBtn.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                pendingSwitcherAfterUnlock = false;
                newTab(false);
            });
        }

        if (geckoView instanceof BrowserGeckoView) {
            ((BrowserGeckoView) geckoView).setOnTouchStartListener(() -> {
                if (!dispatchingSyntheticTouch) {
                    cancelSyntheticLongPress();
                }
                clearBarFocusIfFocused();
            });
        }
        if (homePanelView != null) {
            homePanelView.setOnTouchListener((v, ev) -> {
                if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    clearBarFocusIfFocused();
                }
                return false;
            });
        }
        history = new HistoryStore(this);
        bookmarks = BookmarkRepository.get(this);

        screen = new ScreenController(this);
        screen.makeImmersive();
        screen.installFlashGuard();
        screen.setupWindowInsets();
        applyToolbarChrome();
        applyResponsiveToolbarLayout();
        new Handler(Looper.getMainLooper()).postDelayed(screen::removeFlashGuard, 1500);
        refreshHomeBookmarks();

        if (pullRefresh != null) {
            pullRefresh.setCanPullCallback(() -> {
                final Tab t = tabManager == null ? null : tabManager.getActiveTab();
                return !destroying
                        && screen != null
                        && !screen.isHomePanelVisible()
                        && fullScreenTab == null
                        && canReloadTab(t)
                        && t.scrollY <= 24;
            });
            pullRefresh.setOnRefreshListener(() -> {
                final Tab t = tabManager == null ? null : tabManager.getActiveTab();
                if (canReloadTab(t)) {
                    reloadTab(t);
                } else if (pullRefresh != null) {
                    pullRefresh.setRefreshing(false);
                }
            });
        }

        suggestions = new SuggestionsController(this, urlBar, suggestionsList, history);
        suggestions.setListener(this);

        tabManager = new TabManager();
        tabManager.setListener(this);

        popups = new PopupsController(this, geckoView, menuButton, this);
        dialogs = new BrowserDialogs(this);
        siteSettingsDialogs = new SiteSettingsDialogs(this);
        prompts = new BrowserPrompts(this);
        delegates = new BrowserDelegates(this, this, prompts);
        
        // [TABS] Chrome-style tab switcher, opened by the tab button.
        tabSwitcher = new TabSwitcher(this, tabManager, geckoView, new TabSwitcher.Host() {
            @Override public void openNewTab() { newTab(); }
            @Override public void openNewIncognitoTab() { newIncognitoTab(); }
            @Override public void openNewTabInGroup(String groupId) { openNewTabInGroupInternal(groupId); }
            @Override public void tabsEdited() { persistAllTabs(); }
            @Override public boolean isHomePanelShown() { return screen.isHomePanelVisible(); }
            @Override public void closeAllTabsAndExit() { leaveWithNoTabs(); }
            @Override public void bookmarkTabGroup(TabGroup group) { bookmarkTabGroupInternal(group); }
            @Override public void restoreClosedGroup(TabManager.ClosedGroupUndo undo) { restoreClosedGroupInternal(undo); }
        });

        historyDialog = new HistoryDialog(this, history);   // [HISTORY]
        bookmarksDialog = new BookmarksDialog(this, bookmarks);   // [BOOKMARKS]
        bookmarksDialog.setOnChanged(this::refreshHomeBookmarks);
        bookmarkSync = new BookmarkSync(this, bookmarks, () -> {
            if (bookmarksDialog != null) bookmarksDialog.refreshIfShowing();
            refreshHomeBookmarks();
        });
        bookmarksDialog.setTransferHandlers(bookmarkSync::startImport, bookmarkSync::startExport);
        // [TRANSLATE] Page translation. Its banner floats over the page; bound before any tab is attached.
        PageTranslator.get().bind(this, (FrameLayout) findViewById(R.id.content_container), tabManager);            
        translatorOwner = this;   // [WINDOW] the translator is set up for this window now
        // [FIND] Created before restoreTabs(): switching to the restored tab
        // (which happens inside restoreTabs) must find the controller in place.
        findInPage = new FindInPageController(this, this);

        // [MEDIA] Background playback: keep the process priority of playing pages high.
        // [WINDOW] The media controller exists once, so a change is applied to the tabs of EVERY
        // window: a page playing in a window that is not in front must keep its priority.
        registerMediaListener();

        setupBackHandler();
        setupInputHandlers();

        sRuntime = ensureRuntime(this);
        applySelectionColor();   // [SELECT] visible text-selection highlight on dark pages
        applyZoomIsolationPrefs();   // [ZOOM] keep pinch/page zoom isolated per tab
        restoreScriptCaretPref();   // [SELECT] clear any leftover temporary caret pref
        PdfSupport.enableViewer(this);   // [PDF] GeckoView ships its PDF viewer switched off
        PageTranslator.enableOffers(sRuntime);   // [TRANSLATE] the engine may offer to translate pages

        // --- Extension support -------------------------------------------------
        ExtensionManager.get().initialize(this);
        ExtensionManager.get().setHost(this);
        ExtensionManager.get().attachToolbar(extensionActions);
        extensionOwner = this;   // [WINDOW] the extension buttons are set up for this window now
        ExtensionManager.get().maybeCheckForUpdatesOnStartup();
        dragDrop = new DragDropController(
                this,
                geckoView,
                (FrameLayout) findViewById(R.id.content_container),
                screen,
                tabManager,
                prompts.getFilePicker());
        dragDrop.setFaviconListener(this::onFaviconFromPort);
        // [DOWNLOAD] leftovers of a run that was killed. Only the first window of the process may
        // do this: a window opened later would clear the notifications of downloads in progress.
        if (firstWindow) {
            DownloadEngine.get(this).clearStaleNotifications();
            ExternalAppOpener.warmBrowserCacheAsync(this);
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                if (!destroying && !isFinishing() && !isDestroyed()) {
                    AppUpdateManager.maybeAutoCheckIfDue(this);
                }
            }, 5000L);
        }
        // -------------------------------------------------------------------------

        restoreTabs(savedInstanceState);

        updateTabCount();

        // [DEFAULT] The app was started by a link from another app (it is the default browser, or
        // was picked in "Open with"). Only on a fresh start: when Android re-creates the activity
        // it hands back savedInstanceState, and the same intent must not open the page again.
        if (savedInstanceState == null) {
            final Intent launchIntent = getIntent();
            if (!openInitialExtraUrl(launchIntent, !ownsSavedTabs())) {
                if (launchIntent != null
                        && AppUpdateManager.ACTION_SHOW_UPDATE.equals(launchIntent.getAction())) {
                    handleShowAppUpdateIntent();
                } else {
                    openLinkFromIntent(launchIntent);
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // [DEFAULT] Links from other apps
    // ------------------------------------------------------------------

    /**
     * A link arrives while the app is already running (MainActivity is singleTask, so Android
     * delivers it here instead of starting a second copy, which would restore the same tabs a
     * second time). The launcher icon, a notification or "up" navigation arrive here too, as
     * intents without a link: they are not ours to act on.
     */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (destroying || tabManager == null) return;
        if (intent != null && AppUpdateManager.ACTION_SHOW_UPDATE.equals(intent.getAction())) {
            setIntent(intent);
            handleShowAppUpdateIntent();
            return;
        }
        if (openInitialExtraUrl(intent, false)) {
            setIntent(intent);
            return;
        }
        if (linkFromIntent(intent) == null) return;
        setIntent(intent);
        openLinkFromIntent(intent);
    }

    private void handleShowAppUpdateIntent() {
        if (destroying || isFinishing() || isDestroyed()) return;
        if (tabSwitcher != null) tabSwitcher.dismiss();
        if (popups != null) popups.dismissAll();
        if (historyDialog != null) historyDialog.dismiss();
        if (bookmarksDialog != null) bookmarksDialog.dismiss();

        if (AppUpdateManager.handleShowUpdateIntent(this)) {
            return;
        }

        final AppUpdateClient.ReleaseInfo cached =
                AppUpdateManager.getCachedAvailableUpdate(this);
        if (cached != null) {
            AppUpdateManager.showUpdateDialog(
                    this, cached, AppUpdateManager.getInstalledVersionName(this), null);
            return;
        }
        AppUpdateManager.checkAsync(this, false, outcome -> {
            if (destroying || isFinishing() || isDestroyed()) return;
            if (outcome.type == AppUpdateManager.CheckOutcome.Type.UPDATE_AVAILABLE) {
                AppUpdateManager.showUpdateDialog(
                        this, outcome.release, outcome.installedVersion, null);
            }
        });
    }

    private static String safeWebUrl(String raw) {
        if (raw == null) return null;
        final String trimmed = raw.trim();
        if (trimmed.isEmpty()) return null;
        final Uri uri = Uri.parse(trimmed);
        final String scheme = uri.getScheme();
        if (scheme == null) return null;
        final String lower = scheme.toLowerCase(java.util.Locale.ROOT);
        if (!"http".equals(lower) && !"https".equals(lower)) return null;
        return trimmed;
    }

    private boolean openInitialExtraUrl(Intent intent, boolean allowUntrustedHttp) {
        if (intent == null || destroying || tabManager == null) return false;
        final boolean trusted = hasTrustedInternalToken(intent);
        if (!trusted && !allowUntrustedHttp) return false;
        final String raw = intent.getStringExtra(EXTRA_INITIAL_URL);
        if (raw == null || raw.trim().isEmpty()) return false;
        final String trimmed = raw.trim();
        final String webUrl = safeWebUrl(trimmed);
        final String mode = trusted ? intent.getStringExtra(EXTRA_OPEN_MODE) : null;
        if (webUrl != null) {
            if (tabSwitcher != null) tabSwitcher.dismiss();
            if (popups != null) popups.dismissAll();
            if (historyDialog != null) historyDialog.dismiss();
            if (bookmarksDialog != null) bookmarksDialog.dismiss();
            if (OPEN_MODE_NEW_TAB.equals(mode)) {
                openUrlInNewTab(webUrl, false);
            } else if (OPEN_MODE_NEW_INCOGNITO_TAB.equals(mode)) {
                openUrlInNewTab(webUrl, true);
            } else if (OPEN_MODE_HISTORY_DEFAULT.equals(mode)) {
                openUrlFromHistory(webUrl);
            } else {
                navigateToUrl(webUrl);
                updateToolbarState();
                updateTabCount();
            }
            return true;
        }
        if (trusted && ExtensionManager.isAllowedExtensionTabUrl(trimmed, true)) {
            if (tabSwitcher != null) tabSwitcher.dismiss();
            if (popups != null) popups.dismissAll();
            if (historyDialog != null) historyDialog.dismiss();
            if (bookmarksDialog != null) bookmarksDialog.dismiss();
            openExtensionTab(trimmed, true);
            return true;
        }
        return false;
    }

    /**
     * [DEFAULT] The web address of an "open this link" intent, or null for anything else. Only
     * http and https are accepted: the activity is exported, so any app can send it an intent,
     * and a javascript:, file: or content: address from outside must never be loaded.
     */
    private static String linkFromIntent(Intent intent) {
        if (intent == null || !Intent.ACTION_VIEW.equals(intent.getAction())) return null;
        final Uri data = intent.getData();
        if (data == null || data.getScheme() == null) return null;
        final String scheme = data.getScheme().toLowerCase(java.util.Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) return null;
        final String url = data.toString();
        return url.isEmpty() ? null : url;
    }

    /**
     * [DEFAULT] Opens a link from another app. An empty home tab is used as it is; otherwise the
     * link gets a tab of its own, so the pages already open are left alone.
     */
    private void openLinkFromIntent(Intent intent) {
        final String url = linkFromIntent(intent);
        if (url == null || destroying || tabManager == null) return;
        // What was open on top of the page (tab list, menu, history) is not what the user is
        // waiting for now.
        if (tabSwitcher != null) tabSwitcher.dismiss();
        if (popups != null) popups.dismissAll();
        if (historyDialog != null) historyDialog.dismiss();
        if (bookmarksDialog != null) bookmarksDialog.dismiss();

        final String mode = hasTrustedInternalToken(intent)
                ? intent.getStringExtra(EXTRA_OPEN_MODE) : null;
        if (OPEN_MODE_NEW_TAB.equals(mode)) {
            openUrlInNewTab(url, false);
            return;
        }
        if (OPEN_MODE_NEW_INCOGNITO_TAB.equals(mode)) {
            openUrlInNewTab(url, true);
            return;
        }
        if (OPEN_MODE_HISTORY_DEFAULT.equals(mode)) {
            openUrlFromHistory(url);
            return;
        }

        final Tab active = tabManager.getActiveTab();
        // A tab whose session is not open (revived after its page process died, see
        // onSessionGone) cannot be loaded into: it gets the same treatment as a tab in use.
        // [INCOGNITO] A link from outside belongs in a normal tab, never in an incognito one.
        if (active == null || active.awaitingOpen || !active.session.isOpen()
                || active.isPrivate || !isActiveTabEmpty()) {
            addNewTab(null);
            suggestions.setText("");
        }
        navigateToUrl(url);
        updateToolbarState();
        updateTabCount();
    }

    // ------------------------------------------------------------------
    // Input wiring
    // ------------------------------------------------------------------
    private void setupInputHandlers() {
        urlBar.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_GO
                    || actionId == EditorInfo.IME_ACTION_DONE
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                String input = urlBar.getText().toString().trim();
                if (!TextUtils.isEmpty(input)) {
                    skipNextUrlRevertOnBlur = true;
                    navigateFromInput(input);
                }
                urlBar.clearFocus();
                skipNextUrlRevertOnBlur = false;
                screen.hideKeyboard();
                suggestions.hide();
                updateToolbarState();
                return true;
            }
            return false;
        });

        searchBar.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                syncSearchBarAlignment();
            }
        });
        searchBar.setOnFocusChangeListener((v, hasFocus) -> {
            if (hasFocus && suggestions != null && suggestions.isVisible()) {
                suggestions.hide();
            }
        });
        searchBar.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH
                    || actionId == EditorInfo.IME_ACTION_GO
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                String q = searchBar.getText().toString().trim();
                if (!TextUtils.isEmpty(q)) {
                    navigateToUrl(BrowserSettings.searchUrlForQuery(MainActivity.this, q));
                    searchBar.setText("");
                    searchBar.clearFocus();
                    updateToolbarState();
                }
                screen.hideKeyboard();
                return true;
            }
            return false;
        });
            
        if (urlActionButton != null) {
            urlActionButton.setOnClickListener(v -> {
                if (urlBar.hasFocus()) {
                    if (urlBar.getText().length() > 0) {
                        urlBar.setText("");
                    }
                } else {
                    onReload();
                }
            });
        }
        urlBar.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                final boolean empty = (s == null || s.length() == 0);
                if (empty != lastTypedUrlEmpty || urlBar == null || !urlBar.hasFocus()) {
                    updateUrlBarDecorations();
                }
            }
        });
        setupUrlBarTabSwipeGesture();

        tabButton.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            if (windowHasPrivateTab() && IncognitoLockController.isLocked(this)) {
                pendingSwitcherAfterUnlock = true;
                IncognitoLockController.requestUnlock(this, this::onIncognitoUnlocked,
                        () -> pendingSwitcherAfterUnlock = false);
                return;
            }
            tabSwitcher.open();
        });   // [TABS]
        tabButton.setOnLongClickListener(v -> {
            if (!BrowserSettings.isTabGroupsEnabled(this)
                    || tabManager == null || isActiveTabPrivacyLocked()) {
                return false;
            }
            final Tab active = tabManager.getActiveTab();
            if (active == null) return false;
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            final TabGroup group = tabManager.getGroupForTab(active);
            if (group != null) {
                showTabGroupBarMenu(group);
            } else {
                showGroupTabQuickActions(active);
            }
            return true;
        });
        forwardButton.setOnClickListener(v -> {
            Tab t = tabManager.getActiveTab();
            if (t != null && t.canGoForward) stepHistory(t, true);   // [BACK]
        });

        findViewById(R.id.menu_button).setOnClickListener(v -> {
            ensureActiveForPopup();
            popups.showMenu();
        });
    }

    private void syncSearchBarAlignment() {
        if (searchBar == null) return;
        final Editable text = searchBar.getText();
        final boolean hasText = text != null && text.length() > 0;
        if (searchBarHint != null) {
            final int vis = hasText ? View.GONE : View.VISIBLE;
            if (searchBarHint.getVisibility() != vis) {
                searchBarHint.setVisibility(vis);
            }
        }
        if (hasText != searchBarCentered) {
            searchBarCentered = hasText;
            searchBar.setGravity(hasText
                    ? Gravity.CENTER
                    : (Gravity.CENTER_VERTICAL | Gravity.START));
        }
    }

    private void setupBackHandler() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                final android.window.OnBackInvokedCallback cb = this::handleBackAction;
                getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                        android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb);
                backInvokedCallback = cb;
            } catch (Exception e) { Log.w(TAG, "register back callback failed", e); }
        }
    }

    private void handleBackAction() {
        // [FULLSCREEN] While a page is fullscreen nothing else is on screen, so Back first takes
        // the page out of fullscreen and stays on it (like other browsers). Without this, Back
        // navigated the history instead and fullscreen only ended because the page was left.
        if (fullScreenTab != null) {
            leaveFullScreen();
            return;
        }
        // [M1-fix] Close the suggestion dropdown first — it used to stay open
        // while the page navigated back underneath it.
        if (suggestions != null && suggestions.isVisible()) {
            suggestions.hide();
            return;
        }
        // [FIND] Close the find bar before anything else — like the suggestions
        // dropdown, it must not survive the first back press.
        if (findInPage != null && findInPage.isVisible()) {
            findInPage.close();
            return;
        }
        if ((urlBar != null && urlBar.hasFocus()) || (searchBar != null && searchBar.hasFocus())) {
            clearBarFocusIfFocused();
            return;
        }
        Tab t = tabManager.getActiveTab();
        if (t != null && t.canGoBack) { stepHistory(t, false); return; }   // [BACK]
        // [BACK] Nothing left to go back to in this tab. A tab that was opened from another tab
        // (a link, window.open, "Open link in new tab") is closed and the tab that opened it is
        // shown again, as in other browsers. Any other tab shows the home page IN PLACE of its
        // first page (see goHomeInPlace): the old goHome() here added a history entry, so the
        // next Back stepped onto the page again and the exit confirmation was never reached.
        if (t != null && closeToOpener(t)) return;
        if (!screen.isHomePanelVisible()) { goHomeInPlace(); return; }
        // [BACK] The tab is at the home page with no history left. With other tabs open it is
        // closed and a remaining tab is shown (that tab's own Back then works the same way);
        // only when it is the last tab does Back ask whether to exit.
        if (t != null && closeTabShowRemaining(t)) return;
        showExitConfirmation();
    }

    @SuppressWarnings("deprecation")
    @Override public void onBackPressed() { handleBackAction(); }

    // ------------------------------------------------------------------
    // Tab lifecycle
    // ------------------------------------------------------------------
    /**
     * [SELECT] Attaches every delegate a tab needs: the normal browser delegates plus the
     * text-selection menu that has an extra "Search" item. One place, so no tab (restored,
     * opened by a link, created by an extension) can miss it.
     */
    private void attachDelegates(Tab tab) {
        delegates.attach(tab);
        tab.session.setSelectionActionDelegate(
                new SearchSelectionDelegate(this, this::searchSelectedText, (session, selection) -> {
                    if (waitingSelectionAttemptId != 0L && session == waitingSelectionSession) {
                        onNativeSelectionActionShown();
                    }
                }));
        PageTranslator.get().attach(tab);   // [TRANSLATE]
        ExtensionManager.get().registerTabSession(tab.session);
        if (dragDrop != null) dragDrop.attachSession(tab.session);
    }

    /** [SELECT] "Search" in the selection menu: the selected text is searched in a new tab. */
    private void searchSelectedText(String text) {
        if (destroying || text == null || text.isEmpty()) return;
        // A new tab like "Open link in new tab": Back on its first page returns to this tab.
        onOpenInNewTab(BrowserSettings.searchUrlForQuery(this, text));
    }

    /**
     * [SELECT] Sets Gecko's selection highlight colour. Gecko checks the "ui.highlight"
     * override before the platform value, and restyles open pages when it changes. 55% opacity
     * keeps text readable on both white and black pages: on white it gives a light blue (black
     * text on it), on black a deep blue (white text on it), and both stand out from the page.
     */
    private void applySelectionColor() {
        try {
            GeckoPreferenceController.setGeckoPref(
                    "ui.highlight", SELECTION_HIGHLIGHT_COLOR,
                    GeckoPreferenceController.PREF_BRANCH_USER)
                    .exceptionally(e -> {
                        Log.w(TAG, "could not set the text selection colour", e);
                        return null;
                    });
        } catch (RuntimeException e) {
            Log.w(TAG, "could not set the text selection colour", e);
        }
    }

    private void applyZoomIsolationPrefs() {
        try {
            GeckoPreferenceController.setGeckoPref(
                    "browser.zoom.siteSpecific", Boolean.FALSE,
                    GeckoPreferenceController.PREF_BRANCH_USER)
                    .exceptionally(e -> {
                        Log.w(TAG, "could not disable site-specific zoom", e);
                        return null;
                    });
            GeckoPreferenceController.setGeckoPref(
                    "browser.zoom.updateBackgroundTabs", Boolean.FALSE,
                    GeckoPreferenceController.PREF_BRANCH_USER)
                    .exceptionally(e -> {
                        Log.w(TAG, "could not disable background tab zoom propagation", e);
                        return null;
                    });
        } catch (RuntimeException e) {
            Log.w(TAG, "could not apply zoom isolation prefs", e);
        }
    }

    private Tab addNewTab(GeckoSession.SessionState state) {
        return addNewTab(state, false);
    }

    /**
     * @param privateMode [INCOGNITO] make it an incognito tab (only for a tab without saved state:
     *                    saved tabs are never incognito)
     */
    private Tab addNewTab(GeckoSession.SessionState state, boolean privateMode) {
        Tab tab = (state != null) ? tabManager.createTabWithState(state)
                                  : tabManager.createTab(privateMode);
        if (state == null && BrowserSettings.isDefaultDesktopMode(this)) {
            setDesktopMode(tab, true);
        } else {
            DesktopMode.apply(tab.session, tab.desktopMode);
        }
        attachDelegates(tab);   // [SELECT]
        tab.session.open(sRuntime);
        tabManager.notifyTabsChanged();
        tabManager.notifyActiveChanged();
        return tab;
    }

    /**
     * [KILL] Opens a tab's session if it is not open yet. A session that was prepared but never
     * opened (a tab restored lazily after a restart, or revived after its page process died) is
     * opened the first time the tab is shown. When the tab has an address but no saved page state
     * (see Tab.reloadOnOpen) the address is loaded, so the tab is never left blank.
     */
    private void openSessionIfNeeded(Tab tab) {
        if (tab.session.isOpen()) return;
        tab.session.open(sRuntime);
        final String url = tab.reloadOnOpen;
        tab.reloadOnOpen = null;
        if (url != null && !url.isEmpty()) {
            tab.pendingLoadUrl = url;
            tab.failedUrl = null;
            tab.hasLoadError = false;
            tab.session.loadUri(url);
        }
    }

    private void restoreTabs(Bundle savedInstanceState) {
        // [F13] Restore order:
        //   1. savedInstanceState Bundle — survives process death AND activity
        //      recreation (Android re-delivers it even after the process is
        //      killed in the background). The old code ignored the Bundle
        //      completely and used static fields, which die with the process.
        //   2. Disk (TabPersistence) — survives the task being swiped away
        //      and cold starts. Previously broken (Parcel round-trip), fixed.
        //   3. Fresh tab with the home panel.
        if (savedInstanceState != null && savedInstanceState.containsKey(KEY_TAB_STATES)) {
            ArrayList<String> states = savedInstanceState.getStringArrayList(KEY_TAB_STATES);
            ArrayList<String> urls = savedInstanceState.getStringArrayList(KEY_TAB_URLS);
            ArrayList<String> titles = savedInstanceState.getStringArrayList(KEY_TAB_TITLES);
            final boolean[] desktopFlags = savedInstanceState.getBooleanArray(KEY_TAB_DESKTOP);
            ArrayList<String> tabGroupIds = savedInstanceState.getStringArrayList(KEY_TAB_GROUP_IDS);
            ArrayList<String> gIds = savedInstanceState.getStringArrayList(KEY_GROUPS_ID);
            ArrayList<String> gTitles = savedInstanceState.getStringArrayList(KEY_GROUPS_TITLE);
            int[] gColors = savedInstanceState.getIntArray(KEY_GROUPS_COLOR);
            boolean[] gCollapsed = savedInstanceState.getBooleanArray(KEY_GROUPS_COLLAPSED);
            if (gIds != null) {
                for (int i = 0; i < gIds.size(); i++) {
                    tabManager.restoreGroup(
                            gIds.get(i),
                            gTitles != null && i < gTitles.size() ? gTitles.get(i) : "",
                            gColors != null && i < gColors.length ? gColors[i] : 0,
                            gCollapsed != null && i < gCollapsed.length && gCollapsed[i]);
                }
            }
            if (states != null && !states.isEmpty()) {
                final int active = clampIndex(
                        savedInstanceState.getInt(KEY_ACTIVE_TAB, 0), states.size());
                for (int i = 0; i < states.size(); i++) {
                    String s = states.get(i);
                    GeckoSession.SessionState st = null;
                    if (s != null && !s.isEmpty()) {
                        try { st = GeckoSession.SessionState.fromString(s); }
                        catch (Exception ignored) {}
                    }
                    addRestoredTab(st,
                            urls != null && i < urls.size() ? urls.get(i) : "",
                            titles != null && i < titles.size() ? titles.get(i) : "",
                            !LAZY_TAB_RESTORE || i == active,
                            desktopFlags != null && i < desktopFlags.length && desktopFlags[i],
                            tabGroupIds != null && i < tabGroupIds.size() ? tabGroupIds.get(i) : "");
                }
                tabManager.pruneEmptyGroups();
                tabManager.switchTo(active);
                screen.showHomePanel(isActiveTabEmpty());
                updateTabGroupBar();
                return;
            }
        }

        // [WINDOW] The saved tabs belong to the main window. A window opened with "New window"
        // starts empty instead, or its tabs would be the main window's tabs opened a second time.
        if (ownsSavedTabs()) {
            TabPersistence.Restored disk = TabPersistence.load(this);
            if (!disk.states.isEmpty()) {
                for (TabPersistence.SavedGroup sg : disk.groups) {
                    tabManager.restoreGroup(sg.id, sg.title, sg.colorIndex, sg.collapsed);
                }
                final int active = clampIndex(disk.activeIndex, disk.states.size());
                for (int i = 0; i < disk.states.size(); i++) {
                    addRestoredTab(disk.states.get(i), disk.urls.get(i), disk.titles.get(i),
                            !LAZY_TAB_RESTORE || i == active,
                            i < disk.desktop.size() && disk.desktop.get(i),
                            i < disk.groupIds.size() ? disk.groupIds.get(i) : "");
                }
                tabManager.pruneEmptyGroups();
                tabManager.switchTo(active);
                screen.showHomePanel(isActiveTabEmpty());
                updateTabGroupBar();
                return;
            }
        }
        // [INCOGNITO] "New incognito window": the first tab of the new window is an incognito tab.
        // When Android re-creates the window the tabs come from the Bundle above, and incognito
        // tabs are never in it. A window of incognito tabs only therefore has nothing to restore
        // and starts over.
        // [FIX] It then starts over as the incognito window it was opened as. The extra used to be
        // read only when savedInstanceState == null, so the re-created window came back as a
        // regular one, and the tabs opened in it from then on were normal tabs.
        final Intent launchIntent = getIntent();
        final boolean startPrivate = (hasTrustedInternalToken(launchIntent) || !ownsSavedTabs())
                && launchIntent != null
                && launchIntent.getBooleanExtra(EXTRA_START_PRIVATE, false);
        addNewTab(null, startPrivate);
        screen.showHomePanel(true);
    }

    private static int clampIndex(int index, int count) {
        return Math.max(0, Math.min(index, count - 1));
    }

    private boolean isActiveTabEmpty() {
        Tab t = tabManager.getActiveTab();
        return TextUtils.isEmpty(displayUrlForTab(t));
    }

    /**
     * [F13] Creates a tab from a saved state and immediately restores its
     * url / title / latestState, so the URL bar, the home-panel visibility
     * and the NEXT disk save are all correct from the very first frame.
     * latestState in particular keeps the save chain unbroken: without it,
     * a quick re-minimize before any page event would lose the tab again.
     *
     * [PERF] With openNow == false the session is only prepared (state
     * restored, delegates attached) and NOT opened: no content process work
     * and no page load until the tab is first selected — onActiveTabChanged()
     * opens it then. The tab's saved state is untouched, so it is persisted
     * again unchanged in the meantime.
     */
    private Tab addRestoredTab(GeckoSession.SessionState state, String url, String title,
                               boolean openNow, boolean desktop, String groupId) {
        Tab tab = tabManager.createTabWithState(state);
        tab.url = url == null ? "" : url;
        tab.title = title == null ? "" : title;
        if (groupId != null && !groupId.isEmpty() && tabManager.getGroup(groupId) != null) {
            tab.groupId = groupId;
        }
        // [KILL] A tab that has an address but no page state to restore (the state was never
        // reported before the save, or could not be read back) loads its address when it is
        // opened, instead of coming back as a blank page that hides the home panel.
        if (tab.latestState == null && !tab.url.isEmpty()) tab.reloadOnOpen = tab.url;
        // [DESKTOP] Must be in place BEFORE the session opens: opening restores
        // (and so loads) the saved page, which has to use the saved user agent.
        setDesktopMode(tab, desktop);
        attachDelegates(tab);   // [SELECT]
        if (openNow) {
            openSessionIfNeeded(tab);
            tabManager.notifyTabsChanged();
            tabManager.notifyActiveChanged();
        } else {
            tabManager.notifyTabsChanged();
        }
        return tab;
    }

    private void newTab() {
        newTab(false);
    }

    /** [INCOGNITO] The menu's "New incognito tab". */
    private void newIncognitoTab() {
        newTab(true);
    }

    private void newTab(boolean privateMode) {
        if (privateMode && hasLockedPrivateTabs(this)) {
            IncognitoLockController.requestUnlock(this, () -> {
                onIncognitoUnlocked();
                newTab(true);
            }, null);
            return;
        }
        if (privateMode) {
            askForIncognitoNotificationPermissionOnce();
        }
        addNewTab(null, privateMode);
        suggestions.setText("");
        screen.showHomePanel(true);
        updateToolbarState();
        updateTabCount();
        suggestions.hide();
    }

    /**
     * [WINDOW] Opens another browser window: a new Android task (its own entry in the recent
     * apps, and its own window when the system shows apps in windows or in split screen) with its
     * own tabs, on the same engine, cookies and settings. FLAG_ACTIVITY_MULTIPLE_TASK makes every
     * call a NEW window instead of bringing an existing one forward, and LAUNCH_ADJACENT puts it
     * next to this one when this one is in split screen (it has no effect otherwise).
     *
     * @param incognito the first tab of the new window is an incognito tab
     */
    private void openNewWindow(boolean incognito) {
        openNewWindow(incognito, null);
    }

    private void openNewWindow(boolean incognito, String initialUrl) {
        if (destroying || isFinishing()) return;
        if (incognito && hasLockedPrivateTabs(this)) {
            IncognitoLockController.requestUnlock(this, () -> {
                onIncognitoUnlocked();
                openNewWindow(true, initialUrl);
            }, null);
            return;
        }
        final Intent intent = markInternalIntent(new Intent(this, BrowserWindowActivity.class));
        intent.putExtra(EXTRA_START_PRIVATE, incognito);
        final String safe = safeWebUrl(initialUrl);
        if (safe != null) {
            intent.putExtra(EXTRA_INITIAL_URL, safe);
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                | Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT);
        try {
            startActivity(intent);
        } catch (RuntimeException e) {
            Log.w(TAG, "could not open a new window", e);
            android.widget.Toast.makeText(this, "Couldn't open a new window",
                    android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    private void openUrlFromHistory(String url) {
        if (url == null || url.trim().isEmpty() || destroying || tabManager == null) return;
        final Tab active = tabManager.getActiveTab();
        final boolean onHome = screen != null && screen.isHomePanelVisible() && isActiveTabEmpty();
        if (active != null && !active.awaitingOpen && active.session.isOpen() && onHome
                && !isActiveTabPrivacyLocked()) {
            urlBar.clearFocus();
            screen.hideKeyboard();
            suggestions.hide();
            navigateToUrl(url);
            updateToolbarState();
            updateTabCount();
        } else {
            openUrlInNewTab(url, false);
        }
    }

    private void openUrlInNewTab(String url, boolean privateMode) {
        if (url == null || url.trim().isEmpty() || destroying || tabManager == null) return;
        if (privateMode && hasLockedPrivateTabs(this)) {
            IncognitoLockController.requestUnlock(this, () -> {
                onIncognitoUnlocked();
                openUrlInNewTab(url, true);
            }, null);
            return;
        }
        addNewTab(null, privateMode);
        suggestions.setText("");
        urlBar.clearFocus();
        screen.hideKeyboard();
        suggestions.hide();
        navigateToUrl(url);
        updateToolbarState();
        updateTabCount();
        persistAllTabs();
    }

    /** The menu's "Home": a normal navigation to the blank home page (Back returns to the page). */
    private void goHome() {
        Tab t = tabManager.getActiveTab();
        if (t == null || isActiveTabPrivacyLocked()) return;
        if (findInPage != null && findInPage.isVisible()) findInPage.close();
        clearBarFocusIfFocused();
        t.url = "";
        t.hasLoadError = false;
        t.failedUrl = null;
        t.pendingLoadUrl = null;
        t.favicon = null;
        t.faviconOrigin = null;
        t.session.loadUri("about:blank");
        suggestions.setText("");
        screen.showHomePanel(true);
        updateUrlFavicon();
    }

    // ------------------------------------------------------------------
    // [BACK] History handling for the Back / Forward buttons
    // ------------------------------------------------------------------

    /**
     * [BACK] Back on a tab's first page: show the home page IN PLACE of it. goHome() loads
     * about:blank as a NEW history entry, which turned canGoBack true again, so the next Back
     * stepped onto the page (it looked like "forward") and the exit confirmation could never be
     * reached. Replacing the entry keeps the history clean: home panel, then Back, then the exit
     * confirmation.
     */
    private void goHomeInPlace() {
        Tab t = tabManager.getActiveTab();
        if (t == null) return;
        if (findInPage != null && findInPage.isVisible()) findInPage.close();
        clearBarFocusIfFocused();
        t.url = "";
        t.hasLoadError = false;
        t.failedUrl = null;
        t.pendingLoadUrl = null;
        t.favicon = null;
        t.faviconOrigin = null;
        t.session.load(new GeckoSession.Loader().uri("about:blank")
                .flags(GeckoSession.LOAD_FLAGS_REPLACE_HISTORY));
        suggestions.setText("");
        screen.showHomePanel(true);
        updateUrlFavicon();
    }

    private void clearBarFocusIfFocused() {
        boolean cleared = false;
        if (urlBar != null && urlBar.hasFocus()) {
            urlBar.clearFocus();
            cleared = true;
        }
        if (searchBar != null && searchBar.hasFocus()) {
            searchBar.clearFocus();
            cleared = true;
        }
        if (cleared) {
            if (suggestions != null && suggestions.isVisible()) suggestions.hide();
            if (screen != null) screen.hideKeyboard();
        }
    }

    /**
     * [BACK] One step through the tab's history. The step is remembered so that
     * onTabLocationChanged() can make the home panel follow it: landing on the blank home entry
     * shows the panel (it used to leave an empty black page), landing on a page hides it.
     */
    private void stepHistory(Tab t, boolean forward) {
        t.historyStepPending = true;
        if (forward) t.session.goForward(); else t.session.goBack();
    }

    /**
     * [BACK] Closes a tab that was opened from another tab and shows that tab again.
     *
     * @return false when this tab does not return to an opener, or the opener is gone (it was
     *         closed): the caller then treats it like any other tab.
     */
    private boolean closeToOpener(Tab t) {
        if (!t.backReturnsToOpener || t.opener == null) return false;
        final List<Tab> all = tabManager.getTabs();
        final int at = all.indexOf(t);
        final int openerAt = all.indexOf(t.opener);
        if (at < 0 || openerAt < 0) return false;
        // Switch first, so the session that is closed next is never the one attached to the view.
        tabManager.switchTo(openerAt);
        tabManager.closeTab(at);
        return true;
    }

    /**
     * [BACK] Closes a tab whose history has run out and shows one of the remaining tabs (the
     * neighbouring one, exactly as when a tab is closed from the tab list).
     *
     * @return false when this is the only tab: the caller then asks whether to exit.
     */
    private boolean closeTabShowRemaining(Tab t) {
        final List<Tab> all = tabManager.getTabs();
        final int at = all.indexOf(t);
        if (at < 0 || all.size() < 2) return false;
        tabManager.closeTab(at);
        persistAllTabs();   // coalesced save: the closed tab must not come back after a restart
        return true;
    }

    private void navigateToUrl(String url) {
        Tab t = tabManager.getActiveTab();
        if (t == null) return;
        if (isActiveTabPrivacyLocked()) {
            IncognitoLockController.requestUnlock(this, this::onIncognitoUnlocked, null);
            return;
        }
        if (url != null && !url.isEmpty()
                && !"about:blank".equals(url)
                && !ErrorPages.isErrorPageUri(url)) {
            t.pendingLoadUrl = url;
            t.failedUrl = null;
            t.hasLoadError = false;
            t.isLoading = true;
            t.loadProgress = 0;
            t.externalAppBypassHost = ExternalAppOpener.normalizeHost(url);
            screen.setProgressBarVisible(true);
        } else {
            t.externalAppBypassHost = null;
            t.isLoading = false;
            t.loadProgress = 0;
            screen.setProgressBarVisible(false);
        }
        screen.showHomePanel(false);
        t.session.loadUri(url);
    }

    private void navigateFromInput(String input) {
        // [LAN] IP addresses and "localhost" (router, modem, NAS ...) default to
        // http:// because such devices almost never serve HTTPS on the default
        // port; everything else is handled exactly as before. See LocalAddress.
        String url = LocalAddress.toNavigableUrl(input);
        if (url != null) {
            navigateToUrl(url);
        } else {
            navigateToUrl(BrowserSettings.searchUrlForQuery(this, input));
        }
    }

    private static String reloadableFailedUrl(Tab t) {
        if (t == null || !t.hasLoadError) return null;
        if (!TextUtils.isEmpty(t.failedUrl)
                && !"about:blank".equals(t.failedUrl)
                && !ErrorPages.isErrorPageUri(t.failedUrl)) {
            return t.failedUrl;
        }
        if (!TextUtils.isEmpty(t.url)
                && !"about:blank".equals(t.url)
                && !ErrorPages.isErrorPageUri(t.url)) {
            return t.url;
        }
        return null;
    }

    private static String displayUrlForTab(Tab t) {
        if (t == null) return "";
        if (!TextUtils.isEmpty(t.pendingLoadUrl)) return t.pendingLoadUrl;
        final String failed = reloadableFailedUrl(t);
        if (failed != null) return failed;
        return t.url == null ? "" : t.url;
    }

    private boolean canReloadTab(Tab t) {
        if (t == null || t.awaitingOpen || !t.session.isOpen()) return false;
        return !TextUtils.isEmpty(displayUrlForTab(t));
    }

    private void reloadTab(Tab t) {
        if (t == null || t.awaitingOpen || !t.session.isOpen()) return;
        final String failedTarget = reloadableFailedUrl(t);
        if (failedTarget != null) {
            t.pendingLoadUrl = failedTarget;
            t.isLoading = true;
            t.loadProgress = 0;
            if (t == tabManager.getActiveTab()) screen.setProgressBarVisible(true);
            t.session.loadUri(failedTarget);
            return;
        }
        if (!TextUtils.isEmpty(t.pendingLoadUrl)
                && !"about:blank".equals(t.pendingLoadUrl)
                && !ErrorPages.isErrorPageUri(t.pendingLoadUrl)) {
            t.isLoading = true;
            t.loadProgress = 0;
            if (t == tabManager.getActiveTab()) screen.setProgressBarVisible(true);
            t.session.loadUri(t.pendingLoadUrl);
            return;
        }
        if (!TextUtils.isEmpty(t.url)) {
            t.isLoading = true;
            t.loadProgress = 0;
            if (t == tabManager.getActiveTab()) screen.setProgressBarVisible(true);
            t.session.reload();
        }
    }

    // ------------------------------------------------------------------
    // Toolbar / tab count
    // ------------------------------------------------------------------
    @Override
    public void updateToolbarState() {
        Tab t = tabManager.getActiveTab();
        runOnUiThread(() -> {
            applyResponsiveToolbarLayout();
            final boolean locked = isActiveTabPrivacyLocked();
            boolean fwd = !locked && t != null && t.canGoForward;
            syncForwardButtonState(fwd);
            // [F14] Always mirror tab.url (or active pending/failed URL) into the bar — also when empty —
            // so a stale "about:blank" or prior page URL can never survive there.
            final String shownUrl = displayUrlForTab(t);
            if (locked) {
                if (!urlBar.hasFocus() && urlBar.getText().length() > 0) {
                    suggestions.setText("");
                }
            } else if (t != null && !urlBar.hasFocus() && !TextUtils.equals(urlBar.getText(), shownUrl)) {
                suggestions.setText(shownUrl);
            }
            updateUrlBarDecorations();
        });
    }

    private void updateTabCount() {
        runOnUiThread(() -> {
            int total = tabManager.count();
            int current = tabManager.getActiveIndex() + 1;
            tabCountText.setText(current + "/" + total);
        });
    }

    // ------------------------------------------------------------------
    // Exit
    // ------------------------------------------------------------------
    private void showExitConfirmation() {
        dialogs.showExitConfirmation(() -> {
            persistAllTabsNow();
            finishAndRemoveTask();
        });
    }

    /**
     * [TABS] The last tab was closed from the tab switcher: close every tab and leave the browser
     * at once, with no question (showExitConfirmation is the question that Back asks).
     * The saved tab list is written empty, so the next start opens the home page instead of
     * bringing back the tab that was just closed.
     */
    private void leaveWithNoTabs() {
        if (destroying) return;
        leavingWithNoTabs = true;      // onTabsChanged() must not open a replacement tab
        if (geckoView != null) geckoView.releaseSession();
        tabManager.closeAll();
        persistAllTabsNow();
        finishAndRemoveTask();
    }                

    // ------------------------------------------------------------------
    // TabManager.Listener
    // ------------------------------------------------------------------
    @Override
    public void onTabsChanged() {
        if (destroying) return;   // fix for the destroy-revive loop (C4)
        MediaPlaybackController.get().prune();   // [MEDIA] drop media of tabs that were closed
        updateTabCount();
        if (tabSwitcher != null) tabSwitcher.refresh();   // [TABS]
        updateTabGroupBar();
        updateTabButtonAppearance();
        if (!hasPrivateTabAcrossWindows()) {
            DownloadEngine.get(this).clearPrivateFinishedEntries();
            HttpsOnlyController.clearPrivateSessionExceptions();
            SitePermissionsStore.clearPrivateSessionOverrides();
        }
        syncIncognitoNotification(this);
        updateIncognitoLockUi();
        if (tabManager.count() == 0 && !leavingWithNoTabs) newTab();
    }

    @Override
    public void onActiveTabChanged(Tab tab) {
        if (tab == null) return;
        tab.lastUsedAt = SystemClock.elapsedRealtime();
        PageTranslator.get().onActiveTabChanged(tab);   // [TRANSLATE]            
        if (tabSwitcher != null) tabSwitcher.refresh();   // [TABS]
        // [FIND] The find bar belongs to the page it was opened on.
        if (findInPage != null && findInPage.isVisible()) findInPage.close();
        // [POPUP] A tab handed to GeckoView is attached by showWhenOpened() once GeckoView has opened it.
        // Opening it here would make GeckoView reject it ("Must use an unopened GeckoSession instance").
        if (tab.awaitingOpen) return;
        // [FULLSCREEN] Fullscreen belongs to one tab. When another tab is shown (a link opened a
        // new tab, the fullscreen tab was closed or crashed) the toolbar must come back, or the
        // new tab would have none and no way to reach it.
        if (fullScreenTab != null && fullScreenTab != tab) leaveFullScreen();
        // [PERF] A lazily restored tab has a session that was never opened;
        // open it the first time it is shown (open() must precede setSession()).
        // [KILL] The same goes for a tab revived after its page process died.
        if (pullRefresh != null) pullRefresh.cancelPendingPull();
        // [MEDIA] + [ZOOM] Deactivate and detach the previous session before attaching the
        // newly selected tab's session so compositor/display state is not carried across tabs.
        final Tab previous = lastActiveTab;
        lastActiveTab = tab;
        if (previous != null && previous != tab) {
            if (previous.session != null && previous.session.isOpen()
                    && !shouldKeepSessionActiveInBackground(previous)) {
                setSessionActiveIfChanged(previous, false);
            }
        }
        final GeckoSession attached = geckoView != null ? geckoView.getSession() : null;
        if (attached != null && attached != tab.session) {
            geckoView.releaseSession();
        }
        openSessionIfNeeded(tab);
        if (geckoView != null && geckoView.getSession() != tab.session) {
            geckoView.setSession(tab.session);
        }
        if (tab.hasContent && screen != null) {
            screen.removeFlashGuard();
        }
        setSessionActiveIfChanged(tab, (!isActiveTabPrivacyLocked() && isTabForegrounded())
                || shouldKeepSessionActiveInBackground(tab));
        CompositorController cc = tab.session.getCompositorController();
        if (cc != null) cc.setClearColor(android.graphics.Color.BLACK);
        suggestions.hide();
        final String tabUrl = displayUrlForTab(tab);
        screen.showHomePanel(tabUrl.isEmpty());
        if (tab.isLoading) {
            screen.setProgress(tab.loadProgress);
        } else {
            screen.setProgressBarVisible(false);
        }
        syncTabFaviconOrigin(tab, tabUrl, !tab.isPrivate && !tab.hasLoadError);
        updateUrlFavicon();
        updateToolbarState();
        updateTabCount();
        applyPrivacyUi(tab);   // [INCOGNITO]
        updateIncognitoLockUi();
        updateTabGroupBar();
        updateTabButtonAppearance();
        ExtensionManager.get().setActiveSession(tab.session);   // tabs.onActivated
        refreshWindowTabPriorities();
    }

    /** [INCOGNITO] The colour used for incognito things: the tab counter and the home page title. */
    private static final int INCOGNITO_ACCENT = 0xFFC8B6FF;
    /** [INCOGNITO] What the window currently shows (so nothing is redone when the kind does not change). */
    private boolean privateUiShown = false;

    private void applyToolbarChrome() {
        final boolean bottom = BrowserSettings.isBottomToolbar(this);
        if (appliedBottomToolbar != null
                && appliedBottomToolbar == bottom
                && appliedPrivateChrome != null
                && appliedPrivateChrome == privateUiShown) {
            return;
        }
        if (screen != null && (appliedBottomToolbar == null || appliedBottomToolbar != bottom)) {
            screen.applyToolbarPosition(bottom);
        }
        final View bar = findViewById(R.id.url_bar_panel);
        if (bar != null) {
            if (privateUiShown) {
                bar.setBackgroundResource(bottom
                        ? R.drawable.bg_glass_url_bar_incognito_bottom
                        : R.drawable.bg_glass_url_bar_incognito);
            } else {
                bar.setBackgroundResource(bottom
                        ? R.drawable.bg_glass_url_bar_bottom
                        : R.drawable.bg_glass_url_bar);
            }
        }
        appliedBottomToolbar = bottom;
        appliedPrivateChrome = privateUiShown;
    }

    /**
     * [INCOGNITO] Makes the window show what kind of tab is on screen, and protects an incognito
     * tab from being captured:
     *  - the bar at the top is tinted purple, the tab counter and the home page title turn purple,
     *    and the home page says "Incognito" instead of "SpoonGecko";
     *  - FLAG_SECURE keeps the window out of screenshots, screen recordings and the recent-apps
     *    preview while an incognito tab is on screen. It is lifted again for a normal tab.
     */
    private void applyPrivacyUi(Tab tab) {
        final boolean priv = tab != null && tab.isPrivate;
        if (priv == privateUiShown) {
            updateTabButtonAppearance();
            renderHomeBookmarks();
            return;
        }
        privateUiShown = priv;
        if (priv) getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        applyToolbarChrome();
        updateTabButtonAppearance();
        if (homePanelView != null) {
            homePanelView.setBackgroundResource(priv
                    ? R.drawable.bg_glass_start_backdrop_incognito
                    : R.drawable.bg_glass_start_backdrop);
        }
        final TextView logo = findViewById(R.id.logo_text);
        if (logo != null) {
            logo.setText("SpoonGecko");
            logo.setTextColor(priv ? INCOGNITO_ACCENT : 0xE6FFFFFF);
        }
        if (homeModeBadge != null) {
            homeModeBadge.setVisibility(priv ? View.VISIBLE : View.GONE);
        }
        renderHomeBookmarks();
    }

    private void updateTabButtonAppearance() {
        if (tabButton == null || tabCountText == null || tabManager == null) return;
        final Tab active = tabManager.getActiveTab();
        final boolean priv = active != null && active.isPrivate;
        final boolean groupsEnabled = BrowserSettings.isTabGroupsEnabled(this);
        final TabGroup group = (groupsEnabled && !isActiveTabPrivacyLocked())
                ? tabManager.getGroupForTab(active) : null;
        final boolean useGroupTint = group != null;
        final int accent = useGroupTint ? group.accentColor() : 0;

        if (useGroupTint == lastTabButtonGroupApplied
                && accent == lastTabButtonGroupColor
                && priv == lastTabButtonPrivate) {
            return;
        }
        lastTabButtonGroupApplied = useGroupTint;
        lastTabButtonGroupColor = accent;
        lastTabButtonPrivate = priv;

        if (useGroupTint) {
            final float density = getResources().getDisplayMetrics().density;
            final GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(getResources().getDimension(R.dimen.glass_radius_button));
            bg.setColor(group.fillColor(0x36));
            bg.setStroke(Math.max(1, Math.round(1.5f * density)), group.fillColor(0xCC));
            tabButton.setBackground(new android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(group.fillColor(0x48)), bg, null));
        } else {
            tabButton.setBackgroundResource(priv
                    ? R.drawable.bg_glass_tab_button_incognito
                    : R.drawable.bg_glass_button);
        }
        tabCountText.setTextColor(priv ? INCOGNITO_ACCENT : 0xF5FFFFFF);
    }

    /**
     * [MEDIA] Lets the media controller (one for the whole app) tell this window about changes.
     * [WINDOW] The newest window registers; when it is destroyed another open window does.
     */
    private void registerMediaListener() {
        MediaPlaybackController.get().setListener(new MediaPlaybackController.Listener() {
            @Override public void onMediaStateChanged() { refreshAllPriorities(); }
            @Override public void onMediaStarted() { askForNotificationPermissionOnce(); }
        });
    }

    /**
     * [WINDOW] Re-evaluates the process priority of every tab of every window. Media state is
     * shared by all windows, so a change in one has to reach the tabs of the others.
     */
    private static void refreshAllPriorities() {
        for (MainActivity window : new ArrayList<>(WINDOWS)) {
            if (window.destroying || window.tabManager == null) continue;
            final Tab active = window.tabManager.getActiveTab();
            window.refreshWindowTabPriorities();
            for (Tab t : window.tabManager.getTabs()) {
                if (t.session != null && t.session.isOpen() && !t.awaitingOpen) {
                    final boolean isForegroundActive = (t == active)
                            && window.started && !window.isFinishing()
                            && !(t.isPrivate && IncognitoLockController.isLocked(window));
                    window.setSessionActiveIfChanged(t, isForegroundActive
                            || window.shouldKeepSessionActiveInBackground(t));
                }
            }
        }
    }

    private void setSessionActiveIfChanged(Tab t, boolean active) {
        if (t == null || t.awaitingOpen || t.session == null || !t.session.isOpen()) {
            return;
        }
        if (t.sessionActive != null && t.sessionActive == active) {
            return;
        }
        t.sessionActive = active;
        t.session.setActive(active);
    }

    private boolean shouldKeepSessionActiveInBackground(Tab t) {
        if (t == null || t.awaitingOpen || t.session == null || !t.session.isOpen()) {
            return false;
        }
        if (t.isPrivate && IncognitoLockController.isLocked(this)) {
            return false;
        }
        return MediaPlaybackController.get().wantsHighPriority(t.session);
    }

    /**
     * [MEDIA] A tab's process gets high priority while it is the visible one
     * (app in the foreground) or while it is playing media — even in the
     * background, which is what keeps playback alive when the app is not on
     * screen. Everything else stays at the default.
     */
    private boolean isTabForegrounded() {
        return !destroying && !isFinishing()
                && (resumed || (started && isInMultiWindowMode()));
    }

    private static boolean isLowRamTier(Context ctx) {
        if (sLowRamTier != null) return sLowRamTier;
        final ActivityManager am = (ActivityManager) ctx.getSystemService(ACTIVITY_SERVICE);
        if (am == null) {
            sLowRamTier = false;
            return false;
        }
        boolean low = am.isLowRamDevice();
        if (!low) {
            final ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            low = mi.totalMem > 0L && mi.totalMem <= 4_500_000_000L;
        }
        sLowRamTier = low;
        return low;
    }

    private static boolean isSystemMemoryTight(Context ctx) {
        final ActivityManager am = (ActivityManager) ctx.getSystemService(ACTIVITY_SERVICE);
        if (am == null) return false;
        final ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        if (mi.lowMemory) return true;
        if (mi.availMem <= 0L) return false;
        final long criticalFloor = mi.totalMem > 0L
                ? Math.min(mi.totalMem / 16L, 384L * 1024L * 1024L)
                : 256L * 1024L * 1024L;
        if (mi.availMem <= criticalFloor) {
            return true;
        }
        return mi.threshold > 0L && mi.availMem <= (mi.threshold / 2L);
    }

    private static boolean isSystemLowMemoryNow(Context ctx) {
        final ActivityManager am = (ActivityManager) ctx.getSystemService(ACTIVITY_SERVICE);
        if (am == null) return false;
        final ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        return mi.lowMemory;
    }

    private int softKeepWarmBudget(boolean tightOrLow) {
        final BrowserSettings.RamPersistenceMode mode =
                BrowserSettings.getRamPersistenceMode(this);
        if (mode == BrowserSettings.RamPersistenceMode.BATTERY_SAVER) {
            return 0;
        }
        final boolean switcherOpen = tabSwitcher != null && tabSwitcher.isShowing();
        if (mode == BrowserSettings.RamPersistenceMode.AGGRESSIVE) {
            if (isSystemLowMemoryNow(this)) return switcherOpen ? 2 : 1;
            final int budget = tightOrLow ? 8 : 16;
            return switcherOpen ? Math.max(budget, 10) : budget;
        }
        if (isSystemLowMemoryNow(this)) return switcherOpen ? 1 : 0;
        final int budget = tightOrLow ? 4 : 8;
        return switcherOpen ? Math.max(budget, 8) : budget;
    }

    private int maxHighPriorityTabs(BrowserSettings.RamPersistenceMode mode,
                                    boolean lowRam, boolean lowMem) {
        if (lowMem || mode == BrowserSettings.RamPersistenceMode.BATTERY_SAVER) {
            return 1;
        }
        final boolean sysTight = isSystemMemoryTight(this);
        if (mode == BrowserSettings.RamPersistenceMode.AGGRESSIVE) {
            return (lowRam || sysTight) ? 3 : 5;
        }
        return (lowRam || sysTight) ? 2 : 3;
    }

    private void armBackgroundPriorityHold() {
        if (destroying || isFinishing() || tabManager == null) {
            cancelBackgroundPriorityHold();
            return;
        }
        backgroundPriorityRetained = true;
        refreshWindowTabPriorities();
    }

    private void cancelBackgroundPriorityHold() {
        backgroundPriorityRetained = false;
    }

    private void releaseBackgroundPriorityNow() {
        cancelBackgroundPriorityHold();
        refreshWindowTabPriorities();
    }

    private void releaseOtherBackgroundPriorityHolds() {
        final BrowserSettings.RamPersistenceMode ramMode =
                BrowserSettings.getRamPersistenceMode(this);
        final boolean lowMem = isSystemLowMemoryNow(this);
        final boolean sysTight = isSystemMemoryTight(this);
        final boolean lowRam = isLowRamTier(this);
        for (MainActivity window : new ArrayList<>(WINDOWS)) {
            if (window == this || window.destroying) continue;
            if (!window.isTabForegrounded()) {
                window.releaseBackgroundPriorityNow();
                if (ramMode == BrowserSettings.RamPersistenceMode.BATTERY_SAVER || lowMem) {
                    window.clearAllThumbnails();
                    window.hibernateIdleBackgroundTabs(0);
                } else if (ramMode == BrowserSettings.RamPersistenceMode.AGGRESSIVE) {
                    if (sysTight) {
                        window.clearAllThumbnails();
                        window.hibernateIdleBackgroundTabs(softKeepWarmBudget(true));
                    }
                } else if (sysTight || lowRam) {
                    window.clearAllThumbnails();
                    window.hibernateIdleBackgroundTabs(sysTight ? 0 : 1);
                }
            }
        }
    }

    private void hibernateOtherBackgroundWindows(int keepWarmCount, boolean releasePriority) {
        for (MainActivity window : new ArrayList<>(WINDOWS)) {
            if (window == this || window.destroying) continue;
            if (!window.isTabForegrounded()) {
                window.clearAllThumbnails();
                window.hibernateIdleBackgroundTabs(keepWarmCount);
                if (releasePriority) {
                    window.releaseBackgroundPriorityNow();
                }
            }
        }
    }

    private void refreshWindowTabPriorities() {
        if (tabManager == null) return;
        final List<Tab> tabs = tabManager.getTabs();
        if (tabs.isEmpty()) return;

        final boolean holdWindow = (isTabForegrounded() || backgroundPriorityRetained)
                && !destroying && !isFinishing();
        final Set<Tab> prioritized = new HashSet<>();
        if (holdWindow) {
            final Tab active = tabManager.getActiveTab();
            if (active != null && !active.awaitingOpen && active.session != null && active.session.isOpen()) {
                prioritized.add(active);
            }
            final BrowserSettings.RamPersistenceMode mode =
                    BrowserSettings.getRamPersistenceMode(this);
            final int maxHigh = maxHighPriorityTabs(
                    mode, isLowRamTier(this), isSystemLowMemoryNow(this));
            if (maxHigh > prioritized.size()) {
                final List<Tab> mru = new ArrayList<>();
                for (Tab candidate : tabs) {
                    if (candidate != null
                            && candidate != active
                            && !candidate.awaitingOpen
                            && candidate.session != null
                            && candidate.session.isOpen()) {
                        mru.add(candidate);
                    }
                }
                mru.sort((a, b) -> Long.compare(b.lastUsedAt, a.lastUsedAt));
                final int remaining = maxHigh - prioritized.size();
                for (int i = 0; i < Math.min(remaining, mru.size()); i++) {
                    prioritized.add(mru.get(i));
                }
            }
        }
        for (Tab t : tabs) {
            applyTabPriority(t, prioritized.contains(t));
        }
    }

    private void applyTabPriority(Tab t, boolean windowPriority) {
        if (t == null || t.session == null || !t.session.isOpen()) return;
        final boolean high = windowPriority
                || MediaPlaybackController.get().wantsHighPriority(t.session);
        if (high == t.priorityHigh) return;
        t.priorityHigh = high;
        t.session.setPriorityHint(high ? GeckoSession.PRIORITY_HIGH : GeckoSession.PRIORITY_DEFAULT);
    }

    // ------------------------------------------------------------------
    // PopupsController.Host
    // ------------------------------------------------------------------
    @Override public void onNewTab() { newTab(); }
    @Override public void onNewIncognitoTab() { newIncognitoTab(); }   // [INCOGNITO]
    @Override public void onNewWindow() { openNewWindow(false); }        // [WINDOW]
    @Override public void onNewIncognitoWindow() { openNewWindow(true); } // [WINDOW] + [INCOGNITO]
    @Override public boolean canGoForward() {
        final Tab t = tabManager == null ? null : tabManager.getActiveTab();
        return !isActiveTabPrivacyLocked() && t != null && t.canGoForward;
    }
    @Override public void onForward() {
        final Tab t = tabManager == null ? null : tabManager.getActiveTab();
        if (!isActiveTabPrivacyLocked() && t != null && t.canGoForward) {
            stepHistory(t, true);
        }
    }
    @Override public void onReload() {
        if (isActiveTabPrivacyLocked() || screen == null || screen.isHomePanelVisible()) return;
        Tab t = tabManager == null ? null : tabManager.getActiveTab();
        if (canReloadTab(t)) {
            reloadTab(t);
        }
    }
    @Override public boolean canGoHome() {
        final Tab t = tabManager == null ? null : tabManager.getActiveTab();
        return !isActiveTabPrivacyLocked()
                && t != null
                && ((screen != null && !screen.isHomePanelVisible()) || !TextUtils.isEmpty(t.url));
    }
    @Override public void onHome() {
        if (canGoHome()) goHome();
    }
    @Override public boolean canShare() {
        final Tab t = tabManager == null ? null : tabManager.getActiveTab();
        return !isActiveTabPrivacyLocked()
                && screen != null
                && !screen.isHomePanelVisible()
                && t != null
                && !TextUtils.isEmpty(t.url);
    }
    @Override public void onShare() {
        if (!canShare()) return;
        Tab t = tabManager.getActiveTab();
        if (t == null || TextUtils.isEmpty(t.url)) return;
        PopupsController.shareText(this, t.url);
    }
    @Override public boolean canOpenInExternalApp() {
        if (!canShare()) return false;
        final Tab t = tabManager == null ? null : tabManager.getActiveTab();
        return t != null && ExternalAppOpener.isSupportedUrl(displayUrlForTab(t));
    }
    @Override public void onOpenInExternalApp() {
        if (!canOpenInExternalApp()) return;
        final Tab t = tabManager.getActiveTab();
        final String targetUrl = displayUrlForTab(t);
        if (t == null || TextUtils.isEmpty(targetUrl)) return;
        showOpenWithAppDialog(targetUrl, t.isPrivate, null);
    }
    @Override public boolean canOpenExternalUrl(String url) {
        return !isActiveTabPrivacyLocked() && ExternalAppOpener.isSupportedUrl(url);
    }
    @Override public void onOpenExternalUrlInApp(String url) {
        if (!canOpenExternalUrl(url)) return;
        final Tab t = tabManager == null ? null : tabManager.getActiveTab();
        if (ExtensionManager.get().handleSubscriptionUri(
                this, url, t != null && t.isPrivate, null)) {
            return;
        }
        final String browserUrl = browserUrlForContextMenu(url);
        final Runnable continueInBrowser = browserUrl != null
                ? () -> navigateToUrl(browserUrl)
                : null;
        showOpenWithAppDialog(url, t != null && t.isPrivate, continueInBrowser);
    }
    private void showOpenWithAppDialog(String url, boolean isPrivate, Runnable onContinueInBrowser) {
        if (destroying || isFinishing() || isDestroyed()) return;
        trackExternalAppDialog(ExternalAppOpener.showOpenWithDialog(
                this, url, isPrivate, onContinueInBrowser, null));
    }
    private void trackExternalAppDialog(Dialog d) {
        if (externalAppDialog != null && externalAppDialog != d) {
            closeDialog(externalAppDialog);
        }
        externalAppDialog = d;
    }
    @Override public void onShowHistory() {
        historyDialog.show(new HistoryDialog.Actions() {
            @Override public void onOpenDefault(String url) {
                openUrlFromHistory(url);
            }
            @Override public void onOpenInNewTab(String url) {
                openUrlInNewTab(url, false);
            }
            @Override public void onOpenInNewIncognitoTab(String url) {
                openUrlInNewTab(url, true);
            }
            @Override public void onOpenInNewWindow(String url) {
                openNewWindow(false, url);
            }
            @Override public void onOpenInNewIncognitoWindow(String url) {
                openNewWindow(true, url);
            }
        });
    }
    @Override public String bookmarkMenuLabel() {
        final Tab t = tabManager == null ? null : tabManager.getActiveTab();
        if (isActiveTabPrivacyLocked() || t == null || screen.isHomePanelVisible()
                || !BookmarkRepository.isBookmarkable(t.url, t.title)) {
            return null;
        }
        return bookmarks.isCachedBookmarked(t.url) ? "Remove bookmark" : "Bookmark page";
    }
    @Override public void onToggleBookmark() {
        final Tab t = tabManager == null ? null : tabManager.getActiveTab();
        if (isActiveTabPrivacyLocked() || screen.isHomePanelVisible()
                || t == null || !BookmarkRepository.isBookmarkable(t.url, t.title)) {
            return;
        }
        if (geckoView != null) geckoView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        bookmarks.toggleBookmark(t.url, t.title, state -> {
            if (destroying || isFinishing() || state == null) return;
            refreshHomeBookmarks();
            android.widget.Toast.makeText(this,
                    state ? "Bookmarked" : "Bookmark removed",
                    android.widget.Toast.LENGTH_SHORT).show();
        });
    }
    @Override public void onShowBookmarks() {
        final Tab t = tabManager == null ? null : tabManager.getActiveTab();
        final String currentUrl = (!isActiveTabPrivacyLocked() && t != null && !screen.isHomePanelVisible())
                ? t.url : null;
        final String currentTitle = t != null ? t.title : null;
        bookmarksDialog.show(currentUrl, currentTitle, this::navigateToUrl);
    }
    @Override public void onShowSettings() {
        startActivity(new Intent(this, SettingsActivity.class)
                .putExtra(EXTRA_SOURCE_WINDOW_ID, windowId));
    }
    @Override public int activeDownloadCount() {
        return DownloadEngine.get(this).getActiveCount();
    }
    @Override public void onShowExit() { showExitConfirmation(); }
    // [FIND] PopupsController.Host + FindInPageController.Host
    @Override public boolean canFindInPage() {
        final Tab t = tabManager == null ? null : tabManager.getActiveTab();
        return !isActiveTabPrivacyLocked()
                && screen != null
                && !screen.isHomePanelVisible()
                && t != null
                && !TextUtils.isEmpty(t.url)
                && t.session.isOpen();
    }
    @Override public void onFindInPage() {
        if (canFindInPage() && findInPage != null) findInPage.show();
    }
    @Override public Tab activeSearchTab() {
        return tabManager == null ? null : tabManager.getActiveTab();
    }
    private static String validateNewTabUrl(String url, Tab opener) {
        if (url == null || url.trim().isEmpty()) return null;
        final String trimmed = url.trim();
        final String scheme;
        try {
            final String s = Uri.parse(trimmed).getScheme();
            scheme = s == null ? null : s.toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return null;
        }
        if (scheme == null || "javascript".equals(scheme) || "vbscript".equals(scheme)
                || "content".equals(scheme) || "android-app".equals(scheme)
                || "intent".equals(scheme)) {
            return null;
        }
        if ("file".equals(scheme)) {
            final String openerScheme;
            try {
                final String os = opener != null && opener.url != null ? Uri.parse(opener.url).getScheme() : null;
                openerScheme = os == null ? null : os.toLowerCase(Locale.ROOT);
            } catch (Exception e) {
                return null;
            }
            if (!"file".equals(openerScheme)) return null;
        }
        return trimmed;
    }

    @Override public void onOpenInNewTab(String url) {
        final Tab opener = tabManager.getActiveTab();
        final String trimmed = validateNewTabUrl(url, opener);
        if (trimmed == null) return;
        // [INCOGNITO] A link opened from an incognito tab opens in an incognito tab (this is also
        // what the selection menu's "Search" does), so nothing leaks into a normal tab.
        Tab t = addNewTab(null, opener != null && opener.isPrivate);
        if (opener != null && opener.desktopMode) setDesktopMode(t, true);   // [DESKTOP] keep the site type
        // [BACK] Back on this tab's first page returns to the opener.
        if (opener != null) { t.opener = opener; t.backReturnsToOpener = true; }
        if (BrowserSettings.isTabGroupsEnabled(this)
                && BrowserSettings.isAutoGroupLinksEnabled(this)
                && opener != null) {
            final TabGroup existing = tabManager.getGroupForTab(opener);
            if (existing != null) {
                tabManager.addTabToGroup(t, existing.id);
            }
        }
        t.pendingLoadUrl = trimmed;
        t.session.loadUri(trimmed);
        persistAllTabs();
    }

    @Override public boolean isTabGroupsEnabled() {
        return BrowserSettings.isTabGroupsEnabled(this);
    }

    @Override public void onOpenInNewTabInGroup(String url) {
        final Tab opener = tabManager.getActiveTab();
        final String trimmed = validateNewTabUrl(url, opener);
        if (trimmed == null) return;
        final boolean priv = opener != null && opener.isPrivate;
        Tab t = addNewTab(null, priv);
        if (opener != null && opener.desktopMode) setDesktopMode(t, true);
        if (opener != null) { t.opener = opener; t.backReturnsToOpener = true; }
        if (BrowserSettings.isTabGroupsEnabled(this) && opener != null) {
            final TabGroup existing = tabManager.getGroupForTab(opener);
            if (existing != null) {
                tabManager.addTabToGroup(t, existing.id);
            } else {
                final List<Tab> pair = new ArrayList<>(2);
                pair.add(opener);
                pair.add(t);
                tabManager.createGroup(
                        TabGroup.suggestTitleForPair(opener, t),
                        tabManager.nextSuggestedColorIndex(),
                        pair);
            }
        }
        t.pendingLoadUrl = trimmed;
        t.session.loadUri(trimmed);
        persistAllTabs();
    }

    // ------------------------------------------------------------------
    // [DESKTOP] "Desktop site" toggle
    // ------------------------------------------------------------------

    /** Sets a tab's mode. Takes effect on that tab's next load. */
    private void setDesktopMode(Tab t, boolean on) {
        t.desktopMode = on;
        DesktopMode.apply(t.session, on);
    }

    @Override public boolean isDesktopMode() {
        final Tab t = tabManager.getActiveTab();
        return t != null && t.desktopMode;
    }

    @Override public void onToggleDesktopMode() {
        if (isActiveTabPrivacyLocked()) return;
        final Tab t = tabManager.getActiveTab();
        if (t == null) return;
        final boolean on = !t.desktopMode;
        setDesktopMode(t, on);
        final String currentForRule = !TextUtils.isEmpty(t.pendingLoadUrl) ? t.pendingLoadUrl : t.url;
        if (currentForRule != null && !currentForRule.isEmpty()
                && SitePermissionsStore.getDesktopPref(this, currentForRule, t.isPrivate)
                        != SitePermissionsStore.DesktopPref.DEFAULT) {
            SitePermissionsStore.setDesktopPref(this, currentForRule,
                    on ? SitePermissionsStore.DesktopPref.DESKTOP : SitePermissionsStore.DesktopPref.MOBILE,
                    t.isPrivate);
        }
        persistAllTabs();   // coalesced save, so the choice survives a restart
        android.widget.Toast.makeText(this, on ? "Desktop site" : "Mobile site",
                android.widget.Toast.LENGTH_SHORT).show();
        final String targetUrl = reloadableFailedUrl(t) != null
                ? reloadableFailedUrl(t)
                : (!TextUtils.isEmpty(t.pendingLoadUrl) ? t.pendingLoadUrl : t.url);
        if (targetUrl == null || targetUrl.isEmpty()) return;     // nothing loaded: applies to the next page
        // Switching back to mobile: YouTube's "?app=desktop" would keep the desktop layout.
        final String cleaned = on ? null : DesktopMode.mobileReloadTarget(targetUrl);
        final String finalTarget = cleaned != null ? cleaned : targetUrl;
        t.pendingLoadUrl = finalTarget;
        t.failedUrl = null;
        t.hasLoadError = false;
        DesktopMode.reloadWithNewAgent(t.session, finalTarget);
    }

    @Override
    public boolean applyPerSiteDesktopMode(Tab tab, String uri) {
        if (tab == null || tab.session == null || uri == null || uri.isEmpty()) return false;
        final SitePermissionsStore.DesktopPref pref =
                SitePermissionsStore.getDesktopPref(this, uri, tab.isPrivate);
        if (pref == SitePermissionsStore.DesktopPref.DEFAULT) return false;
        final boolean desired = pref == SitePermissionsStore.DesktopPref.DESKTOP;
        if (tab.desktopMode == desired) return false;
        setDesktopMode(tab, desired);
        persistAllTabs();
        final String cleaned = desired ? null : DesktopMode.mobileReloadTarget(uri);
        final String target = cleaned != null ? cleaned : uri;
        tab.pendingLoadUrl = target;
        tab.failedUrl = null;
        tab.hasLoadError = false;
        runOnUiThread(() -> {
            if (!destroying && tab.session != null) {
                DesktopMode.reloadWithNewAgent(tab.session, target);
            }
        });
        return true;
    }

    // ------------------------------------------------------------------
    // ExtensionManager.Host
    // ------------------------------------------------------------------
    @Override
    public GeckoSession openExtensionTab(String url, boolean active) {
        // Two callers look identical from here:
        //  - an extension's tabs.create / onNewSession: GeckoView takes the returned session,
        //    opens it itself and Gecko loads the URL;
        //  - the app showing an extension page (its options): nobody else will open the session.
        // The session is therefore returned unopened; if GeckoView has not adopted it after a short
        // grace period when a URL was provided, we open it and load the URL ourselves.
        // [INCOGNITO] Extension pages are always normal tabs: an extension is not active in
        // incognito tabs unless it was allowed there, and its own pages are not private.
        final String safeUrl = (url != null && !url.trim().isEmpty()
                && ExtensionManager.isAllowedExtensionTabUrl(url, true)) ? url.trim() : null;
        final boolean shouldActivate = active || tabManager.count() == 0;
        final Tab t = createUnopenedTab(false, shouldActivate);
        t.pendingUrl = safeUrl;
        showWhenOpened(t, safeUrl != null && !safeUrl.isEmpty(), shouldActivate);
        return t.session;
    }

    @Override
    public boolean activateExtensionTab(GeckoSession session) {
        if (destroying || tabManager == null || session == null) return false;
        final Tab t = tabManager.findTabBySession(session);
        if (t == null) return false;
        final int idx = tabManager.getTabs().indexOf(t);
        if (idx < 0) return false;
        tabManager.switchTo(idx);
        return true;
    }

    @Override
    public boolean closeExtensionTab(GeckoSession session) {
        if (destroying || tabManager == null || session == null) return false;
        final Tab t = tabManager.findTabBySession(session);
        if (t == null) return false;
        final int idx = tabManager.getTabs().indexOf(t);
        if (idx < 0) return false;
        ExtensionManager.get().unregisterTabSession(session);
        tabManager.closeTab(idx);
        persistAllTabs();
        return true;
    }

    // ------------------------------------------------------------------
    // SuggestionsController.Listener
    // ------------------------------------------------------------------
    @Override
    public void onSuggestionPicked(String url) {
        skipNextUrlRevertOnBlur = true;
        navigateToUrl(url);
        urlBar.clearFocus();
        skipNextUrlRevertOnBlur = false;
        screen.hideKeyboard();
        suggestions.hide();
        updateToolbarState();
    }

    @Override
    public void onUrlFocusChanged(boolean hasFocus) {
        if (!hasFocus) {
            if (skipNextUrlRevertOnBlur) {
                skipNextUrlRevertOnBlur = false;
            } else if (tabManager != null && urlBar != null && suggestions != null) {
                final Tab t = tabManager.getActiveTab();
                final String restore = isActiveTabPrivacyLocked() ? "" : displayUrlForTab(t);
                if (!TextUtils.equals(urlBar.getText(), restore)) {
                    suggestions.setText(restore);
                }
            }
        }
        updateUrlFavicon();
    }

    // ------------------------------------------------------------------
    // BrowserDelegates.Host
    // ------------------------------------------------------------------
    @Override public TabManager getTabManager() { return tabManager; }
    @Override public HistoryStore getHistoryStore() { return history; }
    @Override public void onTabTitleChanged(Tab tab) {
        if (destroying || tab == null || tabManager == null) return;
        if (tabSwitcher != null && tabSwitcher.isShowing()) {
            tabSwitcher.refresh();
        }
        updateTabGroupBar();
    }
    @Override public GeckoSession.PrintDelegate createPrintDelegate(Tab tab) {
        return PdfSupport.createPrintDelegate(this, sRuntime, new PdfSupport.TabInfoProvider() {
            @Override public String getTitle() { return tab != null ? tab.title : null; }
            @Override public String getUrl() { return tab != null ? tab.url : null; }
            @Override public boolean isPrivate() { return tab != null && tab.isPrivate; }
        });
    }

    /**
     * [PERF] Called by the page delegates (onSessionStateChange / onPageStop),
     * which fire in bursts while a page loads or scrolls. The save is
     * coalesced (see TabPersistence.saveSoon) instead of re-serializing every
     * tab on each event. Lifecycle moments use persistAllTabsNow() below.
     */
    @Override
    public void persistAllTabs() {
        if (destroying || !ownsSavedTabs()) return;   // [WINDOW] a new window never writes the saved tabs
        TabPersistence.saveSoon(this, tabManager);
    }

    /**
     * Immediate save for lifecycle moments (pause, stop, trim, exit): same
     * synchronous call, same threads, same semantics as before. Unchanged
     * tabs are skipped inside TabPersistence, so repeated calls are cheap.
     */
    private void persistAllTabsNow() {
        if (!ownsSavedTabs()) return;   // [WINDOW] the saved tabs belong to the main window only
        TabPersistence.save(this, tabManager);
    }

    @Override public void removeFlashGuard() { screen.removeFlashGuard(); }
    @Override public void setProgressBarVisible(boolean visible) {
        screen.setProgressBarVisible(visible);
        if (!visible && pullRefresh != null) pullRefresh.setRefreshing(false);
    }

    @Override public void setLoadProgress(int progress) {
        screen.setProgress(progress);
    }

    @Override public void showContextMenu(int x, int y,
                                          GeckoSession.ContentDelegate.ContextElement element) {
        popups.showContextMenu(x, y, element);
    }

    @Override public void onSelectTextAt(int screenX, int screenY, String fallbackText) {
        if (destroying || isFinishing() || isDestroyed()
                || geckoView == null || !geckoView.isAttachedToWindow()
                || tabManager == null) {
            return;
        }
        final Tab active = tabManager.getActiveTab();
        if (active == null || active.session == null || !active.session.isOpen()) {
            return;
        }
        final int[] onScreen = new int[2];
        geckoView.getLocationOnScreen(onScreen);
        final int w = Math.max(1, geckoView.getWidth());
        final int h = Math.max(1, geckoView.getHeight());
        final float localX = Math.max(1f, Math.min(w - 1f, screenX - onScreen[0]));
        final float localY = Math.max(1f, Math.min(h - 1f, screenY - onScreen[1]));
        final float xRatio = Math.max(0f, Math.min(1f, localX / w));
        final float yRatio = Math.max(0f, Math.min(1f, localY / h));

        final Runnable fallback = () -> {
            if (destroying || isFinishing() || isDestroyed()) return;
            if (!TextUtils.isEmpty(fallbackText) && dialogs != null) {
                dialogs.showSelectableTextDialog(fallbackText,
                        () -> searchSelectedText(fallbackText));
            } else {
                Toast.makeText(this, "No selectable text here", Toast.LENGTH_SHORT).show();
            }
        };

        if (dragDrop == null) {
            fallback.run();
            return;
        }

        cancelSyntheticLongPress();
        final long attemptId = ++selectTextAttemptSeq;
        waitingSelectionAttemptId = attemptId;
        waitingSelectionSession = active.session;

        final boolean[] stepStarted = {false};
        final Runnable beginStep = new Runnable() {
            @Override
            public void run() {
                if (stepStarted[0]) return;
                stepStarted[0] = true;
                uiHandler.removeCallbacks(this);
                if (geckoView != null) geckoView.removeCallbacks(this);
                if (destroying || isFinishing() || isDestroyed()
                        || geckoView == null || !geckoView.isAttachedToWindow()
                        || tabManager == null || tabManager.getActiveTab() != active
                        || waitingSelectionAttemptId != attemptId) {
                    return;
                }
                geckoView.requestFocus();
                active.session.setFocused(true);

                dragDrop.prepareTextSelect(active.session, xRatio, yRatio, true, result -> {
                    if (destroying || isFinishing() || isDestroyed()
                            || tabManager == null || tabManager.getActiveTab() != active
                            || waitingSelectionAttemptId != attemptId) {
                        return;
                    }
                    if (result == null || !result.armed) {
                        waitingSelectionAttemptId = 0L;
                        waitingSelectionSession = null;
                        scheduleRestoreScriptCaretPref(0L);
                        fallback.run();
                        return;
                    }

                    final int curW = Math.max(1, geckoView.getWidth());
                    final int curH = Math.max(1, geckoView.getHeight());
                    final float targetX = result.hasExactPoint
                            ? Math.max(1f, Math.min(curW - 1f, result.exactXRatio * curW))
                            : localX;
                    final float targetY = result.hasExactPoint
                            ? Math.max(1f, Math.min(curH - 1f, result.exactYRatio * curH))
                            : localY;

                    if (result.selected) {
                        // Wait briefly for GeckoView AccessibleCaret + ShowSelectionAction from JS selection;
                        // if the native selection toolbar does not appear, fall through to synthetic long-press.
                        pendingSelectTextStep = () -> {
                            pendingSelectTextStep = null;
                            if (waitingSelectionAttemptId != attemptId
                                    || destroying || isFinishing() || isDestroyed()
                                    || tabManager == null || tabManager.getActiveTab() != active) {
                                return;
                            }
                            scheduleRestoreScriptCaretPref(0L);
                            dragDrop.clearTextSelection(active.session);
                            pendingSelectTextStep = () -> {
                                pendingSelectTextStep = null;
                                if (waitingSelectionAttemptId != attemptId) return;
                                startSyntheticLongPress(active, targetX, targetY, attemptId, fallback);
                            };
                            uiHandler.postDelayed(pendingSelectTextStep, 40L);
                        };
                        uiHandler.postDelayed(pendingSelectTextStep, 240L);
                    } else {
                        scheduleRestoreScriptCaretPref(0L);
                        startSyntheticLongPress(active, targetX, targetY, attemptId, fallback);
                    }
                });
            }
        };

        enableScriptSelectionCarets(() -> uiHandler.post(() -> {
            if (waitingSelectionAttemptId != attemptId || stepStarted[0]) return;
            if (geckoView != null) geckoView.postDelayed(beginStep, 35L);
            else uiHandler.postDelayed(beginStep, 35L);
        }));
        pendingSelectTextStep = beginStep;
        uiHandler.postDelayed(beginStep, 120L);
    }

    private void startSyntheticLongPress(Tab active, float localX, float localY,
                                         long attemptId, Runnable fallback) {
        if (destroying || isFinishing() || isDestroyed()
                || geckoView == null || !geckoView.isAttachedToWindow()
                || tabManager == null || tabManager.getActiveTab() != active
                || waitingSelectionAttemptId != attemptId) {
            return;
        }
        pendingSyntheticLongPressStart = () -> {
            pendingSyntheticLongPressStart = null;
            if (destroying || isFinishing() || isDestroyed()
                    || geckoView == null || !geckoView.isAttachedToWindow()
                    || tabManager == null || tabManager.getActiveTab() != active
                    || waitingSelectionAttemptId != attemptId) {
                return;
            }
            geckoView.requestFocus();
            active.session.setFocused(true);

            final int[] onScreen = new int[2];
            geckoView.getLocationOnScreen(onScreen);
            final long downTime = SystemClock.uptimeMillis();
            syntheticTouchDownTime = downTime;
            syntheticTouchX = localX;
            syntheticTouchY = localY;
            syntheticTouchDown = true;

            final MotionEvent down = obtainFingerTouchEvent(
                    downTime, downTime, MotionEvent.ACTION_DOWN, localX, localY, onScreen);
            dispatchingSyntheticTouch = true;
            try {
                geckoView.dispatchTouchEvent(down);
            } finally {
                dispatchingSyntheticTouch = false;
                down.recycle();
            }

            final long holdMs = Math.max(ViewConfiguration.getLongPressTimeout() + 250L, 750L);
            pendingSyntheticLongPressUp = () -> {
                pendingSyntheticLongPressUp = null;
                if (!syntheticTouchDown) return;
                syntheticTouchDown = false;
                if (destroying || isFinishing() || isDestroyed()
                        || geckoView == null || !geckoView.isAttachedToWindow()) {
                    return;
                }
                final int[] upOnScreen = new int[2];
                geckoView.getLocationOnScreen(upOnScreen);
                final MotionEvent up = obtainFingerTouchEvent(
                        downTime, downTime + holdMs, MotionEvent.ACTION_UP,
                        localX, localY, upOnScreen);
                dispatchingSyntheticTouch = true;
                try {
                    geckoView.dispatchTouchEvent(up);
                } finally {
                    dispatchingSyntheticTouch = false;
                    up.recycle();
                }
            };
            uiHandler.postDelayed(pendingSyntheticLongPressUp, holdMs);

            pendingSelectTextFallback = () -> {
                pendingSelectTextFallback = null;
                if (waitingSelectionAttemptId != attemptId) return;
                waitingSelectionAttemptId = 0L;
                waitingSelectionSession = null;
                scheduleRestoreScriptCaretPref(0L);
                fallback.run();
            };
            uiHandler.postDelayed(pendingSelectTextFallback, holdMs + 350L);
        };
        geckoView.post(pendingSyntheticLongPressStart);
    }

    private static MotionEvent obtainFingerTouchEvent(long downTime, long eventTime, int action,
                                                      float localX, float localY, int[] onScreen) {
        final int offX = onScreen != null ? onScreen[0] : 0;
        final int offY = onScreen != null ? onScreen[1] : 0;
        final MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[1];
        props[0] = new MotionEvent.PointerProperties();
        props[0].id = 0;
        props[0].toolType = MotionEvent.TOOL_TYPE_FINGER;

        final MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[1];
        coords[0] = new MotionEvent.PointerCoords();
        coords[0].x = offX + localX;
        coords[0].y = offY + localY;
        coords[0].pressure = 1.0f;
        coords[0].size = 0.1f;
        coords[0].touchMajor = 24f;
        coords[0].touchMinor = 24f;

        final MotionEvent ev = MotionEvent.obtain(
                downTime, eventTime, action,
                1, props, coords,
                0, 0, 1.0f, 1.0f, 0, 0,
                android.view.InputDevice.SOURCE_TOUCHSCREEN, 0);
        if (offX != 0 || offY != 0) {
            ev.offsetLocation(-offX, -offY);
        }
        return ev;
    }

    private void onNativeSelectionActionShown() {
        waitingSelectionAttemptId = 0L;
        waitingSelectionSession = null;
        if (pendingSelectTextStep != null) {
            if (geckoView != null) geckoView.removeCallbacks(pendingSelectTextStep);
            uiHandler.removeCallbacks(pendingSelectTextStep);
            pendingSelectTextStep = null;
        }
        if (pendingSelectTextFallback != null) {
            uiHandler.removeCallbacks(pendingSelectTextFallback);
            pendingSelectTextFallback = null;
        }
        if (pendingSyntheticLongPressStart != null) {
            if (geckoView != null) geckoView.removeCallbacks(pendingSyntheticLongPressStart);
            uiHandler.removeCallbacks(pendingSyntheticLongPressStart);
            pendingSyntheticLongPressStart = null;
        }
        scheduleRestoreScriptCaretPref(150L);
    }

    private void enableScriptSelectionCarets(Runnable onDone) {
        if (pendingRestoreCaretPrefTask != null) {
            uiHandler.removeCallbacks(pendingRestoreCaretPrefTask);
            pendingRestoreCaretPrefTask = null;
        }
        scriptCaretPrefModified = true;
        try {
            GeckoPreferenceController.setGeckoPref(
                    PREF_SCRIPT_CHANGE_UPDATE_MODE, 2,
                    GeckoPreferenceController.PREF_BRANCH_USER)
                    .accept(v -> {
                        if (!scriptCaretPrefModified || destroying || isFinishing() || isDestroyed()) {
                            try {
                                GeckoPreferenceController.clearGeckoUserPref(PREF_SCRIPT_CHANGE_UPDATE_MODE);
                            } catch (RuntimeException ignored) {
                            }
                            return;
                        }
                        onDone.run();
                    }, err -> {
                        if (!scriptCaretPrefModified || destroying || isFinishing() || isDestroyed()) {
                            return;
                        }
                        onDone.run();
                    });
        } catch (RuntimeException e) {
            onDone.run();
        }
    }

    private void scheduleRestoreScriptCaretPref(long delayMs) {
        if (!scriptCaretPrefModified) return;
        if (pendingRestoreCaretPrefTask != null) {
            uiHandler.removeCallbacks(pendingRestoreCaretPrefTask);
            pendingRestoreCaretPrefTask = null;
        }
        if (delayMs <= 0L) {
            restoreScriptCaretPref();
            return;
        }
        pendingRestoreCaretPrefTask = () -> {
            pendingRestoreCaretPrefTask = null;
            restoreScriptCaretPref();
        };
        uiHandler.postDelayed(pendingRestoreCaretPrefTask, delayMs);
    }

    private void restoreScriptCaretPref() {
        scriptCaretPrefModified = false;
        if (pendingRestoreCaretPrefTask != null) {
            uiHandler.removeCallbacks(pendingRestoreCaretPrefTask);
            pendingRestoreCaretPrefTask = null;
        }
        try {
            GeckoPreferenceController.clearGeckoUserPref(PREF_SCRIPT_CHANGE_UPDATE_MODE);
        } catch (RuntimeException ignored) {
        }
    }

    private void cancelSyntheticLongPress() {
        waitingSelectionAttemptId = 0L;
        waitingSelectionSession = null;
        if (pendingSelectTextStep != null) {
            if (geckoView != null) geckoView.removeCallbacks(pendingSelectTextStep);
            uiHandler.removeCallbacks(pendingSelectTextStep);
            pendingSelectTextStep = null;
        }
        if (pendingSelectTextFallback != null) {
            uiHandler.removeCallbacks(pendingSelectTextFallback);
            pendingSelectTextFallback = null;
        }
        if (pendingSyntheticLongPressStart != null) {
            if (geckoView != null) geckoView.removeCallbacks(pendingSyntheticLongPressStart);
            uiHandler.removeCallbacks(pendingSyntheticLongPressStart);
            pendingSyntheticLongPressStart = null;
        }
        if (pendingSyntheticLongPressUp != null) {
            uiHandler.removeCallbacks(pendingSyntheticLongPressUp);
            pendingSyntheticLongPressUp = null;
        }
        if (scriptCaretPrefModified) {
            restoreScriptCaretPref();
        }
        if (syntheticTouchDown && geckoView != null && geckoView.isAttachedToWindow()) {
            syntheticTouchDown = false;
            final int[] onScreen = new int[2];
            geckoView.getLocationOnScreen(onScreen);
            final long now = SystemClock.uptimeMillis();
            final MotionEvent cancel = obtainFingerTouchEvent(
                    syntheticTouchDownTime, now, MotionEvent.ACTION_CANCEL,
                    syntheticTouchX, syntheticTouchY, onScreen);
            dispatchingSyntheticTouch = true;
            try {
                geckoView.dispatchTouchEvent(cancel);
            } finally {
                dispatchingSyntheticTouch = false;
                cancel.recycle();
            }
        } else {
            syntheticTouchDown = false;
        }
    }
    @Override public void setFullScreen(boolean fullScreen) {
        // [FIND] The find bar must not float over a fullscreen video.
        if (fullScreen && findInPage != null && findInPage.isVisible()) findInPage.close();
        // [FULLSCREEN] Remember which tab is in fullscreen so Back can take it out of it.
        fullScreenTab = fullScreen ? tabManager.getActiveTab() : null;
        screen.setFullScreenMode(fullScreen);
        PageTranslator.get().setFullScreen(fullScreen);   // [TRANSLATE]            
    }

    /**
     * [FULLSCREEN] Takes the page that is in fullscreen out of it and brings the toolbar back.
     * GeckoView never leaves fullscreen by itself (there is no Esc key on a phone): the app has
     * to ask with exitFullScreen(), and the page then reports onFullScreen(false). The toolbar is
     * restored here at once rather than waiting for that report, so it can never stay hidden;
     * the report that follows finds nothing left to do.
     */
    private void leaveFullScreen() {
        final Tab fs = fullScreenTab;
        fullScreenTab = null;
        screen.setFullScreenMode(false);
        PageTranslator.get().setFullScreen(false);   // [TRANSLATE]            
        if (fs != null && fs.session.isOpen()) {
            try {
                fs.session.exitFullScreen();
            } catch (RuntimeException e) {
                Log.w(TAG, "exitFullScreen failed", e);
            }
        }
    }
    // [F6] Contract of NavigationDelegate.onNewSession(): return a NEW,
    // already-open session and DO NOT load the URI — GeckoView loads finalUri
    // into the returned session itself. Pre-loading it here (the old
    // createTabAndLoad) caused a duplicate load for every target=_blank link.
    // ------------------------------------------------------------------
    // [POPUP] Tabs that GeckoView opens itself
    // ------------------------------------------------------------------
    //
    // When a page asks for a new window (target=_blank, window.open) or an extension calls
    // tabs.create, GeckoView needs a NEW, UNOPENED GeckoSession. It opens that session itself,
    // wiring it to the window the page requested (that is what keeps window.opener working).
    // Handing it a session that is already open fails with
    // "Must use an unopened GeckoSession instance", which crashed the app for every such link.
    // So these tabs are created unopened, handed back, and only shown once they are open.

    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    /** Creates a tab whose session is NOT opened (and not attached to the view) yet. */
    private Tab createUnopenedTab(boolean privateMode) {
        return createUnopenedTab(privateMode, true);
    }

    private Tab createUnopenedTab(boolean privateMode, boolean activate) {
        final Tab opener = tabManager.getActiveTab();
        final Tab t = tabManager.createTab(privateMode, activate);   // [INCOGNITO]
        t.awaitingOpen = true;
        t.opener = opener;
        setDesktopMode(t, opener != null && opener.desktopMode);   // [DESKTOP] keep the site type
        attachDelegates(t);   // [SELECT]
        return t;
    }

    @Override public Tab createNewSessionTab() {
        // [INCOGNITO] GeckoView requires the new window of a page to be private exactly when the
        // page is private (the two kinds share nothing), so the kind is taken from the opener.
        final Tab current = tabManager.getActiveTab();
        final Tab t = createUnopenedTab(current != null && current.isPrivate);
        t.openedByPage = true;
        t.backReturnsToOpener = t.opener != null;   // [BACK] Back on its first page returns to the opener
        if (BrowserSettings.isTabGroupsEnabled(this)
                && BrowserSettings.isAutoGroupLinksEnabled(this)
                && current != null) {
            final TabGroup existing = tabManager.getGroupForTab(current);
            if (existing != null && existing.isPrivate == t.isPrivate) {
                tabManager.addTabToGroup(t, existing.id);
            }
        }
        return t;
    }

    @Override public void onNewSessionReturned(Tab t) {
        showWhenOpened(t, false, true);
    }

    @Override public void onTabScrollChanged(Tab tab, int scrollX, int scrollY) {
        if (pullRefresh != null && tab == tabManager.getActiveTab() && scrollY > 24) {
            pullRefresh.onPageScrolledAwayFromTop();
        }
    }

    /**
     * Shows a tab whose session GeckoView is about to open (see SessionAdoption for the timing).
     *
     * @param mayOpenItself true when nobody but us can open it (the app asked for the tab, as with
     *                      an extension's options page): after a short grace period we open it and
     *                      load {@code pendingUrl}. false when GeckoView must adopt it: if it never
     *                      does, the empty tab is dropped.
     */
    private void showWhenOpened(final Tab t, final boolean mayOpenItself, final boolean activateOnOpen) {
        SessionAdoption.await(new SessionAdoption.Scheduler() {
            @Override public void post(Runnable r) { uiHandler.post(r); }
            @Override public void postDelayed(Runnable r, long delayMs) { uiHandler.postDelayed(r, delayMs); }
        }, new SessionAdoption.Target() {
            @Override public boolean isGone() {
                return destroying || !tabManager.getTabs().contains(t);
            }
            @Override public boolean isOpen() {
                return t.session.isOpen();
            }
            @Override public void adopted() {
                t.awaitingOpen = false;            // GeckoView opened it (and loads the address itself)
                final String queued = t.reloadOnOpen;
                if (!TextUtils.isEmpty(queued)) {
                    t.reloadOnOpen = null;
                    t.pendingLoadUrl = queued;
                    t.failedUrl = null;
                    t.hasLoadError = false;
                    t.session.loadUri(queued);
                }
                tabManager.notifyTabsChanged();
                if (activateOnOpen) tabManager.notifyActiveChanged();
                else refreshWindowTabPriorities();
            }
            @Override public void openItself() {
                t.awaitingOpen = false;
                t.session.open(sRuntime);
                final String urlToLoad = !TextUtils.isEmpty(t.reloadOnOpen)
                        ? t.reloadOnOpen : t.pendingUrl;
                t.reloadOnOpen = null;
                if (!TextUtils.isEmpty(urlToLoad)) {
                    t.pendingLoadUrl = urlToLoad;
                    t.failedUrl = null;
                    t.hasLoadError = false;
                    t.session.loadUri(urlToLoad);
                }
                tabManager.notifyTabsChanged();
                if (activateOnOpen) tabManager.notifyActiveChanged();
                else refreshWindowTabPriorities();
            }
            @Override public void dropped() {
                t.awaitingOpen = false;            // GeckoView never took the window
                final int idx = tabManager.getTabs().indexOf(t);
                if (idx >= 0) tabManager.closeTab(idx);
            }
        }, mayOpenItself);
    }

    @Override public void requestAndroidPermissions(
            String[] permissions, GeckoSession.PermissionDelegate.Callback callback) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            callback.grant();
            return;
        }
        boolean allGranted = true;
        for (String p : permissions) {
            if (checkSelfPermission(p)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                allGranted = false;
                break;
            }
        }
        if (allGranted) {
            callback.grant();
        } else {
            // [FIX] A second request can arrive while the system dialog of the first is still up
            // (a page asking twice). It simply replaced the first callback, which was then never
            // answered: the page's first request hung until the tab was closed.
            if (pendingPermissionCallback != null) pendingPermissionCallback.reject();
            pendingPermissionCallback = callback;
            requestPermissions(permissions, REQ_ANDROID_PERMS);
        }
    }
    @Override public void showContentPermissionDialog(
            String uri, int type, org.mozilla.geckoview.GeckoResult<Integer> result) {
        final Tab active = tabManager != null ? tabManager.getActiveTab() : null;
        showContentPermissionDialog(active, uri, type, result);
    }

    @Override public void showContentPermissionDialog(
            Tab tab, String uri, int type, org.mozilla.geckoview.GeckoResult<Integer> result) {
        final boolean isPrivate = tab != null && tab.isPrivate;
        final SitePermissionsStore.Decision saved =
                SitePermissionsStore.getContentDecision(this, uri, type, isPrivate);
        if (saved == SitePermissionsStore.Decision.ALLOW) {
            result.complete(GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW);
            return;
        }
        if (saved == SitePermissionsStore.Decision.BLOCK) {
            result.complete(GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY);
            return;
        }
        // [AUTOPLAY] GeckoView asks the app about autoplay whenever a page starts media that
        // is not allowed to play by itself (no tap on the page yet): "play video" and "play
        // audio", on practically every site (ads, banner videos). When no per-site rule is set,
        // fall back to the global autoplay setting so no dialog interrupts page loads.
        if (type == GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE
                || type == GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE) {
            result.complete(BrowserSettings.autoplayAnswer(this, type));
            return;
        }
        dialogs.showContentPermissionDialog(uri, type, result, null, true, isPrivate,
                (allowed, remember) -> {
                    if (remember) {
                        SitePermissionsStore.setContentDecision(
                                this, uri, type,
                                allowed ? SitePermissionsStore.Decision.ALLOW
                                        : SitePermissionsStore.Decision.BLOCK,
                                isPrivate);
                    }
                });
    }

    @Override public void showMediaPermissionDialog(String uri,
            GeckoSession.PermissionDelegate.MediaSource[] video,
            GeckoSession.PermissionDelegate.MediaSource[] audio,
            GeckoSession.PermissionDelegate.MediaCallback callback) {
        final Tab active = tabManager != null ? tabManager.getActiveTab() : null;
        showMediaPermissionDialog(active, uri, video, audio, callback);
    }

    @Override public void showMediaPermissionDialog(Tab tab, String uri,
            GeckoSession.PermissionDelegate.MediaSource[] video,
            GeckoSession.PermissionDelegate.MediaSource[] audio,
            GeckoSession.PermissionDelegate.MediaCallback callback) {
        final boolean isPrivate = tab != null && tab.isPrivate;
        final boolean wantsCamera = video != null && video.length > 0;
        final boolean wantsMic = audio != null && audio.length > 0;
        if (!wantsCamera && !wantsMic) {
            callback.reject();
            return;
        }
        final SitePermissionsStore.Decision cam = wantsCamera
                ? SitePermissionsStore.getDecision(this, uri, SitePermissionsStore.KEY_CAMERA, isPrivate)
                : SitePermissionsStore.Decision.ALLOW;
        final SitePermissionsStore.Decision mic = wantsMic
                ? SitePermissionsStore.getDecision(this, uri, SitePermissionsStore.KEY_MIC, isPrivate)
                : SitePermissionsStore.Decision.ALLOW;
        if ((wantsCamera && cam == SitePermissionsStore.Decision.BLOCK)
                || (wantsMic && mic == SitePermissionsStore.Decision.BLOCK)) {
            callback.reject();
            return;
        }
        if ((!wantsCamera || cam == SitePermissionsStore.Decision.ALLOW)
                && (!wantsMic || mic == SitePermissionsStore.Decision.ALLOW)) {
            callback.grant(wantsCamera ? video[0] : null, wantsMic ? audio[0] : null);
            return;
        }
        dialogs.showMediaPermissionDialog(uri, video, audio, callback, true, isPrivate,
                (allowed, remember) -> {
                    if (remember) {
                        final SitePermissionsStore.Decision d = allowed
                                ? SitePermissionsStore.Decision.ALLOW
                                : SitePermissionsStore.Decision.BLOCK;
                        if (wantsCamera) {
                            SitePermissionsStore.setDecision(
                                    this, uri, SitePermissionsStore.KEY_CAMERA, d, isPrivate);
                        }
                        if (wantsMic) {
                            SitePermissionsStore.setDecision(
                                    this, uri, SitePermissionsStore.KEY_MIC, d, isPrivate);
                        }
                    }
                });
    }

    @Override public void onTabLocationChanged(Tab tab, String url) {
        // [BACK] Set by stepHistory(); consumed by the location report that ends that step.
        final boolean afterHistoryStep = tab.historyStepPending;
        tab.historyStepPending = false;
        syncTabFaviconOrigin(tab, url, false);
        if (tab != tabManager.getActiveTab()) {
            final Tab active = tabManager.getActiveTab();
            if (active != null && active.groupId != null && active.groupId.equals(tab.groupId)) {
                updateTabGroupBar();
            }
            return;
        }
        // [F14] url arrives sanitized ("" for about:blank), so an empty value
        // CLEARS the bar instead of leaving "about:blank" sitting in it.
        if (!urlBar.hasFocus()) suggestions.setText(url == null ? "" : url);
        // [BACK] A Back/Forward step that lands on the blank home entry shows the home panel
        // (it used to leave an empty black page); landing on a page hides it.
        if (afterHistoryStep) screen.showHomePanel(url == null || url.isEmpty());
        updateUrlFavicon();
        updateTabGroupBar();
    }

    @Override public void onTabLoadError(Tab tab, String failedUrl) {
        if (destroying || tab == null || tabManager == null) return;
        syncTabFaviconOrigin(tab, failedUrl, false);
        if (tab != tabManager.getActiveTab()) {
            final Tab active = tabManager.getActiveTab();
            if (active != null && active.groupId != null && active.groupId.equals(tab.groupId)) {
                updateTabGroupBar();
            }
            return;
        }
        if (pullRefresh != null) pullRefresh.setRefreshing(false);
        screen.setProgressBarVisible(false);
        screen.showHomePanel(false);
        final String shownUrl = displayUrlForTab(tab);
        if (!urlBar.hasFocus() && !TextUtils.equals(urlBar.getText(), shownUrl)) {
            suggestions.setText(shownUrl);
        }
        updateUrlFavicon();
        updateTabGroupBar();
    }

    private static boolean isBlockedExternalScheme(String scheme) {
        return ExternalAppOpener.isBlockedExternalScheme(scheme);
    }

    @Override public void handleExternalAppNavigation(
            Tab tab,
            String uri,
            List<ExternalAppOpener.TargetApp> specializedApps,
            GeckoResult<AllowOrDeny> result) {
        if (result == null) return;
        if (destroying || isFinishing() || isDestroyed()
                || tab == null || tabManager == null || !tabManager.getTabs().contains(tab)) {
            result.complete(AllowOrDeny.ALLOW);
            return;
        }
        final BrowserSettings.ExternalLinksMode mode = BrowserSettings.getExternalLinksMode(this);
        if (mode == BrowserSettings.ExternalLinksMode.NEVER) {
            tab.externalAppBypassHost = ExternalAppOpener.normalizeHost(uri);
            result.complete(AllowOrDeny.ALLOW);
            return;
        }
        final Uri parsed = ExternalAppOpener.parseSafeExternalUri(uri);
        if (parsed == null || specializedApps == null || specializedApps.isEmpty()) {
            result.complete(AllowOrDeny.ALLOW);
            return;
        }
        if (mode == BrowserSettings.ExternalLinksMode.ALWAYS
                && !tab.isPrivate
                && specializedApps.size() == 1) {
            if (ExternalAppOpener.launchInComponent(this, parsed, specializedApps.get(0).component)) {
                if (TextUtils.equals(tab.pendingLoadUrl, uri)) {
                    tab.pendingLoadUrl = null;
                }
                tab.isLoading = false;
                tab.loadProgress = 0;
                if (tab == tabManager.getActiveTab()) screen.setProgressBarVisible(false);
                result.complete(AllowOrDeny.DENY);
                closeOrphanExternalTab(tab);
            } else {
                tab.externalAppBypassHost = ExternalAppOpener.normalizeHost(uri);
                tab.externalAppBypassUntilMs = SystemClock.elapsedRealtime() + 3000L;
                result.complete(AllowOrDeny.ALLOW);
            }
            return;
        }
        trackExternalAppDialog(ExternalAppOpener.showNavigationPromptDialog(
                this,
                uri,
                tab.isPrivate,
                specializedApps,
                allowInBrowser -> {
                    if (Boolean.TRUE.equals(allowInBrowser)) {
                        tab.externalAppBypassHost = ExternalAppOpener.normalizeHost(uri);
                        tab.externalAppBypassUntilMs = SystemClock.elapsedRealtime() + 3000L;
                        result.complete(AllowOrDeny.ALLOW);
                    } else {
                        if (TextUtils.equals(tab.pendingLoadUrl, uri)) {
                            tab.pendingLoadUrl = null;
                        }
                        tab.isLoading = false;
                        tab.loadProgress = 0;
                        if (tab == tabManager.getActiveTab()) screen.setProgressBarVisible(false);
                        result.complete(AllowOrDeny.DENY);
                        closeOrphanExternalTab(tab);
                    }
                },
                this::trackExternalAppDialog));
    }

    @Override public void onNavigationDenied(Tab tab) {
        if (tab != null) {
            tab.isLoading = false;
            tab.loadProgress = 0;
            if (tab == tabManager.getActiveTab()) {
                screen.setProgressBarVisible(false);
            }
        }
        restoreHomePanelIfActiveTabEmpty(tab);
    }

    private void restoreHomePanelIfActiveTabEmpty(Tab tab) {
        if (destroying || tab == null || tabManager == null) return;
        if (tab == tabManager.getActiveTab()
                && !tab.hasContent
                && TextUtils.isEmpty(tab.pendingLoadUrl)
                && isActiveTabEmpty()) {
            screen.showHomePanel(true);
            updateToolbarState();
        }
    }

    @Override public void openExternalUri(String uri) {
        final Tab active = tabManager == null ? null : tabManager.getActiveTab();
        openExternalUriForTab(active, uri);
    }

    @Override public void openExternalUriForTab(Tab tab, String uri) {
        if (uri == null || uri.trim().isEmpty()) return;
        if (destroying || isFinishing() || isDestroyed()) return;
        try {
            final String trimmed = uri.trim();
            final boolean isPrivate = tab != null && tab.isPrivate;
            if (ExtensionManager.get().handleSubscriptionUri(
                    this, trimmed, isPrivate, () -> closeOrphanExternalTab(tab))) {
                return;
            }
            final Uri parsed = Uri.parse(trimmed);
            final String scheme = parsed.getScheme();
            final BrowserSettings.ExternalLinksMode mode = BrowserSettings.getExternalLinksMode(this);

            if ("intent".equalsIgnoreCase(scheme)) {
                final Intent intent = Intent.parseUri(trimmed, Intent.URI_INTENT_SCHEME);
                final String explicitFallback = safeHttpFallbackUrl(intent.getStringExtra("browser_fallback_url"));
                final String action = intent.getAction();
                if (action != null && !Intent.ACTION_VIEW.equals(action)) {
                    if (explicitFallback != null) loadFallbackInTab(tab, explicitFallback);
                    else closeOrphanExternalTab(tab);
                    return;
                }
                if (action == null) intent.setAction(Intent.ACTION_VIEW);
                intent.setComponent(null);
                intent.setSelector(null);
                intent.setClipData(null);
                intent.setSourceBounds(null);
                intent.replaceExtras((Bundle) null);
                intent.removeFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
                intent.addCategory(Intent.CATEGORY_BROWSABLE);
                if (getPackageName().equalsIgnoreCase(intent.getPackage())) {
                    if (explicitFallback != null) loadFallbackInTab(tab, explicitFallback);
                    else closeOrphanExternalTab(tab);
                    return;
                }
                final Uri dataUri = intent.getData();
                if (dataUri == null || isBlockedExternalScheme(dataUri.getScheme())) {
                    if (explicitFallback != null) loadFallbackInTab(tab, explicitFallback);
                    else closeOrphanExternalTab(tab);
                    return;
                }
                String resolvedFallback = explicitFallback != null
                        ? explicitFallback
                        : buildMarketWebFallback(dataUri);
                if (resolvedFallback == null && ExternalAppOpener.isHttpOrHttps(dataUri.getScheme())) {
                    resolvedFallback = safeHttpFallbackUrl(dataUri.toString());
                }
                final String fallbackUrl = resolvedFallback;
                if (mode == BrowserSettings.ExternalLinksMode.NEVER) {
                    if (fallbackUrl != null) {
                        loadFallbackInTab(tab, fallbackUrl);
                    } else {
                        Toast.makeText(this, R.string.open_in_app_none, Toast.LENGTH_SHORT).show();
                        closeOrphanExternalTab(tab);
                    }
                    return;
                }
                final List<ExternalAppOpener.TargetApp> apps =
                        ExternalAppOpener.queryAppsForIntent(this, intent);
                if (apps.isEmpty()) {
                    if (fallbackUrl != null) {
                        loadFallbackInTab(tab, fallbackUrl);
                    } else {
                        if (!ExternalAppOpener.launchPreparedIntent(this, intent, null)) {
                            Toast.makeText(this, R.string.open_in_app_none, Toast.LENGTH_SHORT).show();
                        }
                        closeOrphanExternalTab(tab);
                    }
                    return;
                }
                if (mode == BrowserSettings.ExternalLinksMode.ALWAYS && !isPrivate && apps.size() == 1) {
                    if (!ExternalAppOpener.launchPreparedIntent(this, intent, apps.get(0).component)) {
                        if (fallbackUrl != null) {
                            loadFallbackInTab(tab, fallbackUrl);
                        } else {
                            Toast.makeText(this, R.string.open_in_app_launch_failed, Toast.LENGTH_SHORT).show();
                            closeOrphanExternalTab(tab);
                        }
                    } else {
                        closeOrphanExternalTab(tab);
                    }
                    return;
                }
                final String preview = !TextUtils.isEmpty(dataUri.toString()) ? dataUri.toString() : trimmed;
                final Runnable fallbackAction = fallbackUrl != null
                        ? () -> loadFallbackInTab(tab, fallbackUrl)
                        : null;
                trackExternalAppDialog(ExternalAppOpener.showExternalIntentPromptDialog(
                        this, preview, intent, isPrivate, apps, fallbackUrl, fallbackAction,
                        () -> closeOrphanExternalTab(tab)));
                return;
            }

            if (isBlockedExternalScheme(scheme)) {
                closeOrphanExternalTab(tab);
                return;
            }
            final String marketWebFallback = buildMarketWebFallback(parsed);
            if (mode == BrowserSettings.ExternalLinksMode.NEVER) {
                if (marketWebFallback != null) {
                    loadFallbackInTab(tab, marketWebFallback);
                } else {
                    Toast.makeText(this, R.string.open_in_app_none, Toast.LENGTH_SHORT).show();
                    closeOrphanExternalTab(tab);
                }
                return;
            }
            final Intent intent = new Intent(Intent.ACTION_VIEW, parsed);
            intent.addCategory(Intent.CATEGORY_BROWSABLE);
            final List<ExternalAppOpener.TargetApp> apps =
                    ExternalAppOpener.queryAppsForIntent(this, intent);
            if (apps.isEmpty()) {
                if (marketWebFallback != null) {
                    loadFallbackInTab(tab, marketWebFallback);
                } else {
                    if (!ExternalAppOpener.launchPreparedIntent(this, intent, null)) {
                        Toast.makeText(this, R.string.open_in_app_none, Toast.LENGTH_SHORT).show();
                    }
                    closeOrphanExternalTab(tab);
                }
                return;
            }
            if (mode == BrowserSettings.ExternalLinksMode.ALWAYS && !isPrivate && apps.size() == 1) {
                if (!ExternalAppOpener.launchPreparedIntent(this, intent, apps.get(0).component)) {
                    if (marketWebFallback != null) {
                        loadFallbackInTab(tab, marketWebFallback);
                    } else {
                        Toast.makeText(this, R.string.open_in_app_launch_failed, Toast.LENGTH_SHORT).show();
                        closeOrphanExternalTab(tab);
                    }
                } else {
                    closeOrphanExternalTab(tab);
                }
                return;
            }
            final Runnable fallbackAction = marketWebFallback != null
                    ? () -> loadFallbackInTab(tab, marketWebFallback)
                    : null;
            trackExternalAppDialog(ExternalAppOpener.showExternalIntentPromptDialog(
                    this, trimmed, intent, isPrivate, apps, marketWebFallback, fallbackAction,
                    () -> closeOrphanExternalTab(tab)));
        } catch (Exception e) {
            Log.e(TAG, "open external uri failed: " + e.getClass().getSimpleName());
        }
    }

    private static String safeHttpFallbackUrl(String rawFallback) {
        final Uri u = ExternalAppOpener.parseSafeExternalUri(rawFallback);
        if (u == null || !ExternalAppOpener.isHttpOrHttps(u.getScheme())) return null;
        return rawFallback.trim();
    }

    private static String browserUrlForContextMenu(String rawUrl) {
        final String webUrl = safeHttpFallbackUrl(rawUrl);
        if (webUrl != null) return webUrl;
        if (rawUrl == null || rawUrl.trim().isEmpty()) return null;
        try {
            return buildMarketWebFallback(Uri.parse(rawUrl.trim()));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String buildMarketWebFallback(Uri parsed) {
        if (parsed == null || !"market".equalsIgnoreCase(parsed.getScheme())) return null;
        final String host = parsed.getHost();
        final String query = parsed.getEncodedQuery();
        if ("details".equalsIgnoreCase(host) && !TextUtils.isEmpty(query)) {
            return "https://play.google.com/store/apps/details?" + query;
        }
        if ("search".equalsIgnoreCase(host) && !TextUtils.isEmpty(query)) {
            return "https://play.google.com/store/search?" + query;
        }
        return null;
    }

    private void closeOrphanExternalTab(Tab tab) {
        if (destroying || tab == null || tabManager == null) return;
        if (!tab.openedByPage || tab.hasContent
                || !TextUtils.isEmpty(tab.url)
                || !TextUtils.isEmpty(tab.pendingLoadUrl)
                || !TextUtils.isEmpty(tab.reloadOnOpen)
                || tabManager.count() <= 1) {
            restoreHomePanelIfActiveTabEmpty(tab);
            return;
        }
        final int idx = tabManager.getTabs().indexOf(tab);
        if (idx >= 0) {
            tabManager.closeTab(idx);
        } else {
            restoreHomePanelIfActiveTabEmpty(tab);
        }
    }

    private void loadFallbackInTab(Tab tab, String url) {
        if (url == null || url.isEmpty() || destroying) return;
        final Tab target = tab != null ? tab : (tabManager == null ? null : tabManager.getActiveTab());
        if (target == null) return;
        target.externalAppBypassHost = ExternalAppOpener.normalizeHost(url);
        target.externalAppBypassUntilMs = SystemClock.elapsedRealtime() + 3000L;
        target.pendingLoadUrl = url;
        target.failedUrl = null;
        target.hasLoadError = false;
        if (tabManager != null && target == tabManager.getActiveTab()) {
            screen.showHomePanel(false);
        }
        if (target.session.isOpen()) {
            target.session.loadUri(url);
        } else {
            target.reloadOnOpen = url;
        }
    }

    // ------------------------------------------------------------------
    // [MEDIA] Notification permission (Android 13+)
    // ------------------------------------------------------------------

    /**
     * The playback notification (and its controls) is only shown if the user
     * allowed notifications. Ask once, the first time something plays while
     * the app is on screen; playback itself works either way.
     */
    private void askForNotificationPermissionOnce() {
        if (Build.VERSION.SDK_INT < 33 || destroying || isFinishing() || !resumed) return;
        final String perm = "android.permission.POST_NOTIFICATIONS";
        if (checkSelfPermission(perm) == android.content.pm.PackageManager.PERMISSION_GRANTED) return;
        final android.content.SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        if (prefs.getBoolean(PREF_MEDIA_NOTIF_ASKED, false)) return;
        prefs.edit().putBoolean(PREF_MEDIA_NOTIF_ASKED, true).apply();
        requestPermissions(new String[]{perm}, REQ_POST_NOTIFICATIONS);
    }

    // ------------------------------------------------------------------
    // [LAN] Android 17 "local network" permission
    // ------------------------------------------------------------------

    /**
     * Android 17 blocks connections to the user's own network (router, modem,
     * NAS ...) for apps without the ACCESS_LOCAL_NETWORK runtime permission;
     * the symptom is a long hang followed by a timeout. Explain, ask, then
     * load the page the user wanted. A no-op on older Android versions and
     * once access has been granted (which also keeps a failing load from
     * ever re-triggering itself).
     */
    @Override
    public void requestLocalNetworkAccess(String uri) {
        if (uri == null || destroying || isFinishing()) return;
        if (!LocalNetworkAccess.isMissing(this)) return;
        if (pendingLocalNetworkUrl != null) {   // a prompt is already showing: keep the newest target
            pendingLocalNetworkUrl = uri;
            return;
        }
        pendingLocalNetworkUrl = uri;
        closeDialog(localNetworkPrompt);
        localNetworkPrompt = BrowserDialogs.showGlassMessageDialog(
                this,
                getString(R.string.lan_prompt_title),
                getString(R.string.lan_prompt_message),
                getString(R.string.action_continue),
                BrowserDialogs.BTN_PRIMARY,
                () -> requestPermissions(new String[]{LocalNetworkAccess.PERMISSION}, REQ_LOCAL_NETWORK),
                getString(R.string.action_not_now),
                this::cancelLocalNetworkRequest,
                this::cancelLocalNetworkRequest);
    }

    private void cancelLocalNetworkRequest() {
        final String cancelled = pendingLocalNetworkUrl;
        pendingLocalNetworkUrl = null;
        final Tab t = tabManager == null ? null : tabManager.getActiveTab();
        if (t != null && cancelled != null && cancelled.equals(t.pendingLoadUrl)) {
            t.pendingLoadUrl = null;
        }
        // navigateToUrl() hides the home panel before the load is held back; put it back.
        screen.showHomePanel(isActiveTabEmpty());
        updateToolbarState();
    }

    private void showLocalNetworkDenied(final String url) {
        if (destroying || isFinishing()) return;
        closeDialog(localNetworkDenied);
        localNetworkDenied = BrowserDialogs.showGlassMessageDialog(
                this,
                getString(R.string.lan_denied_title),
                getString(R.string.lan_denied_message),
                getString(R.string.action_open_settings),
                BrowserDialogs.BTN_PRIMARY,
                () -> {
                    retryAfterSettingsUrl = url;
                    try {
                        startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", getPackageName(), null)));
                    } catch (Exception e) {
                        Log.w(TAG, "open app settings failed", e);
                        retryAfterSettingsUrl = null;
                    }
                },
                getString(R.string.action_not_now),
                null,
                null);
    }

    /** Closes a dialog that is still up cleanly. */
    private static void closeDialog(Dialog d) {
        if (d != null) {
            try {
                if (d.isShowing()) d.dismiss();
            } catch (Exception ignored) {
            }
        }
    }

    // ------------------------------------------------------------------
    // [DOWNLOAD]
    // ------------------------------------------------------------------

    /** A page started a download (attachment, download attribute, a type GeckoView can't show, blob:). */
    @Override
    public boolean onDownloadResponse(final Tab tab, WebResponse response) {
        try {
            final String mime = responseHeader(response, "content-type");
            final String disposition = responseHeader(response, "content-disposition");
            Runnable whenStreamDone = null;
            if (tab.openedByPage && !tab.hasContent) {
                // A new window opened only to deliver a file stays empty: return to the page that
                // opened it now, and close the empty window once the transfer no longer needs it.
                final Tab opener = tab.opener;
                if (opener != null && tab == tabManager.getActiveTab()) {
                    final int at = tabManager.getTabs().indexOf(opener);
                    if (at >= 0) tabManager.switchTo(at);
                }
                whenStreamDone = () -> {
                    final int idx = tabManager.getTabs().indexOf(tab);
                    if (idx >= 0 && !tab.hasContent) tabManager.closeTab(idx);
                };
            }
            if (!BrowserSettings.isPdfViewerEnabled(this)
                    && response.body != null
                    && PdfSupport.isPdfResponse(response.uri, mime, disposition)) {
                if (PdfSupport.handleExternalPdfResponse(
                        this, sRuntime, response, tab.title, tab.isPrivate, whenStreamDone)) {
                    return true;
                }
            }
            askForNotificationPermissionOnce();
            DownloadEngine.get(this).enqueue(sRuntime,
                    DownloadEngine.requestFromResponse(response, whenStreamDone, tab.isPrivate));
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "download engine could not start, using the fallback", e);
            return false;
        }
    }

    private static String responseHeader(WebResponse response, String lowerName) {
        if (response == null || response.headers == null) return null;
        for (java.util.Map.Entry<String, String> e : response.headers.entrySet()) {
            if (e.getKey() != null && e.getKey().toLowerCase(Locale.ROOT).equals(lowerName)) {
                return e.getValue();
            }
        }
        return null;
    }

    private GeckoWebExecutor downloadProbeExecutor;
    private final Set<Runnable> pendingDownloadProbeTimeouts = new HashSet<>();

    private GeckoWebExecutor getDownloadProbeExecutor() {
        if (downloadProbeExecutor == null && sRuntime != null) {
            downloadProbeExecutor = new GeckoWebExecutor(sRuntime);
        }
        return downloadProbeExecutor;
    }

    /**
     * Checks response headers for a navigation matching {@link DownloadPolicy} before either
     * allowing the page to open normally in the tab (e.g., an HTML landing/redirect page) or
     * handing the actual media/text file stream to {@link DownloadEngine}.
     */
    @Override
    public void handleDownloadNavigation(
            final Tab tab,
            final String url,
            final String referrer,
            final GeckoResult<AllowOrDeny> result) {
        if (result == null) return;
        if (destroying || isFinishing() || isDestroyed()
                || tab == null || tabManager == null || !tabManager.getTabs().contains(tab)
                || sRuntime == null || url == null || url.isEmpty()) {
            result.complete(AllowOrDeny.ALLOW);
            return;
        }
        final GeckoWebExecutor exec = getDownloadProbeExecutor();
        if (exec == null) {
            result.complete(AllowOrDeny.ALLOW);
            return;
        }
        final AtomicBoolean settled = new AtomicBoolean(false);
        final Runnable[] timeoutHolder = new Runnable[1];
        final Runnable timeoutTask = () -> {
            pendingDownloadProbeTimeouts.remove(timeoutHolder[0]);
            if (settled.compareAndSet(false, true)) {
                if (destroying || isFinishing() || isDestroyed()
                        || tabManager == null || !tabManager.getTabs().contains(tab)) {
                    result.complete(AllowOrDeny.DENY);
                    return;
                }
                tab.downloadBypassUrl = url;
                result.complete(AllowOrDeny.ALLOW);
            }
        };
        timeoutHolder[0] = timeoutTask;
        pendingDownloadProbeTimeouts.add(timeoutTask);
        uiHandler.postDelayed(timeoutTask, 8000L);
        try {
            final WebRequest.Builder req = new WebRequest.Builder(url).method("GET");
            if (referrer != null && !referrer.isEmpty()) {
                req.referrer(referrer);
            }
            final int flags = tab.isPrivate ? GeckoWebExecutor.FETCH_FLAGS_PRIVATE : 0;
            exec.fetch(req.build(), flags).accept(resp -> {
                uiHandler.removeCallbacks(timeoutTask);
                pendingDownloadProbeTimeouts.remove(timeoutTask);
                if (!settled.compareAndSet(false, true)) {
                    if (resp != null) DownloadCore.closeQuietly(resp.body);
                    return;
                }
                if (destroying || isFinishing() || isDestroyed()
                        || tabManager == null || !tabManager.getTabs().contains(tab)) {
                    if (resp != null) DownloadCore.closeQuietly(resp.body);
                    result.complete(AllowOrDeny.DENY);
                    return;
                }
                if (resp == null || resp.body == null
                        || resp.statusCode < 200 || resp.statusCode >= 400) {
                    if (resp != null) DownloadCore.closeQuietly(resp.body);
                    tab.downloadBypassUrl = url;
                    if (resp != null && resp.uri != null && !resp.uri.equals(url)) {
                        tab.downloadBypassRedirectUrl = resp.uri;
                    }
                    result.complete(AllowOrDeny.ALLOW);
                    return;
                }
                final String mime = responseHeader(resp, "content-type");
                final String disp = responseHeader(resp, "content-disposition");
                if (DownloadPolicy.isHtmlPageResponse(mime, disp)) {
                    DownloadCore.closeQuietly(resp.body);
                    tab.downloadBypassUrl = url;
                    if (resp.uri != null && !resp.uri.equals(url)) {
                        tab.downloadBypassRedirectUrl = resp.uri;
                    }
                    result.complete(AllowOrDeny.ALLOW);
                    return;
                }
                if (TextUtils.equals(tab.pendingLoadUrl, url)) {
                    tab.pendingLoadUrl = null;
                }
                tab.isLoading = false;
                tab.loadProgress = 0;
                if (tab == tabManager.getActiveTab()) {
                    screen.setProgressBarVisible(false);
                }
                result.complete(AllowOrDeny.DENY);
                if (!onDownloadResponse(tab, resp)) {
                    DownloadCore.closeQuietly(resp.body);
                    downloadFile(resp.uri != null ? resp.uri : url, mime, disp);
                }
                restoreHomePanelIfActiveTabEmpty(tab);
            }, error -> {
                uiHandler.removeCallbacks(timeoutTask);
                pendingDownloadProbeTimeouts.remove(timeoutTask);
                if (settled.compareAndSet(false, true)) {
                    if (destroying || isFinishing() || isDestroyed()
                            || tabManager == null || !tabManager.getTabs().contains(tab)) {
                        result.complete(AllowOrDeny.DENY);
                        return;
                    }
                    tab.downloadBypassUrl = url;
                    result.complete(AllowOrDeny.ALLOW);
                }
            });
        } catch (RuntimeException e) {
            uiHandler.removeCallbacks(timeoutTask);
            pendingDownloadProbeTimeouts.remove(timeoutTask);
            if (settled.compareAndSet(false, true)) {
                tab.downloadBypassUrl = url;
                result.complete(AllowOrDeny.ALLOW);
            }
        }
    }

    /** The user followed a link to a file, or chose Download in the long-press menu. */
    public void onDownloadLink(String url, String referrer) {
        final Tab active = tabManager != null ? tabManager.getActiveTab() : null;
        final boolean isPrivate = active != null && active.isPrivate;
        try {
            askForNotificationPermissionOnce();
            DownloadEngine.get(this).enqueue(sRuntime,
                    DownloadRequest.forUrl(url, referrer, isPrivate));
        } catch (RuntimeException e) {
            Log.w(TAG, "download engine could not start, using the fallback", e);
            downloadFile(url, null, null);
        }
        restoreHomePanelIfActiveTabEmpty(active);
    }

    @Override public void onDownloadUrl(String url) {
        final Tab t = tabManager.getActiveTab();
        onDownloadLink(url, t == null || t.url == null || t.url.isEmpty() ? null : t.url);
    }

    @Override public void onShowDownloads() {
        startActivity(new Intent(this, DownloadsActivity.class)
                .putExtra(EXTRA_SOURCE_WINDOW_ID, windowId));
    }

    /** Fallback only: Android's DownloadManager can't use cookies, POST bodies or blob: URLs. */
    @Override public void downloadFile(String url, String mime, String contentDisposition) {
        final String webUrl = safeWebUrl(url);
        if (webUrl == null) return;
        try {
            DownloadManager dm = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
            DownloadManager.Request req = new DownloadManager.Request(Uri.parse(webUrl));
            if (mime != null) req.setMimeType(mime);
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            String fileName = DownloadNames.sanitize(
                    URLUtil.guessFileName(webUrl, contentDisposition, mime));
            req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName);
            dm.enqueue(req);
        } catch (Exception e) {
            Log.e(TAG, "download failed: " + e.getClass().getSimpleName());
        }
    }

    // ------------------------------------------------------------------
    // [PDF] "Download PDF" / "Save page as PDF" in the menu
    // ------------------------------------------------------------------

    /** The menu entry for the page on screen, or null when there is nothing to offer. */
    @Override public String pdfMenuLabel() {
        final Tab t = tabManager == null ? null : tabManager.getActiveTab();
        if (isActiveTabPrivacyLocked() || t == null || t.url == null || screen.isHomePanelVisible()) {
            return null;
        }
        final String lower = t.url.toLowerCase(java.util.Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return null;
        if (ErrorPages.isErrorTitle(t.title)) return null;
        return PdfSupport.looksLikePdfUrl(t.url)
                ? "Download PDF"
                : getString(R.string.menu_print_or_save_pdf);
    }

    @Override public void onPdfMenuAction() {
        if (isActiveTabPrivacyLocked() || screen.isHomePanelVisible()) return;
        final Tab t = tabManager.getActiveTab();
        if (t == null || t.url == null || t.url.isEmpty()) return;
        if (PdfSupport.looksLikePdfUrl(t.url)) {
            onDownloadLink(t.url, null);   // the original file, through the normal downloader
        } else {
            PdfSupport.printOrExportPage(this, sRuntime, t.session, t.title, t.url, t.isPrivate);
        }
    }

    // [TRANSLATE] "Translate..." in the menu
    @Override public String translateMenuLabel() {
        if (isActiveTabPrivacyLocked() || screen.isHomePanelVisible()) return null;
        return PageTranslator.get().menuLabel();
    }
    @Override public void onTranslateMenuAction() {
        if (isActiveTabPrivacyLocked() || screen.isHomePanelVisible()) return;
        ensureActiveForPopup();
        PageTranslator.get().onMenuAction();
    }
                
    /**
     * [KILL] A tab's page (content) process died. Either Android reclaimed it while the app sat
     * in the background (the usual case, and exactly what happens to an app that is kept in RAM:
     * the app process lives on but its page processes are the first thing the system takes
     * back), or the page crashed it.
     *
     * The old code CLOSED the tab here. After one such reclaim every tab of the app was closed
     * one by one, the last close opened an empty replacement tab, and the next save wrote that
     * empty list over the saved tabs: opening the app from its icon then showed the home page
     * with all tabs gone, and not even a restart could bring them back.
     *
     * The tab is now KEPT. It gets a fresh session that carries its last saved page state and
     * stays unopened, like a tab restored lazily after a restart; it is opened and its page
     * reloaded when it is shown (onActiveTabChanged) or when the app comes back to the front
     * (onResume). Its saved state is never touched, so the saved tab list stays complete.
     */
    @Override public void onSessionGone(Tab tab, boolean crashed) {
        if (destroying || tab == null) return;
        if (!tabManager.getTabs().contains(tab)) return;
        // A tab that GeckoView is still about to open has no state to bring back.
        if (tab.awaitingOpen) {
            dropGoneTab(tab);
            return;
        }
        // OS/OEM background process kills (onKill on non-foreground tabs) are normal memory
        // reclaims rather than renderer crash loops and must never count toward dropping user tabs.
        if (!crashed && (!isTabForegrounded() || tab != tabManager.getActiveTab())) {
            reviveGoneTab(tab);
            return;
        }
        final long now = SystemClock.elapsedRealtime();
        if (tab.lastDeathAt == 0L || now - tab.lastDeathAt > DEATH_WINDOW_MS) tab.deaths = 0;
        tab.lastDeathAt = now;
        tab.deaths++;
        // A page that keeps crashing/killing the active foreground process must not reload forever.
        if (tab.deaths > MAX_QUICK_DEATHS) {
            dropGoneTab(tab);
            return;
        }
        reviveGoneTab(tab);
    }

    /** [KILL] Gives a tab whose page process died a fresh, unopened session holding its saved state. */
    private void reviveGoneTab(Tab tab) {
        // The page that was fullscreen is gone: bring the toolbar back before its session is replaced.
        if (fullScreenTab == tab) leaveFullScreen();
        ExtensionManager.get().unregisterTabSession(tab.session);
        final GeckoSession.SessionState state = tab.latestState;
        tabManager.replaceSession(tab, state);
        tab.historyStepPending = false;
        tab.isLoading = false;
        tab.loadProgress = 0;
        final String failedOnKill = reloadableFailedUrl(tab);
        tab.reloadOnOpen = failedOnKill != null
                ? failedOnKill
                : (tab.latestState == null && tab.url != null && !tab.url.isEmpty() ? tab.url : null);
        if (tab.reloadOnOpen != null) tab.scrollY = 0;
        DesktopMode.apply(tab.session, tab.desktopMode);   // before the session opens
        attachDelegates(tab);
        tabManager.notifyTabsChanged();    // the tab switcher and the media bookkeeping follow
        // Visible tabs (including unfocused split-screen windows) recover at once; background
        // tabs wait until onResume/tab switch so we don't respawn processes off-screen.
        if (isTabForegrounded() && tab == tabManager.getActiveTab()) tabManager.notifyActiveChanged();
    }

    /** [KILL] The old reaction to a dead page process: close the tab. Only the fallback now. */
    private void dropGoneTab(Tab tab) {
        // [FIX] The old code unconditionally created a new tab here, but
        // onTabsChanged() already auto-creates a replacement when the LAST tab
        // closes — so a content-process crash used to leave one extra empty
        // tab (or even two) behind.
        final String lastUrl = tab == null ? null : displayUrlForTab(tab);
        int idx = tabManager.getTabs().indexOf(tab);
        if (idx >= 0) tabManager.closeTab(idx);
        if (tabManager.count() == 0) {
            // onTabsChanged() has just created the replacement tab; reload the
            // page that was on screen when the content process died.
            Tab t = tabManager.getActiveTab();
            if (t != null && lastUrl != null && !lastUrl.isEmpty()) {
                t.pendingLoadUrl = lastUrl;
                t.session.loadUri(lastUrl);
            }
        }
    }

    @Override public void onPageStarted(Tab tab, String url) {
        PageTranslator.get().onPageStarted(tab);   // [TRANSLATE] what was known about the old page is void
        syncTabFaviconOrigin(tab, url, false);
        if (tab == tabManager.getActiveTab() && !urlBar.hasFocus()
                && !TextUtils.equals(urlBar.getText(), url)) {
            suggestions.setText(url);
        }
        suggestions.hide();
        // [BACK] Only the tab on screen may take the home panel away: a page that starts loading
        // in a background tab used to hide the panel of the (empty) tab being shown.
        if (tab == tabManager.getActiveTab()) {
            screen.showHomePanel(false);
            updateUrlFavicon();
            screen.removeFlashGuard();
            screen.setProgress(0);
        }
    }

    private void onFaviconFromPort(GeckoSession session, String pageUrl, String iconUrl, String fallbackUrl) {
        if (destroying || tabManager == null || session == null) return;
        final Tab tab = tabManager.findTabBySession(session);
        if (tab != null) {
            onFaviconDiscovered(tab, pageUrl, iconUrl, fallbackUrl);
        }
    }

    @Override
    public void onFaviconDiscovered(Tab tab, String pageUrl, String iconUrl, String fallbackUrl) {
        if (destroying || tab == null || tabManager == null) return;
        final String targetUrl = (pageUrl != null && !pageUrl.isEmpty()) ? pageUrl : tab.url;
        final String origin = FaviconStore.originKey(targetUrl);
        if (origin == null) return;
        final String currentOrigin = FaviconStore.originKey(tab.url);
        if (currentOrigin != null && !origin.equals(currentOrigin)) return;

        FaviconStore.get(this).resolveForPage(targetUrl, iconUrl, fallbackUrl, tab.isPrivate, bmp -> {
            if (destroying || bmp == null || bmp.isRecycled() || tabManager == null) return;
            if (!tabManager.getTabs().contains(tab)) return;
            final String nowOrigin = FaviconStore.originKey(tab.url);
            if (nowOrigin != null && !origin.equals(nowOrigin)) return;
            tab.favicon = bmp;
            tab.faviconOrigin = origin;
            final Tab active = tabManager.getActiveTab();
            if (tab == active) updateUrlFavicon();
            if (active != null && active.groupId != null && active.groupId.equals(tab.groupId)) {
                updateTabGroupBar();
            }
            if (tabSwitcher != null && tabSwitcher.isShowing()) tabSwitcher.refresh();
        });
    }

    @Override
    public void onPageFaviconFallback(Tab tab, String pageUrl) {
        if (destroying || tab == null || tab.favicon != null) return;
        onFaviconDiscovered(tab, pageUrl, null, null);
    }

    private void syncTabFaviconOrigin(Tab tab, String url, boolean resolveIfMissing) {
        if (tab == null) return;
        final String origin = FaviconStore.originKey(url);
        if (origin == null) {
            tab.favicon = null;
            tab.faviconOrigin = null;
            return;
        }
        if (!origin.equals(tab.faviconOrigin)) {
            tab.favicon = null;
            tab.faviconOrigin = null;
        }
        if (!tab.isPrivate && tab.favicon == null) {
            final Bitmap mem = FaviconStore.get(this).getCachedMemory(url);
            if (mem != null && !mem.isRecycled()) {
                tab.favicon = mem;
                tab.faviconOrigin = origin;
            } else if (resolveIfMissing) {
                onFaviconDiscovered(tab, url, null, null);
            }
        }
    }

    private void updateUrlFavicon() {
        updateUrlBarDecorations();
    }

    private void updateUrlBarDecorations() {
        if (urlBar == null || tabManager == null || screen == null) return;
        final Tab t = tabManager.getActiveTab();
        final boolean focused = urlBar.hasFocus();
        lastTypedUrlEmpty = urlBar.getText().length() == 0;
        final boolean onHome = screen.isHomePanelVisible();
        final boolean locked = isActiveTabPrivacyLocked();
        final String tabUrl = displayUrlForTab(t);
        final boolean hasUrl = !TextUtils.isEmpty(tabUrl);

        final float density = getResources().getDisplayMetrics().density;
        final float urlWidthDp = estimatedUrlContainerWidthDp();
        final boolean crampedUrlBar = urlWidthDp > 0f && urlWidthDp < 220f;
        boolean touchDelegateDirty = false;

        if (lastCrampedUrlBar == null || lastCrampedUrlBar != crampedUrlBar) {
            lastCrampedUrlBar = crampedUrlBar;
            if (urlInputContainer != null) {
                urlInputContainer.setPaddingRelative(
                        Math.round((crampedUrlBar ? 6f : 8f) * density),
                        urlInputContainer.getPaddingTop(),
                        Math.round((crampedUrlBar ? 2f : 4f) * density),
                        urlInputContainer.getPaddingBottom());
            }
            if (urlSecurityIcon != null && urlSecurityIcon.getLayoutParams() != null) {
                final ViewGroup.LayoutParams slp = urlSecurityIcon.getLayoutParams();
                slp.width = Math.round((crampedUrlBar ? 24f : 28f) * density);
                urlSecurityIcon.setLayoutParams(slp);
                final int secPad = Math.round((crampedUrlBar ? 4f : 6f) * density);
                urlSecurityIcon.setPadding(secPad, secPad, secPad, secPad);
            }
            if (urlActionButton != null && urlActionButton.getLayoutParams() != null) {
                final ViewGroup.LayoutParams alp = urlActionButton.getLayoutParams();
                alp.width = Math.round((crampedUrlBar ? 34f : 40f) * density);
                urlActionButton.setLayoutParams(alp);
                final int actPadH = Math.round((crampedUrlBar ? 8f : 10f) * density);
                final int actPadV = Math.round(10f * density);
                urlActionButton.setPadding(actPadH, actPadV, actPadH, actPadV);
            }
            touchDelegateDirty = true;
        }

        if (urlFavicon != null) {
            final boolean showFavicon = !destroying
                    && !locked
                    && !focused
                    && !onHome
                    && !crampedUrlBar
                    && hasUrl
                    && t.favicon != null
                    && !t.favicon.isRecycled();
            if (showFavicon) {
                urlFavicon.setImageBitmap(t.favicon);
                if (urlFavicon.getVisibility() != View.VISIBLE) {
                    urlFavicon.setVisibility(View.VISIBLE);
                }
            } else {
                if (urlFavicon.getDrawable() != null) {
                    urlFavicon.setImageDrawable(null);
                }
                if (urlFavicon.getVisibility() != View.GONE) {
                    urlFavicon.setVisibility(View.GONE);
                }
            }
        }

        if (urlSecurityIcon != null) {
            final boolean showSiteBadge = !destroying && !locked && !focused && !onHome && hasUrl;
            final int targetVis = showSiteBadge ? View.VISIBLE : View.GONE;
            if (showSiteBadge) {
                final String lower = tabUrl.toLowerCase(Locale.ROOT);
                final int badgeState;
                if (lower.startsWith("https://")) {
                    badgeState = 1;
                } else if (lower.startsWith("http://")) {
                    final boolean localHost = LocalAddress.isOverrideEligible(LocalAddress.hostOf(tabUrl));
                    badgeState = localHost ? 2 : 3;
                } else {
                    badgeState = 4;
                }
                if (lastSecBadgeState != badgeState) {
                    lastSecBadgeState = badgeState;
                    if (badgeState == 1) {
                        urlSecurityIcon.setImageResource(R.drawable.ic_lock);
                        urlSecurityIcon.setColorFilter(0xFF64B5FF, PorterDuff.Mode.SRC_IN);
                        urlSecurityIcon.setContentDescription(getString(R.string.cd_secure_connection));
                    } else if (badgeState == 2 || badgeState == 3) {
                        urlSecurityIcon.setImageResource(R.drawable.ic_info);
                        urlSecurityIcon.setColorFilter(
                                badgeState == 2 ? 0x99FFFFFF : 0xFFF59E0B, PorterDuff.Mode.SRC_IN);
                        urlSecurityIcon.setContentDescription(getString(R.string.cd_insecure_connection));
                    } else {
                        urlSecurityIcon.setImageResource(R.drawable.ic_info);
                        urlSecurityIcon.setColorFilter(0x99FFFFFF, PorterDuff.Mode.SRC_IN);
                        urlSecurityIcon.setContentDescription(getString(R.string.cd_site_info));
                    }
                }
            }
            if (urlSecurityIcon.getVisibility() != targetVis) {
                urlSecurityIcon.setVisibility(targetVis);
            }
            if (lastSecIconVis != targetVis) {
                lastSecIconVis = targetVis;
                touchDelegateDirty = true;
            }
        }

        if (urlActionButton != null) {
            if (locked) {
                if (urlActionButton.getVisibility() != View.GONE) {
                    urlActionButton.setVisibility(View.GONE);
                }
            } else if (focused) {
                if (urlBar.getText().length() > 0) {
                    if (lastUrlActionIconRes != R.drawable.ic_close) {
                        lastUrlActionIconRes = R.drawable.ic_close;
                        urlActionButton.setImageResource(R.drawable.ic_close);
                        urlActionButton.setContentDescription(getString(R.string.cd_clear_address));
                    }
                    if (urlActionButton.getVisibility() != View.VISIBLE) {
                        urlActionButton.setVisibility(View.VISIBLE);
                    }
                } else if (urlActionButton.getVisibility() != View.GONE) {
                    urlActionButton.setVisibility(View.GONE);
                }
            } else if (!onHome && hasUrl) {
                if (lastUrlActionIconRes != R.drawable.ic_retry) {
                    lastUrlActionIconRes = R.drawable.ic_retry;
                    urlActionButton.setImageResource(R.drawable.ic_retry);
                    urlActionButton.setContentDescription(getString(R.string.cd_reload_page));
                }
                if (urlActionButton.getVisibility() != View.VISIBLE) {
                    urlActionButton.setVisibility(View.VISIBLE);
                }
            } else if (urlActionButton.getVisibility() != View.GONE) {
                urlActionButton.setVisibility(View.GONE);
            }
            final int actVis = urlActionButton.getVisibility();
            if (lastActionBtnVis != actVis) {
                lastActionBtnVis = actVis;
                touchDelegateDirty = true;
            }
        }

        if (touchDelegateDirty) {
            refreshUrlContainerTouchDelegates();
        }
    }

    private static final int[] QUICK_TILE_COLORS = {
            0xFF5E5CE6, 0xFF0A84FF, 0xFF30B0C7, 0xFF32A852,
            0xFFD99A00, 0xFFE8590C, 0xFFD6336C, 0xFF7048E8
    };

    private void refreshHomeBookmarks() {
        if (bookmarks == null || destroying || isFinishing() || isDestroyed()) return;
        bookmarks.loadAll(items -> {
            if (destroying || isFinishing() || isDestroyed()) return;
            homeBookmarksCache = items == null
                    ? new ArrayList<>()
                    : new ArrayList<>(items.subList(0, Math.min(8, items.size())));
            renderHomeBookmarks();
        });
    }

    private void renderHomeBookmarks() {
        if (homeBookmarksSection == null || homeBookmarksGrid == null) return;
        if (privateUiShown || homeBookmarksCache.isEmpty()) {
            homeBookmarksSection.setVisibility(View.GONE);
            return;
        }
        homeBookmarksSection.setVisibility(View.VISIBLE);
        homeBookmarksGrid.removeAllViews();

        final float density = getResources().getDisplayMetrics().density;
        final int margin = Math.round(4f * density);
        final int tilePadH = Math.round(6f * density);
        final int tilePadV = Math.round(10f * density);
        final int badgeSize = Math.round(36f * density);
        final int badgeRadius = Math.round(10f * density);

        for (final BookmarkEntity item : homeBookmarksCache) {
            if (item == null || TextUtils.isEmpty(item.url)) continue;

            final LinearLayout tile = new LinearLayout(this);
            tile.setOrientation(LinearLayout.VERTICAL);
            tile.setGravity(Gravity.CENTER_HORIZONTAL);
            tile.setBackgroundResource(R.drawable.bg_glass_quick_tile);
            tile.setPadding(tilePadH, tilePadV, tilePadH, tilePadV);
            tile.setClickable(true);
            tile.setFocusable(true);

            final FrameLayout iconBox = new FrameLayout(this);
            String host = "";
            try {
                final String parsed = Uri.parse(item.url).getHost();
                if (parsed != null) host = parsed.startsWith("www.") ? parsed.substring(4) : parsed;
            } catch (RuntimeException ignored) { }

            final String displayLabel = !TextUtils.isEmpty(item.title)
                    ? item.title.trim()
                    : (!host.isEmpty() ? host : SuggestionRanker.shortUrl(item.url));
            final String key = host.isEmpty() ? displayLabel : host;
            final char firstChar = key.isEmpty() ? '?' : key.charAt(0);
            final int bgColor = QUICK_TILE_COLORS[(Math.abs(key.hashCode())) % QUICK_TILE_COLORS.length];

            final GradientDrawable badgeBg = new GradientDrawable();
            badgeBg.setCornerRadius(badgeRadius);
            badgeBg.setColor((bgColor & 0x00FFFFFF) | 0x38000000);
            badgeBg.setStroke(Math.max(1, Math.round(density)), (bgColor & 0x00FFFFFF) | 0x66000000);

            final TextView letterView = new TextView(this);
            letterView.setGravity(Gravity.CENTER);
            letterView.setText(Character.isLetterOrDigit(firstChar)
                    ? String.valueOf(firstChar).toUpperCase(Locale.ROOT) : "\u2022");
            letterView.setTextColor(0xF5FFFFFF);
            letterView.setTextSize(15);
            letterView.setTypeface(letterView.getTypeface(), android.graphics.Typeface.BOLD);
            letterView.setBackground(badgeBg);
            iconBox.addView(letterView, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            final ImageView faviconView = new ImageView(this);
            faviconView.setScaleType(ImageView.ScaleType.CENTER_CROP);
            FaviconStore.applyRoundedOutline(faviconView, 10f);
            iconBox.addView(faviconView, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            FaviconStore.get(this).bindInto(faviconView, item.url, 0, true);

            tile.addView(iconBox, new LinearLayout.LayoutParams(badgeSize, badgeSize));

            final TextView titleView = new TextView(this);
            titleView.setText(displayLabel);
            titleView.setTypeface(BrowserDialogs.interTypeface(this));
            titleView.setTextColor(0xD9FFFFFF);
            titleView.setTextSize(11);
            titleView.setGravity(Gravity.CENTER);
            titleView.setSingleLine(true);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            final LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tlp.topMargin = Math.round(7f * density);
            tile.addView(titleView, tlp);

            tile.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                clearBarFocusIfFocused();
                navigateToUrl(item.url);
            });

            final GridLayout.LayoutParams glp = new GridLayout.LayoutParams(
                    GridLayout.spec(GridLayout.UNDEFINED),
                    GridLayout.spec(GridLayout.UNDEFINED, 1f));
            glp.width = 0;
            glp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            glp.setMargins(margin, margin, margin, margin);
            homeBookmarksGrid.addView(tile, glp);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (prompts != null && prompts.handleRequestPermissionsResult(
                requestCode, permissions, grantResults)) {
            return;
        }
        if (requestCode == REQ_POST_NOTIFICATIONS) {
            syncIncognitoNotification(this);
            return;
        }
        if (requestCode == REQ_LOCAL_NETWORK) {
            final String url = pendingLocalNetworkUrl;
            pendingLocalNetworkUrl = null;
            Tab t = tabManager == null ? null : tabManager.getActiveTab();
            if (grantResults.length == 0) {                  // request interrupted: treat as cancelled
                if (t != null && url != null && url.equals(t.pendingLoadUrl)) {
                    t.pendingLoadUrl = null;
                }
                screen.showHomePanel(isActiveTabEmpty());
                updateToolbarState();
                return;
            }
            if (grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                if (t != null && url != null) {
                    t.pendingLoadUrl = url;
                    t.failedUrl = null;
                    t.hasLoadError = false;
                    screen.showHomePanel(false);
                    t.session.loadUri(url);
                }
            } else {
                if (t != null && url != null && url.equals(t.pendingLoadUrl)) {
                    t.pendingLoadUrl = null;
                }
                screen.showHomePanel(isActiveTabEmpty());
                updateToolbarState();
                showLocalNetworkDenied(url);
            }
            return;
        }
        if (requestCode != REQ_ANDROID_PERMS || pendingPermissionCallback == null) return;
        boolean granted = grantResults.length > 0;
        for (int r : grantResults) {
            if (r != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                granted = false;
                break;
            }
        }
        if (granted) pendingPermissionCallback.grant();
        else pendingPermissionCallback.reject();
        pendingPermissionCallback = null;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (IncognitoLockController.handleActivityResult(requestCode, resultCode)) {
            if (!IncognitoLockController.isLocked(this)) {
                onIncognitoUnlocked();
            } else {
                pendingSwitcherAfterUnlock = false;
            }
            return;
        }
        if (AppUpdateManager.handleActivityResult(this, requestCode)) {
            return;
        }
        if (bookmarkSync != null && bookmarkSync.handleActivityResult(requestCode, resultCode, data)) {
            return;
        }
        if (prompts != null && prompts.handleActivityResult(requestCode, resultCode, data)) {
            return;
        }
    }

    // ------------------------------------------------------------------
    // Lifecycle — immediate saves at every moment the process could be lost
    // ------------------------------------------------------------------
    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            persistAllTabsNow();
        }
        final BrowserSettings.RamPersistenceMode ramMode =
                BrowserSettings.getRamPersistenceMode(this);
        final boolean lowMem = isSystemLowMemoryNow(this);
        final boolean lowRam = isLowRamTier(this);
        final boolean sysTight = isSystemMemoryTight(this);
        final boolean tight = lowRam || sysTight;
        final boolean switcherOpen = tabSwitcher != null && tabSwitcher.isShowing();

        if (lowMem || (isCriticalCompleteTrimLevel(level)
                && ramMode == BrowserSettings.RamPersistenceMode.BATTERY_SAVER)) {
            clearAllThumbnails();
            clearInactiveFavicons();
            FaviconStore.get(this).trimMemory();
            hibernateIdleBackgroundTabs(0);
            releaseBackgroundPriorityNow();
            hibernateOtherBackgroundWindows(0, true);
        } else if (isCriticalCompleteTrimLevel(level)) {
            clearAllThumbnails();
            clearInactiveFavicons();
            FaviconStore.get(this).trimMemory();
            if (ramMode == BrowserSettings.RamPersistenceMode.AGGRESSIVE) {
                final int keepWarm = (lowRam || sysTight) ? 2 : 4;
                hibernateIdleBackgroundTabs(keepWarm);
                hibernateOtherBackgroundWindows(lowRam ? 0 : 1, true);
                refreshWindowTabPriorities();
            } else {
                final int keepWarm = sysTight ? 1 : 2;
                hibernateIdleBackgroundTabs(keepWarm);
                hibernateOtherBackgroundWindows(0, true);
                if (!isTabForegrounded() && sysTight && lowRam) {
                    releaseBackgroundPriorityNow();
                } else {
                    refreshWindowTabPriorities();
                }
            }
        } else if (isModerateOrCriticalRunningTrimLevel(level)) {
            clearAllThumbnails();
            clearInactiveFavicons();
            FaviconStore.get(this).trimMemory();
            if (ramMode == BrowserSettings.RamPersistenceMode.BATTERY_SAVER) {
                hibernateIdleBackgroundTabs(0);
                releaseBackgroundPriorityNow();
                if (isTabForegrounded()) {
                    hibernateOtherBackgroundWindows(0, true);
                }
            } else if (ramMode == BrowserSettings.RamPersistenceMode.AGGRESSIVE) {
                final int keepWarm = sysTight ? (lowRam ? 3 : 4) : (lowRam ? 4 : 8);
                hibernateIdleBackgroundTabs(keepWarm);
                if (isTabForegrounded()) {
                    hibernateOtherBackgroundWindows(lowRam ? 1 : 2, true);
                }
                refreshWindowTabPriorities();
            } else {
                final int keepWarm = switcherOpen
                        ? Math.max(softKeepWarmBudget(tight), 4)
                        : (sysTight ? 2 : (lowRam ? 2 : 4));
                hibernateIdleBackgroundTabs(keepWarm);
                if (isTabForegrounded()) {
                    hibernateOtherBackgroundWindows(0, true);
                }
                refreshWindowTabPriorities();
            }
        } else if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            if (!switcherOpen) {
                clearAllThumbnails();
            }
            FaviconStore.get(this).trimMemory();
            if (ramMode == BrowserSettings.RamPersistenceMode.BATTERY_SAVER) {
                hibernateIdleBackgroundTabs(0);
                if (isTabForegrounded()) {
                    hibernateOtherBackgroundWindows(0, true);
                }
                if (!isTabForegrounded()) {
                    releaseBackgroundPriorityNow();
                }
            } else if (ramMode == BrowserSettings.RamPersistenceMode.AGGRESSIVE) {
                if (sysTight) {
                    hibernateIdleBackgroundTabs(softKeepWarmBudget(true));
                    if (isTabForegrounded()) {
                        hibernateOtherBackgroundWindows(2, false);
                    }
                }
                refreshWindowTabPriorities();
            } else {
                final int keepWarm = switcherOpen
                        ? Math.max(softKeepWarmBudget(tight), 6)
                        : softKeepWarmBudget(tight);
                hibernateIdleBackgroundTabs(keepWarm);
                if (isTabForegrounded()) {
                    hibernateOtherBackgroundWindows(sysTight ? 0 : 1, sysTight);
                }
                refreshWindowTabPriorities();
            }
        } else if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            if (!switcherOpen) {
                clearInactiveThumbnails();
            }
            final boolean shouldTrim = ramMode == BrowserSettings.RamPersistenceMode.BATTERY_SAVER
                    || (ramMode == BrowserSettings.RamPersistenceMode.BALANCED
                        && !switcherOpen && sysTight);
            if (shouldTrim) {
                hibernateIdleBackgroundTabs(softKeepWarmBudget(tight));
            } else if (!isTabForegrounded() && ramMode != BrowserSettings.RamPersistenceMode.BATTERY_SAVER) {
                refreshWindowTabPriorities();
            }
        } else if (isRunningLowTrimLevel(level)) {
            if (!switcherOpen) {
                clearInactiveThumbnails();
            }
            if (ramMode == BrowserSettings.RamPersistenceMode.BATTERY_SAVER) {
                hibernateIdleBackgroundTabs(0);
                if (isTabForegrounded()) {
                    hibernateOtherBackgroundWindows(0, false);
                }
            } else if (ramMode == BrowserSettings.RamPersistenceMode.BALANCED && !switcherOpen && sysTight) {
                hibernateIdleBackgroundTabs(softKeepWarmBudget(true));
                if (isTabForegrounded()) {
                    hibernateOtherBackgroundWindows(1, false);
                }
            }
        }
    }

    @SuppressWarnings("deprecation")
    private static boolean isCriticalCompleteTrimLevel(int level) {
        return level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE;
    }

    @SuppressWarnings("deprecation")
    private static boolean isModerateOrCriticalRunningTrimLevel(int level) {
        return level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE
                || level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL;
    }

    @SuppressWarnings("deprecation")
    private static boolean isRunningLowTrimLevel(int level) {
        return level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
                && level < ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN;
    }

    @Override public void onLowMemory() {
        super.onLowMemory();
        persistAllTabsNow();
        clearAllThumbnails();
        clearInactiveFavicons();
        FaviconStore.get(this).trimMemory();
        hibernateIdleBackgroundTabs(0);
        releaseBackgroundPriorityNow();
        hibernateOtherBackgroundWindows(0, true);
    }

    private void clearInactiveThumbnails() {
        if (tabManager == null) return;
        final Tab active = tabManager.getActiveTab();
        for (Tab t : tabManager.getTabs()) {
            if (t != active) t.thumbnail = null;
        }
    }

    private void clearInactiveFavicons() {
        if (tabManager == null) return;
        final Tab active = tabManager.getActiveTab();
        boolean cleared = false;
        for (Tab t : tabManager.getTabs()) {
            if (t != active && t.favicon != null) {
                t.favicon = null;
                cleared = true;
            }
        }
        if (cleared) {
            lastTabGroupBarSignature = null;
        }
    }

    private void clearAllThumbnails() {
        if (tabManager == null) return;
        for (Tab t : tabManager.getTabs()) {
            t.thumbnail = null;
        }
    }

    private boolean hibernateIdleBackgroundTabs(int keepWarmCount) {
        if (destroying || tabManager == null) return false;
        final Tab active = tabManager.getActiveTab();
        final List<Tab> candidates = new ArrayList<>();
        for (Tab t : tabManager.getTabs()) {
            if (t == null || t == active || t == fullScreenTab || t.awaitingOpen) continue;
            if (!t.session.isOpen()) continue;
            if (MediaPlaybackController.get().wantsHighPriority(t.session)) continue;
            candidates.add(t);
        }
        final int warm = Math.max(0, keepWarmCount);
        if (candidates.size() <= warm) return false;
        candidates.sort((a, b) -> Long.compare(a.lastUsedAt, b.lastUsedAt));
        final int hibernateCount = candidates.size() - warm;
        boolean changed = false;
        for (int i = 0; i < hibernateCount; i++) {
            final Tab t = candidates.get(i);
            ExtensionManager.get().unregisterTabSession(t.session);
            final GeckoSession.SessionState state = t.latestState;
            tabManager.replaceSession(t, state);
            t.historyStepPending = false;
            t.isLoading = false;
            t.loadProgress = 0;
            final String failedUrl = reloadableFailedUrl(t);
            t.reloadOnOpen = failedUrl != null
                    ? failedUrl
                    : (t.latestState == null && t.url != null && !t.url.isEmpty() ? t.url : null);
            if (t.reloadOnOpen != null) t.scrollY = 0;
            DesktopMode.apply(t.session, t.desktopMode);
            attachDelegates(t);
            changed = true;
        }
        if (changed) {
            lastActiveTab = active;
            refreshWindowTabPriorities();
            tabManager.notifyTabsChanged();
        }
        return changed;
    }

    /**
     * [WINDOW] The translation banner and the extension buttons exist once for the whole app, so
     * they are set up for ONE window at a time: the one that was last in front. With a single
     * window this never does anything (it already owns them since onCreate). With several, a
     * window that comes back to the front takes them over, so its translate banner and extension
     * buttons work, and the previous window's are taken down.
     */
    private boolean claimSharedServices() {
        if (destroying || tabManager == null) return false;
        if (translatorOwner != this) {
            PageTranslator.get().bind(this, (FrameLayout) findViewById(R.id.content_container), tabManager);
            translatorOwner = this;
            final Tab current = tabManager.getActiveTab();
            if (current != null) PageTranslator.get().onActiveTabChanged(current);   // show the banner of this window's page
        }
        boolean claimedExtension = false;
        if (extensionOwner != this) {
            ExtensionManager.get().dismissExtensionMenu();
            ExtensionManager.get().setHost(this);
            ExtensionManager.get().attachToolbar(extensionActions);
            extensionOwner = this;
            claimedExtension = true;
            final Tab current = tabManager.getActiveTab();
            if (current != null && !current.awaitingOpen && current.session.isOpen()) {
                ExtensionManager.get().syncActiveSession(current.session);
            }
        }
        return claimedExtension;
    }

    /**
     * [WINDOW] Ensures this window owns ExtensionManager + PageTranslator before showing any
     * window-scoped menu, extension popup, or dialog, including during split-screen/freeform
     * multi-resume focus switches where onResume() does not re-run.
     */
    void ensureActiveForPopup() {
        if (destroying || isFinishing() || isDestroyed() || tabManager == null) return;
        ExtensionManager.get().setCurrentActivity(this);
        final boolean claimedExtension = claimSharedServices();
        final Tab t = tabManager.getActiveTab();
        if (!claimedExtension && t != null && !t.awaitingOpen && t.session.isOpen()) {
            ExtensionManager.get().setActiveSession(t.session);
        }
    }

    private void syncVisibleWindowState(boolean forceRedraw) {
        if (destroying || isFinishing() || isDestroyed() || tabManager == null) return;
        applyToolbarChrome();
        Tab t = tabManager.getActiveTab();
        if (t != null && !t.awaitingOpen && !t.session.isOpen()) {
            tabManager.notifyActiveChanged();
            t = tabManager.getActiveTab();
        }
        if (t != null && !t.awaitingOpen && t.session.isOpen()) {
            if (geckoView != null && geckoView.getSession() != t.session) {
                geckoView.setSession(t.session);
            }
            final boolean privLocked = t.isPrivate && IncognitoLockController.isLocked(this);
            setSessionActiveIfChanged(t, !privLocked || shouldKeepSessionActiveInBackground(t));
            refreshWindowTabPriorities();
        }
        updateIncognitoLockUi();
        if (forceRedraw && screen != null) {
            screen.refreshAfterWindowChange();
        }
    }

    @Override protected void onStart() {
        super.onStart();
        started = true;
        syncVisibleWindowState(true);
    }

    @Override
    public void onMultiWindowModeChanged(boolean isInMultiWindowMode, Configuration newConfig) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig);
        if (destroying || isFinishing() || isDestroyed()) return;
        if (started) {
            syncVisibleWindowState(true);
            if (geckoView != null) {
                geckoView.post(() -> {
                    if (started && !destroying && !isFinishing() && !isDestroyed()) {
                        syncVisibleWindowState(true);
                    }
                });
            }
        }
    }

    @Override
    public void onTopResumedActivityChanged(boolean isTopResumedActivity) {
        super.onTopResumedActivityChanged(isTopResumedActivity);
        if (destroying || isFinishing() || isDestroyed()) return;
        if (isTopResumedActivity) {
            ensureActiveForPopup();
            syncVisibleWindowState(true);
        } else if (started && isInMultiWindowMode()) {
            syncVisibleWindowState(false);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        cancelBackgroundPriorityHold();
        releaseOtherBackgroundPriorityHolds();
        applyToolbarChrome();
        refreshHomeBookmarks();
        if (searchBar != null) {
            final String hint = BrowserSettings.homeSearchHint(this);
            if (searchBarHint != null) {
                searchBarHint.setText(hint);
            } else {
                searchBar.setHint(hint);
            }
            searchBar.setContentDescription(hint);
            syncSearchBarAlignment();
        }
        ExtensionManager.get().setCurrentActivity(this);   // for extension prompts/popups
        final boolean claimedExtension = claimSharedServices();   // [WINDOW]
        Tab t = tabManager == null ? null : tabManager.getActiveTab();
        // [KILL] The page process of the tab on screen was reclaimed while the app was in the
        // background (see onSessionGone): it was kept as an unopened tab, so open it again now
        // and put it on screen, restoring its page. Nothing happens for a tab that is open.
        if (t != null && !t.awaitingOpen && !t.session.isOpen()) {
            tabManager.notifyActiveChanged();
        }
        if (t != null) {
            final boolean privLocked = t.isPrivate && IncognitoLockController.isLocked(this);
            setSessionActiveIfChanged(t, !privLocked || shouldKeepSessionActiveInBackground(t));
            if (!claimedExtension && !t.awaitingOpen && t.session.isOpen()) {
                ExtensionManager.get().setActiveSession(t.session);
            }
        }
        refreshWindowTabPriorities();
        updateIncognitoLockUi();
        updateTabGroupBar();
        updateTabButtonAppearance();
        if (tabSwitcher != null && tabSwitcher.isShowing()) {
            tabSwitcher.refresh();
        }
        if (isActiveTabPrivacyLocked()
                && !autoPromptedForCurrentLock
                && !IncognitoLockController.isAuthInProgress()) {
            autoPromptedForCurrentLock = true;
            new Handler(Looper.getMainLooper()).post(() -> {
                if (!destroying && !isFinishing() && resumed && isActiveTabPrivacyLocked()) {
                    IncognitoLockController.requestUnlock(this, this::onIncognitoUnlocked, null);
                }
            });
        }
        if (fullScreenTab != null && fullScreenTab == t && screen != null) {
            screen.setFullScreenMode(true);
        }
        if (prompts != null) prompts.onResume();
        AppUpdateManager.onActivityResumed(this);
        // [LAN] Back from Settings after being sent there to allow local network access.
        if (retryAfterSettingsUrl != null) {
            final String url = retryAfterSettingsUrl;
            retryAfterSettingsUrl = null;
            Tab active = tabManager == null ? null : tabManager.getActiveTab();
            if (active != null && LocalNetworkAccess.isGranted(this)) {
                active.pendingLoadUrl = url;
                active.failedUrl = null;
                active.hasLoadError = false;
                screen.showHomePanel(false);
                active.session.loadUri(url);
            }
        }
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && !destroying && !isFinishing() && !isDestroyed()) {
            ensureActiveForPopup();
            if (fullScreenTab != null && tabManager != null
                    && fullScreenTab == tabManager.getActiveTab() && screen != null) {
                screen.setFullScreenMode(true);
            }
        }
    }

    @Override protected void onPause() {
        cancelSyntheticLongPress();
        AppUpdateManager.onActivityPaused(this);
        if (prompts != null) prompts.onPause();
        resumed = false;
        final boolean stayVisibleInMultiWindow = !isFinishing() && isInMultiWindowMode();
        if (destroying || isFinishing()) {
            cancelBackgroundPriorityHold();
            persistAllTabsNow();
            Tab t = tabManager == null ? null : tabManager.getActiveTab();
            if (t != null) {
                if (t.session.isOpen()) setSessionActiveIfChanged(t, false);
            }
            refreshWindowTabPriorities();
            MediaPlaybackController.get().onAppBackgrounded();
        } else if (stayVisibleInMultiWindow) {
            // Keep visible split-screen windows active and avoid synchronous tab serialization
            // on every focus tap between windows; full deactivation/flush runs in onStop().
            persistAllTabs();
        } else {
            // Keep the active GeckoSession active and at PRIORITY_HIGH across transient pauses
            // (e.g. Recents gesture, system sheets); rendering pauses in onStop() while priority
            // remains retained until OS memory trim/pressure or another window takes focus.
            persistAllTabsNow();
            armBackgroundPriorityHold();
            MediaPlaybackController.get().onAppBackgrounded();   // [MEDIA] make sure the service is up
        }
        super.onPause();
    }

    @Override protected void onStop() {
        started = false;
        resumed = false;
        if (IncognitoLockController.isLocked(this)) {
            autoPromptedForCurrentLock = false;
        }
        ExtensionManager.get().clearCurrentActivity(this);
        final MainActivity fallback = getTopActiveWindow();
        if (fallback != null && (fallback.hasWindowFocus() || fallback.resumed)) {
            fallback.ensureActiveForPopup();
        }
        persistAllTabsNow();
        if (tabSwitcher == null || !tabSwitcher.isShowing()) {
            clearInactiveThumbnails();
        }
        Tab t = tabManager == null ? null : tabManager.getActiveTab();
        if (!destroying && !isFinishing()) {
            final BrowserSettings.RamPersistenceMode ramMode =
                    BrowserSettings.getRamPersistenceMode(this);
            final boolean tight = isSystemMemoryTight(this);
            final boolean lowMem = isSystemLowMemoryNow(this);
            final boolean switcherOpen = tabSwitcher != null && tabSwitcher.isShowing();
            final boolean shouldHibernate = ramMode == BrowserSettings.RamPersistenceMode.BATTERY_SAVER
                    || lowMem;
            if (shouldHibernate) {
                final int budget = softKeepWarmBudget(isLowRamTier(this) || tight);
                final int keepWarm = (switcherOpen && !lowMem
                        && ramMode != BrowserSettings.RamPersistenceMode.BATTERY_SAVER)
                        ? Math.max(2, budget)
                        : budget;
                hibernateIdleBackgroundTabs(keepWarm);
            }
            if (t != null && t.session.isOpen()) {
                setSessionActiveIfChanged(t, shouldKeepSessionActiveInBackground(t));
            }
            final boolean dropHold = ramMode == BrowserSettings.RamPersistenceMode.BATTERY_SAVER
                    || lowMem;
            if (dropHold) {
                cancelBackgroundPriorityHold();
                refreshWindowTabPriorities();
            } else {
                armBackgroundPriorityHold();
            }
        } else {
            cancelBackgroundPriorityHold();
            if (t != null && t.session.isOpen()) {
                setSessionActiveIfChanged(t, false);
            }
            refreshWindowTabPriorities();
        }
        MediaPlaybackController.get().onAppBackgrounded();
        super.onStop();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        // [F13] Real data in the Bundle: string lists only (see TabPersistence
        // for why SessionState must not be parceled through a Bundle). This is
        // what brings the session back after the process is killed in the
        // background; the old code stored everything in static fields, which
        // die with the process, and relied on a broken disk restore.
        //
        // [TTLE] But the Bundle is NOT free storage: Android hands it to the
        // system process through a Binder transaction when the activity stops
        // ("activityStopped"), and one that is too large throws
        // TransactionTooLargeException from PendingTransactionActions — the
        // crash report showed tabs_states_v2 alone at 606908 bytes. So the
        // states are put in ONLY while they fit the budget below; an
        // oversized session set skips them (and the Bundle restore) and is
        // saved to disk right here, which restores the same tabs through
        // TabPersistence (states, urls, titles, desktop flags, active index —
        // the identical data, written at every pause/stop/trim and on page
        // events besides this one).
        ArrayList<String> states = new ArrayList<>();
        ArrayList<String> urls = new ArrayList<>();
        ArrayList<String> titles = new ArrayList<>();
        ArrayList<String> tabGroupIds = new ArrayList<>();
        ArrayList<String> groupIds = new ArrayList<>();
        ArrayList<String> groupTitles = new ArrayList<>();
        final java.util.Set<String> referencedGroupIds = new java.util.HashSet<>();
        long parcelBytes = 64;   // headers and array counts
        // [INCOGNITO] Incognito tabs are never put in the Bundle (it is kept by the system and can
        // be written out when the process is killed). Only normal tabs are listed, and the active
        // index is the position among them; with an incognito tab on screen it is the normal tab
        // before it.
        final List<Tab> allTabs = new ArrayList<>();
        int savedActive = 0;
        {
            final List<Tab> everyTab = tabManager.getTabs();
            final int activeAt = tabManager.getActiveIndex();
            for (int i = 0; i < everyTab.size(); i++) {
                final Tab candidate = everyTab.get(i);
                if (candidate.isPrivate) {
                    if (i == activeAt) savedActive = Math.max(0, allTabs.size() - 1);
                    continue;
                }
                if (i == activeAt) savedActive = allTabs.size();
                allTabs.add(candidate);
            }
        }
        final boolean[] desktopFlags = new boolean[allTabs.size()];
        for (int i = 0; i < allTabs.size(); i++) desktopFlags[i] = allTabs.get(i).desktopMode;
        boolean overBudget = false;
        for (Tab t : allTabs) {
            String s = null;
            if (t.latestState != null) {
                try { s = t.latestState.toString(); } catch (Exception ignored) {}
            }
            final TabGroup g = tabManager.getGroupForTab(t);
            final String gid = (g != null && !g.isPrivate) ? g.id : "";
            // Estimated parcel cost of one entry of each list: a String in a
            // Parcel costs at worst 2 bytes per char (UTF-16) plus its length
            // header, and each ArrayList entry adds its own small header.
            parcelBytes += entryBytes(s) + entryBytes(t.url) + entryBytes(t.title) + entryBytes(gid);
            states.add(s == null ? "" : s);
            urls.add(t.url == null ? "" : t.url);
            titles.add(t.title == null ? "" : t.title);
            tabGroupIds.add(gid);
            if (!gid.isEmpty()) referencedGroupIds.add(gid);
            if (parcelBytes > MAX_SAVED_STATE_BUNDLE_BYTES) { overBudget = true; break; }
        }
        final List<TabGroup> normalGroups = new ArrayList<>();
        if (!overBudget) {
            for (TabGroup g : tabManager.getGroups(false)) {
                if (g != null && referencedGroupIds.contains(g.id)) {
                    normalGroups.add(g);
                    parcelBytes += entryBytes(g.id) + entryBytes(g.title) + 16;
                    if (parcelBytes > MAX_SAVED_STATE_BUNDLE_BYTES) {
                        overBudget = true;
                        break;
                    }
                    groupIds.add(g.id);
                    groupTitles.add(g.title);
                }
            }
        }
        if (overBudget) {
            // Same tabs, same format, same restore path — just written to disk
            // now instead of riding a Binder transaction that would crash.
            // (viewHierarchyState stays in the Bundle; only our big lists go.)
            persistAllTabsNow();
            return;
        }
        final int[] groupColors = new int[normalGroups.size()];
        final boolean[] groupCollapsed = new boolean[normalGroups.size()];
        for (int i = 0; i < normalGroups.size(); i++) {
            groupColors[i] = normalGroups.get(i).colorIndex;
            groupCollapsed[i] = normalGroups.get(i).collapsed;
        }
        out.putStringArrayList(KEY_TAB_STATES, states);
        out.putStringArrayList(KEY_TAB_URLS, urls);
        out.putStringArrayList(KEY_TAB_TITLES, titles);
        out.putInt(KEY_ACTIVE_TAB, savedActive);
        out.putBooleanArray(KEY_TAB_DESKTOP, desktopFlags);
        out.putStringArrayList(KEY_TAB_GROUP_IDS, tabGroupIds);
        out.putStringArrayList(KEY_GROUPS_ID, groupIds);
        out.putStringArrayList(KEY_GROUPS_TITLE, groupTitles);
        out.putIntArray(KEY_GROUPS_COLOR, groupColors);
        out.putBooleanArray(KEY_GROUPS_COLLAPSED, groupCollapsed);
    }

    /** [TTLE] Worst-case bytes one of our Bundle strings costs inside the parcel. */
    private static long entryBytes(String s) {
        if (s == null) return 8;
        return 16 + 2 * (long) s.length();
    }

    @Override protected void onDestroy() {
        destroying = true;
        cancelBackgroundPriorityHold();
        // [WINDOW] This window is gone from now on. Whether it was the last one decides what may
        // be shut down below (media playback and the translator exist once for all windows).
        WINDOWS.remove(this);
        final boolean lastWindow = WINDOWS.isEmpty();
        // [PERF] A queued coalesced save must not fire after the tabs below are
        // closed (it would otherwise be able to overwrite the saved tabs).
        // [WINDOW] The queued save is the main window's; another window must not drop it.
        if (ownsSavedTabs()) TabPersistence.cancelPendingSave();
        if (popups != null) popups.dismissAll();                
        if (tabSwitcher != null) tabSwitcher.dismiss();   // [TABS]    
        if (historyDialog != null) historyDialog.dismiss();   // [HISTORY]
        if (bookmarksDialog != null) bookmarksDialog.dismiss();   // [BOOKMARKS]
        if (bookmarkSync != null) bookmarkSync.destroy();
        if (prompts != null) prompts.dismissAll();   // [UPLOAD] cancels a file pick that is still waiting
        cancelSyntheticLongPress();
        if (dragDrop != null) dragDrop.destroy();
        // [FIX] A dialog that is still up when the window goes away leaks its window ("Activity
        // has leaked window" in the log). The permission and site dialogs are tracked for exactly
        // this moment but were never closed, and the two local-network ones were not even kept.
        if (dialogs != null) dialogs.dismissAll();
        if (siteSettingsDialogs != null) siteSettingsDialogs.dismissAll();
        AppUpdateManager.dismissDialogs(this);
        closeDialog(localNetworkPrompt);
        closeDialog(localNetworkDenied);
        closeDialog(siteInfoDialog);
        closeDialog(externalAppDialog);
        uiHandler.removeCallbacks(mainGroupUndoTimeout);
        for (Runnable r : new ArrayList<>(pendingDownloadProbeTimeouts)) {
            uiHandler.removeCallbacks(r);
        }
        pendingDownloadProbeTimeouts.clear();
        downloadProbeExecutor = null;
        if (urlBarPanel != null && pendingToolbarTouchDelegateRunnable != null) {
            urlBarPanel.removeCallbacks(pendingToolbarTouchDelegateRunnable);
            pendingToolbarTouchDelegateRunnable = null;
        }
        if (urlInputContainer != null && pendingUrlTouchDelegateRunnable != null) {
            urlInputContainer.removeCallbacks(pendingUrlTouchDelegateRunnable);
            pendingUrlTouchDelegateRunnable = null;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && backInvokedCallback != null) {
            try {
                getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(
                        (android.window.OnBackInvokedCallback) backInvokedCallback);
            } catch (Exception ignored) {
            }
            backInvokedCallback = null;
        }
        closeDialog(activeGroupDialog);
        activeGroupDialog = null;
        // [TRANSLATE] [WINDOW] Taken down only if it is set up for THIS window; another window
        // that is still open keeps (or, once in front, takes over) its own.
        if (translatorOwner == this) {
            PageTranslator.get().unbind();
            translatorOwner = null;
        }
        if (suggestions != null) suggestions.dispose();
        // [MEDIA] The tabs are about to be closed: stop the playback service and focus with them.
        // [WINDOW] Only with the last window: another window may still be playing something.
        if (lastWindow) MediaPlaybackController.get().shutdown();
        // Fix for the exit crash (C3): GeckoView.setSession() is @NonNull and
        // throws on null — the view is being torn down, nothing to detach.
        if (geckoView != null) geckoView.releaseSession();
        if (tabManager != null) {
            tabManager.setListener(null);   // fix for the destroy-revive loop (C4)
            tabManager.closeAll();
        }
        syncIncognitoNotification(this);
        if (!hasPrivateTabAcrossWindows()) {
            DownloadEngine.get(this).clearPrivateFinishedEntries();
            HttpsOnlyController.clearPrivateSessionExceptions();
            SitePermissionsStore.clearPrivateSessionOverrides();
        }
        if (!lastWindow) {
            // The listener may have been this window's: hand it to a window that is still open,
            // and forget the media of the tabs that were just closed.
            WINDOWS.get(WINDOWS.size() - 1).registerMediaListener();
            MediaPlaybackController.get().prune();
        }
        if (history != null) history.close();
        // [WINDOW] The extension buttons and the page opened by extensions' tabs.create follow
        // the window in front; this one stops being the target.
        if (extensionOwner == this) {
            ExtensionManager.get().setHost(null);
            extensionOwner = null;
        }
        ExtensionManager.get().onActivityDestroyed(this);
        if (!lastWindow) {
            final MainActivity remaining = getTopActiveWindow();
            if (remaining != null) {
                remaining.ensureActiveForPopup();
            }
        }
        super.onDestroy();
    }

    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (destroying || isFinishing() || isDestroyed()) return;
        lastToolbarPanelWidthPx = -1;
        lastUrlContainerWidthPx = -1;
        lastExtensionSyncWidthPx = -1;
        lastExtensionExpectedWidthPx = -1;
        lastCompactToolbar = null;
        lastCrampedUrlBar = null;
        lastCompactGroupBar = null;
        lastTabGroupBarSignature = null;
        applyResponsiveToolbarLayout();
        updateToolbarState();
        updateTabGroupBar();
        if (fullScreenTab != null && tabManager != null
                && fullScreenTab == tabManager.getActiveTab() && screen != null) {
            screen.reapplyFullScreenInsets();
        }
        if (started) {
            syncVisibleWindowState(true);
        } else if (screen != null) {
            screen.refreshAfterWindowChange();
        }
    }

    // ------------------------------------------------------------------
    // Site Info, URL swipe tab switching, TouchDelegates & Incognito UX
    // ------------------------------------------------------------------

    private void showSiteInfoDialog() {
        if (destroying || isFinishing() || tabManager == null) return;
        if (isActiveTabPrivacyLocked()) return;
        final Tab t = tabManager.getActiveTab();
        if (t == null || TextUtils.isEmpty(t.url)) return;
        closeDialog(siteInfoDialog);

        final String url = t.url;
        final String lower = url.toLowerCase(Locale.ROOT);
        final String rawHost = LocalAddress.hostOf(url);
        final String displayHost = (rawHost == null || rawHost.isEmpty()) ? url : rawHost;
        final boolean isHttp = lower.startsWith("http://");
        final boolean isHttps = lower.startsWith("https://");
        final boolean isExtension = lower.startsWith("moz-extension://") || lower.startsWith("extension://");
        final boolean isLocal = LocalAddress.isOverrideEligible(rawHost);

        final LinearLayout content = BrowserDialogs.glassContent(this);
        final TextView titleView = BrowserDialogs.glassTitle(this, displayHost);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        content.addView(titleView);

        final TextView urlView = new TextView(this);
        urlView.setText(url);
        urlView.setTextColor(0x99FFFFFF);
        urlView.setTextSize(12f);
        urlView.setMaxLines(2);
        urlView.setEllipsize(TextUtils.TruncateAt.END);
        final LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ulp.topMargin = BrowserDialogs.dp(this, 4);
        content.addView(urlView, ulp);

        final int statusTextRes;
        final int statusColor;
        final int statusIconRes;
        if (isHttps) {
            statusTextRes = R.string.site_info_secure;
            statusColor = 0xFF64B5FF;
            statusIconRes = R.drawable.ic_lock;
        } else if (isHttp && isLocal) {
            statusTextRes = R.string.site_info_local;
            statusColor = 0xD9FFFFFF;
            statusIconRes = R.drawable.ic_info;
        } else if (isHttp) {
            statusTextRes = R.string.site_info_insecure;
            statusColor = 0xFFF59E0B;
            statusIconRes = R.drawable.ic_info;
        } else if (isExtension) {
            statusTextRes = R.string.site_info_extension;
            statusColor = 0xD9FFFFFF;
            statusIconRes = R.drawable.ic_info;
        } else {
            statusTextRes = R.string.site_info_internal;
            statusColor = 0xD9FFFFFF;
            statusIconRes = R.drawable.ic_info;
        }

        final LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusRow.setBackgroundResource(R.drawable.bg_chip);
        final int pad = BrowserDialogs.dp(this, 12);
        statusRow.setPadding(pad, BrowserDialogs.dp(this, 10), pad, BrowserDialogs.dp(this, 10));
        final LinearLayout.LayoutParams srlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        srlp.topMargin = BrowserDialogs.dp(this, 12);
        content.addView(statusRow, srlp);

        final ImageView statusIcon = new ImageView(this);
        statusIcon.setImageResource(statusIconRes);
        statusIcon.setColorFilter(statusColor, PorterDuff.Mode.SRC_IN);
        final LinearLayout.LayoutParams silp = new LinearLayout.LayoutParams(
                BrowserDialogs.dp(this, 18), BrowserDialogs.dp(this, 18));
        silp.setMarginEnd(BrowserDialogs.dp(this, 10));
        statusRow.addView(statusIcon, silp);

        final TextView statusLabel = new TextView(this);
        statusLabel.setText(getString(statusTextRes));
        statusLabel.setTextColor(statusColor);
        statusLabel.setTextSize(13.5f);
        statusLabel.setTypeface(null, Typeface.BOLD);
        statusRow.addView(statusLabel);

        final TextView etpLabel = BrowserDialogs.glassMessage(
                this,
                getString(R.string.site_info_etp_label,
                        BrowserSettings.getTrackingLevel(this).displayName));
        final LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        elp.topMargin = BrowserDialogs.dp(this, 10);
        content.addView(etpLabel, elp);

        if ((isHttp || isHttps) && !isLocal) {
            final boolean httpsOnlyOn = BrowserSettings.isHttpsOnlyMode(this);
            final boolean bypassed = httpsOnlyOn && HttpsOnlyController.isHostAllowedForSession(url, t.isPrivate);
            final int httpsTextRes = bypassed ? R.string.site_info_https_only_bypassed
                    : (httpsOnlyOn ? R.string.site_info_https_only_on : R.string.site_info_https_only_off);
            final TextView httpsLabel = BrowserDialogs.glassMessage(this, getString(httpsTextRes));
            final LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            hlp.topMargin = BrowserDialogs.dp(this, 4);
            content.addView(httpsLabel, hlp);

            if (isHttp) {
                final TextView upgradeBtn = BrowserDialogs.glassButton(
                        this,
                        getString(bypassed ? R.string.site_info_reenable_https : R.string.site_info_try_https),
                        BrowserDialogs.BTN_PRIMARY);
                final LinearLayout.LayoutParams ublp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, BrowserDialogs.dp(this, 48));
                ublp.topMargin = BrowserDialogs.dp(this, 12);
                upgradeBtn.setOnClickListener(v -> {
                    closeDialog(siteInfoDialog);
                    HttpsOnlyController.disallowHostForSession(url, t.isPrivate);
                    final String httpsTarget = HttpsOnlyController.toHttps(url);
                    if (httpsTarget != null) {
                        navigateToUrl(httpsTarget);
                    }
                });
                content.addView(upgradeBtn, ublp);
            }
        }

        if ((isHttp || isHttps) && rawHost != null && !rawHost.isEmpty()) {
            final TextView manageSiteBtn = BrowserDialogs.glassButton(
                    this, getString(R.string.site_info_manage_permissions), BrowserDialogs.BTN_NEUTRAL);
            final LinearLayout.LayoutParams mslp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, BrowserDialogs.dp(this, 48));
            mslp.topMargin = BrowserDialogs.dp(this, 10);
            manageSiteBtn.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                closeDialog(siteInfoDialog);
                if (siteSettingsDialogs != null) {
                    siteSettingsDialogs.showSiteSettings(rawHost, t.isPrivate, newPref -> {
                        if (newPref == SitePermissionsStore.DesktopPref.DEFAULT) return;
                        final boolean desired = newPref == SitePermissionsStore.DesktopPref.DESKTOP;
                        if (t.desktopMode == desired) return;
                        setDesktopMode(t, desired);
                        persistAllTabs();
                        final String reloadUrl = reloadableFailedUrl(t) != null
                                ? reloadableFailedUrl(t)
                                : (!TextUtils.isEmpty(t.pendingLoadUrl) ? t.pendingLoadUrl : t.url);
                        if (reloadUrl == null || reloadUrl.isEmpty()) return;
                        final String cleaned = desired ? null : DesktopMode.mobileReloadTarget(reloadUrl);
                        final String finalTarget = cleaned != null ? cleaned : reloadUrl;
                        t.pendingLoadUrl = finalTarget;
                        t.failedUrl = null;
                        t.hasLoadError = false;
                        DesktopMode.reloadWithNewAgent(t.session, finalTarget);
                    }, null);
                }
            });
            content.addView(manageSiteBtn, mslp);

            final TextView clearSiteBtn = BrowserDialogs.glassButton(
                    this, getString(R.string.site_info_clear_data), BrowserDialogs.BTN_DANGER);
            final LinearLayout.LayoutParams cslp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, BrowserDialogs.dp(this, 48));
            cslp.topMargin = BrowserDialogs.dp(this, 10);
            clearSiteBtn.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                if (sRuntime != null) {
                    final long flags = StorageController.ClearFlags.COOKIES
                            | StorageController.ClearFlags.DOM_STORAGES
                            | StorageController.ClearFlags.SITE_DATA;
                    sRuntime.getStorageController().clearDataFromHost(rawHost, flags);
                }
                Toast.makeText(this,
                        getString(R.string.site_info_data_cleared, rawHost),
                        Toast.LENGTH_SHORT).show();
                closeDialog(siteInfoDialog);
            });
            content.addView(clearSiteBtn, cslp);
        }

        final TextView settingsBtn = BrowserDialogs.glassButton(
                this, getString(R.string.site_info_privacy_settings), BrowserDialogs.BTN_NEUTRAL);
        final TextView closeBtn = BrowserDialogs.glassButton(
                this, getString(R.string.action_close), BrowserDialogs.BTN_PRIMARY);
        content.addView(BrowserDialogs.glassButtonRow(this, settingsBtn, closeBtn));

        final Dialog d = BrowserDialogs.createGlassDialog(this, content, true, 0.88f);
        settingsBtn.setOnClickListener(v -> {
            d.dismiss();
            onShowSettings();
        });
        closeBtn.setOnClickListener(v -> d.dismiss());
        d.setOnDismissListener(x -> {
            if (siteInfoDialog == d) siteInfoDialog = null;
        });
        siteInfoDialog = d;
        d.show();
    }

    private void setupUrlBarTabSwipeGesture() {
        final View container = findViewById(R.id.url_input_container);
        if (!(container instanceof SwipeableUrlContainer) || urlBar == null) return;
        ((SwipeableUrlContainer) container).setSwipeDelegate(new SwipeableUrlContainer.SwipeDelegate() {
            @Override
            public boolean canSwipeTabs() {
                return !urlBar.hasFocus()
                        && !destroying
                        && tabManager != null
                        && tabManager.count() > 1
                        && (tabSwitcher == null || !tabSwitcher.isShowing())
                        && !isActiveTabPrivacyLocked();
            }

            @Override
            public void onSwipeSwitchTab(int delta) {
                if (destroying || tabManager == null) return;
                final int count = tabManager.count();
                final int active = tabManager.getActiveIndex();
                if (count <= 1 || active < 0) return;
                final int next = (active + delta + count) % count;
                final Tab targetTab = tabManager.getTabs().get(next);
                if (targetTab.isPrivate && IncognitoLockController.isLocked(MainActivity.this)) {
                    tabManager.switchTo(next);
                    IncognitoLockController.requestUnlock(
                            MainActivity.this,
                            MainActivity.this::onIncognitoUnlocked,
                            null);
                } else {
                    tabManager.switchTo(next);
                }
            }
        }, urlBar);
    }

    private float availableToolbarWidthDp() {
        final float density = getResources().getDisplayMetrics().density;
        if (density <= 0f) return 400f;
        final int horizInset = screen != null ? screen.getHorizontalInsetPx() : 0;
        final int wPx = (urlBarPanel != null && urlBarPanel.getWidth() > 0)
                ? urlBarPanel.getWidth()
                : Math.max(DialogFit.windowWidth(this), getResources().getDisplayMetrics().widthPixels);
        return Math.max(0f, (wPx - horizInset) / density);
    }

    private boolean isCompactToolbarWidth() {
        return availableToolbarWidthDp() < 400f;
    }

    private float estimatedUrlContainerWidthDp() {
        final float density = getResources().getDisplayMetrics().density;
        if (urlInputContainer != null && urlInputContainer.getWidth() > 0 && density > 0f) {
            return urlInputContainer.getWidth() / density;
        }
        final float panelDp = availableToolbarWidthDp();
        final boolean compact = panelDp < 400f;
        final float outerPad = compact ? 12f : 20f;
        final float sideW = (compact ? 42f : 48f) + (compact ? 4f : 6f);
        final boolean extVis = extensionActions != null && extensionActions.getVisibility() == View.VISIBLE;
        final float extW = extVis ? ((compact ? 38f : 40f) + (compact ? 4f : 6f)) : 0f;
        final boolean fwdVis = forwardButton != null && forwardButton.getVisibility() == View.VISIBLE;
        final float fwdW = fwdVis ? ((compact ? 40f : 48f) + (compact ? 4f : 6f)) : 0f;
        return Math.max(0f, panelDp - outerPad - sideW - sideW - extW - fwdW);
    }

    private void applyResponsiveToolbarLayout() {
        final float panelDp = availableToolbarWidthDp();
        final boolean compact = panelDp < 400f;
        final float density = getResources().getDisplayMetrics().density;

        if (screen != null) {
            screen.setCompactToolbarInsets(compact);
        }

        final int gapPx = Math.round((compact ? 4f : 6f) * density);
        final int sideBtnW = Math.round((compact ? 42f : 48f) * density);
        final int fwdBtnW = Math.round((compact ? 40f : 48f) * density);
        final int extBtnW = Math.round((compact ? 38f : 40f) * density);
        final int extBtnH = Math.round((compact ? 42f : 40f) * density);

        final boolean modeChanged = lastCompactToolbar == null || lastCompactToolbar != compact;
        lastCompactToolbar = compact;

        if (modeChanged) {
            if (tabButton != null && tabButton.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                final LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) tabButton.getLayoutParams();
                lp.width = sideBtnW;
                lp.setMarginEnd(gapPx);
                tabButton.setLayoutParams(lp);
            }
            if (forwardButton != null && forwardButton.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                final LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) forwardButton.getLayoutParams();
                lp.width = fwdBtnW;
                lp.setMarginEnd(gapPx);
                final int pad = Math.round((compact ? 10f : 12f) * density);
                forwardButton.setPadding(pad, pad, pad, pad);
                forwardButton.setLayoutParams(lp);
            }
            if (menuButton != null && menuButton.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                final LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) menuButton.getLayoutParams();
                lp.width = sideBtnW;
                lp.setMarginStart(gapPx);
                final int pad = Math.round((compact ? 10f : 12f) * density);
                menuButton.setPadding(pad, pad, pad, pad);
                menuButton.setLayoutParams(lp);
            }
            if (extensionActions != null && extensionActions.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                final LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) extensionActions.getLayoutParams();
                lp.setMarginStart(gapPx);
                extensionActions.setLayoutParams(lp);
            }
            if (urlBar != null) {
                urlBar.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, compact ? 13.5f : 14f);
            }
        }

        boolean extChildChanged = false;
        final boolean extTouchVis = extensionActions != null
                && extensionActions.getVisibility() == View.VISIBLE
                && extensionActions.getChildCount() > 0;
        final boolean extVisChanged = extTouchVis != lastExtensionTouchVis;
        lastExtensionTouchVis = extTouchVis;
        if (extTouchVis) {
            final View extChild = extensionActions.getChildAt(0);
            if (extChild != null && extChild.getLayoutParams() != null) {
                final ViewGroup.LayoutParams clp = extChild.getLayoutParams();
                if (clp.width != extBtnW || clp.height != extBtnH) {
                    clp.width = extBtnW;
                    clp.height = extBtnH;
                    extChild.setLayoutParams(clp);
                    extChildChanged = true;
                }
            }
        }

        if (modeChanged || extChildChanged || extVisChanged) {
            refreshToolbarTouchDelegates();
        }
    }

    private void syncForwardButtonState(boolean fwd) {
        if (forwardButton == null) return;
        final float panelDp = availableToolbarWidthDp();
        final boolean compact = panelDp < 400f;
        final boolean wide = panelDp >= 440f;

        boolean showForward;
        if (wide) {
            showForward = true;
        } else if (!fwd) {
            showForward = false;
        } else {
            final float outerPad = compact ? 12f : 20f;
            final float gapDp = compact ? 4f : 6f;
            final float sideDp = (compact ? 42f : 48f) + gapDp;
            final boolean extVis = extensionActions != null && extensionActions.getVisibility() == View.VISIBLE;
            final float extDp = extVis ? ((compact ? 38f : 40f) + gapDp) : 0f;
            final float fwdCostDp = (compact ? 40f : 48f) + gapDp;
            final float projectedUrlDp = panelDp - outerPad - sideDp - sideDp - extDp - fwdCostDp;
            showForward = projectedUrlDp >= 156f;
        }

        final int targetVis = showForward ? View.VISIBLE : View.GONE;
        if (forwardButton.getVisibility() != targetVis) {
            forwardButton.setVisibility(targetVis);
            refreshToolbarTouchDelegates();
        }
        forwardButton.setAlpha(fwd ? 1f : 0.35f);
        forwardButton.setEnabled(fwd);
    }

    private void refreshToolbarTouchDelegates() {
        if (urlBarPanel == null) return;
        if (pendingToolbarTouchDelegateRunnable != null) {
            urlBarPanel.removeCallbacks(pendingToolbarTouchDelegateRunnable);
        }
        pendingToolbarTouchDelegateRunnable = () -> {
            if (destroying || urlBarPanel.getWidth() <= 0 || urlBarPanel.getHeight() <= 0) return;
            final int minSize = Math.round(48f * getResources().getDisplayMetrics().density);
            final List<TouchDelegate> list = new ArrayList<>();
            addExpandedTouchDelegate(list, urlBarPanel, tabButton, minSize);
            addExpandedTouchDelegate(list, urlBarPanel, forwardButton, minSize);
            if (extensionActions != null && extensionActions.getVisibility() == View.VISIBLE
                    && extensionActions.getChildCount() > 0) {
                final View extChild = extensionActions.getChildAt(0);
                if (extChild != null && extChild.getVisibility() == View.VISIBLE) {
                    final Rect hit = new Rect();
                    extChild.getDrawingRect(hit);
                    if (urlBarPanel instanceof ViewGroup) {
                        ((ViewGroup) urlBarPanel).offsetDescendantRectToMyCoords(extChild, hit);
                        expandTouchRect(list, urlBarPanel, extChild, hit, minSize);
                    }
                }
            }
            addExpandedTouchDelegate(list, urlBarPanel, menuButton, minSize);
            urlBarPanel.setTouchDelegate(list.isEmpty() ? null
                    : new TouchDelegateComposite(urlBarPanel, list));
        };
        urlBarPanel.post(pendingToolbarTouchDelegateRunnable);
    }

    private static void expandTouchRect(
            List<TouchDelegate> out, View parent, View target, Rect hit, int minSizePx) {
        if (hit.isEmpty()) return;
        final int padW = Math.max(0, (minSizePx - hit.width() + 1) / 2);
        final int padH = Math.max(0, (minSizePx - hit.height() + 1) / 2);
        hit.left = Math.max(0, hit.left - padW);
        hit.top = Math.max(0, hit.top - padH);
        hit.right = Math.min(parent.getWidth(), hit.right + padW);
        hit.bottom = Math.min(parent.getHeight(), hit.bottom + padH);
        out.add(new TouchDelegate(hit, target));
    }

    private void refreshUrlContainerTouchDelegates() {
        final View container = urlInputContainer != null ? urlInputContainer : findViewById(R.id.url_input_container);
        if (container == null) return;
        if (pendingUrlTouchDelegateRunnable != null) {
            container.removeCallbacks(pendingUrlTouchDelegateRunnable);
        }
        pendingUrlTouchDelegateRunnable = () -> {
            if (destroying || container.getWidth() <= 0 || container.getHeight() <= 0) return;
            final int minSize = Math.round(48f * getResources().getDisplayMetrics().density);
            final List<TouchDelegate> list = new ArrayList<>();
            addExpandedTouchDelegate(list, container, urlSecurityIcon, minSize);
            addExpandedTouchDelegate(list, container, urlActionButton, minSize);
            container.setTouchDelegate(list.isEmpty() ? null
                    : new TouchDelegateComposite(container, list));
        };
        container.post(pendingUrlTouchDelegateRunnable);
    }

    private static void addExpandedTouchDelegate(
            List<TouchDelegate> out, View parent, View child, int minSizePx) {
        if (child == null || child.getVisibility() != View.VISIBLE) return;
        final Rect hit = new Rect();
        child.getHitRect(hit);
        if (hit.isEmpty()) return;
        final int padW = Math.max(0, (minSizePx - hit.width() + 1) / 2);
        final int padH = Math.max(0, (minSizePx - hit.height() + 1) / 2);
        hit.left = Math.max(0, hit.left - padW);
        hit.top = Math.max(0, hit.top - padH);
        hit.right = Math.min(parent.getWidth(), hit.right + padW);
        hit.bottom = Math.min(parent.getHeight(), hit.bottom + padH);
        out.add(new TouchDelegate(hit, child));
    }

    private static final class TouchDelegateComposite extends TouchDelegate {
        private final List<TouchDelegate> delegates;
        private TouchDelegate active;

        TouchDelegateComposite(View parent, List<TouchDelegate> delegates) {
            super(new Rect(), parent);
            this.delegates = delegates;
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            final int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                active = null;
                for (TouchDelegate d : delegates) {
                    final MotionEvent copy = MotionEvent.obtain(event);
                    final boolean handled = d.onTouchEvent(copy);
                    copy.recycle();
                    if (handled) {
                        active = d;
                        return true;
                    }
                }
                return false;
            }
            if (active != null) {
                final MotionEvent copy = MotionEvent.obtain(event);
                final boolean handled = active.onTouchEvent(copy);
                copy.recycle();
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    active = null;
                }
                return handled;
            }
            return false;
        }
    }

    private boolean windowHasPrivateTab() {
        if (tabManager == null) return false;
        for (Tab t : tabManager.getTabs()) {
            if (t.isPrivate) return true;
        }
        return false;
    }

    private static boolean hasPrivateTabAcrossWindows() {
        for (MainActivity w : WINDOWS) {
            if (w != null && !w.destroying && w.windowHasPrivateTab()) return true;
        }
        return false;
    }

    private static boolean hasLockedPrivateTabs(Context ctx) {
        if (!IncognitoLockController.isLocked(ctx)) return false;
        return hasPrivateTabAcrossWindows();
    }

    private boolean isActiveTabPrivacyLocked() {
        if (tabManager == null) return false;
        final Tab t = tabManager.getActiveTab();
        return t != null && t.isPrivate && IncognitoLockController.isLocked(this);
    }

    private void updateIncognitoLockUi() {
        if (incognitoLockOverlay == null || geckoView == null || tabManager == null) return;
        final boolean locked = isActiveTabPrivacyLocked();
        final Tab active = tabManager.getActiveTab();
        if (locked) {
            if (incognitoLockOverlay.getVisibility() != View.VISIBLE) {
                incognitoLockOverlay.setVisibility(View.VISIBLE);
            }
            if (geckoView.getVisibility() != View.INVISIBLE) {
                geckoView.setVisibility(View.INVISIBLE);
            }
            if (findInPage != null && findInPage.isVisible()) findInPage.close();
            if (popups != null) popups.dismissAll();
            if (suggestions != null && suggestions.isVisible()) suggestions.hide();
            if (urlBar != null && urlBar.hasFocus()) urlBar.clearFocus();
            if (searchBar != null && searchBar.hasFocus()) searchBar.clearFocus();
            if (screen != null) screen.hideKeyboard();
            if (active != null && active.session.isOpen()) {
                setSessionActiveIfChanged(active, false);
            }
        } else {
            autoPromptedForCurrentLock = false;
            if (incognitoLockOverlay.getVisibility() != View.GONE) {
                incognitoLockOverlay.setVisibility(View.GONE);
            }
            if (geckoView.getVisibility() != View.VISIBLE) {
                geckoView.setVisibility(View.VISIBLE);
            }
            if (active != null && !active.awaitingOpen && active.session.isOpen()) {
                setSessionActiveIfChanged(active, isTabForegrounded()
                        || shouldKeepSessionActiveInBackground(active));
            }
        }
        updateToolbarState();
        updateTabGroupBar();
    }

    // ------------------------------------------------------------------
    // Active Tab Group Bar
    // ------------------------------------------------------------------

    private void setupTabGroupBarControls() {
        if (tabGroupBarAdd != null) {
            tabGroupBarAdd.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                final Tab active = tabManager == null ? null : tabManager.getActiveTab();
                final TabGroup group = (tabManager == null || active == null)
                        ? null : tabManager.getGroupForTab(active);
                if (group != null) {
                    openNewTabInGroupInternal(group.id);
                }
            });
        }
        if (tabGroupUndoBtn != null) {
            tabGroupUndoBtn.setOnClickListener(v -> {
                final TabManager.ClosedGroupUndo undo = pendingMainGroupUndo;
                hideMainGroupUndoBanner();
                if (undo != null) {
                    restoreClosedGroupInternal(undo);
                }
            });
        }
    }

    private void openNewTabInGroupInternal(String groupId) {
        if (destroying || tabManager == null) return;
        final TabGroup group = tabManager.getGroup(groupId);
        if (group == null) {
            newTab();
            return;
        }
        if (group.isPrivate && hasLockedPrivateTabs(this)) {
            IncognitoLockController.requestUnlock(this, () -> {
                onIncognitoUnlocked();
                openNewTabInGroupInternal(groupId);
            }, null);
            return;
        }
        if (group.isPrivate) {
            askForIncognitoNotificationPermissionOnce();
        }
        final Tab t = addNewTab(null, group.isPrivate);
        tabManager.addTabToGroup(t, group.id);
        suggestions.setText("");
        screen.showHomePanel(true);
        updateToolbarState();
        updateTabCount();
        suggestions.hide();
        persistAllTabs();
    }

    private void updateTabGroupBar() {
        if (screen == null || tabManager == null || tabGroupBar == null) return;
        final boolean enabled = BrowserSettings.isTabGroupsEnabled(this);
        final Tab active = tabManager.getActiveTab();
        final TabGroup group = (enabled && !isActiveTabPrivacyLocked())
                ? tabManager.getGroupForTab(active) : null;
        if (group == null) {
            lastTabGroupBarSignature = null;
            screen.setTabGroupBarVisible(false);
            if (tabGroupBarTabs != null) tabGroupBarTabs.removeAllViews();
            return;
        }
        final List<Tab> members = tabManager.getGroupTabs(group.id);
        if (members.isEmpty()) {
            lastTabGroupBarSignature = null;
            screen.setTabGroupBarVisible(false);
            if (tabGroupBarTabs != null) tabGroupBarTabs.removeAllViews();
            return;
        }

        screen.setTabGroupBarVisible(true);
        final float density = getResources().getDisplayMetrics().density;
        final boolean compactGroupBar = isCompactToolbarWidth();
        final String defaultGroupTitle = getString(R.string.tab_group_default_name);
        final String groupTitle = group.displayTitle(defaultGroupTitle);
        final StringBuilder sig = new StringBuilder(160);
        sig.append(group.id).append('|')
                .append(groupTitle).append('|')
                .append(group.accentColor()).append('|')
                .append(compactGroupBar).append('|')
                .append(System.identityHashCode(active));
        for (Tab m : members) {
            final int favId = (m.favicon != null && !m.favicon.isRecycled() && !m.isPrivate)
                    ? System.identityHashCode(m.favicon) : 0;
            sig.append(';').append(System.identityHashCode(m))
                    .append(':').append(m.isPrivate ? '1' : '0')
                    .append(':').append(favId)
                    .append(':').append(m.title == null ? "" : m.title)
                    .append(':').append(m.url == null ? "" : m.url);
        }
        final String signature = sig.toString();
        if (signature.equals(lastTabGroupBarSignature)) {
            return;
        }
        lastTabGroupBarSignature = signature;

        if (lastCompactGroupBar == null || lastCompactGroupBar != compactGroupBar) {
            lastCompactGroupBar = compactGroupBar;
            if (tabGroupBarBadge != null) {
                final int bPadH = Math.round((compactGroupBar ? 8f : 10f) * density);
                tabGroupBarBadge.setPadding(bPadH, tabGroupBarBadge.getPaddingTop(),
                        bPadH, tabGroupBarBadge.getPaddingBottom());
            }
            if (tabGroupBarTitle != null) {
                tabGroupBarTitle.setMaxWidth(Math.round((compactGroupBar ? 84f : 112f) * density));
                tabGroupBarTitle.setTextSize(compactGroupBar ? 11.5f : 12f);
            }
            if (tabGroupBarScroll != null && tabGroupBarScroll.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                final LinearLayout.LayoutParams slp = (LinearLayout.LayoutParams) tabGroupBarScroll.getLayoutParams();
                slp.setMarginStart(Math.round((compactGroupBar ? 4f : 6f) * density));
                tabGroupBarScroll.setLayoutParams(slp);
            }
            if (tabGroupBarAdd != null && tabGroupBarAdd.getLayoutParams() != null) {
                final ViewGroup.LayoutParams alp = tabGroupBarAdd.getLayoutParams();
                alp.width = Math.round((compactGroupBar ? 42f : 48f) * density);
                tabGroupBarAdd.setLayoutParams(alp);
                if (tabGroupBar != null) {
                    tabGroupBar.post(() -> {
                        if (destroying || tabGroupBar.getWidth() <= 0 || tabGroupBarAdd == null) return;
                        final int minSize = Math.round(48f * getResources().getDisplayMetrics().density);
                        final List<TouchDelegate> list = new ArrayList<>();
                        addExpandedTouchDelegate(list, tabGroupBar, tabGroupBarAdd, minSize);
                        tabGroupBar.setTouchDelegate(list.isEmpty() ? null
                                : new TouchDelegateComposite(tabGroupBar, list));
                    });
                }
            }
        }

        if (tabGroupBarBadge != null) {
            final GradientDrawable badgeBg = new GradientDrawable();
            badgeBg.setCornerRadius(999f * density);
            badgeBg.setColor(group.fillColor(0x36));
            badgeBg.setStroke(Math.max(1, Math.round(density)), group.fillColor(0x99));
            tabGroupBarBadge.setBackground(badgeBg);
            tabGroupBarBadge.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                showTabGroupBarMenu(group);
            });
        }
        if (tabGroupBarDot != null) {
            final GradientDrawable dotBg = new GradientDrawable();
            dotBg.setShape(GradientDrawable.OVAL);
            dotBg.setColor(group.accentColor());
            tabGroupBarDot.setBackground(dotBg);
        }
        if (tabGroupBarTitle != null) {
            tabGroupBarTitle.setText(group.displayTitle(getString(R.string.tab_group_default_name)));
        }

        if (tabGroupBarTabs == null) return;
        tabGroupBarTabs.removeAllViews();

        final int chipTouchH = Math.round(48f * density);
        final int chipVisualH = Math.round(32f * density);
        final int chipPadH = Math.round((compactGroupBar ? 8f : 10f) * density);
        final int chipMarginEnd = Math.round((compactGroupBar ? 4f : 6f) * density);
        final int maxChipLabelW = Math.round((compactGroupBar ? 90f : 118f) * density);
        final int activePadEnd = Math.round((compactGroupBar ? 32f : 36f) * density);
        final int iconSize = Math.round(14f * density);
        final int iconGap = Math.round(6f * density);
        View activeChipView = null;

        for (final Tab member : members) {
            final boolean isActive = member == active;
            final FrameLayout touchSlot = new FrameLayout(this);
            touchSlot.setClickable(true);
            touchSlot.setFocusable(true);
            final LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, chipTouchH);
            slp.setMarginEnd(chipMarginEnd);
            touchSlot.setLayoutParams(slp);

            final LinearLayout pill = new LinearLayout(this);
            pill.setOrientation(LinearLayout.HORIZONTAL);
            pill.setGravity(Gravity.CENTER_VERTICAL);
            pill.setPadding(chipPadH, 0, isActive ? activePadEnd : chipPadH, 0);
            final GradientDrawable pillBg = new GradientDrawable();
            pillBg.setCornerRadius(999f * density);
            if (isActive) {
                pillBg.setColor(group.fillColor(0x44));
                pillBg.setStroke(Math.max(1, Math.round(density)), group.fillColor(0xCC));
            } else {
                pillBg.setColor(0x18FFFFFF);
                pillBg.setStroke(Math.max(1, Math.round(density)), 0x26FFFFFF);
            }
            pill.setBackground(pillBg);

            final ImageView fav = new ImageView(this);
            fav.setScaleType(ImageView.ScaleType.CENTER_CROP);
            FaviconStore.applyRoundedOutline(fav, 3f);
            final LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(iconSize, iconSize);
            flp.setMarginEnd(iconGap);
            if (member.favicon != null && !member.favicon.isRecycled() && !member.isPrivate) {
                fav.setImageBitmap(member.favicon);
                fav.setVisibility(View.VISIBLE);
            } else if (member.isPrivate) {
                fav.setImageResource(R.drawable.ic_incognito);
                fav.setColorFilter(INCOGNITO_ACCENT, PorterDuff.Mode.SRC_IN);
                fav.setVisibility(View.VISIBLE);
            } else {
                fav.setVisibility(View.GONE);
            }
            pill.addView(fav, flp);

            final String host = LocalAddress.hostOf(member.url);
            final String labelText = !TextUtils.isEmpty(member.title) ? member.title.trim()
                    : (!TextUtils.isEmpty(host) ? host
                    : (member.isPrivate ? getString(R.string.home_incognito_badge) : getString(R.string.tab_switcher_new_tab)));

            final TextView tv = new TextView(this);
            tv.setText(labelText);
            tv.setTextColor(isActive ? 0xFFF5F5F7 : 0xB8FFFFFF);
            tv.setTextSize(12f);
            tv.setTypeface(BrowserDialogs.interTypeface(this),
                    isActive ? Typeface.BOLD : Typeface.NORMAL);
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            tv.setMaxWidth(maxChipLabelW);
            pill.addView(tv);

            touchSlot.addView(pill, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, chipVisualH, Gravity.CENTER_VERTICAL));

            if (isActive) {
                final ImageButton closeChipBtn = new ImageButton(this);
                closeChipBtn.setImageResource(R.drawable.ic_close);
                closeChipBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                closeChipBtn.setColorFilter(0xD9FFFFFF, PorterDuff.Mode.SRC_IN);
                closeChipBtn.setBackgroundResource(android.R.color.transparent);
                closeChipBtn.setPadding(
                        Math.round(20f * density),
                        Math.round(18f * density),
                        Math.round(16f * density),
                        Math.round(18f * density));
                closeChipBtn.setContentDescription(getString(R.string.cd_close_tab));
                closeChipBtn.setOnClickListener(v -> {
                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                    closeTabFromGroupBar(member);
                });
                touchSlot.addView(closeChipBtn, new FrameLayout.LayoutParams(
                        chipTouchH, chipTouchH, Gravity.END | Gravity.CENTER_VERTICAL));
            }

            touchSlot.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                final int idx = tabManager.getTabs().indexOf(member);
                if (idx >= 0) tabManager.switchTo(idx);
            });
            touchSlot.setOnLongClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                showGroupTabQuickActions(member);
                return true;
            });

            if (isActive) activeChipView = touchSlot;
            tabGroupBarTabs.addView(touchSlot);
        }

        if (activeChipView != null && tabGroupBarScroll != null) {
            final View targetChip = activeChipView;
            tabGroupBarScroll.post(() -> {
                if (destroying || tabGroupBarScroll == null || !targetChip.isAttachedToWindow()) return;
                final int scrollX = Math.max(0,
                        targetChip.getLeft() - (tabGroupBarScroll.getWidth() - targetChip.getWidth()) / 2);
                tabGroupBarScroll.smoothScrollTo(scrollX, 0);
            });
        }
    }

    private void closeTabFromGroupBar(Tab member) {
        if (destroying || tabManager == null || member == null) return;
        final int count = tabManager.count();
        if (count <= 1) {
            showExitConfirmation();
            return;
        }
        final int idx = tabManager.getTabs().indexOf(member);
        if (idx >= 0) {
            tabManager.closeTab(idx);
            persistAllTabs();
        }
    }

    private void bookmarkTabGroupInternal(TabGroup group) {
        if (destroying || bookmarks == null || tabManager == null || group == null) return;
        final List<Tab> members = tabManager.getGroupTabs(group.id);
        final List<BookmarkRepository.BookmarkCandidate> candidates = new ArrayList<>();
        for (Tab t : members) {
            if (t != null && BookmarkRepository.isBookmarkable(t.url, t.title)) {
                candidates.add(new BookmarkRepository.BookmarkCandidate(t.url, t.title));
            }
        }
        if (candidates.isEmpty()) {
            android.widget.Toast.makeText(this,
                    R.string.tab_group_nothing_to_bookmark,
                    android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        final String label = group.displayTitle(getString(R.string.tab_group_default_name));
        bookmarks.saveBookmarks(candidates, savedCount -> {
            if (destroying || isFinishing()) return;
            refreshHomeBookmarks();
            android.widget.Toast.makeText(this,
                    getString(R.string.tab_group_bookmarked_toast, savedCount, label),
                    android.widget.Toast.LENGTH_SHORT).show();
        });
    }

    private void restoreClosedGroupInternal(TabManager.ClosedGroupUndo undo) {
        if (destroying || tabManager == null || undo == null) return;
        final int count = tabManager.restoreClosedGroup(undo, tab -> {
            DesktopMode.apply(tab.session, tab.desktopMode);
            attachDelegates(tab);
        });
        if (count > 0) {
            updateToolbarState();
            updateTabCount();
            updateTabGroupBar();
            updateTabButtonAppearance();
            persistAllTabs();
        }
    }

    private void showMainGroupUndoBanner(TabManager.ClosedGroupUndo undo) {
        if (undo == null || tabGroupUndoBar == null || tabGroupUndoText == null) return;
        uiHandler.removeCallbacks(mainGroupUndoTimeout);
        pendingMainGroupUndo = undo;
        final String label = undo.group.displayTitle(getString(R.string.tab_group_default_name));
        tabGroupUndoText.setText(getString(R.string.tab_group_closed_undo, label, undo.tabs.size()));
        final View tbBanner = findViewById(R.id.tb_root);
        if (tabGroupUndoBar.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            final FrameLayout.LayoutParams ulp =
                    (FrameLayout.LayoutParams) tabGroupUndoBar.getLayoutParams();
            final float density = getResources().getDisplayMetrics().density;
            final int baseBottom = Math.round(16f * density);
            if (tbBanner != null && tbBanner.getVisibility() == View.VISIBLE) {
                final Runnable applyOffset = () -> {
                    if (destroying || tabGroupUndoBar == null
                            || !(tabGroupUndoBar.getLayoutParams() instanceof FrameLayout.LayoutParams)) {
                        return;
                    }
                    final FrameLayout.LayoutParams lp =
                            (FrameLayout.LayoutParams) tabGroupUndoBar.getLayoutParams();
                    final int h = tbBanner.getVisibility() == View.VISIBLE ? tbBanner.getHeight() : 0;
                    final int wantedBottom = h > 0 ? h + Math.round(20f * density) : baseBottom;
                    if (lp.bottomMargin != wantedBottom) {
                        lp.bottomMargin = wantedBottom;
                        tabGroupUndoBar.setLayoutParams(lp);
                    }
                };
                if (tbBanner.getHeight() > 0) {
                    applyOffset.run();
                } else {
                    ulp.bottomMargin = baseBottom;
                    tabGroupUndoBar.setLayoutParams(ulp);
                    tbBanner.post(applyOffset);
                }
            } else if (ulp.bottomMargin != baseBottom) {
                ulp.bottomMargin = baseBottom;
                tabGroupUndoBar.setLayoutParams(ulp);
            }
        }
        tabGroupUndoBar.setVisibility(View.VISIBLE);
        uiHandler.postDelayed(mainGroupUndoTimeout, 5500L);
    }

    private void hideMainGroupUndoBanner() {
        uiHandler.removeCallbacks(mainGroupUndoTimeout);
        pendingMainGroupUndo = null;
        if (tabGroupUndoBar != null) tabGroupUndoBar.setVisibility(View.GONE);
    }

    private void showTabGroupBarMenu(TabGroup group) {
        if (destroying || isFinishing() || group == null || tabManager == null) return;
        closeDialog(activeGroupDialog);
        activeGroupDialog = TabGroupDialogs.showGroupOptionsMenu(
                this,
                group,
                true,
                new TabGroupDialogs.GroupMenuActions() {
                    @Override public void onRenameAndColor() {
                        closeDialog(activeGroupDialog);
                        activeGroupDialog = TabGroupDialogs.showGroupEditor(
                                MainActivity.this,
                                getString(R.string.tab_group_rename_color),
                                group.title,
                                group.colorIndex,
                                getString(R.string.action_ok),
                                (title, colorIdx) -> {
                                    tabManager.renameGroup(group.id, title);
                                    tabManager.setGroupColor(group.id, colorIdx);
                                    persistAllTabs();
                                },
                                () -> activeGroupDialog = null);
                    }

                    @Override public void onAddTabToGroup() {
                        openNewTabInGroupInternal(group.id);
                    }

                    @Override public void onBookmarkGroup() {
                        bookmarkTabGroupInternal(group);
                    }

                    @Override public void onUngroup() {
                        tabManager.ungroup(group.id);
                        persistAllTabs();
                    }

                    @Override public void onCloseGroup() {
                        final List<Tab> members = tabManager.getGroupTabs(group.id);
                        if (members.size() >= tabManager.count()) {
                            closeDialog(activeGroupDialog);
                            final String label = group.displayTitle(getString(R.string.tab_group_default_name));
                            activeGroupDialog = BrowserDialogs.showGlassMessageDialog(
                                    MainActivity.this,
                                    getString(R.string.tab_group_close_exit_title),
                                    getString(R.string.tab_group_close_exit_message, label),
                                    getString(R.string.tab_group_close_group),
                                    BrowserDialogs.BTN_DANGER,
                                    MainActivity.this::leaveWithNoTabs,
                                    getString(R.string.action_cancel),
                                    null,
                                    () -> activeGroupDialog = null);
                            return;
                        }
                        final TabManager.ClosedGroupUndo undo = tabManager.snapshotGroupForUndo(group.id);
                        tabManager.closeGroup(group.id);
                        persistAllTabs();
                        showMainGroupUndoBanner(undo);
                    }

                    @Override public void onOpenSwitcher() {
                        if (tabSwitcher != null) tabSwitcher.open();
                    }
                },
                () -> activeGroupDialog = null);
    }

    private void showGroupTabQuickActions(Tab member) {
        if (destroying || isFinishing() || member == null || tabManager == null) return;
        closeDialog(activeGroupDialog);
        activeGroupDialog = TabGroupDialogs.showTabCardGroupActions(
                this,
                member,
                tabManager,
                new TabGroupDialogs.TabGroupActionCallbacks() {
                    @Override public void onCreateNewGroupWithTab() {
                        final List<Tab> one = new ArrayList<>();
                        one.add(member);
                        closeDialog(activeGroupDialog);
                        activeGroupDialog = TabGroupDialogs.showGroupEditor(
                                MainActivity.this,
                                getString(R.string.tab_switcher_new_group),
                                TabGroup.suggestTitleForUrl(member.url),
                                tabManager.nextSuggestedColorIndex(),
                                getString(R.string.action_ok),
                                (title, colorIdx) -> {
                                    tabManager.createGroup(title, colorIdx, one);
                                    persistAllTabs();
                                },
                                () -> activeGroupDialog = null);
                    }

                    @Override public void onPickExistingGroup() {
                        closeDialog(activeGroupDialog);
                        activeGroupDialog = TabGroupDialogs.showGroupPicker(
                                MainActivity.this,
                                tabManager.getGroups(member.isPrivate),
                                tabManager,
                                member.groupId,
                                picked -> {
                                    tabManager.addTabToGroup(member, picked.id);
                                    persistAllTabs();
                                },
                                this::onCreateNewGroupWithTab,
                                () -> activeGroupDialog = null);
                    }

                    @Override public void onRemoveFromGroup() {
                        tabManager.removeTabFromGroup(member);
                        persistAllTabs();
                    }
                },
                () -> activeGroupDialog = null);
    }

    private void onIncognitoUnlocked() {
        if (destroying || isFinishing()) return;
        autoPromptedForCurrentLock = false;
        updateIncognitoLockUi();
        if (pendingSwitcherAfterUnlock) {
            pendingSwitcherAfterUnlock = false;
            if (tabSwitcher != null) tabSwitcher.open();
        }
    }

    private void askForIncognitoNotificationPermissionOnce() {
        if (Build.VERSION.SDK_INT < 33 || destroying || isFinishing() || !resumed) return;
        final String perm = "android.permission.POST_NOTIFICATIONS";
        if (checkSelfPermission(perm) == android.content.pm.PackageManager.PERMISSION_GRANTED) return;
        if (BrowserSettings.wasIncognitoNotificationAsked(this)) return;
        BrowserSettings.markIncognitoNotificationAsked(this);
        requestPermissions(new String[]{perm}, REQ_POST_NOTIFICATIONS);
    }

    static void syncIncognitoNotification(Context ctx) {
        int privateCount = 0;
        for (MainActivity w : WINDOWS) {
            if (w == null || w.destroying || w.tabManager == null) continue;
            for (Tab t : w.tabManager.getTabs()) {
                if (t.isPrivate) privateCount++;
            }
        }
        IncognitoSessionHelper.updateNotification(ctx, privateCount);
    }

    static void closeAllPrivateTabsAcrossWindows() {
        new Handler(Looper.getMainLooper()).post(() -> {
            Context appCtx = null;
            for (MainActivity w : new ArrayList<>(WINDOWS)) {
                if (w == null || w.destroying || w.isFinishing() || w.tabManager == null) continue;
                if (appCtx == null) appCtx = w.getApplicationContext();
                final List<Tab> tabs = w.tabManager.getTabs();
                for (int i = tabs.size() - 1; i >= 0; i--) {
                    if (tabs.get(i).isPrivate) {
                        w.tabManager.closeTab(i);
                    }
                }
                w.updateIncognitoLockUi();
            }
            IncognitoLockController.unlockForSession();
            HttpsOnlyController.clearPrivateSessionExceptions();
            SitePermissionsStore.clearPrivateSessionOverrides();
            if (appCtx != null) {
                DownloadEngine.get(appCtx).clearPrivateFinishedEntries();
                syncIncognitoNotification(appCtx);
            }
        });
    }
}
