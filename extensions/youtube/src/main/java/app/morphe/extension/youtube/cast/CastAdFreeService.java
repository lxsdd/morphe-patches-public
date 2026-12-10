/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches/pull/5484
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.cast;

import static app.morphe.extension.shared.StringRef.str;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;

import androidx.annotation.Nullable;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.ResourceType;
import app.morphe.extension.shared.ResourceUtils;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.youtube.settings.Settings;

/**
 * Keeps a cast running while the app is in the background: serves the streams of the video to the
 * Cast device and shows a notification to pause or stop.
 * <p>
 * The Cast device downloads the streams through this device while it plays,
 * so the service runs until the receiver app closes or the user stops the cast.
 */
public final class CastAdFreeService extends Service {

    private record Video(String id, double startSeconds, String requestToken) {
    }

    private static final String ACTION_START = "app.morphe.youtube.cast.START";
    private static final String ACTION_PLAY = "app.morphe.youtube.cast.PLAY";
    private static final String ACTION_PAUSE = "app.morphe.youtube.cast.PAUSE";
    private static final String ACTION_STOP = "app.morphe.youtube.cast.STOP";

    private static final String EXTRA_VIDEO_ID = "video_id";
    private static final String EXTRA_PLAYBACK_TOKEN = "playback_token";
    private static final String EXTRA_DEVICE_NAME = "device_name";
    private static final String EXTRA_DEVICE_ADDRESS = "device_address";
    private static final String EXTRA_DEVICE_SCOPE_ID = "device_scope_id";
    private static final String EXTRA_DEVICE_PORT = "device_port";
    private static final String EXTRA_START_SECONDS = "start_seconds";
    private static final String DASH_CONTENT_TYPE = "application/dash+xml";
    private static final String MP4_CONTENT_TYPE = "video/mp4";

    private static final String NOTIFICATION_CHANNEL = "morphe_cast_ad_free";
    /**
     * Notification icon of the Cast library of the app.
     */
    private static final int NOTIFICATION_ICON = ResourceUtils.getIdentifierOrThrow(
            ResourceType.DRAWABLE, "cast_ic_notification_small_icon");
    private static final int NOTIFICATION_ID = NOTIFICATION_CHANNEL.hashCode();
    private static final int PROGRESS_MAX = 100;
    private static final String CAST_FOLDER = "morphe_cast";
    private static final String WAKE_LOCK_TAG = "Morphe:CastAdFree";
    /**
     * The stream urls expire after about 6 hours, so no cast lasts longer.
     */
    private static final long MAX_CAST_MILLISECONDS = 6 * 60 * 60 * 1000L;

    // Process-wide: a new Android Service instance must not bypass an old terminal STOP.
    private static final CastTerminalBarrier<CastConnection> terminalCleanup = new CastTerminalBarrier<>();

