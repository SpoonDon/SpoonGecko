package com.spoongecko.browser;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * [TABS] Full-screen tab switcher with optional color-coded, collapsible tab groups.
 */
public final class TabSwitcher {

    private static final String TAG = "SpoonGecko";
    private static final long CAPTURE_TIMEOUT_MS = 350L;

    enum FilterMode { ALL, NORMAL, INCOGNITO }

    public interface Host {
        void openNewTab();
        void openNewIncognitoTab();
        void openNewTabInGroup(String groupId);
        void tabsEdited();
        boolean isHomePanelShown();
        void closeAllTabsAndExit();
        void bookmarkTabGroup(TabGroup group);
        void restoreClosedGroup(TabManager.ClosedGroupUndo undo);
        default boolean hasLockedPrivateTabs() { return false; }
        default void reopenTabsInMode(List<Tab> tabs, boolean targetPrivate, boolean closeOriginals) {}
        default void onPendingUndoOnDismiss(TabManager.ClosedGroupUndo undo) {}
    }

    final Activity activity;
    final TabManager tabManager;
    private final GeckoView geckoView;
    final Host host;
    final int touchSlop;
    final int longPressTimeoutMs;
    final Handler handler = new Handler(Looper.getMainLooper());

    final TabSwitcherMenus menus;
    final TabSwitcherGrid grid;
    final TabSwitcherDrag drag;

    private Dialog dialog;
    private View rootView;
    TabSwitcherStage stageView;
    ScrollView scrollView;
    FrameLayout dragOverlay;
    LinearLayout contentContainer;
    private TextView titleText;
    private TextView groupModeBtn;
    private View moreBtn;
    private TextView closeAllBtn;
    private View modeBar;
    private TextView filterAllBtn;
    private TextView filterNormalBtn;
    private TextView filterIncognitoBtn;
    View newTabFab;
    private View undoBar;
    private TextView undoText;
    private TextView undoBtn;
    View dragBar;
    TextView dragHint;
    private View selectionBar;
    private TextView selNewGroupBtn;
    private TextView selAddGroupBtn;
    private TextView selUngroupBtn;
    private TextView selReopenModeBtn;
    private TextView selCloseBtn;

    View activeCardView;
    int lastLayoutContentWidth = -1;
    private boolean opening;
    private int openRequestGeneration = 0;
    private boolean pendingInitialScroll = false;
    private Runnable pendingScrollRunnable = null;

    FilterMode filterMode = FilterMode.ALL;
    boolean selectionMode = false;
    boolean rearrangeMode = false;
    final Set<Tab> selectedTabs = new LinkedHashSet<>();
    final Map<Tab, View> renderedCardViews = new HashMap<>();
    final Map<String, View> renderedGroupViews = new HashMap<>();
    final Map<String, GradientDrawable> renderedGroupBgs = new HashMap<>();
    final Map<View, String> cardParentGroupMap = new HashMap<>();
    final Set<Bitmap> pendingFadeThumbnails = Collections.newSetFromMap(new WeakHashMap<>());
    private Object selectionBackCallback;

    private TabManager.ClosedGroupUndo pendingUndo;
    private final Runnable undoTimeoutRunnable = this::hideUndoBanner;

    public TabSwitcher(Activity activity, TabManager tabManager, GeckoView geckoView, Host host) {
        this.activity = activity;
        this.tabManager = tabManager;
        this.geckoView = geckoView;
        this.host = host;
        this.touchSlop = ViewConfiguration.get(activity).getScaledTouchSlop();
        this.longPressTimeoutMs = ViewConfiguration.getLongPressTimeout();
        this.menus = new TabSwitcherMenus(this);
        this.grid = new TabSwitcherGrid(this);
        this.drag = new TabSwitcherDrag(this);
    }

    Dialog getDialog() {
        return dialog;
    }

    boolean isDialogShowing() {
        return dialog != null && dialog.isShowing();
    }

    // ------------------------------------------------------------------
    // Opening & Preview Capture
    // ------------------------------------------------------------------

    public void open() {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        if (opening || (dialog != null && dialog.isShowing())) return;
        opening = true;
        final int gen = ++openRequestGeneration;
        final OpenOnce once = new OpenOnce(gen);
        boolean started = false;
        try {
            started = startCapture(tabManager.getActiveTab(), once, gen);
        } catch (RuntimeException e) {
            Log.w(TAG, "tab preview could not start", e);
        }
        if (started) handler.postDelayed(once, CAPTURE_TIMEOUT_MS);
        else once.run();
    }

    private final class OpenOnce implements Runnable {
        private final int gen;
        private boolean done;

