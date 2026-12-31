package com.spoongecko.browser;

import android.app.Activity;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Owns the URL-bar TextWatcher, 150 ms debounce, local history matching, real-time DuckDuckGo
 * search predictions, and the suggestion dropdown adapter.
 */
public final class SuggestionsController {

    private static final int MAX_TOTAL_SUGGESTIONS = 8;
    private static final int MAX_REMOTE_SUGGESTIONS = 6;
    private static final int MAX_HISTORY_WHEN_MERGED = 4;

    public interface Listener {
        void onSuggestionPicked(String url);
        default void onUrlFocusChanged(boolean hasFocus) {}
        default boolean isIncognitoContext() { return false; }
    }

    private static final class SuggestionItem {
        final boolean isSearch;
        final String title;
        final String subtitle;
        final String targetUrl;

        SuggestionItem(boolean isSearch, String title, String subtitle, String targetUrl) {
            this.isSearch = isSearch;
            this.title = title;
            this.subtitle = subtitle;
            this.targetUrl = targetUrl;
        }

        boolean sameContent(SuggestionItem other) {
            if (other == null) return false;
            return isSearch == other.isSearch
                    && title.equals(other.title)
                    && subtitle.equals(other.subtitle)
                    && targetUrl.equals(other.targetUrl);
        }
    }

    private final Activity activity;
    private final EditText urlBar;
    private final ListView list;
    private final HistoryStore history;
    private final SearchSuggestionsClient searchClient;
    private final Adapter adapter;
    private final Handler debounce = new Handler(Looper.getMainLooper());
    private final int maxListHeightPx;
    private final View.OnLayoutChangeListener parentLayoutListener;
    private final Runnable fitHeightRunnable;
    private final TextWatcher textWatcher;
    private final View.OnFocusChangeListener prevFocusListener;
    private final View.OnFocusChangeListener focusListener;

    private Runnable pending;
    private boolean suppress = false;
    private Listener listener;
    private int lastParentAvailHeight = -1;
    private int lastParentAvailWidth = -1;

    /**
     * Bumped by every new query AND by hide()/dispose(), so an answer still in flight when
     * the dropdown is closed (Enter pressed, page navigated, activity destroyed) cannot
     * re-open it afterwards. UI thread only.
     */
    private int generation = 0;

