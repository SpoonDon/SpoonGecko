package com.spoongecko.browser;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Handler;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.mozilla.geckoview.WebExtension;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Handles extension filter-list subscription links ({@code abp:}, {@code ubo:},
 * {@code adguard:}) extracted from {@link ExtensionManager}.
 */
final class ExtensionSubscriptions {

    private static final String TAG = "SpoonGecko";
    private static final List<String> KNOWN_ADBLOCK_IDS = Arrays.asList(
            "uBlock0@raymondhill.net",
            "adguardadblocker@adguard.com",
            "adguardadblockerbeta@adguard.com",
            "{d10d0bf8-f5b5-c8b4-a8b2-2b9879e08c5d}",
            "jid1-NIfFY2CA8fy1tg@jetpack",
            "uBOLite@raymondhill.net",
            "adnauseam@rednoise.org",
            "firefox@ghostery.com");

    static final class SubscriptionRequest {
        final String rawUri;
        final String scheme;
        final String action;
        final String location;
        final String title;

        SubscriptionRequest(String rawUri, String scheme, String action,
                            String location, String title) {
            this.rawUri = rawUri;
            this.scheme = scheme;
            this.action = action;
            this.location = location;
            this.title = title;
        }
    }

    private final ExtensionManager manager;
    private final Handler main;

    ExtensionSubscriptions(ExtensionManager manager, Handler main) {
        this.manager = manager;
        this.main = main;
    }

    boolean handleSubscriptionUri(final Activity activity, final String rawUri,
                                  final boolean isPrivate, final Runnable onDone) {
        final SubscriptionRequest sub = parseSubscriptionUri(rawUri);
        if (sub == null) return false;
        if (!ExtensionManager.isUiAvailable(activity)) {
            if (onDone != null) onDone.run();
            return true;
        }

        final List<ExternalAppOpener.TargetApp> nativeApps = queryNativeApps(activity, sub.rawUri);
        final List<WebExtension> extensions = findAdblockExtensions(sub.scheme);

        if (extensions.isEmpty() && !nativeApps.isEmpty()) {
            return false;
        }

        if (TextUtils.isEmpty(sub.location) || !ExtensionManager.isHttpUrl(sub.location)) {
            if (!nativeApps.isEmpty()) return false;
            Toast.makeText(activity, R.string.ext_sub_invalid_url, Toast.LENGTH_SHORT).show();
            if (onDone != null) onDone.run();
            return true;
        }

        if (extensions.isEmpty()) {
            showNoAdblockExtensionDialog(activity, sub, onDone);
            return true;
        }

        showSubscriptionChooserDialog(activity, sub, isPrivate, extensions, nativeApps, onDone);
        return true;
    }

    static SubscriptionRequest parseSubscriptionUri(String rawUri) {
        if (rawUri == null) return null;
        final String trimmed = rawUri.trim();
        if (trimmed.isEmpty()) return null;
        final int colon = trimmed.indexOf(':');
        if (colon <= 0) return null;
        final String scheme = trimmed.substring(0, colon).toLowerCase(Locale.ROOT);
        if (!"abp".equals(scheme) && !"ubo".equals(scheme) && !"adguard".equals(scheme)) {
            return null;
        }
        String rest = trimmed.substring(colon + 1);
        final int hash = rest.indexOf('#');
        if (hash >= 0) rest = rest.substring(0, hash);

        final int q = rest.indexOf('?');
        String actionPart = q >= 0 ? rest.substring(0, q) : rest;
        while (actionPart.startsWith("/")) actionPart = actionPart.substring(1);
        final int slash = actionPart.indexOf('/');
        if (slash >= 0) actionPart = actionPart.substring(0, slash);
        final String action = actionPart.trim().toLowerCase(Locale.ROOT);

        final String query = q >= 0 && q + 1 < rest.length() ? rest.substring(q + 1) : "";
        String location = null;
        String title = null;
        if (!query.isEmpty()) {
            final String[] pairs = query.split("&");
            for (String pair : pairs) {
                if (pair == null || pair.isEmpty()) continue;
                final int eq = pair.indexOf('=');
                final String k = eq >= 0 ? decodeQueryPart(pair.substring(0, eq), false)
                        : decodeQueryPart(pair, false);
                final String v = eq >= 0 && eq + 1 < pair.length()
                        ? pair.substring(eq + 1) : "";
                if ("location".equalsIgnoreCase(k) && (location == null || location.isEmpty())) {
                    location = decodeQueryPart(v, false).trim();
                } else if ("title".equalsIgnoreCase(k) && (title == null || title.isEmpty())) {
                    title = decodeQueryPart(v, true).trim();
                }
            }
        }
        if (!"subscribe".equals(action) && !"sub".equals(action) && (location == null || location.isEmpty())) {
            return null;
        }
        return new SubscriptionRequest(trimmed, scheme, action, location, title);
    }

