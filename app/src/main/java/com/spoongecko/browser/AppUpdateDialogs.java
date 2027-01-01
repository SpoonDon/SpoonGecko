package com.spoongecko.browser;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Glass dialog UI, progress dialog lifecycle, and OEM install-permission hints
 * for {@link AppUpdateManager}.
 */
final class AppUpdateDialogs {

    static final class ProgressSnapshot {
        final boolean downloading;
        final boolean verifying;
        final String targetTag;
        final String installedVersion;
        final String statusText;
        final long bytesDownloaded;
        final long totalBytes;
        final long speedBytesPerSec;

        ProgressSnapshot(boolean downloading, boolean verifying, String targetTag,
                         String installedVersion, String statusText,
                         long bytesDownloaded, long totalBytes, long speedBytesPerSec) {
            this.downloading = downloading;
            this.verifying = verifying;
            this.targetTag = targetTag;
            this.installedVersion = installedVersion;
            this.statusText = statusText;
            this.bytesDownloaded = bytesDownloaded;
            this.totalBytes = totalBytes;
            this.speedBytesPerSec = speedBytesPerSec;
        }
    }

    interface UpdateDialogCallbacks {
        void onStartDownload(Activity activity, AppUpdateClient.ReleaseInfo release,
                             String installedVersion, Runnable onStateChanged);
        void onOpenReleasePage(Activity activity, String url);
    }

    interface ProgressCallbacks {
        void onHidden();
        void onCancelled(Activity activity);
    }

    interface UnknownAppsCallbacks {
        void onOpenSettings(Activity activity, File stagedApk);
        void onTryInstaller(Activity activity, File stagedApk);
        void onCancelled();
    }

    private static final class ProgressDialogHolder {
        final Activity activity;
        final AlertDialog dialog;
        final TextView titleView;
        final TextView versionView;
        final TextView statusView;
        final ProgressBar progressBar;
        final TextView statsView;
        final TextView hideBtn;
        final TextView cancelBtn;

        ProgressDialogHolder(Activity activity, AlertDialog dialog, TextView titleView,
                             TextView versionView, TextView statusView, ProgressBar progressBar,
                             TextView statsView, TextView hideBtn, TextView cancelBtn) {
            this.activity = activity;
            this.dialog = dialog;
            this.titleView = titleView;
            this.versionView = versionView;
            this.statusView = statusView;
            this.progressBar = progressBar;
            this.statsView = statsView;
            this.hideBtn = hideBtn;
            this.cancelBtn = cancelBtn;
        }
    }

    private static final Map<Activity, List<Dialog>> ACTIVE_DIALOGS = new WeakHashMap<>();
    private static ProgressDialogHolder progressHolder;

    private AppUpdateDialogs() {}

    static boolean isActivityUsable(Activity activity) {
        return activity != null && !activity.isFinishing() && !activity.isDestroyed();
    }

    static AlertDialog getProgressDialog() {
        return progressHolder != null ? progressHolder.dialog : null;
    }

