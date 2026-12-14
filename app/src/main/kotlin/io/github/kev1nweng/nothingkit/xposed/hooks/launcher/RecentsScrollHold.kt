package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.os.SystemClock
import android.view.View
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.reflect.Method

/**
 * The gesture's window never takes a scroll offset read from a stale page layout
 * (docs/recents-continuity.md §8, V4).
 *
 * The host places the window of a swipe by `RecentsView.getScrollOffset(runningIndex)` (page
 * scroll − scrollX, `AbsSwipeUpHandler.applyScrollAndTransform` → `TaskViewSimulator.setScroll`).
 * Page scrolls are only recomputed in `onLayout`: called after the task views were re-added (a
 * gesture's start, a reload) and before the next layout, it returned whatever the old pages gave
 * (−7484, −599, −534 px seen, with `isLayoutRequested`), and a quick switch started over a launch
 * showed the window that far off, the home screen beside it, for one frame. While a layout is
 * pending the last value read from a laid-out view for the same index and running task (at most
 * [HOLD_MS] old, moved by the scroll since) is returned; with none, a running task's offset
 * over a quarter of the view's width is 0 (the window where it is).
 * Trace flag `O` turns it off.
 */
internal object RecentsScrollHold {
    private const val HOLD_MS = 150L

    private var runningIndex: Method? = null
    private var runningId: Method? = null
    private var lastIndex = -1
    private var lastId = -1
    private var lastValue = 0
    private var lastScrollX = 0
    private var lastAt = 0L

    fun install(ctx: HookContext) {
        if (LauncherTrace.has('O')) return
        val rv = ctx.findClass("com.android.quickstep.views.RecentsView")
        runningIndex = rv.getMethod("getRunningTaskIndex")
        runningId = rv.getMethod("getRunningTaskViewId")
        ctx.hookMethod(rv, "getScrollOffset", Int::class.javaPrimitiveType!!) { chain ->
            val value = chain.proceed() as Int
            val view = chain.thisObject as View
            val index = chain.getArg(0) as Int
            runCatching { decide(view, index, value) }
                .onFailure { LauncherHealth.violation("recents scroll hold", it) }
                .getOrDefault(value)
        }
    }

    private fun decide(view: View, index: Int, value: Int): Int {
        val id = runningId?.invoke(view) as? Int ?: return value
        val now = SystemClock.uptimeMillis()
        if (!view.isLayoutRequested) {
            lastIndex = index
            lastId = id
            lastValue = value
            lastScrollX = view.scrollX
            lastAt = now
            return value
        }
        val held = when {
            // Scrolling moves on without a layout: only the page scroll is the old one's.
            index == lastIndex && id == lastId && now - lastAt <= HOLD_MS -> lastValue - (view.scrollX - lastScrollX)
            // No value to hold: only a page's width off is the old layout's (a few px is the
            // host's own, e.g. the drag's first move).
            index == runningIndex?.invoke(view) as? Int && kotlin.math.abs(value) > view.width / 4 -> 0
            else -> return value
        }
        if (held != value) LauncherTrace.log { "M scroll offset $value held at $held (layout pending)" }
        return held
    }
}
