/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

/** Navigation only. Never accept a server URL, credentials, query, or service-call URI. */
final class CastDashboardLink {
    private static final String NAVIGATE = "homeassistant://navigate";

    private CastDashboardLink() { }

    /**
     * The user configures the relative dashboard/view path from their own installation.
     * Limit the supported subset to literal slug segments; do not decode or normalize input.
     * Blank or invalid input disables the optional shortcut.
     */
    static String uri(String path) {
        if (path == null || path.length() > 200
                || !path.matches("/[A-Za-z0-9_-]+(?:/[A-Za-z0-9_-]+){1,2}")) return null;
        return NAVIGATE + path;
    }
}
