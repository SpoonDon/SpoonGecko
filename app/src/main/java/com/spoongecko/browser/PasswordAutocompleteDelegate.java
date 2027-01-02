package com.spoongecko.browser;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import org.mozilla.geckoview.Autocomplete;
import org.mozilla.geckoview.GeckoResult;

import java.lang.ref.WeakReference;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.crypto.Cipher;

/**
 * GeckoView {@link Autocomplete.StorageDelegate} bridge for the encrypted local password vault.
 *
 * Starts completely disabled (both save and autofill settings default to false) so third-party
 * password-manager WebExtensions and Android Autofill services remain unaffected unless enabled.
 * - Saving encrypts immediately with the v2 hardware public key (no screen unlock prompt).
 * - Autofilling always requires per-operation BiometricPrompt.CryptoObject decryption using the
 *   hardware-protected RSA private key; fails closed if cancelled, insecure, or no UI host exists.
 */
final class PasswordAutocompleteDelegate implements Autocomplete.StorageDelegate {

    interface AuthCallback {
        void onAuthenticated(PasswordVaultRepository.DecryptRequest request, Cipher unlockedCipher);
        void onCancelled();
    }

    /** Pluggable autofill auth host (production uses BiometricPrompt.CryptoObject; tests inject fakes). */
    interface AutofillAuthHost {
        void selectAndAuthenticate(String origin, List<LoginEntity> candidates, AuthCallback callback);
    }

    private static final Autocomplete.LoginEntry[] EMPTY_LOGINS = new Autocomplete.LoginEntry[0];
    private static final long CANCEL_COOLDOWN_MS = 15_000L;

    private static volatile PasswordAutocompleteDelegate instance;
    private static volatile WeakReference<Activity> currentActivityRef = new WeakReference<>(null);

    private final Context appContext;
    private final PasswordVaultRepository repository;
    private final AutofillAuthHost authHost;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean authInFlight = new AtomicBoolean(false);
    private final Map<String, Long> cancelCooldownUntilMs = new ConcurrentHashMap<>();

    static void setCurrentActivity(Activity activity) {
        currentActivityRef = new WeakReference<>(activity);
    }

    static void clearCurrentActivity(Activity activity) {
        final Activity cur = currentActivityRef.get();
        if (cur == activity) {
            currentActivityRef = new WeakReference<>(null);
        }
    }

    static PasswordAutocompleteDelegate get(Context context) {
        if (instance == null) {
            synchronized (PasswordAutocompleteDelegate.class) {
                if (instance == null) {
                    final Context app = context.getApplicationContext();
                    final PasswordVaultRepository repo = PasswordVaultRepository.getInstance(app);
                    instance = new PasswordAutocompleteDelegate(app, repo, null);
                }
            }
        }
        return instance;
    }

    PasswordAutocompleteDelegate(Context appContext, PasswordVaultRepository repository) {
        this(appContext, repository, null);
    }

    PasswordAutocompleteDelegate(Context appContext,
                                 PasswordVaultRepository repository,
                                 AutofillAuthHost authHost) {
        this.appContext = appContext.getApplicationContext();
        this.repository = repository;
        this.authHost = authHost != null ? authHost : this::defaultSelectAndAuthenticate;
    }

