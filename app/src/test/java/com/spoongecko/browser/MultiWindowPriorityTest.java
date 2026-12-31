package com.spoongecko.browser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class MultiWindowPriorityTest {

    private static final long MB = 1024L * 1024L;
    private static final long GB = 1024L * MB;

    @Test
    public void singleWindowKeepsModeBudgets() {
        assertEquals(2, MainActivity.computeMaxHighPriorityTabs(
                BrowserSettings.RamPersistenceMode.BALANCED,
                false, false, false, true, 1));
        assertEquals(1, MainActivity.computeMaxHighPriorityTabs(
                BrowserSettings.RamPersistenceMode.BALANCED,
                false, true, false, true, 1));
        assertEquals(3, MainActivity.computeMaxHighPriorityTabs(
                BrowserSettings.RamPersistenceMode.AGGRESSIVE,
                false, false, false, true, 1));
        assertEquals(2, MainActivity.computeMaxHighPriorityTabs(
                BrowserSettings.RamPersistenceMode.AGGRESSIVE,
                false, false, true, true, 1));
        assertEquals(1, MainActivity.computeMaxHighPriorityTabs(
                BrowserSettings.RamPersistenceMode.BATTERY_SAVER,
                false, false, false, true, 1));
    }

    @Test
    public void multipleVisibleWindowsCapEachWindowToOneHighPriorityTab() {
        assertEquals(1, MainActivity.computeMaxHighPriorityTabs(
                BrowserSettings.RamPersistenceMode.BALANCED,
                false, false, false, true, 2));
        assertEquals(1, MainActivity.computeMaxHighPriorityTabs(
                BrowserSettings.RamPersistenceMode.AGGRESSIVE,
                false, false, false, true, 2));
        assertEquals(1, MainActivity.computeMaxHighPriorityTabs(
                BrowserSettings.RamPersistenceMode.AGGRESSIVE,
                false, false, false, false, 3));
        assertEquals(1, MainActivity.computeMaxHighPriorityTabs(
                BrowserSettings.RamPersistenceMode.BALANCED,
                true, false, false, true, 2));
    }

    @Test
    public void systemMemoryTightAvoidsFalseAlarmOnNormalBackgroundHeadroom() {
        // 8 GB device with 750 MB free and 300 MB OS threshold should not look tight yet.
        assertFalse(MainActivity.isSystemMemoryTightBytes(8L * GB, 750L * MB, 300L * MB, false));
        // Still calm right above the 512 MB cap on an 8 GB device.
        assertFalse(MainActivity.isSystemMemoryTightBytes(8L * GB, 550L * MB, 300L * MB, false));
        // Tight at or below the 512 MB cap.
        assertTrue(MainActivity.isSystemMemoryTightBytes(8L * GB, 512L * MB, 300L * MB, false));
        // Tight when below the OS threshold or lowMemory flag is raised.
        assertTrue(MainActivity.isSystemMemoryTightBytes(8L * GB, 600L * MB, 650L * MB, false));
        assertTrue(MainActivity.isSystemMemoryTightBytes(8L * GB, 3L * GB, 300L * MB, true));
        // 4 GB device uses 1/16 = 256 MB floor rather than 512 MB.
        assertFalse(MainActivity.isSystemMemoryTightBytes(4L * GB, 320L * MB, 200L * MB, false));
        assertTrue(MainActivity.isSystemMemoryTightBytes(4L * GB, 256L * MB, 200L * MB, false));
    }

    @Test
    public void systemMemoryTightCapsInflatedOemThreshold() {
        // 12 GB device: tightFloor = 512 MB, capped threshold = 1024 MB.
        // Even if OEM reports threshold = 2 GB, 1.5 GB free is not genuinely tight.
        assertFalse(MainActivity.isSystemMemoryTightBytes(12L * GB, 1536L * MB, 2048L * MB, false));
        // Below the capped 1024 MB threshold it does trigger tight.
        assertTrue(MainActivity.isSystemMemoryTightBytes(12L * GB, 900L * MB, 2048L * MB, false));
    }
}
