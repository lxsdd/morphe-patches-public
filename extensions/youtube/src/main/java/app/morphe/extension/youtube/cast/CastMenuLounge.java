/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches/pull/5484
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.cast;

import android.content.Context;
import android.os.Bundle;
import android.os.SystemClock;

import androidx.annotation.Nullable;

import com.google.common.util.concurrent.ListenableFuture;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.youtube.settings.Settings;

/**
 * Lists Cast devices in the app's own Cast menu, and lets the app's casting UI control a cast to the
 * Default Media Receiver.
 * <p>
 * The app connects to a TV through a lounge: a channel to YouTube's servers that relays messages such
 * as setPlaylist, play, pause and seekTo to the TV, and nowPlaying and onStateChange back. The Cast
 * devices are added to the app as paired lounge screens. When one is chosen, the channel of its session
 * does not connect to the servers. It answers as the TV would, and plays the video with
 * {@link CastAdFreeService}.
 */
@SuppressWarnings("unused")
public final class CastMenuLounge {

    /**
     * Added to the class of the MDX screen manager, whose screens the app lists in its Cast menu.
     */
    public interface ScreenManagerInterface {
        /**
         * Adds a paired screen with the name and ids.
         *
         * @return The screen.
         */
        Object patch_addScreen(String name, String screenId, String loungeDeviceId);

        /**
         * Removes a screen that {@link #patch_addScreen} added.
         */
        void patch_removeScreen(Object screen);
    }

    /**
     * Added to the class of a paired screen.
     */
    public interface ScreenInterface {
        /**
         * @return The {@link ScreenInfoInterface} of the screen.
         */
        Object patch_getScreenInfo();
    }

    /**
     * Added to the class of the screen information of a paired screen.
     */
    public interface ScreenInfoInterface {
        String patch_getLoungeDeviceId();
    }

    /**
     * Added to the class of the cloud channel, the connection of a session to the lounge.
     */
    public interface CloudChannelInterface {
        /**
         * Gives a lounge message to the session, as if the lounge sent it.
         */
        void patch_receiveMessage(String method, JSONObject data);

        /**
         * @return The parameters the session connects with, such as the video and position to play.
         */
        @Nullable
        Map<String, String> patch_getConnectParams();
    }

    /**
     * An already completed future, the result of a message sent to the fake lounge.
     */
    private static final class CompletedFuture implements ListenableFuture<Object> {
        @Override
        public void addListener(Runnable listener, Executor listenerExecutor) {
            listenerExecutor.execute(listener);
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            return false;
        }

        @Override
        public boolean isCancelled() {
            return false;
        }

        @Override
        public boolean isDone() {
            return true;
        }

        @Override
        @Nullable
        public Object get() {
            return null;
        }

        @Override
        @Nullable
        public Object get(long timeout, TimeUnit unit) {
            return null;
        }
    }

    private static final String SCREEN_ID_PREFIX = "morphe-cast-screen-";
    private static final String DEVICE_ID_PREFIX = "morphe-cast-device-";
    private static final String SCREEN_NAME_SUFFIX = " (no ads)";
    /**
     * State of a connected cloud channel.
     */
    private static final int CHANNEL_CONNECTED = 2;
    /**
     * Key of the discovery request of a media route provider.
     */
    private static final String ACTIVE_SCAN_KEY = "activeScan";

    private static final int CPN_LENGTH = 16;
    private static final Random random = new Random();
    private static final ListenableFuture<Object> COMPLETED_FUTURE = new CompletedFuture();
    /**
     * The found Cast devices, by the lounge device id of their screen.
     */
    private static final Map<String, CastDeviceFinder.CastDevice> devicesById = new ConcurrentHashMap<>();
    /**
     * The screens added for the devices, by the lounge device id. Changed on the main thread, and read by
     * the route provider of the app.
     */
    private static final Map<String, Object> screensById = new ConcurrentHashMap<>();
    /**
     * The lounge device ids of the devices found by the current scan. Used on the main thread.
     */
    private static final Set<String> seenIds = new HashSet<>();
    /**
     * How long after the Cast menu closed a session that connects was started by picking its device.
     */
    private static final long CAST_MENU_PICK_MILLISECONDS = 10_000;
    private static final CastLoungeDispatch dispatch = new CastLoungeDispatch(
            Executors.newSingleThreadExecutor(),
            () -> Logger.printInfo(() -> "Local Cast dispatch failed"));

