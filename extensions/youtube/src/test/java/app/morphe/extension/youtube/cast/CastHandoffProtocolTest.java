/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import app.morphe.extension.youtube.cast.CastChannel.CastMessage;
import static org.junit.Assert.*;

public class CastHandoffProtocolTest {
    private static final String RECEIVER = "urn:x-cast:com.google.cast.receiver";
    private static final String MEDIA = "urn:x-cast:com.google.cast.media";
    private static final String CONNECTION = "urn:x-cast:com.google.cast.tp.connection";
    private static final CastHandoff.Identity ID = new CastHandoff.Identity("app", 7, "synthetic-content");
    private record Sent(String destination, String namespace, String type, int request) { }

    private static final class Wire implements CastConnection.HandoffWire {
        final ArrayDeque<CastMessage> responses = new ArrayDeque<>();
        final List<Sent> sent = new ArrayList<>();
        int request = 1;
        boolean live = true;
        CastHandoff.Rejection rejection;
        CastTransferHint.ReceiverComparison comparison;
        CastTransferHint.MediaComparison mediaComparison;
        @Override public void compared(CastTransferHint.ReceiverComparison value) { comparison = value; }
        @Override public void comparedMedia(CastTransferHint.MediaComparison value) { mediaComparison = value; }
        @Override public void rejected(CastHandoff.Rejection reason) { rejection = reason; }
        @Override public void send(String destination, String namespace, JSONObject payload) {
            sent.add(new Sent(destination, namespace, payload.optString("type"), payload.optInt("requestId", 0)));
        }
        @Override public CastMessage read() {
            CastMessage frame = responses.poll();
            if (frame == null) live = false;
            return frame;
        }
        @Override public int nextRequestId() { return request++; }
        @Override public boolean live() { return live; }
    }

    private static CastMessage frame(String source, String destination, String namespace, JSONObject json) {
        return CastMessage.newBuilder().setProtocolVersion(0).setSourceId(source)
                .setDestinationId(destination).setNamespace(namespace).setPayloadType(0)
                .setPayloadUtf8(json.toString()).build();
    }

    private static JSONObject app(String session, String transport) throws Exception {
        return new JSONObject().put("appId", "CC1AD845").put("sessionId", session).put("transportId", transport);
    }

    private static JSONObject receiver(int request, JSONArray apps) throws Exception {
        return new JSONObject().put("type", "RECEIVER_STATUS").put("requestId", request)
                .put("status", new JSONObject().put("applications", apps)
                        .put("volume", new JSONObject().put("level", .4).put("muted", true)));
    }

    private static JSONObject status(int media, String content, String state) throws Exception {
        return new JSONObject().put("mediaSessionId", media).put("playerState", state)
                .put("media", new JSONObject().put("contentId", content));
    }

    private static JSONObject media(int request, JSONArray statuses) throws Exception {
        return new JSONObject().put("type", "MEDIA_STATUS").put("requestId", request).put("status", statuses);
    }

    private static void receiver(Wire w, JSONArray apps) throws Exception {
        w.responses.add(frame("receiver-0", "sender-0", RECEIVER, receiver(1, apps)));
    }

    private static void media(Wire w, JSONArray statuses) throws Exception {
        w.responses.add(frame("new-transport", "sender-0", MEDIA, media(2, statuses)));
    }

    private static final CastHandoff.Identity TERMINAL_ID =
            new CastHandoff.Identity("app", 7, "synthetic-content", "new-transport");

    @Test public void terminalStopRequiresCurrentMediaAndDirectedAppTermination() throws Exception {
        Wire w = new Wire();
        receiver(w, new JSONArray().put(app("app", "new-transport")));
        media(w, new JSONArray().put(status(7, "synthetic-content", "PLAYING")));
        w.responses.add(frame("receiver-0", "*", RECEIVER, receiver(0, new JSONArray())));
        w.responses.add(frame("receiver-0", "sender-0", RECEIVER, receiver(4, new JSONArray())));
        assertTrue(CastConnection.verifyTerminalStop(w, TERMINAL_ID));
        assertEquals(6, w.sent.size());
        assertEquals(new Sent("receiver-0", RECEIVER, "STOP", 3), w.sent.get(4));
        assertEquals(new Sent("receiver-0", RECEIVER, "GET_STATUS", 4), w.sent.get(5));
    }

    @Test public void terminalStopDoesNotStopForeignMediaOrChangedTransport() throws Exception {
        Wire foreign = new Wire();
        receiver(foreign, new JSONArray().put(app("app", "new-transport")));
        media(foreign, new JSONArray().put(status(8, "foreign-content", "PLAYING")));
        assertFalse(CastConnection.verifyTerminalStop(foreign, TERMINAL_ID));
        assertTrue(foreign.sent.stream().noneMatch(sent -> "STOP".equals(sent.type())));
        Wire moved = new Wire();
        receiver(moved, new JSONArray().put(app("app", "changed-transport")));
        moved.responses.add(frame("changed-transport", "sender-0", MEDIA,
                media(2, new JSONArray().put(status(7, "synthetic-content", "PLAYING")))));
        assertFalse(CastConnection.verifyTerminalStop(moved, TERMINAL_ID));
        assertTrue(moved.sent.stream().noneMatch(sent -> "STOP".equals(sent.type())));
    }

    @Test public void unconfirmedTerminalStopIsNotRepeatedOrTreatedAsSuccess() throws Exception {
        Wire w = new Wire();
        receiver(w, new JSONArray().put(app("app", "new-transport")));
        media(w, new JSONArray().put(status(7, "synthetic-content", "PLAYING")));
        w.responses.add(frame("receiver-0", "*", RECEIVER, receiver(4, new JSONArray())));
        w.responses.add(frame("receiver-0", "sender-0", RECEIVER, receiver(99, new JSONArray())));
        w.responses.add(frame("receiver-0", "sender-0", RECEIVER,
                receiver(4, new JSONArray().put(app("app", "new-transport")))));
        assertFalse(CastConnection.verifyTerminalStop(w, TERMINAL_ID));
        assertEquals(1, w.sent.stream().filter(sent -> "STOP".equals(sent.type())).count());
    }

