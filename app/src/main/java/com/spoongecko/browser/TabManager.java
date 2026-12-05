package com.spoongecko.browser;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoSessionSettings;

import java.util.ArrayList;
import java.util.List;

public class TabManager {
    private static final String TAG = "TabManager";

    public interface Listener {
        void onTabsChanged();
        void onActiveTabChanged(Tab tab);
    }

    private final List<Tab> tabs = new ArrayList<>();
    private final List<GeckoSession> pendingCloseSessions = new ArrayList<>();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private int activeIndex = -1;
    private Listener listener;

    public void setListener(Listener l) { this.listener = l; }

    public int count() { return tabs.size(); }
    public int getActiveIndex() { return activeIndex; }
    public List<Tab> getTabs() { return new ArrayList<>(tabs); }

    public Tab getActiveTab() {
        if (activeIndex < 0 || activeIndex >= tabs.size()) return null;
        return tabs.get(activeIndex);
    }

    public Tab createTab() {
        return createTab(false);
    }

    /**
     * [INCOGNITO] Creates a tab; with {@code privateMode} its session is a private one. That is
     * decided here, before the session exists: GeckoView cannot make an existing session private.
     */
    public Tab createTab(boolean privateMode) {
        return createTab(privateMode, true);
    }

    public Tab createTab(boolean privateMode, boolean activate) {
        GeckoSession session = newSession(privateMode);
        Tab tab = new Tab(session);
        tab.isPrivate = privateMode;
        tabs.add(tab);
        if (activate || activeIndex < 0) {
            activeIndex = tabs.size() - 1;
        }
        return tab;
    }

    public Tab findTabBySession(GeckoSession session) {
        if (session == null) return null;
        for (Tab t : tabs) {
            if (t.session == session) return t;
        }
        return null;
    }

    /** [INCOGNITO] The one place a GeckoSession is made, so private and normal ones can't be mixed up. */
    private static GeckoSession newSession(boolean privateMode) {
        if (!privateMode) return new GeckoSession();
        return new GeckoSession(new GeckoSessionSettings.Builder().usePrivateMode(true).build());
    }

    public Tab createTabWithState(GeckoSession.SessionState state) {
        GeckoSession session = new GeckoSession();
        GeckoSession.SessionState applied = null;
        if (state != null) {
            try {
                // CRITICAL: restoreState MUST be called BEFORE open()
                session.restoreState(state);
                applied = state;
            } catch (Exception e) {
                Log.w(TAG, "restoreState failed", e);
            }
        }
        Tab tab = new Tab(session);
        tab.latestState = applied;
        tabs.add(tab);
        activeIndex = tabs.size() - 1;
        return tab;
    }

    /**
     * [KILL] Gives a tab whose content process died a brand-new, UNOPENED session that carries
     * the tab's last saved page state, exactly like createTabWithState() does for a tab restored
     * after a restart. The tab itself (its place in the list, its opener, its url and title) is
     * untouched, so nothing in the tab list changes.
     *
     * The caller must attach the delegates to the new session and open it when the tab is shown.
     * The dead session is closed here (GeckoView has normally closed it already).
     */
    public GeckoSession replaceSession(Tab tab, GeckoSession.SessionState state) {
        final GeckoSession old = tab.session;
        final GeckoSession fresh = newSession(tab.isPrivate);   // [INCOGNITO] same kind as before
        GeckoSession.SessionState applied = null;
        if (state != null) {
            try {
                // Same rule as in createTabWithState(): restoreState MUST precede open().
                fresh.restoreState(state);
                applied = state;
            } catch (Exception e) {
                Log.w(TAG, "restoreState failed", e);
            }
        }
        tab.latestState = applied;
        tab.session = fresh;
        closeSessionQuietly(old);
        return fresh;
    }

    public void switchTo(int index) {
        if (index < 0 || index >= tabs.size() || index == activeIndex) return;
        activeIndex = index;
        notifyActive();
    }

    public void closeTab(int index) {
        closeTab(index, 0L);
    }

    /**
     * Closes a tab, detaching the UI onto the replacement/opener tab BEFORE closing the old
     * GeckoSession so GeckoView's SessionStore never observes a closed active window.
     * When {@code sessionCloseDelayMs > 0} (e.g. a page-initiated {@code window.close()}),
     * closing the underlying GeckoSession is deferred briefly so any in-flight logout XHR,
     * beacon, or {@code window.opener} hand-off completes cleanly.
     */
    public void closeTab(int index, long sessionCloseDelayMs) {
        if (index < 0 || index >= tabs.size()) return;
        final boolean closingActive = (index == activeIndex);
        final Tab t = tabs.remove(index);
        t.thumbnail = null;
        t.favicon = null;
        t.faviconOrigin = null;

        if (tabs.isEmpty()) {
            activeIndex = -1;
        } else if (closingActive && t.opener != null) {
            final int openerIdx = tabs.indexOf(t.opener);
            if (openerIdx >= 0) {
                activeIndex = openerIdx;
            } else if (activeIndex >= tabs.size()) {
                activeIndex = tabs.size() - 1;
            }
        } else if (activeIndex >= tabs.size()) {
            activeIndex = tabs.size() - 1;
        } else if (index < activeIndex) {
            activeIndex--;
        }

        // Switch GeckoView / UI onto the next tab BEFORE closing t.session.
        notifyChanged();
        notifyActive();

        final GeckoSession session = t.session;
        if (session == null) return;
        if (sessionCloseDelayMs > 0L) {
            pendingCloseSessions.add(session);
            mainHandler.postDelayed(() -> {
                if (pendingCloseSessions.remove(session)) {
                    closeSessionQuietly(session);
                }
            }, sessionCloseDelayMs);
        } else {
            closeSessionQuietly(session);
        }
    }

    public void closeAll() {
        mainHandler.removeCallbacksAndMessages(null);
        for (GeckoSession s : new ArrayList<>(pendingCloseSessions)) {
            closeSessionQuietly(s);
        }
        pendingCloseSessions.clear();
        for (Tab t : tabs) {
            t.thumbnail = null;
            t.favicon = null;
            t.faviconOrigin = null;
            closeSessionQuietly(t.session);
        }
        tabs.clear();
        activeIndex = -1;
        notifyChanged();
        notifyActive();
    }

    private static void closeSessionQuietly(GeckoSession session) {
        if (session == null) return;
        try {
            if (session.isOpen()) session.close();
        } catch (Exception e) {
            Log.w(TAG, "close", e);
        }
    }

    public void notifyTabsChanged() { notifyChanged(); }
    public void notifyActiveChanged() { notifyActive(); }

    private void notifyChanged() { if (listener != null) listener.onTabsChanged(); }
    private void notifyActive() { if (listener != null) listener.onActiveTabChanged(getActiveTab()); }
}
