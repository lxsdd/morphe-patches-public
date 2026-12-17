/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import org.junit.Test;
import java.net.Inet6Address;
import java.net.InetAddress;
import static org.junit.Assert.*;

public class CastStartRequestTest {
    private static final byte[] IPV4 = { (byte) 192, 0, 2, 1 };
    private static final byte[] LINK_LOCAL = {
            (byte) 0xfe, (byte) 0x80, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1
    };
    private static final byte[] GLOBAL = {
            0x20, 1, 0x0d, (byte) 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1
    };

    private static CastStartRequest decode(byte[] address, int scope, int port, double position) {
        return CastStartRequest.decode("synthetic-video", "synthetic-token", "Synthetic", address, scope, port, position);
    }

    @Test public void ipv4AndGlobalIpv6RoundTrip() throws Exception {
        CastStartRequest ipv4 = decode(IPV4, 0, 8009, 12.5);
        assertNotNull(ipv4);
        assertArrayEquals(IPV4, ipv4.host().getAddress());
        assertEquals(0, CastStartRequest.scopeId(ipv4.host()));
        assertEquals("synthetic-video", ipv4.videoId());
        assertEquals("synthetic-token", ipv4.token());
        assertEquals(12.5, ipv4.startSeconds(), 0.0);
        assertTrue(ipv4.matchesEndpoint(InetAddress.getByAddress(IPV4), 8009));
        assertFalse(ipv4.matchesEndpoint(InetAddress.getByAddress(IPV4), 8010));
        CastStartRequest ipv6 = decode(GLOBAL, 0, 8009, 0);
        assertNotNull(ipv6);
        assertArrayEquals(GLOBAL, ipv6.host().getAddress());
        assertTrue(ipv6.matchesEndpoint(Inet6Address.getByAddress(null, GLOBAL, 0), 8009));
    }

    @Test public void scopeSurvivesServiceBoundaryAndDifferentInterfacesAreNotTheSameReceiver() throws Exception {
        Inet6Address original = Inet6Address.getByAddress(null, LINK_LOCAL, 7);
        CastStartRequest decoded = decode(original.getAddress(), CastStartRequest.scopeId(original), 8009, 0);
        assertNotNull(decoded);
        assertEquals(7, CastStartRequest.scopeId(decoded.host()));
        assertTrue(decoded.matchesEndpoint(original, 8009));
        assertFalse(decoded.matchesEndpoint(Inet6Address.getByAddress(null, LINK_LOCAL, 8), 8009));
        assertFalse(decoded.matchesEndpoint(Inet6Address.getByAddress(null, LINK_LOCAL, 0), 8009));
        assertFalse(decoded.matchesEndpoint(original, 8010));
        assertFalse(decoded.matchesEndpoint(null, 8009));
        assertNull(decode(LINK_LOCAL, 0, 8009, 0));
    }

    @Test public void malformedEndpointOrPositionRejectedBeforeSessionReplacement() {
        assertNull(decode(null, 0, 8009, 0));
        assertNull(decode(new byte[5], 0, 8009, 0));
        assertNull(decode(IPV4, 1, 8009, 0));
        assertNull(decode(GLOBAL, -1, 8009, 0));
        assertNull(decode(IPV4, 0, 0, 0));
        assertNull(decode(IPV4, 0, 65536, 0));
        assertNull(decode(IPV4, 0, 8009, Double.NaN));
        assertNull(decode(IPV4, 0, 8009, Double.POSITIVE_INFINITY));
        assertNull(decode(IPV4, 0, 8009, -1));
        assertNull(decode(new byte[4], 0, 8009, 0));
        assertNull(decode(new byte[16], 0, 8009, 0));
        assertNull(decode(new byte[]{(byte) 224, 0, 0, 1}, 0, 8009, 0));
        assertNotNull(decode(IPV4, 0, 65535, 0));
    }

    @Test public void requestIdentityRequiredAndMissingDisplayNameIsSafe() {
        assertNull(CastStartRequest.decode(null, "token", "Synthetic", IPV4, 0, 8009, 0));
        assertNull(CastStartRequest.decode("video", "", "Synthetic", IPV4, 0, 8009, 0));
        assertNull(CastStartRequest.decode("video", null, "Synthetic", IPV4, 0, 8009, 0));
        assertNull(CastStartRequest.decode("", "token", "Synthetic", IPV4, 0, 8009, 0));
        CastStartRequest request = CastStartRequest.decode("video", "token", null, IPV4, 0, 8009, 0);
        assertNotNull(request);
        assertEquals("", request.deviceName());
    }
}
