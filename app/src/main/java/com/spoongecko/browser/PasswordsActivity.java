package com.spoongecko.browser;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Settings-only Password Manager screen protected by FLAG_SECURE and a hardware-backed
 * {@link android.hardware.biometrics.BiometricPrompt.CryptoObject} lock gate.
 *
 * Viewing or managing saved logins, exceptions, and toggles requires unlocking the vault.
 * Individual password reveals, copies, and edits additionally require per-entry RSA private-key
 * decryption via BiometricPrompt.CryptoObject. Leaving the screen locks the vault again.
 */
public class PasswordsActivity extends Activity {

    private static final class TrackedDialog {
        final Dialog dialog;
        final Runnable onHide;

        TrackedDialog(Dialog dialog, Runnable onHide) {
            this.dialog = dialog;
            this.onHide = onHide;
        }
    }

    private View lockedOverlay;
    private View contentContainer;
    private View togglesSection;
    private View clearAllButton;
    private View addButton;
    private TextView lockedMessage;
    private TextView lockedInsecureBanner;
    private View unlockButton;
    private View lockedClearButton;
    private TextView headerSummary;
    private TextView insecureBanner;
    private Switch switchSave;
    private Switch switchAutofill;
    private TextView tabSaved;
    private TextView tabExceptions;
    private EditText searchInput;
    private ListView listView;
    private TextView emptyView;

    private PasswordVaultRepository repository;
    private PasswordVaultDialogs dialogs;
    private PasswordImportExportDialogs importExportDialogs;
    private final List<TrackedDialog> activeDialogs = new ArrayList<>();

    private final List<LoginDao.LoginSummary> allSummaries = new ArrayList<>();
    private final List<LoginDao.LoginSummary> visibleSummaries = new ArrayList<>();
    private final List<LoginExceptionEntity> allExceptions = new ArrayList<>();
    private final List<LoginExceptionEntity> visibleExceptions = new ArrayList<>();

    private boolean showingExceptions = false;
    private boolean vaultUnlocked = false;
    private boolean authInFlight = false;
    private boolean promptedThisResume = false;
    private BaseAdapter savedAdapter;
    private BaseAdapter exceptionsAdapter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Block screenshots, screen recordings, and Recents thumbnails of the password vault.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        setContentView(R.layout.activity_passwords);

        final View root = findViewById(R.id.passwords_root);
        if (root != null) {
            root.setBackground(new SettingsBackdropDrawable());
        }
        DialogFit.capContentWidth(findViewById(R.id.passwords_content), 640, 12);
        DialogFit.capContentWidth(findViewById(R.id.passwords_locked_overlay), 520, 16);

        repository = PasswordVaultRepository.getInstance(this);
        final PasswordVaultDialogs.Host dialogHost = new PasswordVaultDialogs.Host() {
            @Override public void trackDialog(Dialog dialog, Runnable onSensitiveHide) {
                activeDialogs.add(new TrackedDialog(dialog, onSensitiveHide));
            }
            @Override public void untrackDialog(Dialog dialog) {
                activeDialogs.removeIf(t -> t.dialog == dialog);
            }
            @Override public void setAuthInFlight(boolean inFlight) {
                authInFlight = inFlight;
            }
            @Override public boolean isAuthInFlight() {
                return authInFlight;
            }
            @Override public void reload() {
                if (vaultUnlocked) {
                    loadVaultData();
                } else {
                    applyLockUi();
                }
            }
        };
        dialogs = new PasswordVaultDialogs(this, repository, dialogHost);
        importExportDialogs = new PasswordImportExportDialogs(this, repository, dialogHost);

        lockedOverlay = findViewById(R.id.passwords_locked_overlay);
        contentContainer = findViewById(R.id.passwords_content);
        togglesSection = findViewById(R.id.passwords_toggles_section);
        clearAllButton = findViewById(R.id.btn_passwords_clear_all);
        addButton = findViewById(R.id.btn_passwords_add);
        lockedMessage = findViewById(R.id.passwords_locked_message);
        lockedInsecureBanner = findViewById(R.id.passwords_locked_insecure_banner);
        unlockButton = findViewById(R.id.btn_passwords_unlock);
        lockedClearButton = findViewById(R.id.btn_passwords_locked_clear);
        headerSummary = findViewById(R.id.passwords_header_summary);
        insecureBanner = findViewById(R.id.passwords_insecure_banner);
        switchSave = findViewById(R.id.switch_password_save);
        switchAutofill = findViewById(R.id.switch_password_autofill);
        tabSaved = findViewById(R.id.tab_passwords_saved);
        tabExceptions = findViewById(R.id.tab_passwords_exceptions);
        searchInput = findViewById(R.id.passwords_search);
        listView = findViewById(R.id.passwords_list);
        emptyView = findViewById(R.id.passwords_empty);

