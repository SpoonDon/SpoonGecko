package com.spoongecko.browser;

import android.content.Context;
import android.content.SharedPreferences;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class TabPersistenceTest {

    private static final String PREFS_TABS = "spoongecko_tabs";
    private static final String PREFS_LEGACY = "spoongecko_prefs";
    private static final String KEY_TABS = "tabs_json";

    private Context ctx;

    @Before
    public void setUp() {
        ctx = RuntimeEnvironment.getApplication();
        clearPrefs();
    }

    @After
    public void tearDown() {
        clearPrefs();
    }

    private void clearPrefs() {
        ctx.getSharedPreferences(PREFS_TABS, Context.MODE_PRIVATE).edit().clear().commit();
        ctx.getSharedPreferences(PREFS_LEGACY, Context.MODE_PRIVATE).edit().clear().commit();
    }

    private SharedPreferences tabsPrefs() {
        return ctx.getSharedPreferences(PREFS_TABS, Context.MODE_PRIVATE);
    }

    private SharedPreferences legacyPrefs() {
        return ctx.getSharedPreferences(PREFS_LEGACY, Context.MODE_PRIVATE);
    }

    @Test
    public void load_emptyPrefs_returnsEmptyRestored() {
        final TabPersistence.Restored r = TabPersistence.load(ctx);
        assertNotNull(r);
        assertTrue(r.states.isEmpty());
        assertTrue(r.urls.isEmpty());
        assertTrue(r.titles.isEmpty());
        assertTrue(r.desktop.isEmpty());
        assertTrue(r.groupIds.isEmpty());
        assertTrue(r.keepWarm.isEmpty());
        assertTrue(r.groups.isEmpty());
        assertEquals(0, r.activeIndex);
    }

    @Test
    public void load_format3FullJson_restoresTabsFlagsAndGroups() {
        final String json = "{"
                + "\"format\":3,"
                + "\"active\":1,"
                + "\"groups\":[{\"id\":\"g1\",\"t\":\"Work\",\"c\":3,\"x\":true}],"
                + "\"tabs\":["
                + "{\"s\":\"\",\"u\":\"https://example.com\",\"t\":\"Example\",\"d\":true,\"kw\":true,\"g\":\"g1\"},"
                + "{\"s\":\"\",\"u\":\"https://news.ycombinator.com\",\"t\":\"HN\"}"
                + "]"
                + "}";
        tabsPrefs().edit().putString(KEY_TABS, json).commit();

        final TabPersistence.Restored r = TabPersistence.load(ctx);
        assertEquals(1, r.activeIndex);
        assertEquals(2, r.states.size());
        assertNull(r.states.get(0));
        assertNull(r.states.get(1));

        assertEquals(Arrays.asList("https://example.com", "https://news.ycombinator.com"), r.urls);
        assertEquals(Arrays.asList("Example", "HN"), r.titles);
        assertEquals(Arrays.asList(true, false), r.desktop);
        assertEquals(Arrays.asList(true, false), r.keepWarm);
        assertEquals(Arrays.asList("g1", ""), r.groupIds);

        assertEquals(1, r.groups.size());
        final TabPersistence.SavedGroup g = r.groups.get(0);
        assertEquals("g1", g.id);
        assertEquals("Work", g.title);
        assertEquals(3, g.colorIndex);
        assertTrue(g.collapsed);
    }

    @Test
    public void load_legacyJsonWithoutOptionalFields_defaultsSafely() {
        final String json = "{"
                + "\"format\":2,"
                + "\"active\":0,"
                + "\"tabs\":[{\"s\":\"\",\"u\":\"https://mozilla.org\",\"t\":\"Mozilla\"}]"
                + "}";
        tabsPrefs().edit().putString(KEY_TABS, json).commit();

        final TabPersistence.Restored r = TabPersistence.load(ctx);
        assertEquals(1, r.urls.size());
        assertEquals("https://mozilla.org", r.urls.get(0));
        assertEquals("Mozilla", r.titles.get(0));
        assertFalse(r.desktop.get(0));
        assertFalse(r.keepWarm.get(0));
        assertEquals("", r.groupIds.get(0));
        assertTrue(r.groups.isEmpty());
    }

    @Test
    public void load_migratesFromLegacyPrefsAndRemovesOldKey() {
        final String json = "{"
                + "\"format\":3,"
                + "\"active\":0,"
                + "\"tabs\":[{\"s\":\"\",\"u\":\"https://duckduckgo.com\",\"t\":\"DDG\",\"kw\":true}]"
                + "}";
        legacyPrefs().edit().putString(KEY_TABS, json).commit();
        assertNull(tabsPrefs().getString(KEY_TABS, null));

        final TabPersistence.Restored r = TabPersistence.load(ctx);
        assertEquals(1, r.urls.size());
        assertEquals("https://duckduckgo.com", r.urls.get(0));
        assertTrue(r.keepWarm.get(0));

        assertEquals(json, tabsPrefs().getString(KEY_TABS, null));
        assertNull(legacyPrefs().getString(KEY_TABS, null));
    }

    @Test
    public void load_corruptedJson_returnsEmptyRestoredSafely() {
        tabsPrefs().edit().putString(KEY_TABS, "{not valid json").commit();

        final TabPersistence.Restored r = TabPersistence.load(ctx);
        assertNotNull(r);
        assertTrue(r.urls.isEmpty());
        assertTrue(r.states.isEmpty());
        assertEquals(0, r.activeIndex);
    }

    @Test
    public void load_groupWithBlankId_isSkipped() {
        final String json = "{"
                + "\"format\":3,"
                + "\"active\":0,"
                + "\"groups\":["
                + "{\"id\":\"  \",\"t\":\"Broken\",\"c\":1},"
                + "{\"id\":\"ok\",\"t\":\"Valid\",\"c\":2,\"x\":false}"
                + "],"
                + "\"tabs\":[]"
                + "}";
        tabsPrefs().edit().putString(KEY_TABS, json).commit();

        final TabPersistence.Restored r = TabPersistence.load(ctx);
        assertEquals(1, r.groups.size());
        assertEquals("ok", r.groups.get(0).id);
        assertEquals("Valid", r.groups.get(0).title);
        assertEquals(2, r.groups.get(0).colorIndex);
        assertFalse(r.groups.get(0).collapsed);
    }

    @Test
    public void load_invalidSessionState_keepsTabWithNullState() {
        final String json = "{"
                + "\"format\":3,"
                + "\"active\":0,"
                + "\"tabs\":[{\"s\":\"not-a-valid-gecko-state\",\"u\":\"https://example.org\",\"t\":\"Org\",\"kw\":true}]"
                + "}";
        tabsPrefs().edit().putString(KEY_TABS, json).commit();

        final TabPersistence.Restored r = TabPersistence.load(ctx);
        assertEquals(1, r.urls.size());
        assertNull(r.states.get(0));
        assertEquals("https://example.org", r.urls.get(0));
        assertEquals("Org", r.titles.get(0));
        assertTrue(r.keepWarm.get(0));
    }

    @Test
    public void savedGroup_nullFields_normalizedToEmptyStrings() {
        final TabPersistence.SavedGroup g = new TabPersistence.SavedGroup(null, null, 0, true);
        assertEquals("", g.id);
        assertEquals("", g.title);
        assertTrue(g.collapsed);
    }

    @Test
    public void tabGroup_suggestTitleForPairAndTabs() {
        final Tab a = new Tab(null);
        a.url = "https://www.example.com/1";
        final Tab b = new Tab(null);
        b.url = "https://example.com/2";
        final Tab c = new Tab(null);
        c.url = "https://other.org/3";
        assertEquals("example.com", TabGroup.suggestTitleForPair(a, b));
        assertEquals("example.com", TabGroup.suggestTitleForTabs(Arrays.asList(a, b)));
        assertEquals("", TabGroup.suggestTitleForTabs(Arrays.asList(a, c)));
    }

    @Test
    public void loadOrphanedSecondaryWindows_ordersByTimestampAndExcludesActiveKeys() {
        final String secondaryJson = "{"
                + "\"win_newer\":{\"format\":3,\"ts\":200,\"active\":0,\"tabs\":["
                + "{\"s\":\"\",\"u\":\"https://newer.example\",\"t\":\"Newer\"}"
                + "]},"
                + "\"win_active\":{\"format\":3,\"ts\":150,\"active\":0,\"tabs\":["
                + "{\"s\":\"\",\"u\":\"https://active.example\",\"t\":\"Active\"}"
                + "]},"
                + "\"win_older\":{\"format\":3,\"ts\":100,\"active\":0,"
                + "\"groups\":[{\"id\":\"g2\",\"t\":\"Docs\",\"c\":1,\"x\":false}],"
                + "\"tabs\":[{\"s\":\"\",\"u\":\"https://older.example\",\"t\":\"Older\",\"g\":\"g2\",\"d\":true}]"
                + "}"
                + "}";
        tabsPrefs().edit().putString("secondary_windows_json", secondaryJson).commit();

        final java.util.Set<String> active = new java.util.HashSet<>(Arrays.asList("win_active"));
        final TabPersistence.OrphanedWindows orphaned =
                TabPersistence.loadOrphanedSecondaryWindows(ctx, active);

        assertEquals(Arrays.asList("win_older", "win_newer"), orphaned.keys);
        assertEquals(2, orphaned.windows.size());
        assertEquals("https://older.example", orphaned.windows.get(0).urls.get(0));
        assertEquals(1, orphaned.windows.get(0).groups.size());
        assertEquals("g2", orphaned.windows.get(0).groups.get(0).id);
        assertTrue(orphaned.windows.get(0).desktop.get(0));
        assertEquals("https://newer.example", orphaned.windows.get(1).urls.get(0));
    }

    @Test
    public void loadOrphanedSecondaryWindows_emptyOrCorrupt_returnsEmpty() {
        final TabPersistence.OrphanedWindows empty =
                TabPersistence.loadOrphanedSecondaryWindows(ctx, java.util.Collections.emptySet());
        assertTrue(empty.isEmpty());

        tabsPrefs().edit().putString("secondary_windows_json", "{broken").commit();
        final TabPersistence.OrphanedWindows corrupt =
                TabPersistence.loadOrphanedSecondaryWindows(ctx, java.util.Collections.emptySet());
        assertTrue(corrupt.isEmpty());
    }

    @Test
    public void load_clampsOutOfRangeActiveIndex() {
        final String tooHigh = "{\"format\":3,\"active\":9,\"tabs\":[{\"s\":\"\",\"u\":\"https://a.example\",\"t\":\"A\"}]}";
        tabsPrefs().edit().putString(KEY_TABS, tooHigh).commit();
        assertEquals(0, TabPersistence.load(ctx).activeIndex);

        final String negative = "{\"format\":3,\"active\":-4,\"tabs\":[{\"s\":\"\",\"u\":\"https://a.example\",\"t\":\"A\"}]}";
        tabsPrefs().edit().putString(KEY_TABS, negative).commit();
        assertEquals(0, TabPersistence.load(ctx).activeIndex);

        final String empty = "{\"format\":3,\"active\":3,\"tabs\":[]}";
        tabsPrefs().edit().putString(KEY_TABS, empty).commit();
        assertEquals(0, TabPersistence.load(ctx).activeIndex);
    }

    @Test
    public void saveAndClearSecondaryWindows_quarantinesCorruptSecondaryJsonAndMarksMerged() throws Exception {
        final String corrupt = "{corrupt-secondary";
        tabsPrefs().edit().putString("secondary_windows_json", corrupt).commit();

        final TabManager tm = new TabManager();
        TabPersistence.saveAndClearSecondaryWindows(ctx, tm, Arrays.asList("win_old"));
        // Wait for single-threaded IO executor to finish
        final java.lang.reflect.Field ioField = TabPersistence.class.getDeclaredField("IO");
        ioField.setAccessible(true);
        final java.util.concurrent.ExecutorService io =
                (java.util.concurrent.ExecutorService) ioField.get(null);
        io.submit(() -> {}).get(2, java.util.concurrent.TimeUnit.SECONDS);

        assertEquals(corrupt, tabsPrefs().getString("secondary_windows_json_corrupt", null));
        assertNull(tabsPrefs().getString("secondary_windows_json", null));
        assertTrue(TabPersistence.wasSecondaryWindowMerged(ctx, "win_old"));
    }
}