    @Nullable
    private static volatile ScreenManagerInterface screenManager;
    @Nullable
    private static CastDeviceFinder finder;
    /**
     * If the Cast menu of the app is open. Used on the main thread.
     */
    private static volatile boolean scanRequested;
    /**
     * When the Cast menu of the app last closed, such as when a device was picked in it.
     */
    private static volatile long castMenuClosedMillis = -1;
    /**
     * If the local network permission was asked for in this run of the app. Used on the main thread.
     */
    private static boolean permissionRequested;
    private static final CastLoungeSessions<CloudChannelInterface, CastDeviceFinder.CastDevice>
            sessions = new CastLoungeSessions<>();

    /** Capture one binding, never combine a replacement channel with a previous playback token. */
    @Nullable
    private static CastLoungeSessions.Session<CloudChannelInterface, CastDeviceFinder.CastDevice>
    currentFor(Object cloudChannel) {
        return sessions.forChannel(cloudChannel);
    }

    // region Injection points

    /**
     * Injection point: end of the constructor of the MDX screen manager.
     */
    public static void setScreenManager(ScreenManagerInterface manager) {
        if (!Settings.CAST_AD_FREE_CAST_MENU.get()) {
            return;
        }
        Utils.runOnMainThread(() -> screenManager = manager);
    }

    /**
     * Injection point: start of the discovery request change of the media route provider of the screens.
     * The request is active while the Cast menu of the app is open.
     */
    public static void onRouteDiscoveryRequest(@Nullable Bundle request) {
        if (!Settings.CAST_AD_FREE_CAST_MENU.get()) {
            return;
        }
        final boolean activeScan = request != null && request.getBoolean(ACTIVE_SCAN_KEY);
        Utils.runOnMainThread(() -> {
            if (scanRequested && !activeScan) {
                castMenuClosedMillis = SystemClock.elapsedRealtime();
            }
            scanRequested = activeScan;
            if (activeScan) {
                startFinder();
            } else {
                stopFinder();
            }
        });
    }

    /**
     * Injection point: description of the route of a screen in the Cast menu.
     *
     * @return No description for our screens, which the menu would show as "Playing YouTube".
     */
    public static String getRouteDescription(Object screen, String original) {
        if (screenManager == null) {
            return original;
        }
        try {
            // Checked by id, as the app builds the route of a screen while the screen is added.
            if (screen instanceof ScreenInterface screenWithInfo
                    && screenWithInfo.patch_getScreenInfo() instanceof ScreenInfoInterface screenInfo
                    && isOurDeviceId(screenInfo.patch_getLoungeDeviceId())) {
                return "";
            }
        } catch (Exception ex) {
            Logger.printException(() -> "getRouteDescription failure", ex);
        }
        return original;
    }

    /**
     * Injection point: start of removing a paired screen. The app regularly replaces the paired screens
     * with the ones of the account, which would remove ours.
     *
     * @return If the screen is ours, and is kept.
     */
    public static boolean keepScreen(ScreenInfoInterface screenInfo) {
        try {
            return !devicesById.isEmpty() && devicesById.containsKey(screenInfo.patch_getLoungeDeviceId());
        } catch (Exception ex) {
            Logger.printException(() -> "keepScreen failure", ex);
            return false;
        }
    }

    /**
     * Injection point: start of a cloud session connecting its channel to the screen.
     */
    public static void onSessionConnect(CloudChannelInterface cloudChannel, ScreenInfoInterface screenInfo) {
        if (!Settings.CAST_AD_FREE_CAST_MENU.get()) {
            return;
        }
        try {
            String deviceId = screenInfo.patch_getLoungeDeviceId();
            if (!isOurDeviceId(deviceId)) {
                return;
            }
            sessions.bind(cloudChannel, deviceId);
            Logger.printDebug(() -> "Session connecting to local Cast screen");
        } catch (Exception ex) {
            Logger.printException(() -> "onSessionConnect failure", ex);
        }
    }

