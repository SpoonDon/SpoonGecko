package com.spoongecko.browser;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoSession;

import java.util.ArrayList;
import java.util.List;

/**
 * Constructs and tracks SpoonGecko's dark translucent glass dialogs (exit confirmation,
 * content/media permissions, site info, and reusable glass dialog builders).
 */
public final class BrowserDialogs {

    static final int BTN_NEUTRAL = 0;
    static final int BTN_PRIMARY = 1;
    static final int BTN_DANGER = 2;

    private final Activity activity;
    private final List<Dialog> activeDialogs = new ArrayList<>();

    public BrowserDialogs(Activity activity) {
        this.activity = activity;
    }

    private void track(Dialog d) {
        track(d, null);
    }

    private void track(Dialog d, Runnable onDismiss) {
        activeDialogs.add(d);
        d.setOnDismissListener(x -> {
            activeDialogs.remove(d);
            if (onDismiss != null) onDismiss.run();
        });
    }

    /** Dismisses everything still showing; called from onDestroy(). */
    public void dismissAll() {
        for (Dialog d : new ArrayList<>(activeDialogs)) {
            try {
                if (d.isShowing()) d.dismiss();
            } catch (Exception ignored) {
            }
        }
        activeDialogs.clear();
    }

    // ------------------------------------------------------------------
    // Reusable dark glass dialog builders
    // ------------------------------------------------------------------

    private static volatile Typeface cachedInterTypeface;

    static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    static Typeface interTypeface(Context ctx) {
        Typeface tf = cachedInterTypeface;
        if (tf == null && ctx != null) {
            try {
                tf = ctx.getApplicationContext().getResources().getFont(R.font.inter);
                cachedInterTypeface = tf;
            } catch (RuntimeException ignored) {
                return Typeface.DEFAULT;
            }
        }
        return tf != null ? tf : Typeface.DEFAULT;
    }

    static LinearLayout glassContent(Context ctx) {
        final LinearLayout content = new LinearLayout(ctx);
        content.setOrientation(LinearLayout.VERTICAL);
        final int pad = dp(ctx, 16);
        content.setPadding(pad, pad, pad, dp(ctx, 12));
        return content;
    }

    static TextView glassTitle(Context ctx, CharSequence title) {
        final TextView tv = new TextView(ctx);
        tv.setText(title);
        tv.setTextColor(0xF5FFFFFF);
        tv.setTextSize(17f);
        tv.setTypeface(tv.getTypeface(), Typeface.BOLD);
        return tv;
    }

    static TextView glassMessage(Context ctx, CharSequence message) {
        final TextView tv = new TextView(ctx);
        tv.setText(message);
        tv.setTextColor(0xB3FFFFFF);
        tv.setTextSize(13.5f);
        tv.setLineSpacing(0f, 1.25f);
        return tv;
    }

    static EditText glassInput(Context ctx, CharSequence hint, int inputType) {
        final EditText input = new EditText(ctx);
        input.setHint(hint);
        input.setInputType(inputType);
        input.setTextColor(0xF5FFFFFF);
        input.setHintTextColor(0x5CFFFFFF);
        input.setTextSize(14f);
        input.setBackgroundResource(R.drawable.bg_glass_input);
        final int ph = dp(ctx, 14);
        final int pv = dp(ctx, 10);
        input.setPadding(ph, pv, ph, pv);
        input.setMinHeight(dp(ctx, 48));
        return input;
    }

    static TextView glassButton(Context ctx, CharSequence label, int style) {
        final TextView b = new TextView(ctx);
        b.setText(label);
        b.setGravity(Gravity.CENTER);
        b.setTextSize(13.5f);
        b.setMaxLines(2);
        b.setEllipsize(TextUtils.TruncateAt.END);
        b.setTypeface(b.getTypeface(), Typeface.BOLD);
        b.setClickable(true);
        b.setFocusable(true);
        b.setMinHeight(dp(ctx, 48));
        final int ph = dp(ctx, 12);
        final int pv = dp(ctx, 6);
        b.setPadding(ph, pv, ph, pv);
        if (style == BTN_PRIMARY) {
            b.setTextColor(0xFF93C5FD);
            b.setBackgroundResource(R.drawable.bg_glass_button_blue);
        } else if (style == BTN_DANGER) {
            b.setTextColor(0xFFFF5E54);
            b.setBackgroundResource(R.drawable.bg_glass_button_red);
        } else {
            b.setTextColor(0xF5FFFFFF);
            b.setBackgroundResource(R.drawable.bg_glass_button);
        }
        return b;
    }