    @Test public void terminalStopRejectsOtherMediaSharingTheApp() throws Exception {
        Wire w = new Wire();
        receiver(w, new JSONArray().put(app("app", "new-transport")));
        media(w, new JSONArray().put(status(7, "synthetic-content", "PLAYING"))
                .put(status(8, "foreign-content", "PLAYING")));
        assertFalse(CastConnection.verifyTerminalStop(w, TERMINAL_ID));
        assertTrue(w.sent.stream().noneMatch(sent -> "STOP".equals(sent.type())));
    }

    @Test public void terminalStatusDistinguishesIdleWithoutAppsFromMalformedList() throws Exception {
        for (boolean malformed : new boolean[]{false, true}) {
            Wire w = new Wire();
            receiver(w, new JSONArray().put(app("app", "new-transport")));
            media(w, new JSONArray().put(status(7, "synthetic-content", "PLAYING")));
            JSONObject reply = receiver(4, new JSONArray());
            JSONObject state = reply.getJSONObject("status");
            state.remove("applications");
            if (malformed) state.put("applications", "invalid");
            w.responses.add(frame("receiver-0", "sender-0", RECEIVER, reply));
            assertEquals(!malformed, CastConnection.verifyTerminalStop(w, TERMINAL_ID));
        }
    }

    @Test
    public void reattachesWithoutLaunchingLoadingStoppingOrReplaying() throws Exception {
        Wire w = new Wire();
        receiver(w, new JSONArray().put(app("app", "new-transport")));
        media(w, new JSONArray().put(status(7, "synthetic-content", "PLAYING").put("currentTime", 123)));
        var proof = CastConnection.verifyExisting(w, ID);
        assertNotNull(proof);
        assertEquals("new-transport", proof.transport());
        assertEquals(.4, proof.volume(), .001);
        assertEquals(Boolean.TRUE, proof.volumeState().muted());
        assertEquals(123, proof.status().optInt("currentTime"));
        assertNull(w.rejection);
        assertEquals(1, w.mediaComparison.matchingActive());
        assertEquals(List.of(
                new Sent("receiver-0", CONNECTION, "CONNECT", 0),
                new Sent("receiver-0", RECEIVER, "GET_STATUS", 1),
                new Sent("new-transport", CONNECTION, "CONNECT", 0),
                new Sent("new-transport", MEDIA, "GET_STATUS", 2)), w.sent);
    }

    @Test
    public void reattachmentWithoutReceiverVolumeDoesNotInventIt() throws Exception {
        Wire w = new Wire();
        JSONObject reply = receiver(1, new JSONArray().put(app("app", "new-transport")));
        reply.getJSONObject("status").remove("volume");
        w.responses.add(frame("receiver-0", "sender-0", RECEIVER, reply));
        media(w, new JSONArray().put(status(7, "synthetic-content", "PLAYING")));
        var proof = CastConnection.verifyExisting(w, ID);
        assertNotNull(proof);
        assertEquals(CastVolumeState.UNKNOWN, proof.volumeState());
        assertEquals(4, w.sent.size());
    }

    @Test
    public void discardsUncorrelatedReceiverAndMediaFrames() throws Exception {
        Wire w = new Wire();
        JSONArray apps = new JSONArray().put(app("app", "new-transport"));
        w.responses.add(frame("other", "sender-0", RECEIVER, receiver(1, apps)));
        w.responses.add(frame("receiver-0", "other", RECEIVER, receiver(1, apps)));
        w.responses.add(frame("receiver-0", "sender-0", MEDIA, receiver(1, apps)));
        w.responses.add(frame("receiver-0", "sender-0", RECEIVER, receiver(99, apps)));
        receiver(w, apps);
        JSONArray statuses = new JSONArray().put(status(7, "synthetic-content", "PAUSED"));
        w.responses.add(frame("old-transport", "sender-0", MEDIA, media(2, statuses)));
        w.responses.add(frame("new-transport", "other", MEDIA, media(2, statuses)));
        w.responses.add(frame("new-transport", "sender-0", RECEIVER, media(2, statuses)));
        w.responses.add(frame("new-transport", "sender-0", MEDIA, media(99, statuses)));
        media(w, statuses);
        assertNotNull(CastConnection.verifyExisting(w, ID));
        assertEquals(4, w.sent.size());
    }

    @Test
    public void rejectsMissingWrongAndAmbiguousApplicationWithoutMediaCommand() throws Exception {
        for (JSONArray apps : new JSONArray[]{
                new JSONArray(), new JSONArray().put(app("other", "new-transport")),
                new JSONArray().put(app("app", "")),
                new JSONArray().put(app("app", "new-transport")).put(app("app", "other-transport"))}) {
            Wire w = new Wire();
            receiver(w, apps);
            assertNull(CastConnection.verifyExisting(w, ID));
            assertEquals(2, w.sent.size());
        }
    }

    @Test
    public void distinguishesMissingReceiverWrongAppSessionMissingTransportAndAmbiguity() throws Exception {
        JSONArray[] cases = {new JSONArray(),
                new JSONArray().put(new JSONObject().put("appId", "OTHER").put("sessionId", "app")),
                new JSONArray().put(app("other", "new-transport")),
                new JSONArray().put(app("app", "")),
                new JSONArray().put(app("app", "first")).put(app("app", "second"))};
        CastHandoff.Rejection[] reasons = {CastHandoff.Rejection.RECEIVER_APP_ABSENT,
                CastHandoff.Rejection.RECEIVER_APP_OTHER, CastHandoff.Rejection.APP_SESSION_MISMATCH,
                CastHandoff.Rejection.APP_TRANSPORT_MISSING, CastHandoff.Rejection.AMBIGUOUS_APP};
        for (int i = 0; i < cases.length; i++) {
            Wire w = new Wire();
            receiver(w, cases[i]);
            assertNull(CastConnection.verifyExisting(w, ID));
            assertEquals(reasons[i], w.rejection);
            assertNotNull(w.comparison);
            assertEquals(2, w.sent.size());
        }
    }

