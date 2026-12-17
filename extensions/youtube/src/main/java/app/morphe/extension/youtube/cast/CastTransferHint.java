/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import java.net.InetAddress;
import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONException;
import app.morphe.extension.youtube.cast.CastChannel.CastMessage;

/**
 * Platform multizone events may announce a moved playback endpoint. An event is only a
 * same-host, session-bound discovery hint. The pinned TLS peer and exact media/content proof
 * remain mandatory; only an announcement from the previously verified connection can permit
 * probing a unique successor application at the announced port.
 * Never log any of the values used to validate the event.
 */
record CastTransferHint(int port) {
    static final String NAMESPACE = "urn:x-cast:com.google.cast.multizone";

    /** Evidence belongs to one identity and one bounded monotonic transfer interval. */
    record Announcement(CastTransferHint hint, CastHandoff.Identity identity, long observedNanos) {
        int port() { return hint.port(); }

        boolean validFor(CastHandoff.Identity expected, long now) {
            long elapsed = now - observedNanos;
            return identity.valid() && identity.equals(expected)
                    && elapsed >= 0 && elapsed < CastHandoff.WINDOW_NANOS;
        }
    }

    static CastTransferHint parse(CastMessage message, CastHandoff.Identity expected, InetAddress host) {
        Observation observation = inspect(message, expected, host);
        return observation == null ? null : observation.hint();
    }

    /** Fixed booleans, independent of identifier values. */
    record Observation(boolean endpointPresent, boolean sessionPresent, boolean sessionEqual,
                       boolean hostEqual, boolean uuidValid, boolean portValid, int port) {
        CastTransferHint hint() {
            return endpointPresent && sessionPresent && sessionEqual && hostEqual && uuidValid && portValid
                    ? new CastTransferHint(port) : null;
        }

        String diagnostic() {
            return "endpoint_present=" + endpointPresent + " session_present=" + sessionPresent
                    + " app_session_equal=" + sessionEqual + " same_host=" + hostEqual
                    + " group_uuid_valid=" + uuidValid + " port_valid=" + portValid;
        }
    }

    static Observation inspect(CastMessage message, CastHandoff.Identity expected, InetAddress host) {
        if (!expected.valid() || host == null || !NAMESPACE.equals(message.getNamespace())
                || !"receiver-0".equals(message.getSourceId())
                || !("sender-0".equals(message.getDestinationId()) || "*".equals(message.getDestinationId()))
                || message.getPayloadType() != 0) return null;
        try {
            JSONObject data = new JSONObject(message.getPayloadUtf8());
            if (!"PLAYBACK_SESSION_UPDATED".equals(data.optString("type"))) return null;
            JSONObject endpoint = data.optJSONObject("sessionEndpoint");
            if (endpoint == null) return new Observation(false, false, false, false, false, false, 0);
            Object session = endpoint.opt("sessionId");
            boolean sessionPresent = session instanceof String value && !value.isEmpty();
            boolean sameSession = sessionPresent && expected.appSessionId().equals(session);
            boolean validUuid = CastDiscoveryIdentity.normalize(endpoint.optString("deviceId")).length() == 32;
            // Do not resolve a receiver-supplied hostname or permit a different host.
            // Non-canonical addresses are deliberately rejected; discovery remains the fallback.
            boolean sameHost = host.getHostAddress().equals(endpoint.opt("ipAddress"));
            Object port = endpoint.opt("port");
            int value = port instanceof Number number ? number.intValue() : 0;
            boolean validPort = port instanceof Number number && number.doubleValue() == value
                    && value >= 1 && value <= 65535;
            return new Observation(true, sessionPresent, sameSession, sameHost, validUuid, validPort, value);
        } catch (JSONException ex) {
            return null;
        }
    }

    record ReceiverComparison(int appCount, int dmrCount, int sameSession, int sameTransport,
                              int matchingTransportPresent) {
        CastHandoff.Rejection rejection() {
            if (appCount == 0) return CastHandoff.Rejection.RECEIVER_APP_ABSENT;
            if (dmrCount == 0) return CastHandoff.Rejection.RECEIVER_APP_OTHER;
            if (sameSession == 0) return CastHandoff.Rejection.APP_SESSION_MISMATCH;
            if (matchingTransportPresent == 0) return CastHandoff.Rejection.APP_TRANSPORT_MISSING;
            return CastHandoff.Rejection.AMBIGUOUS_APP;
        }

        String diagnostic() {
            return "app_count=" + appCount + " dmr_count=" + dmrCount
                    + " same_app_session_count=" + sameSession + " same_transport_count=" + sameTransport
                    + " matching_transport_present_count=" + matchingTransportPresent;
        }
    }

    record MediaComparison(int statusCount, int sameSession, int sameContent, int sameSessionAndContent,
                           int matchingActive) {
        String diagnostic() {
            return "status_count=" + statusCount + " same_media_session_count=" + sameSession
                    + " same_content_count=" + sameContent + " same_session_content_count=" + sameSessionAndContent
                    + " matching_active_count=" + matchingActive;
        }
    }

    static MediaComparison compareMedia(JSONArray statuses, CastHandoff.Identity expected) throws JSONException {
        int count = statuses == null ? 0 : statuses.length();
        int sameSession = 0, sameContent = 0, both = 0, active = 0;
        for (int i = 0; i < count; i++) {
            JSONObject status = statuses.getJSONObject(i);
            boolean session = expected.mediaSessionId() == status.optInt("mediaSessionId", -1);
            JSONObject media = status.optJSONObject("media");
            boolean content = media != null && expected.contentId().equals(media.optString("contentId"));
            if (session) sameSession++;
            if (content) sameContent++;
            if (session && content) {
                both++;
                if (expected.matches(expected.appSessionId(), expected.mediaSessionId(),
                        expected.contentId(), status.optString("playerState"))) active++;
            }
        }
        return new MediaComparison(count, sameSession, sameContent, both, active);
    }

    static ReceiverComparison compareReceiver(JSONObject payload, CastHandoff.Identity expected) throws JSONException {
        JSONArray apps = payload.getJSONObject("status").optJSONArray("applications");
        int count = apps == null ? 0 : apps.length();
        int dmr = 0, same = 0, transport = 0, present = 0;
        for (int i = 0; i < count; i++) {
            JSONObject app = apps.getJSONObject(i);
            if (!"CC1AD845".equals(app.optString("appId"))) continue;
            dmr++;
            if (expected.transportId() != null && expected.transportId().equals(app.optString("transportId"))) transport++;
            if (expected.appSessionId().equals(app.optString("sessionId"))) {
                same++;
                if (!app.optString("transportId").isEmpty()) present++;
            }
        }
        return new ReceiverComparison(count, dmr, same, transport, present);
    }
}
