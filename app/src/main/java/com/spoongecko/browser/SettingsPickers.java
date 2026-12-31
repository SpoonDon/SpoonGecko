package com.spoongecko.browser;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Locale;
import java.util.function.Consumer;

/**
 * Option picker dialogs, DNS configuration, and OEM RAM-persistence guidance
 * extracted from {@link SettingsActivity}, along with shared glass-dialog helpers.
 */
final class SettingsPickers {

    interface Host {
        void trackDialog(Dialog dialog);
        void untrackDialog(Dialog dialog);
        void refreshValues();
        void openAppPermissions();
    }

    private final Activity activity;
    private final Host host;

    SettingsPickers(Activity activity, Host host) {
        this.activity = activity;
        this.host = host;
    }

    void pickSearchEngine() {
        final BrowserSettings.SearchEngine[] engines = BrowserSettings.SearchEngine.values();
        final BrowserSettings.SearchEngine current = BrowserSettings.getSearchEngine(activity);
        final String[] labels = new String[engines.length];
        int selected = 0;
        for (int i = 0; i < engines.length; i++) {
            labels[i] = engines[i].displayName;
            if (engines[i] == current) selected = i;
        }
        showGlassOptionDialog("Search engine", labels, selected, idx -> {
            BrowserSettings.setSearchEngine(activity, engines[idx]);
            host.refreshValues();
        });
    }

    void pickAutoplayPolicy() {
        final BrowserSettings.AutoplayPolicy[] policies = BrowserSettings.AutoplayPolicy.values();
        final BrowserSettings.AutoplayPolicy current = BrowserSettings.getAutoplayPolicy(activity);
        final String[] labels = new String[policies.length];
        int selected = 0;
        for (int i = 0; i < policies.length; i++) {
            labels[i] = policies[i].displayName;
            if (policies[i] == current) selected = i;
        }
        showGlassOptionDialog("Media autoplay", labels, selected, idx -> {
            BrowserSettings.setAutoplayPolicy(activity, policies[idx]);
            try {
                BrowserSettings.applyRuntimeSettings(activity, ExtensionManager.ensureRuntime(activity));
            } catch (Throwable ignored) {
            }
            host.refreshValues();
        });
    }

    void pickTrackingLevel() {
        final BrowserSettings.TrackingLevel[] levels = BrowserSettings.TrackingLevel.values();
        final BrowserSettings.TrackingLevel current = BrowserSettings.getTrackingLevel(activity);
        final String[] labels = new String[levels.length];
        int selected = 0;
        for (int i = 0; i < levels.length; i++) {
            labels[i] = levels[i].displayName;
            if (levels[i] == current) selected = i;
        }
        showGlassOptionDialog("Enhanced Tracking Protection", labels, selected, idx -> {
            BrowserSettings.setTrackingLevel(activity, levels[idx]);
            try {
                BrowserSettings.applyRuntimeSettings(activity, ExtensionManager.ensureRuntime(activity));
            } catch (Throwable ignored) {
            }
            host.refreshValues();
        });
    }

    void pickAppUpdateInterval() {
        final BrowserSettings.AppUpdateInterval[] intervals =
                BrowserSettings.AppUpdateInterval.values();
        final BrowserSettings.AppUpdateInterval current =
                BrowserSettings.getAppUpdateInterval(activity);
        final String[] labels = new String[intervals.length];
        int selected = 0;
        for (int i = 0; i < intervals.length; i++) {
            labels[i] = intervals[i].displayName;
            if (intervals[i] == current) selected = i;
        }
        showGlassOptionDialog("Auto-update check", labels, selected, idx -> {
            final BrowserSettings.AppUpdateInterval chosen = intervals[idx];
            BrowserSettings.setAppUpdateInterval(activity, chosen);
            AppUpdateManager.reschedule(activity);
            if (chosen != BrowserSettings.AppUpdateInterval.NEVER) {
                AppUpdateManager.requestNotificationPermissionIfNeeded(activity, false);
            }
            host.refreshValues();
        });
    }

