/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import org.junit.Test;
import static org.junit.Assert.*;
import static app.morphe.extension.youtube.cast.CastLocalObservation.*;

public class CastLocalObservationTest {
    @Test public void precedenceAndFailClosedAdmission() {
        for (int mask = 0; mask < 64; mask++) {
            boolean worker = (mask & 1) != 0, handoff = (mask & 2) != 0,
                    next = (mask & 4) != 0, server = (mask & 8) != 0,
                    session = (mask & 16) != 0, media = (mask & 32) != 0;
            CastLocalObservation expected = !worker ? NO_WORKER
                    : handoff ? HANDOFF_VERIFYING : next ? NEXT_VIDEO_PENDING
                    : server && session && media ? CONTROLLABLE_CHANGED_PORT : NOT_CONTROLLABLE;
            assertEquals(expected, classify(worker, handoff, next, server, session, media, 8009, 32001));
        }
    }

    @Test public void distinguishPortsWithoutInferringGroupMembership() {
        assertEquals(CONTROLLABLE_ORIGINAL_PORT, classify(true, false, false, true, true, true, 8009, 8009));
        assertEquals(CONTROLLABLE_CHANGED_PORT, classify(true, false, false, true, true, true, 8009, 32001));
        assertEquals(CONTROLLABLE_ORIGINAL_PORT, classify(true, false, false, true, true, true, 32001, 32001));
    }

    @Test public void invalidPortsNeverAppearControllable() {
        for (int invalid : new int[]{-1, 0, 65536, Integer.MAX_VALUE}) {
            assertEquals(NOT_CONTROLLABLE, classify(true, false, false, true, true, true, invalid, 8009));
            assertEquals(NOT_CONTROLLABLE, classify(true, false, false, true, true, true, 8009, invalid));
        }
    }
}