    static LinearLayout glassButtonRow(Context ctx, View negativeOrSecondary, View positiveOrPrimary) {
        final LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setBaselineAligned(false);
        final LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(ctx, 16);
        row.setLayoutParams(rlp);

        if (negativeOrSecondary != null) {
            final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            if (positiveOrPrimary != null) lp.setMarginEnd(dp(ctx, 6));
            row.addView(negativeOrSecondary, lp);
        }
        if (positiveOrPrimary != null) {
            final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            if (negativeOrSecondary != null) lp.setMarginStart(dp(ctx, 6));
            row.addView(positiveOrPrimary, lp);
        }
        return row;
    }

    static Dialog createGlassDialog(Activity activity, View content, boolean scrollable,
                                    float widthFraction) {
        final Dialog d = new Dialog(activity);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        d.setContentView(scrollable
                ? DialogFit.wrapGlassScroll(activity, content)
                : DialogFit.wrapGlassCard(activity, content));
        final Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setDimAmount(0.7f);
            w.setWindowAnimations(R.style.Animation_SpoonGecko_Dialog);
        }
        DialogFit.fitAndFollow(activity, d, widthFraction, 0f, null);
        return d;
    }

    static Dialog showGlassMessageDialog(
            Activity activity,
            CharSequence title,
            CharSequence message,
            CharSequence positiveLabel,
            int positiveStyle,
            Runnable onPositive,
            CharSequence negativeLabel,
            Runnable onNegative,
            Runnable onCancel) {
        final LinearLayout content = glassContent(activity);
        if (!TextUtils.isEmpty(title)) {
            content.addView(glassTitle(activity, title));
        }
        if (!TextUtils.isEmpty(message)) {
            final TextView msg = glassMessage(activity, message);
            final LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (!TextUtils.isEmpty(title)) mlp.topMargin = dp(activity, 8);
            content.addView(msg, mlp);
        }

        final Dialog d = createGlassDialog(activity, content, true, 0.88f);
        final TextView negBtn = !TextUtils.isEmpty(negativeLabel)
                ? glassButton(activity, negativeLabel, BTN_NEUTRAL) : null;
        final TextView posBtn = !TextUtils.isEmpty(positiveLabel)
                ? glassButton(activity, positiveLabel, positiveStyle) : null;

        if (negBtn != null) {
            negBtn.setOnClickListener(v -> {
                if (onNegative != null) onNegative.run();
                d.dismiss();
            });
        }
        if (posBtn != null) {
            posBtn.setOnClickListener(v -> {
                if (onPositive != null) onPositive.run();
                d.dismiss();
            });
        }
        if (negBtn != null || posBtn != null) {
            content.addView(glassButtonRow(activity, negBtn, posBtn));
        }
        if (onCancel != null) {
            d.setOnCancelListener(dlg -> onCancel.run());
        }
        d.show();
        return d;
    }

    // ------------------------------------------------------------------
    // Exit
    // ------------------------------------------------------------------
    public Dialog showExitConfirmation(Runnable onConfirmExit) {
        Dialog d = new Dialog(activity);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        d.setContentView(R.layout.dialog_exit);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setDimAmount(0.7f);
            w.setWindowAnimations(R.style.Animation_SpoonGecko_Dialog);
        }
        DialogFit.fitAndFollow(activity, d, 0.85f, 0f, null);
        TextView cancel = d.findViewById(R.id.btn_cancel);
        TextView exit = d.findViewById(R.id.btn_exit);
        cancel.setOnClickListener(v -> d.dismiss());
        exit.setOnClickListener(v -> { d.dismiss(); onConfirmExit.run(); });

        track(d);
        d.show();
        return d;
    }

    public interface DecisionCallback {
        void onDecision(boolean allowed, boolean remember);
    }

    // ------------------------------------------------------------------
    // Content permission (geolocation, notifications, autoplay, ...)
    // ------------------------------------------------------------------
    public void showContentPermissionDialog(String uri, int type,
                                            GeckoResult<Integer> result) {
        showContentPermissionDialog(uri, type, result, null);
    }

    public void showContentPermissionDialog(String uri, int type,
                                            GeckoResult<Integer> result,
                                            Runnable onAllowed) {
        showContentPermissionDialog(uri, type, result, onAllowed, false, false, null);
    }

    public void showContentPermissionDialog(String uri, int type,
                                            GeckoResult<Integer> result,
                                            Runnable onAllowed,
                                            boolean showRemember,
                                            boolean isPrivate,
                                            DecisionCallback onDecision) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            result.complete(GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY);
            return;
        }

        final String safeUri = uri == null ? "" : uri;
        String host;
        try { host = new java.net.URI(safeUri).getHost(); }
        catch (Exception e) { host = safeUri; }
        if (host == null || host.isEmpty()) host = safeUri;

        final int whatRes;
        switch (type) {
            case GeckoSession.PermissionDelegate.PERMISSION_GEOLOCATION:
                whatRes = R.string.perm_location; break;
            case GeckoSession.PermissionDelegate.PERMISSION_DESKTOP_NOTIFICATION:
                whatRes = R.string.perm_notifications; break;
            case GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE:
                whatRes = R.string.perm_autoplay_audio; break;
            case GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE:
                whatRes = R.string.perm_autoplay_video; break;
            case GeckoSession.PermissionDelegate.PERMISSION_PERSISTENT_STORAGE:
                whatRes = R.string.perm_storage; break;
            case GeckoSession.PermissionDelegate.PERMISSION_MEDIA_KEY_SYSTEM_ACCESS:
                whatRes = R.string.perm_drm; break;
            case GeckoSession.PermissionDelegate.PERMISSION_STORAGE_ACCESS:
                whatRes = R.string.perm_cookies; break;
            case GeckoSession.PermissionDelegate.PERMISSION_TRACKING:
                whatRes = R.string.perm_tracking; break;
            case GeckoSession.PermissionDelegate.PERMISSION_XR:
                whatRes = R.string.perm_xr; break;
            case GeckoSession.PermissionDelegate.PERMISSION_LOCAL_DEVICE_ACCESS:
                whatRes = R.string.perm_local_device; break;
            case GeckoSession.PermissionDelegate.PERMISSION_LOCAL_NETWORK_ACCESS:
                whatRes = R.string.perm_local_network; break;
            default:
                whatRes = R.string.perm_generic; break;
        }

        final Runnable hook = onAllowed;
        final boolean[] answered = {false};
        if (!showRemember || onDecision == null) {
            final Runnable deny = () -> {
                if (answered[0]) return;
                answered[0] = true;
                result.complete(GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY);
            };
            final Dialog d = showGlassMessageDialog(
                    activity,
                    activity.getString(R.string.perm_dialog_title),
                    activity.getString(R.string.perm_dialog_message, host, activity.getString(whatRes)),
                    activity.getString(R.string.action_allow),
                    BTN_PRIMARY,
                    () -> {
                        if (answered[0]) return;
                        answered[0] = true;
                        result.complete(GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW);
                        if (hook != null) hook.run();
                    },
                    activity.getString(R.string.action_block),
                    deny,
                    deny);
            track(d, deny);
            return;
        }

        final Runnable denyOnDismiss = () -> {
            if (answered[0]) return;
            answered[0] = true;
            result.complete(GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY);
        };
        final Dialog d = showRememberPermissionDialog(
                host,
                activity.getString(R.string.perm_dialog_message, host, activity.getString(whatRes)),
                isPrivate,
                remember -> {
                    if (answered[0]) return;
                    answered[0] = true;
                    onDecision.onDecision(true, remember);
                    result.complete(GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW);
                    if (hook != null) hook.run();
                },
                (remember, fromCancel) -> {
                    if (answered[0]) return;
                    answered[0] = true;
                    if (!fromCancel) onDecision.onDecision(false, remember);
                    result.complete(GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY);
                });
        track(d, denyOnDismiss);
    }

    // ------------------------------------------------------------------
    // Media permission (camera / microphone)
    // ------------------------------------------------------------------
    public void showMediaPermissionDialog(String uri,
            GeckoSession.PermissionDelegate.MediaSource[] video,
            GeckoSession.PermissionDelegate.MediaSource[] audio,
            GeckoSession.PermissionDelegate.MediaCallback callback) {
        showMediaPermissionDialog(uri, video, audio, callback, false, false, null);
    }

    public void showMediaPermissionDialog(String uri,
            GeckoSession.PermissionDelegate.MediaSource[] video,
            GeckoSession.PermissionDelegate.MediaSource[] audio,
            GeckoSession.PermissionDelegate.MediaCallback callback,
            boolean showRemember,
            boolean isPrivate,
            DecisionCallback onDecision) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            callback.reject();
            return;
        }

        final String safeUri = uri == null ? "" : uri;
        String host;
        try { host = new java.net.URI(safeUri).getHost(); }
        catch (Exception e) { host = safeUri; }
        if (host == null || host.isEmpty()) host = safeUri;

        final boolean wantsCamera = video != null && video.length > 0;
        final boolean wantsMic = audio != null && audio.length > 0;
        final int whatRes;
        if (wantsCamera && wantsMic) whatRes = R.string.perm_camera_and_mic;
        else if (wantsCamera) whatRes = R.string.perm_camera;
        else if (wantsMic) whatRes = R.string.perm_mic;
        else { callback.reject(); return; }

        final boolean[] answered = {false};
        if (!showRemember || onDecision == null) {
            final Runnable reject = () -> {
                if (answered[0]) return;
                answered[0] = true;
                callback.reject();
            };
            final Dialog d = showGlassMessageDialog(
                    activity,
                    activity.getString(R.string.perm_dialog_title),
                    activity.getString(R.string.perm_dialog_message, host, activity.getString(whatRes)),
                    activity.getString(R.string.action_allow),
                    BTN_PRIMARY,
                    () -> {
                        if (answered[0]) return;
                        answered[0] = true;
                        callback.grant(wantsCamera ? video[0] : null,
                                wantsMic ? audio[0] : null);
                    },
                    activity.getString(R.string.action_block),
                    reject,
                    reject);
            track(d, reject);
            return;
        }

        final Runnable rejectOnDismiss = () -> {
            if (answered[0]) return;
            answered[0] = true;
            callback.reject();
        };
        final Dialog d = showRememberPermissionDialog(
                host,
                activity.getString(R.string.perm_dialog_message, host, activity.getString(whatRes)),
                isPrivate,
                remember -> {
                    if (answered[0]) return;
                    answered[0] = true;
                    onDecision.onDecision(true, remember);
                    callback.grant(wantsCamera ? video[0] : null,
                            wantsMic ? audio[0] : null);
                },
                (remember, fromCancel) -> {
                    if (answered[0]) return;
                    answered[0] = true;
                    if (!fromCancel) onDecision.onDecision(false, remember);
                    callback.reject();
                });
        track(d, rejectOnDismiss);
    }

    private interface DenyAction {
        void onDeny(boolean remember, boolean fromCancel);
    }

    private Dialog showRememberPermissionDialog(
            String host,
            CharSequence message,
            boolean isPrivate,
            java.util.function.Consumer<Boolean> onAllow,
            DenyAction onDeny) {
        final LinearLayout content = glassContent(activity);
        content.addView(glassTitle(activity, activity.getString(R.string.perm_dialog_title)));
        final TextView msg = glassMessage(activity, message);
        final LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = dp(activity, 8);
        content.addView(msg, mlp);

        final android.widget.CheckBox rememberCb = new android.widget.CheckBox(activity);
        rememberCb.setText(isPrivate
                ? activity.getString(R.string.perm_remember_session)
                : activity.getString(R.string.perm_remember_site, host));
        rememberCb.setTextColor(0xD9FFFFFF);
        rememberCb.setTextSize(13f);
        rememberCb.setButtonTintList(android.content.res.ColorStateList.valueOf(0xFF93C5FD));
        rememberCb.setChecked(false);
        rememberCb.setMinHeight(dp(activity, 48));
        final LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = dp(activity, 8);
        content.addView(rememberCb, clp);

        final Dialog d = createGlassDialog(activity, content, true, 0.88f);
        final TextView blockBtn = glassButton(
                activity, activity.getString(R.string.action_block), BTN_NEUTRAL);
        final TextView allowBtn = glassButton(
                activity, activity.getString(R.string.action_allow), BTN_PRIMARY);
        blockBtn.setOnClickListener(v -> {
            onDeny.onDeny(rememberCb.isChecked(), false);
            d.dismiss();
        });
        allowBtn.setOnClickListener(v -> {
            onAllow.accept(rememberCb.isChecked());
            d.dismiss();
        });
        d.setOnCancelListener(dlg -> onDeny.onDeny(false, true));
        content.addView(glassButtonRow(activity, blockBtn, allowBtn));
        d.show();
        return d;
    }

    public void showSelectableTextDialog(String text, Runnable onSearch) {
        if (activity.isFinishing() || activity.isDestroyed() || TextUtils.isEmpty(text)) return;
        final LinearLayout content = glassContent(activity);
        content.addView(glassTitle(activity, activity.getString(R.string.selectable_text_dialog_title)));

        final TextView body = new TextView(activity);
        body.setText(text);
        body.setTextColor(0xF5FFFFFF);
        body.setTextSize(14.5f);
        body.setLineSpacing(0f, 1.3f);
        body.setTypeface(interTypeface(activity));
        body.setTextIsSelectable(true);
        body.setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10));
        body.setBackgroundResource(R.drawable.bg_glass_input);
        final LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(activity, 10);
        content.addView(body, blp);

        final Dialog d = createGlassDialog(activity, content, true, 0.88f);
        final TextView copyBtn = glassButton(activity, "Copy all", BTN_PRIMARY);
        final TextView searchBtn = onSearch != null ? glassButton(activity, "Search", BTN_NEUTRAL) : null;
        copyBtn.setOnClickListener(v -> {
            PopupsController.copyToClipboard(activity, text, "Text");
            d.dismiss();
        });
        if (searchBtn != null) {
            searchBtn.setOnClickListener(v -> {
                d.dismiss();
                onSearch.run();
            });
        }
        content.addView(glassButtonRow(activity, searchBtn, copyBtn));
        track(d);
        d.show();
    }
}
