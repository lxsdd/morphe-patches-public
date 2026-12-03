/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

/** Last receiver-confirmed state; a status query during handoff must not invent a restart. */
record CastPlaybackSnapshot(String generation, double seconds, int state) {
    private static double validTime(double seconds, double fallback) {
        return Double.isFinite(seconds) && seconds >= 0 ? seconds : fallback;
    }

    static CastPlaybackSnapshot current(CastPlaybackSnapshot previous, String token,
                                        double startSeconds, int bufferingState) {
        if (previous != null && previous.generation().equals(token)) return previous;
        return new CastPlaybackSnapshot(token, validTime(startSeconds, 0), bufferingState);
    }

    static CastPlaybackSnapshot update(CastPlaybackSnapshot previous, String token,
                                       double reportedTime, double startSeconds, int state) {
        CastPlaybackSnapshot base = current(previous, token, startSeconds, state);
        return new CastPlaybackSnapshot(token, validTime(reportedTime, base.seconds()), state);
    }
}
