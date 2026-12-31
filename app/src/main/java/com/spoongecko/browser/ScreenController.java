package com.spoongecko.browser;

import android.animation.ObjectAnimator;
import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;

/**
 * Owns visual chrome: flash-guard, progress bar, home panel visibility,
 * top/bottom toolbar positioning, edge-to-edge insets, fullscreen mode, and AMOLED theme.
 */
public final class ScreenController {

    private final Activity activity;
    private final FrameLayout contentContainer;
    private final View homePanel;
    private final ProgressBar progressBar;
    private final GlassProgressDrawable glassProgressDrawable;
    private final EditText urlBar;
    private final EditText searchBar;
    private final View suggestionsList;
    private final LinearLayout root;
    private final View urlPanel;
    private final View tabGroupBar;

    private final int originalPaddingLeft;
    private final int originalPaddingTop;
    private final int originalPaddingRight;
    private final int originalPaddingBottom;
    private final int groupBarBasePadLeft;
    private final int groupBarBasePadRight;
    private View flashGuard;
    private boolean bottomToolbar = false;
    private boolean fullScreenMode = false;
    private boolean tabGroupBarDesiredVisible = false;
    private ObjectAnimator progressAnimator;
    private int progressFadeGen = 0;
    private boolean compactToolbarInsets = false;
    private int lastHorizontalInsetPx = 0;
    private boolean lastInsetsBottomToolbar = false;
    private int lastInsetsHorizLeft = -1;
    private int lastInsetsHorizRight = -1;
    private int lastInsetsContentTop = -1;
    private int lastInsetsContentBottom = -1;

    public ScreenController(Activity activity) {
        this.activity = activity;
        this.root = activity.findViewById(R.id.root);
        this.urlPanel = activity.findViewById(R.id.url_bar_panel);
        this.tabGroupBar = activity.findViewById(R.id.tab_group_bar);
        this.contentContainer = activity.findViewById(R.id.content_container);
        this.homePanel = activity.findViewById(R.id.home_panel);
        this.progressBar = activity.findViewById(R.id.progress_bar);
        this.glassProgressDrawable = new GlassProgressDrawable(false);
        if (this.progressBar != null) {
            this.progressBar.setProgressDrawable(this.glassProgressDrawable);
        }
        this.urlBar = activity.findViewById(R.id.url_bar);
        this.searchBar = activity.findViewById(R.id.search_bar);
        this.suggestionsList = activity.findViewById(R.id.suggestions_list);
        this.originalPaddingLeft = urlPanel.getPaddingLeft();
        this.originalPaddingTop = urlPanel.getPaddingTop();
        this.originalPaddingRight = urlPanel.getPaddingRight();
        this.originalPaddingBottom = urlPanel.getPaddingBottom();
        this.groupBarBasePadLeft = tabGroupBar != null ? tabGroupBar.getPaddingLeft() : 0;
        this.groupBarBasePadRight = tabGroupBar != null ? tabGroupBar.getPaddingRight() : 0;
    }

    public void setProgressIncognito(boolean incognito) {
        glassProgressDrawable.setIncognito(incognito);
        if (progressBar != null) {
            progressBar.setIndeterminateTintList(ColorStateList.valueOf(
                    incognito ? 0xFFA78BFA : 0xFF0A84FF));
        }
    }

    public static void applyImmersiveWindow(Window w) {
        if (Build.VERSION.SDK_INT < 35) {
            clearLegacyBarColors(w);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            w.getAttributes().layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Build.VERSION.SDK_INT < 35) {
            setDecorFitsSystemWindowsCompat(w);
        } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            applyLegacyImmersiveUiVisibility(w);
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    @SuppressWarnings("deprecation")
    private static void setDecorFitsSystemWindowsCompat(Window w) {
        w.setDecorFitsSystemWindows(false);
    }

    @SuppressWarnings("deprecation")
    private static void clearLegacyBarColors(Window w) {
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);
    }

