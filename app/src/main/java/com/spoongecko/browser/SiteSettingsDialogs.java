package com.spoongecko.browser;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Dark glass dialogs for managing per-site permissions, desktop mode overrides,
 * and active HTTPS-Only session exceptions, both for the current site (from Site Info)
 * and across all configured sites (from Settings).
 */
final class SiteSettingsDialogs {

    private final Activity activity;
    private final List<Dialog> activeDialogs = new ArrayList<>();

    SiteSettingsDialogs(Activity activity) {
        this.activity = activity;
    }

    private void track(Dialog d) {
        activeDialogs.add(d);
        d.setOnDismissListener(x -> activeDialogs.remove(d));
    }

    private boolean safeShow(Dialog d) {
        if (d == null || activity.isFinishing() || activity.isDestroyed()) return false;
        track(d);
        try {
            d.show();
            return true;
        } catch (WindowManager.BadTokenException | IllegalArgumentException e) {
            activeDialogs.remove(d);
            return false;
        }
    }

    void dismissAll() {
        for (Dialog d : new ArrayList<>(activeDialogs)) {
            try {
                if (d.isShowing()) d.dismiss();
            } catch (Exception ignored) {
            }
        }
        activeDialogs.clear();
    }

    void showAllSitesManager(Runnable onChanged) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        final LinearLayout content = BrowserDialogs.glassContent(activity);
        content.addView(BrowserDialogs.glassTitle(activity,
                activity.getString(R.string.settings_site_permissions_title)));

        final TextView emptyView = BrowserDialogs.glassMessage(
                activity, activity.getString(R.string.site_settings_empty_list));
        emptyView.setPadding(BrowserDialogs.dp(activity, 4),
                BrowserDialogs.dp(activity, 12),
                BrowserDialogs.dp(activity, 4),
                BrowserDialogs.dp(activity, 12));
        content.addView(emptyView);

