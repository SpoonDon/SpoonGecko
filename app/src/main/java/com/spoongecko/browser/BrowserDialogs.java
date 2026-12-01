package com.spoongecko.browser;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.Window;
import android.widget.TextView;

import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoSession;

import java.util.ArrayList;
import java.util.List;

/**
 * Constructs and shows browser dialogs: exit confirmation, the content-permission
 * prompt, and the media (camera/microphone) permission prompt.
 *
 * [M8] Every shown dialog is tracked and can be dismissed in bulk from
 * MainActivity.onDestroy(), so no window is leaked when the activity dies
 * with a dialog on screen (which used to crash with
 * "android.view.WindowLeaked" / "has leaked window").
 */
public final class BrowserDialogs {

    private final Activity activity;
    private final List<Dialog> activeDialogs = new ArrayList<>();   // [M8]

    public BrowserDialogs(Activity activity) {
        this.activity = activity;
    }

    private void track(Dialog d) {
        activeDialogs.add(d);
        d.setOnDismissListener(x -> activeDialogs.remove(d));
    }

    /** [M8] Dismiss everything still showing; called from onDestroy(). */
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
        // [RESIZE] 85% of the app window's width, and again whenever the window is resized.
        DialogFit.fitAndFollow(activity, d, 0.85f, 0f, null);
        TextView cancel = d.findViewById(R.id.btn_cancel);
        TextView exit = d.findViewById(R.id.btn_exit);
        cancel.setOnClickListener(v -> d.dismiss());
        exit.setOnClickListener(v -> { d.dismiss(); onConfirmExit.run(); });

        track(d);                                   // [M8]
        d.show();
        return d;
    }

    // ------------------------------------------------------------------
    // Content permission (geolocation, notifications, autoplay, ...)
    // ------------------------------------------------------------------
    public void showContentPermissionDialog(String uri, int type,
                                            GeckoResult<Integer> result) {
        showContentPermissionDialog(uri, type, result, null);
    }

    /**
     * @param onAllowed optional hook run when the user taps "Allow" (used to
     *                  request the Android POST_NOTIFICATIONS runtime permission
     *                  for site notifications).
     */
    public void showContentPermissionDialog(String uri, int type,
                                            GeckoResult<Integer> result,
                                            Runnable onAllowed) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            result.complete(GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY);
            return;
        }

        String host;
        try { host = new java.net.URI(uri).getHost(); }
        catch (Exception e) { host = uri; }
        if (host == null) host = uri;

        String what;
        switch (type) {
            case GeckoSession.PermissionDelegate.PERMISSION_GEOLOCATION:
                what = "your location"; break;
            case GeckoSession.PermissionDelegate.PERMISSION_DESKTOP_NOTIFICATION:
                what = "notifications"; break;
            case GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE:
                what = "play audio"; break;
            case GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE:
                what = "play video"; break;
            case GeckoSession.PermissionDelegate.PERMISSION_PERSISTENT_STORAGE:
                what = "store data on this device"; break;
            case GeckoSession.PermissionDelegate.PERMISSION_MEDIA_KEY_SYSTEM_ACCESS:
                what = "use DRM"; break;
            case GeckoSession.PermissionDelegate.PERMISSION_STORAGE_ACCESS:
                what = "access first-party cookies"; break;
            case GeckoSession.PermissionDelegate.PERMISSION_TRACKING:
                what = "disable tracking protection"; break;
            case GeckoSession.PermissionDelegate.PERMISSION_XR:
                what = "use WebXR"; break;
            default:
                what = "this permission"; break;
        }

        final Runnable hook = onAllowed;
        final boolean[] answered = {false};
        track(new AlertDialog.Builder(activity)
                .setTitle("Permission request")
                .setMessage(host + " wants to use " + what + ".")
                .setPositiveButton("Allow", (dlg, w2) -> {
                    if (answered[0]) return;
                    answered[0] = true;
                    result.complete(
                            GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW);
                    if (hook != null) hook.run();          // [S3]
                })
                .setNegativeButton("Block", (dlg, w2) -> {
                    if (answered[0]) return;
                    answered[0] = true;
                    result.complete(
                            GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY);
                })
                .setOnCancelListener(dlg -> {
                    if (answered[0]) return;
                    answered[0] = true;
                    result.complete(
                            GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY);
                })
                .show());
    }

    // ------------------------------------------------------------------
    // Media permission (camera / microphone) — [H3]
    // ------------------------------------------------------------------
    public void showMediaPermissionDialog(String uri,
            GeckoSession.PermissionDelegate.MediaSource[] video,
            GeckoSession.PermissionDelegate.MediaSource[] audio,
            GeckoSession.PermissionDelegate.MediaCallback callback) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            callback.reject();
            return;
        }

        String host;
        try { host = new java.net.URI(uri).getHost(); }
        catch (Exception e) { host = uri; }
        if (host == null) host = uri;

        final boolean wantsCamera = video != null && video.length > 0;
        final boolean wantsMic = audio != null && audio.length > 0;
        String what;
        if (wantsCamera && wantsMic) what = "use your camera and microphone";
        else if (wantsCamera) what = "use your camera";
        else if (wantsMic) what = "use your microphone";
        else { callback.reject(); return; }

        final boolean[] answered = {false};
        track(new AlertDialog.Builder(activity)
                .setTitle("Permission request")
                .setMessage(host + " wants to " + what + ".")
                .setPositiveButton("Allow", (dlg, w) -> {
                    if (answered[0]) return;
                    answered[0] = true;
                    // MediaSource objects must be the originals from the request.
                    callback.grant(wantsCamera ? video[0] : null,
                            wantsMic ? audio[0] : null);
                })
                .setNegativeButton("Block", (dlg, w) -> {
                    if (answered[0]) return;
                    answered[0] = true;
                    callback.reject();
                })
                .setOnCancelListener(dlg -> {
                    if (answered[0]) return;
                    answered[0] = true;
                    callback.reject();
                })
                .show());
    }
}
