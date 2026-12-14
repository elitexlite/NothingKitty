package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.view.animation.Interpolator
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * A quick switch from the home screen (a sideways swipe on the handle at home,
 * `NoButtonQuickSwitchTouchController`) fades the icons and raises the blur together, with the
 * finger, from its first move on a soft curve.
 *
 * The host scrubs NORMAL → QUICK_SWITCH_FROM_HOME by the finger's x over half the screen width,
 * the icons' fade (slot 3) and the depth (13, the blur) on `DecelerateInterpolator(3)`: the first
 * ≈60 px took the icons to half (in one frame of a fast swipe: a cut), and they were gone ≈55 ms in
 * while the blur, a step the core eases in, was still at 1 px: the sharp wallpaper bare for
 * ≈100 ms before the blur and the card. Both slots get [CURVE] (smoothstep over the first 70% of
 * the travel), and the blur follows the finger as the host scrubs it ([scrubbing]). Trace flag `Q`
 * turns it off.
 */
internal object HomeQuickSwitchFade {
    private const val SPAN = 0.7f

    private val CURVE = Interpolator { t ->
        val x = (t / SPAN).coerceIn(0f, 1f)
        x * x * (3f - 2f * x)
    }

    private var inSetup = false

    /**
     * The finger scrubs the host's blur ([SLOT_DEPTH]) from the animators' setup to the drag's end:
     * a fast finger moves it ≈0.25 a frame, which `DirectorDrive.blurFor` would otherwise claim as a
     * host snap and ease in from rest (≈150 ms behind the icons' fade).
     */
    val scrubbing: Boolean
        get() = scrubSince != 0L && android.os.SystemClock.uptimeMillis() - scrubSince < SCRUB_MAX_MS

    /** Since when the finger scrubs (0: not); a drag that never ends counts for [SCRUB_MAX_MS] at most. */
    @Volatile
    private var scrubSince = 0L
    private const val SCRUB_MAX_MS = 3000L

    fun install(ctx: HookContext) {
        if (LauncherTrace.has('Q')) return
        val controller = ctx.findClass("com.android.launcher3.uioverrides.touchcontrollers.NoButtonQuickSwitchTouchController")
        val config = ctx.findClass("com.android.launcher3.states.StateAnimationConfig")
        ctx.hookMethod(controller, "setupAnimators") { chain ->
            inSetup = true
            try {
                chain.proceed()
            } finally {
                inSetup = false
                scrubSince = android.os.SystemClock.uptimeMillis()
            }
        }
        ctx.hookMethod(controller, "onDragEnd", android.graphics.PointF::class.java) { chain ->
            scrubSince = 0L
            chain.proceed()
        }
        ctx.hookMethod(config, "setInterpolator", Int::class.javaPrimitiveType!!, Interpolator::class.java) { chain ->
            val slot = chain.getArg(0) as Int
            if (inSetup && (slot == SLOT_WORKSPACE_FADE || slot == SLOT_DEPTH)) chain.proceed(arrayOf(slot, CURVE)) else chain.proceed()
        }
        // A small setter: dexopt can inline it into the caller, which then skips the hook.
        ctx.deoptimize(controller.getDeclaredMethod("setupAnimators"))
    }

    private const val SLOT_WORKSPACE_FADE = 3
    private const val SLOT_DEPTH = 13
}