    @Test
    public void rejectsWrongContentMediaSessionTerminalAndAmbiguousMedia() throws Exception {
        for (JSONArray statuses : new JSONArray[]{
                new JSONArray(),
                new JSONArray().put(status(8, "synthetic-content", "PLAYING")),
                new JSONArray().put(status(7, "other-content", "PLAYING")),
                new JSONArray().put(status(7, "synthetic-content", "IDLE")),
                new JSONArray().put(new JSONObject().put("mediaSessionId", 7).put("playerState", "PLAYING")),
                new JSONArray().put(status(7, "synthetic-content", "PLAYING"))
                        .put(status(7, "synthetic-content", "PLAYING"))}) {
            Wire w = new Wire();
            receiver(w, new JSONArray().put(app("app", "new-transport")));
            media(w, statuses);
            assertNull(CastConnection.verifyExisting(w, ID));
            assertEquals(4, w.sent.size());
            assertTrue(w.sent.stream().allMatch(s -> s.type().equals("CONNECT") || s.type().equals("GET_STATUS")));
        }
    }

    @Test
    public void laterReceiverChangeInvalidatesEvenCorrelatedMediaReply() throws Exception {
        for (JSONArray changed : new JSONArray[]{new JSONArray(),
                new JSONArray().put(app("app", "moved-again")),
                new JSONArray().put(app("other", "new-transport"))}) {
            Wire w = new Wire();
            receiver(w, new JSONArray().put(app("app", "new-transport")));
            w.responses.add(frame("receiver-0", "*", RECEIVER, receiver(0, changed)));
            media(w, new JSONArray().put(status(7, "synthetic-content", "PLAYING")));
            assertNull(CastConnection.verifyExisting(w, ID));
            assertEquals(4, w.sent.size());
        }
    }

    @Test
    public void closeDuringProofRejectsCandidateButUnrelatedCloseDoesNot() throws Exception {
        for (String source : new String[]{"receiver-0", "new-transport", "unrelated"}) {
            Wire w = new Wire();
            receiver(w, new JSONArray().put(app("app", "new-transport")));
            w.responses.add(frame(source, "sender-0", CONNECTION, new JSONObject().put("type", "CLOSE")));
            media(w, new JSONArray().put(status(7, "synthetic-content", "PLAYING")));
            if (source.equals("unrelated")) assertNotNull(CastConnection.verifyExisting(w, ID));
            else assertNull(CastConnection.verifyExisting(w, ID));
        }
    }

    @Test
    public void unchangedReceiverUpdateDoesNotInvalidateProof() throws Exception {
        Wire w = new Wire();
        JSONArray apps = new JSONArray().put(app("app", "new-transport"));
        receiver(w, apps);
        w.responses.add(frame("receiver-0", "*", RECEIVER, receiver(0, apps)));
        media(w, new JSONArray().put(status(7, "synthetic-content", "BUFFERING")));
        assertNotNull(CastConnection.verifyExisting(w, ID));
    }

    @Test
    public void rejectsWrongMediaWithSpecificPrivacySafeReason() throws Exception {
        JSONArray[] states = {
                new JSONArray().put(status(8, "synthetic-content", "PLAYING")),
                new JSONArray().put(status(7, "other-content", "PLAYING")),
                new JSONArray().put(status(7, "synthetic-content", "IDLE")),
                new JSONArray().put(status(7, "synthetic-content", "PLAYING"))
                        .put(status(7, "synthetic-content", "PLAYING"))
        };
        CastHandoff.Rejection[] reasons = {
                CastHandoff.Rejection.MEDIA_SESSION_MISMATCH, CastHandoff.Rejection.CONTENT_MISMATCH,
                CastHandoff.Rejection.MEDIA_NOT_ACTIVE, CastHandoff.Rejection.AMBIGUOUS_MEDIA
        };
        for (int i = 0; i < states.length; i++) {
            Wire w = new Wire();
            receiver(w, new JSONArray().put(app("app", "new-transport")));
            media(w, states[i]);
            assertNull(CastConnection.verifyExisting(w, ID));
            assertEquals(reasons[i], w.rejection);
        }
    }

    @Test
    public void onlyOwnReceiverAndTransportCloseTriggerHandoff() throws Exception {
        JSONObject close = new JSONObject().put("type", "CLOSE");
        assertTrue(CastConnection.isSessionClose(frame("receiver-0", "sender-0", CONNECTION, close), "transport"));
        assertTrue(CastConnection.isSessionClose(frame("transport", "*", CONNECTION, close), "transport"));
        assertFalse(CastConnection.isSessionClose(frame("transport", "other", CONNECTION, close), "transport"));
        assertFalse(CastConnection.isSessionClose(frame("other", "sender-0", CONNECTION, close), "transport"));
        assertFalse(CastConnection.isSessionClose(frame("receiver-0", "sender-0", MEDIA, close), "transport"));
    }

