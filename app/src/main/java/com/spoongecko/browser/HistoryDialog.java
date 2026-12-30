package com.spoongecko.browser;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

/**
 * [HISTORY] The history dialog, with a choice of order:
 *
 *  - Newest: latest visit first, with a heading per day and the time of each visit.
 *  - Oldest: earliest visit first, same layout.
 *  - Site:   grouped by site, A to Z, with the date and time of each visit.
 *
 * The chosen order is remembered. It looks like the other dialogs (BrowserDialogs.showHistory,
 * which is no longer used, is left in place) and keeps their behaviour: tap a page to open it,
 * "Clear" deletes the history, "Close" leaves it alone.
 *
 * Every page line has a small X that removes just that page from the history (see
 * HistoryStore.remove). It is gone from the list at once and the list stays where it was.
 */
final class HistoryDialog {

    private static final String TAG = "SpoonGecko";
    /** Pages loaded per list. The old dialog showed the latest 100; this is enough to sort. */
    private static final int LIMIT = 1000;
    private static final int LIST_MAX_DP = 360;
    /** The list never gets shorter than this, however small the window becomes. */
    private static final int LIST_MIN_DP = 96;
    /**
     * Height of everything in the dialog except the list (title, order chips, buttons, padding),
     * with some room for a larger font. Subtracted from the window height to find how tall the
     * list may be.
     */
    private static final int CHROME_DP = 262;
    /** The dialog is this fraction of the app window's width, and of its height at most. */
    private static final float WIDTH_FRACTION = 0.9f;
    private static final float HEIGHT_FRACTION = 0.92f;
    private static final String PREFS_NAME = "spoongecko_prefs";
    private static final String PREF_SORT = "history_sort";

    interface Actions {
        void onOpenDefault(String url);
        void onOpenInNewTab(String url);
        void onOpenInNewIncognitoTab(String url);
        void onOpenInNewWindow(String url);
        void onOpenInNewIncognitoWindow(String url);
    }

    private final Activity activity;
    private final HistoryStore history;
    private Runnable onBookmarksChanged;
    private Dialog dialog;
    private Dialog contextDialog;
    private Dialog clearDialog;

    /**
     * [RESIZE] Watches the app window while the dialog is open (see followWindowSize). The
     * dialog is a window of its own: when the app window changes size (split screen, a resized
     * freeform window, fold/unfold, rotation) Android does not resize it, so its size, worked
     * out once when it opened, had to be worked out again.
     */
    private View.OnLayoutChangeListener windowWatcher;
    private boolean refitQueued;

    HistoryDialog(Activity activity, HistoryStore history) {
        this.activity = activity;
        this.history = history;
    }

    void setOnBookmarksChanged(Runnable onBookmarksChanged) {
        this.onBookmarksChanged = onBookmarksChanged;
    }

    void show(final Consumer<String> onNavigate) {
        show(new Actions() {
            @Override public void onOpenDefault(String url) {
                if (onNavigate != null) onNavigate.accept(url);
            }
            @Override public void onOpenInNewTab(String url) {
                if (onNavigate != null) onNavigate.accept(url);
            }
            @Override public void onOpenInNewIncognitoTab(String url) {
                if (onNavigate != null) onNavigate.accept(url);
            }
            @Override public void onOpenInNewWindow(String url) {
                if (onNavigate != null) onNavigate.accept(url);
            }
            @Override public void onOpenInNewIncognitoWindow(String url) {
                if (onNavigate != null) onNavigate.accept(url);
            }
        });
    }

