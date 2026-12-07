/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import java.util.Objects;

/**
 * Identity-owned lounge bindings. The executor writes playback fields on its captured binding,
 * never on a replacement binding. Main-thread callbacks can read the volatile token and video.
 */
final class CastLoungeSessions<C, D> {
    static final class Session<C, D> {
        final C channel;
        final String deviceId;
        D device;
        boolean initialized;
        boolean ready;
        volatile String videoId = "";
        volatile String cpn = "";
        volatile String captions = "";
        double startSeconds;
        double durationSeconds;
        CastPlaybackSnapshot lastPlayback;

        Session(C channel, String deviceId) {
            this.channel = Objects.requireNonNull(channel);
            this.deviceId = Objects.requireNonNull(deviceId);
        }

        boolean matches(String video, String token) {
            return token != null && !token.isEmpty() && token.equals(cpn) && videoId.equals(video);
        }
    }

    private volatile Session<C, D> current;

    synchronized Session<C, D> bind(C channel, String deviceId) {
        Session<C, D> previous = current;
        if (previous != null && previous.channel == channel && previous.deviceId.equals(deviceId)) {
            return previous;
        }
        Session<C, D> replacement = new Session<>(channel, deviceId);
        current = replacement;
        return replacement;
    }

    Session<C, D> current() {
        return current;
    }

    Session<C, D> forChannel(Object channel) {
        Session<C, D> active = current;
        return active != null && active.channel == channel ? active : null;
    }

    /** Captions are a binding preference, retained across its videos but not across channels. */
    String captionsFor(String token) {
        Session<C, D> active = current;
        if (active == null || token == null || token.isEmpty() || !token.equals(active.cpn)) return "";
        String captions = active.captions;
        return owns(active) && token.equals(active.cpn) ? captions : "";
    }

    /** The service must re-check the currently requested playback when Android delivers START. */
    boolean requests(String video, String token) {
        Session<C, D> active = current;
        return active != null && active.matches(video, token) && owns(active)
                && active.matches(video, token);
    }

    /** Keep a finished receiver alive for the next video only within its actual binding. */
    boolean requestsToken(String token) {
        Session<C, D> active = current;
        return token != null && !token.isEmpty() && active != null
                && token.equals(active.cpn) && owns(active) && token.equals(active.cpn);
    }

    boolean owns(Session<C, D> binding) {
        return binding != null && current == binding;
    }

    synchronized boolean clear(Session<C, D> binding) {
        if (!owns(binding)) return false;
        current = null;
        return true;
    }

    static double position(String value, double fallback) {
        if (value == null || value.isBlank()) return fallback;
        try {
            double seconds = Double.parseDouble(value);
            return Double.isFinite(seconds) && seconds >= 0 ? seconds : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
