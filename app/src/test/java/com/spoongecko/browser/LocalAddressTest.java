package com.spoongecko.browser;

import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class LocalAddressTest {

    @Test
    public void toNavigableUrl_handlesSearchAndSchemes() {
        assertNull(LocalAddress.toNavigableUrl(null));
        assertNull(LocalAddress.toNavigableUrl("   "));
        assertNull(LocalAddress.toNavigableUrl("open source browser"));
        assertNull(LocalAddress.toNavigableUrl("localhostish"));
        assertEquals("https://example.com", LocalAddress.toNavigableUrl("example.com"));
        assertEquals("ftp://files.example.com/a", LocalAddress.toNavigableUrl("ftp://files.example.com/a"));
    }

    @Test
    public void toNavigableUrl_usesHttpForLocalIpsAndHttpsForTlsPorts() {
        assertEquals("http://192.168.1.1", LocalAddress.toNavigableUrl("192.168.1.1"));
        assertEquals("http://192.168.1.1:8080/admin", LocalAddress.toNavigableUrl("192.168.1.1:8080/admin"));
        assertEquals("https://192.168.1.1:443/login", LocalAddress.toNavigableUrl("192.168.1.1:443/login"));
        assertEquals("https://10.0.0.1:8443/", LocalAddress.toNavigableUrl("10.0.0.1:8443/"));
        assertEquals("http://localhost:3000/app", LocalAddress.toNavigableUrl("localhost:3000/app"));
        assertEquals("http://[::1]:8000/", LocalAddress.toNavigableUrl("[::1]:8000/"));
        assertEquals("http://[fe80::1]/status", LocalAddress.toNavigableUrl("fe80::1/status"));
    }

    @Test
    public void alternateScheme_flipsHttpAndHttpsOnly() {
        assertEquals("http://example.com/a?b=1", LocalAddress.alternateScheme("https://example.com/a?b=1"));
        assertEquals("https://example.com/a", LocalAddress.alternateScheme("HTTP://example.com/a"));
        assertNull(LocalAddress.alternateScheme("about:blank"));
        assertNull(LocalAddress.alternateScheme(null));
    }

    @Test
    public void hostOf_normalizesBracketsPortsCredentialsAndTrailingDot() {
        assertEquals("example.com", LocalAddress.hostOf("https://user:pass@Example.COM.:8443/path"));
        assertEquals("::1", LocalAddress.hostOf("http://[::1]:8080/test"));
        assertEquals("192.168.0.1", LocalAddress.hostOf("http://192.168.0.1/"));
        assertNull(LocalAddress.hostOf("example.com/no-scheme"));
        assertNull(LocalAddress.hostOf("http://[unclosed/path"));
        assertNull(LocalAddress.hostOf("http://bad host.com/"));
    }

    @Test
    public void needsLocalNetworkPermission_matchesLanAndMdnsButNotLoopbackOrPublic() {
        assertTrue(LocalAddress.needsLocalNetworkPermission("10.0.0.1"));
        assertTrue(LocalAddress.needsLocalNetworkPermission("172.16.0.1"));
        assertTrue(LocalAddress.needsLocalNetworkPermission("172.31.255.255"));
        assertTrue(LocalAddress.needsLocalNetworkPermission("192.168.1.254"));
        assertTrue(LocalAddress.needsLocalNetworkPermission("169.254.10.20"));
        assertTrue(LocalAddress.needsLocalNetworkPermission("100.64.0.1"));
        assertTrue(LocalAddress.needsLocalNetworkPermission("224.0.0.1"));
        assertTrue(LocalAddress.needsLocalNetworkPermission("255.255.255.255"));
        assertTrue(LocalAddress.needsLocalNetworkPermission("0.0.0.0"));
        assertTrue(LocalAddress.needsLocalNetworkPermission("0.1.2.3"));
        assertTrue(LocalAddress.needsLocalNetworkPermission("::"));
        assertTrue(LocalAddress.needsLocalNetworkPermission("::ffff:0.0.0.0"));
        assertTrue(LocalAddress.needsLocalNetworkPermission("fe80::1"));
        assertTrue(LocalAddress.needsLocalNetworkPermission("fd00::1234"));
        assertTrue(LocalAddress.needsLocalNetworkPermission("ff02::1"));
        assertTrue(LocalAddress.needsLocalNetworkPermission("::ffff:192.168.1.5"));
        assertTrue(LocalAddress.needsLocalNetworkPermission("printer.local"));

        assertFalse(LocalAddress.needsLocalNetworkPermission("127.0.0.1"));
        assertFalse(LocalAddress.needsLocalNetworkPermission("::1"));
        assertFalse(LocalAddress.needsLocalNetworkPermission("172.15.255.255"));
        assertFalse(LocalAddress.needsLocalNetworkPermission("172.32.0.1"));
        assertFalse(LocalAddress.needsLocalNetworkPermission("100.63.255.255"));
        assertFalse(LocalAddress.needsLocalNetworkPermission("8.8.8.8"));
        assertFalse(LocalAddress.needsLocalNetworkPermission("example.com"));
        assertFalse(LocalAddress.needsLocalNetworkPermission(null));
    }

    @Test
    public void isOverrideEligible_allowsIpsAndLocalNamesOnly() {
        assertTrue(LocalAddress.isOverrideEligible("192.168.1.1"));
        assertTrue(LocalAddress.isOverrideEligible("10.0.0.1"));
        assertTrue(LocalAddress.isOverrideEligible("127.0.0.1"));
        assertTrue(LocalAddress.isOverrideEligible("::1"));
        assertTrue(LocalAddress.isOverrideEligible("router"));
        assertTrue(LocalAddress.isOverrideEligible("nas.lan"));
        assertTrue(LocalAddress.isOverrideEligible("dev.home.arpa"));
        assertTrue(LocalAddress.isOverrideEligible("app.internal"));
        assertFalse(LocalAddress.isOverrideEligible("8.8.8.8"));
        assertFalse(LocalAddress.isOverrideEligible("93.184.216.34"));
        assertFalse(LocalAddress.isOverrideEligible("2606:4700:4700::1111"));
        assertFalse(LocalAddress.isOverrideEligible("google.com"));
        assertFalse(LocalAddress.isOverrideEligible("sub.example.org"));
        assertFalse(LocalAddress.isOverrideEligible(""));
        assertFalse(LocalAddress.isOverrideEligible(null));
    }

    @Test
    public void parseIPv4_rejectsLeadingZerosAndInvalidOctets() {
        assertArrayEquals(new byte[]{10, 0, 0, 1}, LocalAddress.parseIPv4("10.0.0.1"));
        assertNull(LocalAddress.parseIPv4("010.0.0.1"));
        assertNull(LocalAddress.parseIPv4("256.0.0.1"));
        assertNull(LocalAddress.parseIPv4("1.2.3"));
        assertNull(LocalAddress.parseIPv4("1.2.3.4.5"));
        assertNull(LocalAddress.parseIPv4("1.2.3.a"));
    }

    @Test
    public void parseIPv6_handlesCompressionZoneIdAndV4Tail() {
        final byte[] loopback = LocalAddress.parseIPv6("::1");
        assertNotNull(loopback);
        assertEquals(16, loopback.length);
        assertEquals(1, loopback[15]);

        final byte[] zoned = LocalAddress.parseIPv6("fe80::1%wlan0");
        assertNotNull(zoned);
        assertEquals((byte) 0xfe, zoned[0]);
        assertEquals((byte) 0x80, zoned[1]);
        assertEquals(1, zoned[15]);

        final byte[] mapped = LocalAddress.parseIPv6("::ffff:192.168.1.1");
        assertNotNull(mapped);
        assertEquals((byte) 192, mapped[12]);
        assertEquals((byte) 1, mapped[15]);

        assertNull(LocalAddress.parseIPv6("fe80::1::2"));
        assertNull(LocalAddress.parseIPv6("fe80:::1"));
        assertNull(LocalAddress.parseIPv6("1:2:3:4:5:6:7"));
        assertNull(LocalAddress.parseIPv6("1:2:3:4:5:6:7:8::"));
        assertNull(LocalAddress.parseIPv6("gggg::1"));
    }
}