    /**
     * Injection point: start of connecting a cloud channel.
     *
     * @return If the channel is ours. The original connect is then skipped, and {@link #connect} called.
     */
    public static boolean isOurChannel(Object cloudChannel) {
        return currentFor(cloudChannel) != null;
    }

    /**
     * Injection point: connects our channel, instead of the original connect.
     */
    public static void connect(Object cloudChannel) {
        try {
            var binding = currentFor(cloudChannel);
            if (binding == null) return;
            Map<String, String> original = binding.channel.patch_getConnectParams();
            Map<String, String> params = original == null ? null : new HashMap<>(original);
            dispatch.barrier(() -> {
                if (!sessions.owns(binding) || binding.initialized) return;
                binding.initialized = true;
                try {
                    readConnectParams(binding, params);
                    onConnected(binding);
                } catch (Exception ex) {
                    Logger.printInfo(() -> "Local Cast connection initialization failed");
                    sendToApp(binding, "SCREEN_DISCONNECTED", new JSONObject());
                }
            });
        } catch (Exception ex) {
            Logger.printInfo(() -> "Local Cast connect parameter capture failed");
        }
    }

    /**
     * Injection point: start of the state getter of a cloud channel.
     *
     * @return The state, or -1 for the original.
     */
    public static int state(Object cloudChannel) {
        return currentFor(cloudChannel) != null ? CHANNEL_CONNECTED : -1;
    }

    /**
     * Injection point: start of sending a message on a cloud channel.
     *
     * @return A completed future if the channel is ours, or null for the original.
     */
    @Nullable
    public static ListenableFuture<Object> send(Object cloudChannel, Enum<?> method, @Nullable Map<String, String> params) {
        var binding = currentFor(cloudChannel);
        if (binding == null) return null;
        try {
            final String name = method.name();
            Map<String, String> captured = params == null ? null : new HashMap<>(params);
            // Validate before replacing a pending intent: invalid input must not erase a valid seek/volume.
            if ("SEEK_TO".equals(name) && !Double.isFinite(CastLoungeSessions.position(
                    captured == null ? null : captured.get("newTime"), Double.NaN))) return COMPLETED_FUTURE;
            if ("SET_VOLUME".equals(name) && !CastVolumeState.validLevel(CastVolumeState.commandLevel(
                    captured == null ? null : captured.get("volume")))) return COMPLETED_FUTURE;
            Runnable command = () -> {
                if (sessions.owns(binding) && binding.ready) onCommand(binding, name, captured);
            };
            String kind = switch (name) {
                case "PLAY", "PAUSE" -> "playback";
                case "SEEK_TO" -> "seek";
                case "SET_VOLUME" -> "volume";
                default -> null;
            };
            if (kind == null) dispatch.barrier(command);
            else dispatch.latest(binding, "control", kind, command);
        } catch (Exception ex) {
            Logger.printInfo(() -> "Local Cast command capture failed");
        }
        return COMPLETED_FUTURE;
    }

    /** Injection point: disconnect only the observed channel binding. */
    public static boolean disconnect(Object cloudChannel) {
        var binding = currentFor(cloudChannel);
        if (binding == null) return false;
        if (!sessions.clear(binding)) return true;
        try {
            Context context = Utils.getContext();
            if (CastAdFreeService.isRunning()) {
                Utils.runOnMainThread(() -> {
                    if (sessions.current() == null) CastAdFreeService.stop(context, binding.request().token());
                });
            }
        } catch (Exception ex) {
            Logger.printInfo(() -> "Local Cast disconnect failed");
        }
        return true;
    }

    // endregion

    /**
     * Called by the cast service when the cast ends, such as when it is stopped on the device.
     * The app then ends its session, as when a TV leaves the lounge.
     */
    static void onCastEnded(String playbackToken, BooleanSupplier stillEnded) {
        var binding = sessions.current();
        if (binding == null || playbackToken == null || !playbackToken.equals(binding.request().token())) return;
        dispatch.barrier(() -> {
            if (sessions.owns(binding) && playbackToken.equals(binding.request().token()) && stillEnded.getAsBoolean()) {
                sendToApp(binding, "SCREEN_DISCONNECTED", new JSONObject());
            }
        });
    }

