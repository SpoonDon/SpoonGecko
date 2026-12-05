package com.spoongecko.browser;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.mozilla.geckoview.GeckoView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * [TABS] Full-screen tab switcher with optional color-coded, collapsible tab groups.
 */
public final class TabSwitcher {

    private static final String TAG = "SpoonGecko";
    private static final float THUMB_RATIO = 1.15f;
    private static final int THUMB_WIDTH_PX = 320;
    private static final long CAPTURE_TIMEOUT_MS = 350L;
    private static final Paint THUMB_PAINT = new Paint(Paint.FILTER_BITMAP_FLAG);

    private static final int INCOGNITO_DOT = 0xFF6E4BD8;
    private static final int INCOGNITO_PREVIEW_BG = 0xFF1E1535;
    private static final int INCOGNITO_PLACEHOLDER = 0xAAC8B6FF;
    private static final int NORMAL_PREVIEW_BG = 0xFF0C0C0C;
    private static final int NORMAL_PLACEHOLDER = 0x66FFFFFF;

    private static final int[] AVATAR_COLORS = {
            0xFF5E5CE6, 0xFF0A84FF, 0xFF30B0C7, 0xFF32A852,
            0xFFD99A00, 0xFFE8590C, 0xFFD6336C, 0xFF7048E8
    };

    public interface Host {
        void openNewTab();
        void openNewTabInGroup(String groupId);
        void tabsEdited();
        boolean isHomePanelShown();
        void closeAllTabsAndExit();
    }

    private final Activity activity;
    private final TabManager tabManager;
    private final GeckoView geckoView;
    private final Host host;
    private final int touchSlop;
    private final int longPressTimeoutMs;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private Dialog dialog;
    private Dialog confirm;
    private Dialog subDialog;
    private ScrollView scrollView;
    private LinearLayout contentContainer;
    private TextView titleText;
    private TextView groupModeBtn;
    private TextView closeAllBtn;
    private View newTabFab;
    private View selectionBar;
    private TextView selNewGroupBtn;
    private TextView selAddGroupBtn;
    private TextView selUngroupBtn;
    private TextView selCloseBtn;

    private View activeCardView;
    private int lastLayoutContentWidth = -1;
    private boolean opening;
    private boolean pendingInitialScroll = false;

    private boolean selectionMode = false;
    private final Set<Tab> selectedTabs = new LinkedHashSet<>();
    private final Map<Tab, View> renderedCardViews = new HashMap<>();

    public TabSwitcher(Activity activity, TabManager tabManager, GeckoView geckoView, Host host) {
        this.activity = activity;
        this.tabManager = tabManager;
        this.geckoView = geckoView;
        this.host = host;
        this.touchSlop = ViewConfiguration.get(activity).getScaledTouchSlop();
        this.longPressTimeoutMs = ViewConfiguration.getLongPressTimeout();
    }

    // ------------------------------------------------------------------
    // Opening
    // ------------------------------------------------------------------

    public void open() {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        if (opening || (dialog != null && dialog.isShowing())) return;
        opening = true;
        final OpenOnce once = new OpenOnce();
        boolean started = false;
        try {
            started = startCapture(tabManager.getActiveTab(), once);
        } catch (RuntimeException e) {
            Log.w(TAG, "tab preview could not start", e);
        }
        if (started) handler.postDelayed(once, CAPTURE_TIMEOUT_MS);
        else once.run();
    }

    private final class OpenOnce implements Runnable {
        private boolean done;

        @Override public void run() {
            if (done) return;
            done = true;
            opening = false;
            show();
        }
    }

    private boolean startCapture(final Tab tab, final Runnable onDone) {
        if (tab == null || tab.awaitingOpen) return false;
        if (tab.isPrivate) {
            tab.thumbnail = null;
            return false;
        }
        if (tab.url == null || tab.url.isEmpty() || host.isHomePanelShown()) {
            tab.thumbnail = null;
            return false;
        }
        if (!tab.session.isOpen() || geckoView.getSession() != tab.session) return false;
        geckoView.capturePixels()
                .accept(bitmap -> activity.runOnUiThread(() -> {
                    if (bitmap != null) {
                        try {
                            final Bitmap small = makeThumbnail(bitmap);
                            if (small != null) tab.thumbnail = small;
                        } finally {
                            if (!bitmap.isRecycled()) bitmap.recycle();
                        }
                    }
                    final boolean alreadyOpen = !opening && dialog != null && dialog.isShowing();
                    onDone.run();
                    if (alreadyOpen) refresh();
                }))
                .exceptionally(e -> {
                    Log.w(TAG, "tab preview failed", e);
                    activity.runOnUiThread(onDone);
                    return null;
                });
        return true;
    }

    private static Bitmap makeThumbnail(Bitmap src) {
        try {
            final int sw = src.getWidth();
            final int sh = src.getHeight();
            if (sw <= 0 || sh <= 0) return null;
            final int tw = Math.min(THUMB_WIDTH_PX, sw);
            final int th = Math.round(tw * THUMB_RATIO);
            final float scale = Math.max(tw / (float) sw, th / (float) sh);
            final int srcW = Math.min(sw, Math.round(tw / scale));
            final int srcH = Math.min(sh, Math.round(th / scale));
            final int srcX = (sw - srcW) / 2;
            final Bitmap out = Bitmap.createBitmap(tw, th, Bitmap.Config.RGB_565);
            final Canvas canvas = new Canvas(out);
            canvas.drawColor(Color.BLACK);
            canvas.drawBitmap(src, new Rect(srcX, 0, srcX + srcW, srcH),
                    new Rect(0, 0, tw, th), THUMB_PAINT);
            return out;
        } catch (RuntimeException | OutOfMemoryError e) {
            Log.w(TAG, "tab preview could not be scaled", e);
            return null;
        }
    }

