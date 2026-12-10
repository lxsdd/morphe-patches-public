/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;

/** Validated start command, including the discovery endpoint's IPv6 scope. */
record CastStartRequest(String videoId, String token, String deviceName, InetAddress host, int port,
                        double startSeconds) {
    static int scopeId(InetAddress host) {
        return host instanceof Inet6Address ipv6 ? ipv6.getScopeId() : 0;
    }

    /** Decode raw address bytes without DNS or interface discovery. No session state is changed. */
    static CastStartRequest decode(String videoId, String token, String deviceName, byte[] address,
                                   int scope, int port, double startSeconds) {
        if (videoId == null || videoId.isEmpty() || token == null || token.isEmpty()
                || address == null || scope < 0 || port < 1 || port > 65535
                || !Double.isFinite(startSeconds) || startSeconds < 0) return null;
        try {
            InetAddress host;
            if (address.length == 4 && scope == 0) {
                host = InetAddress.getByAddress(address);
            } else if (address.length == 16) {
                host = Inet6Address.getByAddress(null, address, scope);
                // A link-local endpoint without its interface is ambiguous.
                if (host.isLinkLocalAddress() && scope == 0) return null;
            } else {
                return null;
            }
            if (host.isAnyLocalAddress() || host.isMulticastAddress()) return null;
            return new CastStartRequest(videoId, token, deviceName == null ? "" : deviceName,
                    host, port, startSeconds);
        } catch (UnknownHostException ex) {
            return null;
        }
    }

    boolean matchesEndpoint(InetAddress currentHost, int currentPort) {
        return port == currentPort && CastHandoff.sameHost(host, currentHost);
    }
}
