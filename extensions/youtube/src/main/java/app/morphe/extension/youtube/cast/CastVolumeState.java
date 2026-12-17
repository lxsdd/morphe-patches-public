/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

/** Receiver-reported state only. Unknown fields never become invented confirmations. */
record CastVolumeState(double level, Boolean muted) {
    static final CastVolumeState UNKNOWN = new CastVolumeState(Double.NaN, null);

    static boolean validLevel(double level) {
        return Double.isFinite(level) && level >= 0 && level <= 1;
    }

    /** Partial status updates retain known fields on the same connection only. */
    CastVolumeState update(Object reportedLevel, Object reportedMuted) {
        double next = reportedLevel instanceof Number number ? number.doubleValue() : Double.NaN;
        return new CastVolumeState(validLevel(next) ? next : level,
                reportedMuted instanceof Boolean value ? value : muted);
    }

    boolean complete() {
        return validLevel(level) && muted != null;
    }

    int percent() {
        if (!validLevel(level)) throw new IllegalStateException("Unknown receiver volume");
        return (int) Math.round(level * 100);
    }

    /** Missing and malformed commands must never be interpreted as a request for zero volume. */
    static double commandLevel(String percent) {
        if (percent == null || percent.isBlank()) return Double.NaN;
        try {
            double level = Double.parseDouble(percent) / 100;
            return validLevel(level) ? level : Double.NaN;
        } catch (NumberFormatException ignored) {
            return Double.NaN;
        }
    }
}
