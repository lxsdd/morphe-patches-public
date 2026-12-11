/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import org.junit.Test;
import org.json.JSONObject;
import java.net.InetAddress;
import app.morphe.extension.youtube.cast.CastChannel.CastMessage;
import static org.junit.Assert.*;

public class CastTransferHintTest {
    private static final CastHandoff.Identity ID = new CastHandoff.Identity("original-app", 7, "synthetic-url", "old-transport");
    private static final String UUID = "01234567-89ab-cdef-0123-456789abcdef";
    private static InetAddress host() throws Exception { return InetAddress.getByAddress(new byte[]{127,0,0,1}); }
    private static JSONObject update(String session, String address, Object port, String uuid) throws Exception {
        return new JSONObject().put("type", "PLAYBACK_SESSION_UPDATED").put("sessionEndpoint",
                new JSONObject().put("sessionId", session).put("ipAddress", address)
                        .put("port", port).put("deviceId", uuid));
    }
    private static CastMessage frame(String source, String dest, String ns, JSONObject data) {
        return CastMessage.newBuilder().setProtocolVersion(0).setSourceId(source).setDestinationId(dest)
                .setNamespace(ns).setPayloadType(0).setPayloadUtf8(data.toString()).build();
    }
    private static CastTransferHint parse(JSONObject data) throws Exception {
        return CastTransferHint.parse(frame("receiver-0","sender-0",CastTransferHint.NAMESPACE,data),ID,host());
    }

    @Test public void sameSessionTransferAnnouncementIsOnlyPortHint() throws Exception {
        JSONObject data = update("original-app","127.0.0.1",32001,UUID);
        assertEquals(32001,parse(data).port());
        assertNotNull(CastTransferHint.parse(frame("receiver-0","*",CastTransferHint.NAMESPACE,data),ID,host()));
        assertNull(CastTransferHint.parse(frame("receiver-0","other",CastTransferHint.NAMESPACE,data),ID,host()));
        assertNull(CastTransferHint.parse(frame("other","sender-0",CastTransferHint.NAMESPACE,data),ID,host()));
        assertNull(CastTransferHint.parse(frame("receiver-0","sender-0","other",data),ID,host()));
    }

    @Test public void rejectsUnboundOrMalformedEndpoint() throws Exception {
        assertNull(parse(update("other-app","127.0.0.1",32001,UUID)));
        assertNull(parse(update("original-app","127.0.0.2",32001,UUID)));
        assertNull(parse(update("original-app","localhost",32001,UUID)));
        assertNull(parse(update("original-app","127.0.0.1",32001,"wrong")));
        for (Object port : new Object[]{0,-1,65536,32001.5,"32001"}) {
            assertNull(parse(update("original-app","127.0.0.1",port,UUID)));
        }
        assertNull(parse(new JSONObject().put("type","PLAYBACK_SESSION_UPDATED")));
        assertNull(parse(update("original-app","127.0.0.1",32001,UUID).put("type","MULTIZONE_STATUS")));
    }

    @Test public void transferAnnouncementExpiresAndCannotCrossIdentityBoundary() {
        var hint = new CastTransferHint.Announcement(new CastTransferHint(32001), ID, 100);
        assertEquals(32001, hint.port());
        assertTrue(hint.validFor(ID, 100));
        assertTrue(hint.validFor(ID, 100 + CastHandoff.WINDOW_NANOS - 1));
        assertFalse(hint.validFor(ID, 100 + CastHandoff.WINDOW_NANOS));
        assertFalse(hint.validFor(ID, 99));
        assertFalse(hint.validFor(new CastHandoff.Identity("original-app", 8, "synthetic-url", "old-transport"), 101));
        assertFalse(hint.validFor(new CastHandoff.Identity("original-app", 7, "other-url", "old-transport"), 101));
        assertFalse(hint.validFor(new CastHandoff.Identity("original-app", 7, "synthetic-url", "new-transport"), 101));
        assertFalse(hint.validFor(new CastHandoff.Identity("successor-app", 7, "synthetic-url", "old-transport"), 101));
    }

    @Test public void wrongHostAndSessionAreDiagnosedWithoutLeakingIdentifiers() throws Exception {
        var observation = CastTransferHint.inspect(frame("receiver-0","sender-0",CastTransferHint.NAMESPACE,
                update("foreign-app","127.0.0.2",32001,UUID)), ID, host());
        assertNotNull(observation);
        assertTrue(observation.sessionPresent());
        assertFalse(observation.sessionEqual());
        assertFalse(observation.hostEqual());
        assertNull(observation.hint());
        String diagnostic = observation.diagnostic();
        assertFalse(diagnostic.contains("foreign-app"));
        assertFalse(diagnostic.contains("127.0.0.2"));
        assertFalse(diagnostic.contains(UUID));
        assertFalse(diagnostic.contains("32001"));
    }

    @Test public void mediaComparisonDoesNotEquateContentWithMediaSession() throws Exception {
        var statuses = new org.json.JSONArray()
                .put(new JSONObject().put("mediaSessionId",8).put("playerState","PLAYING")
                        .put("media",new JSONObject().put("contentId","synthetic-url")))
                .put(new JSONObject().put("mediaSessionId",7).put("playerState","PLAYING")
                        .put("media",new JSONObject().put("contentId","different")));
        var comparison = CastTransferHint.compareMedia(statuses,ID);
        assertEquals(1,comparison.sameSession());
        assertEquals(1,comparison.sameContent());
        assertEquals(0,comparison.sameSessionAndContent());
        assertEquals(0,comparison.matchingActive());
        assertFalse(comparison.diagnostic().contains("synthetic-url"));
    }

    @Test public void receiverComparisonSeparatesAppSessionAndTransportWithoutRawIds() throws Exception {
        JSONObject app = new JSONObject().put("appId","CC1AD845").put("sessionId","original-app")
                .put("transportId","new-transport");
        JSONObject payload = new JSONObject().put("status",new JSONObject().put("applications",new org.json.JSONArray().put(app)));
        var comparison = CastTransferHint.compareReceiver(payload,ID);
        assertEquals(1,comparison.sameSession());
        assertEquals(0,comparison.sameTransport());
        assertEquals(1,comparison.matchingTransportPresent());
        assertFalse(comparison.diagnostic().contains("original-app"));
        assertFalse(comparison.diagnostic().contains("new-transport"));
    }
}
