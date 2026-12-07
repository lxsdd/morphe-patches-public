/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import org.junit.Test;
import static org.junit.Assert.*;

public class CastLoungeSessionsTest {
    @Test public void delayedWorkCannotMutateReplacementPlayback() {
        var sessions = new CastLoungeSessions<Object, String>();
        Object a = new Object(), b = new Object();
        var old = sessions.bind(a, "synthetic-route-a");
        old.device = "synthetic-device-a";
        old.videoId = "synthetic-video-a";
        old.cpn = "generation-a";
        old.ready = true;
        var replacement = sessions.bind(b, "synthetic-route-b");
        old.videoId = "late-old-video";
        old.cpn = "late-old-token";
        old.lastPlayback = CastPlaybackSnapshot.observe(null, "late-old-token", 0,
                "PLAYING", "", 10, 90, 1, 1000);
        assertFalse(sessions.owns(old));
        assertNull(sessions.forChannel(a));
        assertSame(replacement, sessions.forChannel(b));
        assertEquals("", replacement.videoId);
        assertEquals("", replacement.cpn);
        assertNull(replacement.device);
        assertNull(replacement.lastPlayback);
        assertFalse(replacement.ready);
        assertFalse(sessions.clear(old));
        assertSame(replacement, sessions.current());
    }

    @Test public void sameExactBindingIsIdempotentButRouteChangeIsNot() {
        var sessions = new CastLoungeSessions<Object, String>();
        Object channel = new Object();
        var original = sessions.bind(channel, "synthetic-route-a");
        original.initialized = true;
        original.videoId = "video";
        original.cpn = "generation";
        assertSame(original, sessions.bind(channel, "synthetic-route-a"));
        var changed = sessions.bind(channel, "synthetic-route-b");
        assertNotSame(original, changed);
        assertFalse(changed.initialized);
        assertFalse(changed.matches("video", "generation"));
        assertFalse(sessions.clear(original));
        assertTrue(sessions.clear(changed));
        assertNull(sessions.current());
        assertNull(sessions.forChannel(null));
    }

    @Test public void videoAndTokenAreBothRequired() {
        var sessions = new CastLoungeSessions<Object, String>();
        var binding = sessions.bind(new Object(), "synthetic");
        assertFalse(binding.matches("", ""));
        binding.videoId = "video";
        binding.cpn = "token";
        assertTrue(binding.matches("video", "token"));
        assertFalse(binding.matches("other", "token"));
        assertFalse(binding.matches("video", "other"));
        assertFalse(binding.matches("video", null));
    }

    @Test public void serviceDeliveryRechecksCurrentBindingAndPlayback() {
        var sessions = new CastLoungeSessions<Object, String>();
        assertFalse(sessions.requests("video", "a"));
        var old = sessions.bind(new Object(), "synthetic-route-a");
        old.videoId = "video";
        old.cpn = "a";
        assertTrue(sessions.requests("video", "a"));
        assertTrue(sessions.requestsToken("a"));
        assertFalse(sessions.requests(null, "a"));
        assertFalse(sessions.requestsToken(null));
        old.cpn = "b";
        assertFalse(sessions.requests("video", "a"));
        assertFalse(sessions.requestsToken("a"));
        assertTrue(sessions.requests("video", "b"));
        var replacement = sessions.bind(new Object(), "synthetic-route-b");
        replacement.videoId = "video";
        replacement.cpn = "c";
        assertFalse(sessions.requests("video", "b"));
        assertFalse(sessions.requestsToken("b"));
        assertTrue(sessions.requests("video", "c"));
        assertFalse(sessions.requests("other", "c"));
        assertTrue(sessions.clear(replacement));
        assertFalse(sessions.requestsToken("c"));
        assertFalse(sessions.requests("video", "c"));
    }

    @Test public void malformedSeekDoesNotBecomeAZeroSeek() {
        for (String invalid : new String[]{null, "", " ", "bad", "-1", "NaN", "Infinity", "-Infinity"}) {
            assertTrue(Double.isNaN(CastLoungeSessions.position(invalid, Double.NaN)));
            assertEquals(0, CastLoungeSessions.position(invalid, 0), 0);
        }
        assertEquals(0, CastLoungeSessions.position("0", Double.NaN), 0);
        assertEquals(123.25, CastLoungeSessions.position("123.25", Double.NaN), 0);
    }

    @Test public void captionPreferenceFollowsOnlyTheOwningBindingAndPlayback() {
        var sessions = new CastLoungeSessions<Object, String>();
        var old = sessions.bind(new Object(), "synthetic-route-a");
        old.captions = "synthetic-language";
        old.cpn = "generation-a";
        assertEquals("synthetic-language", sessions.captionsFor("generation-a"));
        old.cpn = "generation-b";
        assertEquals("", sessions.captionsFor("generation-a"));
        assertEquals("synthetic-language", sessions.captionsFor("generation-b"));
        var replacement = sessions.bind(new Object(), "synthetic-route-b");
        replacement.cpn = "generation-c";
        old.captions = "late-old-caption";
        assertEquals("", sessions.captionsFor("generation-b"));
        assertEquals("", sessions.captionsFor("generation-c"));
        replacement.captions = "synthetic-new-caption";
        assertEquals("synthetic-new-caption", sessions.captionsFor("generation-c"));
        assertTrue(sessions.clear(replacement));
        assertEquals("", sessions.captionsFor("generation-c"));
    }

    @Test public void endReceiptTracksPendingPlaybackAndClearsOnClose() {
        var queue = new CastControlQueue<String>();
        assertNull(queue.generation());
        assertTrue(queue.begin("old"));
        assertTrue(queue.begin("new"));
        assertEquals("new", queue.generation());
        assertFalse(queue.begin("new"));
        queue.clear();
        assertNull(queue.generation());
    }
}
