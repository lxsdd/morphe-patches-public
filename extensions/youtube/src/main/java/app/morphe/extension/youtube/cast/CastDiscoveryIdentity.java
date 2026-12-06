/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.Locale;
import java.util.function.Function;

/** Discovery identity is a routing hint, never receiver or active-session authentication. */
final class CastDiscoveryIdentity {
    private CastDiscoveryIdentity() { }

    static String normalize(String value) {
        if (value == null) return "";
        String id = value.toLowerCase(Locale.ROOT);
        if (id.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
            id = id.replace("-", "");
        }
        return id.matches("[0-9a-f]{32}") && !id.equals("00000000000000000000000000000000") ? id : "";
    }

    /** Ports and IPv6 scope matter: one host can advertise multiple receivers. */
    static String endpointKey(InetAddress host, int port) {
        if (host == null || port < 1 || port > 65535) throw new IllegalArgumentException("Invalid endpoint");
        StringBuilder key = new StringBuilder();
        for (byte b : host.getAddress()) {
            key.append(Character.forDigit((b & 255) >>> 4, 16));
            key.append(Character.forDigit(b & 15, 16));
        }
        if (host instanceof Inet6Address ipv6) key.append("-s").append(ipv6.getScopeId());
        return key.append("-p").append(port).toString();
    }

    /** Exact DNS-SD service provenance, used only inside the current process. */
    record Source(String serviceName, String serviceType, Object network) {
        boolean complete() {
            return serviceName != null && !serviceName.isEmpty()
                    && serviceType != null && !serviceType.isEmpty() && network != null;
        }
    }

    record Observation(String routeKey, String endpoint, String advertisedId, Source source) { }

    /**
     * A partial observation may refresh one existing known route only when its exact service,
     * network and endpoint are still unambiguous. Never infer a different receiver from a name,
     * overwrite its known identity, or suppress native routes. No source evidence means no alias.
     */
    static String knownRouteForPartial(String endpoint, Source source, Iterable<Observation> routes) {
        if (source == null || !source.complete()) return null;
        Observation match = null;
        for (Observation route : routes) {
            if (!endpoint.equals(route.endpoint())) continue;
            if (match != null) return null;
            match = route;
        }
        if (match == null || normalize(match.advertisedId()).isEmpty()
                || !source.equals(match.source())) return null;
        return match.routeKey();
    }

    /**
     * Keep an existing exact route and never silently rebind an advertised ID to another endpoint.
     * Conflicting observations remain separate until the old route expires in the normal full scan.
     * No native/MDX route is suppressed by this unverified discovery information.
     */
    static String routeKey(String advertisedId, String endpoint, Function<String, String> existingEndpoint) {
        String id = normalize(advertisedId);
        if (id.isEmpty()) return "endpoint-" + endpoint;
        String stable = "id-" + id;
        String conflict = stable + "-endpoint-" + endpoint;
        if (endpoint.equals(existingEndpoint.apply(conflict))) return conflict;
        String previous = existingEndpoint.apply(stable);
        return previous == null || endpoint.equals(previous) ? stable : conflict;
    }
}