    @Test
    public void movedReceiverWithSameAppSessionAndMediaIsAdoptableButHintAloneNeverProvesIt() throws Exception {
        var host = java.net.InetAddress.getByAddress(new byte[]{127,0,0,1});
        var candidates = new CastHandoff.Candidates(host, 8009, System::nanoTime);
        assertEquals(8009, candidates.pollPort());
        Wire physical = new Wire();
        receiver(physical, new JSONArray()); // old physical endpoint no longer owns the application
        assertNull(CastConnection.verifyExisting(physical, ID));
        assertEquals(CastHandoff.Rejection.RECEIVER_APP_ABSENT, physical.rejection);
        JSONObject update = new JSONObject().put("type","PLAYBACK_SESSION_UPDATED").put("sessionEndpoint",
                new JSONObject().put("deviceId","0123456789abcdef0123456789abcdef")
                        .put("ipAddress","127.0.0.1").put("port",32001).put("sessionId","app"));
        var hint = CastTransferHint.parse(frame("receiver-0","*",CastTransferHint.NAMESPACE,update), ID, host);
        assertNotNull(hint);
        assertTrue(candidates.offerTransfer(host,hint.port()));
        assertEquals(32001,candidates.pollPort());
        for (boolean correct : new boolean[]{true,false}) {
            Wire successor = new Wire();
            receiver(successor,new JSONArray().put(app(correct ? "app" : "foreign-app","new-transport")));
            media(successor,new JSONArray().put(status(7,"synthetic-content","PLAYING")));
            var proof = CastConnection.verifyExisting(successor,ID);
            if (correct) {
                assertNotNull(proof);
                assertEquals(4,successor.sent.size());
            } else {
                assertNull(proof);
                assertEquals(CastHandoff.Rejection.APP_SESSION_MISMATCH,successor.rejection);
                assertEquals(2,successor.sent.size());
            }
            assertTrue(successor.sent.stream().allMatch(v -> v.type().equals("CONNECT") || v.type().equals("GET_STATUS")));
        }
    }

    @Test
    public void supersededLoadAndFallbackCannotUseTheOldGeneration() {
        var queue = new CastControlQueue<String>();
        queue.begin("generation-a");
        assertTrue(CastConnection.loadAllowed(false, false, () -> queue.matches("generation-a")));
        queue.begin("generation-b");
        assertFalse(CastConnection.loadAllowed(false, false, () -> queue.matches("generation-a")));
        assertTrue(CastConnection.loadAllowed(false, false, () -> queue.matches("generation-b")));
        assertFalse(CastConnection.loadAllowed(false, true, () -> queue.matches("generation-b")));
        assertFalse(CastConnection.loadAllowed(true, false, () -> queue.matches("generation-b")));
        queue.clear();
        assertFalse(CastConnection.loadAllowed(false, false, () -> queue.matches("generation-b")));
    }

    private static JSONObject loadStatus(CastConnection.LoadReceipt receipt, String source,
                                         String destination, int request, JSONArray rows) throws Exception {
        JSONObject payload = media(request, rows);
        return receipt.observe(frame(source, destination, MEDIA, payload), payload);
    }

    @Test
    public void loadRequiresContentProofBeforeAcceptingPartialStatuses() throws Exception {
        var receipt = new CastConnection.LoadReceipt(21, 7, "new-content", "transport");
        JSONObject partial = new JSONObject().put("mediaSessionId", 8).put("playerState", "PLAYING");
        assertNull(loadStatus(receipt, "transport", "sender-0", 21, new JSONArray().put(partial)));
        assertNull(loadStatus(receipt, "transport", "*", 0, new JSONArray().put(partial)));
        assertNull(loadStatus(receipt, "transport", "sender-0", 20,
                new JSONArray().put(status(8, "new-content", "PLAYING"))));
        assertNull(loadStatus(receipt, "old-transport", "sender-0", 21,
                new JSONArray().put(status(8, "new-content", "PLAYING"))));
        assertNull(loadStatus(receipt, "transport", "other", 21,
                new JSONArray().put(status(8, "new-content", "PLAYING"))));
        assertNull(loadStatus(receipt, "transport", "*", 21,
                new JSONArray().put(status(8, "new-content", "PLAYING"))));
        assertNull(loadStatus(receipt, "transport", "sender-0", 21,
                new JSONArray().put(status(7, "new-content", "PLAYING"))));
        assertNull(loadStatus(receipt, "transport", "*", 0,
                new JSONArray().put(status(0, "new-content", "PLAYING"))));
        assertNotNull(loadStatus(receipt, "transport", "*", 0,
                new JSONArray().put(status(7, "old-content", "PLAYING"))
                        .put(status(8, "new-content", "BUFFERING"))));
        assertNotNull(loadStatus(receipt, "transport", "*", 0, new JSONArray().put(partial)));
        assertNull(loadStatus(receipt, "transport", "*", 0,
                new JSONArray().put(status(9, "new-content", "PLAYING"))));
        assertNull(loadStatus(receipt, "transport", "*", 0,
                new JSONArray().put(status(8, "foreign-content", "PLAYING"))));
    }

    @Test
    public void loadCancellationAndCompletionNeverAuthorizeFormatFallback() throws Exception {
        for (String reason : new String[]{"FINISHED", "CANCELLED", "INTERRUPTED"}) {
            JSONObject row = status(8, "new-content", "IDLE").put("idleReason", reason);
            assertEquals(CastConnection.LoadDisposition.TERMINAL, CastConnection.loadStatusDisposition(row));
        }
        assertEquals(CastConnection.LoadDisposition.FORMAT_REJECTED, CastConnection.loadStatusDisposition(
                status(8, "new-content", "IDLE").put("idleReason", "ERROR")));
        assertEquals(CastConnection.LoadDisposition.WAIT, CastConnection.loadStatusDisposition(
                status(8, "new-content", "IDLE")));
        assertEquals(CastConnection.LoadDisposition.WAIT, CastConnection.loadStatusDisposition(
                status(8, "new-content", "BUFFERING")));
        assertEquals(CastConnection.LoadDisposition.CONFIRMED, CastConnection.loadStatusDisposition(
                status(8, "new-content", "PAUSED")));
        for (String type : new String[]{"LOAD_FAILED", "LOAD_CANCELLED", "INVALID_REQUEST"}) {
            JSONObject failure = new JSONObject().put("type", type).put("requestId", 21);
            var expected = type.equals("LOAD_FAILED") ? CastConnection.LoadDisposition.FORMAT_REJECTED
                    : CastConnection.LoadDisposition.TERMINAL;
            assertEquals(expected, CastConnection.loadFailureDisposition(
                    frame("transport", "sender-0", MEDIA, failure), failure, "transport", 21));
            assertEquals(CastConnection.LoadDisposition.WAIT, CastConnection.loadFailureDisposition(
                    frame("transport", "sender-0", MEDIA, failure), failure, "transport", 22));
            assertEquals(CastConnection.LoadDisposition.WAIT, CastConnection.loadFailureDisposition(
                    frame("foreign", "sender-0", MEDIA, failure), failure, "transport", 21));
            assertEquals(CastConnection.LoadDisposition.WAIT, CastConnection.loadFailureDisposition(
                    frame("transport", "*", MEDIA, failure), failure, "transport", 21));
            assertEquals(CastConnection.LoadDisposition.WAIT, CastConnection.loadFailureDisposition(
                    frame("transport", "sender-0", RECEIVER, failure), failure, "transport", 21));
        }
    }

