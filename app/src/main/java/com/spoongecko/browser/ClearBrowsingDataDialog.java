package com.spoongecko.browser;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.BaseAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.StorageController;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Interactive "Clear browsing data" dialog with time-range counts, disk footprint
 * measurement, and custom item pickers for history and bookmarks.
 */
final class ClearBrowsingDataDialog {

    private static final long PICKER_FILTER_DEBOUNCE_MS = 150L;
    private static final ExecutorService PICKER_BUILD_EXEC = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "spoongecko-settings-bg");
        t.setDaemon(true);
        return t;
    });

    private final Activity activity;
    private final HistoryStore historyStore;
    private final BookmarkRepository bookmarkRepo;
    private final SettingsPickers.Host host;

    ClearBrowsingDataDialog(Activity activity,
                            HistoryStore historyStore,
                            BookmarkRepository bookmarkRepo,
                            SettingsPickers.Host host) {
        this.activity = activity;
        this.historyStore = historyStore;
        this.bookmarkRepo = bookmarkRepo;
        this.host = host;
    }

    private boolean isActivityGone() {
        return activity.isFinishing() || activity.isDestroyed();
    }

    void show() {
        final LinearLayout content = SettingsPickers.dialogContent(activity, 20);
        content.addView(SettingsPickers.text(activity, "Clear browsing data", 0xFFFFFFFF, 17, true));
        final TextView sub = SettingsPickers.text(activity,
                "Choose a time range, data types, or specific items.", 0x99FFFFFF, 12, false);
        sub.setTypeface(BrowserDialogs.interTypeface(activity));
        sub.setPadding(0, dp(4), 0, dp(10));
        content.addView(sub);

        final TextView rangeLabel = SettingsPickers.text(activity, "TIME RANGE", 0x80FFFFFF, 11, true);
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
        est.siteRuleCount = SitePermissionsStore.countConfiguredHostsFast(activity);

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

        final TextView clearBtn = SettingsPickers.button(activity, "Clear (1 hour)", true);
        final TextView[] subViews = new TextView[5];
        final TextView[] pickHistoryBtn = new TextView[1];
        final TextView[] pickBookmarksBtn = new TextView[1];
        final CheckBox[] cbs = new CheckBox[5];

        // Glass summary card above action buttons
        final LinearLayout summaryCard = new LinearLayout(activity);
        summaryCard.setOrientation(LinearLayout.VERTICAL);
        summaryCard.setBackgroundResource(R.drawable.bg_chip);
        summaryCard.setPadding(dp(12), dp(10), dp(12), dp(10));
        final LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.topMargin = dp(10);
        cardLp.bottomMargin = dp(4);

        final LinearLayout summaryHeader = new LinearLayout(activity);
        summaryHeader.setOrientation(LinearLayout.HORIZONTAL);
        summaryHeader.setGravity(Gravity.CENTER_VERTICAL);
        final TextView summaryTitle = SettingsPickers.text(activity, "TO BE REMOVED", 0x99FFFFFF, 10.5f, true);
        summaryTitle.setLetterSpacing(0.06f);
        summaryHeader.addView(summaryTitle, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final TextView summaryTotal = SettingsPickers.text(activity, "", 0xFFFF9F9A, 12, true);
        summaryTotal.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
        summaryHeader.addView(summaryTotal);
        summaryCard.addView(summaryHeader);

        final TextView summaryBody = SettingsPickers.text(activity, "Calculating...", 0xE6FFFFFF, 12.5f, false);
        summaryBody.setTypeface(BrowserDialogs.interTypeface(activity));
        summaryBody.setLineSpacing(0f, 1.2f);
        summaryBody.setPadding(0, dp(3), 0, 0);
        summaryCard.addView(summaryBody);

        final TextView engineNote = SettingsPickers.text(activity,
                "Cache and cookies clear across all time. Site rules only clear on All time.",
                0x80FFFFFF, 11, false);
        engineNote.setTypeface(BrowserDialogs.interTypeface(activity));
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
            rangeDownloadCount[0] = DownloadEngine.get(activity).countFinishedSince(sinceMs);
            rangeHistoryLoading[0] = true;
            rangeBookmarkLoading[0] = true;
            refreshUi.run();

            historyStore.countSinceAsync(sinceMs, count -> {
                if (!dialogOpen[0] || gen != rangeCountGen[0] || isActivityGone()) return;
                rangeHistoryPages[0] = count.pages;
                rangeHistoryVisits[0] = count.visits;
                rangeHistoryLoading[0] = false;
                refreshUi.run();
            });
            bookmarkRepo.countSinceAsync(sinceMs, count -> {
                if (!dialogOpen[0] || gen != rangeCountGen[0] || isActivityGone()) return;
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
                if (!dialogOpen[0] || gen != pickedHistoryGen[0] || isActivityGone()) return;
                pickedHistoryVisits[0] = visits != null ? visits : pickedHistoryUrls.size();
                pickedHistoryLoading[0] = false;
                refreshUi.run();
            });
        };

        final LinearLayout rangeGrid = ClearDataScope.buildTimeRangeGrid(
                activity, selectedRange[0], range -> {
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
                    if (isActivityGone()) return;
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
                        Toast.makeText(activity, "No history items to choose", Toast.LENGTH_SHORT).show();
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
                    if (isActivityGone()) return;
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
                        activity.runOnUiThread(() -> {
                            if (isActivityGone()) return;
                            if (items.isEmpty()) {
                                Toast.makeText(activity, "No bookmarks to choose", Toast.LENGTH_SHORT).show();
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
        final Context appCtx = activity.getApplicationContext();
        PICKER_BUILD_EXEC.execute(() -> {
            final ClearDataScope.DiskUsage usage = ClearDataScope.measureGeckoDiskUsage(appCtx);
            activity.runOnUiThread(() -> {
                if (!dialogOpen[0] || isActivityGone()) return;
                est.cacheBytes = usage.cacheBytes;
                est.siteDataBytes = usage.siteDataBytes;
                est.diskApproximate = usage.approximate;
                est.diskMeasuring = false;
                refreshUi.run();
            });
        });

        final TextView cancelBtn = SettingsPickers.button(activity, "Cancel", false);
        content.addView(clearBtn);
        content.addView(cancelBtn);

        final Dialog dialog = SettingsPickers.glassDialog(activity, host, content);
        dialog.setOnDismissListener(x -> {
            dialogOpen[0] = false;
            host.untrackDialog(dialog);
        });
        clearBtn.setOnClickListener(v -> {
            final boolean delHistory = cbHistory.isChecked();
            final boolean delCache = cbCache.isChecked();
            final boolean delSiteData = cbSiteData.isChecked();
            final boolean delDownloads = cbDownloads.isChecked();
            final boolean delBookmarks = cbBookmarks.isChecked();

            if (!delHistory && !delCache && !delSiteData && !delDownloads && !delBookmarks) {
                Toast.makeText(activity, "Select at least one item", Toast.LENGTH_SHORT).show();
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
                        if (!isActivityGone()) host.refreshValues();
                    });
                } else {
                    bookmarkRepo.clearSince(sinceMs, () -> {
                        if (!isActivityGone()) host.refreshValues();
                    });
                }
            }
            if (delDownloads) {
                DownloadEngine.get(activity).clearFinishedSince(sinceMs);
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
                    final GeckoRuntime rt = ExtensionManager.ensureRuntime(activity);
                    rt.getStorageController().clearData(clearFlags).accept(
                            v2 -> {
                                if (clearAllSitePerms) {
                                    SitePermissionsStore.clearAll(activity);
                                }
                                if (isActivityGone()) return;
                                host.refreshValues();
                                Toast.makeText(activity, "Selected browsing data cleared",
                                        Toast.LENGTH_SHORT).show();
                            },
                            err -> {
                                if (isActivityGone()) return;
                                host.refreshValues();
                                Toast.makeText(activity, "Could not clear all site data",
                                        Toast.LENGTH_SHORT).show();
                            });
                    return;
                } catch (RuntimeException ignored) {}
            }
            host.refreshValues();
            Toast.makeText(activity, "Selected browsing data cleared", Toast.LENGTH_SHORT).show();
        });
        cancelBtn.setOnClickListener(v -> dialog.dismiss());
    }

    private CheckBox addCheckBoxWithSubtitle(LinearLayout parent, String label, boolean checked,
                                             Consumer<TextView> onSubtitleReady) {
        final LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.VERTICAL);

        final CheckBox cb = new CheckBox(activity);
        cb.setText(label);
        cb.setTextColor(0xFFFFFFFF);
        cb.setTextSize(14);
        cb.setChecked(checked);
        cb.setPadding(dp(4), dp(6), dp(4), 0);
        row.addView(cb);

        final TextView subtitle = new TextView(activity);
        subtitle.setTextColor(0xB3FFFFFF);
        subtitle.setTextSize(11.5f);
        subtitle.setTypeface(BrowserDialogs.interTypeface(activity));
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
        final LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        final LinearLayout left = new LinearLayout(activity);
        left.setOrientation(LinearLayout.VERTICAL);

        final CheckBox cb = new CheckBox(activity);
        cb.setText(label);
        cb.setTextColor(0xFFFFFFFF);
        cb.setTextSize(14);
        cb.setChecked(checked);
        cb.setPadding(dp(4), dp(6), dp(4), 0);
        left.addView(cb);

        final TextView subtitle = new TextView(activity);
        subtitle.setTextColor(0xB3FFFFFF);
        subtitle.setTextSize(11.5f);
        subtitle.setTypeface(BrowserDialogs.interTypeface(activity));
        subtitle.setPadding(dp(36), 0, dp(4), dp(4));
        left.addView(subtitle);
        if (onSubtitleReady != null) onSubtitleReady.accept(subtitle);

        row.addView(left, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView chooseBtn = new TextView(activity);
        chooseBtn.setText("Choose");
        chooseBtn.setTextColor(0xFF93C5FD);
        chooseBtn.setTextSize(11);
        chooseBtn.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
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
        if (isActivityGone()) return;

        final LinearLayout content = SettingsPickers.dialogContent(activity, 18);

        final LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        final TextView titleView = SettingsPickers.text(activity, title, 0xFFFFFFFF, 17, true);
        header.addView(titleView, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final TextView countView = SettingsPickers.text(activity, "0 selected", 0xFF93C5FD, 12, true);
        countView.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
        header.addView(countView);
        content.addView(header);

        final EditText filterInput = new EditText(activity);
        filterInput.setHint("Filter by title or URL...");
        filterInput.setHintTextColor(0x66FFFFFF);
        filterInput.setTextColor(0xFFFFFFFF);
        filterInput.setTextSize(13);
        filterInput.setTypeface(BrowserDialogs.interTypeface(activity));
        filterInput.setSingleLine(true);
        filterInput.setBackgroundResource(R.drawable.bg_glass_input);
        filterInput.setPadding(dp(12), dp(8), dp(12), dp(8));
        final LinearLayout.LayoutParams filterLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(40));
        filterLp.topMargin = dp(10);
        content.addView(filterInput, filterLp);

        final LinearLayout quickBar = new LinearLayout(activity);
        quickBar.setOrientation(LinearLayout.HORIZONTAL);
        quickBar.setGravity(Gravity.CENTER_VERTICAL);
        final LinearLayout.LayoutParams qbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        qbLp.topMargin = dp(8);
        qbLp.bottomMargin = dp(6);

        final TextView allBtn = SettingsPickers.text(activity, "Select all", 0xFFFFFFFF, 12, true);
        allBtn.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
        allBtn.setGravity(Gravity.CENTER);
        allBtn.setBackgroundResource(R.drawable.bg_chip);
        allBtn.setClickable(true);
        allBtn.setFocusable(true);
        final LinearLayout.LayoutParams abLp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        abLp.setMarginEnd(dp(4));
        quickBar.addView(allBtn, abLp);

        final TextView noneBtn = SettingsPickers.text(activity, "Select none", 0xFFFFFFFF, 12, true);
        noneBtn.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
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

        final ListView listView = new ListView(activity);
        listView.setDivider(new ColorDrawable(0x14FFFFFF));
        listView.setDividerHeight(1);

        final TextView applyBtn = new TextView(activity);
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
                    row = new LinearLayout(activity);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setPadding(dp(10), dp(9), dp(10), dp(9));

                    check = new ImageView(activity);
                    final LinearLayout.LayoutParams chkLp = new LinearLayout.LayoutParams(dp(20), dp(20));
                    chkLp.setMarginEnd(dp(10));
                    row.addView(check, chkLp);

                    final LinearLayout col = new LinearLayout(activity);
                    col.setOrientation(LinearLayout.VERTICAL);

                    titleTv = new TextView(activity);
                    titleTv.setTextColor(0xF5FFFFFF);
                    titleTv.setTextSize(13);
                    titleTv.setTypeface(Typeface.DEFAULT_BOLD);
                    titleTv.setSingleLine(true);
                    titleTv.setEllipsize(TextUtils.TruncateAt.END);
                    col.addView(titleTv);

                    subTv = new TextView(activity);
                    subTv.setTextColor(0x99FFFFFF);
                    subTv.setTextSize(11);
                    subTv.setTypeface(BrowserDialogs.interTypeface(activity));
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
                Math.max(dp(120), DialogFit.visibleBounds(activity).height() / 3));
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
                    if (!isActivityGone()) {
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

        final LinearLayout bottomRow = new LinearLayout(activity);
        bottomRow.setOrientation(LinearLayout.HORIZONTAL);
        final LinearLayout.LayoutParams brLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        brLp.topMargin = dp(10);

        final TextView resetRangeBtn = SettingsPickers.text(activity, "Use time range", 0xF5FFFFFF, 13, true);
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
        final Dialog pickerDialog = new Dialog(activity);
        pickerDialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        pickerDialog.setContentView(DialogFit.wrapGlassCard(activity, content));
        if (pickerDialog.getWindow() != null) {
            pickerDialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            pickerDialog.getWindow().setDimAmount(0.7f);
            pickerDialog.getWindow().setWindowAnimations(R.style.Animation_SpoonGecko_Dialog);
        }
        host.trackDialog(pickerDialog);
        pickerDialog.setOnDismissListener(x -> {
            if (pendingFilter[0] != null) {
                filterHandler.removeCallbacks(pendingFilter[0]);
                pendingFilter[0] = null;
            }
            host.untrackDialog(pickerDialog);
        });
        DialogFit.fitAndFollow(activity, pickerDialog, 0.9f, 0f, null);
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

    private int dp(int v) {
        return SettingsPickers.dp(activity, v);
    }
}
