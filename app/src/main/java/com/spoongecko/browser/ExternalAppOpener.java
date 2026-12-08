package com.spoongecko.browser;

import android.app.Activity;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Queries installed apps and browsers that can open a URL and presents a dark-glass
 * "Open in another app" chooser prioritizing domain-matching apps ahead of browsers.
 */
final class ExternalAppOpener {

    private static final String TAG = "SpoonGecko";
    private static final String PROBE_HOST = "spoongecko-probe.invalid";

    static final class TargetApp {
        final ComponentName component;
        final String packageName;
        final String label;
        final Drawable icon;
        final boolean specialized;

        TargetApp(ComponentName component, String packageName, String label,
                  Drawable icon, boolean specialized) {
            this.component = component;
            this.packageName = packageName;
            this.label = label;
            this.icon = icon;
            this.specialized = specialized;
        }
    }

    private ExternalAppOpener() { }

    static boolean isBlockedExternalScheme(String scheme) {
        if (scheme == null || scheme.isEmpty()) return true;
        final String s = scheme.toLowerCase(Locale.ROOT);
        return "file".equals(s)
                || "content".equals(s)
                || "javascript".equals(s)
                || "data".equals(s)
                || "blob".equals(s)
                || "about".equals(s)
                || "android-app".equals(s)
                || "moz-extension".equals(s)
                || "extension".equals(s)
                || "resource".equals(s)
                || "intent".equals(s)
                || "vbscript".equals(s);
    }

    static boolean isSupportedUrl(String rawUrl) {
        return parseSafeExternalUri(rawUrl) != null;
    }

    static Uri parseSafeExternalUri(String rawUrl) {
        if (rawUrl == null) return null;
        final String trimmed = rawUrl.trim();
        if (trimmed.isEmpty()) return null;
        final Uri parsed;
        try {
            parsed = Uri.parse(trimmed);
        } catch (RuntimeException e) {
            return null;
        }
        final String scheme = parsed.getScheme();
        if (isBlockedExternalScheme(scheme)) return null;
        if (isHttpOrHttps(scheme)) {
            final String host = parsed.getHost();
            if (host == null || host.trim().isEmpty()) return null;
            return parsed;
        }
        final String ssp = parsed.getSchemeSpecificPart();
        return (ssp != null && !ssp.trim().isEmpty()) ? parsed : null;
    }

    private static boolean isHttpOrHttps(String scheme) {
        return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
    }

    static List<TargetApp> querySupportedApps(Context context, Uri uri) {
        final List<TargetApp> result = new ArrayList<>();
        if (context == null || uri == null) return result;
        final PackageManager pm = context.getPackageManager();
        if (pm == null) return result;

        final String selfPkg = context.getPackageName();
        final boolean webUrl = isHttpOrHttps(uri.getScheme());
        final Set<String> genericBrowserPackages = webUrl
                ? queryGenericBrowserPackages(pm, selfPkg)
                : new HashSet<>();

        final Intent targetIntent = new Intent(Intent.ACTION_VIEW, uri)
                .addCategory(Intent.CATEGORY_BROWSABLE);
        final List<ResolveInfo> resolved = queryActivitiesCompat(pm, targetIntent);
        final Map<String, TargetApp> dedup = new LinkedHashMap<>();

        for (ResolveInfo ri : resolved) {
            if (ri == null || ri.activityInfo == null) continue;
            final ActivityInfo ai = ri.activityInfo;
            if (!ai.exported || ai.packageName == null || ai.name == null) continue;
            if (selfPkg != null && selfPkg.equalsIgnoreCase(ai.packageName)) continue;
            if ("android".equals(ai.packageName) && ai.name.contains("ResolverActivity")) continue;

            final String key = ai.packageName + "/" + ai.name;
            if (dedup.containsKey(key)) continue;

            CharSequence rawLabel = null;
            try {
                rawLabel = ri.loadLabel(pm);
            } catch (RuntimeException ignored) { }
            final String label = (rawLabel != null && !rawLabel.toString().trim().isEmpty())
                    ? rawLabel.toString().trim()
                    : ai.packageName;

            Drawable icon = null;
            try {
                icon = ri.loadIcon(pm);
            } catch (RuntimeException ignored) { }

            final boolean isGenericBrowser = webUrl
                    && genericBrowserPackages.contains(ai.packageName);
            final boolean specialized = webUrl && !isGenericBrowser;

            dedup.put(key, new TargetApp(
                    new ComponentName(ai.packageName, ai.name),
                    ai.packageName,
                    label,
                    icon,
                    specialized));
        }

        result.addAll(dedup.values());
        result.sort(Comparator
                .comparing((TargetApp a) -> !a.specialized)
                .thenComparing(a -> a.label.toLowerCase(Locale.ROOT))
                .thenComparing(a -> a.packageName));
        return result;
    }