    private static ScheduledThreadPoolExecutor terminalDeadlines() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, action -> {
            Thread thread = new Thread(action, "Morphe cast terminal timeout");
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    /** Never start a new receiver while a previous app-wide stop can still be in flight. */
    private static boolean awaitTerminalCleanup() throws InterruptedException {
        return terminalCleanup.await(8, TimeUnit.SECONDS, previous -> {
            // No repeated STOP. One bounded read-only check on a new explicit start.
            ScheduledThreadPoolExecutor deadlines = terminalDeadlines();
            try {
                return previous.confirmRetiredAppAbsent(deadlines,
                        System.nanoTime() + TimeUnit.SECONDS.toNanos(2));
            } catch (IOException | JSONException ex) {
                Logger.printInfo(() -> "Cast terminal proof unavailable");
                return false;
            } finally {
                deadlines.shutdownNow();
            }
        });
    }

    private static volatile boolean running;
    @Nullable
    private static volatile CastAdFreeService instance;

    /**
     * Shows the captions on the Cast device.
     *
     * @param vssId Captions the app shows, such as ".en", or empty for none.
     */
    static void setCaptions(String requestToken, String vssId) {
        CastAdFreeService service = instance;
        if (service != null) {
            service.offerCommand(requestToken, CastControlQueue.Kind.CAPTIONS, connection -> {
                CastStreams streams = service.castStreams;
                if (streams != null) {
                    connection.setActiveTextTrack(captionsTrackId(streams.captionsIndex(vssId)));
                }
            });
        }
    }

    private static int captionsTrackId(int captionsIndex) {
        return captionsIndex < 0 ? CastConnection.NO_TRACK : captionsIndex + 1;
    }

    /**
     * Sends a command to the running cast, if any.
     */
    static void command(String requestToken, CastControlQueue.Kind kind, Command command) {
        CastAdFreeService service = instance;
        if (service != null) service.offerCommand(requestToken, kind, command);
    }

    static void setVolume(String requestToken, double level) {
        if (CastVolumeState.validLevel(level)) {
            command(requestToken, CastControlQueue.Kind.VOLUME,
                    new VolumeCommand(CastVolumeIntent.absolute(level)));
        }
    }

    @Nullable
    private volatile Thread worker;
    // Published before the worker queues its main-thread exit. Never admit new work to this worker.
    @Nullable private volatile CastWorkerExit pendingExit;
    private final Object lifecycleLock = new Object();
    private volatile boolean verifyingHandoff;
    private volatile long lifecycleEpoch;
    @Nullable
    private volatile Object mediaControlToken;
    @Nullable
    private String activeRequestToken;
    private final CastControlQueue<Command> controls = new CastControlQueue<>();
    @Nullable
    private CastConnection verifyingConnection;
    @Nullable
    private volatile CastConnection connection;
    @Nullable
    private volatile CastStreams castStreams;
    /**
     * A video to cast after the current one, on the same receiver app.
     */
    private final AtomicReference<Video> nextVideo = new AtomicReference<>();
    @Nullable
    private InetAddress castHost;
    private int castPort;
    @Nullable
    private CastStreamServer server;
    @Nullable
    private volatile CastMediaSession mediaSession;
    @Nullable
    private PowerManager.WakeLock wakeLock;
    private String deviceName = "";
    private volatile boolean paused;
    private int lastProgress = -1;

    static boolean isRunning() {
        return running;
    }

    /** Snapshot of existing local state, not a receiver query or a fresh proof of playback. */
    static CastLocalObservation localObservation() {
        CastAdFreeService service = instance;
        if (service == null) return CastLocalObservation.NO_WORKER;
        synchronized (service.lifecycleLock) {
            if (instance != service) return CastLocalObservation.NO_WORKER;
            Thread owner = service.worker;
            CastConnection active = service.connection;
            CastStreamServer mediaServer = service.server;
            return CastLocalObservation.classify(
                    owner != null && owner.isAlive() && !owner.isInterrupted() && service.pendingExit == null,
                    service.verifyingHandoff, service.nextVideo.get() != null,
                    mediaServer != null && mediaServer.isOpen(),
                    service.mediaControlToken != null && service.mediaSession != null,
                    active != null && active.hasControllableMedia(),
                    service.castPort, active == null ? -1 : active.getRemotePort());
        }
    }

    static void start(Context context, CastDeviceFinder.CastDevice device, String videoId, double startSeconds,
                      String requestToken) {
        Intent intent = new Intent(context, CastAdFreeService.class)
                .setAction(ACTION_START)
                .putExtra(EXTRA_VIDEO_ID, videoId)
                .putExtra(EXTRA_PLAYBACK_TOKEN, requestToken)
                .putExtra(EXTRA_DEVICE_NAME, device.name())
                .putExtra(EXTRA_DEVICE_ADDRESS, device.host().getAddress())
                .putExtra(EXTRA_DEVICE_SCOPE_ID, CastStartRequest.scopeId(device.host()))
                .putExtra(EXTRA_DEVICE_PORT, device.port())
                .putExtra(EXTRA_START_SECONDS, startSeconds);
        context.startForegroundService(intent);
    }

    static void stop(Context context, String requestToken) {
        if (requestToken == null || requestToken.isEmpty()) return;
        context.startService(new Intent(context, CastAdFreeService.class).setAction(ACTION_STOP)
                .putExtra(EXTRA_PLAYBACK_TOKEN, requestToken));
    }

    @Override
    public int onStartCommand(@Nullable Intent intent, int flags, int startId) {
        instance = this;
        final String action;
        final String token;
        try {
            action = intent == null ? null : intent.getAction();
            token = intent == null ? null : intent.getStringExtra(EXTRA_PLAYBACK_TOKEN);
        } catch (RuntimeException ex) {
            // Invalid or unreadable command extras are not authority to end existing playback.
            Logger.printInfo(() -> "Cast command rejected: invalid extras");
            stopIfIdle(startId);
            return START_NOT_STICKY;
        }
        try {
            if (ACTION_START.equals(action)) {
                CastStartRequest request = readStartRequest(intent, token);
                if (request != null && CastMenuLounge.requestsPlayback(request.videoId(), request.token())) {
                    startCast(request);
                } else {
                    stopIfIdle(startId);
                }
            } else if (ACTION_PLAY.equals(action) || ACTION_PAUSE.equals(action)) {
                if (!setPaused(token, ACTION_PAUSE.equals(action))) stopIfIdle(startId);
            } else if (ACTION_STOP.equals(action)) {
                // Both MediaStyle actions and explicit lounge stops carry the exact playback token.
                boolean accepted;
                synchronized (lifecycleLock) {
                    accepted = worker != null && controls.matches(token);
                }
                if (accepted) stopCast(true);
                else stopIfIdle(startId);
            } else {
                // A stale or unknown start must never end another user's active playback.
                stopIfIdle(startId);
            }
        } catch (Exception ex) {
            Logger.printException(() -> "onStartCommand failure", ex);
            stopCast(false);
        }
        return START_NOT_STICKY;
    }

    /** Only the service main thread handles starts and stops. Do not retain an idle stale start. */
    private void stopIfIdle(int startId) {
        synchronized (lifecycleLock) {
            if (worker != null) return;
        }
        stopSelf(startId);
    }

    @Nullable
    private static CastStartRequest readStartRequest(Intent intent, @Nullable String token) {
        try {
            CastStartRequest request = CastStartRequest.decode(
                    intent.getStringExtra(EXTRA_VIDEO_ID), token, intent.getStringExtra(EXTRA_DEVICE_NAME),
                    intent.getByteArrayExtra(EXTRA_DEVICE_ADDRESS), intent.getIntExtra(EXTRA_DEVICE_SCOPE_ID, 0),
                    intent.getIntExtra(EXTRA_DEVICE_PORT, 0), intent.getDoubleExtra(EXTRA_START_SECONDS, 0));
            if (request == null) Logger.printInfo(() -> "Cast start rejected: invalid request");
            return request;
        } catch (RuntimeException ex) {
            // Decode all extras before closing the current session or changing its controls.
            Logger.printInfo(() -> "Cast start rejected: invalid extras");
            return null;
        }
    }

    private void startCast(CastStartRequest request) {
        String videoId = request.videoId();
        String requestToken = request.token();
        InetAddress host = request.host();
        final int port = request.port();
        final double startSeconds = request.startSeconds();

        // Another video on the same device is loaded into the running receiver app, which then does not
        // close and show its splash screen again.
        synchronized (lifecycleLock) {
            CastConnection current = connection;
            Thread currentWorker = worker;
            if (currentWorker != null && controls.matches(requestToken)) return;
            if (currentWorker != null && currentWorker.isAlive() && pendingExit == null
                    && request.matchesEndpoint(castHost, castPort)
                    && (verifyingHandoff || (current != null && !current.isClosed()))) {
                if (!controls.begin(requestToken)) return; // Duplicate playback request.
                nextVideo.set(new Video(videoId, startSeconds, requestToken));
                if (!verifyingHandoff && current != null) {
                    current.stopReading();
                }
                return;
            }
        }

        // A new cast replaces the previous one.
        // A terminal worker has already stopped writing. Its remote state may be unknown:
        // never turn that failure into an unsolicited app STOP when a new request arrives.
        closeCast(pendingExit == null);
        running = true;
        deviceName = request.deviceName();
        castHost = host;
        castPort = port;

        Notification notification = buildProgressNotification(0, requestToken);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }

        PowerManager powerManager = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG);
        wakeLock.acquire(MAX_CAST_MILLISECONDS);

