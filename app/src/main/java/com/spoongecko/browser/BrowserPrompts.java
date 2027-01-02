package com.spoongecko.browser;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.graphics.BlendMode;
import android.graphics.BlendModeColorFilter;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.InputType;
import android.text.TextUtils;
import android.text.format.DateFormat;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.BaseAdapter;
import android.widget.DatePicker;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.NumberPicker;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.TimePicker;

import org.mozilla.geckoview.AllowOrDeny;
import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoSession.PromptDelegate.AlertPrompt;
import org.mozilla.geckoview.GeckoSession.PromptDelegate.AuthPrompt;
import org.mozilla.geckoview.GeckoSession.PromptDelegate.BeforeUnloadPrompt;
import org.mozilla.geckoview.GeckoSession.PromptDelegate.ButtonPrompt;
import org.mozilla.geckoview.GeckoSession.PromptDelegate.ChoicePrompt;
import org.mozilla.geckoview.GeckoSession.PromptDelegate.ColorPrompt;
import org.mozilla.geckoview.GeckoSession.PromptDelegate.DateTimePrompt;
import org.mozilla.geckoview.GeckoSession.PromptDelegate.FilePrompt;
import org.mozilla.geckoview.GeckoSession.PromptDelegate.PopupPrompt;
import org.mozilla.geckoview.GeckoSession.PromptDelegate.PromptResponse;
import org.mozilla.geckoview.GeckoSession.PromptDelegate.RepostConfirmPrompt;
import org.mozilla.geckoview.GeckoSession.PromptDelegate.SharePrompt;
import org.mozilla.geckoview.GeckoSession.PromptDelegate.TextPrompt;

import java.lang.ref.WeakReference;
import java.text.DateFormatSymbols;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * [H1] GeckoSession.PromptDelegate implementation rendered with SpoonGecko's
 * dark translucent glass dialogs, including native color and date/time pickers.
 */
public final class BrowserPrompts implements GeckoSession.PromptDelegate {

    private static final int[] DEFAULT_COLOR_SWATCHES = {
            0xFFFF3B30, 0xFFFF9500, 0xFFFFCC00, 0xFF34C759, 0xFF00C7BE, 0xFF007AFF,
            0xFF5856D6, 0xFFAF52DE, 0xFFFF2D55, 0xFFFFFFFF, 0xFF8E8E93, 0xFF000000
    };

    private static final Pattern PATTERN_DATE = Pattern.compile("^(\\d{4})-(\\d{2})-(\\d{2})$");
    private static final Pattern PATTERN_TIME = Pattern.compile("^(\\d{2}):(\\d{2})(?::\\d{2}(?:\\.\\d+)?)?$");
    private static final Pattern PATTERN_DATETIME = Pattern.compile("^(\\d{4})-(\\d{2})-(\\d{2})[T ](\\d{2}):(\\d{2})(?::\\d{2}(?:\\.\\d+)?)?$");
    private static final Pattern PATTERN_MONTH = Pattern.compile("^(\\d{4})-(\\d{2})$");
    private static final Pattern PATTERN_WEEK = Pattern.compile("^(\\d{4})-W(\\d{2})$");

    private static final class TrackedPrompt {
        final Dialog dialog;
        final boolean isPrivate;
        final WeakReference<GeckoSession> sessionRef;
        final Runnable dismissFallback;

        TrackedPrompt(Dialog dialog, boolean isPrivate, GeckoSession session,
                      Runnable dismissFallback) {
            this.dialog = dialog;
            this.isPrivate = isPrivate;
            this.sessionRef = session != null ? new WeakReference<>(session) : null;
            this.dismissFallback = dismissFallback;
        }
    }

    private final Activity activity;
    private final List<TrackedPrompt> activeDialogs = new ArrayList<>();   // [M8]
    private final FilePicker filePicker;
    private final PasswordPrompts passwordPrompts;

    public BrowserPrompts(Activity activity) {
        this.activity = activity;
        this.filePicker = new FilePicker(activity);
        this.passwordPrompts = new PasswordPrompts(activity, this::track);
    }

    FilePicker getFilePicker() {
        return filePicker;
    }

    /** Lets a GeckoResult be completed exactly once. */
    private static final class Once {
        private boolean done;
        boolean fire() {
            if (done) return false;
            done = true;
            return true;
        }
    }

    private static boolean isPrivateSession(GeckoSession session) {
        return session != null && session.getSettings() != null
                && session.getSettings().getUsePrivateMode();
    }

    private boolean shouldSuppressForLock(GeckoSession session) {
        return cannotShowDialogs()
                || (isPrivateSession(session) && IncognitoLockController.isLocked(activity));
    }

    private boolean cannotShowDialogs() {
        return activity.isFinishing() || activity.isDestroyed();
    }

