package io.github.kev1nweng.nothingkit.shared

/**
 * Options of [Features.ICON_BLUR] (frosted glass icons). The home screen and the app drawer each have
 * their own style, glyph size and contrast; folders and drag and drop belong to the home screen.
 * Never rename a key once shipped: saved options live under it.
 */
object IconGlass {
    const val HOME_FROSTED = "icon_home_frosted"
    const val HOME_FOLDERS = "icon_home_folders"
    const val HOME_DRAG = "icon_home_drag"
    const val HOME_STYLE = "icon_home_style"
    const val HOME_SCALE = "icon_home_scale"
    const val HOME_CONTRAST = "icon_home_contrast"

    const val DRAWER_FROSTED = "icon_drawer_frosted"
    const val DRAWER_STYLE = "icon_drawer_style"
    const val DRAWER_SCALE = "icon_drawer_scale"
    const val DRAWER_CONTRAST = "icon_drawer_contrast"

    /** What the icon generator draws: a white glyph, the app's colors on glass, or the stock icon. */
    const val MONOCHROME = "monochrome"
    const val COLOR_GLASS = "color_glass"
    const val SYSTEM = "system"
    val STYLES = listOf(MONOCHROME, COLOR_GLASS, SYSTEM)

    const val DEFAULT_SCALE = 100
    const val DEFAULT_CONTRAST = 50
    val SCALE_RANGE = 70..130
    val CONTRAST_RANGE = 0..100

    /** The drawer's extra views made translucent by name ([DrawerGlassHook]): a comma separated list. */
    const val DRAWER_NAMES = "drawer_glass_names"
    val DEFAULT_DRAWER_NAMES = listOf("hidden", "search_bar", "searchbar", "search_container")

    /** Views made frosted glass by name in [LockscreenClockGlassHook]: a comma separated list. */
    const val CLOCK_NAMES = "clock_glass_names"
    val DEFAULT_CLOCK_NAMES = listOf("clock")
}