    void show(final Actions actions) {
        if (activity.isFinishing() || activity.isDestroyed() || actions == null) return;
        if (dialog != null) return;

        final Dialog d = new Dialog(activity);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        d.setContentView(R.layout.dialog_history);
        final Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setDimAmount(0.7f);
            w.setWindowAnimations(R.style.Animation_SpoonGecko_Dialog);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
                        | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
            } else {
                setLegacyAdjustResize(w);
            }
            w.setLayout(dialogWidthPx(), WindowManager.LayoutParams.WRAP_CONTENT);
        }

        final ListView list = d.findViewById(R.id.dlg_list);
        MotionPolish.smoothScrollFriction(list);
        final TextView empty = d.findViewById(R.id.dlg_empty);
        final TextView selectBtn = d.findViewById(R.id.btn_history_select);
        final View searchBar = d.findViewById(R.id.history_search_bar);
        final EditText searchInput = searchBar != null ? searchBar.findViewById(R.id.search_input) : null;
        final ImageButton searchClear = searchBar != null ? searchBar.findViewById(R.id.search_clear) : null;
        if (searchInput != null) {
            searchInput.setHint(R.string.hint_search_history);
        }
        final View sortBar = d.findViewById(R.id.history_sort_bar);
        final View selectionBar = d.findViewById(R.id.history_selection_bar);
        final TextView selectionCount = d.findViewById(R.id.history_selection_count);
        final TextView selectAllBtn = d.findViewById(R.id.btn_history_select_all);
        final TextView selectNoneBtn = d.findViewById(R.id.btn_history_select_none);
        final TextView neg = d.findViewById(R.id.dlg_negative);
        final TextView pos = d.findViewById(R.id.dlg_positive);
        final TextView[] chips = {
                d.findViewById(R.id.sort_newest),
                d.findViewById(R.id.sort_oldest),
                d.findViewById(R.id.sort_site)
        };
        final HistoryRows.Mode[] modes = HistoryRows.Mode.values();   // same order as the chips
        final HistoryRows.Mode[] current = {readMode()};

        // Pages removed from this dialog. The delete is written on the history's write thread, so
        // a list that is read again straight away (another order chosen, another page removed)
        // could still see them; this set keeps them out until the database has caught up.
        final Set<String> removed = new HashSet<>();
        final boolean[] selectionMode = {false};
        final Set<String> selectedUrls = new HashSet<>();
        final String[] searchQuery = {""};
        final boolean[] hasAnyHistory = {false};
        final boolean[] suppressSearch = {false};
        final Handler searchHandler = new Handler(Looper.getMainLooper());

        final RowAdapter adapter = new RowAdapter();
        list.setAdapter(adapter);
        final int[] loadGen = {0};
        final boolean[] shownOnce = {false};
        final boolean[] clearingAll = {false};

        final Runnable refreshControls = () -> {
            final boolean hasItems = adapter.getCount() > 0;
            if (!hasItems && selectionMode[0]) {
                selectionMode[0] = false;
                selectedUrls.clear();
            }
            final boolean sel = selectionMode[0];
            sortBar.setVisibility(sel ? View.GONE : View.VISIBLE);
            selectionBar.setVisibility(sel ? View.VISIBLE : View.GONE);
            selectBtn.setVisibility(hasItems ? View.VISIBLE : View.GONE);
            selectBtn.setText(sel ? activity.getString(R.string.action_done) : "Select");
            selectBtn.setBackgroundResource(sel ? R.drawable.bg_chip_selected : R.drawable.bg_chip);

            if (sel) {
                final int count = selectedUrls.size();
                selectionCount.setText(count + " selected");
                neg.setText("Cancel");
                pos.setText(count > 0 ? "Delete (" + count + ")" : "Delete");
                pos.setEnabled(count > 0);
                pos.setAlpha(count > 0 ? 1f : 0.4f);
            } else {
                neg.setText("Close");
                pos.setText("Clear");
                pos.setEnabled(hasItems);
                pos.setAlpha(hasItems ? 1f : 0.4f);
            }
            adapter.setSelectionState(sel, selectedUrls);
        };

        final Runnable updateEmptyState = () -> {
            final boolean none = adapter.getCount() == 0;
            final boolean searching = !searchQuery[0].trim().isEmpty();
            if (!searching && none) {
                hasAnyHistory[0] = false;
            }
            empty.setText(searching ? R.string.history_no_matches : R.string.history_empty);
            empty.setVisibility(none ? View.VISIBLE : View.GONE);
            list.setVisibility(none ? View.GONE : View.VISIBLE);
            if (searchBar != null) {
                searchBar.setVisibility((hasAnyHistory[0] || searching) ? View.VISIBLE : View.GONE);
            }
            if (!none) {
                fitListHeight(list, adapter);
            }
            refreshControls.run();
        };

        final Runnable load = () -> {
            final HistoryRows.Mode targetMode = current[0];
            final String activeQuery = searchQuery[0];
            final boolean searching = !activeQuery.trim().isEmpty();
            if (clearingAll[0]) {
                return;
            }
            final int token = ++loadGen[0];
            updateChips(targetMode, modes, chips);
            history.loadRowsAsync(targetMode, activeQuery, LIMIT, new HashSet<>(removed),
                    ZoneId.systemDefault(), Locale.getDefault(), rows -> {
                        if (activity.isFinishing() || activity.isDestroyed()) {
                            if (dialog == d) dialog = null;
                            return;
                        }
                        if (token != loadGen[0] || dialog != d) {
                            return;
                        }
                        if (!searching) {
                            hasAnyHistory[0] = !rows.isEmpty();
                        }
                        adapter.set(rows);
                        if (selectionMode[0]) {
                            final Set<String> visibleUrls = new HashSet<>();
                            for (HistoryRows.Row r : rows) {
                                if (r != null && !r.isHeader() && r.entry != null && r.entry.url != null) {
                                    visibleUrls.add(r.entry.url);
                                }
                            }
                            selectedUrls.retainAll(visibleUrls);
                        }
                        updateEmptyState.run();
                        if (!rows.isEmpty()) {
                            list.setSelection(0);
                        }
                        if (!shownOnce[0]) {
                            shownOnce[0] = true;
                            try {
                                d.show();
                                followWindowSize(d, list, adapter);
                            } catch (WindowManager.BadTokenException ignored) {
                                if (dialog == d) dialog = null;
                            }
                        }
                    });
        };

        final Runnable debouncedLoad = load::run;
        if (searchInput != null) {
            searchInput.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
                @Override public void afterTextChanged(Editable s) {
                    if (suppressSearch[0]) return;
                    searchQuery[0] = s == null ? "" : s.toString();
                    if (searchClear != null) {
                        searchClear.setVisibility(searchQuery[0].isEmpty() ? View.GONE : View.VISIBLE);
                    }
                    searchHandler.removeCallbacks(debouncedLoad);
                    if (searchQuery[0].trim().isEmpty()) {
                        load.run();
                    } else {
                        searchHandler.postDelayed(debouncedLoad, 150L);
                    }
                }
            });
            searchInput.setOnEditorActionListener((v, actionId, event) -> {
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    searchHandler.removeCallbacks(debouncedLoad);
                    load.run();
                    final InputMethodManager imm = (InputMethodManager)
                            activity.getSystemService(Context.INPUT_METHOD_SERVICE);
                    if (imm != null) {
                        imm.hideSoftInputFromWindow(v.getWindowToken(), 0);
                    }
                    return true;
                }
                return false;
            });
        }
        if (searchClear != null && searchInput != null) {
            searchClear.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                searchInput.setText("");
                searchInput.requestFocus();
            });
        }

        for (int i = 0; i < chips.length; i++) {
            final HistoryRows.Mode m = modes[i];
            chips[i].setOnClickListener(v -> {
                if (current[0] == m) return;
                current[0] = m;
                saveMode(m);
                load.run();
            });
        }

        selectBtn.setOnClickListener(v -> {
            if (adapter.getCount() == 0) return;
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            selectionMode[0] = !selectionMode[0];
            if (!selectionMode[0]) selectedUrls.clear();
            refreshControls.run();
        });

        selectAllBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            for (int i = 0; i < adapter.getCount(); i++) {
                final HistoryRows.Row r = adapter.getItem(i);
                if (r != null && !r.isHeader() && r.entry != null && r.entry.url != null) {
                    selectedUrls.add(r.entry.url);
                }
            }
            refreshControls.run();
        });

        selectNoneBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            selectedUrls.clear();
            refreshControls.run();
        });

        final Consumer<HistoryStore.Entry> handleRowTap = entry -> {
            if (entry == null || entry.url == null || entry.url.trim().isEmpty()) return;
            if (selectionMode[0]) {
                if (!selectedUrls.remove(entry.url)) {
                    selectedUrls.add(entry.url);
                }
                refreshControls.run();
            } else {
                if (!HistoryRepository.isTrackableUrl(entry.url, null)) {
                    Toast.makeText(activity, "Blocked unsafe URL", Toast.LENGTH_SHORT).show();
                    return;
                }
                actions.onOpenDefault(entry.url);
                d.dismiss();
            }
        };

        final Consumer<HistoryStore.Entry> enterSelectionFor = entry -> {
            selectionMode[0] = true;
            selectedUrls.clear();
            if (entry != null && entry.url != null) {
                selectedUrls.add(entry.url);
            }
            refreshControls.run();
        };

        adapter.setOnOpen(handleRowTap);
        adapter.setOnLongPress(entry -> {
            if (entry == null || entry.url == null || entry.url.trim().isEmpty()) return;
            if (selectionMode[0]) {
                handleRowTap.accept(entry);
            } else {
                showItemActionsDialog(d, entry, actions, () -> enterSelectionFor.accept(entry));
            }
        });

        list.setOnItemClickListener((parent, view, position, id) -> {
            final HistoryRows.Row row = adapter.getItem(position);
            if (row == null || row.entry == null) return;       // a section heading
            handleRowTap.accept(row.entry);
        });

        list.setOnItemLongClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= adapter.getCount()) return false;
            final HistoryRows.Row row = adapter.getItem(position);
            if (row == null || row.entry == null
                    || row.entry.url == null || row.entry.url.trim().isEmpty()) {
                return false;
            }
            if (selectionMode[0]) {
                handleRowTap.accept(row.entry);
            } else {
                showItemActionsDialog(d, row.entry, actions, () -> enterSelectionFor.accept(row.entry));
            }
            return true;
        });

        // The X on a page line: remove that page only, and leave the list where it was.
        adapter.setOnRemove(entry -> {
            removed.add(entry.url);
            history.remove(entry.url);
            final int first = list.getFirstVisiblePosition();
            final View firstRow = list.getChildAt(0);
            final int offset = firstRow == null ? 0 : firstRow.getTop();
            adapter.removeUrl(entry.url, current[0] == HistoryRows.Mode.SITE);
            updateEmptyState.run();
            if (adapter.getCount() > 0) {
                list.setSelectionFromTop(Math.min(first, adapter.getCount() - 1), offset);
            }
        });

        neg.setOnClickListener(v -> {
            if (selectionMode[0]) {
                selectionMode[0] = false;
                selectedUrls.clear();
                refreshControls.run();
            } else {
                d.dismiss();
            }
        });
        pos.setOnClickListener(v -> {
            if (selectionMode[0]) {
                if (selectedUrls.isEmpty()) return;
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                final Set<String> batch = new HashSet<>(selectedUrls);
                removed.addAll(batch);
                history.removeBatch(batch, null);
                final int first = list.getFirstVisiblePosition();
                final View firstRow = list.getChildAt(0);
                final int offset = firstRow == null ? 0 : firstRow.getTop();
                adapter.removeUrls(batch, current[0] == HistoryRows.Mode.SITE);
                selectionMode[0] = false;
                selectedUrls.clear();
                updateEmptyState.run();
                if (adapter.getCount() > 0) {
                    list.setSelectionFromTop(Math.min(first, adapter.getCount() - 1), offset);
                }
                Toast.makeText(activity,
                        "Removed " + batch.size() + (batch.size() == 1 ? " item" : " items"),
                        Toast.LENGTH_SHORT).show();
                return;
            }
            if (adapter.getCount() == 0) return;
            showClearHistoryDialog(range -> {
                if (dialog != d) return;
                if (range == ClearDataScope.TimeRange.ALL_TIME) {
                    loadGen[0]++;
                    searchHandler.removeCallbacks(debouncedLoad);
                    hasAnyHistory[0] = false;
                    searchQuery[0] = "";
                    if (searchInput != null) {
                        suppressSearch[0] = true;
                        searchInput.setText("");
                        suppressSearch[0] = false;
                    }
                    if (searchClear != null) {
                        searchClear.setVisibility(View.GONE);
                    }
                    adapter.set(new ArrayList<>());
                    updateEmptyState.run();
                    clearingAll[0] = true;
                    history.clearSince(0L, () -> {
                        clearingAll[0] = false;
                        removed.clear();
                        if (!activity.isFinishing() && !activity.isDestroyed()) {
                            Toast.makeText(activity, "History cleared", Toast.LENGTH_SHORT).show();
                            if (dialog == d && !searchQuery[0].trim().isEmpty()) {
                                load.run();
                            }
                        }
                    });
                } else {
                    final long sinceMs = range.sinceEpochMs(System.currentTimeMillis());
                    loadGen[0]++;
                    history.clearSince(sinceMs, () -> {
                        if (!activity.isFinishing() && !activity.isDestroyed()) {
                            Toast.makeText(activity,
                                    "Cleared " + range.displayLabel.toLowerCase(Locale.ROOT),
                                    Toast.LENGTH_SHORT).show();
                            if (dialog == d) {
                                load.run();
                            }
                        }
                    });
                }
            }, () -> {
                if (dialog == d) {
                    selectionMode[0] = true;
                    selectedUrls.clear();
                    refreshControls.run();
                }
            });
        });

        d.setOnDismissListener(x -> {
            loadGen[0]++;
            searchHandler.removeCallbacksAndMessages(null);
            dismissContextDialog();
            dismissClearDialog();
            if (dialog == d) dialog = null;
            stopFollowingWindowSize();
        });
        dialog = d;
        load.run();
    }

    private void showClearHistoryDialog(Consumer<ClearDataScope.TimeRange> onClearRange,
                                        Runnable onChooseSpecific) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        dismissClearDialog();

        final Dialog cd = new Dialog(activity);
        cd.requestWindowFeature(Window.FEATURE_NO_TITLE);

        final LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        final int pad = dp(12);
        content.setPadding(pad, pad, pad, dp(8));

        final TextView titleView = new TextView(activity);
        titleView.setText("Clear history");
        titleView.setTextColor(0xFFFFFFFF);
        titleView.setTextSize(17);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        content.addView(titleView);

        final TextView subView = new TextView(activity);
        subView.setText("Choose a time range or select specific entries.");
        subView.setTextColor(0x99FFFFFF);
        subView.setTextSize(12);
        subView.setTypeface(BrowserDialogs.interTypeface(activity));
        subView.setPadding(0, dp(4), 0, dp(12));
        content.addView(subView);

        final ClearDataScope.TimeRange[] selected = {ClearDataScope.TimeRange.HOUR_1};

        final TextView clearBtn = new TextView(activity);
        clearBtn.setTextColor(0xFFFF5E54);
        clearBtn.setTextSize(13);
        clearBtn.setTypeface(Typeface.DEFAULT_BOLD);
        clearBtn.setGravity(Gravity.CENTER);
        clearBtn.setBackgroundResource(R.drawable.bg_glass_button_red);
        clearBtn.setClickable(true);
        clearBtn.setFocusable(true);

        final Runnable updateActionLabel = () -> clearBtn.setText(
                selected[0] == ClearDataScope.TimeRange.ALL_TIME
                        ? "Clear all history"
                        : "Clear (" + selected[0].chipLabel + ")");
        updateActionLabel.run();

        content.addView(ClearDataScope.buildTimeRangeGrid(activity, selected[0], range -> {
            selected[0] = range;
            updateActionLabel.run();
        }));

        final TextView pickSpecificBtn = new TextView(activity);
        pickSpecificBtn.setText("Choose specific items");
        pickSpecificBtn.setTextColor(0xFF93C5FD);
        pickSpecificBtn.setTextSize(13);
        pickSpecificBtn.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
        pickSpecificBtn.setGravity(Gravity.CENTER);
        pickSpecificBtn.setBackgroundResource(R.drawable.bg_glass_button);
        pickSpecificBtn.setClickable(true);
        pickSpecificBtn.setFocusable(true);
        final LinearLayout.LayoutParams pickLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(42));
        pickLp.topMargin = dp(12);
        content.addView(pickSpecificBtn, pickLp);

        final LinearLayout actionsRow = new LinearLayout(activity);
        actionsRow.setOrientation(LinearLayout.HORIZONTAL);
        final LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(10);

        final TextView cancelBtn = new TextView(activity);
        cancelBtn.setText("Cancel");
        cancelBtn.setTextColor(0xF5FFFFFF);
        cancelBtn.setTextSize(13);
        cancelBtn.setTypeface(Typeface.DEFAULT_BOLD);
        cancelBtn.setGravity(Gravity.CENTER);
        cancelBtn.setBackgroundResource(R.drawable.bg_glass_button);
        cancelBtn.setClickable(true);
        cancelBtn.setFocusable(true);
        final LinearLayout.LayoutParams btnLp1 = new LinearLayout.LayoutParams(0, dp(44), 1f);
        btnLp1.setMarginEnd(dp(4));
        actionsRow.addView(cancelBtn, btnLp1);

        final LinearLayout.LayoutParams btnLp2 = new LinearLayout.LayoutParams(0, dp(44), 1f);
        btnLp2.setMarginStart(dp(4));
        actionsRow.addView(clearBtn, btnLp2);
        content.addView(actionsRow, rowLp);

        pickSpecificBtn.setOnClickListener(v -> {
            cd.dismiss();
            if (onChooseSpecific != null) onChooseSpecific.run();
        });
        cancelBtn.setOnClickListener(v -> cd.dismiss());
        clearBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            cd.dismiss();
            if (onClearRange != null) onClearRange.accept(selected[0]);
        });

        cd.setContentView(DialogFit.wrapGlassScroll(activity, content));
        final Window w = cd.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setDimAmount(0.6f);
            w.setWindowAnimations(R.style.Animation_SpoonGecko_Dialog);
        }
        cd.setCanceledOnTouchOutside(true);
        cd.setOnDismissListener(x -> {
            if (clearDialog == cd) clearDialog = null;
        });
        clearDialog = cd;
        DialogFit.fitAndFollow(activity, cd, 0.86f, 0f, null);
        cd.show();
    }

    private void showItemActionsDialog(final Dialog parentDialog,
                                       final HistoryStore.Entry entry,
                                       final Actions actions,
                                       final Runnable onSelectToDelete) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        dismissContextDialog();

        final Dialog ctx = new Dialog(activity);
        ctx.requestWindowFeature(Window.FEATURE_NO_TITLE);

        final LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        final int pad = dp(12);
        content.setPadding(pad, pad, pad, dp(8));

        final String shortUrl = SuggestionRanker.shortUrl(entry.url);
        final String displayTitle = (entry.title == null || entry.title.trim().isEmpty())
                ? shortUrl : entry.title.trim();

        final TextView titleView = new TextView(activity);
        titleView.setText(displayTitle);
        titleView.setTextColor(0xFFFFFFFF);
        titleView.setTextSize(16);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setMaxLines(2);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        content.addView(titleView);

        final TextView subView = new TextView(activity);
        subView.setText(shortUrl);
        subView.setTextColor(0x88FFFFFF);
        subView.setTextSize(12);
        subView.setSingleLine(true);
        subView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        subView.setPadding(0, dp(3), 0, dp(10));
        content.addView(subView);

        final BookmarkRepository repo = BookmarkRepository.get(activity);
        final boolean alreadyBookmarked = repo.isCachedBookmarked(entry.url);
        final String bookmarkLabel = alreadyBookmarked ? "Remove bookmark" : "Bookmark";
        addActionRow(content, bookmarkLabel, false, () -> {
            ctx.dismiss();
            if (!BookmarkRepository.isBookmarkable(entry.url, entry.title)) {
                Toast.makeText(activity, "This page can't be bookmarked", Toast.LENGTH_SHORT).show();
                return;
            }
            repo.toggleBookmark(entry.url, entry.title, state -> {
                if (activity.isFinishing() || activity.isDestroyed() || state == null) return;
                if (onBookmarksChanged != null) onBookmarksChanged.run();
                Toast.makeText(activity, state ? "Bookmarked" : "Bookmark removed",
                        Toast.LENGTH_SHORT).show();
            });
        });

        final Runnable blockedUrl = () -> Toast.makeText(
                activity, "Blocked unsafe URL", Toast.LENGTH_SHORT).show();
        final boolean safeHistoryUrl = HistoryRepository.isTrackableUrl(entry.url, null);

        addActionRow(content, "Open in new tab", false, () -> {
            ctx.dismiss();
            if (!safeHistoryUrl) { blockedUrl.run(); return; }
            parentDialog.dismiss();
            actions.onOpenInNewTab(entry.url);
        });

        addActionRow(content, "Open in new incognito tab", false, () -> {
            ctx.dismiss();
            if (!safeHistoryUrl) { blockedUrl.run(); return; }
            parentDialog.dismiss();
            actions.onOpenInNewIncognitoTab(entry.url);
        });

        addActionRow(content, "Open in new window", false, () -> {
            ctx.dismiss();
            if (!safeHistoryUrl) { blockedUrl.run(); return; }
            parentDialog.dismiss();
            actions.onOpenInNewWindow(entry.url);
        });

        addActionRow(content, "Open in new incognito window", false, () -> {
            ctx.dismiss();
            if (!safeHistoryUrl) { blockedUrl.run(); return; }
            parentDialog.dismiss();
            actions.onOpenInNewIncognitoWindow(entry.url);
        });

        addActionRow(content, "Select to delete", false, () -> {
            ctx.dismiss();
            if (onSelectToDelete != null) onSelectToDelete.run();
        });

        addActionRow(content, "Cancel", true, ctx::dismiss);

        ctx.setContentView(DialogFit.wrapGlassScroll(activity, content));
        final Window w = ctx.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setDimAmount(0.55f);
            w.setWindowAnimations(R.style.Animation_SpoonGecko_Dialog);
        }
        ctx.setCanceledOnTouchOutside(true);
        ctx.setOnDismissListener(x -> {
            if (contextDialog == ctx) contextDialog = null;
        });
        contextDialog = ctx;
        DialogFit.fitAndFollow(activity, ctx, 0.86f, 0f, null);
        ctx.show();
    }

    private void addActionRow(LinearLayout parent, String label, boolean muted, Runnable onClick) {
        final TextView btn = new TextView(activity);
        btn.setText(label);
        btn.setTextColor(muted ? 0xB3FFFFFF : 0xFFFFFFFF);
        btn.setTextSize(14);
        btn.setGravity(Gravity.CENTER_VERTICAL);
        btn.setPadding(dp(16), dp(12), dp(16), dp(12));
        btn.setMinHeight(dp(48));
        btn.setBackgroundResource(R.drawable.bg_glass_button);
        btn.setClickable(true);
        btn.setFocusable(true);
        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        btn.setOnClickListener(v -> onClick.run());
        parent.addView(btn, lp);
    }

    private void dismissContextDialog() {
        final Dialog ctx = contextDialog;
        contextDialog = null;
        if (ctx != null) {
            try { ctx.dismiss(); } catch (RuntimeException ignored) { }
        }
    }

    private void dismissClearDialog() {
        final Dialog cd = clearDialog;
        clearDialog = null;
        if (cd != null) {
            try { cd.dismiss(); } catch (RuntimeException ignored) { }
        }
    }

    // ------------------------------------------------------------------
    // [RESIZE] Keeping the dialog the right size when the app window changes size
    // ------------------------------------------------------------------

    /** Width of the app window in pixels (its real size, which a split screen or freeform window changes). */
    private int windowWidthPx() {
        final int w = activity.getWindow().getDecorView().getWidth();
        return w > 0 ? w : activity.getResources().getDisplayMetrics().widthPixels;
    }

    private int windowHeightPx() {
        final int h = activity.getWindow().getDecorView().getHeight();
        return h > 0 ? h : activity.getResources().getDisplayMetrics().heightPixels;
    }

    @SuppressWarnings("deprecation")
    private static void setLegacyAdjustResize(Window w) {
        w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
    }

    private int dialogWidthPx() {
        return DialogFit.cappedWidth(activity, WIDTH_FRACTION, DialogFit.DEFAULT_MAX_DIALOG_DP);
    }

    /**
     * The tallest the list may be: the usual 360dp on a normal screen, less when the window is
     * short (split screen, landscape), so the buttons below the list stay on the screen.
     */
    private int maxListHeightPx() {
        final int availH = Math.min((int) (windowHeightPx() * HEIGHT_FRACTION),
                DialogFit.visibleBounds(activity).height() - dp(16));
        final int room = availH - dp(CHROME_DP);
        return Math.max(dp(LIST_MIN_DP), Math.min(dp(LIST_MAX_DP), room));
    }

    /**
     * Starts watching the app window. When its size changes the dialog is fitted to the new size.
     * The work is posted and coalesced: dragging the edge of a freeform window reports every
     * pixel, and the dialog is a separate window that must not be changed in the middle of the
     * app window's own layout pass.
     */
    private void followWindowSize(final Dialog d, final ListView list, final RowAdapter adapter) {
        stopFollowingWindowSize();
        final View decor = activity.getWindow().getDecorView();
        final View.OnLayoutChangeListener watcher = (v, l, t, r, b, ol, ot, or, ob) -> {
            if ((r - l) == (or - ol) && (b - t) == (ob - ot)) return;   // moved, not resized
            if (refitQueued) return;
            refitQueued = true;
            v.post(() -> {
                refitQueued = false;
                if (dialog == d) fitToWindow(d, list, adapter);
            });
        };
        windowWatcher = watcher;
        decor.addOnLayoutChangeListener(watcher);
    }

    private void stopFollowingWindowSize() {
        final View.OnLayoutChangeListener watcher = windowWatcher;
        windowWatcher = null;
        refitQueued = false;
        if (watcher != null) {
            activity.getWindow().getDecorView().removeOnLayoutChangeListener(watcher);
        }
    }

    /** Sets the dialog's width and the list's height again from the window's current size. */
    private void fitToWindow(Dialog d, ListView list, RowAdapter adapter) {
        if (!d.isShowing()) return;
        final Window w = d.getWindow();
        if (w != null) w.setLayout(dialogWidthPx(), WindowManager.LayoutParams.WRAP_CONTENT);
        if (list.getVisibility() == View.VISIBLE && adapter.getCount() > 0) {
            fitListHeight(list, adapter);
        }
    }

    /** Closes the dialog if it is showing (called when the activity is destroyed). */
    void dismiss() {
        dismissContextDialog();
        dismissClearDialog();
        final Dialog d = dialog;
        dialog = null;
        stopFollowingWindowSize();
        if (d != null) {
            try { d.dismiss(); } catch (RuntimeException ignored) { }
        }
    }

    private static void updateChips(HistoryRows.Mode mode, HistoryRows.Mode[] modes, TextView[] chips) {
        for (int i = 0; i < chips.length; i++) {
            final boolean selected = modes[i] == mode;
            chips[i].setBackgroundResource(selected ? R.drawable.bg_chip_selected : R.drawable.bg_chip);
            chips[i].setTextColor(selected ? 0xFFFFFFFF : 0x99FFFFFF);
        }
    }

    /**
     * ListView ignores android:maxHeight, so the height is measured from the rows and capped
     * here (reusing one convertView per row type to avoid inflating layouts repeatedly).
     */
    private void fitListHeight(ListView list, RowAdapter adapter) {
        final int max = maxListHeightPx();
        final int listW = Math.max(dp(120), dialogWidthPx() - dp(36));
        final int widthSpec = View.MeasureSpec.makeMeasureSpec(listW, View.MeasureSpec.EXACTLY);
        final int dividerH = Math.max(0, list.getDividerHeight());
        int total = list.getPaddingTop() + list.getPaddingBottom();
        View headerView = null;
        View itemView = null;
        adapter.setMeasuring(true);
        try {
            for (int i = 0; i < adapter.getCount() && total < max; i++) {
                if (i > 0 && dividerH > 0) total += dividerH;
                final boolean isHeader = adapter.getItem(i).isHeader();
                final View row = adapter.getView(i, isHeader ? headerView : itemView, list);
                if (isHeader) headerView = row;
                else itemView = row;
                row.measure(widthSpec, View.MeasureSpec.UNSPECIFIED);
                total += row.getMeasuredHeight();
            }
        } finally {
            adapter.setMeasuring(false);
        }
        final ViewGroup.LayoutParams lp = list.getLayoutParams();
        final int target = total == 0 ? max : Math.min(total, max);
        if (lp.height != target) {
            lp.height = target;
            list.setLayoutParams(lp);
        }
    }

    private int dp(int v) {
        return BrowserDialogs.dp(activity, v);
    }

    private SharedPreferences prefs() {
        return activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    private HistoryRows.Mode readMode() {
        try {
            return HistoryRows.Mode.valueOf(
                    prefs().getString(PREF_SORT, HistoryRows.Mode.NEWEST.name()));
        } catch (RuntimeException e) {
            return HistoryRows.Mode.NEWEST;
        }
    }

    private void saveMode(HistoryRows.Mode mode) {
        try {
            prefs().edit().putString(PREF_SORT, mode.name()).apply();
        } catch (RuntimeException e) {
            Log.w(TAG, "history order could not be saved", e);
        }
    }

    // ------------------------------------------------------------------
    // List rows: section headings and pages
    // ------------------------------------------------------------------

    private static final class RowViewHolder {
        final boolean isHeader;
        final TextView headerText;
        final View mainArea;
        final ImageView check;
        final ImageView icon;
        final TextView title;
        final TextView sub;
        final TextView time;
        final View delete;
        HistoryStore.Entry boundEntry;

        RowViewHolder(View headerView) {
            this.isHeader = true;
            this.headerText = (TextView) headerView;
            this.mainArea = null;
            this.check = null;
            this.icon = null;
            this.title = null;
            this.sub = null;
            this.time = null;
            this.delete = null;
        }

        RowViewHolder(View itemView, boolean unused) {
            this.isHeader = false;
            this.headerText = null;
            this.mainArea = itemView.findViewById(R.id.row_main);
            this.check = itemView.findViewById(R.id.row_check);
            this.icon = itemView.findViewById(R.id.row_icon);
            if (this.icon != null) {
                FaviconStore.applyRoundedOutline(this.icon, 4f);
            }
            this.title = itemView.findViewById(R.id.row_title);
            this.sub = itemView.findViewById(R.id.row_subtitle);
            this.time = itemView.findViewById(R.id.row_time);
            this.delete = itemView.findViewById(R.id.row_delete);
        }
    }

    private final class RowAdapter extends BaseAdapter {
        private List<HistoryRows.Row> rows = new ArrayList<>();
        private boolean selectionMode = false;
        private boolean measuring = false;
        private Set<String> selectedUrls = new HashSet<>();
        /** Called when the X on a page line is tapped. */
        private Consumer<HistoryStore.Entry> onRemove;
        private Consumer<HistoryStore.Entry> onOpen;
        private Consumer<HistoryStore.Entry> onLongPress;

        void setMeasuring(boolean measuring) {
            this.measuring = measuring;
        }

        void set(List<HistoryRows.Row> newRows) {
            rows = new ArrayList<>(newRows);
            notifyDataSetChanged();
        }

        void setSelectionState(boolean selectionMode, Set<String> selectedUrls) {
            this.selectionMode = selectionMode;
            this.selectedUrls = selectedUrls != null ? selectedUrls : new HashSet<>();
            notifyDataSetChanged();
        }

        void removeUrl(String url, boolean updateSiteCount) {
            if (url == null) return;
            final Set<String> one = new HashSet<>();
            one.add(url);
            removeUrls(one, updateSiteCount);
        }

        void removeUrls(Set<String> urlsToRemove, boolean updateSiteCount) {
            if (urlsToRemove == null || urlsToRemove.isEmpty() || rows.isEmpty()) return;
            final List<HistoryRows.Row> out = new ArrayList<>(rows.size());
            int sectionHeaderIdx = -1;
            int sectionPages = 0;
            for (int i = 0; i < rows.size(); i++) {
                final HistoryRows.Row r = rows.get(i);
                if (r.isHeader()) {
                    if (sectionHeaderIdx >= 0) {
                        if (sectionPages == 0) {
                            out.remove(sectionHeaderIdx);
                        } else if (updateSiteCount) {
                            out.set(sectionHeaderIdx, rewriteSiteHeader(out.get(sectionHeaderIdx), sectionPages));
                        }
                    }
                    sectionHeaderIdx = out.size();
                    sectionPages = 0;
                    out.add(r);
                } else if (r.entry != null && urlsToRemove.contains(r.entry.url)) {
                    // Drop removed page.
                } else {
                    sectionPages++;
                    out.add(r);
                }
            }
            if (sectionHeaderIdx >= 0) {
                if (sectionPages == 0) {
                    out.remove(sectionHeaderIdx);
                } else if (updateSiteCount) {
                    out.set(sectionHeaderIdx, rewriteSiteHeader(out.get(sectionHeaderIdx), sectionPages));
                }
            }
            rows = out;
            notifyDataSetChanged();
        }

        private HistoryRows.Row rewriteSiteHeader(HistoryRows.Row oldHeader, int count) {
            final int sep = oldHeader.header.lastIndexOf("  \u00B7  ");
            if (sep < 0) return oldHeader;
            return HistoryRows.Row.heading(oldHeader.header.substring(0, sep) + "  \u00B7  " + count);
        }

        void setOnRemove(Consumer<HistoryStore.Entry> onRemove) {
            this.onRemove = onRemove;
        }

        void setOnOpen(Consumer<HistoryStore.Entry> onOpen) {
            this.onOpen = onOpen;
        }

        void setOnLongPress(Consumer<HistoryStore.Entry> onLongPress) {
            this.onLongPress = onLongPress;
        }

        @Override public int getCount() { return rows.size(); }
        @Override public HistoryRows.Row getItem(int p) { return rows.get(p); }
        @Override public long getItemId(int p) { return p; }

        // Two kinds of line. Headings are not selectable, so a tap on one does nothing.
        @Override public int getViewTypeCount() { return 2; }
        @Override public int getItemViewType(int p) { return rows.get(p).isHeader() ? 0 : 1; }
        @Override public boolean areAllItemsEnabled() { return false; }
        @Override public boolean isEnabled(int p) { return !rows.get(p).isHeader(); }

        @Override
        public View getView(int pos, View cv, ViewGroup parent) {
            final HistoryRows.Row row = rows.get(pos);
            final boolean header = row.isHeader();
            View v = cv;
            RowViewHolder holder = v != null && v.getTag() instanceof RowViewHolder
                    ? (RowViewHolder) v.getTag() : null;
            if (holder == null || holder.isHeader != header) {
                v = LayoutInflater.from(activity).inflate(
                        header ? R.layout.row_history_header : R.layout.row_history, parent, false);
                holder = header ? new RowViewHolder(v) : new RowViewHolder(v, false);
                if (!header) {
                    final RowViewHolder h = holder;
                    if (holder.mainArea != null) {
                        holder.mainArea.setOnClickListener(x -> {
                            if (onOpen != null && h.boundEntry != null) {
                                onOpen.accept(h.boundEntry);
                            }
                        });
                        holder.mainArea.setOnLongClickListener(x -> {
                            if (onLongPress != null && h.boundEntry != null) {
                                x.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                                onLongPress.accept(h.boundEntry);
                                return true;
                            }
                            return false;
                        });
                    }
                    holder.delete.setOnClickListener(x -> {
                        if (onRemove != null && h.boundEntry != null) {
                            onRemove.accept(h.boundEntry);
                        }
                    });
                }
                v.setTag(holder);
            }
            if (header) {
                holder.headerText.setText(row.header);
            } else {
                final HistoryStore.Entry e = row.entry;
                holder.boundEntry = e;
                final String shown = SuggestionRanker.shortUrl(e.url);
                holder.title.setText(e.title == null || e.title.trim().isEmpty() ? shown : e.title);
                holder.sub.setText(shown);
                holder.time.setText(row.time);
                final boolean selected = selectionMode && selectedUrls.contains(e.url);
                if (holder.check != null) {
                    holder.check.setVisibility(selectionMode ? View.VISIBLE : View.GONE);
                    holder.check.setImageResource(selected
                            ? R.drawable.ic_check_circle_on
                            : R.drawable.ic_check_circle_off);
                }
                if (holder.delete != null) {
                    holder.delete.setVisibility(selectionMode ? View.GONE : View.VISIBLE);
                }
                if (holder.mainArea != null) {
                    holder.mainArea.setBackgroundResource(selected
                            ? R.drawable.bg_chip_selected
                            : R.drawable.bg_glass_row_selector);
                }
                if (!measuring) {
                    FaviconStore.get(activity).bindInto(holder.icon, e.url, R.drawable.ic_history, true);
                }
            }
            return v;
        }
    }
}
