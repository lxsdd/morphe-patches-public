/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import org.junit.Test;
import static org.junit.Assert.*;

public class CastResolveBatchTest {
    @Test public void deadServiceDoesNotBlockOtherResolution() {
        var batch = new CastResolveBatch<String,String>(2, 3);
        assertTrue(batch.offer("dead","old"));
        assertTrue(batch.offer("live","new"));
        var dead = batch.poll();
        var live = batch.poll();
        assertEquals("dead", dead.key());
        assertEquals("live", live.key());
        assertTrue(batch.offer("next","value"));
        assertNull(batch.poll());
        assertTrue(batch.finish(live));
        assertEquals("next", batch.poll().key());
        assertTrue(batch.active(dead));
    }

    @Test public void duplicatesAndLateCallbacksCannotConsumeAnotherSlot() {
        var batch = new CastResolveBatch<String,String>(1,2);
        assertTrue(batch.offer("service","old"));
        assertTrue(batch.offer("service","latest"));
        var first = batch.poll();
        assertEquals("latest", first.value());
        assertFalse(batch.offer("service","duplicate"));
        assertTrue(batch.finish(first));
        assertTrue(batch.offer("service","moved"));
        var second = batch.poll();
        assertFalse(batch.active(first));
        assertFalse(batch.finish(first));
        assertTrue(batch.active(second));
        assertEquals("moved",second.value());
    }

    @Test public void boundedQueueAndCancellationRejectStaleUpdates() {
        var batch = new CastResolveBatch<String,String>(1,2);
        batch.offer("one","1");
        var one = batch.poll();
        assertTrue(batch.offer("two","2"));
        assertTrue(batch.offer("three","3"));
        assertFalse(batch.offer("four","4"));
        assertTrue(batch.offer("two","new"));
        batch.stop();
        assertFalse(batch.active(one));
        assertFalse(batch.finish(one));
        assertFalse(batch.offer("five","5"));
        assertNull(batch.poll());
    }
}
