/*
 * Adapted from NothingLayer (https://github.com/Ak1o-T/NothingLayer), Apache License 2.0.
 * NothingKit keeps only the constants used by its bundled icon engine.
 */
package com.nothing.layer;

/** The few constants of NothingLayer's BlurPrefs that the icon engine reads. */
final class BlurPrefs {
    static final String ICON_STYLE_MONOCHROME = "monochrome";
    static final String ICON_STYLE_COLOR_GLASS = "color_glass";
    static final String ICON_STYLE_SYSTEM = "system";
    static final String ICON_STYLE_DEFAULT = "default";
    static final int DEFAULT_ICON_GEN_SCALE = 100;
    static final int DEFAULT_ICON_GEN_CONTRAST = 50;
    private BlurPrefs() {}
}