    @Test
    public void initialReceiverAdmissionRequiresUniqueIdentifiedDmr() throws Exception {
        var identified = app("app", "transport");
        assertSame(identified, CastConnection.initialReceiverApp(receiver(1, new JSONArray().put(identified))));
        var malformed = app("app", "");
        for (JSONArray rows : new JSONArray[]{
                new JSONArray(), new JSONArray().put(malformed),
                new JSONArray().put(app("", "transport")),
                new JSONArray().put(app("app", "transport").put("transportId", 5)),
                new JSONArray().put(identified).put(malformed),
                new JSONArray().put(identified).put(app("second", "other")),
                new JSONArray().put(identified).put(JSONObject.NULL)}) {
            assertNull(CastConnection.initialReceiverApp(receiver(1, rows)));
        }
        var other = new JSONObject().put("appId", "other");
        assertSame(identified, CastConnection.initialReceiverApp(receiver(1, new JSONArray().put(other).put(identified))));
    }

    @Test
    public void volumeOnlyUpdatePreservesExistingProofButCannotCreateIt() throws Exception {
        var partial = new JSONObject().put("type", "RECEIVER_STATUS").put("requestId", 0)
                .put("status", new JSONObject().put("volume", new JSONObject().put("level", .6)));
        assertNull(CastConnection.initialReceiverApp(partial));
        assertEquals(CastConnection.ReceiverContinuity.PARTIAL,
                CastConnection.receiverContinuity(partial, "app", "transport", false));
        assertEquals(CastConnection.ReceiverContinuity.PARTIAL,
                CastConnection.receiverContinuity(partial, "app", "transport", true));
        assertEquals(CastConnection.ReceiverContinuity.CHANGED,
                CastConnection.receiverContinuity(partial, null, "transport", false));
        for (Object bad : new Object[]{JSONObject.NULL, "wrong", new JSONArray(),
                new JSONArray().put(app("app", "")),
                new JSONArray().put(app("app", "transport")).put(app("app", "")),
                new JSONArray().put(app("app", "new-transport"))}) {
            JSONObject update = new JSONObject().put("type", "RECEIVER_STATUS")
                    .put("status", new JSONObject().put("applications", bad));
            assertEquals(CastConnection.ReceiverContinuity.CHANGED,
                    CastConnection.receiverContinuity(update, "app", "transport", false));
        }
        var full = receiver(0, new JSONArray().put(app("app", "transport")));
        assertEquals(CastConnection.ReceiverContinuity.SAME,
                CastConnection.receiverContinuity(full, "app", "transport", true));

        Wire w = new Wire();
        receiver(w, new JSONArray().put(app("app", "new-transport")));
        w.responses.add(frame("receiver-0", "*", RECEIVER, partial));
        media(w, new JSONArray().put(status(7, "synthetic-content", "PLAYING")));
        assertNotNull(CastConnection.verifyExisting(w, ID));
        assertEquals(4, w.sent.size());
        assertTrue(w.sent.stream().allMatch(v -> v.type().equals("CONNECT") || v.type().equals("GET_STATUS")));

        Wire incomplete = new Wire();
        incomplete.responses.add(frame("receiver-0", "sender-0", RECEIVER, partial.put("requestId", 1)));
        media(incomplete, new JSONArray().put(status(7, "synthetic-content", "PLAYING")));
        assertNull(CastConnection.verifyExisting(incomplete, ID));
        assertEquals(2, incomplete.sent.size());
    }

    @Test
    public void unrelatedFramesCannotRenewReceiverSilenceWindow() throws Exception {
        String heartbeat = "urn:x-cast:com.google.cast.tp.heartbeat";
        JSONObject pong = new JSONObject().put("type", "PONG");
        assertTrue(CastConnection.livenessFrame(frame("receiver-0", "sender-0", heartbeat, pong), null, "PONG"));
        assertTrue(CastConnection.livenessFrame(frame("transport", "*", heartbeat, pong), "transport", "PONG"));
        assertFalse(CastConnection.livenessFrame(frame("foreign", "sender-0", heartbeat, pong), "transport", "PONG"));
        assertFalse(CastConnection.livenessFrame(frame("receiver-0", "other-sender", heartbeat, pong), "transport", "PONG"));
        assertFalse(CastConnection.livenessFrame(frame("receiver-0", "sender-0", heartbeat, pong), "transport", "UNKNOWN"));
        JSONObject own = media(0, new JSONArray().put(status(7, "synthetic-content", "PLAYING")));
        assertTrue(CastConnection.livenessFrame(frame("transport", "*", MEDIA, own), "transport", null));
        assertFalse(CastConnection.livenessFrame(frame("old-transport", "*", MEDIA, own), "transport", null));
        assertFalse(CastConnection.livenessFrame(frame("transport", "*", MEDIA, own), null, null));
        assertFalse(CastConnection.livenessFrame(frame("receiver-0", "*", MEDIA, own), "transport", null));
        assertFalse(CastConnection.livenessFrame(frame("receiver-0", "*", "unknown", own), "transport", null));
        JSONObject receiver = receiver(0, new JSONArray().put(app("app", "transport")));
        assertTrue(CastConnection.livenessFrame(frame("receiver-0", "*", RECEIVER, receiver), "transport", null));
        assertTrue(CastConnection.livenessFrame(frame("receiver-0", "*", CastTransferHint.NAMESPACE, receiver), "transport", null));
        assertFalse(CastConnection.livenessFrame(frame("old-transport", "*", RECEIVER, receiver), "transport", null));

        // Sending another heartbeat, even after a worker scheduling gap, does not
        // constitute an incoming observation or move this absolute silence boundary.
        assertFalse(CastConnection.silenceExpired(15_999, 1_000));
        assertTrue(CastConnection.silenceExpired(16_000, 1_000));
        assertTrue(CastConnection.silenceExpired(60_000, 1_000));
        assertFalse(CastConnection.silenceExpired(60_001, 60_000));
    }

