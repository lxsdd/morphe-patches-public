/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import org.junit.Test;
import static org.junit.Assert.*;

public class CastVolumeIntentTest {
    @Test public void relativeRequiresKnownLevelAndCurrentEndpoint() {
        Object current = new Object();
        assertNull(CastVolumeIntent.relative(null, .5, 1, 20, null));
        for (double invalid : new double[]{Double.NaN, Double.POSITIVE_INFINITY, -.1, 1.1}) {
            assertNull(CastVolumeIntent.relative(current, invalid, 1, 20, null));
        }
        assertNull(CastVolumeIntent.relative(current, .5, 0, 20, null));
        assertNull(CastVolumeIntent.relative(current, .5, 2, 20, null));
        assertNull(CastVolumeIntent.relative(current, .5, 1, 0, null));
    }

    @Test public void relativeTargetsClampAndAccumulateOnlyPendingIntents() {
        Object current = new Object();
        var first = CastVolumeIntent.relative(current, .5, 1, 20, null);
        assertEquals(.55, first.level(), .00001);
        var second = CastVolumeIntent.relative(current, .5, 1, 20, first);
        assertEquals(.6, second.level(), .00001);
        assertEquals(.65, CastVolumeIntent.relative(current, .1, 1, 20, second).level(), .00001);
        assertEquals(1, CastVolumeIntent.relative(current, 1, 1, 20, null).level(), 0);
        assertEquals(0, CastVolumeIntent.relative(current, 0, -1, 20, null).level(), 0);
    }

    @Test public void handoffNeverReplaysRelativeTargetOnNewReceiver() {
        Object before = new Object(), after = new Object();
        var old = CastVolumeIntent.relative(before, .8, 1, 20, null);
        assertTrue(old.appliesTo(before));
        assertFalse(old.appliesTo(after));
        assertFalse(old.appliesTo(null));
        assertEquals(.25, CastVolumeIntent.relative(after, .2, 1, 20, old).level(), .00001);
        var absolute = CastVolumeIntent.<Object>absolute(.4);
        assertTrue(absolute.appliesTo(before));
        assertTrue(absolute.appliesTo(after));
        assertEquals(.45, CastVolumeIntent.relative(after, .2, 1, 20, absolute).level(), .00001);
        assertNull(CastVolumeIntent.relative(after, Double.NaN, 1, 20, absolute));
    }

    @Test public void mailboxDoesNotConsumeOrReplayOldEndpointVolume() {
        Object first = new Object(), second = new Object();
        CastControlQueue<CastVolumeIntent<Object>> queue = new CastControlQueue<>();
        queue.begin("playback-a");
        var relative = CastVolumeIntent.relative(first, .5, 1, 20, null);
        queue.offer("playback-a", CastControlQueue.Kind.VOLUME, relative);
        assertSame(relative, queue.peek("playback-a", CastControlQueue.Kind.VOLUME));
        assertNull(queue.peek("old-playback", CastControlQueue.Kind.VOLUME));
        assertFalse(queue.poll("playback-a").appliesTo(second));
        assertNull(queue.peek("playback-a", CastControlQueue.Kind.VOLUME));
        queue.offer("playback-a", CastControlQueue.Kind.VOLUME, CastVolumeIntent.absolute(.7));
        queue.begin("playback-b");
        assertNull(queue.peek("playback-b", CastControlQueue.Kind.VOLUME));
        assertNull(queue.poll("playback-b"));
    }
}
