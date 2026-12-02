/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import org.junit.Test;
import static org.junit.Assert.*;

public class CastPlaybackSnapshotTest {
    @Test public void queryDuringHandoffKeepsReceiverPositionAndState() {
        CastPlaybackSnapshot s = CastPlaybackSnapshot.update(null, "playback-a", 123.5, 0, 1);
        assertSame(s, CastPlaybackSnapshot.current(s, "playback-a", 0, 3));
        CastPlaybackSnapshot paused = CastPlaybackSnapshot.update(s, "playback-a", Double.NaN, 0, 2);
        assertEquals(123.5, paused.seconds(), 0);
        assertEquals(2, paused.state());
        assertEquals(130.25, CastPlaybackSnapshot.update(paused, "playback-a", 130.25, 0, 1).seconds(), 0);
    }

    @Test public void newGenerationCannotInheritOldPositionOrInvalidTime() {
        CastPlaybackSnapshot old = CastPlaybackSnapshot.update(null, "a", 321, 0, 1);
        CastPlaybackSnapshot next = CastPlaybackSnapshot.current(old, "b", 15, 3);
        assertEquals(15, next.seconds(), 0);
        assertEquals(3, next.state());
        for (double invalid : new double[]{Double.NaN, Double.POSITIVE_INFINITY, -1}) {
            assertEquals(0, CastPlaybackSnapshot.current(old, "b", invalid, 3).seconds(), 0);
            assertEquals(15, CastPlaybackSnapshot.update(next, "b", invalid, 0, 2).seconds(), 0);
        }
    }
}