    /**
     * @return If the app has a session connected to a device of the Cast menu. The session stays connected when a
     *         video ends, so the app can cast the next one.
     */
    public static boolean isConnected() {
        return sessions.current() != null;
    }

    /** Both UI surfaces consume the same normalized receiver observation. */
    static void onMediaStatus(CastPlaybackSnapshot snapshot, String expectedVideo, BooleanSupplier current) {
        String expectedCpn = snapshot.generation();
        var binding = sessions.current();
        if (binding == null || !binding.matches(expectedVideo, expectedCpn)
                || snapshot.state() == CastPlaybackSnapshot.State.STOPPED) return;
        Runnable publish = () -> {
            if (!sessions.owns(binding) || !binding.matches(expectedVideo, expectedCpn)
                    || !current.getAsBoolean()) return;
            try {
                double oldDuration = binding.lastPlayback == null ? -1 : binding.lastPlayback.durationSeconds();
                boolean stateEvent = binding.recordObservation(expectedVideo, snapshot);
                // Keep duplicate terminal observations for explicit queries, but do not
                // resend an unsolicited terminal status even when duration is corrected.
                if (stateEvent && snapshot.durationSeconds() >= 0 && snapshot.durationSeconds() != oldDuration
                        && current.getAsBoolean()) {
                    sendToApp(binding, "NOW_PLAYING", nowPlaying(binding, snapshot));
                }
                if (stateEvent && sessions.owns(binding) && binding.matches(expectedVideo, expectedCpn)
                        && current.getAsBoolean()) {
                    sendToApp(binding, "ON_STATE_CHANGED", stateParams(snapshot));
                }
            } catch (JSONException ex) {
                Logger.printInfo(() -> "Local Cast media status rejected");
            }
        };
        // Preserve the ordering of terminal observations; repeated end transitions are
        // suppressed on the owning lounge executor after checking the exact request.
        if (snapshot.state() == CastPlaybackSnapshot.State.ENDED) dispatch.barrier(publish);
        else dispatch.latest(binding, "media:" + expectedCpn + ":" + snapshot.state(), "snapshot", publish);
    }

    static boolean requestsPlayback(String video, String token) {
        return sessions.requests(video, token);
    }

    static boolean requestsPlaybackToken(String token) {
        return sessions.requestsToken(token);
    }

    /** Read the latest preference for this exact playback, including before service startup. */
    static String captionsFor(String token) {
        return sessions.captionsFor(token);
    }

    /** Publish only confirmed receiver state on the same active lounge playback. */
    static void onVolumeStatus(CastVolumeState reported, String expectedVideo, String expectedCpn,
                               BooleanSupplier current) {
        var binding = sessions.current();
        if (binding == null || !reported.complete() || !binding.matches(expectedVideo, expectedCpn)) return;
        dispatch.latest(binding, "volume:" + expectedCpn, "snapshot", () -> {
            if (!sessions.owns(binding) || !binding.matches(expectedVideo, expectedCpn)
                    || !current.getAsBoolean()) return;
            try {
                sendToApp(binding, "ON_VOLUME_CHANGED", new JSONObject()
                        .put("volume", String.valueOf(reported.percent()))
                        .put("muted", String.valueOf(reported.muted())));
            } catch (JSONException ex) {
                Logger.printInfo(() -> "Local Cast volume status rejected");
            }
        });
    }

    private static void startFinder() {
        if (finder != null || screenManager == null) {
            return;
        }
        Context context = Utils.getContext();
        // The app finds its own Cast devices without the permission, and asks for it only once a device is picked.
        // Asked once per run of the app, so a user who declines is not asked every time the menu opens.
        if (!CastDeviceFinder.hasLocalNetworkPermission(context)) {
            if (!permissionRequested) {
                permissionRequested = true;
                CastDeviceFinder.requestLocalNetworkPermission(() -> {
                    if (scanRequested) {
                        startFinder();
                    }
                });
            }
            return;
        }
        Logger.printDebug(() -> "Finding Cast devices");
        seenIds.clear();
        CastDeviceFinder next = new CastDeviceFinder(context, CastMenuLounge::addScreen);
        finder = next;
        try {
            next.start();
        } catch (RuntimeException ex) {
            finder = null;
            try {
                next.stop();
            } catch (RuntimeException cleanup) {
                Logger.printException(() -> "Cast discovery cleanup failed", cleanup);
            }
            Logger.printException(() -> "Cast discovery start failed", ex);
        }
    }

