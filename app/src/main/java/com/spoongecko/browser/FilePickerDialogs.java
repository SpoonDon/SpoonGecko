package com.spoongecko.browser;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.provider.Settings;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoSession.PromptDelegate.FilePrompt;
import org.mozilla.geckoview.GeckoSession.PromptDelegate.PromptResponse;

import java.util.ArrayList;
import java.util.List;

/**
 * In-app glass dialogs for {@link FilePicker}: source chooser, error/fallback recovery,
 * standalone drag-drop failure dialog, and tracked dialog lifecycle.
 */
final class FilePickerDialogs {

    private static final class SourceOption {
        final String label;
        final boolean dismissDialog;
        final Runnable action;

        SourceOption(String label, Runnable action) {
            this(label, true, action);
        }

        SourceOption(String label, boolean dismissDialog, Runnable action) {
            this.label = label;
            this.dismissDialog = dismissDialog;
            this.action = action;
        }
    }

    private final FilePicker picker;
    private final Activity activity;
    private final List<Dialog> activeDialogs = new ArrayList<>();
    private boolean[] activeDialogHandedOff;

    FilePickerDialogs(FilePicker picker, Activity activity) {
        this.picker = picker;
        this.activity = activity;
    }

    void handoffAndDismissAll() {
        if (activeDialogHandedOff != null) {
            activeDialogHandedOff[0] = true;
            activeDialogHandedOff = null;
        }
        dismissAll();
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

    boolean showSourceChooserDialog(final FilePrompt prompt,
                                    final GeckoResult<PromptResponse> result,
                                    final String[] types,
                                    final boolean multiple,
                                    final boolean isPrivate) {
        if (activity.isFinishing() || activity.isDestroyed()) return false;

        final List<SourceOption> options = new ArrayList<>();
        final boolean[] handedOff = {false};

        final boolean preferVisualFirst = types != null
                && (UploadFiles.hasImageTypes(types) || UploadFiles.hasVideoTypes(types));

        final boolean canPhotoPicker = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && (UploadFiles.allowsImage(types) || UploadFiles.allowsVideo(types))
                && picker.canResolve(FilePickerIntents.buildPhotoPickerIntent(types, multiple));
        final SourceOption photoPickerOption = canPhotoPicker
                ? new SourceOption("Photos & videos (Photo Picker)", () -> {
                    handedOff[0] = true;
                    if (!picker.launchPickerMode(prompt, result, types, multiple, isPrivate,
                            FilePicker.PickerMode.PICK_IMAGES)) {
                        picker.launchPrimaryDocumentPicker(prompt, result, types, multiple, isPrivate);
                    }
                })
                : null;

        final boolean canOpenDocument = picker.canResolve(
                FilePickerIntents.buildOpenDocumentIntent(types, multiple));
        final SourceOption systemFilesOption = canOpenDocument
                ? new SourceOption("Browse files (System Files)", () -> {
                    handedOff[0] = true;
                    picker.launchPrimaryDocumentPicker(prompt, result, types, multiple, isPrivate);
                })
                : null;

        if (preferVisualFirst) {
            if (photoPickerOption != null) options.add(photoPickerOption);
            if (systemFilesOption != null) options.add(systemFilesOption);
        } else {
            if (systemFilesOption != null) options.add(systemFilesOption);
            if (photoPickerOption != null) options.add(photoPickerOption);
        }

        if (picker.canResolve(FilePickerIntents.buildGetContentIntent(types, multiple))) {
            options.add(new SourceOption("Other file apps (Gallery, File Manager)", () -> {
                handedOff[0] = true;
                if (!picker.launchPickerMode(prompt, result, types, multiple, isPrivate,
                        FilePicker.PickerMode.SYSTEM_CHOOSER)
                        && !picker.launchPickerMode(prompt, result, types, multiple, isPrivate,
                        FilePicker.PickerMode.GET_CONTENT)) {
                    picker.launchPrimaryDocumentPicker(prompt, result, types, multiple, isPrivate);
                }
            }));
        }

        if (multiple && picker.canResolve(FilePickerIntents.buildOpenDocumentTreeIntent())) {
            options.add(new SourceOption("Browse folder (all files inside)", () -> {
                handedOff[0] = true;
                if (!picker.launchFolderPicker(prompt, result, isPrivate)) {
                    picker.toast("Folder picker unavailable");
                    picker.launchPrimaryDocumentPicker(prompt, result, types, multiple, isPrivate);
                }
            }));
        }

        if (UploadFiles.allowsImage(types)
                && picker.canResolve(new Intent(MediaStore.ACTION_IMAGE_CAPTURE))) {
            options.add(new SourceOption("Take photo", () -> {
                handedOff[0] = true;
                picker.startCaptureFromMenu(prompt, result, types, multiple, isPrivate,
                        UploadFiles.CAPTURE_IMAGE);
            }));
        }

        if (UploadFiles.allowsVideo(types)
                && picker.canResolve(new Intent(MediaStore.ACTION_VIDEO_CAPTURE))) {
            options.add(new SourceOption("Record video", () -> {
                handedOff[0] = true;
                picker.startCaptureFromMenu(prompt, result, types, multiple, isPrivate,
                        UploadFiles.CAPTURE_VIDEO);
            }));
        }

        if (UploadFiles.allowsAudio(types)
                && picker.canResolve(new Intent(MediaStore.Audio.Media.RECORD_SOUND_ACTION))) {
            options.add(new SourceOption("Record audio", () -> {
                handedOff[0] = true;
                picker.startCaptureFromMenu(prompt, result, types, multiple, isPrivate,
                        UploadFiles.CAPTURE_AUDIO);
            }));
        }

        // If only a single non-capture option exists, launch directly without an extra dialog.
        if (options.size() <= 1) return false;

        final Dialog dialog = createGlassDialog();
        final LinearLayout root = dialogContainer();
        final String heading = (prompt.title != null && !prompt.title.trim().isEmpty())
                ? prompt.title.trim() : "Attach file";
        root.addView(dialogTitleView(heading));

        picker.setPendingPromptMeta(prompt, result, types, multiple, isPrivate);
        activeDialogHandedOff = handedOff;

        for (int i = 0; i < options.size(); i++) {
            final SourceOption opt = options.get(i);
            final TextView btn = chipButton(opt.label, i == 0 ? dp(4) : dp(8));
            btn.setOnClickListener(v -> {
                opt.action.run();
                if (opt.dismissDialog) dialog.dismiss();
            });
            root.addView(btn);
        }

        final TextView cancel = actionButton("Cancel", dp(14));
        cancel.setOnClickListener(v -> dialog.dismiss());
        root.addView(cancel);

        dialog.setContentView(root);
        dialog.setOnDismissListener(d -> {
            activeDialogs.remove(dialog);
            if (activeDialogHandedOff == handedOff) activeDialogHandedOff = null;
            if (!handedOff[0]) {
                picker.clearPendingRefs();
                FilePicker.completeDismissed(prompt, result);
            }
        });
        dialog.setOnCancelListener(d -> {
            if (!handedOff[0]) {
                picker.clearPendingRefs();
                FilePicker.completeDismissed(prompt, result);
            }
        });
        showTrackedDialog(dialog, 0.88f);
        return true;
    }

    void showErrorAndFallbackDialog(final FilePrompt prompt,
                                    final GeckoResult<PromptResponse> result,
                                    final String[] types,
                                    final boolean multiple,
                                    final boolean isPrivate,
                                    final FilePicker.AttachmentDiagnostic diagnostic) {
        if (activity.isFinishing() || activity.isDestroyed() || prompt.isComplete()) {
            FilePicker.completeDismissed(prompt, result);
            return;
        }
        if (isPrivate && IncognitoLockController.isLocked(activity)) {
            FilePicker.completeDismissed(prompt, result);
            return;
        }

        final String reportText = diagnostic.formatReport(activity.getApplicationContext());
        final Dialog dialog = createGlassDialog();
        final LinearLayout root = dialogContainer();
        final boolean[] handedOff = {false};

        root.addView(dialogTitleView(prompt.type == FilePrompt.Type.FOLDER
                ? "Couldn't attach folder" : "Couldn't attach file"));

        final String subtitleText;
        if (diagnostic.pickerMode == FilePicker.PickerMode.OPEN_DOCUMENT_TREE
                || prompt.type == FilePrompt.Type.FOLDER) {
            subtitleText = diagnostic.isSecurityError()
                    ? "Android denied permission to read that folder. Note that Android blocks selecting "
                    + "the top-level Internal Storage or Download folder itself \u2014 pick a subfolder "
                    + "inside Download or Documents instead."
                    : "The selected folder couldn't be attached ("
                    + (diagnostic.summary != null ? diagnostic.summary : "error")
                    + "). Try picking another folder below.";
        } else if (diagnostic.isDownloadsProviderSecurityError()) {
            subtitleText = diagnostic.causeMentionsMediaUri()
                    ? "Android's Downloads/Recent picker couldn't read that media file "
                    + "(system Downloads provider permission bug).\n\n"
                    + "Use Photo Picker below, choose another Gallery/File Manager app, or in "
                    + "System Files open \u2630 and pick from Images or Internal storage \u2192 Download."
                    : "Android's Downloads/Recent picker denied permission to read that file.\n\n"
                    + "Try Photo Picker, another app, or browse Internal storage \u2192 Download instead of Downloads/Recent.";
        } else if (diagnostic.isSecurityError()) {
            subtitleText = "Android denied permission to read the selected file from that picker. "
                    + "Try a fallback picker below or copy the details.";
        } else {
            subtitleText = "The selected file couldn't be attached ("
                    + (diagnostic.summary != null ? diagnostic.summary : "error")
                    + "). Try a fallback picker below or copy the details.";
        }
        addSubtitle(root, subtitleText);

        picker.setPendingPromptMeta(prompt, result, types, multiple, isPrivate);
        activeDialogHandedOff = handedOff;

        final List<SourceOption> fallbacks = buildFallbackOptions(
                prompt, result, types, multiple, isPrivate, diagnostic, handedOff);
        for (int i = 0; i < fallbacks.size(); i++) {
            final SourceOption opt = fallbacks.get(i);
            final TextView btn = chipButton(opt.label, i == 0 ? dp(2) : dp(8));
            btn.setOnClickListener(v -> {
                opt.action.run();
                if (opt.dismissDialog) dialog.dismiss();
            });
            root.addView(btn);
        }

        appendDiagnosticsAndButtons(root, dialog, reportText, "Cancel");

        final ScrollView outerScroll = new ScrollView(activity);
        outerScroll.setVerticalScrollBarEnabled(false);
        outerScroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        dialog.setContentView(outerScroll);
        dialog.setOnDismissListener(d -> {
            activeDialogs.remove(dialog);
            if (activeDialogHandedOff == handedOff) activeDialogHandedOff = null;
            if (!handedOff[0]) {
                picker.clearPendingRefs();
                FilePicker.completeDismissed(prompt, result);
            }
        });
        dialog.setOnCancelListener(d -> {
            if (!handedOff[0]) {
                picker.clearPendingRefs();
                FilePicker.completeDismissed(prompt, result);
            }
        });
        showTrackedDialog(dialog, 0.92f);
    }

    void showStandaloneDropError(final FilePicker.AttachmentDiagnostic diagnostic) {
        if (activity.isFinishing() || activity.isDestroyed() || diagnostic == null) return;

        final String reportText = diagnostic.formatReport(activity.getApplicationContext());
        final Dialog dialog = createGlassDialog();
        final LinearLayout root = dialogContainer();
        root.addView(dialogTitleView("Couldn't drop file"));

        final String subtitleText = diagnostic.isDownloadsProviderSecurityError()
                ? "Android's Downloads/Recent provider denied permission to read the dropped file.\n\n"
                + "Try dragging from Gallery/Photos or Internal storage \u2192 Download, or tap the "
                + "page's upload button to use Photo Picker."
                : "The dropped file couldn't be read ("
                + (diagnostic.summary != null ? diagnostic.summary : "error")
                + "). Try using the site's upload button or copy the details below.";
        addSubtitle(root, subtitleText);

        final String downloadsSettingsPkg = diagnostic.isDownloadsProviderSecurityError()
                ? findSystemDownloadsSettingsPackage() : null;
        if (downloadsSettingsPkg != null) {
            final TextView permBtn = chipButton("System Downloads app permissions", dp(2));
            permBtn.setOnClickListener(v -> openAppSettingsPackage(downloadsSettingsPkg));
            root.addView(permBtn);
        }

        appendDiagnosticsAndButtons(root, dialog, reportText, "Close");

        final ScrollView outerScroll = new ScrollView(activity);
        outerScroll.setVerticalScrollBarEnabled(false);
        outerScroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        dialog.setContentView(outerScroll);
        dialog.setOnDismissListener(d -> activeDialogs.remove(dialog));
        showTrackedDialog(dialog, 0.92f);
    }

    private void addSubtitle(LinearLayout root, String text) {
        final TextView subtitle = new TextView(activity);
        subtitle.setText(text);
        subtitle.setTextColor(0xCCFFFFFF);
        subtitle.setTextSize(13f);
        subtitle.setPadding(0, dp(4), 0, dp(10));
        root.addView(subtitle);
    }

    private void appendDiagnosticsAndButtons(LinearLayout root, Dialog dialog,
                                             String reportText, String dismissLabel) {
        final TextView detailsLabel = new TextView(activity);
        detailsLabel.setText("Diagnostic details");
        detailsLabel.setTextColor(0x99FFFFFF);
        detailsLabel.setTextSize(12f);
        detailsLabel.setPadding(0, dp(12), 0, dp(4));
        root.addView(detailsLabel);

        final TextView detailsText = new TextView(activity);
        detailsText.setText(reportText);
        detailsText.setTextIsSelectable(true);
        detailsText.setTypeface(Typeface.MONOSPACE);
        detailsText.setTextSize(10f);
        detailsText.setTextColor(0xDDFFFFFF);
        final int boxPad = dp(10);
        detailsText.setPadding(boxPad, boxPad, boxPad, boxPad);

        final ScrollView detailsScroll = new ScrollView(activity);
        detailsScroll.setBackgroundColor(0x44000000);
        detailsScroll.addView(detailsText, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(detailsScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(130)));

        final LinearLayout bottomRow = new LinearLayout(activity);
        bottomRow.setOrientation(LinearLayout.HORIZONTAL);
        final LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(12);

        final TextView closeBtn = rowButton(dismissLabel);
        closeBtn.setOnClickListener(v -> dialog.dismiss());
        final LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        clp.setMarginEnd(dp(6));
        bottomRow.addView(closeBtn, clp);

        final TextView copyBtn = rowButton("Copy details");
        copyBtn.setOnClickListener(v -> {
            final ClipboardManager cm = (ClipboardManager)
                    activity.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("attachment_error", reportText));
            }
            picker.toast("Error details copied");
        });
        final LinearLayout.LayoutParams colp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        colp.setMarginStart(dp(6));
        bottomRow.addView(copyBtn, colp);

