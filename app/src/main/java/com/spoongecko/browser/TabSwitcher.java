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
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.Interpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.mozilla.geckoview.GeckoView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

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

    private enum FilterMode { ALL, NORMAL, INCOGNITO }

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
    private View rootView;
    private static final Interpolator FLIP_INTERPOLATOR = MotionPolish.EMPHASIZED_DECELERATE;
    private static final long FLIP_DURATION_MS = 210L;

    private TabSwitcherStage stageView;
    private ScrollView scrollView;
    private FrameLayout dragOverlay;
    private LinearLayout contentContainer;
    private TextView titleText;
    private TextView groupModeBtn;
    private View moreBtn;
    private TextView closeAllBtn;
    private View modeBar;
    private TextView filterAllBtn;
    private TextView filterNormalBtn;
    private TextView filterIncognitoBtn;
    private View newTabFab;
    private View undoBar;
    private TextView undoText;
    private TextView undoBtn;
    private View dragBar;
    private TextView dragHint;
    private View selectionBar;
    private TextView selNewGroupBtn;
    private TextView selAddGroupBtn;
    private TextView selUngroupBtn;
    private TextView selReopenModeBtn;
    private TextView selCloseBtn;

    private View activeCardView;
    private int lastLayoutContentWidth = -1;
    private boolean opening;
    private int openRequestGeneration = 0;
    private boolean pendingInitialScroll = false;
    private Runnable pendingScrollRunnable = null;

    private FilterMode filterMode = FilterMode.ALL;
    private boolean selectionMode = false;
    private boolean rearrangeMode = false;
    private final Set<Tab> selectedTabs = new LinkedHashSet<>();
    private final Map<Tab, View> renderedCardViews = new HashMap<>();
    private final Map<Tab, View> liveDragCardCache = new HashMap<>();
    private final Map<String, View> renderedGroupViews = new HashMap<>();
    private final Map<String, GradientDrawable> renderedGroupBgs = new HashMap<>();
    private final Map<View, String> cardParentGroupMap = new HashMap<>();
    private final Set<Bitmap> pendingFadeThumbnails = Collections.newSetFromMap(new WeakHashMap<>());
    private Object selectionBackCallback;

    private Tab draggingTab = null;
    private View draggingCardView = null;
    private View dropSlotView = null;
    private boolean dragSettling = false;
    private float dragCardStartLeft = 0f;
    private float dragCardStartTop = 0f;
    private int dragCardWidth = 0;
    private int dragCardHeight = 0;
    private float dragStartRawX = 0f;
    private float dragStartRawY = 0f;
    private float lastDragRawX = 0f;
    private float lastDragRawY = 0f;
    private boolean dragMovedOutsideOrigin = false;
    private boolean dragChangedOrder = false;
    private boolean pendingDragRefresh = false;
    private long lastLiveSwapMs = 0L;
    private String hoverTargetGroupId = null;
    private Tab hoverTargetTab = null;
    private boolean hoverUngroupBar = false;
    private ViewTreeObserver.OnPreDrawListener activeFlipListener = null;

    private int dragAutoScrollDelta = 0;
    private final Runnable dragAutoScrollRunnable = new Runnable() {
        @Override public void run() {
            if (draggingTab == null || dragSettling || scrollView == null || dragAutoScrollDelta == 0) {
                return;
            }
            scrollView.scrollBy(0, dragAutoScrollDelta);
            evaluateLiveDragTarget(lastDragRawX, lastDragRawY);
            handler.postDelayed(this, 16L);
        }
    };

    private TabManager.ClosedGroupUndo pendingUndo;
    private final Runnable undoTimeoutRunnable = this::hideUndoBanner;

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
        final org.mozilla.geckoview.GeckoSession capturedSession = tab.session;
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
                                final Bitmap small = makeThumbnail(bitmap);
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
                        applyCapturedThumbnailInPlace(tab);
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

    private void applyCapturedThumbnailInPlace(Tab tab) {
        if (tab == null || tab.isPrivate || tab.thumbnail == null) return;
        final String url = tab.url == null ? "" : tab.url;
        if (!url.equals(tab.thumbnailUrl)) return;
        final View card = renderedCardViews.get(tab);
        if (card == null || !card.isAttachedToWindow()) return;
        final ImageView thumb = card.findViewById(R.id.card_thumb);
        final TextView placeholder = card.findViewById(R.id.card_placeholder);
        if (thumb == null) return;
        final boolean shouldFade = pendingFadeThumbnails.remove(tab.thumbnail);
        thumb.setImageBitmap(tab.thumbnail);
        thumb.setVisibility(View.VISIBLE);
        MotionPolish.fadeInThumbnail(thumb, shouldFade);
        if (placeholder != null) placeholder.setVisibility(View.GONE);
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
        draggingTab = null;
        pendingDragRefresh = false;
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

        final View backBtn = d.findViewById(R.id.ts_back);
        MotionPolish.attachPressScale(backBtn, 0.94f);
        backBtn.setOnClickListener(v -> {
            if (selectionMode) exitSelectionMode();
            else if (rearrangeMode) exitRearrangeMode();
            else d.dismiss();
        });
        if (closeAllBtn != null) {
            MotionPolish.attachPressScale(closeAllBtn, 0.95f);
            closeAllBtn.setOnClickListener(v -> confirmCloseAll());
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
            moreBtn.setOnClickListener(v -> openSwitcherMoreMenu());
        }
        if (filterAllBtn != null) {
            filterAllBtn.setOnClickListener(v -> setFilterMode(FilterMode.ALL));
        }
        if (filterNormalBtn != null) {
            filterNormalBtn.setOnClickListener(v -> setFilterMode(FilterMode.NORMAL));
        }
        if (filterIncognitoBtn != null) {
            filterIncognitoBtn.setOnClickListener(v -> setFilterMode(FilterMode.INCOGNITO));
        }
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
        if (undoBtn != null) {
            undoBtn.setOnClickListener(v -> performUndoCloseGroup());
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
        if (selReopenModeBtn != null) {
            selReopenModeBtn.setOnClickListener(v -> reopenSelectionInOtherMode());
        }
        if (selCloseBtn != null) {
            selCloseBtn.setOnClickListener(v -> closeSelection());
        }

        if (stageView != null) {
            stageView.setLiveDragDelegate(new TabSwitcherStage.LiveDragDelegate() {
                @Override public boolean isLiveDragActive() {
                    return draggingTab != null && !dragSettling;
                }

                @Override public void onLiveDragTouchEvent(MotionEvent event) {
                    TabSwitcher.this.onLiveDragTouchEvent(event);
                }
            });
        }

        scrollView.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            final int avail = Math.max(dp(160), (r - l) - v.getPaddingLeft() - v.getPaddingRight());
            if (avail != lastLayoutContentWidth && (r - l) > 0 && draggingTab == null && !dragSettling) {
                lastLayoutContentWidth = avail;
                scrollView.post(this::rebuildContent);
            }
        });

        d.setOnDismissListener(x -> {
            if (dialog == d) {
                endLiveDragImmediate();
                unregisterSelectionBackCallback(d);
                handler.removeCallbacks(dragAutoScrollRunnable);
                handler.removeCallbacks(undoTimeoutRunnable);
                dismissSubDialogs();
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
                draggingTab = null;
                draggingCardView = null;
                dropSlotView = null;
                dragSettling = false;
                pendingDragRefresh = false;
                final TabManager.ClosedGroupUndo carryUndo = pendingUndo;
                pendingUndo = null;
                if (scrollView != null && pendingScrollRunnable != null) {
                    scrollView.removeCallbacks(pendingScrollRunnable);
                }
                pendingScrollRunnable = null;
                pendingInitialScroll = false;
                selectedTabs.clear();
                renderedCardViews.clear();
                liveDragCardCache.clear();
                renderedGroupViews.clear();
                renderedGroupBgs.clear();
                cardParentGroupMap.clear();
                if (carryUndo != null
                        && !(carryUndo.group != null && carryUndo.group.isPrivate && host.hasLockedPrivateTabs())) {
                    host.onPendingUndoOnDismiss(carryUndo);
                }
            }
        });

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
        endLiveDragImmediate();
        opening = false;
        dismissSubDialogs();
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
        final Window w = dialog.getWindow();
        if (w != null && privateTabCount() > 0) {
            w.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        if (draggingTab != null || dragSettling) {
            pendingDragRefresh = true;
            return;
        }
        pruneSelection();
        updateChromeState();
        rebuildContent();
    }

    private boolean isGroupsEnabled() {
        return BrowserSettings.isTabGroupsEnabled(activity);
    }

    private void setFilterMode(FilterMode mode) {
        if (mode == null || mode == filterMode) return;
        filterMode = mode;
        updateChromeState();
        rebuildContent();
    }

    private Boolean activePrivateFilter() {
        if (filterMode == FilterMode.NORMAL) return Boolean.FALSE;
        if (filterMode == FilterMode.INCOGNITO) return Boolean.TRUE;
        return null;
    }

    private void updateChromeState() {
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
                    (selectionMode || rearrangeMode || draggingTab != null) ? View.GONE : View.VISIBLE);
        }
        if (dragBar != null && draggingTab == null) {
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

    // ------------------------------------------------------------------
    // Selection Mode
    // ------------------------------------------------------------------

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

    private void exitSelectionMode() {
        selectionMode = false;
        selectedTabs.clear();
        updateChromeState();
        rebuildContent();
    }

    private void enterRearrangeMode() {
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
                TabGroup.suggestTitleForTabs(targets),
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
        confirmReopenTabsInMode(targets, !sourcePrivate, true);
    }

    private void confirmReopenTabsInMode(List<Tab> targets, boolean targetPrivate,
                                         boolean fromSelection) {
        showSubDialog(TabGroupDialogs.showReopenModeDialog(
                activity,
                targets.size(),
                targetPrivate,
                () -> {
                    if (fromSelection) exitSelectionMode();
                    host.reopenTabsInMode(targets, targetPrivate, true);
                },
                () -> {
                    if (fromSelection) exitSelectionMode();
                    host.reopenTabsInMode(targets, targetPrivate, false);
                },
                this::clearSubDialogRef));
    }

    private void closeSelection() {
        if (selectedTabs.isEmpty()) return;
        final List<Tab> all = tabManager.getTabs();
        if (selectedTabs.size() >= all.size()) {
            confirmCloseAll();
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
    // Building the Responsive Grouped / Flat Grid
    // ------------------------------------------------------------------

    private void rebuildContent() {
        rebuildContentInternal(false);
    }

    private void rebuildContentInternal(boolean preserveLiveDragCards) {
        if (contentContainer == null || scrollView == null) return;
        final int savedScrollY = scrollView.getScrollY();

        if (preserveLiveDragCards) {
            for (View cv : liveDragCardCache.values()) {
                if (cv != null && cv.getParent() instanceof ViewGroup) {
                    ((ViewGroup) cv.getParent()).removeView(cv);
                }
            }
        }
        renderedCardViews.clear();
        renderedGroupViews.clear();
        renderedGroupBgs.clear();
        cardParentGroupMap.clear();
        activeCardView = null;
        if (!preserveLiveDragCards) {
            dropSlotView = null;
        }
        contentContainer.removeAllViews();

        final Rect visible = DialogFit.visibleBounds(activity);
        final int usableW = visible.width() > 0 ? visible.width() : DialogFit.windowWidth(activity);
        final int availW = lastLayoutContentWidth > 0
                ? lastLayoutContentWidth : Math.max(dp(120), usableW - dp(24));

        final List<Tab> allTabs = new ArrayList<>();
        final Boolean privFilter = activePrivateFilter();
        for (Tab t : tabManager.getTabs()) {
            if (t == null) continue;
            if (privFilter == null || t.isPrivate == privFilter) {
                allTabs.add(t);
            }
        }
        final boolean groupsEnabled = isGroupsEnabled();

        if (!groupsEnabled) {
            renderFlatChunk(contentContainer, allTabs, availW,
                    !selectionMode && !rearrangeMode && !preserveLiveDragCards);
            if (preserveLiveDragCards) {
                scrollView.setScrollY(savedScrollY);
            } else {
                finishScrollAfterRebuild(savedScrollY);
            }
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

        // Trailing ungrouped tabs + the "+ New tab" card (only added when not in selection/rearrange/drag mode).
        final boolean showAddCard = !selectionMode && !rearrangeMode && !preserveLiveDragCards;
        if (!pendingUngrouped.isEmpty() || showAddCard) {
            final LinearLayout wrapper = new LinearLayout(activity);
            wrapper.setOrientation(LinearLayout.VERTICAL);
            wrapper.setClipChildren(false);
            renderFlatChunk(wrapper, pendingUngrouped, availW, showAddCard);
            final LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (!firstSection) wlp.topMargin = dp(12);
            contentContainer.addView(wrapper, wlp);
        }

        if (preserveLiveDragCards) {
            scrollView.setScrollY(savedScrollY);
        } else {
            finishScrollAfterRebuild(savedScrollY);
        }
    }

    private void finishScrollAfterRebuild(int savedScrollY) {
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
                    itemView = obtainCardOrSlotForGrid(tabs.get(idx), previewH, row, null);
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
        container.setClipChildren(false);

        final GradientDrawable boxBg = new GradientDrawable();
        boxBg.setCornerRadius(dp(16));
        boxBg.setColor(group.fillColor(0x16));
        boxBg.setStroke(Math.max(1, dp(1)), group.fillColor(0x66));
        container.setBackground(boxBg);
        container.setClipToOutline(true);

        renderedGroupViews.put(group.id, container);
        renderedGroupBgs.put(group.id, boxBg);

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

        if (!selectionMode && !rearrangeMode) {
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
                    final View card = obtainCardOrSlotForGrid(members.get(idx), previewH, row, group.id);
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
            chip.setMinimumHeight(dp(48));
            chip.setBackgroundResource(R.drawable.bg_chip);
            chip.setPadding(dp(10), dp(6), dp(10), dp(6));
            chip.setClickable(true);
            chip.setFocusable(true);
            chip.setOnClickListener(v -> {
                if (selectionMode) {
                    toggleTabSelection(t);
                } else {
                    select(t);
                }
            });

            final boolean lockedPrivate = t.isPrivate && host.hasLockedPrivateTabs();
            final String site = SuggestionRanker.hostOf(t.url);
            final String label = lockedPrivate
                    ? "Incognito tab"
                    : (!isBlank(t.title) ? t.title
                    : (!site.isEmpty() ? site : (t.isPrivate ? "Incognito" : "New tab")));

            final TextView tv = new TextView(activity);
            tv.setText(label);
            tv.setTextColor(0xD9FFFFFF);
            tv.setTextSize(11.5f);
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            chip.setContentDescription(label);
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
            more.setMinWidth(dp(48));
            more.setMinHeight(dp(48));
            more.setGravity(Gravity.CENTER);
            more.setPadding(dp(10), dp(6), dp(10), dp(6));
            more.setBackgroundResource(R.drawable.bg_chip);
            more.setClickable(true);
            more.setFocusable(true);
            more.setContentDescription(activity.getString(R.string.cd_tab_group_toggle_collapse));
            more.setOnClickListener(v -> {
                tabManager.toggleGroupCollapsed(group.id);
                host.tabsEdited();
            });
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
            final FilterMode currentFilter = filterMode;
            if (d != null) d.dismiss();
            if (currentFilter == FilterMode.INCOGNITO) {
                host.openNewIncognitoTab();
            } else {
                host.openNewTab();
            }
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
        final View moreBtn = v.findViewById(R.id.card_more);
        final ImageView dragHandle = v.findViewById(R.id.card_drag_handle);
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

        final boolean lockedPrivate = t.isPrivate && host.hasLockedPrivateTabs();
        final String site = lockedPrivate ? "" : SuggestionRanker.hostOf(t.url);
        final boolean blank = t.url == null || t.url.isEmpty();

        final String baseTitle = lockedPrivate
                ? "Incognito tab"
                : (blank ? (t.isPrivate ? "Incognito tab" : "New tab")
                : !isBlank(t.title) ? t.title
                : !site.isEmpty() ? site : t.url);
        if (t.keepWarm && !lockedPrivate) {
            final android.text.SpannableString ss =
                    new android.text.SpannableString("\u25CF " + baseTitle);
            ss.setSpan(new android.text.style.ForegroundColorSpan(0xFF93C5FD),
                    0, 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            title.setText(ss);
        } else {
            title.setText(baseTitle);
        }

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
            MotionPolish.fadeInThumbnail(thumb, false);
            thumb.setImageDrawable(null);
            thumb.setVisibility(View.GONE);
            placeholder.setText("Incognito");
            placeholder.setVisibility(View.VISIBLE);
        } else if (t.thumbnail != null && !blank && t.url.equals(t.thumbnailUrl)) {
            final boolean shouldFade = pendingFadeThumbnails.remove(t.thumbnail);
            thumb.setImageBitmap(t.thumbnail);
            thumb.setVisibility(View.VISIBLE);
            MotionPolish.fadeInThumbnail(thumb, shouldFade);
            placeholder.setVisibility(View.GONE);
        } else {
            if (t.thumbnail != null && !t.url.equals(t.thumbnailUrl)) {
                t.thumbnail = null;
                t.thumbnailUrl = null;
            }
            MotionPolish.fadeInThumbnail(thumb, false);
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

        closeBtn.setVisibility((selectionMode || rearrangeMode) ? View.GONE : View.VISIBLE);
        closeBtn.setOnClickListener(x -> closeWithAnimation(v, t));
        if (moreBtn != null) {
            moreBtn.setVisibility((selectionMode || rearrangeMode) ? View.GONE : View.VISIBLE);
            moreBtn.setOnClickListener(x -> {
                x.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                openTabCardActions(t);
            });
        }

        if (dragHandle != null) {
            dragHandle.setVisibility((rearrangeMode && !selectionMode) ? View.VISIBLE : View.GONE);
            if (rearrangeMode && !selectionMode) {
                dragHandle.setOnTouchListener((hv, he) -> {
                    switch (he.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN: {
                            final ViewParent vp = v.getParent();
                            if (vp != null) vp.requestDisallowInterceptTouchEvent(true);
                            startCardDrag(v, t);
                            return true;
                        }
                        case MotionEvent.ACTION_UP:
                            hv.performClick();
                            return true;
                        default:
                            return false;
                    }
                });
            } else {
                dragHandle.setOnTouchListener(null);
            }
        }

        if (selectCheck != null) {
            selectCheck.setVisibility(selectionMode ? View.VISIBLE : View.GONE);
        }

        renderedCardViews.put(t, v);
        bindCardSelectionVisual(v, t);

        v.setOnClickListener(x -> {
            if (selectionMode) {
                toggleTabSelection(t);
            } else if (rearrangeMode) {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            } else {
                select(t);
            }
        });
        v.setOnTouchListener(new SwipeToClose(touchSlop, t));
        return v;
    }

    private View obtainCardOrSlotForGrid(Tab tab, int previewH, ViewGroup row, String groupId) {
        if (draggingTab != null && tab == draggingTab) {
            final int slotH = dragCardHeight > 0 ? dragCardHeight : (dp(49) + previewH);
            if (dropSlotView != null && dropSlotView.getParent() instanceof ViewGroup) {
                ((ViewGroup) dropSlotView.getParent()).removeView(dropSlotView);
            }
            if (dropSlotView == null) {
                dropSlotView = createDropSlotView(slotH);
            } else {
                final ViewGroup.LayoutParams slp = dropSlotView.getLayoutParams();
                if (slp != null && slp.height != slotH) {
                    slp.height = slotH;
                    dropSlotView.setLayoutParams(slp);
                }
            }
            cardParentGroupMap.put(dropSlotView, groupId);
            return dropSlotView;
        }
        final View cached = liveDragCardCache.get(tab);
        if (cached != null) {
            cached.animate().cancel();
            cached.setTranslationX(0f);
            cached.setTranslationY(0f);
            final View preview = cached.findViewById(R.id.card_preview);
            if (preview != null) {
                final ViewGroup.LayoutParams plp = preview.getLayoutParams();
                if (plp != null && plp.height != previewH) {
                    plp.height = previewH;
                    preview.setLayoutParams(plp);
                }
            }
            if (tab == tabManager.getActiveTab()) activeCardView = cached;
            renderedCardViews.put(tab, cached);
            cardParentGroupMap.put(cached, groupId);
            return cached;
        }
        final View created = createTabCardView(tab, previewH, row);
        if (draggingTab != null) {
            liveDragCardCache.put(tab, created);
        }
        cardParentGroupMap.put(created, groupId);
        return created;
    }

    private View createDropSlotView(int heightPx) {
        final FrameLayout slot = new FrameLayout(activity);
        slot.setBackgroundResource(R.drawable.bg_tab_drop_slot);
        slot.setMinimumHeight(heightPx);
        return slot;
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
        tabManager.closeTab(at);
        host.tabsEdited();
        refresh();
    }

    private void openTabCardActions(Tab t) {
        final boolean groupsEnabled = isGroupsEnabled();
        final boolean canRearrange = tabManager.count() > 1;
        if (selectionMode || rearrangeMode || t == null) return;
        if (t.isPrivate && host.hasLockedPrivateTabs()) return;
        showSubDialog(TabGroupDialogs.showTabCardGroupActions(
                activity,
                t,
                tabManager,
                groupsEnabled,
                canRearrange,
                new TabGroupDialogs.TabGroupActionCallbacks() {
                    @Override public void onRearrangeTabs() {
                        if (dialog == null || !dialog.isShowing()) return;
                        enterRearrangeMode();
                    }

                    @Override public void onToggleKeepWarm() {
                        if (dialog == null || !dialog.isShowing() || !tabManager.getTabs().contains(t)) return;
                        if (t.isPrivate && host.hasLockedPrivateTabs()) return;
                        t.keepWarm = !t.keepWarm;
                        host.tabsEdited();
                        refresh();
                        android.widget.Toast.makeText(activity,
                                t.keepWarm ? R.string.tab_keep_warm_on_toast
                                        : R.string.tab_keep_warm_off_toast,
                                android.widget.Toast.LENGTH_SHORT).show();
                    }

                    @Override public void onCreateNewGroupWithTab() {
                        if (dialog == null || !dialog.isShowing() || !tabManager.getTabs().contains(t)) return;
                        if (t.isPrivate && host.hasLockedPrivateTabs()) return;
                        final List<Tab> one = new ArrayList<>();
                        one.add(t);
                        showSubDialog(TabGroupDialogs.showGroupEditor(
                                activity,
                                activity.getString(R.string.tab_switcher_new_group),
                                TabGroup.suggestTitleForUrl(t.url),
                                tabManager.nextSuggestedColorIndex(),
                                activity.getString(R.string.action_ok),
                                (title, colorIdx) -> {
                                    if (dialog == null || !dialog.isShowing() || !tabManager.getTabs().contains(t)) return;
                                    if (t.isPrivate && host.hasLockedPrivateTabs()) return;
                                    tabManager.createGroup(title, colorIdx, one);
                                    host.tabsEdited();
                                    refresh();
                                },
                                TabSwitcher.this::clearSubDialogRef));
                    }

                    @Override public void onPickExistingGroup() {
                        if (dialog == null || !dialog.isShowing() || !tabManager.getTabs().contains(t)) return;
                        if (t.isPrivate && host.hasLockedPrivateTabs()) return;
                        showSubDialog(TabGroupDialogs.showGroupPicker(
                                activity,
                                tabManager.getGroups(t.isPrivate),
                                tabManager,
                                t.groupId,
                                picked -> {
                                    if (dialog == null || !dialog.isShowing() || !tabManager.getTabs().contains(t)) return;
                                    if (picked == null || tabManager.getGroup(picked.id) == null) return;
                                    if (t.isPrivate && host.hasLockedPrivateTabs()) return;
                                    tabManager.addTabToGroup(t, picked.id);
                                    host.tabsEdited();
                                    refresh();
                                },
                                this::onCreateNewGroupWithTab,
                                TabSwitcher.this::clearSubDialogRef));
                    }

                    @Override public void onRemoveFromGroup() {
                        if (dialog == null || !dialog.isShowing() || !tabManager.getTabs().contains(t)) return;
                        if (t.isPrivate && host.hasLockedPrivateTabs()) return;
                        tabManager.removeTabFromGroup(t);
                        host.tabsEdited();
                        refresh();
                    }

                    @Override public void onReopenInOtherMode() {
                        if (dialog == null || !dialog.isShowing() || !tabManager.getTabs().contains(t)) return;
                        if (MainActivity.safeWebUrl(t.url) == null) return;
                        if (t.isPrivate && host.hasLockedPrivateTabs()) return;
                        final List<Tab> one = new ArrayList<>();
                        one.add(t);
                        confirmReopenTabsInMode(one, !t.isPrivate, false);
                    }
                },
                this::clearSubDialogRef));
    }

    private void openGroupMenu(TabGroup group) {
        if (group == null) return;
        if (group.isPrivate && host.hasLockedPrivateTabs()) return;
        showSubDialog(TabGroupDialogs.showGroupOptionsMenu(
                activity,
                group,
                false,
                new TabGroupDialogs.GroupMenuActions() {
                    @Override public void onRenameAndColor() {
                        if (dialog == null || !dialog.isShowing() || tabManager.getGroup(group.id) == null) return;
                        if (group.isPrivate && host.hasLockedPrivateTabs()) return;
                        showSubDialog(TabGroupDialogs.showGroupEditor(
                                activity,
                                activity.getString(R.string.tab_group_rename_color),
                                group.title,
                                group.colorIndex,
                                activity.getString(R.string.action_ok),
                                (title, colorIdx) -> {
                                    if (dialog == null || !dialog.isShowing() || tabManager.getGroup(group.id) == null) return;
                                    if (group.isPrivate && host.hasLockedPrivateTabs()) return;
                                    tabManager.renameGroup(group.id, title);
                                    tabManager.setGroupColor(group.id, colorIdx);
                                    host.tabsEdited();
                                    refresh();
                                },
                                TabSwitcher.this::clearSubDialogRef));
                    }

                    @Override public void onAddTabToGroup() {
                        if (dialog == null || !dialog.isShowing() || tabManager.getGroup(group.id) == null) return;
                        final Dialog d = dialog;
                        if (d != null) d.dismiss();
                        host.openNewTabInGroup(group.id);
                    }

                    @Override public void onBookmarkGroup() {
                        if (dialog == null || !dialog.isShowing() || tabManager.getGroup(group.id) == null) return;
                        if (group.isPrivate && host.hasLockedPrivateTabs()) return;
                        host.bookmarkTabGroup(group);
                    }

                    @Override public void onUngroup() {
                        if (dialog == null || !dialog.isShowing() || tabManager.getGroup(group.id) == null) return;
                        if (group.isPrivate && host.hasLockedPrivateTabs()) return;
                        tabManager.ungroup(group.id);
                        host.tabsEdited();
                        refresh();
                    }

                    @Override public void onCloseGroup() {
                        if (dialog == null || !dialog.isShowing() || tabManager.getGroup(group.id) == null) return;
                        if (group.isPrivate && host.hasLockedPrivateTabs()) return;
                        final List<Tab> members = tabManager.getGroupTabs(group.id);
                        if (members.size() >= tabManager.count()) {
                            confirmCloseGroupExit(group);
                            return;
                        }
                        final TabManager.ClosedGroupUndo undo = tabManager.snapshotGroupForUndo(group.id);
                        tabManager.closeGroup(group.id);
                        host.tabsEdited();
                        showUndoBanner(undo);
                        refresh();
                    }
                },
                this::clearSubDialogRef));
    }

    private void confirmCloseGroupExit(TabGroup group) {
        final String label = group.displayTitle(activity.getString(R.string.tab_group_default_name));
        showSubDialog(BrowserDialogs.showGlassMessageDialog(
                activity,
                activity.getString(R.string.tab_group_close_exit_title),
                activity.getString(R.string.tab_group_close_exit_message, label),
                activity.getString(R.string.tab_group_close_group),
                BrowserDialogs.BTN_DANGER,
                this::closeEverythingAndExit,
                activity.getString(R.string.action_cancel),
                null,
                this::clearSubDialogRef));
    }

    private void openSwitcherMoreMenu() {
        final boolean groupsEnabled = isGroupsEnabled();
        final boolean canRearrange = tabManager.count() > 1;
        if (selectionMode || rearrangeMode || (!groupsEnabled && !canRearrange)) return;
        final Boolean privFilter = activePrivateFilter();
        final List<TabGroup> scopedGroups = groupsEnabled
                ? (privFilter == null ? tabManager.getGroups() : tabManager.getGroups(privFilter))
                : new ArrayList<>();
        final boolean anyExpanded = groupsEnabled && tabManager.areAnyGroupsExpanded(privFilter);

        final LinearLayout content = BrowserDialogs.glassContent(activity);
        content.addView(BrowserDialogs.glassTitle(activity,
                activity.getString(groupsEnabled
                        ? R.string.settings_tab_groups_title : R.string.tab_switcher_title)));

        final Dialog d = BrowserDialogs.createGlassDialog(activity, content, true, 0.84f);

        if (canRearrange) {
            final TextView rearrangeBtn = BrowserDialogs.glassButton(
                    activity, activity.getString(R.string.tab_switcher_rearrange), BrowserDialogs.BTN_PRIMARY);
            final LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
            rlp.topMargin = dp(12);
            rearrangeBtn.setOnClickListener(v -> {
                d.dismiss();
                enterRearrangeMode();
            });
            content.addView(rearrangeBtn, rlp);
        }

        if (groupsEnabled) {
            final TextView groupBySiteBtn = BrowserDialogs.glassButton(
                    activity,
                    activity.getString(R.string.tab_switcher_group_by_site),
                    canRearrange ? BrowserDialogs.BTN_NEUTRAL : BrowserDialogs.BTN_PRIMARY);
            final LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
            glp.topMargin = dp(canRearrange ? 8 : 12);
            groupBySiteBtn.setOnClickListener(v -> {
                d.dismiss();
                final int created = tabManager.groupTabsBySite(privFilter);
                if (created > 0) {
                    host.tabsEdited();
                    refresh();
                    Toast.makeText(activity,
                            activity.getString(R.string.tab_switcher_grouped_by_site_toast, created),
                            Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(activity, R.string.tab_switcher_grouped_by_site_none,
                            Toast.LENGTH_SHORT).show();
                }
            });
            content.addView(groupBySiteBtn, glp);
        }

        if (!scopedGroups.isEmpty()) {
            final TextView toggleAllBtn = BrowserDialogs.glassButton(
                    activity,
                    activity.getString(anyExpanded
                            ? R.string.tab_switcher_collapse_all : R.string.tab_switcher_expand_all),
                    BrowserDialogs.BTN_NEUTRAL);
            final LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
            tlp.topMargin = dp(8);
            toggleAllBtn.setOnClickListener(v -> {
                d.dismiss();
                tabManager.setAllGroupsCollapsed(anyExpanded, privFilter);
                host.tabsEdited();
                refresh();
            });
            content.addView(toggleAllBtn, tlp);
        }

        final TextView cancelBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
        final LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        clp.topMargin = dp(8);
        cancelBtn.setOnClickListener(v -> d.dismiss());
        content.addView(cancelBtn, clp);

        d.setOnDismissListener(x -> clearSubDialogRef());
        showSubDialog(d);
        d.show();
    }

    private void showUndoBanner(TabManager.ClosedGroupUndo undo) {
        if (undo == null || undoBar == null || undoText == null) return;
        handler.removeCallbacks(undoTimeoutRunnable);
        pendingUndo = undo;
        final String label = undo.group.displayTitle(activity.getString(R.string.tab_group_default_name));
        undoText.setText(activity.getString(R.string.tab_group_closed_undo, label, undo.tabs.size()));
        undoBar.setVisibility(View.VISIBLE);
        handler.postDelayed(undoTimeoutRunnable, 5500L);
    }

    private void hideUndoBanner() {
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

    private enum CardDropAction {
        NONE, REORDER_TAB, REORDER_GROUP, MOVE_PAST_GROUP, ADD_TO_GROUP
    }

    private CardDropAction classifyCardDrop(Tab dragged, Tab targetTab) {
        if (dragged == null || targetTab == null || dragged == targetTab) return CardDropAction.NONE;
        final TabGroup draggedGroup = tabManager.getGroupForTab(dragged);
        final TabGroup targetGroup = tabManager.getGroupForTab(targetTab);
        if (draggedGroup != null && targetGroup != null && draggedGroup.id.equals(targetGroup.id)) {
            return CardDropAction.REORDER_TAB;
        }
        if (targetGroup == null) {
            if (rearrangeMode && draggedGroup != null) {
                return CardDropAction.REORDER_GROUP;
            }
            return CardDropAction.REORDER_TAB;
        }
        if (rearrangeMode) {
            return draggedGroup != null
                    ? CardDropAction.REORDER_GROUP : CardDropAction.MOVE_PAST_GROUP;
        }
        return isGroupsEnabled() ? CardDropAction.ADD_TO_GROUP : CardDropAction.REORDER_TAB;
    }

    private void onLiveDragTouchEvent(MotionEvent ev) {
        if (draggingTab == null || dragSettling) return;
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_MOVE:
                handleLiveDragMove(ev.getRawX(), ev.getRawY());
                break;
            case MotionEvent.ACTION_UP:
                handleLiveDragEnd(false);
                break;
            case MotionEvent.ACTION_CANCEL:
                handleLiveDragEnd(true);
                break;
            default:
                break;
        }
    }

    private void handleLiveDragMove(float rawX, float rawY) {
        lastDragRawX = rawX;
        lastDragRawY = rawY;
        if (draggingCardView != null) {
            draggingCardView.setTranslationX(dragCardStartLeft + (rawX - dragStartRawX));
            draggingCardView.setTranslationY(dragCardStartTop + (rawY - dragStartRawY));
        }
        if (!dragMovedOutsideOrigin) {
            final float dx = rawX - dragStartRawX;
            final float dy = rawY - dragStartRawY;
            if (dx * dx + dy * dy > (float) (touchSlop * touchSlop * 4)) {
                dragMovedOutsideOrigin = true;
            }
        }
        evaluateLiveDragTarget(rawX, rawY);
        updateDragAutoScrollWindowY(rawY);
    }

    private void evaluateLiveDragTarget(float rawX, float rawY) {
        if (draggingTab == null || dragSettling) return;

        final boolean canUngroup = !rearrangeMode && isGroupsEnabled()
                && draggingTab.groupId != null && tabManager.getGroupForTab(draggingTab) != null;
        if (canUngroup && dragBar != null && dragBar.getVisibility() == View.VISIBLE
                && isPointInView(dragBar, rawX, rawY, dp(6))) {
            dragMovedOutsideOrigin = true;
            hoverUngroupBar = true;
            hoverTargetTab = null;
            setHoveredGroupHighlight(null);
            dragBar.setBackgroundResource(R.drawable.bg_glass_button_red);
            return;
        }
        if (hoverUngroupBar) {
            hoverUngroupBar = false;
            if (dragBar != null) dragBar.setBackgroundResource(R.drawable.bg_glass_dialog);
        }

        final Rect rect = new Rect();
        if (dropSlotView != null && dropSlotView.isAttachedToWindow()
                && getSettledWindowRect(dropSlotView, rect)) {
            if (rawX >= rect.left - dp(2) && rawX <= rect.right + dp(2)
                    && rawY >= rect.top - dp(2) && rawY <= rect.bottom + dp(2)) {
                hoverTargetTab = null;
                setHoveredGroupHighlight(null);
                return;
            }
        }

        // Only consider hits whose pointer lies near or inside the visible ScrollView area.
        if (scrollView != null && isPointInView(scrollView, rawX, rawY, dp(16))) {
            Tab hitCard = findSettledCardAt(rawX, rawY, rect);
            if (hitCard != null && hitCard != draggingTab) {
                final CardDropAction action = classifyCardDrop(draggingTab, hitCard);
                final long now = SystemClock.uptimeMillis();
                switch (action) {
                    case REORDER_TAB:
                        hoverTargetTab = null;
                        setHoveredGroupHighlight(null);
                        if (now - lastLiveSwapMs >= 95L && tabManager.reorderTab(draggingTab, hitCard)) {
                            lastLiveSwapMs = now;
                            dragChangedOrder = true;
                            dragMovedOutsideOrigin = true;
                            triggerLiveSwapFeedback();
                            relayoutDuringDragWithFlip();
                        }
                        return;
                    case ADD_TO_GROUP:
                        dragMovedOutsideOrigin = true;
                        hoverTargetTab = hitCard;
                        setHoveredGroupHighlight(draggingTab.isPrivate == hitCard.isPrivate
                                ? hitCard.groupId : null);
                        return;
                    case REORDER_GROUP:
                    case MOVE_PAST_GROUP:
                        hoverTargetTab = null;
                        setHoveredGroupHighlight(null);
                        tryLiveGroupOrCardBlockSwap(draggingTab, hitCard, rawX, rawY, now);
                        return;
                    default:
                        break;
                }
            }

            if (isGroupsEnabled()) {
                for (Map.Entry<String, View> entry : renderedGroupViews.entrySet()) {
                    final String gid = entry.getKey();
                    final View gView = entry.getValue();
                    if (gid == null || gView == null || !gView.isAttachedToWindow()) continue;
                    if (gid.equals(draggingTab.groupId)) continue;
                    if (!getSettledWindowRect(gView, rect)) continue;
                    if (rawX < rect.left || rawX > rect.right || rawY < rect.top || rawY > rect.bottom) {
                        continue;
                    }
                    final TabGroup tg = tabManager.getGroup(gid);
                    if (tg == null) continue;
                    dragMovedOutsideOrigin = true;
                    if (!rearrangeMode) {
                        hoverTargetTab = null;
                        setHoveredGroupHighlight(draggingTab.isPrivate == tg.isPrivate ? gid : null);
                    } else {
                        hoverTargetTab = null;
                        setHoveredGroupHighlight(null);
                        tryLiveGroupSectionSwap(draggingTab, gid, rawY, rect, SystemClock.uptimeMillis());
                    }
                    return;
                }
            }
        }

        hoverTargetTab = null;
        setHoveredGroupHighlight(null);
    }

    private Tab findSettledCardAt(float rawX, float rawY, Rect scratch) {
        Tab best = null;
        float bestDistSq = Float.MAX_VALUE;
        final float maxSlopDistSq = (float) dp(14) * dp(14);
        for (Map.Entry<Tab, View> entry : renderedCardViews.entrySet()) {
            final Tab candidate = entry.getKey();
            final View card = entry.getValue();
            if (candidate == null || candidate == draggingTab
                    || card == null || !card.isAttachedToWindow()) {
                continue;
            }
            if (!getSettledWindowRect(card, scratch)) continue;
            if (rawX >= scratch.left - dp(4) && rawX <= scratch.right + dp(4)
                    && rawY >= scratch.top - dp(4) && rawY <= scratch.bottom + dp(4)) {
                return candidate;
            }
            final float cx = Math.max(scratch.left, Math.min(rawX, scratch.right));
            final float cy = Math.max(scratch.top, Math.min(rawY, scratch.bottom));
            final float dx = rawX - cx;
            final float dy = rawY - cy;
            final float distSq = dx * dx + dy * dy;
            if (distSq <= maxSlopDistSq && distSq < bestDistSq) {
                bestDistSq = distSq;
                best = candidate;
            }
        }
        return best;
    }

    private void tryLiveGroupOrCardBlockSwap(Tab dragged, Tab targetTab,
                                             float rawX, float rawY, long now) {
        if (now - lastLiveSwapMs < 220L) return;
        final TabGroup dg = tabManager.getGroupForTab(dragged);
        final TabGroup tg = tabManager.getGroupForTab(targetTab);
        if (tg != null) {
            final View gView = renderedGroupViews.get(tg.id);
            final Rect gRect = new Rect();
            if (gView != null && gView.isAttachedToWindow() && getSettledWindowRect(gView, gRect)) {
                tryLiveGroupSectionSwap(dragged, tg.id, rawY, gRect, now);
                return;
            }
        }
        if (dg == null) return;
        final View gView = renderedGroupViews.get(dg.id);
        final View tView = renderedCardViews.get(targetTab);
        final Rect gRect = new Rect();
        final Rect tRect = new Rect();
        if (gView == null || tView == null
                || !getSettledWindowRect(gView, gRect) || !getSettledWindowRect(tView, tRect)) {
            return;
        }
        final List<Tab> all = tabManager.getTabs();
        int dIdx = -1;
        for (int i = 0; i < all.size(); i++) {
            if (dg.id.equals(all.get(i).groupId)) {
                dIdx = i;
                break;
            }
        }
        final int tIdx = all.indexOf(targetTab);
        if (dIdx < 0 || tIdx < 0) return;
        final boolean movingDown = dIdx < tIdx;
        if (movingDown && rawY < tRect.centerY() - dp(8)) return;
        if (!movingDown && rawY > tRect.centerY() + dp(8)) return;
        if (tabManager.moveGroupToTab(dg.id, targetTab)) {
            lastLiveSwapMs = now;
            dragChangedOrder = true;
            dragMovedOutsideOrigin = true;
            triggerLiveSwapFeedback();
            relayoutDuringDragWithFlip();
        }
    }

    private void tryLiveGroupSectionSwap(Tab dragged, String targetGroupId,
                                         float rawY, Rect targetRect, long now) {
        if (now - lastLiveSwapMs < 220L) return;
        final TabGroup dg = tabManager.getGroupForTab(dragged);
        final List<Tab> all = tabManager.getTabs();
        int dIdx = dg != null ? -1 : all.indexOf(dragged);
        int tIdx = -1;
        for (int i = 0; i < all.size(); i++) {
            final String gid = all.get(i).groupId;
            if (dg != null && dIdx < 0 && dg.id.equals(gid)) dIdx = i;
            if (tIdx < 0 && targetGroupId.equals(gid)) tIdx = i;
        }
        if (dIdx < 0 || tIdx < 0) return;
        final boolean movingDown = dIdx < tIdx;
        final int centerY = targetRect.centerY();
        if (movingDown && rawY < centerY - dp(8)) return;
        if (!movingDown && rawY > centerY + dp(8)) return;

        final boolean moved = dg != null
                ? tabManager.reorderGroup(dg.id, targetGroupId)
                : tabManager.moveTabPastGroup(dragged, targetGroupId);
        if (moved) {
            lastLiveSwapMs = now;
            dragChangedOrder = true;
            dragMovedOutsideOrigin = true;
            triggerLiveSwapFeedback();
            relayoutDuringDragWithFlip();
        }
    }

    private void triggerLiveSwapFeedback() {
        if (draggingCardView != null) {
            draggingCardView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        }
    }

    private void setHoveredGroupHighlight(String groupId) {
        if (groupId == null ? hoverTargetGroupId == null : groupId.equals(hoverTargetGroupId)) {
            return;
        }
        if (hoverTargetGroupId != null) {
            final TabGroup prevGroup = tabManager.getGroup(hoverTargetGroupId);
            final GradientDrawable prevBg = renderedGroupBgs.get(hoverTargetGroupId);
            final View prevView = renderedGroupViews.get(hoverTargetGroupId);
            if (prevBg != null && prevGroup != null) {
                prevBg.setStroke(Math.max(1, dp(1)), prevGroup.fillColor(0x66));
            }
            if (prevView != null) {
                prevView.animate().scaleX(1f).scaleY(1f).setDuration(110L).start();
            }
        }
        hoverTargetGroupId = groupId;
        if (groupId != null) {
            final TabGroup nextGroup = tabManager.getGroup(groupId);
            final GradientDrawable nextBg = renderedGroupBgs.get(groupId);
            final View nextView = renderedGroupViews.get(groupId);
            if (nextBg != null && nextGroup != null) {
                nextBg.setStroke(Math.max(2, dp(2)), nextGroup.fillColor(0xEE));
            }
            if (nextView != null) {
                nextView.animate().scaleX(1.015f).scaleY(1.015f).setDuration(110L).start();
            }
        }
    }

    private void relayoutDuringDragWithFlip() {
        if (contentContainer == null || scrollView == null || draggingTab == null) return;
        if (activeFlipListener != null) {
            final ViewTreeObserver vto = contentContainer.getViewTreeObserver();
            if (vto.isAlive()) vto.removeOnPreDrawListener(activeFlipListener);
            activeFlipListener = null;
        }

        final int savedScrollY = scrollView.getScrollY();
        final Map<String, Rect> oldGroupRects = new HashMap<>();
        for (Map.Entry<String, View> entry : renderedGroupViews.entrySet()) {
            final View gv = entry.getValue();
            if (gv != null && gv.isAttachedToWindow()) {
                final Rect r = new Rect();
                getLiveWindowRect(gv, r);
                oldGroupRects.put(entry.getKey(), r);
                gv.animate().cancel();
                gv.setTranslationX(0f);
                gv.setTranslationY(0f);
            }
        }
        final Map<Tab, Rect> oldCardRects = new HashMap<>();
        for (Map.Entry<Tab, View> entry : renderedCardViews.entrySet()) {
            final View cv = entry.getValue();
            if (cv != null && cv.isAttachedToWindow()) {
                final Rect r = new Rect();
                getLiveWindowRect(cv, r);
                oldCardRects.put(entry.getKey(), r);
                cv.animate().cancel();
                cv.setTranslationX(0f);
                cv.setTranslationY(0f);
            }
        }
        final Rect oldSlotRect = new Rect();
        final boolean hadOldSlot = dropSlotView != null && dropSlotView.isAttachedToWindow();
        if (hadOldSlot) {
            getLiveWindowRect(dropSlotView, oldSlotRect);
            dropSlotView.animate().cancel();
            dropSlotView.setTranslationX(0f);
            dropSlotView.setTranslationY(0f);
        }

        rebuildContentInternal(true);

        final ViewTreeObserver observer = contentContainer.getViewTreeObserver();
        if (!observer.isAlive()) return;
        final ViewTreeObserver.OnPreDrawListener listener = new ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                if (contentContainer != null) {
                    final ViewTreeObserver vto = contentContainer.getViewTreeObserver();
                    if (vto.isAlive()) vto.removeOnPreDrawListener(this);
                }
                if (activeFlipListener == this) activeFlipListener = null;
                if (contentContainer == null || scrollView == null || draggingTab == null) {
                    return true;
                }

                scrollView.setScrollY(savedScrollY);

                // Measure ALL new layout positions while every view is untranslated.
                final Map<String, Rect> newGroupRects = new HashMap<>();
                for (Map.Entry<String, View> entry : renderedGroupViews.entrySet()) {
                    final View gv = entry.getValue();
                    if (gv != null && gv.isAttachedToWindow()) {
                        final Rect r = new Rect();
                        getLiveWindowRect(gv, r);
                        newGroupRects.put(entry.getKey(), r);
                    }
                }
                final Map<Tab, Rect> newCardRects = new HashMap<>();
                for (Map.Entry<Tab, View> entry : renderedCardViews.entrySet()) {
                    final View cv = entry.getValue();
                    if (cv != null && cv.isAttachedToWindow()) {
                        final Rect r = new Rect();
                        getLiveWindowRect(cv, r);
                        newCardRects.put(entry.getKey(), r);
                    }
                }
                final Rect newSlotRect = new Rect();
                final boolean hasNewSlot = dropSlotView != null && dropSlotView.isAttachedToWindow();
                if (hasNewSlot) {
                    getLiveWindowRect(dropSlotView, newSlotRect);
                }

                final Map<String, Integer> groupDx = new HashMap<>();
                final Map<String, Integer> groupDy = new HashMap<>();
                for (Map.Entry<String, Rect> entry : newGroupRects.entrySet()) {
                    final String gid = entry.getKey();
                    final Rect oldR = oldGroupRects.get(gid);
                    final View gv = renderedGroupViews.get(gid);
                    if (oldR == null || gv == null) continue;
                    final int dx = oldR.left - entry.getValue().left;
                    final int dy = oldR.top - entry.getValue().top;
                    groupDx.put(gid, dx);
                    groupDy.put(gid, dy);
                    if (dx != 0 || dy != 0) {
                        gv.setTranslationX(dx);
                        gv.setTranslationY(dy);
                        gv.animate().translationX(0f).translationY(0f)
                                .setDuration(FLIP_DURATION_MS)
                                .setInterpolator(FLIP_INTERPOLATOR)
                                .start();
                    }
                }

                for (Map.Entry<Tab, Rect> entry : newCardRects.entrySet()) {
                    final Rect oldR = oldCardRects.get(entry.getKey());
                    final View cv = renderedCardViews.get(entry.getKey());
                    if (oldR == null || cv == null) continue;
                    final String parentGid = cardParentGroupMap.get(cv);
                    final Integer pdx = parentGid != null ? groupDx.get(parentGid) : null;
                    final Integer pdy = parentGid != null ? groupDy.get(parentGid) : null;
                    final float dx = (oldR.left - entry.getValue().left) - (pdx != null ? pdx : 0);
                    final float dy = (oldR.top - entry.getValue().top) - (pdy != null ? pdy : 0);
                    if (Math.abs(dx) >= 1f || Math.abs(dy) >= 1f) {
                        cv.setTranslationX(dx);
                        cv.setTranslationY(dy);
                        cv.animate().translationX(0f).translationY(0f)
                                .setDuration(FLIP_DURATION_MS)
                                .setInterpolator(FLIP_INTERPOLATOR)
                                .start();
                    }
                }

                if (hadOldSlot && hasNewSlot && dropSlotView != null) {
                    final String parentGid = cardParentGroupMap.get(dropSlotView);
                    final Integer pdx = parentGid != null ? groupDx.get(parentGid) : null;
                    final Integer pdy = parentGid != null ? groupDy.get(parentGid) : null;
                    final float dx = (oldSlotRect.left - newSlotRect.left) - (pdx != null ? pdx : 0);
                    final float dy = (oldSlotRect.top - newSlotRect.top) - (pdy != null ? pdy : 0);
                    if (Math.abs(dx) >= 1f || Math.abs(dy) >= 1f) {
                        dropSlotView.setTranslationX(dx);
                        dropSlotView.setTranslationY(dy);
                        dropSlotView.animate().translationX(0f).translationY(0f)
                                .setDuration(FLIP_DURATION_MS)
                                .setInterpolator(FLIP_INTERPOLATOR)
                                .start();
                    }
                }
                return true;
            }
        };
        activeFlipListener = listener;
        observer.addOnPreDrawListener(listener);
    }

    private static void getLiveWindowRect(View view, Rect out) {
        final int[] loc = new int[2];
        view.getLocationInWindow(loc);
        out.set(loc[0], loc[1], loc[0] + view.getWidth(), loc[1] + view.getHeight());
    }

    private boolean getSettledWindowRect(View view, Rect out) {
        if (view == null || !view.isAttachedToWindow()) return false;
        final int[] loc = new int[2];
        view.getLocationInWindow(loc);
        float tx = view.getTranslationX();
        float ty = view.getTranslationY();
        final String parentGid = cardParentGroupMap.get(view);
        if (parentGid != null) {
            final View gv = renderedGroupViews.get(parentGid);
            if (gv != null) {
                tx += gv.getTranslationX();
                ty += gv.getTranslationY();
            }
        }
        final int left = Math.round(loc[0] - tx);
        final int top = Math.round(loc[1] - ty);
        out.set(left, top, left + view.getWidth(), top + view.getHeight());
        return true;
    }

    private static boolean isPointInView(View view, float rawX, float rawY, int slopPx) {
        if (view == null || !view.isAttachedToWindow()) return false;
        final int[] loc = new int[2];
        view.getLocationInWindow(loc);
        return rawX >= loc[0] - slopPx && rawX <= loc[0] + view.getWidth() + slopPx
                && rawY >= loc[1] - slopPx && rawY <= loc[1] + view.getHeight() + slopPx;
    }

    private void updateDragAutoScrollWindowY(float rawY) {
        if (scrollView == null || !scrollView.isAttachedToWindow()) return;
        final int[] scrollLoc = new int[2];
        scrollView.getLocationInWindow(scrollLoc);
        final float yInScroll = rawY - scrollLoc[1];
        final int zone = dp(64);
        final int h = scrollView.getHeight();
        int delta = 0;
        if (h > zone * 2) {
            if (yInScroll < zone) {
                delta = -dp(12);
            } else if (yInScroll > h - zone) {
                delta = dp(12);
            }
        }
        if (delta == dragAutoScrollDelta) return;
        dragAutoScrollDelta = delta;
        handler.removeCallbacks(dragAutoScrollRunnable);
        if (delta != 0) {
            handler.post(dragAutoScrollRunnable);
        }
    }

    private void stopDragAutoScroll() {
        dragAutoScrollDelta = 0;
        handler.removeCallbacks(dragAutoScrollRunnable);
    }

    private void handleLiveDragEnd(boolean cancelled) {
        if (draggingTab == null || dragSettling) return;
        dragSettling = true;
        stopDragAutoScroll();

        final Tab finishedTab = draggingTab;
        final View lifted = draggingCardView;
        final boolean movedOutside = dragMovedOutsideOrigin;
        final boolean changedOrder = dragChangedOrder;
        final boolean dropUngroup = !cancelled && hoverUngroupBar;
        final String dropGroupId = !cancelled && !dropUngroup ? hoverTargetGroupId : null;
        final Tab dropTargetTab = !cancelled && !dropUngroup ? hoverTargetTab : null;

        setHoveredGroupHighlight(null);
        if (dragBar != null) {
            dragBar.setBackgroundResource(R.drawable.bg_glass_dialog);
        }

        if (lifted == null || dragOverlay == null) {
            finalizeLiveDragState(finishedTab, movedOutside, changedOrder, !cancelled);
            return;
        }

        if (dropGroupId != null && !rearrangeMode && isGroupsEnabled()) {
            final TabGroup targetGroup = tabManager.getGroup(dropGroupId);
            if (targetGroup != null) {
                if (finishedTab.isPrivate != targetGroup.isPrivate) {
                    Toast.makeText(activity, R.string.tab_group_mix_blocked, Toast.LENGTH_SHORT).show();
                } else {
                    View targetAnchor = dropTargetTab != null
                            ? renderedCardViews.get(dropTargetTab) : renderedGroupViews.get(dropGroupId);
                    final int[] anchorLoc = new int[2];
                    final int[] overlayLoc = new int[2];
                    dragOverlay.getLocationInWindow(overlayLoc);
                    float targetX = dragCardStartLeft;
                    float targetY = dragCardStartTop;
                    if (targetAnchor != null && targetAnchor.isAttachedToWindow()) {
                        targetAnchor.getLocationInWindow(anchorLoc);
                        targetX = (anchorLoc[0] - overlayLoc[0])
                                + (targetAnchor.getWidth() - lifted.getWidth()) * 0.5f;
                        targetY = (anchorLoc[1] - overlayLoc[1])
                                + (targetAnchor.getHeight() - lifted.getHeight()) * 0.5f;
                    }
                    lifted.animate()
                            .translationX(targetX)
                            .translationY(targetY)
                            .scaleX(0.92f)
                            .scaleY(0.92f)
                            .alpha(0.75f)
                            .setDuration(150L)
                            .setInterpolator(FLIP_INTERPOLATOR)
                            .withEndAction(() -> {
                                final boolean added = dropTargetTab != null
                                        ? tabManager.addTabToGroup(finishedTab, targetGroup.id, dropTargetTab)
                                        : tabManager.addTabToGroup(finishedTab, targetGroup.id);
                                finalizeLiveDragState(finishedTab, movedOutside, changedOrder || added, false);
                            })
                            .start();
                    return;
                }
            }
        }

        boolean didChange = changedOrder;
        if (dropUngroup) {
            tabManager.removeTabFromGroup(finishedTab);
            host.tabsEdited();
            didChange = true;
            relayoutDuringDragWithFlip();
        }
        final boolean finalDidChange = didChange;

        final Runnable settleRun = () -> {
            if (draggingCardView != lifted || !dragSettling || dragOverlay == null) return;
            float targetX = dragCardStartLeft;
            float targetY = dragCardStartTop;
            if (dropSlotView != null && dropSlotView.isAttachedToWindow()) {
                final int[] slotLoc = new int[2];
                final int[] overlayLoc = new int[2];
                dropSlotView.getLocationInWindow(slotLoc);
                dragOverlay.getLocationInWindow(overlayLoc);
                targetX = (slotLoc[0] - overlayLoc[0])
                        + (dropSlotView.getWidth() - lifted.getWidth()) * 0.5f;
                targetY = slotLoc[1] - overlayLoc[1];
            }
            lifted.animate()
                    .translationX(targetX)
                    .translationY(targetY)
                    .scaleX(1f)
                    .scaleY(1f)
                    .alpha(1f)
                    .setDuration(150L)
                    .setInterpolator(FLIP_INTERPOLATOR)
                    .withEndAction(() -> finalizeLiveDragState(
                            finishedTab, movedOutside, finalDidChange, !cancelled))
                    .start();
        };

        if (dropUngroup && dropSlotView != null) {
            dropSlotView.post(settleRun);
        } else {
            settleRun.run();
        }
    }

    private void finalizeLiveDragState(Tab finishedTab, boolean movedOutside,
                                       boolean changedOrder, boolean allowLongPressMenu) {
        endLiveDragImmediate();
        if (changedOrder) {
            host.tabsEdited();
        }
        refresh();
        if (allowLongPressMenu && !movedOutside && !changedOrder && finishedTab != null && !rearrangeMode) {
            openTabCardActions(finishedTab);
        }
    }

    private void endLiveDragImmediate() {
        stopDragAutoScroll();
        if (contentContainer != null && activeFlipListener != null) {
            final ViewTreeObserver vto = contentContainer.getViewTreeObserver();
            if (vto.isAlive()) vto.removeOnPreDrawListener(activeFlipListener);
        }
        activeFlipListener = null;
        setHoveredGroupHighlight(null);
        if (draggingCardView != null) {
            draggingCardView.animate().cancel();
            draggingCardView.setElevation(0f);
            draggingCardView.setScaleX(1f);
            draggingCardView.setScaleY(1f);
            draggingCardView.setAlpha(1f);
            draggingCardView.setTranslationX(0f);
            draggingCardView.setTranslationY(0f);
        }
        if (dragOverlay != null) {
            dragOverlay.removeAllViews();
        }
        for (View cv : liveDragCardCache.values()) {
            if (cv != null) {
                cv.animate().cancel();
                cv.setTranslationX(0f);
                cv.setTranslationY(0f);
            }
        }
        liveDragCardCache.clear();
        for (View gv : renderedGroupViews.values()) {
            if (gv != null) {
                gv.animate().cancel();
                gv.setTranslationX(0f);
                gv.setTranslationY(0f);
                gv.setScaleX(1f);
                gv.setScaleY(1f);
            }
        }
        if (dropSlotView != null) {
            dropSlotView.animate().cancel();
            if (dropSlotView.getParent() instanceof ViewGroup) {
                ((ViewGroup) dropSlotView.getParent()).removeView(dropSlotView);
            }
        }
        draggingTab = null;
        draggingCardView = null;
        dropSlotView = null;
        dragSettling = false;
        dragCardWidth = 0;
        dragCardHeight = 0;
        dragMovedOutsideOrigin = false;
        dragChangedOrder = false;
        pendingDragRefresh = false;
        hoverTargetTab = null;
        hoverUngroupBar = false;

        if (dragBar != null) {
            dragBar.setBackgroundResource(R.drawable.bg_glass_dialog);
            if (rearrangeMode && !selectionMode) {
                if (dragHint != null) dragHint.setText(R.string.tab_switcher_rearrange_hint);
                dragBar.setVisibility(View.VISIBLE);
            } else {
                dragBar.setVisibility(View.GONE);
            }
        }
        if (newTabFab != null) {
            newTabFab.setVisibility((selectionMode || rearrangeMode) ? View.GONE : View.VISIBLE);
        }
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
        pendingUndo = null;
        final Dialog d = dialog;
        if (d != null) d.dismiss();
        host.closeAllTabsAndExit();
    }

    private void closeWithAnimation(final View card, final Tab t) {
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

    private boolean startCardDrag(View cardView, Tab tab) {
        if (cardView == null || !cardView.isAttachedToWindow() || tab == null || selectionMode) {
            return false;
        }
        if (draggingTab != null || dragSettling || stageView == null
                || dragOverlay == null || contentContainer == null || scrollView == null) {
            return false;
        }
        if (!(cardView.getParent() instanceof ViewGroup)) return false;

        final int cardW = cardView.getWidth();
        final int cardH = cardView.getHeight();
        if (cardW <= 0 || cardH <= 0) return false;

        hideUndoBanner();
        cardView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);

        final ViewGroup parentRow = (ViewGroup) cardView.getParent();
        final int indexInRow = parentRow.indexOfChild(cardView);
        final ViewGroup.LayoutParams origLp = cardView.getLayoutParams();
        final String parentGroupId = cardParentGroupMap.get(cardView);

        final int[] cardLoc = new int[2];
        final int[] overlayLoc = new int[2];
        cardView.getLocationInWindow(cardLoc);
        dragOverlay.getLocationInWindow(overlayLoc);
        final float startLeft = (cardLoc[0] - overlayLoc[0]) - cardView.getTranslationX();
        final float startTop = (cardLoc[1] - overlayLoc[1]) - cardView.getTranslationY();

        draggingTab = tab;
        draggingCardView = cardView;
        dragSettling = false;
        dragCardWidth = cardW;
        dragCardHeight = cardH;
        dragCardStartLeft = startLeft;
        dragCardStartTop = startTop;
        dragStartRawX = stageView.getLastRawX();
        dragStartRawY = stageView.getLastRawY();
        if (dragStartRawX == 0f && dragStartRawY == 0f) {
            dragStartRawX = cardLoc[0] + cardW * 0.5f;
            dragStartRawY = cardLoc[1] + cardH * 0.5f;
        }
        lastDragRawX = dragStartRawX;
        lastDragRawY = dragStartRawY;
        dragMovedOutsideOrigin = false;
        dragChangedOrder = false;
        pendingDragRefresh = false;
        lastLiveSwapMs = 0L;
        hoverTargetGroupId = null;
        hoverTargetTab = null;
        hoverUngroupBar = false;

        liveDragCardCache.clear();
        liveDragCardCache.putAll(renderedCardViews);
        liveDragCardCache.remove(tab);
        renderedCardViews.remove(tab);
        cardParentGroupMap.remove(cardView);

        dropSlotView = createDropSlotView(cardH);
        cardParentGroupMap.put(dropSlotView, parentGroupId);

        final ViewGroup.LayoutParams slotLp;
        if (origLp instanceof LinearLayout.LayoutParams) {
            final LinearLayout.LayoutParams copied = new LinearLayout.LayoutParams((LinearLayout.LayoutParams) origLp);
            copied.height = cardH;
            slotLp = copied;
        } else {
            slotLp = new ViewGroup.LayoutParams(cardW, cardH);
        }

        parentRow.removeViewAt(indexInRow);
        parentRow.addView(dropSlotView, indexInRow, slotLp);

        cardView.animate().cancel();
        cardView.setPressed(false);
        cardView.setAlpha(1f);
        cardView.setElevation(dp(14));
        cardView.setForeground(activity.getDrawable(R.drawable.bg_tab_card_border_active));

        final FrameLayout.LayoutParams overlayLp = new FrameLayout.LayoutParams(
                cardW, cardH, Gravity.TOP | Gravity.START);
        dragOverlay.removeAllViews();
        dragOverlay.addView(cardView, overlayLp);
        cardView.setPivotX(cardW * 0.5f);
        cardView.setPivotY(cardH * 0.5f);
        cardView.setTranslationX(startLeft);
        cardView.setTranslationY(startTop);
        cardView.invalidate();
        dragOverlay.invalidate();
        cardView.post(() -> {
            if (draggingCardView == cardView && !dragSettling && cardView.isAttachedToWindow()) {
                cardView.animate()
                        .scaleX(1.04f)
                        .scaleY(1.04f)
                        .setDuration(130L)
                        .setInterpolator(FLIP_INTERPOLATOR)
                        .start();
            }
        });

        stageView.notifyDragStarted();

        if (newTabFab != null) newTabFab.setVisibility(View.GONE);
        if (dragBar != null && dragHint != null) {
            final boolean grouped = tab.groupId != null && tabManager.getGroupForTab(tab) != null;
            if (rearrangeMode || !isGroupsEnabled()) {
                dragHint.setText(R.string.tab_switcher_drag_hint_reorder);
            } else {
                dragHint.setText(grouped
                        ? R.string.tab_switcher_drag_hint_ungroup
                        : R.string.tab_switcher_drag_hint_group);
            }
            dragBar.setBackgroundResource(R.drawable.bg_glass_dialog);
            dragBar.setVisibility(View.VISIBLE);
        }
        return true;
    }

    /**
     * Horizontal swipe closes a tab (outside selection/rearrange mode), long-press drags to
     * rearrange (or in rearrange mode horizontal drag immediately rearranges without closing).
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
                if (dragging || selectionMode) return;
                longPressed = true;
                final View card = activeView;
                activeView = null;
                if (!rearrangeMode && !isGroupsEnabled() && tabManager.count() <= 1) {
                    card.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                    openTabCardActions(tab);
                    return;
                }
                if (!startCardDrag(card, tab) && !rearrangeMode) {
                    openTabCardActions(tab);
                }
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
                    if (!selectionMode) {
                        handler.postDelayed(longPressRunnable, Math.min(350L, longPressTimeoutMs));
                    }
                    return true;
                case MotionEvent.ACTION_POINTER_DOWN:
                    cancelLongPressTimer();
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    final float dx = e.getRawX() - downX;
                    final float dy = e.getRawY() - downY;
                    if (Math.abs(dx) > slop || Math.abs(dy) > slop) {
                        cancelLongPressTimer();
                    }
                    if (longPressed) return true;
                    if (rearrangeMode && !selectionMode) {
                        if (Math.abs(dx) > slop * 0.75f && Math.abs(dx) > Math.abs(dy)) {
                            longPressed = true;
                            activeView = null;
                            final ViewParent p = v.getParent();
                            if (p != null) p.requestDisallowInterceptTouchEvent(true);
                            startCardDrag(v, tab);
                        }
                        return true;
                    }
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
            final Dialog expectedDialog = dialog;
            v.setEnabled(false);
            v.setOnTouchListener(null);
            final float off = v.getWidth() * (toRight ? 1.2f : -1.2f);
            v.animate().translationX(off).alpha(0f).setDuration(140)
                    .withEndAction(() -> {
                        if (dialog == expectedDialog && expectedDialog != null && expectedDialog.isShowing()) {
                            closeTab(tab);
                        }
                    }).start();
        }

        private void settle(View v) {
            v.animate().translationX(0f).alpha(1f).setDuration(120).start();
        }
    }

    private int dp(int v) {
        return BrowserDialogs.dp(activity, v);
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}