    void pickRamPersistenceMode() {
        final BrowserSettings.RamPersistenceMode[] modes =
                BrowserSettings.RamPersistenceMode.values();
        final BrowserSettings.RamPersistenceMode current =
                BrowserSettings.getRamPersistenceMode(activity);
        final LinearLayout content = dialogContent(activity, 20);
        content.addView(text(activity,
                activity.getString(R.string.settings_ram_persistence_title), 0xFFFFFFFF, 17, true));
        final TextView subtitle = text(activity,
                "Controls how aggressively SpoonGecko holds background tab processes across app switches and low memory.",
                0x99FFFFFF, 12, false);
        subtitle.setPadding(0, dp(activity, 4), 0, dp(activity, 8));
        content.addView(subtitle);

        final Dialog[] dialogRef = new Dialog[1];
        for (BrowserSettings.RamPersistenceMode mode : modes) {
            final boolean isSelected = mode == current;
            final LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(dp(activity, 14), dp(activity, 10), dp(activity, 14), dp(activity, 10));
            row.setBackgroundResource(isSelected ? R.drawable.bg_chip_selected : R.drawable.bg_chip);
            row.setClickable(true);
            row.setFocusable(true);
            row.addView(text(activity, mode.displayName, 0xFFFFFFFF, 14, isSelected));
            final TextView desc = text(activity, mode.description, 0xA6FFFFFF, 11.5f, false);
            desc.setPadding(0, dp(activity, 2), 0, 0);
            row.addView(desc);

            final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(activity, 8);
            row.setOnClickListener(v -> {
                BrowserSettings.setRamPersistenceMode(activity, mode);
                MainActivity.applyRamPersistenceModeAcrossWindows(activity);
                host.refreshValues();
                dialogRef[0].dismiss();
                if (mode != current && ExtensionManager.isRuntimeCreated()) {
                    Toast.makeText(activity,
                            "RAM policy updated across open windows",
                            Toast.LENGTH_SHORT).show();
                }
            });
            content.addView(row, lp);
        }

        final TextView cancel = button(activity, "Cancel", false);
        cancel.setOnClickListener(v -> dialogRef[0].dismiss());
        content.addView(cancel);
        dialogRef[0] = glassDialog(activity, host, content);
    }

    void pickExternalLinksMode() {
        final BrowserSettings.ExternalLinksMode[] modes =
                BrowserSettings.ExternalLinksMode.values();
        final BrowserSettings.ExternalLinksMode current =
                BrowserSettings.getExternalLinksMode(activity);
        final LinearLayout content = dialogContent(activity, 20);
        content.addView(text(activity,
                activity.getString(R.string.settings_external_links_title), 0xFFFFFFFF, 17, true));
        final TextView subtitle = text(activity,
                "Choose whether links supported by installed apps (such as Play Store, YouTube, or Maps) open in those apps or stay in SpoonGecko.",
                0x99FFFFFF, 12, false);
        subtitle.setPadding(0, dp(activity, 4), 0, dp(activity, 8));
        content.addView(subtitle);

        final Dialog[] dialogRef = new Dialog[1];
        for (BrowserSettings.ExternalLinksMode mode : modes) {
            final boolean isSelected = mode == current;
            final LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(dp(activity, 14), dp(activity, 10), dp(activity, 14), dp(activity, 10));
            row.setBackgroundResource(isSelected ? R.drawable.bg_chip_selected : R.drawable.bg_chip);
            row.setClickable(true);
            row.setFocusable(true);
            row.addView(text(activity, mode.displayName, 0xFFFFFFFF, 14, isSelected));
            final TextView desc = text(activity, mode.description, 0xA6FFFFFF, 11.5f, false);
            desc.setPadding(0, dp(activity, 2), 0, 0);
            row.addView(desc);

            final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(activity, 8);
            row.setOnClickListener(v -> {
                BrowserSettings.setExternalLinksMode(activity, mode);
                host.refreshValues();
                dialogRef[0].dismiss();
            });
            content.addView(row, lp);
        }

        final TextView cancel = button(activity, "Cancel", false);
        cancel.setOnClickListener(v -> dialogRef[0].dismiss());
        content.addView(cancel);
        dialogRef[0] = glassDialog(activity, host, content);
    }

