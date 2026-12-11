package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.graphics.PointF
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * The one verdict input changed (docs/gesture-start.md §4.5, F6–F8): the host's
 * `isScrollingToNewTask` answers yes whenever the handler has no animation targets, which AOSP
 * means for a continued gesture, and which a flick released before its own recents animation
 * came also meets. [io.github.kev1nweng.nothingkit.director.SwipeLink.scrollsToNewTask] decides
 * that case by the release's direction. Trace flag `3` switches it off.
 */
internal object SwipeVerdict {
    fun install(ctx: HookContext) {
        if (LauncherTrace.has('3')) return
        val handler = ctx.findClass("com.android.quickstep.AbsSwipeUpHandler")
        val scrolling = handler.declaredMethods.single { it.name == "isScrollingToNewTask" }
        val hasTargets = handler.getDeclaredMethod("hasTargets").apply { isAccessible = true }
        val calculate = handler.declaredMethods.single { it.name == "calculateEndTarget" }
        var vx = 0f
        var vy = 0f
        var deciding = false
        ctx.module.hook(calculate).intercept { chain ->
            (chain.getArg(0) as? PointF)?.let { vx = it.x; vy = it.y }
            deciding = true
            try {
                chain.proceed()
            } finally {
                deciding = false
            }
        }
        ctx.module.hook(scrolling).intercept { chain ->
            val host = chain.proceed()
            if (!deciding || host !is Boolean) return@intercept host
            runCatching {
                val targets = hasTargets.invoke(chain.thisObject) == true
                val ours = DirectorShadow.swipe.scrollsToNewTask(host, targets, vx, vy)
                if (ours != host) LauncherTrace.log { "swipe verdict: no targets yet, v $vx $vy → scrolling $ours" }
                ours
            }.onFailure { ctx.logError("Swipe verdict failed", it) }.getOrDefault(host)
        }
        // A private one-liner the end-target calculation calls: its callers keep the hook.
        runCatching { ctx.deoptimize(calculate) }
        handler.declaredMethods.filter { it.name.startsWith("calculateEndTargetFor") }.forEach { runCatching { ctx.deoptimize(it) } }
    }
}
