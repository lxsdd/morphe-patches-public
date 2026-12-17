/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import static app.morphe.extension.shared.StringRef.str;

import android.content.Context;
import android.content.Intent;
import android.preference.Preference;
import android.util.AttributeSet;

import app.morphe.extension.shared.Utils;

/** Explicit foreground action, also available when Android hides extra media actions. */
@SuppressWarnings({"unused", "deprecation"})
public final class CastDashboardPreference extends Preference {
    public CastDashboardPreference(Context context, AttributeSet attrs) {
        super(context, attrs);
        setOnPreferenceClickListener(preference -> {
            Intent intent = CastDashboardNavigation.intent();
            if (intent == null) {
                Utils.showToastLong(str("morphe_cast_home_assistant_path_invalid"));
                return true;
            }
            try {
                context.startActivity(intent);
            } catch (RuntimeException ex) {
                // Do not log the user's configured destination or any Intent contents.
                Utils.showToastLong(str("morphe_cast_home_assistant_unavailable"));
            }
            return true;
        });
    }
}
