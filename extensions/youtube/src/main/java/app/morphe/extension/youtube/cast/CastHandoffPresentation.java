/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

/** Local presentation only, owned by one existing playback listener and lifecycle lock. */
final class CastHandoffPresentation {
    private final String generation;
    private boolean verifying;

    CastHandoffPresentation(String generation) {
        this.generation = generation;
    }

    /** Show verification once per interval, never for a superseded playback. */
    boolean enter(String admitted) {
        if (!generation.equals(admitted) || verifying) return false;
        verifying = true;
        return true;
    }

    /** Called only after a verified receiver observation is accepted by the owning listener. */
    boolean resume(String admitted) {
        if (!generation.equals(admitted) || !verifying) return false;
        verifying = false;
        return true;
    }
}
