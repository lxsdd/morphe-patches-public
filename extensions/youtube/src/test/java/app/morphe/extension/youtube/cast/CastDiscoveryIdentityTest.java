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
import java.util.List;
import java.util.ArrayList;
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

    private static CastDiscoveryIdentity.Source source(String network) {
        return new CastDiscoveryIdentity.Source("synthetic-service", "_googlecast._tcp", network);
    }

    private static String reconcile(Map<String, CastDiscoveryIdentity.Observation> routes,
                                    String id, String ep, CastDiscoveryIdentity.Source source) {
        var choice = CastDiscoveryIdentity.chooseRoute(id, ep, source, new ArrayList<>(routes.values()));
        if (choice == null) return null;
        if (!choice.refreshOnly()) routes.put(choice.key(),
                new CastDiscoveryIdentity.Observation(choice.key(), ep, id, source));
        return choice.key();
    }

    @Test public void partialKnownPartialKeepsExactlyOneExistingScreenKey() throws Exception {
        var routes = new HashMap<String, CastDiscoveryIdentity.Observation>();
        String ep = endpoint(1,8009);
        var source = source("network-a");
        String initial = reconcile(routes, "", ep, source);
        assertEquals("endpoint-" + ep, initial);
        assertEquals(initial, reconcile(routes, ID, ep, source));
        assertEquals(initial, reconcile(routes, ID, ep, source));
        assertEquals(initial, reconcile(routes, "", ep, source));
        assertEquals(1, routes.size());
        assertEquals(ID, routes.get(initial).advertisedId());
    }

    @Test public void promotedRouteCannotBeDowngradedByIncompleteOrConflictingProvenance() throws Exception {
        var routes = new HashMap<String, CastDiscoveryIdentity.Observation>();
        String ep = endpoint(1,8009);
        var source = source("network-a");
        String initial = reconcile(routes, "", ep, source);
        assertEquals(initial, reconcile(routes, ID, ep, source));
        assertNull(reconcile(routes, "", ep, source("network-b")));
        assertNull(reconcile(routes, "", ep, null));
        assertEquals(ID, routes.get(initial).advertisedId());
        String distinct = reconcile(routes, OTHER, ep, source);
        assertNotEquals(initial, distinct);
        assertEquals(distinct, reconcile(routes, OTHER, ep, source));
        assertEquals(initial, reconcile(routes, ID, ep, source));
        assertNull(reconcile(routes, "", ep, source));
        assertEquals(2, routes.size());
        assertEquals(ID, routes.get(initial).advertisedId());
    }

    @Test public void promotionRequiresUniqueEndpointAndCompleteExactSource() throws Exception {
        String ep = endpoint(1,8009);
        var source = source("network-a");
        for (var candidate : List.of(source("network-b"),
                new CastDiscoveryIdentity.Source("different", "_googlecast._tcp", "network-a"),
                new CastDiscoveryIdentity.Source("synthetic-service", "_googlecast._tcp", null))) {
            var routes = new HashMap<String, CastDiscoveryIdentity.Observation>();
            String partial = reconcile(routes, "", ep, candidate);
            assertNotEquals(partial, reconcile(routes, ID, ep, source));
            assertEquals(2, routes.size());
        }
        var routes = new HashMap<String, CastDiscoveryIdentity.Observation>();
        String partial = reconcile(routes, "", ep, source);
        reconcile(routes, OTHER, ep, source("network-b"));
        assertNotEquals(partial, reconcile(routes, ID, ep, source));
        assertEquals(3, routes.size());
    }

    @Test public void promotedIdentityAtNewPortOrAddressRemainsSeparate() throws Exception {
        var routes = new HashMap<String, CastDiscoveryIdentity.Observation>();
        String ep = endpoint(1,8009);
        var source = source("network-a");
        String first = reconcile(routes, "", ep, source);
        assertEquals(first, reconcile(routes, ID, ep, source));
        String second = reconcile(routes, ID, endpoint(1,8010), source);
        String third = reconcile(routes, ID, endpoint(2,8009), source);
        assertNotEquals(first, second);
        assertNotEquals(first, third);
        assertNotEquals(second, third);
        assertEquals(first, reconcile(routes, ID, ep, source));
        assertEquals(second, reconcile(routes, ID, endpoint(1,8010), source));
        assertEquals(3, routes.size());
    }
}
