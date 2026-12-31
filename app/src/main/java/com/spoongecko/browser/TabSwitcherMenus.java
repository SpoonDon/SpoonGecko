package com.spoongecko.browser;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * Dialogs and action menus for {@link TabSwitcher}: tab card actions, group options,
 * switcher overflow menu, close-all / close-group confirmations, and sub-dialog lifecycle.
 */
final class TabSwitcherMenus {

    private final TabSwitcher switcher;
    private final Activity activity;
    private final TabManager tabManager;
    private final TabSwitcher.Host host;

    private Dialog confirm;
    private Dialog subDialog;

    TabSwitcherMenus(TabSwitcher switcher) {
        this.switcher = switcher;
        this.activity = switcher.activity;
        this.tabManager = switcher.tabManager;
        this.host = switcher.host;
    }

    void showSubDialog(Dialog d) {
        if (d == null) return;
        final Dialog old = subDialog;
        if (old != null && old != d) {
            try { if (old.isShowing()) old.dismiss(); } catch (RuntimeException ignored) { }
        }
        subDialog = d;
    }

    void clearSubDialogRef() {
        if (subDialog != null && !subDialog.isShowing()) {
            subDialog = null;
        }
    }

    void dismissSubDialogs() {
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

    void confirmReopenTabsInMode(List<Tab> targets, boolean targetPrivate, boolean fromSelection) {
        showSubDialog(TabGroupDialogs.showReopenModeDialog(
                activity,
                targets.size(),
                targetPrivate,
                () -> {
                    if (fromSelection) switcher.exitSelectionMode();
                    host.reopenTabsInMode(targets, targetPrivate, true);
                },
                () -> {
                    if (fromSelection) switcher.exitSelectionMode();
                    host.reopenTabsInMode(targets, targetPrivate, false);
                },
                this::clearSubDialogRef));
    }

    void openTabCardActions(Tab t) {
        final boolean groupsEnabled = switcher.isGroupsEnabled();
        final boolean canRearrange = tabManager.count() > 1;
        if (switcher.selectionMode || switcher.rearrangeMode || t == null) return;
        if (t.isPrivate && host.hasLockedPrivateTabs()) return;
        showSubDialog(TabGroupDialogs.showTabCardGroupActions(
                activity,
                t,
                tabManager,
                groupsEnabled,
                canRearrange,
                new TabGroupDialogs.TabGroupActionCallbacks() {
                    @Override public void onRearrangeTabs() {
                        if (!switcher.isDialogShowing()) return;
                        switcher.enterRearrangeMode();
                    }

                    @Override public void onToggleKeepWarm() {
                        if (!switcher.isDialogShowing() || !tabManager.getTabs().contains(t)) return;
                        if (t.isPrivate && host.hasLockedPrivateTabs()) return;
                        t.keepWarm = !t.keepWarm;
                        host.tabsEdited();
                        switcher.refresh();
                        Toast.makeText(activity,
                                t.keepWarm ? R.string.tab_keep_warm_on_toast
                                        : R.string.tab_keep_warm_off_toast,
                                Toast.LENGTH_SHORT).show();
                    }

                    @Override public void onCreateNewGroupWithTab() {
                        if (!switcher.isDialogShowing() || !tabManager.getTabs().contains(t)) return;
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
                                    if (!switcher.isDialogShowing() || !tabManager.getTabs().contains(t)) return;
                                    if (t.isPrivate && host.hasLockedPrivateTabs()) return;
                                    tabManager.createGroup(title, colorIdx, one);
                                    host.tabsEdited();
                                    switcher.refresh();
                                },
                                TabSwitcherMenus.this::clearSubDialogRef));
                    }

                    @Override public void onPickExistingGroup() {
                        if (!switcher.isDialogShowing() || !tabManager.getTabs().contains(t)) return;
                        if (t.isPrivate && host.hasLockedPrivateTabs()) return;
                        showSubDialog(TabGroupDialogs.showGroupPicker(
                                activity,
                                tabManager.getGroups(t.isPrivate),
                                tabManager,
                                t.groupId,
                                picked -> {
                                    if (!switcher.isDialogShowing() || !tabManager.getTabs().contains(t)) return;
                                    if (picked == null || tabManager.getGroup(picked.id) == null) return;
                                    if (t.isPrivate && host.hasLockedPrivateTabs()) return;
                                    tabManager.addTabToGroup(t, picked.id);
                                    host.tabsEdited();
                                    switcher.refresh();
                                },
                                this::onCreateNewGroupWithTab,
                                TabSwitcherMenus.this::clearSubDialogRef));
                    }

                    @Override public void onRemoveFromGroup() {
                        if (!switcher.isDialogShowing() || !tabManager.getTabs().contains(t)) return;
                        if (t.isPrivate && host.hasLockedPrivateTabs()) return;
                        tabManager.removeTabFromGroup(t);
                        host.tabsEdited();
                        switcher.refresh();
                    }

                    @Override public void onReopenInOtherMode() {
                        if (!switcher.isDialogShowing() || !tabManager.getTabs().contains(t)) return;
                        if (MainActivity.safeWebUrl(t.url) == null) return;
                        if (t.isPrivate && host.hasLockedPrivateTabs()) return;
                        final List<Tab> one = new ArrayList<>();
                        one.add(t);
                        confirmReopenTabsInMode(one, !t.isPrivate, false);
                    }
                },
                this::clearSubDialogRef));
    }

    void openGroupMenu(TabGroup group) {
        if (group == null) return;
        if (group.isPrivate && host.hasLockedPrivateTabs()) return;
        showSubDialog(TabGroupDialogs.showGroupOptionsMenu(
                activity,
                group,
                false,
                new TabGroupDialogs.GroupMenuActions() {
                    @Override public void onRenameAndColor() {
                        if (!switcher.isDialogShowing() || tabManager.getGroup(group.id) == null) return;
                        if (group.isPrivate && host.hasLockedPrivateTabs()) return;
                        showSubDialog(TabGroupDialogs.showGroupEditor(
                                activity,
                                activity.getString(R.string.tab_group_rename_color),
                                group.title,
                                group.colorIndex,
                                activity.getString(R.string.action_ok),
                                (title, colorIdx) -> {
                                    if (!switcher.isDialogShowing() || tabManager.getGroup(group.id) == null) return;
                                    if (group.isPrivate && host.hasLockedPrivateTabs()) return;
                                    tabManager.renameGroup(group.id, title);
                                    tabManager.setGroupColor(group.id, colorIdx);
                                    host.tabsEdited();
                                    switcher.refresh();
                                },
                                TabSwitcherMenus.this::clearSubDialogRef));
                    }

                    @Override public void onAddTabToGroup() {
                        if (!switcher.isDialogShowing() || tabManager.getGroup(group.id) == null) return;
                        final Dialog d = switcher.getDialog();
                        if (d != null) d.dismiss();
                        host.openNewTabInGroup(group.id);
                    }

                    @Override public void onBookmarkGroup() {
                        if (!switcher.isDialogShowing() || tabManager.getGroup(group.id) == null) return;
                        if (group.isPrivate && host.hasLockedPrivateTabs()) return;
                        host.bookmarkTabGroup(group);
                    }

                    @Override public void onUngroup() {
                        if (!switcher.isDialogShowing() || tabManager.getGroup(group.id) == null) return;
                        if (group.isPrivate && host.hasLockedPrivateTabs()) return;
                        tabManager.ungroup(group.id);
                        host.tabsEdited();
                        switcher.refresh();
                    }

                    @Override public void onCloseGroup() {
                        if (!switcher.isDialogShowing() || tabManager.getGroup(group.id) == null) return;
                        if (group.isPrivate && host.hasLockedPrivateTabs()) return;
                        final List<Tab> members = tabManager.getGroupTabs(group.id);
                        if (members.size() >= tabManager.count()) {
                            confirmCloseGroupExit(group);
                            return;
                        }
                        final TabManager.ClosedGroupUndo undo = tabManager.snapshotGroupForUndo(group.id);
                        tabManager.closeGroup(group.id);
                        host.tabsEdited();
                        switcher.showUndoBanner(undo);
                        switcher.refresh();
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
                switcher::closeEverythingAndExit,
                activity.getString(R.string.action_cancel),
                null,
                this::clearSubDialogRef));
    }

    void openSwitcherMoreMenu() {
        final boolean groupsEnabled = switcher.isGroupsEnabled();
        final boolean canRearrange = tabManager.count() > 1;
        if (switcher.selectionMode || switcher.rearrangeMode || (!groupsEnabled && !canRearrange)) return;
        final Boolean privFilter = switcher.activePrivateFilter();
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
                    ViewGroup.LayoutParams.MATCH_PARENT, switcher.dp(48));
            rlp.topMargin = switcher.dp(12);
            rearrangeBtn.setOnClickListener(v -> {
                d.dismiss();
                switcher.enterRearrangeMode();
            });
            content.addView(rearrangeBtn, rlp);
        }

        if (groupsEnabled) {
            final TextView groupBySiteBtn = BrowserDialogs.glassButton(
                    activity,
                    activity.getString(R.string.tab_switcher_group_by_site),
                    canRearrange ? BrowserDialogs.BTN_NEUTRAL : BrowserDialogs.BTN_PRIMARY);
            final LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, switcher.dp(48));
            glp.topMargin = switcher.dp(canRearrange ? 8 : 12);
            groupBySiteBtn.setOnClickListener(v -> {
                d.dismiss();
                final int created = tabManager.groupTabsBySite(privFilter);
                if (created > 0) {
                    host.tabsEdited();
                    switcher.refresh();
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
                    ViewGroup.LayoutParams.MATCH_PARENT, switcher.dp(48));
            tlp.topMargin = switcher.dp(8);
            toggleAllBtn.setOnClickListener(v -> {
                d.dismiss();
                tabManager.setAllGroupsCollapsed(anyExpanded, privFilter);
                host.tabsEdited();
                switcher.refresh();
            });
            content.addView(toggleAllBtn, tlp);
        }

        final TextView cancelBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
        final LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, switcher.dp(48));
        clp.topMargin = switcher.dp(8);
        cancelBtn.setOnClickListener(v -> d.dismiss());
        content.addView(cancelBtn, clp);

        d.setOnDismissListener(x -> clearSubDialogRef());
        showSubDialog(d);
        d.show();
    }

    void confirmCloseAll() {
        final int n = tabManager.count();
        if (n == 0 || activity.isFinishing() || activity.isDestroyed()) return;
        if (n == 1) {
            switcher.closeEverythingAndExit();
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
            switcher.closeEverythingAndExit();
        });
        c.setOnDismissListener(x -> {
            if (confirm == c) confirm = null;
        });
        confirm = c;
        c.show();
    }
}
