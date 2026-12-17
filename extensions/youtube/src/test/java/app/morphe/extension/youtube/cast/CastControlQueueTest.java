/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import org.junit.Test;
import static org.junit.Assert.*;

public class CastControlQueueTest {
    @Test public void latestValuesSurviveHandoffInRelativeOrder() {
        CastControlQueue<String> q = new CastControlQueue<>();
        assertTrue(q.begin("generation-a"));
        assertTrue(q.offer("generation-a", CastControlQueue.Kind.PLAYBACK, "pause"));
        q.offer("generation-a", CastControlQueue.Kind.SEEK, "seek-10");
        q.offer("generation-a", CastControlQueue.Kind.VOLUME, "volume-20");
        q.offer("generation-a", CastControlQueue.Kind.SEEK, "seek-30");
        q.offer("generation-a", CastControlQueue.Kind.PLAYBACK, "play");
        q.offer("generation-a", CastControlQueue.Kind.CAPTIONS, "captions-off");
        assertFalse(q.begin("generation-a"));
        assertEquals("volume-20", q.poll("generation-a"));
        assertEquals("seek-30", q.poll("generation-a"));
        assertEquals("play", q.poll("generation-a"));
        assertEquals("captions-off", q.poll("generation-a"));
        assertNull(q.poll("generation-a"));
    }

    @Test public void oldPlaybackCannotDrainOrOverwriteNewGeneration() {
        CastControlQueue<String> q = new CastControlQueue<>();
        q.begin("a-first");
        q.offer("a-first", CastControlQueue.Kind.SEEK, "old-seek");
        q.begin("b");
        assertNull(q.poll("a-first"));
        assertFalse(q.offer("a-first", CastControlQueue.Kind.PLAYBACK, "stale"));
        q.offer("b", CastControlQueue.Kind.PLAYBACK, "pause-b");
        q.begin("a-again");
        assertNull(q.poll("b"));
        assertFalse(q.offer("a-first", CastControlQueue.Kind.SEEK, "stale-a"));
        assertNull(q.poll("a-again"));
        assertTrue(q.offer("a-again", CastControlQueue.Kind.PLAYBACK, "play-a"));
        assertNull(q.poll("a-first"));
        assertEquals("play-a", q.poll("a-again"));
    }

    @Test public void attemptedWriteIsNotReplayedButUnattemptedCommandsRemain() {
        CastControlQueue<String> q = new CastControlQueue<>();
        q.begin("a");
        q.offer("a", CastControlQueue.Kind.SEEK, "uncertain-write");
        q.offer("a", CastControlQueue.Kind.PLAYBACK, "not-attempted");
        assertEquals("uncertain-write", q.poll("a"));
        // Simulate transport loss immediately after the first poll.
        assertFalse(q.begin("a"));
        assertEquals("not-attempted", q.poll("a"));
        assertNull(q.poll("a"));
    }

    @Test public void peekPreservesOrderAndGenerationFence() {
        CastControlQueue<String> q = new CastControlQueue<>();
        q.begin("a");
        q.offer("a", CastControlQueue.Kind.SEEK, "seek");
        q.offer("a", CastControlQueue.Kind.VOLUME, "volume");
        assertEquals("volume", q.peek("a", CastControlQueue.Kind.VOLUME));
        assertNull(q.peek("stale", CastControlQueue.Kind.VOLUME));
        assertEquals("seek", q.poll("a"));
        assertEquals("volume", q.poll("a"));
        assertNull(q.peek("a", CastControlQueue.Kind.VOLUME));
        q.clear();
        assertNull(q.peek("a", CastControlQueue.Kind.VOLUME));
    }

    @Test public void androidActionsRequireExactCurrentGenerationEvenDuringPreparation() {
        CastControlQueue<String> q = new CastControlQueue<>();
        assertFalse(q.matches(null));
        assertFalse(q.matches(""));
        q.begin("old-notification");
        assertTrue(q.matches("old-notification"));
        assertTrue(q.offer("old-notification", CastControlQueue.Kind.PLAYBACK, "pause-during-load"));
        assertFalse(q.begin("old-notification"));
        assertEquals("pause-during-load", q.poll("old-notification"));
        q.begin("new-notification");
        assertFalse(q.matches(null));
        assertFalse(q.matches("old-notification"));
        assertFalse(q.offer("old-notification", CastControlQueue.Kind.PLAYBACK, "stale"));
        assertTrue(q.matches("new-notification"));
        assertTrue(q.offer("new-notification", CastControlQueue.Kind.PLAYBACK, "play"));
        assertEquals("play", q.poll("new-notification"));
        q.clear();
        assertFalse(q.matches("new-notification"));
    }

    @Test public void statusRefreshesCoalesceWithoutCrossingPlaybackGenerations() {
        CastControlQueue<String> q = new CastControlQueue<>();
        q.begin("a");
        for (int i = 0; i < 1000; i++) q.offer("a", CastControlQueue.Kind.STATUS, "refresh");
        q.offer("a", CastControlQueue.Kind.SEEK, "seek");
        q.offer("a", CastControlQueue.Kind.STATUS, "refresh-after-seek");
        assertEquals("seek", q.poll("a"));
        assertEquals("refresh-after-seek", q.poll("a"));
        assertNull(q.poll("a"));
        q.offer("a", CastControlQueue.Kind.STATUS, "obsolete");
        q.begin("b");
        assertFalse(q.offer("a", CastControlQueue.Kind.STATUS, "stale"));
        assertNull(q.poll("b"));
        assertTrue(q.offer("b", CastControlQueue.Kind.STATUS, "current"));
        assertEquals("current", q.poll("b"));
        q.clear();
        assertNull(q.poll("b"));
    }

    @Test public void mailboxIsBoundedAndCloseCancelsPendingValues() {
        CastControlQueue<Integer> q = new CastControlQueue<>();
        assertFalse(q.offer("a", CastControlQueue.Kind.SEEK, 1));
        q.begin("a");
        for (int i = 0; i < 10000; i++) q.offer("a", CastControlQueue.Kind.SEEK, i);
        assertEquals(Integer.valueOf(9999), q.poll("a"));
        assertNull(q.poll("a"));
        q.offer("a", CastControlQueue.Kind.VOLUME, 20);
        q.clear();
        assertNull(q.poll("a"));
        assertFalse(q.offer("a", CastControlQueue.Kind.VOLUME, 30));
    }
}