    private static String decodeQueryPart(String raw, boolean plusAsSpace) {
        if (raw == null || raw.isEmpty()) return "";
        try {
            if (plusAsSpace) {
                return URLDecoder.decode(raw, StandardCharsets.UTF_8.name());
            }
            return Uri.decode(raw);
        } catch (UnsupportedEncodingException | IllegalArgumentException e) {
            return Uri.decode(raw);
        }
    }

    private List<WebExtension> findAdblockExtensions(String scheme) {
        final List<WebExtension> matches = new ArrayList<>();
        for (WebExtension ext : manager.getInstalledMap().values()) {
            if (ext == null || ext.isBuiltIn || ExtensionManager.DROP_HELPER_ID.equals(ext.id)) continue;
            if (isAdblockExtension(ext)) {
                matches.add(ext);
            }
        }
        matches.sort((a, b) -> {
            final int scoreB = extensionPriorityScore(b, scheme);
            final int scoreA = extensionPriorityScore(a, scheme);
            if (scoreA != scoreB) return Integer.compare(scoreB, scoreA);
            return ExtensionManager.displayName(a).compareToIgnoreCase(ExtensionManager.displayName(b));
        });
        return matches;
    }

    private static boolean isAdblockExtension(WebExtension ext) {
        if (ext == null) return false;
        if (ext.id != null && KNOWN_ADBLOCK_IDS.contains(ext.id)) return true;
        final String name = ExtensionManager.displayName(ext).toLowerCase(Locale.ROOT);
        return name.contains("ublock")
                || name.contains("adguard")
                || name.contains("adblock")
                || name.contains("ad blocker")
                || name.contains("adnauseam");
    }

    private static int extensionPriorityScore(WebExtension ext, String scheme) {
        int score = 0;
        final boolean enabled = ext.metaData == null || ext.metaData.enabled;
        if (enabled) score += 100;
        final String id = ext.id != null ? ext.id : "";
        final String name = ExtensionManager.displayName(ext).toLowerCase(Locale.ROOT);
        if ("ubo".equals(scheme) && ("uBlock0@raymondhill.net".equals(id) || name.contains("ublock"))) {
            score += 50;
        } else if ("adguard".equals(scheme) && (id.startsWith("adguardadblocker") || name.contains("adguard"))) {
            score += 50;
        }
        if ("uBlock0@raymondhill.net".equals(id)) score += 20;
        else if (id.startsWith("adguardadblocker")) score += 18;
        else if ("{d10d0bf8-f5b5-c8b4-a8b2-2b9879e08c5d}".equals(id)) score += 15;
        return score;
    }

    private static List<ExternalAppOpener.TargetApp> queryNativeApps(Context context, String rawUri) {
        try {
            final Uri parsed = Uri.parse(rawUri);
            final Intent intent = new Intent(Intent.ACTION_VIEW, parsed)
                    .addCategory(Intent.CATEGORY_BROWSABLE);
            return ExternalAppOpener.queryAppsForIntent(context, intent);
        } catch (RuntimeException e) {
            return Collections.emptyList();
        }
    }

