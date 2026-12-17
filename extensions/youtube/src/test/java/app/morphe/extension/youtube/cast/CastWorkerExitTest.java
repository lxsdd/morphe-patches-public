/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import org.junit.Test;
import static org.junit.Assert.*;

public class CastWorkerExitTest {
    @Test public void ordinaryCompletionAndCurrentFailureRemainDistinct() {
        Thread owner = new Thread();
        for (CastWorkerExit.Failure reason : CastWorkerExit.Failure.values()) {
            CastWorkerExit receipt = CastWorkerExit.capture(owner, owner, "a", "a", false, reason);
            assertNotNull(receipt);
            assertEquals(reason, receipt.failure());
            assertTrue(receipt.matches(owner, "a"));
        }
    }

    @Test public void supersededFetchDoesNotBlameNewVideoForOldMissingStreams() {
        Thread owner = new Thread();
        CastWorkerExit receipt = CastWorkerExit.capture(owner, owner, "a", "b", true,
                CastWorkerExit.Failure.NO_STREAMS);
        assertEquals("b", receipt.generation());
        assertEquals(CastWorkerExit.Failure.FAILED, receipt.failure());
        assertFalse(receipt.matches(owner, "a"));
    }

    @Test public void pendingPlaybackCannotDisappearAsOrdinaryCompletion() {
        Thread owner = new Thread();
        assertEquals(CastWorkerExit.Failure.FAILED,
                CastWorkerExit.capture(owner, owner, "a", "a", true, CastWorkerExit.Failure.NONE).failure());
        assertEquals(CastWorkerExit.Failure.FAILED,
                CastWorkerExit.capture(owner, owner, "a", "b", false, CastWorkerExit.Failure.NONE).failure());
    }

    @Test public void staleWorkerOrClearedGenerationCannotPublishOrRetireSuccessor() {
        Thread a = new Thread(), b = new Thread();
        assertNull(CastWorkerExit.capture(a, b, "a", "b", true, CastWorkerExit.Failure.FAILED));
        assertNull(CastWorkerExit.capture(a, a, "a", null, false, CastWorkerExit.Failure.NONE));
        assertNull(CastWorkerExit.capture(a, a, "a", "", false, CastWorkerExit.Failure.NONE));
        CastWorkerExit receipt = CastWorkerExit.capture(a, a, "a", "a", false, CastWorkerExit.Failure.FAILED);
        assertFalse(receipt.matches(b, "a"));
        assertFalse(receipt.matches(a, "b"));
        assertFalse(receipt.matches(null, null));
    }
}
