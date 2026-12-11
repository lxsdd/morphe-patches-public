/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

/** Terminal receipt for exactly one worker and the currently admitted playback generation. */
record CastWorkerExit(Thread owner, String generation, Failure failure) {
    enum Failure { NONE, NO_STREAMS, FAILED }

    /** Called under the lifecycle lock, before posting the terminal main-thread callback. */
    static CastWorkerExit capture(Thread finished, Thread current, String attempted,
                                  String admitted, boolean queued, Failure failure) {
        if (finished == null || finished != current || admitted == null || admitted.isEmpty()) return null;
        // A newer accepted request must not silently disappear, nor inherit the old video's
        // specific no-streams reason. No automatic LOAD after uncertain receiver ownership.
        Failure effective = queued || !admitted.equals(attempted) ? Failure.FAILED : failure;
        return new CastWorkerExit(finished, admitted, effective);
    }

    boolean matches(Thread current, String admitted) {
        return owner == current && generation.equals(admitted);
    }
}
