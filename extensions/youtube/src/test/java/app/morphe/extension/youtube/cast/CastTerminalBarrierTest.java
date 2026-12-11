/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import org.junit.Test;
import java.util.concurrent.*;
import static org.junit.Assert.*;

public class CastTerminalBarrierTest {
    @Test public void successorWaitsForTerminalCleanupAndStaleCompletionCannotReleaseNewOwner() throws Exception {
        var barrier = new CastTerminalBarrier<String>();
        var a = barrier.begin("A");
        assertNotNull(a);
        assertNull(barrier.begin("cannot overwrite A"));
        assertFalse(barrier.await(10, TimeUnit.MILLISECONDS, old -> {
            fail("No read-only proof while old STOP may still run");
            return true;
        }));
        barrier.finish(a, true);
        assertTrue(barrier.await(0, TimeUnit.MILLISECONDS, old -> false));
        var b = barrier.begin("B");
        assertNotNull(b);
        barrier.finish(a, true);
        assertFalse(barrier.await(0, TimeUnit.MILLISECONDS, old -> true));
        barrier.finish(b, true);
        assertTrue(barrier.await(0, TimeUnit.MILLISECONDS, old -> false));
    }

    @Test public void uncertainStopRequiresFreshReadOnlyEvidence() throws Exception {
        var barrier = new CastTerminalBarrier<String>();
        var a = barrier.begin("A");
        barrier.finish(a, false);
        assertFalse(barrier.await(0, TimeUnit.MILLISECONDS, old -> false));
        assertNull(barrier.begin("B"));
        barrier.finish(a, true); // Cannot rewrite a finished uncertain result.
        assertFalse(barrier.await(0, TimeUnit.MILLISECONDS, old -> false));
        assertTrue(barrier.await(0, TimeUnit.MILLISECONDS, old -> old.equals("A")));
        assertNotNull(barrier.begin("B"));
    }

    @Test public void staleProbeCannotReleaseLaterRetirement() throws Exception {
        var barrier = new CastTerminalBarrier<String>();
        var a = barrier.begin("A");
        barrier.finish(a, false);
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var stale = executor.submit(() -> barrier.await(0, TimeUnit.MILLISECONDS, old -> {
                entered.countDown();
                return resume.await(2, TimeUnit.SECONDS);
            }));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            assertTrue(barrier.await(0, TimeUnit.MILLISECONDS, old -> true));
            var b = barrier.begin("B");
            assertNotNull(b);
            resume.countDown();
            assertFalse(stale.get(2, TimeUnit.SECONDS));
            assertFalse(barrier.await(0, TimeUnit.MILLISECONDS, old -> true));
            barrier.finish(b, true);
            assertTrue(barrier.await(0, TimeUnit.MILLISECONDS, old -> false));
        } finally {
            resume.countDown();
            executor.shutdownNow();
        }
    }
}
