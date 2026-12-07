/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import java.util.Objects;

/**
 * Identity-owned lounge bindings. The executor writes playback fields on its captured binding,
 * never on a replacement binding. Main-thread callbacks read one immutable playback request.
 */
final class CastLoungeSessions<C, D> {
    record Request(String videoId, String token, double startSeconds) {
        static final Request EMPTY = new Request("", "", 0);

        boolean matches(String video, String generation) {
            return matchesToken(generation) && videoId.equals(video);
        }

        boolean matchesToken(String generation) {
            return generation != null && !generation.isEmpty() && token.equals(generation);
        }
    }

    static final class Session<C, D> {
        final C channel;
        final String deviceId;
        D device;
        boolean initialized;
        boolean ready;
        private volatile Request request = Request.EMPTY;
        volatile String captions = "";
        CastPlaybackSnapshot lastPlayback;
        // Lounge executor only: opaque metadata supplied by the owning channel.
        private String playlistId = "";

        Session(C channel, String deviceId) {
            this.channel = Objects.requireNonNull(channel);
            this.deviceId = Objects.requireNonNull(deviceId);
        }

        Request request() {
            return request;
        }

        void begin(String video, String token, double start) {
            begin(video, token, start, null);
        }

        void begin(String video, String token, double start, String list) {
            if (video == null || video.isEmpty() || token == null || token.isEmpty()) {
                throw new IllegalArgumentException("Invalid playback request");
            }
            // Never infer that a different video belongs to the previous playlist.
            if (!request.videoId().equals(video)) playlistId = "";
            if (list != null) playlistId = list;
            lastPlayback = null;
            request = new Request(video, token, start);
        }

        String playlistId() {
            return playlistId;
        }

        /** Metadata-only update must not invalidate an already queued service START. */
        void updatePlaylist(String video, String list) {
            if (list != null && video != null && !video.isEmpty()
                    && request.videoId().equals(video)) {
                playlistId = list;
            }
        }

        /**
         * Store an observation of this exact request on the lounge executor.
         * Repeated terminal snapshots (including partial status after FINISHED) are not
         * a second end transition. Explicit nonterminal observations can resume playback.
         */
        boolean recordObservation(String video, CastPlaybackSnapshot snapshot) {
            if (snapshot == null || !request.matches(video, snapshot.generation())
                    || snapshot.state() == CastPlaybackSnapshot.State.STOPPED) return false;
            boolean repeatedEnd = lastPlayback != null
                    && request.matchesToken(lastPlayback.generation())
                    && lastPlayback.state() == CastPlaybackSnapshot.State.ENDED
                    && snapshot.state() == CastPlaybackSnapshot.State.ENDED;
            lastPlayback = snapshot;
            return !repeatedEnd;
        }

        boolean acceptsVideo(String video) {
            Request active = request;
            return video != null && !video.isEmpty() && (!active.videoId().equals(video)
                    || (lastPlayback != null && active.matchesToken(lastPlayback.generation())
                    && lastPlayback.state() == CastPlaybackSnapshot.State.ENDED));
        }

        boolean matches(String video, String token) {
            return request.matches(video, token);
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
        if (active == null) return "";
        Request request = active.request();
        if (!request.matchesToken(token)) return "";
        String captions = active.captions;
        return owns(active) && active.request() == request ? captions : "";
    }

    /** The service must re-check the currently requested playback when Android delivers START. */
    boolean requests(String video, String token) {
        Session<C, D> active = current;
        if (active == null) return false;
        Request request = active.request();
        return request.matches(video, token) && owns(active) && active.request() == request;
    }

    /** Keep a finished receiver alive for the next video only within its actual binding. */
    boolean requestsToken(String token) {
        Session<C, D> active = current;
        if (active == null) return false;
        Request request = active.request();
        return request.matchesToken(token) && owns(active) && active.request() == request;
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