        if (root != null) {
            applyInsetsAndKeyboardLayout(root);
        }

        findViewById(R.id.btn_passwords_back).setOnClickListener(v -> finish());
        addButton.setOnClickListener(v -> {
            if (!vaultUnlocked) return;
            if (showingExceptions) {
                dialogs.showAddExceptionDialog();
            } else {
                dialogs.showAddDialog();
            }
        });
        findViewById(R.id.btn_passwords_clear_all).setOnClickListener(v -> {
            if (vaultUnlocked) dialogs.showClearVaultDialog();
        });
        findViewById(R.id.btn_passwords_import).setOnClickListener(v -> {
            if (vaultUnlocked) importExportDialogs.showImportDialog();
        });
        findViewById(R.id.btn_passwords_export).setOnClickListener(v -> {
            if (vaultUnlocked) importExportDialogs.showExportPassphraseDialog();
        });
        unlockButton.setOnClickListener(v -> requestVaultUnlock());
        lockedClearButton.setOnClickListener(v -> dialogs.showClearVaultDialog());

        wireSwitchRow(R.id.row_password_save, switchSave, this::onSaveToggled);
        wireSwitchRow(R.id.row_password_autofill, switchAutofill, this::onAutofillToggled);

        tabSaved.setOnClickListener(v -> switchTab(false));
        tabExceptions.setOnClickListener(v -> switchTab(true));

        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                if (vaultUnlocked) applyFilterAndRender();
            }
        });

        initAdapters();
        listView.setAdapter(savedAdapter);
        listView.setOnItemClickListener((parent, view, position, id) -> {
            if (vaultUnlocked && !showingExceptions && position >= 0 && position < visibleSummaries.size()) {
                dialogs.showDetailDialog(visibleSummaries.get(position));
            }
        });

        applyLockUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (vaultUnlocked) {
            if (!PasswordAuthHelper.isDeviceSecure(this)) {
                lockVault();
                return;
            }
            applyLockUi();
            refreshToggles();
            loadVaultData();
        } else {
            applyLockUi();
            if (PasswordAuthHelper.isDeviceSecure(this) && !authInFlight && !promptedThisResume) {
                promptedThisResume = true;
                requestVaultUnlock();
            }
        }
    }

    @Override
    protected void onPause() {
        // Ensure no revealed or editable password lingers when switching apps.
        if (!authInFlight) {
            dismissAllDialogs();
        }
        super.onPause();
    }

    @Override
    protected void onStop() {
        if (!authInFlight) {
            lockVault();
        }
        super.onStop();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (importExportDialogs != null) {
            importExportDialogs.handleActivityResult(requestCode, resultCode, data);
        }
    }

    @Override
    protected void onDestroy() {
        dismissAllDialogs();
        if (importExportDialogs != null) {
            importExportDialogs.shutdown();
        }
        clearInMemoryLists();
        super.onDestroy();
    }

    private void requestVaultUnlock() {
        if (authInFlight || isFinishing() || isDestroyed()) return;
        if (!PasswordAuthHelper.isDeviceSecure(this)) {
            Toast.makeText(this, R.string.passwords_no_screen_lock_toast, Toast.LENGTH_LONG).show();
            applyLockUi();
            return;
        }
        authInFlight = true;
        PasswordAuthHelper.authenticateGate(
                this,
                repository.getCrypto(),
                getString(R.string.passwords_auth_title),
                getString(R.string.passwords_auth_manage_subtitle),
                () -> {
                    authInFlight = false;
                    if (isFinishing() || isDestroyed()) return;
                    vaultUnlocked = true;
                    applyLockUi();
                    refreshToggles();
                    loadVaultData();
                },
                () -> {
                    authInFlight = false;
                    if (isFinishing() || isDestroyed()) return;
                    applyLockUi();
                });
    }

    private void lockVault() {
        vaultUnlocked = false;
        promptedThisResume = false;
        if (importExportDialogs != null) {
            importExportDialogs.clearPending();
        }
        dismissAllDialogs();
        if (searchInput != null && searchInput.getText() != null) {
            searchInput.getText().clear();
        }
        clearInMemoryLists();
        applyLockUi();
    }

    private void clearInMemoryLists() {
        allSummaries.clear();
        visibleSummaries.clear();
        allExceptions.clear();
        visibleExceptions.clear();
        if (savedAdapter != null) savedAdapter.notifyDataSetChanged();
        if (exceptionsAdapter != null) exceptionsAdapter.notifyDataSetChanged();
    }

    private void applyLockUi() {
        final boolean secure = PasswordAuthHelper.isDeviceSecure(this);
        if (vaultUnlocked && secure) {
            lockedOverlay.setVisibility(View.GONE);
            contentContainer.setVisibility(View.VISIBLE);
            addButton.setVisibility(View.VISIBLE);
            updateHeaderSummary();
        } else {
            contentContainer.setVisibility(View.GONE);
            addButton.setVisibility(View.INVISIBLE);
            lockedOverlay.setVisibility(View.VISIBLE);
            lockedInsecureBanner.setVisibility(secure ? View.GONE : View.VISIBLE);
            unlockButton.setVisibility(secure ? View.VISIBLE : View.GONE);
            lockedClearButton.setVisibility(secure ? View.GONE : View.VISIBLE);
            lockedMessage.setText(secure
                    ? R.string.passwords_locked_message
                    : R.string.passwords_locked_no_screen_lock);
            headerSummary.setText(R.string.passwords_summary_header_locked);
        }
    }

    private void dismissAllDialogs() {
        for (TrackedDialog td : new ArrayList<>(activeDialogs)) {
            if (td.onHide != null) td.onHide.run();
            try {
                if (td.dialog.isShowing()) td.dialog.dismiss();
            } catch (Exception ignored) {}
        }
        activeDialogs.clear();
    }

    private void wireSwitchRow(int rowId, Switch sw, Consumer<Boolean> onChanged) {
        findViewById(rowId).setOnClickListener(v -> sw.toggle());
        sw.setOnCheckedChangeListener((btn, isChecked) -> {
            onChanged.accept(isChecked);
            refreshToggles();
        });
    }

    private void setSwitchSilently(Switch sw, boolean checked, Consumer<Boolean> onChanged) {
        sw.setOnCheckedChangeListener(null);
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener((btn, isChecked) -> {
            onChanged.accept(isChecked);
            refreshToggles();
        });
    }

    private void onSaveToggled(boolean enabled) {
        if (!vaultUnlocked) return;
        if (enabled && !PasswordAuthHelper.isDeviceSecure(this)) {
            Toast.makeText(this, R.string.passwords_no_screen_lock_toast, Toast.LENGTH_LONG).show();
            return;
        }
        BrowserSettings.setPasswordSaveEnabled(this, enabled);
    }

    private void onAutofillToggled(boolean enabled) {
        if (!vaultUnlocked) return;
        if (enabled && !PasswordAuthHelper.isDeviceSecure(this)) {
            Toast.makeText(this, R.string.passwords_no_screen_lock_toast, Toast.LENGTH_LONG).show();
            return;
        }
        BrowserSettings.setPasswordAutofillEnabled(this, enabled);
    }

    private void refreshToggles() {
        final boolean secure = PasswordAuthHelper.isDeviceSecure(this);
        insecureBanner.setVisibility(secure ? View.GONE : View.VISIBLE);
        setSwitchSilently(switchSave, BrowserSettings.isPasswordSaveEnabled(this), this::onSaveToggled);
        setSwitchSilently(switchAutofill, BrowserSettings.isPasswordAutofillEnabled(this), this::onAutofillToggled);
    }

    private void switchTab(boolean exceptions) {
        if (!vaultUnlocked || showingExceptions == exceptions) return;
        showingExceptions = exceptions;
        tabSaved.setBackgroundResource(exceptions ? R.drawable.bg_chip : R.drawable.bg_chip_selected);
        tabSaved.setTextColor(exceptions ? 0x99FFFFFF : 0xF5FFFFFF);
        tabExceptions.setBackgroundResource(exceptions ? R.drawable.bg_chip_selected : R.drawable.bg_chip);
        tabExceptions.setTextColor(exceptions ? 0xF5FFFFFF : 0x99FFFFFF);
        searchInput.setHint(exceptions
                ? R.string.passwords_search_exceptions_hint
                : R.string.passwords_search_saved_hint);
        listView.setAdapter(exceptions ? exceptionsAdapter : savedAdapter);
        applyFilterAndRender();
    }

    private void loadVaultData() {
        if (!vaultUnlocked) return;
        repository.listSummariesAsync(res -> runOnUiThread(() -> {
            if (!vaultUnlocked || isFinishing() || isDestroyed()) return;
            allSummaries.clear();
            if (res.isOk() && res.value != null) {
                allSummaries.addAll(res.value);
            }
            updateHeaderSummary();
            if (!showingExceptions) applyFilterAndRender();
        }));
        repository.listExceptionsAsync(res -> runOnUiThread(() -> {
            if (!vaultUnlocked || isFinishing() || isDestroyed()) return;
            allExceptions.clear();
            if (res.isOk() && res.value != null) {
                allExceptions.addAll(res.value);
            }
            if (showingExceptions) applyFilterAndRender();
        }));
    }

    private void updateHeaderSummary() {
        if (!vaultUnlocked) {
            headerSummary.setText(R.string.passwords_summary_header_locked);
            return;
        }
        final int n = allSummaries.size();
        if (n == 0) {
            headerSummary.setText(R.string.passwords_summary_header_empty);
        } else if (n == 1) {
            headerSummary.setText(R.string.passwords_summary_header_one);
        } else {
            headerSummary.setText(getString(R.string.passwords_summary_header_many, n));
        }
    }

    private void applyFilterAndRender() {
        final String q = searchInput.getText() == null
                ? "" : searchInput.getText().toString().trim().toLowerCase(Locale.ROOT);
        if (!showingExceptions) {
            visibleSummaries.clear();
            for (LoginDao.LoginSummary s : allSummaries) {
                if (q.isEmpty()
                        || s.origin.toLowerCase(Locale.ROOT).contains(q)
                        || s.username.toLowerCase(Locale.ROOT).contains(q)) {
                    visibleSummaries.add(s);
                }
            }
            savedAdapter.notifyDataSetChanged();
            final boolean empty = visibleSummaries.isEmpty();
            emptyView.setVisibility(empty ? View.VISIBLE : View.GONE);
            emptyView.setText(allSummaries.isEmpty()
                    ? R.string.passwords_empty_saved
                    : R.string.passwords_empty_no_matches);
        } else {
            visibleExceptions.clear();
            for (LoginExceptionEntity e : allExceptions) {
                if (q.isEmpty() || e.origin.toLowerCase(Locale.ROOT).contains(q)) {
                    visibleExceptions.add(e);
                }
            }
            exceptionsAdapter.notifyDataSetChanged();
            final boolean empty = visibleExceptions.isEmpty();
            emptyView.setVisibility(empty ? View.VISIBLE : View.GONE);
            emptyView.setText(allExceptions.isEmpty()
                    ? R.string.passwords_empty_exceptions
                    : R.string.passwords_empty_no_matches);
        }
    }

    private void initAdapters() {
        savedAdapter = new BaseAdapter() {
            @Override public int getCount() { return visibleSummaries.size(); }
            @Override public Object getItem(int position) { return visibleSummaries.get(position); }
            @Override public long getItemId(int position) { return visibleSummaries.get(position).id; }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                final LinearLayout row;
                final TextView originTv;
                final TextView userTv;
                if (convertView instanceof LinearLayout && convertView.getTag() instanceof View[]) {
                    row = (LinearLayout) convertView;
                    final View[] refs = (View[]) convertView.getTag();
                    originTv = (TextView) refs[0];
                    userTv = (TextView) refs[1];
                } else {
                    row = new LinearLayout(PasswordsActivity.this);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setMinimumHeight(dp(60));
                    row.setPadding(dp(14), dp(12), dp(12), dp(12));
                    row.setBackgroundResource(R.drawable.bg_glass_row_selector);

                    final ImageView icon = new ImageView(PasswordsActivity.this);
                    icon.setImageResource(R.drawable.ic_lock);
                    icon.setContentDescription(null);
                    final LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(20), dp(20));
                    ilp.setMarginEnd(dp(12));
                    row.addView(icon, ilp);

                    final LinearLayout col = new LinearLayout(PasswordsActivity.this);
                    col.setOrientation(LinearLayout.VERTICAL);

                    originTv = new TextView(PasswordsActivity.this);
                    originTv.setTextColor(0xF5FFFFFF);
                    originTv.setTextSize(14.5f);
                    originTv.setTypeface(null, Typeface.BOLD);
                    originTv.setSingleLine(true);
                    originTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                    col.addView(originTv);

                    userTv = new TextView(PasswordsActivity.this);
                    userTv.setTextColor(0x99FFFFFF);
                    userTv.setTextSize(12.5f);
                    userTv.setSingleLine(true);
                    userTv.setEllipsize(TextUtils.TruncateAt.END);
                    col.addView(userTv);

                    row.addView(col, new LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                    final ImageView chevron = new ImageView(PasswordsActivity.this);
                    chevron.setImageResource(R.drawable.ic_chevron_right);
                    chevron.setContentDescription(null);
                    row.addView(chevron, new LinearLayout.LayoutParams(dp(18), dp(18)));

                    row.setTag(new View[]{originTv, userTv});
                }

                final LoginDao.LoginSummary item = visibleSummaries.get(position);
                originTv.setText(item.origin);
                userTv.setText(item.username.isEmpty()
                        ? getString(R.string.passwords_no_username) : item.username);
                return row;
            }
        };

        exceptionsAdapter = new BaseAdapter() {
            @Override public int getCount() { return visibleExceptions.size(); }
            @Override public Object getItem(int position) { return visibleExceptions.get(position); }
            @Override public long getItemId(int position) { return position; }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                final LinearLayout row;
                final TextView originTv;
                final ImageButton removeBtn;
                if (convertView instanceof LinearLayout && convertView.getTag() instanceof View[]) {
                    row = (LinearLayout) convertView;
                    final View[] refs = (View[]) convertView.getTag();
                    originTv = (TextView) refs[0];
                    removeBtn = (ImageButton) refs[1];
                } else {
                    row = new LinearLayout(PasswordsActivity.this);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setMinimumHeight(dp(56));
                    row.setPadding(dp(14), dp(8), dp(6), dp(8));

                    originTv = new TextView(PasswordsActivity.this);
                    originTv.setTextColor(0xF5FFFFFF);
                    originTv.setTextSize(14f);
                    originTv.setSingleLine(true);
                    originTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                    row.addView(originTv, new LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                    removeBtn = new ImageButton(PasswordsActivity.this);
                    removeBtn.setImageResource(R.drawable.ic_delete);
                    removeBtn.setBackgroundResource(R.drawable.bg_glass_button);
                    removeBtn.setPadding(dp(12), dp(12), dp(12), dp(12));
                    removeBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                    removeBtn.setContentDescription(getString(R.string.passwords_action_remove));
                    row.addView(removeBtn, new LinearLayout.LayoutParams(dp(48), dp(48)));

                    row.setTag(new View[]{originTv, removeBtn});
                }

                final LoginExceptionEntity item = visibleExceptions.get(position);
                originTv.setText(item.origin);
                removeBtn.setOnClickListener(v -> {
                    if (!vaultUnlocked) return;
                    repository.removeExceptionAsync(item.origin, () -> runOnUiThread(() -> {
                        if (!vaultUnlocked || isFinishing() || isDestroyed()) return;
                        Toast.makeText(PasswordsActivity.this,
                                R.string.passwords_exception_removed_toast, Toast.LENGTH_SHORT).show();
                        loadVaultData();
                    }));
                });
                return row;
            }
        };
    }

    private void applyInsetsAndKeyboardLayout(View root) {
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            final int left;
            final int top;
            final int right;
            final int bottom;
            final boolean imeVisible;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                final Insets bars = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                final Insets ime = insets.getInsets(WindowInsets.Type.ime());
                left = bars.left;
                top = bars.top;
                right = bars.right;
                bottom = Math.max(bars.bottom, ime.bottom);
                imeVisible = insets.isVisible(WindowInsets.Type.ime()) || ime.bottom > bars.bottom;
            } else {
                left = insets.getSystemWindowInsetLeft();
                top = insets.getSystemWindowInsetTop();
                right = insets.getSystemWindowInsetRight();
                bottom = insets.getSystemWindowInsetBottom();
                final int rootHeight = v.getRootView() != null ? v.getRootView().getHeight() : 0;
                imeVisible = rootHeight > 0 && bottom > rootHeight / 5;
            }
            v.setPadding(left, top, right, bottom);
            final int collapseVis = imeVisible ? View.GONE : View.VISIBLE;
            if (togglesSection != null) togglesSection.setVisibility(collapseVis);
            if (clearAllButton != null) clearAllButton.setVisibility(collapseVis);
            return WindowInsets.CONSUMED;
        });
        root.requestApplyInsets();
    }

    private int dp(int v) {
        return BrowserDialogs.dp(this, v);
    }
}
