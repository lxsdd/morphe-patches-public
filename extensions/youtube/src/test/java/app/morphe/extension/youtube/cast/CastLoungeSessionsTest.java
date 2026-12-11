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
        old.begin("synthetic-video-a", "generation-a", 0);
        old.ready = true;
        var replacement = sessions.bind(b, "synthetic-route-b");
        old.begin("late-old-video", "late-old-token", 0);
        old.lastPlayback = CastPlaybackSnapshot.observe(null, "late-old-token", 0,
                "PLAYING", "", 10, 90, 1, 1000);
        assertFalse(sessions.owns(old));
        assertNull(sessions.forChannel(a));
        assertSame(replacement, sessions.forChannel(b));
        assertEquals("", replacement.request().videoId());
        assertEquals("", replacement.request().token());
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
        original.begin("video", "generation", 0);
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
        binding.begin("video", "token", 0);
        assertTrue(binding.matches("video", "token"));
        assertFalse(binding.matches("other", "token"));
        assertFalse(binding.matches("video", "other"));
        assertFalse(binding.matches("video", null));
    }

    @Test public void serviceDeliveryRechecksCurrentBindingAndPlayback() {
        var sessions = new CastLoungeSessions<Object, String>();
        assertFalse(sessions.requests("video", "a"));
        var old = sessions.bind(new Object(), "synthetic-route-a");
        old.begin("video", "a", 0);
        assertTrue(sessions.requests("video", "a"));
        assertTrue(sessions.requestsToken("a"));
        assertFalse(sessions.requests(null, "a"));
        assertFalse(sessions.requestsToken(null));
        old.begin("video", "b", 0);
        assertFalse(sessions.requests("video", "a"));
        assertFalse(sessions.requestsToken("a"));
        assertTrue(sessions.requests("video", "b"));
        var replacement = sessions.bind(new Object(), "synthetic-route-b");
        replacement.begin("video", "c", 0);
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
        old.begin("video-a", "generation-a", 0);
        assertEquals("synthetic-language", sessions.captionsFor("generation-a"));
        old.begin("video-b", "generation-b", 0);
        assertEquals("", sessions.captionsFor("generation-a"));
        assertEquals("synthetic-language", sessions.captionsFor("generation-b"));
        var replacement = sessions.bind(new Object(), "synthetic-route-b");
        replacement.begin("video-c", "generation-c", 0);
        old.captions = "late-old-caption";
        assertEquals("", sessions.captionsFor("generation-b"));
        assertEquals("", sessions.captionsFor("generation-c"));
        replacement.captions = "synthetic-new-caption";
        assertEquals("synthetic-new-caption", sessions.captionsFor("generation-c"));
        assertTrue(sessions.clear(replacement));
        assertEquals("", sessions.captionsFor("generation-c"));
    }

    @Test public void requestPublicationKeepsVideoGenerationAndPositionTogether() {
        var sessions = new CastLoungeSessions<Object, String>();
        var binding = sessions.bind(new Object(), "synthetic-route");
        binding.begin("first", "a", 10);
        var captured = binding.request();
        binding.begin("second", "b", 25);
        assertEquals("first", captured.videoId());
        assertEquals("a", captured.token());
        assertEquals(10, captured.startSeconds(), 0);
        assertFalse(sessions.requests("first", "b"));
        assertFalse(sessions.requests("second", "a"));
        assertTrue(sessions.requests("second", "b"));
        assertEquals(25, binding.request().startSeconds(), 0);
        assertNotSame(captured, binding.request());
    }

    @Test public void sameVideoMayReplayOnlyAfterItsOwnConfirmedEnd() {
        var sessions = new CastLoungeSessions<Object, String>();
        var binding = sessions.bind(new Object(), "synthetic-route");
        binding.begin("video", "a", 0);
        assertFalse(binding.acceptsVideo("video"));
        assertTrue(binding.acceptsVideo("other"));
        assertFalse(binding.acceptsVideo(null));
        assertFalse(binding.acceptsVideo(""));
        binding.lastPlayback = CastPlaybackSnapshot.observe(null, "old", 0,
                "IDLE", "FINISHED", 100, 100, 1, 1000);
        assertFalse(binding.acceptsVideo("video"));
        binding.lastPlayback = CastPlaybackSnapshot.observe(null, "a", 0,
                "PAUSED", "", 50, 100, 1, 2000);
        assertFalse(binding.acceptsVideo("video"));
        binding.lastPlayback = CastPlaybackSnapshot.observe(null, "a", 0,
                "IDLE", "FINISHED", 100, 100, 1, 3000);
        assertTrue(binding.acceptsVideo("video"));
        binding.begin("video", "b", 0);
        assertNull(binding.lastPlayback);
        assertFalse(binding.acceptsVideo("video"));
        assertFalse(sessions.requests("video", "a"));
        assertTrue(sessions.requests("video", "b"));
    }

    @Test public void explicitPlaylistMetadataDoesNotReplacePlaybackOrPosition() {
        var sessions = new CastLoungeSessions<Object, String>();
        var binding = sessions.bind(new Object(), "synthetic-route");
        binding.begin("video-a", "generation-a", 12, "synthetic-list-a");
        var request = binding.request();
        binding.lastPlayback = CastPlaybackSnapshot.observe(null, "generation-a", 12,
                "PLAYING", "", 25, 100, 1, 1000);
        var snapshot = binding.lastPlayback;
        assertFalse(binding.acceptsVideo("video-a"));
        assertEquals("synthetic-list-a", binding.playlistId());
        binding.updatePlaylist("video-a", "synthetic-list-b");
        assertEquals("synthetic-list-b", binding.playlistId());
        assertSame(request, binding.request());
        assertSame(snapshot, binding.lastPlayback);
        assertTrue(sessions.requests("video-a", "generation-a"));
        binding.updatePlaylist("video-a", null);
        binding.updatePlaylist("video-b", "foreign-list");
        binding.updatePlaylist(null, "foreign-list");
        binding.updatePlaylist("", "foreign-list");
        assertEquals("synthetic-list-b", binding.playlistId());
        binding.updatePlaylist("video-a", "");
        assertEquals("", binding.playlistId());
        assertSame(request, binding.request());
    }

    @Test public void playlistMetadataIsNotInferredAcrossVideosOrBindings() {
        var sessions = new CastLoungeSessions<Object, String>();
        var binding = sessions.bind(new Object(), "synthetic-route-a");
        binding.begin("video-a", "generation-a", 0, "synthetic-list-a");
        binding.begin("video-a", "generation-b", 0);
        assertEquals("synthetic-list-a", binding.playlistId());
        binding.begin("video-b", "generation-c", 0);
        assertEquals("", binding.playlistId());
        binding.begin("video-c", "generation-d", 0, "synthetic-list-c");
        assertEquals("synthetic-list-c", binding.playlistId());
        try {
            binding.begin("", "generation-e", 0, "invalid-list");
            fail("Invalid playback accepted");
        } catch (IllegalArgumentException expected) {
            assertEquals("synthetic-list-c", binding.playlistId());
        }
        var replacement = sessions.bind(new Object(), "synthetic-route-b");
        assertEquals("", replacement.playlistId());
        binding.updatePlaylist("video-c", "late-list");
        assertEquals("", replacement.playlistId());
        assertFalse(sessions.owns(binding));
    }

    @Test public void repeatedEndObservationsDoNotEmitAnotherStateTransition() {
        var sessions = new CastLoungeSessions<Object, String>();
        var binding = sessions.bind(new Object(), "synthetic-route");
        binding.begin("video-a", "generation-a", 0);
        var playing = CastPlaybackSnapshot.observe(null, "generation-a", 0,
                "PLAYING", "", 90, 100, 1, 1000);
        assertTrue(binding.recordObservation("video-a", playing));
        var end = CastPlaybackSnapshot.observe(playing, "generation-a", 0,
                "IDLE", "FINISHED", 100, 100, 1, 2000);
        assertTrue(binding.recordObservation("video-a", end));
        assertTrue(binding.acceptsVideo("video-a"));
        var repeated = CastPlaybackSnapshot.observe(end, "generation-a", 0,
                "IDLE", "FINISHED", 100, 101, 1, 3000);
        assertFalse(binding.recordObservation("video-a", repeated));
        assertSame(repeated, binding.lastPlayback); // Retain corrected duration for queries.
        var partial = CastPlaybackSnapshot.observe(repeated, "generation-a", 0,
                null, "", Double.NaN, Double.NaN, Double.NaN, 4000);
        assertFalse(binding.recordObservation("video-a", partial));
        assertTrue(binding.acceptsVideo("video-a"));
        assertTrue(binding.recordObservation("video-a", playing)); // Actual resumed state.
        assertFalse(binding.acceptsVideo("video-a"));
        assertTrue(binding.recordObservation("video-a", end));
    }

    @Test public void terminalDeduplicationCannotLeakIntoNextRequest() {
        var sessions = new CastLoungeSessions<Object, String>();
        var binding = sessions.bind(new Object(), "synthetic-route");
        binding.begin("video-a", "generation-a", 0);
        var oldEnd = CastPlaybackSnapshot.observe(null, "generation-a", 0,
                "IDLE", "FINISHED", 100, 100, 1, 1000);
        assertTrue(binding.recordObservation("video-a", oldEnd));
        binding.begin("video-a", "generation-b", 0);
        assertFalse(binding.recordObservation("video-a", oldEnd));
        assertNull(binding.lastPlayback);
        var newEnd = CastPlaybackSnapshot.observe(null, "generation-b", 0,
                "IDLE", "FINISHED", 100, 100, 1, 2000);
        assertFalse(binding.recordObservation("foreign-video", newEnd));
        assertFalse(binding.recordObservation("video-a", null));
        var stopped = CastPlaybackSnapshot.observe(null, "generation-b", 0,
                "IDLE", "CANCELLED", 0, 100, 1, 2000);
        assertFalse(binding.recordObservation("video-a", stopped));
        assertNull(binding.lastPlayback);
        assertTrue(binding.recordObservation("video-a", newEnd));
        assertFalse(binding.recordObservation("video-a", newEnd));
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