    @Override
    public GeckoResult<Autocomplete.LoginEntry[]> onLoginFetch(String domain) {
        if (!BrowserSettings.isPasswordAutofillEnabled(appContext)) {
            return GeckoResult.fromValue(EMPTY_LOGINS);
        }
        if (domain == null || !repository.isDeviceSecure()) {
            return GeckoResult.fromValue(EMPTY_LOGINS);
        }
        final String trimmed = domain.trim();
        final String queryKey = trimmed.contains("://")
                ? LoginOrigin.normalizeOrigin(trimmed)
                : LoginOrigin.normalizeDomainQuery(trimmed);
        if (queryKey.isEmpty()) {
            return GeckoResult.fromValue(EMPTY_LOGINS);
        }
        final Long cooldown = cancelCooldownUntilMs.get(queryKey);
        if (cooldown != null && System.currentTimeMillis() < cooldown) {
            return GeckoResult.fromValue(EMPTY_LOGINS);
        }

        final GeckoResult<Autocomplete.LoginEntry[]> out = new GeckoResult<>();
        repository.findRowsForDomainAsync(trimmed, res -> {
            if (!res.isOk() || res.value == null || res.value.isEmpty()) {
                out.complete(EMPTY_LOGINS);
                return;
            }
            if (!authInFlight.compareAndSet(false, true)) {
                out.complete(EMPTY_LOGINS);
                return;
            }
            final List<LoginEntity> candidates = res.value;
            authHost.selectAndAuthenticate(queryKey, candidates, new AuthCallback() {
                @Override
                public void onAuthenticated(PasswordVaultRepository.DecryptRequest request, Cipher unlockedCipher) {
                    if (request == null || request.row == null || unlockedCipher == null) {
                        cancelCooldownUntilMs.put(queryKey, System.currentTimeMillis() + CANCEL_COOLDOWN_MS);
                        authInFlight.set(false);
                        out.complete(EMPTY_LOGINS);
                        return;
                    }
                    repository.finishDecryptWithAuthCipherAsync(unlockedCipher, request, decRes -> {
                        authInFlight.set(false);
                        if (!decRes.isOk() || decRes.value == null) {
                            out.complete(EMPTY_LOGINS);
                            return;
                        }
                        final PasswordVaultRepository.DecryptedLogin d = decRes.value;
                        try {
                            final Autocomplete.LoginEntry entry = new Autocomplete.LoginEntry.Builder()
                                    .guid(d.guid)
                                    .origin(d.origin)
                                    .formActionOrigin(d.formActionOrigin.isEmpty() ? null : d.formActionOrigin)
                                    .httpRealm(d.httpRealm.isEmpty() ? null : d.httpRealm)
                                    .username(d.username)
                                    .password(new String(d.password))
                                    .build();
                            cancelCooldownUntilMs.remove(queryKey);
                            out.complete(new Autocomplete.LoginEntry[]{entry});
                        } finally {
                            d.wipe();
                        }
                    });
                }

                @Override
                public void onCancelled() {
                    cancelCooldownUntilMs.put(queryKey, System.currentTimeMillis() + CANCEL_COOLDOWN_MS);
                    authInFlight.set(false);
                    out.complete(EMPTY_LOGINS);
                }
            });
        });
        return out;
    }

    @Override
    public GeckoResult<Autocomplete.LoginEntry[]> onLoginFetch() {
        // Bulk vault enumeration is intentionally disallowed through GeckoView.
        return GeckoResult.fromValue(EMPTY_LOGINS);
    }

    @Override
    public void onLoginSave(Autocomplete.LoginEntry login) {
        if (!BrowserSettings.isPasswordSaveEnabled(appContext) || login == null) {
            return;
        }
        if (login.password == null || login.password.isEmpty()) {
            return;
        }
        final String origin = LoginOrigin.normalizeOrigin(login.origin);
        if (origin.isEmpty()) {
            return;
        }
        final char[] passwordChars = login.password.toCharArray();
        try {
            repository.saveOrUpdateAsync(
                    origin,
                    login.formActionOrigin,
                    login.httpRealm,
                    login.username,
                    passwordChars,
                    false,
                    res -> {
                        if (res != null && !res.isOk()) {
                            android.util.Log.w("SpoonGecko",
                                    "password save skipped: " + res.status.name());
                        }
                    });
        } finally {
            PasswordVaultCrypto.wipe(passwordChars);
        }
    }

    @Override
    public void onLoginUsed(Autocomplete.LoginEntry login, int usedFields) {
        if (!BrowserSettings.isPasswordAutofillEnabled(appContext)
                || login == null || login.guid == null || login.guid.isEmpty()) {
            return;
        }
        repository.recordUsageByGuidAsync(login.guid);
    }

    private void defaultSelectAndAuthenticate(String origin,
                                              List<LoginEntity> candidates,
                                              AuthCallback callback) {
        mainHandler.post(() -> {
            final Activity activity = currentActivityRef.get();
            if (activity == null || activity.isFinishing() || activity.isDestroyed()
                    || !PasswordAuthHelper.isDeviceSecure(activity)) {
                callback.onCancelled();
                return;
            }
            if (candidates.size() == 1) {
                promptForRow(activity, origin, candidates.get(0), callback);
                return;
            }
            showAccountPicker(activity, origin, candidates, callback);
        });
    }

    private void showAccountPicker(Activity activity,
                                   String origin,
                                   List<LoginEntity> candidates,
                                   AuthCallback callback) {
        final boolean[] picked = {false};
        final int dp12 = BrowserDialogs.dp(activity, 12);
        final int dp10 = BrowserDialogs.dp(activity, 10);

        final LinearLayout content = BrowserDialogs.glassContent(activity);
        content.addView(BrowserDialogs.glassTitle(activity,
                activity.getString(R.string.prompt_login_select_title)));

        final ListView list = new ListView(activity);
        list.setDivider(new ColorDrawable(0x1FFFFFFF));
        list.setDividerHeight(1);
        list.setSelector(android.R.color.transparent);

        final int maxH = Math.max(BrowserDialogs.dp(activity, 120),
                Math.round(DialogFit.visibleBounds(activity).height() * 0.45f));
        final LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                candidates.size() > 5 ? maxH : ViewGroup.LayoutParams.WRAP_CONTENT);
        llp.topMargin = dp10;
        content.addView(list, llp);

