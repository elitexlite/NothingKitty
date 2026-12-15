package io.github.kev1nweng.nothingkit.shared

/**
 * The launcher tells SystemUI when an app window it moves starts or stops covering the status
 * bar ([ACTION_COVER]), so the icons take the app's / the home screen's tint at that moment
 * rather than when WindowManager reports the new appearance (at a transition's start or end).
 * Sent only on a change, with the identity of the sender shared (SystemUI checks the uid).
 */
object StatusBarCoverContract {
    const val ACTION_COVER = "io.github.kev1nweng.nothingkit.action.STATUS_BAR_COVER"

    /** Boolean: an app window covers the bar. */
    const val EXTRA_COVER = "cover"

    /** Long: `SystemClock.uptimeMillis()` of the frame that changed it. */
    const val EXTRA_AT = "at"

    /** Boolean: the launcher's windows are at rest (no layer written for a while): the plan ends. */
    const val EXTRA_END = "end"
}