    private static Set<String> queryGenericBrowserPackages(PackageManager pm, String selfPkg) {
        final Set<String> pkgs = new HashSet<>();
        final String[] schemes = {"https", "http"};
        for (String scheme : schemes) {
            final Intent probe = new Intent(Intent.ACTION_VIEW,
                    Uri.parse(scheme + "://" + PROBE_HOST))
                    .addCategory(Intent.CATEGORY_BROWSABLE);
            for (ResolveInfo ri : queryActivitiesCompat(pm, probe)) {
                if (ri == null || ri.activityInfo == null) continue;
                final String pkg = ri.activityInfo.packageName;
                if (pkg != null && !pkg.equalsIgnoreCase(selfPkg)) {
                    pkgs.add(pkg);
                }
            }
        }
        return pkgs;
    }

    @SuppressWarnings("deprecation")
    private static List<ResolveInfo> queryActivitiesCompat(PackageManager pm, Intent intent) {
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                return pm.queryIntentActivities(
                        intent,
                        PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL));
            }
            return pm.queryIntentActivities(intent, PackageManager.MATCH_ALL);
        } catch (RuntimeException e) {
            Log.w(TAG, "queryIntentActivities failed", e);
            return new ArrayList<>();
        }
    }

    static Dialog showOpenWithDialog(Activity activity, String rawUrl, boolean isIncognito) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return null;
        final Uri uri = parseSafeExternalUri(rawUrl);
        if (uri == null) {
            Toast.makeText(activity, R.string.open_in_app_none, Toast.LENGTH_SHORT).show();
            return null;
        }

        final List<TargetApp> apps = querySupportedApps(activity, uri);
        if (apps.isEmpty()) {
            if (!isHttpOrHttps(uri.getScheme())) {
                if (!openWithSystemChooser(activity, uri)) {
                    Toast.makeText(activity, R.string.open_in_app_none, Toast.LENGTH_SHORT).show();
                }
            } else {
                Toast.makeText(activity, R.string.open_in_app_none, Toast.LENGTH_SHORT).show();
            }
            return null;
        }

        final Map<String, Integer> labelCounts = new HashMap<>();
        for (TargetApp app : apps) {
            final String norm = app.label.toLowerCase(Locale.ROOT);
            final Integer c = labelCounts.get(norm);
            labelCounts.put(norm, c == null ? 1 : c + 1);
        }

        final LinearLayout content = BrowserDialogs.glassContent(activity);
        content.addView(BrowserDialogs.glassTitle(
                activity, activity.getString(R.string.open_in_app_title)));

        final TextView subtitle = new TextView(activity);
        subtitle.setText(formatPreviewUrl(rawUrl, uri));
        subtitle.setTypeface(BrowserDialogs.interTypeface(activity));
        subtitle.setTextColor(0x8CFFFFFF);
        subtitle.setTextSize(12.5f);
        subtitle.setSingleLine(true);
        subtitle.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        final LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = BrowserDialogs.dp(activity, 4);
        content.addView(subtitle, slp);

        if (isIncognito) {
            final TextView note = new TextView(activity);
            note.setText(R.string.open_in_app_incognito_note);
            note.setTypeface(BrowserDialogs.interTypeface(activity));
            note.setTextColor(0xFFD8B4FE);
            note.setTextSize(12f);
            note.setBackgroundResource(R.drawable.bg_pill_incognito);
            note.setPadding(
                    BrowserDialogs.dp(activity, 10),
                    BrowserDialogs.dp(activity, 6),
                    BrowserDialogs.dp(activity, 10),
                    BrowserDialogs.dp(activity, 6));
            final LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            nlp.topMargin = BrowserDialogs.dp(activity, 10);
            content.addView(note, nlp);
        }

        final Dialog dialog = BrowserDialogs.createGlassDialog(activity, content, true, 0.88f);

        final boolean showSections = isHttpOrHttps(uri.getScheme());
        boolean renderedSpecializedHeader = false;
        boolean renderedBrowsersHeader = false;

        for (TargetApp app : apps) {
            if (showSections && app.specialized && !renderedSpecializedHeader) {
                renderedSpecializedHeader = true;
                addSectionHeader(activity, content,
                        activity.getString(R.string.open_in_app_section_supported));
            } else if (showSections && !app.specialized && !renderedBrowsersHeader) {
                renderedBrowsersHeader = true;
                addSectionHeader(activity, content,
                        activity.getString(R.string.open_in_app_section_browsers));
            }
            final Integer count = labelCounts.get(app.label.toLowerCase(Locale.ROOT));
            final boolean showPkg = count != null && count > 1;
            final LinearLayout row = buildAppRow(activity, app, showPkg);
            row.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                dialog.dismiss();
                if (!launchInComponent(activity, uri, app.component)) {
                    Toast.makeText(activity, R.string.open_in_app_launch_failed, Toast.LENGTH_SHORT).show();
                }
            });
            final LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.topMargin = BrowserDialogs.dp(activity, 8);
            content.addView(row, rlp);
        }

        final TextView cancelBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
        cancelBtn.setOnClickListener(v -> dialog.dismiss());

        final TextView sysBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.open_in_app_system_chooser),
                BrowserDialogs.BTN_NEUTRAL);
        sysBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            dialog.dismiss();
            if (!openWithSystemChooser(activity, uri)) {
                Toast.makeText(activity, R.string.open_in_app_none, Toast.LENGTH_SHORT).show();
            }
        });

        content.addView(BrowserDialogs.glassButtonRow(activity, cancelBtn, sysBtn));
        dialog.show();
        return dialog;
    }

    private static void addSectionHeader(Activity activity, LinearLayout parent, String title) {
        final TextView hdr = new TextView(activity);
        hdr.setText(title);
        hdr.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
        hdr.setTextColor(0x99FFFFFF);
        hdr.setTextSize(11.5f);
        hdr.setAllCaps(false);
        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = BrowserDialogs.dp(activity, 12);
        parent.addView(hdr, lp);
    }

    private static LinearLayout buildAppRow(Activity activity, TargetApp app, boolean showPackage) {
        final LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(BrowserDialogs.dp(activity, 52));
        row.setPadding(
                BrowserDialogs.dp(activity, 12),
                BrowserDialogs.dp(activity, 10),
                BrowserDialogs.dp(activity, 12),
                BrowserDialogs.dp(activity, 10));
        row.setBackgroundResource(R.drawable.bg_chip);
        row.setClickable(true);
        row.setFocusable(true);

        final ImageView iconView = new ImageView(activity);
        final int iconSize = BrowserDialogs.dp(activity, 32);
        iconView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        if (app.icon != null) {
            iconView.setImageDrawable(app.icon);
        } else {
            iconView.setImageResource(R.drawable.ic_open_in_app);
        }
        final LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(iconSize, iconSize);
        ilp.setMarginEnd(BrowserDialogs.dp(activity, 12));
        row.addView(iconView, ilp);

        final LinearLayout textCol = new LinearLayout(activity);
        textCol.setOrientation(LinearLayout.VERTICAL);

        final TextView titleView = new TextView(activity);
        titleView.setText(app.label);
        titleView.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
        titleView.setTextColor(0xF5FFFFFF);
        titleView.setTextSize(14f);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        textCol.addView(titleView);

        if (showPackage) {
            final TextView pkgView = new TextView(activity);
            pkgView.setText(app.packageName);
            pkgView.setTypeface(BrowserDialogs.interTypeface(activity));
            pkgView.setTextColor(0x7AFFFFFF);
            pkgView.setTextSize(11f);
            pkgView.setSingleLine(true);
            pkgView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            textCol.addView(pkgView);
        }

        row.addView(textCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (app.specialized) {
            final TextView badge = new TextView(activity);
            badge.setText(R.string.open_in_app_badge_supported);
            badge.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
            badge.setTextSize(10f);
            badge.setTextColor(0xFF64B5FF);
            badge.setBackgroundResource(R.drawable.bg_pill_active);
            badge.setPadding(
                    BrowserDialogs.dp(activity, 8),
                    BrowserDialogs.dp(activity, 2),
                    BrowserDialogs.dp(activity, 8),
                    BrowserDialogs.dp(activity, 2));
            final LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.setMarginStart(BrowserDialogs.dp(activity, 8));
            row.addView(badge, blp);
        }

        return row;
    }

    private static String formatPreviewUrl(String rawUrl, Uri uri) {
        final String host = uri.getHost();
        if (host != null && !host.isEmpty()) {
            final String cleanHost = host.startsWith("www.") ? host.substring(4) : host;
            final String path = uri.getPath();
            return (path != null && path.length() > 1) ? (cleanHost + path) : cleanHost;
        }
        return rawUrl != null ? rawUrl.trim() : uri.toString();
    }

    static boolean launchInComponent(Context context, Uri uri, ComponentName component) {
        if (context == null || uri == null || component == null) return false;
        try {
            final Intent intent = new Intent(Intent.ACTION_VIEW, uri);
            intent.addCategory(Intent.CATEGORY_BROWSABLE);
            intent.setComponent(component);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            intent.replaceExtras((Bundle) null);
            context.startActivity(intent);
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            Log.w(TAG, "launchInComponent failed for " + component.getPackageName(), e);
            return false;
        }
    }

    static boolean openWithSystemChooser(Activity activity, Uri uri) {
        if (activity == null || uri == null) return false;
        try {
            final Intent view = new Intent(Intent.ACTION_VIEW, uri);
            view.addCategory(Intent.CATEGORY_BROWSABLE);
            view.replaceExtras((Bundle) null);
            final Intent chooser = Intent.createChooser(
                    view, activity.getString(R.string.open_in_app_title));
            if (chooser == null) return false;
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(chooser);
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            Log.w(TAG, "openWithSystemChooser failed", e);
            return false;
        }
    }
}