    @Test
    public void explicitActiveStatusQueryIsReadOnlyAndRateLimited() throws Exception {
        JSONObject query = CastConnection.mediaStatusQuery(27);
        assertEquals("GET_STATUS", query.getString("type"));
        assertEquals(27, query.getInt("requestId"));
        assertEquals(2, query.length());
        assertFalse(query.has("mediaSessionId"));
        assertFalse(CastConnection.statusQueryDue(false, 10_000, Long.MIN_VALUE));
        assertTrue(CastConnection.statusQueryDue(true, 10_000, Long.MIN_VALUE));
        assertFalse(CastConnection.statusQueryDue(true, 11_999, 12_000));
        assertTrue(CastConnection.statusQueryDue(true, 12_000, 12_000));
        assertFalse(CastConnection.statusQueryDue(false, 12_001, 12_000));

        // A refresh may return another item or an incomplete observation. It is not
        // new playback authority; the original active-media fence still applies.
        JSONObject foreign = media(27, new JSONArray().put(status(8, "foreign-content", "PLAYING")));
        assertNull(CastConnection.activeMediaUpdate(foreign, 7, "synthetic-content"));
        JSONObject own = media(27, new JSONArray().put(status(7, "synthetic-content", "PAUSED")));
        assertEquals(CastConnection.ActiveMediaDisposition.OBSERVE,
                CastConnection.activeMediaUpdate(own, 7, "synthetic-content").disposition());
        assertNull(CastConnection.activeMediaUpdate(own, 7, null));
    }

    @Test
    public void readOnlyLoadQueryRecoversMissingBroadcastProofWithoutRelaxingIdentity() throws Exception {
        var receipt = new CastConnection.LoadReceipt(21, 7, "new-content", "transport");
        JSONObject partial = new JSONObject().put("mediaSessionId", 8).put("playerState", "PLAYING");
        assertNull(loadStatus(receipt, "transport", "*", 0, new JSONArray().put(partial)));
        JSONObject playing = status(8, "new-content", "PLAYING");
        assertNull(loadStatus(receipt, "transport", "sender-0", 22, new JSONArray().put(playing)));
        receipt.queried(22);
        assertNull(loadStatus(receipt, "transport", "sender-0", 22, new JSONArray().put(partial)));
        assertNull(loadStatus(receipt, "transport", "*", 22, new JSONArray().put(playing)));
        assertNull(loadStatus(receipt, "old-transport", "sender-0", 22, new JSONArray().put(playing)));
        assertNull(loadStatus(receipt, "transport", "sender-0", 22,
                new JSONArray().put(status(7, "new-content", "PLAYING"))));
        assertNull(loadStatus(receipt, "transport", "sender-0", 22,
                new JSONArray().put(status(8, "foreign-content", "PLAYING"))));
        assertNull(loadStatus(receipt, "transport", "sender-0", 22,
                new JSONArray().put(playing).put(status(9, "new-content", "PLAYING"))));
        assertNull(loadStatus(receipt, "transport", "sender-0", 22,
                new JSONArray().put(playing).put(status(8, "foreign-content", "PLAYING"))));
        receipt.queried(23);
        assertNull(loadStatus(receipt, "transport", "sender-0", 22, new JSONArray().put(playing)));
        assertSame(playing, loadStatus(receipt, "transport", "sender-0", 23, new JSONArray().put(playing)));
        assertSame(partial, loadStatus(receipt, "transport", "*", 0, new JSONArray().put(partial)));
        assertFalse(receipt.diagnostic().contains("new-content"));
        assertTrue(receipt.diagnostic().contains("probes=2"));
    }

    @Test
    public void loadQueryCannotConvertAnUnrelatedFailureIntoContentProof() throws Exception {
        var receipt = new CastConnection.LoadReceipt(21, 7, "new-content", "transport");
        receipt.queried(22);
        JSONObject error = new JSONObject().put("mediaSessionId", 8).put("playerState", "IDLE")
                .put("idleReason", "ERROR");
        assertNull(loadStatus(receipt, "transport", "sender-0", 22, new JSONArray().put(error)));
        assertSame(error, loadStatus(receipt, "transport", "sender-0", 21, new JSONArray().put(error)));
        JSONObject partial = new JSONObject().put("mediaSessionId", 8).put("playerState", "PLAYING");
        assertNull(loadStatus(receipt, "transport", "*", 0, new JSONArray().put(partial)));
    }

