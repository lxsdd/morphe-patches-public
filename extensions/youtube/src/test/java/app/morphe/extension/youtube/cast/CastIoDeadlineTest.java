/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import org.junit.Test;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

public class CastIoDeadlineTest {
    @Test public void successfulOperationDisarmsTimerBeforeLaterIo() throws Exception {
        AtomicInteger closes = new AtomicInteger();
        assertEquals("done", CastIoDeadline.run(closes::incrementAndGet, 250, () -> "done"));
        Thread.sleep(400);
        assertEquals(0, closes.get());
        assertEquals("next", CastIoDeadline.run(closes::incrementAndGet, 250, () -> "next"));
        assertEquals(0, closes.get());
    }

    @Test public void blockedRealSocketIsRevokedWithoutRetry() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127,0,0,1});
        try (ServerSocket server = new ServerSocket(0, 1, loopback);
             Socket sender = new Socket(loopback, server.getLocalPort());
             Socket receiver = server.accept()) {
            AtomicInteger calls = new AtomicInteger();
            long start = System.nanoTime();
            try {
                CastIoDeadline.run(sender, 150, () -> {
                    calls.incrementAndGet();
                    return sender.getInputStream().read();
                });
                fail("Blocked I/O accepted");
            } catch (IOException expected) { }
            assertTrue(sender.isClosed());
            assertEquals(1, calls.get());
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 3000);
        }
    }

    @Test public void operationThatReturnsAfterDeadlineCannotPublishSuccess() throws Exception {
        AtomicInteger closes = new AtomicInteger();
        try {
            CastIoDeadline.run(closes::incrementAndGet, 50, () -> {
                try {
                    Thread.sleep(160);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IOException(ex);
                }
                return "late";
            });
            fail("Late success accepted");
        } catch (SocketTimeoutException expected) { }
        assertTrue(closes.get() > 0);
    }

    @Test public void silentTlsReceiverCannotHoldInitialConnectionIndefinitely() throws Exception {
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127,0,0,1});
        try (ServerSocket server = new ServerSocket(0, 1, loopback)) {
            long start = System.nanoTime();
            try (CastConnection ignored = new CastConnection(loopback, server.getLocalPort(),
                    250, null, null, 0)) {
                fail("Silent receiver connected");
            } catch (IOException expected) { }
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 4000);
        }
    }
}
