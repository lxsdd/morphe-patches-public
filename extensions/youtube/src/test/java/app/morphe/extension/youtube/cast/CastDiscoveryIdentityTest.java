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
