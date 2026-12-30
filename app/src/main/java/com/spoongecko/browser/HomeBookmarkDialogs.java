package com.spoongecko.browser;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Dark-glass action menu, edit/add dialog, and delete confirmation for homepage
 * Quick Access bookmarks. Tracks open dialogs so Activity.onDestroy() dismisses
 * everything cleanly without leaked windows.
 */
final class HomeBookmarkDialogs {

    interface Actions {
        void onOpenInNewTab(String url);
        void onOpenInIncognitoTab(String url);
        void onOpenInNewWindow(String url);
        void onOpenInIncognitoWindow(String url);
        void onChanged();
    }

    private final Activity activity;
    private final BookmarkRepository repository;
    private final List<Dialog> activeDialogs = new ArrayList<>();

    HomeBookmarkDialogs(Activity activity, BookmarkRepository repository) {
        this.activity = activity;
        this.repository = repository;
    }

    void dismissAll() {
        for (Dialog d : new ArrayList<>(activeDialogs)) {
            try {
                if (d.isShowing()) d.dismiss();
            } catch (Exception ignored) { }
        }
        activeDialogs.clear();
    }

    private void track(Dialog d) {
        activeDialogs.add(d);
        d.setOnDismissListener(x -> activeDialogs.remove(d));
    }

    static String displayTitle(BookmarkEntity item) {
        if (item == null) return "";
        if (!TextUtils.isEmpty(item.title)) return item.title.trim();
        final String host = hostLabel(item.url);
        if (!host.isEmpty()) return host;
        return SuggestionRanker.shortUrl(item.url == null ? "" : item.url);
    }

    static String hostLabel(String url) {
        if (TextUtils.isEmpty(url)) return "";
        try {
            final String parsed = Uri.parse(url).getHost();
            if (parsed != null) {
                return parsed.startsWith("www.") ? parsed.substring(4) : parsed;
            }
        } catch (RuntimeException ignored) { }
        return "";
    }

    void showActionsDialog(final BookmarkEntity item, final int accentColor, final Actions actions) {
        if (item == null || TextUtils.isEmpty(item.url)
                || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }

        final String title = displayTitle(item);
        final String host = hostLabel(item.url);
        final String subtitle = !host.isEmpty() ? host : SuggestionRanker.shortUrl(item.url);

        final LinearLayout content = BrowserDialogs.glassContent(activity);
        content.addView(buildHeader(item, title, subtitle, accentColor));

        final Dialog[] ref = new Dialog[1];
        final boolean[] acted = {false};
        final Runnable safeOpenGuard = () -> {
            Toast.makeText(activity,
                    activity.getString(R.string.bookmark_invalid_url_toast),
                    Toast.LENGTH_SHORT).show();
        };
        final boolean validWebUrl = BookmarkRepository.isBookmarkable(item.url, null);

        addActionRow(content, R.drawable.ic_new_tab,
                activity.getString(R.string.bookmark_action_new_tab), false, false, () -> {
                    if (acted[0]) return;
                    acted[0] = true;
                    dismissDialog(ref[0]);
                    if (validWebUrl) actions.onOpenInNewTab(item.url);
                    else safeOpenGuard.run();
                });
        addActionRow(content, R.drawable.ic_incognito,
                activity.getString(R.string.bookmark_action_incognito_tab), false, false, () -> {
                    if (acted[0]) return;
                    acted[0] = true;
                    dismissDialog(ref[0]);
                    if (validWebUrl) actions.onOpenInIncognitoTab(item.url);
                    else safeOpenGuard.run();
                });
        addActionRow(content, R.drawable.ic_new_window,
                activity.getString(R.string.bookmark_action_new_window), false, false, () -> {
                    if (acted[0]) return;
                    acted[0] = true;
                    dismissDialog(ref[0]);
                    if (validWebUrl) actions.onOpenInNewWindow(item.url);
                    else safeOpenGuard.run();
                });
        addActionRow(content, R.drawable.ic_incognito_window,
                activity.getString(R.string.bookmark_action_incognito_window), false, false, () -> {
                    if (acted[0]) return;
                    acted[0] = true;
                    dismissDialog(ref[0]);
                    if (validWebUrl) actions.onOpenInIncognitoWindow(item.url);
                    else safeOpenGuard.run();
                });

        addDivider(content);

        addActionRow(content, R.drawable.ic_copy,
                activity.getString(R.string.bookmark_action_copy_link), false, false, () -> {
                    if (acted[0]) return;
                    acted[0] = true;
                    dismissDialog(ref[0]);
                    copyLink(item.url);
                });
        addActionRow(content, R.drawable.ic_edit,
                activity.getString(R.string.bookmark_action_edit), false, false, () -> {
                    if (acted[0]) return;
                    acted[0] = true;
                    dismissDialog(ref[0]);
                    showEditDialog(item, actions::onChanged);
                });
        addActionRow(content, R.drawable.ic_delete,
                activity.getString(R.string.bookmark_action_delete), true, false, () -> {
                    if (acted[0]) return;
                    acted[0] = true;
                    dismissDialog(ref[0]);
                    confirmDelete(item, title, actions::onChanged);
                });

        final TextView cancel = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
        final LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = dp(10);
        cancel.setOnClickListener(v -> {
            if (acted[0]) return;
            acted[0] = true;
            dismissDialog(ref[0]);
        });
        MotionPolish.attachPressScale(cancel, 0.96f);
        content.addView(cancel, clp);

        final Dialog d = BrowserDialogs.createGlassDialog(activity, content, true, 0.86f);
        ref[0] = d;
        track(d);
        d.show();
    }