    static AlertDialog showUpdateDialog(final Activity activity,
                                        final AppUpdateClient.ReleaseInfo release,
                                        final String installedVersion,
                                        final boolean alreadyStaged,
                                        final Runnable onStateChanged,
                                        final UpdateDialogCallbacks callbacks) {
        if (!isActivityUsable(activity) || release == null) {
            return null;
        }

        final LinearLayout content = dialogContent(activity, 20);
        content.addView(text(activity, activity.getString(R.string.app_update_dialog_title),
                0xFFFFFFFF, 17, true));

        final String installedTag = AppVersion.displayTag(installedVersion);
        final TextView versionLine = text(
                activity,
                "SpoonGecko " + installedTag + "  \u2192  " + release.tagName,
                0xFF64B5FF, 13, true);
        versionLine.setPadding(0, dp(activity, 4), 0, 0);
        content.addView(versionLine);

        final StringBuilder meta = new StringBuilder();
        if (release.apkFileName != null) {
            meta.append(release.apkFileName);
        }
        if (release.apkSizeBytes > 0L) {
            if (meta.length() > 0) meta.append(" \u00b7 ");
            meta.append(Formatter.formatShortFileSize(activity, release.apkSizeBytes));
        }
        final String date = AppUpdateApkUtils.shortIsoDate(release.publishedAt);
        if (!date.isEmpty()) {
            if (meta.length() > 0) meta.append(" \u00b7 ");
            meta.append(date);
        }
        if (meta.length() > 0) {
            final TextView metaView = text(activity, meta.toString(), 0x99FFFFFF, 12, false);
            metaView.setPadding(0, dp(activity, 4), 0, 0);
            content.addView(metaView);
        }

        final String notes = AppUpdateApkUtils.cleanReleaseNotes(release.body);
        if (!notes.isEmpty()) {
            final TextView notesHeader = text(activity, "Release notes", 0xCCFFFFFF, 12, true);
            notesHeader.setPadding(0, dp(activity, 12), 0, dp(activity, 4));
            content.addView(notesHeader);

            final TextView notesView = text(activity, notes, 0xCCFFFFFF, 12, false);
            notesView.setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10));
            notesView.setBackgroundResource(R.drawable.bg_glass_input);
            notesView.setMaxLines(10);
            notesView.setEllipsize(TextUtils.TruncateAt.END);
            content.addView(notesView, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        final AlertDialog[] dialogRef = new AlertDialog[1];

        if (release.apkDownloadUrl != null) {
            final String actionLabel = activity.getString(alreadyStaged
                    ? R.string.app_update_install_ready
                    : R.string.app_update_download_install);
            final TextView downloadBtn = primaryButton(activity, actionLabel);
            final LinearLayout.LayoutParams dlp =
                    (LinearLayout.LayoutParams) downloadBtn.getLayoutParams();
            dlp.topMargin = dp(activity, 12);
            downloadBtn.setLayoutParams(dlp);
            downloadBtn.setOnClickListener(v -> {
                if (dialogRef[0] != null) dialogRef[0].dismiss();
                if (!isActivityUsable(activity)) return;
                callbacks.onStartDownload(activity, release, installedVersion, onStateChanged);
            });
            content.addView(downloadBtn);
        }

        final TextView githubBtn = button(
                activity,
                release.apkDownloadUrl != null ? "View release on GitHub" : "Open release on GitHub",
                false);
        if (release.apkDownloadUrl == null) {
            final LinearLayout.LayoutParams glp =
                    (LinearLayout.LayoutParams) githubBtn.getLayoutParams();
            glp.topMargin = dp(activity, 12);
            githubBtn.setLayoutParams(glp);
        }
        githubBtn.setOnClickListener(v -> {
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            if (!isActivityUsable(activity)) return;
            callbacks.onOpenReleasePage(activity, release.htmlUrl);
        });
        content.addView(githubBtn);

        final TextView skipBtn = button(activity, "Skip this version", false);
        skipBtn.setOnClickListener(v -> {
            BrowserSettings.setSkippedAppVersion(activity, release.tagName);
            AppUpdateNotifications.cancelNotification(activity);
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            if (onStateChanged != null) onStateChanged.run();
            if (isActivityUsable(activity)) {
                Toast.makeText(activity, "Skipped " + release.tagName, Toast.LENGTH_SHORT).show();
            }
        });
        content.addView(skipBtn);

        final TextView laterBtn = button(activity, "Later", false);
        laterBtn.setOnClickListener(v -> {
            if (dialogRef[0] != null) dialogRef[0].dismiss();
        });
        content.addView(laterBtn);

        dialogRef[0] = showGlassDialog(activity, content);
        return dialogRef[0];
    }