    /**
     * Stops finding Cast devices. Expire unseen inactive screens only after a sufficiently long,
     * successful, drained scan. Keep the existing menu on partial or failed discovery.
     */
    private static void stopFinder() {
        if (finder == null) {
            return;
        }
        CastDeviceFinder previous = finder;
        boolean prune = previous.canPruneMenuRoutes();
        finder = null;
        try {
            previous.stop();
        } catch (RuntimeException ex) {
            Logger.printException(() -> "Cast discovery stop failed", ex);
            return;
        }
        ScreenManagerInterface manager = screenManager;
        if (!prune || manager == null) return;
        for (String id : devicesById.keySet()) {
            Object screen = screensById.get(id);
            var active = sessions.current();
            if (!seenIds.contains(id) && (active == null || !id.equals(active.deviceId)) && screen != null) {
                // Remove the keepScreen admission before calling the native removal hook.
                CastDeviceFinder.CastDevice removed = devicesById.remove(id);
                if (removed == null) continue;
                try {
                    manager.patch_removeScreen(screen);
                    screensById.remove(id, screen);
                } catch (RuntimeException ex) {
                    devicesById.putIfAbsent(id, removed);
                    Logger.printException(() -> "Cast screen removal failed", ex);
                }
            }
        }
    }

    private static void addScreen(CastDeviceFinder.CastDevice castDevice) {
        try {
            ScreenManagerInterface manager = screenManager;
            if (manager == null) {
                return;
            }
            String endpoint = castDevice.endpointKey();
            String id = CastDiscoveryIdentity.routeKey(castDevice.advertisedId(), endpoint, key -> {
                CastDeviceFinder.CastDevice existing = devicesById.get(DEVICE_ID_PREFIX + key);
                return existing == null ? null : existing.endpointKey();
            });
            String deviceId = DEVICE_ID_PREFIX + id;
            if (CastDiscoveryIdentity.normalize(castDevice.advertisedId()).isEmpty()
                    && !devicesById.containsKey(deviceId) && castDevice.discoverySource() != null
                    && castDevice.discoverySource().complete()) {
                var observations = new ArrayList<CastDiscoveryIdentity.Observation>();
                for (var entry : devicesById.entrySet()) {
                    CastDeviceFinder.CastDevice existing = entry.getValue();
                    if (endpoint.equals(existing.endpointKey())) {
                        observations.add(new CastDiscoveryIdentity.Observation(entry.getKey(), endpoint,
                                existing.advertisedId(), existing.discoverySource()));
                    }
                }
                String known = CastDiscoveryIdentity.knownRouteForPartial(endpoint,
                        castDevice.discoverySource(), observations);
                if (known != null && screensById.containsKey(known)) {
                    // A missing TXT id must not replace the proven routing data or existing screen.
                    seenIds.add(known);
                    return;
                }
            }
            seenIds.add(deviceId);
            CastDeviceFinder.CastDevice previous = devicesById.put(deviceId, castDevice);
            if (screensById.containsKey(deviceId)) {
                return;
            }
            try {
                Object screen = manager.patch_addScreen(castDevice.name() + SCREEN_NAME_SUFFIX,
                        SCREEN_ID_PREFIX + id, deviceId);
                if (screen == null) throw new IllegalStateException("Cast screen was not created");
                screensById.put(deviceId, screen);
            } catch (Exception ex) {
                if (previous == null) devicesById.remove(deviceId, castDevice);
                else devicesById.replace(deviceId, castDevice, previous);
                throw ex;
            }
        } catch (Exception ex) {
            Logger.printException(() -> "addScreen failure", ex);
        }
    }

