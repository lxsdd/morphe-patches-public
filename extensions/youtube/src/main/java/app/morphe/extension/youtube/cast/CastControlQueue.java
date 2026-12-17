/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import java.util.LinkedHashMap;
import java.util.Objects;

/**
 * Bounded latest-value mailbox for one explicit playback generation. The caller serializes access
 * with the session lifecycle lock. A transport handoff never changes the playback generation.
 * Poll removes a value before the network write, so an uncertain write is never blindly replayed.
 */
final class CastControlQueue<T> {
    enum Kind { PLAYBACK, SEEK, VOLUME, CAPTIONS, STATUS }

    private final LinkedHashMap<Kind, T> pending = new LinkedHashMap<>();
    private String generation;

    /** A repeated start of the same generation neither reloads nor clears its pending commands. */
    boolean begin(String token) {
        if (token == null || token.isEmpty()) throw new IllegalArgumentException("Invalid playback generation");
        if (token.equals(generation)) return false;
        generation = token;
        pending.clear();
        return true;
    }

    /** Unscoped or stale Android actions have no authority over the active playback. */
    boolean matches(String token) {
        return generation != null && generation.equals(token);
    }

    boolean offer(String token, Kind kind, T value) {
        if (!matches(token)) return false;
        Objects.requireNonNull(kind);
        Objects.requireNonNull(value);
        // Preserve the relative order of the latest surviving intentions across kinds.
        pending.remove(kind);
        pending.put(kind, value);
        return true;
    }

    /** Read one pending target without consuming it or changing its position in the mailbox. */
    T peek(String token, Kind kind) {
        return matches(token) ? pending.get(kind) : null;
    }

    T poll(String token) {
        if (!matches(token) || pending.isEmpty()) return null;
        var entries = pending.entrySet().iterator();
        T value = entries.next().getValue();
        entries.remove();
        return value;
    }

    /** Current explicit playback request, including initial load and pending next video. */
    String generation() {
        return generation;
    }

    void clear() {
        generation = null;
        pending.clear();
    }
}