        final TextView cancelBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
        content.addView(BrowserDialogs.glassButtonRow(activity, cancelBtn, null));

        final Dialog d = BrowserDialogs.createGlassDialog(activity, content, false, 0.9f);
        if (d.getWindow() != null) {
            d.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        d.setOnDismissListener(x -> {
            if (!picked[0]) {
                picked[0] = true;
                callback.onCancelled();
            }
        });

        list.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return candidates.size(); }
            @Override public Object getItem(int position) { return candidates.get(position); }
            @Override public long getItemId(int position) { return candidates.get(position).id; }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                final LinearLayout row;
                final TextView userTv;
                final TextView subTv;
                if (convertView instanceof LinearLayout && convertView.getTag() instanceof View[]) {
                    row = (LinearLayout) convertView;
                    final View[] refs = (View[]) convertView.getTag();
                    userTv = (TextView) refs[0];
                    subTv = (TextView) refs[1];
                } else {
                    row = new LinearLayout(activity);
                    row.setOrientation(LinearLayout.VERTICAL);
                    row.setMinimumHeight(BrowserDialogs.dp(activity, 54));
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setPadding(dp12, dp10, dp12, dp10);
                    row.setBackgroundResource(R.drawable.bg_glass_row_selector);

                    userTv = new TextView(activity);
                    userTv.setTextColor(0xF5FFFFFF);
                    userTv.setTextSize(14.5f);
                    userTv.setTypeface(null, Typeface.BOLD);
                    userTv.setSingleLine(true);
                    userTv.setEllipsize(TextUtils.TruncateAt.END);
                    row.addView(userTv);

                    subTv = new TextView(activity);
                    subTv.setTextColor(0x99FFFFFF);
                    subTv.setTextSize(12f);
                    subTv.setSingleLine(true);
                    subTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                    row.addView(subTv);

                    row.setTag(new View[]{userTv, subTv});
                }
                final LoginEntity item = candidates.get(position);
                final String user = item.username == null ? "" : item.username;
                userTv.setText(user.isEmpty()
                        ? activity.getString(R.string.passwords_no_username) : user);
                if (item.origin != null && item.origin.startsWith("http://")) {
                    subTv.setText(activity.getString(R.string.prompt_login_insecure_warning) + " \u00b7 " + item.origin);
                    subTv.setTextColor(0xFFFF8A80);
                } else {
                    subTv.setText(item.origin);
                    subTv.setTextColor(0x99FFFFFF);
                }
                return row;
            }
        });

        list.setOnItemClickListener((parent, view, position, id) -> {
            if (picked[0] || position < 0 || position >= candidates.size()) return;
            picked[0] = true;
            final LoginEntity chosen = candidates.get(position);
            d.dismiss();
            promptForRow(activity, origin, chosen, callback);
        });
        cancelBtn.setOnClickListener(v -> {
            if (!picked[0]) {
                picked[0] = true;
                callback.onCancelled();
            }
            d.dismiss();
        });
        d.show();
    }

    private void promptForRow(Activity activity,
                              String origin,
                              LoginEntity row,
                              AuthCallback callback) {
        repository.prepareDecryptCipherAsync(row.id, reqRes -> mainHandler.post(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) {
                callback.onCancelled();
                return;
            }
            if (!reqRes.isOk() || reqRes.value == null) {
                Toast.makeText(activity,
                        PasswordVaultDialogs.statusErrorMessage(activity, reqRes.status),
                        Toast.LENGTH_LONG).show();
                callback.onCancelled();
                return;
            }
            final String displayOrigin = (row.origin == null || row.origin.isEmpty()) ? origin : row.origin;
            final String label = (row.username == null || row.username.isEmpty())
                    ? displayOrigin : row.username + " \u00b7 " + displayOrigin;
            PasswordAuthHelper.authenticateWithCipher(
                    activity,
                    reqRes.value.cipher,
                    activity.getString(R.string.passwords_auth_title),
                    activity.getString(R.string.passwords_auth_autofill_subtitle, label),
                    unlockedCipher -> callback.onAuthenticated(reqRes.value, unlockedCipher),
                    callback::onCancelled);
        }));
    }
}
