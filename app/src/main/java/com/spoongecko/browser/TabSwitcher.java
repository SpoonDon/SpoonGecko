package com.spoongecko.browser;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.TextView;

import org.mozilla.geckoview.GeckoView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * [TABS] Chrome-style tab switcher.
 *
 * A full-screen grid of tab cards, opened from the tab button. Each card shows the page title, a
 * letter badge for the site, a close button and a preview of the page. Tap a card to switch to
 * that tab, swipe it sideways (or tap its X) to close it. The top bar has "Close all" and
 * "New tab". The tab being viewed is outlined.
 *
 * Closing the LAST tab, by any route, leaves the browser at once and without a question (see
 * {@link Host#closeAllTabsAndExit()}). "Close all" asks first, in the app's own dialog style,
 * because it can close many tabs with one tap.
 *
 * Design rules, so that nothing that already works is touched:
 *  - It only uses the existing {@link TabManager} API (switchTo / closeTab / closeAll). Tabs,
 *    sessions, delegates, extensions, media playback and saving of tabs are all handled by the
 *    code that already exists; this class never creates or opens a GeckoSession.
 *  - It is a separate window (a Dialog), so no view of the main screen is added, moved or
 *    reordered. Closing it leaves the main screen exactly as it was.
 *  - Previews are small screenshots held in memory only (see {@link Tab#thumbnail}). Nothing is
 *    written to disk and nothing is fetched from the network (no favicon downloads).
 */
public final class TabSwitcher {

    private static final String TAG = "SpoonGecko";

    /** Height of a card's preview as a multiple of its width. */
    private static final float THUMB_RATIO = 1.15f;
    /** Width, in pixels, of a stored preview. Small on purpose: one is kept per tab. */
    private static final int THUMB_WIDTH_PX = 320;
    /** The switcher opens at once if the page screenshot has not arrived within this time. */
    private static final long CAPTURE_TIMEOUT_MS = 350L;
    private static final Paint THUMB_PAINT = new Paint(Paint.FILTER_BITMAP_FLAG);

    /** [INCOGNITO] Colours of an incognito card; the NORMAL_ ones are what item_tab_card.xml uses. */
    private static final int INCOGNITO_DOT = 0xFF6E4BD8;
    private static final int INCOGNITO_PREVIEW_BG = 0xFF1E1535;
    private static final int INCOGNITO_PLACEHOLDER = 0xAAC8B6FF;
    private static final int NORMAL_PREVIEW_BG = 0xFF0C0C0C;
    private static final int NORMAL_PLACEHOLDER = 0x66FFFFFF;

    private static final int[] AVATAR_COLORS = {
            0xFF5E5CE6, 0xFF0A84FF, 0xFF30B0C7, 0xFF32A852,
            0xFFD99A00, 0xFFE8590C, 0xFFD6336C, 0xFF7048E8
    };

    /** What the switcher needs from the screen that hosts it. */
    public interface Host {
        /** Open a new empty tab and show it (the same as the menu's "New tab"). */
        void openNewTab();
        /** Tabs were closed here: save the tab list. */
        void tabsEdited();
        /** True while the home page (search box) covers the page area. */
        boolean isHomePanelShown();
        /**
         * Close every tab that is left and leave the browser, with no question asked. Called when
         * the last tab is closed. The saved tab list is emptied, so the next start opens the home
         * page rather than bringing back a tab the user closed.
         */
        void closeAllTabsAndExit();
    }

    private final Activity activity;
    private final TabManager tabManager;
    private final GeckoView geckoView;
    private final Host host;
    private final int touchSlop;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private Dialog dialog;
    private Dialog confirm;
    private CardAdapter adapter;
    private TextView titleText;
    /** A preview is being taken before the switcher opens. */
    private boolean opening;

    public TabSwitcher(Activity activity, TabManager tabManager, GeckoView geckoView, Host host) {
        this.activity = activity;
        this.tabManager = tabManager;
        this.geckoView = geckoView;
        this.host = host;
        this.touchSlop = ViewConfiguration.get(activity).getScaledTouchSlop();
    }

    // ------------------------------------------------------------------
    // Opening
    // ------------------------------------------------------------------

    /** Opens the switcher. A fresh preview of the visible page is taken first (briefly). */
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

    /** Shows the switcher exactly once, whether the preview arrived, failed or timed out. */
    private final class OpenOnce implements Runnable {
        private boolean done;

        @Override public void run() {
            if (done) return;
            done = true;
            opening = false;
            show();
        }
    }

    /**
     * Takes a screenshot of the page on screen for the active tab's card.
     *
     * @return true if a capture was started (then {@code onDone} is called when it ends);
     *         false if there is nothing to capture, and the caller carries on at once.
     */
    private boolean startCapture(final Tab tab, final Runnable onDone) {
        if (tab == null || tab.awaitingOpen) return false;
        // [INCOGNITO] No screenshot of an incognito page is taken or kept, not even in memory.
        if (tab.isPrivate) {
            tab.thumbnail = null;
            return false;
        }
        if (tab.url == null || tab.url.isEmpty() || host.isHomePanelShown()) {
            tab.thumbnail = null;      // the card shows its placeholder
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
                    onDone.run();
                    refresh();          // in case the switcher was already open (slow capture)
                }))
                .exceptionally(e -> {
                    Log.w(TAG, "tab preview failed", e);
                    activity.runOnUiThread(onDone);
                    return null;
                });
        return true;
    }

    /**
     * Scales a full-size screenshot down to a card preview: the top of the page, filling the
     * card. 16-bit colour and a small width keep each preview to a couple of hundred KB.
     */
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

    private void show() {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        if (dialog != null && dialog.isShowing()) return;

        final Dialog d = new Dialog(activity, android.R.style.Theme_Material_NoActionBar);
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
            // [INCOGNITO] This window lists the titles of incognito tabs, and it is a window of its
            // own (the protection of the main window does not cover it): keep it out of screenshots
            // and the recent-apps preview whenever an incognito tab exists.
            if (privateTabCount() > 0) w.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }

        // Keep the content clear of the system bars, whether or not this window is edge-to-edge.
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
        final GridView grid = d.findViewById(R.id.ts_grid);
        adapter = new CardAdapter();
        grid.setAdapter(adapter);
        // Cards are sized from the column width: redo them when it changes (rotation, split screen).
        grid.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (adapter != null && (r - l) != (or - ol)) adapter.notifyDataSetChanged();
        });

        d.findViewById(R.id.ts_back).setOnClickListener(v -> d.dismiss());
        d.findViewById(R.id.ts_close_all).setOnClickListener(v -> confirmCloseAll());
        final View newTabFab = d.findViewById(R.id.ts_new_tab_fab);
        if (newTabFab != null) {
            newTabFab.setOnClickListener(v -> {
                d.dismiss();
                host.openNewTab();
            });
        }

        d.setOnDismissListener(x -> {
            if (dialog == d) {
                dialog = null;
                adapter = null;
                titleText = null;
            }
        });

        dialog = d;
        updateTitle();
        d.show();

        // Start with the tab being viewed in sight.
        final int activeAt = tabManager.getActiveIndex();
        if (activeAt > 0) grid.setSelection(activeAt);
    }

    /** Left, top, right, bottom space taken by the system bars and display cut-outs. */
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

    /** Closes the switcher window (and the "close all" question) without touching any tab. */
    public void dismiss() {
        handler.removeCallbacksAndMessages(null);
        opening = false;
        final Dialog c = confirm;
        confirm = null;
        if (c != null) {
            try { c.dismiss(); } catch (RuntimeException ignored) { }
        }
        final Dialog d = dialog;
        dialog = null;
        adapter = null;
        titleText = null;
        if (d != null) {
            try { d.dismiss(); } catch (RuntimeException ignored) { }
        }
    }

    public boolean isShowing() {
        return opening || (dialog != null && dialog.isShowing());
    }

    /** The tab list or the active tab changed: redraw the cards. No-op when not showing. */
    public void refresh() {
        if (dialog == null || adapter == null) return;
        adapter.reload();
        updateTitle();
    }

    private void updateTitle() {
        if (titleText == null) return;
        final int n = tabManager.count();
        final int incognito = privateTabCount();
        final String base = n == 1 ? "1 tab" : n + " tabs";
        titleText.setText(incognito > 0 ? base + " \u00b7 " + incognito + " incognito" : base);
    }

    /** [INCOGNITO] How many of the open tabs are incognito tabs. */
    private int privateTabCount() {
        int count = 0;
        for (Tab t : tabManager.getTabs()) if (t.isPrivate) count++;
        return count;
    }

    // ------------------------------------------------------------------
    // Actions
    // ------------------------------------------------------------------

    private void select(Tab t) {
        final int idx = tabManager.getTabs().indexOf(t);
        if (idx >= 0) tabManager.switchTo(idx);
        final Dialog d = dialog;
        if (d != null) d.dismiss();
    }

    /**
     * Closes one tab. Same rule as the Back button's closeToOpener(): when the tab being viewed
     * is closed, another tab is switched to FIRST, so the session that gets closed is never the
     * one still attached to the GeckoView.
     */
    private void closeTab(Tab t) {
        final List<Tab> all = tabManager.getTabs();
        final int at = all.indexOf(t);
        if (at < 0) {
            reload();
            return;
        }
        if (all.size() == 1) {
            closeEverythingAndExit();      // the last tab: leave the browser, no question asked
            return;
        }
        if (all.size() > 1 && t == tabManager.getActiveTab()) {
            tabManager.switchTo(at + 1 < all.size() ? at + 1 : at - 1);
        }
        final int now = tabManager.getTabs().indexOf(t);
        if (now >= 0) tabManager.closeTab(now);   // the last tab is replaced by a new empty one
        host.tabsEdited();
        reload();
    }

    /**
     * "Close all": with one tab it is simply closing the last tab (no question); with several it
     * asks first, in the same style as the exit dialog (layout dialog_confirm).
     */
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
        // [RESIZE] 85% of the app window's width, and again whenever the window is resized.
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

    /** Hides the switcher, then hands over to the screen, which closes the tabs and exits. */
    private void closeEverythingAndExit() {
        final Dialog d = dialog;
        if (d != null) d.dismiss();
        host.closeAllTabsAndExit();
    }

    private void reload() {
        if (adapter != null) adapter.reload();
        updateTitle();
    }

    // ------------------------------------------------------------------
    // Cards
    // ------------------------------------------------------------------

    private static final class CardViewHolder {
        final View header;
        final TextView title;
        final TextView icon;
        final ImageView incognitoIcon;
        final ImageView favicon;
        final View preview;
        final ImageView thumb;
        final ImageView placeholderIcon;
        final TextView placeholder;
        final TextView domain;
        final TextView activeBadge;
        final View close;
        final GradientDrawable dot;
        final SwipeToClose swipe;
        Tab boundTab;
        Boolean boundActive;

        CardViewHolder(View v, SwipeToClose swipe) {
            this.header = v.findViewById(R.id.card_header);
            this.title = v.findViewById(R.id.card_title);
            this.icon = v.findViewById(R.id.card_icon);
            this.incognitoIcon = v.findViewById(R.id.card_incognito_icon);
            this.favicon = v.findViewById(R.id.card_favicon);
            this.preview = v.findViewById(R.id.card_preview);
            this.thumb = v.findViewById(R.id.card_thumb);
            this.placeholderIcon = v.findViewById(R.id.card_placeholder_icon);
            this.placeholder = v.findViewById(R.id.card_placeholder);
            this.domain = v.findViewById(R.id.card_domain);
            this.activeBadge = v.findViewById(R.id.card_active_badge);
            this.close = v.findViewById(R.id.card_close);
            this.dot = new GradientDrawable();
            this.dot.setShape(GradientDrawable.OVAL);
            this.icon.setBackground(this.dot);
            if (this.favicon != null) {
                FaviconStore.applyRoundedOutline(this.favicon, 4f);
            }
            this.swipe = swipe;
        }
    }

    private final class CardAdapter extends BaseAdapter {
        private static final int VIEW_TYPE_TAB = 0;
        private static final int VIEW_TYPE_ADD = 1;

        private final Drawable.ConstantState activeBorderState;
        private final Drawable.ConstantState inactiveBorderState;
        private List<Tab> data = new ArrayList<>(tabManager.getTabs());

        CardAdapter() {
            final Drawable active = activity.getDrawable(R.drawable.bg_tab_card_border_active);
            final Drawable inactive = activity.getDrawable(R.drawable.bg_tab_card_border);
            this.activeBorderState = active != null ? active.getConstantState() : null;
            this.inactiveBorderState = inactive != null ? inactive.getConstantState() : null;
        }

        void reload() {
            data = new ArrayList<>(tabManager.getTabs());
            notifyDataSetChanged();
        }

        @Override public int getViewTypeCount() { return 2; }
        @Override public int getItemViewType(int position) {
            return position < data.size() ? VIEW_TYPE_TAB : VIEW_TYPE_ADD;
        }
        @Override public int getCount() { return data.size() + 1; }
        @Override public Tab getItem(int position) {
            return position < data.size() ? data.get(position) : null;
        }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            final int colW = parent instanceof GridView ? ((GridView) parent).getColumnWidth() : 0;
            final int previewHeight = Math.round((colW > 0 ? colW : dp(160)) * THUMB_RATIO);

            if (getItemViewType(position) == VIEW_TYPE_ADD) {
                final View addView = convertView != null
                        ? convertView
                        : activity.getLayoutInflater().inflate(R.layout.item_tab_add_card, parent, false);
                final View body = addView.findViewById(R.id.add_card_body);
                final int totalHeight = dp(44) + previewHeight;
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

            final View v;
            final CardViewHolder h;
            if (convertView == null) {
                v = activity.getLayoutInflater().inflate(R.layout.item_tab_card, parent, false);
                h = new CardViewHolder(v, new SwipeToClose(touchSlop));
                v.setTag(h);
                h.close.setOnClickListener(x -> {
                    if (h.boundTab != null) closeWithAnimation(v, h.boundTab);
                });
                v.setOnClickListener(x -> {
                    if (h.boundTab != null) select(h.boundTab);
                });
                v.setOnTouchListener(h.swipe);
            } else {
                v = convertView;
                h = (CardViewHolder) v.getTag();
            }

            final Tab t = data.get(position);
            final boolean isActive = t == tabManager.getActiveTab();
            h.boundTab = t;
            h.swipe.tab = t;

            // A recycled card may still be mid-animation from the tab it showed before.
            v.animate().cancel();
            v.setTranslationX(0f);
            v.setAlpha(1f);
            v.setScaleX(1f);
            v.setScaleY(1f);
            if (h.boundActive == null || h.boundActive != isActive) {
                h.boundActive = isActive;
                final Drawable.ConstantState state = isActive ? activeBorderState : inactiveBorderState;
                if (state != null) {
                    v.setForeground(state.newDrawable(activity.getResources()));
                } else {
                    v.setForeground(activity.getDrawable(isActive
                            ? R.drawable.bg_tab_card_border_active : R.drawable.bg_tab_card_border));
                }
            }
            if (h.header != null) {
                h.header.setBackgroundColor(t.isPrivate
                        ? 0x247C3AED : (isActive ? 0x220A84FF : 0x14FFFFFF));
            }

            final String site = hostOf(t.url);
            final boolean blank = t.url == null || t.url.isEmpty();

            h.title.setText(blank ? (t.isPrivate ? "Incognito tab" : "New tab")
                    : !isBlank(t.title) ? t.title
                    : !site.isEmpty() ? site : t.url);

            if (t.isPrivate) {
                h.dot.setColor(INCOGNITO_DOT);
                h.icon.setText("");
            } else if (blank || site.isEmpty()) {
                h.dot.setColor(0xFF3A3A3C);
                h.icon.setText("");
            } else {
                final char c = site.charAt(0);
                h.dot.setColor(AVATAR_COLORS[(site.hashCode() & 0x7fffffff) % AVATAR_COLORS.length]);
                h.icon.setText(Character.isLetterOrDigit(c)
                        ? String.valueOf(c).toUpperCase(Locale.ROOT) : "\u2022");
            }
            FaviconStore.get(activity).bindTabCard(h.favicon, h.icon, t);
            if (t.isPrivate) {
                h.icon.setVisibility(View.GONE);
                if (h.incognitoIcon != null) h.incognitoIcon.setVisibility(View.VISIBLE);
            } else {
                if (h.incognitoIcon != null) h.incognitoIcon.setVisibility(View.GONE);
            }

            // Preview: sized from the column width so every card has the same proportions.
            final ViewGroup.LayoutParams lp = h.preview.getLayoutParams();
            if (lp.height != previewHeight) {
                lp.height = previewHeight;
                h.preview.setLayoutParams(lp);
            }
            // [INCOGNITO] Tinted preview area and placeholder text for an incognito card, and the
            // normal colours put back for any other card (a recycled view may have been incognito).
            h.preview.setBackgroundColor(t.isPrivate ? INCOGNITO_PREVIEW_BG : NORMAL_PREVIEW_BG);
            h.placeholder.setTextColor(t.isPrivate ? INCOGNITO_PLACEHOLDER : NORMAL_PLACEHOLDER);
            if (h.placeholderIcon != null) {
                h.placeholderIcon.setVisibility(t.isPrivate ? View.VISIBLE : View.GONE);
            }
            if (t.isPrivate) {
                h.thumb.setImageDrawable(null);
                h.thumb.setVisibility(View.GONE);
                h.placeholder.setText("Incognito");
                h.placeholder.setVisibility(View.VISIBLE);
            } else if (t.thumbnail != null && !blank) {
                h.thumb.setImageBitmap(t.thumbnail);
                h.thumb.setVisibility(View.VISIBLE);
                h.placeholder.setVisibility(View.GONE);
            } else {
                h.thumb.setImageDrawable(null);
                h.thumb.setVisibility(View.GONE);
                h.placeholder.setText(blank ? "SpoonGecko" : !site.isEmpty() ? site : t.url);
                h.placeholder.setVisibility(View.VISIBLE);
            }

            if (h.domain != null) {
                h.domain.setText(blank
                        ? (t.isPrivate ? "Private browsing" : "Start page")
                        : (!site.isEmpty() ? site : "Page"));
            }
            if (h.activeBadge != null) {
                h.activeBadge.setVisibility(isActive ? View.VISIBLE : View.GONE);
            }

            return v;
        }
    }

    private void closeWithAnimation(final View card, final Tab t) {
        card.animate().alpha(0f).scaleX(0.85f).scaleY(0.85f).setDuration(120)
                .withEndAction(() -> closeTab(t)).start();
    }

    /**
     * Horizontal swipe on a card closes its tab; a tap selects it; a vertical drag is left to the
     * grid, which scrolls (it takes the touch over and this listener gets ACTION_CANCEL).
     */
    private final class SwipeToClose implements View.OnTouchListener {
        Tab tab;
        private final int slop;
        private float downX;
        private float downY;
        private boolean dragging;

        SwipeToClose(int slop) {
            this.slop = slop;
        }

        @Override
        public boolean onTouch(View v, MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = e.getRawX();
                    downY = e.getRawY();
                    dragging = false;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    final float dx = e.getRawX() - downX;
                    final float dy = e.getRawY() - downY;
                    if (!dragging && Math.abs(dx) > slop && Math.abs(dx) > Math.abs(dy)) {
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
                    final float dx = e.getRawX() - downX;
                    final float dy = e.getRawY() - downY;
                    if (dragging) {
                        if (Math.abs(dx) > v.getWidth() * 0.4f) flingAway(v, dx > 0);
                        else settle(v);
                    } else if (Math.abs(dx) <= slop && Math.abs(dy) <= slop) {
                        v.performClick();
                    }
                    dragging = false;
                    return true;
                }
                case MotionEvent.ACTION_CANCEL:
                    if (dragging) settle(v);
                    dragging = false;
                    return true;
                default:
                    return false;
            }
        }

        private void flingAway(View v, boolean toRight) {
            final float off = v.getWidth() * (toRight ? 1.2f : -1.2f);
            v.animate().translationX(off).alpha(0f).setDuration(140)
                    .withEndAction(() -> closeTab(tab)).start();
        }

        private void settle(View v) {
            v.animate().translationX(0f).alpha(1f).setDuration(120).start();
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private int dp(int v) {
        return Math.round(v * activity.getResources().getDisplayMetrics().density);
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    /** "www." is dropped: the badge and the label look better as "example.com". */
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