        Thread thread = new Thread(() -> runCast(new Video(videoId, startSeconds, requestToken), host, port), "Morphe cast");
        synchronized (lifecycleLock) {
            controls.begin(requestToken);
            worker = thread;
        }
        thread.start();
    }

    private void runCast(Video first, InetAddress host, int port) {
        CastWorkerExit.Failure failure = CastWorkerExit.Failure.NONE;
        String attemptedToken = first.requestToken();
        try {
            if (!awaitTerminalCleanup()) {
                Logger.printInfo(() -> "Cast start rejected: previous terminal STOP unconfirmed");
                failure = CastWorkerExit.Failure.FAILED;
                return;
            }
            if (!ownsWorker()) return;
            File cacheRoot = new File(getCacheDir(), CAST_FOLDER);
            @Nullable CastConnection castConnection = null;
            @Nullable CastStreamServer streamServer = null;
            @Nullable Video video = first;
            for (int load = 0; video != null && ownsWorker(); load++) {
                attemptedToken = video.requestToken();
                CastStreams streams;
                try {
                    streams = CastStreams.fetch(video.id());
                } catch (CastStreams.NoStreamsException | IOException ex) {
                    // A failed fetch has not changed the receiver. A newer queued video may
                    // still use the existing connection; do not fail it for the old video.
                    Video next = castConnection == null || castConnection.isClosed() ? null : takeNext(castConnection);
                    if (next != null) {
                        video = next;
                        continue;
                    }
                    if (ex instanceof CastStreams.NoStreamsException) {
                        failure = CastWorkerExit.Failure.NO_STREAMS;
                        Logger.printInfo(() -> "Video has no castable streams");
                        return;
                    }
                    throw (IOException) ex;
                }
                if (!ownsWorker()) {
                    return;
                }
                if (castConnection == null) {
                    castConnection = new CastConnection(host, port);
                    synchronized (lifecycleLock) {
                        if (!ownsWorker()) {
                            castConnection.close();
                            return;
                        }
                        connection = castConnection;
                    }
                    castConnection.launch();
                    if (!ownsWorker()) {
                        return;
                    }
                    streamServer = new CastStreamServer(castConnection.getLocalAddress(), host);
                    synchronized (lifecycleLock) {
                        if (!ownsWorker()) {
                            streamServer.close();
                            return;
                        }
                        server = streamServer;
                    }
                }

                // A later request may have arrived during stream fetch or receiver setup.
                // Keep the established connection/server; skip superseded preparation.
                if (!isCurrentLoad(castConnection, video.requestToken())) {
                    video = takeNext(castConnection);
                    continue;
                }

                // Each video has its own urls, so the receiver does not reuse what it has of the previous one.
                CastStreamServer.MediaGeneration resources = streamServer.beginMedia("video" + load + "/");
                CastConnection.Listener listener;
                try {
                    listener = loadVideo(castConnection, streamServer, streams, video, resources, cacheRoot);
                    if (listener != null) streamServer.confirmMedia(resources);
                } finally {
                    streamServer.finishPreparation(resources);
                }
                if (listener == null) {
                    // A video asked for during the load replaces the video that was loading.
                    @Nullable Video next = castConnection.isClosed() ? null : takeNext(castConnection);
                    if (next != null) {
                        video = next;
                        continue;
                    }
                    failure = CastWorkerExit.Failure.FAILED;
                    return;
                }
                for (;;) {
                    CastConnection.ReadEnd end = castConnection.readUntilClosed(listener);
                    if (end == CastConnection.ReadEnd.FAILED) {
                        failure = CastWorkerExit.Failure.FAILED;
                        return;
                    }
                    if (!ownsWorker() || end == CastConnection.ReadEnd.TERMINAL) {
                        return;
                    }
                    if (end == CastConnection.ReadEnd.NEXT) {
                        video = takeNext(castConnection);
                        break;
                    }
                    // Keep the existing server, URLs, media session, notification and wake lock.
                    castConnection = recoverHandoff(castConnection, host, listener);
                    if (castConnection == null) {
                        failure = CastWorkerExit.Failure.FAILED;
                        return;
                    }
                }
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (IOException | JSONException ex) {
            if (!Thread.currentThread().isInterrupted()) {
                Logger.printException(() -> "Cast failed", ex);
                failure = CastWorkerExit.Failure.FAILED;
            }
        } catch (Exception ex) {
            Logger.printException(() -> "runCast failure", ex);
            failure = CastWorkerExit.Failure.FAILED;
        } finally {
            finishWorker(attemptedToken, failure);
        }
    }

    /** Publish the terminal boundary before another main-thread start can reuse this worker. */
    private void finishWorker(String attemptedToken, CastWorkerExit.Failure failure) {
        final CastWorkerExit exit;
        synchronized (lifecycleLock) {
            exit = CastWorkerExit.capture(Thread.currentThread(), worker, attemptedToken,
                    controls.generation(), nextVideo.get() != null, failure);
            if (exit == null) return;
            pendingExit = exit;
        }
        Utils.runOnMainThread(() -> {
            synchronized (lifecycleLock) {
                if (instance != this || pendingExit != exit || !exit.matches(worker, controls.generation())) return;
            }
            // This main-thread callback must not show an old failure over a newly selected route.
            if (CastMenuLounge.requestsPlaybackToken(exit.generation())) {
                switch (exit.failure()) {
                    case NO_STREAMS -> Utils.showToastLong(str("morphe_cast_ad_free_no_streams"));
                    case FAILED -> Utils.showToastLong(str("morphe_cast_ad_free_failed", deviceName));
                    case NONE -> { }
                }
            }
            // Terminal/lost-identity paths deliberately perform local cleanup only.
            stopCast(false);
        });
    }

    private boolean ownsWorker() {
        return worker == Thread.currentThread() && pendingExit == null && !Thread.currentThread().isInterrupted();
    }

    @Nullable
    private Video takeNext(CastConnection current) {
        synchronized (lifecycleLock) {
            if (!ownsWorker() || connection != current) {
                return null;
            }
            Video next = nextVideo.getAndSet(null);
            current.clearStopReading();
            return next;
        }
    }

    @Nullable
    private CastConnection recoverHandoff(CastConnection previous, InetAddress host,
                                          CastConnection.Listener listener) throws InterruptedException {
        Thread owner = Thread.currentThread();
        CastHandoff.Identity expected = previous.handoffIdentity();
        if (!expected.valid()) {
            logHandoffRejection(CastHandoff.Rejection.IDENTITY_MISSING);
            return null;
        }
        InetAddress localAddress = previous.getLocalAddress();
        byte[] peer = previous.getPeerCertificate();
        CastHandoff.Candidates candidates = new CastHandoff.Candidates(host, previous.getRemotePort(), System::nanoTime);
        final CastStreamServer retainedServer;
        synchronized (lifecycleLock) {
            if (!ownsWorker() || connection != previous) {
                return null;
            }
            retainedServer = server;
            if (retainedServer == null || !retainedServer.isOpen()) {
                logHandoffRejection(CastHandoff.Rejection.MEDIA_SERVER_UNAVAILABLE);
                return null;
            }
            verifyingHandoff = true;
            connection = null;
            listener.onHandoffStarted();
        }
        final long started = System.nanoTime();
        Logger.printInfo(() -> "Cast handoff BEGIN server_retained=true");
        CastTransferHint.Announcement initialHint = previous.pendingTransfer(expected);
        if (initialHint != null) candidates.offerTransfer(host, initialHint.port());
        previous.close();
        // Discover only during the bounded verification interval. A discovery record is not proof.
        CastDeviceFinder finder = new CastDeviceFinder(this,
                device -> candidates.offer(device.host(), device.port()), host);
        ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "Morphe cast handoff timeout");
            thread.setDaemon(true);
            return thread;
        });
        deadlines.setRemoveOnCancelPolicy(true);
        Utils.runOnMainThread(() -> {
            if (worker != owner || !verifyingHandoff || candidates.remainingNanos() <= 0) return;
            if (!CastDeviceFinder.hasLocalNetworkPermission(this)) {
                Logger.printInfo(() -> "Cast handoff DISCOVERY_UNAVAILABLE reason=PERMISSION");
                return;
            }
            try {
                finder.start();
                Logger.printInfo(() -> "Cast handoff DISCOVERY_STARTED");
            } catch (RuntimeException ex) {
                Logger.printInfo(() -> "Cast handoff DISCOVERY_UNAVAILABLE reason=START_FAILED");
            }
        });
        int attempts = 0;
        try {
            while (ownsWorker()) {
                if (!retainedServer.isOpen()) {
                    logHandoffRejection(CastHandoff.Rejection.MEDIA_SERVER_UNAVAILABLE);
                    break;
                }
                int port = candidates.awaitPort();
                if (port < 0 || !ownsWorker()) {
                    break;
                }
                long attempt = Math.min(CastHandoff.ATTEMPT_NANOS, candidates.remainingNanos());
                if (attempt <= 0) {
                    break;
                }
                long deadline = System.nanoTime() + attempt;
                attempts++;
                final int attemptIndex = attempts;
                final String endpointSource = candidates.source(port);
                Logger.printInfo(() -> "Cast handoff ATTEMPT index=" + attemptIndex
                        + " endpoint_source=" + endpointSource + " original_port=" + (port == previous.getRemotePort()));
                CastConnection candidate = null;
                boolean adopted = false;
                try {
                    candidate = new CastConnection(host, port,
                            (int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(attempt)), peer, deadlines, deadline);
                    synchronized (lifecycleLock) {
                        if (!ownsWorker() || !verifyingHandoff) {
                            return null;
                        }
                        verifyingConnection = candidate;
                    }
                    if (!CastHandoff.sameHost(localAddress, candidate.getLocalAddress())) {
                        logHandoffRejection(CastHandoff.Rejection.LOCAL_ADDRESS_CHANGED);
                        continue;
                    }
                    // Only the original connection's session-bound transfer announcement can
                    // authorize probing a changed app session; not a later discovery/candidate hint.
                    boolean originalTransferAnnounced = initialHint != null && initialHint.port() == port
                            && initialHint.validFor(expected, System.nanoTime());
                    JSONObject status = candidate.reattach(expected, deadline, originalTransferAnnounced,
                            CastAdFreeService::logHandoffRejection);
                    if (status == null && ownsWorker() && deadline - System.nanoTime() > 0) {
                        CastTransferHint.Announcement hint = candidate.pendingTransfer(expected);
                        if (hint != null) candidates.offerTransfer(host, hint.port());
                    }
                    boolean changedApp = status != null
                            && !expected.appSessionId().equals(candidate.handoffIdentity().appSessionId());
                    if (changedApp && (initialHint == null || initialHint.port() != port
                            || !initialHint.validFor(expected, System.nanoTime()))) {
                        logHandoffRejection(CastHandoff.Rejection.DEADLINE);
                        continue;
                    }
                    synchronized (lifecycleLock) {
                        if (status != null && ownsWorker() && verifyingHandoff && server == retainedServer
                                && retainedServer.isOpen() && verifyingConnection == candidate
                                && candidates.remainingNanos() > 0
                                && deadline - System.nanoTime() > 0
                                && (!changedApp || initialHint.validFor(expected, System.nanoTime()))
                                && candidate.claimVerification()) {
                            connection = candidate;
                            verifyingConnection = null;
                            verifyingHandoff = false;
                            if (nextVideo.get() != null) {
                                candidate.stopReading();
                            }
                            adopted = true;
                            listener.onVolumeStatus(candidate);
                            listener.onMediaStatus(status);
                            final int count = attempts;
                            final long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                            Logger.printInfo(() -> "Cast handoff ADOPTED server_retained=true attempts="
                                    + count + " elapsed_ms=" + elapsed);
                            return candidate;
                        }
                    }
                    if (status != null) {
                        logHandoffRejection(!retainedServer.isOpen()
                                ? CastHandoff.Rejection.MEDIA_SERVER_UNAVAILABLE
                                : !ownsWorker() ? CastHandoff.Rejection.OWNERSHIP_LOST : CastHandoff.Rejection.DEADLINE);
                    }
                } catch (CastHandoff.ProofFailure ex) {
                    logHandoffRejection(ex.reason());
                } catch (IOException ex) {
                    logHandoffRejection(deadline - System.nanoTime() <= 0
                            ? CastHandoff.Rejection.DEADLINE : CastHandoff.Rejection.IO);
                } catch (JSONException ex) {
                    logHandoffRejection(CastHandoff.Rejection.INVALID_STATUS);
                } finally {
                    synchronized (lifecycleLock) {
                        if (verifyingConnection == candidate) {
                            verifyingConnection = null;
                        }
                    }
                    if (!adopted && candidate != null) {
                        candidate.close();
                    }
                }
            }
            final int count = attempts;
            final long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            final int discovered = candidates.discoveryOffers();
            Logger.printInfo(() -> "Cast handoff NOT_ADOPTED attempts=" + count + " elapsed_ms=" + elapsed
                    + " discovery_candidates=" + discovered);
            return null;
        } finally {
            candidates.cancel();
            deadlines.shutdownNow();
            Utils.runOnMainThread(finder::stop);
            synchronized (lifecycleLock) {
                if (worker == owner) {
                    verifyingHandoff = false;
                }
            }
        }
    }

    private static void logHandoffRejection(CastHandoff.Rejection reason) {
        Logger.printInfo(() -> "Cast handoff REJECTED reason=" + reason.name());
    }

    /** Worker-side admission for every explicit LOAD, including all fallback formats. */
    private boolean isCurrentLoad(CastConnection active, String requestToken) {
        synchronized (lifecycleLock) {
            return ownsWorker() && connection == active && !verifyingHandoff
                    && controls.matches(requestToken) && nextVideo.get() == null;
        }
    }

    /**
     * Loads the video and waits until it plays.
     *
     * @param resources Generation-owned URLs and fallback cache.
     * @return The listener of the playing video, or null if the receiver does not play it,
     *         or if another video was asked for in the meantime.
     */
    @Nullable
    private CastConnection.Listener loadVideo(CastConnection castConnection, CastStreamServer streamServer,
                                              CastStreams streams, Video video,
                                              CastStreamServer.MediaGeneration resources, File cacheRoot)
            throws IOException, JSONException {
        if (!isCurrentLoad(castConnection, video.requestToken())) return null;
        String pathPrefix = resources.prefix;
        final int maxHeight = Settings.CAST_AD_FREE_QUALITY.get().maxHeight;
        for (CastStreams.Stream stream : streams.streams) {
            streamServer.put(resources, pathPrefix + CastStreamServer.streamPath(stream.itag),
                    CastStreamServer.stream(stream, streams.userAgent));
        }
        List<CastConnection.TextTrack> textTracks = new ArrayList<>();
        for (int i = 0; i < streams.captions.size(); i++) {
            CastStreams.Captions captions = streams.captions.get(i);
            String path = pathPrefix + CastStreamServer.captionsPath(i);
            streamServer.put(resources, path, CastStreamServer.captions(captions.url(), streams.userAgent));
            textTracks.add(new CastConnection.TextTrack(captionsTrackId(i), streamServer.getUrl(path),
                    captions.languageCode()));
        }
        if (!ownsWorker()) {
            return null;
        }
        // The manifest names the streams by paths relative to itself.
        streamServer.put(resources, pathPrefix + CastStreamServer.MANIFEST_PATH, CastStreamServer.bytes(
                streams.dashManifest(maxHeight, Settings.CAST_AD_FREE_CODECS.get()).getBytes(StandardCharsets.UTF_8),
                DASH_CONTENT_TYPE));

        Thread owner = Thread.currentThread();
        CastMediaSession session;
        CastPlaybackSnapshot initial = CastPlaybackSnapshot.initial(video.requestToken(),
                video.startSeconds(), SystemClock.elapsedRealtime());
        Object token = new Object();
        synchronized (lifecycleLock) {
            if (!isCurrentLoad(castConnection, video.requestToken())) {
                return null;
            }
            castStreams = streams;
            CastMediaSession previousSession = mediaSession;
            if (previousSession != null) {
                previousSession.release();
            }
            activeRequestToken = video.requestToken();
            mediaControlToken = token;
            session = new CastMediaSession(this, streams.title, initial, createControls(owner, token));
            mediaSession = session;
            paused = false;
        }
        CastConnection.Listener listener = createListener(owner, session, token, video, streams.title, initial);
        listener.onVolumeStatus(castConnection);
        CastConnection.Media media = new CastConnection.Media(streams.title, thumbnailUrl(video.id()),
                video.startSeconds(), textTracks, captionsTrackId(streams.captionsIndex(CastMenuLounge.captionsFor(video.requestToken()))));

        // DASH plays the qualities of one codec, and adapts to the network.
        // Receivers without a DASH player get one file instead.
        if (!isCurrentLoad(castConnection, video.requestToken()) || !streamServer.markAttempted(resources))
            return null;
        boolean playing = castConnection.loadAndWait(streamServer.getUrl(pathPrefix + CastStreamServer.MANIFEST_PATH),
                DASH_CONTENT_TYPE, media, listener,
                () -> isCurrentLoad(castConnection, video.requestToken()));
        @Nullable CastStreams.Stream videoStream = streams.progressiveVideo(maxHeight);
        @Nullable CastStreams.Stream audio = streams.progressiveAudio();
        if (!playing && !isCurrentLoad(castConnection, video.requestToken())) {
            return null;
        }
        if (!playing && videoStream != null && audio != null) {
            Logger.printDebug(() -> "Receiver did not play DASH, casting a single file");
            streamServer.put(resources, pathPrefix + CastStreamServer.MP4_PATH,
                    new VirtualMp4(videoStream, audio, streams.userAgent, streams.durationSeconds));
            playing = castConnection.loadAndWait(streamServer.getUrl(pathPrefix + CastStreamServer.MP4_PATH),
                    MP4_CONTENT_TYPE, media, listener,
                    () -> isCurrentLoad(castConnection, video.requestToken()));

            if (!playing && !isCurrentLoad(castConnection, video.requestToken())) {
                return null;
            }
            if (!playing && !Thread.currentThread().isInterrupted()) {
                Logger.printDebug(() -> "Receiver did not play a fragmented file, downloading the video");
                File file;
                try {
                    file = CastMediaFile.create(streams, videoStream, audio,
                            streamServer.cacheFor(resources, cacheRoot), fraction -> {
                                synchronized (lifecycleLock) {
                                    if (ownsWorker() && mediaSession == session
                                            && controls.matches(video.requestToken()) && nextVideo.get() == null) {
                                        showProgress(fraction, video.requestToken());
                                    }
                                }
                            }, () -> !isCurrentLoad(castConnection, video.requestToken()));
                } catch (CastMediaFile.CancelledException ex) {
                    return null;
                }
                if (!isCurrentLoad(castConnection, video.requestToken())) return null;
                streamServer.put(resources, pathPrefix + CastStreamServer.FILE_PATH,
                        CastStreamServer.file(file, MP4_CONTENT_TYPE));
                playing = castConnection.loadAndWait(streamServer.getUrl(pathPrefix + CastStreamServer.FILE_PATH),
                        MP4_CONTENT_TYPE, media, listener,
                        () -> isCurrentLoad(castConnection, video.requestToken()));
            }
        }
        if (!playing) {
            return null;
        }
        synchronized (lifecycleLock) {
            if (!ownsWorker() || mediaSession != session) {
                return null;
            }
            if (controls.matches(video.requestToken()) && nextVideo.get() == null) {
                showPlaybackNotification(streams.title, video.requestToken());
            }
        }
        return listener;
    }

    private boolean currentMediaStatus(Thread owner, CastMediaSession session, Object token, String requestToken) {
        synchronized (lifecycleLock) {
            return worker == owner && pendingExit == null && mediaSession == session && mediaControlToken == token
                    && controls.matches(requestToken) && nextVideo.get() == null;
        }
    }

    private CastConnection.Listener createListener(Thread owner, CastMediaSession expectedSession,
                                                   Object token, Video video, String title,
                                                   CastPlaybackSnapshot initial) {
        return new CastConnection.Listener() {
            private boolean started;
            private CastPlaybackSnapshot observation = initial;
            private final CastHandoffPresentation presentation = new CastHandoffPresentation(video.requestToken());

            @Override
            public void beforeRead(CastConnection active) throws IOException, JSONException {
                drainCommands(active, owner, token, video.requestToken());
            }

            @Override
            public void onVolumeStatus(CastConnection active) {
                synchronized (lifecycleLock) {
                    if (worker != owner || mediaSession != expectedSession || mediaControlToken != token
                            || connection != active || verifyingHandoff || nextVideo.get() != null) return;
                    CastVolumeState reported = active.getVolumeState();
                    if (CastVolumeState.validLevel(reported.level())) expectedSession.setVolume(reported.level());
                    CastMenuLounge.onVolumeStatus(reported, video.id(), video.requestToken(),
                            () -> worker == owner && mediaSession == expectedSession
                                    && mediaControlToken == token && connection == active
                                    && !verifyingHandoff && nextVideo.get() == null);
                }
            }

            @Override
            public void onHandoffStarted() {
                synchronized (lifecycleLock) {
                    if (!verifyingHandoff || !currentMediaStatus(owner, expectedSession, token, video.requestToken())
                            || !presentation.enter(controls.generation())) return;
                    try {
                        // Freeze the last confirmed position. No synthetic receiver status is
                        // dispatched to the lounge, and the same media session remains alive.
                        expectedSession.reconnecting(observation);
                        showHandoffNotification(title, video.requestToken());
                    } catch (RuntimeException ex) {
                        Logger.printInfo(() -> "Cast verification presentation unavailable");
                    }
                }
            }

            @Override
            public void onMediaStatus(JSONObject status) {
                synchronized (lifecycleLock) {
                    if (!currentMediaStatus(owner, expectedSession, token, video.requestToken())) return;
                    String state = status.optString("playerState");
                    JSONObject media = status.optJSONObject("media");
                    observation = CastPlaybackSnapshot.observe(observation, video.requestToken(),
                            video.startSeconds(), state, status.optString("idleReason"),
                            status.optDouble("currentTime"),
                            media == null ? Double.NaN : media.optDouble("duration"),
                            status.optDouble("playbackRate"), SystemClock.elapsedRealtime());
                    expectedSession.update(observation);
                    CastMenuLounge.onMediaStatus(observation, video.id(),
                            () -> currentMediaStatus(owner, expectedSession, token, video.requestToken()));
                    if (state.equals("PLAYING") || state.equals("PAUSED")) {
                        started = true;
                    }
                    final String idleReason = status.optString("idleReason");
                    if (started && CastPlaybackSnapshot.State.terminalState(state, idleReason) != null) {
                        // A session of the Cast menu stays connected, so the app can cast the next video.
                        if (idleReason.equals("FINISHED") && CastMenuLounge.requestsPlaybackToken(video.requestToken())) {
                            Logger.printDebug(() -> "Video finished, waiting for the next video");
                            started = false;
                            return;
                        }
                        // Finished, stopped from the device, or failed to play.
                        Logger.printDebug(() -> "Cast ended: " + idleReason);
                        CastConnection active = connection;
                        if (active != null) {
                            active.close();
                        }
                        return;
                    }
                    final boolean nowPaused = observation.state() == CastPlaybackSnapshot.State.PAUSED;
                    boolean restored = !verifyingHandoff && presentation.resume(controls.generation());
                    if (restored || (started && nowPaused != paused)) {
                        paused = nowPaused;
                        if (controls.matches(video.requestToken()) && nextVideo.get() == null) {
                            showPlaybackNotification(title, video.requestToken());
                        }
                    }
                }
            }

            @Override
            public void onLoadFailed() {
                // readUntilClosed returns FAILED; the generation-bound exit owns user feedback.
            }

            @Override
            public void onClosed() {
            }
        };
    }

    private CastMediaSession.Controls createControls(Thread owner, Object token) {
        return new CastMediaSession.Controls() {
            @Override
            public void play() {
                offerMediaCommand(owner, token, CastControlQueue.Kind.PLAYBACK, CastConnection::play);
            }

            @Override
            public void pause() {
                offerMediaCommand(owner, token, CastControlQueue.Kind.PLAYBACK, CastConnection::pause);
            }

            @Override
            public void seek(double seconds) {
                if (Double.isFinite(seconds) && seconds >= 0) {
                    offerMediaCommand(owner, token, CastControlQueue.Kind.SEEK, c -> c.seek(seconds));
                }
            }

            @Override
            public void stop() {
                // The MediaSession callback runs on the main thread, like onStartCommand.
                boolean accepted;
                synchronized (lifecycleLock) {
                    accepted = worker == owner && mediaControlToken == token && nextVideo.get() == null
                            && controls.matches(activeRequestToken);
                }
                if (accepted) stopCast(true);
            }

            @Override
            public void setVolume(double level) {
                if (Double.isFinite(level) && level >= 0 && level <= 1) {
                    offerMediaCommand(owner, token, CastControlQueue.Kind.VOLUME,
                            new VolumeCommand(CastVolumeIntent.absolute(level)));
                }
            }

            @Override
            public void adjustVolume(int direction) {
                offerRelativeVolume(owner, token, direction);
            }
        };
    }

    /** Relative commands use the live receiver state, never the Android UI's displayed level. */
    private void offerRelativeVolume(Thread owner, Object token, int direction) {
        synchronized (lifecycleLock) {
            CastConnection active = connection;
            if (worker != owner || mediaControlToken != token || nextVideo.get() != null
                    || verifyingHandoff || active == null || !active.hasControllableMedia()) return;
            Command queued = controls.peek(activeRequestToken, CastControlQueue.Kind.VOLUME);
            CastVolumeIntent<CastConnection> pending = queued instanceof VolumeCommand volume
                    ? volume.intent() : null;
            CastVolumeIntent<CastConnection> intent = CastVolumeIntent.relative(active,
                    active.getVolumeLevel(), direction, CastMediaSession.VOLUME_STEPS, pending);
            if (intent != null) {
                controls.offer(activeRequestToken, CastControlQueue.Kind.VOLUME, new VolumeCommand(intent));
            }
        }
    }

    private record VolumeCommand(CastVolumeIntent<CastConnection> intent) implements Command {
        @Override
        public void send(CastConnection active) throws IOException, JSONException {
            if (intent.appliesTo(active)) active.setVolume(intent.level());
        }
    }

    interface Command {
        void send(CastConnection castConnection) throws IOException, JSONException;
    }

    private void offerCommand(String requestToken, CastControlQueue.Kind kind, Command command) {
        synchronized (lifecycleLock) {
            if (worker != null && pendingExit == null) controls.offer(requestToken, kind, command);
        }
    }

    private void offerMediaCommand(Thread owner, Object token, CastControlQueue.Kind kind, Command command) {
        synchronized (lifecycleLock) {
            if (worker == owner && pendingExit == null && mediaControlToken == token && nextVideo.get() == null) {
                controls.offer(activeRequestToken, kind, command);
            }
        }
    }

    /** Only the reader/loader worker writes controls, never an old background task. */
    private void drainCommands(CastConnection active, Thread owner, Object token, String requestToken)
            throws IOException, JSONException {
        for (int i = 0; i < CastControlQueue.Kind.values().length; i++) {
            Command command;
            synchronized (lifecycleLock) {
                if (!ownsWorker() || worker != owner || mediaControlToken != token || connection != active
                        || verifyingHandoff || nextVideo.get() != null || !active.hasControllableMedia()) {
                    return;
                }
                command = controls.poll(requestToken);
            }
            if (command == null) return;
            // Do not retry a command after an uncertain socket write. Unattempted values remain
            // queued for an identity-verified reattachment of this exact playback.
            command.send(active);
        }
    }

    private boolean setPaused(String token, boolean pause) {
        synchronized (lifecycleLock) {
            // The existing bounded mailbox also accepts intent during preparation and handoff.
            return worker != null && pendingExit == null && controls.offer(token, CastControlQueue.Kind.PLAYBACK,
                    pause ? CastConnection::pause : CastConnection::play);
        }
    }

    /**
     * @param stopReceiverApp If the receiver app is closed, which returns the device to its idle screen.
     */
    private void stopCast(boolean stopReceiverApp) {
        String endedToken;
        synchronized (lifecycleLock) {
            endedToken = controls.generation();
        }
        closeCast(stopReceiverApp);
        long endedEpoch = lifecycleEpoch;
        CastMenuLounge.onCastEnded(endedToken, () -> worker == null && lifecycleEpoch == endedEpoch);
        running = false;
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void closeCast(boolean stopReceiverApp) {
        Thread thread;
        CastConnection castConnection;
        CastConnection pendingConnection;
        CastMediaSession session;
        CastStreamServer mediaServer;
        CastTerminalBarrier.Ticket<CastConnection> cleanup;
        synchronized (lifecycleLock) {
            nextVideo.set(null);
            lifecycleEpoch++;
            mediaControlToken = null;
            activeRequestToken = null;
            controls.clear();
            thread = worker;
            worker = null;
            pendingExit = null;
            verifyingHandoff = false;
            pendingConnection = verifyingConnection;
            verifyingConnection = null;
            castConnection = connection;
            if (castConnection != null) castConnection.retire();
            cleanup = stopReceiverApp && castConnection != null ? terminalCleanup.begin(castConnection) : null;
            // An unresolved predecessor cannot be overwritten. No unregistered app STOP.
            if (stopReceiverApp && castConnection != null && cleanup == null)
                Logger.printInfo(() -> "Cast terminal cleanup already pending");
            connection = null;
            session = mediaSession;
            mediaSession = null;
            mediaServer = server;
            server = null;
            castStreams = null;
        }
        if (thread != null) {
            thread.interrupt();
        }
        if (pendingConnection != null) {
            pendingConnection.close();
        }

        if (castConnection != null) {
            Utils.runOnBackgroundThread(() -> {
                ScheduledThreadPoolExecutor deadlines = null;
                boolean confirmed = false;
                try {
                    if (cleanup != null) {
                        // Do not share the reader/output with the revoked worker. If it is
                        // blocked, close without attempting STOP and leave remote state unknown.
                        if (thread != null && thread != Thread.currentThread()) thread.join(2000);
                        if (thread == null || !thread.isAlive()) {
                            deadlines = terminalDeadlines();
                            confirmed = castConnection.stopReceiverAppConfirmed(deadlines,
                                    System.nanoTime() + TimeUnit.SECONDS.toNanos(5));
                        }
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } catch (IOException | JSONException ex) {
                    Logger.printInfo(() -> "Cast terminal STOP not confirmed");
                } finally {
                    if (deadlines != null) deadlines.shutdownNow();
                    // Keep the old source reachable through proof/STOP. Closing it before
                    // the proof can itself turn a still-owned media session into an error.
                    if (cleanup != null) closeMediaServer(mediaServer);
                    castConnection.close();
                    if (cleanup != null) {
                        final boolean result = confirmed;
                        Logger.printInfo(() -> "Cast terminal STOP confirmed=" + result);
                        terminalCleanup.finish(cleanup, result);
                    }
                }
            });
        }

        if (session != null) {
            session.release();
        }

        if (cleanup == null) closeMediaServer(mediaServer);

        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
        wakeLock = null;
        paused = false;
        lastProgress = -1;

        // The worker exclusively owns and cleans its cache; a previous worker must never
        // delete files being prepared or served by a replacement session.
    }

    private static void closeMediaServer(@Nullable CastStreamServer mediaServer) {
        if (mediaServer == null) return;
        try {
            mediaServer.close();
        } catch (IOException ex) {
            Logger.printInfo(() -> "Could not close the cast server", ex);
        }
    }

    @Override
    public void onDestroy() {
        instance = null;
        if (running) {
            closeCast(true);
            running = false;
        }
        super.onDestroy();
    }

    private static String thumbnailUrl(String videoId) {
        return "https://i.ytimg.com/vi/" + videoId + "/hqdefault.jpg";
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // The app declares the notification permission. Without it the notification is not shown,
    // and the cast still works.
    @SuppressLint("NotificationPermission")
    private void showProgress(float fraction, String token) {
        final int progress = (int) (fraction * PROGRESS_MAX);
        if (progress == lastProgress) {
            return;
        }
        lastProgress = progress;
        getManager().notify(NOTIFICATION_ID, buildProgressNotification(progress, token));
    }

    private Notification buildProgressNotification(int progress, String token) {
        return createBuilder()
                .setContentTitle(str("morphe_cast_ad_free_preparing", deviceName))
                .setProgress(PROGRESS_MAX, progress, progress <= 0)
                .addAction(createAction(ACTION_STOP, str("morphe_cast_ad_free_stop"), token))
                .build();
    }

    @SuppressLint("NotificationPermission")
    private void showPlaybackNotification(String title, String token) {
        Notification.Builder builder = createBuilder()
                .setContentTitle(title)
                .setContentText(str("morphe_cast_ad_free_casting", deviceName))
                .addAction(paused
                        ? createAction(ACTION_PLAY, str("morphe_cast_ad_free_play"), token)
                        : createAction(ACTION_PAUSE, str("morphe_cast_ad_free_pause"), token))
                .addAction(createAction(ACTION_STOP, str("morphe_cast_ad_free_stop"), token));
        addDashboardAction(builder);
        CastMediaSession session = mediaSession;
        if (session != null) {
            // The system shows the media controls of the session, with a seek bar.
            builder.setStyle(new Notification.MediaStyle()
                    .setMediaSession(session.getToken())
                    .setShowActionsInCompactView(0, 1));
        }
        getManager().notify(NOTIFICATION_ID, builder.build());
    }

    /** Display local verification, not a claim that the receiver stopped or speakers are audible. */
    @SuppressLint("NotificationPermission")
    private void showHandoffNotification(String title, String token) {
        Notification.Builder builder = createBuilder()
                .setContentTitle(title)
                .setContentText(str("morphe_cast_ad_free_verifying_connection", deviceName))
                .addAction(createAction(ACTION_STOP, str("morphe_cast_ad_free_stop"), token));
        addDashboardAction(builder);
        CastMediaSession session = mediaSession;
        if (session != null) {
            builder.setStyle(new Notification.MediaStyle()
                    .setMediaSession(session.getToken())
                    .setShowActionsInCompactView(0));
        }
        getManager().notify(NOTIFICATION_ID, builder.build());
    }

    /** Optional explicit user navigation. No network request or Cast command is sent here. */
    private void addDashboardAction(Notification.Builder builder) {
        try {
            Intent dashboard = CastDashboardNavigation.intent();
            if (dashboard == null) return;
            PendingIntent open = PendingIntent.getActivity(this, 0x4841, dashboard,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            builder.addAction(new Notification.Action.Builder(null,
                    str("morphe_cast_home_assistant_open_title"), open).build());
        } catch (RuntimeException ex) {
            // Optional navigation must never break the playback notification or cast worker.
            Logger.printInfo(() -> "Cast dashboard shortcut unavailable");
        }
    }

    private Notification.Builder createBuilder() {
        createChannel();
        return new Notification.Builder(this, NOTIFICATION_CHANNEL)
                .setSmallIcon(NOTIFICATION_ICON)
                .setOngoing(true)
                .setOnlyAlertOnce(true);
    }

    private Notification.Action createAction(String action, String title, String token) {
        // PendingIntent identity ignores extras. Distinct data prevents Android from updating
        // the authority of an old notification when the next playback uses the same action.
        Intent command = new Intent(this, CastAdFreeService.class).setAction(action)
                .setData(Uri.fromParts("morphe-cast-control", token, null))
                .putExtra(EXTRA_PLAYBACK_TOKEN, token);
        PendingIntent intent = PendingIntent.getService(this, 0, command, PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Action.Builder(null, title, intent).build();
    }

    private NotificationManager getManager() {
        return getSystemService(NotificationManager.class);
    }

    private void createChannel() {
        NotificationManager manager = getManager();
        if (manager.getNotificationChannel(NOTIFICATION_CHANNEL) == null) {
            manager.createNotificationChannel(new NotificationChannel(NOTIFICATION_CHANNEL,
                    str("morphe_cast_ad_free_notification_channel"),
                    NotificationManager.IMPORTANCE_LOW));
        }
    }
}