        OpenOnce(int gen) {
            this.gen = gen;
        }

        @Override public void run() {
            if (done || gen != openRequestGeneration) return;
            done = true;
            opening = false;
            show();
        }
    }

    private boolean startCapture(final Tab tab, final Runnable onDone, final int gen) {
        if (tab == null || tab.awaitingOpen) return false;
        if (tab.isPrivate) {
            tab.thumbnail = null;
            tab.thumbnailUrl = null;
            return false;
        }
        if (tab.url == null || tab.url.isEmpty() || host.isHomePanelShown()) {
            tab.thumbnail = null;
            tab.thumbnailUrl = null;
            return false;
        }
        if (!tab.session.isOpen() || geckoView.getSession() != tab.session) return false;
        final GeckoSession capturedSession = tab.session;
        final String capturedUrl = tab.url == null ? "" : tab.url;
        geckoView.capturePixels()
                .accept(bitmap -> activity.runOnUiThread(() -> {
                    final boolean alive = !activity.isFinishing() && !activity.isDestroyed();
                    final boolean staleOpen = gen != openRequestGeneration;
                    final boolean alreadyOpen = alive && !staleOpen && !opening
                            && dialog != null && dialog.isShowing();
                    final boolean stillValid = alive
                            && !tab.isPrivate
                            && tab.session == capturedSession
                            && capturedUrl.equals(tab.url == null ? "" : tab.url)
                            && !host.isHomePanelShown()
                            && tabManager.getTabs().contains(tab);
                    if (bitmap != null) {
                        try {
                            if (stillValid) {
                                final Bitmap small = TabSwitcherGrid.makeThumbnail(bitmap);
                                if (small != null) {
                                    tab.thumbnail = small;
                                    tab.thumbnailUrl = capturedUrl;
                                    if (alreadyOpen) {
                                        pendingFadeThumbnails.add(small);
                                    }
                                }
                            }
                        } finally {
                            if (!bitmap.isRecycled()) bitmap.recycle();
                        }
                    }
                    if (!alive || staleOpen) return;
                    onDone.run();
                    if (alreadyOpen && stillValid) {
                        grid.applyCapturedThumbnailInPlace(tab);
                    }
                }))
                .exceptionally(e -> {
                    Log.w(TAG, "tab preview failed", e);
                    activity.runOnUiThread(() -> {
                        if (!activity.isFinishing() && !activity.isDestroyed()
                                && gen == openRequestGeneration) {
                            onDone.run();
                        }
                    });
                    return null;
                });
        return true;
    }

    // ------------------------------------------------------------------
    // Window Lifecycle
    // ------------------------------------------------------------------

