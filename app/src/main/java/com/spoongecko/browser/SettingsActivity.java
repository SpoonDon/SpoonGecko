package com.spoongecko.browser;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.format.DateFormat;
import android.view.HapticFeedbackConstants;
import android.view.TouchDelegate;
import android.view.View;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.mozilla.geckoview.GeckoSession;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Consolidated Browser Settings screen housing Search, Display, Translation,
 * Extensions, Downloads, Privacy/Security, Library access, and Clear Browsing Data.
 */
public class SettingsActivity extends Activity {

    static final int RESULT_RETURN_TO_BROWSER = RESULT_FIRST_USER + 1;
    private static final int REQ_EXTENSIONS = 4401;
    private static final String REPO_URL = "https://github.com/SpoonDon/SpoonGecko";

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
    private TextView valPasswords;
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
    private SettingsPickers settingsPickers;
    private ClearBrowsingDataDialog clearBrowsingDataDialog;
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
        final SettingsPickers.Host dialogHost = new SettingsPickers.Host() {
            @Override public void trackDialog(Dialog dialog) {
                SettingsActivity.this.trackDialog(dialog);
            }
            @Override public void untrackDialog(Dialog dialog) {
                activeDialogs.remove(dialog);
            }
            @Override public void refreshValues() {
                SettingsActivity.this.refreshValues();
            }
            @Override public void openAppPermissions() {
                SettingsActivity.this.openAppPermissions();
            }
        };
        settingsPickers = new SettingsPickers(this, dialogHost);
        clearBrowsingDataDialog = new ClearBrowsingDataDialog(
                this, historyStore, bookmarkRepo, dialogHost);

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
        valPasswords = findViewById(R.id.val_passwords);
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
        findViewById(R.id.row_search_engine).setOnClickListener(v -> settingsPickers.pickSearchEngine());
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
        findViewById(R.id.row_external_links).setOnClickListener(v -> settingsPickers.pickExternalLinksMode());
        findViewById(R.id.row_ram_persistence).setOnClickListener(v -> settingsPickers.pickRamPersistenceMode());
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

        findViewById(R.id.row_autoplay).setOnClickListener(v -> settingsPickers.pickAutoplayPolicy());
        findViewById(R.id.row_tracking).setOnClickListener(v -> settingsPickers.pickTrackingLevel());
        findViewById(R.id.row_doh).setOnClickListener(v -> settingsPickers.showDnsSettingsDialog());
        wireSwitchRow(R.id.row_https_only, switchHttpsOnly, enabled ->
                BrowserSettings.setHttpsOnlyMode(this, enabled));
        findViewById(R.id.row_site_permissions).setOnClickListener(v ->
                siteSettingsDialogs.showAllSitesManager(this::refreshValues));
        wireSwitchRow(R.id.row_lock_incognito, switchLockIncognito, this::onLockIncognitoToggled);
        findViewById(R.id.row_passwords).setOnClickListener(v ->
                startActivity(new Intent(this, PasswordsActivity.class)));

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
        findViewById(R.id.row_clear_data).setOnClickListener(v -> clearBrowsingDataDialog.show());

        valOemRamPersistence = findViewById(R.id.val_oem_ram_persistence);
        findViewById(R.id.row_app_permissions).setOnClickListener(v -> openAppPermissions());
        findViewById(R.id.row_oem_ram_persistence).setOnClickListener(v -> settingsPickers.showOemRamPersistenceDialog());
        findViewById(R.id.row_app_update_check).setOnClickListener(v -> checkForAppUpdate());
        findViewById(R.id.row_app_update_interval).setOnClickListener(v -> settingsPickers.pickAppUpdateInterval());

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
        refreshPasswordsSummary();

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

    private void refreshPasswordsSummary() {
        if (valPasswords == null) return;
        final boolean saveOn = BrowserSettings.isPasswordSaveEnabled(this);
        final boolean fillOn = BrowserSettings.isPasswordAutofillEnabled(this);
        PasswordVaultRepository.getInstance(this).countAllAsync(res -> runOnUiThread(() -> {
            if (isFinishing() || isDestroyed() || valPasswords == null) return;
            final int count = res.isOk() && res.value != null ? res.value : 0;
            if (!saveOn && !fillOn) {
                valPasswords.setText(count == 0
                        ? getString(R.string.settings_passwords_summary_off)
                        : getString(R.string.settings_passwords_summary_count_off, count));
            } else {
                final String mode = saveOn && fillOn ? "Save & autofill on"
                        : (saveOn ? "Save on" : "Autofill on");
                valPasswords.setText(getString(R.string.settings_passwords_summary_on, mode, count));
            }
        }));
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
    // App update check
    // ------------------------------------------------------------------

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

    private int dp(int v) {
        return BrowserDialogs.dp(this, v);
    }
}