    // ------------------------------------------------------------------
    // Window
    // ------------------------------------------------------------------

    @SuppressWarnings("deprecation")
    private void show() {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        if (dialog != null && dialog.isShowing()) return;

        selectionMode = false;
        selectedTabs.clear();

        final Dialog d = new Dialog(activity, android.R.style.Theme_Material_NoActionBar) {
            @Override
            public void onBackPressed() {
                if (selectionMode) {
                    exitSelectionMode();
                } else {
                    super.onBackPressed();
                }
            }
        };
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
        final Tab currentTab = tabManager.getActiveTab();
        if (currentTab != null && currentTab.isPrivate) {
            root.setBackgroundResource(R.drawable.bg_glass_start_backdrop_incognito);
        }
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            final int[] i = systemInsets(insets);
            v.setPadding(i[0], i[1], i[2], i[3]);
            return insets;
        });

        titleText = d.findViewById(R.id.ts_title);
        groupModeBtn = d.findViewById(R.id.ts_group_mode);
        closeAllBtn = d.findViewById(R.id.ts_close_all);
        scrollView = d.findViewById(R.id.ts_scroll);
        contentContainer = d.findViewById(R.id.ts_content);
        newTabFab = d.findViewById(R.id.ts_new_tab_fab);
        selectionBar = d.findViewById(R.id.ts_selection_bar);
        selNewGroupBtn = d.findViewById(R.id.ts_sel_new_group);
        selAddGroupBtn = d.findViewById(R.id.ts_sel_add_group);
        selUngroupBtn = d.findViewById(R.id.ts_sel_ungroup);
        selCloseBtn = d.findViewById(R.id.ts_sel_close);

        d.findViewById(R.id.ts_back).setOnClickListener(v -> {
            if (selectionMode) exitSelectionMode();
            else d.dismiss();
        });
        if (closeAllBtn != null) {
            closeAllBtn.setOnClickListener(v -> confirmCloseAll());
        }
        if (groupModeBtn != null) {
            groupModeBtn.setOnClickListener(v -> {
                if (selectionMode) exitSelectionMode();
                else enterSelectionMode(null);
            });
        }
        if (newTabFab != null) {
            newTabFab.setOnClickListener(v -> {
                d.dismiss();
                host.openNewTab();
            });
        }
        if (selNewGroupBtn != null) {
            selNewGroupBtn.setOnClickListener(v -> createGroupFromSelection());
        }
        if (selAddGroupBtn != null) {
            selAddGroupBtn.setOnClickListener(v -> addSelectionToExistingGroup());
        }
        if (selUngroupBtn != null) {
            selUngroupBtn.setOnClickListener(v -> ungroupSelection());
        }
        if (selCloseBtn != null) {
            selCloseBtn.setOnClickListener(v -> closeSelection());
        }

        scrollView.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            final int avail = Math.max(dp(160), (r - l) - v.getPaddingLeft() - v.getPaddingRight());
            if (avail != lastLayoutContentWidth && (r - l) > 0) {
                lastLayoutContentWidth = avail;
                scrollView.post(this::rebuildContent);
            }
        });

        d.setOnDismissListener(x -> {
            if (dialog == d) {
                dismissSubDialogs();
                dialog = null;
                scrollView = null;
                contentContainer = null;
                titleText = null;
                groupModeBtn = null;
                closeAllBtn = null;
                newTabFab = null;
                selectionBar = null;
                selNewGroupBtn = null;
                selAddGroupBtn = null;
                selUngroupBtn = null;
                selCloseBtn = null;
                activeCardView = null;
                lastLayoutContentWidth = -1;
                selectionMode = false;
                selectedTabs.clear();
                renderedCardViews.clear();
            }
        });

        dialog = d;
        final Rect visible = DialogFit.visibleBounds(activity);
        final int usableW = visible.width() > 0 ? visible.width() : DialogFit.windowWidth(activity);
        lastLayoutContentWidth = Math.max(dp(120), usableW - dp(24));
        pendingInitialScroll = true;
        updateChromeState();
        rebuildContent();
        d.show();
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
        handler.removeCallbacksAndMessages(null);
        opening = false;
        dismissSubDialogs();
        final Dialog d = dialog;
        dialog = null;
        if (d != null) {
            try { d.dismiss(); } catch (RuntimeException ignored) { }
        }
    }

    private void dismissSubDialogs() {
        final Dialog c = confirm;
        confirm = null;
        if (c != null) {
            try { c.dismiss(); } catch (RuntimeException ignored) { }
        }
        final Dialog s = subDialog;
        subDialog = null;
        if (s != null) {
            try { s.dismiss(); } catch (RuntimeException ignored) { }
        }
    }

    public boolean isShowing() {
        return opening || (dialog != null && dialog.isShowing());
    }

    public void refresh() {
        if (dialog == null || !dialog.isShowing() || contentContainer == null) return;
        pruneSelection();
        updateChromeState();
        rebuildContent();
    }

    private boolean isGroupsEnabled() {
        return BrowserSettings.isTabGroupsEnabled(activity);
    }

    private void updateChromeState() {
        final boolean groupsEnabled = isGroupsEnabled();
        if (!groupsEnabled && selectionMode) {
            selectionMode = false;
            selectedTabs.clear();
        }
        if (titleText != null) {
            if (selectionMode) {
                titleText.setText(activity.getString(
                        R.string.tab_switcher_selected_count, selectedTabs.size()));
            } else {
                final int n = tabManager.count();
                final int incognito = privateTabCount();
                final int groupCount = groupsEnabled ? tabManager.getGroups().size() : 0;
                final StringBuilder sb = new StringBuilder();
                sb.append(n == 1 ? "1 tab" : n + " tabs");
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
            groupModeBtn.setVisibility(groupsEnabled ? View.VISIBLE : View.GONE);
            groupModeBtn.setText(selectionMode
                    ? activity.getString(R.string.action_cancel)
                    : activity.getString(R.string.tab_switcher_group_action));
            groupModeBtn.setBackgroundResource(
                    selectionMode ? R.drawable.bg_chip_selected : R.drawable.bg_glass_button);
        }
        if (closeAllBtn != null) {
            closeAllBtn.setVisibility(selectionMode ? View.GONE : View.VISIBLE);
        }
        if (newTabFab != null) {
            newTabFab.setVisibility(selectionMode ? View.GONE : View.VISIBLE);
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
        if (selCloseBtn != null) {
            selCloseBtn.setEnabled(hasSel);
            selCloseBtn.setAlpha(hasSel ? 1f : 0.4f);
        }
    }

    private int privateTabCount() {
        int count = 0;
        for (Tab t : tabManager.getTabs()) if (t.isPrivate) count++;
        return count;
    }

    // ------------------------------------------------------------------
    // Selection Mode
    // ------------------------------------------------------------------

    private void enterSelectionMode(Tab initialSelection) {
        if (!isGroupsEnabled()) return;
        selectionMode = true;
        selectedTabs.clear();
        if (initialSelection != null) selectedTabs.add(initialSelection);
        updateChromeState();
        rebuildContent();
    }

    private void exitSelectionMode() {
        selectionMode = false;
        selectedTabs.clear();
        updateChromeState();
        rebuildContent();
    }

    private void pruneSelection() {
        final List<Tab> current = tabManager.getTabs();
        selectedTabs.retainAll(current);
    }

    private void toggleTabSelection(Tab t) {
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
            bindCardSelectionVisual(cardView, t);
        }
        updateChromeState();
    }

    private void createGroupFromSelection() {
        if (selectedTabs.isEmpty()) return;
        final List<Tab> targets = new ArrayList<>(selectedTabs);
        showSubDialog(TabGroupDialogs.showGroupEditor(
                activity,
                activity.getString(R.string.tab_switcher_new_group),
                "",
                tabManager.nextSuggestedColorIndex(),
                activity.getString(R.string.action_ok),
                (title, colorIdx) -> {
                    tabManager.createGroup(title, colorIdx, targets);
                    host.tabsEdited();
                    exitSelectionMode();
                },
                this::clearSubDialogRef));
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
        showSubDialog(TabGroupDialogs.showGroupPicker(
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
                this::clearSubDialogRef));
    }

    private void ungroupSelection() {
        if (selectedTabs.isEmpty()) return;
        for (Tab t : new ArrayList<>(selectedTabs)) {
            tabManager.removeTabFromGroup(t);
        }
        host.tabsEdited();
        exitSelectionMode();
    }

    private void closeSelection() {
        if (selectedTabs.isEmpty()) return;
        final List<Tab> all = tabManager.getTabs();
        if (selectedTabs.size() >= all.size()) {
            closeEverythingAndExit();
            return;
        }
        final List<Tab> targets = new ArrayList<>(selectedTabs);
        selectedTabs.clear();
        selectionMode = false;

        final Tab active = tabManager.getActiveTab();
        if (active != null && targets.contains(active)) {
            for (Tab candidate : all) {
                if (!targets.contains(candidate)) {
                    final int keepIdx = tabManager.getTabs().indexOf(candidate);
                    if (keepIdx >= 0) tabManager.switchTo(keepIdx);
                    break;
                }
            }
        }
        for (Tab t : targets) {
            final int idx = tabManager.getTabs().indexOf(t);
            if (idx >= 0) tabManager.closeTab(idx);
        }
        host.tabsEdited();
        refresh();
    }

    // ------------------------------------------------------------------
    // Building the Responsive Grouped / Flat Grid
    // ------------------------------------------------------------------

    private void rebuildContent() {
        if (contentContainer == null || scrollView == null) return;
        final int savedScrollY = scrollView.getScrollY();

        renderedCardViews.clear();
        activeCardView = null;
        contentContainer.removeAllViews();

        final Rect visible = DialogFit.visibleBounds(activity);
        final int usableW = visible.width() > 0 ? visible.width() : DialogFit.windowWidth(activity);
        final int availW = lastLayoutContentWidth > 0
                ? lastLayoutContentWidth : Math.max(dp(120), usableW - dp(24));

        final List<Tab> allTabs = tabManager.getTabs();
        final boolean groupsEnabled = isGroupsEnabled();

        if (!groupsEnabled) {
            renderFlatChunk(contentContainer, allTabs, availW, true);
            finishScrollAfterRebuild(savedScrollY);
            return;
        }

        final Set<String> renderedGroups = new HashSet<>();
        final List<Tab> pendingUngrouped = new ArrayList<>();
        boolean firstSection = true;

        for (Tab t : allTabs) {
            final TabGroup group = tabManager.getGroupForTab(t);
            if (group == null) {
                pendingUngrouped.add(t);
                continue;
            }
            if (!pendingUngrouped.isEmpty()) {
                renderFlatChunk(contentContainer, pendingUngrouped, availW, false);
                pendingUngrouped.clear();
                firstSection = false;
            }
            if (!renderedGroups.contains(group.id)) {
                renderedGroups.add(group.id);
                final View groupBox = buildGroupSection(group, tabManager.getGroupTabs(group.id), availW);
                final LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                if (!firstSection) glp.topMargin = dp(12);
                contentContainer.addView(groupBox, glp);
                firstSection = false;
            }
        }

        // Trailing ungrouped tabs + the "+ New tab" card (only added when not in selection mode).
        if (!pendingUngrouped.isEmpty() || !selectionMode) {
            final LinearLayout wrapper = new LinearLayout(activity);
            wrapper.setOrientation(LinearLayout.VERTICAL);
            renderFlatChunk(wrapper, pendingUngrouped, availW, !selectionMode);
            final LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (!firstSection) wlp.topMargin = dp(12);
            contentContainer.addView(wrapper, wlp);
        }

        finishScrollAfterRebuild(savedScrollY);
    }

    private void finishScrollAfterRebuild(int savedScrollY) {
        if (scrollView == null) return;
        if (pendingInitialScroll) {
            final View target = activeCardView;
            scrollView.post(() -> {
                pendingInitialScroll = false;
                if (scrollView != null && target != null) {
                    scrollCardIntoView(target);
                }
            });
        } else {
            scrollView.post(() -> {
                if (scrollView != null) scrollView.scrollTo(0, savedScrollY);
            });
        }
    }

    private void renderFlatChunk(LinearLayout parent, List<Tab> tabs, int availW, boolean appendAddCard) {
        final int gap = dp(12);
        final int cols = availW < dp(248) ? 1 : Math.max(2, (availW + gap) / (dp(156) + gap));
        final int cardW = Math.max(dp(80), (availW - gap * (cols - 1)) / cols);
        final int previewH = Math.round(cardW * THUMB_RATIO);

        final int totalItems = tabs.size() + (appendAddCard ? 1 : 0);
        int idx = 0;
        boolean firstRow = parent.getChildCount() == 0;
        while (idx < totalItems) {
            final LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setClipChildren(false);
            for (int c = 0; c < cols && idx < totalItems; c++, idx++) {
                final View itemView;
                if (idx < tabs.size()) {
                    itemView = createTabCardView(tabs.get(idx), previewH, row);
                } else {
                    itemView = createAddCardView(previewH, row);
                }
                final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        cardW, ViewGroup.LayoutParams.WRAP_CONTENT);
                if (c > 0) lp.setMarginStart(gap);
                row.addView(itemView, lp);
            }
            final LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (!firstRow) rlp.topMargin = gap;
            parent.addView(row, rlp);
            firstRow = false;
        }
    }

    private View buildGroupSection(TabGroup group, List<Tab> members, int availW) {
        final LinearLayout container = new LinearLayout(activity);
        container.setOrientation(LinearLayout.VERTICAL);

        final GradientDrawable boxBg = new GradientDrawable();
        boxBg.setCornerRadius(dp(16));
        boxBg.setColor(group.fillColor(0x16));
        boxBg.setStroke(Math.max(1, dp(1)), group.fillColor(0x66));
        container.setBackground(boxBg);
        container.setClipToOutline(true);

        final int innerPad = dp(10);
        container.setPadding(innerPad, dp(6), innerPad, dp(10));

        // Header bar
        final LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setMinimumHeight(dp(48));

        final LinearLayout toggleArea = new LinearLayout(activity);
        toggleArea.setOrientation(LinearLayout.HORIZONTAL);
        toggleArea.setGravity(Gravity.CENTER_VERTICAL);
        toggleArea.setMinimumHeight(dp(48));
        toggleArea.setPadding(dp(4), 0, dp(4), 0);
        toggleArea.setClickable(true);
        toggleArea.setFocusable(true);
        toggleArea.setContentDescription(activity.getString(R.string.cd_tab_group_toggle_collapse));
        toggleArea.setBackgroundResource(R.drawable.bg_glass_row_selector);

        final View colorDot = new View(activity);
        final GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(group.accentColor());
        colorDot.setBackground(dotBg);
        final LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(12), dp(12));
        dlp.setMarginEnd(dp(8));
        toggleArea.addView(colorDot, dlp);

        final TextView titleView = new TextView(activity);
        titleView.setText(group.displayTitle(activity.getString(R.string.tab_group_default_name)));
        titleView.setTextColor(0xF5FFFFFF);
        titleView.setTextSize(14f);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        final LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        toggleArea.addView(titleView, tlp);

        final TextView countChip = new TextView(activity);
        countChip.setText(String.valueOf(members.size()));
        countChip.setTextColor(0xF5FFFFFF);
        countChip.setTextSize(11.5f);
        countChip.setTypeface(null, Typeface.BOLD);
        countChip.setPadding(dp(8), dp(2), dp(8), dp(2));
        final GradientDrawable countBg = new GradientDrawable();
        countBg.setCornerRadius(dp(999));
        countBg.setColor(group.fillColor(0x38));
        countBg.setStroke(Math.max(1, dp(1)), group.fillColor(0x80));
        countChip.setBackground(countBg);
        final LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.setMarginStart(dp(8));
        toggleArea.addView(countChip, clp);

        final ImageView chevron = new ImageView(activity);
        chevron.setImageResource(R.drawable.ic_arrow_down);
        chevron.setColorFilter(0xCCFFFFFF, PorterDuff.Mode.SRC_IN);
        chevron.setRotation(group.collapsed ? 0f : 180f);
        final LinearLayout.LayoutParams chlp = new LinearLayout.LayoutParams(dp(20), dp(20));
        chlp.setMarginStart(dp(6));
        chlp.setMarginEnd(dp(4));
        toggleArea.addView(chevron, chlp);

        toggleArea.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            tabManager.toggleGroupCollapsed(group.id);
            host.tabsEdited();
        });
        header.addView(toggleArea, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (!selectionMode) {
            final android.widget.ImageButton addBtn = new android.widget.ImageButton(activity);
            addBtn.setImageResource(R.drawable.ic_add);
            addBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            addBtn.setColorFilter(0xF5FFFFFF, PorterDuff.Mode.SRC_IN);
            addBtn.setBackgroundResource(R.drawable.bg_glass_row_selector);
            addBtn.setPadding(dp(12), dp(12), dp(12), dp(12));
            addBtn.setContentDescription(activity.getString(R.string.cd_tab_group_add_tab));
            addBtn.setOnClickListener(v -> {
                final Dialog d = dialog;
                if (d != null) d.dismiss();
                host.openNewTabInGroup(group.id);
            });
            header.addView(addBtn, new LinearLayout.LayoutParams(dp(48), dp(48)));

            final android.widget.ImageButton moreBtn = new android.widget.ImageButton(activity);
            moreBtn.setImageResource(R.drawable.ic_more_vert);
            moreBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            moreBtn.setColorFilter(0xCCFFFFFF, PorterDuff.Mode.SRC_IN);
            moreBtn.setBackgroundResource(R.drawable.bg_glass_row_selector);
            moreBtn.setPadding(dp(12), dp(12), dp(12), dp(12));
            moreBtn.setContentDescription(activity.getString(R.string.cd_tab_group_options));
            moreBtn.setOnClickListener(v -> openGroupMenu(group));
            header.addView(moreBtn, new LinearLayout.LayoutParams(dp(48), dp(48)));
        }

        container.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        if (group.collapsed) {
            container.addView(buildCollapsedPreviewStrip(group, members));
        } else {
            final int gap = dp(10);
            final int innerW = Math.max(dp(100), availW - innerPad * 2);
            final int cols = innerW < dp(232) ? 1 : Math.max(2, (innerW + gap) / (dp(148) + gap));
            final int cardW = Math.max(dp(76), (innerW - gap * (cols - 1)) / cols);
            final int previewH = Math.round(cardW * THUMB_RATIO);

            int idx = 0;
            while (idx < members.size()) {
                final LinearLayout row = new LinearLayout(activity);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setClipChildren(false);
                for (int c = 0; c < cols && idx < members.size(); c++, idx++) {
                    final View card = createTabCardView(members.get(idx), previewH, row);
                    final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                            cardW, ViewGroup.LayoutParams.WRAP_CONTENT);
                    if (c > 0) lp.setMarginStart(gap);
                    row.addView(card, lp);
                }
                final LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.topMargin = dp(8);
                container.addView(row, rlp);
            }
        }
        return container;
    }

    private View buildCollapsedPreviewStrip(TabGroup group, List<Tab> members) {
        final LinearLayout strip = new LinearLayout(activity);
        strip.setOrientation(LinearLayout.HORIZONTAL);
        strip.setGravity(Gravity.CENTER_VERTICAL);
        strip.setMinimumHeight(dp(48));
        strip.setPadding(dp(2), dp(2), dp(2), 0);
        strip.setClickable(true);
        strip.setFocusable(true);
        strip.setContentDescription(activity.getString(R.string.cd_tab_group_toggle_collapse));
        strip.setOnClickListener(v -> {
            tabManager.toggleGroupCollapsed(group.id);
            host.tabsEdited();
        });

        final int maxChips = 3;
        final int showCount = Math.min(maxChips, members.size());
        for (int i = 0; i < showCount; i++) {
            final Tab t = members.get(i);
            final LinearLayout chip = new LinearLayout(activity);
            chip.setOrientation(LinearLayout.HORIZONTAL);
            chip.setGravity(Gravity.CENTER_VERTICAL);
            chip.setBackgroundResource(R.drawable.bg_chip);
            chip.setPadding(dp(8), dp(6), dp(8), dp(6));

            final String site = hostOf(t.url);
            final String label = !isBlank(t.title) ? t.title
                    : (!site.isEmpty() ? site : (t.isPrivate ? "Incognito" : "New tab"));

            final TextView tv = new TextView(activity);
            tv.setText(label);
            tv.setTextColor(0xD9FFFFFF);
            tv.setTextSize(11.5f);
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            chip.addView(tv);

            final LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) clp.setMarginStart(dp(6));
            strip.addView(chip, clp);
        }

        if (members.size() > maxChips) {
            final TextView more = new TextView(activity);
            more.setText("+" + (members.size() - maxChips));
            more.setTextColor(0xB3FFFFFF);
            more.setTextSize(11.5f);
            more.setTypeface(null, Typeface.BOLD);
            more.setPadding(dp(8), dp(6), dp(8), dp(6));
            more.setBackgroundResource(R.drawable.bg_chip);
            final LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            mlp.setMarginStart(dp(6));
            strip.addView(more, mlp);
        }

        final LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(4);
        strip.setLayoutParams(slp);
        return strip;
    }

    private View createAddCardView(int previewHeight, ViewGroup parent) {
        final View addView = activity.getLayoutInflater().inflate(
                R.layout.item_tab_add_card, parent, false);
        final View body = addView.findViewById(R.id.add_card_body);
        final int totalHeight = dp(49) + previewHeight;
        if (body != null) {
            final ViewGroup.LayoutParams alp = body.getLayoutParams();
            if (alp.height != totalHeight) {
                alp.height = totalHeight;
                body.setLayoutParams(alp);
            }
        }
        addView.setOnClickListener(x -> {
            final Dialog d = dialog;
            if (d != null) d.dismiss();
            host.openNewTab();
        });
        return addView;
    }

    private View createTabCardView(final Tab t, int previewHeight, ViewGroup parent) {
        final View v = activity.getLayoutInflater().inflate(R.layout.item_tab_card, parent, false);
        final View header = v.findViewById(R.id.card_header);
        final TextView title = v.findViewById(R.id.card_title);
        final TextView icon = v.findViewById(R.id.card_icon);
        final ImageView incognitoIcon = v.findViewById(R.id.card_incognito_icon);
        final ImageView favicon = v.findViewById(R.id.card_favicon);
        final View preview = v.findViewById(R.id.card_preview);
        final ImageView thumb = v.findViewById(R.id.card_thumb);
        final ImageView placeholderIcon = v.findViewById(R.id.card_placeholder_icon);
        final TextView placeholder = v.findViewById(R.id.card_placeholder);
        final TextView domain = v.findViewById(R.id.card_domain);
        final TextView activeBadge = v.findViewById(R.id.card_active_badge);
        final View closeBtn = v.findViewById(R.id.card_close);
        final ImageView selectCheck = v.findViewById(R.id.card_select_check);

        final GradientDrawable dot = new GradientDrawable();
        dot.setShape(GradientDrawable.OVAL);
        icon.setBackground(dot);
        if (favicon != null) FaviconStore.applyRoundedOutline(favicon, 4f);

        final boolean isActive = t == tabManager.getActiveTab();
        if (isActive) activeCardView = v;

        if (header != null) {
            header.setBackgroundColor(t.isPrivate
                    ? 0x247C3AED : (isActive ? 0x220A84FF : 0x14FFFFFF));
        }

        final String site = hostOf(t.url);
        final boolean blank = t.url == null || t.url.isEmpty();

        title.setText(blank ? (t.isPrivate ? "Incognito tab" : "New tab")
                : !isBlank(t.title) ? t.title
                : !site.isEmpty() ? site : t.url);

        if (t.isPrivate) {
            dot.setColor(INCOGNITO_DOT);
            icon.setText("");
        } else if (blank || site.isEmpty()) {
            dot.setColor(0xFF3A3A3C);
            icon.setText("");
        } else {
            final char c = site.charAt(0);
            dot.setColor(AVATAR_COLORS[(site.hashCode() & 0x7fffffff) % AVATAR_COLORS.length]);
            icon.setText(Character.isLetterOrDigit(c)
                    ? String.valueOf(c).toUpperCase(Locale.ROOT) : "\u2022");
        }
        FaviconStore.get(activity).bindTabCard(favicon, icon, t);
        if (t.isPrivate) {
            icon.setVisibility(View.GONE);
            if (incognitoIcon != null) incognitoIcon.setVisibility(View.VISIBLE);
        } else if (incognitoIcon != null) {
            incognitoIcon.setVisibility(View.GONE);
        }

        final ViewGroup.LayoutParams lp = preview.getLayoutParams();
        if (lp.height != previewHeight) {
            lp.height = previewHeight;
            preview.setLayoutParams(lp);
        }
        preview.setBackgroundColor(t.isPrivate ? INCOGNITO_PREVIEW_BG : NORMAL_PREVIEW_BG);
        placeholder.setTextColor(t.isPrivate ? INCOGNITO_PLACEHOLDER : NORMAL_PLACEHOLDER);
        if (placeholderIcon != null) {
            placeholderIcon.setVisibility(t.isPrivate ? View.VISIBLE : View.GONE);
        }
        if (t.isPrivate) {
            thumb.setImageDrawable(null);
            thumb.setVisibility(View.GONE);
            placeholder.setText("Incognito");
            placeholder.setVisibility(View.VISIBLE);
        } else if (t.thumbnail != null && !blank) {
            thumb.setImageBitmap(t.thumbnail);
            thumb.setVisibility(View.VISIBLE);
            placeholder.setVisibility(View.GONE);
        } else {
            thumb.setImageDrawable(null);
            thumb.setVisibility(View.GONE);
            placeholder.setText(blank ? "SpoonGecko" : !site.isEmpty() ? site : t.url);
            placeholder.setVisibility(View.VISIBLE);
        }

        if (domain != null) {
            domain.setText(blank
                    ? (t.isPrivate ? "Private browsing" : "Start page")
                    : (!site.isEmpty() ? site : "Page"));
        }
        if (activeBadge != null) {
            activeBadge.setVisibility(isActive ? View.VISIBLE : View.GONE);
        }

        closeBtn.setVisibility(selectionMode ? View.GONE : View.VISIBLE);
        closeBtn.setOnClickListener(x -> closeWithAnimation(v, t));

        if (selectCheck != null) {
            selectCheck.setVisibility(selectionMode ? View.VISIBLE : View.GONE);
        }

        renderedCardViews.put(t, v);
        bindCardSelectionVisual(v, t);

        v.setOnClickListener(x -> {
            if (selectionMode) {
                toggleTabSelection(t);
            } else {
                select(t);
            }
        });
        v.setOnTouchListener(new SwipeToClose(touchSlop, t));
        return v;
    }

    private void bindCardSelectionVisual(View cardView, Tab t) {
        final boolean isActive = t == tabManager.getActiveTab();
        final boolean isSelected = selectionMode && selectedTabs.contains(t);
        final ImageView selectCheck = cardView.findViewById(R.id.card_select_check);
        if (selectCheck != null) {
            selectCheck.setVisibility(selectionMode ? View.VISIBLE : View.GONE);
            selectCheck.setImageResource(isSelected
                    ? R.drawable.ic_check_circle_on : R.drawable.ic_check_circle_off);
            if (isSelected) {
                selectCheck.setColorFilter(0xFF64B5FF, PorterDuff.Mode.SRC_IN);
            } else {
                selectCheck.clearColorFilter();
            }
        }
        if (isSelected || (!selectionMode && isActive)) {
            cardView.setForeground(activity.getDrawable(R.drawable.bg_tab_card_border_active));
        } else {
            cardView.setForeground(activity.getDrawable(R.drawable.bg_tab_card_border));
        }
    }

    // ------------------------------------------------------------------
    // Actions & Group Menus
    // ------------------------------------------------------------------

    private void select(Tab t) {
        final int idx = tabManager.getTabs().indexOf(t);
        if (idx >= 0) tabManager.switchTo(idx);
        final Dialog d = dialog;
        if (d != null) d.dismiss();
    }

    private void closeTab(Tab t) {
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
        if (all.size() > 1 && t == tabManager.getActiveTab()) {
            // Prefer staying within same group when possible (handled in closeTab, but also detach first cleanly).
            int nextIdx = -1;
            if (t.groupId != null) {
                for (int i = 0; i < all.size(); i++) {
                    if (i != at && t.groupId.equals(all.get(i).groupId)) {
                        nextIdx = i;
                        break;
                    }
                }
            }
            if (nextIdx < 0) nextIdx = at + 1 < all.size() ? at + 1 : at - 1;
            tabManager.switchTo(nextIdx);
        }
        final int now = tabManager.getTabs().indexOf(t);
        if (now >= 0) tabManager.closeTab(now);
        host.tabsEdited();
        refresh();
    }

    private void openTabCardActions(Tab t) {
        if (!isGroupsEnabled() || selectionMode || t == null) return;
        showSubDialog(TabGroupDialogs.showTabCardGroupActions(
                activity,
                t,
                tabManager,
                new TabGroupDialogs.TabGroupActionCallbacks() {
                    @Override public void onCreateNewGroupWithTab() {
                        final List<Tab> one = new ArrayList<>();
                        one.add(t);
                        showSubDialog(TabGroupDialogs.showGroupEditor(
                                activity,
                                activity.getString(R.string.tab_switcher_new_group),
                                "",
                                tabManager.nextSuggestedColorIndex(),
                                activity.getString(R.string.action_ok),
                                (title, colorIdx) -> {
                                    tabManager.createGroup(title, colorIdx, one);
                                    host.tabsEdited();
                                    refresh();
                                },
                                TabSwitcher.this::clearSubDialogRef));
                    }

                    @Override public void onPickExistingGroup() {
                        showSubDialog(TabGroupDialogs.showGroupPicker(
                                activity,
                                tabManager.getGroups(t.isPrivate),
                                tabManager,
                                t.groupId,
                                picked -> {
                                    tabManager.addTabToGroup(t, picked.id);
                                    host.tabsEdited();
                                    refresh();
                                },
                                this::onCreateNewGroupWithTab,
                                TabSwitcher.this::clearSubDialogRef));
                    }

                    @Override public void onRemoveFromGroup() {
                        tabManager.removeTabFromGroup(t);
                        host.tabsEdited();
                        refresh();
                    }
                },
                this::clearSubDialogRef));
    }

    private void openGroupMenu(TabGroup group) {
        if (group == null) return;
        showSubDialog(TabGroupDialogs.showGroupOptionsMenu(
                activity,
                group,
                false,
                new TabGroupDialogs.GroupMenuActions() {
                    @Override public void onRenameAndColor() {
                        showSubDialog(TabGroupDialogs.showGroupEditor(
                                activity,
                                activity.getString(R.string.tab_group_rename_color),
                                group.title,
                                group.colorIndex,
                                activity.getString(R.string.action_ok),
                                (title, colorIdx) -> {
                                    tabManager.renameGroup(group.id, title);
                                    tabManager.setGroupColor(group.id, colorIdx);
                                    host.tabsEdited();
                                    refresh();
                                },
                                TabSwitcher.this::clearSubDialogRef));
                    }

                    @Override public void onAddTabToGroup() {
                        final Dialog d = dialog;
                        if (d != null) d.dismiss();
                        host.openNewTabInGroup(group.id);
                    }

                    @Override public void onUngroup() {
                        tabManager.ungroup(group.id);
                        host.tabsEdited();
                        refresh();
                    }

                    @Override public void onCloseGroup() {
                        final List<Tab> members = tabManager.getGroupTabs(group.id);
                        if (members.size() >= tabManager.count()) {
                            closeEverythingAndExit();
                            return;
                        }
                        tabManager.closeGroup(group.id);
                        host.tabsEdited();
                        refresh();
                    }
                },
                this::clearSubDialogRef));
    }

    private void showSubDialog(Dialog d) {
        if (d == null) return;
        final Dialog old = subDialog;
        if (old != null && old != d) {
            try { if (old.isShowing()) old.dismiss(); } catch (RuntimeException ignored) { }
        }
        subDialog = d;
    }

    private void clearSubDialogRef() {
        if (subDialog != null && !subDialog.isShowing()) {
            subDialog = null;
        }
    }

    private void confirmCloseAll() {
        final int n = tabManager.count();
        if (n == 0 || activity.isFinishing() || activity.isDestroyed()) return;
        if (n == 1) {
            closeEverythingAndExit();
            return;
        }
        if (confirm != null && confirm.isShowing()) return;

        final Dialog c = new Dialog(activity);
        c.requestWindowFeature(Window.FEATURE_NO_TITLE);
        c.setContentView(R.layout.dialog_confirm);
        final Window w = c.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setDimAmount(0.7f);
            w.setWindowAnimations(R.style.Animation_SpoonGecko_Dialog);
        }
        DialogFit.fitAndFollow(activity, c, 0.85f, 0f, null);
        final TextView title = c.findViewById(R.id.confirm_title);
        final TextView message = c.findViewById(R.id.confirm_message);
        final TextView ok = c.findViewById(R.id.confirm_ok);
        title.setText("Close all " + n + " tabs?");
        message.setText("All tabs will be closed and SpoonGecko will exit.");
        ok.setText("Close all");
        c.findViewById(R.id.confirm_cancel).setOnClickListener(v -> c.dismiss());
        ok.setOnClickListener(v -> {
            c.dismiss();
            closeEverythingAndExit();
        });
        c.setOnDismissListener(x -> {
            if (confirm == c) confirm = null;
        });
        confirm = c;
        c.show();
    }

    private void closeEverythingAndExit() {
        final Dialog d = dialog;
        if (d != null) d.dismiss();
        host.closeAllTabsAndExit();
    }

    private void closeWithAnimation(final View card, final Tab t) {
        card.animate().cancel();
        card.setEnabled(false);
        card.setOnTouchListener(null);
        card.animate().alpha(0f).scaleX(0.85f).scaleY(0.85f).setDuration(120)
                .withEndAction(() -> closeTab(t)).start();
    }

    /**
     * Horizontal swipe closes a tab (outside selection mode), tap selects/toggles, and long-press
     * opens single-tab group actions cleanly without fighting vertical scrolling.
     */
    private final class SwipeToClose implements View.OnTouchListener {
        private final int slop;
        private final Tab tab;
        private float downX;
        private float downY;
        private boolean dragging;
        private boolean longPressed;
        private View activeView;
        private final Runnable longPressRunnable = new Runnable() {
            @Override
            public void run() {
                if (activeView == null || !activeView.isAttachedToWindow()) return;
                if (dragging || selectionMode || !isGroupsEnabled()) return;
                longPressed = true;
                activeView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                openTabCardActions(tab);
            }
        };

        SwipeToClose(int slop, Tab tab) {
            this.slop = slop;
            this.tab = tab;
        }

        private void cancelLongPressTimer() {
            handler.removeCallbacks(longPressRunnable);
        }

        @Override
        public boolean onTouch(View v, MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = e.getRawX();
                    downY = e.getRawY();
                    dragging = false;
                    longPressed = false;
                    activeView = v;
                    cancelLongPressTimer();
                    if (!selectionMode && isGroupsEnabled()) {
                        handler.postDelayed(longPressRunnable, longPressTimeoutMs);
                    }
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    final float dx = e.getRawX() - downX;
                    final float dy = e.getRawY() - downY;
                    if (Math.abs(dx) > slop || Math.abs(dy) > slop) {
                        cancelLongPressTimer();
                    }
                    if (longPressed) return true;
                    if (!selectionMode && !dragging && Math.abs(dx) > slop && Math.abs(dx) > Math.abs(dy)) {
                        dragging = true;
                        final ViewParent p = v.getParent();
                        if (p != null) p.requestDisallowInterceptTouchEvent(true);
                    }
                    if (dragging) {
                        v.setTranslationX(dx);
                        v.setAlpha(Math.max(0.2f, 1f - Math.abs(dx) / Math.max(1, v.getWidth())));
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP: {
                    cancelLongPressTimer();
                    final float dx = e.getRawX() - downX;
                    final float dy = e.getRawY() - downY;
                    if (dragging) {
                        if (Math.abs(dx) > v.getWidth() * 0.4f) flingAway(v, dx > 0);
                        else settle(v);
                    } else if (!longPressed && Math.abs(dx) <= slop && Math.abs(dy) <= slop) {
                        v.performClick();
                    }
                    dragging = false;
                    activeView = null;
                    return true;
                }
                case MotionEvent.ACTION_CANCEL:
                    cancelLongPressTimer();
                    if (dragging) settle(v);
                    dragging = false;
                    longPressed = false;
                    activeView = null;
                    return true;
                default:
                    return false;
            }
        }

        private void flingAway(View v, boolean toRight) {
            v.setEnabled(false);
            v.setOnTouchListener(null);
            final float off = v.getWidth() * (toRight ? 1.2f : -1.2f);
            v.animate().translationX(off).alpha(0f).setDuration(140)
                    .withEndAction(() -> closeTab(tab)).start();
        }

        private void settle(View v) {
            v.animate().translationX(0f).alpha(1f).setDuration(120).start();
        }
    }

    private int dp(int v) {
        return Math.round(v * activity.getResources().getDisplayMetrics().density);
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String hostOf(String url) {
        if (url == null || url.isEmpty()) return "";
        try {
            final String h = Uri.parse(url).getHost();
            if (h == null) return "";
            return h.startsWith("www.") ? h.substring(4) : h;
        } catch (RuntimeException e) {
            return "";
        }
    }
}
