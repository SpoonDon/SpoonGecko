package com.spoongecko.browser;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;
import org.mozilla.geckoview.GeckoSession;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * [H2] Tab persistence — format 2.
 *
 * Session states are serialized with the DOCUMENTED pair
 * SessionState.toString() / SessionState.fromString() — the same pair Firefox
 * and android-components use.
 *
 * The previous implementation wrote SessionState into a Parcel and stored
 * Base64(bytes). That round-trip is BROKEN on the pinned GeckoView
 * (158.0.20261007201254, verified in the AAR): writeToParcel() writes ONE
 * string, but SessionState.CREATOR.createFromParcel() calls readString()
 * TWICE (a null-check that consumes the value, then the real read). The
 * second read runs past the parcel end and throws, load() swallowed the
 * exception, and every restore silently returned an empty list — so the app
 * always reopened to a fresh startup page after the process was killed.
 *
 * The stored JSON now also keeps each tab's URL and title, so a restored tab
 * immediately shows the right address in the URL bar (and the home panel
 * stays out of the way). Tabs without a session state yet (fresh tabs) are
 * stored with an empty state, so they survive as empty tabs instead of
 * disappearing.
 *
 * Writing still happens on one shared background thread: persistNow() takes
 * its snapshot on the caller thread and marshals off-thread.
 *
 * [PERF] Three things keep the write volume down:
 *   - Event-driven saves (page-state / page-stop callbacks, which fire in
 *     bursts) go through saveSoon(): at most one save per SAVE_DEBOUNCE_MS,
 *     always taken from the state at the moment it runs.
 *   - Every save is compared with the previous one; when no tab's state, URL
 *     or title changed (e.g. onPause followed by onStop and onTrimMemory) the
 *     serialization and the SharedPreferences write are skipped entirely.
 *   - When a write does happen, only the tabs whose SessionState object
 *     changed are serialized again; the others reuse the string produced by
 *     the previous write (see {@link #serialized}).
 * Lifecycle saves (pause / stop / exit) still go through save(), which is
 * immediate, so nothing is ever lost when the app is backgrounded.
 */
public final class TabPersistence {

    private static final String TAG = "SpoonGecko";
    private static final String PREFS_TABS_NAME = "spoongecko_tabs";
    private static final String LEGACY_PREFS_NAME = "spoongecko_prefs";
    private static final String PREF_TABS = "tabs_json";
    private static final String PREF_SECONDARY_WINDOWS = "secondary_windows_json";
    private static final String PREF_SECONDARY_WINDOWS_CORRUPT = "secondary_windows_json_corrupt";
    private static final String PREF_MERGED_SECONDARY_KEYS = "merged_secondary_keys";
    private static final int MAX_MERGED_SECONDARY_KEYS = 32;
    private static final long SYNC_SAVE_TIMEOUT_MS = 1500L;
    private static final long SAVE_DEBOUNCE_MS = 500L;

    /** Single shared writer thread for the whole process. */
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "spoongecko-tab-persist");
        t.setDaemon(true);
        return t;
    });

    /** Process-wide instance, so the debounce state is shared by every caller. */
    private static TabPersistence sharedInstance;

    /** Coordinates lastSubmitted, submitGeneration, and serialized across UI & IO threads. */
    private static final Object SERIALIZE_LOCK = new Object();

    /** What the most recent write was built from; used to skip identical writes. */
    private static Snapshot lastSubmitted;
    private static long submitGeneration = 0L;
    private static Future<?> lastSubmittedFuture;

    /**
     * [PERF] The strings produced by the previous write, keyed by the exact
     * SessionState object they came from. While browsing, only the active
     * tab's state changes, so every other tab can reuse its string instead of
     * being serialized again on each save.
     *
     * Identity-keyed on purpose: the state objects are replaced (never
     * mutated) when a tab changes, and an identity map never evaluates
     * equals()/hashCode() of the state itself. Guarded by SERIALIZE_LOCK and
     * replaced wholesale at the end of every successful write, so it holds at
     * most one entry per open tab and cannot grow.
     */
    private static IdentityHashMap<GeckoSession.SessionState, String> serialized =
            new IdentityHashMap<>();

    /** Per-secondary-window caches guarded by SERIALIZE_LOCK. */
    private static final Map<String, Snapshot> lastSecondarySubmitted = new HashMap<>();
    private static final Map<String, Long> secondarySubmitGeneration = new HashMap<>();
    private static final Map<String, Future<?>> lastSecondarySubmittedFuture = new HashMap<>();
    private static final Map<String, IdentityHashMap<GeckoSession.SessionState, String>> secondarySerialized =
            new HashMap<>();

    public static final class OrphanedWindows {
        public final List<String> keys;
        public final List<Restored> windows;

        public OrphanedWindows(List<String> keys, List<Restored> windows) {
            this.keys = keys;
            this.windows = windows;
        }

        public boolean isEmpty() {
            return keys.isEmpty();
        }
    }

    public static final class SavedGroup {
        public final String id;
        public final String title;
        public final int colorIndex;
        public final boolean collapsed;

        public SavedGroup(String id, String title, int colorIndex, boolean collapsed) {
            this.id = id == null ? "" : id;
            this.title = title == null ? "" : title;
            this.colorIndex = colorIndex;
            this.collapsed = collapsed;
        }
    }

    public static final class Restored {
        public final List<GeckoSession.SessionState> states;
        public final List<String> urls;
        public final List<String> titles;
        public final int activeIndex;
        /** Per tab: was "Desktop site" on. Same length as states. */
        public final List<Boolean> desktop;
        /** Per tab: optional TabGroup id (empty string when ungrouped). Same length as states. */
        public final List<String> groupIds;
        /** Per tab: keep-warm protection from soft hibernation. Same length as states. */
        public final List<Boolean> keepWarm;
        /** Restored non-private group definitions. */
        public final List<SavedGroup> groups;

        public Restored(List<GeckoSession.SessionState> states, List<String> urls,
                        List<String> titles, int activeIndex, List<Boolean> desktop,
                        List<String> groupIds, List<Boolean> keepWarm, List<SavedGroup> groups) {
            this.states = states;
            this.urls = urls;
            this.titles = titles;
            this.activeIndex = activeIndex;
            this.desktop = desktop;
            this.groupIds = groupIds;
            this.keepWarm = keepWarm;
            this.groups = groups;
        }
    }

    /** Immutable copy of everything one write consists of. */
    private static final class Snapshot {
        final List<GeckoSession.SessionState> states;
        final List<String> urls;
        final List<String> titles;
        final List<Boolean> desktop;
        final List<String> groupIds;
        final List<Boolean> keepWarm;
        final List<SavedGroup> groups;
        final int active;

        Snapshot(List<GeckoSession.SessionState> states, List<String> urls,
                 List<String> titles, List<Boolean> desktop,
                 List<String> groupIds, List<Boolean> keepWarm,
                 List<SavedGroup> groups, int active) {
            this.states = states;
            this.urls = urls;
            this.titles = titles;
            this.desktop = desktop;
            this.groupIds = groupIds;
            this.keepWarm = keepWarm;
            this.groups = groups;
            this.active = active;
        }

        /**
         * SessionState instances are immutable and replaced (never mutated)
         * when a tab's state changes, so reference equality is exact.
         */
        boolean sameAs(Snapshot o) {
            if (o == null || active != o.active
                    || states.size() != o.states.size()
                    || groups.size() != o.groups.size()) {
                return false;
            }
            for (int i = 0; i < states.size(); i++) {
                if (states.get(i) != o.states.get(i)) return false;
                if (!urls.get(i).equals(o.urls.get(i))) return false;
                if (!titles.get(i).equals(o.titles.get(i))) return false;
                if (!desktop.get(i).equals(o.desktop.get(i))) return false;
                if (!groupIds.get(i).equals(o.groupIds.get(i))) return false;
                if (!keepWarm.get(i).equals(o.keepWarm.get(i))) return false;
            }
            for (int i = 0; i < groups.size(); i++) {
                final SavedGroup a = groups.get(i);
                final SavedGroup b = o.groups.get(i);
                if (!a.id.equals(b.id)
                        || !a.title.equals(b.title)
                        || a.colorIndex != b.colorIndex
                        || a.collapsed != b.collapsed) {
                    return false;
                }
            }
            return true;
        }
    }

    private final Context appContext;
    private final Handler main = new Handler(Looper.getMainLooper());

    // Main thread only.
    private Runnable pendingSave;
    private final Map<String, Runnable> pendingSecondarySaves = new HashMap<>();

    public TabPersistence(Context ctx) {
        this.appContext = ctx.getApplicationContext();
    }

    private static synchronized TabPersistence shared(Context ctx) {
        if (sharedInstance == null) sharedInstance = new TabPersistence(ctx);
        return sharedInstance;
    }

    /** Immediate save — use at lifecycle moments (pause, stop, trim, exit). */
    public static void save(Context ctx, TabManager tabManager) {
        shared(ctx).persistNow(tabManager);
    }

    /** Immediate save that waits briefly for disk commit (used when Bundle overflows). */
    public static void saveNowSync(Context ctx, TabManager tabManager) {
        shared(ctx).persistNowSync(tabManager);
    }

    /** Coalesced save — use for event storms (onSessionStateChange, onPageStop). */
    public static void saveSoon(Context ctx, TabManager tabManager) {
        shared(ctx).scheduleSave(tabManager);
    }

    /** Drops a queued coalesced save. Call before the tab set is torn down. */
    public static void cancelPendingSave() {
        final TabPersistence p;
        synchronized (TabPersistence.class) {
            p = sharedInstance;
        }
        if (p != null) p.cancelPending();
    }

    /** Releases cached serialized SessionState JSON strings under memory pressure. */
    public static void trimMemory() {
        synchronized (SERIALIZE_LOCK) {
            serialized = new IdentityHashMap<>();
            secondarySerialized.clear();
        }
    }

    /** Returns a cached serialized string for {@code state} if already written, avoiding UI-thread re-serialization. */
    public static String getCachedStateString(GeckoSession.SessionState state) {
        if (state == null) return null;
        synchronized (SERIALIZE_LOCK) {
            final String mainHit = serialized.get(state);
            if (mainHit != null) return mainHit;
            for (IdentityHashMap<GeckoSession.SessionState, String> map : secondarySerialized.values()) {
                final String hit = map.get(state);
                if (hit != null) return hit;
            }
            return null;
        }
    }

    /** Releases cached serialized SessionState JSON strings under memory pressure. */
    public static void trimMemory() {
        synchronized (SERIALIZE_LOCK) {
            serialized = new IdentityHashMap<>();
            secondarySerialized.clear();
        }
    }

    /** Returns a cached serialized string for {@code state} if already written, avoiding UI-thread re-serialization. */
    public static String getCachedStateString(GeckoSession.SessionState state) {
        if (state == null) return null;
        synchronized (SERIALIZE_LOCK) {
            final String mainHit = serialized.get(state);
            if (mainHit != null) return mainHit;
            for (IdentityHashMap<GeckoSession.SessionState, String> map : secondarySerialized.values()) {
                final String hit = map.get(state);
                if (hit != null) return hit;
            }
            return null;
        }
    }

    /** Immediate save for a secondary window (BrowserWindowActivity). */
    public static void saveSecondary(Context ctx, String windowKey, TabManager tabManager) {
        if (windowKey == null || windowKey.isEmpty()) return;
        shared(ctx).persistSecondaryNow(windowKey, tabManager);
    }

    /** Immediate secondary save that waits briefly for disk commit (used when Bundle overflows). */
    public static void saveSecondaryNowSync(Context ctx, String windowKey, TabManager tabManager) {
        if (windowKey == null || windowKey.isEmpty()) return;
        shared(ctx).persistSecondaryNowSync(windowKey, tabManager);
    }

    /** Coalesced save for a secondary window (BrowserWindowActivity). */
    public static void saveSecondarySoon(Context ctx, String windowKey, TabManager tabManager) {
        if (windowKey == null || windowKey.isEmpty()) return;
        shared(ctx).scheduleSecondarySave(windowKey, tabManager);
    }

    /** Drops a queued coalesced save for a secondary window. */
    public static void cancelPendingSecondarySave(String windowKey) {
        if (windowKey == null || windowKey.isEmpty()) return;
        final TabPersistence p;
        synchronized (TabPersistence.class) {
            p = sharedInstance;
        }
        if (p != null) p.cancelPendingSecondary(windowKey);
    }

    /** Removes a secondary window snapshot (only when closed intentionally by the user). */
    public static void removeSecondary(Context ctx, String windowKey) {
        if (windowKey == null || windowKey.isEmpty()) return;
        shared(ctx).removeSecondaryNow(windowKey);
    }

    /** Returns true if this secondary window snapshot was already merged into the main window. */
    public static boolean wasSecondaryWindowMerged(Context ctx, String windowKey) {
        if (ctx == null || windowKey == null || windowKey.isEmpty()) return false;
        try {
            final SharedPreferences prefs =
                    ctx.getSharedPreferences(PREFS_TABS_NAME, Context.MODE_PRIVATE);
            final Set<String> merged = prefs.getStringSet(PREF_MERGED_SECONDARY_KEYS, null);
            return merged != null && merged.contains(windowKey);
        } catch (Exception e) {
            Log.w(TAG, "wasSecondaryWindowMerged failed", e);
            return false;
        }
    }

    /**
     * Persists the main window's tabs and, only after that write commits (or is
     * already up to date), clears the consumed secondary window keys on the same
     * single-threaded IO executor so a crash between steps never drops tabs.
     */
    public static void saveAndClearSecondaryWindows(Context ctx, TabManager tabManager,
                                                    List<String> keysToClear) {
        shared(ctx).persistNowAndClearSecondary(tabManager, keysToClear);
    }

    /**
     * Coalesced save: the first call schedules a save SAVE_DEBOUNCE_MS later,
     * further calls in that window are absorbed. The snapshot is taken when
     * the save actually runs, so it always reflects the latest state. Main
     * thread only.
     */
    public void scheduleSave(final TabManager tabManager) {
        if (tabManager == null || pendingSave != null) return;
        pendingSave = () -> {
            pendingSave = null;
            // Zero tabs means the tab set is being torn down — never overwrite
            // the saved tabs with an empty list from a delayed callback.
            if (tabManager.count() > 0) persistNow(tabManager);
        };
        main.postDelayed(pendingSave, SAVE_DEBOUNCE_MS);
    }

    private void cancelPending() {
        if (pendingSave != null) {
            main.removeCallbacks(pendingSave);
            pendingSave = null;
        }
    }

    private void scheduleSecondarySave(final String windowKey, final TabManager tabManager) {
        if (tabManager == null || pendingSecondarySaves.containsKey(windowKey)) return;
        final Runnable task = () -> {
            pendingSecondarySaves.remove(windowKey);
            if (tabManager.count() > 0) persistSecondaryNow(windowKey, tabManager);
        };
        pendingSecondarySaves.put(windowKey, task);
        main.postDelayed(task, SAVE_DEBOUNCE_MS);
    }

    private void cancelPendingSecondary(String windowKey) {
        final Runnable task = pendingSecondarySaves.remove(windowKey);
        if (task != null) {
            main.removeCallbacks(task);
        }
    }

    /** Immediate save — snapshot on the caller thread, heavy work on IO. */
    public void persistNow(TabManager tabManager) {
        persistNowAndClearSecondary(tabManager, null, false);
    }

    private void persistNowSync(TabManager tabManager) {
        persistNowAndClearSecondary(tabManager, null, true);
    }

    private void persistNowAndClearSecondary(TabManager tabManager, List<String> keysToClear) {
        persistNowAndClearSecondary(tabManager, keysToClear, false);
    }

    private void persistNowAndClearSecondary(TabManager tabManager, List<String> keysToClear,
                                             boolean waitForCommit) {
        if (tabManager == null) return;
        cancelPending();   // this save supersedes a queued one
        final Snapshot snap = captureSnapshot(tabManager);
        final List<String> clearCopy = (keysToClear == null || keysToClear.isEmpty())
                ? null : new ArrayList<>(keysToClear);
        final long gen;
        final boolean shouldWrite;
        final Future<?> existingFuture;
        synchronized (SERIALIZE_LOCK) {
            if (snap.sameAs(lastSubmitted)) {
                shouldWrite = false;
                gen = submitGeneration;
                existingFuture = lastSubmittedFuture;
            } else {
                lastSubmitted = snap;
                gen = ++submitGeneration;
                shouldWrite = true;
                existingFuture = null;
            }
        }
        if (!shouldWrite && clearCopy == null) {
            if (waitForCommit && existingFuture != null) {
                try {
                    existingFuture.get(SYNC_SAVE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                } catch (Exception e) {
                    Log.w(TAG, "persistNowSync waiting for in-flight save failed", e);
                }
            }
            return;
        }
        final Future<?> future = IO.submit(() -> {
            boolean ok = true;
            if (shouldWrite) {
                ok = write(snap, gen);
            }
            if (ok && clearCopy != null) {
                removeSecondaryKeysSync(clearCopy, true);
            }
        });
        if (shouldWrite) {
            synchronized (SERIALIZE_LOCK) {
                if (submitGeneration == gen) {
                    lastSubmittedFuture = future;
                }
            }
        }
        if (waitForCommit) {
            try {
                future.get(SYNC_SAVE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (Exception e) {
                Log.w(TAG, "persistNowSync timed out or failed", e);
            }
        }
    }

    private void persistSecondaryNow(String windowKey, TabManager tabManager) {
        persistSecondaryNow(windowKey, tabManager, false);
    }

    private void persistSecondaryNowSync(String windowKey, TabManager tabManager) {
        persistSecondaryNow(windowKey, tabManager, true);
    }

    private void persistSecondaryNow(String windowKey, TabManager tabManager,
                                     boolean waitForCommit) {
        if (tabManager == null || windowKey == null || windowKey.isEmpty()) return;
        cancelPendingSecondary(windowKey);
        final Snapshot snap = captureSnapshot(tabManager);
        if (snap.states.isEmpty()) {
            // Incognito-only or empty secondary window leaves nothing on disk.
            removeSecondaryNow(windowKey, waitForCommit);
            return;
        }
        final long gen;
        final Future<?> existingFuture;
        synchronized (SERIALIZE_LOCK) {
            if (snap.sameAs(lastSecondarySubmitted.get(windowKey))) {
                existingFuture = lastSecondarySubmittedFuture.get(windowKey);
                gen = -1L;
            } else {
                lastSecondarySubmitted.put(windowKey, snap);
                gen = secondarySubmitGeneration.getOrDefault(windowKey, 0L) + 1L;
                secondarySubmitGeneration.put(windowKey, gen);
                existingFuture = null;
            }
        }
        if (gen < 0L) {
            if (waitForCommit && existingFuture != null) {
                try {
                    existingFuture.get(SYNC_SAVE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                } catch (Exception e) {
                    Log.w(TAG, "persistSecondaryNowSync waiting for in-flight save failed", e);
                }
            }
            return;
        }
        final Future<?> future = IO.submit(() -> writeSecondary(windowKey, snap, gen));
        synchronized (SERIALIZE_LOCK) {
            if (secondarySubmitGeneration.getOrDefault(windowKey, 0L) == gen) {
                lastSecondarySubmittedFuture.put(windowKey, future);
            }
        }
        if (waitForCommit) {
            try {
                future.get(SYNC_SAVE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (Exception e) {
                Log.w(TAG, "persistSecondaryNowSync timed out or failed", e);
            }
        }
    }

    private void removeSecondaryNow(String windowKey) {
        removeSecondaryNow(windowKey, false);
    }

    private void removeSecondaryNow(String windowKey, boolean waitForCommit) {
        cancelPendingSecondary(windowKey);
        synchronized (SERIALIZE_LOCK) {
            lastSecondarySubmitted.remove(windowKey);
            lastSecondarySubmittedFuture.remove(windowKey);
            secondarySerialized.remove(windowKey);
            final long gen = secondarySubmitGeneration.getOrDefault(windowKey, 0L) + 1L;
            secondarySubmitGeneration.put(windowKey, gen);
        }
        final List<String> single = Collections.singletonList(windowKey);
        final java.util.concurrent.Future<?> future =
                IO.submit(() -> removeSecondaryKeysSync(single, false));
        if (waitForCommit) {
            try {
                future.get(SYNC_SAVE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (Exception e) {
                Log.w(TAG, "removeSecondaryNow sync timed out or failed", e);
            }
        }
    }

    private static Snapshot captureSnapshot(TabManager tabManager) {
        final List<GeckoSession.SessionState> states = new ArrayList<>();
        final List<String> urls = new ArrayList<>();
        final List<String> titles = new ArrayList<>();
        final List<Boolean> desktop = new ArrayList<>();
        final List<String> groupIds = new ArrayList<>();
        final List<Boolean> keepWarm = new ArrayList<>();
        final List<SavedGroup> groups = new ArrayList<>();
        final java.util.Set<String> referencedGroupIds = new java.util.HashSet<>();
        final List<Tab> tabs = tabManager.getTabs();
        final int active = tabManager.getActiveIndex();

        int savedIndex = 0;
        int savedActive = 0;
        for (int i = 0; i < tabs.size(); i++) {
            Tab t = tabs.get(i);
            // [INCOGNITO] An incognito tab is never saved, so it leaves nothing on the device.
            // When it is the tab on screen, the saved "active" tab is the saved tab just before it.
            if (t.isPrivate) {
                if (i == active) savedActive = Math.max(0, savedIndex - 1);
                continue;
            }
            if (i == active) savedActive = savedIndex;    // [M5] index in saved array
            states.add(t.latestState);                    // null allowed -> empty tab
            urls.add(t.url == null ? "" : t.url);
            titles.add(t.title == null ? "" : t.title);
            desktop.add(t.desktopMode);
            keepWarm.add(t.keepWarm);
            final TabGroup g = tabManager.getGroupForTab(t);
            final String gid = (g != null && !g.isPrivate) ? g.id : "";
            groupIds.add(gid);
            if (!gid.isEmpty()) referencedGroupIds.add(gid);
            savedIndex++;
        }

        for (TabGroup g : tabManager.getGroups(false)) {
            if (g != null && referencedGroupIds.contains(g.id)) {
                groups.add(new SavedGroup(g.id, g.title, g.colorIndex, g.collapsed));
            }
        }

        return new Snapshot(states, urls, titles, desktop, groupIds, keepWarm, groups, savedActive);
    }

    private static JSONObject serializeSnapshot(Snapshot snap,
                                                IdentityHashMap<GeckoSession.SessionState, String> previous,
                                                IdentityHashMap<GeckoSession.SessionState, String> current)
            throws Exception {
        JSONArray arr = new JSONArray();
        for (int i = 0; i < snap.states.size(); i++) {
            GeckoSession.SessionState s = snap.states.get(i);
            JSONObject obj = new JSONObject();
            String text = null;
            if (s != null) {
                text = previous.get(s);
                if (text == null) {
                    try {
                        text = s.toString();
                    } catch (Exception | OutOfMemoryError e) {
                        Log.w(TAG, "SessionState.toString failed for tab " + i, e);
                        text = null;
                    }
                }
                if (text != null) current.put(s, text);
            }
            obj.put("s", text);
            obj.put("u", snap.urls.get(i));
            obj.put("t", snap.titles.get(i));
            if (snap.desktop.get(i)) obj.put("d", true);   // only written when on: keeps the data small
            if (snap.keepWarm.get(i)) obj.put("kw", true);
            final String gid = snap.groupIds.get(i);
            if (!gid.isEmpty()) obj.put("g", gid);
            arr.put(obj);
        }
        JSONArray groupsArr = new JSONArray();
        for (SavedGroup g : snap.groups) {
            JSONObject gObj = new JSONObject();
            gObj.put("id", g.id);
            gObj.put("t", g.title);
            gObj.put("c", g.colorIndex);
            if (g.collapsed) gObj.put("x", true);
            groupsArr.put(gObj);
        }
        JSONObject root = new JSONObject();
        root.put("format", 3);
        root.put("active", snap.active);
        root.put("tabs", arr);
        if (groupsArr.length() > 0) root.put("groups", groupsArr);
        return root;
    }

    private boolean write(Snapshot snap, long gen) {
        try {
            // [PERF] Strings from the previous write, and the ones for this write.
            final IdentityHashMap<GeckoSession.SessionState, String> previous;
            synchronized (SERIALIZE_LOCK) {
                previous = serialized;
            }
            final IdentityHashMap<GeckoSession.SessionState, String> current =
                    new IdentityHashMap<>();
            final JSONObject root = serializeSnapshot(snap, previous, current);
            final boolean committed = appContext
                    .getSharedPreferences(PREFS_TABS_NAME, Context.MODE_PRIVATE)
                    .edit().putString(PREF_TABS, root.toString()).commit();
            if (committed) {
                synchronized (SERIALIZE_LOCK) {
                    serialized = current;   // only after a successful write; drops strings of closed/replaced states
                }
                return true;
            } else {
                Log.w(TAG, "persistTabs commit returned false");
                synchronized (SERIALIZE_LOCK) {
                    if (submitGeneration == gen) lastSubmitted = null;
                }
                return false;
            }
        } catch (Exception e) {
            Log.w(TAG, "persistTabs failed", e);
            synchronized (SERIALIZE_LOCK) {
                if (submitGeneration == gen) lastSubmitted = null;   // let the next save retry instead of being skipped
            }
            return false;
        }
    }

    private void writeSecondary(String windowKey, Snapshot snap, long gen) {
        try {
            final IdentityHashMap<GeckoSession.SessionState, String> previous;
            synchronized (SERIALIZE_LOCK) {
                final long latestGen = secondarySubmitGeneration.getOrDefault(windowKey, 0L);
                if (gen != latestGen) return;
                final IdentityHashMap<GeckoSession.SessionState, String> cached =
                        secondarySerialized.get(windowKey);
                previous = cached != null ? cached : new IdentityHashMap<>();
            }
            final IdentityHashMap<GeckoSession.SessionState, String> current =
                    new IdentityHashMap<>();
            final JSONObject entry = serializeSnapshot(snap, previous, current);
            entry.put("ts", System.currentTimeMillis());

            final SharedPreferences prefs =
                    appContext.getSharedPreferences(PREFS_TABS_NAME, Context.MODE_PRIVATE);
            JSONObject all;
            String corruptBackup = null;
            final String existing = prefs.getString(PREF_SECONDARY_WINDOWS, null);
            if (existing != null && !existing.isEmpty()) {
                try {
                    all = new JSONObject(existing);
                } catch (Exception e) {
                    Log.w(TAG, "Corrupt secondary_windows_json quarantined before save", e);
                    corruptBackup = existing;
                    all = new JSONObject();
                }
            } else {
                all = new JSONObject();
            }
            synchronized (SERIALIZE_LOCK) {
                if (gen != secondarySubmitGeneration.getOrDefault(windowKey, 0L)) return;
            }
            all.put(windowKey, entry);
            final SharedPreferences.Editor ed = prefs.edit();
            if (corruptBackup != null) {
                ed.putString(PREF_SECONDARY_WINDOWS_CORRUPT, corruptBackup);
            }
            final boolean committed = ed
                    .putString(PREF_SECONDARY_WINDOWS, all.toString())
                    .commit();
            if (committed) {
                synchronized (SERIALIZE_LOCK) {
                    if (gen == secondarySubmitGeneration.getOrDefault(windowKey, 0L)) {
                        secondarySerialized.put(windowKey, current);
                    }
                }
            } else {
                Log.w(TAG, "persistSecondary commit returned false");
                synchronized (SERIALIZE_LOCK) {
                    if (gen == secondarySubmitGeneration.getOrDefault(windowKey, 0L)) {
                        lastSecondarySubmitted.remove(windowKey);
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "persistSecondary failed", e);
            synchronized (SERIALIZE_LOCK) {
                if (gen == secondarySubmitGeneration.getOrDefault(windowKey, 0L)) {
                    lastSecondarySubmitted.remove(windowKey);
                }
            }
        }
    }

    private void removeSecondaryKeysSync(List<String> keys, boolean recordMerged) {
        if (keys == null || keys.isEmpty()) return;
        synchronized (SERIALIZE_LOCK) {
            for (String key : keys) {
                if (key == null || key.isEmpty()) continue;
                lastSecondarySubmitted.remove(key);
                secondarySerialized.remove(key);
                secondarySubmitGeneration.remove(key);
            }
        }
        try {
            final SharedPreferences prefs =
                    appContext.getSharedPreferences(PREFS_TABS_NAME, Context.MODE_PRIVATE);
            final String existing = prefs.getString(PREF_SECONDARY_WINDOWS, null);
            JSONObject all;
            String corruptBackup = null;
            boolean changed = false;
            if (existing != null && !existing.isEmpty()) {
                try {
                    all = new JSONObject(existing);
                } catch (Exception e) {
                    Log.w(TAG, "Corrupt secondary_windows_json quarantined during cleanup", e);
                    corruptBackup = existing;
                    all = new JSONObject();
                    changed = true;
                }
            } else {
                all = new JSONObject();
            }
            for (String key : keys) {
                if (key != null && all.has(key)) {
                    all.remove(key);
                    changed = true;
                }
            }
            if (!changed && !recordMerged && corruptBackup == null) return;
            final SharedPreferences.Editor ed = prefs.edit();
            if (corruptBackup != null) {
                ed.putString(PREF_SECONDARY_WINDOWS_CORRUPT, corruptBackup);
            }
            if (changed) {
                if (all.length() == 0) {
                    ed.remove(PREF_SECONDARY_WINDOWS);
                } else {
                    ed.putString(PREF_SECONDARY_WINDOWS, all.toString());
                }
            }
            if (recordMerged) {
                final LinkedHashSet<String> merged = new LinkedHashSet<>();
                final Set<String> prior = prefs.getStringSet(PREF_MERGED_SECONDARY_KEYS, null);
                if (prior != null) merged.addAll(prior);
                for (String key : keys) {
                    if (key != null && !key.isEmpty()) {
                        merged.remove(key);
                        merged.add(key);
                    }
                }
                while (merged.size() > MAX_MERGED_SECONDARY_KEYS) {
                    final Iterator<String> it = merged.iterator();
                    it.next();
                    it.remove();
                }
                ed.putStringSet(PREF_MERGED_SECONDARY_KEYS, merged);
            }
            ed.commit();
        } catch (Exception e) {
            Log.w(TAG, "removeSecondaryKeys failed", e);
        }
    }

    private static Restored parseRestored(JSONObject root) throws Exception {
        List<GeckoSession.SessionState> out = new ArrayList<>();
        List<String> urls = new ArrayList<>();
        List<String> titles = new ArrayList<>();
        List<Boolean> desktop = new ArrayList<>();
        List<String> groupIds = new ArrayList<>();
        List<Boolean> keepWarm = new ArrayList<>();
        List<SavedGroup> groups = new ArrayList<>();
        int activeIndex = 0;

        JSONArray groupsArr = root.optJSONArray("groups");
        if (groupsArr != null) {
            for (int i = 0; i < groupsArr.length(); i++) {
                JSONObject gObj = groupsArr.optJSONObject(i);
                if (gObj == null) continue;
                String gid = gObj.optString("id", "").trim();
                if (gid.isEmpty()) continue;
                groups.add(new SavedGroup(
                        gid,
                        gObj.optString("t", ""),
                        gObj.optInt("c", 0),
                        gObj.optBoolean("x", false)));
            }
        }
        JSONArray arr = root.getJSONArray("tabs");
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.getJSONObject(i);
            String s = o.optString("s", "");
            GeckoSession.SessionState state = null;
            if (s != null && !s.isEmpty()) {
                try {
                    // fromString() — NOT the broken Parcelable CREATOR.
                    state = GeckoSession.SessionState.fromString(s);
                } catch (Exception e) {
                    Log.w(TAG, "session state parse failed", e);
                }
            }
            out.add(state);                              // null -> empty tab
            urls.add(o.optString("u", ""));
            titles.add(o.optString("t", ""));
            desktop.add(o.optBoolean("d", false));       // absent in data saved by older versions
            keepWarm.add(o.optBoolean("kw", false));
            groupIds.add(o.optString("g", ""));
        }
        activeIndex = root.optInt("active", 0);
        activeIndex = out.isEmpty() ? 0 : Math.max(0, Math.min(activeIndex, out.size() - 1));
        return new Restored(out, urls, titles, activeIndex, desktop, groupIds, keepWarm, groups);
    }

    /** Called once at startup; synchronous by design. */
    public static Restored load(Context ctx) {
        try {
            final SharedPreferences tabsPrefs =
                    ctx.getSharedPreferences(PREFS_TABS_NAME, Context.MODE_PRIVATE);
            String raw = tabsPrefs.getString(PREF_TABS, null);
            if (raw == null) {
                final SharedPreferences legacyPrefs =
                        ctx.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE);
                raw = legacyPrefs.getString(PREF_TABS, null);
                if (raw != null) {
                    if (tabsPrefs.edit().putString(PREF_TABS, raw).commit()) {
                        legacyPrefs.edit().remove(PREF_TABS).apply();
                    }
                }
            }
            if (raw == null) {
                return emptyRestored();
            }
            return parseRestored(new JSONObject(raw));
        } catch (Exception e) {
            Log.w(TAG, "loadTabs failed", e);
            return emptyRestored();
        }
    }

    /** Loads a single secondary window snapshot by key (for over-budget Bundle recreation). */
    public static Restored loadSecondary(Context ctx, String windowKey) {
        if (ctx == null || windowKey == null || windowKey.isEmpty()) return emptyRestored();
        try {
            final SharedPreferences prefs =
                    ctx.getSharedPreferences(PREFS_TABS_NAME, Context.MODE_PRIVATE);
            final String raw = prefs.getString(PREF_SECONDARY_WINDOWS, null);
            if (raw == null || raw.isEmpty()) return emptyRestored();
            final JSONObject all = new JSONObject(raw);
            final JSONObject obj = all.optJSONObject(windowKey);
            if (obj == null) return emptyRestored();
            return parseRestored(obj);
        } catch (Exception e) {
            Log.w(TAG, "loadSecondary failed for " + windowKey, e);
            return emptyRestored();
        }
    }

    /**
     * Loads saved secondary windows that are no longer live in this process,
     * ordered oldest-to-newest by their last saved timestamp.
     */
    public static OrphanedWindows loadOrphanedSecondaryWindows(Context ctx,
                                                              Set<String> activeWindowKeys) {
        final List<String> keys = new ArrayList<>();
        final List<Restored> windows = new ArrayList<>();
        try {
            final SharedPreferences prefs =
                    ctx.getSharedPreferences(PREFS_TABS_NAME, Context.MODE_PRIVATE);
            final String raw = prefs.getString(PREF_SECONDARY_WINDOWS, null);
            if (raw == null || raw.isEmpty()) {
                return new OrphanedWindows(keys, windows);
            }
            final JSONObject all = new JSONObject(raw);
            final List<Map.Entry<String, JSONObject>> entries = new ArrayList<>();
            final Iterator<String> it = all.keys();
            while (it.hasNext()) {
                final String key = it.next();
                if (key == null || key.isEmpty()) continue;
                if (activeWindowKeys != null && activeWindowKeys.contains(key)) continue;
                final JSONObject obj = all.optJSONObject(key);
                if (obj != null) {
                    entries.add(new java.util.AbstractMap.SimpleImmutableEntry<>(key, obj));
                }
            }
            entries.sort(Comparator.comparingLong(e -> e.getValue().optLong("ts", 0L)));
            for (Map.Entry<String, JSONObject> entry : entries) {
                keys.add(entry.getKey());
                try {
                    windows.add(parseRestored(entry.getValue()));
                } catch (Exception e) {
                    Log.w(TAG, "secondary window parse failed for " + entry.getKey(), e);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "loadOrphanedSecondaryWindows failed", e);
        }
        return new OrphanedWindows(keys, windows);
    }

    private static Restored emptyRestored() {
        return new Restored(
                new ArrayList<>(),
                new ArrayList<>(),
                new ArrayList<>(),
                0,
                new ArrayList<>(),
                new ArrayList<>(),
                new ArrayList<>(),
                new ArrayList<>());
    }
}
