package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import io.github.kev1nweng.nothingkit.xposed.HookContext
import kotlin.math.exp

/**
 * A swipe up past the overview point (shift > 1) shrinks the cards and the live tile by
 * AOSP's resistance (`AnimatorControllerWithResistance`): the scale follows the drag linearly up
 * to a start point, then a resist interpolator to its maximum, then stays there
 * (`AnimatorControllerWithResistance.a(start, stop, max, x)`, the scale animation's
 * interpolator). The kink at the start point changed the cards' speed in one frame and the
 * plateau held them still under a moving finger: the cards stuck, then let go.
 *
 * Here the curve past the start point is a rubber band with the drag's own slope there and the
 * same maximum as its asymptote, x_s + (m − x_s)(1 − e^(−(x − x_s)/(m − x_s))): no corner, no stop.
 */
internal object SwipeRubberBand {
    fun install(ctx: HookContext) {
        val resist = ctx.findClass("com.android.quickstep.util.AnimatorControllerWithResistance")
        val f = Float::class.javaPrimitiveType
        val curve = resist.getDeclaredMethod("a", f, f, f, f)
        // Called from the scale animation's interpolator lambda, small enough to be inlined.
        ctx.findClassOrNull("com.android.quickstep.util.h")?.let { lambda ->
            runCatching { ctx.deoptimize(lambda.getDeclaredMethod("getInterpolation", f)) }
        }
        ctx.module.hook(curve).intercept { chain ->
            val start = chain.getArg(0) as Float
            val max = chain.getArg(2) as Float
            val x = chain.getArg(3) as Float
            val span = max - start
            if (span <= 1e-4f || x <= start) return@intercept chain.proceed()
            start + span * (1f - exp(-(x - start) / span))
        }
    }
}