    void showOemRamPersistenceDialog() {
        final LinearLayout content = dialogContent(activity, 20);
        content.addView(text(activity,
                activity.getString(R.string.settings_oem_ram_dialog_title), 0xFFFFFFFF, 17, true));

        final boolean restricted = BrowserSettings.isBackgroundRestricted(activity);
        final boolean ignoringOpt = BrowserSettings.isIgnoringBatteryOptimizations(activity);
        final String statusLine = restricted
                ? "Status: Restricted by system (background tabs will be killed)"
                : (ignoringOpt
                    ? "Status: Unrestricted (battery optimization disabled)"
                    : "Status: Battery optimized (OEM may suspend background tabs)");
        final String lastExit = BrowserSettings.lastProcessExitSummary(activity);
        final String statusBody = statusLine
                + "\nDevice memory: " + BrowserSettings.detectedRamLabel(activity)
                + "\nRAM policy: " + BrowserSettings.getRamPersistenceMode(activity).displayName
                + (lastExit != null ? ("\nLast stop: " + lastExit) : "");
        final TextView statusTv = text(activity,
                statusBody,
                restricted ? 0xFFFF8A80 : (ignoringOpt ? 0xFF81C784 : 0xCCFFFFFF),
                12.5f, false);
        statusTv.setPadding(0, dp(activity, 8), 0, dp(activity, 10));
        content.addView(statusTv);

        final TextView tipsTv = text(activity, oemPersistenceTips(), 0xB3FFFFFF, 12.5f, false);
        tipsTv.setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10));
        tipsTv.setBackgroundResource(R.drawable.bg_glass_input);
        content.addView(tipsTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final LinearLayout actionsRow = new LinearLayout(activity);
        actionsRow.setOrientation(LinearLayout.HORIZONTAL);
        final LinearLayout.LayoutParams arLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        arLp.topMargin = dp(activity, 12);

        final TextView batteryBtn = button(activity,
                ignoringOpt
                        ? activity.getString(R.string.settings_oem_battery_settings_btn)
                        : activity.getString(R.string.settings_oem_request_unrestricted_btn),
                false);
        final LinearLayout.LayoutParams bbLp = new LinearLayout.LayoutParams(0, dp(activity, 48), 1f);
        bbLp.setMarginEnd(dp(activity, 4));
        actionsRow.addView(batteryBtn, bbLp);

        final TextView appInfoBtn = button(activity,
                activity.getString(R.string.settings_oem_app_info_btn), false);
        final LinearLayout.LayoutParams aiLp = new LinearLayout.LayoutParams(0, dp(activity, 48), 1f);
        aiLp.setMarginStart(dp(activity, 4));
        actionsRow.addView(appInfoBtn, aiLp);
        content.addView(actionsRow, arLp);

        final TextView closeBtn = button(activity, "Close", false);
        content.addView(closeBtn);

        final Dialog dialog = glassDialog(activity, host, content);
        batteryBtn.setOnClickListener(v -> {
            dialog.dismiss();
            if (ignoringOpt) {
                openBatteryOptimizationSettings();
            } else {
                requestIgnoreBatteryOptimizations();
            }
        });
        appInfoBtn.setOnClickListener(v -> {
            dialog.dismiss();
            host.openAppPermissions();
        });
        closeBtn.setOnClickListener(v -> dialog.dismiss());
    }

    static String oemPersistenceTips() {
        return oemPersistenceTips(Build.MANUFACTURER);
    }

    static String oemPersistenceTips(String manufacturer) {
        final String mfr = manufacturer == null
                ? "" : manufacturer.trim().toLowerCase(Locale.ROOT);
        if (mfr.contains("xiaomi") || mfr.contains("redmi") || mfr.contains("poco")) {
            return "MIUI / HyperOS tips:\n"
                    + "\u2022 Open Battery settings \u2192 set SpoonGecko to No restrictions.\n"
                    + "\u2022 In Recents, long-press SpoonGecko and tap Lock.";
        }
        if (mfr.contains("oppo") || mfr.contains("realme") || mfr.contains("oneplus")) {
            return "ColorOS / OxygenOS / Realme UI tips:\n"
                    + "\u2022 App info \u2192 Battery usage \u2192 Allow background activity.\n"
                    + "\u2022 In Recents, tap \u22ee on SpoonGecko and tap Lock.";
        }
        if (mfr.contains("vivo") || mfr.contains("iqoo")) {
            return "FuntouchOS / OriginOS tips:\n"
                    + "\u2022 App info \u2192 Battery \u2192 High background power consumption / Unrestricted.\n"
                    + "\u2022 Lock SpoonGecko in Recents to prevent aggressive RAM clearing.";
        }
        if (mfr.contains("samsung")) {
            return "One UI tips:\n"
                    + "\u2022 App info \u2192 Battery \u2192 Unrestricted.\n"
                    + "\u2022 Device care \u2192 Battery \u2192 Background usage limits \u2192 add SpoonGecko to Never auto sleeping apps.";
        }
        if (mfr.contains("huawei") || mfr.contains("honor")) {
            return "EMUI / MagicOS tips:\n"
                    + "\u2022 App info \u2192 Power usage details \u2192 App launch \u2192 Manage manually.\n"
                    + "\u2022 Lock SpoonGecko in Recents.";
        }
        return "To stop Android from killing open tabs when switching apps:\n"
                + "\u2022 Open App info \u2192 App battery usage \u2192 choose Unrestricted.\n"
                + "\u2022 Switch \"Keep tabs in RAM\" above to Keep tabs alive.";
    }

    private void requestIgnoreBatteryOptimizations() {
        try {
            final Intent direct = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + activity.getPackageName()));
            activity.startActivity(direct);
        } catch (Exception e) {
            openBatteryOptimizationSettings();
        }
    }

    private void openBatteryOptimizationSettings() {
        try {
            activity.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        } catch (Exception e) {
            host.openAppPermissions();
        }
    }

    void showDnsSettingsDialog() {
        final LinearLayout content = dialogContent(activity, 20);
        content.addView(text(activity, "Custom DNS (DNS over HTTPS)", 0xFFFFFFFF, 17, true));
        final TextView subtitle = text(activity,
                "Encrypt domain lookups with a preset or custom DoH resolver.",
                0x99FFFFFF, 12, false);
        subtitle.setPadding(0, dp(activity, 4), 0, dp(activity, 10));
        content.addView(subtitle);

        final BrowserSettings.DohMode[] selectedMode = {BrowserSettings.getDohMode(activity)};
        final BrowserSettings.DnsProvider[] selectedProvider = {BrowserSettings.getDnsProvider(activity)};
        final boolean[] allowLocal = {BrowserSettings.isDnsAllowLocalEnabled(activity)};

        final TextView modeHeader = text(activity, "Protection mode", 0xCCFFFFFF, 12, true);
        modeHeader.setPadding(0, dp(activity, 4), 0, dp(activity, 4));
        content.addView(modeHeader);

        final BrowserSettings.DohMode[] modes = BrowserSettings.DohMode.values();
        final TextView[] modeChips = new TextView[modes.length];
        for (int i = 0; i < modes.length; i++) {
            final TextView chip = text(activity, "", 0xFFFFFFFF, 14, false);
            chip.setGravity(Gravity.CENTER_VERTICAL);
            chip.setPadding(dp(activity, 14), dp(activity, 11), dp(activity, 14), dp(activity, 11));
            chip.setClickable(true);
            chip.setFocusable(true);
            final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(activity, 6);
            content.addView(chip, lp);
            modeChips[i] = chip;
        }

        final LinearLayout resolverSection = new LinearLayout(activity);
        resolverSection.setOrientation(LinearLayout.VERTICAL);
        final LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(activity, 12);
        content.addView(resolverSection, rlp);

        final TextView providerHeader = text(activity, "DNS provider", 0xCCFFFFFF, 12, true);
        providerHeader.setPadding(0, dp(activity, 2), 0, dp(activity, 4));
        resolverSection.addView(providerHeader);

        final BrowserSettings.DnsProvider[] providers = BrowserSettings.DnsProvider.values();
        final TextView[] providerChips = new TextView[providers.length];
        for (int i = 0; i < providers.length; i++) {
            final TextView chip = text(activity, "", 0xFFFFFFFF, 14, false);
            chip.setGravity(Gravity.CENTER_VERTICAL);
            chip.setPadding(dp(activity, 14), dp(activity, 11), dp(activity, 14), dp(activity, 11));
            chip.setClickable(true);
            chip.setFocusable(true);
            final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(activity, 6);
            resolverSection.addView(chip, lp);
            providerChips[i] = chip;
        }

        final TextView endpointPreview = text(activity, "", 0x99FFFFFF, 11, false);
        endpointPreview.setPadding(dp(activity, 2), dp(activity, 8), dp(activity, 2), 0);
        resolverSection.addView(endpointPreview);

        final LinearLayout customUrlContainer = new LinearLayout(activity);
        customUrlContainer.setOrientation(LinearLayout.VERTICAL);
        resolverSection.addView(customUrlContainer);

        final TextView customUrlLabel = text(activity, "Custom DoH server URL", 0xCCFFFFFF, 12, true);
        customUrlLabel.setPadding(0, dp(activity, 10), 0, dp(activity, 4));
        customUrlContainer.addView(customUrlLabel);

        final EditText customUrlInput = new EditText(activity);
        customUrlInput.setHint("https://dns.example.com/dns-query");
        customUrlInput.setText(BrowserSettings.getCustomDohUri(activity));
        customUrlInput.setTextColor(0xFFFFFFFF);
        customUrlInput.setHintTextColor(0x66FFFFFF);
        customUrlInput.setTextSize(13);
        customUrlInput.setSingleLine(true);
        customUrlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        customUrlInput.setBackgroundResource(R.drawable.bg_glass_input);
        customUrlInput.setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10));
        customUrlContainer.addView(customUrlInput, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final TextView bootstrapLabel = text(activity, "Bootstrap IP (optional)", 0xCCFFFFFF, 12, true);
        bootstrapLabel.setPadding(0, dp(activity, 10), 0, dp(activity, 4));
        resolverSection.addView(bootstrapLabel);

        final EditText bootstrapInput = new EditText(activity);
        bootstrapInput.setText(BrowserSettings.getDnsBootstrapIp(activity));
        bootstrapInput.setTextColor(0xFFFFFFFF);
        bootstrapInput.setHintTextColor(0x66FFFFFF);
        bootstrapInput.setTextSize(13);
        bootstrapInput.setSingleLine(true);
        bootstrapInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        bootstrapInput.setBackgroundResource(R.drawable.bg_glass_input);
        bootstrapInput.setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10));
        resolverSection.addView(bootstrapInput, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final CheckBox cbLocal = new CheckBox(activity);
        cbLocal.setText("Bypass DoH for local network / router addresses");
        cbLocal.setTextColor(0xFFFFFFFF);
        cbLocal.setTextSize(13);
        cbLocal.setChecked(allowLocal[0]);
        cbLocal.setPadding(dp(activity, 2), dp(activity, 10), dp(activity, 2), dp(activity, 4));
        cbLocal.setOnCheckedChangeListener((b, checked) -> allowLocal[0] = checked);
        resolverSection.addView(cbLocal);

        final Runnable updateUi = () -> {
            for (int i = 0; i < modes.length; i++) {
                final boolean sel = modes[i] == selectedMode[0];
                modeChips[i].setText((sel ? "\u2713  " : "") + modes[i].displayName);
                modeChips[i].setTypeface(sel ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
                modeChips[i].setBackgroundResource(sel ? R.drawable.bg_chip_selected : R.drawable.bg_chip);
            }
            resolverSection.setVisibility(
                    selectedMode[0] == BrowserSettings.DohMode.OFF ? View.GONE : View.VISIBLE);

            for (int i = 0; i < providers.length; i++) {
                final boolean sel = providers[i] == selectedProvider[0];
                providerChips[i].setText((sel ? "\u2713  " : "") + providers[i].displayName);
                providerChips[i].setTypeface(sel ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
                providerChips[i].setBackgroundResource(sel ? R.drawable.bg_chip_selected : R.drawable.bg_chip);
            }

            final boolean isCustom = selectedProvider[0] == BrowserSettings.DnsProvider.CUSTOM;
            customUrlContainer.setVisibility(isCustom ? View.VISIBLE : View.GONE);

            if (isCustom) {
                endpointPreview.setVisibility(View.GONE);
                bootstrapInput.setHint("e.g. 1.1.1.1 or 2606:4700:4700::1111");
            } else if (selectedProvider[0].uri.isEmpty()) {
                endpointPreview.setVisibility(View.VISIBLE);
                endpointPreview.setText("Endpoint: Browser built-in default resolver");
                bootstrapInput.setHint("Optional IP address");
            } else {
                endpointPreview.setVisibility(View.VISIBLE);
                endpointPreview.setText("Endpoint: " + selectedProvider[0].uri);
                bootstrapInput.setHint("Default: " + selectedProvider[0].defaultBootstrapIp);
            }
        };

        for (int i = 0; i < modes.length; i++) {
            final BrowserSettings.DohMode m = modes[i];
            modeChips[i].setOnClickListener(v -> {
                selectedMode[0] = m;
                updateUi.run();
            });
        }
        for (int i = 0; i < providers.length; i++) {
            final BrowserSettings.DnsProvider p = providers[i];
            providerChips[i].setOnClickListener(v -> {
                selectedProvider[0] = p;
                updateUi.run();
            });
        }
        updateUi.run();

        final LinearLayout bottomRow = new LinearLayout(activity);
        bottomRow.setOrientation(LinearLayout.HORIZONTAL);
        final LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(activity, 12);

        final TextView resetBtn = button(activity, "Reset", false);
        final LinearLayout.LayoutParams rblp = new LinearLayout.LayoutParams(0, dp(activity, 48), 1f);
        rblp.setMarginEnd(dp(activity, 4));
        bottomRow.addView(resetBtn, rblp);

        final TextView cancelBtn = button(activity, "Cancel", false);
        final LinearLayout.LayoutParams cblp = new LinearLayout.LayoutParams(0, dp(activity, 48), 1f);
        cblp.setMarginStart(dp(activity, 4));
        cblp.setMarginEnd(dp(activity, 4));
        bottomRow.addView(cancelBtn, cblp);

        final TextView saveBtn = button(activity, "Save", false);
        saveBtn.setTypeface(Typeface.DEFAULT_BOLD);
        final LinearLayout.LayoutParams sblp = new LinearLayout.LayoutParams(0, dp(activity, 48), 1f);
        sblp.setMarginStart(dp(activity, 4));
        bottomRow.addView(saveBtn, sblp);

        content.addView(bottomRow, blp);

        final Dialog dialog = glassDialog(activity, host, content);
        resetBtn.setOnClickListener(v -> {
            selectedMode[0] = BrowserSettings.DohMode.FIRST;
            selectedProvider[0] = BrowserSettings.DnsProvider.DEFAULT;
            customUrlInput.setText("");
            bootstrapInput.setText("");
            allowLocal[0] = true;
            cbLocal.setChecked(true);
            updateUi.run();
        });
        cancelBtn.setOnClickListener(v -> dialog.dismiss());
        saveBtn.setOnClickListener(v -> {
            final String customUrl = customUrlInput.getText().toString().trim();
            final String bootstrap = bootstrapInput.getText().toString().trim();
            if (selectedMode[0] != BrowserSettings.DohMode.OFF
                    && selectedProvider[0] == BrowserSettings.DnsProvider.CUSTOM
                    && !BrowserSettings.isValidDohUrl(customUrl)) {
                Toast.makeText(activity, "Enter a valid https:// DoH server URL", Toast.LENGTH_SHORT).show();
                customUrlInput.requestFocus();
                return;
            }
            if (!bootstrap.isEmpty() && !BrowserSettings.isValidBootstrapIp(bootstrap)) {
                Toast.makeText(activity, "Enter a valid IPv4 or IPv6 bootstrap address", Toast.LENGTH_SHORT).show();
                bootstrapInput.requestFocus();
                return;
            }
            BrowserSettings.setDnsConfig(activity, selectedMode[0], selectedProvider[0],
                    customUrl, bootstrap, allowLocal[0]);
            try {
                BrowserSettings.applyRuntimeSettings(activity, ExtensionManager.ensureRuntime(activity));
            } catch (Throwable ignored) {
            }
            host.refreshValues();
            dialog.dismiss();
            Toast.makeText(activity, "DNS settings updated", Toast.LENGTH_SHORT).show();
        });
    }

    private void showGlassOptionDialog(String title, String[] options, int selectedIdx,
                                       Consumer<Integer> onPicked) {
        final LinearLayout content = dialogContent(activity, 20);
        content.addView(text(activity, title, 0xFFFFFFFF, 17, true));

        final Dialog[] dialogRef = new Dialog[1];
        for (int i = 0; i < options.length; i++) {
            final int index = i;
            final boolean isSelected = i == selectedIdx;
            final TextView row = text(activity, options[i], 0xFFFFFFFF, 14, isSelected);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 12));
            row.setBackgroundResource(isSelected ? R.drawable.bg_chip_selected : R.drawable.bg_chip);
            row.setClickable(true);
            row.setFocusable(true);
            final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(activity, 8);
            row.setOnClickListener(v -> {
                dialogRef[0].dismiss();
                onPicked.accept(index);
            });
            content.addView(row, lp);
        }

        final TextView cancel = button(activity, "Cancel", false);
        cancel.setOnClickListener(v -> dialogRef[0].dismiss());
        content.addView(cancel);
        dialogRef[0] = glassDialog(activity, host, content);
    }

    // ------------------------------------------------------------------
    // Shared glass dialog helpers (reused by ClearBrowsingDataDialog)
    // ------------------------------------------------------------------

    static LinearLayout dialogContent(Activity activity, int padDp) {
        final LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        final int pad = dp(activity, Math.max(0, padDp - 6));
        content.setPadding(pad, pad, pad, dp(activity, 6));
        return content;
    }

    static TextView text(Activity activity, String s, int color, float sizeSp, boolean bold) {
        final TextView t = new TextView(activity);
        t.setText(s);
        t.setTextColor(color);
        t.setTextSize(sizeSp);
        if (bold) t.setTypeface(t.getTypeface(), Typeface.BOLD);
        return t;
    }

    static TextView button(Activity activity, String label, boolean red) {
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

    static Dialog glassDialog(Activity activity, Host host, View content) {
        final Dialog dialog = BrowserDialogs.createGlassDialog(activity, content, true, 0.90f);
        host.trackDialog(dialog);
        dialog.show();
        return dialog;
    }

    static int dp(Activity activity, int v) {
        return BrowserDialogs.dp(activity, v);
    }
}