        final ListView listView = new ListView(activity);
        listView.setDivider(new ColorDrawable(0x1FFFFFFF));
        listView.setDividerHeight(Math.max(1, BrowserDialogs.dp(activity, 1)));
        final LinearLayout.LayoutParams lvp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, BrowserDialogs.dp(activity, 260));
        lvp.topMargin = BrowserDialogs.dp(activity, 12);
        content.addView(listView, lvp);

        final TextView clearAllBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.site_settings_clear_all), BrowserDialogs.BTN_DANGER);
        final TextView closeBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_close), BrowserDialogs.BTN_PRIMARY);
        content.addView(BrowserDialogs.glassButtonRow(activity, clearAllBtn, closeBtn));

        final Dialog d = BrowserDialogs.createGlassDialog(activity, content, false, 0.90f);

        final List<String> hosts = new ArrayList<>();
        final Map<String, String> summaries = new HashMap<>();
        final BaseAdapter adapter = new BaseAdapter() {
            @Override public int getCount() { return hosts.size(); }
            @Override public String getItem(int position) { return hosts.get(position); }
            @Override public long getItemId(int position) { return position; }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                final LinearLayout row;
                final TextView hostTv;
                final TextView subTv;
                if (convertView instanceof LinearLayout && convertView.getTag() instanceof TextView[]) {
                    row = (LinearLayout) convertView;
                    final TextView[] refs = (TextView[]) convertView.getTag();
                    hostTv = refs[0];
                    subTv = refs[1];
                } else {
                    row = new LinearLayout(activity);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setBackgroundResource(R.drawable.bg_glass_menu_item);
                    final int ph = BrowserDialogs.dp(activity, 10);
                    final int pv = BrowserDialogs.dp(activity, 10);
                    row.setPadding(ph, pv, ph, pv);
                    row.setMinimumHeight(BrowserDialogs.dp(activity, 52));

                    final LinearLayout textCol = new LinearLayout(activity);
                    textCol.setOrientation(LinearLayout.VERTICAL);

                    hostTv = new TextView(activity);
                    hostTv.setTextColor(0xF5FFFFFF);
                    hostTv.setTextSize(14.5f);
                    hostTv.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
                    hostTv.setSingleLine(true);
                    hostTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                    textCol.addView(hostTv);

                    subTv = new TextView(activity);
                    subTv.setTextColor(0xA6FFFFFF);
                    subTv.setTextSize(12f);
                    subTv.setTypeface(BrowserDialogs.interTypeface(activity));
                    subTv.setMaxLines(2);
                    subTv.setEllipsize(TextUtils.TruncateAt.END);
                    final LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    slp.topMargin = BrowserDialogs.dp(activity, 2);
                    textCol.addView(subTv, slp);

                    final LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                    tlp.setMarginEnd(BrowserDialogs.dp(activity, 10));
                    row.addView(textCol, tlp);

                    final ImageView chevron = new ImageView(activity);
                    chevron.setImageResource(R.drawable.ic_chevron_right);
                    chevron.setColorFilter(0x80FFFFFF, PorterDuff.Mode.SRC_IN);
                    chevron.setContentDescription(null);
                    row.addView(chevron, new LinearLayout.LayoutParams(
                            BrowserDialogs.dp(activity, 18), BrowserDialogs.dp(activity, 18)));
                    row.setTag(new TextView[]{hostTv, subTv});
                }

                final String host = hosts.get(position);
                hostTv.setText(host);
                final String summary = summaries.getOrDefault(host, "");
                if (summary == null || summary.isEmpty()) {
                    subTv.setVisibility(View.GONE);
                } else {
                    subTv.setVisibility(View.VISIBLE);
                    subTv.setText(summary);
                }
                return row;
            }
        };
        listView.setAdapter(adapter);

        final Runnable[] render = new Runnable[1];
        render[0] = () -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            hosts.clear();
            hosts.addAll(SitePermissionsStore.getConfiguredHosts(activity));
            summaries.clear();
            summaries.putAll(SitePermissionsStore.summariesForHosts(activity, hosts, false));
            adapter.notifyDataSetChanged();
            final boolean isEmpty = hosts.isEmpty();
            clearAllBtn.setEnabled(!isEmpty);
            clearAllBtn.setAlpha(isEmpty ? 0.45f : 1f);
            emptyView.setVisibility(isEmpty ? View.VISIBLE : View.GONE);
            listView.setVisibility(isEmpty ? View.GONE : View.VISIBLE);
            if (!isEmpty) {
                final int maxH = Math.min(BrowserDialogs.dp(activity, 340),
                        Math.max(BrowserDialogs.dp(activity, 120),
                                DialogFit.visibleBounds(activity).height() / 2));
                final int estH = Math.min(maxH, hosts.size() * BrowserDialogs.dp(activity, 68));
                final ViewGroup.LayoutParams lp = listView.getLayoutParams();
                if (lp.height != estH) {
                    lp.height = estH;
                    listView.setLayoutParams(lp);
                }
            }
        };

        listView.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= hosts.size()) return;
            final String host = hosts.get(position);
            showSiteSettings(host, false, null, () -> {
                render[0].run();
                if (onChanged != null) onChanged.run();
            });
        });

        clearAllBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            final Dialog confirm = BrowserDialogs.showGlassMessageDialog(
                    activity,
                    activity.getString(R.string.site_settings_clear_all_confirm_title),
                    activity.getString(R.string.site_settings_clear_all_confirm_msg),
                    activity.getString(R.string.site_settings_clear_all),
                    BrowserDialogs.BTN_DANGER,
                    () -> {
                        if (activity.isFinishing() || activity.isDestroyed()) return;
                        SitePermissionsStore.clearAll(activity);
                        render[0].run();
                        if (onChanged != null) onChanged.run();
                    },
                    activity.getString(R.string.action_cancel),
                    null,
                    null);
            if (confirm != null) track(confirm);
        });
        closeBtn.setOnClickListener(v -> d.dismiss());

        render[0].run();
        safeShow(d);
    }

    void showSiteSettings(String rawTarget,
                          boolean isPrivate,
                          Consumer<SitePermissionsStore.DesktopPref> onDesktopChanged,
                          Runnable onChanged) {
        final String host = SitePermissionsStore.normalizeHost(rawTarget);
        final String permScopeRaw = SitePermissionsStore.normalizePermissionScope(rawTarget);
        final String permScope = permScopeRaw.isEmpty() ? host : permScopeRaw;
        final String httpsKeyRaw = HttpsOnlyController.extractExceptionKey(rawTarget);
        final String httpsKey = httpsKeyRaw.isEmpty() ? host : httpsKeyRaw;
        final String displayHost = permScope;
        if (host.isEmpty() || activity.isFinishing() || activity.isDestroyed()) return;

        final LinearLayout content = BrowserDialogs.glassContent(activity);
        final TextView titleTv = BrowserDialogs.glassTitle(activity, displayHost);
        titleTv.setSingleLine(true);
        titleTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        content.addView(titleTv);

        if (isPrivate) {
            final TextView privNote = BrowserDialogs.glassMessage(
                    activity, activity.getString(R.string.site_settings_private_note));
            privNote.setTextColor(0xFFC8B6FF);
            privNote.setTextSize(12f);
            final LinearLayout.LayoutParams pnlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            pnlp.topMargin = BrowserDialogs.dp(activity, 4);
            content.addView(privNote, pnlp);
        }

        // Per-site Desktop Mode selector
        final TextView deskLabel = new TextView(activity);
        deskLabel.setText(activity.getString(R.string.site_settings_desktop_title));
        deskLabel.setTextColor(0xE6FFFFFF);
        deskLabel.setTextSize(13.5f);
        deskLabel.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
        final LinearLayout.LayoutParams dllp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dllp.topMargin = BrowserDialogs.dp(activity, 14);
        content.addView(deskLabel, dllp);

        final LinearLayout deskRow = new LinearLayout(activity);
        deskRow.setOrientation(LinearLayout.HORIZONTAL);
        final LinearLayout.LayoutParams drlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        drlp.topMargin = BrowserDialogs.dp(activity, 8);
        content.addView(deskRow, drlp);

        final SitePermissionsStore.DesktopPref[] deskOpts = {
                SitePermissionsStore.DesktopPref.DEFAULT,
                SitePermissionsStore.DesktopPref.DESKTOP,
                SitePermissionsStore.DesktopPref.MOBILE
        };
        final int[] deskLabels = {
                R.string.site_settings_desktop_default,
                R.string.site_settings_desktop_desktop,
                R.string.site_settings_desktop_mobile
        };
        final TextView[] deskChips = new TextView[deskOpts.length];
        final Runnable updateDeskChips = () -> {
            final SitePermissionsStore.DesktopPref cur =
                    SitePermissionsStore.getDesktopPref(activity, host, isPrivate);
            for (int i = 0; i < deskOpts.length; i++) {
                final boolean sel = cur == deskOpts[i];
                deskChips[i].setBackgroundResource(
                        sel ? R.drawable.bg_chip_selected : R.drawable.bg_chip);
                deskChips[i].setTextColor(sel ? 0xFF93C5FD : 0xCCFFFFFF);
            }
        };
        for (int i = 0; i < deskOpts.length; i++) {
            final SitePermissionsStore.DesktopPref opt = deskOpts[i];
            final TextView chip = new TextView(activity);
            chip.setText(activity.getString(deskLabels[i]));
            chip.setGravity(Gravity.CENTER);
            chip.setTextSize(12.5f);
            chip.setSingleLine(true);
            chip.setEllipsize(TextUtils.TruncateAt.END);
            final int cph = BrowserDialogs.dp(activity, 8);
            chip.setPadding(cph, 0, cph, 0);
            chip.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
            chip.setClickable(true);
            chip.setFocusable(true);
            chip.setMinHeight(BrowserDialogs.dp(activity, 48));
            final LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    0, BrowserDialogs.dp(activity, 48), 1f);
            if (i > 0) clp.setMarginStart(BrowserDialogs.dp(activity, 6));
            chip.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                SitePermissionsStore.setDesktopPref(activity, host, opt, isPrivate);
                updateDeskChips.run();
                if (onDesktopChanged != null) onDesktopChanged.accept(opt);
                if (onChanged != null) onChanged.run();
            });
            deskChips[i] = chip;
            deskRow.addView(chip, clp);
        }
        updateDeskChips.run();

        // Active HTTPS-Only session exception row
        if (HttpsOnlyController.isHostAllowedForSession(httpsKey, isPrivate)) {
            final LinearLayout httpsRow = new LinearLayout(activity);
            httpsRow.setOrientation(LinearLayout.HORIZONTAL);
            httpsRow.setGravity(Gravity.CENTER_VERTICAL);
            httpsRow.setBackgroundResource(R.drawable.bg_status_banner_warn);
            final int hp = BrowserDialogs.dp(activity, 12);
            httpsRow.setPadding(hp, BrowserDialogs.dp(activity, 8), BrowserDialogs.dp(activity, 8), BrowserDialogs.dp(activity, 8));
            final LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            hlp.topMargin = BrowserDialogs.dp(activity, 12);
            content.addView(httpsRow, hlp);

            final TextView httpsTv = new TextView(activity);
            httpsTv.setText(activity.getString(R.string.site_settings_https_exception_title));
            httpsTv.setTextColor(0xFFF59E0B);
            httpsTv.setTextSize(12.5f);
            final LinearLayout.LayoutParams htlp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            htlp.setMarginEnd(BrowserDialogs.dp(activity, 10));
            httpsRow.addView(httpsTv, htlp);

            final TextView revokeBtn = BrowserDialogs.glassButton(
                    activity, activity.getString(R.string.site_settings_https_require),
                    BrowserDialogs.BTN_PRIMARY);
            revokeBtn.setTextSize(12f);
            revokeBtn.setSingleLine(true);
            revokeBtn.setEllipsize(TextUtils.TruncateAt.END);
            revokeBtn.setOnClickListener(v -> {
                HttpsOnlyController.disallowHostForSession(httpsKey, isPrivate);
                httpsRow.setVisibility(View.GONE);
                if (onChanged != null) onChanged.run();
            });
            httpsRow.addView(revokeBtn, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, BrowserDialogs.dp(activity, 48)));
        }

        // Permissions header
        final TextView permsHeader = new TextView(activity);
        permsHeader.setText(activity.getString(R.string.site_settings_permissions_header));
        permsHeader.setTextColor(0x88FFFFFF);
        permsHeader.setTextSize(11f);
        permsHeader.setLetterSpacing(0.08f);
        permsHeader.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
        final LinearLayout.LayoutParams phlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        phlp.topMargin = BrowserDialogs.dp(activity, 16);
        phlp.bottomMargin = BrowserDialogs.dp(activity, 4);
        content.addView(permsHeader, phlp);

        final List<Runnable> permRefreshers = new ArrayList<>();
        final String[] keys = SitePermissionsStore.managedPermissionKeys();
        for (int i = 0; i < keys.length; i++) {
            final String key = keys[i];
            final boolean isAutoplay = "autoplay_audio".equals(key) || "autoplay_video".equals(key);

            final LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackgroundResource(R.drawable.bg_glass_menu_item);
            row.setClickable(true);
            row.setFocusable(true);
            row.setMinimumHeight(BrowserDialogs.dp(activity, 50));
            final int rp = BrowserDialogs.dp(activity, 8);
            row.setPadding(rp, BrowserDialogs.dp(activity, 6), rp, BrowserDialogs.dp(activity, 6));

            final TextView labelTv = new TextView(activity);
            labelTv.setText(activity.getString(SitePermissionsStore.labelResForKey(key)));
            labelTv.setTextColor(0xF0FFFFFF);
            labelTv.setTextSize(14f);
            labelTv.setTypeface(BrowserDialogs.interTypeface(activity));
            final LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            llp.setMarginEnd(BrowserDialogs.dp(activity, 12));
            row.addView(labelTv, llp);

            final TextView badge = new TextView(activity);
            badge.setTextSize(12f);
            badge.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
            badge.setGravity(Gravity.CENTER);
            badge.setSingleLine(true);
            badge.setEllipsize(TextUtils.TruncateAt.END);
            badge.setMinWidth(BrowserDialogs.dp(activity, 68));
            final int bph = BrowserDialogs.dp(activity, 12);
            final int bpv = BrowserDialogs.dp(activity, 6);
            badge.setPadding(bph, bpv, bph, bpv);
            row.addView(badge, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            final Runnable updateBadge = () -> {
                final SitePermissionsStore.Decision cur =
                        SitePermissionsStore.getDecision(activity, permScope, key, isPrivate);
                if (cur == SitePermissionsStore.Decision.ALLOW) {
                    badge.setText(activity.getString(R.string.site_settings_state_allow));
                    badge.setTextColor(0xFF4ADE80);
                    badge.setBackgroundResource(R.drawable.bg_perm_badge_allow);
                } else if (cur == SitePermissionsStore.Decision.BLOCK) {
                    badge.setText(activity.getString(R.string.site_settings_state_block));
                    badge.setTextColor(0xFFFF6B6B);
                    badge.setBackgroundResource(R.drawable.bg_perm_badge_block);
                } else {
                    badge.setText(activity.getString(
                            isAutoplay ? R.string.site_settings_state_default
                                    : R.string.site_settings_state_ask));
                    badge.setTextColor(0xCCFFFFFF);
                    badge.setBackgroundResource(R.drawable.bg_perm_badge_default);
                }
            };
            permRefreshers.add(updateBadge);
            updateBadge.run();

            row.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                final SitePermissionsStore.Decision cur =
                        SitePermissionsStore.getDecision(activity, permScope, key, isPrivate);
                final SitePermissionsStore.Decision next;
                if (cur == SitePermissionsStore.Decision.ASK) {
                    next = SitePermissionsStore.Decision.ALLOW;
                } else if (cur == SitePermissionsStore.Decision.ALLOW) {
                    next = SitePermissionsStore.Decision.BLOCK;
                } else {
                    next = SitePermissionsStore.Decision.ASK;
                }
                SitePermissionsStore.setDecision(activity, permScope, key, next, isPrivate);
                updateBadge.run();
                if (onChanged != null) onChanged.run();
            });

            content.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            if (i + 1 < keys.length) {
                final View div = new View(activity);
                div.setBackgroundColor(0x14FFFFFF);
                content.addView(div, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, BrowserDialogs.dp(activity, 1))));
            }
        }

        final TextView resetBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.site_settings_reset_host), BrowserDialogs.BTN_DANGER);
        final TextView doneBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_done), BrowserDialogs.BTN_PRIMARY);
        content.addView(BrowserDialogs.glassButtonRow(activity, resetBtn, doneBtn));

        final Dialog d = BrowserDialogs.createGlassDialog(activity, content, true, 0.90f);
        resetBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            SitePermissionsStore.clearHost(activity, permScope, isPrivate);
            if (httpsKey.equals(host) && !permScope.equals(host)) {
                SitePermissionsStore.setDesktopPref(activity, host,
                        SitePermissionsStore.DesktopPref.DEFAULT, isPrivate);
            }
            if (!httpsKey.equals(permScope)) {
                HttpsOnlyController.disallowHostForSession(httpsKey, isPrivate);
            }
            updateDeskChips.run();
            for (Runnable r : permRefreshers) r.run();
            if (onDesktopChanged != null) onDesktopChanged.accept(SitePermissionsStore.DesktopPref.DEFAULT);
            if (onChanged != null) onChanged.run();
            Toast.makeText(activity,
                    activity.getString(R.string.site_settings_reset_done, displayHost),
                    Toast.LENGTH_SHORT).show();
            d.dismiss();
        });
        doneBtn.setOnClickListener(v -> d.dismiss());

        safeShow(d);
    }
}
