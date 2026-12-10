/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import org.junit.Test;
import static org.junit.Assert.*;
import static app.morphe.extension.youtube.cast.CastPlaybackSnapshot.State.*;

public class CastPlaybackSnapshotTest {
    private static final double UNKNOWN = Double.NaN;

    @Test public void queryDuringHandoffKeepsReceiverPositionAndState() {
        var s = CastPlaybackSnapshot.observe(null, "playback-a", 0, "PLAYING", "", 123.5, 600, 1, 1000);
        assertSame(s, CastPlaybackSnapshot.current(s, "playback-a", 0, 2000));
        var paused = CastPlaybackSnapshot.observe(s, "playback-a", 0, "PAUSED", "", UNKNOWN, UNKNOWN, UNKNOWN, 2000);
        assertEquals(123.5, paused.seconds(), 0);
        assertEquals(600, paused.durationSeconds(), 0);
        assertEquals(PAUSED, paused.state());
        assertEquals(2000, paused.positionAtMillis());
    }

    @Test public void newGenerationCannotInheritOldPositionDurationOrRate() {
        var old = CastPlaybackSnapshot.observe(null, "a", 0, "PLAYING", "", 321, 900, 2, 1000);
        var next = CastPlaybackSnapshot.current(old, "b", 15, 2000);
        assertEquals(15, next.seconds(), 0);
        assertEquals(BUFFERING, next.state());
        assertEquals(-1, next.durationSeconds(), 0);
        assertEquals(1, next.rate(), 0);
        assertEquals(2000, next.positionAtMillis());
        for (double invalid : new double[]{UNKNOWN, Double.POSITIVE_INFINITY, -1, Double.MAX_VALUE}) {
            assertEquals(0, CastPlaybackSnapshot.current(old, "b", invalid, 2000).seconds(), 0);
            var partial = CastPlaybackSnapshot.observe(next, "b", 0, "PAUSED", "", invalid, invalid, invalid, 3000);
            assertEquals(15, partial.seconds(), 0);
            assertEquals(-1, partial.durationSeconds(), 0);
        }
    }

    @Test public void partialStatusesDoNotResetClockPositionOrDuration() {
        var first = CastPlaybackSnapshot.observe(null, "a", 25, "PLAYING", "", 50, 180, 1.25, 1000);
        for (String wireState : new String[]{null, "", "UNKNOWN", "PLAYING"}) {
            var next = CastPlaybackSnapshot.observe(first, "a", 0, wireState, "", UNKNOWN, UNKNOWN, UNKNOWN, 8000);
            assertEquals(first, next);
        }
        var duration = CastPlaybackSnapshot.observe(first, "a", 0, "", "", UNKNOWN, 200, UNKNOWN, 9000);
        assertEquals(200, duration.durationSeconds(), 0);
        assertEquals(1000, duration.positionAtMillis());
        assertEquals(50, duration.seconds(), 0);
    }

    @Test public void explicitBackwardSeekAndZeroPositionArePreserved() {
        var first = CastPlaybackSnapshot.observe(null, "a", 0, "PLAYING", "", 80, 120, 1, 1000);
        var seek = CastPlaybackSnapshot.observe(first, "a", 0, "PLAYING", "", 0, UNKNOWN, UNKNOWN, 2000);
        assertEquals(0, seek.seconds(), 0);
        assertEquals(2000, seek.positionAtMillis());
        assertEquals(120, seek.durationSeconds(), 0);
        assertEquals(0, CastPlaybackSnapshot.millis(seek.seconds()));
        assertEquals(1234, CastPlaybackSnapshot.millis(1.234));
        assertEquals(-1, CastPlaybackSnapshot.millis(Double.MAX_VALUE));
    }

    @Test public void validRateChangeReanchorsButInvalidRateCannotPoisonAndroid() {
        var first = CastPlaybackSnapshot.observe(null, "a", 0, "PLAYING", "", 80, 120, 1.5, 1000);
        for (double invalid : new double[]{UNKNOWN, Double.POSITIVE_INFINITY, -1, 0, Double.MAX_VALUE, Double.MIN_VALUE}) {
            var next = CastPlaybackSnapshot.observe(first, "a", 0, "PLAYING", "", UNKNOWN, UNKNOWN, invalid, 2000);
            assertEquals(first, next);
        }
        var next = CastPlaybackSnapshot.observe(first, "a", 0, "PLAYING", "", UNKNOWN, UNKNOWN, 2, 2000);
        assertEquals(2, next.rate(), 0);
        assertEquals(2000, next.positionAtMillis());
    }

    @Test public void incompleteIdleRowsDoNotInventEndOrResetPosition() {
        var playing = CastPlaybackSnapshot.observe(null, "a", 0, "PLAYING", "", 80, 120, 1, 1000);
        for (String reason : new String[]{null, "", "null", "UNKNOWN"}) {
            var next = CastPlaybackSnapshot.observe(playing, "a", 0, "IDLE", reason,
                    UNKNOWN, UNKNOWN, UNKNOWN, 2000);
            assertEquals(playing, next);
            assertNull(CastPlaybackSnapshot.State.terminalState("IDLE", reason));
        }
        var paused = CastPlaybackSnapshot.observe(playing, "a", 0, "PAUSED", "", 81, UNKNOWN, UNKNOWN, 2100);
        assertEquals(paused, CastPlaybackSnapshot.observe(paused, "a", 0, "IDLE", "",
                UNKNOWN, UNKNOWN, UNKNOWN, 2200));
        assertNull(CastPlaybackSnapshot.State.terminalState("PLAYING", "FINISHED"));
    }

    @Test public void confirmedTerminalReasonsDisableMediaActionsAndDistinguishQueueEnd() {
        for (String reason : new String[]{"CANCELLED", "INTERRUPTED", "ERROR"}) {
            assertEquals(STOPPED, CastPlaybackSnapshot.State.terminalState("IDLE", reason));
            assertEquals(STOPPED, CastPlaybackSnapshot.State.fromWire("IDLE", reason, PLAYING));
        }
        assertEquals(ENDED, CastPlaybackSnapshot.State.terminalState("IDLE", "FINISHED"));
        assertTrue(ENDED.terminal());
        assertTrue(STOPPED.terminal());
        assertFalse(PLAYING.terminal());
        assertFalse(PAUSED.terminal());
        assertFalse(BUFFERING.terminal());
    }

    @Test public void terminalAndBufferingStatesUseOneMapping() {
        assertEquals(BUFFERING, CastPlaybackSnapshot.State.fromWire("LOADING", "", PLAYING));
        assertEquals(ENDED, CastPlaybackSnapshot.State.fromWire("IDLE", "FINISHED", PLAYING));
        assertEquals(STOPPED, CastPlaybackSnapshot.State.fromWire("IDLE", "ERROR", PLAYING));
        assertEquals(0, ENDED.loungeState());
        assertEquals(1, PLAYING.loungeState());
        assertEquals(2, PAUSED.loungeState());
        assertEquals(3, BUFFERING.loungeState());
    }
}