    void showEditDialog(final BookmarkEntity existing, final Runnable onChanged) {
        if (repository == null || activity.isFinishing() || activity.isDestroyed()) return;
        final boolean isEdit = existing != null;

        final LinearLayout content = BrowserDialogs.glassContent(activity);
        content.addView(BrowserDialogs.glassTitle(activity, activity.getString(
                isEdit ? R.string.bookmark_edit_title : R.string.bookmark_add_title)));

        final EditText titleInput = BrowserDialogs.glassInput(
                activity,
                activity.getString(R.string.bookmark_title_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        titleInput.setSingleLine(true);
        titleInput.setImeOptions(EditorInfo.IME_ACTION_NEXT);
        if (isEdit && !TextUtils.isEmpty(existing.title)) {
            titleInput.setText(existing.title);
            titleInput.setSelection(titleInput.getText().length());
        }
        final LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(14);
        content.addView(titleInput, tlp);

        final EditText urlInput = BrowserDialogs.glassInput(
                activity,
                activity.getString(R.string.bookmark_url_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        urlInput.setSingleLine(true);
        urlInput.setImeOptions(EditorInfo.IME_ACTION_DONE);
        if (isEdit && !TextUtils.isEmpty(existing.url)) {
            urlInput.setText(existing.url);
        }
        final LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ulp.topMargin = dp(10);
        content.addView(urlInput, ulp);

        final TextView cancelBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
        final TextView saveBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.bookmark_save), BrowserDialogs.BTN_PRIMARY);
        MotionPolish.attachPressScale(cancelBtn, 0.95f);
        MotionPolish.attachPressScale(saveBtn, 0.95f);
        content.addView(BrowserDialogs.glassButtonRow(activity, cancelBtn, saveBtn));

        final Dialog d = BrowserDialogs.createGlassDialog(activity, content, true, 0.88f);
        track(d);

        final boolean[] saving = {false};
        final Runnable submit = () -> {
            if (saving[0] || !d.isShowing()) return;
            final String rawTitle = titleInput.getText().toString().trim();
            final String rawUrl = urlInput.getText().toString().trim();
            final String normalizedUrl = BookmarkRepository.normalizeInputUrl(rawUrl);

            if (!BookmarkRepository.isBookmarkable(normalizedUrl, rawTitle)) {
                Toast.makeText(activity,
                        activity.getString(R.string.bookmark_invalid_url_toast),
                        Toast.LENGTH_SHORT).show();
                urlInput.requestFocus();
                return;
            }

            saving[0] = true;
            saveBtn.setEnabled(false);
            if (isEdit) {
                repository.updateBookmark(existing, rawTitle, normalizedUrl, result -> {
                    if (result == BookmarkRepository.UpdateResult.UPDATED && onChanged != null) {
                        onChanged.run();
                    }
                    if (activity.isFinishing() || activity.isDestroyed() || !d.isShowing()) return;
                    if (result == BookmarkRepository.UpdateResult.UPDATED) {
                        dismissDialog(d);
                        Toast.makeText(activity,
                                activity.getString(R.string.bookmark_updated_toast),
                                Toast.LENGTH_SHORT).show();
                    } else {
                        saving[0] = false;
                        saveBtn.setEnabled(true);
                        Toast.makeText(activity, activity.getString(
                                result == BookmarkRepository.UpdateResult.DUPLICATE_URL
                                        ? R.string.bookmark_duplicate_toast
                                        : R.string.bookmark_invalid_url_toast),
                                Toast.LENGTH_SHORT).show();
                    }
                });
            } else {
                repository.addBookmarkIfAbsent(normalizedUrl, rawTitle, result -> {
                    if (result == BookmarkRepository.UpdateResult.UPDATED && onChanged != null) {
                        onChanged.run();
                    }
                    if (activity.isFinishing() || activity.isDestroyed() || !d.isShowing()) return;
                    if (result == BookmarkRepository.UpdateResult.UPDATED) {
                        dismissDialog(d);
                        Toast.makeText(activity,
                                activity.getString(R.string.bookmark_saved_toast),
                                Toast.LENGTH_SHORT).show();
                    } else {
                        saving[0] = false;
                        saveBtn.setEnabled(true);
                        Toast.makeText(activity, activity.getString(
                                result == BookmarkRepository.UpdateResult.DUPLICATE_URL
                                        ? R.string.bookmark_duplicate_toast
                                        : R.string.bookmark_invalid_url_toast),
                                Toast.LENGTH_SHORT).show();
                    }
                });
            }
        };

        titleInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_NEXT) {
                urlInput.requestFocus();
                return true;
            }
            return false;
        });
        urlInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE
                    || actionId == EditorInfo.IME_ACTION_GO
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    && event.getAction() == KeyEvent.ACTION_DOWN)) {
                submit.run();
                return true;
            }
            return false;
        });

        cancelBtn.setOnClickListener(v -> dismissDialog(d));
        saveBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            submit.run();
        });

        d.show();
    }

    private void confirmDelete(final BookmarkEntity item, final String title, final Runnable onChanged) {
        final boolean[] deleting = {false};
        final Dialog confirm = BrowserDialogs.showGlassMessageDialog(
                activity,
                activity.getString(R.string.bookmark_delete_confirm_title),
                activity.getString(R.string.bookmark_delete_confirm_message, title),
                activity.getString(R.string.action_delete),
                BrowserDialogs.BTN_DANGER,
                () -> {
                    if (deleting[0]) return;
                    deleting[0] = true;
                    repository.deleteBookmark(item, () -> {
                        if (activity.isFinishing() || activity.isDestroyed()) return;
                        Toast.makeText(activity,
                                activity.getString(R.string.bookmark_deleted_toast),
                                Toast.LENGTH_SHORT).show();
                        if (onChanged != null) onChanged.run();
                    });
                },
                activity.getString(R.string.action_cancel),
                null,
                null);
        // BrowserDialogs.showGlassMessageDialog already calls d.show(); only track it for onDestroy cleanup.
        track(confirm);
    }

    private void copyLink(String url) {
        try {
            final ClipboardManager cm = (ClipboardManager)
                    activity.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("url", url));
                Toast.makeText(activity,
                        activity.getString(R.string.bookmark_link_copied_toast),
                        Toast.LENGTH_SHORT).show();
            }
        } catch (RuntimeException ignored) { }
    }

    private View buildHeader(BookmarkEntity item, String title, String subtitle, int accentColor) {
        final LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(2), dp(2), dp(2), dp(10));

        final int badgeSize = dp(40);
        final FrameLayout iconBox = new FrameLayout(activity);
        final GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setCornerRadius(dp(12));
        badgeBg.setColor((accentColor & 0x00FFFFFF) | 0x38000000);
        badgeBg.setStroke(Math.max(1, dp(1)), (accentColor & 0x00FFFFFF) | 0x66000000);

        final String key = hostLabel(item.url).isEmpty() ? title : hostLabel(item.url);
        final char firstChar = key.isEmpty() ? '?' : key.charAt(0);
        final TextView letter = new TextView(activity);
        letter.setGravity(Gravity.CENTER);
        letter.setText(Character.isLetterOrDigit(firstChar)
                ? String.valueOf(firstChar).toUpperCase(Locale.ROOT) : "\u2022");
        letter.setTextColor(0xF5FFFFFF);
        letter.setTextSize(16f);
        letter.setTypeface(letter.getTypeface(), Typeface.BOLD);
        letter.setBackground(badgeBg);
        iconBox.addView(letter, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        final ImageView favicon = new ImageView(activity);
        favicon.setScaleType(ImageView.ScaleType.CENTER_CROP);
        FaviconStore.applyRoundedOutline(favicon, 12f);
        iconBox.addView(favicon, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        FaviconStore.get(activity).bindInto(favicon, item.url, 0, true);
        header.addView(iconBox, new LinearLayout.LayoutParams(badgeSize, badgeSize));

        final LinearLayout textCol = new LinearLayout(activity);
        textCol.setOrientation(LinearLayout.VERTICAL);
        final LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        clp.setMarginStart(dp(12));

        final TextView titleView = new TextView(activity);
        titleView.setText(title);
        titleView.setTextColor(0xF5FFFFFF);
        titleView.setTextSize(15.5f);
        titleView.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        textCol.addView(titleView);

        final TextView subView = new TextView(activity);
        subView.setText(subtitle);
        subView.setTextColor(0x8CFFFFFF);
        subView.setTextSize(12f);
        subView.setTypeface(BrowserDialogs.interTypeface(activity));
        subView.setSingleLine(true);
        subView.setEllipsize(TextUtils.TruncateAt.END);
        final LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(2);
        textCol.addView(subView, slp);

        header.addView(textCol, clp);
        return header;
    }

    private void addDivider(LinearLayout parent) {
        final View divider = new View(activity);
        divider.setBackgroundColor(0x18FFFFFF);
        final LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Math.round(activity.getResources().getDisplayMetrics().density)));
        dlp.topMargin = dp(10);
        dlp.bottomMargin = dp(2);
        parent.addView(divider, dlp);
    }

    private void addActionRow(LinearLayout parent, int iconRes, String labelText,
                              boolean danger, boolean muted, Runnable onClick) {
        final LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(48));
        row.setPadding(dp(12), dp(10), dp(12), dp(10));
        row.setBackgroundResource(danger ? R.drawable.bg_glass_button_red : R.drawable.bg_chip);
        row.setClickable(true);
        row.setFocusable(true);
        MotionPolish.attachPressScale(row, 0.97f);

        final ImageView icon = new ImageView(activity);
        icon.setImageResource(iconRes);
        icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        icon.setColorFilter(danger ? 0xFFFF5E54 : (muted ? 0x99FFFFFF : 0xD9FFFFFF),
                PorterDuff.Mode.SRC_IN);
        final LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(18), dp(18));
        ilp.setMarginEnd(dp(12));
        row.addView(icon, ilp);

        final TextView label = new TextView(activity);
        label.setText(labelText);
        label.setTextColor(danger ? 0xFFFF5E54 : (muted ? 0xB3FFFFFF : 0xF5FFFFFF));
        label.setTextSize(14f);
        label.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(label, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(7);
        row.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            onClick.run();
        });
        parent.addView(row, lp);
    }

    private static void dismissDialog(Dialog d) {
        if (d == null) return;
        try {
            if (d.isShowing()) d.dismiss();
        } catch (Exception ignored) { }
    }

    private int dp(int v) {
        return BrowserDialogs.dp(activity, v);
    }
}
