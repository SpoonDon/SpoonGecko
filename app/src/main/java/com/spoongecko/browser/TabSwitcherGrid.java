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
import android.graphics.drawable.GradientDrawable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.util.Log;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Builds the responsive grouped / flat card grid, group headers, collapsed preview strip,
 * add-tab card, tab card bindings, and scaled preview thumbnails for {@link TabSwitcher}.
 */
final class TabSwitcherGrid {

    private static final String TAG = "SpoonGecko";
    private static final float THUMB_RATIO = 1.15f;
    private static final int THUMB_WIDTH_PX = 320;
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

    private final TabSwitcher switcher;
    private final Activity activity;
    private final TabManager tabManager;
    private final TabSwitcher.Host host;

    TabSwitcherGrid(TabSwitcher switcher) {
        this.switcher = switcher;
        this.activity = switcher.activity;
        this.tabManager = switcher.tabManager;
        this.host = switcher.host;
    }

    static Bitmap makeThumbnail(Bitmap src) {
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

    void applyCapturedThumbnailInPlace(Tab tab) {
        if (tab == null || tab.isPrivate || tab.thumbnail == null) return;
        final String url = tab.url == null ? "" : tab.url;
        if (!url.equals(tab.thumbnailUrl)) return;
        final View card = switcher.renderedCardViews.get(tab);
        if (card == null || !card.isAttachedToWindow()) return;
        final ImageView thumb = card.findViewById(R.id.card_thumb);
        final TextView placeholder = card.findViewById(R.id.card_placeholder);
        if (thumb == null) return;
        final boolean shouldFade = switcher.pendingFadeThumbnails.remove(tab.thumbnail);
        thumb.setImageBitmap(tab.thumbnail);
        thumb.setVisibility(View.VISIBLE);
        MotionPolish.fadeInThumbnail(thumb, shouldFade);
        if (placeholder != null) placeholder.setVisibility(View.GONE);
    }

    void rebuildContentInternal(boolean preserveLiveDragCards) {
        final LinearLayout contentContainer = switcher.contentContainer;
        final ScrollView scrollView = switcher.scrollView;
        if (contentContainer == null || scrollView == null) return;
        final int savedScrollY = scrollView.getScrollY();

        if (preserveLiveDragCards) {
            switcher.drag.detachCachedCards();
        }
        switcher.renderedCardViews.clear();
        switcher.renderedGroupViews.clear();
        switcher.renderedGroupBgs.clear();
        switcher.cardParentGroupMap.clear();
        switcher.activeCardView = null;
        if (!preserveLiveDragCards) {
            switcher.drag.clearDropSlotRef();
        }
        contentContainer.removeAllViews();

        final Rect visible = DialogFit.visibleBounds(activity);
        final int usableW = visible.width() > 0 ? visible.width() : DialogFit.windowWidth(activity);
        final int availW = switcher.lastLayoutContentWidth > 0
                ? switcher.lastLayoutContentWidth : Math.max(dp(120), usableW - dp(24));

        final List<Tab> allTabs = new ArrayList<>();
        final Boolean privFilter = switcher.activePrivateFilter();
        for (Tab t : tabManager.getTabs()) {
            if (t == null) continue;
            if (privFilter == null || t.isPrivate == privFilter) {
                allTabs.add(t);
            }
        }
        final boolean groupsEnabled = switcher.isGroupsEnabled();

        if (!groupsEnabled) {
            renderFlatChunk(contentContainer, allTabs, availW,
                    !switcher.selectionMode && !switcher.rearrangeMode && !preserveLiveDragCards);
            if (preserveLiveDragCards) {
                scrollView.setScrollY(savedScrollY);
            } else {
                switcher.finishScrollAfterRebuild(savedScrollY);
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
        final boolean showAddCard = !switcher.selectionMode && !switcher.rearrangeMode && !preserveLiveDragCards;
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
            switcher.finishScrollAfterRebuild(savedScrollY);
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

        switcher.renderedGroupViews.put(group.id, container);
        switcher.renderedGroupBgs.put(group.id, boxBg);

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
        toggleArea.addView(titleView, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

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

        if (!switcher.selectionMode && !switcher.rearrangeMode) {
            final ImageButton addBtn = new ImageButton(activity);
            addBtn.setImageResource(R.drawable.ic_add);
            addBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            addBtn.setColorFilter(0xF5FFFFFF, PorterDuff.Mode.SRC_IN);
            addBtn.setBackgroundResource(R.drawable.bg_glass_row_selector);
            addBtn.setPadding(dp(12), dp(12), dp(12), dp(12));
            addBtn.setContentDescription(activity.getString(R.string.cd_tab_group_add_tab));
            addBtn.setOnClickListener(v -> {
                final Dialog d = switcher.getDialog();
                if (d != null) d.dismiss();
                host.openNewTabInGroup(group.id);
            });
            header.addView(addBtn, new LinearLayout.LayoutParams(dp(48), dp(48)));

            final ImageButton moreBtn = new ImageButton(activity);
            moreBtn.setImageResource(R.drawable.ic_more_vert);
            moreBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            moreBtn.setColorFilter(0xCCFFFFFF, PorterDuff.Mode.SRC_IN);
            moreBtn.setBackgroundResource(R.drawable.bg_glass_row_selector);
            moreBtn.setPadding(dp(12), dp(12), dp(12), dp(12));
            moreBtn.setContentDescription(activity.getString(R.string.cd_tab_group_options));
            moreBtn.setOnClickListener(v -> switcher.menus.openGroupMenu(group));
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
                if (switcher.selectionMode) {
                    switcher.toggleTabSelection(t);
                } else {
                    switcher.select(t);
                }
            });

            final boolean lockedPrivate = t.isPrivate && host.hasLockedPrivateTabs();
            final String site = SuggestionRanker.hostOf(t.url);
            final String label = lockedPrivate
                    ? "Incognito tab"
                    : (!TabSwitcher.isBlank(t.title) ? t.title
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
            final Dialog d = switcher.getDialog();
            final TabSwitcher.FilterMode currentFilter = switcher.filterMode;
            if (d != null) d.dismiss();
            if (currentFilter == TabSwitcher.FilterMode.INCOGNITO) {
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
        if (isActive) switcher.activeCardView = v;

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
                : !TabSwitcher.isBlank(t.title) ? t.title
                : !site.isEmpty() ? site : t.url);
        if (t.keepWarm && !lockedPrivate) {
            final SpannableString ss = new SpannableString("\u25CF " + baseTitle);
            ss.setSpan(new ForegroundColorSpan(0xFF93C5FD),
                    0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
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
            final boolean shouldFade = switcher.pendingFadeThumbnails.remove(t.thumbnail);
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

        closeBtn.setVisibility((switcher.selectionMode || switcher.rearrangeMode) ? View.GONE : View.VISIBLE);
        closeBtn.setOnClickListener(x -> switcher.closeWithAnimation(v, t));
        if (moreBtn != null) {
            moreBtn.setVisibility((switcher.selectionMode || switcher.rearrangeMode) ? View.GONE : View.VISIBLE);
            moreBtn.setOnClickListener(x -> {
                x.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                switcher.menus.openTabCardActions(t);
            });
        }

        if (dragHandle != null) {
            dragHandle.setVisibility((switcher.rearrangeMode && !switcher.selectionMode) ? View.VISIBLE : View.GONE);
            if (switcher.rearrangeMode && !switcher.selectionMode) {
                dragHandle.setOnTouchListener((hv, he) -> {
                    switch (he.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN: {
                            final ViewParent vp = v.getParent();
                            if (vp != null) vp.requestDisallowInterceptTouchEvent(true);
                            switcher.drag.startCardDrag(v, t);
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
            selectCheck.setVisibility(switcher.selectionMode ? View.VISIBLE : View.GONE);
        }

        switcher.renderedCardViews.put(t, v);
        bindCardSelectionVisual(v, t);

        v.setOnClickListener(x -> {
            if (switcher.selectionMode) {
                switcher.toggleTabSelection(t);
            } else if (switcher.rearrangeMode) {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            } else {
                switcher.select(t);
            }
        });
        v.setOnTouchListener(switcher.drag.createSwipeToClose(t));
        return v;
    }

    private View obtainCardOrSlotForGrid(Tab tab, int previewH, ViewGroup row, String groupId) {
        final View slot = switcher.drag.obtainSlotIfDragging(tab, previewH, groupId);
        if (slot != null) return slot;

        final View cached = switcher.drag.getCachedCard(tab);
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
            if (tab == tabManager.getActiveTab()) switcher.activeCardView = cached;
            switcher.renderedCardViews.put(tab, cached);
            switcher.cardParentGroupMap.put(cached, groupId);
            return cached;
        }
        final View created = createTabCardView(tab, previewH, row);
        switcher.drag.cacheCardIfDragging(tab, created);
        switcher.cardParentGroupMap.put(created, groupId);
        return created;
    }

    void bindCardSelectionVisual(View cardView, Tab t) {
        final boolean isActive = t == tabManager.getActiveTab();
        final boolean isSelected = switcher.selectionMode && switcher.selectedTabs.contains(t);
        final ImageView selectCheck = cardView.findViewById(R.id.card_select_check);
        if (selectCheck != null) {
            selectCheck.setVisibility(switcher.selectionMode ? View.VISIBLE : View.GONE);
            selectCheck.setImageResource(isSelected
                    ? R.drawable.ic_check_circle_on : R.drawable.ic_check_circle_off);
            if (isSelected) {
                selectCheck.setColorFilter(0xFF64B5FF, PorterDuff.Mode.SRC_IN);
            } else {
                selectCheck.clearColorFilter();
            }
        }
        if (isSelected || (!switcher.selectionMode && isActive)) {
            cardView.setForeground(activity.getDrawable(R.drawable.bg_tab_card_border_active));
        } else {
            cardView.setForeground(activity.getDrawable(R.drawable.bg_tab_card_border));
        }
    }

    private int dp(int v) {
        return switcher.dp(v);
    }
}
