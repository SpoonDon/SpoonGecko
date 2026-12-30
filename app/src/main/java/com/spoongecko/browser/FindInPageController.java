package com.spoongecko.browser;

import android.app.Activity;
import android.content.Context;
import android.graphics.Rect;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.TouchDelegate;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoSession;

/**
 * [FIND] The "Find in page" bar.
 *
 * A compact strip between the toolbar and the page: a text field, a match
 * counter and three buttons (previous match, next match, close). Everything
 * search-related is delegated to GeckoView's SessionFinder, which owns the
 * matches and the highlighting; this class only feeds it strings and shows
 * the numbers it returns.
 *
 * Placement: the bar is added to the root layout just above the content
 * container, the same place the suggestions dropdown hangs from the other
 * side. The window never resizes (SYSTEM_UI_FLAG_LAYOUT_STABLE, the IME
 * inset is applied to the content container by ScreenController), so the
 * bar stays visible while the keyboard is open.
 *
 * Lifecycle: the bar belongs to the page it was opened on. MainActivity
 * closes it when the active tab changes or a page goes fullscreen, and
 * the back button closes it before the page itself is navigated. Closing
 * clears the highlighting on the session that was searched, whichever tab
 * is active by then.
 */
public final class FindInPageController {

    /** Supplies the tab whose page is currently shown (null = none). */
    public interface Host {
        Tab activeSearchTab();
    }

    private final Activity activity;
    private final Host host;

    private final LinearLayout bar;
    private final EditText input;
    private final TextView counter;
    private final ImageButton upButton;
    private final ImageButton downButton;

    /** The session the last search ran on — close() clears the matches there,
     * even if another tab has become active in the meantime. */
    private GeckoSession searchedSession;
    private int findGeneration;
    private boolean suppressTextWatcher;

