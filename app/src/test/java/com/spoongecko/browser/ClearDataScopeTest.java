package com.spoongecko.browser;

import android.content.Context;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class ClearDataScopeTest {

    private Context ctx;
    private File cacheProfile;
    private File filesProfile;

    @Before
    public void setUp() {
        ctx = RuntimeEnvironment.getApplication();
        cacheProfile = new File(ctx.getCacheDir(), "mozilla/test.default");
        filesProfile = new File(ctx.getFilesDir(), "mozilla/test.default");
        deleteRecursive(new File(ctx.getCacheDir(), "mozilla"));
        deleteRecursive(new File(ctx.getFilesDir(), "mozilla"));
    }

    @After
    public void tearDown() {
        deleteRecursive(new File(ctx.getCacheDir(), "mozilla"));
        deleteRecursive(new File(ctx.getFilesDir(), "mozilla"));
    }

    @Test
    public void formatBytes_formatsUnitsCleanly() {
        assertEquals("0 B", ClearDataScope.formatBytes(0L));
        assertEquals("512 B", ClearDataScope.formatBytes(512L));
        assertEquals("1.0 KB", ClearDataScope.formatBytes(1024L));
        assertEquals("2.5 MB", ClearDataScope.formatBytes((long) (2.5 * 1024 * 1024)));
        assertEquals("125 MB", ClearDataScope.formatBytes(125L * 1024 * 1024));
        assertEquals("1.5 GB", ClearDataScope.formatBytes((long) (1.5 * 1024 * 1024 * 1024)));
    }

    @Test
    public void removalEstimate_variesByDurationAndSelectedItems() {
        final ClearDataScope.RemovalEstimate est = new ClearDataScope.RemovalEstimate();
        est.range = ClearDataScope.TimeRange.HOUR_1;
        est.delHistory = true;
        est.historyPages = 3;
        est.historyVisits = 7;
        est.delCache = false;
        est.delSiteData = false;
        est.delDownloads = true;
        est.downloadCount = 2;
        est.delBookmarks = false;
        est.siteRuleCount = 4;
        est.cacheBytes = 50L * 1024 * 1024;
        est.siteDataBytes = 10L * 1024 * 1024;

        assertEquals("5 items", ClearDataScope.formatTotalBadge(est));
        assertEquals("3 history pages (7 visits) · 2 download records",
                ClearDataScope.formatSummaryBody(est));
        assertEquals("Clear (1 hour)", ClearDataScope.formatClearButtonLabel(est));

        // Checking cache adds disk bytes to badge, summary, and clear button label.
        est.delCache = true;
        assertEquals("50.0 MB", ClearDataScope.formatTotalBadge(est));
        assertTrue(ClearDataScope.formatSummaryBody(est).contains("50.0 MB cache"));
        assertEquals("Clear (1 hour · 50.0 MB)", ClearDataScope.formatClearButtonLabel(est));

        // Site rules only appear in summary/subtitle on ALL_TIME.
        est.delSiteData = true;
        assertFalse(ClearDataScope.formatSummaryBody(est).contains("site rules"));
        est.range = ClearDataScope.TimeRange.ALL_TIME;
        assertEquals("60.0 MB", ClearDataScope.formatTotalBadge(est));
        assertTrue(ClearDataScope.formatSummaryBody(est).contains("4 site rules"));
        assertEquals("Clear all time (60.0 MB)", ClearDataScope.formatClearButtonLabel(est));

        // Custom-picked history only shows picked count on button.
        est.delCache = false;
        est.delSiteData = false;
        est.delDownloads = false;
        est.delBookmarks = false;
        est.customHistory = true;
        est.historyPages = 1;
        est.historyVisits = 1;
        assertEquals("1 selected item", ClearDataScope.formatHistorySubtitle(1, 1, true, false));
        assertEquals("Clear (1 history item)", ClearDataScope.formatClearButtonLabel(est));

        // Nothing selected produces helpful prompt.
        est.delHistory = false;
        assertEquals("", ClearDataScope.formatTotalBadge(est));
        assertEquals("Select at least one data type above.", ClearDataScope.formatSummaryBody(est));
    }

    @Test
    public void measureGeckoDiskUsage_separatesCacheAndSiteData() throws IOException {
        writeSizedFile(new File(cacheProfile, "cache2/entries/a"), 1500);
        writeSizedFile(new File(filesProfile, "startupCache/b"), 500);
        writeSizedFile(new File(filesProfile, "storage/default/https+++example.com/data.bin"), 2048);
        writeSizedFile(new File(filesProfile, "cookies.sqlite"), 4096);
        writeSizedFile(new File(filesProfile, "cookies.sqlite-wal"), 1024);
        // Unrelated profile file must not be counted.
        writeSizedFile(new File(filesProfile, "places.sqlite"), 9999);

        final ClearDataScope.DiskUsage usage = ClearDataScope.measureGeckoDiskUsage(ctx);
        assertEquals(2000L, usage.cacheBytes);
        assertEquals(7168L, usage.siteDataBytes);
        assertFalse(usage.approximate);
    }

    private static void writeSizedFile(File file, int bytes) throws IOException {
        final File parent = file.getParentFile();
        if (parent != null && !parent.exists()) {
            assertTrue(parent.mkdirs());
        }
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(new byte[bytes]);
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            final File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursive(c);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
