package com.spoongecko.browser;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.format.DateFormat;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.TouchDelegate;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.StorageController;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Consolidated Browser Settings screen housing Search, Display, Translation,
 * Extensions, Downloads, Privacy/Security, Library access, and Clear Browsing Data.
 */
public class SettingsActivity extends Activity {

    static final int RESULT_RETURN_TO_BROWSER = RESULT_FIRST_USER + 1;
    private static final int REQ_EXTENSIONS = 4401;
    private static final String REPO_URL = "https://github.com/SpoonDon/SpoonGecko";
    private static final long PICKER_FILTER_DEBOUNCE_MS = 150L;
    private static final ExecutorService PICKER_BUILD_EXEC = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "spoongecko-settings-bg");
        t.setDaemon(true);
        return t;
    });

    private int sourceWindowId = -1;
    private TextView valSearchEngine;
    private Switch switchSearchSuggestions;
    private Switch switchDefaultDesktop;
    private Switch switchBottomToolbar;
    private Switch switchPdfViewer;
    private Switch switchPdfHeadersFooters;
    private Switch switchTabGroups;
    private View rowAutoGroupLinks;
    private Switch switchAutoGroupLinks;
    private TextView valTranslateTarget;
    private Switch switchTranslateOffers;
    private TextView valTranslateRules;
    private TextView valExtensions;
    private Switch switchExtAutoUpdate;
    private TextView valDownloads;
    private Switch switchAutoDownloadLinks;
    private TextView valAutoplay;
    private TextView valTracking;
    private TextView valDoh;
    private Switch switchHttpsOnly;
    private TextView valSitePermissions;
    private Switch switchLockIncognito;
    private TextView valAppUpdateStatus;
    private TextView valAppUpdateInterval;
    private TextView valAbout;
    private TextView valGeckoView;
    private TextView valExternalLinks;
    private TextView valRamPersistence;
    private Switch switchRamKeepAlive;
    private TextView valOemRamPersistence;
    private boolean checkingAppUpdate = false;

    private HistoryStore historyStore;
    private BookmarkRepository bookmarkRepo;
    private HistoryDialog historyDialog;
    private BookmarksDialog bookmarksDialog;
    private BookmarkSync bookmarkSync;
    private TranslateDialogs translateDialogs;
    private SiteSettingsDialogs siteSettingsDialogs;
    private final List<Dialog> activeDialogs = new ArrayList<>();

    private final ExtensionManager.Listener extListener = () -> runOnUiThread(this::refreshValues);
    private final DownloadEngine.Listener dlListener = () -> runOnUiThread(this::refreshValues);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);
        final View settingsRoot = findViewById(R.id.settings_root);
        if (settingsRoot != null) {
            settingsRoot.setBackground(new SettingsBackdropDrawable());
        }
        sourceWindowId = getIntent() != null
                ? getIntent().getIntExtra(MainActivity.EXTRA_SOURCE_WINDOW_ID, -1)
                : -1;

        try {
            ExtensionManager.get().initialize(this);
        } catch (Throwable ignored) {
        }
        PageTranslator.get().ensureContext(this);

        historyStore = new HistoryStore(this);
        bookmarkRepo = BookmarkRepository.get(this);
        historyDialog = new HistoryDialog(this, historyStore);
        bookmarksDialog = new BookmarksDialog(this, bookmarkRepo);
        bookmarkSync = new BookmarkSync(this, bookmarkRepo, () -> {
            if (bookmarksDialog != null) bookmarksDialog.refreshIfShowing();
        });
        bookmarksDialog.setTransferHandlers(bookmarkSync::startImport, bookmarkSync::startExport);
        translateDialogs = new TranslateDialogs(this, PageTranslator.get());
        siteSettingsDialogs = new SiteSettingsDialogs(this);

        findViewById(R.id.btn_settings_back).setOnClickListener(v -> finish());

        valSearchEngine = findViewById(R.id.val_search_engine);
        switchSearchSuggestions = findViewById(R.id.switch_search_suggestions);
        switchDefaultDesktop = findViewById(R.id.switch_default_desktop);
        switchBottomToolbar = findViewById(R.id.switch_bottom_toolbar);
        switchPdfViewer = findViewById(R.id.switch_pdf_viewer);
        switchPdfHeadersFooters = findViewById(R.id.switch_pdf_headers_footers);
        switchTabGroups = findViewById(R.id.switch_tab_groups);
        rowAutoGroupLinks = findViewById(R.id.row_auto_group_links);
        switchAutoGroupLinks = findViewById(R.id.switch_auto_group_links);
        valExternalLinks = findViewById(R.id.val_external_links);
        valRamPersistence = findViewById(R.id.val_ram_persistence);
        switchRamKeepAlive = findViewById(R.id.switch_ram_keep_alive);
        valTranslateTarget = findViewById(R.id.val_translate_target);
        switchTranslateOffers = findViewById(R.id.switch_translate_offers);
        valTranslateRules = findViewById(R.id.val_translate_rules);
        valExtensions = findViewById(R.id.val_extensions);
        switchExtAutoUpdate = findViewById(R.id.switch_ext_autoupdate);
        valDownloads = findViewById(R.id.val_downloads);
        switchAutoDownloadLinks = findViewById(R.id.switch_auto_download_links);
        valAutoplay = findViewById(R.id.val_autoplay);
        valTracking = findViewById(R.id.val_tracking);
        valDoh = findViewById(R.id.val_doh);
        switchHttpsOnly = findViewById(R.id.switch_https_only);
        valSitePermissions = findViewById(R.id.val_site_permissions);
        switchLockIncognito = findViewById(R.id.switch_lock_incognito);
        valAppUpdateStatus = findViewById(R.id.val_app_update_status);
        valAppUpdateInterval = findViewById(R.id.val_app_update_interval);
        valAbout = findViewById(R.id.val_about);
        valGeckoView = findViewById(R.id.val_geckoview);

        DialogFit.capContentWidth(findViewById(R.id.settings_scroll_content), 640, 12);
        wireRows();
        refreshValues();
        PageTranslator.get().whenRulesLoaded(() -> {
            if (!isFinishing() && !isDestroyed()) refreshValues();
        });
    }

    private void wireRows() {
        findViewById(R.id.row_search_engine).setOnClickListener(v -> pickSearchEngine());
        wireSwitchRow(R.id.row_search_suggestions, switchSearchSuggestions, enabled ->
                BrowserSettings.setSearchSuggestionsEnabled(this, enabled));

        wireSwitchRow(R.id.row_default_desktop, switchDefaultDesktop, enabled ->
                BrowserSettings.setDefaultDesktopMode(this, enabled));
        wireSwitchRow(R.id.row_bottom_toolbar, switchBottomToolbar, enabled ->
                BrowserSettings.setBottomToolbar(this, enabled));
        wireSwitchRow(R.id.row_pdf_viewer, switchPdfViewer, enabled ->
                BrowserSettings.setPdfViewerEnabled(this, enabled));
        wireSwitchRow(R.id.row_pdf_headers_footers, switchPdfHeadersFooters, enabled ->
                BrowserSettings.setPdfHeadersFootersEnabled(this, enabled));
        wireSwitchRow(R.id.row_tab_groups, switchTabGroups, enabled ->
                BrowserSettings.setTabGroupsEnabled(this, enabled));
        wireSwitchRow(R.id.row_auto_group_links, switchAutoGroupLinks, enabled ->
                BrowserSettings.setAutoGroupLinksEnabled(this, enabled));
        findViewById(R.id.row_external_links).setOnClickListener(v -> pickExternalLinksMode());
        findViewById(R.id.row_ram_persistence).setOnClickListener(v -> pickRamPersistenceMode());
        wireSwitchRow(R.id.row_ram_keep_alive, switchRamKeepAlive, enabled ->
                BrowserSettings.setRamKeepAliveServiceEnabled(this, enabled));
        wireSwitchRow(R.id.row_ram_keep_alive, switchRamKeepAlive, enabled ->
                BrowserSettings.setRamKeepAliveServiceEnabled(this, enabled));

        findViewById(R.id.row_translate_target).setOnClickListener(v ->
                translateDialogs.showTargetLanguagePicker(this::refreshValues));
        wireSwitchRow(R.id.row_translate_offers, switchTranslateOffers, enabled ->
                PageTranslator.get().setOffersEnabled(enabled));
        findViewById(R.id.row_translate_rules).setOnClickListener(v ->
                translateDialogs.showRules(this::refreshValues));

        findViewById(R.id.row_extensions).setOnClickListener(v ->
                startActivityForResult(new Intent(this, ExtensionsActivity.class)
                        .putExtra(MainActivity.EXTRA_SOURCE_WINDOW_ID, sourceWindowId), REQ_EXTENSIONS));
        wireSwitchRow(R.id.row_ext_autoupdate, switchExtAutoUpdate, enabled ->
                ExtensionManager.get().setAutoUpdateEnabled(enabled));

        findViewById(R.id.row_downloads).setOnClickListener(v ->
                startActivity(new Intent(this, DownloadsActivity.class)
                        .putExtra(MainActivity.EXTRA_SOURCE_WINDOW_ID, sourceWindowId)));
        wireSwitchRow(R.id.row_auto_download_links, switchAutoDownloadLinks, enabled ->
                BrowserSettings.setAutoDownloadLinks(this, enabled));
        findViewById(R.id.row_downloads_folder).setOnClickListener(v ->
                DownloadEngine.openDownloadsFolder(this));

        findViewById(R.id.row_autoplay).setOnClickListener(v -> pickAutoplayPolicy());
        findViewById(R.id.row_tracking).setOnClickListener(v -> pickTrackingLevel());
        findViewById(R.id.row_doh).setOnClickListener(v -> showDnsSettingsDialog());
        wireSwitchRow(R.id.row_https_only, switchHttpsOnly, enabled ->
                BrowserSettings.setHttpsOnlyMode(this, enabled));
        findViewById(R.id.row_site_permissions).setOnClickListener(v ->
                siteSettingsDialogs.showAllSitesManager(this::refreshValues));
        wireSwitchRow(R.id.row_lock_incognito, switchLockIncognito, this::onLockIncognitoToggled);

        findViewById(R.id.row_bookmarks).setOnClickListener(v ->
                bookmarksDialog.show(null, null, this::openUrlInBrowser));
        findViewById(R.id.row_history).setOnClickListener(v ->
                historyDialog.show(new HistoryDialog.Actions() {
                    @Override public void onOpenDefault(String url) {
                        openHistoryUrl(url, MainActivity.OPEN_MODE_HISTORY_DEFAULT);
                    }
                    @Override public void onOpenInNewTab(String url) {
                        openHistoryUrl(url, MainActivity.OPEN_MODE_NEW_TAB);
                    }
                    @Override public void onOpenInNewIncognitoTab(String url) {
                        openHistoryUrl(url, MainActivity.OPEN_MODE_NEW_INCOGNITO_TAB);
                    }
                    @Override public void onOpenInNewWindow(String url) {
                        openUrlInNewWindow(false, url);
                    }
                    @Override public void onOpenInNewIncognitoWindow(String url) {
                        openUrlInNewWindow(true, url);
                    }
                }));
        findViewById(R.id.row_clear_data).setOnClickListener(v -> showClearDataDialog());

        valOemRamPersistence = findViewById(R.id.val_oem_ram_persistence);
        findViewById(R.id.row_app_permissions).setOnClickListener(v -> openAppPermissions());
        findViewById(R.id.row_oem_ram_persistence).setOnClickListener(v -> showOemRamPersistenceDialog());
        findViewById(R.id.row_app_update_check).setOnClickListener(v -> checkForAppUpdate());
        findViewById(R.id.row_app_update_interval).setOnClickListener(v -> pickAppUpdateInterval());

        final View aboutCard = findViewById(R.id.card_about_info);
        final View plabanBadge = findViewById(R.id.btn_copyright_plaban);
        if (plabanBadge != null) {
            plabanBadge.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                openUrlInBrowser(REPO_URL);
            });
            if (aboutCard != null) {
                aboutCard.post(() -> expandTouchTarget(aboutCard, plabanBadge, 48));
            }
        }
    }

    private void expandTouchTarget(View parent, View target, int minSizeDp) {
        final Rect hit = new Rect();
        target.getHitRect(hit);
        View walk = (View) target.getParent();
        while (walk != null && walk != parent) {
            hit.offset(walk.getLeft(), walk.getTop());
            final android.view.ViewParent next = walk.getParent();
            walk = next instanceof View ? (View) next : null;
        }
        final int minPx = dp(minSizeDp);
        if (hit.width() < minPx) {
            final int extraX = (minPx - hit.width() + 1) / 2;
            hit.left -= extraX;
            hit.right += extraX;
        }
        if (hit.height() < minPx) {
            final int extraY = (minPx - hit.height() + 1) / 2;
            hit.top -= extraY;
            hit.bottom += extraY;
        }
        parent.setTouchDelegate(new TouchDelegate(hit, target));
    }

    private void wireSwitchRow(int rowId, Switch sw, Consumer<Boolean> onChanged) {
        findViewById(rowId).setOnClickListener(v -> sw.toggle());
        sw.setOnCheckedChangeListener((btn, isChecked) -> {
            onChanged.accept(isChecked);
            refreshValues();
        });
    }

    @Override
    protected void onStart() {
        super.onStart();
        ExtensionManager.get().addListener(extListener);
        DownloadEngine.get(this).addListener(dlListener);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshValues();
        AppUpdateManager.onActivityResumed(this);
    }

    @Override
    protected void onPause() {
        AppUpdateManager.onActivityPaused(this);
        super.onPause();
    }

    @Override
    protected void onStop() {
        ExtensionManager.get().removeListener(extListener);
        DownloadEngine.get(this).removeListener(dlListener);
        super.onStop();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_EXTENSIONS && resultCode == RESULT_RETURN_TO_BROWSER) {
            finish();
            return;
        }
        if (AppUpdateManager.handleActivityResult(this, requestCode)) {
            return;
        }
        if (bookmarkSync != null && bookmarkSync.handleActivityResult(requestCode, resultCode, data)) {
            return;
        }
    }

    @Override
    protected void onDestroy() {
        AppUpdateManager.dismissDialogs(this);
        for (Dialog d : new ArrayList<>(activeDialogs)) {
            try {
                if (d.isShowing()) d.dismiss();
            } catch (Exception ignored) {}
        }
        activeDialogs.clear();
        if (translateDialogs != null) translateDialogs.dismissAll();
        if (siteSettingsDialogs != null) siteSettingsDialogs.dismissAll();
        if (historyDialog != null) historyDialog.dismiss();
        if (bookmarksDialog != null) bookmarksDialog.dismiss();
        if (bookmarkSync != null) bookmarkSync.destroy();
        if (historyStore != null) historyStore.close();
        super.onDestroy();
    }

    private void refreshValues() {
        if (isFinishing() || isDestroyed()) return;

        valSearchEngine.setText(BrowserSettings.getSearchEngine(this).displayName);
        setSwitchSilently(switchSearchSuggestions,
                BrowserSettings.isSearchSuggestionsEnabled(this),
                enabled -> BrowserSettings.setSearchSuggestionsEnabled(this, enabled));

        setSwitchSilently(switchDefaultDesktop,
                BrowserSettings.isDefaultDesktopMode(this),
                enabled -> BrowserSettings.setDefaultDesktopMode(this, enabled));
        setSwitchSilently(switchBottomToolbar,
                BrowserSettings.isBottomToolbar(this),
                enabled -> BrowserSettings.setBottomToolbar(this, enabled));
        setSwitchSilently(switchPdfViewer,
                BrowserSettings.isPdfViewerEnabled(this),
                enabled -> BrowserSettings.setPdfViewerEnabled(this, enabled));
        setSwitchSilently(switchPdfHeadersFooters,
                BrowserSettings.isPdfHeadersFootersEnabled(this),
                enabled -> BrowserSettings.setPdfHeadersFootersEnabled(this, enabled));
        final boolean tabGroupsOn = BrowserSettings.isTabGroupsEnabled(this);
        setSwitchSilently(switchTabGroups,
                tabGroupsOn,
                enabled -> BrowserSettings.setTabGroupsEnabled(this, enabled));
        setSwitchSilently(switchAutoGroupLinks,
                BrowserSettings.isAutoGroupLinksEnabled(this),
                enabled -> BrowserSettings.setAutoGroupLinksEnabled(this, enabled));
        if (rowAutoGroupLinks != null) {
            rowAutoGroupLinks.setEnabled(tabGroupsOn);
            rowAutoGroupLinks.setAlpha(tabGroupsOn ? 1f : 0.45f);
        }
        if (switchAutoGroupLinks != null) {
            switchAutoGroupLinks.setEnabled(tabGroupsOn);
        }
        if (valExternalLinks != null) {
            valExternalLinks.setText(BrowserSettings.getExternalLinksMode(this).displayName);
        }
        if (valRamPersistence != null) {
            valRamPersistence.setText(BrowserSettings.getRamPersistenceMode(this).displayName);
        }
        if (switchRamKeepAlive != null) {
            setSwitchSilently(switchRamKeepAlive,
                    BrowserSettings.isRamKeepAliveServiceEnabled(this),
                    enabled -> BrowserSettings.setRamKeepAliveServiceEnabled(this, enabled));
        }
        if (switchRamKeepAlive != null) {
            setSwitchSilently(switchRamKeepAlive,
                    BrowserSettings.isRamKeepAliveServiceEnabled(this),
                    enabled -> BrowserSettings.setRamKeepAliveServiceEnabled(this, enabled));
        }

        final String targetCode = PageTranslator.get().targetLanguage();
        valTranslateTarget.setText(targetCode == null ? "System default"
                : PageTranslator.get().languageName(targetCode));
        setSwitchSilently(switchTranslateOffers,
                PageTranslator.get().offersEnabled(),
                enabled -> PageTranslator.get().setOffersEnabled(enabled));

        final int rulesCount = PageTranslator.get().customRules().size();
        valTranslateRules.setText(rulesCount == 0
                ? "No custom language rules"
                : rulesCount + (rulesCount == 1 ? " custom language rule" : " custom language rules"));

        final int extCount = countUserExtensions();
        valExtensions.setText(extCount == 0
                ? "No extensions installed"
                : extCount + (extCount == 1 ? " extension installed" : " extensions installed"));
        setSwitchSilently(switchExtAutoUpdate,
                ExtensionManager.get().isAutoUpdateEnabled(),
                enabled -> ExtensionManager.get().setAutoUpdateEnabled(enabled));

        final DownloadEngine dl = DownloadEngine.get(this);
        final int activeDl = dl.getActiveCount();
        final int totalDl = dl.getEntries().size();
        if (activeDl > 0) {
            valDownloads.setText(activeDl + " active \u00b7 " + totalDl + " total");
        } else if (totalDl > 0) {
            valDownloads.setText(totalDl + (totalDl == 1 ? " file recorded" : " files recorded"));
        } else {
            valDownloads.setText("Manage active and completed downloads");
        }
        setSwitchSilently(switchAutoDownloadLinks,
                BrowserSettings.isAutoDownloadLinks(this),
                enabled -> BrowserSettings.setAutoDownloadLinks(this, enabled));

        valAutoplay.setText(BrowserSettings.getAutoplayPolicy(this).displayName);
        valTracking.setText(BrowserSettings.getTrackingLevel(this).displayName);
        valDoh.setText(BrowserSettings.dohSummary(this));
        setSwitchSilently(switchHttpsOnly,
                BrowserSettings.isHttpsOnlyMode(this),
                enabled -> BrowserSettings.setHttpsOnlyMode(this, enabled));
        if (valSitePermissions != null) {
            final int siteCount = SitePermissionsStore.countConfiguredHostsFast(this);
            valSitePermissions.setText(siteCount == 0
                    ? getString(R.string.settings_site_permissions_empty)
                    : getString(R.string.settings_site_permissions_count, siteCount));
        }
        setSwitchSilently(switchLockIncognito,
                BrowserSettings.isLockIncognitoEnabled(this),
                this::onLockIncognitoToggled);

        if (valAppUpdateInterval != null) {
            valAppUpdateInterval.setText(BrowserSettings.getAppUpdateInterval(this).displayName);
        }
        if (valAppUpdateStatus != null) {
            if (checkingAppUpdate) {
                valAppUpdateStatus.setText("Checking GitHub Releases\u2026");
                valAppUpdateStatus.setTextColor(0x99FFFFFF);
            } else {
                final AppUpdateClient.ReleaseInfo cached =
                        AppUpdateManager.getCachedAvailableUpdate(this);
                if (cached != null) {
                    valAppUpdateStatus.setText("Update available: " + cached.tagName);
                    valAppUpdateStatus.setTextColor(0xFF64B5FF);
                } else {
                    final long lastCheck = BrowserSettings.getLastAppUpdateCheckMs(this);
                    if (lastCheck > 0L) {
                        final Date when = new Date(lastCheck);
                        valAppUpdateStatus.setText("Last checked "
                                + DateFormat.getMediumDateFormat(this).format(when)
                                + " " + DateFormat.getTimeFormat(this).format(when));
                    } else {
                        valAppUpdateStatus.setText("Check GitHub Releases for a new version");
                    }
                    valAppUpdateStatus.setTextColor(0x99FFFFFF);
                }
            }
        }

        if (valOemRamPersistence != null) {
            valOemRamPersistence.setText(BrowserSettings.oemBatteryStatusSummary(this));
            if (BrowserSettings.isBackgroundRestricted(this)) {
                valOemRamPersistence.setTextColor(0xFFFF8A80);
            } else if (BrowserSettings.isIgnoringBatteryOptimizations(this)) {
                valOemRamPersistence.setTextColor(0xFF81C784);
            } else {
                valOemRamPersistence.setTextColor(0x99FFFFFF);
            }
        }
        valAbout.setText(versionLabel());
        if (valGeckoView != null) {
            valGeckoView.setText(geckoViewVersionLabel());
        }
    }

    private void setSwitchSilently(Switch sw, boolean checked, Consumer<Boolean> onChanged) {
        sw.setOnCheckedChangeListener(null);
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener((btn, isChecked) -> {
            onChanged.accept(isChecked);
            refreshValues();
        });
    }

    private void onLockIncognitoToggled(boolean enabled) {
        if (enabled && !IncognitoLockController.isDeviceSecure(this)) {
            Toast.makeText(this, R.string.settings_lock_incognito_no_credential,
                    Toast.LENGTH_LONG).show();
            return;
        }
        BrowserSettings.setLockIncognitoEnabled(this, enabled);
        IncognitoLockController.unlockForSession();
    }

    private int countUserExtensions() {
        int count = 0;
        for (org.mozilla.geckoview.WebExtension ext : ExtensionManager.get().getInstalled()) {
            if (ext != null && !ext.isBuiltIn) count++;
        }
        return count;
    }

    private String versionLabel() {
        try {
            final PackageInfo pi = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU
                    ? getPackageManager().getPackageInfo(
                            getPackageName(),
                            android.content.pm.PackageManager.PackageInfoFlags.of(0))
                    : legacyPackageInfo();
            final String vn = pi.versionName == null ? "1.0" : pi.versionName;
            final long vc = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P
                    ? pi.getLongVersionCode() : legacyVersionCode(pi);
            return "Version " + vn + " (build " + vc + ")";
        } catch (Exception e) {
            return "SpoonGecko";
        }
    }

    @SuppressWarnings("deprecation")
    private PackageInfo legacyPackageInfo() throws android.content.pm.PackageManager.NameNotFoundException {
        return getPackageManager().getPackageInfo(getPackageName(), 0);
    }

    @SuppressWarnings("deprecation")
    private static long legacyVersionCode(PackageInfo pi) {
        return pi.versionCode;
    }

    private static String geckoViewVersionLabel() {
        String version = readGeckoBuildConfigField("MOZ_APP_VERSION");
        if (version == null) version = readGeckoBuildConfigField("MOZILLA_VERSION");
        if (version == null) version = readGeckoBuildConfigField("GRE_MILESTONE");
        if (version == null) {
            try {
                version = extractRvVersion(GeckoSession.getDefaultUserAgent());
            } catch (Throwable ignored) {
            }
        }
        final String buildId = readGeckoBuildConfigField("MOZ_APP_BUILDID");
        if (version == null || version.isEmpty()) {
            return buildId != null && !buildId.isEmpty()
                    ? "GeckoView (" + buildId + ")"
                    : "GeckoView";
        }
        return buildId != null && !buildId.isEmpty()
                ? "GeckoView " + version + " (" + buildId + ")"
                : "GeckoView " + version;
    }

    private static String readGeckoBuildConfigField(String fieldName) {
        try {
            final Object value = Class.forName("org.mozilla.geckoview.BuildConfig")
                    .getField(fieldName)
                    .get(null);
            if (value instanceof String) {
                final String trimmed = ((String) value).trim();
                if (!trimmed.isEmpty()) return trimmed;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String extractRvVersion(String userAgent) {
        if (userAgent == null) return null;
        final int idx = userAgent.indexOf("rv:");
        if (idx < 0) return null;
        int end = idx + 3;
        while (end < userAgent.length()) {
            final char ch = userAgent.charAt(end);
            if (ch == ')' || ch == ';' || Character.isWhitespace(ch)) break;
            end++;
        }
        final String rv = userAgent.substring(idx + 3, end).trim();
        return rv.isEmpty() ? null : rv;
    }

    // ------------------------------------------------------------------
    // Option pickers
    // ------------------------------------------------------------------

    private void pickSearchEngine() {
        final BrowserSettings.SearchEngine[] engines = BrowserSettings.SearchEngine.values();
        final BrowserSettings.SearchEngine current = BrowserSettings.getSearchEngine(this);
        final String[] labels = new String[engines.length];
        int selected = 0;
        for (int i = 0; i < engines.length; i++) {
            labels[i] = engines[i].displayName;
            if (engines[i] == current) selected = i;
        }
        showGlassOptionDialog("Search engine", labels, selected, idx -> {
            BrowserSettings.setSearchEngine(this, engines[idx]);
            refreshValues();
        });
    }

    private void pickAutoplayPolicy() {
        final BrowserSettings.AutoplayPolicy[] policies = BrowserSettings.AutoplayPolicy.values();
        final BrowserSettings.AutoplayPolicy current = BrowserSettings.getAutoplayPolicy(this);
        final String[] labels = new String[policies.length];
        int selected = 0;
        for (int i = 0; i < policies.length; i++) {
            labels[i] = policies[i].displayName;
            if (policies[i] == current) selected = i;
        }
        showGlassOptionDialog("Media autoplay", labels, selected, idx -> {
            BrowserSettings.setAutoplayPolicy(this, policies[idx]);
            try {
                BrowserSettings.applyRuntimeSettings(this, ExtensionManager.ensureRuntime(this));
            } catch (Throwable ignored) {
            }
            refreshValues();
        });
    }

    private void pickTrackingLevel() {
        final BrowserSettings.TrackingLevel[] levels = BrowserSettings.TrackingLevel.values();
        final BrowserSettings.TrackingLevel current = BrowserSettings.getTrackingLevel(this);
        final String[] labels = new String[levels.length];
        int selected = 0;
        for (int i = 0; i < levels.length; i++) {
            labels[i] = levels[i].displayName;
            if (levels[i] == current) selected = i;
        }
        showGlassOptionDialog("Enhanced Tracking Protection", labels, selected, idx -> {
            BrowserSettings.setTrackingLevel(this, levels[idx]);
            try {
                BrowserSettings.applyRuntimeSettings(this, ExtensionManager.ensureRuntime(this));
            } catch (Throwable ignored) {
            }
            refreshValues();
        });
    }

    private void pickAppUpdateInterval() {
        final BrowserSettings.AppUpdateInterval[] intervals =
                BrowserSettings.AppUpdateInterval.values();
        final BrowserSettings.AppUpdateInterval current =
                BrowserSettings.getAppUpdateInterval(this);
        final String[] labels = new String[intervals.length];
        int selected = 0;
        for (int i = 0; i < intervals.length; i++) {
            labels[i] = intervals[i].displayName;
            if (intervals[i] == current) selected = i;
        }
        showGlassOptionDialog("Auto-update check", labels, selected, idx -> {
            final BrowserSettings.AppUpdateInterval chosen = intervals[idx];
            BrowserSettings.setAppUpdateInterval(this, chosen);
            AppUpdateManager.reschedule(this);
            if (chosen != BrowserSettings.AppUpdateInterval.NEVER) {
                AppUpdateManager.requestNotificationPermissionIfNeeded(this, false);
            }
            refreshValues();
        });
    }

    private void pickRamPersistenceMode() {
        final BrowserSettings.RamPersistenceMode[] modes =
                BrowserSettings.RamPersistenceMode.values();
        final BrowserSettings.RamPersistenceMode current =
                BrowserSettings.getRamPersistenceMode(this);
        final LinearLayout content = dialogContent(20);
        content.addView(text(getString(R.string.settings_ram_persistence_title), 0xFFFFFFFF, 17, true));
        final TextView subtitle = text(
                "Controls how aggressively SpoonGecko holds background tab processes across app switches and low memory.",
                0x99FFFFFF, 12, false);
        subtitle.setPadding(0, dp(4), 0, dp(8));
        content.addView(subtitle);

        final Dialog[] dialogRef = new Dialog[1];
        for (BrowserSettings.RamPersistenceMode mode : modes) {
            final boolean isSelected = mode == current;
            final LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(dp(14), dp(10), dp(14), dp(10));
            row.setBackgroundResource(isSelected ? R.drawable.bg_chip_selected : R.drawable.bg_chip);
            row.setClickable(true);
            row.setFocusable(true);
            row.addView(text(mode.displayName, 0xFFFFFFFF, 14, isSelected));
            final TextView desc = text(mode.description, 0xA6FFFFFF, 11.5f, false);
            desc.setPadding(0, dp(2), 0, 0);
            row.addView(desc);

            final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(8);
            row.setOnClickListener(v -> {
                BrowserSettings.setRamPersistenceMode(this, mode);
                MainActivity.applyRamPersistenceModeAcrossWindows(this);
                refreshValues();
                dialogRef[0].dismiss();
                if (mode != current && ExtensionManager.isRuntimeCreated()) {
                    Toast.makeText(this,
                            "RAM policy updated across open windows",
                            Toast.LENGTH_SHORT).show();
                }
            });
            content.addView(row, lp);
        }

        final TextView cancel = button("Cancel", false);
        cancel.setOnClickListener(v -> dialogRef[0].dismiss());
        content.addView(cancel);
        dialogRef[0] = glassDialog(content);
    }

    private void pickExternalLinksMode() {
        final BrowserSettings.ExternalLinksMode[] modes =
                BrowserSettings.ExternalLinksMode.values();
        final BrowserSettings.ExternalLinksMode current =
                BrowserSettings.getExternalLinksMode(this);
        final LinearLayout content = dialogContent(20);
        content.addView(text(getString(R.string.settings_external_links_title), 0xFFFFFFFF, 17, true));
        final TextView subtitle = text(
                "Choose whether links supported by installed apps (such as Play Store, YouTube, or Maps) open in those apps or stay in SpoonGecko.",
                0x99FFFFFF, 12, false);
        subtitle.setPadding(0, dp(4), 0, dp(8));
        content.addView(subtitle);

        final Dialog[] dialogRef = new Dialog[1];
        for (BrowserSettings.ExternalLinksMode mode : modes) {
            final boolean isSelected = mode == current;
            final LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(dp(14), dp(10), dp(14), dp(10));
            row.setBackgroundResource(isSelected ? R.drawable.bg_chip_selected : R.drawable.bg_chip);
            row.setClickable(true);
            row.setFocusable(true);
            row.addView(text(mode.displayName, 0xFFFFFFFF, 14, isSelected));
            final TextView desc = text(mode.description, 0xA6FFFFFF, 11.5f, false);
            desc.setPadding(0, dp(2), 0, 0);
            row.addView(desc);

            final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(8);
            row.setOnClickListener(v -> {
                BrowserSettings.setExternalLinksMode(this, mode);
                refreshValues();
                dialogRef[0].dismiss();
            });
            content.addView(row, lp);
        }

        final TextView cancel = button("Cancel", false);
        cancel.setOnClickListener(v -> dialogRef[0].dismiss());
        content.addView(cancel);
        dialogRef[0] = glassDialog(content);
    }

    private void showOemRamPersistenceDialog() {
        final LinearLayout content = dialogContent(20);
        content.addView(text(getString(R.string.settings_oem_ram_dialog_title), 0xFFFFFFFF, 17, true));

        final boolean restricted = BrowserSettings.isBackgroundRestricted(this);
        final boolean ignoringOpt = BrowserSettings.isIgnoringBatteryOptimizations(this);
        final String statusLine = restricted
                ? "Status: Restricted by system (background tabs will be killed)"
                : (ignoringOpt
                    ? "Status: Unrestricted (battery optimization disabled)"
                    : "Status: Battery optimized (OEM may suspend background tabs)");
        final String lastExit = BrowserSettings.lastProcessExitSummary(this);
        final String statusBody = statusLine
                + "\nDevice memory: " + BrowserSettings.detectedRamLabel(this)
                + "\nRAM policy: " + BrowserSettings.getRamPersistenceMode(this).displayName
                + (lastExit != null ? ("\nLast stop: " + lastExit) : "");
        final TextView statusTv = text(
                statusBody,
                restricted ? 0xFFFF8A80 : (ignoringOpt ? 0xFF81C784 : 0xCCFFFFFF),
                12.5f, false);
        statusTv.setPadding(0, dp(8), 0, dp(10));
        content.addView(statusTv);

        final TextView tipsTv = text(oemPersistenceTips(), 0xB3FFFFFF, 12.5f, false);
        tipsTv.setPadding(dp(12), dp(10), dp(12), dp(10));
        tipsTv.setBackgroundResource(R.drawable.bg_glass_input);
        content.addView(tipsTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final LinearLayout actionsRow = new LinearLayout(this);
        actionsRow.setOrientation(LinearLayout.HORIZONTAL);
        final LinearLayout.LayoutParams arLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        arLp.topMargin = dp(12);

        final TextView batteryBtn = button(
                ignoringOpt
                        ? getString(R.string.settings_oem_battery_settings_btn)
                        : getString(R.string.settings_oem_request_unrestricted_btn),
                false);
        final LinearLayout.LayoutParams bbLp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        bbLp.setMarginEnd(dp(4));
        actionsRow.addView(batteryBtn, bbLp);

        final TextView appInfoBtn = button(getString(R.string.settings_oem_app_info_btn), false);
        final LinearLayout.LayoutParams aiLp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        aiLp.setMarginStart(dp(4));
        actionsRow.addView(appInfoBtn, aiLp);
        content.addView(actionsRow, arLp);

        final TextView closeBtn = button("Close", false);
        content.addView(closeBtn);

        final Dialog dialog = glassDialog(content);
        batteryBtn.setOnClickListener(v -> {
            dialog.dismiss();
            if (ignoringOpt) {
                openBatteryOptimizationSettings();
            } else {
                requestIgnoreBatteryOptimizations();
            }
        });
        appInfoBtn.setOnClickListener(v -> {
            dialog.dismiss();
            openAppPermissions();
        });
        closeBtn.setOnClickListener(v -> dialog.dismiss());
    }

    private String oemPersistenceTips() {
        final String mfr = Build.MANUFACTURER == null
                ? "" : Build.MANUFACTURER.trim().toLowerCase(Locale.ROOT);
        if (mfr.contains("xiaomi") || mfr.contains("redmi") || mfr.contains("poco")) {
            return "MIUI / HyperOS tips:\n"
                    + "\u2022 Open Battery settings \u2192 set SpoonGecko to No restrictions.\n"
                    + "\u2022 In Recents, long-press SpoonGecko and tap Lock.";
        }
        if (mfr.contains("oppo") || mfr.contains("realme") || mfr.contains("oneplus")) {
            return "ColorOS / OxygenOS / Realme UI tips:\n"
                    + "\u2022 App info \u2192 Battery usage \u2192 Allow background activity.\n"
                    + "\u2022 In Recents, tap \u22ee on SpoonGecko and tap Lock.";
        }
        if (mfr.contains("vivo") || mfr.contains("iqoo")) {
            return "FuntouchOS / OriginOS tips:\n"
                    + "\u2022 App info \u2192 Battery \u2192 High background power consumption / Unrestricted.\n"
                    + "\u2022 Lock SpoonGecko in Recents to prevent aggressive RAM clearing.";
        }
        if (mfr.contains("samsung")) {
            return "One UI tips:\n"
                    + "\u2022 App info \u2192 Battery \u2192 Unrestricted.\n"
                    + "\u2022 Device care \u2192 Battery \u2192 Background usage limits \u2192 add SpoonGecko to Never auto sleeping apps.";
        }
        if (mfr.contains("huawei") || mfr.contains("honor")) {
            return "EMUI / MagicOS tips:\n"
                    + "\u2022 App info \u2192 Power usage details \u2192 App launch \u2192 Manage manually.\n"
                    + "\u2022 Lock SpoonGecko in Recents.";
        }
        return "To stop Android from killing open tabs when switching apps:\n"
                + "\u2022 Open App info \u2192 App battery usage \u2192 choose Unrestricted.\n"
                + "\u2022 Switch \"Keep tabs in RAM\" above to Keep tabs alive.";
    }

    private void requestIgnoreBatteryOptimizations() {
        try {
            final Intent direct = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(direct);
        } catch (Exception e) {
            openBatteryOptimizationSettings();
        }
    }

    private void requestIgnoreBatteryOptimizations() {
        try {
            final Intent direct = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(direct);
        } catch (Exception e) {
            openBatteryOptimizationSettings();
        }
    }

    private void openBatteryOptimizationSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        } catch (Exception e) {
            openAppPermissions();
        }
    }

    private void checkForAppUpdate() {
        if (checkingAppUpdate) return;
        checkingAppUpdate = true;
        refreshValues();
        AppUpdateManager.checkAsync(this, false, outcome -> {
            checkingAppUpdate = false;
            if (isFinishing() || isDestroyed()) return;
            refreshValues();
            switch (outcome.type) {
                case UPDATE_AVAILABLE:
                    AppUpdateManager.showUpdateDialog(
                            this, outcome.release, outcome.installedVersion, this::refreshValues);
                    break;
                case UP_TO_DATE:
                    Toast.makeText(
                            this,
                            "SpoonGecko is up to date ("
                                    + AppVersion.displayTag(outcome.installedVersion) + ")",
                            Toast.LENGTH_SHORT).show();
                    break;
                case NO_RELEASES:
                    Toast.makeText(
                            this,
                            "No published GitHub releases found yet",
                            Toast.LENGTH_SHORT).show();
                    break;
                case ERROR:
                default:
                    final String err = outcome.errorMessage != null && !outcome.errorMessage.isEmpty()
                            ? outcome.errorMessage : "Network error";
                    Toast.makeText(
                            this,
                            "Update check failed: " + err,
                            Toast.LENGTH_SHORT).show();
                    break;
            }
        });
    }

    private void showDnsSettingsDialog() {
        final LinearLayout content = dialogContent(20);
        content.addView(text("Custom DNS (DNS over HTTPS)", 0xFFFFFFFF, 17, true));
        final TextView subtitle = text(
                "Encrypt domain lookups with a preset or custom DoH resolver.",
                0x99FFFFFF, 12, false);
        subtitle.setPadding(0, dp(4), 0, dp(10));
        content.addView(subtitle);

        final BrowserSettings.DohMode[] selectedMode = {BrowserSettings.getDohMode(this)};
        final BrowserSettings.DnsProvider[] selectedProvider = {BrowserSettings.getDnsProvider(this)};
        final boolean[] allowLocal = {BrowserSettings.isDnsAllowLocalEnabled(this)};

        final TextView modeHeader = text("Protection mode", 0xCCFFFFFF, 12, true);
        modeHeader.setPadding(0, dp(4), 0, dp(4));
        content.addView(modeHeader);

        final BrowserSettings.DohMode[] modes = BrowserSettings.DohMode.values();
        final TextView[] modeChips = new TextView[modes.length];
        for (int i = 0; i < modes.length; i++) {
            final TextView chip = text("", 0xFFFFFFFF, 14, false);
            chip.setGravity(Gravity.CENTER_VERTICAL);
            chip.setPadding(dp(14), dp(11), dp(14), dp(11));
            chip.setClickable(true);
            chip.setFocusable(true);
            final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(6);
            content.addView(chip, lp);
            modeChips[i] = chip;
        }

        final LinearLayout resolverSection = new LinearLayout(this);
        resolverSection.setOrientation(LinearLayout.VERTICAL);
        final LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(12);
        content.addView(resolverSection, rlp);

        final TextView providerHeader = text("DNS provider", 0xCCFFFFFF, 12, true);
        providerHeader.setPadding(0, dp(2), 0, dp(4));
        resolverSection.addView(providerHeader);

        final BrowserSettings.DnsProvider[] providers = BrowserSettings.DnsProvider.values();
        final TextView[] providerChips = new TextView[providers.length];
        for (int i = 0; i < providers.length; i++) {
            final TextView chip = text("", 0xFFFFFFFF, 14, false);
            chip.setGravity(Gravity.CENTER_VERTICAL);
            chip.setPadding(dp(14), dp(11), dp(14), dp(11));
            chip.setClickable(true);
            chip.setFocusable(true);
            final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(6);
            resolverSection.addView(chip, lp);
            providerChips[i] = chip;
        }

        final TextView endpointPreview = text("", 0x99FFFFFF, 11, false);
        endpointPreview.setPadding(dp(2), dp(8), dp(2), 0);
        resolverSection.addView(endpointPreview);

        final LinearLayout customUrlContainer = new LinearLayout(this);
        customUrlContainer.setOrientation(LinearLayout.VERTICAL);
        resolverSection.addView(customUrlContainer);

        final TextView customUrlLabel = text("Custom DoH server URL", 0xCCFFFFFF, 12, true);
        customUrlLabel.setPadding(0, dp(10), 0, dp(4));
        customUrlContainer.addView(customUrlLabel);

        final EditText customUrlInput = new EditText(this);
        customUrlInput.setHint("https://dns.example.com/dns-query");
        customUrlInput.setText(BrowserSettings.getCustomDohUri(this));
        customUrlInput.setTextColor(0xFFFFFFFF);
        customUrlInput.setHintTextColor(0x66FFFFFF);
        customUrlInput.setTextSize(13);
        customUrlInput.setSingleLine(true);
        customUrlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        customUrlInput.setBackgroundResource(R.drawable.bg_glass_input);
        customUrlInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        customUrlContainer.addView(customUrlInput, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final TextView bootstrapLabel = text("Bootstrap IP (optional)", 0xCCFFFFFF, 12, true);
        bootstrapLabel.setPadding(0, dp(10), 0, dp(4));
        resolverSection.addView(bootstrapLabel);

        final EditText bootstrapInput = new EditText(this);
        bootstrapInput.setText(BrowserSettings.getDnsBootstrapIp(this));
        bootstrapInput.setTextColor(0xFFFFFFFF);
        bootstrapInput.setHintTextColor(0x66FFFFFF);
        bootstrapInput.setTextSize(13);
        bootstrapInput.setSingleLine(true);
        bootstrapInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        bootstrapInput.setBackgroundResource(R.drawable.bg_glass_input);
        bootstrapInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        resolverSection.addView(bootstrapInput, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final CheckBox cbLocal = new CheckBox(this);
        cbLocal.setText("Bypass DoH for local network / router addresses");
        cbLocal.setTextColor(0xFFFFFFFF);
        cbLocal.setTextSize(13);
        cbLocal.setChecked(allowLocal[0]);
        cbLocal.setPadding(dp(2), dp(10), dp(2), dp(4));
        cbLocal.setOnCheckedChangeListener((b, checked) -> allowLocal[0] = checked);
        resolverSection.addView(cbLocal);

        final Runnable updateUi = () -> {
            for (int i = 0; i < modes.length; i++) {
                final boolean sel = modes[i] == selectedMode[0];
                modeChips[i].setText((sel ? "\u2713  " : "") + modes[i].displayName);
                modeChips[i].setTypeface(sel ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
                modeChips[i].setBackgroundResource(sel ? R.drawable.bg_chip_selected : R.drawable.bg_chip);
            }
            resolverSection.setVisibility(
                    selectedMode[0] == BrowserSettings.DohMode.OFF ? View.GONE : View.VISIBLE);

            for (int i = 0; i < providers.length; i++) {
                final boolean sel = providers[i] == selectedProvider[0];
                providerChips[i].setText((sel ? "\u2713  " : "") + providers[i].displayName);
                providerChips[i].setTypeface(sel ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
                providerChips[i].setBackgroundResource(sel ? R.drawable.bg_chip_selected : R.drawable.bg_chip);
            }

            final boolean isCustom = selectedProvider[0] == BrowserSettings.DnsProvider.CUSTOM;
            customUrlContainer.setVisibility(isCustom ? View.VISIBLE : View.GONE);

            if (isCustom) {
                endpointPreview.setVisibility(View.GONE);
                bootstrapInput.setHint("e.g. 1.1.1.1 or 2606:4700:4700::1111");
            } else if (selectedProvider[0].uri.isEmpty()) {
                endpointPreview.setVisibility(View.VISIBLE);
                endpointPreview.setText("Endpoint: Browser built-in default resolver");
                bootstrapInput.setHint("Optional IP address");
            } else {
                endpointPreview.setVisibility(View.VISIBLE);
                endpointPreview.setText("Endpoint: " + selectedProvider[0].uri);
                bootstrapInput.setHint("Default: " + selectedProvider[0].defaultBootstrapIp);
            }
        };

        for (int i = 0; i < modes.length; i++) {
            final BrowserSettings.DohMode m = modes[i];
            modeChips[i].setOnClickListener(v -> {
                selectedMode[0] = m;
                updateUi.run();
            });
        }
        for (int i = 0; i < providers.length; i++) {
            final BrowserSettings.DnsProvider p = providers[i];
            providerChips[i].setOnClickListener(v -> {
                selectedProvider[0] = p;
                updateUi.run();
            });
        }
        updateUi.run();

        final LinearLayout bottomRow = new LinearLayout(this);
        bottomRow.setOrientation(LinearLayout.HORIZONTAL);
        final LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(12);

        final TextView resetBtn = button("Reset", false);
        final LinearLayout.LayoutParams rblp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        rblp.setMarginEnd(dp(4));
        bottomRow.addView(resetBtn, rblp);

        final TextView cancelBtn = button("Cancel", false);
        final LinearLayout.LayoutParams cblp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        cblp.setMarginStart(dp(4));
        cblp.setMarginEnd(dp(4));
        bottomRow.addView(cancelBtn, cblp);

        final TextView saveBtn = button("Save", false);
        saveBtn.setTypeface(Typeface.DEFAULT_BOLD);
        final LinearLayout.LayoutParams sblp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        sblp.setMarginStart(dp(4));
        bottomRow.addView(saveBtn, sblp);

        content.addView(bottomRow, blp);

        final Dialog dialog = glassDialog(content);
        resetBtn.setOnClickListener(v -> {
            selectedMode[0] = BrowserSettings.DohMode.FIRST;
            selectedProvider[0] = BrowserSettings.DnsProvider.DEFAULT;
            customUrlInput.setText("");
            bootstrapInput.setText("");
            allowLocal[0] = true;
            cbLocal.setChecked(true);
            updateUi.run();
        });
        cancelBtn.setOnClickListener(v -> dialog.dismiss());
        saveBtn.setOnClickListener(v -> {
            final String customUrl = customUrlInput.getText().toString().trim();
            final String bootstrap = bootstrapInput.getText().toString().trim();
            if (selectedMode[0] != BrowserSettings.DohMode.OFF
                    && selectedProvider[0] == BrowserSettings.DnsProvider.CUSTOM
                    && !BrowserSettings.isValidDohUrl(customUrl)) {
                Toast.makeText(this, "Enter a valid https:// DoH server URL", Toast.LENGTH_SHORT).show();
                customUrlInput.requestFocus();
                return;
            }
            if (!bootstrap.isEmpty() && !BrowserSettings.isValidBootstrapIp(bootstrap)) {
                Toast.makeText(this, "Enter a valid IPv4 or IPv6 bootstrap address", Toast.LENGTH_SHORT).show();
                bootstrapInput.requestFocus();
                return;
            }
            BrowserSettings.setDnsConfig(this, selectedMode[0], selectedProvider[0],
                    customUrl, bootstrap, allowLocal[0]);
            try {
                BrowserSettings.applyRuntimeSettings(this, ExtensionManager.ensureRuntime(this));
            } catch (Throwable ignored) {
            }
            refreshValues();
            dialog.dismiss();
            Toast.makeText(this, "DNS settings updated", Toast.LENGTH_SHORT).show();
        });
    }

    private void showGlassOptionDialog(String title, String[] options, int selectedIdx,
                                       Consumer<Integer> onPicked) {
        final LinearLayout content = dialogContent(20);
        content.addView(text(title, 0xFFFFFFFF, 17, true));

        final Dialog[] dialogRef = new Dialog[1];
        for (int i = 0; i < options.length; i++) {
            final int index = i;
            final boolean isSelected = i == selectedIdx;
            final TextView row = text(options[i], 0xFFFFFFFF, 14, isSelected);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(14), dp(12), dp(14), dp(12));
            row.setBackgroundResource(isSelected ? R.drawable.bg_chip_selected : R.drawable.bg_chip);
            row.setClickable(true);
            row.setFocusable(true);
            final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(8);
            row.setOnClickListener(v -> {
                dialogRef[0].dismiss();
                onPicked.accept(index);
            });
            content.addView(row, lp);
        }

        final TextView cancel = button("Cancel", false);
        cancel.setOnClickListener(v -> dialogRef[0].dismiss());
        content.addView(cancel);
        dialogRef[0] = glassDialog(content);
    }

    // ------------------------------------------------------------------
    // Clear browsing data
    // ------------------------------------------------------------------

    private void showClearDataDialog() {
        final LinearLayout content = dialogContent(20);
        content.addView(text("Clear browsing data", 0xFFFFFFFF, 17, true));
        final TextView sub = text("Choose a time range, data types, or specific items.",
                0x99FFFFFF, 12, false);
        sub.setTypeface(BrowserDialogs.interTypeface(this));
        sub.setPadding(0, dp(4), 0, dp(10));
        content.addView(sub);

        final TextView rangeLabel = text("TIME RANGE", 0x80FFFFFF, 11, true);
        rangeLabel.setLetterSpacing(0.06f);
        rangeLabel.setPadding(0, 0, 0, dp(6));
        content.addView(rangeLabel);

        final ClearDataScope.TimeRange[] selectedRange = {ClearDataScope.TimeRange.HOUR_1};
        final Set<String> pickedHistoryUrls = new HashSet<>();
        final boolean[] hasCustomHistory = {false};
        final List<BookmarkEntity> pickedBookmarks = new ArrayList<>();
        final boolean[] hasCustomBookmarks = {false};
        final boolean[] dialogOpen = {true};

        final ClearDataScope.RemovalEstimate est = new ClearDataScope.RemovalEstimate();
        est.range = selectedRange[0];
        est.diskMeasuring = true;
        est.countsLoading = true;
        est.siteRuleCount = SitePermissionsStore.countConfiguredHostsFast(this);

        // Live state for DB counts (range-scoped vs custom-picked).
        final int[] rangeHistoryPages = {0};
        final int[] rangeHistoryVisits = {0};
        final int[] pickedHistoryVisits = {0};
        final int[] rangeBookmarkCount = {0};
        final int[] rangeDownloadCount = {0};
        final boolean[] rangeHistoryLoading = {true};
        final boolean[] rangeBookmarkLoading = {true};
        final boolean[] pickedHistoryLoading = {false};
        final int[] rangeCountGen = {0};
        final int[] pickedHistoryGen = {0};

        final TextView clearBtn = button("Clear (1 hour)", true);
        final TextView[] subViews = new TextView[5];
        final TextView[] pickHistoryBtn = new TextView[1];
        final TextView[] pickBookmarksBtn = new TextView[1];
        final CheckBox[] cbs = new CheckBox[5];

        // Glass summary card above action buttons
        final LinearLayout summaryCard = new LinearLayout(this);
        summaryCard.setOrientation(LinearLayout.VERTICAL);
        summaryCard.setBackgroundResource(R.drawable.bg_chip);
        summaryCard.setPadding(dp(12), dp(10), dp(12), dp(10));
        final LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.topMargin = dp(10);
        cardLp.bottomMargin = dp(4);

        final LinearLayout summaryHeader = new LinearLayout(this);
        summaryHeader.setOrientation(LinearLayout.HORIZONTAL);
        summaryHeader.setGravity(Gravity.CENTER_VERTICAL);
        final TextView summaryTitle = text("TO BE REMOVED", 0x99FFFFFF, 10.5f, true);
        summaryTitle.setLetterSpacing(0.06f);
        summaryHeader.addView(summaryTitle, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final TextView summaryTotal = text("", 0xFFFF9F9A, 12, true);
        summaryTotal.setTypeface(BrowserDialogs.interTypeface(this), Typeface.BOLD);
        summaryHeader.addView(summaryTotal);
        summaryCard.addView(summaryHeader);

        final TextView summaryBody = text("Calculating...", 0xE6FFFFFF, 12.5f, false);
        summaryBody.setTypeface(BrowserDialogs.interTypeface(this));
        summaryBody.setLineSpacing(0f, 1.2f);
        summaryBody.setPadding(0, dp(3), 0, 0);
        summaryCard.addView(summaryBody);

        final TextView engineNote = text(
                "Cache and cookies clear across all time. Site rules only clear on All time.",
                0x80FFFFFF, 11, false);
        engineNote.setTypeface(BrowserDialogs.interTypeface(this));
        engineNote.setPadding(0, dp(5), 0, 0);
        summaryCard.addView(engineNote);

        final Runnable refreshUi = () -> {
            final boolean isAllTime = selectedRange[0] == ClearDataScope.TimeRange.ALL_TIME;
            est.range = selectedRange[0];
            est.delHistory = cbs[0].isChecked();
            est.delCache = cbs[1].isChecked();
            est.delSiteData = cbs[2].isChecked();
            est.delDownloads = cbs[3].isChecked();
            est.delBookmarks = cbs[4].isChecked();
            est.customHistory = hasCustomHistory[0];
            est.customBookmarks = hasCustomBookmarks[0];

            est.historyPages = hasCustomHistory[0] ? pickedHistoryUrls.size() : rangeHistoryPages[0];
            est.historyVisits = hasCustomHistory[0] ? pickedHistoryVisits[0] : rangeHistoryVisits[0];
            est.bookmarkCount = hasCustomBookmarks[0] ? pickedBookmarks.size() : rangeBookmarkCount[0];
            est.downloadCount = rangeDownloadCount[0];
            est.countsLoading = (est.delHistory && (hasCustomHistory[0] ? pickedHistoryLoading[0] : rangeHistoryLoading[0]))
                    || (est.delBookmarks && !hasCustomBookmarks[0] && rangeBookmarkLoading[0]);

            // Update per-row live subtitles
            if (subViews[0] != null) {
                final boolean hLoading = hasCustomHistory[0] ? pickedHistoryLoading[0] : rangeHistoryLoading[0];
                subViews[0].setText(ClearDataScope.formatHistorySubtitle(
                        est.historyPages, est.historyVisits, hasCustomHistory[0], hLoading));
                subViews[0].setTextColor(est.delHistory
                        ? (hasCustomHistory[0] ? 0xFF93C5FD : 0xB3FFFFFF) : 0x66FFFFFF);
            }
            if (subViews[1] != null) {
                subViews[1].setText(ClearDataScope.formatBytesSubtitle(
                        est.cacheBytes, est.diskMeasuring, est.diskApproximate, !isAllTime));
                subViews[1].setTextColor(est.delCache ? 0xB3FFFFFF : 0x66FFFFFF);
            }
            if (subViews[2] != null) {
                subViews[2].setText(ClearDataScope.formatSiteDataSubtitle(
                        est.siteDataBytes, est.siteRuleCount, isAllTime,
                        est.diskMeasuring, est.diskApproximate, !isAllTime));
                subViews[2].setTextColor(est.delSiteData ? 0xB3FFFFFF : 0x66FFFFFF);
            }
            if (subViews[3] != null) {
                subViews[3].setText(ClearDataScope.formatCount(
                        est.downloadCount, "record", "records"));
                subViews[3].setTextColor(est.delDownloads ? 0xB3FFFFFF : 0x66FFFFFF);
            }
            if (subViews[4] != null) {
                if (hasCustomBookmarks[0]) {
                    subViews[4].setText(ClearDataScope.formatCount(
                            est.bookmarkCount, "selected bookmark", "selected bookmarks"));
                    subViews[4].setTextColor(est.delBookmarks ? 0xFF93C5FD : 0x66FFFFFF);
                } else {
                    subViews[4].setText(rangeBookmarkLoading[0]
                            ? "Calculating..."
                            : ClearDataScope.formatCount(est.bookmarkCount, "bookmark", "bookmarks"));
                    subViews[4].setTextColor(est.delBookmarks ? 0xB3FFFFFF : 0x66FFFFFF);
                }
            }

            if (pickHistoryBtn[0] != null) {
                if (hasCustomHistory[0]) {
                    pickHistoryBtn[0].setText(pickedHistoryUrls.size() + " picked");
                    pickHistoryBtn[0].setBackgroundResource(R.drawable.bg_chip_selected);
                    pickHistoryBtn[0].setTextColor(0xFFFFFFFF);
                } else {
                    pickHistoryBtn[0].setText("Choose");
                    pickHistoryBtn[0].setBackgroundResource(R.drawable.bg_chip);
                    pickHistoryBtn[0].setTextColor(0xFF93C5FD);
                }
            }
            if (pickBookmarksBtn[0] != null) {
                if (hasCustomBookmarks[0]) {
                    pickBookmarksBtn[0].setText(pickedBookmarks.size() + " picked");
                    pickBookmarksBtn[0].setBackgroundResource(R.drawable.bg_chip_selected);
                    pickBookmarksBtn[0].setTextColor(0xFFFFFFFF);
                } else {
                    pickBookmarksBtn[0].setText("Choose");
                    pickBookmarksBtn[0].setBackgroundResource(R.drawable.bg_chip);
                    pickBookmarksBtn[0].setTextColor(0xFF93C5FD);
                }
            }

            final boolean anySelected = est.hasAnyTypeSelected();
            final String badge = ClearDataScope.formatTotalBadge(est);
            summaryTotal.setText(badge);
            summaryTotal.setVisibility(badge.isEmpty() ? View.GONE : View.VISIBLE);
            summaryTotal.setTextColor(anySelected ? 0xFFFF9F9A : 0x80FFFFFF);
            summaryBody.setText(ClearDataScope.formatSummaryBody(est));
            summaryBody.setTextColor(anySelected ? 0xE6FFFFFF : 0x99FFFFFF);

            final boolean showNote = !isAllTime && (est.delCache || est.delSiteData);
            engineNote.setVisibility(showNote ? View.VISIBLE : View.GONE);

            clearBtn.setText(ClearDataScope.formatClearButtonLabel(est));
            clearBtn.setAlpha(anySelected ? 1f : 0.5f);
        };

        final Runnable refreshRangeCounts = () -> {
            final int gen = ++rangeCountGen[0];
            final long sinceMs = selectedRange[0].sinceEpochMs(System.currentTimeMillis());
            rangeDownloadCount[0] = DownloadEngine.get(this).countFinishedSince(sinceMs);
            rangeHistoryLoading[0] = true;
            rangeBookmarkLoading[0] = true;
            refreshUi.run();

            historyStore.countSinceAsync(sinceMs, count -> {
                if (!dialogOpen[0] || gen != rangeCountGen[0] || isFinishing() || isDestroyed()) return;
                rangeHistoryPages[0] = count.pages;
                rangeHistoryVisits[0] = count.visits;
                rangeHistoryLoading[0] = false;
                refreshUi.run();
            });
            bookmarkRepo.countSinceAsync(sinceMs, count -> {
                if (!dialogOpen[0] || gen != rangeCountGen[0] || isFinishing() || isDestroyed()) return;
                rangeBookmarkCount[0] = count != null ? count : 0;
                rangeBookmarkLoading[0] = false;
                refreshUi.run();
            });
        };

        final Runnable refreshPickedHistoryVisits = () -> {
            final int gen = ++pickedHistoryGen[0];
            if (!hasCustomHistory[0] || pickedHistoryUrls.isEmpty()) {
                pickedHistoryVisits[0] = 0;
                pickedHistoryLoading[0] = false;
                refreshUi.run();
                return;
            }
            pickedHistoryLoading[0] = true;
            refreshUi.run();
            historyStore.countVisitsForUrlsAsync(new ArrayList<>(pickedHistoryUrls), visits -> {
                if (!dialogOpen[0] || gen != pickedHistoryGen[0] || isFinishing() || isDestroyed()) return;
                pickedHistoryVisits[0] = visits != null ? visits : pickedHistoryUrls.size();
                pickedHistoryLoading[0] = false;
                refreshUi.run();
            });
        };

        final LinearLayout rangeGrid = ClearDataScope.buildTimeRangeGrid(
                this, selectedRange[0], range -> {
                    selectedRange[0] = range;
                    refreshRangeCounts.run();
                });
        final LinearLayout.LayoutParams gridLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gridLp.bottomMargin = dp(8);
        content.addView(rangeGrid, gridLp);

        final CheckBox cbHistory = addPickableCheckBoxWithSubtitle(content, "Browsing history", true,
                btn -> pickHistoryBtn[0] = btn,
                tv -> subViews[0] = tv,
                () -> historyStore.loadRecentAsync(500, entries -> {
                    if (isFinishing() || isDestroyed()) return;
                    final List<ClearPickItem> items = new ArrayList<>();
                    if (entries != null) {
                        for (HistoryStore.Entry e : entries) {
                            if (e == null || e.url == null || e.url.trim().isEmpty()) continue;
                            final String shortUrl = SuggestionRanker.shortUrl(e.url);
                            final String title = (e.title == null || e.title.trim().isEmpty())
                                    ? shortUrl : e.title.trim();
                            items.add(new ClearPickItem(e.url, title, shortUrl, e));
                        }
                    }
                    if (items.isEmpty()) {
                        Toast.makeText(this, "No history items to choose", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    showClearItemPicker("Select history items", items,
                            hasCustomHistory[0] ? pickedHistoryUrls : null,
                            picked -> {
                                pickedHistoryUrls.clear();
                                if (picked == null) {
                                    hasCustomHistory[0] = false;
                                } else {
                                    for (ClearPickItem p : picked) pickedHistoryUrls.add(p.key);
                                    hasCustomHistory[0] = !pickedHistoryUrls.isEmpty();
                                    if (hasCustomHistory[0]) cbs[0].setChecked(true);
                                }
                                refreshPickedHistoryVisits.run();
                            });
                }));
        final CheckBox cbCache = addCheckBoxWithSubtitle(content, "Cached web pages and images", true,
                tv -> subViews[1] = tv);
        final CheckBox cbSiteData = addCheckBoxWithSubtitle(content, "Cookies and site data", false,
                tv -> subViews[2] = tv);
        final CheckBox cbDownloads = addCheckBoxWithSubtitle(content, "Finished download records", false,
                tv -> subViews[3] = tv);
        final CheckBox cbBookmarks = addPickableCheckBoxWithSubtitle(content, "Saved bookmarks", false,
                btn -> pickBookmarksBtn[0] = btn,
                tv -> subViews[4] = tv,
                () -> bookmarkRepo.loadAll(entries -> {
                    if (isFinishing() || isDestroyed()) return;
                    final List<BookmarkEntity> snapshot = entries != null
                            ? new ArrayList<>(entries) : new ArrayList<>();
                    PICKER_BUILD_EXEC.execute(() -> {
                        final List<ClearPickItem> items = new ArrayList<>(snapshot.size());
                        for (BookmarkEntity b : snapshot) {
                            if (b == null || b.url == null || b.url.trim().isEmpty()) continue;
                            final String shortUrl = SuggestionRanker.shortUrl(b.url);
                            final String title = (b.title == null || b.title.trim().isEmpty())
                                    ? shortUrl : b.title.trim();
                            items.add(new ClearPickItem(b.url, title, shortUrl, b));
                        }
                        runOnUiThread(() -> {
                            if (isFinishing() || isDestroyed()) return;
                            if (items.isEmpty()) {
                                Toast.makeText(this, "No bookmarks to choose", Toast.LENGTH_SHORT).show();
                                return;
                            }
                            final Set<String> preselected = new HashSet<>();
                            if (hasCustomBookmarks[0]) {
                                for (BookmarkEntity b : pickedBookmarks) preselected.add(b.url);
                            }
                            showClearItemPicker("Select bookmarks", items,
                                    hasCustomBookmarks[0] ? preselected : null,
                                    picked -> {
                                        pickedBookmarks.clear();
                                        if (picked == null) {
                                            hasCustomBookmarks[0] = false;
                                        } else {
                                            for (ClearPickItem p : picked) {
                                                if (p.payload instanceof BookmarkEntity) {
                                                    pickedBookmarks.add((BookmarkEntity) p.payload);
                                                }
                                            }
                                            hasCustomBookmarks[0] = !pickedBookmarks.isEmpty();
                                            if (hasCustomBookmarks[0]) cbs[4].setChecked(true);
                                        }
                                        refreshUi.run();
                                    });
                        });
                    });
                }));

        cbs[0] = cbHistory;
        cbs[1] = cbCache;
        cbs[2] = cbSiteData;
        cbs[3] = cbDownloads;
        cbs[4] = cbBookmarks;
        for (CheckBox cb : cbs) {
            cb.setOnCheckedChangeListener((b, checked) -> refreshUi.run());
        }

        content.addView(summaryCard, cardLp);
        refreshRangeCounts.run();

        // Measure GeckoView cache & site-data disk footprint once per dialog open.
        final android.content.Context appCtx = getApplicationContext();
        PICKER_BUILD_EXEC.execute(() -> {
            final ClearDataScope.DiskUsage usage = ClearDataScope.measureGeckoDiskUsage(appCtx);
            runOnUiThread(() -> {
                if (!dialogOpen[0] || isFinishing() || isDestroyed()) return;
                est.cacheBytes = usage.cacheBytes;
                est.siteDataBytes = usage.siteDataBytes;
                est.diskApproximate = usage.approximate;
                est.diskMeasuring = false;
                refreshUi.run();
            });
        });

        final TextView cancelBtn = button("Cancel", false);
        content.addView(clearBtn);
        content.addView(cancelBtn);

        final Dialog dialog = glassDialog(content);
        dialog.setOnDismissListener(x -> {
            dialogOpen[0] = false;
            activeDialogs.remove(dialog);
        });
        clearBtn.setOnClickListener(v -> {
            final boolean delHistory = cbHistory.isChecked();
            final boolean delCache = cbCache.isChecked();
            final boolean delSiteData = cbSiteData.isChecked();
            final boolean delDownloads = cbDownloads.isChecked();
            final boolean delBookmarks = cbBookmarks.isChecked();

            if (!delHistory && !delCache && !delSiteData && !delDownloads && !delBookmarks) {
                Toast.makeText(this, "Select at least one item", Toast.LENGTH_SHORT).show();
                return;
            }
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            dialog.dismiss();

            final long sinceMs = selectedRange[0].sinceEpochMs(System.currentTimeMillis());

            if (delHistory) {
                if (hasCustomHistory[0] && !pickedHistoryUrls.isEmpty()) {
                    historyStore.removeBatch(new ArrayList<>(pickedHistoryUrls), null);
                } else {
                    historyStore.clearSince(sinceMs, null);
                }
            }
            if (delBookmarks) {
                if (hasCustomBookmarks[0] && !pickedBookmarks.isEmpty()) {
                    bookmarkRepo.deleteBookmarks(new ArrayList<>(pickedBookmarks), () -> {
                        if (!isFinishing() && !isDestroyed()) refreshValues();
                    });
                } else {
                    bookmarkRepo.clearSince(sinceMs, () -> {
                        if (!isFinishing() && !isDestroyed()) refreshValues();
                    });
                }
            }
            if (delDownloads) {
                DownloadEngine.get(this).clearFinishedSince(sinceMs);
            }

            final boolean clearAllSitePerms = delSiteData
                    && selectedRange[0] == ClearDataScope.TimeRange.ALL_TIME;
            long clearFlags = 0L;
            if (delCache) clearFlags |= StorageController.ClearFlags.ALL_CACHES;
            if (delSiteData) {
                clearFlags |= StorageController.ClearFlags.COOKIES
                        | StorageController.ClearFlags.SITE_DATA
                        | StorageController.ClearFlags.AUTH_SESSIONS;
                if (clearAllSitePerms) {
                    clearFlags |= StorageController.ClearFlags.SITE_SETTINGS;
                }
            }
            if (clearFlags != 0L) {
                try {
                    final GeckoRuntime rt = ExtensionManager.ensureRuntime(this);
                    rt.getStorageController().clearData(clearFlags).accept(
                            v2 -> {
                                if (clearAllSitePerms) {
                                    SitePermissionsStore.clearAll(this);
                                }
                                if (isFinishing() || isDestroyed()) return;
                                refreshValues();
                                Toast.makeText(this, "Selected browsing data cleared",
                                        Toast.LENGTH_SHORT).show();
                            },
                            err -> {
                                if (isFinishing() || isDestroyed()) return;
                                refreshValues();
                                Toast.makeText(this, "Could not clear all site data",
                                        Toast.LENGTH_SHORT).show();
                            });
                    return;
                } catch (RuntimeException ignored) {}
            }
            refreshValues();
            Toast.makeText(this, "Selected browsing data cleared", Toast.LENGTH_SHORT).show();
        });
        cancelBtn.setOnClickListener(v -> dialog.dismiss());
    }

    private CheckBox addCheckBoxWithSubtitle(LinearLayout parent, String label, boolean checked,
                                             Consumer<TextView> onSubtitleReady) {
        final LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);

        final CheckBox cb = new CheckBox(this);
        cb.setText(label);
        cb.setTextColor(0xFFFFFFFF);
        cb.setTextSize(14);
        cb.setChecked(checked);
        cb.setPadding(dp(4), dp(6), dp(4), 0);
        row.addView(cb);

        final TextView subtitle = new TextView(this);
        subtitle.setTextColor(0xB3FFFFFF);
        subtitle.setTextSize(11.5f);
        subtitle.setTypeface(BrowserDialogs.interTypeface(this));
        subtitle.setPadding(dp(36), 0, dp(4), dp(4));
        row.addView(subtitle);
        if (onSubtitleReady != null) onSubtitleReady.accept(subtitle);

        parent.addView(row);
        return cb;
    }

    private CheckBox addPickableCheckBoxWithSubtitle(LinearLayout parent, String label, boolean checked,
                                                     Consumer<TextView> onButtonReady,
                                                     Consumer<TextView> onSubtitleReady,
                                                     Runnable onPick) {
        final LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        final LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);

        final CheckBox cb = new CheckBox(this);
        cb.setText(label);
        cb.setTextColor(0xFFFFFFFF);
        cb.setTextSize(14);
        cb.setChecked(checked);
        cb.setPadding(dp(4), dp(6), dp(4), 0);
        left.addView(cb);

        final TextView subtitle = new TextView(this);
        subtitle.setTextColor(0xB3FFFFFF);
        subtitle.setTextSize(11.5f);
        subtitle.setTypeface(BrowserDialogs.interTypeface(this));
        subtitle.setPadding(dp(36), 0, dp(4), dp(4));
        left.addView(subtitle);
        if (onSubtitleReady != null) onSubtitleReady.accept(subtitle);

        row.addView(left, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView chooseBtn = new TextView(this);
        chooseBtn.setText("Choose");
        chooseBtn.setTextColor(0xFF93C5FD);
        chooseBtn.setTextSize(11);
        chooseBtn.setTypeface(BrowserDialogs.interTypeface(this), Typeface.BOLD);
        chooseBtn.setGravity(Gravity.CENTER);
        chooseBtn.setPadding(dp(10), 0, dp(10), 0);
        chooseBtn.setBackgroundResource(R.drawable.bg_chip);
        chooseBtn.setClickable(true);
        chooseBtn.setFocusable(true);
        chooseBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            if (onPick != null) onPick.run();
        });
        final LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(48));
        btnLp.setMarginStart(dp(8));
        row.addView(chooseBtn, btnLp);
        if (onButtonReady != null) onButtonReady.accept(chooseBtn);

        parent.addView(row);
        return cb;
    }

    private static final class ClearPickItem {
        final String key;
        final String title;
        final String subtitle;
        final String lowerTitle;
        final String lowerSubtitle;
        final Object payload;

        ClearPickItem(String key, String title, String subtitle, Object payload) {
            this.key = key;
            this.title = title;
            this.subtitle = subtitle;
            this.lowerTitle = title != null ? title.toLowerCase(Locale.ROOT) : "";
            this.lowerSubtitle = subtitle != null ? subtitle.toLowerCase(Locale.ROOT) : "";
            this.payload = payload;
        }
    }

    private void showClearItemPicker(String title,
                                     List<ClearPickItem> allItems,
                                     Set<String> preselectedKeys,
                                     Consumer<List<ClearPickItem>> onApply) {
        if (isFinishing() || isDestroyed()) return;

        final LinearLayout content = dialogContent(18);

        final LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        final TextView titleView = text(title, 0xFFFFFFFF, 17, true);
        header.addView(titleView, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final TextView countView = text("0 selected", 0xFF93C5FD, 12, true);
        countView.setTypeface(BrowserDialogs.interTypeface(this), Typeface.BOLD);
        header.addView(countView);
        content.addView(header);

        final EditText filterInput = new EditText(this);
        filterInput.setHint("Filter by title or URL...");
        filterInput.setHintTextColor(0x66FFFFFF);
        filterInput.setTextColor(0xFFFFFFFF);
        filterInput.setTextSize(13);
        filterInput.setTypeface(BrowserDialogs.interTypeface(this));
        filterInput.setSingleLine(true);
        filterInput.setBackgroundResource(R.drawable.bg_glass_input);
        filterInput.setPadding(dp(12), dp(8), dp(12), dp(8));
        final LinearLayout.LayoutParams filterLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(40));
        filterLp.topMargin = dp(10);
        content.addView(filterInput, filterLp);

        final LinearLayout quickBar = new LinearLayout(this);
        quickBar.setOrientation(LinearLayout.HORIZONTAL);
        quickBar.setGravity(Gravity.CENTER_VERTICAL);
        final LinearLayout.LayoutParams qbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        qbLp.topMargin = dp(8);
        qbLp.bottomMargin = dp(6);

        final TextView allBtn = text("Select all", 0xFFFFFFFF, 12, true);
        allBtn.setTypeface(BrowserDialogs.interTypeface(this), Typeface.BOLD);
        allBtn.setGravity(Gravity.CENTER);
        allBtn.setBackgroundResource(R.drawable.bg_chip);
        allBtn.setClickable(true);
        allBtn.setFocusable(true);
        final LinearLayout.LayoutParams abLp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        abLp.setMarginEnd(dp(4));
        quickBar.addView(allBtn, abLp);

        final TextView noneBtn = text("Select none", 0xFFFFFFFF, 12, true);
        noneBtn.setTypeface(BrowserDialogs.interTypeface(this), Typeface.BOLD);
        noneBtn.setGravity(Gravity.CENTER);
        noneBtn.setBackgroundResource(R.drawable.bg_chip);
        noneBtn.setClickable(true);
        noneBtn.setFocusable(true);
        final LinearLayout.LayoutParams nbLp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        nbLp.setMarginStart(dp(4));
        quickBar.addView(noneBtn, nbLp);
        content.addView(quickBar, qbLp);

        final Set<String> selectedKeys = new HashSet<>();
        if (preselectedKeys != null) {
            selectedKeys.addAll(preselectedKeys);
        }
        final List<ClearPickItem> visibleItems = new ArrayList<>(allItems);

        final ListView listView = new ListView(this);
        listView.setDivider(new ColorDrawable(0x14FFFFFF));
        listView.setDividerHeight(1);

        final TextView applyBtn = new TextView(this);
        applyBtn.setTextSize(13);
        applyBtn.setTypeface(Typeface.DEFAULT_BOLD);
        applyBtn.setGravity(Gravity.CENTER);
        applyBtn.setBackgroundResource(R.drawable.bg_glass_button);
        applyBtn.setClickable(true);
        applyBtn.setFocusable(true);

        final BaseAdapter adapter = new BaseAdapter() {
            @Override public int getCount() { return visibleItems.size(); }
            @Override public ClearPickItem getItem(int position) { return visibleItems.get(position); }
            @Override public long getItemId(int position) { return position; }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                final LinearLayout row;
                final ImageView check;
                final TextView titleTv;
                final TextView subTv;
                if (convertView instanceof LinearLayout && convertView.getTag() instanceof View[]) {
                    row = (LinearLayout) convertView;
                    final View[] refs = (View[]) convertView.getTag();
                    check = (ImageView) refs[0];
                    titleTv = (TextView) refs[1];
                    subTv = (TextView) refs[2];
                } else {
                    row = new LinearLayout(SettingsActivity.this);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setPadding(dp(10), dp(9), dp(10), dp(9));

                    check = new ImageView(SettingsActivity.this);
                    final LinearLayout.LayoutParams chkLp = new LinearLayout.LayoutParams(dp(20), dp(20));
                    chkLp.setMarginEnd(dp(10));
                    row.addView(check, chkLp);

                    final LinearLayout col = new LinearLayout(SettingsActivity.this);
                    col.setOrientation(LinearLayout.VERTICAL);

                    titleTv = new TextView(SettingsActivity.this);
                    titleTv.setTextColor(0xF5FFFFFF);
                    titleTv.setTextSize(13);
                    titleTv.setTypeface(Typeface.DEFAULT_BOLD);
                    titleTv.setSingleLine(true);
                    titleTv.setEllipsize(TextUtils.TruncateAt.END);
                    col.addView(titleTv);

                    subTv = new TextView(SettingsActivity.this);
                    subTv.setTextColor(0x99FFFFFF);
                    subTv.setTextSize(11);
                    subTv.setTypeface(BrowserDialogs.interTypeface(SettingsActivity.this));
                    subTv.setSingleLine(true);
                    subTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                    col.addView(subTv);

                    row.addView(col, new LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                    row.setTag(new View[]{check, titleTv, subTv});
                }

                final ClearPickItem item = visibleItems.get(position);
                final boolean sel = selectedKeys.contains(item.key);
                check.setImageResource(sel
                        ? R.drawable.ic_check_circle_on
                        : R.drawable.ic_check_circle_off);
                row.setBackgroundResource(sel
                        ? R.drawable.bg_chip_selected
                        : R.drawable.bg_glass_row_selector);
                titleTv.setText(item.title);
                subTv.setText(item.subtitle);
                return row;
            }
        };

        final Runnable refreshHeader = () -> {
            final int count = selectedKeys.size();
            countView.setText(count + " selected");
            applyBtn.setText(count > 0 ? "Apply (" + count + ")" : "Apply");
            applyBtn.setEnabled(count > 0);
            applyBtn.setAlpha(count > 0 ? 1f : 0.4f);
            applyBtn.setTextColor(count > 0 ? 0xFF93C5FD : 0x80FFFFFF);
            adapter.notifyDataSetChanged();
        };

        listView.setAdapter(adapter);
        listView.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= visibleItems.size()) return;
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            final ClearPickItem item = visibleItems.get(position);
            if (!selectedKeys.remove(item.key)) {
                selectedKeys.add(item.key);
            }
            refreshHeader.run();
        });

        final int listH = Math.min(dp(260),
                Math.max(dp(120), DialogFit.visibleBounds(this).height() / 3));
        content.addView(listView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, listH));

        final Handler filterHandler = new Handler(Looper.getMainLooper());
        final Runnable[] pendingFilter = {null};
        final Runnable applyFilter = () -> {
            final CharSequence raw = filterInput.getText();
            final String q = raw == null ? "" : raw.toString().trim().toLowerCase(Locale.ROOT);
            visibleItems.clear();
            for (ClearPickItem item : allItems) {
                if (q.isEmpty()
                        || item.lowerTitle.contains(q)
                        || item.lowerSubtitle.contains(q)) {
                    visibleItems.add(item);
                }
            }
            adapter.notifyDataSetChanged();
        };

        filterInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                if (pendingFilter[0] != null) {
                    filterHandler.removeCallbacks(pendingFilter[0]);
                    pendingFilter[0] = null;
                }
                if (s == null || s.toString().trim().isEmpty()) {
                    applyFilter.run();
                    return;
                }
                final Runnable task = () -> {
                    pendingFilter[0] = null;
                    if (!isFinishing() && !isDestroyed()) {
                        applyFilter.run();
                    }
                };
                pendingFilter[0] = task;
                filterHandler.postDelayed(task, PICKER_FILTER_DEBOUNCE_MS);
            }
        });

        allBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            for (ClearPickItem item : visibleItems) selectedKeys.add(item.key);
            refreshHeader.run();
        });
        noneBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            selectedKeys.clear();
            refreshHeader.run();
        });

        final LinearLayout bottomRow = new LinearLayout(this);
        bottomRow.setOrientation(LinearLayout.HORIZONTAL);
        final LinearLayout.LayoutParams brLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        brLp.topMargin = dp(10);

        final TextView resetRangeBtn = text("Use time range", 0xF5FFFFFF, 13, true);
        resetRangeBtn.setGravity(Gravity.CENTER);
        resetRangeBtn.setBackgroundResource(R.drawable.bg_glass_button);
        resetRangeBtn.setClickable(true);
        resetRangeBtn.setFocusable(true);
        final LinearLayout.LayoutParams rbLp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        rbLp.setMarginEnd(dp(4));
        bottomRow.addView(resetRangeBtn, rbLp);

        final LinearLayout.LayoutParams apLp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        apLp.setMarginStart(dp(4));
        bottomRow.addView(applyBtn, apLp);
        content.addView(bottomRow, brLp);

        refreshHeader.run();
        final Dialog pickerDialog = new Dialog(this);
        pickerDialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        pickerDialog.setContentView(DialogFit.wrapGlassCard(this, content));
        if (pickerDialog.getWindow() != null) {
            pickerDialog.getWindow().setBackgroundDrawable(
                    new ColorDrawable(android.graphics.Color.TRANSPARENT));
            pickerDialog.getWindow().setDimAmount(0.7f);
            pickerDialog.getWindow().setWindowAnimations(R.style.Animation_SpoonGecko_Dialog);
        }
        trackDialog(pickerDialog);
        pickerDialog.setOnDismissListener(x -> {
            if (pendingFilter[0] != null) {
                filterHandler.removeCallbacks(pendingFilter[0]);
                pendingFilter[0] = null;
            }
            activeDialogs.remove(pickerDialog);
        });
        DialogFit.fitAndFollow(this, pickerDialog, 0.9f, 0f, null);
        pickerDialog.show();
        resetRangeBtn.setOnClickListener(v -> {
            pickerDialog.dismiss();
            if (onApply != null) onApply.accept(null);
        });
        applyBtn.setOnClickListener(v -> {
            if (selectedKeys.isEmpty()) return;
            final List<ClearPickItem> chosen = new ArrayList<>();
            for (ClearPickItem item : allItems) {
                if (selectedKeys.contains(item.key)) chosen.add(item);
            }
            pickerDialog.dismiss();
            if (onApply != null) onApply.accept(chosen);
        });
    }

    // ------------------------------------------------------------------
    // External navigation helpers
    // ------------------------------------------------------------------

    private void openUrlInBrowser(String url) {
        openHistoryUrl(url, null);
    }

    private void openHistoryUrl(String url, String openMode) {
        if (url == null || url.trim().isEmpty()) return;
        final String trimmed = url.trim();
        final MainActivity target = MainActivity.findWindowById(sourceWindowId);
        if (target != null) {
            target.openFromSettings(trimmed, openMode);
            finish();
            return;
        }
        final String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            final Intent intent = MainActivity.markInternalIntent(new Intent(this, MainActivity.class)
                    .setAction(Intent.ACTION_VIEW)
                    .setData(Uri.parse(trimmed))
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
            if (openMode != null) {
                intent.putExtra(MainActivity.EXTRA_OPEN_MODE, openMode);
            }
            startActivity(intent);
            finish();
        } else if (ExtensionManager.isAllowedExtensionTabUrl(trimmed, true)) {
            final Intent intent = MainActivity.markInternalIntent(new Intent(this, MainActivity.class)
                    .putExtra(MainActivity.EXTRA_INITIAL_URL, trimmed)
                    .putExtra(MainActivity.EXTRA_OPEN_MODE, MainActivity.OPEN_MODE_NEW_TAB)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
            startActivity(intent);
            finish();
        }
    }

    private void openUrlInNewWindow(boolean incognito, String url) {
        if (url == null || url.trim().isEmpty()) return;
        final String trimmed = url.trim();
        final String lower = trimmed.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            openHistoryUrl(trimmed, MainActivity.OPEN_MODE_NEW_TAB);
            return;
        }
        final Intent intent = MainActivity.markInternalIntent(
                new Intent(this, BrowserWindowActivity.class));
        intent.putExtra(MainActivity.EXTRA_START_PRIVATE, incognito);
        intent.putExtra(MainActivity.EXTRA_INITIAL_URL, trimmed);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                | Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT);
        try {
            startActivity(intent);
            finish();
        } catch (RuntimeException e) {
            Toast.makeText(this, "Couldn't open a new window", Toast.LENGTH_SHORT).show();
        }
    }

    private void openAppPermissions() {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null)));
        } catch (Exception e) {
            Toast.makeText(this, "Could not open Android app settings", Toast.LENGTH_SHORT).show();
        }
    }

    // ------------------------------------------------------------------
    // Glass dialog helpers
    // ------------------------------------------------------------------

    private void trackDialog(Dialog d) {
        activeDialogs.add(d);
        d.setOnDismissListener(x -> activeDialogs.remove(d));
    }

    private LinearLayout dialogContent(int padDp) {
        final LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        final int pad = dp(Math.max(0, padDp - 6));
        content.setPadding(pad, pad, pad, dp(6));
        return content;
    }

    private TextView text(String s, int color, float sizeSp, boolean bold) {
        final TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(color);
        t.setTextSize(sizeSp);
        if (bold) t.setTypeface(t.getTypeface(), Typeface.BOLD);
        return t;
    }

    private TextView button(String label, boolean red) {
        final TextView b = text(label, red ? 0xFFFF5E54 : 0xF5FFFFFF, 13, true);
        b.setGravity(Gravity.CENTER);
        b.setBackgroundResource(red ? R.drawable.bg_glass_button_red : R.drawable.bg_glass_button);
        b.setClickable(true);
        b.setFocusable(true);
        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        lp.topMargin = dp(6);
        b.setLayoutParams(lp);
        return b;
    }

    private Dialog glassDialog(View content) {
        final Dialog dialog = BrowserDialogs.createGlassDialog(this, content, true, 0.90f);
        trackDialog(dialog);
        dialog.show();
        return dialog;
    }

    private int dp(int v) {
        return BrowserDialogs.dp(this, v);
    }
}
