package com.spoongecko.browser;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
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
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoSession.PromptDelegate.AutocompleteRequest;
import org.mozilla.geckoview.GeckoSession.PromptDelegate.PromptResponse;

import java.util.ArrayList;
import java.util.List;

/**
 * In-page login save and select prompts backed by GeckoView's PromptDelegate.
 *
 * Strictly stays silent when built-in Save/Autofill toggles are OFF (so third-party
 * password-manager extensions remain unaffected), blocks saves on private tabs, checks
 * "Never save" exceptions, protects dialogs with FLAG_SECURE, and opens the hardware
 * Keystore auth window before confirming saves.
 */
final class PasswordPrompts {

    interface Tracker {
        Dialog track(GeckoSession session, Dialog d, Runnable onDismissFallback);
    }

    private final Activity activity;
    private final Tracker tracker;

    PasswordPrompts(Activity activity, Tracker tracker) {
        this.activity = activity;
        this.tracker = tracker;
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

    private static boolean isPrivate(GeckoSession session) {
        return session != null && session.getSettings() != null
                && session.getSettings().getUsePrivateMode();
    }

    GeckoResult<PromptResponse> onLoginSave(
            GeckoSession session,
            AutocompleteRequest<Autocomplete.LoginSaveOption> prompt) {
        final GeckoResult<PromptResponse> result = new GeckoResult<>();
        if (isGone() || isPrivate(session)
                || !BrowserSettings.isPasswordSaveEnabled(activity)
                || !PasswordAuthHelper.isDeviceSecure(activity)
                || prompt == null || prompt.options == null || prompt.options.length == 0
                || prompt.options[0] == null || prompt.options[0].value == null) {
            result.complete(prompt == null ? null : prompt.dismiss());
            return result;
        }
        final Autocomplete.LoginSaveOption option = prompt.options[0];
        final Autocomplete.LoginEntry entry = option.value;
        final String origin = LoginOrigin.normalizeOrigin(entry.origin);
        if (origin.isEmpty() || entry.password == null || entry.password.isEmpty()) {
            result.complete(prompt.dismiss());
            return result;
        }

        final boolean[] completed = {false};
        final Runnable dismissOnce = () -> {
            if (!completed[0]) {
                completed[0] = true;
                result.complete(prompt.dismiss());
            }
        };

        final PasswordVaultRepository repo = PasswordVaultRepository.getInstance(activity);
        repo.isExceptionOriginAsync(origin, res -> activity.runOnUiThread(() -> {
            if (isGone() || (res.isOk() && Boolean.TRUE.equals(res.value))) {
                dismissOnce.run();
                return;
            }
            showSaveDialog(session, origin, entry, option, prompt, repo, completed, dismissOnce, result);
        }));
        return result;
    }

    private void showSaveDialog(
            GeckoSession session,
            String origin,
            Autocomplete.LoginEntry entry,
            Autocomplete.LoginSaveOption option,
            AutocompleteRequest<Autocomplete.LoginSaveOption> prompt,
            PasswordVaultRepository repo,
            boolean[] completed,
            Runnable dismissOnce,
            GeckoResult<PromptResponse> result) {
        final LinearLayout content = BrowserDialogs.glassContent(activity);
        content.addView(BrowserDialogs.glassTitle(activity,
                activity.getString(R.string.prompt_login_save_title)));

        final TextView msg = BrowserDialogs.glassMessage(activity,
                activity.getString(R.string.prompt_login_save_message, origin));
        final LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = dp(8);
        content.addView(msg, mlp);

        final String username = entry.username == null ? "" : entry.username;
        final TextView userBox = new TextView(activity);
        userBox.setText(username.isEmpty()
                ? activity.getString(R.string.passwords_no_username) : username);
        userBox.setTextColor(username.isEmpty() ? 0x66FFFFFF : 0xF5FFFFFF);
        userBox.setTextSize(14f);
        userBox.setSingleLine(true);
        userBox.setEllipsize(TextUtils.TruncateAt.END);
        userBox.setPadding(dp(12), dp(10), dp(12), dp(10));
        userBox.setBackgroundResource(R.drawable.bg_glass_input);
        final LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ulp.topMargin = dp(10);
        content.addView(userBox, ulp);

        final LinearLayout actionRow = new LinearLayout(activity);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        final LinearLayout.LayoutParams arLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        arLp.topMargin = dp(16);

        final TextView neverBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.prompt_login_never_action), BrowserDialogs.BTN_NEUTRAL);
        final TextView notNowBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_not_now), BrowserDialogs.BTN_NEUTRAL);
        final TextView saveBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.prompt_login_save_action), BrowserDialogs.BTN_PRIMARY);

        actionRow.addView(neverBtn, weightedBtnParams(0, 4));
        actionRow.addView(notNowBtn, weightedBtnParams(4, 4));
        actionRow.addView(saveBtn, weightedBtnParams(4, 0));
        content.addView(actionRow, arLp);

        final boolean[] authInFlight = {false};
        final Runnable dismissOnClose = () -> {
            if (!authInFlight[0]) dismissOnce.run();
        };

        final Dialog d = BrowserDialogs.createGlassDialog(activity, content, true, 0.92f);
        secureWindow(d);
        d.setOnCancelListener(x -> dismissOnce.run());
        tracker.track(session, d, dismissOnClose);

        neverBtn.setOnClickListener(v -> {
            repo.addExceptionAsync(origin, null);
            dismissOnce.run();
            d.dismiss();
        });
        notNowBtn.setOnClickListener(v -> {
            dismissOnce.run();
            d.dismiss();
        });
        saveBtn.setOnClickListener(v -> {
            // Prepare an ENCRYPT Cipher and bind BiometricPrompt to it via CryptoObject,
            // then encrypt directly with result.getCryptoObject().getCipher().
            authInFlight[0] = true;
            d.dismiss();
            final char[] passChars = entry.password.toCharArray();
            repo.prepareEncryptCipherAsync(cipherRes -> activity.runOnUiThread(() -> {
                if (isGone()) {
                    PasswordVaultCrypto.wipe(passChars);
                    dismissOnce.run();
                    return;
                }
                if (!cipherRes.isOk() || cipherRes.value == null) {
                    PasswordVaultCrypto.wipe(passChars);
                    dismissOnce.run();
                    Toast.makeText(activity,
                            PasswordVaultDialogs.statusErrorMessage(activity, cipherRes.status),
                            Toast.LENGTH_LONG).show();
                    return;
                }
                PasswordAuthHelper.authenticateWithCipher(
                        activity,
                        cipherRes.value,
                        activity.getString(R.string.passwords_auth_title),
                        activity.getString(R.string.passwords_auth_save_subtitle),
                        unlockedCipher -> {
                            try {
                                repo.saveOrUpdateWithCipherAsync(
                                        unlockedCipher, origin, entry.formActionOrigin,
                                        entry.httpRealm, entry.username, passChars, false,
                                        saveRes -> activity.runOnUiThread(() -> {
                                            dismissOnce.run();
                                            if (isGone()) return;
                                            if (saveRes.isOk()) {
                                                Toast.makeText(activity, R.string.passwords_saved_toast, Toast.LENGTH_SHORT).show();
                                            } else {
                                                Toast.makeText(activity,
                                                        PasswordVaultDialogs.statusErrorMessage(activity, saveRes.status),
                                                        Toast.LENGTH_LONG).show();
                                            }
                                        }));
                            } finally {
                                PasswordVaultCrypto.wipe(passChars);
                            }
                        },
                        () -> {
                            PasswordVaultCrypto.wipe(passChars);
                            dismissOnce.run();
                            if (!isGone()) {
                                Toast.makeText(activity, R.string.passwords_auth_failed, Toast.LENGTH_SHORT).show();
                            }
                        });
            }));
        });

        d.show();
    }

    GeckoResult<PromptResponse> onLoginSelect(
            GeckoSession session,
            AutocompleteRequest<Autocomplete.LoginSelectOption> prompt) {
        final GeckoResult<PromptResponse> result = new GeckoResult<>();
        if (isGone() || !BrowserSettings.isPasswordAutofillEnabled(activity)
                || prompt == null || prompt.options == null || prompt.options.length == 0) {
            result.complete(prompt == null ? null : prompt.dismiss());
            return result;
        }
        final List<Autocomplete.LoginSelectOption> valid = new ArrayList<>();
        for (Autocomplete.LoginSelectOption opt : prompt.options) {
            if (opt != null && opt.value != null) valid.add(opt);
        }
        if (valid.isEmpty()) {
            result.complete(prompt.dismiss());
            return result;
        }

        final boolean[] completed = {false};
        final Runnable dismissOnce = () -> {
            if (!completed[0]) {
                completed[0] = true;
                result.complete(prompt.dismiss());
            }
        };

        final LinearLayout content = BrowserDialogs.glassContent(activity);
        content.addView(BrowserDialogs.glassTitle(activity,
                activity.getString(R.string.prompt_login_select_title)));

        final ListView list = new ListView(activity);
        list.setDivider(new ColorDrawable(0x1FFFFFFF));
        list.setDividerHeight(1);
        list.setSelector(android.R.color.transparent);

        final int maxH = Math.max(dp(120),
                Math.round(DialogFit.visibleBounds(activity).height() * 0.45f));
        final LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                valid.size() > 5 ? maxH : ViewGroup.LayoutParams.WRAP_CONTENT);
        llp.topMargin = dp(10);
        content.addView(list, llp);

        final TextView cancelBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
        content.addView(BrowserDialogs.glassButtonRow(activity, cancelBtn, null));

        final Dialog d = BrowserDialogs.createGlassDialog(activity, content, false, 0.9f);
        secureWindow(d);
        d.setOnCancelListener(x -> dismissOnce.run());
        tracker.track(session, d, dismissOnce);

        list.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return valid.size(); }
            @Override public Object getItem(int position) { return valid.get(position); }
            @Override public long getItemId(int position) { return position; }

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
                    row.setMinimumHeight(dp(54));
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setPadding(dp(12), dp(10), dp(12), dp(10));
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

                final Autocomplete.LoginSelectOption opt = valid.get(position);
                final String user = opt.value.username == null ? "" : opt.value.username;
                userTv.setText(user.isEmpty()
                        ? activity.getString(R.string.passwords_no_username) : user);
                final boolean insecure = (opt.hint & Autocomplete.SelectOption.Hint.INSECURE_FORM) != 0;
                if (insecure) {
                    subTv.setText(activity.getString(R.string.prompt_login_insecure_warning));
                    subTv.setTextColor(0xFFFF8A80);
                } else {
                    subTv.setText(LoginOrigin.normalizeOrigin(opt.value.origin));
                    subTv.setTextColor(0x99FFFFFF);
                }
                return row;
            }
        });

        list.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= valid.size()) return;
            if (!completed[0]) {
                completed[0] = true;
                result.complete(prompt.confirm(valid.get(position)));
            }
            d.dismiss();
        });
        cancelBtn.setOnClickListener(v -> {
            dismissOnce.run();
            d.dismiss();
        });
        d.show();
        return result;
    }

    private LinearLayout.LayoutParams weightedBtnParams(int startDp, int endDp) {
        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        lp.setMarginStart(dp(startDp));
        lp.setMarginEnd(dp(endDp));
        return lp;
    }
}
