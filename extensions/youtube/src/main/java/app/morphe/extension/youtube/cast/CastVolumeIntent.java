/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

/**
 * An absolute user target follows the verified playback; a relative target is bound to the
 * exact receiver connection whose level it used. The existing playback mailbox holds at most one.
 */
record CastVolumeIntent<T>(double level, T endpoint) {
    CastVolumeIntent {
        if (!CastVolumeState.validLevel(level)) throw new IllegalArgumentException("Invalid volume target");
    }

    static <T> CastVolumeIntent<T> absolute(double level) {
        return new CastVolumeIntent<>(level, null);
    }

    boolean appliesTo(T current) {
        return current != null && (endpoint == null || endpoint == current);
    }

    static <T> CastVolumeIntent<T> relative(T current, double confirmed, int direction, int steps,
                                           CastVolumeIntent<T> pending) {
        if (current == null || !CastVolumeState.validLevel(confirmed)
                || (direction != -1 && direction != 1) || steps < 1) return null;
        double base = pending != null && pending.appliesTo(current) ? pending.level() : confirmed;
        long adjusted = Math.round(base * steps) + direction;
        return new CastVolumeIntent<>((double) Math.max(0, Math.min(steps, adjusted)) / steps, current);
    }
}