    public FindInPageController(Activity activity, Host host) {
        this.activity = activity;
        this.host = host;

        bar = new LinearLayout(activity);
        bar.setTag("find_in_page_bar");
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        // Same solid shade as the suggestions list: another full-width strip
        // that hangs directly under the toolbar.
        bar.setBackgroundColor(0xFF060608);
        int padH = dp(10);
        bar.setPadding(padH, dp(7), padH, dp(8));

        input = new EditText(activity);
        input.setBackgroundResource(R.drawable.bg_glass_input);
        input.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        input.setHint("Find in page");
        input.setHintTextColor(0x5CFFFFFF);
        input.setTextColor(0xF5FFFFFF);
        input.setTextSize(14);
        input.setTypeface(BrowserDialogs.interTypeface(activity));
        input.setMaxLines(1);
        input.setSingleLine(true);
        input.setPadding(dp(14), 0, dp(14), 0);
        input.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        input.setSelectAllOnFocus(true);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        // Find as you type, like the address bar suggests as you type.
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                if (suppressTextWatcher) return;
                find(GeckoSession.FINDER_FIND_FORWARD);
            }
        });
        // The keyboard's search button (and Enter on a hardware keyboard)
        // jumps to the next match, keeping the bar and keyboard open.
        input.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH
                    || actionId == EditorInfo.IME_ACTION_GO
                    || (event != null && event.getAction() == KeyEvent.ACTION_DOWN
                    && event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                find(GeckoSession.FINDER_FIND_FORWARD);
                return true;
            }
            return false;
        });
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(
                0, dp(44), 1f);
        bar.addView(input, inputLp);

        counter = new TextView(activity);
        counter.setTypeface(BrowserDialogs.interTypeface(activity));
        counter.setTextColor(0x99FFFFFF);
        counter.setTextSize(12);
        counter.setGravity(Gravity.CENTER);
        counter.setPadding(dp(4), 0, dp(2), 0);
        counter.setVisibility(View.GONE);
        LinearLayout.LayoutParams counterLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        counterLp.setMarginStart(dp(6));
        bar.addView(counter, counterLp);

        upButton = iconButton(R.drawable.ic_arrow_up, "Find previous match",
                v -> find(GeckoSession.FINDER_FIND_BACKWARDS));
        downButton = iconButton(R.drawable.ic_arrow_down, "Find next match",
                v -> find(GeckoSession.FINDER_FIND_FORWARD));
        final ImageButton closeButton = iconButton(R.drawable.ic_close, "Close find in page", v -> close());
        setNavEnabled(false);

        bar.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if ((r - l) != (or - ol) || (b - t) != (ob - ot)) {
                installButtonTouchDelegates(upButton, downButton, closeButton);
            }
        });

        // [FIT] Inserted directly adjacent to the content container.
        ViewGroup root = activity.findViewById(R.id.root);
        View content = activity.findViewById(R.id.content_container);
        int at = root.indexOfChild(content);
        if (at < 0) {
            at = root.getChildCount();
        } else if (BrowserSettings.isBottomToolbar(activity)) {
            at = at + 1;
        }
        root.addView(bar, at, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        bar.setVisibility(View.GONE);
    }

    // ------------------------------------------------------------------
    // Opening / closing
    // ------------------------------------------------------------------

    /** Opens the bar, focuses the field and shows the keyboard. */
    public void show() {
        final Tab t = host.activeSearchTab();
        if (t == null || !t.session.isOpen()) return;
        final int baseIme = EditorInfo.IME_ACTION_SEARCH;
        final int targetIme = t.isPrivate
                ? (baseIme | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
                : baseIme;
        final boolean imeChanged = input.getImeOptions() != targetIme;
        input.setImeOptions(targetIme);
        try {
            // Highlight every match, not just the selected one.
            t.session.getFinder().setDisplayFlags(GeckoSession.FINDER_DISPLAY_HIGHLIGHT_ALL);
        } catch (RuntimeException ignored) { /* the session died under us */ }
        counter.setText("");
        counter.setVisibility(View.GONE);
        setNavEnabled(false);
        bar.setVisibility(View.VISIBLE);
        input.requestFocus();
        if (imeChanged) {
            final InputMethodManager imm = (InputMethodManager)
                    activity.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.restartInput(input);
        }
        input.post(() -> {
            if (isVisible() && input.hasFocus() && !activity.isFinishing() && !activity.isDestroyed()) {
                showKeyboard();
            }
        });
    }

    /** Hides the bar, the keyboard, clears the query, and removes highlighting on the page. */
    public void close() {
        bar.setVisibility(View.GONE);
        hideKeyboard();
        if (input.getText().length() > 0) {
            suppressTextWatcher = true;
            try {
                input.setText("");
            } finally {
                suppressTextWatcher = false;
            }
        }
        clearMatches();
    }

    public boolean isVisible() {
        return bar.getVisibility() == View.VISIBLE;
    }

    // ------------------------------------------------------------------
    // Searching
    // ------------------------------------------------------------------

    /**
     * Runs a search for the field's current text. SessionFinder keeps the
     * current match as the page's selection, so a repeated call with the same
     * string advances to the next (or, with FINDER_FIND_BACKWARDS, the
     * previous) match — that is what the up/down buttons rely on.
     */
    private void find(int flags) {
        final String query = input.getText().toString();
        if (query.isEmpty()) {
            clearMatches();
            return;
        }
        final Tab t = host.activeSearchTab();
        if (t == null || !t.session.isOpen()) return;
        final GeckoSession targetSession = t.session;
        searchedSession = targetSession;
        final int gen = ++findGeneration;
        try {
            GeckoResult<GeckoSession.FinderResult> result =
                    targetSession.getFinder().find(query, flags);
            if (result == null) return;
            result.accept(r -> activity.runOnUiThread(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                final Tab active = host.activeSearchTab();
                if (r == null || gen != findGeneration || !isVisible()
                        || searchedSession != targetSession
                        || active == null || active.session != targetSession
                        || input.getText().length() == 0) {
                    return;
                }
                updateCounter(r);
            })).exceptionally(e -> null);
        } catch (RuntimeException e) {
            // The session closed between the check and the call: nothing to search.
        }
    }

    private void clearMatches() {
        findGeneration++;
        final GeckoSession session = searchedSession;
        searchedSession = null;
        if (session == null) return;
        try {
            session.getFinder().clear();
        } catch (RuntimeException ignored) { /* nothing left to clear */ }
        counter.setText("");
        counter.setVisibility(View.GONE);
        setNavEnabled(false);
    }

    private void updateCounter(GeckoSession.FinderResult r) {
        counter.setVisibility(View.VISIBLE);
        if (r.found) {
            // total is a running count and can be -1 while unknown.
            counter.setText(r.total > 0
                    ? r.current + "/" + r.total
                    : String.valueOf(r.current));
            setNavEnabled(true);
        } else {
            counter.setText("0/0");
            setNavEnabled(false);
        }
    }

    private void setNavEnabled(boolean enabled) {
        upButton.setAlpha(enabled ? 1f : 0.35f);
        upButton.setEnabled(enabled);
        downButton.setAlpha(enabled ? 1f : 0.35f);
        downButton.setEnabled(enabled);
    }

    // ------------------------------------------------------------------
    // View helpers
    // ------------------------------------------------------------------

    private ImageButton iconButton(int iconRes, String description,
                                   View.OnClickListener onClick) {
        ImageButton b = new ImageButton(activity);
        b.setImageResource(iconRes);
        b.setBackgroundResource(R.drawable.bg_glass_button);
        b.setPadding(dp(9), dp(12), dp(9), dp(12));
        b.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        b.setContentDescription(description);
        b.setOnClickListener(onClick);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(40), dp(48));
        lp.setMarginStart(dp(4));
        bar.addView(b, lp);
        return b;
    }

    private void installButtonTouchDelegates(View... buttons) {
        bar.post(() -> {
            if (activity.isFinishing() || activity.isDestroyed() || bar.getWidth() <= 0) return;
            final int minSize = dp(48);
            final List<TouchDelegate> delegates = new ArrayList<>();
            for (View btn : buttons) {
                if (btn == null || btn.getVisibility() != View.VISIBLE) continue;
                final Rect hit = new Rect();
                btn.getHitRect(hit);
                if (hit.isEmpty()) continue;
                final int padW = Math.max(0, (minSize - hit.width() + 1) / 2);
                final int padH = Math.max(0, (minSize - hit.height() + 1) / 2);
                hit.left = Math.max(0, hit.left - padW);
                hit.top = Math.max(0, hit.top - padH);
                hit.right = Math.min(bar.getWidth(), hit.right + padW);
                hit.bottom = Math.min(bar.getHeight(), hit.bottom + padH);
                delegates.add(new TouchDelegate(hit, btn));
            }
            if (delegates.isEmpty()) {
                bar.setTouchDelegate(null);
            } else {
                bar.setTouchDelegate(new TouchDelegate(new Rect(), bar) {
                    private TouchDelegate active;
                    @Override
                    public boolean onTouchEvent(MotionEvent event) {
                        final int action = event.getActionMasked();
                        if (action == MotionEvent.ACTION_DOWN) {
                            active = null;
                            for (TouchDelegate d : delegates) {
                                final MotionEvent copy = MotionEvent.obtain(event);
                                final boolean handled = d.onTouchEvent(copy);
                                copy.recycle();
                                if (handled) {
                                    active = d;
                                    return true;
                                }
                            }
                            return false;
                        }
                        if (active != null) {
                            final MotionEvent copy = MotionEvent.obtain(event);
                            final boolean handled = active.onTouchEvent(copy);
                            copy.recycle();
                            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                                active = null;
                            }
                            return handled;
                        }
                        return false;
                    }
                });
            }
        });
    }

    private void showKeyboard() {
        InputMethodManager imm = (InputMethodManager)
                activity.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.showSoftInput(input, 0);
    }

    private void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager)
                activity.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
    }

    private int dp(int v) {
        return BrowserDialogs.dp(activity, v);
    }
}
