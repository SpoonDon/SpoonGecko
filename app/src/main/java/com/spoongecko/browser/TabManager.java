package com.spoongecko.browser;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoSessionSettings;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public class TabManager {
    private static final String TAG = "TabManager";

    public interface Listener {
        void onTabsChanged();
        void onActiveTabChanged(Tab tab);
    }

    private final List<Tab> tabs = new ArrayList<>();
    private final LinkedHashMap<String, TabGroup> groups = new LinkedHashMap<>();
    private final List<GeckoSession> pendingCloseSessions = new ArrayList<>();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private int activeIndex = -1;
    private int nextAutoColorIndex = 0;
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
        tab.lastUsedAt = SystemClock.elapsedRealtime();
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
        final GeckoSessionSettings.Builder b = new GeckoSessionSettings.Builder()
                .useTrackingProtection(true);
        if (privateMode) b.usePrivateMode(true);
        return new GeckoSession(b.build());
    }

    public Tab createTabWithState(GeckoSession.SessionState state) {
        GeckoSession session = newSession(false);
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
        tab.lastUsedAt = SystemClock.elapsedRealtime();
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
        tab.sessionActive = null;
        tab.priorityHigh = false;
        closeSessionQuietly(old);
        return fresh;
    }

    public void switchTo(int index) {
        if (index < 0 || index >= tabs.size() || index == activeIndex) return;
        activeIndex = index;
        final Tab target = tabs.get(index);
        if (target != null) {
            target.lastUsedAt = SystemClock.elapsedRealtime();
            if (target.groupId != null) {
                final TabGroup g = groups.get(target.groupId);
                if (g != null) g.collapsed = false;
            }
        }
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
        final Tab t = detachTab(index);
        if (t == null) return;
        closeSessionLater(t.session, sessionCloseDelayMs);
    }

    /**
     * Immediately removes a tab from the tab list and switches back to its opener/neighbor,
     * while keeping its underlying GeckoSession alive in {@link #pendingCloseSessions} until the
     * returned {@link Runnable} is invoked (e.g. once an in-flight download stream finishes).
     * If the activity exits before the runnable fires, {@link #closeAll()} still closes it.
     */
    public Runnable closeTabDeferringSession(int index) {
        final Tab t = detachTab(index);
        if (t == null || t.session == null) return null;
        final GeckoSession session = t.session;
        pendingCloseSessions.add(session);
        final AtomicBoolean closed = new AtomicBoolean(false);
        return () -> {
            if (!closed.compareAndSet(false, true)) return;
            mainHandler.post(() -> {
                if (pendingCloseSessions.remove(session)) {
                    closeSessionQuietly(session);
                }
            });
        };
    }

    private Tab detachTab(int index) {
        if (index < 0 || index >= tabs.size()) return null;
        final boolean closingActive = (index == activeIndex);
        final Tab t = tabs.remove(index);
        final String closedGroupId = t.groupId;
        t.groupId = null;
        t.thumbnail = null;
        t.thumbnailUrl = null;
        t.favicon = null;
        t.faviconOrigin = null;

        if (tabs.isEmpty()) {
            activeIndex = -1;
        } else if (closingActive) {
            int nextActive = -1;
            if (t.opener != null) {
                final int openerIdx = tabs.indexOf(t.opener);
                if (openerIdx >= 0 && (closedGroupId == null || closedGroupId.equals(t.opener.groupId))) {
                    nextActive = openerIdx;
                }
            }
            if (nextActive < 0 && closedGroupId != null) {
                if (index < tabs.size() && closedGroupId.equals(tabs.get(index).groupId)) {
                    nextActive = index;
                } else if (index - 1 >= 0 && closedGroupId.equals(tabs.get(index - 1).groupId)) {
                    nextActive = index - 1;
                } else {
                    for (int i = 0; i < tabs.size(); i++) {
                        if (closedGroupId.equals(tabs.get(i).groupId)) {
                            nextActive = i;
                            break;
                        }
                    }
                }
            }
            if (nextActive < 0 && t.opener != null) {
                final int openerIdx = tabs.indexOf(t.opener);
                if (openerIdx >= 0) nextActive = openerIdx;
            }
            if (nextActive < 0) {
                nextActive = Math.min(index, tabs.size() - 1);
            }
            activeIndex = nextActive;
            final Tab nextTab = tabs.get(activeIndex);
            if (nextTab != null && nextTab.groupId != null) {
                final TabGroup ng = groups.get(nextTab.groupId);
                if (ng != null) ng.collapsed = false;
            }
        } else if (activeIndex >= tabs.size()) {
            activeIndex = tabs.size() - 1;
        } else if (index < activeIndex) {
            activeIndex--;
        }

        pruneEmptyGroups();
        detachOpenerReferences(t);

        // Switch GeckoView / UI onto the next tab BEFORE closing t.session.
        notifyChanged();
        notifyActive();
        return t;
    }

    public void closeAll() {
        mainHandler.removeCallbacksAndMessages(null);
        for (GeckoSession s : new ArrayList<>(pendingCloseSessions)) {
            closeSessionQuietly(s);
        }
        pendingCloseSessions.clear();
        for (Tab t : tabs) {
            t.groupId = null;
            t.opener = null;
            t.backReturnsToOpener = false;
            t.thumbnail = null;
            t.thumbnailUrl = null;
            t.favicon = null;
            t.faviconOrigin = null;
            closeSessionQuietly(t.session);
        }
        tabs.clear();
        groups.clear();
        activeIndex = -1;
        notifyChanged();
        notifyActive();
    }

    /**
     * Closes multiple tabs in one batch, switching away from the active tab (preferring an opener
     * or neighbor outside the closing set) and firing {@link Listener#onTabsChanged()} and
     * {@link Listener#onActiveTabChanged(Tab)} once before closing the underlying sessions.
     */
    public int closeTabs(List<Tab> targets) {
        if (targets == null || targets.isEmpty()) return 0;
        final List<Tab> closing = new ArrayList<>();
        for (Tab candidate : targets) {
            if (candidate != null && tabs.contains(candidate) && !closing.contains(candidate)) {
                closing.add(candidate);
            }
        }
        if (closing.isEmpty()) return 0;
        if (closing.size() == 1) {
            final int idx = tabs.indexOf(closing.get(0));
            if (idx >= 0) {
                closeTab(idx);
                return 1;
            }
            return 0;
        }
        final Tab active = getActiveTab();
        final boolean closingActive = active != null && closing.contains(active);
        Tab replacement = null;
        if (closingActive) {
            if (active.opener != null && tabs.contains(active.opener) && !closing.contains(active.opener)) {
                replacement = active.opener;
            }
            if (replacement == null && active.groupId != null) {
                for (Tab candidate : tabs) {
                    if (active.groupId.equals(candidate.groupId) && !closing.contains(candidate)) {
                        replacement = candidate;
                        break;
                    }
                }
            }
            if (replacement == null) {
                final int activeIdx = tabs.indexOf(active);
                for (int i = activeIdx + 1; i < tabs.size(); i++) {
                    if (!closing.contains(tabs.get(i))) {
                        replacement = tabs.get(i);
                        break;
                    }
                }
            }
            if (replacement == null) {
                final int activeIdx = tabs.indexOf(active);
                for (int i = activeIdx - 1; i >= 0; i--) {
                    if (!closing.contains(tabs.get(i))) {
                        replacement = tabs.get(i);
                        break;
                    }
                }
            }
        }
        final List<GeckoSession> toClose = new ArrayList<>(closing.size());
        for (Tab t : closing) {
            tabs.remove(t);
            t.groupId = null;
            t.thumbnail = null;
            t.thumbnailUrl = null;
            t.favicon = null;
            t.faviconOrigin = null;
            detachOpenerReferences(t);
            if (t.session != null) toClose.add(t.session);
        }
        if (tabs.isEmpty()) {
            activeIndex = -1;
        } else if (replacement != null) {
            activeIndex = tabs.indexOf(replacement);
            if (replacement.groupId != null) {
                final TabGroup rg = groups.get(replacement.groupId);
                if (rg != null) rg.collapsed = false;
            }
        } else if (active != null) {
            activeIndex = tabs.indexOf(active);
        }
        if (!tabs.isEmpty() && (activeIndex < 0 || activeIndex >= tabs.size())) {
            activeIndex = tabs.size() - 1;
        }
        pruneEmptyGroups();
        notifyChanged();
        if (closingActive || activeIndex < 0) {
            notifyActive();
        }
        for (GeckoSession s : toClose) {
            closeSessionQuietly(s);
        }
        return closing.size();
    }

    // ------------------------------------------------------------------
    // Tab Groups
    // ------------------------------------------------------------------

    public int nextSuggestedColorIndex() {
        final int idx = nextAutoColorIndex % TabGroup.PALETTE.length;
        nextAutoColorIndex++;
        return idx;
    }

    public TabGroup getGroup(String groupId) {
        if (groupId == null || groupId.isEmpty()) return null;
        return groups.get(groupId);
    }

    public TabGroup getGroupForTab(Tab tab) {
        if (tab == null || tab.groupId == null || tab.groupId.isEmpty()) return null;
        final TabGroup g = groups.get(tab.groupId);
        if (g == null || g.isPrivate != tab.isPrivate) return null;
        return g;
    }

    public List<TabGroup> getGroups() {
        return new ArrayList<>(groups.values());
    }

    public List<TabGroup> getGroups(boolean privateMode) {
        final List<TabGroup> out = new ArrayList<>();
        for (TabGroup g : groups.values()) {
            if (g.isPrivate == privateMode) out.add(g);
        }
        return out;
    }

    public List<Tab> getGroupTabs(String groupId) {
        final List<Tab> out = new ArrayList<>();
        if (groupId == null || groupId.isEmpty()) return out;
        for (Tab t : tabs) {
            if (groupId.equals(t.groupId)) out.add(t);
        }
        return out;
    }

    /** Registers a group restored from saved state or disk (non-private). */
    public TabGroup restoreGroup(String id, String title, int colorIndex, boolean collapsed) {
        if (id == null || id.trim().isEmpty()) return null;
        final String cleanId = id.trim();
        final TabGroup existing = groups.get(cleanId);
        if (existing != null) return existing;
        final TabGroup g = new TabGroup(cleanId, title, colorIndex, collapsed, false);
        groups.put(cleanId, g);
        return g;
    }

    /** Creates a new group containing the supplied same-mode tabs placed contiguously. */
    public TabGroup createGroup(String title, int colorIndex, List<Tab> members) {
        if (members == null || members.isEmpty()) return null;
        final List<Tab> valid = new ArrayList<>();
        Boolean expectedPrivate = null;
        for (Tab candidate : members) {
            if (candidate == null || !tabs.contains(candidate) || valid.contains(candidate)) continue;
            if (expectedPrivate == null) expectedPrivate = candidate.isPrivate;
            if (candidate.isPrivate != expectedPrivate) continue;
            valid.add(candidate);
        }
        if (valid.isEmpty()) return null;

        final Tab active = getActiveTab();
        final String id = UUID.randomUUID().toString();
        final int chosenColor = colorIndex >= 0
                ? TabGroup.clampColorIndex(colorIndex) : nextSuggestedColorIndex();
        final TabGroup group = new TabGroup(id, title, chosenColor, false, expectedPrivate);
        groups.put(id, group);

        // Place all members contiguously at the earliest member's current position.
        int anchorIdx = Integer.MAX_VALUE;
        for (Tab m : valid) {
            final int idx = tabs.indexOf(m);
            if (idx >= 0 && idx < anchorIdx) anchorIdx = idx;
            m.groupId = id;
        }
        if (anchorIdx < 0 || anchorIdx == Integer.MAX_VALUE) anchorIdx = 0;

        tabs.removeAll(valid);
        final int insertAt = Math.max(0, Math.min(anchorIdx, tabs.size()));
        tabs.addAll(insertAt, valid);

        if (active != null) {
            activeIndex = tabs.indexOf(active);
        }
        pruneEmptyGroups();
        notifyChanged();
        return group;
    }

    public boolean addTabToGroup(Tab tab, String groupId) {
        return addTabToGroup(tab, groupId, null);
    }

    public boolean addTabToGroup(Tab tab, String groupId, Tab targetInGroup) {
        if (tab == null || groupId == null || !tabs.contains(tab)) return false;
        final TabGroup g = groups.get(groupId);
        if (g == null || g.isPrivate != tab.isPrivate) return false;
        if (groupId.equals(tab.groupId)) {
            if (targetInGroup != null && groupId.equals(targetInGroup.groupId)) {
                return reorderTabInGroup(tab, targetInGroup);
            }
            return true;
        }

        final Tab active = getActiveTab();
        final int fromIdx = tabs.indexOf(tab);
        final int origToIdx = (targetInGroup != null && groupId.equals(targetInGroup.groupId))
                ? tabs.indexOf(targetInGroup) : -1;
        tab.groupId = groupId;
        g.collapsed = false;

        // Keep group members contiguous by placing this tab at targetInGroup (or after the last member).
        tabs.remove(tab);
        int insertAt = -1;
        if (origToIdx >= 0) {
            final int toIdx = tabs.indexOf(targetInGroup);
            if (toIdx >= 0) {
                insertAt = (fromIdx >= 0 && fromIdx < origToIdx) ? toIdx + 1 : toIdx;
            }
        }
        if (insertAt < 0) {
            int lastMemberIdx = -1;
            for (int i = 0; i < tabs.size(); i++) {
                if (groupId.equals(tabs.get(i).groupId)) lastMemberIdx = i;
            }
            insertAt = lastMemberIdx >= 0 ? lastMemberIdx + 1 : tabs.size();
        }
        tabs.add(Math.max(0, Math.min(insertAt, tabs.size())), tab);

        if (active != null) {
            activeIndex = tabs.indexOf(active);
        }
        pruneEmptyGroups();
        notifyChanged();
        return true;
    }

    public void removeTabFromGroup(Tab tab) {
        if (tab == null || tab.groupId == null) return;
        final String oldGroupId = tab.groupId;
        final Tab active = getActiveTab();
        tab.groupId = null;
        int lastMemberIdx = -1;
        for (int i = 0; i < tabs.size(); i++) {
            if (oldGroupId.equals(tabs.get(i).groupId)) {
                lastMemberIdx = i;
            }
        }
        final int curIdx = tabs.indexOf(tab);
        if (lastMemberIdx >= 0 && curIdx >= 0 && curIdx < lastMemberIdx) {
            tabs.remove(curIdx);
            final int insertAt = Math.min(lastMemberIdx, tabs.size());
            tabs.add(insertAt, tab);
            if (active != null) {
                activeIndex = tabs.indexOf(active);
            }
        }
        pruneEmptyGroups();
        notifyChanged();
    }

    public void renameGroup(String groupId, String title) {
        final TabGroup g = groups.get(groupId);
        if (g == null) return;
        g.title = TabGroup.sanitizeTitle(title);
        notifyChanged();
    }

    public void setGroupColor(String groupId, int colorIndex) {
        final TabGroup g = groups.get(groupId);
        if (g == null) return;
        g.colorIndex = TabGroup.clampColorIndex(colorIndex);
        notifyChanged();
    }

    public void toggleGroupCollapsed(String groupId) {
        final TabGroup g = groups.get(groupId);
        if (g == null) return;
        g.collapsed = !g.collapsed;
        notifyChanged();
    }

    public void ungroup(String groupId) {
        if (groupId == null) return;
        for (Tab t : tabs) {
            if (groupId.equals(t.groupId)) t.groupId = null;
        }
        groups.remove(groupId);
        notifyChanged();
    }

    /**
     * Closes every tab in {@code groupId}. If other tabs remain outside this group and the active
     * tab was in this group, switches to a remaining tab BEFORE closing sessions so GeckoView
     * never observes a closed active session. Caller handles whole-browser exit if every tab in
     * the window belonged to this group.
     */
    public void closeGroup(String groupId) {
        if (groupId == null) return;
        final List<Tab> closing = getGroupTabs(groupId);
        if (closing.isEmpty()) {
            groups.remove(groupId);
            notifyChanged();
            return;
        }
        final Tab active = getActiveTab();
        final boolean closingActive = active != null && groupId.equals(active.groupId);
        Tab replacement = null;
        if (closingActive) {
            for (Tab candidate : tabs) {
                if (!groupId.equals(candidate.groupId)) {
                    replacement = candidate;
                    break;
                }
            }
        }

        final List<GeckoSession> toClose = new ArrayList<>(closing.size());
        for (Tab t : closing) {
            tabs.remove(t);
            t.groupId = null;
            t.thumbnail = null;
            t.thumbnailUrl = null;
            t.favicon = null;
            t.faviconOrigin = null;
            detachOpenerReferences(t);
            if (t.session != null) toClose.add(t.session);
        }
        groups.remove(groupId);

        if (tabs.isEmpty()) {
            activeIndex = -1;
        } else if (replacement != null) {
            activeIndex = tabs.indexOf(replacement);
            if (replacement.groupId != null) {
                final TabGroup rg = groups.get(replacement.groupId);
                if (rg != null) rg.collapsed = false;
            }
        } else if (active != null) {
            activeIndex = tabs.indexOf(active);
        }
        if (!tabs.isEmpty() && (activeIndex < 0 || activeIndex >= tabs.size())) {
            activeIndex = tabs.size() - 1;
        }

        pruneEmptyGroups();
        notifyChanged();
        if (closingActive || activeIndex < 0) {
            notifyActive();
        }
        for (GeckoSession s : toClose) {
            closeSessionQuietly(s);
        }
    }

    private void detachOpenerReferences(Tab closedTab) {
        if (closedTab == null) return;
        closedTab.opener = null;
        for (Tab other : tabs) {
            if (other != null && other.opener == closedTab) {
                other.opener = null;
                other.backReturnsToOpener = false;
            }
        }
    }

    public static final class ClosedTabSnapshot {
        public final String url;
        public final String title;
        public final boolean desktopMode;
        public final boolean isPrivate;
        public final GeckoSession.SessionState state;
        public final boolean wasActive;

        ClosedTabSnapshot(String url, String title, boolean desktopMode,
                          boolean isPrivate, GeckoSession.SessionState state, boolean wasActive) {
            this.url = url == null ? "" : url;
            this.title = title == null ? "" : title;
            this.desktopMode = desktopMode;
            this.isPrivate = isPrivate;
            this.state = state;
            this.wasActive = wasActive;
        }
    }

    public static final class ClosedGroupUndo {
        public final TabGroup group;
        public final List<ClosedTabSnapshot> tabs;

        ClosedGroupUndo(TabGroup group, List<ClosedTabSnapshot> tabs) {
            this.group = group;
            this.tabs = tabs;
        }
    }

    /** Snapshots a group and its member tabs immediately before {@link #closeGroup(String)}. */
    public ClosedGroupUndo snapshotGroupForUndo(String groupId) {
        if (groupId == null) return null;
        final TabGroup group = groups.get(groupId);
        if (group == null) return null;
        final List<Tab> members = getGroupTabs(groupId);
        if (members.isEmpty()) return null;
        final Tab active = getActiveTab();
        final List<ClosedTabSnapshot> snapshots = new ArrayList<>(members.size());
        for (Tab t : members) {
            snapshots.add(new ClosedTabSnapshot(
                    t.url, t.title, t.desktopMode, t.isPrivate, t.latestState, t == active));
        }
        return new ClosedGroupUndo(group.copy(), snapshots);
    }

    /** Restores a previously closed group with fresh unopened GeckoSessions. */
    public int restoreClosedGroup(ClosedGroupUndo undo, Consumer<Tab> onTabCreated) {
        if (undo == null || undo.group == null || undo.tabs == null || undo.tabs.isEmpty()) return 0;
        final TabGroup restoredGroup = new TabGroup(
                undo.group.id, undo.group.title, undo.group.colorIndex, false, undo.group.isPrivate);
        groups.put(restoredGroup.id, restoredGroup);

        Tab focusTab = null;
        int restoredCount = 0;
        for (ClosedTabSnapshot snap : undo.tabs) {
            if (snap == null) continue;
            final GeckoSession session = newSession(snap.isPrivate);
            GeckoSession.SessionState applied = null;
            if (snap.state != null) {
                try {
                    session.restoreState(snap.state);
                    applied = snap.state;
                } catch (Exception e) {
                    Log.w(TAG, "restoreClosedGroup state failed", e);
                }
            }
            final Tab tab = new Tab(session);
            tab.isPrivate = snap.isPrivate;
            tab.latestState = applied;
            tab.url = snap.url;
            tab.title = snap.title.isEmpty()
                    ? (snap.isPrivate ? "Incognito tab" : "New tab") : snap.title;
            tab.desktopMode = snap.desktopMode;
            tab.lastUsedAt = SystemClock.elapsedRealtime();
            if (applied == null && !tab.url.isEmpty()) {
                tab.reloadOnOpen = tab.url;
            }
            tab.groupId = restoredGroup.id;
            tabs.add(tab);
            if (onTabCreated != null) {
                onTabCreated.accept(tab);
            }
            if (snap.wasActive || focusTab == null) {
                focusTab = tab;
            }
            restoredCount++;
        }

        if (focusTab != null) {
            activeIndex = tabs.indexOf(focusTab);
        }
        pruneEmptyGroups();
        notifyChanged();
        if (focusTab != null) notifyActive();
        return restoredCount;
    }

    /** Moves {@code dragged} to {@code target}'s slot when both belong to the same group. */
    public boolean reorderTabInGroup(Tab dragged, Tab target) {
        if (dragged == null || target == null || dragged == target) return false;
        if (dragged.groupId == null || !dragged.groupId.equals(target.groupId)) return false;
        return moveTabRaw(dragged, target);
    }

    /**
     * Rearranges {@code dragged} to {@code target}'s slot in the tab grid.
     * Supports reordering two ungrouped tabs (across normal/incognito or past groups),
     * two tabs in the same group, or pulling a grouped tab onto an ungrouped slot.
     */
    public boolean reorderTab(Tab dragged, Tab target) {
        if (dragged == null || target == null || dragged == target) return false;
        if (!tabs.contains(dragged) || !tabs.contains(target)) return false;
        if (dragged.groupId != null && dragged.groupId.equals(target.groupId)) {
            return reorderTabInGroup(dragged, target);
        }
        if (getGroupForTab(target) != null) {
            return false;
        }
        if (dragged.groupId != null) {
            dragged.groupId = null;
            pruneEmptyGroups();
        }
        return moveTabRaw(dragged, target);
    }

    /** Moves an ungrouped (or ungrouped-on-move) tab just before or after {@code targetGroupId}. */
    public boolean moveTabPastGroup(Tab dragged, String targetGroupId) {
        if (dragged == null || targetGroupId == null || !tabs.contains(dragged)) return false;
        if (targetGroupId.equals(dragged.groupId)) return false;
        final int fromIdx = tabs.indexOf(dragged);
        int firstIdx = -1;
        for (int i = 0; i < tabs.size(); i++) {
            if (targetGroupId.equals(tabs.get(i).groupId)) {
                firstIdx = i;
                break;
            }
        }
        if (firstIdx < 0 || fromIdx < 0) return false;
        final Tab active = getActiveTab();
        final boolean movingDown = fromIdx < firstIdx;
        if (dragged.groupId != null) {
            dragged.groupId = null;
        }
        tabs.remove(fromIdx);
        int firstAfter = -1;
        int lastAfter = -1;
        for (int i = 0; i < tabs.size(); i++) {
            if (targetGroupId.equals(tabs.get(i).groupId)) {
                if (firstAfter < 0) firstAfter = i;
                lastAfter = i;
            }
        }
        if (firstAfter < 0) {
            tabs.add(dragged);
        } else {
            final int insertAt = movingDown ? (lastAfter + 1) : firstAfter;
            tabs.add(Math.max(0, Math.min(insertAt, tabs.size())), dragged);
        }
        if (active != null) {
            activeIndex = tabs.indexOf(active);
        }
        pruneEmptyGroups();
        notifyChanged();
        return true;
    }

    /** Moves an entire group's contiguous tabs before or after {@code targetGroupId}. */
    public boolean reorderGroup(String draggedGroupId, String targetGroupId) {
        if (draggedGroupId == null || targetGroupId == null || draggedGroupId.equals(targetGroupId)) {
            return false;
        }
        if (!groups.containsKey(draggedGroupId) || !groups.containsKey(targetGroupId)) return false;
        final List<Tab> moved = getGroupTabs(draggedGroupId);
        if (moved.isEmpty()) return false;
        int draggedFirst = -1;
        int targetFirst = -1;
        for (int i = 0; i < tabs.size(); i++) {
            final String gid = tabs.get(i).groupId;
            if (draggedFirst < 0 && draggedGroupId.equals(gid)) draggedFirst = i;
            if (targetFirst < 0 && targetGroupId.equals(gid)) targetFirst = i;
        }
        if (draggedFirst < 0 || targetFirst < 0) return false;
        final Tab active = getActiveTab();
        final boolean movingDown = draggedFirst < targetFirst;
        tabs.removeAll(moved);
        int firstAfter = -1;
        int lastAfter = -1;
        for (int i = 0; i < tabs.size(); i++) {
            if (targetGroupId.equals(tabs.get(i).groupId)) {
                if (firstAfter < 0) firstAfter = i;
                lastAfter = i;
            }
        }
        if (firstAfter < 0) {
            tabs.addAll(moved);
        } else {
            final int insertAt = movingDown ? (lastAfter + 1) : firstAfter;
            tabs.addAll(Math.max(0, Math.min(insertAt, tabs.size())), moved);
        }
        if (active != null) {
            activeIndex = tabs.indexOf(active);
        }
        notifyChanged();
        return true;
    }

    /** Moves an entire group's contiguous tabs to an ungrouped {@code target} tab's position. */
    public boolean moveGroupToTab(String draggedGroupId, Tab target) {
        if (draggedGroupId == null || target == null || getGroupForTab(target) != null) return false;
        final List<Tab> moved = getGroupTabs(draggedGroupId);
        if (moved.isEmpty()) return false;
        int draggedFirst = -1;
        for (int i = 0; i < tabs.size(); i++) {
            if (draggedGroupId.equals(tabs.get(i).groupId)) {
                draggedFirst = i;
                break;
            }
        }
        final int targetIdxBefore = tabs.indexOf(target);
        if (draggedFirst < 0 || targetIdxBefore < 0) return false;
        final Tab active = getActiveTab();
        final boolean movingDown = draggedFirst < targetIdxBefore;
        tabs.removeAll(moved);
        final int targetIdxAfter = tabs.indexOf(target);
        if (targetIdxAfter < 0) {
            tabs.addAll(moved);
        } else {
            final int insertAt = movingDown ? (targetIdxAfter + 1) : targetIdxAfter;
            tabs.addAll(Math.max(0, Math.min(insertAt, tabs.size())), moved);
        }
        if (active != null) {
            activeIndex = tabs.indexOf(active);
        }
        notifyChanged();
        return true;
    }

    private boolean moveTabRaw(Tab dragged, Tab target) {
        final int fromIdx = tabs.indexOf(dragged);
        final int toIdx = tabs.indexOf(target);
        if (fromIdx < 0 || toIdx < 0 || fromIdx == toIdx) return false;
        final Tab active = getActiveTab();
        tabs.remove(fromIdx);
        int insertAt = tabs.indexOf(target);
        if (fromIdx < toIdx) insertAt++;
        insertAt = Math.max(0, Math.min(insertAt, tabs.size()));
        tabs.add(insertAt, dragged);
        if (active != null) {
            activeIndex = tabs.indexOf(active);
        }
        notifyChanged();
        return true;
    }

    /** Groups ungrouped tabs sharing the same host (2+ tabs per host, matching mode). */
    public int groupTabsBySite(Boolean privateFilter) {
        final LinkedHashMap<String, List<Tab>> buckets = new LinkedHashMap<>();
        for (Tab t : tabs) {
            if (t == null || getGroupForTab(t) != null) continue;
            if (privateFilter != null && t.isPrivate != privateFilter) continue;
            final String host = TabGroup.suggestTitleForUrl(t.url);
            if (host.isEmpty()) continue;
            final String key = (t.isPrivate ? "p:" : "n:") + host.toLowerCase(Locale.ROOT);
            List<Tab> list = buckets.get(key);
            if (list == null) {
                list = new ArrayList<>();
                buckets.put(key, list);
            }
            list.add(t);
        }
        int created = 0;
        for (List<Tab> members : buckets.values()) {
            if (members.size() < 2) continue;
            final String title = TabGroup.suggestTitleForUrl(members.get(0).url);
            if (createGroup(title, nextSuggestedColorIndex(), members) != null) {
                created++;
            }
        }
        return created;
    }

    public boolean areAnyGroupsExpanded(Boolean privateFilter) {
        for (TabGroup g : groups.values()) {
            if (privateFilter != null && g.isPrivate != privateFilter) continue;
            if (!g.collapsed) return true;
        }
        return false;
    }

    public void setAllGroupsCollapsed(boolean collapsed, Boolean privateFilter) {
        boolean changed = false;
        for (TabGroup g : groups.values()) {
            if (privateFilter != null && g.isPrivate != privateFilter) continue;
            if (g.collapsed != collapsed) {
                g.collapsed = collapsed;
                changed = true;
            }
        }
        if (changed) notifyChanged();
    }

    /** Ensures no orphaned/empty groups or dangling groupIds remain. */
    public void pruneEmptyGroups() {
        for (Tab t : tabs) {
            if (t.groupId != null) {
                final TabGroup g = groups.get(t.groupId);
                if (g == null || g.isPrivate != t.isPrivate) {
                    t.groupId = null;
                }
            }
        }
        final Iterator<Map.Entry<String, TabGroup>> it = groups.entrySet().iterator();
        while (it.hasNext()) {
            final Map.Entry<String, TabGroup> entry = it.next();
            final String gid = entry.getKey();
            boolean hasMember = false;
            for (Tab t : tabs) {
                if (gid.equals(t.groupId)) {
                    hasMember = true;
                    break;
                }
            }
            if (!hasMember) it.remove();
        }
    }

    private void closeSessionLater(GeckoSession session, long sessionCloseDelayMs) {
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
