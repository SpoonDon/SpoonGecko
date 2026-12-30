package com.spoongecko.browser;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.text.format.DateFormat;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * In-app Downloads Manager: live queue progress, pause/resume/retry/cancel,
 * manual URL downloads, file open/share/delete, and Downloads folder shortcut.
 */
public class DownloadsActivity extends Activity implements DownloadEngine.Listener {

    private enum Filter { ALL, ACTIVE, COMPLETED }

    private static final int REQ_POST_NOTIFICATIONS = 4201;
    private static final int REQ_UNKNOWN_APP_SOURCES = 4202;
    private static final String KEY_PENDING_INSTALL_ID = "pending_install_id";

    private DownloadEngine engine;
    private Adapter adapter;
    private ListView listView;
    private TextView emptyView;
    private TextView summaryView;
    private TextView filterAll;
    private TextView filterActive;
    private TextView filterCompleted;
    private TextView pauseAllBtn;
    private TextView resumeAllBtn;
    private TextView clearFinishedBtn;

    private Filter currentFilter = Filter.ALL;
    private final List<Dialog> activeDialogs = new ArrayList<>();
    private DownloadEntry pendingInstallEntry;
    private Runnable activeDetailsRefresher;
    private long activeDetailsEntryId = -1L;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_downloads);
        final View dlRoot = findViewById(R.id.dl_root);
        if (dlRoot != null) {
            dlRoot.setBackground(AmbientBackdropDrawable.downloads());
        }

        engine = DownloadEngine.get(this);
        if (savedInstanceState != null && savedInstanceState.containsKey(KEY_PENDING_INSTALL_ID)) {
            final long pendingId = savedInstanceState.getLong(KEY_PENDING_INSTALL_ID, -1L);
            if (pendingId >= 0L) {
                pendingInstallEntry = engine.getEntry(pendingId);
            }
        }

        findViewById(R.id.btn_dl_back).setOnClickListener(v -> finish());
        findViewById(R.id.btn_dl_folder).setOnClickListener(v -> DownloadEngine.openDownloadsFolder(this));
        findViewById(R.id.btn_dl_add).setOnClickListener(v -> showAddUrlDialog());

        summaryView = findViewById(R.id.dl_summary);
        filterAll = findViewById(R.id.dl_filter_all);
        filterActive = findViewById(R.id.dl_filter_active);
        filterCompleted = findViewById(R.id.dl_filter_completed);
        pauseAllBtn = findViewById(R.id.btn_dl_pause_all);
        resumeAllBtn = findViewById(R.id.btn_dl_resume_all);
        clearFinishedBtn = findViewById(R.id.btn_dl_clear_finished);

        filterAll.setOnClickListener(v -> setFilter(Filter.ALL));
        filterActive.setOnClickListener(v -> setFilter(Filter.ACTIVE));
        filterCompleted.setOnClickListener(v -> setFilter(Filter.COMPLETED));

        pauseAllBtn.setOnClickListener(v -> engine.pauseAll());
        resumeAllBtn.setOnClickListener(v -> {
            ensureNotificationPermission();
            engine.resumeAll(ExtensionManager.ensureRuntime(this));
        });
        clearFinishedBtn.setOnClickListener(v -> confirmClearFinished());

        adapter = new Adapter();
        listView = findViewById(R.id.dl_list);
        MotionPolish.smoothScrollFriction(listView);
        emptyView = findViewById(R.id.dl_empty);
        listView.setAdapter(adapter);
        listView.setEmptyView(emptyView);
        listView.setOnItemClickListener((parent, view, position, id) -> {
            final DownloadEntry item = adapter.getItem(position);
            if (item == null) return;
            if (item.status == DownloadEntry.Status.COMPLETED) {
                engine.checkBackedFilePresentAsync(item, present -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (Boolean.TRUE.equals(present)) {
                        openEntryVerified(item);
                    } else {
                        showDetailsDialog(item);
                    }
                });
            } else {
                showDetailsDialog(item);
            }
        });
        listView.setOnItemLongClickListener((parent, view, position, id) -> {
            final DownloadEntry item = adapter.getItem(position);
            if (item != null) showDetailsDialog(item);
            return true;
        });

        DialogFit.capContentWidth(findViewById(R.id.dl_filter_bar), 640, 10);
        DialogFit.capContentWidth(findViewById(R.id.dl_bulk_bar), 640, 10);
        DialogFit.capContentWidth(listView, 640, 0);

        refreshUi();
    }

    @Override
    protected void onStart() {
        super.onStart();
        engine.addListener(this);
        refreshUi();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (pendingInstallEntry != null) {
            outState.putLong(KEY_PENDING_INSTALL_ID, pendingInstallEntry.id);
        }
    }

    @Override
    protected void onStop() {
        engine.removeListener(this);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        for (Dialog d : new ArrayList<>(activeDialogs)) {
            try {
                if (d.isShowing()) d.dismiss();
            } catch (Exception ignored) {}
        }
        activeDialogs.clear();
        pendingInstallEntry = null;
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_UNKNOWN_APP_SOURCES) {
            final DownloadEntry entry = pendingInstallEntry;
            pendingInstallEntry = null;
            if (entry != null && !isFinishing() && !isDestroyed()
                    && DownloadEngine.canRequestPackageInstalls(this)) {
                engine.openDownloadedFile(this, entry);
            }
        }
    }

    private void openEntry(final DownloadEntry item) {
        if (item == null) return;
        engine.checkBackedFilePresentAsync(item, present -> {
            if (isFinishing() || isDestroyed()) return;
            if (!Boolean.TRUE.equals(present)) {
                Toast.makeText(this, "File was moved or deleted from device", Toast.LENGTH_SHORT).show();
                return;
            }
            openEntryVerified(item);
        });
    }

    private void openEntryVerified(final DownloadEntry item) {
        if (item == null) return;
        if (DownloadEngine.isApkEntry(item)
                && !DownloadEngine.canRequestPackageInstalls(this)) {
            showAllowUnknownAppsDialog(item);
            return;
        }
        engine.openDownloadedFileVerified(this, item);
    }

    private void showAllowUnknownAppsDialog(final DownloadEntry item) {
        final LinearLayout content = dialogContent(20);
        content.addView(text("Allow app installs?", 0xFFFFFFFF, 17, true));

        final TextView msg = text(
                "To open APK files with the system Package Installer, allow SpoonGecko "
                        + "under \"Install unknown apps\" in Settings.",
                0xCCFFFFFF, 13, false);
        msg.setPadding(0, dp(6), 0, dp(8));
        content.addView(msg);

        final Dialog[] dialogRef = new Dialog[1];

        final TextView settingsBtn = button("Open Settings", false);
        settingsBtn.setOnClickListener(v -> {
            dialogRef[0].dismiss();
            pendingInstallEntry = item;
            try {
                final Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.fromParts("package", getPackageName(), null));
                startActivityForResult(intent, REQ_UNKNOWN_APP_SOURCES);
            } catch (Exception e) {
                pendingInstallEntry = null;
                engine.openDownloadedFile(this, item);
            }
        });
        content.addView(settingsBtn);

        final TextView tryAnywayBtn = button("Open with another app", false);
        tryAnywayBtn.setOnClickListener(v -> {
            dialogRef[0].dismiss();
            engine.openDownloadedFile(this, item);
        });
        content.addView(tryAnywayBtn);

        final TextView cancelBtn = button("Cancel", false);
        cancelBtn.setOnClickListener(v -> dialogRef[0].dismiss());
        content.addView(cancelBtn);

        dialogRef[0] = glassDialog(content);
    }

    @Override
    public void onDownloadsChanged() {
        runOnUiThread(() -> {
            if (!isFinishing() && !isDestroyed()) {
                refreshUi();
            }
        });
    }

    private void setFilter(Filter f) {
        if (currentFilter == f) return;
        currentFilter = f;
        refreshUi();
    }

    private void refreshUi() {
        final List<DownloadEntry> all = engine.getEntries();
        final List<DownloadEntry> filtered = new ArrayList<>();
        int activeCount = 0;
        int pausedResumableCount = 0;
        int activePausableCount = 0;
        int finishedCount = 0;
        int visibleCount = 0;

        for (DownloadEntry e : all) {
            if (e.isPrivate) continue;
            visibleCount++;
            if (e.status.isActive()) activeCount++;
            if (e.canPause()) activePausableCount++;
            if (e.canResume()) pausedResumableCount++;
            if (!e.status.isInProgressOrPaused()) finishedCount++;

            if (currentFilter == Filter.ALL) {
                filtered.add(e);
            } else if (currentFilter == Filter.ACTIVE) {
                if (e.status.isInProgressOrPaused() || e.status == DownloadEntry.Status.FAILED) {
                    filtered.add(e);
                }
            } else {
                if (e.status == DownloadEntry.Status.COMPLETED) {
                    filtered.add(e);
                }
            }
        }

        if (visibleCount == 0) {
            summaryView.setText("No downloads");
        } else if (activeCount > 0) {
            summaryView.setText(activeCount + " active \u00b7 " + visibleCount + " total");
        } else {
            summaryView.setText(visibleCount + (visibleCount == 1 ? " file" : " files"));
        }

        styleFilterChip(filterAll, currentFilter == Filter.ALL);
        styleFilterChip(filterActive, currentFilter == Filter.ACTIVE);
        styleFilterChip(filterCompleted, currentFilter == Filter.COMPLETED);

        setActionEnabled(pauseAllBtn, activePausableCount > 0);
        setActionEnabled(resumeAllBtn, pausedResumableCount > 0);
        setActionEnabled(clearFinishedBtn, finishedCount > 0);

        if (filtered.isEmpty()) {
            if (currentFilter == Filter.ACTIVE) {
                emptyView.setText("No active or paused downloads.");
            } else if (currentFilter == Filter.COMPLETED) {
                emptyView.setText("No completed downloads yet.");
            } else {
                emptyView.setText("No downloads yet.\nFiles you save from web pages or add with + appear here.");
            }
        }

        adapter.setData(filtered);
        if (activeDetailsRefresher != null) {
            activeDetailsRefresher.run();
        }
    }

    private static void styleFilterChip(TextView v, boolean selected) {
        v.setBackgroundResource(selected ? R.drawable.bg_chip_selected : R.drawable.bg_chip);
        v.setTextColor(selected ? 0xFFFFFFFF : 0x99FFFFFF);
    }

    private static void setActionEnabled(View v, boolean enabled) {
        v.setEnabled(enabled);
        v.setAlpha(enabled ? 1f : 0.38f);
    }

    private void ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            final String perm = "android.permission.POST_NOTIFICATIONS";
            if (checkSelfPermission(perm) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{perm}, REQ_POST_NOTIFICATIONS);
            }
        }
    }

    // ------------------------------------------------------------------
    // Dialogs
    // ------------------------------------------------------------------

    private void confirmClearFinished() {
        if (isFinishing() || isDestroyed()) return;
        final Dialog d = BrowserDialogs.showGlassMessageDialog(
                this,
                getString(R.string.dl_clear_finished_title),
                getString(R.string.dl_clear_finished_message),
                getString(R.string.action_clear),
                BrowserDialogs.BTN_DANGER,
                () -> engine.clearFinished(),
                getString(R.string.action_cancel),
                null,
                null);
        if (d != null) trackDialog(d);
    }

    private void showAddUrlDialog() {
        if (isFinishing() || isDestroyed()) return;
        final LinearLayout content = dialogContent(20);
        content.addView(text("New download", 0xFFFFFFFF, 17, true));

        final TextView subtitle = text("Enter a direct http:// or https:// file link.",
                0x99FFFFFF, 12, false);
        subtitle.setPadding(0, dp(4), 0, 0);
        content.addView(subtitle);

        final EditText input = new EditText(this);
        input.setHint("https://example.com/archive.zip");
        input.setTextColor(0xFFFFFFFF);
        input.setHintTextColor(0x66FFFFFF);
        input.setTextSize(13);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setImeOptions(EditorInfo.IME_ACTION_GO);
        input.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        input.setBackgroundResource(R.drawable.bg_glass_input);
        input.setPadding(dp(14), dp(10), dp(14), dp(10));
        final LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        ilp.topMargin = dp(12);
        ilp.bottomMargin = dp(6);
        content.addView(input, ilp);

        final TextView startBtn = button("Download", false);
        final TextView cancelBtn = button("Cancel", false);
        content.addView(startBtn);
        content.addView(cancelBtn);

        final Dialog dialog = glassDialog(content);
        if (dialog == null) return;
        input.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                startBtn.performClick();
                return true;
            }
            return false;
        });
        startBtn.setOnClickListener(v -> {
            String raw = input.getText().toString().trim();
            if (raw.isEmpty()) {
                Toast.makeText(this, "Enter a URL first", Toast.LENGTH_SHORT).show();
                return;
            }
            if (!raw.contains("://")) raw = "https://" + raw;
            if (!DownloadEngine.isHttpUrl(raw)) {
                Toast.makeText(this, "Enter a valid http:// or https:// link",
                        Toast.LENGTH_SHORT).show();
                return;
            }
            dialog.dismiss();
            ensureNotificationPermission();
            engine.enqueue(ExtensionManager.ensureRuntime(this), DownloadRequest.forUrl(raw, null));
        });
        cancelBtn.setOnClickListener(v -> dialog.dismiss());
    }

    private void showDetailsDialog(final DownloadEntry initial) {
        if (initial == null || isFinishing() || isDestroyed()) return;
        final long entryId = initial.id;
        final LinearLayout content = dialogContent(20);
        final TextView titleView = text(initial.fileName, 0xFFFFFFFF, 17, true);
        content.addView(titleView);

        final TextView statusLine = text(statusText(initial), statusColor(initial), 12, true);
        statusLine.setPadding(0, dp(4), 0, dp(8));
        content.addView(statusLine);

        final TextView progressVal = addDetailRow(content, "Progress", progressDetails(initial));
        addDetailRow(content, "Source", initial.hostLabel());
        if (!initial.url.isEmpty()) addDetailRow(content, "Address", initial.url);
        addDetailRow(content, "Type", initial.mimeType);
        final TextView updatedVal = addDetailRow(content, "Updated", formatUpdated(initial));
        final TextView pathLabel = text("Saved path", 0x66FFFFFF, 11, true);
        pathLabel.setPadding(0, dp(6), 0, 0);
        final TextView pathVal = text("", 0xCCFFFFFF, 12, false);
        pathVal.setMaxLines(3);
        pathVal.setEllipsize(TextUtils.TruncateAt.END);
        content.addView(pathLabel);
        content.addView(pathVal);
        final TextView errLabel = text("Error", 0x66FFFFFF, 11, true);
        errLabel.setPadding(0, dp(6), 0, 0);
        final TextView errVal = text("", 0xCCFFFFFF, 12, false);
        errVal.setMaxLines(3);
        errVal.setEllipsize(TextUtils.TruncateAt.END);
        content.addView(errLabel);
        content.addView(errVal);

        final LinearLayout actionsContainer = new LinearLayout(this);
        actionsContainer.setOrientation(LinearLayout.VERTICAL);
        content.addView(actionsContainer);

        final Dialog[] dialogRef = new Dialog[1];
        final boolean[] filePresent = {false};
        final DownloadEntry.Status[] lastStatus = {null};
        final boolean[] lastCanPause = {false};
        final boolean[] lastCanResume = {false};
        final boolean[] lastCanRetry = {false};
        final boolean[] lastCanCancel = {false};
        final boolean[] lastFilePresent = {false};

        final Runnable rebuildActions = () -> {
            final DownloadEntry cur = engine.getEntry(entryId);
            if (cur == null || cur.isPrivate) {
                if (dialogRef[0] != null && dialogRef[0].isShowing()) dialogRef[0].dismiss();
                return;
            }
            actionsContainer.removeAllViews();
            final boolean isCompleted = cur.status == DownloadEntry.Status.COMPLETED;
            if (isCompleted) {
                final TextView openBtn = button("Open file", false);
                openBtn.setOnClickListener(v -> {
                    dialogRef[0].dismiss();
                    openEntry(cur);
                });
                actionsContainer.addView(openBtn);

                final TextView shareBtn = button("Share file", false);
                shareBtn.setOnClickListener(v -> {
                    dialogRef[0].dismiss();
                    engine.shareDownloadedFile(this, cur);
                });
                actionsContainer.addView(shareBtn);
            }
            if (cur.canPause()) {
                final TextView pauseBtn = button("Pause", false);
                pauseBtn.setOnClickListener(v -> {
                    dialogRef[0].dismiss();
                    engine.pause(cur.id);
                });
                actionsContainer.addView(pauseBtn);
            } else if (cur.canResume()) {
                final TextView resumeBtn = button("Resume", false);
                resumeBtn.setOnClickListener(v -> {
                    dialogRef[0].dismiss();
                    ensureNotificationPermission();
                    engine.resumeOrRetry(ExtensionManager.ensureRuntime(this), cur.id);
                });
                actionsContainer.addView(resumeBtn);
            } else if (cur.canRetry()) {
                final TextView retryBtn = button("Retry download", false);
                retryBtn.setOnClickListener(v -> {
                    dialogRef[0].dismiss();
                    ensureNotificationPermission();
                    engine.resumeOrRetry(ExtensionManager.ensureRuntime(this), cur.id);
                });
                actionsContainer.addView(retryBtn);
            }
            if (cur.canCancel()) {
                final TextView cancelBtn = button("Cancel transfer", true);
                cancelBtn.setOnClickListener(v -> {
                    dialogRef[0].dismiss();
                    engine.cancel(cur.id);
                });
                actionsContainer.addView(cancelBtn);
            }
            if (!cur.url.isEmpty()) {
                final TextView copyBtn = button("Copy download URL", false);
                copyBtn.setOnClickListener(v -> {
                    PopupsController.copyToClipboard(this, cur.url);
                    dialogRef[0].dismiss();
                });
                actionsContainer.addView(copyBtn);
            }

            final TextView removeHistoryBtn = button("Remove from list", false);
            removeHistoryBtn.setOnClickListener(v -> {
                dialogRef[0].dismiss();
                showRemoveConfirmation(cur);
            });
            actionsContainer.addView(removeHistoryBtn);

            if (isCompleted && filePresent[0]) {
                final TextView deleteFileBtn = button("Delete file from device", true);
                deleteFileBtn.setOnClickListener(v -> {
                    dialogRef[0].dismiss();
                    trackDialog(BrowserDialogs.showGlassMessageDialog(
                            this,
                            getString(R.string.dl_delete_title),
                            getString(R.string.dl_delete_message, cur.fileName),
                            getString(R.string.action_delete),
                            BrowserDialogs.BTN_DANGER,
                            () -> engine.removeEntry(cur.id, true),
                            getString(R.string.action_cancel),
                            null,
                            null));
                });
                actionsContainer.addView(deleteFileBtn);
            }

            final TextView closeBtn = button("Close", false);
            closeBtn.setOnClickListener(v -> dialogRef[0].dismiss());
            actionsContainer.addView(closeBtn);

            lastStatus[0] = cur.status;
            lastCanPause[0] = cur.canPause();
            lastCanResume[0] = cur.canResume();
            lastCanRetry[0] = cur.canRetry();
            lastCanCancel[0] = cur.canCancel();
            lastFilePresent[0] = filePresent[0];
        };

        final Runnable updateSnapshot = () -> {
            final DownloadEntry cur = engine.getEntry(entryId);
            if (cur == null || cur.isPrivate) {
                if (dialogRef[0] != null && dialogRef[0].isShowing()) dialogRef[0].dismiss();
                return;
            }
            titleView.setText(cur.fileName);
            statusLine.setText(statusText(cur));
            statusLine.setTextColor(statusColor(cur));
            progressVal.setText(progressDetails(cur));
            updatedVal.setText(formatUpdated(cur));
            final boolean hasPath = cur.localPath != null && !cur.localPath.isEmpty();
            pathLabel.setVisibility(hasPath ? View.VISIBLE : View.GONE);
            pathVal.setVisibility(hasPath ? View.VISIBLE : View.GONE);
            if (hasPath) pathVal.setText(cur.localPath);
            final boolean hasErr = cur.errorMessage != null && !cur.errorMessage.isEmpty();
            errLabel.setVisibility(hasErr ? View.VISIBLE : View.GONE);
            errVal.setVisibility(hasErr ? View.VISIBLE : View.GONE);
            if (hasErr) errVal.setText(cur.errorMessage);
            final boolean stateChanged = lastStatus[0] != cur.status
                    || lastCanPause[0] != cur.canPause()
                    || lastCanResume[0] != cur.canResume()
                    || lastCanRetry[0] != cur.canRetry()
                    || lastCanCancel[0] != cur.canCancel()
                    || lastFilePresent[0] != filePresent[0];
            if (stateChanged) {
                rebuildActions.run();
                if (cur.status == DownloadEntry.Status.COMPLETED && !filePresent[0]) {
                    engine.checkBackedFilePresentAsync(cur, present -> {
                        if (isFinishing() || isDestroyed() || activeDetailsEntryId != entryId) return;
                        if (Boolean.TRUE.equals(present) && !filePresent[0]) {
                            filePresent[0] = true;
                            rebuildActions.run();
                        }
                    });
                }
            }
        };

        activeDetailsEntryId = entryId;
        activeDetailsRefresher = updateSnapshot;
        updateSnapshot.run();
        if (initial.status == DownloadEntry.Status.COMPLETED) {
            engine.checkBackedFilePresentAsync(initial, present -> {
                if (isFinishing() || isDestroyed() || activeDetailsEntryId != entryId) return;
                filePresent[0] = Boolean.TRUE.equals(present);
                if (filePresent[0] != lastFilePresent[0]) rebuildActions.run();
            });
        }

        final Dialog d = glassDialog(content);
        dialogRef[0] = d;
        if (d != null) {
            d.setOnDismissListener(x -> {
                activeDialogs.remove(d);
                if (activeDetailsEntryId == entryId) {
                    activeDetailsEntryId = -1L;
                    activeDetailsRefresher = null;
                }
            });
        }
    }

    private String formatUpdated(DownloadEntry e) {
        return DateFormat.getMediumDateFormat(this).format(new Date(e.updatedAt))
                + " " + DateFormat.getTimeFormat(this).format(new Date(e.updatedAt));
    }

    private void showRemoveConfirmation(DownloadEntry e) {
        if (e == null || isFinishing() || isDestroyed()) return;
        if (e.status != DownloadEntry.Status.COMPLETED) {
            showRemoveConfirmationResolved(e, false);
            return;
        }
        engine.checkBackedFilePresentAsync(e, present -> {
            if (isFinishing() || isDestroyed()) return;
            showRemoveConfirmationResolved(e, Boolean.TRUE.equals(present));
        });
    }

    private void showRemoveConfirmationResolved(DownloadEntry e, boolean hasFile) {
        final LinearLayout content = dialogContent(20);
        content.addView(BrowserDialogs.glassTitle(this, getString(R.string.dl_remove_title)));

        final TextView msg = BrowserDialogs.glassMessage(this,
                getString(hasFile
                        ? R.string.dl_remove_message_with_file
                        : R.string.dl_remove_message_list_only, e.fileName));
        final LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = dp(8);
        mlp.bottomMargin = dp(8);
        content.addView(msg, mlp);

        final Dialog[] dialogRef = new Dialog[1];
        if (hasFile) {
            final TextView deleteBothBtn = button(getString(R.string.dl_action_delete_from_device), true);
            deleteBothBtn.setOnClickListener(v -> {
                dialogRef[0].dismiss();
                engine.removeEntry(e.id, true);
            });
            content.addView(deleteBothBtn);

            final TextView listOnlyBtn = button(getString(R.string.dl_action_remove_from_list_only), false);
            listOnlyBtn.setOnClickListener(v -> {
                dialogRef[0].dismiss();
                engine.removeEntry(e.id, false);
            });
            content.addView(listOnlyBtn);
        } else {
            final TextView removeBtn = button(getString(R.string.dl_action_remove_from_list), true);
            removeBtn.setOnClickListener(v -> {
                dialogRef[0].dismiss();
                engine.removeEntry(e.id, false);
            });
            content.addView(removeBtn);
        }

        final TextView cancelBtn = button(getString(R.string.action_cancel), false);
        cancelBtn.setOnClickListener(v -> dialogRef[0].dismiss());
        content.addView(cancelBtn);

        dialogRef[0] = glassDialog(content);
    }

    private TextView addDetailRow(LinearLayout parent, String label, String value) {
        final TextView lbl = text(label, 0x66FFFFFF, 11, true);
        lbl.setPadding(0, dp(6), 0, 0);
        parent.addView(lbl);
        final TextView val = text(value, 0xCCFFFFFF, 12, false);
        val.setMaxLines(3);
        val.setEllipsize(TextUtils.TruncateAt.END);
        parent.addView(val);
        return val;
    }

    // ------------------------------------------------------------------
    // Formatting helpers
    // ------------------------------------------------------------------

    private static String statusText(DownloadEntry e) {
        switch (e.status) {
            case QUEUED: return "Queued";
            case RUNNING: return e.totalBytes > 0 ? e.progressPercent() + "%" : "Downloading";
            case PAUSED: return "Paused";
            case SAVING: return e.totalBytes > 0 ? "Saving\u2026 " + e.progressPercent() + "%" : "Saving\u2026";
            case COMPLETED: return "Completed";
            case FAILED: return "Failed";
            case CANCELLED: return "Cancelled";
            default: return "";
        }
    }

    private static int statusColor(DownloadEntry e) {
        switch (e.status) {
            case RUNNING:
            case SAVING: return 0xFF64D2FF;
            case PAUSED: return 0xFFFFD666;
            case COMPLETED: return 0xFF66DD88;
            case FAILED:
            case CANCELLED: return 0xFFFF8888;
            default: return 0xB3FFFFFF;
        }
    }

    private String progressDetails(DownloadEntry e) {
        final String done = Formatter.formatShortFileSize(this, e.bytesDone);
        final String total = e.totalBytes > 0
                ? Formatter.formatShortFileSize(this, e.totalBytes) : null;
        if (e.status == DownloadEntry.Status.RUNNING) {
            final String speed = e.speedBytesPerSec > 0
                    ? " \u00b7 " + Formatter.formatShortFileSize(this, e.speedBytesPerSec) + "/s"
                    : "";
            return (total != null ? done + " / " + total : done) + speed;
        }
        if (e.status == DownloadEntry.Status.PAUSED) {
            return (total != null ? done + " / " + total : done) + " \u00b7 Paused";
        }
        if (e.status == DownloadEntry.Status.FAILED) {
            final String err = (e.errorMessage != null && !e.errorMessage.isEmpty())
                    ? e.errorMessage : "Transfer failed";
            return e.hostLabel() + " \u00b7 " + err;
        }
        if (e.status == DownloadEntry.Status.COMPLETED) {
            return e.hostLabel() + " \u00b7 " + (total != null ? total : done);
        }
        return e.hostLabel();
    }

    // ------------------------------------------------------------------
    // List adapter
    // ------------------------------------------------------------------

    private static final class ViewHolder {
        final TextView badge;
        final TextView name;
        final TextView status;
        final TextView meta;
        final ProgressBar progress;
        final ImageButton primary;
        final ImageButton secondary;

        ViewHolder(View v) {
            this.badge = v.findViewById(R.id.dl_badge);
            this.name = v.findViewById(R.id.dl_name);
            this.status = v.findViewById(R.id.dl_status);
            this.meta = v.findViewById(R.id.dl_meta);
            this.progress = v.findViewById(R.id.dl_progress);
            this.progress.setProgressDrawable(new GlassProgressDrawable(false));
            this.primary = v.findViewById(R.id.dl_btn_primary);
            this.secondary = v.findViewById(R.id.dl_btn_secondary);
        }
    }

    private final class Adapter extends BaseAdapter {
        private List<DownloadEntry> items = new ArrayList<>();

        void setData(List<DownloadEntry> data) {
            this.items = data != null ? data : new ArrayList<>();
            notifyDataSetChanged();
        }

        @Override public int getCount() { return items.size(); }
        @Override public DownloadEntry getItem(int pos) { return items.get(pos); }
        @Override public long getItemId(int pos) { return items.get(pos).id; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            final View v;
            final ViewHolder h;
            if (convertView == null) {
                v = getLayoutInflater().inflate(R.layout.item_download, parent, false);
                h = new ViewHolder(v);
                v.setTag(h);
            } else {
                v = convertView;
                h = (ViewHolder) v.getTag();
            }

            final DownloadEntry e = getItem(position);
            h.badge.setText(e.extensionBadge());
            h.name.setText(e.fileName);
            h.status.setText(statusText(e));
            h.status.setTextColor(statusColor(e));
            h.meta.setText(progressDetails(e));

            final boolean showProgress = e.status == DownloadEntry.Status.RUNNING
                    || e.status == DownloadEntry.Status.PAUSED
                    || e.status == DownloadEntry.Status.QUEUED
                    || e.status == DownloadEntry.Status.SAVING;
            if (showProgress) {
                h.progress.setVisibility(View.VISIBLE);
                final boolean indet = e.status == DownloadEntry.Status.QUEUED
                        || e.status == DownloadEntry.Status.SAVING
                        || e.totalBytes <= 0;
                h.progress.setIndeterminate(indet);
                if (!indet) {
                    final int target = e.progressPercent();
                    final Object prevId = h.progress.getTag(R.id.tag_thumb_key);
                    final boolean sameItem = prevId instanceof Long && ((Long) prevId) == e.id;
                    h.progress.setTag(R.id.tag_thumb_key, e.id);
                    if (sameItem && target >= h.progress.getProgress()) {
                        MotionPolish.animateProgressTo(h.progress, target, 220L);
                    } else {
                        MotionPolish.cancelProgressAnimation(h.progress);
                        h.progress.setProgress(MotionPolish.clampProgress(target, h.progress.getMax()));
                    }
                } else {
                    h.progress.setTag(R.id.tag_thumb_key, e.id);
                    MotionPolish.cancelProgressAnimation(h.progress);
                }
            } else {
                h.progress.setTag(R.id.tag_thumb_key, null);
                MotionPolish.cancelProgressAnimation(h.progress);
                h.progress.setVisibility(View.GONE);
            }

            // Primary action button
            if (e.canPause()) {
                h.primary.setVisibility(View.VISIBLE);
                h.primary.setImageResource(R.drawable.ic_pause);
                h.primary.setContentDescription("Pause " + e.fileName);
                h.primary.setOnClickListener(btn -> engine.pause(e.id));
            } else if (e.canResume()) {
                h.primary.setVisibility(View.VISIBLE);
                h.primary.setImageResource(R.drawable.ic_play);
                h.primary.setContentDescription("Resume " + e.fileName);
                h.primary.setOnClickListener(btn -> {
                    ensureNotificationPermission();
                    engine.resumeOrRetry(ExtensionManager.ensureRuntime(DownloadsActivity.this), e.id);
                });
            } else if (e.canRetry()) {
                h.primary.setVisibility(View.VISIBLE);
                h.primary.setImageResource(R.drawable.ic_retry);
                h.primary.setContentDescription("Retry " + e.fileName);
                h.primary.setOnClickListener(btn -> {
                    ensureNotificationPermission();
                    engine.resumeOrRetry(ExtensionManager.ensureRuntime(DownloadsActivity.this), e.id);
                });
            } else if (e.status == DownloadEntry.Status.COMPLETED) {
                h.primary.setVisibility(View.VISIBLE);
                h.primary.setImageResource(R.drawable.ic_share);
                h.primary.setContentDescription("Share " + e.fileName);
                h.primary.setOnClickListener(btn -> engine.shareDownloadedFile(DownloadsActivity.this, e));
            } else {
                h.primary.setVisibility(View.GONE);
                h.primary.setOnClickListener(null);
            }

            // Secondary action button
            if (e.canCancel()) {
                h.secondary.setImageResource(R.drawable.ic_close);
                h.secondary.setContentDescription("Cancel " + e.fileName);
                h.secondary.setOnClickListener(btn -> engine.cancel(e.id));
            } else {
                h.secondary.setImageResource(R.drawable.ic_delete);
                h.secondary.setContentDescription("Remove " + e.fileName);
                h.secondary.setOnClickListener(btn -> showRemoveConfirmation(e));
            }

            return v;
        }
    }

    // ------------------------------------------------------------------
    // Glass dialog helpers
    // ------------------------------------------------------------------

    private void trackDialog(Dialog d) {
        activeDialogs.add(d);
        d.setOnDismissListener(x -> activeDialogs.remove(d));
    }

    private LinearLayout dialogContent(int padDp) {
        final LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        final int pad = dp(Math.max(0, padDp - 6));
        content.setPadding(pad, pad, pad, dp(6));
        return content;
    }

    private TextView text(String s, int color, float sizeSp, boolean bold) {
        final TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(color);
        t.setTextSize(sizeSp);
        if (bold) t.setTypeface(t.getTypeface(), Typeface.BOLD);
        return t;
    }

    private TextView button(String label, boolean red) {
        final TextView b = text(label, red ? 0xFFFF5E54 : 0xF5FFFFFF, 13, true);
        b.setGravity(Gravity.CENTER);
        b.setBackgroundResource(red ? R.drawable.bg_glass_button_red : R.drawable.bg_glass_button);
        b.setClickable(true);
        b.setFocusable(true);
        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        lp.topMargin = dp(6);
        b.setLayoutParams(lp);
        return b;
    }

    private Dialog glassDialog(View content) {
        if (isFinishing() || isDestroyed()) return null;
        final Dialog dialog = BrowserDialogs.createGlassDialog(this, content, true, 0.88f);
        trackDialog(dialog);
        dialog.show();
        return dialog;
    }

    private int dp(int v) {
        return BrowserDialogs.dp(this, v);
    }
}
