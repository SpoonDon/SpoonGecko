package com.spoongecko.browser;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Typeface;
import android.os.Build;
import android.os.PersistableBundle;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Screenshot-protected glass dialogs for viewing, copying, adding, editing, and
 * deleting entries inside {@link PasswordsActivity}.
 *
 * All decryption operations require a fresh biometric/device-credential check via
 * {@link PasswordAuthHelper}. Decrypted char buffers are wiped as soon as dialogs
 * close or the activity pauses. No password generator is included.
 */
final class PasswordVaultDialogs {

    interface Host {
        void trackDialog(Dialog dialog, Runnable onSensitiveHide);
        void untrackDialog(Dialog dialog);
        void reload();
    }

    private final Activity activity;
    private final PasswordVaultRepository repository;
    private final Host host;

    PasswordVaultDialogs(Activity activity, PasswordVaultRepository repository, Host host) {
        this.activity = activity;
        this.repository = repository;
        this.host = host;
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

    static void copyToClipboard(Context ctx, String label, CharSequence value, boolean sensitive) {
        if (ctx == null || value == null) return;
        final ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) return;
        final ClipData clip = ClipData.newPlainText(label, value);
        if (sensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            final PersistableBundle extras = new PersistableBundle();
            extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
            clip.getDescription().setExtras(extras);
        }
        cm.setPrimaryClip(clip);
    }

    static String statusErrorMessage(Context ctx, PasswordVaultCrypto.VaultStatus status) {
        if (status == null) return ctx.getString(R.string.passwords_error_generic);
        switch (status) {
            case DEVICE_NOT_SECURE:
                return ctx.getString(R.string.passwords_no_screen_lock_toast);
            case AUTH_REQUIRED:
                return ctx.getString(R.string.passwords_auth_failed);
            case KEY_INVALIDATED:
                return ctx.getString(R.string.passwords_error_key_invalidated);
            case TAMPERED:
                return ctx.getString(R.string.passwords_error_tampered);
            case INVALID_INPUT:
                return ctx.getString(R.string.passwords_duplicate_login);
            default:
                return ctx.getString(R.string.passwords_error_generic);
        }
    }

