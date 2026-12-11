/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import java.net.InetAddress;
import java.net.Inet6Address;
import java.util.List;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** Bounded, read-only reattachment policy. Discovery is a hint, never proof of ownership. */
final class CastHandoff {
    static final long WINDOW_NANOS = TimeUnit.SECONDS.toNanos(8);
    static final long ATTEMPT_NANOS = TimeUnit.SECONDS.toNanos(2);
    private static final long RETRY_NANOS = TimeUnit.MILLISECONDS.toNanos(1500);
    private static final int MAX_ENDPOINTS = 8;
    private static final int MAX_ATTEMPTS = 4;

    /** Fixed diagnostic codes only; never include host, certificate, URL or session identifiers. */
    enum Rejection {
        IDENTITY_MISSING, TLS_PEER_CHANGED, LOCAL_ADDRESS_CHANGED, MEDIA_SERVER_UNAVAILABLE,
        RECEIVER_STATUS_TIMEOUT, RECEIVER_APP_ABSENT, RECEIVER_APP_OTHER, APP_SESSION_MISMATCH,
        APP_TRANSPORT_MISSING, AMBIGUOUS_APP, RECEIVER_MOVED_AGAIN, CHANNEL_CLOSED,
        MEDIA_STATUS_TIMEOUT, MEDIA_SESSION_MISMATCH, AMBIGUOUS_MEDIA, CONTENT_MISMATCH,
        MEDIA_NOT_ACTIVE, DEADLINE, IO, INVALID_STATUS, OWNERSHIP_LOST
    }

    static final class ProofFailure extends java.io.IOException {
        private final Rejection reason;

        ProofFailure(Rejection reason) {
            super(reason.name());
            this.reason = reason;
        }

        Rejection reason() { return reason; }
    }

    record Identity(String appSessionId, int mediaSessionId, String contentId, String transportId) {
        Identity(String appSessionId, int mediaSessionId, String contentId) {
            this(appSessionId, mediaSessionId, contentId, null);
        }

        boolean valid() {
            return appSessionId != null && !appSessionId.isEmpty() && mediaSessionId > 0
                    && contentId != null && !contentId.isEmpty();
        }

        boolean matches(String app, int media, String content, String state) {
            return valid() && appSessionId.equals(app) && mediaSessionId == media
                    && contentId.equals(content) && ("PLAYING".equals(state)
                    || "PAUSED".equals(state) || "BUFFERING".equals(state));
        }
    }

    static boolean sameHost(InetAddress expected, InetAddress actual) {
        if (expected == null || !expected.equals(actual)) return false;
        if (expected instanceof Inet6Address a && actual instanceof Inet6Address b) {
            return a.getScopeId() == b.getScopeId();
        }
        return true;
    }

    static InetAddress findHost(InetAddress expected, List<InetAddress> addresses) {
        for (InetAddress address : addresses) if (sameHost(expected, address)) return address;
        return null;
    }

    /** One recovery window for one physical host; no guessed ports or other hosts. */
    static final class Candidates {
        private final InetAddress host;
        private final int originalPort;
        private final LongSupplier clock;
        private final long started;
        private final ArrayDeque<Integer> pending = new ArrayDeque<>();
        private final Set<Integer> seen = new HashSet<>();
        private final Set<Integer> transferPorts = new HashSet<>();
        private int discoveryOffers;
        private boolean retried;
        private boolean cancelled;
        private int attempts;

        Candidates(InetAddress host, int originalPort, LongSupplier clock) {
            if (host == null || originalPort < 1 || originalPort > 65535) {
                throw new IllegalArgumentException("Invalid original endpoint");
            }
            this.host = host;
            this.originalPort = originalPort;
            this.clock = clock;
            started = clock.getAsLong();
            seen.add(originalPort);
            pending.add(originalPort);
        }

        synchronized boolean offer(InetAddress address, int port) {
            if (remainingNanos() <= 0 || !sameHost(host, address) || port < 1 || port > 65535
                    || seen.size() >= MAX_ENDPOINTS || !seen.add(port)) {
                return false;
            }
            pending.add(port);
            discoveryOffers++;
            notifyAll();
            return true;
        }

        /** A same-host event is only a priority hint, not proof of receiver or media identity. */
        synchronized boolean offerTransfer(InetAddress address, int port) {
            if (remainingNanos() <= 0 || !sameHost(host, address) || port < 1 || port > 65535
                    || (!seen.contains(port) && seen.size() >= MAX_ENDPOINTS)
                    || !transferPorts.add(port)) return false;
            // A fresh session-bound event may arrive after an ordinary discovery attempt failed.
            // Permit one priority retry per announced port, still under the global attempt limit.
            seen.add(port);
            pending.remove(port);
            pending.addFirst(port);
            notifyAll();
            return true;
        }

        synchronized String source(int port) {
            return transferPorts.contains(port) ? "TRANSFER_HINT" : port == originalPort ? "ORIGINAL" : "DISCOVERY";
        }

        synchronized int discoveryOffers() { return discoveryOffers; }

        synchronized long remainingNanos() {
            long elapsed = clock.getAsLong() - started;
            return cancelled || elapsed < 0 || elapsed >= WINDOW_NANOS ? 0 : WINDOW_NANOS - elapsed;
        }

        /** 0: wait for discovery/retry; -1: closed/exhausted; positive: verified-source candidate port. */
        synchronized int pollPort() {
            if (remainingNanos() <= 0 || attempts >= MAX_ATTEMPTS) {
                return -1;
            }
            Integer port = pending.poll();
            if (port == null && !retried && clock.getAsLong() - started >= RETRY_NANOS) {
                retried = true;
                port = originalPort;
            }
            if (port == null) {
                return 0;
            }
            attempts++;
            return port;
        }

        synchronized int awaitPort() throws InterruptedException {
            for (;;) {
                int port = pollPort();
                if (port != 0) {
                    return port;
                }
                long waitNanos = remainingNanos();
                if (!retried) {
                    waitNanos = Math.min(waitNanos,
                            Math.max(1, RETRY_NANOS - (clock.getAsLong() - started)));
                }
                if (waitNanos > 0) {
                    TimeUnit.NANOSECONDS.timedWait(this, waitNanos);
                }
            }
        }

        synchronized void cancel() {
            cancelled = true;
            pending.clear();
            notifyAll();
        }
    }

    private CastHandoff() { }
}
