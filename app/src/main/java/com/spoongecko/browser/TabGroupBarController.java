package com.spoongecko.browser;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Dialog;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.TouchDelegate;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * Owns the active tab group strip, group chip rendering, group undo banner,
 * and group quick-action dialogs, extracted from MainActivity.
 */
final class TabGroupBarController {

    private static final int INCOGNITO_ACCENT = 0xFFC8B6FF;

    interface Host {
        boolean isAlive();
        TabManager getTabManager();
        ScreenController getScreen();
        BookmarkRepository getBookmarks();
        TabSwitcher getTabSwitcher();
        Handler getUiHandler();
        boolean isCompactToolbarWidth();
        boolean isActiveTabPrivacyLocked();
        void persistAllTabs();
        void updateToolbarState();
        void updateTabCount();
        void updateTabButtonAppearance();
        void newTab();
        Tab addNewTab(boolean isPrivate);
        void attachDelegates(Tab tab);
        void setSuggestionsText(String text);
        void hideSuggestions();
        void showExitConfirmation();
        void leaveWithNoTabs();
        void refreshHomeBookmarks();
        boolean hasLockedPrivateTabs();
        void onIncognitoUnlocked();
        void askForIncognitoNotificationPermissionOnce();
        void closeDialog(Dialog d);
        void addExpandedTouchDelegate(List<TouchDelegate> list, View parent, View target, int minSize);
        TouchDelegate makeTouchDelegateComposite(View parent, List<TouchDelegate> list);
    }

    private final Activity activity;
    private final Host host;

    private final View tabGroupBar;
    private final View tabGroupBarBadge;
    private final View tabGroupBarDot;
    private final TextView tabGroupBarTitle;
    private final HorizontalScrollView tabGroupBarScroll;
    private final LinearLayout tabGroupBarTabs;
    private final View tabGroupBarIndicator;
    private final ImageButton tabGroupBarAdd;
    private final View tabGroupUndoBar;
    private final TextView tabGroupUndoText;
    private final TextView tabGroupUndoBtn;

    private Dialog activeGroupDialog;
    private boolean activeGroupDialogIsPrivate;
    private TabManager.ClosedGroupUndo pendingMainGroupUndo;
    private final Runnable mainGroupUndoTimeout = this::hideUndoBanner;
    private String lastSignature;
    private Boolean lastCompact;
    private boolean addTouchDelegateApplied;
    private String lastActiveGroupId;
    private float lastIndicatorLeft = -1f;
    private int lastIndicatorWidth = -1;
    private ValueAnimator indicatorAnimator;

    TabGroupBarController(Activity activity, Host host) {
        this.activity = activity;
        this.host = host;
        tabGroupBar = activity.findViewById(R.id.tab_group_bar);
        tabGroupBarBadge = activity.findViewById(R.id.tab_group_bar_badge);
        tabGroupBarDot = activity.findViewById(R.id.tab_group_bar_dot);
        tabGroupBarTitle = activity.findViewById(R.id.tab_group_bar_title);
        tabGroupBarScroll = activity.findViewById(R.id.tab_group_bar_scroll);
        tabGroupBarTabs = activity.findViewById(R.id.tab_group_bar_tabs);
        tabGroupBarIndicator = activity.findViewById(R.id.tab_group_bar_indicator);
        tabGroupBarAdd = activity.findViewById(R.id.tab_group_bar_add);
        tabGroupUndoBar = activity.findViewById(R.id.tab_group_undo_bar);
        tabGroupUndoText = activity.findViewById(R.id.tab_group_undo_text);
        tabGroupUndoBtn = activity.findViewById(R.id.tab_group_undo_btn);
        setupControls();
    }

    void destroy() {
        cancelIndicatorAnimator();
        host.getUiHandler().removeCallbacks(mainGroupUndoTimeout);
        host.closeDialog(activeGroupDialog);
        activeGroupDialog = null;
        activeGroupDialogIsPrivate = false;
        pendingMainGroupUndo = null;
    }

    private void cancelIndicatorAnimator() {
        if (indicatorAnimator != null) {
            indicatorAnimator.cancel();
            indicatorAnimator = null;
        }
    }

    boolean isVisible() {
        return tabGroupBar != null && tabGroupBar.getVisibility() == View.VISIBLE;
    }

