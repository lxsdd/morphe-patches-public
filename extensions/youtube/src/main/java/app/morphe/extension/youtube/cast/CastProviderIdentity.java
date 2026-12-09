/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

/** Exact provider-package policy, not a receiver or discovery identity comparison. */
public final class CastProviderIdentity {
    // Construct at runtime: the shared GmsCore patch rewrites the original full package constant.
    private static final String ORIGINAL_PLAY_SERVICES = String.join(".", "com", "google", "android", "gms");

    private CastProviderIdentity() { }

    public static boolean isOriginalPlayServices(String packageName) {
        return ORIGINAL_PLAY_SERVICES.equals(packageName);
    }
}