    private static void applyNoPersonalizedLearning(
            EditText input, boolean isPrivate, boolean force) {
        if (input == null) return;
        if (isPrivate || force) {
            input.setImeOptions(input.getImeOptions() | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        }
    }

    private Dialog track(GeckoSession session, Dialog d, Runnable onDismissFallback) {
        final TrackedPrompt tracked = new TrackedPrompt(
                d, isPrivateSession(session), session, onDismissFallback);
        activeDialogs.add(tracked);
        d.setOnDismissListener(x -> {
            activeDialogs.remove(tracked);
            if (onDismissFallback != null) onDismissFallback.run();
        });
        return d;
    }

    /** [UPLOAD] Notifies FilePicker when the activity returns to the foreground. */
    public void onResume() {
        filePicker.onResume();
    }

    /** [UPLOAD] Notifies FilePicker when the activity pauses. */
    public void onPause() {
        filePicker.onPause();
    }

    /** [UPLOAD] Delivers any private upload queued while incognito was locked. */
    public void onIncognitoUnlocked() {
        filePicker.onIncognitoUnlocked();
    }

    /** Dismisses any visible prompts belonging to private sessions when incognito locks. */
    public void dismissPrivateDialogs() {
        final List<TrackedPrompt> toDismiss = new ArrayList<>();
        for (int i = activeDialogs.size() - 1; i >= 0; i--) {
            final TrackedPrompt tracked = activeDialogs.get(i);
            final GeckoSession session = tracked.sessionRef != null ? tracked.sessionRef.get() : null;
            if (tracked.isPrivate || isPrivateSession(session)) {
                toDismiss.add(tracked);
                activeDialogs.remove(i);
            }
        }
        for (TrackedPrompt tracked : toDismiss) {
            try {
                if (tracked.dialog.isShowing()) {
                    tracked.dialog.dismiss();
                } else if (tracked.dismissFallback != null) {
                    tracked.dismissFallback.run();
                }
            } catch (Exception ignored) {
                if (tracked.dismissFallback != null) tracked.dismissFallback.run();
            }
        }
    }

    /** [M8] Called from MainActivity.onDestroy() so no dialog window leaks. */
    public void dismissAll() {
        final List<TrackedPrompt> toDismiss = new ArrayList<>(activeDialogs);
        activeDialogs.clear();
        for (TrackedPrompt tracked : toDismiss) {
            try {
                if (tracked.dialog.isShowing()) {
                    tracked.dialog.dismiss();
                } else if (tracked.dismissFallback != null) {
                    tracked.dismissFallback.run();
                }
            } catch (Exception ignored) {
                if (tracked.dismissFallback != null) tracked.dismissFallback.run();
            }
        }
        filePicker.destroy();
    }

    private int dp(int px) {
        return BrowserDialogs.dp(activity, px);
    }

    // ------------------------------------------------------------------
    // alert()
    // ------------------------------------------------------------------
    @Override
    public GeckoResult<PromptResponse> onAlertPrompt(
            GeckoSession session, final AlertPrompt prompt) {
        final GeckoResult<PromptResponse> result = new GeckoResult<>();
        if (shouldSuppressForLock(session)) {
            result.complete(prompt.dismiss());
            return result;
        }
        final Once once = new Once();
        final String title = !TextUtils.isEmpty(prompt.title)
                ? prompt.title : activity.getString(R.string.prompt_notice_title);
        final Runnable dismissAction = () -> {
            if (once.fire()) result.complete(prompt.dismiss());
        };
        final Dialog d = BrowserDialogs.showGlassMessageDialog(
                activity,
                title,
                prompt.message,
                activity.getString(R.string.action_ok),
                BrowserDialogs.BTN_PRIMARY,
                dismissAction,
                null,
                null,
                dismissAction);
        track(session, d, dismissAction);
        return result;
    }

    // ------------------------------------------------------------------
    // confirm()
    // ------------------------------------------------------------------
    @Override
    public GeckoResult<PromptResponse> onButtonPrompt(
            GeckoSession session, final ButtonPrompt prompt) {
        final GeckoResult<PromptResponse> result = new GeckoResult<>();
        if (shouldSuppressForLock(session)) {
            result.complete(prompt.dismiss());
            return result;
        }
        final Once once = new Once();
        final String title = !TextUtils.isEmpty(prompt.title)
                ? prompt.title : activity.getString(R.string.prompt_confirm_title);
        final Runnable cancelAction = () -> {
            if (once.fire()) result.complete(prompt.dismiss());
        };
        final Dialog d = BrowserDialogs.showGlassMessageDialog(
                activity,
                title,
                prompt.message,
                activity.getString(R.string.action_ok),
                BrowserDialogs.BTN_PRIMARY,
                () -> { if (once.fire()) result.complete(prompt.confirm(ButtonPrompt.Type.POSITIVE)); },
                activity.getString(R.string.action_cancel),
                () -> { if (once.fire()) result.complete(prompt.confirm(ButtonPrompt.Type.NEGATIVE)); },
                cancelAction);
        track(session, d, cancelAction);
        return result;
    }

    // ------------------------------------------------------------------
    // prompt()
    // ------------------------------------------------------------------
    @Override
    public GeckoResult<PromptResponse> onTextPrompt(
            GeckoSession session, final TextPrompt prompt) {
        final GeckoResult<PromptResponse> result = new GeckoResult<>();
        if (shouldSuppressForLock(session)) {
            result.complete(prompt.dismiss());
            return result;
        }
        final Once once = new Once();
        final LinearLayout content = BrowserDialogs.glassContent(activity);
        final String title = !TextUtils.isEmpty(prompt.title)
                ? prompt.title : activity.getString(R.string.prompt_input_title);
        content.addView(BrowserDialogs.glassTitle(activity, title));
        if (!TextUtils.isEmpty(prompt.message)) {
            final TextView msg = BrowserDialogs.glassMessage(activity, prompt.message);
            final LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            mlp.topMargin = dp(8);
            content.addView(msg, mlp);
        }

        final EditText input = BrowserDialogs.glassInput(activity, "", InputType.TYPE_CLASS_TEXT);
        applyNoPersonalizedLearning(input, isPrivateSession(session), false);
        input.setText(prompt.defaultValue == null ? "" : prompt.defaultValue);
        if (input.getText().length() > 0) {
            input.setSelection(input.getText().length());
        }
        final LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ilp.topMargin = dp(12);
        content.addView(input, ilp);

        final TextView cancel = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
        final TextView ok = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_ok), BrowserDialogs.BTN_PRIMARY);
        content.addView(BrowserDialogs.glassButtonRow(activity, cancel, ok));