    private void showSubscriptionChooserDialog(
            final Activity activity,
            final SubscriptionRequest sub,
            final boolean isPrivate,
            final List<WebExtension> extensions,
            final List<ExternalAppOpener.TargetApp> nativeApps,
            final Runnable onDone) {
        final LinearLayout content = BrowserDialogs.glassContent(activity);
        content.addView(BrowserDialogs.glassTitle(
                activity, activity.getString(R.string.ext_sub_dialog_title)));

        if (!TextUtils.isEmpty(sub.title)) {
            final TextView titleTv = new TextView(activity);
            titleTv.setText(activity.getString(R.string.ext_sub_title_label, sub.title));
            titleTv.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
            titleTv.setTextColor(0xE6FFFFFF);
            titleTv.setTextSize(13.5f);
            final LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tlp.topMargin = dp(activity, 6);
            content.addView(titleTv, tlp);
        }

        final TextView urlTv = new TextView(activity);
        urlTv.setText(sub.location);
        urlTv.setTypeface(BrowserDialogs.interTypeface(activity));
        urlTv.setTextColor(0x8CFFFFFF);
        urlTv.setTextSize(12f);
        urlTv.setSingleLine(true);
        urlTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        final LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ulp.topMargin = dp(activity, 4);
        content.addView(urlTv, ulp);

        if (isPrivate) {
            final TextView note = new TextView(activity);
            note.setText(R.string.open_in_app_incognito_note);
            note.setTypeface(BrowserDialogs.interTypeface(activity));
            note.setTextColor(0xFFD8B4FE);
            note.setTextSize(12f);
            note.setBackgroundResource(R.drawable.bg_pill_incognito);
            note.setPadding(dp(activity, 10), dp(activity, 6), dp(activity, 10), dp(activity, 6));
            final LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            nlp.topMargin = dp(activity, 10);
            content.addView(note, nlp);
        }

        final Dialog dialog = BrowserDialogs.createGlassDialog(activity, content, true, 0.88f);
        final boolean[] resolved = {false};

        for (final WebExtension ext : extensions) {
            final LinearLayout row = buildSubscriptionExtensionRow(activity, ext);
            row.setOnClickListener(v -> {
                if (resolved[0]) return;
                resolved[0] = true;
                dialog.dismiss();
                openSubscriptionInExtension(activity, ext, sub);
                if (onDone != null) onDone.run();
            });
            final LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.topMargin = dp(activity, 10);
            content.addView(row, rlp);
        }

        if (!nativeApps.isEmpty()) {
            final TextView hdr = new TextView(activity);
            hdr.setText(R.string.open_in_app_section_supported);
            hdr.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
            hdr.setTextColor(0x99FFFFFF);
            hdr.setTextSize(11.5f);
            final LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            hlp.topMargin = dp(activity, 12);
            content.addView(hdr, hlp);

            for (final ExternalAppOpener.TargetApp app : nativeApps) {
                final LinearLayout appRow = buildNativeAppRow(activity, app);
                appRow.setOnClickListener(v -> {
                    if (resolved[0]) return;
                    resolved[0] = true;
                    dialog.dismiss();
                    if (!ExternalAppOpener.launchInComponent(activity, Uri.parse(sub.rawUri), app.component)) {
                        Toast.makeText(activity, R.string.open_in_app_launch_failed, Toast.LENGTH_SHORT).show();
                    }
                    if (onDone != null) onDone.run();
                });
                final LinearLayout.LayoutParams arp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                arp.topMargin = dp(activity, 8);
                content.addView(appRow, arp);
            }
        }

        final TextView copyBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.ext_sub_copy_url), BrowserDialogs.BTN_NEUTRAL);
        copyBtn.setOnClickListener(v -> {
            copyTextToClipboard(activity, sub.location);
            Toast.makeText(activity, R.string.ext_sub_copied_toast, Toast.LENGTH_SHORT).show();
        });

        final TextView cancelBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
        cancelBtn.setOnClickListener(v -> dialog.dismiss());

        content.addView(BrowserDialogs.glassButtonRow(activity, copyBtn, cancelBtn));

        dialog.setOnDismissListener(d -> {
            if (!resolved[0] && onDone != null) {
                resolved[0] = true;
                onDone.run();
            }
        });
        manager.trackDialog(activity, dialog, null);
        dialog.show();
    }

    private void showNoAdblockExtensionDialog(final Activity activity,
                                              final SubscriptionRequest sub,
                                              final Runnable onDone) {
        final StringBuilder msg = new StringBuilder(
                activity.getString(R.string.ext_sub_none_message));
        if (!TextUtils.isEmpty(sub.title)) {
            msg.append("\n\n").append(activity.getString(R.string.ext_sub_title_label, sub.title));
        }
        msg.append("\n").append(sub.location);

        final Dialog dialog = BrowserDialogs.showGlassMessageDialog(
                activity,
                activity.getString(R.string.ext_sub_none_title),
                msg.toString(),
                activity.getString(R.string.ext_sub_open_extensions),
                BrowserDialogs.BTN_PRIMARY,
                () -> {
                    copyTextToClipboard(activity, sub.location);
                    try {
                        activity.startActivity(new Intent(activity, ExtensionsActivity.class));
                    } catch (RuntimeException e) {
                        Log.w(TAG, "open ExtensionsActivity failed", e);
                    }
                    if (onDone != null) onDone.run();
                },
                activity.getString(R.string.ext_sub_copy_url),
                () -> {
                    copyTextToClipboard(activity, sub.location);
                    Toast.makeText(activity, R.string.ext_sub_copied_toast, Toast.LENGTH_SHORT).show();
                    if (onDone != null) onDone.run();
                },
                onDone);
        manager.trackDialog(activity, dialog, null);
    }

    private LinearLayout buildSubscriptionExtensionRow(Activity activity, WebExtension ext) {
        final LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(activity, 52));
        row.setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10));
        row.setBackgroundResource(R.drawable.bg_chip);
        row.setClickable(true);
        row.setFocusable(true);

        final ImageView icon = new ImageView(activity);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        icon.setImageResource(R.drawable.ic_extension);
        final LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                dp(activity, 32), dp(activity, 32));
        ilp.setMarginEnd(dp(activity, 12));
        row.addView(icon, ilp);
        if (ext.metaData != null && ext.metaData.icon != null) {
            ext.metaData.icon.getBitmap(64).accept(bitmap -> main.post(() -> {
                if (bitmap != null) icon.setImageBitmap(bitmap);
            }));
        }

        final TextView titleView = new TextView(activity);
        titleView.setText(ExtensionManager.displayName(ext));
        titleView.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
        titleView.setTextColor(0xF5FFFFFF);
        titleView.setTextSize(14f);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(titleView, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final boolean enabled = ext.metaData == null || ext.metaData.enabled;
        final TextView badge = new TextView(activity);
        badge.setText(enabled ? R.string.ext_sub_badge_ready : R.string.ext_sub_badge_disabled);
        badge.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
        badge.setTextSize(10f);
        badge.setTextColor(enabled ? 0xFF64B5FF : 0xFFFFB4AB);
        badge.setBackgroundResource(enabled ? R.drawable.bg_pill_active : R.drawable.bg_glass_button_red);
        badge.setPadding(dp(activity, 8), dp(activity, 2), dp(activity, 8), dp(activity, 2));
        final LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.setMarginStart(dp(activity, 8));
        row.addView(badge, blp);

        return row;
    }

    private LinearLayout buildNativeAppRow(Activity activity, ExternalAppOpener.TargetApp app) {
        final LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(activity, 52));
        row.setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10));
        row.setBackgroundResource(R.drawable.bg_chip);
        row.setClickable(true);
        row.setFocusable(true);

        final ImageView icon = new ImageView(activity);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        if (app.icon != null) icon.setImageDrawable(app.icon);
        else icon.setImageResource(R.drawable.ic_open_in_app);
        final LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                dp(activity, 32), dp(activity, 32));
        ilp.setMarginEnd(dp(activity, 12));
        row.addView(icon, ilp);

        final TextView titleView = new TextView(activity);
        titleView.setText(app.label);
        titleView.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
        titleView.setTextColor(0xF5FFFFFF);
        titleView.setTextSize(14f);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(titleView, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView badge = new TextView(activity);
        badge.setText(R.string.open_in_app_badge_supported);
        badge.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
        badge.setTextSize(10f);
        badge.setTextColor(0xFF64B5FF);
        badge.setBackgroundResource(R.drawable.bg_pill_active);
        badge.setPadding(dp(activity, 8), dp(activity, 2), dp(activity, 8), dp(activity, 2));
        final LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.setMarginStart(dp(activity, 8));
        row.addView(badge, blp);

        return row;
    }

    private void openSubscriptionInExtension(
            final Activity activity, final WebExtension ext, final SubscriptionRequest sub) {
        copyTextToClipboard(activity, sub.location);
        final boolean enabled = ext.metaData == null || ext.metaData.enabled;
        if (!enabled) {
            manager.setExtensionEnabled(ext, true, updated -> {
                if (!ExtensionManager.isUiAvailable(activity)) return;
                if (updated == null) {
                    manager.toast(activity.getString(R.string.ext_sub_enable_failed,
                            ExtensionManager.displayName(ext)));
                    return;
                }
                launchExtensionSubscriptionPage(activity, updated, sub);
            });
            return;
        }
        launchExtensionSubscriptionPage(activity, ext, sub);
    }

    private void launchExtensionSubscriptionPage(
            final Activity activity, final WebExtension ext, final SubscriptionRequest sub) {
        final String targetUrl = buildExtensionSubscriptionUrl(ext, sub);
        if (targetUrl == null || !ExtensionManager.isAllowedExtensionTabUrl(targetUrl, false)) {
            manager.toast(activity.getString(R.string.ext_sub_open_failed,
                    ExtensionManager.displayName(ext)));
            return;
        }
        manager.openInBrowserTab(targetUrl);
        if (!isDirectSubscribePage(ext)) {
            manager.toast(activity.getString(R.string.ext_sub_copied_hint,
                    ExtensionManager.displayName(ext)));
        }
    }

    private static boolean isDirectSubscribePage(WebExtension ext) {
        final String id = ext != null && ext.id != null ? ext.id : "";
        return id.startsWith("adguardadblocker");
    }

    private static String buildExtensionSubscriptionUrl(WebExtension ext, SubscriptionRequest sub) {
        if (ext == null || ext.metaData == null) return null;
        final String id = ext.id != null ? ext.id : "";
        String baseUrl = ext.metaData.baseUrl;
        if (baseUrl != null && !baseUrl.isEmpty() && !baseUrl.endsWith("/")) {
            baseUrl = baseUrl + "/";
        }
        final String optionsUrl = ext.metaData.optionsPageUrl;

        if (id.startsWith("adguardadblocker") && baseUrl != null) {
            final StringBuilder sb = new StringBuilder(baseUrl)
                    .append("pages/subscribe.html?location=")
                    .append(Uri.encode(sub.location));
            if (!TextUtils.isEmpty(sub.title)) {
                sb.append("&title=").append(Uri.encode(sub.title));
            }
            return sb.toString();
        }
        if (("uBlock0@raymondhill.net".equals(id) || "adnauseam@rednoise.org".equals(id))
                && baseUrl != null) {
            return baseUrl + "dashboard.html#3p-filters.html";
        }
        if (!TextUtils.isEmpty(optionsUrl)) return optionsUrl;
        return baseUrl;
    }

    private static void copyTextToClipboard(Context context, String text) {
        if (context == null || text == null) return;
        final ClipboardManager cm = (ClipboardManager)
                context.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("Filter list URL", text));
        }
    }

    private static int dp(Context c, int v) {
        return BrowserDialogs.dp(c, v);
    }
}
