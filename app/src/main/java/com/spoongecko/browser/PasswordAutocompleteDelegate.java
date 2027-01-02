package com.spoongecko.browser;

import android.content.Context;

import org.mozilla.geckoview.Autocomplete;
import org.mozilla.geckoview.GeckoResult;

import java.util.List;

/**
 * GeckoView {@link Autocomplete.StorageDelegate} bridge for the encrypted local password vault.
 *
 * Starts completely disabled (both save and autofill settings default to false) so third-party
 * password-manager WebExtensions and Android Autofill services are unaffected unless the user
 * explicitly enables the built-in manager. Fails closed on unauthenticated or insecure devices.
 */
final class PasswordAutocompleteDelegate implements Autocomplete.StorageDelegate {

    private static final Autocomplete.LoginEntry[] EMPTY_LOGINS = new Autocomplete.LoginEntry[0];
    private static volatile PasswordAutocompleteDelegate instance;

    private final Context appContext;
    private final PasswordVaultRepository repository;

    static PasswordAutocompleteDelegate get(Context context) {
        if (instance == null) {
            synchronized (PasswordAutocompleteDelegate.class) {
                if (instance == null) {
                    final Context app = context.getApplicationContext();
                    instance = new PasswordAutocompleteDelegate(app, PasswordVaultRepository.getInstance(app));
                }
            }
        }
        return instance;
    }

    PasswordAutocompleteDelegate(Context appContext, PasswordVaultRepository repository) {
        this.appContext = appContext.getApplicationContext();
        this.repository = repository;
    }

    @Override
    public GeckoResult<Autocomplete.LoginEntry[]> onLoginFetch(String domain) {
        if (!BrowserSettings.isPasswordAutofillEnabled(appContext)) {
            return GeckoResult.fromValue(EMPTY_LOGINS);
        }
        final String origin = LoginOrigin.normalizeOrigin(domain);
        if (origin.isEmpty()) {
            return GeckoResult.fromValue(EMPTY_LOGINS);
        }
        final GeckoResult<Autocomplete.LoginEntry[]> out = new GeckoResult<>();
        repository.fetchDecryptedForOriginAsync(origin, res -> {
            if (!res.isOk() || res.value == null || res.value.isEmpty()) {
                out.complete(EMPTY_LOGINS);
                return;
            }
            final List<PasswordVaultRepository.DecryptedLogin> list = res.value;
            try {
                final Autocomplete.LoginEntry[] entries = new Autocomplete.LoginEntry[list.size()];
                for (int i = 0; i < list.size(); i++) {
                    final PasswordVaultRepository.DecryptedLogin d = list.get(i);
                    entries[i] = new Autocomplete.LoginEntry.Builder()
                            .guid(d.guid)
                            .origin(d.origin)
                            .formActionOrigin(d.formActionOrigin.isEmpty() ? null : d.formActionOrigin)
                            .httpRealm(d.httpRealm.isEmpty() ? null : d.httpRealm)
                            .username(d.username)
                            .password(new String(d.password))
                            .build();
                }
                out.complete(entries);
            } finally {
                PasswordVaultRepository.wipeAll(list);
            }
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
}
