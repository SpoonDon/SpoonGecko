package com.spoongecko.browser;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;

/**
 * Shared dark-glass dialogs for creating, editing, picking, and managing TabGroups.
 */
final class TabGroupDialogs {

    interface EditorResult {
        void onSave(String title, int colorIndex);
    }

    interface GroupMenuActions {
        void onRenameAndColor();
        void onAddTabToGroup();
        void onBookmarkGroup();
        void onUngroup();
        void onCloseGroup();
        default void onOpenSwitcher() {}
    }

    interface TabGroupActionCallbacks {
        void onCreateNewGroupWithTab();
        void onPickExistingGroup();
        void onRemoveFromGroup();
        default void onRearrangeTabs() {}
        default void onToggleKeepWarm() {}
        default void onReopenInOtherMode() {}
    }

    private TabGroupDialogs() { }

    static Dialog showGroupEditor(Activity activity,
                                  String dialogTitle,
                                  String initialTitle,
                                  int initialColorIndex,
                                  String positiveLabel,
                                  EditorResult onSave,
                                  Runnable onDismissTrack) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return null;

        final LinearLayout content = BrowserDialogs.glassContent(activity);
        content.addView(BrowserDialogs.glassTitle(activity, dialogTitle));

        final EditText nameInput = BrowserDialogs.glassInput(
                activity,
                activity.getString(R.string.tab_group_name_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        if (!TextUtils.isEmpty(initialTitle)) {
            nameInput.setText(initialTitle);
            nameInput.setSelection(initialTitle.length());
        }
        final LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ilp.topMargin = BrowserDialogs.dp(activity, 12);
        content.addView(nameInput, ilp);

        final TextView colorHeader = new TextView(activity);
        colorHeader.setText(R.string.tab_group_color_label);
        colorHeader.setTextColor(0x99FFFFFF);
        colorHeader.setTextSize(12f);
        colorHeader.setTypeface(null, Typeface.BOLD);
        final LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = BrowserDialogs.dp(activity, 14);
        clp.bottomMargin = BrowserDialogs.dp(activity, 8);
        content.addView(colorHeader, clp);

        final int[] selectedColor = {TabGroup.clampColorIndex(initialColorIndex)};
        final View[] swatchViews = new View[TabGroup.PALETTE.length];

        final LinearLayout swatchGrid = new LinearLayout(activity);
        swatchGrid.setOrientation(LinearLayout.VERTICAL);
        final int perRow = 4;
        for (int row = 0; row < 2; row++) {
            final LinearLayout rowLayout = new LinearLayout(activity);
            rowLayout.setOrientation(LinearLayout.HORIZONTAL);
            rowLayout.setGravity(Gravity.CENTER);
            if (row > 0) {
                final LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.topMargin = BrowserDialogs.dp(activity, 8);
                rowLayout.setLayoutParams(rlp);
            }
            for (int col = 0; col < perRow; col++) {
                final int idx = row * perRow + col;
                final FrameLayout cell = new FrameLayout(activity);
                final int touchSize = BrowserDialogs.dp(activity, 48);
                final LinearLayout.LayoutParams cellLp = new LinearLayout.LayoutParams(0, touchSize, 1f);
                cell.setLayoutParams(cellLp);
                cell.setClickable(true);
                cell.setFocusable(true);
                cell.setContentDescription(TabGroup.COLOR_NAMES[idx]);

                final View dot = new View(activity);
                final int dotSize = BrowserDialogs.dp(activity, 30);
                final FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(
                        dotSize, dotSize, Gravity.CENTER);
                cell.addView(dot, dlp);
                swatchViews[idx] = dot;

                cell.setOnClickListener(v -> {
                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                    selectedColor[0] = idx;
                    refreshSwatches(activity, swatchViews, idx);
                });
                rowLayout.addView(cell);
            }
            swatchGrid.addView(rowLayout);
        }
        refreshSwatches(activity, swatchViews, selectedColor[0]);
        content.addView(swatchGrid);

        final TextView cancelBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
        final TextView saveBtn = BrowserDialogs.glassButton(
                activity, positiveLabel, BrowserDialogs.BTN_PRIMARY);
        content.addView(BrowserDialogs.glassButtonRow(activity, cancelBtn, saveBtn));

        final Dialog d = BrowserDialogs.createGlassDialog(activity, content, true, 0.88f);
        cancelBtn.setOnClickListener(v -> d.dismiss());
        saveBtn.setOnClickListener(v -> {
            final String title = TabGroup.sanitizeTitle(nameInput.getText().toString());
            d.dismiss();
            if (onSave != null) onSave.onSave(title, selectedColor[0]);
        });
        if (onDismissTrack != null) {
            d.setOnDismissListener(x -> onDismissTrack.run());
        }
        d.show();
        return d;
    }

    private static void refreshSwatches(Activity activity, View[] dots, int selectedIdx) {
        final int strokeSelected = BrowserDialogs.dp(activity, 3);
        final int strokeUnselected = BrowserDialogs.dp(activity, 1);
        for (int i = 0; i < dots.length; i++) {
            final GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.OVAL);
            bg.setColor(TabGroup.PALETTE[i]);
            if (i == selectedIdx) {
                bg.setStroke(strokeSelected, 0xFFFFFFFF);
            } else {
                bg.setStroke(strokeUnselected, 0x44FFFFFF);
            }
            dots[i].setBackground(bg);
            dots[i].setScaleX(i == selectedIdx ? 1.12f : 1f);
            dots[i].setScaleY(i == selectedIdx ? 1.12f : 1f);
        }
    }

