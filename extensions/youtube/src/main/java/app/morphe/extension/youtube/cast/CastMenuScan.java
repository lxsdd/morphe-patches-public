/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

/** Main-thread evidence for conservative expiry of menu routes, never session authentication. */
final class CastMenuScan {
    private static final long MIN_SCAN_MILLIS = 10_000;
    private long startedAt = -1;
    private boolean failed;
    private boolean resolved;

    void started(long now) {
        if (startedAt < 0 && now >= 0) startedAt = now;
    }

    void incomplete() {
        failed = true;
    }

    void resolved() {
        resolved = true;
    }

    /** Time alone is not evidence that previously visible receivers have disappeared. */
    boolean canPrune(long now, boolean pending) {
        return startedAt >= 0 && now >= startedAt && now - startedAt >= MIN_SCAN_MILLIS
                && !failed && resolved && !pending;
    }
}
