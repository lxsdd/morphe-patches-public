/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import org.junit.Test;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import static org.junit.Assert.*;

/** Real loopback HTTP regression, no Android hardware, upstream media or external network. */
public class CastStreamServerTest {
    private static byte[] read(String url, String range, int expectedCode) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection(java.net.Proxy.NO_PROXY);
        connection.setConnectTimeout(2000);
        connection.setReadTimeout(2000);
        try {
            if (range != null) connection.setRequestProperty("Range", range);
            assertEquals(expectedCode, connection.getResponseCode());
            try (var input = connection.getInputStream()) { return input.readAllBytes(); }
        } finally {
            connection.disconnect();
        }
    }

    @Test public void stableUrlServesFreshConnectionsAndRangesUntilExplicitClose() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127,0,0,1});
        byte[] source = {1,2,3,4,5};
        CastStreamServer server = new CastStreamServer(loopback, loopback);
        String url;
        try (server) {
            server.put("video0/media.mp4", CastStreamServer.bytes(source, "video/mp4"));
            url = server.getUrl("video0/media.mp4");
            assertTrue(server.isOpen());
            assertArrayEquals(source, read(url, null, 200));
            assertArrayEquals(new byte[]{2,3}, read(url, "bytes=1-2", 206));
            assertEquals(url, server.getUrl("video0/media.mp4"));
            assertArrayEquals(new byte[]{4,5}, read(url, "bytes=3-", 206));
            assertTrue(server.isOpen());
        }
        assertFalse(server.isOpen());
        try {
            read(url, null, 200);
            fail("Closed server accepted a new request");
        } catch (java.io.IOException expected) { }
    }

    @Test public void clearRetiresOldPathWithoutClosingListener() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127,0,0,1});
        try (CastStreamServer server = new CastStreamServer(loopback, loopback)) {
            server.put("video0/media.mp4", CastStreamServer.bytes(new byte[]{1}, "video/mp4"));
            String old = server.getUrl("video0/media.mp4");
            server.clear();
            HttpURLConnection connection = (HttpURLConnection) new URL(old).openConnection(java.net.Proxy.NO_PROXY);
            connection.setConnectTimeout(2000);
            connection.setReadTimeout(2000);
            try { assertEquals(404, connection.getResponseCode()); } finally { connection.disconnect(); }
            assertTrue(server.isOpen());
            server.put("video1/media.mp4", CastStreamServer.bytes(new byte[]{2}, "video/mp4"));
            assertArrayEquals(new byte[]{2}, read(server.getUrl("video1/media.mp4"), null, 200));
        }
    }
}