    static void showOrUpdateProgressDialog(final Activity activity,
                                           final ProgressSnapshot snapshot,
                                           final ProgressCallbacks callbacks) {
        if (!isActivityUsable(activity)) return;
        if (progressHolder != null) {
            if (progressHolder.activity == activity && progressHolder.dialog.isShowing()) {
                updateProgressUiIfShowing(snapshot);
                return;
            }
            dismissProgressDialog();
        }

        final LinearLayout content = dialogContent(activity, 20);
        final TextView titleView = text(
                activity, activity.getString(R.string.app_update_downloading_title),
                0xFFFFFFFF, 17, true);
        content.addView(titleView);

        final String installedTag = AppVersion.displayTag(snapshot.installedVersion);
        final String verText = installedTag.isEmpty()
                ? "SpoonGecko " + snapshot.targetTag
                : "SpoonGecko " + installedTag + "  \u2192  " + snapshot.targetTag;
        final TextView versionView = text(activity, verText, 0xFF64B5FF, 13, true);
        versionView.setPadding(0, dp(activity, 4), 0, 0);
        content.addView(versionView);

        final String initialStatus = snapshot.statusText.isEmpty()
                ? activity.getString(R.string.app_update_status_connecting)
                : snapshot.statusText;
        final TextView statusView = text(activity, initialStatus, 0xCCFFFFFF, 13, false);
        statusView.setPadding(0, dp(activity, 12), 0, dp(activity, 6));
        content.addView(statusView);

        final ProgressBar bar = new ProgressBar(
                activity, null, 0, android.R.style.Widget_Material_ProgressBar_Horizontal);
        bar.setMax(1000);
        bar.setProgressDrawable(activity.getDrawable(R.drawable.bg_glass_progress));
        bar.setIndeterminate(true);
        final LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 6));
        content.addView(bar, barLp);

        final TextView statsView = text(activity, "", 0x99FFFFFF, 12, false);
        statsView.setPadding(0, dp(activity, 6), 0, dp(activity, 10));
        content.addView(statsView);

        final LinearLayout btnRow = new LinearLayout(activity);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        final TextView hideBtn = button(activity, activity.getString(R.string.app_update_btn_hide), false);
        final LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(0, dp(activity, 48), 1f);
        hLp.setMarginEnd(dp(activity, 4));
        btnRow.addView(hideBtn, hLp);

        final TextView cancelBtn = button(activity, activity.getString(R.string.action_cancel), true);
        final LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, dp(activity, 48), 1f);
        cLp.setMarginStart(dp(activity, 4));
        btnRow.addView(cancelBtn, cLp);
        content.addView(btnRow);

        final AlertDialog dialog = new AlertDialog.Builder(activity)
                .setView(DialogFit.wrapGlassScroll(activity, content))
                .create();
        dialog.setCanceledOnTouchOutside(false);
        dialog.setCancelable(true);
        dialog.setOnCancelListener(d -> callbacks.onHidden());
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }

        final List<Dialog> list = ACTIVE_DIALOGS.computeIfAbsent(activity, k -> new ArrayList<>());
        list.add(dialog);
        dialog.setOnDismissListener(d -> {
            final List<Dialog> tracked = ACTIVE_DIALOGS.get(activity);
            if (tracked != null) tracked.remove(dialog);
            if (progressHolder != null && progressHolder.dialog == dialog) {
                progressHolder = null;
            }
        });

        hideBtn.setOnClickListener(v -> {
            callbacks.onHidden();
            dialog.dismiss();
        });
        cancelBtn.setOnClickListener(v -> {
            callbacks.onCancelled(activity);
            dialog.dismiss();
        });

        progressHolder = new ProgressDialogHolder(
                activity, dialog, titleView, versionView, statusView, bar, statsView, hideBtn, cancelBtn);
        DialogFit.fitAndFollow(activity, dialog, 0.90f, 0f, null);
        dialog.show();
        updateProgressUiIfShowing(snapshot);
    }

    static void updateProgressUiIfShowing(ProgressSnapshot snapshot) {
        final ProgressDialogHolder h = progressHolder;
        if (h == null || !h.dialog.isShowing() || !isActivityUsable(h.activity)) return;

        h.statusView.setText(snapshot.statusText);
        if (snapshot.downloading) {
            final boolean determinate = snapshot.totalBytes > 0L;
            h.progressBar.setIndeterminate(!determinate);
            if (determinate) {
                final int promille = (int) Math.max(
                        0L, Math.min(1000L, (snapshot.bytesDownloaded * 1000L) / snapshot.totalBytes));
                final int pct = promille / 10;
                h.progressBar.setProgress(promille);
                final StringBuilder stats = new StringBuilder();
                stats.append(pct).append("% \u00b7 ")
                        .append(Formatter.formatShortFileSize(h.activity, snapshot.bytesDownloaded))
                        .append(" of ")
                        .append(Formatter.formatShortFileSize(h.activity, snapshot.totalBytes));
                if (snapshot.speedBytesPerSec > 0L) {
                    stats.append(" \u00b7 ")
                            .append(Formatter.formatShortFileSize(h.activity, snapshot.speedBytesPerSec))
                            .append("/s");
                }
                h.statsView.setText(stats.toString());
            } else {
                final StringBuilder stats = new StringBuilder();
                if (snapshot.bytesDownloaded > 0L) {
                    stats.append(Formatter.formatShortFileSize(h.activity, snapshot.bytesDownloaded));
                    if (snapshot.speedBytesPerSec > 0L) {
                        stats.append(" \u00b7 ")
                                .append(Formatter.formatShortFileSize(h.activity, snapshot.speedBytesPerSec))
                                .append("/s");
                    }
                }
                h.statsView.setText(stats.toString());
            }
            h.cancelBtn.setVisibility(View.VISIBLE);
        } else {
            h.progressBar.setIndeterminate(true);
            h.statsView.setText(snapshot.totalBytes > 0L
                    ? Formatter.formatShortFileSize(h.activity, snapshot.totalBytes) : "");
            h.cancelBtn.setVisibility(snapshot.verifying ? View.VISIBLE : View.GONE);
        }
    }

    static void dismissProgressDialog() {
        final ProgressDialogHolder h = progressHolder;
        progressHolder = null;
        if (h != null) {
            try {
                if (h.dialog.isShowing()) h.dialog.dismiss();
            } catch (Exception ignored) {}
        }
    }

    static void showAllowUnknownAppsDialog(final Activity activity,
                                           final File stagedApk,
                                           final UnknownAppsCallbacks callbacks) {
        if (!isActivityUsable(activity) || stagedApk == null || !stagedApk.isFile()) return;

        final LinearLayout content = dialogContent(activity, 20);
        content.addView(text(activity, activity.getString(R.string.app_update_perm_title),
                0xFFFFFFFF, 17, true));

        final TextView msg = text(
                activity,
                activity.getString(R.string.app_update_perm_message),
                0xCCFFFFFF, 13, false);
        msg.setPadding(0, dp(activity, 6), 0, dp(activity, 6));
        content.addView(msg);

        final String oemHint = oemInstallHint(activity);
        if (oemHint != null) {
            final TextView hintView = text(activity, oemHint, 0xFF64B5FF, 12, false);
            hintView.setPadding(dp(activity, 12), dp(activity, 8), dp(activity, 12), dp(activity, 8));
            hintView.setBackgroundResource(R.drawable.bg_glass_input);
            final LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            hlp.bottomMargin = dp(activity, 6);
            content.addView(hintView, hlp);
        }

        final AlertDialog[] dialogRef = new AlertDialog[1];

        final TextView settingsBtn = primaryButton(
                activity, activity.getString(R.string.app_update_perm_open_settings));
        settingsBtn.setOnClickListener(v -> {
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            if (!isActivityUsable(activity)) return;
            callbacks.onOpenSettings(activity, stagedApk);
        });
        content.addView(settingsBtn);

        final TextView tryBtn = button(
                activity, activity.getString(R.string.app_update_perm_try_installer), false);
        tryBtn.setOnClickListener(v -> {
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            callbacks.onTryInstaller(activity, stagedApk);
        });
        content.addView(tryBtn);

        final TextView cancelBtn = button(activity, "Later", false);
        cancelBtn.setOnClickListener(v -> {
            callbacks.onCancelled();
            if (dialogRef[0] != null) dialogRef[0].dismiss();
        });
        content.addView(cancelBtn);

        dialogRef[0] = showGlassDialog(activity, content);
    }

    static void dismissDialogs(Activity activity) {
        if (activity == null) return;
        if (progressHolder != null && progressHolder.activity == activity) {
            progressHolder = null;
        }
        final List<Dialog> list = ACTIVE_DIALOGS.remove(activity);
        if (list == null) return;
        for (Dialog d : new ArrayList<>(list)) {
            try {
                if (d.isShowing()) d.dismiss();
            } catch (Exception ignored) {}
        }
    }

    private static String oemInstallHint(Context ctx) {
        final String mfr = Build.MANUFACTURER == null
                ? "" : Build.MANUFACTURER.trim().toLowerCase(Locale.ROOT);
        if (mfr.contains("xiaomi") || mfr.contains("redmi") || mfr.contains("poco")) {
            return ctx.getString(R.string.app_update_perm_oem_miui);
        }
        if (mfr.contains("oppo") || mfr.contains("realme") || mfr.contains("oneplus")) {
            return ctx.getString(R.string.app_update_perm_oem_oppo);
        }
        return null;
    }

    private static LinearLayout dialogContent(Activity activity, int padDp) {
        final LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        final int pad = dp(activity, Math.max(0, padDp - 6));
        content.setPadding(pad, pad, pad, dp(activity, 6));
        return content;
    }

    private static TextView text(Activity activity, String s, int color, float sizeSp, boolean bold) {
        final TextView t = new TextView(activity);
        t.setText(s);
        t.setTextColor(color);
        t.setTextSize(sizeSp);
        if (bold) t.setTypeface(t.getTypeface(), Typeface.BOLD);
        return t;
    }

    private static TextView primaryButton(Activity activity, String label) {
        final TextView b = text(activity, label, 0xFFFFFFFF, 13.5f, true);
        b.setGravity(Gravity.CENTER);
        b.setBackgroundResource(R.drawable.bg_chip_selected);
        b.setClickable(true);
        b.setFocusable(true);
        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 48));
        lp.topMargin = dp(activity, 6);
        b.setLayoutParams(lp);
        return b;
    }

    private static TextView button(Activity activity, String label, boolean red) {
        final TextView b = text(activity, label, red ? 0xFFFF5E54 : 0xF5FFFFFF, 13, true);
        b.setGravity(Gravity.CENTER);
        b.setBackgroundResource(red ? R.drawable.bg_glass_button_red : R.drawable.bg_glass_button);
        b.setClickable(true);
        b.setFocusable(true);
        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 48));
        lp.topMargin = dp(activity, 6);
        b.setLayoutParams(lp);
        return b;
    }

    private static AlertDialog showGlassDialog(Activity activity, View content) {
        final AlertDialog dialog = new AlertDialog.Builder(activity)
                .setView(DialogFit.wrapGlassScroll(activity, content))
                .create();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }
        final List<Dialog> list = ACTIVE_DIALOGS.computeIfAbsent(activity, k -> new ArrayList<>());
        list.add(dialog);
        dialog.setOnDismissListener(d -> {
            final List<Dialog> tracked = ACTIVE_DIALOGS.get(activity);
            if (tracked != null) tracked.remove(dialog);
        });
        DialogFit.fitAndFollow(activity, dialog, 0.90f, 0f, null);
        dialog.show();
        return dialog;
    }

    private static int dp(Context ctx, int v) {
        return BrowserDialogs.dp(ctx, v);
    }
}
