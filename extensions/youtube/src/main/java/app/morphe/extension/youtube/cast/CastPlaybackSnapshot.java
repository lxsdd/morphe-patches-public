/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

/** One receiver observation for both Android and lounge. No new transport or session authority. */
record CastPlaybackSnapshot(String generation, double seconds, double durationSeconds,
                            State state, float rate, long positionAtMillis) {
    enum State {
        BUFFERING, PLAYING, PAUSED, ENDED, STOPPED;

        static State fromWire(String value, String idleReason, State previous) {
            if (value == null) return previous;
            return switch (value) {
                case "PLAYING" -> PLAYING;
                case "PAUSED" -> PAUSED;
                case "BUFFERING", "LOADING" -> BUFFERING;
                case "IDLE" -> {
                    State terminal = terminalState(value, idleReason);
                    yield terminal == null ? previous : terminal;
                }
                default -> previous; // A partial/unknown status must not invent a state transition.
            };
        }

        /** An incomplete IDLE row is not a confirmed terminal reason. */
        static State terminalState(String value, String idleReason) {
            if (!"IDLE".equals(value) || idleReason == null) return null;
            return switch (idleReason) {
                case "FINISHED" -> ENDED;
                case "CANCELLED", "INTERRUPTED", "ERROR" -> STOPPED;
                default -> null;
            };
        }

        boolean terminal() {
            return this == ENDED || this == STOPPED;
        }

        int loungeState() {
            return switch (this) {
                case ENDED, STOPPED -> 0;
                case PLAYING -> 1;
                case PAUSED -> 2;
                case BUFFERING -> 3;
            };
        }
    }

    private static boolean validTime(double seconds) {
        return Double.isFinite(seconds) && seconds >= 0 && seconds < Long.MAX_VALUE / 1000.0;
    }

    static long millis(double seconds) {
        return validTime(seconds) ? Math.round(seconds * 1000) : -1;
    }

    static CastPlaybackSnapshot initial(String token, double start, long now) {
        return new CastPlaybackSnapshot(token, validTime(start) ? start : 0, -1,
                State.BUFFERING, 1, now);
    }

    static CastPlaybackSnapshot current(CastPlaybackSnapshot previous, String token,
                                        double start, long now) {
        return previous != null && previous.generation().equals(token)
                ? previous : initial(token, start, now);
    }

    static CastPlaybackSnapshot observe(CastPlaybackSnapshot previous, String token, double start,
                                         String wireState, String idleReason, double reportedTime,
                                         double duration, double reportedRate, long now) {
        CastPlaybackSnapshot base = current(previous, token, start, now);
        State state = State.fromWire(wireState, idleReason, base.state());
        float candidateRate = (float) reportedRate;
        float rate = Float.isFinite(candidateRate) && candidateRate > 0 ? candidateRate : base.rate();
        boolean positionReported = validTime(reportedTime);
        double seconds = positionReported ? reportedTime : base.seconds();
        double length = validTime(duration) ? duration : base.durationSeconds();
        // Keep Android's elapsed-time anchor on repeated partial status messages.
        // On a state/rate change, use the last observed position, not a fabricated seek.
        long anchor = positionReported || state != base.state() || rate != base.rate()
                ? now : base.positionAtMillis();
        return new CastPlaybackSnapshot(token, seconds, length, state, rate, anchor);
    }
}