    public SuggestionsController(Activity activity, EditText urlBar, ListView list,
                                 HistoryStore history) {
        this.activity = activity;
        this.urlBar = urlBar;
        this.list = list;
        this.history = history;
        this.searchClient = new SearchSuggestionsClient();
        this.adapter = new Adapter(activity);
        this.maxListHeightPx = Math.round(300f * activity.getResources().getDisplayMetrics().density);

        final ViewGroup.LayoutParams listLp = list.getLayoutParams();
        if (listLp != null) {
            listLp.height = maxListHeightPx;
        }
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, pos, id) -> {
            final int adapterPos = pos - list.getHeaderViewsCount();
            if (adapterPos < 0 || adapterPos >= adapter.getCount()) return;
            final SuggestionItem item = adapter.getItem(adapterPos);
            if (item == null) return;
            setText(item.isSearch ? item.title : item.targetUrl);
            if (listener != null) listener.onSuggestionPicked(item.targetUrl);
            urlBar.clearFocus();
            hide();
        });

        this.textWatcher = new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                if (suppress) return;
                final String q = s.toString().trim();
                if (pending != null) {
                    debounce.removeCallbacks(pending);
                    pending = null;
                }
                if (q.length() < 1 || q.length() > SuggestionRanker.MAX_QUERY_CHARS) {
                    hide();
                    return;
                }
                pending = () -> runQuery(q);
                debounce.postDelayed(pending, 150);
            }
        };
        urlBar.addTextChangedListener(textWatcher);

        this.prevFocusListener = urlBar.getOnFocusChangeListener();
        this.focusListener = (v, hasFocus) -> {
            if (prevFocusListener != null) prevFocusListener.onFocusChange(v, hasFocus);
            if (!hasFocus) hide();
            if (listener != null) listener.onUrlFocusChanged(hasFocus);
        };
        urlBar.setOnFocusChangeListener(focusListener);

        this.fitHeightRunnable = () -> {
            if (isVisible()) fitListHeight();
        };
        this.parentLayoutListener = (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            if (!isVisible()) return;
            final int[] availSize = computeParentAvailSize(v);
            final int availW = availSize[0];
            final int availH = availSize[1];
            if ((availH > 0 && Math.abs(availH - lastParentAvailHeight) > 2)
                    || (availW > 0 && Math.abs(availW - lastParentAvailWidth) > 2)) {
                v.removeCallbacks(fitHeightRunnable);
                v.post(fitHeightRunnable);
            }
        };
        if (list.getParent() instanceof View) {
            ((View) list.getParent()).addOnLayoutChangeListener(parentLayoutListener);
        }
    }

    private void runQuery(final String q) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        if (!urlBar.hasFocus()) return;
        if (!urlBar.getText().toString().trim().equals(q)) return;

        final int token = ++generation;
        final boolean isIncognito = listener != null && listener.isIncognitoContext();
        final boolean fetchRemote = !isIncognito
                && BrowserSettings.isSearchSuggestionsEnabled(activity)
                && SearchSuggestionsClient.shouldFetchRemote(q);

        final List<HistoryStore.Entry> historyHolder = new ArrayList<>();
        final List<String> remoteHolder = new ArrayList<>();
        final boolean[] done = {false, !fetchRemote};   // [historyDone, remoteDone]

        final Runnable publish = () -> {
            if (token != generation) return;
            if (activity.isFinishing() || activity.isDestroyed()) return;
            if (!urlBar.hasFocus() || !urlBar.getText().toString().trim().equals(q)) return;

            final List<SuggestionItem> merged = buildMerged(historyHolder, remoteHolder);
            if (merged.isEmpty()) {
                if (done[0] && done[1]) hide();
                return;
            }
            final boolean wasVisible = list.getVisibility() == View.VISIBLE;
            final boolean sameData = adapter.hasSameItems(merged);
            if (sameData && wasVisible) {
                return;
            }
            if (!sameData) {
                adapter.setData(merged);
            }
            fitListHeight();
            if (!wasVisible) {
                list.setVisibility(View.VISIBLE);
            }
            if (!wasVisible || list.getFirstVisiblePosition() != 0) {
                list.setSelection(0);
            }
        };

        history.suggestAsync(q, MAX_TOTAL_SUGGESTIONS, results -> {
            if (token != generation) return;
            historyHolder.clear();
            if (results != null) historyHolder.addAll(results);
            done[0] = true;
            publish.run();
        });

        if (fetchRemote) {
            searchClient.fetchAsync(q, MAX_REMOTE_SUGGESTIONS, predictions -> {
                if (token != generation) return;
                remoteHolder.clear();
                if (predictions != null) remoteHolder.addAll(predictions);
                done[1] = true;
                publish.run();
            });
        } else {
            searchClient.cancelPending();
        }
    }

    private List<SuggestionItem> buildMerged(List<HistoryStore.Entry> historyEntries,
                                               List<String> remoteQueries) {
        final List<SuggestionItem> out = new ArrayList<>(MAX_TOTAL_SUGGESTIONS);
        final int historyCap = remoteQueries.isEmpty()
                ? MAX_TOTAL_SUGGESTIONS : MAX_HISTORY_WHEN_MERGED;

        final Set<String> seenTitles = new HashSet<>();
        for (int i = 0; i < historyEntries.size() && out.size() < historyCap; i++) {
            final HistoryStore.Entry e = historyEntries.get(i);
            if (e == null || e.url == null || e.url.isEmpty()) continue;
            final String shown = SuggestionRanker.shortUrl(e.url);
            final String title = (e.title == null || e.title.trim().isEmpty()) ? shown : e.title.trim();
            seenTitles.add(title.toLowerCase(Locale.ROOT));
            out.add(new SuggestionItem(false, title, shown, e.url));
        }

        final String engineLabel = BrowserSettings.getSearchEngine(activity).displayName;
        for (String pred : remoteQueries) {
            if (out.size() >= MAX_TOTAL_SUGGESTIONS) break;
            if (pred == null) continue;
            final String clean = pred.trim();
            if (clean.isEmpty()) continue;
            if (seenTitles.add(clean.toLowerCase(Locale.ROOT))) {
                out.add(new SuggestionItem(
                        true,
                        clean,
                        "Search with " + engineLabel,
                        BrowserSettings.searchUrlForQuery(activity, clean)));
            }
        }
        return out;
    }

    private int[] computeParentAvailSize(View parent) {
        int marginH = 0;
        int marginV = 0;
        if (list.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
            final ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) list.getLayoutParams();
            marginH = mlp.leftMargin + mlp.rightMargin;
            marginV = mlp.topMargin + mlp.bottomMargin;
        }
        final int availW = Math.max(0,
                parent.getWidth() - parent.getPaddingLeft() - parent.getPaddingRight() - marginH);
        final int availH = Math.max(0,
                parent.getHeight() - parent.getPaddingTop() - parent.getPaddingBottom() - marginV);
        return new int[]{availW, availH};
    }

    private void fitListHeight() {
        final int count = adapter.getCount();
        if (count <= 0) return;

        final View parent = list.getParent() instanceof View ? (View) list.getParent() : null;
        int maxAllowed = maxListHeightPx;
        int parentInnerWidth = 0;
        if (parent != null) {
            final int[] availSize = computeParentAvailSize(parent);
            parentInnerWidth = availSize[0];
            if (parentInnerWidth > 0) {
                lastParentAvailWidth = parentInnerWidth;
            }
            final int availH = availSize[1];
            if (availH > 0) {
                lastParentAvailHeight = availH;
                maxAllowed = Math.min(maxListHeightPx, availH);
            }
        }

        final int measureWidth = parentInnerWidth > 0 ? parentInnerWidth : list.getWidth();
        if (measureWidth <= 0) {
            final ViewGroup.LayoutParams lp = list.getLayoutParams();
            if (lp != null && lp.height != maxAllowed) {
                lp.height = maxAllowed;
                list.setLayoutParams(lp);
            }
            if (parent != null) {
                parent.removeCallbacks(fitHeightRunnable);
                parent.post(fitHeightRunnable);
            }
            return;
        }
        final int widthSpec = View.MeasureSpec.makeMeasureSpec(
                measureWidth, View.MeasureSpec.EXACTLY);

        int total = list.getPaddingTop() + list.getPaddingBottom()
                + Math.max(0, count - 1) * Math.max(0, list.getDividerHeight());
        View rowView = null;
        for (int i = 0; i < count && total < maxAllowed; i++) {
            rowView = adapter.getMeasureView(i, rowView, list);
            rowView.measure(widthSpec, View.MeasureSpec.UNSPECIFIED);
            total += rowView.getMeasuredHeight();
        }
        final ViewGroup.LayoutParams lp = list.getLayoutParams();
        final int target = total == 0 ? maxAllowed : Math.min(total, maxAllowed);
        if (lp != null && Math.abs(lp.height - target) > 2) {
            lp.height = target;
            list.setLayoutParams(lp);
        }
    }

    public void setListener(Listener l) { listener = l; }

    public void hide() {
        generation++;   // invalidate any query still in flight
        if (pending != null) {
            debounce.removeCallbacks(pending);
            pending = null;
        }
        searchClient.cancelPending();
        list.setVisibility(View.GONE);
    }

    // [M1] Lets the back handler close the dropdown before page history.
    public boolean isVisible() { return list.getVisibility() == View.VISIBLE; }

    /** Sets URL-bar text without triggering the suggestion query. */
    public void setText(String text) {
        suppress = true;
        urlBar.setText(text);
        suppress = false;
    }

    public void dispose() {
        generation++;
        listener = null;
        if (pending != null) {
            debounce.removeCallbacks(pending);
            pending = null;
        }
        debounce.removeCallbacksAndMessages(null);
        urlBar.removeTextChangedListener(textWatcher);
        if (urlBar.getOnFocusChangeListener() == focusListener) {
            urlBar.setOnFocusChangeListener(prevFocusListener);
        }
        list.setOnItemClickListener(null);
        if (list.getParent() instanceof View) {
            final View p = (View) list.getParent();
            p.removeCallbacks(fitHeightRunnable);
            p.removeOnLayoutChangeListener(parentLayoutListener);
        }
        searchClient.shutdown();
    }

    private static final class ViewHolder {
        final ImageView icon;
        final TextView title;
        final TextView sub;

        ViewHolder(View v) {
            this.icon = v.findViewById(R.id.row_icon);
            if (this.icon != null) {
                FaviconStore.applyRoundedOutline(this.icon, 4f);
            }
            this.title = v.findViewById(R.id.row_title);
            this.sub = v.findViewById(R.id.row_subtitle);
        }
    }

    private static final class Adapter extends BaseAdapter {
        private final Activity activity;
        private List<SuggestionItem> data = Collections.emptyList();

        Adapter(Activity activity) { this.activity = activity; }

        boolean hasSameItems(List<SuggestionItem> candidate) {
            if (candidate == null) return data.isEmpty();
            if (candidate.size() != data.size()) return false;
            for (int i = 0; i < data.size(); i++) {
                if (!data.get(i).sameContent(candidate.get(i))) return false;
            }
            return true;
        }

        void setData(List<SuggestionItem> d) {
            data = d != null ? d : Collections.emptyList();
            notifyDataSetChanged();
        }

        @Override public int getCount() { return data.size(); }
        @Override public SuggestionItem getItem(int p) { return data.get(p); }
        @Override public long getItemId(int p) { return p; }

        View getMeasureView(int pos, View cv, ViewGroup parent) {
            return bindView(pos, cv, parent, false);
        }

        @Override
        public View getView(int pos, View cv, ViewGroup parent) {
            return bindView(pos, cv, parent, true);
        }

        private View bindView(int pos, View cv, ViewGroup parent, boolean bindFavicon) {
            final View v;
            final ViewHolder h;
            if (cv == null) {
                v = activity.getLayoutInflater().inflate(R.layout.row_suggestion, parent, false);
                h = new ViewHolder(v);
                v.setTag(h);
            } else {
                v = cv;
                h = (ViewHolder) v.getTag();
            }
            final SuggestionItem item = data.get(pos);
            if (h.icon != null) {
                if (item.isSearch) {
                    h.icon.setTag(R.id.tag_favicon_key, null);
                    h.icon.setImageResource(R.drawable.ic_search);
                    h.icon.setVisibility(View.VISIBLE);
                } else if (bindFavicon) {
                    FaviconStore.get(activity).bindInto(h.icon, item.targetUrl, R.drawable.ic_history, false);
                } else {
                    h.icon.setTag(R.id.tag_favicon_key, null);
                    h.icon.setImageResource(R.drawable.ic_history);
                    h.icon.setVisibility(View.VISIBLE);
                }
            }
            if (h.title != null) h.title.setText(item.title);
            if (h.sub != null) h.sub.setText(item.subtitle);
            return v;
        }
    }
}
