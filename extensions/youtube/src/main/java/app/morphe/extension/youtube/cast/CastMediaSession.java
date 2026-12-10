/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches/pull/5484
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.cast;

import android.content.Context;
import android.media.MediaMetadata;
import android.media.VolumeProvider;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;


/**
 * Media session of a cast, so the system media controls, the lock screen and the volume keys
 * control the playback on the Cast device.
 */
final class CastMediaSession {

    interface Controls {
        void play();

        void pause();

        void seek(double seconds);

        void stop();

        void setVolume(double level);

        void adjustVolume(int direction);
    }

    private static final String TAG = "MorpheCastAdFree";
    /**
     * Volume steps, like the 5% steps of Cast devices.
     */
    static final int VOLUME_STEPS = 20;
    private static final long ACTIONS = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
            | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SEEK_TO | PlaybackState.ACTION_STOP;

    private final MediaSession session;
    private final VolumeProvider volume;
    private final String title;
    private long durationMilliseconds = -1;

    /**
     * The callbacks are called on the main thread.
     */
    CastMediaSession(Context context, String title, CastPlaybackSnapshot initial, Controls controls) {
        this.title = title;
        session = new MediaSession(context, TAG);
        session.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() {
                controls.play();
            }

            @Override
            public void onPause() {
                controls.pause();
            }

            @Override
            public void onSeekTo(long position) {
                controls.seek(position / 1000.0);
            }

            @Override
            public void onStop() {
                controls.stop();
            }
        }, new Handler(Looper.getMainLooper()));
        volume = new VolumeProvider(VolumeProvider.VOLUME_CONTROL_ABSOLUTE, VOLUME_STEPS, VOLUME_STEPS) {
            @Override
            public void onSetVolumeTo(int steps) {
                setVolume(steps);
            }

            @Override
            public void onAdjustVolume(int direction) {
                controls.adjustVolume(direction);
            }

            private void setVolume(int steps) {
                final int clamped = Math.max(0, Math.min(VOLUME_STEPS, steps));
                controls.setVolume((double) clamped / VOLUME_STEPS);
            }
        };
        session.setPlaybackToRemote(volume);
        setMetadata();
        session.setPlaybackState(new PlaybackState.Builder()
                .setState(PlaybackState.STATE_CONNECTING, CastPlaybackSnapshot.millis(initial.seconds()), 0,
                        initial.positionAtMillis())
                .setActions(PlaybackState.ACTION_STOP)
                .build());
        session.setActive(true);
    }

    MediaSession.Token getToken() {
        return session.getSessionToken();
    }

    /** A local verification phase is not a receiver-reported pause or buffering event. */
    void reconnecting(CastPlaybackSnapshot lastConfirmed) {
        session.setPlaybackState(new PlaybackState.Builder()
                .setState(PlaybackState.STATE_CONNECTING, CastPlaybackSnapshot.millis(lastConfirmed.seconds()), 0,
                        lastConfirmed.positionAtMillis())
                .setActions(PlaybackState.ACTION_STOP)
                .build());
    }

    /** Project the already normalized observation, rather than parsing the wire again. */
    void update(CastPlaybackSnapshot snapshot) {
        final long duration = CastPlaybackSnapshot.millis(snapshot.durationSeconds());
        if (duration != durationMilliseconds) {
            durationMilliseconds = duration;
            setMetadata();
        }
        final int state = switch (snapshot.state()) {
            case PLAYING -> PlaybackState.STATE_PLAYING;
            case PAUSED -> PlaybackState.STATE_PAUSED;
            case BUFFERING -> PlaybackState.STATE_BUFFERING;
            case ENDED, STOPPED -> PlaybackState.STATE_STOPPED;
        };
        session.setPlaybackState(new PlaybackState.Builder()
                .setState(state, CastPlaybackSnapshot.millis(snapshot.seconds()),
                        state == PlaybackState.STATE_PLAYING ? snapshot.rate() : 0,
                        snapshot.positionAtMillis())
                // The receiver ended this media. Do not expose play/seek actions that
                // would address a retired identity; local Stop remains available.
                .setActions(snapshot.state().terminal() ? PlaybackState.ACTION_STOP : ACTIONS)
                .build());
    }

    /**
     * @param level Volume of the Cast device, from 0 to 1.
     */
    void setVolume(double level) {
        if (!CastVolumeState.validLevel(level)) return;
        volume.setCurrentVolume((int) Math.round(level * VOLUME_STEPS));
    }

    void release() {
        session.setActive(false);
        session.release();
    }

    private void setMetadata() {
        MediaMetadata.Builder metadata = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title);
        if (durationMilliseconds > 0) {
            metadata.putLong(MediaMetadata.METADATA_KEY_DURATION, durationMilliseconds);
        }
        session.setMetadata(metadata.build());
    }
}