    private Dialog createSwitcherDialog() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return new Dialog(activity, android.R.style.Theme_Material_NoActionBar);
        }
        return createLegacyBackSwitcherDialog();
    }

    @SuppressWarnings("deprecation")
    private Dialog createLegacyBackSwitcherDialog() {
        return new Dialog(activity, android.R.style.Theme_Material_NoActionBar) {
            @Override
            public void onBackPressed() {
                if (selectionMode) {
                    exitSelectionMode();
                } else if (rearrangeMode) {
                    exitRearrangeMode();
                } else {
                    super.onBackPressed();
                }
            }
        };
    }

    private void show() {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        if (dialog != null && dialog.isShowing()) return;

        selectionMode = false;
        rearrangeMode = false;
        selectedTabs.clear();
        filterMode = FilterMode.ALL;
        drag.resetForShow();
        pendingUndo = null;

        final Dialog d = createSwitcherDialog();
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        d.setContentView(R.layout.dialog_tab_switcher);

        final Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.BLACK));
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT);
            if (Build.VERSION.SDK_INT < 35) {
                setLegacyBarColors(w);
            }
            w.setWindowAnimations(R.style.Animation_SpoonGecko_Switcher);
            if (privateTabCount() > 0) w.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }

        final View root = d.findViewById(R.id.ts_root);
        rootView = root;
        final Tab currentTab = tabManager.getActiveTab();
        if (currentTab != null && currentTab.isPrivate) {
            root.setBackgroundResource(R.drawable.bg_glass_start_backdrop_incognito);
        }
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            final int[] i = systemInsets(insets);
            v.setPadding(i[0], i[1], i[2], i[3]);
            return insets;
        });

        bindViews(d);
        wireControls(d);

        if (stageView != null) {
            stageView.setLiveDragDelegate(new TabSwitcherStage.LiveDragDelegate() {
                @Override public boolean isLiveDragActive() {
                    return drag.isLiveDragActive();
                }

                @Override public void onLiveDragTouchEvent(MotionEvent event) {
                    drag.onLiveDragTouchEvent(event);
                }
            });
        }

        scrollView.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            final int avail = Math.max(dp(160), (r - l) - v.getPaddingLeft() - v.getPaddingRight());
            if (avail != lastLayoutContentWidth && (r - l) > 0 && !drag.isDraggingOrSettling()) {
                lastLayoutContentWidth = avail;
                scrollView.post(this::rebuildContent);
            }
        });

        d.setOnDismissListener(x -> handleDialogDismiss(d));

        dialog = d;
        registerSelectionBackCallback();
        final Rect visible = DialogFit.visibleBounds(activity);
        final int usableW = visible.width() > 0 ? visible.width() : DialogFit.windowWidth(activity);
        lastLayoutContentWidth = Math.max(dp(120), usableW - dp(24));
        pendingInitialScroll = true;
        updateChromeState();
        rebuildContent();
        d.show();
    }

    private void bindViews(Dialog d) {
        titleText = d.findViewById(R.id.ts_title);
        groupModeBtn = d.findViewById(R.id.ts_group_mode);
        moreBtn = d.findViewById(R.id.ts_more);
        closeAllBtn = d.findViewById(R.id.ts_close_all);
        modeBar = d.findViewById(R.id.ts_mode_bar);
        filterAllBtn = d.findViewById(R.id.ts_filter_all);
        filterNormalBtn = d.findViewById(R.id.ts_filter_normal);
        filterIncognitoBtn = d.findViewById(R.id.ts_filter_incognito);
        stageView = d.findViewById(R.id.ts_stage);
        scrollView = d.findViewById(R.id.ts_scroll);
        dragOverlay = d.findViewById(R.id.ts_drag_overlay);
        contentContainer = d.findViewById(R.id.ts_content);
        newTabFab = d.findViewById(R.id.ts_new_tab_fab);
        undoBar = d.findViewById(R.id.ts_undo_bar);
        undoText = d.findViewById(R.id.ts_undo_text);
        undoBtn = d.findViewById(R.id.ts_undo_btn);
        dragBar = d.findViewById(R.id.ts_drag_bar);
        dragHint = d.findViewById(R.id.ts_drag_hint);
        selectionBar = d.findViewById(R.id.ts_selection_bar);
        selNewGroupBtn = d.findViewById(R.id.ts_sel_new_group);
        selAddGroupBtn = d.findViewById(R.id.ts_sel_add_group);
        selUngroupBtn = d.findViewById(R.id.ts_sel_ungroup);
        selReopenModeBtn = d.findViewById(R.id.ts_sel_reopen_mode);
        selCloseBtn = d.findViewById(R.id.ts_sel_close);
    }

    private void wireControls(Dialog d) {
        final View backBtn = d.findViewById(R.id.ts_back);
        MotionPolish.attachPressScale(backBtn, 0.94f);
        backBtn.setOnClickListener(v -> {
            if (selectionMode) exitSelectionMode();
            else if (rearrangeMode) exitRearrangeMode();
            else d.dismiss();
        });
        if (closeAllBtn != null) {
            MotionPolish.attachPressScale(closeAllBtn, 0.95f);
            closeAllBtn.setOnClickListener(v -> menus.confirmCloseAll());
        }
        if (groupModeBtn != null) {
            MotionPolish.attachPressScale(groupModeBtn, 0.95f);
            groupModeBtn.setOnClickListener(v -> {
                if (selectionMode) exitSelectionMode();
                else if (rearrangeMode) exitRearrangeMode();
                else enterSelectionMode(null);
            });
        }
        if (moreBtn != null) {
            MotionPolish.attachPressScale(moreBtn, 0.94f);
            moreBtn.setOnClickListener(v -> menus.openSwitcherMoreMenu());
        }
        if (filterAllBtn != null) filterAllBtn.setOnClickListener(v -> setFilterMode(FilterMode.ALL));
        if (filterNormalBtn != null) filterNormalBtn.setOnClickListener(v -> setFilterMode(FilterMode.NORMAL));
        if (filterIncognitoBtn != null) filterIncognitoBtn.setOnClickListener(v -> setFilterMode(FilterMode.INCOGNITO));
        if (newTabFab != null) {
            MotionPolish.attachPressScale(newTabFab, 0.93f);
            newTabFab.setOnClickListener(v -> {
                final FilterMode currentFilter = filterMode;
                d.dismiss();
                if (currentFilter == FilterMode.INCOGNITO) {
                    host.openNewIncognitoTab();
                } else {
                    host.openNewTab();
                }
            });
        }
        if (undoBtn != null) undoBtn.setOnClickListener(v -> performUndoCloseGroup());
        if (selNewGroupBtn != null) selNewGroupBtn.setOnClickListener(v -> createGroupFromSelection());
        if (selAddGroupBtn != null) selAddGroupBtn.setOnClickListener(v -> addSelectionToExistingGroup());
        if (selUngroupBtn != null) selUngroupBtn.setOnClickListener(v -> ungroupSelection());
        if (selReopenModeBtn != null) selReopenModeBtn.setOnClickListener(v -> reopenSelectionInOtherMode());
        if (selCloseBtn != null) selCloseBtn.setOnClickListener(v -> closeSelection());
    }

    private void handleDialogDismiss(Dialog d) {
        if (dialog != d) return;
        drag.endLiveDragImmediate();
        unregisterSelectionBackCallback(d);
        handler.removeCallbacks(undoTimeoutRunnable);
        menus.dismissSubDialogs();
        if (scrollView != null && pendingScrollRunnable != null) {
            scrollView.removeCallbacks(pendingScrollRunnable);
        }
        if (stageView != null) stageView.setLiveDragDelegate(null);
        dialog = null;
        rootView = null;
        stageView = null;
        scrollView = null;
        dragOverlay = null;
        contentContainer = null;
        titleText = null;
        groupModeBtn = null;
        moreBtn = null;
        closeAllBtn = null;
        modeBar = null;
        filterAllBtn = null;
        filterNormalBtn = null;
        filterIncognitoBtn = null;
        newTabFab = null;
        undoBar = null;
        undoText = null;
        undoBtn = null;
        dragBar = null;
        dragHint = null;
        selectionBar = null;
        selNewGroupBtn = null;
        selAddGroupBtn = null;
        selUngroupBtn = null;
        selReopenModeBtn = null;
        selCloseBtn = null;
        activeCardView = null;
        lastLayoutContentWidth = -1;
        selectionMode = false;
        rearrangeMode = false;
        drag.resetOnDismiss();
        final TabManager.ClosedGroupUndo carryUndo = pendingUndo;
        pendingUndo = null;
        pendingScrollRunnable = null;
        pendingInitialScroll = false;
        selectedTabs.clear();
        renderedCardViews.clear();
        renderedGroupViews.clear();
        renderedGroupBgs.clear();
        cardParentGroupMap.clear();
        if (carryUndo != null
                && !(carryUndo.group != null && carryUndo.group.isPrivate && host.hasLockedPrivateTabs())) {
            host.onPendingUndoOnDismiss(carryUndo);
        }
    }

    void finishScrollAfterRebuild(int savedScrollY) {
        if (scrollView == null) return;
        if (pendingScrollRunnable != null) {
            scrollView.removeCallbacks(pendingScrollRunnable);
            pendingScrollRunnable = null;
        }
        if (pendingInitialScroll) {
            pendingInitialScroll = false;
            final View target = activeCardView;
            pendingScrollRunnable = () -> {
                pendingScrollRunnable = null;
                if (scrollView != null && target != null) {
                    scrollCardIntoView(target);
                }
            };
        } else {
            pendingScrollRunnable = () -> {
                pendingScrollRunnable = null;
                if (scrollView != null) scrollView.scrollTo(0, savedScrollY);
            };
        }
        scrollView.post(pendingScrollRunnable);
    }

    private void scrollCardIntoView(View target) {
        if (scrollView == null || target == null || !target.isAttachedToWindow()) return;
        final Rect rect = new Rect(0, 0, target.getWidth(), target.getHeight());
        try {
            scrollView.offsetDescendantRectToMyCoords(target, rect);
            final int scrollH = scrollView.getHeight();
            if (scrollH <= 0) return;
            final int desiredY = Math.max(0, rect.top - (scrollH - rect.height()) / 2);
            scrollView.scrollTo(0, desiredY);
        } catch (IllegalArgumentException ignored) {
        }
    }

    private static int[] systemInsets(WindowInsets insets) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) return systemInsetsR(insets);
        return legacyInsets(insets);
    }

    @SuppressWarnings("deprecation")
    private static void setLegacyBarColors(Window w) {
        w.setStatusBarColor(Color.BLACK);
        w.setNavigationBarColor(Color.BLACK);
    }

    @SuppressWarnings("deprecation")
    private static int[] legacyInsets(WindowInsets insets) {
        return new int[]{insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom()};
    }

    @android.annotation.TargetApi(Build.VERSION_CODES.R)
    private static int[] systemInsetsR(WindowInsets insets) {
        final android.graphics.Insets i = insets.getInsets(
                WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
        return new int[]{i.left, i.top, i.right, i.bottom};
    }

    public void dismiss() {
        openRequestGeneration++;
        handler.removeCallbacksAndMessages(null);
        drag.endLiveDragImmediate();
        opening = false;
        menus.dismissSubDialogs();
        final Dialog d = dialog;
        dialog = null;
        if (d != null) {
            try { d.dismiss(); } catch (RuntimeException ignored) { }
        }
    }

    void onPrivacyLocked() {
        if (pendingUndo != null && pendingUndo.group != null && pendingUndo.group.isPrivate) {
            hideUndoBanner();
        }
        if (opening || (dialog != null && dialog.isShowing())) {
            pendingUndo = null;
            dismiss();
        }
    }

    public boolean isShowing() {
        return opening || (dialog != null && dialog.isShowing());
    }

    public void refresh() {
        if (dialog == null || !dialog.isShowing() || contentContainer == null) return;
        final Window w = dialog.getWindow();
        if (w != null && privateTabCount() > 0) {
            w.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        if (drag.isDraggingOrSettling()) {
            drag.markPendingRefresh();
            return;
        }
        pruneSelection();
        updateChromeState();
        rebuildContent();
    }

    void rebuildContent() {
        grid.rebuildContentInternal(false);
    }

    boolean isGroupsEnabled() {
        return BrowserSettings.isTabGroupsEnabled(activity);
    }

    private void setFilterMode(FilterMode mode) {
        if (mode == null || mode == filterMode) return;
        filterMode = mode;
        updateChromeState();
        rebuildContent();
    }

    Boolean activePrivateFilter() {
        if (filterMode == FilterMode.NORMAL) return Boolean.FALSE;
        if (filterMode == FilterMode.INCOGNITO) return Boolean.TRUE;
        return null;
    }

    // ------------------------------------------------------------------
    // Chrome State & Selection / Rearrange Modes
    // ------------------------------------------------------------------

    void updateChromeState() {
        final boolean groupsEnabled = isGroupsEnabled();
        if (!groupsEnabled && selectionMode) {
            selectionMode = false;
            selectedTabs.clear();
        }
        final int total = tabManager.count();
        if (rearrangeMode && total <= 1) {
            rearrangeMode = false;
        }
        final int incognito = privateTabCount();
        final int normal = total - incognito;
        if (filterMode == FilterMode.NORMAL && normal == 0) filterMode = FilterMode.ALL;
        if (filterMode == FilterMode.INCOGNITO && incognito == 0) filterMode = FilterMode.ALL;

        if (titleText != null) {
            if (selectionMode) {
                titleText.setText(activity.getString(
                        R.string.tab_switcher_selected_count, selectedTabs.size()));
            } else if (rearrangeMode) {
                titleText.setText(R.string.tab_switcher_rearrange_title);
            } else {
                final int groupCount = groupsEnabled ? tabManager.getGroups().size() : 0;
                final StringBuilder sb = new StringBuilder();
                sb.append(total == 1 ? "1 tab" : total + " tabs");
                if (groupCount > 0) {
                    sb.append(" \u00b7 ").append(groupCount)
                            .append(groupCount == 1 ? " group" : " groups");
                }
                if (incognito > 0) {
                    sb.append(" \u00b7 ").append(incognito).append(" incognito");
                }
                titleText.setText(sb.toString());
            }
        }
        if (groupModeBtn != null) {
            groupModeBtn.setVisibility(
                    (selectionMode || rearrangeMode || groupsEnabled) ? View.VISIBLE : View.GONE);
            groupModeBtn.setText(selectionMode
                    ? activity.getString(R.string.action_cancel)
                    : (rearrangeMode
                    ? activity.getString(R.string.action_done)
                    : activity.getString(R.string.tab_switcher_group_action)));
            groupModeBtn.setBackgroundResource(
                    (selectionMode || rearrangeMode)
                            ? R.drawable.bg_chip_selected : R.drawable.bg_glass_button);
        }
        if (moreBtn != null) {
            moreBtn.setVisibility(
                    !selectionMode && !rearrangeMode && (groupsEnabled || total > 1)
                            ? View.VISIBLE : View.GONE);
        }
        if (closeAllBtn != null) {
            closeAllBtn.setVisibility(
                    (!selectionMode && !rearrangeMode) ? View.VISIBLE : View.GONE);
        }
        final boolean showModeBar = !selectionMode && normal > 0 && incognito > 0;
        if (modeBar != null) {
            modeBar.setVisibility(showModeBar ? View.VISIBLE : View.GONE);
        }
        if (showModeBar) {
            if (filterAllBtn != null) {
                filterAllBtn.setBackgroundResource(filterMode == FilterMode.ALL
                        ? R.drawable.bg_chip_selected : R.drawable.bg_chip);
                filterAllBtn.setTextColor(filterMode == FilterMode.ALL ? 0xFF64B5FF : 0xD9FFFFFF);
            }
            if (filterNormalBtn != null) {
                filterNormalBtn.setText(activity.getString(R.string.tab_switcher_filter_normal, normal));
                filterNormalBtn.setBackgroundResource(filterMode == FilterMode.NORMAL
                        ? R.drawable.bg_chip_selected : R.drawable.bg_chip);
                filterNormalBtn.setTextColor(filterMode == FilterMode.NORMAL ? 0xFF64B5FF : 0xD9FFFFFF);
            }
            if (filterIncognitoBtn != null) {
                filterIncognitoBtn.setText(activity.getString(R.string.tab_switcher_filter_incognito, incognito));
                filterIncognitoBtn.setBackgroundResource(filterMode == FilterMode.INCOGNITO
                        ? R.drawable.bg_glass_tab_button_incognito : R.drawable.bg_chip);
                filterIncognitoBtn.setTextColor(filterMode == FilterMode.INCOGNITO ? 0xFFC8B6FF : 0xB8C8B6FF);
            }
        }
        if (newTabFab != null) {
            newTabFab.setVisibility(
                    (selectionMode || rearrangeMode || drag.isDraggingTab()) ? View.GONE : View.VISIBLE);
        }
        if (dragBar != null && !drag.isDraggingTab()) {
            if (rearrangeMode && !selectionMode) {
                dragBar.setBackgroundResource(R.drawable.bg_glass_dialog);
                if (dragHint != null) dragHint.setText(R.string.tab_switcher_rearrange_hint);
                dragBar.setVisibility(View.VISIBLE);
            } else {
                dragBar.setVisibility(View.GONE);
            }
        }
        if (selectionBar != null) {
            selectionBar.setVisibility(selectionMode ? View.VISIBLE : View.GONE);
        }
        if (selectionMode) {
            updateSelectionActionButtons();
        }
    }

    private void updateSelectionActionButtons() {
        final int count = selectedTabs.size();
        final boolean hasSel = count > 0;
        boolean anyGrouped = false;
        Boolean selPrivate = null;
        for (Tab t : selectedTabs) {
            if (tabManager.getGroupForTab(t) != null) anyGrouped = true;
            if (selPrivate == null) selPrivate = t.isPrivate;
        }
        boolean hasCompatibleExistingGroup = false;
        if (hasSel && selPrivate != null) {
            for (TabGroup g : tabManager.getGroups(selPrivate)) {
                boolean allAlreadyInThis = true;
                for (Tab t : selectedTabs) {
                    if (!g.id.equals(t.groupId)) {
                        allAlreadyInThis = false;
                        break;
                    }
                }
                if (!allAlreadyInThis) {
                    hasCompatibleExistingGroup = true;
                    break;
                }
            }
        }
        if (selNewGroupBtn != null) {
            selNewGroupBtn.setEnabled(hasSel);
            selNewGroupBtn.setAlpha(hasSel ? 1f : 0.4f);
        }
        if (selAddGroupBtn != null) {
            selAddGroupBtn.setVisibility(hasCompatibleExistingGroup ? View.VISIBLE : View.GONE);
        }
        if (selUngroupBtn != null) {
            selUngroupBtn.setVisibility(anyGrouped ? View.VISIBLE : View.GONE);
        }
        if (selReopenModeBtn != null) {
            final int reopenable = countReopenableTabs(selectedTabs);
            final boolean showReopen = hasSel && selPrivate != null && reopenable > 0
                    && !(selPrivate && host.hasLockedPrivateTabs());
            selReopenModeBtn.setVisibility(showReopen ? View.VISIBLE : View.GONE);
            if (showReopen) {
                final boolean toPrivate = !selPrivate;
                selReopenModeBtn.setText(toPrivate
                        ? R.string.tab_switcher_to_incognito
                        : R.string.tab_switcher_to_normal);
                selReopenModeBtn.setTextColor(activity.getColor(toPrivate
                        ? R.color.glass_incognito_accent_text
                        : R.color.glass_text_primary));
                selReopenModeBtn.setBackgroundResource(toPrivate
                        ? R.drawable.bg_glass_tab_button_incognito
                        : R.drawable.bg_glass_button);
            }
        }
        if (selCloseBtn != null) {
            selCloseBtn.setEnabled(hasSel);
            selCloseBtn.setAlpha(hasSel ? 1f : 0.4f);
        }
    }

    private static int countReopenableTabs(Iterable<Tab> tabs) {
        int count = 0;
        for (Tab t : tabs) {
            if (t != null && MainActivity.safeWebUrl(t.url) != null) {
                count++;
            }
        }
        return count;
    }

    private int privateTabCount() {
        int count = 0;
        for (Tab t : tabManager.getTabs()) if (t.isPrivate) count++;
        return count;
    }

    private void registerSelectionBackCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || dialog == null
                || selectionBackCallback != null) {
            return;
        }
        try {
            final android.window.OnBackInvokedCallback cb = () -> {
                if (selectionMode) {
                    exitSelectionMode();
                } else if (rearrangeMode) {
                    exitRearrangeMode();
                } else if (dialog != null) {
                    dialog.dismiss();
                }
            };
            dialog.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_OVERLAY, cb);
            selectionBackCallback = cb;
        } catch (Exception ignored) {
        }
    }

    private void unregisterSelectionBackCallback(Dialog d) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || selectionBackCallback == null || d == null) {
            selectionBackCallback = null;
            return;
        }
        try {
            d.getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(
                    (android.window.OnBackInvokedCallback) selectionBackCallback);
        } catch (Exception ignored) {
        }
        selectionBackCallback = null;
    }

    private void enterSelectionMode(Tab initialSelection) {
        if (!isGroupsEnabled()) return;
        hideUndoBanner();
        rearrangeMode = false;
        selectionMode = true;
        selectedTabs.clear();
        if (initialSelection != null) selectedTabs.add(initialSelection);
        registerSelectionBackCallback();
        updateChromeState();
        rebuildContent();
    }

    void exitSelectionMode() {
        selectionMode = false;
        selectedTabs.clear();
        updateChromeState();
        rebuildContent();
    }

    void enterRearrangeMode() {
        if (selectionMode) return;
        if (tabManager.count() <= 1) {
            Toast.makeText(activity, R.string.tab_switcher_rearrange_need_two, Toast.LENGTH_SHORT).show();
            return;
        }
        final Boolean privFilter = activePrivateFilter();
        if (privFilter != null) {
            int visibleCount = 0;
            for (Tab t : tabManager.getTabs()) {
                if (t != null && t.isPrivate == privFilter) visibleCount++;
            }
            if (visibleCount <= 1) {
                filterMode = FilterMode.ALL;
            }
        }
        hideUndoBanner();
        rearrangeMode = true;
        registerSelectionBackCallback();
        updateChromeState();
        rebuildContent();
    }

    private void exitRearrangeMode() {
        if (!rearrangeMode) return;
        rearrangeMode = false;
        updateChromeState();
        rebuildContent();
    }

    private void pruneSelection() {
        selectedTabs.retainAll(tabManager.getTabs());
    }

    void toggleTabSelection(Tab t) {
        if (t == null) return;
        if (selectedTabs.contains(t)) {
            selectedTabs.remove(t);
        } else {
            // Enforce private/normal separation inside selection so groups never mix modes.
            if (!selectedTabs.isEmpty()) {
                final Tab first = selectedTabs.iterator().next();
                if (first.isPrivate != t.isPrivate) {
                    Toast.makeText(activity, R.string.tab_group_mix_blocked, Toast.LENGTH_SHORT).show();
                    return;
                }
            }
            selectedTabs.add(t);
        }
        final View cardView = renderedCardViews.get(t);
        if (cardView != null) {
            grid.bindCardSelectionVisual(cardView, t);
        }
        updateChromeState();
    }

    private void createGroupFromSelection() {
        if (selectedTabs.isEmpty()) return;
        final List<Tab> targets = new ArrayList<>(selectedTabs);
        menus.showSubDialog(TabGroupDialogs.showGroupEditor(
                activity,
                activity.getString(R.string.tab_switcher_new_group),
                TabGroup.suggestTitleForTabs(targets),
                tabManager.nextSuggestedColorIndex(),
                activity.getString(R.string.action_ok),
                (title, colorIdx) -> {
                    tabManager.createGroup(title, colorIdx, targets);
                    host.tabsEdited();
                    exitSelectionMode();
                },
                menus::clearSubDialogRef));
    }

    private void addSelectionToExistingGroup() {
        if (selectedTabs.isEmpty()) return;
        final List<Tab> targets = new ArrayList<>(selectedTabs);
        final boolean priv = targets.get(0).isPrivate;
        final List<TabGroup> compatible = tabManager.getGroups(priv);
        if (compatible.isEmpty()) {
            createGroupFromSelection();
            return;
        }
        menus.showSubDialog(TabGroupDialogs.showGroupPicker(
                activity,
                compatible,
                tabManager,
                null,
                picked -> {
                    for (Tab t : targets) {
                        tabManager.addTabToGroup(t, picked.id);
                    }
                    host.tabsEdited();
                    exitSelectionMode();
                },
                this::createGroupFromSelection,
                menus::clearSubDialogRef));
    }

    private void ungroupSelection() {
        if (selectedTabs.isEmpty()) return;
        for (Tab t : new ArrayList<>(selectedTabs)) {
            tabManager.removeTabFromGroup(t);
        }
        host.tabsEdited();
        exitSelectionMode();
    }

    private void reopenSelectionInOtherMode() {
        if (selectedTabs.isEmpty()) return;
        final List<Tab> targets = new ArrayList<>();
        Boolean sourcePrivate = null;
        for (Tab t : selectedTabs) {
            if (t != null && MainActivity.safeWebUrl(t.url) != null) {
                if (sourcePrivate == null) sourcePrivate = t.isPrivate;
                if (t.isPrivate == sourcePrivate) {
                    targets.add(t);
                }
            }
        }
        if (targets.isEmpty() || sourcePrivate == null) return;
        menus.confirmReopenTabsInMode(targets, !sourcePrivate, true);
    }

    private void closeSelection() {
        if (selectedTabs.isEmpty()) return;
        final List<Tab> all = tabManager.getTabs();
        if (selectedTabs.size() >= all.size()) {
            menus.confirmCloseAll();
            return;
        }
        final List<Tab> targets = new ArrayList<>(selectedTabs);
        selectedTabs.clear();
        selectionMode = false;
        tabManager.closeTabs(targets);
        host.tabsEdited();
        refresh();
    }

    // ------------------------------------------------------------------
    // Tab Actions & Undo Banner
    // ------------------------------------------------------------------

    void select(Tab t) {
        final int idx = tabManager.getTabs().indexOf(t);
        if (idx >= 0) tabManager.switchTo(idx);
        final Dialog d = dialog;
        if (d != null) d.dismiss();
    }

    void closeTab(Tab t) {
        final List<Tab> all = tabManager.getTabs();
        final int at = all.indexOf(t);
        if (at < 0) {
            refresh();
            return;
        }
        if (all.size() == 1) {
            closeEverythingAndExit();
            return;
        }
        tabManager.closeTab(at);
        host.tabsEdited();
        refresh();
    }

    void closeWithAnimation(final View card, final Tab t) {
        final Dialog expectedDialog = dialog;
        card.animate().cancel();
        card.setEnabled(false);
        card.setOnTouchListener(null);
        card.animate().alpha(0f).scaleX(0.85f).scaleY(0.85f).setDuration(120)
                .withEndAction(() -> {
                    if (dialog == expectedDialog && expectedDialog != null && expectedDialog.isShowing()) {
                        closeTab(t);
                    }
                }).start();
    }

    void closeEverythingAndExit() {
        pendingUndo = null;
        final Dialog d = dialog;
        if (d != null) d.dismiss();
        host.closeAllTabsAndExit();
    }

    void showUndoBanner(TabManager.ClosedGroupUndo undo) {
        if (undo == null || undoBar == null || undoText == null) return;
        handler.removeCallbacks(undoTimeoutRunnable);
        pendingUndo = undo;
        final String label = undo.group.displayTitle(activity.getString(R.string.tab_group_default_name));
        undoText.setText(activity.getString(R.string.tab_group_closed_undo, label, undo.tabs.size()));
        undoBar.setVisibility(View.VISIBLE);
        handler.postDelayed(undoTimeoutRunnable, 5500L);
    }

    void hideUndoBanner() {
        handler.removeCallbacks(undoTimeoutRunnable);
        pendingUndo = null;
        if (undoBar != null) undoBar.setVisibility(View.GONE);
    }

    private void performUndoCloseGroup() {
        final TabManager.ClosedGroupUndo undo = pendingUndo;
        hideUndoBanner();
        if (undo == null) return;
        if (undo.group != null && undo.group.isPrivate && host.hasLockedPrivateTabs()) {
            dismiss();
            host.restoreClosedGroup(undo);
            return;
        }
        if (undo.group != null
                && ((filterMode == FilterMode.NORMAL && undo.group.isPrivate)
                || (filterMode == FilterMode.INCOGNITO && !undo.group.isPrivate))) {
            filterMode = FilterMode.ALL;
        }
        host.restoreClosedGroup(undo);
        refresh();
    }

    int dp(int v) {
        return BrowserDialogs.dp(activity, v);
    }

    static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}
