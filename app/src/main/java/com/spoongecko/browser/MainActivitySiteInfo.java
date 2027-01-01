package com.spoongecko.browser;

import android.app.Dialog;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.StorageController;

import java.util.Locale;

/**
 * Glass "Site Info" dialog for {@link MainActivity}: connection security badge,
 * tracking protection status, HTTPS-only upgrade button, per-site permissions,
 * and host data clearing.
 */
final class MainActivitySiteInfo {

    interface Host {
        boolean isUsable();
        boolean isPrivacyLocked();
        Tab getActiveTab();
        GeckoRuntime getRuntime();
        SiteSettingsDialogs getSiteSettingsDialogs();
        String reloadableFailedUrl(Tab tab);
        void navigateToUrl(String url);
        void setDesktopMode(Tab tab, boolean desktop);
        void persistAllTabs();
        void onShowSettings();
        void onDialogReplaced(Dialog dialog);
        void onDialogDismissed(Dialog dialog);
    }

    private MainActivitySiteInfo() {}

    static Dialog show(final MainActivity activity, final Dialog existing, final Host host) {
        if (!host.isUsable() || host.isPrivacyLocked()) return existing;
        final Tab t = host.getActiveTab();
        if (t == null || TextUtils.isEmpty(t.url)) return existing;
        if (existing != null) {
            try {
                if (existing.isShowing()) existing.dismiss();
            } catch (RuntimeException ignored) {}
        }

        final String url = t.url;
        final String lower = url.toLowerCase(Locale.ROOT);
        final String rawHost = LocalAddress.hostOf(url);
        final String displayHost = (rawHost == null || rawHost.isEmpty()) ? url : rawHost;
        final boolean isHttp = lower.startsWith("http://");
        final boolean isHttps = lower.startsWith("https://");
        final boolean isExtension = lower.startsWith("moz-extension://") || lower.startsWith("extension://");
        final boolean isLocal = LocalAddress.isOverrideEligible(rawHost);

        final LinearLayout content = BrowserDialogs.glassContent(activity);
        final TextView titleView = BrowserDialogs.glassTitle(activity, displayHost);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        content.addView(titleView);

        final TextView urlView = new TextView(activity);
        urlView.setText(url);
        urlView.setTextColor(0x99FFFFFF);
        urlView.setTextSize(12f);
        urlView.setMaxLines(2);
        urlView.setEllipsize(TextUtils.TruncateAt.END);
        final LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ulp.topMargin = BrowserDialogs.dp(activity, 4);
        content.addView(urlView, ulp);

        final int statusTextRes;
        final int statusColor;
        final int statusIconRes;
        if (isHttps) {
            statusTextRes = R.string.site_info_secure;
            statusColor = 0xFF64B5FF;
            statusIconRes = R.drawable.ic_lock;
        } else if (isHttp && isLocal) {
            statusTextRes = R.string.site_info_local;
            statusColor = 0xD9FFFFFF;
            statusIconRes = R.drawable.ic_info;
        } else if (isHttp) {
            statusTextRes = R.string.site_info_insecure;
            statusColor = 0xFFF59E0B;
            statusIconRes = R.drawable.ic_info;
        } else if (isExtension) {
            statusTextRes = R.string.site_info_extension;
            statusColor = 0xD9FFFFFF;
            statusIconRes = R.drawable.ic_info;
        } else {
            statusTextRes = R.string.site_info_internal;
            statusColor = 0xD9FFFFFF;
            statusIconRes = R.drawable.ic_info;
        }

        final LinearLayout statusRow = new LinearLayout(activity);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusRow.setBackgroundResource(
                (isHttp && !isLocal) ? R.drawable.bg_status_banner_warn : R.drawable.bg_status_banner);
        final int pad = BrowserDialogs.dp(activity, 12);
        statusRow.setPadding(pad, BrowserDialogs.dp(activity, 10), pad, BrowserDialogs.dp(activity, 10));
        final LinearLayout.LayoutParams srlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        srlp.topMargin = BrowserDialogs.dp(activity, 12);
        content.addView(statusRow, srlp);

        final ImageView statusIcon = new ImageView(activity);
        statusIcon.setImageResource(statusIconRes);
        statusIcon.setColorFilter(statusColor, PorterDuff.Mode.SRC_IN);
        final LinearLayout.LayoutParams silp = new LinearLayout.LayoutParams(
                BrowserDialogs.dp(activity, 18), BrowserDialogs.dp(activity, 18));
        silp.setMarginEnd(BrowserDialogs.dp(activity, 10));
        statusRow.addView(statusIcon, silp);

        final TextView statusLabel = new TextView(activity);
        statusLabel.setText(activity.getString(statusTextRes));
        statusLabel.setTextColor(statusColor);
        statusLabel.setTextSize(13.5f);
        statusLabel.setTypeface(null, Typeface.BOLD);
        statusRow.addView(statusLabel, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView etpLabel = BrowserDialogs.glassMessage(
                activity,
                activity.getString(R.string.site_info_etp_label,
                        BrowserSettings.getTrackingLevel(activity).displayName));
        final LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        elp.topMargin = BrowserDialogs.dp(activity, 10);
        content.addView(etpLabel, elp);

        final Dialog[] dialogRef = new Dialog[1];

        if ((isHttp || isHttps) && !isLocal) {
            final boolean httpsOnlyOn = BrowserSettings.isHttpsOnlyMode(activity);
            final boolean bypassed = httpsOnlyOn
                    && HttpsOnlyController.isHostAllowedForSession(url, t.isPrivate);
            final int httpsTextRes = bypassed ? R.string.site_info_https_only_bypassed
                    : (httpsOnlyOn ? R.string.site_info_https_only_on : R.string.site_info_https_only_off);
            final TextView httpsLabel = BrowserDialogs.glassMessage(
                    activity, activity.getString(httpsTextRes));
            final LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            hlp.topMargin = BrowserDialogs.dp(activity, 4);
            content.addView(httpsLabel, hlp);

            if (isHttp) {
                final TextView upgradeBtn = BrowserDialogs.glassButton(
                        activity,
                        activity.getString(bypassed ? R.string.site_info_reenable_https : R.string.site_info_try_https),
                        BrowserDialogs.BTN_PRIMARY);
                final LinearLayout.LayoutParams ublp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, BrowserDialogs.dp(activity, 48));
                ublp.topMargin = BrowserDialogs.dp(activity, 12);
                upgradeBtn.setOnClickListener(v -> {
                    dismissQuietly(dialogRef[0]);
                    HttpsOnlyController.disallowHostForSession(url, t.isPrivate);
                    final String httpsTarget = HttpsOnlyController.toHttps(url);
                    if (httpsTarget != null) {
                        host.navigateToUrl(httpsTarget);
                    }
                });
                content.addView(upgradeBtn, ublp);
            }
        }

        if ((isHttp || isHttps) && rawHost != null && !rawHost.isEmpty()) {
            final TextView manageSiteBtn = BrowserDialogs.glassButton(
                    activity, activity.getString(R.string.site_info_manage_permissions), BrowserDialogs.BTN_NEUTRAL);
            final LinearLayout.LayoutParams mslp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, BrowserDialogs.dp(activity, 48));
            mslp.topMargin = BrowserDialogs.dp(activity, 10);
            manageSiteBtn.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                dismissQuietly(dialogRef[0]);
                final SiteSettingsDialogs siteSettingsDialogs = host.getSiteSettingsDialogs();
                if (siteSettingsDialogs != null) {
                    siteSettingsDialogs.showSiteSettings(rawHost, t.isPrivate, newPref -> {
                        if (newPref == SitePermissionsStore.DesktopPref.DEFAULT) return;
                        final boolean desired = newPref == SitePermissionsStore.DesktopPref.DESKTOP;
                        if (t.desktopMode == desired) return;
                        host.setDesktopMode(t, desired);
                        host.persistAllTabs();
                        final String failed = host.reloadableFailedUrl(t);
                        final String reloadUrl = failed != null
                                ? failed
                                : (!TextUtils.isEmpty(t.pendingLoadUrl) ? t.pendingLoadUrl : t.url);
                        if (reloadUrl == null || reloadUrl.isEmpty()) return;
                        final String cleaned = desired ? null : DesktopMode.mobileReloadTarget(reloadUrl);
                        final String finalTarget = cleaned != null ? cleaned : reloadUrl;
                        t.pendingLoadUrl = finalTarget;
                        t.failedUrl = null;
                        t.hasLoadError = false;
                        DesktopMode.reloadWithNewAgent(t.session, finalTarget);
                    }, null);
                }
            });
            content.addView(manageSiteBtn, mslp);

            final TextView clearSiteBtn = BrowserDialogs.glassButton(
                    activity, activity.getString(R.string.site_info_clear_data), BrowserDialogs.BTN_DANGER);
            final LinearLayout.LayoutParams cslp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, BrowserDialogs.dp(activity, 48));
            cslp.topMargin = BrowserDialogs.dp(activity, 10);
            clearSiteBtn.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                final String targetHost = SitePermissionsStore.normalizeHost(rawHost);
                dismissQuietly(dialogRef[0]);
                if (targetHost.isEmpty()) return;
                final GeckoRuntime runtime = host.getRuntime();
                if (runtime != null) {
                    final long flags = StorageController.ClearFlags.COOKIES
                            | StorageController.ClearFlags.DOM_STORAGES
                            | StorageController.ClearFlags.SITE_DATA
                            | StorageController.ClearFlags.AUTH_SESSIONS;
                    runtime.getStorageController().clearDataFromHost(targetHost, flags).accept(
                            ok -> {
                                if (!host.isUsable()) return;
                                Toast.makeText(activity,
                                        activity.getString(R.string.site_info_data_cleared, targetHost),
                                        Toast.LENGTH_SHORT).show();
                            },
                            err -> {
                                if (!host.isUsable()) return;
                                Toast.makeText(activity,
                                        "Could not clear site data for " + targetHost,
                                        Toast.LENGTH_SHORT).show();
                            });
                } else {
                    Toast.makeText(activity,
                            "Could not clear site data for " + targetHost,
                            Toast.LENGTH_SHORT).show();
                }
            });
            content.addView(clearSiteBtn, cslp);
        }

        final TextView settingsBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.site_info_privacy_settings), BrowserDialogs.BTN_NEUTRAL);
        final TextView closeBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_close), BrowserDialogs.BTN_PRIMARY);
        content.addView(BrowserDialogs.glassButtonRow(activity, settingsBtn, closeBtn));

        final Dialog d = BrowserDialogs.createGlassDialog(activity, content, true, 0.88f);
        dialogRef[0] = d;
        settingsBtn.setOnClickListener(v -> {
            d.dismiss();
            host.onShowSettings();
        });
        closeBtn.setOnClickListener(v -> d.dismiss());
        d.setOnDismissListener(x -> host.onDialogDismissed(d));
        host.onDialogReplaced(d);
        d.show();
        return d;
    }

    private static void dismissQuietly(Dialog d) {
        if (d == null) return;
        try {
            if (d.isShowing()) d.dismiss();
        } catch (RuntimeException ignored) {}
    }
}