    /**
     * Takes the video and position the app connects with, from its setPlaylist or connect parameters.
     */
    private static void readConnectParams(
            CastLoungeSessions.Session<CloudChannelInterface, CastDeviceFinder.CastDevice> binding,
            @Nullable Map<String, String> params) throws JSONException {
        if (params == null) return;
        String id = params.get("videoId");
        String time = params.get("currentTime");
        String list = params.get("listId");
        String states = params.get("setStatesParams");
        if (states != null) {
            JSONObject playlist = new JSONObject(states).optJSONObject("setPlaylistParams");
            if (playlist != null) {
                id = playlist.optString("videoId");
                time = playlist.optString("currentTime");
                // Nested playlist parameters own their own metadata; do not borrow outer context.
                Object nestedList = playlist.opt("listId");
                list = nestedList instanceof String value ? value : null;
            }
        }
        if (id != null && !id.isEmpty()) {
            binding.begin(id, newCpn(), CastLoungeSessions.position(time, 0), list);
        }
    }

    private static void onConnected(
            CastLoungeSessions.Session<CloudChannelInterface, CastDeviceFinder.CastDevice> binding) throws JSONException {
        if (!sessions.owns(binding)) return;
        var found = devicesById.get(binding.deviceId);
        if (found == null || (binding.request().videoId().isEmpty() && !isPickedInCastMenu())) {
            sendToApp(binding, "SCREEN_DISCONNECTED", new JSONObject());
            return;
        }
        binding.device = found;
        binding.ready = true;
        JSONArray devices = new JSONArray().put(new JSONObject()
                .put("app", "lb-v4")
                .put("name", found.name())
                .put("id", binding.deviceId)
                .put("type", "LOUNGE_SCREEN")
                .put("clientName", "tvhtml5")
                .put("capabilities", ""));
        sendToApp(binding, "LOUNGE_STATUS", new JSONObject().put("devices", devices.toString()));
        if (binding.request().videoId().isEmpty()) {
            sendToApp(binding, "NOW_PLAYING", new JSONObject());
            return;
        }
        sendCurrentPlayback(binding);
        startCast(binding, found, binding.request());
    }

    /**
     * @return If the lounge device id is of a screen this patch added.
     */
    private static boolean isOurDeviceId(@Nullable String loungeDeviceId) {
        return loungeDeviceId != null && loungeDeviceId.startsWith(DEVICE_ID_PREFIX);
    }

    /**
     * @return If the device of the session was just picked in the Cast menu, and the session was not restored.
     */
    private static boolean isPickedInCastMenu() {
        long closed = castMenuClosedMillis;
        long now = SystemClock.elapsedRealtime();
        return scanRequested || (closed >= 0 && now >= closed && now - closed < CAST_MENU_PICK_MILLISECONDS);
    }

    private static void onCommand(
            CastLoungeSessions.Session<CloudChannelInterface, CastDeviceFinder.CastDevice> binding,
            String name, @Nullable Map<String, String> params) {
        if (!sessions.owns(binding) || !binding.ready) return;
        try {
            switch (name) {
                case "SET_PLAYLIST", "SET_VIDEO" -> {
                    String id = params == null ? null : params.get("videoId");
                    final double time = CastLoungeSessions.position(params == null ? null : params.get("currentTime"), 0);
                    String list = params == null ? null : params.get("listId");
                    var castDevice = binding.device;
                    if (castDevice != null && binding.acceptsVideo(id)) {
                        binding.begin(id, newCpn(), time, list);
                        startCast(binding, castDevice, binding.request());
                    } else {
                        binding.updatePlaylist(id, list);
                    }
                    sendCurrentPlayback(binding);
                }
                case "PLAY" -> CastAdFreeService.command(binding.request().token(), CastControlQueue.Kind.PLAYBACK, CastConnection::play);
                case "PAUSE" -> CastAdFreeService.command(binding.request().token(), CastControlQueue.Kind.PLAYBACK, CastConnection::pause);
                case "SEEK_TO" -> {
                    final double time = CastLoungeSessions.position(params == null ? null : params.get("newTime"), Double.NaN);
                    if (Double.isFinite(time)) {
                        CastAdFreeService.command(binding.request().token(), CastControlQueue.Kind.SEEK, connection -> connection.seek(time));
                    }
                }
                case "SET_VOLUME" -> {
                    final double level = CastVolumeState.commandLevel(params == null ? null : params.get("volume"));
                    if (CastVolumeState.validLevel(level)) CastAdFreeService.setVolume(binding.request().token(), level);
                }
                case "STOP_VIDEO", "STOP" -> {
                    Context context = Utils.getContext();
                    String token = binding.request().token();
                    Utils.runOnMainThread(() -> {
                        if (sessions.owns(binding) && token.equals(binding.request().token())) {
                            CastAdFreeService.stop(context, token);
                        }
                    });
                }
                case "SET_SUBTITLES_TRACK" -> {
                    String vssId = params == null ? null : params.get("vss_id");
                    binding.captions = vssId == null ? "" : vssId;
                    CastAdFreeService.setCaptions(binding.request().token(), binding.captions);
                    sendToApp(binding, "ON_SUBTITLES_TRACK_CHANGED", params == null ? new JSONObject() : new JSONObject(params));
                }
                case "GET_NOW_PLAYING" -> sendCurrentPlayback(binding);
                default -> Logger.printDebug(() -> "Unhandled local Cast command");
            }
        } catch (Exception ex) {
            Logger.printInfo(() -> "Local Cast command rejected");
        }
    }

