/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import org.junit.Test;
import java.net.InetAddress;
import java.net.Inet6Address;
import java.util.HashMap;
import java.util.Map;
import static org.junit.Assert.*;

public class CastDiscoveryIdentityTest {
    private static final String ID = "0123456789abcdef0123456789abcdef";
    private static final String OTHER = "fedcba9876543210fedcba9876543210";

    private static String endpoint(int last, int port) throws Exception {
        return CastDiscoveryIdentity.endpointKey(InetAddress.getByAddress(new byte[]{127,0,0,(byte) last}), port);
    }

    private static String observe(Map<String, String> routes, String id, String endpoint) {
        String key = CastDiscoveryIdentity.routeKey(id, endpoint, routes::get);
        String previous = routes.put(key, endpoint);
        assertTrue(previous == null || previous.equals(endpoint));
        return key;
    }

    @Test public void normalizesOnlyCompleteNonzeroIds() {
        assertEquals(ID, CastDiscoveryIdentity.normalize("01234567-89AB-CDEF-0123-456789ABCDEF"));
        assertEquals(ID, CastDiscoveryIdentity.normalize(ID));
        for (String invalid : new String[]{null, "", "TV", "  " + ID, ID + "0", "00000000000000000000000000000000",
                "0123-456789abcdef0123456789abcdef"}) assertEquals("", CastDiscoveryIdentity.normalize(invalid));
    }

    @Test public void repeatDiscoveryDeduplicatesOnlyExactRoute() throws Exception {
        Map<String,String> routes = new HashMap<>();
        String endpoint = endpoint(1,8009);
        String first = observe(routes, ID, endpoint);
        assertEquals(first, observe(routes, ID.toUpperCase(java.util.Locale.ROOT), endpoint));
        assertEquals(1, routes.size());
        assertNotEquals(first, observe(routes, OTHER, endpoint));
        assertEquals(2, routes.size());
    }

    @Test public void sameHostDistinctPortsAndConflictingIdsNeverReplaceRoute() throws Exception {
        Map<String,String> routes = new HashMap<>();
        String original = endpoint(1,8009), moved = endpoint(1,8010), other = endpoint(2,8009);
        String first = observe(routes, ID, original);
        String second = observe(routes, ID, moved);
        String third = observe(routes, ID, other);
        assertNotEquals(first, second);
        assertNotEquals(first, third);
        assertNotEquals(second, third);
        assertEquals(original, routes.get(first));
        assertEquals(second, observe(routes, ID, moved));
        routes.remove(first);
        assertEquals(second, observe(routes, ID, moved));
        assertEquals(moved, routes.get(second));
    }

    @Test public void partialAdvertisementRefreshesOnlyOneExactKnownService() throws Exception {
        String ep = endpoint(1,8009);
        var source = new CastDiscoveryIdentity.Source("synthetic-service", "_googlecast._tcp", "network-a");
        var known = new CastDiscoveryIdentity.Observation("existing-route", ep, ID, source);
        assertEquals("existing-route", CastDiscoveryIdentity.knownRouteForPartial(ep, source, java.util.List.of(known)));
        assertNull(CastDiscoveryIdentity.knownRouteForPartial(endpoint(1,8010), source, java.util.List.of(known)));
        assertNull(CastDiscoveryIdentity.knownRouteForPartial(endpoint(2,8009), source, java.util.List.of(known)));
        assertNull(CastDiscoveryIdentity.knownRouteForPartial(ep, null, java.util.List.of(known)));
        for (var other : java.util.List.of(
                new CastDiscoveryIdentity.Source("synthetic-service", "_googlecast._tcp", null),
                new CastDiscoveryIdentity.Source("synthetic-service", "_googlecast._tcp", "network-b"),
                new CastDiscoveryIdentity.Source("other-service", "_googlecast._tcp", "network-a"),
                new CastDiscoveryIdentity.Source("synthetic-service", "_other._tcp", "network-a"))) {
            assertNull(CastDiscoveryIdentity.knownRouteForPartial(ep, other, java.util.List.of(known)));
        }
    }

    @Test public void partialAdvertisementNeverCollapsesAmbiguity() throws Exception {
        String ep = endpoint(1,8009);
        var source = new CastDiscoveryIdentity.Source("synthetic-service", "_googlecast._tcp", "network-a");
        var known = new CastDiscoveryIdentity.Observation("known-route", ep, ID, source);
        var competing = new CastDiscoveryIdentity.Observation("competing", ep, OTHER, source);
        var unknown = new CastDiscoveryIdentity.Observation("unknown", ep, "", source);
        assertNull(CastDiscoveryIdentity.knownRouteForPartial(ep, source, java.util.List.of(unknown)));
        assertNull(CastDiscoveryIdentity.knownRouteForPartial(ep, source, java.util.List.of(known, competing)));
        assertNull(CastDiscoveryIdentity.knownRouteForPartial(ep, source, java.util.List.of(competing, known)));
        assertNull(CastDiscoveryIdentity.knownRouteForPartial(ep, source, java.util.List.of(known, unknown)));
        var elsewhere = new CastDiscoveryIdentity.Observation("elsewhere", endpoint(1,8010), OTHER, source);
        assertEquals("known-route", CastDiscoveryIdentity.knownRouteForPartial(ep, source,
                java.util.List.of(elsewhere, known)));
    }

    @Test public void unknownIdentityRetainsEndpointAndScope() throws Exception {
        Map<String,String> routes = new HashMap<>();
        String first = observe(routes, "", endpoint(1,8009));
        assertEquals(first, observe(routes, null, endpoint(1,8009)));
        assertNotEquals(first, observe(routes, "malformed", endpoint(1,8010)));
        byte[] address = new byte[16]; address[0] = (byte)0xfe; address[1] = (byte)0x80; address[15] = 1;
        assertNotEquals(CastDiscoveryIdentity.endpointKey(Inet6Address.getByAddress(null,address,1),8009),
                CastDiscoveryIdentity.endpointKey(Inet6Address.getByAddress(null,address,2),8009));
    }
}
