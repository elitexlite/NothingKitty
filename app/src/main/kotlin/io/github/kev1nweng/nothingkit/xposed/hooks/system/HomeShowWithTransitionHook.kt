package io.github.kev1nweng.nothingkit.xposed.hooks.system

import android.view.SurfaceControl
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * The launcher keeps its drawn window surface while stopped (`LauncherKeepSurface`), so a swipe up
 * from an app can show the blurred home screen from its first frame. A transition commits the home
 * activity visible in `Transition.commitVisibleActivities`, where `WindowState.commitFinishDrawing(t)`
 * shows only windows that just finished drawing; an already drawn one (HAS_DRAWN, still hidden) was
 * shown by whichever WM surface pass came next, 3–50 ms later or only after the launcher's resume
 * (and a launcher relayout in between made it wait for a new draw instead): 3 flicks in 10 moved
 * the app over the bare wallpaper. Here the home window is shown in the transition's own
 * transaction, as `commitVisibleWallpapers` does for the wallpaper (`prepareSurfaceLocked(t)`, a
 * no-op for a window already shown or not on screen).
 */
object HomeShowWithTransitionHook : Hook {
    override val feature = Features.LAUNCHER_FLUID_WINDOW
    override val targets = setOf(Packages.SYSTEM)

    /** WindowStateAnimator.HAS_DRAWN. */
    private const val HAS_DRAWN = 4

    override fun install(ctx: HookContext) {
        val windowState = ctx.findClass("com.android.server.wm.WindowState")
        val animatorClass = ctx.findClass("com.android.server.wm.WindowStateAnimator")
        val activityRecord = windowState.getDeclaredField("mActivityRecord").apply { isAccessible = true }
        val winAnimator = windowState.getDeclaredField("mWinAnimator").apply { isAccessible = true }
        val drawState = animatorClass.getDeclaredField("mDrawState").apply { isAccessible = true }
        val lastHidden = animatorClass.getDeclaredField("mLastHidden").apply { isAccessible = true }
        val prepare = animatorClass.getDeclaredMethod("prepareSurfaceLocked", SurfaceControl.Transaction::class.java)
            .apply { isAccessible = true }
        val isOnScreen = windowState.getDeclaredMethod("isOnScreen").apply { isAccessible = true }
        val homeCheck = ctx.findClass("com.android.server.wm.ConfigurationContainer")
            .getDeclaredMethod("isActivityTypeHome").apply { isAccessible = true }
        val commit = windowState.getDeclaredMethod("commitFinishDrawing", SurfaceControl.Transaction::class.java)

        ctx.module.hook(commit).intercept { chain ->
            val result = chain.proceed()
            runCatching {
                val win = chain.thisObject
                val ar = activityRecord.get(win) ?: return@runCatching
                if (homeCheck.invoke(ar) != true) return@runCatching
                val anim = winAnimator.get(win)
                if (drawState.getInt(anim) == HAS_DRAWN && lastHidden.getBoolean(anim) && isOnScreen.invoke(win) == true) {
                    prepare.invoke(anim, chain.getArg(0))
                }
            }.onFailure { ctx.logError("Home show with transition", it) }
            result
        }
        // Called from ActivityRecord's small loop (and its own recursion): keep it from inlining.
        runCatching {
            ctx.deoptimize(ctx.findClass("com.android.server.wm.ActivityRecord")
                .getDeclaredMethod("commitFinishDrawing", SurfaceControl.Transaction::class.java))
        }
        ctx.log("Home window shows with its transition")
    }
}