    private static void startCast(
            CastLoungeSessions.Session<CloudChannelInterface, CastDeviceFinder.CastDevice> binding,
            CastDeviceFinder.CastDevice castDevice, CastLoungeSessions.Request request) {
        Context context = Utils.getContext();
        Utils.runOnMainThread(() -> {
            if (sessions.owns(binding) && binding.request() == request && !request.token().isEmpty()) {
                CastAdFreeService.start(context, castDevice, request.videoId(), request.startSeconds(), request.token());
            }
        });
    }

    private static void sendCurrentPlayback(
            CastLoungeSessions.Session<CloudChannelInterface, CastDeviceFinder.CastDevice> binding) throws JSONException {
        CastLoungeSessions.Request request = binding.request();
        if (request.videoId().isEmpty()) {
            sendToApp(binding, "NOW_PLAYING", new JSONObject());
            return;
        }
        CastPlaybackSnapshot snapshot = CastPlaybackSnapshot.current(binding.lastPlayback, request.token(),
                request.startSeconds(), SystemClock.elapsedRealtime());
        sendToApp(binding, "NOW_PLAYING", nowPlaying(binding, snapshot));
    }

    private static JSONObject nowPlaying(
            CastLoungeSessions.Session<CloudChannelInterface, CastDeviceFinder.CastDevice> binding,
            CastPlaybackSnapshot snapshot) throws JSONException {
        return stateParams(snapshot).put("videoId", binding.request().videoId()).put("listId", binding.playlistId());
    }

    private static JSONObject stateParams(CastPlaybackSnapshot snapshot) throws JSONException {
        double duration = Math.max(0, snapshot.durationSeconds()); // Existing lounge wire convention.
        return new JSONObject()
                .put("currentTime", format(snapshot.seconds()))
                .put("duration", format(duration))
                .put("loadedTime", format(snapshot.seconds()))
                .put("seekableStartTime", "0")
                .put("seekableEndTime", format(duration))
                .put("state", String.valueOf(snapshot.state().loungeState()))
                .put("cpn", snapshot.generation());
    }

    private static void sendToApp(
            CastLoungeSessions.Session<CloudChannelInterface, CastDeviceFinder.CastDevice> binding,
            String method, JSONObject data) {
        if (!sessions.owns(binding)) return;
        try {
            binding.channel.patch_receiveMessage(method, data);
        } catch (Exception ex) {
            Logger.printInfo(() -> "Local Cast response delivery failed");
        }
    }

    private static String newCpn() {
        final String chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
        StringBuilder nonce = new StringBuilder(CPN_LENGTH);
        for (int i = 0; i < CPN_LENGTH; i++) {
            nonce.append(chars.charAt(random.nextInt(chars.length())));
        }
        return nonce.toString();
    }

    private static String format(double seconds) {
        return String.format(Locale.US, "%.3f", seconds);
    }
}