    void invalidateSignature() {
        lastSignature = null;
    }

    void onPrivacyLocked() {
        if (activeGroupDialogIsPrivate || host.isActiveTabPrivacyLocked()) {
            host.closeDialog(activeGroupDialog);
            activeGroupDialog = null;
            activeGroupDialogIsPrivate = false;
        }
        if (pendingMainGroupUndo != null
                && pendingMainGroupUndo.group != null
                && pendingMainGroupUndo.group.isPrivate) {
            hideUndoBanner();
        }
        invalidateSignature();
    }

    void invalidateLayoutCache() {
        lastCompact = null;
        addTouchDelegateApplied = false;
        lastSignature = null;
    }

    private void setupControls() {
        if (tabGroupBarBadge != null) {
            MotionPolish.attachPressScale(tabGroupBarBadge, 0.95f);
        }
        if (tabGroupBarAdd != null) {
            MotionPolish.attachPressScale(tabGroupBarAdd, 0.92f);
            tabGroupBarAdd.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                final TabManager tabManager = host.getTabManager();
                final Tab active = tabManager == null ? null : tabManager.getActiveTab();
                final TabGroup group = (tabManager == null || active == null)
                        ? null : tabManager.getGroupForTab(active);
                if (group != null) {
                    openNewTabInGroup(group.id);
                }
            });
        }
        if (tabGroupUndoBtn != null) {
            tabGroupUndoBtn.setOnClickListener(v -> {
                final TabManager.ClosedGroupUndo undo = pendingMainGroupUndo;
                hideUndoBanner();
                if (undo != null) {
                    restoreClosedGroup(undo);
                }
            });
        }
    }

    void openNewTabInGroup(String groupId) {
        final TabManager tabManager = host.getTabManager();
        if (!host.isAlive() || tabManager == null) return;
        final TabGroup group = tabManager.getGroup(groupId);
        if (group == null) {
            host.newTab();
            return;
        }
        if (group.isPrivate && host.hasLockedPrivateTabs()) {
            IncognitoLockController.requestUnlock(activity, () -> {
                host.onIncognitoUnlocked();
                openNewTabInGroup(groupId);
            }, null);
            return;
        }
        if (group.isPrivate) {
            host.askForIncognitoNotificationPermissionOnce();
        }
        final Tab t = host.addNewTab(group.isPrivate);
        tabManager.addTabToGroup(t, group.id);
        host.setSuggestionsText("");
        host.getScreen().showHomePanel(true);
        host.updateToolbarState();
        host.updateTabCount();
        host.hideSuggestions();
        host.persistAllTabs();
    }

    void update() {
        final ScreenController screen = host.getScreen();
        final TabManager tabManager = host.getTabManager();
        if (screen == null || tabManager == null || tabGroupBar == null) return;
        final boolean enabled = BrowserSettings.isTabGroupsEnabled(activity);
        final Tab active = tabManager.getActiveTab();
        final boolean privacyLocked = host.isActiveTabPrivacyLocked();
        if (privacyLocked) {
            onPrivacyLocked();
        }
        final TabGroup group = (enabled && !privacyLocked)
                ? tabManager.getGroupForTab(active) : null;
        if (group == null) {
            lastSignature = null;
            lastActiveGroupId = null;
            lastIndicatorLeft = -1f;
            lastIndicatorWidth = -1;
            cancelIndicatorAnimator();
            if (tabGroupBarIndicator != null) tabGroupBarIndicator.setVisibility(View.GONE);
            screen.setTabGroupBarVisible(false);
            if (tabGroupBarTabs != null) tabGroupBarTabs.removeAllViews();
            return;
        }
        final List<Tab> members = tabManager.getGroupTabs(group.id);
        if (members.isEmpty()) {
            lastSignature = null;
            lastActiveGroupId = null;
            lastIndicatorLeft = -1f;
            lastIndicatorWidth = -1;
            cancelIndicatorAnimator();
            if (tabGroupBarIndicator != null) tabGroupBarIndicator.setVisibility(View.GONE);
            screen.setTabGroupBarVisible(false);
            if (tabGroupBarTabs != null) tabGroupBarTabs.removeAllViews();
            return;
        }

        screen.setTabGroupBarVisible(true);
        final float density = activity.getResources().getDisplayMetrics().density;
        final boolean compactGroupBar = host.isCompactToolbarWidth();
        final String defaultGroupTitle = activity.getString(R.string.tab_group_default_name);
        final String groupTitle = group.displayTitle(defaultGroupTitle);
        final StringBuilder sig = new StringBuilder(160);
        sig.append(group.id).append('|')
                .append(groupTitle).append('|')
                .append(group.accentColor()).append('|')
                .append(compactGroupBar).append('|')
                .append(System.identityHashCode(active));
        for (Tab m : members) {
            final int favId = (m.favicon != null && !m.favicon.isRecycled() && !m.isPrivate)
                    ? System.identityHashCode(m.favicon) : 0;
            sig.append(';').append(System.identityHashCode(m))
                    .append(':').append(m.isPrivate ? '1' : '0')
                    .append(':').append(m.keepWarm ? '1' : '0')
                    .append(':').append(favId)
                    .append(':').append(m.title == null ? "" : m.title)
                    .append(':').append(m.url == null ? "" : m.url);
        }
        final String signature = sig.toString();
        if (signature.equals(lastSignature)) {
            return;
        }
        lastSignature = signature;

        if (lastCompact == null || lastCompact != compactGroupBar) {
            lastCompact = compactGroupBar;
            if (tabGroupBarBadge != null) {
                final int bPadH = Math.round((compactGroupBar ? 8f : 10f) * density);
                tabGroupBarBadge.setPadding(bPadH, tabGroupBarBadge.getPaddingTop(),
                        bPadH, tabGroupBarBadge.getPaddingBottom());
            }
            if (tabGroupBarTitle != null) {
                tabGroupBarTitle.setMaxWidth(Math.round((compactGroupBar ? 84f : 112f) * density));
                tabGroupBarTitle.setTextSize(compactGroupBar ? 11.5f : 12f);
            }
            if (tabGroupBarScroll != null
                    && tabGroupBarScroll.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                final LinearLayout.LayoutParams slp =
                        (LinearLayout.LayoutParams) tabGroupBarScroll.getLayoutParams();
                slp.setMarginStart(Math.round((compactGroupBar ? 4f : 6f) * density));
                tabGroupBarScroll.setLayoutParams(slp);
            }
            if (tabGroupBarAdd != null && tabGroupBarAdd.getLayoutParams() != null) {
                final ViewGroup.LayoutParams alp = tabGroupBarAdd.getLayoutParams();
                alp.width = Math.round((compactGroupBar ? 42f : 48f) * density);
                tabGroupBarAdd.setLayoutParams(alp);
                addTouchDelegateApplied = false;
            }
        }
        if (!addTouchDelegateApplied && tabGroupBarAdd != null) {
            tabGroupBar.post(() -> {
                if (!host.isAlive() || tabGroupBar.getWidth() <= 0 || tabGroupBarAdd == null) return;
                final int minSize = Math.round(48f * activity.getResources().getDisplayMetrics().density);
                final List<TouchDelegate> list = new ArrayList<>();
                host.addExpandedTouchDelegate(list, tabGroupBar, tabGroupBarAdd, minSize);
                tabGroupBar.setTouchDelegate(list.isEmpty() ? null
                        : host.makeTouchDelegateComposite(tabGroupBar, list));
                addTouchDelegateApplied = true;
            });
        }

        if (tabGroupBarBadge != null) {
            final GradientDrawable badgeBg = new GradientDrawable();
            badgeBg.setCornerRadius(999f * density);
            badgeBg.setColor(group.fillColor(0x36));
            badgeBg.setStroke(Math.max(1, Math.round(density)), group.fillColor(0x99));
            tabGroupBarBadge.setBackground(badgeBg);
            tabGroupBarBadge.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                showGroupBarMenu(group);
            });
        }
        if (tabGroupBarDot != null) {
            final GradientDrawable dotBg = new GradientDrawable();
            dotBg.setShape(GradientDrawable.OVAL);
            dotBg.setColor(group.accentColor());
            tabGroupBarDot.setBackground(dotBg);
        }
        if (tabGroupBarTitle != null) {
            tabGroupBarTitle.setText(group.displayTitle(defaultGroupTitle));
        }

        if (tabGroupBarTabs == null) return;
        tabGroupBarTabs.removeAllViews();

        final int chipTouchH = Math.round(48f * density);
        final int chipVisualH = Math.round(32f * density);
        final int chipPadH = Math.round((compactGroupBar ? 8f : 10f) * density);
        final int chipMarginEnd = Math.round((compactGroupBar ? 4f : 6f) * density);
        final int maxChipLabelW = Math.round((compactGroupBar ? 90f : 118f) * density);
        final int activePadEnd = Math.round((compactGroupBar ? 32f : 36f) * density);
        final int iconSize = Math.round(14f * density);
        final int iconGap = Math.round(6f * density);
        View activeChipView = null;

        for (final Tab member : members) {
            final boolean isActive = member == active;
            final FrameLayout touchSlot = new FrameLayout(activity);
            touchSlot.setClickable(true);
            touchSlot.setFocusable(true);
            final LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, chipTouchH);
            slp.setMarginEnd(chipMarginEnd);
            touchSlot.setLayoutParams(slp);

            final LinearLayout pill = new LinearLayout(activity);
            pill.setOrientation(LinearLayout.HORIZONTAL);
            pill.setGravity(Gravity.CENTER_VERTICAL);
            pill.setPadding(chipPadH, 0, isActive ? activePadEnd : chipPadH, 0);
            final boolean useSlidingIndicator = tabGroupBarIndicator != null;
            final GradientDrawable pillBg = new GradientDrawable();
            pillBg.setCornerRadius(999f * density);
            if (isActive) {
                if (useSlidingIndicator) {
                    pillBg.setColor(0x00000000);
                } else {
                    pillBg.setColor(group.fillColor(0x44));
                    pillBg.setStroke(Math.max(1, Math.round(density)), group.fillColor(0xCC));
                }
            } else {
                pillBg.setColor(0x18FFFFFF);
                pillBg.setStroke(Math.max(1, Math.round(density)), 0x26FFFFFF);
            }
            pill.setBackground(pillBg);

            final ImageView fav = new ImageView(activity);
            fav.setScaleType(ImageView.ScaleType.CENTER_CROP);
            FaviconStore.applyRoundedOutline(fav, 3f);
            final LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(iconSize, iconSize);
            flp.setMarginEnd(iconGap);
            if (member.favicon != null && !member.favicon.isRecycled() && !member.isPrivate) {
                fav.setImageBitmap(member.favicon);
                fav.setVisibility(View.VISIBLE);
            } else if (member.isPrivate) {
                fav.setImageResource(R.drawable.ic_incognito);
                fav.setColorFilter(INCOGNITO_ACCENT, PorterDuff.Mode.SRC_IN);
                fav.setVisibility(View.VISIBLE);
            } else {
                fav.setVisibility(View.GONE);
            }
            pill.addView(fav, flp);

            final String hostStr = LocalAddress.hostOf(member.url);
            final String labelText = !TextUtils.isEmpty(member.title) ? member.title.trim()
                    : (!TextUtils.isEmpty(hostStr) ? hostStr
                    : (member.isPrivate ? activity.getString(R.string.home_incognito_badge)
                    : activity.getString(R.string.tab_switcher_new_tab)));

            final TextView tv = new TextView(activity);
            if (member.keepWarm) {
                final android.text.SpannableString ss =
                        new android.text.SpannableString("\u25CF " + labelText);
                ss.setSpan(new android.text.style.ForegroundColorSpan(0xFF93C5FD),
                        0, 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                tv.setText(ss);
            } else {
                tv.setText(labelText);
            }
            tv.setTextColor(isActive ? 0xFFF5F5F7 : 0xB8FFFFFF);
            tv.setTextSize(12f);
            tv.setTypeface(BrowserDialogs.interTypeface(activity),
                    isActive ? Typeface.BOLD : Typeface.NORMAL);
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            tv.setMaxWidth(maxChipLabelW);
            pill.addView(tv);

            touchSlot.addView(pill, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, chipVisualH, Gravity.CENTER_VERTICAL));

            if (isActive) {
                final ImageButton closeChipBtn = new ImageButton(activity);
                closeChipBtn.setImageResource(R.drawable.ic_close);
                closeChipBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                closeChipBtn.setColorFilter(0xD9FFFFFF, PorterDuff.Mode.SRC_IN);
                closeChipBtn.setBackgroundResource(android.R.color.transparent);
                closeChipBtn.setPadding(
                        Math.round(20f * density),
                        Math.round(18f * density),
                        Math.round(16f * density),
                        Math.round(18f * density));
                closeChipBtn.setContentDescription(activity.getString(R.string.cd_close_tab));
                closeChipBtn.setOnClickListener(v -> {
                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                    closeTabFromGroupBar(member);
                });
                touchSlot.addView(closeChipBtn, new FrameLayout.LayoutParams(
                        chipTouchH, chipTouchH, Gravity.END | Gravity.CENTER_VERTICAL));
            }

            touchSlot.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                final int idx = tabManager.getTabs().indexOf(member);
                if (idx >= 0) tabManager.switchTo(idx);
            });
            touchSlot.setOnLongClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                showGroupTabQuickActions(member);
                return true;
            });

            MotionPolish.attachPressScale(touchSlot, 0.95f);
            if (isActive) activeChipView = touchSlot;
            tabGroupBarTabs.addView(touchSlot);
        }

        if (activeChipView != null && tabGroupBarScroll != null) {
            final View targetChip = activeChipView;
            final String groupId = group.id;
            final int fillColor = group.fillColor(0x44);
            final int strokeColor = group.fillColor(0xCC);
            final int strokePx = Math.max(1, Math.round(density));
            final float cornerPx = 999f * density;
            tabGroupBarScroll.post(() -> {
                if (!host.isAlive() || !targetChip.isAttachedToWindow()) return;
                final int scrollX = Math.max(0,
                        targetChip.getLeft() - (tabGroupBarScroll.getWidth() - targetChip.getWidth()) / 2);
                tabGroupBarScroll.smoothScrollTo(scrollX, 0);

                if (tabGroupBarIndicator == null) return;
                final float targetLeft = targetChip.getLeft();
                final int targetWidth = targetChip.getWidth();
                if (targetWidth <= 0) {
                    tabGroupBarIndicator.setVisibility(View.GONE);
                    return;
                }
                final GradientDrawable indicatorBg = new GradientDrawable();
                indicatorBg.setCornerRadius(cornerPx);
                indicatorBg.setColor(fillColor);
                indicatorBg.setStroke(strokePx, strokeColor);
                tabGroupBarIndicator.setBackground(indicatorBg);
                tabGroupBarIndicator.setVisibility(View.VISIBLE);

                cancelIndicatorAnimator();
                final boolean sameGroup = groupId.equals(lastActiveGroupId);
                final boolean hasPrevious = lastIndicatorLeft >= 0f && lastIndicatorWidth > 0;
                final float startLeft = lastIndicatorLeft;
                final int startWidth = lastIndicatorWidth;

                lastActiveGroupId = groupId;
                lastIndicatorLeft = targetLeft;
                lastIndicatorWidth = targetWidth;

                final ViewGroup.LayoutParams ilp = tabGroupBarIndicator.getLayoutParams();
                if (!sameGroup || !hasPrevious || !MotionPolish.animatorsEnabled()
                        || (Math.abs(startLeft - targetLeft) < 1f && startWidth == targetWidth)) {
                    if (ilp != null) {
                        ilp.width = targetWidth;
                        tabGroupBarIndicator.setLayoutParams(ilp);
                    }
                    tabGroupBarIndicator.setTranslationX(targetLeft);
                    return;
                }

                indicatorAnimator = ValueAnimator.ofFloat(0f, 1f);
                indicatorAnimator.setDuration(220L);
                indicatorAnimator.setInterpolator(MotionPolish.EMPHASIZED_DECELERATE);
                indicatorAnimator.addUpdateListener(anim -> {
                    if (!host.isAlive() || tabGroupBarIndicator == null) return;
                    final float f = (Float) anim.getAnimatedValue();
                    final float curLeft = startLeft + (targetLeft - startLeft) * f;
                    final int curWidth = Math.round(startWidth + (targetWidth - startWidth) * f);
                    final ViewGroup.LayoutParams lp = tabGroupBarIndicator.getLayoutParams();
                    if (lp != null && lp.width != curWidth) {
                        lp.width = curWidth;
                        tabGroupBarIndicator.setLayoutParams(lp);
                    }
                    tabGroupBarIndicator.setTranslationX(curLeft);
                });
                indicatorAnimator.start();
            });
        } else if (tabGroupBarIndicator != null) {
            cancelIndicatorAnimator();
            tabGroupBarIndicator.setVisibility(View.GONE);
        }
    }

    private void closeTabFromGroupBar(Tab member) {
        final TabManager tabManager = host.getTabManager();
        if (!host.isAlive() || tabManager == null || member == null) return;
        if (tabManager.count() <= 1) {
            host.showExitConfirmation();
            return;
        }
        final int idx = tabManager.getTabs().indexOf(member);
        if (idx >= 0) {
            tabManager.closeTab(idx);
            host.persistAllTabs();
        }
    }

    void bookmarkTabGroup(TabGroup group) {
        final BookmarkRepository bookmarks = host.getBookmarks();
        final TabManager tabManager = host.getTabManager();
        if (!host.isAlive() || bookmarks == null || tabManager == null || group == null) return;
        final List<Tab> members = tabManager.getGroupTabs(group.id);
        final List<BookmarkRepository.BookmarkCandidate> candidates = new ArrayList<>();
        for (Tab t : members) {
            if (t != null && BookmarkRepository.isBookmarkable(t.url, t.title)) {
                candidates.add(new BookmarkRepository.BookmarkCandidate(t.url, t.title));
            }
        }
        if (candidates.isEmpty()) {
            Toast.makeText(activity, R.string.tab_group_nothing_to_bookmark, Toast.LENGTH_SHORT).show();
            return;
        }
        final String label = group.displayTitle(activity.getString(R.string.tab_group_default_name));
        bookmarks.saveBookmarks(candidates, savedCount -> {
            if (!host.isAlive()) return;
            host.refreshHomeBookmarks();
            Toast.makeText(activity,
                    activity.getString(R.string.tab_group_bookmarked_toast, savedCount, label),
                    Toast.LENGTH_SHORT).show();
        });
    }

    void restoreClosedGroup(TabManager.ClosedGroupUndo undo) {
        final TabManager tabManager = host.getTabManager();
        if (!host.isAlive() || tabManager == null || undo == null) return;
        if (undo.group != null && undo.group.isPrivate && host.hasLockedPrivateTabs()) {
            IncognitoLockController.requestUnlock(activity, () -> {
                host.onIncognitoUnlocked();
                restoreClosedGroup(undo);
            }, null);
            return;
        }
        final int count = tabManager.restoreClosedGroup(undo, tab -> {
            DesktopMode.apply(tab.session, tab.desktopMode);
            host.attachDelegates(tab);
        });
        if (count > 0) {
            host.updateToolbarState();
            host.updateTabCount();
            update();
            host.updateTabButtonAppearance();
            host.persistAllTabs();
        }
    }

    void showUndoBanner(TabManager.ClosedGroupUndo undo) {
        if (undo == null || tabGroupUndoBar == null || tabGroupUndoText == null) return;
        final Handler uiHandler = host.getUiHandler();
        uiHandler.removeCallbacks(mainGroupUndoTimeout);
        pendingMainGroupUndo = undo;
        final String label = undo.group.displayTitle(activity.getString(R.string.tab_group_default_name));
        tabGroupUndoText.setText(activity.getString(R.string.tab_group_closed_undo, label, undo.tabs.size()));
        final View tbBanner = activity.findViewById(R.id.tb_root);
        if (tabGroupUndoBar.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            final FrameLayout.LayoutParams ulp =
                    (FrameLayout.LayoutParams) tabGroupUndoBar.getLayoutParams();
            final float density = activity.getResources().getDisplayMetrics().density;
            final int baseBottom = Math.round(16f * density);
            if (tbBanner != null && tbBanner.getVisibility() == View.VISIBLE) {
                final Runnable applyOffset = () -> {
                    if (!host.isAlive() || tabGroupUndoBar == null
                            || !(tabGroupUndoBar.getLayoutParams() instanceof FrameLayout.LayoutParams)) {
                        return;
                    }
                    final FrameLayout.LayoutParams lp =
                            (FrameLayout.LayoutParams) tabGroupUndoBar.getLayoutParams();
                    final int h = tbBanner.getVisibility() == View.VISIBLE ? tbBanner.getHeight() : 0;
                    final int wantedBottom = h > 0 ? h + Math.round(20f * density) : baseBottom;
                    if (lp.bottomMargin != wantedBottom) {
                        lp.bottomMargin = wantedBottom;
                        tabGroupUndoBar.setLayoutParams(lp);
                    }
                };
                if (tbBanner.getHeight() > 0) {
                    applyOffset.run();
                } else {
                    ulp.bottomMargin = baseBottom;
                    tabGroupUndoBar.setLayoutParams(ulp);
                    tbBanner.post(applyOffset);
                }
            } else if (ulp.bottomMargin != baseBottom) {
                ulp.bottomMargin = baseBottom;
                tabGroupUndoBar.setLayoutParams(ulp);
            }
        }
        tabGroupUndoBar.setVisibility(View.VISIBLE);
        uiHandler.postDelayed(mainGroupUndoTimeout, 5500L);
    }

    private void hideUndoBanner() {
        host.getUiHandler().removeCallbacks(mainGroupUndoTimeout);
        pendingMainGroupUndo = null;
        if (tabGroupUndoBar != null) tabGroupUndoBar.setVisibility(View.GONE);
    }

    void showGroupBarMenu(TabGroup group) {
        final TabManager tabManager = host.getTabManager();
        if (!host.isAlive() || group == null || tabManager == null) return;
        if (group.isPrivate && host.hasLockedPrivateTabs()) return;
        host.closeDialog(activeGroupDialog);
        activeGroupDialogIsPrivate = group.isPrivate;
        activeGroupDialog = TabGroupDialogs.showGroupOptionsMenu(
                activity,
                group,
                true,
                new TabGroupDialogs.GroupMenuActions() {
                    @Override public void onRenameAndColor() {
                        if (!host.isAlive() || tabManager.getGroup(group.id) == null) return;
                        if (group.isPrivate && host.hasLockedPrivateTabs()) return;
                        host.closeDialog(activeGroupDialog);
                        activeGroupDialog = TabGroupDialogs.showGroupEditor(
                                activity,
                                activity.getString(R.string.tab_group_rename_color),
                                group.title,
                                group.colorIndex,
                                activity.getString(R.string.action_ok),
                                (title, colorIdx) -> {
                                    if (!host.isAlive() || tabManager.getGroup(group.id) == null) return;
                                    if (group.isPrivate && host.hasLockedPrivateTabs()) return;
                                    tabManager.renameGroup(group.id, title);
                                    tabManager.setGroupColor(group.id, colorIdx);
                                    host.persistAllTabs();
                                },
                                () -> activeGroupDialog = null);
                    }

                    @Override public void onAddTabToGroup() {
                        if (!host.isAlive() || tabManager.getGroup(group.id) == null) return;
                        openNewTabInGroup(group.id);
                    }

                    @Override public void onBookmarkGroup() {
                        if (!host.isAlive() || tabManager.getGroup(group.id) == null) return;
                        if (group.isPrivate && host.hasLockedPrivateTabs()) return;
                        bookmarkTabGroup(group);
                    }

                    @Override public void onUngroup() {
                        if (!host.isAlive() || tabManager.getGroup(group.id) == null) return;
                        if (group.isPrivate && host.hasLockedPrivateTabs()) return;
                        tabManager.ungroup(group.id);
                        host.persistAllTabs();
                    }

                    @Override public void onCloseGroup() {
                        if (!host.isAlive() || tabManager.getGroup(group.id) == null) return;
                        if (group.isPrivate && host.hasLockedPrivateTabs()) return;
                        final List<Tab> members = tabManager.getGroupTabs(group.id);
                        if (members.size() >= tabManager.count()) {
                            host.closeDialog(activeGroupDialog);
                            final String label = group.displayTitle(
                                    activity.getString(R.string.tab_group_default_name));
                            activeGroupDialog = BrowserDialogs.showGlassMessageDialog(
                                    activity,
                                    activity.getString(R.string.tab_group_close_exit_title),
                                    activity.getString(R.string.tab_group_close_exit_message, label),
                                    activity.getString(R.string.tab_group_close_group),
                                    BrowserDialogs.BTN_DANGER,
                                    host::leaveWithNoTabs,
                                    activity.getString(R.string.action_cancel),
                                    null,
                                    () -> activeGroupDialog = null);
                            return;
                        }
                        final TabManager.ClosedGroupUndo undo = tabManager.snapshotGroupForUndo(group.id);
                        tabManager.closeGroup(group.id);
                        host.persistAllTabs();
                        showUndoBanner(undo);
                    }

                    @Override public void onOpenSwitcher() {
                        final TabSwitcher ts = host.getTabSwitcher();
                        if (ts != null) ts.open();
                    }
                },
                () -> activeGroupDialog = null);
    }

    void showGroupTabQuickActions(Tab member) {
        final TabManager tabManager = host.getTabManager();
        if (!host.isAlive() || member == null || tabManager == null) return;
        if (member.isPrivate && host.hasLockedPrivateTabs()) return;
        host.closeDialog(activeGroupDialog);
        activeGroupDialogIsPrivate = member.isPrivate;
        activeGroupDialog = TabGroupDialogs.showTabCardGroupActions(
                activity,
                member,
                tabManager,
                new TabGroupDialogs.TabGroupActionCallbacks() {
                    @Override public void onCreateNewGroupWithTab() {
                        if (!host.isAlive() || !tabManager.getTabs().contains(member)) return;
                        if (member.isPrivate && host.hasLockedPrivateTabs()) return;
                        final List<Tab> one = new ArrayList<>();
                        one.add(member);
                        host.closeDialog(activeGroupDialog);
                        activeGroupDialog = TabGroupDialogs.showGroupEditor(
                                activity,
                                activity.getString(R.string.tab_switcher_new_group),
                                TabGroup.suggestTitleForUrl(member.url),
                                tabManager.nextSuggestedColorIndex(),
                                activity.getString(R.string.action_ok),
                                (title, colorIdx) -> {
                                    if (!host.isAlive() || !tabManager.getTabs().contains(member)) return;
                                    if (member.isPrivate && host.hasLockedPrivateTabs()) return;
                                    tabManager.createGroup(title, colorIdx, one);
                                    host.persistAllTabs();
                                },
                                () -> activeGroupDialog = null);
                    }

                    @Override public void onPickExistingGroup() {
                        if (!host.isAlive() || !tabManager.getTabs().contains(member)) return;
                        if (member.isPrivate && host.hasLockedPrivateTabs()) return;
                        host.closeDialog(activeGroupDialog);
                        activeGroupDialog = TabGroupDialogs.showGroupPicker(
                                activity,
                                tabManager.getGroups(member.isPrivate),
                                tabManager,
                                member.groupId,
                                picked -> {
                                    if (!host.isAlive() || !tabManager.getTabs().contains(member)) return;
                                    if (picked == null || tabManager.getGroup(picked.id) == null) return;
                                    if (member.isPrivate && host.hasLockedPrivateTabs()) return;
                                    tabManager.addTabToGroup(member, picked.id);
                                    host.persistAllTabs();
                                },
                                this::onCreateNewGroupWithTab,
                                () -> activeGroupDialog = null);
                    }

                    @Override public void onRemoveFromGroup() {
                        if (!host.isAlive() || !tabManager.getTabs().contains(member)) return;
                        if (member.isPrivate && host.hasLockedPrivateTabs()) return;
                        tabManager.removeTabFromGroup(member);
                        host.persistAllTabs();
                    }

                    @Override public void onToggleKeepWarm() {
                        if (!host.isAlive() || !tabManager.getTabs().contains(member)) return;
                        if (member.isPrivate && host.hasLockedPrivateTabs()) return;
                        member.keepWarm = !member.keepWarm;
                        invalidateSignature();
                        update();
                        host.persistAllTabs();
                        Toast.makeText(activity,
                                member.keepWarm ? R.string.tab_keep_warm_on_toast
                                        : R.string.tab_keep_warm_off_toast,
                                Toast.LENGTH_SHORT).show();
                    }
                },
                () -> activeGroupDialog = null);
    }
}