    @SuppressWarnings("deprecation")
    private static void applyLegacyImmersiveUiVisibility(Window w) {
        w.getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    public void makeImmersive() {
        applyImmersiveWindow(activity.getWindow());
    }

    public boolean isBottomToolbar() {
        return bottomToolbar;
    }

    /**
     * Moves the browser toolbar (url_bar_panel + progress_bar + optional find bar) between the
     * top and bottom of the screen without detaching content_container (keeping GeckoView's
     * surface intact).
     */
    public void applyToolbarPosition(boolean bottom) {
        this.bottomToolbar = bottom;

        View findBar = null;
        for (int i = 0; i < root.getChildCount(); i++) {
            final View child = root.getChildAt(i);
            if ("find_in_page_bar".equals(child.getTag())) {
                findBar = child;
                break;
            }
        }

        final int contentIdx = root.indexOfChild(contentContainer);
        final int urlIdx = root.indexOfChild(urlPanel);
        final boolean currentlyBottom = urlIdx > contentIdx;

        if (currentlyBottom != bottom) {
            root.removeView(urlPanel);
            if (tabGroupBar != null) root.removeView(tabGroupBar);
            if (progressBar != null) root.removeView(progressBar);
            if (findBar != null) root.removeView(findBar);

            if (bottom) {
                if (findBar != null) root.addView(findBar);
                if (progressBar != null) root.addView(progressBar);
                if (tabGroupBar != null) root.addView(tabGroupBar);
                root.addView(urlPanel);
            } else {
                int insertAt = 0;
                root.addView(urlPanel, insertAt++);
                if (tabGroupBar != null) root.addView(tabGroupBar, insertAt++);
                if (progressBar != null) root.addView(progressBar, insertAt++);
                if (findBar != null) root.addView(findBar, insertAt);
            }
        }

        if (progressBar != null && progressBar.getLayoutParams() instanceof LinearLayout.LayoutParams) {
            final LinearLayout.LayoutParams pLp =
                    (LinearLayout.LayoutParams) progressBar.getLayoutParams();
            final int overlap = Math.round(activity.getResources().getDisplayMetrics().density);
            pLp.topMargin = bottom ? 0 : -overlap;
            pLp.bottomMargin = bottom ? -overlap : 0;
            progressBar.setLayoutParams(pLp);
        }

        if (suggestionsList != null
                && suggestionsList.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            final FrameLayout.LayoutParams sLp =
                    (FrameLayout.LayoutParams) suggestionsList.getLayoutParams();
            final int targetGravity = bottom ? Gravity.BOTTOM : Gravity.TOP;
            if (sLp.gravity != targetGravity) {
                sLp.gravity = targetGravity;
                suggestionsList.setLayoutParams(sLp);
            }
        }

        root.requestApplyInsets();
    }

    public void installFlashGuard() {
        flashGuard = new View(activity);
        flashGuard.setBackgroundColor(Color.BLACK);
        flashGuard.setClickable(false);
        flashGuard.setFocusable(false);
        contentContainer.addView(flashGuard, 1, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
    }

    public void removeFlashGuard() {
        if (flashGuard == null) return;
        activity.runOnUiThread(() -> {
            if (flashGuard == null) return;
            if (flashGuard.getParent() != null) {
                try {
                    ((ViewGroup) flashGuard.getParent()).removeView(flashGuard);
                } catch (Exception ignored) {
                }
            }
            flashGuard = null;
        });
    }

    public void setTabGroupBarVisible(boolean show) {
        tabGroupBarDesiredVisible = show;
        if (tabGroupBar == null) return;
        final int target = (show && !fullScreenMode) ? View.VISIBLE : View.GONE;
        if (tabGroupBar.getVisibility() != target) {
            tabGroupBar.setVisibility(target);
        }
    }

    public int getHorizontalInsetPx() {
        return lastHorizontalInsetPx;
    }

    public void setCompactToolbarInsets(boolean compact) {
        if (compactToolbarInsets == compact) return;
        compactToolbarInsets = compact;
        if (root != null) {
            root.requestApplyInsets();
        }
    }

    public void showHomePanel(boolean show) {
        final int target = show ? View.VISIBLE : View.GONE;
        if (homePanel.getVisibility() == target) return;
        homePanel.setVisibility(target);
        contentContainer.requestApplyInsets();
    }

    public boolean isHomePanelVisible() {
        return homePanel.getVisibility() == View.VISIBLE;
    }

    public void setProgress(int progress) {
        activity.runOnUiThread(() -> {
            if (progressBar == null) return;
            if (progress >= 100) {
                progressBar.setIndeterminate(false);
                progressBar.animate().cancel();
                cancelProgressAnimator();
                final int gen = ++progressFadeGen;
                if (MotionPolish.animatorsEnabled() && progressBar.getVisibility() == View.VISIBLE) {
                    animateProgressTo(100, 140L);
                    progressBar.animate()
                            .alpha(0f)
                            .setStartDelay(90L)
                            .setDuration(200L)
                            .setInterpolator(MotionPolish.EMPHASIZED_ACCELERATE)
                            .withEndAction(() -> {
                                if (progressFadeGen != gen) return;
                                progressBar.setVisibility(View.GONE);
                                progressBar.setAlpha(1f);
                                progressBar.setProgress(0);
                            })
                            .start();
                } else {
                    progressBar.setProgress(100);
                    progressBar.setVisibility(View.GONE);
                    progressBar.setAlpha(1f);
                }
            } else if (progress <= 0) {
                progressFadeGen++;
                progressBar.animate().cancel();
                cancelProgressAnimator();
                progressBar.setAlpha(1f);
                if (!progressBar.isIndeterminate()) {
                    progressBar.setIndeterminate(true);
                }
                progressBar.setVisibility(View.VISIBLE);
            } else {
                progressFadeGen++;
                progressBar.animate().cancel();
                progressBar.setAlpha(1f);
                if (progressBar.isIndeterminate()) {
                    progressBar.setIndeterminate(false);
                    progressBar.setProgress(0);
                }
                progressBar.setVisibility(View.VISIBLE);
                if (MotionPolish.animatorsEnabled()) {
                    final int clamped = Math.max(progressBar.getProgress(), progress);
                    animateProgressTo(clamped, 220L);
                } else {
                    cancelProgressAnimator();
                    progressBar.setProgress(progress);
                }
            }
        });
    }

    public void setProgressBarVisible(boolean visible) {
        activity.runOnUiThread(() -> {
            if (progressBar == null) return;
            progressFadeGen++;
            progressBar.animate().cancel();
            cancelProgressAnimator();
            progressBar.setAlpha(1f);
            if (visible) {
                if (!progressBar.isIndeterminate()) {
                    progressBar.setIndeterminate(true);
                }
                progressBar.setVisibility(View.VISIBLE);
            } else {
                progressBar.setIndeterminate(false);
                progressBar.setProgress(0);
                progressBar.setVisibility(View.GONE);
            }
        });
    }

    private void animateProgressTo(int target, long durationMs) {
        if (progressBar == null) return;
        cancelProgressAnimator();
        final int current = progressBar.getProgress();
        if (current == target) return;
        progressAnimator = ObjectAnimator.ofInt(progressBar, "progress", current, target);
        progressAnimator.setDuration(durationMs);
        progressAnimator.setInterpolator(MotionPolish.EMPHASIZED_DECELERATE);
        progressAnimator.start();
    }

    private void cancelProgressAnimator() {
        if (progressAnimator != null) {
            progressAnimator.cancel();
            progressAnimator = null;
        }
    }

    public void setupWindowInsets() {
        final int findBaseH = Math.round(10f * activity.getResources().getDisplayMetrics().density);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int leftInset;
            int topInset;
            int rightInset;
            int navBottom;
            int imeBottom;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                final android.graphics.Insets sysAndCutout = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                leftInset = sysAndCutout.left;
                topInset = sysAndCutout.top;
                rightInset = sysAndCutout.right;
                navBottom = insets.getInsets(WindowInsets.Type.navigationBars()).bottom;
                imeBottom = insets.getInsets(WindowInsets.Type.ime()).bottom;
            } else {
                final int[] legacy = legacySystemWindowInsets(insets);
                leftInset = legacy[0];
                topInset = legacy[1];
                rightInset = legacy[2];
                navBottom = 0;
                imeBottom = legacy[3];
            }

            final float density = activity.getResources().getDisplayMetrics().density;
            final int horizLeft = fullScreenMode ? 0 : leftInset;
            final int horizRight = fullScreenMode ? 0 : rightInset;
            lastHorizontalInsetPx = horizLeft + horizRight;
            final int panelBaseLeft = compactToolbarInsets ? Math.round(6f * density) : originalPaddingLeft;
            final int panelBaseRight = compactToolbarInsets ? Math.round(6f * density) : originalPaddingRight;
            final int groupBaseLeft = compactToolbarInsets ? Math.round(6f * density) : groupBarBasePadLeft;
            final int groupBaseRight = compactToolbarInsets ? Math.round(2f * density) : groupBarBasePadRight;
            final int bottomInset = Math.max(imeBottom, fullScreenMode ? 0 : navBottom);
            if (bottomToolbar) {
                urlPanel.setPadding(
                        panelBaseLeft + horizLeft,
                        originalPaddingBottom,
                        panelBaseRight + horizRight,
                        originalPaddingTop + bottomInset);
                contentContainer.setPadding(
                        horizLeft,
                        fullScreenMode ? 0 : topInset,
                        horizRight,
                        0);
            } else {
                urlPanel.setPadding(
                        panelBaseLeft + horizLeft,
                        originalPaddingTop + topInset,
                        panelBaseRight + horizRight,
                        originalPaddingBottom);
                contentContainer.setPadding(
                        horizLeft,
                        0,
                        horizRight,
                        bottomInset);
            }
            if (tabGroupBar != null) {
                tabGroupBar.setPadding(
                        groupBaseLeft + horizLeft,
                        tabGroupBar.getPaddingTop(),
                        groupBaseRight + horizRight,
                        tabGroupBar.getPaddingBottom());
            }
            for (int i = 0; i < root.getChildCount(); i++) {
                final View child = root.getChildAt(i);
                if ("find_in_page_bar".equals(child.getTag())) {
                    child.setPadding(
                            findBaseH + horizLeft,
                            child.getPaddingTop(),
                            findBaseH + horizRight,
                            child.getPaddingBottom());
                    break;
                }
            }
            final int contentTop = bottomToolbar ? (fullScreenMode ? 0 : topInset) : 0;
            final int contentBottom = bottomToolbar ? 0 : bottomInset;
            final boolean contentBoundsChanged =
                    bottomToolbar != lastInsetsBottomToolbar
                            || horizLeft != lastInsetsHorizLeft
                            || horizRight != lastInsetsHorizRight
                            || contentTop != lastInsetsContentTop
                            || contentBottom != lastInsetsContentBottom;
            lastInsetsBottomToolbar = bottomToolbar;
            lastInsetsHorizLeft = horizLeft;
            lastInsetsHorizRight = horizRight;
            lastInsetsContentTop = contentTop;
            lastInsetsContentBottom = contentBottom;
            if (contentBoundsChanged
                    && suggestionsList != null
                    && suggestionsList.getVisibility() == View.VISIBLE) {
                suggestionsList.requestLayout();
            }
            return insets;
        });
    }

    public void setFullScreenMode(boolean fullScreen) {
        this.fullScreenMode = fullScreen;
        final Window window = activity.getWindow();
        if (fullScreen) {
            if (urlPanel.getVisibility() != View.GONE) urlPanel.setVisibility(View.GONE);
            if (tabGroupBar != null && tabGroupBar.getVisibility() != View.GONE) {
                tabGroupBar.setVisibility(View.GONE);
            }
            if (progressBar != null && progressBar.getVisibility() != View.GONE) {
                progressFadeGen++;
                progressBar.animate().cancel();
                cancelProgressAnimator();
                progressBar.setAlpha(1f);
                progressBar.setVisibility(View.GONE);
            }
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            hideSystemBars(window);
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (urlPanel.getVisibility() != View.VISIBLE) urlPanel.setVisibility(View.VISIBLE);
            if (tabGroupBar != null) {
                final int target = tabGroupBarDesiredVisible ? View.VISIBLE : View.GONE;
                if (tabGroupBar.getVisibility() != target) {
                    tabGroupBar.setVisibility(target);
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                final android.view.WindowInsetsController ctrl = window.getInsetsController();
                if (ctrl != null) {
                    ctrl.show(WindowInsets.Type.systemBars());
                }
            } else {
                applyLegacyFullScreenUiVisibility(window, false);
            }
        }
        root.requestApplyInsets();
    }

    /** Re-asserts immersive fullscreen bars and zeroed insets after rotation or window config change. */
    public void reapplyFullScreenInsets() {
        if (!fullScreenMode) return;
        hideSystemBars(activity.getWindow());
        root.requestApplyInsets();
    }

    /** Re-applies insets, re-layouts, and invalidates views after multi-window or stop/start transitions. */
    public void refreshAfterWindowChange() {
        if (root == null) return;
        root.requestApplyInsets();
        root.requestLayout();
        root.invalidate();
        if (contentContainer != null) {
            contentContainer.requestApplyInsets();
            contentContainer.requestLayout();
            contentContainer.invalidate();
        }
        final View gv = activity.findViewById(R.id.geckoview);
        if (gv != null) {
            gv.requestLayout();
            gv.invalidate();
        }
    }

    private static void hideSystemBars(Window window) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            final android.view.WindowInsetsController ctrl = window.getInsetsController();
            if (ctrl != null) {
                ctrl.setSystemBarsBehavior(
                        android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                ctrl.hide(WindowInsets.Type.systemBars());
            }
        } else {
            applyLegacyFullScreenUiVisibility(window, true);
        }
    }

    @SuppressWarnings("deprecation")
    private static int[] legacySystemWindowInsets(WindowInsets insets) {
        return new int[]{
                insets.getSystemWindowInsetLeft(),
                insets.getSystemWindowInsetTop(),
                insets.getSystemWindowInsetRight(),
                insets.getSystemWindowInsetBottom()
        };
    }

    @SuppressWarnings("deprecation")
    private static void applyLegacyFullScreenUiVisibility(Window window, boolean fullScreen) {
        if (fullScreen) {
            window.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        } else {
            window.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
    }

    public void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager)
                activity.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            if (urlBar != null && urlBar.getWindowToken() != null) {
                imm.hideSoftInputFromWindow(urlBar.getWindowToken(), 0);
            }
            if (searchBar != null && searchBar.getWindowToken() != null) {
                imm.hideSoftInputFromWindow(searchBar.getWindowToken(), 0);
            }
        }
    }
}
