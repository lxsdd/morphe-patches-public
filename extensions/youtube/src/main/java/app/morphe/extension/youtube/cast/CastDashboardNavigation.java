/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import android.content.Intent;
import android.net.Uri;

import androidx.annotation.Nullable;

import app.morphe.extension.youtube.settings.Settings;

/** Delegate navigation, login, server selection and permissions to the existing HA companion. */
final class CastDashboardNavigation {
    private static final String COMPANION_PACKAGE = "io.homeassistant.companion.android";

    private CastDashboardNavigation() { }

    @Nullable
    static Intent intent() {
        if (!Settings.CAST_AD_FREE_CAST_MENU.get()) return null;
        String link = CastDashboardLink.uri(Settings.CAST_HOME_ASSISTANT_PATH.get());
        if (link == null) return null;
        return new Intent(Intent.ACTION_VIEW, Uri.parse(link))
                .setPackage(COMPANION_PACKAGE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }
}
