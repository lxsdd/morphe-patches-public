/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import org.junit.Test;
import static org.junit.Assert.*;

public class CastProviderIdentityTest {
    @Test public void onlyExactOriginalProviderIsSkipped() {
        assertTrue(CastProviderIdentity.isOriginalPlayServices("com.google.android.gms"));
        for (String provider : new String[]{null, "", "app.revanced.android.gms",
                "app.morphe.android.gms", "com.google.android.gms.cast",
                "com.google.android.gms.other", "COM.GOOGLE.ANDROID.GMS",
                " com.google.android.gms", "com.google.android.gms ", "synthetic.provider"}) {
            assertFalse(CastProviderIdentity.isOriginalPlayServices(provider));
        }
    }
}
