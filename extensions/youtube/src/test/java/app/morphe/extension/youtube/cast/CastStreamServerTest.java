/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import org.junit.Test;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import static org.junit.Assert.*;

/** Real loopback HTTP regression, no Android hardware, upstream media or external network. */
public class CastStreamServerTest {
    private static byte[] read(String url, String range, int expectedCode) throws Exception {
        // A fresh raw TCP connection is essential here. A JVM-wide HTTP response cache or
        // connection pool can otherwise satisfy the request without touching the listener.
        URI uri = URI.create(url);
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(uri.getHost(), uri.getPort()), 2000);
            socket.setSoTimeout(2000);
            String request = "GET " + uri.getRawPath() + " HTTP/1.1\r\n"
                    + "Host: " + uri.getHost() + ":" + uri.getPort() + "\r\nConnection: close\r\n"
                    + (range == null ? "" : "Range: " + range + "\r\n") + "\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            byte[] response = socket.getInputStream().readAllBytes();
            String wire = new String(response, StandardCharsets.ISO_8859_1);
            int headerEnd = wire.indexOf("\r\n\r\n");
            assertTrue("Missing HTTP response header", headerEnd >= 0);
            assertTrue("Unexpected HTTP status: " + wire.substring(0, wire.indexOf("\r\n")),
                    wire.startsWith("HTTP/1.1 " + expectedCode + " "));
            return Arrays.copyOfRange(response, headerEnd + 4, response.length);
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
        assertTrue("Server accept loop failed to terminate",
                server.awaitListenerStopped(2, java.util.concurrent.TimeUnit.SECONDS));
        URI endpoint = URI.create(url);
        // Assert the listener itself refuses a newly opened TCP connection, not merely that
        // a particular HTTP request fails. An accepted connection is a real test failure.
        try (Socket socket = new Socket()) {
            try {
                socket.connect(new InetSocketAddress(endpoint.getHost(), endpoint.getPort()), 2000);
                fail("Closed server accepted a new TCP connection");
            } catch (java.net.ConnectException expected) { }
        }
    }

    @Test public void terminalCloseRevokesAnIncompleteRequestAndNeverReopens() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127,0,0,1});
        CastStreamServer server = new CastStreamServer(loopback, loopback);
        try (server; Socket socket = new Socket()) {
            server.put("video0/media.mp4", CastStreamServer.bytes(new byte[]{1,2,3}, "video/mp4"));
            URI endpoint = URI.create(server.getUrl("video0/media.mp4"));
            socket.connect(new InetSocketAddress(endpoint.getHost(), endpoint.getPort()), 2000);
            socket.setSoTimeout(2000);
            socket.getOutputStream().write(("GET " + endpoint.getRawPath() + " HTTP/1.1\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            server.close();
            server.close();
            assertFalse(server.isOpen());
            assertTrue(server.awaitListenerStopped(2, java.util.concurrent.TimeUnit.SECONDS));
            server.put("video0/media.mp4", CastStreamServer.bytes(new byte[]{9}, "video/mp4"));
            assertFalse(server.isOpen());
            try {
                assertEquals("No bytes may be served after terminal close", -1, socket.getInputStream().read());
            } catch (java.net.SocketException expected) { }
        }
    }

    @Test public void clearRetiresOldPathWithoutClosingListener() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127,0,0,1});
        try (CastStreamServer server = new CastStreamServer(loopback, loopback)) {
            server.put("video0/media.mp4", CastStreamServer.bytes(new byte[]{1}, "video/mp4"));
            String old = server.getUrl("video0/media.mp4");
            server.clear();
            assertArrayEquals(new byte[0], read(old, null, 404));
            assertTrue(server.isOpen());
            server.put("video1/media.mp4", CastStreamServer.bytes(new byte[]{2}, "video/mp4"));
            assertArrayEquals(new byte[]{2}, read(server.getUrl("video1/media.mp4"), null, 200));
        }
    }
}
