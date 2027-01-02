package com.spoongecko.browser;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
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
 * Settings-only Password Manager screen protected by FLAG_SECURE.
 *
 * Displays only metadata summaries (site origins and usernames); passwords stay
 * encrypted in AndroidKeyStore-backed AES-256-GCM blobs and are decrypted only
 * after a dedicated biometric / device-credential prompt inside {@link PasswordVaultDialogs}.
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
    private final List<TrackedDialog> activeDialogs = new ArrayList<>();

    private final List<LoginDao.LoginSummary> allSummaries = new ArrayList<>();
    private final List<LoginDao.LoginSummary> visibleSummaries = new ArrayList<>();
    private final List<LoginExceptionEntity> allExceptions = new ArrayList<>();
    private final List<LoginExceptionEntity> visibleExceptions = new ArrayList<>();

    private boolean showingExceptions = false;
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

        repository = PasswordVaultRepository.getInstance(this);
        dialogs = new PasswordVaultDialogs(this, repository, new PasswordVaultDialogs.Host() {
            @Override public void trackDialog(Dialog dialog, Runnable onSensitiveHide) {
                activeDialogs.add(new TrackedDialog(dialog, onSensitiveHide));
            }
            @Override public void untrackDialog(Dialog dialog) {
                activeDialogs.removeIf(t -> t.dialog == dialog);
            }
            @Override public void reload() {
                loadVaultData();
            }
        });

        headerSummary = findViewById(R.id.passwords_header_summary);
        insecureBanner = findViewById(R.id.passwords_insecure_banner);
        switchSave = findViewById(R.id.switch_password_save);
        switchAutofill = findViewById(R.id.switch_password_autofill);
        tabSaved = findViewById(R.id.tab_passwords_saved);
        tabExceptions = findViewById(R.id.tab_passwords_exceptions);
        searchInput = findViewById(R.id.passwords_search);
        listView = findViewById(R.id.passwords_list);
        emptyView = findViewById(R.id.passwords_empty);

        findViewById(R.id.btn_passwords_back).setOnClickListener(v -> finish());
        findViewById(R.id.btn_passwords_add).setOnClickListener(v -> {
            if (showingExceptions) {
                dialogs.showAddExceptionDialog();
            } else {
                dialogs.showAddDialog();
            }
        });
        findViewById(R.id.btn_passwords_clear_all).setOnClickListener(v -> dialogs.showClearVaultDialog());

        wireSwitchRow(R.id.row_password_save, switchSave, this::onSaveToggled);
        wireSwitchRow(R.id.row_password_autofill, switchAutofill, this::onAutofillToggled);

        tabSaved.setOnClickListener(v -> switchTab(false));
        tabExceptions.setOnClickListener(v -> switchTab(true));

        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                applyFilterAndRender();
            }
        });

        initAdapters();
        listView.setAdapter(savedAdapter);
        listView.setOnItemClickListener((parent, view, position, id) -> {
            if (!showingExceptions && position >= 0 && position < visibleSummaries.size()) {
                dialogs.showDetailDialog(visibleSummaries.get(position));
            }
        });

        refreshToggles();
        loadVaultData();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshToggles();
        loadVaultData();
    }

    @Override
    protected void onPause() {
        // Ensure no revealed or editable password lingers when switching apps.
        dismissAllDialogs();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        dismissAllDialogs();
        super.onDestroy();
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
        if (enabled && !PasswordAuthHelper.isDeviceSecure(this)) {
            Toast.makeText(this, R.string.passwords_no_screen_lock_toast, Toast.LENGTH_LONG).show();
            return;
        }
        BrowserSettings.setPasswordSaveEnabled(this, enabled);
    }

    private void onAutofillToggled(boolean enabled) {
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
        if (showingExceptions == exceptions) return;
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
        repository.listSummariesAsync(res -> runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            allSummaries.clear();
            if (res.isOk() && res.value != null) {
                allSummaries.addAll(res.value);
            }
            updateHeaderSummary();
            if (!showingExceptions) applyFilterAndRender();
        }));
        repository.listExceptionsAsync(res -> runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            allExceptions.clear();
            if (res.isOk() && res.value != null) {
                allExceptions.addAll(res.value);
            }
            if (showingExceptions) applyFilterAndRender();
        }));
    }

    private void updateHeaderSummary() {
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
                removeBtn.setOnClickListener(v -> repository.removeExceptionAsync(item.origin,
                        () -> runOnUiThread(() -> {
                            if (isFinishing() || isDestroyed()) return;
                            Toast.makeText(PasswordsActivity.this,
                                    R.string.passwords_exception_removed_toast, Toast.LENGTH_SHORT).show();
                            loadVaultData();
                        })));
                return row;
            }
        };
    }

    private int dp(int v) {
        return BrowserDialogs.dp(this, v);
    }
}