    void showDetailDialog(LoginDao.LoginSummary summary) {
        if (isGone() || summary == null) return;
        final LinearLayout content = BrowserDialogs.glassContent(activity);
        content.addView(BrowserDialogs.glassTitle(activity, summary.origin));

        // Site row
        addDetailLabel(content, activity.getString(R.string.passwords_detail_site));
        content.addView(makeReadonlyValue(summary.origin, false));

        // Username row (visible per requirement)
        addDetailLabel(content, activity.getString(R.string.passwords_detail_username));
        final String displayUser = summary.username.isEmpty()
                ? activity.getString(R.string.passwords_no_username) : summary.username;
        content.addView(makeReadonlyValue(displayUser, summary.username.isEmpty()));

        // Password row (always starts masked)
        addDetailLabel(content, activity.getString(R.string.passwords_detail_password));
        final TextView passView = makeReadonlyValue("\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022", false);
        passView.setTypeface(Typeface.MONOSPACE);
        content.addView(passView);

        final char[][] revealedHolder = {null};
        final boolean[] isRevealed = {false};

        final Runnable wipeRevealed = () -> {
            isRevealed[0] = false;
            if (revealedHolder[0] != null) {
                PasswordVaultCrypto.wipe(revealedHolder[0]);
                revealedHolder[0] = null;
            }
            passView.setText("\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022");
        };

        // Action row 1: Reveal/Hide | Copy user | Copy password
        final LinearLayout toolsRow = new LinearLayout(activity);
        toolsRow.setOrientation(LinearLayout.HORIZONTAL);
        final LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(12);

        final TextView revealBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.passwords_action_reveal), BrowserDialogs.BTN_PRIMARY);
        final TextView copyUserBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.passwords_action_copy_user), BrowserDialogs.BTN_NEUTRAL);
        final TextView copyPassBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.passwords_action_copy_pass), BrowserDialogs.BTN_NEUTRAL);

        toolsRow.addView(revealBtn, weightedBtnParams(0, 4));
        if (!summary.username.isEmpty()) {
            toolsRow.addView(copyUserBtn, weightedBtnParams(4, 4));
        }
        toolsRow.addView(copyPassBtn, weightedBtnParams(4, 0));
        content.addView(toolsRow, tlp);

        // Action row 2: Delete | Edit | Close
        final LinearLayout bottomRow = new LinearLayout(activity);
        bottomRow.setOrientation(LinearLayout.HORIZONTAL);
        final LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(8);

        final TextView deleteBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_delete), BrowserDialogs.BTN_DANGER);
        final TextView editBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.passwords_action_edit), BrowserDialogs.BTN_NEUTRAL);
        final TextView closeBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_close), BrowserDialogs.BTN_NEUTRAL);

        bottomRow.addView(deleteBtn, weightedBtnParams(0, 4));
        bottomRow.addView(editBtn, weightedBtnParams(4, 4));
        bottomRow.addView(closeBtn, weightedBtnParams(4, 0));
        content.addView(bottomRow, blp);

        final Dialog d = BrowserDialogs.createGlassDialog(activity, content, true, 0.92f);
        secureWindow(d);
        final Runnable hideAndWipe = () -> {
            wipeRevealed.run();
            revealBtn.setText(R.string.passwords_action_reveal);
        };
        host.trackDialog(d, hideAndWipe);
        d.setOnDismissListener(x -> {
            hideAndWipe.run();
            host.untrackDialog(d);
        });

        revealBtn.setOnClickListener(v -> {
            if (isRevealed[0]) {
                hideAndWipe.run();
                return;
            }
            authenticateAndDecrypt(summary.id, R.string.passwords_auth_reveal_subtitle, login -> {
                if (isGone() || !d.isShowing()) {
                    login.wipe();
                    return;
                }
                wipeRevealed.run();
                revealedHolder[0] = login.password.clone();
                login.wipe();
                isRevealed[0] = true;
                passView.setText(new String(revealedHolder[0]));
                revealBtn.setText(R.string.passwords_action_hide);
            });
        });

        copyUserBtn.setOnClickListener(v -> {
            copyToClipboard(activity, "username", summary.username, false);
            Toast.makeText(activity, R.string.passwords_copied_username, Toast.LENGTH_SHORT).show();
        });

        copyPassBtn.setOnClickListener(v -> {
            if (isRevealed[0] && revealedHolder[0] != null) {
                copyToClipboard(activity, "password", new String(revealedHolder[0]), true);
                Toast.makeText(activity, R.string.passwords_copied_password, Toast.LENGTH_SHORT).show();
                return;
            }
            authenticateAndDecrypt(summary.id, R.string.passwords_auth_copy_subtitle, login -> {
                try {
                    copyToClipboard(activity, "password", new String(login.password), true);
                    Toast.makeText(activity, R.string.passwords_copied_password, Toast.LENGTH_SHORT).show();
                } finally {
                    login.wipe();
                }
            });
        });

        editBtn.setOnClickListener(v -> authenticateAndDecrypt(summary.id, R.string.passwords_auth_edit_subtitle, login -> {
            d.dismiss();
            showAddEditDialog(summary, login);
        }));

        deleteBtn.setOnClickListener(v -> {
            final Dialog confirm = BrowserDialogs.showGlassMessageDialog(
                    activity,
                    activity.getString(R.string.passwords_delete_title),
                    activity.getString(R.string.passwords_delete_message, summary.origin),
                    activity.getString(R.string.action_delete),
                    BrowserDialogs.BTN_DANGER,
                    () -> {
                        d.dismiss();
                        repository.deleteByIdAsync(summary.id, () -> activity.runOnUiThread(() -> {
                            if (isGone()) return;
                            Toast.makeText(activity, R.string.passwords_deleted_toast, Toast.LENGTH_SHORT).show();
                            host.reload();
                        }));
                    },
                    activity.getString(R.string.action_cancel),
                    null,
                    null);
            secureWindow(confirm);
        });

        closeBtn.setOnClickListener(v -> d.dismiss());
        d.show();
    }

    void showAddDialog() {
        if (isGone()) return;
        if (!PasswordAuthHelper.isDeviceSecure(activity)) {
            Toast.makeText(activity, R.string.passwords_no_screen_lock_toast, Toast.LENGTH_LONG).show();
            return;
        }
        showAddEditDialog(null, null);
    }

    private void showAddEditDialog(LoginDao.LoginSummary existingSummary,
                                   PasswordVaultRepository.DecryptedLogin existingDecrypted) {
        if (isGone()) {
            if (existingDecrypted != null) existingDecrypted.wipe();
            return;
        }
        final boolean isEdit = existingSummary != null && existingDecrypted != null;

        final LinearLayout content = BrowserDialogs.glassContent(activity);
        content.addView(BrowserDialogs.glassTitle(activity, activity.getString(
                isEdit ? R.string.passwords_edit_title : R.string.passwords_add_title)));

        final EditText siteInput = BrowserDialogs.glassInput(
                activity, activity.getString(R.string.passwords_site_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        applyNoLearning(siteInput);
        if (isEdit) siteInput.setText(existingSummary.origin);
        content.addView(siteInput, spacedInputParams(12));

        final EditText userInput = BrowserDialogs.glassInput(
                activity, activity.getString(R.string.passwords_username_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        applyNoLearning(userInput);
        if (isEdit) userInput.setText(existingSummary.username);
        content.addView(userInput, spacedInputParams(8));

        final EditText passInput = BrowserDialogs.glassInput(
                activity, activity.getString(R.string.passwords_password_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        applyNoLearning(passInput);
        if (isEdit) {
            passInput.setText(new String(existingDecrypted.password));
            existingDecrypted.wipe();
        }
        content.addView(passInput, spacedInputParams(8));

        final TextView cancelBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
        final TextView saveBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.prompt_login_save_action), BrowserDialogs.BTN_PRIMARY);
        content.addView(BrowserDialogs.glassButtonRow(activity, cancelBtn, saveBtn));

        final Dialog d = BrowserDialogs.createGlassDialog(activity, content, true, 0.9f);
        secureWindow(d);
        final Runnable clearField = () -> passInput.setText("");
        host.trackDialog(d, clearField);
        d.setOnDismissListener(x -> {
            clearField.run();
            host.untrackDialog(d);
        });

        cancelBtn.setOnClickListener(v -> d.dismiss());
        saveBtn.setOnClickListener(v -> {
            if (!PasswordAuthHelper.isDeviceSecure(activity)) {
                Toast.makeText(activity, R.string.passwords_no_screen_lock_toast, Toast.LENGTH_LONG).show();
                return;
            }
            final String rawSite = siteInput.getText().toString().trim();
            final String normalized = LoginOrigin.normalizeOrigin(rawSite);
            if (normalized.isEmpty()) {
                Toast.makeText(activity, R.string.passwords_invalid_origin, Toast.LENGTH_SHORT).show();
                return;
            }
            final String rawUser = userInput.getText().toString();
            final int passLen = passInput.getText().length();
            if (passLen == 0) {
                Toast.makeText(activity, R.string.passwords_empty_password, Toast.LENGTH_SHORT).show();
                return;
            }
            final char[] passChars = new char[passLen];
            passInput.getText().getChars(0, passLen, passChars, 0);
            repository.prepareEncryptCipherAsync(cipherRes -> activity.runOnUiThread(() -> {
                if (isGone()) {
                    PasswordVaultCrypto.wipe(passChars);
                    return;
                }
                if (!cipherRes.isOk() || cipherRes.value == null) {
                    PasswordVaultCrypto.wipe(passChars);
                    Toast.makeText(activity, statusErrorMessage(activity, cipherRes.status), Toast.LENGTH_LONG).show();
                    return;
                }
                PasswordAuthHelper.authenticateWithCipher(
                        activity,
                        cipherRes.value,
                        activity.getString(R.string.passwords_auth_title),
                        activity.getString(R.string.passwords_auth_save_subtitle),
                        unlockedCipher -> {
                            try {
                                if (isEdit) {
                                    repository.updateByIdWithCipherAsync(
                                            unlockedCipher, existingSummary.id, normalized,
                                            existingSummary.formActionOrigin, existingSummary.httpRealm,
                                            rawUser, passChars,
                                            res -> activity.runOnUiThread(() -> {
                                                if (isGone()) return;
                                                if (res.isOk()) {
                                                    d.dismiss();
                                                    Toast.makeText(activity, R.string.passwords_updated_toast, Toast.LENGTH_SHORT).show();
                                                    host.reload();
                                                } else {
                                                    Toast.makeText(activity, statusErrorMessage(activity, res.status), Toast.LENGTH_LONG).show();
                                                }
                                            }));
                                } else {
                                    repository.saveOrUpdateWithCipherAsync(
                                            unlockedCipher, normalized, null, null,
                                            rawUser, passChars, false,
                                            res -> activity.runOnUiThread(() -> {
                                                if (isGone()) return;
                                                if (res.isOk()) {
                                                    d.dismiss();
                                                    Toast.makeText(activity, R.string.passwords_saved_toast, Toast.LENGTH_SHORT).show();
                                                    host.reload();
                                                } else {
                                                    Toast.makeText(activity, statusErrorMessage(activity, res.status), Toast.LENGTH_LONG).show();
                                                }
                                            }));
                                }
                            } finally {
                                PasswordVaultCrypto.wipe(passChars);
                            }
                        },
                        () -> {
                            PasswordVaultCrypto.wipe(passChars);
                            if (!isGone()) {
                                Toast.makeText(activity, R.string.passwords_auth_failed, Toast.LENGTH_SHORT).show();
                            }
                        });
            }));
        });
        d.show();
    }

    void showAddExceptionDialog() {
        if (isGone()) return;
        final LinearLayout content = BrowserDialogs.glassContent(activity);
        content.addView(BrowserDialogs.glassTitle(activity, activity.getString(R.string.passwords_exception_add_title)));

        final EditText siteInput = BrowserDialogs.glassInput(
                activity, activity.getString(R.string.passwords_site_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        applyNoLearning(siteInput);
        content.addView(siteInput, spacedInputParams(12));

        final TextView cancelBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
        final TextView addBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_set), BrowserDialogs.BTN_PRIMARY);
        content.addView(BrowserDialogs.glassButtonRow(activity, cancelBtn, addBtn));

        final Dialog d = BrowserDialogs.createGlassDialog(activity, content, true, 0.9f);
        host.trackDialog(d, null);
        d.setOnDismissListener(x -> host.untrackDialog(d));

        cancelBtn.setOnClickListener(v -> d.dismiss());
        addBtn.setOnClickListener(v -> {
            final String origin = LoginOrigin.normalizeExceptionOrigin(siteInput.getText().toString().trim());
            if (origin.isEmpty()) {
                Toast.makeText(activity, R.string.passwords_invalid_origin, Toast.LENGTH_SHORT).show();
                return;
            }
            repository.addExceptionAsync(origin, res -> activity.runOnUiThread(() -> {
                if (isGone()) return;
                d.dismiss();
                Toast.makeText(activity, R.string.passwords_exception_added_toast, Toast.LENGTH_SHORT).show();
                host.reload();
            }));
        });
        d.show();
    }

    void showClearVaultDialog() {
        if (isGone()) return;
        final Dialog d = BrowserDialogs.showGlassMessageDialog(
                activity,
                activity.getString(R.string.passwords_clear_all_title),
                activity.getString(R.string.passwords_clear_all_message),
                activity.getString(R.string.action_delete),
                BrowserDialogs.BTN_DANGER,
                () -> repository.clearAllAsync(res -> activity.runOnUiThread(() -> {
                    if (isGone()) return;
                    Toast.makeText(activity, R.string.passwords_cleared_toast, Toast.LENGTH_SHORT).show();
                    host.reload();
                })),
                activity.getString(R.string.action_cancel),
                null,
                null);
        host.trackDialog(d, null);
    }

    private void authenticateAndDecrypt(long loginId, int subtitleRes,
                                        java.util.function.Consumer<PasswordVaultRepository.DecryptedLogin> onSuccess) {
        if (!PasswordAuthHelper.isDeviceSecure(activity)) {
            Toast.makeText(activity, R.string.passwords_no_screen_lock_toast, Toast.LENGTH_LONG).show();
            return;
        }
        repository.prepareDecryptCipherAsync(loginId, reqRes -> activity.runOnUiThread(() -> {
            if (isGone()) return;
            if (!reqRes.isOk() || reqRes.value == null) {
                Toast.makeText(activity, statusErrorMessage(activity, reqRes.status), Toast.LENGTH_LONG).show();
                return;
            }
            final PasswordVaultRepository.DecryptRequest req = reqRes.value;
            PasswordAuthHelper.authenticateWithCipher(
                    activity,
                    req.cipher,
                    activity.getString(R.string.passwords_auth_title),
                    activity.getString(subtitleRes),
                    unlockedCipher -> repository.decryptWithCipherAsync(
                            unlockedCipher, req.row,
                            res -> activity.runOnUiThread(() -> {
                                if (isGone()) {
                                    if (res.isOk() && res.value != null) res.value.wipe();
                                    return;
                                }
                                if (!res.isOk() || res.value == null) {
                                    Toast.makeText(activity, statusErrorMessage(activity, res.status), Toast.LENGTH_LONG).show();
                                    return;
                                }
                                onSuccess.accept(res.value);
                            })),
                    () -> {
                        if (!isGone()) {
                            Toast.makeText(activity, R.string.passwords_auth_failed, Toast.LENGTH_SHORT).show();
                        }
                    });
        }));
    }

    private void addDetailLabel(LinearLayout parent, String label) {
        final TextView tv = new TextView(activity);
        tv.setText(label);
        tv.setTextColor(0x99FFFFFF);
        tv.setTextSize(11.5f);
        tv.setTypeface(null, Typeface.BOLD);
        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        parent.addView(tv, lp);
    }

    private TextView makeReadonlyValue(String value, boolean muted) {
        final TextView tv = new TextView(activity);
        tv.setText(value);
        tv.setTextColor(muted ? 0x66FFFFFF : 0xF5FFFFFF);
        tv.setTextSize(14f);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setGravity(Gravity.CENTER_VERTICAL);
        tv.setPadding(dp(10), dp(8), dp(10), dp(8));
        tv.setBackgroundResource(R.drawable.bg_glass_input);
        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(4);
        tv.setLayoutParams(lp);
        return tv;
    }

    private LinearLayout.LayoutParams spacedInputParams(int topDp) {
        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(topDp);
        return lp;
    }

    private LinearLayout.LayoutParams weightedBtnParams(int startDp, int endDp) {
        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        lp.setMarginStart(dp(startDp));
        lp.setMarginEnd(dp(endDp));
        return lp;
    }
}
