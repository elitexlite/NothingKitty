package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.view.View

/**
 * The cards' rise on entering overview (M6, plan §5.6): the core's rise
 * ([io.github.kev1nweng.nothingkit.director.Home.rise], 1 = stock's largest) composed onto the two
 * RecentsView properties stock moves its cards with, `RECENTS_SCALE_PROPERTY`
 * (scale × (1 − [SCALE_DROP] · r)) and `TASK_SECONDARY_TRANSLATION` (+ [RISE_DP] · r along the
 * orientation's secondary direction: up in portrait).
 *
 * The guards are [CardsPose]'s (one hook per setter): the host's value is its ledger, the rise is
 * composed on what it shows, and the getters return the host's value, so nothing bakes the rise
 * in. A translation alone does not move the running app's window (M0 #18): [CardsPose] redraws the
 * live tile. Main thread.
 */
internal object CardsRise {
    /** Stock's rise at its peak (the recents key over an app, measured): 9 px at 3.0 density. */
    private const val RISE_DP = 3f
    private const val SCALE_DROP = 0.0242f

    private var orientation: java.lang.reflect.Method? = null
    private var direction: java.lang.reflect.Method? = null

    fun composeScale(host: Float, r: Float): Float = if (r == 0f) host else host * (1f - SCALE_DROP * r)

    fun composeTranslation(rv: View, host: Float, r: Float): Float =
        if (r == 0f) host else host + directionOf(rv) * RISE_DP * rv.resources.displayMetrics.density * r

    /** The orientation's secondary direction (−1 in portrait: up); 0 if unknown (no rise moves it). */
    private fun directionOf(rv: View): Float = runCatching {
        val o = orientation ?: rv.javaClass.getMethod("getPagedOrientationHandler").also { orientation = it }
        val handler = o.invoke(rv) ?: return 0f
        val m = direction ?: handler.javaClass.getMethod("getSecondaryTranslationDirectionFactor").also { direction = it }
        (m.invoke(handler) as Int).toFloat()
    }.getOrDefault(0f)

    /** The frame's rise [value] for [rv]; writes and redraws only when it changed. */
    fun apply(rv: View?, value: Float) {
        if (rv == null || value == CardsPose.rise) return
        CardsPose.setRise(rv, value)
        LauncherTrace.write("M rise ${"%.3f".format(value)} scale ${"%.4f".format(rv.scaleX)}/${"%.4f".format(CardsPose.hostScale)} translation /${"%.1f".format(CardsPose.hostTranslation)}")
    }
}
