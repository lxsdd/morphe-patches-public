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

    @Test public void boundedRequestsDoNotEvictReadersAndRecoverAfterSaturation() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127,0,0,1});
        int limit = CastStreamServer.MAX_ACTIVE_REQUESTS;
        var entered = new java.util.concurrent.CountDownLatch(limit);
        var proceed = new java.util.concurrent.CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newFixedThreadPool(limit);
        try (CastStreamServer server = new CastStreamServer(loopback, loopback)) {
            var generation = server.beginMedia("video0/");
            server.put(generation, "video0/held", new CastStreamServer.Source() {
                public long length() { return 1; }
                public String contentType() { return "video/mp4"; }
                public void write(java.io.OutputStream out, long start, long count) throws java.io.IOException {
                    entered.countDown();
                    try {
                        if (!proceed.await(5, java.util.concurrent.TimeUnit.SECONDS))
                            throw new java.io.IOException("Test reader timed out");
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new java.io.IOException(ex);
                    }
                    out.write(42);
                }
            });
            server.put(generation, "video0/free", CastStreamServer.bytes(new byte[]{7}, "video/mp4"));
            assertTrue(server.markAttempted(generation));
            server.confirmMedia(generation);
            server.finishPreparation(generation);
            var results = new java.util.ArrayList<java.util.concurrent.Future<byte[]>>();
            for (int i = 0; i < limit; i++)
                results.add(executor.submit(() -> read(server.getUrl("video0/held"), null, 200)));
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS));
            URI uri = URI.create(server.getUrl("video0/free"));
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(uri.getHost(), uri.getPort()), 2000);
                socket.setSoTimeout(2000);
                try {
                    assertEquals(-1, socket.getInputStream().read());
                } catch (java.net.SocketException expected) { }
            }
            assertTrue(server.isOpen());
            proceed.countDown();
            for (var result : results)
                assertArrayEquals(new byte[]{42}, result.get(3, java.util.concurrent.TimeUnit.SECONDS));
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
            for (;;) {
                try {
                    assertArrayEquals(new byte[]{7}, read(server.getUrl("video0/free"), null, 200));
                    break;
                } catch (java.net.SocketException | AssertionError ex) {
                    if (System.nanoTime() >= deadline) throw ex;
                    Thread.sleep(5);
                }
            }
        } finally {
            proceed.countDown();
            executor.shutdownNow();
        }
    }

    private static void rejectedHeader(String url, String request) throws Exception {
        URI uri = URI.create(url);
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(uri.getHost(), uri.getPort()), 2000);
            socket.setSoTimeout(2000);
            try {
                socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().flush();
                assertEquals(-1, socket.getInputStream().read());
            } catch (java.net.SocketException expected) { }
        }
    }

    @Test public void malformedAndOversizedHeadersNeverReachSource() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127,0,0,1});
        try (CastStreamServer server = new CastStreamServer(loopback, loopback)) {
            var generation = server.beginMedia("video0/");
            server.put(generation, "video0/media", CastStreamServer.bytes(new byte[]{3}, "video/mp4"));
            assertTrue(server.markAttempted(generation));
            server.finishPreparation(generation);
            String url = server.getUrl("video0/media");
            String start = "GET " + URI.create(url).getRawPath() + " HTTP/1.1\r\n";
            rejectedHeader(url, start + "X: " + "x".repeat(9000) + "\r\n\r\n");
            rejectedHeader(url, start + ("X: " + "x".repeat(7000) + "\r\n").repeat(5) + "\r\n");
            rejectedHeader(url, start + "X: a\r\n".repeat(100) + "\r\n");
            assertArrayEquals(new byte[]{3}, read(url, null, 200));
            assertTrue(server.isOpen());
        }
    }

    @Test public void upstreamRangeMustMatchRequestedBytesBeforeForwarding() throws Exception {
        assertEquals(5, CastStreamServer.upstreamResponseEnd(206, "bytes 2-5/10", 4, null, 2, 5));
        assertEquals(3, CastStreamServer.upstreamResponseEnd(206, "bytes 2-3/10", 2, "identity", 2, 5));
        assertEquals(5, CastStreamServer.upstreamResponseEnd(206, "bytes 2-5/*", -1, null, 2, 5));
        assertEquals(3, CastStreamServer.upstreamResponseEnd(200, null, 10, null, 0, 3));
        for (String invalid : new String[]{null, "bytes 0-3/10", "bytes 2-6/10",
                "bytes 2-5/5", "bytes 5-2/10", "bytes */10",
                "bytes 2-5/999999999999999999999999", "items 2-5/10"}) {
            try {
                CastStreamServer.upstreamResponseEnd(206, invalid, -1, null, 2, 5);
                fail("Invalid upstream range accepted");
            } catch (java.io.IOException expected) { }
        }
        for (Object[] invalid : new Object[][]{
                {206, "bytes 2-5/10", 5L, null, 2L, 5L},
                {206, "bytes 2-5/10", 4L, "gzip", 2L, 5L},
                {200, null, 10L, null, 2L, 5L},
                {200, null, 3L, null, 0L, 3L},
                {200, "bytes 0-3/10", 4L, null, 0L, 3L},
                {416, null, 0L, null, 2L, 5L}}) {
            try {
                CastStreamServer.upstreamResponseEnd((int) invalid[0], (String) invalid[1],
                        (long) invalid[2], (String) invalid[3], (long) invalid[4], (long) invalid[5]);
                fail("Invalid upstream response accepted");
            } catch (java.io.IOException expected) { }
        }
    }

    @Test public void wrongRangeBytesNeverReachDownstreamOrPatcher() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127,0,0,1});
        try (java.net.ServerSocket upstream = new java.net.ServerSocket(0, 1, loopback)) {
            upstream.setSoTimeout(2000);
            var done = new java.util.concurrent.FutureTask<Void>(() -> {
                try (Socket client = upstream.accept()) {
                    client.setSoTimeout(2000);
                    var reader = new java.io.BufferedReader(new java.io.InputStreamReader(
                            client.getInputStream(), StandardCharsets.US_ASCII));
                    String line;
                    while ((line = reader.readLine()) != null && !line.isEmpty()) { }
                    client.getOutputStream().write(("HTTP/1.1 206 Partial Content\r\n"
                            + "Content-Range: bytes 0-1/4\r\nContent-Length: 2\r\n"
                            + "Connection: close\r\n\r\nAB").getBytes(StandardCharsets.US_ASCII));
                    client.getOutputStream().flush();
                }
                return null;
            });
            Thread fixture = new Thread(done, "wrong upstream range fixture");
            fixture.setDaemon(true);
            fixture.start();
            var out = new java.io.ByteArrayOutputStream();
            var patched = new java.util.concurrent.atomic.AtomicInteger();
            try {
                CastStreamServer.copyUpstream("http://127.0.0.1:" + upstream.getLocalPort() + "/test",
                        "synthetic", 2, 2, out, (bytes, length, position) -> patched.incrementAndGet());
                fail("Wrong bytes forwarded");
            } catch (java.io.IOException expected) { }
            done.get(3, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(0, out.size());
            assertEquals(0, patched.get());
        }
    }

    @Test public void zeroProgressUpstreamFailsWithoutRetryingForever() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127,0,0,1});
        try (CastStreamServer server = new CastStreamServer(loopback, loopback)) {
            var generation = server.beginMedia("video0/");
            var attempts = new java.util.concurrent.atomic.AtomicInteger();
            server.put(generation, "video0/empty", new CastStreamServer.Source() {
                public long length() { return 4; }
                public String contentType() { return "video/mp4"; }
                public void write(java.io.OutputStream out, long start, long count) { attempts.incrementAndGet(); }
            });
            server.put(generation, "video0/full", CastStreamServer.bytes(new byte[]{1,2,3,4}, "video/mp4"));
            assertTrue(server.markAttempted(generation));
            server.finishPreparation(generation);
            var output = new java.io.ByteArrayOutputStream();
            CastStreamServer.copyUpstream(server.getUrl("video0/full"), "synthetic", 1, 2, output, null);
            assertArrayEquals(new byte[]{2,3}, output.toByteArray());
            try {
                CastStreamServer.copyUpstream(server.getUrl("video0/empty"), "synthetic", 0, 4, output, null);
                fail("Empty upstream response accepted");
            } catch (java.io.IOException expected) { }
            assertEquals(1, attempts.get());
        }
    }

    @Test public void stalledFileWriterExpiresWithoutRevokingSuccessorOrItsListener() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127,0,0,1});
        java.io.File root = java.nio.file.Files.createTempDirectory("cast-write-deadline").toFile();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var finished = new java.util.concurrent.CountDownLatch(1);
        try (CastStreamServer server = new CastStreamServer(loopback, loopback, 1000);
             Socket stalled = new Socket()) {
            var first = server.beginMedia("video0/");
            var folder = server.cacheFor(first, root);
            var file = new java.io.File(folder, "synthetic.mp4");
            try (var sparse = new java.io.RandomAccessFile(file, "rw")) {
                sparse.setLength(32L * 1024 * 1024);
            }
            CastStreamServer.Source delegate = CastStreamServer.file(file, "video/mp4");
            server.put(first, "video0/media", new CastStreamServer.Source() {
                public long length() { return delegate.length(); }
                public String contentType() { return delegate.contentType(); }
                public void write(java.io.OutputStream out, long start, long count) throws java.io.IOException {
                    entered.countDown();
                    try { delegate.write(out, start, count); }
                    finally { finished.countDown(); }
                }
            });
            assertTrue(server.markAttempted(first));
            server.confirmMedia(first);
            server.finishPreparation(first);
            URI uri = URI.create(server.getUrl("video0/media"));
            stalled.setReceiveBufferSize(1024);
            stalled.connect(new InetSocketAddress(uri.getHost(), uri.getPort()), 2000);
            stalled.getOutputStream().write(("GET " + uri.getRawPath() + " HTTP/1.1\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS));
            var successor = server.beginMedia("video1/");
            server.put(successor, "video1/media", CastStreamServer.bytes(new byte[]{7}, "video/mp4"));
            assertTrue(server.markAttempted(successor));
            server.confirmMedia(successor);
            server.finishPreparation(successor);
            assertArrayEquals(new byte[]{7}, read(server.getUrl("video1/media"), null, 200));
            assertTrue("Stalled file write did not unwind", finished.await(5, java.util.concurrent.TimeUnit.SECONDS));
            awaitRemoved(folder);
            assertTrue(server.isOpen());
            assertArrayEquals(new byte[]{7}, read(server.getUrl("video1/media"), null, 200));
        } finally {
            java.nio.file.Files.deleteIfExists(root.toPath());
        }
    }

    @Test public void multipleProgressingWritesMayOutliveOneWriteBudget() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127,0,0,1});
        try (CastStreamServer server = new CastStreamServer(loopback, loopback, 500)) {
            var generation = server.beginMedia("video0/");
            server.put(generation, "video0/media", new CastStreamServer.Source() {
                public long length() { return 4; }
                public String contentType() { return "video/mp4"; }
                public void write(java.io.OutputStream out, long start, long count) throws java.io.IOException {
                    for (int i = 0; i < 4; i++) {
                        out.write(i);
                        if (i < 3) try { Thread.sleep(250); }
                        catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                            throw new java.io.IOException(ex);
                        }
                    }
                }
            });
            assertTrue(server.markAttempted(generation));
            server.finishPreparation(generation);
            assertArrayEquals(new byte[]{0,1,2,3}, read(server.getUrl("video0/media"), null, 200));
            assertTrue(server.isOpen());
        }
    }

    @Test public void terminalCancellationRevokesUpstreamAndRejectsLateAttachment() throws Exception {
        var disconnectEntered = new java.util.concurrent.CountDownLatch(1);
        var releaseDisconnect = new java.util.concurrent.CountDownLatch(1);
        var disconnectDone = new java.util.concurrent.CountDownLatch(1);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var upstream = new java.net.HttpURLConnection(new java.net.URL("http://127.0.0.1/")) {
            public void connect() { }
            public boolean usingProxy() { return false; }
            public void disconnect() {
                calls.incrementAndGet();
                disconnectEntered.countDown();
                try { releaseDisconnect.await(5, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                finally { disconnectDone.countDown(); }
            }
        };
        try (Socket socket = new Socket()) {
            var context = new CastStreamServer.RequestContext(socket);
            context.attach(upstream);
            context.cancel(); // Must return even while disconnect is blocked.
            assertTrue(socket.isClosed());
            assertTrue(disconnectEntered.await(2, java.util.concurrent.TimeUnit.SECONDS));
            context.cancel();
            try {
                context.attach(upstream);
                fail("Cancelled request accepted a new upstream");
            } catch (java.io.IOException expected) { }
            assertEquals(1, calls.get());
        } finally {
            releaseDisconnect.countDown();
        }
        assertTrue(disconnectDone.await(2, java.util.concurrent.TimeUnit.SECONDS));
    }

    @Test public void terminalCloseDuringUpstreamBodyRetainsLeaseUntilRequestUnwinds() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127,0,0,1});
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        java.io.File root = java.nio.file.Files.createTempDirectory("cast-upstream-close").toFile();
        try (CastStreamServer upstream = new CastStreamServer(loopback, loopback);
             CastStreamServer downstream = new CastStreamServer(loopback, loopback);
             Socket reader = new Socket()) {
            var source = upstream.beginMedia("video0/");
            upstream.put(source, "video0/body", new CastStreamServer.Source() {
                public long length() { return 2; }
                public String contentType() { return "video/mp4"; }
                public void write(java.io.OutputStream out, long start, long count) throws java.io.IOException {
                    out.write(1);
                    entered.countDown();
                    try {
                        if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                            throw new java.io.IOException("Test source timed out");
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new java.io.IOException(ex);
                    }
                    out.write(2);
                }
            });
            assertTrue(upstream.markAttempted(source));
            upstream.finishPreparation(source);
            var media = downstream.beginMedia("video0/");
            var folder = downstream.cacheFor(media, root);
            downstream.put(media, "video0/body", new CastStreamServer.Source() {
                public long length() { return 2; }
                public String contentType() { return "video/mp4"; }
                public void write(java.io.OutputStream out, long start, long count) throws java.io.IOException {
                    CastStreamServer.copyUpstream(upstream.getUrl("video0/body"), "synthetic", start, count, out, null);
                }
            });
            assertTrue(downstream.markAttempted(media));
            downstream.finishPreparation(media);
            URI uri = URI.create(downstream.getUrl("video0/body"));
            reader.connect(new InetSocketAddress(uri.getHost(), uri.getPort()), 2000);
            reader.getOutputStream().write(("GET " + uri.getRawPath() + " HTTP/1.1\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS));
            downstream.close();
            assertTrue(downstream.awaitListenerStopped(2, java.util.concurrent.TimeUnit.SECONDS));
            // JDK/Android disconnect may wait for a read lock. Release the fixture; the
            // request must then unwind without reopening the upstream or retaining its lease.
            release.countDown();
            assertTrue(downstream.awaitRequestsStopped(3, java.util.concurrent.TimeUnit.SECONDS));
            awaitRemoved(folder);
            assertFalse(downstream.isOpen());
        } finally {
            release.countDown();
            java.nio.file.Files.deleteIfExists(root.toPath());
        }
    }

    @Test public void stableUrlServesFreshConnectionsAndRangesUntilExplicitClose() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127,0,0,1});
        byte[] source = {1,2,3,4,5};
        CastStreamServer server = new CastStreamServer(loopback, loopback);
        String url;
        try (server) {
            var media = server.beginMedia("video0/");
            server.put(media, "video0/media.mp4", CastStreamServer.bytes(source, "video/mp4"));
            assertTrue(server.markAttempted(media));
            server.confirmMedia(media);
            server.finishPreparation(media);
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
            var media = server.beginMedia("video0/");
            server.put(media, "video0/media.mp4", CastStreamServer.bytes(new byte[]{1,2,3}, "video/mp4"));
            assertTrue(server.markAttempted(media));
            server.finishPreparation(media);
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
            server.put(media, "video0/media.mp4", CastStreamServer.bytes(new byte[]{9}, "video/mp4"));
            assertFalse(server.isOpen());
            try {
                assertEquals("No bytes may be served after terminal close", -1, socket.getInputStream().read());
            } catch (java.net.SocketException expected) { }
        }
    }

    @Test public void successorProofRetiresOldPathAndFileButUnsentPreparationDoesNot() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127,0,0,1});
        java.io.File root = java.nio.file.Files.createTempDirectory("cast-media-test").toFile();
        try (CastStreamServer server = new CastStreamServer(loopback, loopback)) {
            var first = server.beginMedia("video0/");
            var folder = server.cacheFor(first, root);
            var file = new java.io.File(folder, "synthetic.mp4");
            java.nio.file.Files.write(file.toPath(), new byte[]{1,2,3});
            server.put(first, "video0/media.mp4", CastStreamServer.file(file, "video/mp4"));
            assertTrue(server.markAttempted(first));
            server.confirmMedia(first);
            server.finishPreparation(first);
            String old = server.getUrl("video0/media.mp4");
            var unsent = server.beginMedia("video1/");
            var unsentFolder = server.cacheFor(unsent, root);
            server.put(unsent, "video1/media.mp4", CastStreamServer.bytes(new byte[]{9}, "video/mp4"));
            server.finishPreparation(unsent);
            assertFalse(unsentFolder.exists());
            assertArrayEquals(new byte[0], read(server.getUrl("video1/media.mp4"), null, 404));
            assertArrayEquals(new byte[]{2,3}, read(old, "bytes=1-2", 206));
            var successor = server.beginMedia("video2/");
            server.put(successor, "video2/media.mp4", CastStreamServer.bytes(new byte[]{4}, "video/mp4"));
            assertTrue(server.markAttempted(successor));
            assertArrayEquals(new byte[]{1,2,3}, read(old, null, 200));
            assertTrue(file.exists());
            server.confirmMedia(successor);
            server.finishPreparation(successor);
            assertArrayEquals(new byte[0], read(old, null, 404));
            awaitRemoved(folder);
            assertTrue(server.isOpen());
            assertArrayEquals(new byte[]{4}, read(server.getUrl("video2/media.mp4"), null, 200));
        } finally {
            java.nio.file.Files.deleteIfExists(root.toPath());
        }
    }

    @Test public void uncertainGenerationsAreBoundedWithoutRevokingExposedUrls() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127,0,0,1});
        try (CastStreamServer server = new CastStreamServer(loopback, loopback)) {
            for (int i = 0; i < 3; i++) {
                String prefix = "video" + i + "/";
                var generation = server.beginMedia(prefix);
                server.put(generation, prefix + "media.mp4", CastStreamServer.bytes(new byte[]{(byte)i}, "video/mp4"));
                assertTrue(server.markAttempted(generation));
                if (i == 0) server.confirmMedia(generation);
                server.finishPreparation(generation);
            }
            try {
                server.beginMedia("video3/");
                fail("Unbounded uncertain media");
            } catch (java.io.IOException expected) { }
            for (int i = 0; i < 3; i++) {
                assertArrayEquals(new byte[]{(byte)i}, read(server.getUrl("video" + i + "/media.mp4"), null, 200));
            }
        }
    }

    private static void awaitRemoved(java.io.File folder) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
        while (folder.exists() && System.nanoTime() < deadline) Thread.sleep(5);
        assertFalse("Retired cache still exists", folder.exists());
    }

    @Test public void inFlightReaderKeepsItsFileUntilCompletion() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127,0,0,1});
        java.io.File root = java.nio.file.Files.createTempDirectory("cast-media-test").toFile();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var proceed = new java.util.concurrent.CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try (CastStreamServer server = new CastStreamServer(loopback, loopback)) {
            var first = server.beginMedia("video0/");
            var folder = server.cacheFor(first, root);
            var file = new java.io.File(folder, "synthetic.mp4");
            java.nio.file.Files.write(file.toPath(), new byte[]{1,2,3});
            CastStreamServer.Source delegate = CastStreamServer.file(file, "video/mp4");
            server.put(first, "video0/media.mp4", new CastStreamServer.Source() {
                public long length() { return delegate.length(); }
                public String contentType() { return delegate.contentType(); }
                public void write(java.io.OutputStream out, long start, long count) throws java.io.IOException {
                    entered.countDown();
                    try {
                        if (!proceed.await(2, java.util.concurrent.TimeUnit.SECONDS))
                            throw new java.io.IOException("Test reader timed out");
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new java.io.IOException(ex);
                    }
                    delegate.write(out, start, count);
                }
            });
            assertTrue(server.markAttempted(first));
            server.confirmMedia(first);
            server.finishPreparation(first);
            String old = server.getUrl("video0/media.mp4");
            var result = executor.submit(() -> read(old, null, 200));
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS));
            var successor = server.beginMedia("video1/");
            assertTrue(server.markAttempted(successor));
            server.confirmMedia(successor);
            server.finishPreparation(successor);
            assertTrue(file.exists());
            assertArrayEquals(new byte[0], read(old, null, 404));
            proceed.countDown();
            assertArrayEquals(new byte[]{1,2,3}, result.get(2, java.util.concurrent.TimeUnit.SECONDS));
            awaitRemoved(folder);
        } finally {
            proceed.countDown();
            executor.shutdownNow();
            java.nio.file.Files.deleteIfExists(root.toPath());
        }
    }

    @Test public void teardownRetainsPreparationCacheUntilWriterReleases() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127,0,0,1});
        java.io.File root = java.nio.file.Files.createTempDirectory("cast-media-test").toFile();
        try (CastStreamServer server = new CastStreamServer(loopback, loopback)) {
            var generation = server.beginMedia("video0/");
            var folder = server.cacheFor(generation, root);
            server.close();
            assertTrue(folder.exists());
            assertFalse(server.markAttempted(generation));
            server.finishPreparation(generation);
            assertFalse(folder.exists());
        } finally {
            java.nio.file.Files.deleteIfExists(root.toPath());
        }
    }

    @Test public void captionPreparationSharesOneSuccessfulFetchAcrossRanges() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127,0,0,1});
        byte[] body = "WEBVTT\n\nexample".getBytes(StandardCharsets.UTF_8);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        try (CastStreamServer upstream = new CastStreamServer(loopback, loopback);
             CastStreamServer downstream = new CastStreamServer(loopback, loopback)) {
            var original = upstream.beginMedia("video0/");
            upstream.put(original, "video0/captions&fmt=vtt", new CastStreamServer.Source() {
                public long length() { return body.length; }
                public String contentType() { return "text/vtt"; }
                public void write(java.io.OutputStream out, long start, long count) throws java.io.IOException {
                    calls.incrementAndGet();
                    out.write(body, (int) start, (int) count);
                }
            });
            assertTrue(upstream.markAttempted(original));
            upstream.finishPreparation(original);
            var media = downstream.beginMedia("video0/");
            var captions = CastStreamServer.captions(upstream.getUrl("video0/captions"), "synthetic");
            try (Socket cancelled = new Socket()) {
                var context = new CastStreamServer.RequestContext(cancelled);
                context.cancel();
                try {
                    captions.prepare(context);
                    fail("Cancelled request prepared captions");
                } catch (java.io.IOException expected) { }
            }
            assertEquals(0, calls.get());
            downstream.put(media, "video0/captions", captions);
            assertTrue(downstream.markAttempted(media));
            downstream.finishPreparation(media);
            String url = downstream.getUrl("video0/captions");
            assertArrayEquals(body, read(url, null, 200));
            assertArrayEquals(Arrays.copyOfRange(body, 1, 4), read(url, "bytes=1-3", 206));
            assertEquals(1, calls.get());
        }
    }

    @Test public void terminalCloseDuringCaptionPreparationReleasesRequestWithoutPublishingCancelledData() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127,0,0,1});
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        byte[] body = "WEBVTT\n\n".getBytes(StandardCharsets.UTF_8);
        try (CastStreamServer upstream = new CastStreamServer(loopback, loopback);
             CastStreamServer downstream = new CastStreamServer(loopback, loopback);
             Socket reader = new Socket()) {
            var original = upstream.beginMedia("video0/");
            upstream.put(original, "video0/captions&fmt=vtt", new CastStreamServer.Source() {
                public long length() { return body.length; }
                public String contentType() { return "text/vtt"; }
                public void write(java.io.OutputStream out, long start, long count) throws java.io.IOException {
                    if (calls.incrementAndGet() == 1) {
                        out.write(body[0]);
                        entered.countDown();
                        try {
                            if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                                throw new java.io.IOException("Test source timed out");
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                            throw new java.io.IOException(ex);
                        }
                        out.write(body, 1, body.length - 1);
                    } else {
                        out.write(body);
                    }
                }
            });
            assertTrue(upstream.markAttempted(original));
            upstream.finishPreparation(original);
            var captions = CastStreamServer.captions(upstream.getUrl("video0/captions"), "synthetic");
            var media = downstream.beginMedia("video0/");
            downstream.put(media, "video0/captions", captions);
            assertTrue(downstream.markAttempted(media));
            downstream.finishPreparation(media);
            URI uri = URI.create(downstream.getUrl("video0/captions"));
            reader.connect(new InetSocketAddress(uri.getHost(), uri.getPort()), 2000);
            reader.setSoTimeout(2000);
            reader.getOutputStream().write(("GET " + uri.getRawPath() + " HTTP/1.1\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS));
            downstream.close();
            assertTrue(downstream.awaitListenerStopped(2, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(-1, reader.getInputStream().read()); // No response headers after cancellation.
            release.countDown(); // Disconnect may wait for an upstream read lock on this host.
            assertTrue(downstream.awaitRequestsStopped(3, java.util.concurrent.TimeUnit.SECONDS));
            // An isolated fresh request proves the cancelled preparation did not cache its result.
            try (Socket fresh = new Socket()) {
                captions.prepare(new CastStreamServer.RequestContext(fresh));
                var out = new java.io.ByteArrayOutputStream();
                captions.write(out, 0, captions.length());
                assertArrayEquals(body, out.toByteArray());
            }
            assertEquals(2, calls.get());
        } finally {
            release.countDown();
        }
    }
}
