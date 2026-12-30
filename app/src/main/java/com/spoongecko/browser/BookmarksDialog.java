package com.spoongecko.browser;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.text.format.DateFormat;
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
 * Dialog displaying saved Room bookmarks with quick save for the current session URL,
 * tap-to-open navigation, per-row deletion, and clear-all support.
 */
final class BookmarksDialog {

    private static final int LIST_MAX_DP = 360;
    private static final int LIST_MIN_DP = 96;
    private static final int CHROME_DP = 346;
    private static final float WIDTH_FRACTION = 0.9f;
    private static final float HEIGHT_FRACTION = 0.92f;
    private static final long SEARCH_DEBOUNCE_MS = 150L;
    private static final int ASYNC_FILTER_THRESHOLD = 300;
    private static final ExecutorService FILTER_EXEC = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "spoongecko-bookmark-filter");
        t.setDaemon(true);
        return t;
    });

    private final Activity activity;
    private final BookmarkRepository repository;
    private final Handler searchHandler = new Handler(Looper.getMainLooper());
    private Runnable pendingSearch;
    private Runnable onImportRequested;
    private Runnable onExportRequested;
    private Runnable onChanged;
    private Runnable reloadShowing;
    private Dialog dialog;
    private Dialog clearDialog;
    private View.OnLayoutChangeListener windowWatcher;
    private boolean refitQueued;

    BookmarksDialog(Activity activity, BookmarkRepository repository) {
        this.activity = activity;
        this.repository = repository;
    }

    void setTransferHandlers(Runnable onImportRequested, Runnable onExportRequested) {
        this.onImportRequested = onImportRequested;
        this.onExportRequested = onExportRequested;
    }

    void setOnChanged(Runnable onChanged) {
        this.onChanged = onChanged;
    }

    void refreshIfShowing() {
        if (dialog != null && dialog.isShowing() && reloadShowing != null) {
            reloadShowing.run();
        }
    }

    void show(final String currentUrl, final String currentTitle,
              final Consumer<String> onNavigate) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        if (dialog != null) return;

        final Dialog d = new Dialog(activity);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        d.setContentView(R.layout.dialog_bookmarks);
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

        final TextView selectBtn = d.findViewById(R.id.btn_bookmarks_select);
        final View searchBar = d.findViewById(R.id.bookmarks_search_bar);
        final EditText searchInput = searchBar != null ? searchBar.findViewById(R.id.search_input) : null;
        final ImageButton searchClear = searchBar != null ? searchBar.findViewById(R.id.search_clear) : null;
        if (searchInput != null) {
            searchInput.setHint(R.string.hint_search_bookmarks);
        }
        final View selectionBar = d.findViewById(R.id.bookmarks_selection_bar);
        final TextView selectionCount = d.findViewById(R.id.bookmarks_selection_count);
        final TextView selectAllBtn = d.findViewById(R.id.btn_bookmarks_select_all);
        final TextView selectNoneBtn = d.findViewById(R.id.btn_bookmarks_select_none);
        final View saveCurrentRow = d.findViewById(R.id.btn_bookmark_current);
        final TextView saveCurrentSubtitle = d.findViewById(R.id.bookmark_current_subtitle);
        final ListView list = d.findViewById(R.id.dlg_list);
        MotionPolish.smoothScrollFriction(list);
        final TextView empty = d.findViewById(R.id.dlg_empty);
        final View transferBar = d.findViewById(R.id.bookmarks_transfer_bar);
        final TextView importBtn = d.findViewById(R.id.btn_bookmarks_import);
        final TextView exportBtn = d.findViewById(R.id.btn_bookmarks_export);
        final TextView neg = d.findViewById(R.id.dlg_negative);
        final TextView pos = d.findViewById(R.id.dlg_positive);

        final boolean canBookmarkCurrent = BookmarkRepository.isBookmarkable(currentUrl, currentTitle);
        final BookmarkAdapter adapter = new BookmarkAdapter();
        list.setAdapter(adapter);
        final List<BookmarkEntity> allItems = new ArrayList<>();
        final String[] searchQuery = {""};
        final boolean[] suppressSearch = {false};
        final boolean[] selectionMode = {false};
        final Set<String> selectedUrls = new HashSet<>();
        final boolean[] shownOnce = {false};

        final Runnable updateUiState = () -> {
            final boolean none = adapter.getCount() == 0;
            final boolean hasAny = !allItems.isEmpty();
            final boolean searching = !searchQuery[0].trim().isEmpty();
            if (none && selectionMode[0]) {
                selectionMode[0] = false;
                selectedUrls.clear();
            }
            final boolean sel = selectionMode[0];

            empty.setText(searching ? R.string.bookmarks_no_matches : R.string.bookmarks_empty);
            empty.setVisibility(none ? View.VISIBLE : View.GONE);
            list.setVisibility(none ? View.GONE : View.VISIBLE);
            if (searchBar != null) {
                searchBar.setVisibility((hasAny || searching) ? View.VISIBLE : View.GONE);
            }

            if (selectBtn != null) {
                selectBtn.setVisibility(none ? View.GONE : View.VISIBLE);
                selectBtn.setText(sel ? activity.getString(R.string.action_done) : "Select");
                selectBtn.setBackgroundResource(sel ? R.drawable.bg_chip_selected : R.drawable.bg_chip);
            }
            if (selectionBar != null) {
                selectionBar.setVisibility(sel ? View.VISIBLE : View.GONE);
            }
            if (selectionCount != null) {
                selectionCount.setText(selectedUrls.size() + " selected");
            }
            if (transferBar != null) {
                transferBar.setVisibility(sel ? View.GONE : View.VISIBLE);
            }

            if (sel) {
                final int count = selectedUrls.size();
                neg.setText("Cancel");
                pos.setText(count > 0 ? "Delete (" + count + ")" : "Delete");
                pos.setEnabled(count > 0);
                pos.setAlpha(count > 0 ? 1f : 0.4f);
            } else {
                neg.setText("Close");
                pos.setText("Clear");
                pos.setEnabled(!none);
                pos.setAlpha(none ? 0.4f : 1f);
            }
            if (exportBtn != null) {
                exportBtn.setEnabled(hasAny);
                exportBtn.setAlpha(hasAny ? 1f : 0.4f);
            }
            if (!sel && !searching && canBookmarkCurrent && !repository.isCachedBookmarked(currentUrl)) {
                saveCurrentRow.setVisibility(View.VISIBLE);
                saveCurrentSubtitle.setText(SuggestionRanker.shortUrl(currentUrl));
            } else {
                saveCurrentRow.setVisibility(View.GONE);
            }
            adapter.setSelectionState(sel, selectedUrls);
            if (!none) {
                fitListHeight(list, adapter);
            }
        };

        final int[] filterGen = {0};
        final Consumer<List<BookmarkEntity>> commitFiltered = filtered -> {
            adapter.setItems(filtered);
            if (selectionMode[0]) {
                final Set<String> visibleUrls = new HashSet<>();
                for (BookmarkEntity b : filtered) {
                    if (b != null && b.url != null) visibleUrls.add(b.url);
                }
                selectedUrls.retainAll(visibleUrls);
            }
            updateUiState.run();
        };

        final Runnable applyFilter = () -> {
            final int gen = ++filterGen[0];
            final String q = searchQuery[0];
            if (allItems.size() <= ASYNC_FILTER_THRESHOLD) {
                commitFiltered.accept(ListSearchFilter.filterBookmarks(allItems, q));
                return;
            }
            final List<BookmarkEntity> snapshot = new ArrayList<>(allItems);
            FILTER_EXEC.execute(() -> {
                final List<BookmarkEntity> filtered = ListSearchFilter.filterBookmarks(snapshot, q);
                searchHandler.post(() -> {
                    if (dialog != d || gen != filterGen[0]
                            || activity.isFinishing() || activity.isDestroyed()) {
                        return;
                    }
                    commitFiltered.accept(filtered);
                    if (adapter.getCount() > 0 && !q.isEmpty()) {
                        list.setSelection(0);
                    }
                });
            });
        };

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
                    if (pendingSearch != null) {
                        searchHandler.removeCallbacks(pendingSearch);
                        pendingSearch = null;
                    }
                    if (searchQuery[0].isEmpty()) {
                        applyFilter.run();
                        if (adapter.getCount() > 0) list.setSelection(0);
                        return;
                    }
                    final Runnable task = () -> {
                        pendingSearch = null;
                        if (dialog != d || activity.isFinishing() || activity.isDestroyed()) return;
                        applyFilter.run();
                        if (allItems.size() <= ASYNC_FILTER_THRESHOLD && adapter.getCount() > 0) {
                            list.setSelection(0);
                        }
                    };
                    pendingSearch = task;
                    searchHandler.postDelayed(task, SEARCH_DEBOUNCE_MS);
                }
            });
            searchInput.setOnEditorActionListener((v, actionId, event) -> {
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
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

        final int[] loadGen = {0};
        final Set<String> pendingDeletedUrls = new HashSet<>();

        final Runnable reload = () -> {
            final int token = ++loadGen[0];
            repository.loadAll(items -> {
                if (activity.isFinishing() || activity.isDestroyed()) {
                    if (dialog == d) {
                        dialog = null;
                        reloadShowing = null;
                    }
                    return;
                }
                if (dialog != d || token != loadGen[0]) return;
                allItems.clear();
                if (items != null) {
                    for (BookmarkEntity b : items) {
                        if (b == null) continue;
                        if (pendingDeletedUrls.isEmpty() || b.url == null || !pendingDeletedUrls.contains(b.url)) {
                            allItems.add(b);
                        }
                    }
                }
                applyFilter.run();
                if (!shownOnce[0]) {
                    shownOnce[0] = true;
                    try {
                        d.show();
                        followWindowSize(d, list, adapter);
                    } catch (WindowManager.BadTokenException ignored) {
                        if (dialog == d) {
                            dialog = null;
                            reloadShowing = null;
                        }
                    }
                }
            });
        };
        reloadShowing = reload;

        if (selectBtn != null) {
            selectBtn.setOnClickListener(v -> {
                if (adapter.getCount() == 0) return;
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                selectionMode[0] = !selectionMode[0];
                if (!selectionMode[0]) selectedUrls.clear();
                updateUiState.run();
            });
        }
        if (selectAllBtn != null) {
            selectAllBtn.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                for (int i = 0; i < adapter.getCount(); i++) {
                    final BookmarkEntity b = adapter.getItem(i);
                    if (b != null && b.url != null) selectedUrls.add(b.url);
                }
                updateUiState.run();
            });
        }
        if (selectNoneBtn != null) {
            selectNoneBtn.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                selectedUrls.clear();
                updateUiState.run();
            });
        }

        saveCurrentRow.setOnClickListener(v -> repository.saveBookmark(currentUrl, currentTitle, saved -> {
            if (dialog != d || activity.isFinishing() || activity.isDestroyed()) return;
            if (saved) {
                Toast.makeText(activity, "Bookmarked", Toast.LENGTH_SHORT).show();
                reload.run();
                if (onChanged != null) onChanged.run();
            }
        }));

        list.setOnItemClickListener((parent, view, position, id) -> {
            final BookmarkEntity item = adapter.getItem(position);
            if (item == null || item.url == null || item.url.isEmpty()) return;
            if (selectionMode[0]) {
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                if (!selectedUrls.remove(item.url)) {
                    selectedUrls.add(item.url);
                }
                updateUiState.run();
            } else {
                if (!BookmarkRepository.isBookmarkable(item.url, item.title)) {
                    Toast.makeText(activity, "Blocked unsafe bookmark URL", Toast.LENGTH_SHORT).show();
                    return;
                }
                onNavigate.accept(item.url);
                d.dismiss();
            }
        });

        list.setOnItemLongClickListener((parent, view, position, id) -> {
            final BookmarkEntity item = adapter.getItem(position);
            if (item == null || item.url == null || item.url.isEmpty()) return false;
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            selectionMode[0] = true;
            if (!selectedUrls.remove(item.url)) {
                selectedUrls.add(item.url);
            }
            updateUiState.run();
            return true;
        });

        adapter.setOnDelete(item -> {
            final int first = list.getFirstVisiblePosition();
            final View firstRow = list.getChildAt(0);
            final int offset = firstRow == null ? 0 : firstRow.getTop();
            loadGen[0]++;
            final String removedUrl = item.url;
            if (removedUrl != null) pendingDeletedUrls.add(removedUrl);
            allItems.removeIf(b -> b != null && b.id == item.id && item.url.equals(b.url));
            adapter.removeItem(item);
            repository.deleteBookmark(item, () -> {
                if (removedUrl != null) pendingDeletedUrls.remove(removedUrl);
                if (onChanged != null) onChanged.run();
            });
            updateUiState.run();
            if (adapter.getCount() > 0) {
                list.setSelectionFromTop(Math.min(first, adapter.getCount() - 1), offset);
            }
        });

        if (importBtn != null) {
            importBtn.setOnClickListener(v -> {
                if (onImportRequested != null) onImportRequested.run();
            });
        }
        if (exportBtn != null) {
            exportBtn.setOnClickListener(v -> {
                if (allItems.isEmpty()) return;
                if (onExportRequested != null) onExportRequested.run();
            });
        }
        neg.setOnClickListener(v -> {
            if (selectionMode[0]) {
                selectionMode[0] = false;
                selectedUrls.clear();
                updateUiState.run();
            } else {
                d.dismiss();
            }
        });
        pos.setOnClickListener(v -> {
            if (selectionMode[0]) {
                if (selectedUrls.isEmpty()) return;
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                final List<BookmarkEntity> targets = new ArrayList<>();
                for (int i = 0; i < adapter.getCount(); i++) {
                    final BookmarkEntity item = adapter.getItem(i);
                    if (item != null && selectedUrls.contains(item.url)) {
                        targets.add(item);
                    }
                }
                if (targets.isEmpty()) return;
                final int count = targets.size();
                final Set<String> batchUrls = new HashSet<>(selectedUrls);
                loadGen[0]++;
                pendingDeletedUrls.addAll(batchUrls);
                allItems.removeIf(b -> b != null && batchUrls.contains(b.url));
                adapter.removeItemsByUrls(batchUrls);
                selectionMode[0] = false;
                selectedUrls.clear();
                repository.deleteBookmarks(targets, () -> {
                    pendingDeletedUrls.removeAll(batchUrls);
                    if (onChanged != null) onChanged.run();
                });
                updateUiState.run();
                Toast.makeText(activity,
                        "Removed " + count + (count == 1 ? " bookmark" : " bookmarks"),
                        Toast.LENGTH_SHORT).show();
                return;
            }
            if (adapter.getCount() == 0) return;
            showClearBookmarksDialog(range -> {
                if (dialog != d) return;
                if (range == ClearDataScope.TimeRange.ALL_TIME) {
                    loadGen[0]++;
                    pendingDeletedUrls.clear();
                    allItems.clear();
                    searchQuery[0] = "";
                    if (searchInput != null) {
                        suppressSearch[0] = true;
                        searchInput.setText("");
                        suppressSearch[0] = false;
                    }
                    if (searchClear != null) {
                        searchClear.setVisibility(View.GONE);
                    }
                    adapter.setItems(new ArrayList<>());
                    repository.clearAll(() -> {
                        if (onChanged != null) onChanged.run();
                        if (!activity.isFinishing() && !activity.isDestroyed()) {
                            Toast.makeText(activity, "Bookmarks cleared", Toast.LENGTH_SHORT).show();
                        }
                    });
                    updateUiState.run();
                } else {
                    final long sinceMs = range.sinceEpochMs(System.currentTimeMillis());
                    loadGen[0]++;
                    repository.clearSince(sinceMs, () -> {
                        if (onChanged != null) onChanged.run();
                        if (!activity.isFinishing() && !activity.isDestroyed()) {
                            Toast.makeText(activity,
                                    "Cleared bookmarks from " + range.displayLabel.toLowerCase(Locale.ROOT),
                                    Toast.LENGTH_SHORT).show();
                            if (dialog == d) {
                                reload.run();
                            }
                        }
                    });
                }
            }, () -> {
                if (dialog == d) {
                    selectionMode[0] = true;
                    selectedUrls.clear();
                    updateUiState.run();
                }
            });
        });

        d.setOnDismissListener(x -> {
            loadGen[0]++;
            cancelPendingSearch();
            dismissClearDialog();
            if (dialog == d) {
                dialog = null;
                reloadShowing = null;
            }
            stopFollowingWindowSize();
        });

        dialog = d;
        reload.run();
    }

    private void showClearBookmarksDialog(Consumer<ClearDataScope.TimeRange> onClearRange,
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
        titleView.setText("Clear bookmarks");
        titleView.setTextColor(0xFFFFFFFF);
        titleView.setTextSize(17);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        content.addView(titleView);

        final TextView subView = new TextView(activity);
        subView.setText("Choose a time range or select specific bookmarks.");
        subView.setTextColor(0x99FFFFFF);
        subView.setTextSize(12);
        subView.setTypeface(BrowserDialogs.interTypeface(activity));
        subView.setPadding(0, dp(4), 0, dp(12));
        content.addView(subView);

        final ClearDataScope.TimeRange[] selected = {ClearDataScope.TimeRange.ALL_TIME};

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
                        ? "Clear all bookmarks"
                        : "Clear (" + selected[0].chipLabel + ")");
        updateActionLabel.run();

        content.addView(ClearDataScope.buildTimeRangeGrid(activity, selected[0], range -> {
            selected[0] = range;
            updateActionLabel.run();
        }));

        final TextView pickSpecificBtn = new TextView(activity);
        pickSpecificBtn.setText("Choose specific bookmarks");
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

    private void dismissClearDialog() {
        final Dialog cd = clearDialog;
        clearDialog = null;
        if (cd != null) {
            try { cd.dismiss(); } catch (RuntimeException ignored) { }
        }
    }

    private void cancelPendingSearch() {
        if (pendingSearch != null) {
            searchHandler.removeCallbacks(pendingSearch);
            pendingSearch = null;
        }
    }

    void dismiss() {
        cancelPendingSearch();
        dismissClearDialog();
        final Dialog d = dialog;
        dialog = null;
        reloadShowing = null;
        stopFollowingWindowSize();
        if (d != null) {
            try {
                d.dismiss();
            } catch (RuntimeException ignored) {
            }
        }
    }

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

    private int maxListHeightPx() {
        final int availH = Math.min((int) (windowHeightPx() * HEIGHT_FRACTION),
                DialogFit.visibleBounds(activity).height() - dp(16));
        final int room = availH - dp(CHROME_DP);
        return Math.max(dp(LIST_MIN_DP), Math.min(dp(LIST_MAX_DP), room));
    }

    private void followWindowSize(final Dialog d, final ListView list,
                                  final BookmarkAdapter adapter) {
        stopFollowingWindowSize();
        final View decor = activity.getWindow().getDecorView();
        final View.OnLayoutChangeListener watcher = (v, l, t, r, b, ol, ot, or, ob) -> {
            if ((r - l) == (or - ol) && (b - t) == (ob - ot)) return;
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

    private void fitToWindow(Dialog d, ListView list, BookmarkAdapter adapter) {
        if (!d.isShowing()) return;
        final Window w = d.getWindow();
        if (w != null) w.setLayout(dialogWidthPx(), WindowManager.LayoutParams.WRAP_CONTENT);
        if (list.getVisibility() == View.VISIBLE && adapter.getCount() > 0) {
            fitListHeight(list, adapter);
        }
    }

    private void fitListHeight(ListView list, BookmarkAdapter adapter) {
        final int max = maxListHeightPx();
        final int listW = Math.max(dp(120), dialogWidthPx() - dp(36));
        final int widthSpec = View.MeasureSpec.makeMeasureSpec(listW, View.MeasureSpec.EXACTLY);
        final int dividerH = Math.max(0, list.getDividerHeight());
        int total = list.getPaddingTop() + list.getPaddingBottom();
        View rowView = null;
        adapter.setMeasuring(true);
        try {
            for (int i = 0; i < adapter.getCount() && total < max; i++) {
                if (i > 0 && dividerH > 0) total += dividerH;
                rowView = adapter.getView(i, rowView, list);
                rowView.measure(widthSpec, View.MeasureSpec.UNSPECIFIED);
                total += rowView.getMeasuredHeight();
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

    private static final class RowViewHolder {
        final ImageView check;
        final ImageView icon;
        final TextView title;
        final TextView sub;
        final TextView time;
        final View delete;
        BookmarkEntity bound;

        RowViewHolder(View v) {
            this.check = v.findViewById(R.id.row_check);
            this.icon = v.findViewById(R.id.row_icon);
            if (this.icon != null) {
                FaviconStore.applyRoundedOutline(this.icon, 4f);
            }
            this.title = v.findViewById(R.id.row_title);
            this.sub = v.findViewById(R.id.row_subtitle);
            this.time = v.findViewById(R.id.row_time);
            this.delete = v.findViewById(R.id.row_delete);
        }
    }

    private final class BookmarkAdapter extends BaseAdapter {
        private List<BookmarkEntity> items = new ArrayList<>();
        private boolean selectionMode = false;
        private Set<String> selectedUrls = new HashSet<>();
        private Consumer<BookmarkEntity> onDelete;

        void setItems(List<BookmarkEntity> newItems) {
            items = newItems != null ? new ArrayList<>(newItems) : new ArrayList<>();
            notifyDataSetChanged();
        }

        void setSelectionState(boolean selectionMode, Set<String> selectedUrls) {
            this.selectionMode = selectionMode;
            this.selectedUrls = selectedUrls != null ? selectedUrls : new HashSet<>();
            notifyDataSetChanged();
        }

        void removeItem(BookmarkEntity target) {
            if (target == null) return;
            for (int i = 0; i < items.size(); i++) {
                final BookmarkEntity candidate = items.get(i);
                if (candidate.id == target.id && target.url.equals(candidate.url)) {
                    items.remove(i);
                    notifyDataSetChanged();
                    return;
                }
            }
        }

        void removeItemsByUrls(Set<String> urlsToRemove) {
            if (urlsToRemove == null || urlsToRemove.isEmpty() || items.isEmpty()) return;
            final List<BookmarkEntity> kept = new ArrayList<>(items.size());
            for (BookmarkEntity b : items) {
                if (b != null && !urlsToRemove.contains(b.url)) {
                    kept.add(b);
                }
            }
            items = kept;
            notifyDataSetChanged();
        }

        private boolean measuring;

        void setMeasuring(boolean measuring) {
            this.measuring = measuring;
        }

        void setOnDelete(Consumer<BookmarkEntity> onDelete) {
            this.onDelete = onDelete;
        }

        @Override public int getCount() { return items.size(); }
        @Override public BookmarkEntity getItem(int position) { return items.get(position); }
        @Override public long getItemId(int position) { return items.get(position).id; }

        @Override
        public View getView(int position, View cv, ViewGroup parent) {
            View v = cv;
            RowViewHolder holder = v != null && v.getTag() instanceof RowViewHolder
                    ? (RowViewHolder) v.getTag() : null;
            if (holder == null) {
                v = LayoutInflater.from(activity).inflate(R.layout.row_bookmark, parent, false);
                holder = new RowViewHolder(v);
                final RowViewHolder h = holder;
                holder.delete.setOnClickListener(x -> {
                    if (onDelete != null && h.bound != null) {
                        onDelete.accept(h.bound);
                    }
                });
                v.setTag(holder);
            }
            final BookmarkEntity item = items.get(position);
            holder.bound = item;
            final String shownUrl = SuggestionRanker.shortUrl(item.url);
            holder.title.setText(item.title.trim().isEmpty() ? shownUrl : item.title);
            holder.sub.setText(shownUrl);
            holder.time.setText(item.createdAt > 0
                    ? DateFormat.getDateFormat(activity).format(new Date(item.createdAt))
                    : "");
            final boolean selected = selectionMode && selectedUrls.contains(item.url);
            if (holder.check != null) {
                holder.check.setVisibility(selectionMode ? View.VISIBLE : View.GONE);
                holder.check.setImageResource(selected
                        ? R.drawable.ic_check_circle_on
                        : R.drawable.ic_check_circle_off);
            }
            if (holder.delete != null) {
                holder.delete.setVisibility(selectionMode ? View.GONE : View.VISIBLE);
            }
            v.setBackgroundResource(selected
                    ? R.drawable.bg_chip_selected
                    : R.drawable.bg_glass_row_selector);
            if (!measuring) {
                FaviconStore.get(activity).bindInto(holder.icon, item.url, R.drawable.ic_globe, true);
            }
            return v;
        }
    }
}