    static Dialog showGroupPicker(Activity activity,
                                  List<TabGroup> groups,
                                  TabManager tabManager,
                                  String excludeGroupId,
                                  java.util.function.Consumer<TabGroup> onPickExisting,
                                  Runnable onCreateNew,
                                  Runnable onDismissTrack) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return null;
        final LinearLayout content = BrowserDialogs.glassContent(activity);
        content.addView(BrowserDialogs.glassTitle(
                activity, activity.getString(R.string.tab_switcher_add_to_group)));

        final Dialog d = BrowserDialogs.createGlassDialog(activity, content, true, 0.86f);
        if (groups != null) {
            for (TabGroup g : groups) {
                if (g == null || TextUtils.equals(g.id, excludeGroupId)) continue;
                final int memberCount = tabManager != null ? tabManager.getGroupTabs(g.id).size() : 0;
                final LinearLayout row = buildGroupPickerRow(activity, g, memberCount);
                row.setOnClickListener(v -> {
                    d.dismiss();
                    if (onPickExisting != null) onPickExisting.accept(g);
                });
                final LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.topMargin = BrowserDialogs.dp(activity, 8);
                content.addView(row, rlp);
            }
        }

        if (onCreateNew != null) {
            final TextView newGroupBtn = BrowserDialogs.glassButton(
                    activity,
                    activity.getString(R.string.tab_switcher_new_group),
                    BrowserDialogs.BTN_PRIMARY);
            final LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, BrowserDialogs.dp(activity, 48));
            nlp.topMargin = BrowserDialogs.dp(activity, 12);
            newGroupBtn.setOnClickListener(v -> {
                d.dismiss();
                onCreateNew.run();
            });
            content.addView(newGroupBtn, nlp);
        }

        final TextView cancelBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
        final LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, BrowserDialogs.dp(activity, 48));
        clp.topMargin = BrowserDialogs.dp(activity, 8);
        cancelBtn.setOnClickListener(v -> d.dismiss());
        content.addView(cancelBtn, clp);

        if (onDismissTrack != null) {
            d.setOnDismissListener(x -> onDismissTrack.run());
        }
        d.show();
        return d;
    }

    private static LinearLayout buildGroupPickerRow(Activity activity, TabGroup g, int count) {
        final LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(BrowserDialogs.dp(activity, 48));
        row.setPadding(
                BrowserDialogs.dp(activity, 14),
                BrowserDialogs.dp(activity, 10),
                BrowserDialogs.dp(activity, 14),
                BrowserDialogs.dp(activity, 10));
        row.setBackgroundResource(R.drawable.bg_chip);
        row.setClickable(true);
        row.setFocusable(true);

        final View dot = new View(activity);
        final GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(g.accentColor());
        dot.setBackground(dotBg);
        final LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                BrowserDialogs.dp(activity, 12), BrowserDialogs.dp(activity, 12));
        dlp.setMarginEnd(BrowserDialogs.dp(activity, 10));
        row.addView(dot, dlp);

        final TextView label = new TextView(activity);
        label.setText(g.displayTitle(activity.getString(R.string.tab_group_default_name)));
        label.setTextColor(0xF5FFFFFF);
        label.setTextSize(14f);
        label.setTypeface(null, Typeface.BOLD);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(label, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView countBadge = new TextView(activity);
        countBadge.setText(String.valueOf(count));
        countBadge.setTextColor(0xCCFFFFFF);
        countBadge.setTextSize(12f);
        countBadge.setTypeface(null, Typeface.BOLD);
        countBadge.setPadding(
                BrowserDialogs.dp(activity, 8),
                BrowserDialogs.dp(activity, 2),
                BrowserDialogs.dp(activity, 8),
                BrowserDialogs.dp(activity, 2));
        final GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setCornerRadius(BrowserDialogs.dp(activity, 999));
        badgeBg.setColor(g.fillColor(0x38));
        badgeBg.setStroke(Math.max(1, BrowserDialogs.dp(activity, 1)), g.fillColor(0x88));
        countBadge.setBackground(badgeBg);
        row.addView(countBadge);
        return row;
    }

    static Dialog showGroupOptionsMenu(Activity activity,
                                       TabGroup group,
                                       boolean includeOpenSwitcher,
                                       GroupMenuActions actions,
                                       Runnable onDismissTrack) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed() || group == null) {
            return null;
        }
        final LinearLayout content = BrowserDialogs.glassContent(activity);

        final LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        final View dot = new View(activity);
        final GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(group.accentColor());
        dot.setBackground(dotBg);
        final LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                BrowserDialogs.dp(activity, 12), BrowserDialogs.dp(activity, 12));
        dlp.setMarginEnd(BrowserDialogs.dp(activity, 10));
        header.addView(dot, dlp);
        header.addView(BrowserDialogs.glassTitle(activity,
                group.displayTitle(activity.getString(R.string.tab_group_default_name))));
        content.addView(header);

        final Dialog d = BrowserDialogs.createGlassDialog(activity, content, true, 0.84f);

        addActionRow(activity, content, R.drawable.ic_add,
                activity.getString(R.string.tab_group_new_tab_in_group), false, () -> {
                    d.dismiss();
                    if (actions != null) actions.onAddTabToGroup();
                });
        addActionRow(activity, content, R.drawable.ic_tab_group,
                activity.getString(R.string.tab_group_rename_color), false, () -> {
                    d.dismiss();
                    if (actions != null) actions.onRenameAndColor();
                });
        addActionRow(activity, content, R.drawable.ic_bookmark,
                activity.getString(R.string.tab_group_bookmark_all), false, () -> {
                    d.dismiss();
                    if (actions != null) actions.onBookmarkGroup();
                });
        if (includeOpenSwitcher) {
            addActionRow(activity, content, R.drawable.ic_new_tab,
                    activity.getString(R.string.tab_group_open_switcher), false, () -> {
                        d.dismiss();
                        if (actions != null) actions.onOpenSwitcher();
                    });
        }
        addActionRow(activity, content, R.drawable.ic_close,
                activity.getString(R.string.tab_group_ungroup_all), false, () -> {
                    d.dismiss();
                    if (actions != null) actions.onUngroup();
                });
        addActionRow(activity, content, R.drawable.ic_delete,
                activity.getString(R.string.tab_group_close_group), true, () -> {
                    d.dismiss();
                    if (actions != null) actions.onCloseGroup();
                });

        final TextView cancel = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
        final LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, BrowserDialogs.dp(activity, 48));
        clp.topMargin = BrowserDialogs.dp(activity, 12);
        cancel.setOnClickListener(v -> d.dismiss());
        content.addView(cancel, clp);

        if (onDismissTrack != null) {
            d.setOnDismissListener(x -> onDismissTrack.run());
        }
        d.show();
        return d;
    }

    static Dialog showTabCardGroupActions(Activity activity,
                                          Tab tab,
                                          TabManager tabManager,
                                          TabGroupActionCallbacks callbacks,
                                          Runnable onDismissTrack) {
        return showTabCardGroupActions(activity, tab, tabManager, true, false, callbacks, onDismissTrack);
    }

    static Dialog showTabCardGroupActions(Activity activity,
                                          Tab tab,
                                          TabManager tabManager,
                                          boolean groupsEnabled,
                                          boolean showRearrange,
                                          TabGroupActionCallbacks callbacks,
                                          Runnable onDismissTrack) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed() || tab == null) {
            return null;
        }
        final LinearLayout content = BrowserDialogs.glassContent(activity);
        final boolean lockedPrivate = tab.isPrivate && IncognitoLockController.isLocked(activity);
        final String rawTitle = lockedPrivate
                ? "Incognito tab"
                : (!TextUtils.isEmpty(tab.title) ? tab.title
                : (!TextUtils.isEmpty(tab.url) ? tab.url
                : activity.getString(R.string.tab_switcher_new_tab)));
        final TextView titleView = BrowserDialogs.glassTitle(activity, rawTitle);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        content.addView(titleView);

        final Dialog d = BrowserDialogs.createGlassDialog(activity, content, true, 0.84f);

        if (showRearrange) {
            addActionRow(activity, content, R.drawable.ic_drag_handle,
                    activity.getString(R.string.tab_switcher_rearrange), false, () -> {
                        d.dismiss();
                        if (callbacks != null) callbacks.onRearrangeTabs();
                    });
        }

        if (groupsEnabled) {
            addActionRow(activity, content, R.drawable.ic_tab_group,
                    activity.getString(R.string.tab_group_move_new), false, () -> {
                        d.dismiss();
                        if (callbacks != null) callbacks.onCreateNewGroupWithTab();
                    });

            final List<TabGroup> compatibleGroups = tabManager.getGroups(tab.isPrivate);
            boolean hasOtherGroup = false;
            for (TabGroup g : compatibleGroups) {
                if (!TextUtils.equals(g.id, tab.groupId)) {
                    hasOtherGroup = true;
                    break;
                }
            }
            if (hasOtherGroup) {
                addActionRow(activity, content, R.drawable.ic_new_tab,
                        activity.getString(R.string.tab_switcher_add_to_group), false, () -> {
                            d.dismiss();
                            if (callbacks != null) callbacks.onPickExistingGroup();
                        });
            }
            if (tabManager.getGroupForTab(tab) != null) {
                addActionRow(activity, content, R.drawable.ic_close,
                        activity.getString(R.string.tab_group_remove_tab), false, () -> {
                            d.dismiss();
                            if (callbacks != null) callbacks.onRemoveFromGroup();
                        });
            }
        }

        if (MainActivity.safeWebUrl(tab.url) != null
                && !(tab.isPrivate && IncognitoLockController.isLocked(activity))) {
            final boolean toPrivate = !tab.isPrivate;
            addActionRow(activity, content,
                    toPrivate ? R.drawable.ic_incognito : R.drawable.ic_new_tab,
                    activity.getString(toPrivate
                            ? R.string.tab_reopen_in_incognito
                            : R.string.tab_reopen_in_normal),
                    false, () -> {
                        d.dismiss();
                        if (callbacks != null) callbacks.onReopenInOtherMode();
                    });
        }

        addActionRow(activity, content, R.drawable.ic_lock,
                activity.getString(tab.keepWarm
                        ? R.string.tab_keep_warm_disable
                        : R.string.tab_keep_warm_enable),
                false, () -> {
                    d.dismiss();
                    if (callbacks != null) callbacks.onToggleKeepWarm();
                });

        final TextView cancel = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
        final LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, BrowserDialogs.dp(activity, 48));
        clp.topMargin = BrowserDialogs.dp(activity, 12);
        cancel.setOnClickListener(v -> d.dismiss());
        content.addView(cancel, clp);

        if (onDismissTrack != null) {
            d.setOnDismissListener(x -> onDismissTrack.run());
        }
        d.show();
        return d;
    }

    private static void addActionRow(Activity activity, LinearLayout parent,
                                     int iconRes, String labelText, boolean danger,
                                     Runnable onClick) {
        final LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(BrowserDialogs.dp(activity, 48));
        row.setPadding(
                BrowserDialogs.dp(activity, 12),
                BrowserDialogs.dp(activity, 10),
                BrowserDialogs.dp(activity, 12),
                BrowserDialogs.dp(activity, 10));
        row.setBackgroundResource(danger ? R.drawable.bg_glass_button_red : R.drawable.bg_chip);
        row.setClickable(true);
        row.setFocusable(true);

        final ImageView icon = new ImageView(activity);
        icon.setImageResource(iconRes);
        icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        icon.setColorFilter(danger ? 0xFFFF5E54 : 0xD9FFFFFF, PorterDuff.Mode.SRC_IN);
        final LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                BrowserDialogs.dp(activity, 18), BrowserDialogs.dp(activity, 18));
        ilp.setMarginEnd(BrowserDialogs.dp(activity, 12));
        row.addView(icon, ilp);

        final TextView label = new TextView(activity);
        label.setText(labelText);
        label.setTextColor(danger ? 0xFFFF5E54 : 0xF5FFFFFF);
        label.setTextSize(14f);
        label.setTypeface(null, Typeface.BOLD);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(label, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = BrowserDialogs.dp(activity, 8);
        row.setOnClickListener(v -> onClick.run());
        parent.addView(row, lp);
    }

    static Dialog showReopenModeDialog(Activity activity,
                                       int tabCount,
                                       boolean targetPrivate,
                                       Runnable onReplace,
                                       Runnable onKeepOriginals,
                                       Runnable onDismissTrack) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed() || tabCount <= 0) {
            return null;
        }
        final LinearLayout content = BrowserDialogs.glassContent(activity);
        content.addView(BrowserDialogs.glassTitle(activity,
                activity.getResources().getQuantityString(
                        targetPrivate
                                ? R.plurals.tab_reopen_incognito_title
                                : R.plurals.tab_reopen_normal_title,
                        tabCount, tabCount)));

        final TextView msg = BrowserDialogs.glassMessage(activity,
                activity.getString(targetPrivate
                        ? R.string.tab_reopen_incognito_message
                        : R.string.tab_reopen_normal_message));
        final LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = BrowserDialogs.dp(activity, 8);
        content.addView(msg, mlp);

        final Dialog d = BrowserDialogs.createGlassDialog(activity, content, true, 0.86f);

        final TextView replaceBtn = BrowserDialogs.glassButton(
                activity,
                activity.getString(R.string.tab_reopen_action_replace),
                BrowserDialogs.BTN_PRIMARY);
        if (targetPrivate) {
            replaceBtn.setBackgroundResource(R.drawable.bg_glass_tab_button_incognito);
            replaceBtn.setTextColor(activity.getColor(R.color.glass_incognito_accent_text));
        }
        final LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, BrowserDialogs.dp(activity, 48));
        rlp.topMargin = BrowserDialogs.dp(activity, 16);
        replaceBtn.setOnClickListener(v -> {
            d.dismiss();
            if (onReplace != null) onReplace.run();
        });
        content.addView(replaceBtn, rlp);

        final TextView keepBtn = BrowserDialogs.glassButton(
                activity,
                activity.getString(R.string.tab_reopen_action_keep),
                BrowserDialogs.BTN_NEUTRAL);
        final LinearLayout.LayoutParams klp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, BrowserDialogs.dp(activity, 48));
        klp.topMargin = BrowserDialogs.dp(activity, 8);
        keepBtn.setOnClickListener(v -> {
            d.dismiss();
            if (onKeepOriginals != null) onKeepOriginals.run();
        });
        content.addView(keepBtn, klp);

        final TextView cancelBtn = BrowserDialogs.glassButton(
                activity,
                activity.getString(R.string.action_cancel),
                BrowserDialogs.BTN_NEUTRAL);
        final LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, BrowserDialogs.dp(activity, 48));
        clp.topMargin = BrowserDialogs.dp(activity, 8);
        cancelBtn.setOnClickListener(v -> d.dismiss());
        content.addView(cancelBtn, clp);

        if (onDismissTrack != null) {
            d.setOnDismissListener(x -> onDismissTrack.run());
        }
        d.show();
        return d;
    }
}
