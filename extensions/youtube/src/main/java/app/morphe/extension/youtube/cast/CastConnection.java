/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches/pull/5484
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.cast;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.youtube.cast.CastChannel.CastMessage;

/**
 * Sender side of the Cast v2 protocol, used to play media on the Default Media Receiver.
 * <p>
 * The Default Media Receiver is hosted by Google, needs no registration and plays a DASH manifest
 * or a file from a url. Unlike the YouTube receiver, it does not show ads.
 */
final class CastConnection implements Closeable {

    /**
     * The media to load: the title and image the receiver shows, and the position to start at.
     *
     * @param textTracks    Captions the receiver can show.
     * @param activeTrackId Id of the captions to show, or {@link #NO_TRACK}.
     */
    record Media(String title, String imageUrl, double startSeconds, List<TextTrack> textTracks,
                 int activeTrackId) {
    }

    /**
     * WebVTT captions.
     */
    record TextTrack(int id, String url, String language) {
    }

    static final int NO_TRACK = -1;

    interface Listener {
        /** Drain bounded controls on the active reader thread, after handoff verification. */
        default void beforeRead(CastConnection active) throws IOException, JSONException { }

        /**
         * Called on the reader thread with each media status.
         */
        void onMediaStatus(JSONObject status);

        /** Only receiver-reported volume; no optimistic command acknowledgement. */
        default void onVolumeStatus(CastConnection active) { }

        /** Local connection verification is not a new receiver playback observation. */
        default void onHandoffStarted() { }

        /**
         * Called on the reader thread if the receiver could not play the media.
         */
        void onLoadFailed();

        /**
         * Called on the reader thread once the receiver app or the connection has closed.
         */
        void onClosed();
    }

    /**
     * Receiver app that plays a media url, available on every Cast device.
     */
    private static final String DEFAULT_MEDIA_RECEIVER_APP_ID = "CC1AD845";

    private static final String NAMESPACE_CONNECTION = "urn:x-cast:com.google.cast.tp.connection";
    private static final String NAMESPACE_HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat";
    private static final String NAMESPACE_RECEIVER = "urn:x-cast:com.google.cast.receiver";
    private static final String NAMESPACE_MEDIA = "urn:x-cast:com.google.cast.media";
    private boolean multizoneRequested;
    @Nullable private CastTransferHint.Announcement transferHint;

    private static final String SENDER_ID = "sender-0";
    private static final String RECEIVER_ID = "receiver-0";
    private static final int PROTOCOL_VERSION_CASTV2_1_0 = 0;
    private static final int PAYLOAD_TYPE_STRING = 0;
    private static final int METADATA_TYPE_GENERIC = 0;

    private static final int CONNECT_TIMEOUT_MILLISECONDS = 10_000;
    private static final int WRITE_TIMEOUT_MILLISECONDS = 5_000;
    /**
     * The receiver closes the connection if it receives no ping for a while.
     */
    private static final int HEARTBEAT_INTERVAL_MILLISECONDS = 5_000;
    /**
     * Time without any message, pongs included, after which the device is taken to be gone.
     */
    private static final int SILENCE_TIMEOUT_MILLISECONDS = 3 * HEARTBEAT_INTERVAL_MILLISECONDS;
    /**
     * How long a read waits for a message, so the reader can stop to load another video.
     */
    private static final int READ_TIMEOUT_MILLISECONDS = 500;
    private static final int LAUNCH_TIMEOUT_MILLISECONDS = 20_000;
    /**
     * Time for the receiver to start playing after a load, including its first buffering.
     */
    private static final int LOAD_TIMEOUT_MILLISECONDS = 45_000;
    private static final int LOAD_FIRST_PROBE_MILLISECONDS = 1_000;
    private static final int LOAD_PROBE_INTERVAL_MILLISECONDS = 5_000;
    // Explicit lounge refreshes can arrive in bursts. No background polling is introduced.
    private static final int ACTIVE_STATUS_QUERY_INTERVAL_MILLISECONDS = 2_000;
    private static final int MAX_MESSAGE_BYTES = 64 * 1024;

    private final Socket rawSocket;
    private final SSLSocket socket;
    // Socket.getLocalAddress() may return a wildcard after close; preserve continuity evidence.
    private final InetAddress localAddress;
    private final DataInputStream input;
    private final DataOutputStream output;
    private final byte[] peerCertificate;
    private final CastFrameReader frames = new CastFrameReader(MAX_MESSAGE_BYTES);
    private final Object verificationLock = new Object();
    @Nullable
    private ScheduledFuture<?> verificationTimeout;
    private boolean verificationFinished;
    private boolean verificationExpired;
    private long verificationDeadline;
    private final AtomicInteger requestId = new AtomicInteger(1);

    @Nullable
    private volatile String transportId;
    @Nullable
    private volatile String sessionId;
    @Nullable
    private volatile String activeContentId;
    private volatile boolean commandsSuspended;
    // Retirement revokes normal writers without waiting on the socket output monitor.
    private volatile boolean retiring;
    @Nullable private volatile Thread terminalWriter;
    private volatile int mediaSessionId;
    private volatile CastVolumeState volumeState = CastVolumeState.UNKNOWN;
    private volatile boolean closed;
    /**
     * If {@link #readUntilClosed} or {@link #loadAndWait} returns, to load another video.
     */
    private volatile boolean stopReading;
    private long lastPingTime = monotonicMillis() - HEARTBEAT_INTERVAL_MILLISECONDS;
    private long lastMessageTime = monotonicMillis();
    private long nextActiveStatusQuery = Long.MIN_VALUE;
    /**
     * Request id of the last load. Failures of other requests do not end the cast.
     */
    private int activeLoadRequestId = -1;

    CastConnection(InetAddress host, int port) throws IOException {
        this(host, port, CONNECT_TIMEOUT_MILLISECONDS, null, null, 0);
    }

