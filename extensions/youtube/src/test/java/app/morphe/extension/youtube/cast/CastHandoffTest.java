/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import org.junit.Test;
import java.net.InetAddress;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.Assert.*;

public class CastHandoffTest {
    private static InetAddress host(int last) throws Exception {
        return InetAddress.getByAddress(new byte[]{127, 0, 0, (byte) last});
    }

    @Test
    public void requiresExactAppMediaContentAndLiveState() {
        var id = new CastHandoff.Identity("app", 1, "content");
        assertTrue(id.valid());
        for (String state : new String[]{"PLAYING", "PAUSED", "BUFFERING"}) {
            assertTrue(id.matches("app", 1, "content", state));
        }
        for (String state : new String[]{"IDLE", "LOADING", "", null}) {
            assertFalse(id.matches("app", 1, "content", state));
        }
        assertFalse(id.matches("other", 1, "content", "PLAYING"));
        assertFalse(id.matches("app", 2, "content", "PLAYING"));
        assertFalse(id.matches("app", 1, "other", "PLAYING"));
        assertFalse(id.matches("app", 1, null, "PLAYING"));
        assertFalse(new CastHandoff.Identity(null, 1, "content").valid());
        assertFalse(new CastHandoff.Identity("", 1, "content").valid());
        assertFalse(new CastHandoff.Identity("app", 0, "content").valid());
        assertFalse(new CastHandoff.Identity("app", -1, "content").valid());
        assertFalse(new CastHandoff.Identity("app", 1, "").valid());
    }

    @Test
    public void sameHostDedupRetryAndAttemptLimit() throws Exception {
        var time = new AtomicLong(100);
        var c = new CastHandoff.Candidates(host(1), 8009, time::get);
        assertEquals(8009, c.pollPort());
        assertEquals(0, c.pollPort());
        assertFalse(c.offer(host(2), 8010));
        assertFalse(c.offer(host(1), 0));
        assertFalse(c.offer(host(1), 65536));
        assertFalse(c.offer(host(1), 8009));
        assertTrue(c.offer(host(1), 8010));
        assertFalse(c.offer(host(1), 8010));
        time.addAndGet(TimeUnit.MILLISECONDS.toNanos(1500));
        assertEquals(8010, c.pollPort());
        assertEquals(8009, c.pollPort());
        assertEquals(0, c.pollPort());
        assertTrue(c.offer(host(1), 8011));
        assertEquals(8011, c.pollPort());
        assertEquals(-1, c.pollPort());
        c.cancel();
        assertEquals(0, c.remainingNanos());
        assertFalse(c.offer(host(1), 8012));
    }

    @Test
    public void deadlineCandidateCapAndClockRegression() throws Exception {
        var time = new AtomicLong(100);
        var c = new CastHandoff.Candidates(host(1), 8009, time::get);
        for (int port = 8010; port < 8017; port++) assertTrue(c.offer(host(1), port));
        assertFalse(c.offer(host(1), 8017));
        time.addAndGet(CastHandoff.WINDOW_NANOS);
        assertEquals(-1, c.pollPort());
        assertEquals(0, c.remainingNanos());
        assertFalse(c.offer(host(1), 9000));
        c = new CastHandoff.Candidates(host(1), 8009, time::get);
        time.decrementAndGet();
        assertEquals(-1, c.pollPort());
    }

    @Test
    public void exactHostAmongAllAddressesAndIpv6Scope() throws Exception {
        assertEquals(host(1), CastHandoff.findHost(host(1), java.util.List.of(host(2), host(1))));
        assertNull(CastHandoff.findHost(host(1), java.util.List.of(host(2))));
        byte[] address = new byte[16];
        address[0] = (byte) 0xfe; address[1] = (byte) 0x80; address[15] = 1;
        var a = java.net.Inet6Address.getByAddress(null, address, 1);
        var b = java.net.Inet6Address.getByAddress(null, address, 2);
        assertFalse(CastHandoff.sameHost(a, b));
        assertNull(CastHandoff.findHost(a, java.util.List.of(b)));
        var c = new CastHandoff.Candidates(a, 8009, System::nanoTime);
        assertFalse(c.offer(b, 8010));
        assertTrue(c.offer(a, 8010));
    }

    @Test
    public void announcedEndpointTakesPriorityWithoutExpandingHostOrAttemptBudget() throws Exception {
        var c = new CastHandoff.Candidates(host(1), 8009, System::nanoTime);
        assertTrue(c.offer(host(1), 8010));
        assertFalse(c.offerTransfer(host(2), 8011));
        assertTrue(c.offerTransfer(host(1), 8011));
        assertEquals(8011, c.pollPort());
        assertEquals("TRANSFER_HINT", c.source(8011));
        assertFalse(c.offerTransfer(host(1), 8011));
        assertEquals(8009, c.pollPort());
        assertEquals("ORIGINAL", c.source(8009));
        assertEquals(8010, c.pollPort());
        assertEquals("DISCOVERY", c.source(8010));
        assertEquals(1, c.discoveryOffers());
    }

    @Test
    public void freshTransferAfterFailedDiscoveryPermitsOnlyOneBoundedPriorityRetry() throws Exception {
        var time = new AtomicLong(100);
        var c = new CastHandoff.Candidates(host(1), 8009, time::get);
        assertEquals(8009, c.pollPort());
        assertTrue(c.offer(host(1), 8010));
        assertEquals(8010, c.pollPort());
        assertTrue(c.offerTransfer(host(1), 8010));
        assertEquals(8010, c.pollPort());
        assertFalse(c.offerTransfer(host(1), 8010));
        assertTrue(c.offerTransfer(host(1), 8011));
        assertEquals(8011, c.pollPort());
        assertFalse(c.offerTransfer(host(1), 8010));
        assertEquals(-1, c.pollPort());
    }

    @Test
    public void discoveryAndCancelWakeWaitingWorker() throws Exception {
        var c = new CastHandoff.Candidates(host(1), 8009, System::nanoTime);
        assertEquals(8009, c.awaitPort());
        var result = new AtomicInteger();
        Runnable wait = () -> {
            try {
                result.set(c.awaitPort());
            } catch (InterruptedException ex) {
                result.set(-2);
            }
        };
        Thread thread = new Thread(wait);
        thread.start();
        c.offer(host(1), 8010);
        thread.join(1000);
        assertFalse(thread.isAlive());
        assertEquals(8010, result.get());
        thread = new Thread(wait);
        thread.start();
        c.cancel();
        thread.join(1000);
        assertFalse(thread.isAlive());
        assertEquals(-1, result.get());
    }
}
