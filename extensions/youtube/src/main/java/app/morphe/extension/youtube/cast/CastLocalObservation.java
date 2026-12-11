/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

/**
 * On-demand local diagnostic only: no endpoint identifiers, no network probe and no authority
 * to infer group membership or authorize an external grouping operation.
 */
enum CastLocalObservation {
    NO_WORKER, HANDOFF_VERIFYING, NEXT_VIDEO_PENDING, NOT_CONTROLLABLE,
    CONTROLLABLE_ORIGINAL_PORT, CONTROLLABLE_CHANGED_PORT;

    static CastLocalObservation classify(boolean workerAlive, boolean verifying, boolean next,
                                         boolean serverOpen, boolean sessionReady, boolean controllable,
                                         int originalPort, int currentPort) {
        if (!workerAlive) return NO_WORKER;
        if (verifying) return HANDOFF_VERIFYING;
        if (next) return NEXT_VIDEO_PENDING;
        if (!serverOpen || !sessionReady || !controllable
                || originalPort < 1 || originalPort > 65535
                || currentPort < 1 || currentPort > 65535) return NOT_CONTROLLABLE;
        return originalPort == currentPort ? CONTROLLABLE_ORIGINAL_PORT : CONTROLLABLE_CHANGED_PORT;
    }
}