    @Test
    public void ambiguousLoadStatusCannotEstablishSessionAndCorrelatedErrorDoesNotProveContent() throws Exception {
        var receipt = new CastConnection.LoadReceipt(21, 7, "new-content", "transport");
        JSONObject first = status(8, "new-content", "BUFFERING");
        assertNull(loadStatus(receipt, "transport", "sender-0", 21,
                new JSONArray().put(first).put(status(9, "new-content", "PLAYING"))));
        assertNull(loadStatus(receipt, "transport", "sender-0", 21,
                new JSONArray().put(first).put(status(8, "foreign-content", "PLAYING"))));
        JSONObject partial = new JSONObject().put("mediaSessionId", 8).put("playerState", "PLAYING");
        assertNull(loadStatus(receipt, "transport", "*", 0, new JSONArray().put(partial)));
        JSONObject error = new JSONObject().put("mediaSessionId", 8).put("playerState", "IDLE")
                .put("idleReason", "ERROR");
        assertNull(loadStatus(receipt, "transport", "*", 0, new JSONArray().put(error)));
        assertNotNull(loadStatus(receipt, "transport", "sender-0", 21, new JSONArray().put(error)));
        assertNull(loadStatus(receipt, "transport", "*", 0, new JSONArray().put(partial)));
        assertNotNull(loadStatus(receipt, "transport", "sender-0", 21, new JSONArray().put(first)));
        assertNotNull(loadStatus(receipt, "transport", "*", 0, new JSONArray().put(partial)));
    }

    @Test
    public void activeStatusRequiresOwnTransportAndUnambiguousEstablishedSession() throws Exception {
        JSONObject playing = status(7, "synthetic-content", "PLAYING");
        JSONObject foreign = status(8, "foreign-content", "IDLE");
        JSONObject payload = media(0, new JSONArray().put(foreign).put(playing));
        assertTrue(CastConnection.fromTransport(frame("transport", "*", MEDIA, payload), MEDIA, "transport"));
        assertTrue(CastConnection.fromTransport(frame("transport", "sender-0", MEDIA, payload), MEDIA, "transport"));
        assertFalse(CastConnection.fromTransport(frame("transport", "other", MEDIA, payload), MEDIA, "transport"));
        assertFalse(CastConnection.fromTransport(frame("old-transport", "*", MEDIA, payload), MEDIA, "transport"));
        assertFalse(CastConnection.fromTransport(frame("transport", "*", RECEIVER, payload), MEDIA, "transport"));
        assertSame(playing, CastConnection.activeMediaStatus(payload, 7));
        assertNull(CastConnection.activeMediaStatus(payload, 0));
        assertNull(CastConnection.activeMediaStatus(payload, 9));
        assertNull(CastConnection.activeMediaStatus(media(0, new JSONArray().put(playing)
                .put(status(7, "synthetic-content", "IDLE").put("idleReason", "FINISHED"))), 7));
        assertNull(CastConnection.activeMediaStatus(media(0, new JSONArray().put(playing).put(playing)), 7));
        assertNull(CastConnection.activeMediaStatus(new JSONObject().put("type", "OTHER")
                .put("status", new JSONArray().put(playing)), 7));
        JSONObject partial = new JSONObject().put("mediaSessionId", 7).put("playerState", "PAUSED");
        assertSame(partial, CastConnection.activeMediaStatus(media(0, new JSONArray().put(partial)), 7));
    }

    @Test
    public void terminalMediaCannotBeRevivedByLateOrForeignStatus() throws Exception {
        var playing = status(7, "synthetic-content", "PLAYING");
        var interrupted = status(7, "synthetic-content", "IDLE").put("idleReason", "INTERRUPTED");
        var other = status(8, "foreign-content", "PLAYING");
        var reused = status(7, "foreign-content", "PLAYING");
        var observe = CastConnection.activeMediaUpdate(media(0, new JSONArray().put(playing)),
                7, "synthetic-content");
        assertEquals(CastConnection.ActiveMediaDisposition.OBSERVE, observe.disposition());
        assertSame(playing, observe.status());
        // A partial frame describing only a different item is not proof of takeover.
        assertNull(CastConnection.activeMediaUpdate(media(0, new JSONArray().put(other)),
                7, "synthetic-content"));
        var end = CastConnection.activeMediaUpdate(media(0, new JSONArray().put(interrupted).put(other)),
                7, "synthetic-content");
        assertEquals(CastConnection.ActiveMediaDisposition.TERMINAL, end.disposition());
        assertSame(interrupted, end.status());
        // readActive revokes the content identity before the terminal callback.
        for (JSONObject late : new JSONObject[]{playing, interrupted, other, reused}) {
            assertNull(CastConnection.activeMediaUpdate(media(0, new JSONArray().put(late)), 7, null));
        }
        var replacement = CastConnection.activeMediaUpdate(media(0, new JSONArray().put(reused)),
                7, "synthetic-content");
        assertEquals(CastConnection.ActiveMediaDisposition.REPLACED, replacement.disposition());
    }

    @Test
    public void incompleteIdleReasonDoesNotRevokeEstablishedMedia() throws Exception {
        for (Object reason : new Object[]{null, JSONObject.NULL, "", "UNKNOWN", 1, true}) {
            var row = status(7, "synthetic-content", "IDLE");
            if (reason != null) row.put("idleReason", reason);
            var update = CastConnection.activeMediaUpdate(media(0, new JSONArray().put(row)),
                    7, "synthetic-content");
            assertEquals(CastConnection.ActiveMediaDisposition.OBSERVE, update.disposition());
            assertSame(row, update.status());
        }
        for (String reason : new String[]{"CANCELLED", "INTERRUPTED", "ERROR"}) {
            var row = status(7, "synthetic-content", "IDLE").put("idleReason", reason);
            assertEquals(CastConnection.ActiveMediaDisposition.TERMINAL,
                    CastConnection.activeMediaUpdate(media(0, new JSONArray().put(row)),
                            7, "synthetic-content").disposition());
        }
        var playing = status(7, "synthetic-content", "PLAYING").put("idleReason", "FINISHED");
        assertEquals(CastConnection.ActiveMediaDisposition.OBSERVE,
                CastConnection.activeMediaUpdate(media(0, new JSONArray().put(playing)),
                        7, "synthetic-content").disposition());
    }

