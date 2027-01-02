package com.spoongecko.browser;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.net.Uri;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.crypto.Cipher;

/**
 * Screenshot-protected glass dialogs handling passphrase-encrypted backup export/import
 * (.sgvault) and universal multi-format CSV/TSV import (with interactive column mapping fallback).
 *
 * Uses Android's Storage Access Framework (zero storage permissions). During export, entries are
 * decrypted via BiometricPrompt.CryptoObject and encrypted with the user's passphrase in memory
 * before opening the file picker so plaintext passwords never linger across external activities.
 */
final class PasswordImportExportDialogs {

    static final int REQ_EXPORT_BACKUP = 9411;
    static final int REQ_IMPORT_FILE = 9412;

    private static final int MAX_READ_BYTES = Math.max(
            PasswordBackupCrypto.MAX_FILE_BYTES, PasswordCsvParser.MAX_FILE_BYTES);

    private final Activity activity;
    private final PasswordVaultRepository repository;
    private final PasswordVaultDialogs.Host host;
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "sg-vault-ie");
        t.setDaemon(true);
        return t;
    });

    private byte[] pendingEncryptedBackup;
    private boolean pendingExportIsCsv;
    private int pendingExportCount;
    private int pendingExportExceptions;
    private int pendingExportSkippedLegacy;
    private PasswordVaultRepository.DuplicateStrategy selectedStrategy =
            PasswordVaultRepository.DuplicateStrategy.SKIP;

    PasswordImportExportDialogs(
            Activity activity,
            PasswordVaultRepository repository,
            PasswordVaultDialogs.Host host) {
        this.activity = activity;
        this.repository = repository;
        this.host = host;
    }

    void clearPending() {
        PasswordVaultCrypto.wipe(pendingEncryptedBackup);
        pendingEncryptedBackup = null;
        pendingExportIsCsv = false;
        pendingExportCount = 0;
        pendingExportExceptions = 0;
        pendingExportSkippedLegacy = 0;
    }

    void shutdown() {
        clearPending();
        ioExecutor.shutdownNow();
    }

    private boolean isGone() {
        return activity.isFinishing() || activity.isDestroyed();
    }

    private int dp(int v) {
        return BrowserDialogs.dp(activity, v);
    }

    private static void secureWindow(Dialog d) {
        if (d != null && d.getWindow() != null) {
            d.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
    }

    private static void applyNoLearning(EditText et) {
        et.setImeOptions(et.getImeOptions() | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
    }

    private static char[] toChars(EditText et) {
        final CharSequence cs = et.getText();
        if (cs == null || cs.length() == 0) return new char[0];
        final char[] out = new char[cs.length()];
        for (int i = 0; i < cs.length(); i++) {
            out[i] = cs.charAt(i);
        }
        return out;
    }

    private static void clearEditText(EditText et) {
        if (et != null && et.getText() != null) {
            et.getText().clear();
        }
    }

    private void showTracked(Dialog d, Runnable onSensitiveHide) {
        secureWindow(d);
        host.trackDialog(d, onSensitiveHide);
        d.setOnDismissListener(x -> {
            if (onSensitiveHide != null) onSensitiveHide.run();
            host.untrackDialog(d);
        });
        d.show();
    }

    // ------------------------------------------------------------------
    // Export Chooser (Encrypted Backup .sgvault or Plaintext CSV)
    // ------------------------------------------------------------------

    void showExportChooserDialog() {
        if (isGone()) return;
        if (!PasswordAuthHelper.isDeviceSecure(activity)) {
            Toast.makeText(activity, R.string.passwords_no_screen_lock_toast, Toast.LENGTH_LONG).show();
            return;
        }
        final LinearLayout content = BrowserDialogs.glassContent(activity);
        content.addView(BrowserDialogs.glassTitle(activity,
                activity.getString(R.string.passwords_export_chooser_title)));
        final TextView msg = BrowserDialogs.glassMessage(activity,
                activity.getString(R.string.passwords_export_chooser_message));
        msg.setPadding(0, dp(6), 0, dp(12));
        content.addView(msg);

        final TextView encryptedBtn = BrowserDialogs.glassButton(activity,
                activity.getString(R.string.passwords_export_option_encrypted),
                BrowserDialogs.BTN_PRIMARY);
        content.addView(encryptedBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final TextView csvBtn = BrowserDialogs.glassButton(activity,
                activity.getString(R.string.passwords_export_option_csv),
                BrowserDialogs.BTN_NEUTRAL);
        final LinearLayout.LayoutParams csvLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        csvLp.topMargin = dp(8);
        content.addView(csvBtn, csvLp);

        final TextView cancel = BrowserDialogs.glassButton(activity,
                activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
        content.addView(BrowserDialogs.glassButtonRow(activity, cancel, null));

        final Dialog d = BrowserDialogs.createGlassDialog(activity, content, true, 0.92f);
        cancel.setOnClickListener(v -> d.dismiss());
        encryptedBtn.setOnClickListener(v -> {
            d.dismiss();
            showExportPassphraseDialog();
        });
        csvBtn.setOnClickListener(v -> {
            d.dismiss();
            showCsvExportWarningDialog();
        });
        showTracked(d, null);
    }

    private void showCsvExportWarningDialog() {
        if (isGone()) return;
        final LinearLayout content = BrowserDialogs.glassContent(activity);
        content.addView(BrowserDialogs.glassTitle(activity,
                activity.getString(R.string.passwords_export_csv_warning_title)));
        final TextView msg = BrowserDialogs.glassMessage(activity,
                activity.getString(R.string.passwords_export_csv_warning_message));
        msg.setPadding(0, dp(6), 0, dp(10));
        content.addView(msg);

        final TextView cancel = BrowserDialogs.glassButton(activity,
                activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
        final TextView confirm = BrowserDialogs.glassButton(activity,
                activity.getString(R.string.passwords_export_csv_confirm), BrowserDialogs.BTN_DANGER);
        content.addView(BrowserDialogs.glassButtonRow(activity, cancel, confirm));

        final Dialog d = BrowserDialogs.createGlassDialog(activity, content, true, 0.92f);
        cancel.setOnClickListener(v -> d.dismiss());
        confirm.setOnClickListener(v -> {
            d.dismiss();
            authenticateAndPrepareCsvExport();
        });
        showTracked(d, null);
    }

    private void authenticateAndPrepareCsvExport() {
        if (host.isAuthInFlight()) return;
        final PasswordVaultCrypto.CryptoResult<Cipher> gateRes =
                repository.getCrypto().initGateCipher();
        if (!gateRes.isOk() || gateRes.value == null) {
            Toast.makeText(activity,
                    PasswordVaultDialogs.statusErrorMessage(activity, gateRes.status),
                    Toast.LENGTH_LONG).show();
            return;
        }
        host.setAuthInFlight(true);
        PasswordAuthHelper.authenticateWithCipher(
                activity,
                gateRes.value,
                activity.getString(R.string.passwords_auth_title),
                activity.getString(R.string.passwords_auth_export_subtitle),
                this::prepareCsvAndLaunchPicker,
                () -> host.setAuthInFlight(false));
    }

    private void prepareCsvAndLaunchPicker(Cipher unlockedCipher) {
        Toast.makeText(activity, R.string.passwords_export_csv_preparing, Toast.LENGTH_SHORT).show();
        ioExecutor.execute(() -> {
            PasswordVaultRepository.ExportBundle bundle = null;
            try {
                final PasswordVaultRepository.VaultResult<PasswordVaultRepository.ExportBundle> exp =
                        repository.exportAllWithGateCipherSync(unlockedCipher);
                if (!exp.isOk() || exp.value == null) {
                    activity.runOnUiThread(() -> {
                        host.setAuthInFlight(false);
                        if (!isGone()) {
                            Toast.makeText(activity,
                                    PasswordVaultDialogs.statusErrorMessage(activity, exp.status),
                                    Toast.LENGTH_LONG).show();
                        }
                    });
                    return;
                }
                bundle = exp.value;
                final int loginCount = bundle.payload.logins.size();
                final int skippedLegacy = bundle.skippedLegacy;
                if (loginCount == 0) {
                    activity.runOnUiThread(() -> {
                        host.setAuthInFlight(false);
                        if (!isGone()) {
                            Toast.makeText(activity, R.string.passwords_export_csv_empty,
                                    Toast.LENGTH_SHORT).show();
                        }
                    });
                    return;
                }
                final byte[] csvBytes = PasswordCsvParser.exportToCsvBytes(bundle.payload);
                activity.runOnUiThread(() -> {
                    if (isGone() || !PasswordAuthHelper.isDeviceSecure(activity)) {
                        host.setAuthInFlight(false);
                        PasswordVaultCrypto.wipe(csvBytes);
                        return;
                    }
                    clearPending();
                    pendingEncryptedBackup = csvBytes;
                    pendingExportIsCsv = true;
                    pendingExportCount = loginCount;
                    pendingExportSkippedLegacy = skippedLegacy;
                    launchCreateFilePicker("text/csv", ".csv", true);
                });
            } finally {
                if (bundle != null) bundle.wipe();
            }
        });
    }

    // ------------------------------------------------------------------
    // Export Encrypted Backup (.sgvault)
    // ------------------------------------------------------------------

    void showExportPassphraseDialog() {
        if (isGone()) return;
        if (!PasswordAuthHelper.isDeviceSecure(activity)) {
            Toast.makeText(activity, R.string.passwords_no_screen_lock_toast, Toast.LENGTH_LONG).show();
            return;
        }
        final LinearLayout content = BrowserDialogs.glassContent(activity);
        content.addView(BrowserDialogs.glassTitle(activity,
                activity.getString(R.string.passwords_export_title)));

        final TextView msg = BrowserDialogs.glassMessage(activity,
                activity.getString(R.string.passwords_export_message));
        msg.setPadding(0, dp(6), 0, dp(10));
        content.addView(msg);

        final int pwdType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;
        final int visType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD;

        final EditText passInput = BrowserDialogs.glassInput(activity,
                activity.getString(R.string.passwords_export_passphrase_hint), pwdType);
        applyNoLearning(passInput);
        content.addView(passInput);

        final EditText confirmInput = BrowserDialogs.glassInput(activity,
                activity.getString(R.string.passwords_export_confirm_hint), pwdType);
        applyNoLearning(confirmInput);
        final LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = dp(8);
        content.addView(confirmInput, clp);

        final boolean[] shown = {false};
        final TextView toggleBtn = BrowserDialogs.glassButton(activity,
                activity.getString(R.string.passwords_export_show), BrowserDialogs.BTN_NEUTRAL);
        final LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(8);
        tlp.gravity = Gravity.END;
        content.addView(toggleBtn, tlp);
        toggleBtn.setOnClickListener(v -> {
            shown[0] = !shown[0];
            final int mode = shown[0] ? visType : pwdType;
            passInput.setInputType(mode);
            confirmInput.setInputType(mode);
            passInput.setSelection(passInput.length());
            confirmInput.setSelection(confirmInput.length());
            toggleBtn.setText(shown[0]
                    ? R.string.passwords_export_hide : R.string.passwords_export_show);
        });

        final TextView cancel = BrowserDialogs.glassButton(activity,
                activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
        final TextView next = BrowserDialogs.glassButton(activity,
                activity.getString(R.string.passwords_export_continue), BrowserDialogs.BTN_PRIMARY);
        content.addView(BrowserDialogs.glassButtonRow(activity, cancel, next));

        final Dialog d = BrowserDialogs.createGlassDialog(activity, content, true, 0.92f);
        final Runnable wipeInputs = () -> {
            clearEditText(passInput);
            clearEditText(confirmInput);
        };
        cancel.setOnClickListener(v -> d.dismiss());
        next.setOnClickListener(v -> {
            final char[] p1 = toChars(passInput);
            final char[] p2 = toChars(confirmInput);
            try {
                if (p1.length < PasswordBackupCrypto.MIN_PASSPHRASE_LENGTH) {
                    Toast.makeText(activity, R.string.passwords_export_passphrase_short,
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                if (!Arrays.equals(p1, p2)) {
                    Toast.makeText(activity, R.string.passwords_export_passphrase_mismatch,
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                final char[] passCopy = p1.clone();
                d.dismiss();
                authenticateAndPrepareExport(passCopy);
            } finally {
                PasswordVaultCrypto.wipe(p1);
                PasswordVaultCrypto.wipe(p2);
            }
        });
        showTracked(d, wipeInputs);
    }

    private void authenticateAndPrepareExport(char[] passphrase) {
        if (host.isAuthInFlight()) {
            PasswordVaultCrypto.wipe(passphrase);
            return;
        }
        final PasswordVaultCrypto.CryptoResult<Cipher> gateRes =
                repository.getCrypto().initGateCipher();
        if (!gateRes.isOk() || gateRes.value == null) {
            PasswordVaultCrypto.wipe(passphrase);
            Toast.makeText(activity,
                    PasswordVaultDialogs.statusErrorMessage(activity, gateRes.status),
                    Toast.LENGTH_LONG).show();
            return;
        }
        host.setAuthInFlight(true);
        PasswordAuthHelper.authenticateWithCipher(
                activity,
                gateRes.value,
                activity.getString(R.string.passwords_auth_title),
                activity.getString(R.string.passwords_auth_export_subtitle),
                unlockedCipher -> encryptBackupAndLaunchPicker(unlockedCipher, passphrase),
                () -> {
                    host.setAuthInFlight(false);
                    PasswordVaultCrypto.wipe(passphrase);
                });
    }

    private void encryptBackupAndLaunchPicker(Cipher unlockedCipher, char[] passphrase) {
        Toast.makeText(activity, R.string.passwords_export_preparing, Toast.LENGTH_SHORT).show();
        ioExecutor.execute(() -> {
            PasswordVaultRepository.ExportBundle bundle = null;
            try {
                final PasswordVaultRepository.VaultResult<PasswordVaultRepository.ExportBundle> exp =
                        repository.exportAllWithGateCipherSync(unlockedCipher);
                if (!exp.isOk() || exp.value == null) {
                    activity.runOnUiThread(() -> {
                        host.setAuthInFlight(false);
                        if (!isGone()) {
                            Toast.makeText(activity,
                                    PasswordVaultDialogs.statusErrorMessage(activity, exp.status),
                                    Toast.LENGTH_LONG).show();
                        }
                    });
                    return;
                }
                bundle = exp.value;
                final int loginCount = bundle.payload.logins.size();
                final int exCount = bundle.payload.exceptions.size();
                final int skippedLegacy = bundle.skippedLegacy;
                if (loginCount == 0 && exCount == 0) {
                    activity.runOnUiThread(() -> {
                        host.setAuthInFlight(false);
                        if (!isGone()) {
                            Toast.makeText(activity, R.string.passwords_export_empty,
                                    Toast.LENGTH_SHORT).show();
                        }
                    });
                    return;
                }
                final PasswordBackupCrypto.BackupResult<byte[]> enc =
                        PasswordBackupCrypto.encryptBackup(bundle.payload, passphrase);
                if (!enc.isOk() || enc.value == null) {
                    activity.runOnUiThread(() -> {
                        host.setAuthInFlight(false);
                        if (!isGone()) {
                            Toast.makeText(activity, R.string.passwords_export_failed,
                                    Toast.LENGTH_LONG).show();
                        }
                    });
                    return;
                }
                activity.runOnUiThread(() -> {
                    if (isGone() || !PasswordAuthHelper.isDeviceSecure(activity)) {
                        host.setAuthInFlight(false);
                        PasswordVaultCrypto.wipe(enc.value);
                        return;
                    }
                    clearPending();
                    pendingEncryptedBackup = enc.value;
                    pendingExportCount = loginCount;
                    pendingExportExceptions = exCount;
                    pendingExportSkippedLegacy = skippedLegacy;
                    launchCreateBackupPicker();
                });
            } finally {
                if (bundle != null) bundle.wipe();
                PasswordVaultCrypto.wipe(passphrase);
            }
        });
    }

    private void launchCreateBackupPicker() {
        launchCreateFilePicker("application/octet-stream", ".sgvault", false);
    }

    private void launchCreateFilePicker(String mimeType, String extension, boolean isCsv) {
        final String date = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
        final Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(mimeType);
        intent.putExtra(Intent.EXTRA_TITLE, "spoongecko-passwords-" + date + extension);
        try {
            host.setAuthInFlight(true);
            activity.startActivityForResult(intent, REQ_EXPORT_BACKUP);
        } catch (RuntimeException e) {
            host.setAuthInFlight(false);
            clearPending();
            Toast.makeText(activity,
                    isCsv ? R.string.passwords_export_csv_failed : R.string.passwords_export_failed,
                    Toast.LENGTH_SHORT).show();
        }
    }

    // ------------------------------------------------------------------
    // Import (Encrypted Backup .sgvault or Universal CSV/TSV)
    // ------------------------------------------------------------------

    void showImportDialog() {
        if (isGone()) return;
        if (!PasswordAuthHelper.isDeviceSecure(activity)) {
            Toast.makeText(activity, R.string.passwords_no_screen_lock_toast, Toast.LENGTH_LONG).show();
            return;
        }
        final LinearLayout content = BrowserDialogs.glassContent(activity);
        content.addView(BrowserDialogs.glassTitle(activity,
                activity.getString(R.string.passwords_import_title)));

        final TextView msg = BrowserDialogs.glassMessage(activity,
                activity.getString(R.string.passwords_import_message));
        msg.setPadding(0, dp(6), 0, dp(10));
        content.addView(msg);

        content.addView(buildDuplicateStrategyRow());

        final TextView cancel = BrowserDialogs.glassButton(activity,
                activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
        final TextView pick = BrowserDialogs.glassButton(activity,
                activity.getString(R.string.passwords_import_choose_file), BrowserDialogs.BTN_PRIMARY);
        content.addView(BrowserDialogs.glassButtonRow(activity, cancel, pick));

        final Dialog d = BrowserDialogs.createGlassDialog(activity, content, true, 0.92f);
        cancel.setOnClickListener(v -> d.dismiss());
        pick.setOnClickListener(v -> {
            d.dismiss();
            launchOpenImportPicker();
        });
        showTracked(d, null);
    }

    private LinearLayout buildDuplicateStrategyRow() {
        final LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        final LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = dp(4);
        row.setLayoutParams(rlp);

        final TextView skipChip = makeStrategyChip(activity.getString(R.string.passwords_import_dup_skip));
        final TextView updateChip = makeStrategyChip(activity.getString(R.string.passwords_import_dup_update));

        final Runnable paint = () -> {
            final boolean skip = selectedStrategy == PasswordVaultRepository.DuplicateStrategy.SKIP;
            skipChip.setBackgroundResource(skip ? R.drawable.bg_chip_selected : R.drawable.bg_chip);
            skipChip.setTextColor(skip ? 0xF5FFFFFF : 0x99FFFFFF);
            updateChip.setBackgroundResource(skip ? R.drawable.bg_chip : R.drawable.bg_chip_selected);
            updateChip.setTextColor(skip ? 0x99FFFFFF : 0xF5FFFFFF);
        };
        skipChip.setOnClickListener(v -> {
            selectedStrategy = PasswordVaultRepository.DuplicateStrategy.SKIP;
            paint.run();
        });
        updateChip.setOnClickListener(v -> {
            selectedStrategy = PasswordVaultRepository.DuplicateStrategy.UPDATE;
            paint.run();
        });
        paint.run();

        final LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, dp(48), 1f);
        lp1.setMarginEnd(dp(6));
        row.addView(skipChip, lp1);
        row.addView(updateChip, new LinearLayout.LayoutParams(0, dp(48), 1f));
        return row;
    }

    private TextView makeStrategyChip(String label) {
        final TextView tv = new TextView(activity);
        tv.setText(label);
        tv.setTextSize(12.5f);
        tv.setGravity(Gravity.CENTER);
        tv.setTypeface(tv.getTypeface(), android.graphics.Typeface.BOLD);
        tv.setClickable(true);
        tv.setFocusable(true);
        tv.setSingleLine(true);
        return tv;
    }

    private void launchOpenImportPicker() {
        final Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        // Use */* so file managers never hide .sgvault, .csv, .tsv, or custom extensions.
        intent.setType("*/*");
        try {
            host.setAuthInFlight(true);
            activity.startActivityForResult(intent, REQ_IMPORT_FILE);
        } catch (RuntimeException e) {
            host.setAuthInFlight(false);
            Toast.makeText(activity, R.string.passwords_import_invalid_file, Toast.LENGTH_SHORT).show();
        }
    }

    // ------------------------------------------------------------------
    // SAF Activity Result Handler
    // ------------------------------------------------------------------

    boolean handleActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != REQ_EXPORT_BACKUP && requestCode != REQ_IMPORT_FILE) {
            return false;
        }
        host.setAuthInFlight(false);
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null
                || !PasswordAuthHelper.isDeviceSecure(activity)) {
            if (requestCode == REQ_EXPORT_BACKUP) clearPending();
            return true;
        }
        final Uri uri = data.getData();
        if (requestCode == REQ_EXPORT_BACKUP) {
            writePendingBackupToUri(uri);
        } else {
            readAndDetectImportFile(uri);
        }
        return true;
    }

    private void writePendingBackupToUri(Uri uri) {
        final byte[] payloadBytes = pendingEncryptedBackup;
        final boolean isCsv = pendingExportIsCsv;
        final int exportedLogins = pendingExportCount;
        final int exportedExceptions = pendingExportExceptions;
        final int skippedLegacy = pendingExportSkippedLegacy;
        pendingEncryptedBackup = null;
        pendingExportIsCsv = false;
        pendingExportCount = 0;
        pendingExportExceptions = 0;
        pendingExportSkippedLegacy = 0;
        if (payloadBytes == null || payloadBytes.length == 0) {
            Toast.makeText(activity,
                    isCsv ? R.string.passwords_export_csv_failed : R.string.passwords_export_failed,
                    Toast.LENGTH_SHORT).show();
            return;
        }
        ioExecutor.execute(() -> {
            boolean ok = false;
            try (OutputStream out = activity.getContentResolver().openOutputStream(uri, "wt")) {
                if (out != null) {
                    out.write(payloadBytes);
                    out.flush();
                    ok = true;
                }
            } catch (Exception ignored) {
            } finally {
                PasswordVaultCrypto.wipe(payloadBytes);
            }
            final boolean success = ok;
            activity.runOnUiThread(() -> {
                if (isGone()) return;
                if (!success) {
                    Toast.makeText(activity,
                            isCsv ? R.string.passwords_export_csv_failed : R.string.passwords_export_failed,
                            Toast.LENGTH_LONG).show();
                } else if (isCsv && skippedLegacy > 0) {
                    Toast.makeText(activity,
                            activity.getString(R.string.passwords_export_csv_done_skipped,
                                    exportedLogins, skippedLegacy),
                            Toast.LENGTH_LONG).show();
                } else if (isCsv) {
                    Toast.makeText(activity,
                            activity.getString(R.string.passwords_export_csv_done,
                                    exportedLogins),
                            Toast.LENGTH_LONG).show();
                } else if (skippedLegacy > 0) {
                    Toast.makeText(activity,
                            activity.getString(R.string.passwords_export_done_skipped,
                                    exportedLogins, skippedLegacy),
                            Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(activity,
                            activity.getString(R.string.passwords_export_done,
                                    exportedLogins, exportedExceptions),
                            Toast.LENGTH_LONG).show();
                }
            });
        });
    }

    private void readAndDetectImportFile(Uri uri) {
        ioExecutor.execute(() -> {
            final byte[] raw = readUriBounded(uri);
            if (raw == null || raw.length == 0) {
                activity.runOnUiThread(() -> {
                    if (!isGone()) {
                        Toast.makeText(activity, R.string.passwords_import_invalid_file,
                                Toast.LENGTH_LONG).show();
                    }
                });
                return;
            }
            if (PasswordBackupCrypto.looksLikeBackupEnvelope(raw)) {
                activity.runOnUiThread(() -> {
                    if (isGone()) {
                        PasswordVaultCrypto.wipe(raw);
                        return;
                    }
                    showDecryptBackupDialog(raw);
                });
                return;
            }
            final PasswordCsvParser.ParseResult parsed = PasswordCsvParser.parseBytes(raw);
            PasswordVaultCrypto.wipe(raw);
            activity.runOnUiThread(() -> {
                if (isGone()) {
                    parsed.wipe();
                    return;
                }
                if (parsed.status == PasswordCsvParser.ParseStatus.NEEDS_MAPPING) {
                    showColumnMappingDialog(parsed.rawTable);
                } else if (parsed.status == PasswordCsvParser.ParseStatus.OK) {
                    showCsvPreviewDialog(parsed);
                } else {
                    parsed.wipe();
                    Toast.makeText(activity, R.string.passwords_import_invalid_file,
                            Toast.LENGTH_LONG).show();
                }
            });
        });
    }

    private byte[] readUriBounded(Uri uri) {
        try (InputStream in = activity.getContentResolver().openInputStream(uri)) {
            if (in == null) return null;
            final ByteArrayOutputStream bos = new ByteArrayOutputStream();
            final byte[] buf = new byte[8192];
            int total = 0;
            int read;
            while ((read = in.read(buf)) != -1) {
                total += read;
                if (total > MAX_READ_BYTES) {
                    PasswordVaultCrypto.wipe(buf);
                    return null;
                }
                bos.write(buf, 0, read);
            }
            PasswordVaultCrypto.wipe(buf);
            return bos.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    private void showDecryptBackupDialog(byte[] backupBytes) {
        final LinearLayout content = BrowserDialogs.glassContent(activity);
        content.addView(BrowserDialogs.glassTitle(activity,
                activity.getString(R.string.passwords_import_decrypt_title)));
        final TextView msg = BrowserDialogs.glassMessage(activity,
                activity.getString(R.string.passwords_import_decrypt_message));
        msg.setPadding(0, dp(6), 0, dp(10));
        content.addView(msg);

        final EditText passInput = BrowserDialogs.glassInput(activity,
                activity.getString(R.string.passwords_import_passphrase_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        applyNoLearning(passInput);
        content.addView(passInput);

        final TextView cancel = BrowserDialogs.glassButton(activity,
                activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
        final TextView unlock = BrowserDialogs.glassButton(activity,
                activity.getString(R.string.passwords_import_unlock_btn), BrowserDialogs.BTN_PRIMARY);
        content.addView(BrowserDialogs.glassButtonRow(activity, cancel, unlock));

        final Dialog d = BrowserDialogs.createGlassDialog(activity, content, true, 0.92f);
        final boolean[] handedOff = {false};
        cancel.setOnClickListener(v -> d.dismiss());
        unlock.setOnClickListener(v -> {
            final char[] pass = toChars(passInput);
            if (pass.length == 0) {
                Toast.makeText(activity, R.string.passwords_import_wrong_passphrase,
                        Toast.LENGTH_SHORT).show();
                return;
            }
            unlock.setEnabled(false);
            ioExecutor.execute(() -> {
                final PasswordBackupCrypto.BackupResult<PasswordBackupCrypto.BackupPayload> res =
                        PasswordBackupCrypto.decryptBackup(backupBytes, pass);
                PasswordVaultCrypto.wipe(pass);
                activity.runOnUiThread(() -> {
                    if (isGone()) {
                        if (res.value != null) res.value.wipe();
                        PasswordVaultCrypto.wipe(backupBytes);
                        return;
                    }
                    unlock.setEnabled(true);
                    if (res.isOk() && res.value != null) {
                        handedOff[0] = true;
                        PasswordVaultCrypto.wipe(backupBytes);
                        d.dismiss();
                        showBackupPreviewDialog(res.value);
                    } else if (res.status == PasswordBackupCrypto.BackupStatus.UNSUPPORTED_VERSION) {
                        Toast.makeText(activity, R.string.passwords_import_unsupported_version,
                                Toast.LENGTH_LONG).show();
                    } else {
                        Toast.makeText(activity, R.string.passwords_import_wrong_passphrase,
                                Toast.LENGTH_LONG).show();
                    }
                });
            });
        });
        showTracked(d, () -> {
            clearEditText(passInput);
            if (!handedOff[0]) PasswordVaultCrypto.wipe(backupBytes);
        });
    }

    private void showBackupPreviewDialog(PasswordBackupCrypto.BackupPayload payload) {
        final int logins = payload.logins.size();
        final int exceptions = payload.exceptions.size();
        if (logins == 0 && exceptions == 0) {
            payload.wipe();
            Toast.makeText(activity, R.string.passwords_import_preview_empty, Toast.LENGTH_LONG).show();
            return;
        }
        final LinearLayout content = BrowserDialogs.glassContent(activity);
        content.addView(BrowserDialogs.glassTitle(activity,
                activity.getString(R.string.passwords_import_preview_title)));
        final TextView msg = BrowserDialogs.glassMessage(activity,
                activity.getString(R.string.passwords_import_preview_backup, logins, exceptions));
        msg.setPadding(0, dp(6), 0, dp(10));
        content.addView(msg);
        content.addView(buildDuplicateStrategyRow());

        final TextView cancel = BrowserDialogs.glassButton(activity,
                activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
        final TextView confirm = BrowserDialogs.glassButton(activity,
                activity.getString(R.string.passwords_import_action_confirm), BrowserDialogs.BTN_PRIMARY);
        content.addView(BrowserDialogs.glassButtonRow(activity, cancel, confirm));

        final Dialog d = BrowserDialogs.createGlassDialog(activity, content, true, 0.92f);
        final boolean[] committed = {false};
        cancel.setOnClickListener(v -> d.dismiss());
        confirm.setOnClickListener(v -> {
            committed[0] = true;
            d.dismiss();
            commitImport(payload.logins, payload.exceptions);
        });
        showTracked(d, () -> {
            if (!committed[0]) payload.wipe();
        });
    }

    private void showCsvPreviewDialog(PasswordCsvParser.ParseResult parsed) {
        final int count = parsed.entries.size();
        final int skipped = parsed.skippedNonLogin + parsed.skippedInvalid;
        if (count == 0) {
            parsed.wipe();
            Toast.makeText(activity, R.string.passwords_import_preview_empty, Toast.LENGTH_LONG).show();
            return;
        }
        final StringBuilder body = new StringBuilder();
        body.append(activity.getString(R.string.passwords_import_preview_csv,
                parsed.detectedFormat, count));
        if (skipped > 0) {
            body.append('\n').append(
                    activity.getString(R.string.passwords_import_preview_skipped, skipped));
        }

        final LinearLayout content = BrowserDialogs.glassContent(activity);
        content.addView(BrowserDialogs.glassTitle(activity,
                activity.getString(R.string.passwords_import_preview_title)));
        final TextView msg = BrowserDialogs.glassMessage(activity, body.toString());
        msg.setPadding(0, dp(6), 0, dp(10));
        content.addView(msg);
        content.addView(buildDuplicateStrategyRow());

        final TextView cancel = BrowserDialogs.glassButton(activity,
                activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
        final TextView confirm = BrowserDialogs.glassButton(activity,
                activity.getString(R.string.passwords_import_action_confirm), BrowserDialogs.BTN_PRIMARY);
        content.addView(BrowserDialogs.glassButtonRow(activity, cancel, confirm));

        final Dialog d = BrowserDialogs.createGlassDialog(activity, content, true, 0.92f);
        final boolean[] committed = {false};
        cancel.setOnClickListener(v -> d.dismiss());
        confirm.setOnClickListener(v -> {
            committed[0] = true;
            final List<PasswordBackupCrypto.BackupEntry> converted =
                    new ArrayList<>(parsed.entries.size());
            for (PasswordCsvParser.ParsedEntry e : parsed.entries) {
                converted.add(new PasswordBackupCrypto.BackupEntry(
                        e.origin, e.formActionOrigin, e.httpRealm, e.username,
                        e.password.clone(), 0L, 0L, 0L, 0));
            }
            parsed.wipe();
            d.dismiss();
            commitImport(converted, new ArrayList<>());
        });
        showTracked(d, () -> {
            if (!committed[0]) parsed.wipe();
        });
    }

    private void showColumnMappingDialog(PasswordCsvParser.RawTable table) {
        final int cols = table.maxColumns();
        final List<String> headers = table.headerRow();
        final List<String> requiredOptions = new ArrayList<>(cols);
        final List<String> optionalOptions = new ArrayList<>(cols + 1);
        optionalOptions.add(activity.getString(R.string.passwords_csv_map_none));
        for (int i = 0; i < cols; i++) {
            final String h = i < headers.size() ? headers.get(i).trim() : "";
            final String label = h.isEmpty()
                    ? activity.getString(R.string.passwords_csv_map_col_label, i + 1)
                    : activity.getString(R.string.passwords_csv_map_col_preview, i + 1,
                            h.length() > 24 ? h.substring(0, 24) + "\u2026" : h);
            requiredOptions.add(label);
            optionalOptions.add(label);
        }

        final LinearLayout content = BrowserDialogs.glassContent(activity);
        content.addView(BrowserDialogs.glassTitle(activity,
                activity.getString(R.string.passwords_csv_map_title)));
        final TextView msg = BrowserDialogs.glassMessage(activity,
                activity.getString(R.string.passwords_csv_map_message));
        msg.setPadding(0, dp(6), 0, dp(8));
        content.addView(msg);

        final Spinner urlSpinner = addSpinnerRow(content,
                activity.getString(R.string.passwords_csv_map_url), requiredOptions, 0);
        final Spinner userSpinner = addSpinnerRow(content,
                activity.getString(R.string.passwords_csv_map_username), optionalOptions,
                cols >= 3 ? 2 : 0);
        final Spinner passSpinner = addSpinnerRow(content,
                activity.getString(R.string.passwords_csv_map_password), requiredOptions,
                Math.min(cols - 1, cols >= 3 ? 2 : 1));
        final Spinner realmSpinner = addSpinnerRow(content,
                activity.getString(R.string.passwords_csv_map_realm), optionalOptions, 0);

        final CheckBox hasHeader = new CheckBox(activity);
        hasHeader.setText(R.string.passwords_csv_map_header_row);
        hasHeader.setTextColor(0xD9FFFFFF);
        hasHeader.setChecked(true);
        hasHeader.setMinHeight(dp(48));
        content.addView(hasHeader);

        final TextView cancel = BrowserDialogs.glassButton(activity,
                activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
        final TextView next = BrowserDialogs.glassButton(activity,
                activity.getString(R.string.passwords_export_continue), BrowserDialogs.BTN_PRIMARY);
        content.addView(BrowserDialogs.glassButtonRow(activity, cancel, next));

        final Dialog d = BrowserDialogs.createGlassDialog(activity, content, true, 0.92f);
        final boolean[] mapped = {false};
        cancel.setOnClickListener(v -> d.dismiss());
        next.setOnClickListener(v -> {
            final int urlCol = urlSpinner.getSelectedItemPosition();
            final int passCol = passSpinner.getSelectedItemPosition();
            if (urlCol == passCol) {
                Toast.makeText(activity, R.string.passwords_csv_map_same_col,
                        Toast.LENGTH_SHORT).show();
                return;
            }
            final int userCol = userSpinner.getSelectedItemPosition() - 1;
            final int realmCol = realmSpinner.getSelectedItemPosition() - 1;
            final PasswordCsvParser.ParseResult parsed = PasswordCsvParser.parseWithMapping(
                    table, urlCol, userCol, passCol, realmCol, hasHeader.isChecked());
            table.wipe();
            mapped[0] = true;
            d.dismiss();
            showCsvPreviewDialog(parsed);
        });
        showTracked(d, () -> {
            if (!mapped[0]) table.wipe();
        });
    }

    private Spinner addSpinnerRow(
            LinearLayout parent, String label, List<String> options, int defaultIndex) {
        final TextView tv = new TextView(activity);
        tv.setText(label);
        tv.setTextColor(0x99FFFFFF);
        tv.setTextSize(11.5f);
        tv.setPadding(0, dp(6), 0, dp(2));
        parent.addView(tv);

        final Spinner spinner = new Spinner(activity);
        final ArrayAdapter<String> adapter = new ArrayAdapter<>(
                activity, android.R.layout.simple_spinner_item, options);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
        spinner.setBackgroundResource(R.drawable.bg_glass_input);
        spinner.setMinimumHeight(dp(48));
        spinner.setPadding(dp(8), 0, dp(8), 0);
        if (defaultIndex >= 0 && defaultIndex < options.size()) {
            spinner.setSelection(defaultIndex);
        }
        parent.addView(spinner);
        return spinner;
    }

    private void commitImport(
            List<PasswordBackupCrypto.BackupEntry> entries,
            List<PasswordBackupCrypto.BackupException> exceptions) {
        Toast.makeText(activity, R.string.passwords_import_working, Toast.LENGTH_SHORT).show();
        final PasswordVaultRepository.DuplicateStrategy strategy = selectedStrategy;
        repository.importEntriesAsync(entries, exceptions, strategy, res -> activity.runOnUiThread(() -> {
            if (isGone()) return;
            if (!res.isOk() || res.value == null) {
                Toast.makeText(activity,
                        PasswordVaultDialogs.statusErrorMessage(activity, res.status),
                        Toast.LENGTH_LONG).show();
                return;
            }
            final PasswordVaultRepository.ImportSummary s = res.value;
            if (s.exceptionsAdded > 0) {
                Toast.makeText(activity,
                        activity.getString(R.string.passwords_import_done_exceptions,
                                s.imported, s.updated, s.skipped + s.failed, s.exceptionsAdded),
                        Toast.LENGTH_LONG).show();
            } else {
                Toast.makeText(activity,
                        activity.getString(R.string.passwords_import_done,
                                s.imported, s.updated, s.skipped + s.failed),
                        Toast.LENGTH_LONG).show();
            }
            host.reload();
        }));
    }
}
