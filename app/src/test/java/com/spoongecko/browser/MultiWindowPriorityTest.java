package com.spoongecko.browser;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class MultiWindowPriorityTest {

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
}
