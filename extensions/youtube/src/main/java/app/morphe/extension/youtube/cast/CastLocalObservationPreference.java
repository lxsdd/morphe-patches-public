/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import static app.morphe.extension.shared.StringRef.str;

import android.app.AlertDialog;
import android.content.Context;
import android.preference.Preference;
import android.util.AttributeSet;

import app.morphe.extension.shared.Logger;

/** Explicit user snapshot for comparison with an independent Home Assistant observation. */
@SuppressWarnings({"unused", "deprecation"})
public final class CastLocalObservationPreference extends Preference {
    public CastLocalObservationPreference(Context context, AttributeSet attrs) {
        super(context, attrs);
        setOnPreferenceClickListener(preference -> {
            CastLocalObservation state = CastAdFreeService.localObservation();
            // The enum contains only fixed diagnostic codes.
            Logger.printInfo(() -> "Cast local observation " + state.name());
            String message = switch (state) {
                case NO_WORKER -> str("morphe_cast_local_no_worker");
                case HANDOFF_VERIFYING -> str("morphe_cast_local_verifying");
                case NEXT_VIDEO_PENDING -> str("morphe_cast_local_next");
                case NOT_CONTROLLABLE -> str("morphe_cast_local_not_controllable");
                case CONTROLLABLE_ORIGINAL_PORT -> str("morphe_cast_local_original");
                case CONTROLLABLE_CHANGED_PORT -> str("morphe_cast_local_changed");
            };
            new AlertDialog.Builder(getContext())
                    .setTitle(str("morphe_cast_local_observation_title"))
                    .setMessage(state.name() + "\n\n" + message + "\n\n"
                            + str("morphe_cast_local_observation_limit"))
                    .setPositiveButton(android.R.string.ok, null)
                    .show();
            return true;
        });
    }
}