    @Test
    public void finishedItemAllowsExplicitNextButNotStaleOrReplayedStatus() throws Exception {
        var finished = status(7, "synthetic-content", "IDLE").put("idleReason", "FINISHED");
        var end = CastConnection.activeMediaUpdate(media(0, new JSONArray().put(finished)),
                7, "synthetic-content");
        assertEquals(CastConnection.ActiveMediaDisposition.FINISHED, end.disposition());
        assertNull(CastConnection.activeMediaUpdate(media(0, new JSONArray().put(finished)), 7, null));
        var next = status(8, "next-content", "PLAYING");
        var late = status(7, "synthetic-content", "PLAYING");
        assertNull(CastConnection.activeMediaUpdate(media(0, new JSONArray().put(late)), 8, "next-content"));
        var update = CastConnection.activeMediaUpdate(media(0, new JSONArray().put(late).put(next)),
                8, "next-content");
        assertEquals(CastConnection.ActiveMediaDisposition.OBSERVE, update.disposition());
        assertSame(next, update.status());
        var partial = new JSONObject().put("mediaSessionId", 8).put("playerState", "PAUSED");
        assertEquals(CastConnection.ActiveMediaDisposition.OBSERVE,
                CastConnection.activeMediaUpdate(media(0, new JSONArray().put(partial)),
                        8, "next-content").disposition());
        assertNull(CastConnection.activeMediaUpdate(media(0, new JSONArray().put(next).put(next)),
                8, "next-content"));
    }

    @Test
    public void announcedTransferCanProveChangedAppWithoutChangingMediaOrSendingControls() throws Exception {
        Wire w = new Wire();
        receiver(w, new JSONArray().put(app("successor-app", "new-transport")));
        media(w, new JSONArray().put(status(7, "synthetic-content", "PLAYING")));
        var proof = CastConnection.verifyExisting(w, ID, true);
        assertNotNull(proof);
        assertEquals("successor-app", proof.appSession());
        assertEquals("new-transport", proof.transport());
        assertEquals(7, proof.status().optInt("mediaSessionId"));
        assertEquals(4, w.sent.size());
        assertTrue(w.sent.stream().allMatch(v -> v.type().equals("CONNECT") || v.type().equals("GET_STATUS")));
    }

    @Test
    public void changedAppRequiresOriginalAnnouncementAndExactUniqueMedia() throws Exception {
        Wire noHint = new Wire();
        receiver(noHint, new JSONArray().put(app("successor-app", "new-transport")));
        assertNull(CastConnection.verifyExisting(noHint, ID));
        assertEquals(CastHandoff.Rejection.APP_SESSION_MISMATCH, noHint.rejection);
        assertEquals(2, noHint.sent.size());
        for (JSONArray rows : new JSONArray[]{
                new JSONArray().put(status(8, "synthetic-content", "PLAYING")),
                new JSONArray().put(status(7, "foreign-content", "PLAYING")),
                new JSONArray().put(status(7, "synthetic-content", "IDLE")),
                new JSONArray().put(status(7, "synthetic-content", "PLAYING"))
                        .put(status(7, "synthetic-content", "PLAYING"))}) {
            Wire w = new Wire();
            receiver(w, new JSONArray().put(app("successor-app", "new-transport")));
            media(w, rows);
            assertNull(CastConnection.verifyExisting(w, ID, true));
            assertEquals(4, w.sent.size());
        }
        Wire extraMedia = new Wire();
        receiver(extraMedia, new JSONArray().put(app("successor-app", "new-transport")));
        media(extraMedia, new JSONArray().put(status(7, "synthetic-content", "PLAYING"))
                .put(status(8, "synthetic-content", "PLAYING")));
        assertNull(CastConnection.verifyExisting(extraMedia, ID, true));
        assertEquals(CastHandoff.Rejection.AMBIGUOUS_MEDIA, extraMedia.rejection);
        Wire ambiguous = new Wire();
        receiver(ambiguous, new JSONArray().put(app("successor-app", "new-transport"))
                .put(app("other-app", "other-transport")));
        assertNull(CastConnection.verifyExisting(ambiguous, ID, true));
        assertEquals(2, ambiguous.sent.size());
        Wire movedAgain = new Wire();
        receiver(movedAgain, new JSONArray().put(app("successor-app", "new-transport")));
        movedAgain.responses.add(frame("receiver-0", "*", RECEIVER,
                receiver(0, new JSONArray().put(app("another-app", "new-transport")))));
        media(movedAgain, new JSONArray().put(status(7, "synthetic-content", "PLAYING")));
        assertNull(CastConnection.verifyExisting(movedAgain, ID, true));
        assertEquals(CastHandoff.Rejection.RECEIVER_MOVED_AGAIN, movedAgain.rejection);
    }

    @Test
    public void cancellationAndUnansweredRequestDoNotAttach() throws Exception {
        Wire cancelled = new Wire();
        cancelled.live = false;
        assertNull(CastConnection.verifyExisting(cancelled, ID));
        assertTrue(cancelled.sent.isEmpty());
        assertEquals(CastHandoff.Rejection.DEADLINE, cancelled.rejection);
        Wire noReceiver = new Wire();
        assertNull(CastConnection.verifyExisting(noReceiver, ID));
        assertEquals(CastHandoff.Rejection.RECEIVER_STATUS_TIMEOUT, noReceiver.rejection);
        Wire noMedia = new Wire();
        receiver(noMedia, new JSONArray().put(app("app", "new-transport")));
        assertNull(CastConnection.verifyExisting(noMedia, ID));
        assertEquals(4, noMedia.sent.size());
        assertEquals(CastHandoff.Rejection.MEDIA_STATUS_TIMEOUT, noMedia.rejection);
    }
}
