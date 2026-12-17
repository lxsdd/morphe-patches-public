/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import org.junit.Test;
import static org.junit.Assert.*;

public class CastVolumeStateTest {
    @Test public void actualLevelAndMuteAreIndependent() {
        CastVolumeState state = CastVolumeState.UNKNOWN.update(.42, true);
        assertTrue(state.complete());
        assertEquals(42, state.percent());
        assertEquals(Boolean.TRUE, state.muted());
        state = state.update(null, false);
        assertEquals(42, state.percent());
        assertEquals(Boolean.FALSE, state.muted());
        state = state.update(0, null);
        assertEquals(0, state.percent());
        assertEquals(Boolean.FALSE, state.muted());
    }

    @Test public void missingAndMalformedFieldsDoNotInventState() {
        CastVolumeState unknown = CastVolumeState.UNKNOWN;
        assertFalse(unknown.complete());
        assertFalse(unknown.update(.5, null).complete());
        assertFalse(unknown.update(null, true).complete());
        for (Object invalid : new Object[]{null, "0.4", true, -1, 2, Double.NaN, Double.POSITIVE_INFINITY}) {
            assertEquals(unknown, unknown.update(invalid, "false"));
            CastVolumeState known = unknown.update(.2, true);
            assertEquals(known, known.update(invalid, "false"));
        }
    }

    @Test public void freshHandoffDoesNotInheritPreviousEndpointState() {
        CastVolumeState old = CastVolumeState.UNKNOWN.update(.8, false);
        CastVolumeState fresh = CastVolumeState.UNKNOWN.update(.25, null);
        assertTrue(old.complete());
        assertFalse(fresh.complete());
        assertEquals(25, fresh.percent());
        assertNull(fresh.muted());
    }

    @Test public void commandsRejectMissingMalformedAndOutOfRangeValues() {
        for (String invalid : new String[]{null, "", " ", "bad", "NaN", "Infinity", "-1", "101"}) {
            assertTrue(Double.isNaN(CastVolumeState.commandLevel(invalid)));
        }
        assertEquals(0, CastVolumeState.commandLevel("0"), 0);
        assertEquals(.425, CastVolumeState.commandLevel("42.5"), .000001);
        assertEquals(1, CastVolumeState.commandLevel("100"), 0);
    }
}
