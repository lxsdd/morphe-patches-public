/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.Locale;
import java.util.List;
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

    record RouteChoice(String key, boolean refreshOnly) { }

    /**
     * Reconcile the current custom menu observation without changing the existing screen key.
     * A partial-to-known promotion needs the same unique endpoint AND complete service/network
     * provenance. This is discovery metadata only, never permission to adopt a receiver session.
     */
    static RouteChoice chooseRoute(String advertisedId, String endpoint, Source source, List<Observation> routes) {
        String id = normalize(advertisedId);
        String partialKey = "endpoint-" + endpoint;
        Observation partial = null;
        Observation exactKnown = null;
        int endpointCount = 0;
        int exactKnownCount = 0;
        for (Observation route : routes) {
            if (!endpoint.equals(route.endpoint())) continue;
            endpointCount++;
            if (partialKey.equals(route.routeKey())) partial = route;
            if (!id.isEmpty() && id.equals(normalize(route.advertisedId()))) {
                exactKnown = route;
                exactKnownCount++;
            }
        }

        if (id.isEmpty()) {
            String known = knownRouteForPartial(endpoint, source, routes);
            if (known != null) return new RouteChoice(known, true);
            // An endpoint key may now carry a promoted known identity. Incomplete or
            // ambiguous data must never overwrite that identity, even with the same key.
            if (partial != null && !normalize(partial.advertisedId()).isEmpty()) return null;
            return new RouteChoice(partialKey, false);
        }

        String canonical = routeKey(id, endpoint, key -> {
            for (Observation route : routes) {
                if (key.equals(route.routeKey())) return route.endpoint();
            }
            return null;
        });
        // Preserve the key of a promoted row, even when subsequent TXT records are complete.
        // Never merge already distinct competing rows.
        if (exactKnownCount == 1) return new RouteChoice(exactKnown.routeKey(), false);
        if (exactKnownCount > 1) {
            for (Observation route : routes) {
                if (canonical.equals(route.routeKey()) && endpoint.equals(route.endpoint())
                        && id.equals(normalize(route.advertisedId()))) return new RouteChoice(canonical, false);
            }
            return null;
        }

        if (endpointCount == 1 && partial != null && normalize(partial.advertisedId()).isEmpty()
                && source != null && source.complete() && source.equals(partial.source())) {
            return new RouteChoice(partialKey, false);
        }
        return new RouteChoice(canonical, false);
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
