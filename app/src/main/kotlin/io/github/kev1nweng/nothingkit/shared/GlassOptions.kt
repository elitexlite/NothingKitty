package io.github.kev1nweng.nothingkit.shared

/** Options of the glass features that are not icons: never rename a key once shipped. */
object GlassOptions {
    /** [Features.WATER_RIPPLE]: how hard the water bends the screen (percent), and how long it lasts (ms). */
    const val RIPPLE_STRENGTH = "ripple_strength"
    const val RIPPLE_DURATION = "ripple_duration"
    const val DEFAULT_RIPPLE_STRENGTH = 100
    const val DEFAULT_RIPPLE_DURATION = 1400
    val RIPPLE_STRENGTH_RANGE = 20..200
    val RIPPLE_DURATION_RANGE = 600..3000

    /**
     * [Features.SHADE_BLUR]: the blur radius of the open shade (percent of the module's 165 px), and
     * how see-through the shade panel and the notification area are (percent of the module's tint).
     * Like Iconify's QS transparency and blur radius sliders.
     */
    const val SHADE_BLUR = "shade_blur_strength"
    const val SHADE_OPACITY = "shade_opacity"
    const val DEFAULT_SHADE_BLUR = 100
    const val DEFAULT_SHADE_OPACITY = 100
    val SHADE_BLUR_RANGE = 20..150
    val SHADE_OPACITY_RANGE = 40..140
}
