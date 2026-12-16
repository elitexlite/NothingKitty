/*
 * Adapted from NothingLayer (https://github.com/Ak1o-T/NothingLayer), Apache License 2.0.
 * NothingKit uses this helper for its embedded glass icon surfaces.
 */
package com.nothing.layer;

import android.os.Build;
import android.view.View;

final class GlassStyleConfig {
    /** Keeps the system's force-dark from re-tinting custom glass surfaces (API 29+). */
    static void disableForceDark(View view) {
        if (view != null && Build.VERSION.SDK_INT >= 29) {
            try {
                if (view.isForceDarkAllowed()) view.setForceDarkAllowed(false);
            } catch (Throwable ignored) {}
        }
    }
    private GlassStyleConfig() {}
}
