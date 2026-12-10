/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import org.junit.Test;
import static org.junit.Assert.*;

public class CastHandoffPresentationTest {
    @Test public void verificationAndRestorationAreEachPublishedOnce() {
        var state = new CastHandoffPresentation("generation");
        assertFalse(state.resume("generation"));
        assertTrue(state.enter("generation"));
        assertFalse(state.enter("generation"));
        assertTrue(state.resume("generation"));
        assertFalse(state.resume("generation"));
    }

    @Test public void staleAndClearedGenerationCannotEnterOrRestore() {
        var state = new CastHandoffPresentation("original");
        assertFalse(state.enter(null));
        assertFalse(state.enter("successor"));
        assertTrue(state.enter("original"));
        assertFalse(state.resume("successor"));
        assertFalse(state.resume(null));
        assertTrue(state.resume("original"));
    }

    @Test public void consecutiveGroupChangesCanRepeatVerificationWithoutReplacingPlayback() {
        var state = new CastHandoffPresentation("same-playback");
        for (int i = 0; i < 10; i++) {
            assertTrue(state.enter("same-playback"));
            assertFalse(state.enter("same-playback"));
            assertTrue(state.resume("same-playback"));
        }
    }
}