        final Dialog d = BrowserDialogs.createGlassDialog(activity, content, true, 0.88f);
        final Runnable dismissAction = () -> {
            if (once.fire()) result.complete(prompt.dismiss());
        };
        cancel.setOnClickListener(v -> {
            dismissAction.run();
            d.dismiss();
        });
        ok.setOnClickListener(v -> {
            if (once.fire()) result.complete(prompt.confirm(input.getText().toString()));
            d.dismiss();
        });
        d.setOnCancelListener(x -> dismissAction.run());
        track(session, d, dismissAction);
        d.show();
        return result;
    }

    // ------------------------------------------------------------------
    // HTTP basic / proxy authentication
    // ------------------------------------------------------------------
    @Override
    public GeckoResult<PromptResponse> onAuthPrompt(
            GeckoSession session, final AuthPrompt prompt) {
        final GeckoResult<PromptResponse> result = new GeckoResult<>();
        if (shouldSuppressForLock(session)) {
            result.complete(prompt.dismiss());
            return result;
        }
        final Once once = new Once();
        final boolean isPrivate = isPrivateSession(session);
        final boolean passwordOnly =
                (prompt.authOptions.flags & AuthPrompt.AuthOptions.Flags.ONLY_PASSWORD) != 0;

        final LinearLayout content = BrowserDialogs.glassContent(activity);
        final String title = !TextUtils.isEmpty(prompt.title)
                ? prompt.title : activity.getString(R.string.prompt_auth_title);
        content.addView(BrowserDialogs.glassTitle(activity, title));
        if (!TextUtils.isEmpty(prompt.message)) {
            final TextView msg = BrowserDialogs.glassMessage(activity, prompt.message);
            final LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            mlp.topMargin = dp(8);
            content.addView(msg, mlp);
        }

        final EditText user = BrowserDialogs.glassInput(
                activity, activity.getString(R.string.prompt_auth_username_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        applyNoPersonalizedLearning(user, isPrivate, false);
        user.setText(prompt.authOptions.username == null ? "" : prompt.authOptions.username);

        final EditText pass = BrowserDialogs.glassInput(
                activity, activity.getString(R.string.prompt_auth_password_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        applyNoPersonalizedLearning(pass, isPrivate, true);
        pass.setText(prompt.authOptions.password == null ? "" : prompt.authOptions.password);

        if (!passwordOnly) {
            final LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            ulp.topMargin = dp(12);
            content.addView(user, ulp);
        }
        final LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.topMargin = dp(passwordOnly ? 12 : 8);
        content.addView(pass, plp);

        final TextView cancel = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
        final TextView signIn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.prompt_auth_title), BrowserDialogs.BTN_PRIMARY);
        content.addView(BrowserDialogs.glassButtonRow(activity, cancel, signIn));

        final Dialog d = BrowserDialogs.createGlassDialog(activity, content, true, 0.88f);
        final Runnable dismissAction = () -> {
            if (once.fire()) result.complete(prompt.dismiss());
        };
        cancel.setOnClickListener(v -> {
            dismissAction.run();
            d.dismiss();
        });
        signIn.setOnClickListener(v -> {
            if (once.fire()) {
                if (passwordOnly) {
                    result.complete(prompt.confirm(pass.getText().toString()));
                } else {
                    result.complete(prompt.confirm(
                            user.getText().toString(), pass.getText().toString()));
                }
            }
            d.dismiss();
        });
        d.setOnCancelListener(x -> dismissAction.run());
        track(session, d, dismissAction);
        d.show();
        return result;
    }

    // ------------------------------------------------------------------
    // <select> menus
    // ------------------------------------------------------------------
    private static final class ChoiceRow {
        final ChoicePrompt.Choice choice;
        final String label;
        final boolean disabled;

        ChoiceRow(ChoicePrompt.Choice choice, String label, boolean parentDisabled) {
            this.choice = choice;
            this.label = label == null ? "" : label;
            this.disabled = parentDisabled || choice.disabled || choice.separator;
        }
    }

    @Override
    public GeckoResult<PromptResponse> onChoicePrompt(
            GeckoSession session, final ChoicePrompt prompt) {
        final GeckoResult<PromptResponse> result = new GeckoResult<>();
        if (shouldSuppressForLock(session) || prompt.choices == null || prompt.choices.length == 0) {
            result.complete(prompt.dismiss());
            return result;
        }

        final List<ChoiceRow> rows = new ArrayList<>();
        for (ChoicePrompt.Choice c : prompt.choices) {
            if (c.items != null) {
                for (ChoicePrompt.Choice child : c.items) {
                    final String prefix = (c.label == null || c.label.isEmpty())
                            ? "" : c.label + " \u2014 ";
                    rows.add(new ChoiceRow(
                            child, prefix + (child.label == null ? "" : child.label), c.disabled));
                }
            } else {
                rows.add(new ChoiceRow(c, c.label, false));
            }
        }
        if (rows.isEmpty()) {
            result.complete(prompt.dismiss());
            return result;
        }

        final Once once = new Once();
        final boolean isMultiple = prompt.type == ChoicePrompt.Type.MULTIPLE;
        final boolean isSingle = prompt.type == ChoicePrompt.Type.SINGLE;
        final boolean[] checks = new boolean[rows.size()];
        for (int i = 0; i < rows.size(); i++) {
            checks[i] = !rows.get(i).disabled && rows.get(i).choice.selected;
        }

        final LinearLayout content = BrowserDialogs.glassContent(activity);
        final String title = !TextUtils.isEmpty(prompt.title) ? prompt.title
                : (!TextUtils.isEmpty(prompt.message) ? prompt.message
                : activity.getString(R.string.prompt_choice_title));
        content.addView(BrowserDialogs.glassTitle(activity, title));

        final ListView list = new ListView(activity);
        list.setDivider(new android.graphics.drawable.ColorDrawable(0x1FFFFFFF));
        list.setDividerHeight(1);
        list.setSelector(android.R.color.transparent);

        final int maxListHeight = Math.max(
                dp(120), Math.round(DialogFit.visibleBounds(activity).height() * 0.52f));
        final LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                rows.size() > 7 ? maxListHeight : ViewGroup.LayoutParams.WRAP_CONTENT);
        llp.topMargin = dp(10);
        content.addView(list, llp);

        final TextView cancel = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
        final TextView ok = (isMultiple || isSingle)
                ? BrowserDialogs.glassButton(activity, activity.getString(R.string.action_ok),
                BrowserDialogs.BTN_PRIMARY)
                : null;
        content.addView(BrowserDialogs.glassButtonRow(activity, cancel, ok));

        final Dialog d = BrowserDialogs.createGlassDialog(activity, content, false, 0.88f);
        if (rows.size() > 7) {
            DialogFit.followResize(activity, d, () -> {
                final int updatedMax = Math.max(
                        dp(120), Math.round(DialogFit.visibleBounds(activity).height() * 0.52f));
                if (llp.height != updatedMax) {
                    llp.height = updatedMax;
                    list.setLayoutParams(llp);
                }
            });
        }
        final Runnable dismissAction = () -> {
            if (once.fire()) result.complete(prompt.dismiss());
        };

        final BaseAdapter adapter = new BaseAdapter() {
            @Override public int getCount() { return rows.size(); }
            @Override public Object getItem(int position) { return rows.get(position); }
            @Override public long getItemId(int position) { return position; }
            @Override public boolean isEnabled(int position) { return !rows.get(position).disabled; }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                final LinearLayout row;
                final TextView labelView;
                final TextView markView;
                if (convertView instanceof LinearLayout) {
                    row = (LinearLayout) convertView;
                    labelView = (TextView) row.getChildAt(0);
                    markView = (TextView) row.getChildAt(1);
                } else {
                    row = new LinearLayout(activity);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setMinimumHeight(dp(48));
                    row.setPadding(dp(12), dp(10), dp(12), dp(10));
                    row.setBackgroundResource(R.drawable.bg_glass_row_selector);

                    labelView = new TextView(activity);
                    labelView.setTextSize(14.5f);
                    labelView.setLayoutParams(new LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                    row.addView(labelView);

                    markView = new TextView(activity);
                    markView.setTextSize(16f);
                    markView.setPadding(dp(12), 0, 0, 0);
                    row.addView(markView);
                }

                final ChoiceRow item = rows.get(position);
                if (item.choice.separator) {
                    labelView.setText("\u2014");
                    labelView.setTextColor(0x5CFFFFFF);
                    markView.setVisibility(View.GONE);
                    row.setEnabled(false);
                    return row;
                }

                row.setEnabled(!item.disabled);
                labelView.setText(item.label);
                labelView.setTextColor(item.disabled ? 0x5CFFFFFF
                        : (checks[position] ? 0xFF93C5FD : 0xF5FFFFFF));
                labelView.setTypeface(null, checks[position] ? Typeface.BOLD : Typeface.NORMAL);

                if (isMultiple) {
                    markView.setVisibility(View.VISIBLE);
                    markView.setText(checks[position] ? "\u2611" : "\u2610");
                    markView.setTextColor(checks[position] ? 0xFF64B5FF : 0x5CFFFFFF);
                } else if (isSingle) {
                    markView.setVisibility(View.VISIBLE);
                    markView.setText(checks[position] ? "\u25C9" : "\u25CB");
                    markView.setTextColor(checks[position] ? 0xFF64B5FF : 0x5CFFFFFF);
                } else {
                    if (checks[position]) {
                        markView.setVisibility(View.VISIBLE);
                        markView.setText("\u2713");
                        markView.setTextColor(0xFF64B5FF);
                    } else {
                        markView.setVisibility(View.GONE);
                    }
                }
                return row;
            }
        };
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= rows.size()) return;
            final ChoiceRow item = rows.get(position);
            if (item.disabled) return;
            if (isMultiple) {
                checks[position] = !checks[position];
                adapter.notifyDataSetChanged();
            } else if (isSingle) {
                for (int i = 0; i < checks.length; i++) checks[i] = (i == position);
                adapter.notifyDataSetChanged();
            } else {
                if (once.fire()) result.complete(prompt.confirm(item.choice.id));
                d.dismiss();
            }
        });

        cancel.setOnClickListener(v -> {
            dismissAction.run();
            d.dismiss();
        });
        if (ok != null) {
            ok.setOnClickListener(v -> {
                if (once.fire()) {
                    if (isMultiple) {
                        final List<String> ids = new ArrayList<>();
                        for (int i = 0; i < rows.size(); i++) {
                            if (checks[i] && !rows.get(i).disabled) {
                                ids.add(rows.get(i).choice.id);
                            }
                        }
                        result.complete(prompt.confirm(ids.toArray(new String[0])));
                    } else {
                        String pickedId = null;
                        for (int i = 0; i < rows.size(); i++) {
                            if (checks[i] && !rows.get(i).disabled) {
                                pickedId = rows.get(i).choice.id;
                                break;
                            }
                        }
                        if (pickedId != null) result.complete(prompt.confirm(pickedId));
                        else result.complete(prompt.dismiss());
                    }
                }
                d.dismiss();
            });
        }

        d.setOnCancelListener(x -> dismissAction.run());
        track(session, d, dismissAction);
        d.show();
        return result;
    }

    // ------------------------------------------------------------------
    // <input type=file>
    // ------------------------------------------------------------------
    @Override
    public GeckoResult<PromptResponse> onFilePrompt(
            GeckoSession session, final FilePrompt prompt) {
        final boolean isPrivate = session != null && session.getSettings() != null
                && session.getSettings().getUsePrivateMode();
        return filePicker.onFilePrompt(prompt, isPrivate);
    }

    public boolean handleActivityResult(int requestCode, int resultCode, Intent data) {
        return filePicker.handleActivityResult(requestCode, resultCode, data);
    }

    public boolean handleRequestPermissionsResult(
            int requestCode, String[] permissions, int[] grantResults) {
        return filePicker.handleRequestPermissionsResult(requestCode, permissions, grantResults);
    }

    // ------------------------------------------------------------------
    // Popup blocking
    // ------------------------------------------------------------------
    @Override
    public GeckoResult<PromptResponse> onPopupPrompt(
            GeckoSession session, final PopupPrompt prompt) {
        final GeckoResult<PromptResponse> result = new GeckoResult<>();
        if (shouldSuppressForLock(session)) {
            result.complete(prompt.confirm(AllowOrDeny.DENY));
            return result;
        }
        final Once once = new Once();
        final String msg = !TextUtils.isEmpty(prompt.targetUri)
                ? activity.getString(R.string.prompt_popup_msg_with_url, prompt.targetUri)
                : activity.getString(R.string.prompt_popup_msg);
        final Runnable denyAction = () -> {
            if (once.fire()) result.complete(prompt.confirm(AllowOrDeny.DENY));
        };
        final Dialog d = BrowserDialogs.showGlassMessageDialog(
                activity,
                activity.getString(R.string.prompt_popup_title),
                msg,
                activity.getString(R.string.action_allow),
                BrowserDialogs.BTN_PRIMARY,
                () -> { if (once.fire()) result.complete(prompt.confirm(AllowOrDeny.ALLOW)); },
                activity.getString(R.string.action_block),
                denyAction,
                denyAction);
        track(session, d, denyAction);
        return result;
    }

    // ------------------------------------------------------------------
    // onbeforeunload
    // ------------------------------------------------------------------
    @Override
    public GeckoResult<PromptResponse> onBeforeUnloadPrompt(
            GeckoSession session, final BeforeUnloadPrompt prompt) {
        final GeckoResult<PromptResponse> result = new GeckoResult<>();
        if (shouldSuppressForLock(session)) {
            result.complete(prompt.confirm(AllowOrDeny.DENY));
            return result;
        }
        final Once once = new Once();
        final Runnable stayAction = () -> {
            if (once.fire()) result.complete(prompt.confirm(AllowOrDeny.DENY));
        };
        final Dialog d = BrowserDialogs.showGlassMessageDialog(
                activity,
                activity.getString(R.string.prompt_beforeunload_title),
                activity.getString(R.string.prompt_beforeunload_message),
                activity.getString(R.string.action_leave),
                BrowserDialogs.BTN_DANGER,
                () -> { if (once.fire()) result.complete(prompt.confirm(AllowOrDeny.ALLOW)); },
                activity.getString(R.string.action_stay),
                stayAction,
                stayAction);
        track(session, d, stayAction);
        return result;
    }

    // ------------------------------------------------------------------
    // POST data resubmission
    // ------------------------------------------------------------------
    @Override
    public GeckoResult<PromptResponse> onRepostConfirmPrompt(
            GeckoSession session, final RepostConfirmPrompt prompt) {
        final GeckoResult<PromptResponse> result = new GeckoResult<>();
        if (shouldSuppressForLock(session)) {
            result.complete(prompt.confirm(AllowOrDeny.DENY));
            return result;
        }
        final Once once = new Once();
        final Runnable cancelAction = () -> {
            if (once.fire()) result.complete(prompt.confirm(AllowOrDeny.DENY));
        };
        final Dialog d = BrowserDialogs.showGlassMessageDialog(
                activity,
                activity.getString(R.string.prompt_repost_title),
                activity.getString(R.string.prompt_repost_message),
                activity.getString(R.string.action_send),
                BrowserDialogs.BTN_PRIMARY,
                () -> { if (once.fire()) result.complete(prompt.confirm(AllowOrDeny.ALLOW)); },
                activity.getString(R.string.action_cancel),
                cancelAction,
                cancelAction);
        track(session, d, cancelAction);
        return result;
    }

    // ------------------------------------------------------------------
    // navigator.share()
    // ------------------------------------------------------------------
    @Override
    public GeckoResult<PromptResponse> onSharePrompt(
            GeckoSession session, final SharePrompt prompt) {
        final GeckoResult<PromptResponse> result = new GeckoResult<>();
        if (shouldSuppressForLock(session)) {
            result.complete(prompt.dismiss());
            return result;
        }
        StringBuilder sb = new StringBuilder();
        if (!TextUtils.isEmpty(prompt.title) && !prompt.title.equals(prompt.text)) {
            sb.append(prompt.title);
        }
        if (!TextUtils.isEmpty(prompt.text)) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(prompt.text);
        }
        if (!TextUtils.isEmpty(prompt.uri)) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(prompt.uri);
        }
        if (sb.length() == 0) {
            result.complete(prompt.dismiss());
            return result;
        }
        boolean shown = PopupsController.shareText(activity, sb.toString());
        result.complete(prompt.confirm(shown ? SharePrompt.Result.SUCCESS
                                             : SharePrompt.Result.FAILURE));
        return result;
    }

    // ------------------------------------------------------------------
    // Built-in Password Manager prompts (Save / Select)
    // ------------------------------------------------------------------
    @Override
    public GeckoResult<PromptResponse> onLoginSave(
            GeckoSession session,
            GeckoSession.PromptDelegate.AutocompleteRequest<org.mozilla.geckoview.Autocomplete.LoginSaveOption> prompt) {
        if (shouldSuppressForLock(session)) {
            return GeckoResult.fromValue(prompt == null ? null : prompt.dismiss());
        }
        return passwordPrompts.onLoginSave(session, prompt);
    }

    @Override
    public GeckoResult<PromptResponse> onLoginSelect(
            GeckoSession session,
            GeckoSession.PromptDelegate.AutocompleteRequest<org.mozilla.geckoview.Autocomplete.LoginSelectOption> prompt) {
        if (shouldSuppressForLock(session)) {
            return GeckoResult.fromValue(prompt == null ? null : prompt.dismiss());
        }
        return passwordPrompts.onLoginSelect(session, prompt);
    }

    // ------------------------------------------------------------------
    // <input type=color>
    // ------------------------------------------------------------------
    @Override
    public GeckoResult<PromptResponse> onColorPrompt(
            GeckoSession session, final ColorPrompt prompt) {
        final GeckoResult<PromptResponse> result = new GeckoResult<>();
        if (shouldSuppressForLock(session)) {
            result.complete(prompt.dismiss());
            return result;
        }
        final Once once = new Once();
        final int initialColor = parseHexColor(prompt.defaultValue, 0xFF0A84FF);
        final int[] rgb = {
                Color.red(initialColor),
                Color.green(initialColor),
                Color.blue(initialColor)
        };

        final LinearLayout content = BrowserDialogs.glassContent(activity);
        final String title = !TextUtils.isEmpty(prompt.title)
                ? prompt.title : activity.getString(R.string.picker_color_title);
        content.addView(BrowserDialogs.glassTitle(activity, title));

        final TextView preview = new TextView(activity);
        preview.setGravity(Gravity.CENTER);
        preview.setTextSize(15f);
        preview.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        final GradientDrawable previewBg = new GradientDrawable();
        previewBg.setCornerRadius(dp(12));
        previewBg.setStroke(dp(1), 0x33FFFFFF);
        preview.setBackground(previewBg);
        final LinearLayout.LayoutParams prLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        prLp.topMargin = dp(12);
        content.addView(preview, prLp);

        final SeekBar barR = makeColorSeekBar(0xFFFF453A);
        final SeekBar barG = makeColorSeekBar(0xFF34C759);
        final SeekBar barB = makeColorSeekBar(0xFF0A84FF);
        final TextView labelR = makeChannelValueLabel();
        final TextView labelG = makeChannelValueLabel();
        final TextView labelB = makeChannelValueLabel();

        final Runnable updatePreview = () -> {
            final int c = Color.rgb(rgb[0], rgb[1], rgb[2]);
            previewBg.setColor(c);
            preview.setText(String.format(Locale.US, "#%02X%02X%02X", rgb[0], rgb[1], rgb[2]));
            final double lum = (0.299 * rgb[0] + 0.587 * rgb[1] + 0.114 * rgb[2]);
            preview.setTextColor(lum > 155 ? 0xFF0C0C0E : 0xFFFFFFFF);
            labelR.setText(String.valueOf(rgb[0]));
            labelG.setText(String.valueOf(rgb[1]));
            labelB.setText(String.valueOf(rgb[2]));
        };

        content.addView(makeChannelRow("R", barR, labelR, rgb, 0, updatePreview));
        content.addView(makeChannelRow("G", barG, labelG, rgb, 1, updatePreview));
        content.addView(makeChannelRow("B", barB, labelB, rgb, 2, updatePreview));

        barR.setProgress(rgb[0]);
        barG.setProgress(rgb[1]);
        barB.setProgress(rgb[2]);
        updatePreview.run();

        // Preset color swatches (site-defined predefinedValues first if provided, else curated palette)
        final List<Integer> swatches = new ArrayList<>();
        if (prompt.predefinedValues != null) {
            for (String s : prompt.predefinedValues) {
                final int parsed = parseHexColor(s, Integer.MIN_VALUE);
                if (parsed != Integer.MIN_VALUE && !swatches.contains(parsed)) {
                    swatches.add(parsed);
                }
            }
        }
        if (swatches.isEmpty()) {
            for (int c : DEFAULT_COLOR_SWATCHES) swatches.add(c);
        }

        final int cols = 6;
        LinearLayout currentRow = null;
        for (int i = 0; i < Math.min(swatches.size(), 18); i++) {
            if (i % cols == 0) {
                currentRow = new LinearLayout(activity);
                currentRow.setOrientation(LinearLayout.HORIZONTAL);
                final LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.topMargin = dp(i == 0 ? 12 : 6);
                content.addView(currentRow, rlp);
            }
            final int swatchColor = swatches.get(i);
            final View chip = new View(activity);
            final GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.OVAL);
            bg.setColor(swatchColor);
            bg.setStroke(dp(1), 0x44FFFFFF);
            chip.setBackground(bg);
            chip.setClickable(true);
            chip.setFocusable(true);
            chip.setContentDescription(String.format(Locale.US, "#%06X", swatchColor & 0xFFFFFF));
            final LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, dp(34), 1f);
            clp.setMargins(dp(4), dp(4), dp(4), dp(4));
            chip.setOnClickListener(v -> {
                rgb[0] = Color.red(swatchColor);
                rgb[1] = Color.green(swatchColor);
                rgb[2] = Color.blue(swatchColor);
                barR.setProgress(rgb[0]);
                barG.setProgress(rgb[1]);
                barB.setProgress(rgb[2]);
                updatePreview.run();
            });
            currentRow.addView(chip, clp);
        }

        final TextView cancel = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
        final TextView setBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_set), BrowserDialogs.BTN_PRIMARY);
        content.addView(BrowserDialogs.glassButtonRow(activity, cancel, setBtn));

        final Dialog d = BrowserDialogs.createGlassDialog(activity, content, true, 0.88f);
        final Runnable dismissAction = () -> {
            if (once.fire()) result.complete(prompt.dismiss());
        };
        cancel.setOnClickListener(v -> {
            dismissAction.run();
            d.dismiss();
        });
        setBtn.setOnClickListener(v -> {
            if (once.fire()) {
                final String hex = String.format(Locale.US, "#%02x%02x%02x",
                        rgb[0], rgb[1], rgb[2]);
                result.complete(prompt.confirm(hex));
            }
            d.dismiss();
        });
        d.setOnCancelListener(x -> dismissAction.run());
        track(session, d, dismissAction);
        d.show();
        return result;
    }

    private SeekBar makeColorSeekBar(int tint) {
        final SeekBar bar = new SeekBar(activity);
        bar.setMax(255);
        applySrcInTint(bar.getProgressDrawable(), tint);
        applySrcInTint(bar.getThumb(), tint);
        return bar;
    }

    private static void applySrcInTint(Drawable d, int tint) {
        if (d == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            d.setColorFilter(new BlendModeColorFilter(tint, BlendMode.SRC_IN));
        } else {
            d.setTint(tint);
        }
    }

    private TextView makeChannelValueLabel() {
        final TextView tv = new TextView(activity);
        tv.setTextColor(0xB3FFFFFF);
        tv.setTextSize(12.5f);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setGravity(Gravity.END);
        return tv;
    }

    private View makeChannelRow(String name, SeekBar bar, TextView valueTv,
                                int[] rgb, int index, Runnable onUpdate) {
        final LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        final LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(8);
        row.setLayoutParams(rlp);

        final TextView lbl = new TextView(activity);
        lbl.setText(name);
        lbl.setTextColor(0xF5FFFFFF);
        lbl.setTextSize(13f);
        lbl.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        row.addView(lbl, new LinearLayout.LayoutParams(dp(20), ViewGroup.LayoutParams.WRAP_CONTENT));

        row.addView(bar, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(valueTv, new LinearLayout.LayoutParams(dp(34), ViewGroup.LayoutParams.WRAP_CONTENT));

        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) {
                    rgb[index] = progress;
                    onUpdate.run();
                }
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });
        return row;
    }

    private static int parseHexColor(String raw, int fallback) {
        if (raw == null) return fallback;
        final String s = raw.trim();
        try {
            if (s.matches("^#[0-9a-fA-F]{6}$")) {
                return Color.parseColor(s);
            }
            if (s.matches("^#[0-9a-fA-F]{3}$")) {
                char r = s.charAt(1), g = s.charAt(2), b = s.charAt(3);
                return Color.parseColor("#" + r + r + g + g + b + b);
            }
        } catch (IllegalArgumentException ignored) {
        }
        return fallback;
    }

    // ------------------------------------------------------------------
    // <input type=date | time | datetime-local | month | week>
    // ------------------------------------------------------------------
    @Override
    public GeckoResult<PromptResponse> onDateTimePrompt(
            GeckoSession session, final DateTimePrompt prompt) {
        final GeckoResult<PromptResponse> result = new GeckoResult<>();
        if (shouldSuppressForLock(session)) {
            result.complete(prompt.dismiss());
            return result;
        }

        final Once once = new Once();
        final LinearLayout content = BrowserDialogs.glassContent(activity);
        final int titleRes;
        switch (prompt.type) {
            case DateTimePrompt.Type.TIME:
                titleRes = R.string.picker_time_title; break;
            case DateTimePrompt.Type.DATETIME_LOCAL:
                titleRes = R.string.picker_datetime_title; break;
            case DateTimePrompt.Type.MONTH:
                titleRes = R.string.picker_month_title; break;
            case DateTimePrompt.Type.WEEK:
                titleRes = R.string.picker_week_title; break;
            case DateTimePrompt.Type.DATE:
            default:
                titleRes = R.string.picker_date_title; break;
        }
        final String title = !TextUtils.isEmpty(prompt.title)
                ? prompt.title : activity.getString(titleRes);
        content.addView(BrowserDialogs.glassTitle(activity, title));

        final Calendar now = Calendar.getInstance();
        int year = now.get(Calendar.YEAR);
        int monthZeroBased = now.get(Calendar.MONTH);
        int day = now.get(Calendar.DAY_OF_MONTH);
        int hour = now.get(Calendar.HOUR_OF_DAY);
        int minute = now.get(Calendar.MINUTE);
        int week = now.get(Calendar.WEEK_OF_YEAR);

        final String def = prompt.defaultValue == null ? "" : prompt.defaultValue.trim();
        if (prompt.type == DateTimePrompt.Type.DATE) {
            final Matcher m = PATTERN_DATE.matcher(def);
            if (m.matches()) {
                year = clamp(parseInt(m.group(1), year), 1900, 2100);
                monthZeroBased = clamp(parseInt(m.group(2), 1) - 1, 0, 11);
                day = clamp(parseInt(m.group(3), 1), 1, 31);
            }
        } else if (prompt.type == DateTimePrompt.Type.TIME) {
            final Matcher m = PATTERN_TIME.matcher(def);
            if (m.matches()) {
                hour = clamp(parseInt(m.group(1), hour), 0, 23);
                minute = clamp(parseInt(m.group(2), minute), 0, 59);
            }
        } else if (prompt.type == DateTimePrompt.Type.DATETIME_LOCAL) {
            final Matcher m = PATTERN_DATETIME.matcher(def);
            if (m.matches()) {
                year = clamp(parseInt(m.group(1), year), 1900, 2100);
                monthZeroBased = clamp(parseInt(m.group(2), 1) - 1, 0, 11);
                day = clamp(parseInt(m.group(3), 1), 1, 31);
                hour = clamp(parseInt(m.group(4), hour), 0, 23);
                minute = clamp(parseInt(m.group(5), minute), 0, 59);
            }
        } else if (prompt.type == DateTimePrompt.Type.MONTH) {
            final Matcher m = PATTERN_MONTH.matcher(def);
            if (m.matches()) {
                year = clamp(parseInt(m.group(1), year), 1900, 2100);
                monthZeroBased = clamp(parseInt(m.group(2), 1) - 1, 0, 11);
            }
        } else if (prompt.type == DateTimePrompt.Type.WEEK) {
            final Matcher m = PATTERN_WEEK.matcher(def);
            if (m.matches()) {
                year = clamp(parseInt(m.group(1), year), 1900, 2100);
                week = clamp(parseInt(m.group(2), week), 1, 53);
            }
        }

        final DatePicker datePicker = (prompt.type == DateTimePrompt.Type.DATE
                || prompt.type == DateTimePrompt.Type.DATETIME_LOCAL)
                ? new DatePicker(activity) : null;
        final TimePicker timePicker = (prompt.type == DateTimePrompt.Type.TIME
                || prompt.type == DateTimePrompt.Type.DATETIME_LOCAL)
                ? new TimePicker(activity) : null;
        final NumberPicker yearPicker;
        final NumberPicker secondaryPicker;

        if (datePicker != null) {
            datePicker.init(year, monthZeroBased, clampDayForMonth(year, monthZeroBased, day), null);
            final long minMs = parseDateBoundsMs(prompt.minValue);
            final long maxMs = parseDateBoundsMs(prompt.maxValue);
            if (minMs != Long.MIN_VALUE) datePicker.setMinDate(minMs);
            if (maxMs != Long.MIN_VALUE && (minMs == Long.MIN_VALUE || maxMs >= minMs)) {
                datePicker.setMaxDate(maxMs);
            }
        }
        if (timePicker != null) {
            timePicker.setIs24HourView(DateFormat.is24HourFormat(activity));
            timePicker.setHour(hour);
            timePicker.setMinute(minute);
        }

        if (prompt.type == DateTimePrompt.Type.DATETIME_LOCAL && datePicker != null && timePicker != null) {
            final LinearLayout tabRow = new LinearLayout(activity);
            tabRow.setOrientation(LinearLayout.HORIZONTAL);
            final LinearLayout.LayoutParams trLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            trLp.topMargin = dp(12);
            content.addView(tabRow, trLp);

            final TextView dateTab = BrowserDialogs.glassButton(
                    activity, activity.getString(R.string.picker_tab_date), BrowserDialogs.BTN_PRIMARY);
            final TextView timeTab = BrowserDialogs.glassButton(
                    activity, activity.getString(R.string.picker_tab_time), BrowserDialogs.BTN_NEUTRAL);
            final LinearLayout.LayoutParams dtlp = new LinearLayout.LayoutParams(0, dp(42), 1f);
            dtlp.setMarginEnd(dp(4));
            final LinearLayout.LayoutParams ttlp = new LinearLayout.LayoutParams(0, dp(42), 1f);
            ttlp.setMarginStart(dp(4));
            tabRow.addView(dateTab, dtlp);
            tabRow.addView(timeTab, ttlp);

            dateTab.setOnClickListener(v -> {
                datePicker.setVisibility(View.VISIBLE);
                timePicker.setVisibility(View.GONE);
                dateTab.setTextColor(0xFF93C5FD);
                dateTab.setBackgroundResource(R.drawable.bg_chip_selected);
                timeTab.setTextColor(0xF5FFFFFF);
                timeTab.setBackgroundResource(R.drawable.bg_glass_button);
            });
            timeTab.setOnClickListener(v -> {
                datePicker.setVisibility(View.GONE);
                timePicker.setVisibility(View.VISIBLE);
                timeTab.setTextColor(0xFF93C5FD);
                timeTab.setBackgroundResource(R.drawable.bg_chip_selected);
                dateTab.setTextColor(0xF5FFFFFF);
                dateTab.setBackgroundResource(R.drawable.bg_glass_button);
            });

            final LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            pLp.topMargin = dp(10);
            content.addView(datePicker, pLp);
            timePicker.setVisibility(View.GONE);
            content.addView(timePicker, pLp);
            yearPicker = null;
            secondaryPicker = null;
        } else if (datePicker != null) {
            final LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            pLp.topMargin = dp(10);
            content.addView(datePicker, pLp);
            yearPicker = null;
            secondaryPicker = null;
        } else if (timePicker != null) {
            final LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            pLp.topMargin = dp(10);
            content.addView(timePicker, pLp);
            yearPicker = null;
            secondaryPicker = null;
        } else {
            // MONTH or WEEK using side-by-side NumberPickers
            final LinearLayout cols = new LinearLayout(activity);
            cols.setOrientation(LinearLayout.HORIZONTAL);
            cols.setGravity(Gravity.CENTER);
            final LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            cLp.topMargin = dp(12);
            content.addView(cols, cLp);

            yearPicker = new NumberPicker(activity);
            yearPicker.setMinValue(1900);
            yearPicker.setMaxValue(2100);
            yearPicker.setValue(year);
            yearPicker.setWrapSelectorWheel(false);

            secondaryPicker = new NumberPicker(activity);
            if (prompt.type == DateTimePrompt.Type.MONTH) {
                secondaryPicker.setMinValue(1);
                secondaryPicker.setMaxValue(12);
                final String[] shortMonths = new DateFormatSymbols().getShortMonths();
                final String[] monthLabels = new String[12];
                for (int i = 0; i < 12; i++) {
                    final String mName = (shortMonths != null && i < shortMonths.length)
                            ? shortMonths[i] : String.valueOf(i + 1);
                    monthLabels[i] = String.format(Locale.US, "%02d \u00b7 %s", i + 1, mName);
                }
                secondaryPicker.setDisplayedValues(monthLabels);
                secondaryPicker.setValue(monthZeroBased + 1);
            } else {
                secondaryPicker.setMinValue(1);
                secondaryPicker.setMaxValue(53);
                final String[] weekLabels = new String[53];
                for (int i = 0; i < 53; i++) {
                    weekLabels[i] = String.format(Locale.US, "W%02d", i + 1);
                }
                secondaryPicker.setDisplayedValues(weekLabels);
                secondaryPicker.setValue(week);
            }

            cols.addView(wrapLabeledNumberPicker(
                    activity.getString(R.string.picker_year_label), yearPicker),
                    new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            cols.addView(wrapLabeledNumberPicker(
                    activity.getString(prompt.type == DateTimePrompt.Type.MONTH
                            ? R.string.picker_month_label : R.string.picker_week_label),
                    secondaryPicker),
                    new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }

        // Action row: Clear | Cancel | Set
        final LinearLayout actionRow = new LinearLayout(activity);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        final LinearLayout.LayoutParams arLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        arLp.topMargin = dp(16);
        actionRow.setLayoutParams(arLp);

        final TextView clearBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_clear), BrowserDialogs.BTN_NEUTRAL);
        final TextView cancelBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
        final TextView setBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_set), BrowserDialogs.BTN_PRIMARY);

        final LinearLayout.LayoutParams b1 = new LinearLayout.LayoutParams(0, dp(48), 1f);
        b1.setMarginEnd(dp(4));
        final LinearLayout.LayoutParams b2 = new LinearLayout.LayoutParams(0, dp(48), 1f);
        b2.setMarginStart(dp(4));
        b2.setMarginEnd(dp(4));
        final LinearLayout.LayoutParams b3 = new LinearLayout.LayoutParams(0, dp(48), 1f);
        b3.setMarginStart(dp(4));

        actionRow.addView(clearBtn, b1);
        actionRow.addView(cancelBtn, b2);
        actionRow.addView(setBtn, b3);
        content.addView(actionRow);

        final Dialog d = BrowserDialogs.createGlassDialog(activity, content, true, 0.92f);
        final Runnable dismissAction = () -> {
            if (once.fire()) result.complete(prompt.dismiss());
        };
        clearBtn.setOnClickListener(v -> {
            if (once.fire()) result.complete(prompt.confirm(""));
            d.dismiss();
        });
        cancelBtn.setOnClickListener(v -> {
            dismissAction.run();
            d.dismiss();
        });
        setBtn.setOnClickListener(v -> {
            if (once.fire()) {
                final String formatted;
                if (prompt.type == DateTimePrompt.Type.DATE && datePicker != null) {
                    formatted = String.format(Locale.US, "%04d-%02d-%02d",
                            datePicker.getYear(), datePicker.getMonth() + 1, datePicker.getDayOfMonth());
                } else if (prompt.type == DateTimePrompt.Type.TIME && timePicker != null) {
                    formatted = String.format(Locale.US, "%02d:%02d",
                            timePicker.getHour(), timePicker.getMinute());
                } else if (prompt.type == DateTimePrompt.Type.DATETIME_LOCAL
                        && datePicker != null && timePicker != null) {
                    formatted = String.format(Locale.US, "%04d-%02d-%02dT%02d:%02d",
                            datePicker.getYear(), datePicker.getMonth() + 1, datePicker.getDayOfMonth(),
                            timePicker.getHour(), timePicker.getMinute());
                } else if (prompt.type == DateTimePrompt.Type.MONTH
                        && yearPicker != null && secondaryPicker != null) {
                    formatted = String.format(Locale.US, "%04d-%02d",
                            yearPicker.getValue(), secondaryPicker.getValue());
                } else if (prompt.type == DateTimePrompt.Type.WEEK
                        && yearPicker != null && secondaryPicker != null) {
                    formatted = String.format(Locale.US, "%04d-W%02d",
                            yearPicker.getValue(), secondaryPicker.getValue());
                } else {
                    formatted = "";
                }
                result.complete(prompt.confirm(formatted));
            }
            d.dismiss();
        });
        d.setOnCancelListener(x -> dismissAction.run());
        track(session, d, dismissAction);
        d.show();
        return result;
    }

    private LinearLayout wrapLabeledNumberPicker(String label, NumberPicker picker) {
        final LinearLayout col = new LinearLayout(activity);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        final TextView tv = new TextView(activity);
        tv.setText(label);
        tv.setTextColor(0x99FFFFFF);
        tv.setTextSize(12f);
        tv.setTypeface(tv.getTypeface(), Typeface.BOLD);
        col.addView(tv);
        col.addView(picker);
        return col;
    }

    private static int clampDayForMonth(int year, int monthZeroBased, int day) {
        final Calendar cal = Calendar.getInstance();
        cal.set(year, monthZeroBased, 1);
        final int max = cal.getActualMaximum(Calendar.DAY_OF_MONTH);
        return Math.min(Math.max(1, day), max);
    }

    static long parseDateBoundsMs(String raw) {
        if (raw == null || raw.isEmpty()) return Long.MIN_VALUE;
        final String s = raw.trim();
        final String datePart = s.length() >= 10 ? s.substring(0, 10) : s;
        try {
            final SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
            fmt.setLenient(false);
            final Date parsed = fmt.parse(datePart);
            return parsed != null ? parsed.getTime() : Long.MIN_VALUE;
        } catch (Exception ignored) {
            return Long.MIN_VALUE;
        }
    }

    private static int parseInt(String s, int fallback) {
        try {
            return Integer.parseInt(s);
        } catch (Exception e) {
            return fallback;
        }
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}