        root.addView(bottomRow, blp);
    }

    private TextView rowButton(String label) {
        final TextView tv = new TextView(activity);
        tv.setText(label);
        tv.setTextColor(0xFFFFFFFF);
        tv.setTextSize(14f);
        tv.setGravity(Gravity.CENTER);
        tv.setBackgroundResource(R.drawable.bg_glass_button);
        tv.setClickable(true);
        tv.setFocusable(true);
        return tv;
    }

    private List<SourceOption> buildFallbackOptions(final FilePrompt prompt,
                                                    final GeckoResult<PromptResponse> result,
                                                    final String[] types,
                                                    final boolean multiple,
                                                    final boolean isPrivate,
                                                    final FilePicker.AttachmentDiagnostic diagnostic,
                                                    final boolean[] handedOff) {
        final List<SourceOption> out = new ArrayList<>();
        final FilePicker.PickerMode failedMode = diagnostic.pickerMode;
        if (prompt.type == FilePrompt.Type.FOLDER) {
            if (picker.canResolve(FilePickerIntents.buildOpenDocumentTreeIntent())) {
                out.add(new SourceOption("Choose another folder (System Files)", () -> {
                    handedOff[0] = true;
                    if (!picker.launchFolderPicker(prompt, result, isPrivate)) {
                        picker.toast("Folder picker unavailable");
                        FilePicker.completeDismissed(prompt, result);
                    }
                }));
            }
            return out;
        }
        final boolean downloadsBug = diagnostic.isDownloadsProviderSecurityError();
        final boolean canPhotoPicker = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && (UploadFiles.allowsImage(types) || UploadFiles.allowsVideo(types))
                && picker.canResolve(FilePickerIntents.buildPhotoPickerIntent(types, multiple));

        final SourceOption photoPickerOption = canPhotoPicker
                ? new SourceOption(
                failedMode == FilePicker.PickerMode.PICK_IMAGES
                        ? "Retry Photo Picker"
                        : "Use Photo Picker (Photos & videos)",
                () -> {
                    handedOff[0] = true;
                    if (!picker.launchPickerMode(prompt, result, types, multiple, isPrivate,
                            FilePicker.PickerMode.PICK_IMAGES)) {
                        picker.toast("Photo Picker unavailable");
                        FilePicker.completeDismissed(prompt, result);
                    }
                })
                : null;

        final boolean prioritizePhotoPicker = photoPickerOption != null
                && (downloadsBug || UploadFiles.isVisualMediaOnly(types));
        if (prioritizePhotoPicker) {
            out.add(photoPickerOption);
        }

        if (downloadsBug && picker.canResolve(FilePickerIntents.buildOpenDocumentIntent(types, multiple))) {
            if (diagnostic.causeMentionsImage() && UploadFiles.allowsImage(types)) {
                out.add(new SourceOption("System Files \u2014 Images folder", () -> {
                    handedOff[0] = true;
                    if (!picker.launchOpenDocument(prompt, result, types, multiple, isPrivate,
                            FilePickerIntents.mediaDocumentsRootUri("images_root"))) {
                        picker.toast("System Files app unavailable");
                        FilePicker.completeDismissed(prompt, result);
                    }
                }));
            } else if (diagnostic.causeMentionsVideo() && UploadFiles.allowsVideo(types)) {
                out.add(new SourceOption("System Files \u2014 Videos folder", () -> {
                    handedOff[0] = true;
                    if (!picker.launchOpenDocument(prompt, result, types, multiple, isPrivate,
                            FilePickerIntents.mediaDocumentsRootUri("videos_root"))) {
                        picker.toast("System Files app unavailable");
                        FilePicker.completeDismissed(prompt, result);
                    }
                }));
            }
            out.add(new SourceOption("System Files \u2014 Internal Storage (Download)", () -> {
                handedOff[0] = true;
                if (!picker.launchOpenDocument(prompt, result, types, multiple, isPrivate,
                        FilePickerIntents.externalDownloadDocumentUri())) {
                    picker.toast("System Files app unavailable");
                    FilePicker.completeDismissed(prompt, result);
                }
            }));
        } else if (picker.canResolve(FilePickerIntents.buildOpenDocumentIntent(types, multiple))) {
            final String label = failedMode == FilePicker.PickerMode.OPEN_DOCUMENT
                    ? "Retry System Files (SAF)" : "Try System Files (SAF)";
            out.add(new SourceOption(label, () -> {
                handedOff[0] = true;
                if (!picker.launchOpenDocument(prompt, result, types, multiple, isPrivate,
                        FilePickerIntents.defaultInitialDocumentUri(types))) {
                    picker.toast("System Files app unavailable");
                    FilePicker.completeDismissed(prompt, result);
                }
            }));
        }

        if (!prioritizePhotoPicker && photoPickerOption != null) {
            out.add(photoPickerOption);
        }

        if (failedMode != FilePicker.PickerMode.GALLERY_PICK
                && picker.canResolve(FilePickerIntents.buildGalleryPickIntent(types, multiple))) {
            out.add(new SourceOption("Gallery / Media Picker", () -> {
                handedOff[0] = true;
                if (!picker.launchPickerMode(prompt, result, types, multiple, isPrivate,
                        FilePicker.PickerMode.GALLERY_PICK)) {
                    picker.toast("Gallery picker unavailable");
                    FilePicker.completeDismissed(prompt, result);
                }
            }));
        }

        if (failedMode != FilePicker.PickerMode.SYSTEM_CHOOSER
                && picker.canResolve(FilePickerIntents.buildGetContentIntent(types, multiple))) {
            out.add(new SourceOption("Choose another app (Gallery, File Manager)", () -> {
                handedOff[0] = true;
                if (!picker.launchPickerMode(prompt, result, types, multiple, isPrivate,
                        FilePicker.PickerMode.SYSTEM_CHOOSER)) {
                    picker.toast("No file chooser available");
                    FilePicker.completeDismissed(prompt, result);
                }
            }));
        }

        if (failedMode != FilePicker.PickerMode.GET_CONTENT
                && picker.canResolve(FilePickerIntents.buildGetContentIntent(types, multiple))) {
            out.add(new SourceOption("Try File Chooser (Direct)", () -> {
                handedOff[0] = true;
                if (!picker.launchPickerMode(prompt, result, types, multiple, isPrivate,
                        FilePicker.PickerMode.GET_CONTENT)) {
                    picker.toast("No file chooser available");
                    FilePicker.completeDismissed(prompt, result);
                }
            }));
        }

        if (multiple && picker.canResolve(FilePickerIntents.buildOpenDocumentTreeIntent())) {
            out.add(new SourceOption("Browse folder (all files inside)", () -> {
                handedOff[0] = true;
                if (!picker.launchFolderPicker(prompt, result, isPrivate)) {
                    picker.toast("Folder picker unavailable");
                    FilePicker.completeDismissed(prompt, result);
                }
            }));
        }

        if (downloadsBug) {
            final String sysPkg = findSystemDownloadsSettingsPackage();
            if (sysPkg != null) {
                out.add(new SourceOption("System Downloads app permissions", false,
                        () -> openAppSettingsPackage(sysPkg)));
            }
        }

        return out;
    }

    private String findSystemDownloadsSettingsPackage() {
        final PackageManager pm = activity.getPackageManager();
        final String[] candidates = new String[]{
                "com.android.providers.downloads",
                "com.google.android.documentsui",
                "com.android.documentsui"
        };
        for (String pkg : candidates) {
            try {
                pm.getPackageInfo(pkg, 0);
                final Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", pkg, null));
                if (intent.resolveActivity(pm) != null) {
                    return pkg;
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private void openAppSettingsPackage(String packageName) {
        try {
            final Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null));
            activity.startActivity(intent);
        } catch (Exception e) {
            picker.toast("Could not open system Downloads app settings");
        }
    }

    private Dialog createGlassDialog() {
        final Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        return dialog;
    }

    private void showTrackedDialog(Dialog dialog, float widthFraction) {
        final Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setDimAmount(0.7f);
            DialogFit.fitAndFollow(activity, dialog, widthFraction, 0f, null);
        }
        activeDialogs.add(dialog);
        dialog.show();
    }

    private LinearLayout dialogContainer() {
        final LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.bg_glass_dialog);
        final int pad = dp(20);
        root.setPadding(pad, pad, pad, pad);
        return root;
    }

    private TextView dialogTitleView(String title) {
        final TextView tv = new TextView(activity);
        tv.setText(title);
        tv.setTextColor(0xFFFFFFFF);
        tv.setTextSize(17f);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setPadding(0, 0, 0, dp(8));
        return tv;
    }

    private TextView chipButton(String label, int topMarginPx) {
        final TextView tv = new TextView(activity);
        tv.setText(label);
        tv.setTextColor(0xFFFFFFFF);
        tv.setTextSize(14f);
        tv.setGravity(Gravity.CENTER);
        tv.setBackgroundResource(R.drawable.bg_chip);
        tv.setClickable(true);
        tv.setFocusable(true);
        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        lp.topMargin = topMarginPx;
        tv.setLayoutParams(lp);
        return tv;
    }

    private TextView actionButton(String label, int topMarginPx) {
        final TextView tv = rowButton(label);
        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        lp.topMargin = topMarginPx;
        tv.setLayoutParams(lp);
        return tv;
    }

    private int dp(int v) {
        return BrowserDialogs.dp(activity, v);
    }
}
