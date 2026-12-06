/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import org.junit.Test;
import static org.junit.Assert.*;

public class CastDashboardLinkTest {
    @Test public void acceptsOnlyConfiguredRelativeDashboardPath() {
        assertEquals("homeassistant://navigate/dashboard-example/rooms",
                CastDashboardLink.uri("/dashboard-example/rooms"));
        assertEquals("homeassistant://navigate/lovelace/Room_1",
                CastDashboardLink.uri("/lovelace/Room_1"));
        assertEquals("homeassistant://navigate/dashboard-example/rooms/details",
                CastDashboardLink.uri("/dashboard-example/rooms/details"));
    }

    @Test public void emptyOrMalformedConfigurationDisablesShortcut() {
        for (String invalid : new String[]{null, "", " ", "/", "rooms", "/rooms",
                "/a/b/", "/a//b", " /a/b", "/a/b ", "/a/../b", "/a/./b", "/a/b/c/d",
                "/a/" + "x".repeat(200)}) {
            assertNull(CastDashboardLink.uri(invalid));
        }
    }

    @Test public void neverAcceptsExternalHostsOrCommandLinks() {
        for (String invalid : new String[]{
                "https://example.invalid/a/b", "http://example.invalid/a/b",
                "//example.invalid/a/b", "homeassistant://call_service/test/run",
                "homeassistant://navigate/a/b", "/a/b?server=default", "/a/b#fragment",
                "/a/%2fb", "/a/%2e%2e", "/a/b%3f", "/a/b\\c", "/a/b\n", "/a/b@host",
                "/a/b:123", "/a/b?token=synthetic"}) {
            assertNull(CastDashboardLink.uri(invalid));
        }
    }
}