    /** Recovery accepts only the exact TLS peer already used for this cast (continuity pin). */
    CastConnection(InetAddress host, int port, int timeoutMilliseconds, @Nullable byte[] expectedPeer,
                   @Nullable ScheduledExecutorService timeouts, long deadlineNanos) throws IOException {
        Socket raw = new Socket();
        SSLSocket candidate = null;
        try {
            // The upstream initial connection uses a self-signed certificate. Reattachment must
            // not expand that trust to a new peer, even if discovery advertises the same host.
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[]{new TrustAllManager()}, null);
            if (timeouts != null) {
                long remaining = deadlineNanos - System.nanoTime();
                if (remaining <= 0) {
                    throw new IOException("Cast verification deadline elapsed");
                }
                verificationDeadline = deadlineNanos;
                verificationTimeout = timeouts.schedule(() -> expireVerification(raw),
                        remaining, TimeUnit.NANOSECONDS);
            }
            // A read timeout alone is not an absolute connect/handshake deadline. Closing
            // the underlying TCP socket also interrupts TLS I/O without taking a TLS lock.
            candidate = CastIoDeadline.run(raw, timeoutMilliseconds, () -> {
                raw.connect(new InetSocketAddress(host, port), timeoutMilliseconds);
                SSLSocket tls = (SSLSocket) context.getSocketFactory()
                        .createSocket(raw, host.getHostAddress(), port, true);
                try {
                    tls.setSoTimeout(timeoutMilliseconds);
                    tls.startHandshake();
                    tls.setSoTimeout(Math.min(timeoutMilliseconds, READ_TIMEOUT_MILLISECONDS));
                    return tls;
                } catch (IOException | RuntimeException ex) {
                    CastIoDeadline.abort(raw);
                    CastIoDeadline.abort(tls);
                    throw ex;
                }
            });
            byte[] certificate = candidate.getSession().getPeerCertificates()[0].getEncoded();
            if (expectedPeer != null && !MessageDigest.isEqual(expectedPeer, certificate)) {
                throw new CastHandoff.ProofFailure(CastHandoff.Rejection.TLS_PEER_CHANGED);
            }
            rawSocket = raw;
            socket = candidate;
            localAddress = candidate.getLocalAddress();
            input = new DataInputStream(socket.getInputStream());
            output = new DataOutputStream(socket.getOutputStream());
            peerCertificate = certificate;
        } catch (IOException | GeneralSecurityException | RuntimeException ex) {
            cancelVerification();
            CastIoDeadline.abort(raw);
            if (candidate != null) CastIoDeadline.abort(candidate);
            if (ex instanceof CastHandoff.ProofFailure failure) throw failure;
            throw new IOException("Could not establish Cast connection", ex);
        }
    }

    private void expireVerification(Socket candidate) {
        synchronized (verificationLock) {
            if (verificationFinished) {
                return;
            }
            verificationExpired = true;
        }
        try {
            candidate.close();
        } catch (IOException ignored) { }
    }

    /** The timeout and the service's ownership CAS must both permit publication. */
    boolean claimVerification() {
        synchronized (verificationLock) {
            if (verificationTimeout == null || verificationFinished || verificationExpired || closed
                    || rawSocket.isClosed() || socket.isClosed() || verificationDeadline - System.nanoTime() <= 0) {
                return false;
            }
            verificationFinished = true;
            verificationTimeout.cancel(false);
            return true;
        }
    }

    private void cancelVerification() {
        synchronized (verificationLock) {
            verificationFinished = true;
            if (verificationTimeout != null) {
                verificationTimeout.cancel(false);
            }
        }
    }

    private static long monotonicMillis() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
    }

    byte[] getPeerCertificate() {
        return peerCertificate.clone();
    }

    int getRemotePort() {
        return socket.getPort();
    }

    CastHandoff.Identity handoffIdentity() {
        return new CastHandoff.Identity(sessionId, mediaSessionId, activeContentId, transportId);
    }

    boolean canControl() {
        return !closed && !commandsSuspended && !retiring;
    }

    boolean hasControllableMedia() {
        return canControl() && handoffIdentity().valid();
    }

    /**
     * Volume of the device, from 0 to 1, as last reported.
     */
    double getVolumeLevel() {
        return volumeState.level();
    }

    CastVolumeState getVolumeState() {
        return volumeState;
    }

    /**
     * Address of this device on the network of the Cast device.
     */
    InetAddress getLocalAddress() {
        return localAddress;
    }

    /**
     * Starts the Default Media Receiver and connects to it. Blocks until it runs.
     */
    void launch() throws IOException, JSONException {
        beginReadWindow();
        send(RECEIVER_ID, NAMESPACE_CONNECTION, new JSONObject().put("type", "CONNECT"));
        final int launchRequest = requestId.getAndIncrement();
        send(RECEIVER_ID, NAMESPACE_RECEIVER, new JSONObject()
                .put("type", "LAUNCH")
                .put("appId", DEFAULT_MEDIA_RECEIVER_APP_ID)
                .put("requestId", launchRequest));

        final long deadline = monotonicMillis() + LAUNCH_TIMEOUT_MILLISECONDS;
        while (transportId == null) {
            if (monotonicMillis() > deadline) {
                throw new IOException("Default Media Receiver did not start");
            }
            pingIfDue();
            @Nullable CastMessage message = read();
            if (message == null) {
                continue;
            }
            if (!fromReceiver(message)) {
                continue;
            }
            JSONObject payload = new JSONObject(message.getPayloadUtf8());
            if ("LAUNCH_ERROR".equals(payload.optString("type"))
                    && SENDER_ID.equals(message.getDestinationId())
                    && payload.optInt("requestId", -1) == launchRequest) {
                throw new IOException("Receiver launch rejected");
            }
            // Ignore directed replies belonging to unrelated receiver requests.
            int reply = payload.optInt("requestId", 0);
            if (reply == 0 || (reply == launchRequest && SENDER_ID.equals(message.getDestinationId()))) {
                readApp(payload);
            }
        }
        send(transportId, NAMESPACE_CONNECTION, new JSONObject().put("type", "CONNECT"));
    }

    /** Reject a LOAD or load completion when the worker already knows the request is stale. */
    static boolean loadAllowed(boolean closed, boolean stopReading, BooleanSupplier stillRequested) {
        return !closed && !stopReading && !Thread.currentThread().isInterrupted()
                && stillRequested.getAsBoolean();
    }

    enum LoadDisposition { WAIT, CONFIRMED, FORMAT_REJECTED, TERMINAL }

    static LoadDisposition loadStatusDisposition(JSONObject status) {
        String state = status.optString("playerState");
        if ("PLAYING".equals(state) || "PAUSED".equals(state)) return LoadDisposition.CONFIRMED;
        String reason = status.optString("idleReason");
        if (CastPlaybackSnapshot.State.terminalState(state, reason) == null) return LoadDisposition.WAIT;
        // Only an explicit media error permits the existing alternate-format path.
        // Cancellation, interruption and natural completion are not format rejection.
        return "ERROR".equals(reason) ? LoadDisposition.FORMAT_REJECTED : LoadDisposition.TERMINAL;
    }

    static LoadDisposition loadFailureDisposition(CastMessage frame, JSONObject payload,
                                                  String transport, int request) {
        if (request <= 0 || !fromTransport(frame, NAMESPACE_MEDIA, transport)
                || !SENDER_ID.equals(frame.getDestinationId())
                || payload.optInt("requestId", -1) != request) return LoadDisposition.WAIT;
        return switch (payload.optString("type")) {
            case "LOAD_FAILED" -> LoadDisposition.FORMAT_REJECTED;
            case "LOAD_CANCELLED", "INVALID_REQUEST" -> LoadDisposition.TERMINAL;
            default -> LoadDisposition.WAIT;
        };
    }

    /** One explicit LOAD: positive media session and exact content before accepting partial status. */
    static final class LoadReceipt {
        private final int request;
        private final int previousSession;
        private final String content;
        private final String transport;
        private int confirmedSession;
        private int probeRequest;
        private int probes;
        private int statusFrames;
        private int matchedFrames;
        private int missingContentRows;
        private int mismatchedContentRows;
        private int previousSessionRows;

        LoadReceipt(int request, int previousSession, String content, String transport) {
            this.request = request;
            this.previousSession = previousSession;
            this.content = content;
            this.transport = transport;
        }

        /** Only the newest explicit read-only query may supply an additional correlated receipt. */
        void queried(int query) {
            if (query <= 0 || query == request || query == probeRequest)
                throw new IllegalArgumentException("Invalid load status query");
            probeRequest = query;
            probes++;
        }

        String diagnostic() {
            return "probes=" + probes + " status_frames=" + statusFrames
                    + " matched_frames=" + matchedFrames + " missing_content_rows=" + missingContentRows
                    + " mismatched_content_rows=" + mismatchedContentRows
                    + " previous_session_rows=" + previousSessionRows;
        }

        @Nullable
        JSONObject observe(CastMessage frame, JSONObject payload) throws JSONException {
            if (!NAMESPACE_MEDIA.equals(frame.getNamespace()) || !frame.getSourceId().equals(transport)
                    || !forThisSender(frame) || !"MEDIA_STATUS".equals(payload.optString("type"))) return null;
            statusFrames++;
            int reply = payload.optInt("requestId", 0);
            boolean probe = probeRequest != 0 && reply == probeRequest;
            if (reply != 0 && reply != request && !probe) return null;
            if ((reply == request || probe) && !SENDER_ID.equals(frame.getDestinationId())) return null;
            JSONArray statuses = payload.optJSONArray("status");
            if (statuses == null) return null;
            JSONObject matched = null;
            int candidateSession = 0;
            for (int i = 0; i < statuses.length(); i++) {
                JSONObject status = statuses.optJSONObject(i);
                if (status == null) continue;
                int id = status.optInt("mediaSessionId", -1);
                if (id <= 0) continue;
                if (id == previousSession) {
                    previousSessionRows++;
                    continue;
                }
                if (confirmedSession != 0 && id != confirmedSession) continue;
                JSONObject media = status.optJSONObject("media");
                boolean hasContent = media != null && media.has("contentId");
                if (hasContent && !content.equals(media.optString("contentId"))) {
                    mismatchedContentRows++;
                    if (id == confirmedSession) return null;
                    continue;
                }
                if (!hasContent) missingContentRows++;
                // A fresh query is additional evidence only when it reports the exact content.
                // Partial broadcasts remain admissible after the original content proof.
                if (probe && !hasContent) continue;
                boolean correlatedError = reply == request && "IDLE".equals(status.optString("playerState"))
                        && "ERROR".equals(status.optString("idleReason"));
                if (!hasContent && confirmedSession == 0 && !correlatedError) continue;
                if (matched != null) return null; // No arbitrary first-row selection.
                matched = status;
                candidateSession = id;
            }
            if (matched == null) return null;
            // Conflicting duplicate rows for the selected session invalidate the frame.
            int count = 0;
            for (int i = 0; i < statuses.length(); i++) {
                JSONObject row = statuses.optJSONObject(i);
                if (row != null && row.optInt("mediaSessionId", -1) == candidateSession) count++;
            }
            if (count != 1) return null;
            JSONObject selectedMedia = matched.optJSONObject("media");
            if (selectedMedia != null && content.equals(selectedMedia.optString("contentId"))) {
                confirmedSession = candidateSession;
            }
            matchedFrames++;
            return matched;
        }
    }

    /**
     * Loads the media and waits until it plays. Blocks the calling thread.
     *
     * @return True for confirmed playback, false for a rejected or superseded load.
     * An unconfirmed timeout is not a rejection and must not trigger another format LOAD.
     */
    boolean loadAndWait(String url, String contentType, Media media, Listener listener,
                        BooleanSupplier stillRequested) throws IOException, JSONException {
        if (!loadAllowed(closed, stopReading, stillRequested)) return false;
        activeContentId = null;
        transferHint = null; // No endpoint hint survives an explicit new media load.
        final int loadRequestId = requestId.getAndIncrement();
        // Media loaded into a running receiver app replaces the media of the previous load.
        final int previousSessionId = mediaSessionId;
        final String expectedAppSession = sessionId;
        final String expectedTransport = transportId;
        LoadReceipt receipt = new LoadReceipt(loadRequestId, previousSessionId, url, expectedTransport);
        // Stream preparation is an intentional period without reads. Give this explicit
        // request one new observation window, not a new one for every outgoing PING.
        beginReadWindow();
        send(transportId, NAMESPACE_MEDIA, new JSONObject()
                .put("type", "LOAD")
                .put("requestId", loadRequestId)
                .put("media", new JSONObject()
                        .put("contentId", url)
                        .put("contentType", contentType)
                        .put("streamType", "BUFFERED")
                        .put("metadata", new JSONObject()
                                .put("metadataType", METADATA_TYPE_GENERIC)
                                .put("title", media.title())
                                .put("images", new JSONArray().put(new JSONObject().put("url", media.imageUrl()))))
                        .put("tracks", textTracks(media.textTracks())))
                .put("activeTrackIds", activeTrackIds(media.activeTrackId()))
                .put("autoplay", true)
                .put("currentTime", media.startSeconds()));

        activeLoadRequestId = loadRequestId;
        final long started = monotonicMillis();
        final long deadline = started + LOAD_TIMEOUT_MILLISECONDS;
        long nextProbe = started + LOAD_FIRST_PROBE_MILLISECONDS;
        while (monotonicMillis() < deadline) {
            if (!loadAllowed(closed, stopReading, stillRequested)) {
                // Another video is loaded instead.
                stopReading = false;
                return false;
            }
            pingIfDue();
            long now = monotonicMillis();
            if (now >= nextProbe && now < deadline) {
                // A receiver may start playback yet provide only partial unsolicited status.
                // Ask the already connected app for current media; never repeat LOAD here.
                if (!loadAllowed(closed, stopReading, stillRequested)) return false;
                int query = requestId.getAndIncrement();
                receipt.queried(query);
                send(expectedTransport, NAMESPACE_MEDIA, mediaStatusQuery(query));
                nextProbe = now + LOAD_PROBE_INTERVAL_MILLISECONDS;
            }
            @Nullable CastMessage message = read();
            if (message == null) {
                continue;
            }
            JSONObject payload = new JSONObject(message.getPayloadUtf8());
            switch (payload.optString("type")) {
                case "MEDIA_STATUS" -> {
                    JSONObject status = receipt.observe(message, payload);
                    if (status == null) continue;
                    if (!loadAllowed(closed, stopReading, stillRequested)) return false;
                    mediaSessionId = status.getInt("mediaSessionId");
                    LoadDisposition disposition = loadStatusDisposition(status);
                    if (disposition == LoadDisposition.CONFIRMED) {
                        activeContentId = url;
                        listener.onMediaStatus(status);
                        Logger.printInfo(() -> "Cast load CONFIRMED " + receipt.diagnostic());
                        return true;
                    }
                    if (disposition == LoadDisposition.TERMINAL) {
                        activeLoadRequestId = -1;
                        commandsSuspended = true;
                        listener.onMediaStatus(status);
                        throw new IOException("Cast load ended before confirmation");
                    }
                    listener.onMediaStatus(status);
                    if (disposition == LoadDisposition.FORMAT_REJECTED) {
                        activeLoadRequestId = -1;
                        return false;
                    }
                }
                case "LOAD_FAILED", "LOAD_CANCELLED", "INVALID_REQUEST" -> {
                    LoadDisposition disposition = loadFailureDisposition(message, payload, expectedTransport, loadRequestId);
                    if (disposition == LoadDisposition.WAIT) continue;
                    if (!loadAllowed(closed, stopReading, stillRequested)) return false;
                    activeLoadRequestId = -1;
                    if (disposition == LoadDisposition.FORMAT_REJECTED) {
                        Logger.printInfo(() -> "Receiver rejected the media format");
                        return false;
                    }
                    commandsSuspended = true;
                    throw new IOException("Cast load cancelled or invalid; no format retry");
                }
                case "RECEIVER_STATUS" -> {
                    if (!fromReceiver(message)) {
                        continue;
                    }
                    if (receiverContinuity(payload, expectedAppSession, expectedTransport, false)
                            == ReceiverContinuity.CHANGED) {
                        throw new IOException("Receiver app changed during load");
                    }
                    if (readVolume(payload)) listener.onVolumeStatus(this);
                }
                case "CLOSE" -> {
                    if (isSessionClose(message, expectedTransport)) {
                        activeLoadRequestId = -1;
                        commandsSuspended = true;
                        throw new IOException("Receiver channel closed during load");
                    }
                }
            }
        }
        if (!loadAllowed(closed, stopReading, stillRequested)) return false;
        activeLoadRequestId = -1;
        Logger.printInfo(() -> "Receiver did not start playing in time; Cast load UNCONFIRMED "
                + receipt.diagnostic());
        // Playback may already exist. A timeout is not proof of a failed format.
        throw new IOException("Cast load status unconfirmed");
    }

    /**
     * Shows the captions, or no captions for {@link #NO_TRACK}.
     */
    void setActiveTextTrack(int trackId) throws IOException, JSONException {
        if (transportId == null || mediaSessionId == 0) {
            return;
        }
        sendControl(transportId, NAMESPACE_MEDIA, new JSONObject()
                .put("type", "EDIT_TRACKS_INFO")
                .put("mediaSessionId", mediaSessionId)
                .put("requestId", requestId.getAndIncrement())
                .put("activeTrackIds", activeTrackIds(trackId)));
    }

    private static JSONArray textTracks(List<TextTrack> tracks) throws JSONException {
        JSONArray array = new JSONArray();
        for (TextTrack track : tracks) {
            array.put(new JSONObject()
                    .put("trackId", track.id())
                    .put("type", "TEXT")
                    .put("subtype", "SUBTITLES")
                    .put("trackContentId", track.url())
                    .put("trackContentType", "text/vtt")
                    .put("language", track.language()));
        }
        return array;
    }

    private static JSONArray activeTrackIds(int trackId) {
        JSONArray array = new JSONArray();
        if (trackId != NO_TRACK) {
            array.put(trackId);
        }
        return array;
    }

    /**
     * Makes {@link #readUntilClosed} or {@link #loadAndWait} return, such as to load another video into the
     * receiver app.
     */
    void stopReading() {
        stopReading = true;
    }

    void clearStopReading() {
        stopReading = false;
    }

    boolean isClosed() {
        return closed;
    }

    void play() throws IOException, JSONException {
        sendMediaCommand("PLAY", null);
    }

    void pause() throws IOException, JSONException {
        sendMediaCommand("PAUSE", null);
    }

    void seek(double seconds) throws IOException, JSONException {
        sendMediaCommand("SEEK", seconds);
    }

    /** Adapted from the upstream shared CastConnection.requestStatus (Morphe #6159).
     * Unlike a playback command, the query deliberately does not name a media session ID.
     * Only the owning reader worker may request a refresh of an already verified item.
     */
    void requestStatus() throws IOException, JSONException {
        long now = monotonicMillis();
        if (!statusQueryDue(hasControllableMedia() && !stopReading, now, nextActiveStatusQuery)) return;
        nextActiveStatusQuery = now + ACTIVE_STATUS_QUERY_INTERVAL_MILLISECONDS;
        sendControl(transportId, NAMESPACE_MEDIA, mediaStatusQuery(requestId.getAndIncrement()));
    }

    static boolean statusQueryDue(boolean controllable, long now, long next) {
        return controllable && now >= next;
    }

    static JSONObject mediaStatusQuery(int request) throws JSONException {
        return new JSONObject().put("type", "GET_STATUS").put("requestId", request);
    }

    /**
     * Sets the volume of the device, from 0 to 1.
     */
    void setVolume(double level) throws IOException, JSONException {
        sendControl(RECEIVER_ID, NAMESPACE_RECEIVER, new JSONObject()
                .put("type", "SET_VOLUME")
                .put("volume", new JSONObject().put("level", level))
                .put("requestId", requestId.getAndIncrement()));
    }

    /** Revoke the old command path before the service publishes a successor. */
    void retire() {
        retiring = true;
    }

    /**
     * Only after the old reader/loader has exited. The same transport proves current media
     * ownership before attempting one app STOP. Local socket close alone is not confirmation.
     */
    boolean stopReceiverAppConfirmed(ScheduledExecutorService deadlines, long deadlineNanos)
            throws IOException, JSONException {
        if (!retiring || closed || commandsSuspended || !handoffIdentity().valid()) return false;
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0) return false;
        terminalWriter = Thread.currentThread();
        ScheduledFuture<?> timeout = deadlines.schedule(this::close, remaining, TimeUnit.NANOSECONDS);
        try {
            return verifyTerminalStop(terminalWire(deadlineNanos), handoffIdentity());
        } finally {
            terminalWriter = null;
            timeout.cancel(false);
        }
    }

    private HandoffWire terminalWire(long deadlineNanos) {
        return new HandoffWire() {
            @Override public void send(String destination, String namespace, JSONObject payload) throws IOException {
                CastConnection.this.send(destination, namespace, payload);
            }
            @Override public CastMessage read() throws IOException, JSONException {
                return CastConnection.this.read();
            }
            @Override public int nextRequestId() { return requestId.getAndIncrement(); }
            @Override public boolean live() { return beforeDeadline(deadlineNanos); }
        };
    }

    /** Test seam uses the original receiver/media verifier and the actual STOP receipt parser. */
    static boolean verifyTerminalStop(HandoffWire wire, CastHandoff.Identity expected)
            throws IOException, JSONException {
        HandoffProof proof = verifyExisting(wire, expected, false, true);
        if (proof == null || !expected.appSessionId().equals(proof.appSession())
                || expected.transportId() == null || !expected.transportId().equals(proof.transport())
                || !wire.live()) return false;
        int stopRequest = wire.nextRequestId();
        wire.send(RECEIVER_ID, NAMESPACE_RECEIVER, new JSONObject().put("type", "STOP")
                .put("sessionId", expected.appSessionId()).put("requestId", stopRequest));
        // STOP may be followed by an unsolicited receiver status instead of a directed ACK.
        // Query the full receiver status on the same connection, after the one STOP.
        if (!wire.live()) return false;
        int statusRequest = wire.nextRequestId();
        wire.send(RECEIVER_ID, NAMESPACE_RECEIVER, new JSONObject().put("type", "GET_STATUS")
                .put("requestId", statusRequest));
        return awaitTerminalReceipt(wire, statusRequest, expected.appSessionId());
    }

    /**
     * No inference of termination from a timeout, broadcast, malformed status or partial
     * media reply. Require a directed correlated full receiver status. The receiver schema
     * permits the applications field to be absent in an idle state; distinguish absent from
     * malformed, and require a recognizable volume object in that representation.
     */
    private static boolean awaitTerminalReceipt(HandoffWire wire, int request, @Nullable String oldSession)
            throws IOException, JSONException {
        while (wire.live()) {
            CastMessage message = wire.read();
            if (message == null || !fromReceiver(message) || !SENDER_ID.equals(message.getDestinationId())) continue;
            JSONObject payload = new JSONObject(message.getPayloadUtf8());
            if (payload.optInt("requestId", -1) != request) continue;
            if (!"RECEIVER_STATUS".equals(payload.optString("type"))) return false;
            JSONObject status = payload.optJSONObject("status");
            JSONArray applications = status == null ? null : status.optJSONArray("applications");
            if (status == null) return false;
            if (applications == null) {
                if (status.has("applications")) return false;
                JSONObject volume = status.optJSONObject("volume");
                return volume != null && (volume.opt("muted") instanceof Boolean
                        || volume.opt("level") instanceof Number number
                        && CastVolumeState.validLevel(number.doubleValue())) && wire.live();
            }
            if (oldSession == null || oldSession.isEmpty()) return applications.length() == 0 && wire.live();
            for (int i = 0; i < applications.length(); i++) {
                JSONObject application = applications.optJSONObject(i);
                if (application == null || !(application.opt("sessionId") instanceof String session)
                        || session.isEmpty() || oldSession.equals(session)) return false;
            }
            return wire.live();
        }
        return false;
    }

    /**
     * A later deliberate start may recheck an unconfirmed retirement using only the
     * original endpoint, exact continuity certificate and local network address.
     * This is a read-only status probe, not a second STOP or a receiver adoption.
     */
    boolean confirmRetiredAppAbsent(ScheduledExecutorService deadlines, long deadlineNanos)
            throws IOException, JSONException {
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0) return false;
        try (CastConnection probe = new CastConnection(socket.getInetAddress(), socket.getPort(),
                (int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)),
                peerCertificate, deadlines, deadlineNanos)) {
            if (!CastHandoff.sameHost(getLocalAddress(), probe.getLocalAddress())) return false;
            HandoffWire wire = probe.terminalWire(deadlineNanos);
            if (!wire.live()) return false;
            wire.send(RECEIVER_ID, NAMESPACE_CONNECTION, new JSONObject().put("type", "CONNECT"));
            int request = wire.nextRequestId();
            wire.send(RECEIVER_ID, NAMESPACE_RECEIVER, new JSONObject().put("type", "GET_STATUS")
                    .put("requestId", request));
            return awaitTerminalReceipt(wire, request, sessionId);
        }
    }

    enum ReadEnd { NEXT, HANDOFF, TERMINAL, FAILED }

    /**
     * Active playback can lose its transport without losing its media session. Only the worker
     * may verify a new endpoint; no close notification is emitted during verification.
     */
    ReadEnd readUntilClosed(Listener listener) {
        ReadEnd result = readActive(listener);
        if (result != ReadEnd.HANDOFF) {
            listener.onClosed();
        }
        return result;
    }

    private ReadEnd handoffOrEnd() {
        commandsSuspended = true;
        return !closed && handoffIdentity().valid() ? ReadEnd.HANDOFF : ReadEnd.TERMINAL;
    }

    private ReadEnd readActive(Listener listener) {
        try {
            // Read-only platform status request; no membership writes. Other senders' grouping
            // changes may also be reported to this connection as PLAYBACK_SESSION_UPDATED.
            if (!multizoneRequested && handoffIdentity().valid()) {
                multizoneRequested = true;
                send(RECEIVER_ID, CastTransferHint.NAMESPACE, new JSONObject().put("type", "GET_STATUS")
                        .put("requestId", requestId.getAndIncrement()));
            }
            while (!closed && !Thread.currentThread().isInterrupted()) {
                if (stopReading) {
                    stopReading = false;
                    return ReadEnd.NEXT;
                }
                listener.beforeRead(this);
                if (stopReading) continue;
                pingIfDue();
                @Nullable CastMessage message = read();
                if (message == null) {
                    continue;
                }
                if (CastTransferHint.NAMESPACE.equals(message.getNamespace())) {
                    if (observeTransfer(message, handoffIdentity())
                            && transferHint.port() != getRemotePort()) return handoffOrEnd();
                    continue;
                }
                JSONObject payload = new JSONObject(message.getPayloadUtf8());
                switch (payload.optString("type")) {
                    case "MEDIA_STATUS" -> {
                        if (!fromApp(message, NAMESPACE_MEDIA)) {
                            continue;
                        }
                        ActiveMediaUpdate update = activeMediaUpdate(payload, mediaSessionId, activeContentId);
                        if (update == null) continue;
                        if (update.disposition() == ActiveMediaDisposition.REPLACED) {
                            commandsSuspended = true;
                            return ReadEnd.TERMINAL;
                        }
                        if (update.disposition() != ActiveMediaDisposition.OBSERVE) {
                            // A finished item may keep the app connection for the next explicit LOAD,
                            // but neither late status nor a delayed old LOAD failure may revive it.
                            activeContentId = null;
                            activeLoadRequestId = -1;
                        }
                        if (update.disposition() == ActiveMediaDisposition.TERMINAL) {
                            commandsSuspended = true;
                        }
                        listener.onMediaStatus(update.status());
                        if (update.disposition() == ActiveMediaDisposition.TERMINAL) {
                            return ReadEnd.TERMINAL;
                        }
                    }
                    case "RECEIVER_STATUS" -> {
                        if (!fromReceiver(message)) {
                            continue;
                        }
                        if (receiverContinuity(payload, sessionId, transportId, false)
                                == ReceiverContinuity.CHANGED) {
                            return handoffOrEnd();
                        }
                        if (readVolume(payload) && activeContentId != null) listener.onVolumeStatus(this);
                    }
                    case "LOAD_FAILED", "LOAD_CANCELLED", "INVALID_REQUEST" -> {
                        if (fromApp(message, NAMESPACE_MEDIA) && SENDER_ID.equals(message.getDestinationId())
                                && activeLoadRequestId >= 0 && payload.optInt("requestId", -1) == activeLoadRequestId) {
                            listener.onLoadFailed();
                            return ReadEnd.FAILED;
                        }
                    }
                    case "CLOSE" -> {
                        if (isSessionClose(message, transportId)) {
                            return handoffOrEnd();
                        }
                    }
                }
            }
        } catch (IOException ex) {
            if (!closed && !Thread.currentThread().isInterrupted()) {
                return handoffOrEnd();
            }
        } catch (JSONException ex) {
            Logger.printInfo(() -> "Invalid Cast status", ex);
            return ReadEnd.FAILED;
        }
        return ReadEnd.TERMINAL;
    }

    static boolean isSessionClose(CastMessage message, String transport) {
        return forThisSender(message) && NAMESPACE_CONNECTION.equals(message.getNamespace())
                && (RECEIVER_ID.equals(message.getSourceId()) || message.getSourceId().equals(transport));
    }

    static boolean fromTransport(CastMessage message, String namespace, String transport) {
        return forThisSender(message) && namespace.equals(message.getNamespace())
                && message.getSourceId().equals(transport);
    }

    private boolean fromApp(CastMessage message, String namespace) {
        return fromTransport(message, namespace, transportId);
    }

    private static boolean fromReceiver(CastMessage message) {
        return fromTransport(message, NAMESPACE_RECEIVER, RECEIVER_ID);
    }

    enum ActiveMediaDisposition { OBSERVE, FINISHED, TERMINAL, REPLACED }

    record ActiveMediaUpdate(JSONObject status, ActiveMediaDisposition disposition) { }

    /**
     * A read-only status can describe an old or foreign item even on the current transport.
     * Only the exact established media may advance playback. After its terminal observation,
     * a new explicit LOAD (or verified handoff of live media) must establish the next identity.
     */
    @Nullable
    static ActiveMediaUpdate activeMediaUpdate(JSONObject payload, int session, @Nullable String content) {
        if (content == null) return null;
        JSONObject status = activeMediaStatus(payload, session);
        if (status == null) return null;
        JSONObject media = status.optJSONObject("media");
        if (media != null && media.has("contentId") && !content.equals(media.optString("contentId"))) {
            return new ActiveMediaUpdate(status, ActiveMediaDisposition.REPLACED);
        }
        CastPlaybackSnapshot.State terminal = CastPlaybackSnapshot.State.terminalState(
                status.optString("playerState"), status.optString("idleReason"));
        if (terminal != null) {
            return new ActiveMediaUpdate(status, terminal == CastPlaybackSnapshot.State.ENDED
                    ? ActiveMediaDisposition.FINISHED : ActiveMediaDisposition.TERMINAL);
        }
        return new ActiveMediaUpdate(status, ActiveMediaDisposition.OBSERVE);
    }

    /** Only one unambiguous row may update a previously established media session. */
    @Nullable
    static JSONObject activeMediaStatus(JSONObject payload, int session) {
        if (session <= 0 || !"MEDIA_STATUS".equals(payload.optString("type"))) return null;
        JSONArray statuses = payload.optJSONArray("status");
        if (statuses == null) return null;
        JSONObject matched = null;
        for (int i = 0; i < statuses.length(); i++) {
            JSONObject status = statuses.optJSONObject(i);
            if (status == null || status.optInt("mediaSessionId", -1) != session) continue;
            if (matched != null) return null;
            matched = status;
        }
        return matched;
    }

    @Nullable
    private static JSONObject matchingApp(JSONObject payload, @Nullable String expectedSession)
            throws JSONException {
        if (expectedSession == null || expectedSession.isEmpty()) {
            return null;
        }
        JSONArray apps = payload.getJSONObject("status").optJSONArray("applications");
        JSONObject matched = null;
        if (apps != null) {
            for (int i = 0; i < apps.length(); i++) {
                JSONObject app = apps.optJSONObject(i);
                if (app == null) return null;
                if (DEFAULT_MEDIA_RECEIVER_APP_ID.equals(app.optString("appId"))
                        && expectedSession.equals(app.opt("sessionId"))) {
                    if (matched != null || !(app.opt("transportId") instanceof String transport)
                            || transport.isEmpty()) {
                        return null; // Even an incomplete duplicate is ambiguous.
                    }
                    matched = app;
                }
            }
        }
        return matched;
    }

    enum ReceiverContinuity { PARTIAL, SAME, CHANGED }

    /**
     * An already identified receiver can send volume-only status. An omitted application
     * list is not proof of departure or of a new identity. A present but invalid, empty,
     * ambiguous or different list is not treated as a harmless partial update.
     * Initial and replacement admission still require independent positive proof.
     */
    static ReceiverContinuity receiverContinuity(JSONObject payload, @Nullable String expectedSession,
                                                 @Nullable String expectedTransport, boolean exclusive)
            throws JSONException {
        JSONObject status = payload.optJSONObject("status");
        if (!"RECEIVER_STATUS".equals(payload.optString("type")) || status == null
                || expectedSession == null || expectedSession.isEmpty()
                || expectedTransport == null || expectedTransport.isEmpty()) {
            return ReceiverContinuity.CHANGED;
        }
        if (!status.has("applications")) return ReceiverContinuity.PARTIAL;
        JSONObject app = exclusive ? uniqueReceiverApp(payload) : matchingApp(payload, expectedSession);
        return app != null && expectedSession.equals(app.opt("sessionId"))
                && expectedTransport.equals(app.opt("transportId"))
                ? ReceiverContinuity.SAME : ReceiverContinuity.CHANGED;
    }

    /** Initial launch accepts only one identified DMR; never choose the first of several. */
    @Nullable
    static JSONObject initialReceiverApp(JSONObject payload) {
        JSONObject status = payload.optJSONObject("status");
        JSONArray apps = status == null ? null : status.optJSONArray("applications");
        if (!"RECEIVER_STATUS".equals(payload.optString("type")) || apps == null) return null;
        JSONObject matched = null;
        for (int i = 0; i < apps.length(); i++) {
            JSONObject app = apps.optJSONObject(i);
            if (app == null) return null;
            if (!DEFAULT_MEDIA_RECEIVER_APP_ID.equals(app.optString("appId"))) continue;
            if (matched != null || !(app.opt("sessionId") instanceof String session) || session.isEmpty()
                    || !(app.opt("transportId") instanceof String transport) || transport.isEmpty()) return null;
            matched = app;
        }
        return matched;
    }

    /** A changed application must be the sole advertised application and an identified DMR. */
    @Nullable
    private static JSONObject uniqueReceiverApp(JSONObject payload) throws JSONException {
        JSONArray apps = payload.getJSONObject("status").optJSONArray("applications");
        if (apps == null || apps.length() != 1) return null;
        JSONObject app = apps.optJSONObject(0);
        if (app == null || !DEFAULT_MEDIA_RECEIVER_APP_ID.equals(app.optString("appId"))
                || !(app.opt("sessionId") instanceof String session) || session.isEmpty()
                || !(app.opt("transportId") instanceof String transport) || transport.isEmpty()) return null;
        return app;
    }

    private boolean observeTransfer(CastMessage message, CastHandoff.Identity expected) {
        CastTransferHint.Observation observation = CastTransferHint.inspect(message, expected, socket.getInetAddress());
        if (observation == null) return false;
        Logger.printInfo(() -> "Cast handoff TRANSFER_COMPARE " + observation.diagnostic());
        CastTransferHint hint = observation.hint();
        if (hint == null) {
            // A newer receiver announcement supersedes previous endpoint evidence.
            transferHint = null;
            return false;
        }
        transferHint = new CastTransferHint.Announcement(hint, expected, System.nanoTime());
        Logger.printInfo(() -> "Cast handoff TRANSFER_HINT same_host=true app_session_equal=true"
                + " port_changed=" + (hint.port() != getRemotePort()));
        return true;
    }

    /** Briefly drain an event queued behind CLOSE/RECEIVER_STATUS, without writing any command. */
    @Nullable
    CastTransferHint.Announcement pendingTransfer(CastHandoff.Identity expected) {
        if (transferHint != null && transferHint.validFor(expected, System.nanoTime())
                && transferHint.port() != getRemotePort()) return transferHint;
        transferHint = null;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
        try {
            for (int i = 0; i < 16 && !closed && !Thread.currentThread().isInterrupted()
                    && deadline - System.nanoTime() > 0; i++) {
                CastMessage message = read();
                if (message == null) break;
                observeTransfer(message, expected);
                if (transferHint != null && transferHint.validFor(expected, System.nanoTime())
                        && transferHint.port() != getRemotePort()) return transferHint;
            }
        } catch (IOException | JSONException ignored) { }
        return null;
    }

    /** Wire seam for original protocol regressions; the real connection uses the same verifier. */
    interface HandoffWire {
        void send(String destination, String namespace, JSONObject payload) throws IOException;
        @Nullable CastMessage read() throws IOException, JSONException;
        int nextRequestId();
        boolean live();
        default void rejected(CastHandoff.Rejection reason) { }
        default void compared(CastTransferHint.ReceiverComparison comparison) { }
        default void comparedMedia(CastTransferHint.MediaComparison comparison) { }
    }

    private static HandoffProof reject(HandoffWire wire, CastHandoff.Rejection reason) {
        wire.rejected(reason);
        return null;
    }

    record HandoffProof(String appSession, String transport, CastVolumeState volumeState, JSONObject status) {
        double volume() { return volumeState.level(); }
    }

    /**
     * Read-only proof of the already playing media. No LAUNCH, LOAD, STOP, seek or control replay.
     * This connection has not yet been published to the service's command path.
     */
    @Nullable
    JSONObject reattach(CastHandoff.Identity expected, long deadlineNanos,
                        boolean originalTransferAnnounced,
                        java.util.function.Consumer<CastHandoff.Rejection> rejection)
            throws IOException, JSONException {
        HandoffProof proof = verifyExisting(new HandoffWire() {
            @Override
            public void send(String destination, String namespace, JSONObject payload) throws IOException {
                CastConnection.this.send(destination, namespace, payload);
            }

            @Override
            public CastMessage read() throws IOException, JSONException {
                CastMessage message = CastConnection.this.read();
                if (message != null) observeTransfer(message, expected);
                return message;
            }

            @Override
            public int nextRequestId() {
                return requestId.getAndIncrement();
            }

            @Override
            public boolean live() {
                return beforeDeadline(deadlineNanos);
            }

            @Override
            public void rejected(CastHandoff.Rejection reason) {
                rejection.accept(reason);
            }

            @Override
            public void compared(CastTransferHint.ReceiverComparison comparison) {
                Logger.printInfo(() -> "Cast handoff RECEIVER_COMPARE " + comparison.diagnostic());
            }

            @Override
            public void comparedMedia(CastTransferHint.MediaComparison comparison) {
                Logger.printInfo(() -> "Cast handoff MEDIA_COMPARE " + comparison.diagnostic());
            }
        }, expected, originalTransferAnnounced);
        if (proof == null) return null;
        if (!beforeDeadline(deadlineNanos)) {
            rejection.accept(CastHandoff.Rejection.DEADLINE);
            return null;
        }
        transportId = proof.transport();
        sessionId = proof.appSession();
        // A newly verified connection must obtain its own fresh transfer announcement.
        // Events collected during candidate verification do not grant future transfer authority.
        transferHint = null;
        mediaSessionId = expected.mediaSessionId();
        activeContentId = expected.contentId();
        volumeState = proof.volumeState();
        Logger.printInfo(() -> "Cast handoff PROOF app_session_changed="
                + !expected.appSessionId().equals(proof.appSession()));
        return proof.status();
    }

    @Nullable
    static HandoffProof verifyExisting(HandoffWire wire, CastHandoff.Identity expected)
            throws IOException, JSONException {
        return verifyExisting(wire, expected, false);
    }

    /**
     * The additional path is permitted only at the port explicitly announced for this playback
     * by the previous pinned receiver connection. Discovery or a candidate's own hint is not enough.
     * The media session and exact worker-owned content URL must still match.
     */
    @Nullable
    static HandoffProof verifyExisting(HandoffWire wire, CastHandoff.Identity expected,
                                       boolean originalTransferAnnounced)
            throws IOException, JSONException {
        return verifyExisting(wire, expected, originalTransferAnnounced, false);
    }

    @Nullable
    private static HandoffProof verifyExisting(HandoffWire wire, CastHandoff.Identity expected,
                                               boolean originalTransferAnnounced, boolean exclusiveMedia)
            throws IOException, JSONException {
        if (!expected.valid()) return reject(wire, CastHandoff.Rejection.IDENTITY_MISSING);
        if (!wire.live()) return reject(wire, CastHandoff.Rejection.DEADLINE);
        wire.send(RECEIVER_ID, NAMESPACE_CONNECTION, new JSONObject().put("type", "CONNECT"));
        int receiverRequest = wire.nextRequestId();
        wire.send(RECEIVER_ID, NAMESPACE_RECEIVER, new JSONObject().put("type", "GET_STATUS")
                .put("requestId", receiverRequest));
        String transport = null;
        String verifiedAppSession = null;
        CastVolumeState volume = CastVolumeState.UNKNOWN;
        while (wire.live()) {
            CastMessage message = wire.read();
            if (message == null || !fromReceiver(message) || !SENDER_ID.equals(message.getDestinationId())) {
                continue;
            }
            JSONObject payload = new JSONObject(message.getPayloadUtf8());
            if (!"RECEIVER_STATUS".equals(payload.optString("type"))
                    || payload.optInt("requestId", -1) != receiverRequest) {
                continue;
            }
            CastTransferHint.ReceiverComparison comparison = CastTransferHint.compareReceiver(payload, expected);
            wire.compared(comparison);
            JSONObject app = matchingApp(payload, expected.appSessionId());
            if (app == null && originalTransferAnnounced
                    && comparison.rejection() == CastHandoff.Rejection.APP_SESSION_MISMATCH) {
                app = uniqueReceiverApp(payload);
            }
            if (app == null) return reject(wire, comparison.rejection());
            verifiedAppSession = app.getString("sessionId");
            transport = app.getString("transportId");
            JSONObject receiverVolume = payload.getJSONObject("status").optJSONObject("volume");
            if (receiverVolume != null) {
                volume = volume.update(receiverVolume.opt("level"), receiverVolume.opt("muted"));
            }
            break;
        }
        if (transport == null || !wire.live()) {
            return reject(wire, CastHandoff.Rejection.RECEIVER_STATUS_TIMEOUT);
        }
        wire.send(transport, NAMESPACE_CONNECTION, new JSONObject().put("type", "CONNECT"));
        int mediaRequest = wire.nextRequestId();
        wire.send(transport, NAMESPACE_MEDIA, new JSONObject().put("type", "GET_STATUS")
                .put("requestId", mediaRequest));
        while (wire.live()) {
            CastMessage message = wire.read();
            if (message == null || !forThisSender(message)) continue;
            // A correlated media reply cannot rescue a proof invalidated by a later receiver
            // status or CLOSE observed on the very same connection.
            if (fromReceiver(message)) {
                JSONObject update = new JSONObject(message.getPayloadUtf8());
                if ("RECEIVER_STATUS".equals(update.optString("type"))) {
                    if (receiverContinuity(update, verifiedAppSession, transport,
                            !expected.appSessionId().equals(verifiedAppSession)) == ReceiverContinuity.CHANGED) {
                        return reject(wire, CastHandoff.Rejection.RECEIVER_MOVED_AGAIN);
                    }
                }
                continue;
            }
            if (NAMESPACE_CONNECTION.equals(message.getNamespace())
                    && (transport.equals(message.getSourceId()) || RECEIVER_ID.equals(message.getSourceId()))) {
                if ("CLOSE".equals(new JSONObject(message.getPayloadUtf8()).optString("type"))) {
                    return reject(wire, CastHandoff.Rejection.CHANNEL_CLOSED);
                }
                continue;
            }
            if (!NAMESPACE_MEDIA.equals(message.getNamespace()) || !transport.equals(message.getSourceId())
                    || !SENDER_ID.equals(message.getDestinationId())) continue;
            JSONObject payload = new JSONObject(message.getPayloadUtf8());
            if (!"MEDIA_STATUS".equals(payload.optString("type"))
                    || payload.optInt("requestId", -1) != mediaRequest) {
                continue;
            }
            JSONArray statuses = payload.optJSONArray("status");
            wire.comparedMedia(CastTransferHint.compareMedia(statuses, expected));
            if ((exclusiveMedia || !expected.appSessionId().equals(verifiedAppSession))
                    && statuses != null && statuses.length() > 1)
                return reject(wire, CastHandoff.Rejection.AMBIGUOUS_MEDIA);
            JSONObject matched = null;
            if (statuses != null) {
                for (int i = 0; i < statuses.length(); i++) {
                    JSONObject status = statuses.getJSONObject(i);
                    if (status.optInt("mediaSessionId", -1) != expected.mediaSessionId()) {
                        continue;
                    }
                    JSONObject media = status.optJSONObject("media");
                    if (matched != null) return reject(wire, CastHandoff.Rejection.AMBIGUOUS_MEDIA);
                    if (media == null || !expected.contentId().equals(media.optString("contentId"))) {
                        return reject(wire, CastHandoff.Rejection.CONTENT_MISMATCH);
                    }
                    if (!expected.matches(expected.appSessionId(), status.optInt("mediaSessionId", -1),
                            media.optString("contentId"), status.optString("playerState"))) {
                        return reject(wire, CastHandoff.Rejection.MEDIA_NOT_ACTIVE);
                    }
                    matched = status;
                }
            }
            if (matched == null) return reject(wire, CastHandoff.Rejection.MEDIA_SESSION_MISMATCH);
            if (!wire.live()) return reject(wire, CastHandoff.Rejection.DEADLINE);
            return new HandoffProof(verifiedAppSession, transport, volume, matched);
        }
        return reject(wire, CastHandoff.Rejection.MEDIA_STATUS_TIMEOUT);
    }

    private static boolean forThisSender(CastMessage message) {
        return SENDER_ID.equals(message.getDestinationId()) || "*".equals(message.getDestinationId());
    }

    private boolean beforeDeadline(long deadlineNanos) {
        return !closed && !rawSocket.isClosed() && !socket.isClosed() && !Thread.currentThread().isInterrupted()
                && deadlineNanos - System.nanoTime() > 0;
    }

    /**
     * @return If the Default Media Receiver is running.
     */
    private boolean readApp(JSONObject receiverStatus) throws JSONException {
        if (!"RECEIVER_STATUS".equals(receiverStatus.optString("type"))) {
            return true;
        }
        if (receiverStatus.optJSONObject("status") == null) return false;
        readVolume(receiverStatus);
        JSONObject app = initialReceiverApp(receiverStatus);
        if (app != null) {
            transportId = app.getString("transportId");
            sessionId = app.getString("sessionId");
            return true;
        }
        return transportId == null;
    }

    private boolean readVolume(JSONObject receiverStatus) throws JSONException {
        JSONObject volume = receiverStatus.getJSONObject("status").optJSONObject("volume");
        if (volume == null) return false;
        CastVolumeState next = volumeState.update(volume.opt("level"), volume.opt("muted"));
        if (next.equals(volumeState)) return false;
        volumeState = next;
        return true;
    }

    private void sendMediaCommand(String type, @Nullable Double currentTime) throws IOException, JSONException {
        if (transportId == null || mediaSessionId == 0) {
            return;
        }
        JSONObject command = new JSONObject()
                .put("type", type)
                .put("mediaSessionId", mediaSessionId)
                .put("requestId", requestId.getAndIncrement());
        if (currentTime != null) {
            command.put("currentTime", currentTime);
        }
        sendControl(transportId, NAMESPACE_MEDIA, command);
    }

    private void sendControl(@Nullable String destination, String namespace, JSONObject payload)
            throws IOException {
        synchronized (output) {
            if (canControl()) {
                send(destination, namespace, payload);
            }
        }
    }

    private void beginReadWindow() {
        long now = monotonicMillis();
        lastMessageTime = now;
        lastPingTime = now - HEARTBEAT_INTERVAL_MILLISECONDS;
    }

    private void pingIfDue() throws IOException, JSONException {
        final long now = monotonicMillis();
        if (now - lastPingTime >= HEARTBEAT_INTERVAL_MILLISECONDS) {
            lastPingTime = now;
            send(RECEIVER_ID, NAMESPACE_HEARTBEAT, new JSONObject().put("type", "PING"));
        }
    }

    /** Transport liveness is not playback ownership. Verification still checks full identity. */
    static boolean livenessFrame(CastMessage message, @Nullable String transport, @Nullable String heartbeatType) {
        if (!forThisSender(message)) return false;
        String source = message.getSourceId();
        boolean receiver = RECEIVER_ID.equals(source);
        boolean app = transport != null && !transport.isEmpty() && transport.equals(source);
        return switch (message.getNamespace()) {
            case NAMESPACE_HEARTBEAT -> (receiver || app)
                    && ("PING".equals(heartbeatType) || "PONG".equals(heartbeatType));
            case NAMESPACE_CONNECTION -> receiver || app;
            case NAMESPACE_RECEIVER, CastTransferHint.NAMESPACE -> receiver;
            case NAMESPACE_MEDIA -> app;
            default -> false;
        };
    }

    static boolean silenceExpired(long now, long lastObservation) {
        return now - lastObservation >= SILENCE_TIMEOUT_MILLISECONDS;
    }

    private void checkSilence() throws IOException {
        if (silenceExpired(monotonicMillis(), lastMessageTime))
            throw new IOException("Cast device stopped answering");
    }

    private void send(@Nullable String destinationId, String namespace, JSONObject payload) throws IOException {
        if (destinationId == null) {
            throw new IOException("Not connected to the receiver app");
        }
        byte[] bytes = CastMessage.newBuilder()
                .setProtocolVersion(PROTOCOL_VERSION_CASTV2_1_0)
                .setSourceId(SENDER_ID)
                .setDestinationId(destinationId)
                .setNamespace(namespace)
                .setPayloadType(PAYLOAD_TYPE_STRING)
                .setPayloadUtf8(payload.toString())
                .build()
                .toByteArray();
        synchronized (output) {
            if (closed || (retiring && terminalWriter != Thread.currentThread()))
                throw new IOException("Cast connection retired");
            // Never replay an uncertain write. A timeout breaks this transport, so the
            // existing reader/handoff path can independently prove the current media again.
            CastIoDeadline.run(rawSocket, WRITE_TIMEOUT_MILLISECONDS, () -> {
                output.writeInt(bytes.length);
                output.write(bytes);
                output.flush();
                return null;
            });
        }
    }

    /**
     * @return The next message, or null if none arrived within the heartbeat interval.
     * Heartbeat messages are answered here and not returned.
     */
    @Nullable
    private CastMessage read() throws IOException, JSONException {
        byte[] bytes;
        try {
            bytes = frames.read(input);
        } catch (SocketTimeoutException ex) {
            checkSilence();
            return null;
        }
        if (bytes == null) {
            checkSilence();
            return null;
        }
        CastMessage message = CastMessage.parseFrom(bytes);
        if (!forThisSender(message)) {
            checkSilence();
            return null;
        }
        boolean heartbeat = NAMESPACE_HEARTBEAT.equals(message.getNamespace());
        String type = null;
        if (heartbeat) {
            // Do not answer a heartbeat from an unrelated sender or app transport.
            String source = message.getSourceId();
            if (!RECEIVER_ID.equals(source) && !source.equals(transportId)) {
                checkSilence();
                return null;
            }
            type = new JSONObject(message.getPayloadUtf8()).optString("type");
        }
        if (livenessFrame(message, transportId, type)) {
            lastMessageTime = monotonicMillis();
        } else {
            // A stream of unrelated frames must not mask a silent receiver. Return other
            // directed messages to the existing proof parser (e.g. a candidate media reply).
            checkSilence();
        }
        if (!heartbeat) return message;
        if ("PING".equals(type)) {
            send(message.getSourceId(), NAMESPACE_HEARTBEAT, new JSONObject().put("type", "PONG"));
        }
        return null;
    }

    @Override
    public void close() {
        closed = true;
        commandsSuspended = true;
        cancelVerification();
        CastIoDeadline.abort(rawSocket);
        try {
            socket.close();
        } catch (IOException ex) {
            Logger.printInfo(() -> "Could not close Cast connection", ex);
        }
    }

    @SuppressWarnings("CustomX509TrustManager")
    private static final class TrustAllManager implements X509TrustManager {
        @SuppressWarnings("TrustAllX509TrustManager")
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
        }

        @SuppressWarnings("TrustAllX509TrustManager")
        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
