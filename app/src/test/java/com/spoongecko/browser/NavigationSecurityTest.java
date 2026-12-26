package com.spoongecko.browser;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class NavigationSecurityTest {

    @Test
    public void isAllowedNewSessionUri_allowsStandardAndEmptyButBlocksDangerousSchemes() {
        assertTrue(BrowserDelegates.isAllowedNewSessionUri(null));
        assertTrue(BrowserDelegates.isAllowedNewSessionUri(""));
        assertTrue(BrowserDelegates.isAllowedNewSessionUri("https://example.com/page"));
        assertTrue(BrowserDelegates.isAllowedNewSessionUri("http://192.168.1.1/"));
        assertTrue(BrowserDelegates.isAllowedNewSessionUri("about:blank"));
        assertTrue(BrowserDelegates.isAllowedNewSessionUri("moz-extension://abc/options.html"));
        assertTrue(BrowserDelegates.isAllowedNewSessionUri("data:text/html,hi"));
        assertTrue(BrowserDelegates.isAllowedNewSessionUri("blob:https://example.com/123"));

        assertFalse(BrowserDelegates.isAllowedNewSessionUri("file:///data/data/com.spoongecko.browser/"));
        assertFalse(BrowserDelegates.isAllowedNewSessionUri("javascript:alert(1)"));
        assertFalse(BrowserDelegates.isAllowedNewSessionUri("intent://scan/#Intent;end"));
        assertFalse(BrowserDelegates.isAllowedNewSessionUri("content://settings/system"));
        assertFalse(BrowserDelegates.isAllowedNewSessionUri("android-app://com.example"));
        assertFalse(BrowserDelegates.isAllowedNewSessionUri("vbscript:msgbox(1)"));
    }
}
