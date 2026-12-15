package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.graphics.Matrix
import android.os.SystemClock
import android.util.FloatProperty
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Trace flag `R`: what the recents scene draws, frame by frame (`TRACE … R` lines), for finding
 * jumps and one-frame flashes in rapid sequences (`tools/recents/run.sh`). Each launcher frame
 * that draws RecentsView logs its state and, for every card on screen, the card's rect in
 * window px (all transforms up to the root applied), its alpha as drawn (with its ancestors')
 * and its thumbnail's state (`L` live tile, `S` snapshot, `P` splash, `B` background only, `U`
 * uninitialized, `A` locked). Lines are written only when something changed since the last frame.
 */
internal object RecentsProbe {
    private var stateManager: Method? = null
    private var getState: Method? = null
    private var containers: Method? = null
    private var snapshotView: Method? = null
    private var taskIds: Method? = null
    private var uiState: Field? = null
    private var container: Field? = null
    private var contentAlpha: FloatProperty<Any>? = null
    private var taskViewClass: Class<*>? = null
    private var last = ""
    private val listened = java.util.WeakHashMap<View, Boolean>()

    fun install(ctx: HookContext) {
        val rv = ctx.findClass("com.android.quickstep.views.RecentsView")
        val tv = ctx.findClass("com.android.quickstep.views.TaskView")
        taskViewClass = tv
        @Suppress("UNCHECKED_CAST")
        contentAlpha = rv.getField("CONTENT_ALPHA").get(null) as FloatProperty<Any>
        containers = tv.getMethod("getTaskContainers")
        taskIds = tv.getMethod("getTaskIds")
        snapshotView = ctx.findClass("com.android.quickstep.views.TaskContainer").getMethod("getSnapshotView")
        uiState = ctx.findClass("com.android.quickstep.task.thumbnail.TaskThumbnailView").getDeclaredField("uiState").apply { isAccessible = true }
        container = generateSequence<Class<*>>(rv) { it.superclass }.firstNotNullOfOrNull { c ->
            runCatching { c.getDeclaredField("mContainer") }.getOrNull()
        }?.apply { isAccessible = true }
        ctx.hookMethod(rv, "onAttachedToWindow") { chain ->
            val r = chain.proceed()
            val view = chain.thisObject as View
            if (listened.put(view, true) == null) {
                view.viewTreeObserver.addOnDrawListener(ViewTreeObserver.OnDrawListener {
                    runCatching { frame(view) }.onFailure { LauncherTrace.write("R error $it") }
                })
            }
            r
        }
        ctx.log("Recents probe on")
    }

    private fun state(rv: View): String = runCatching {
        val c = container?.get(rv) ?: return "?"
        val sm = (stateManager ?: c.javaClass.getMethod("getStateManager").also { stateManager = it }).invoke(c) ?: return "?"
        val s = (getState ?: sm.javaClass.getMethod("getState").also { getState = it }).invoke(sm)
        s.toString().substringAfterLast('.').take(24)
    }.getOrDefault("?")

    private val m = Matrix()
    private val pts = FloatArray(4)

    /** [v]'s bounds in window px and its alpha as drawn, through every ancestor's transform. */
    private fun rect(v: View): Pair<FloatArray, Float> {
        pts[0] = 0f; pts[1] = 0f; pts[2] = v.width.toFloat(); pts[3] = v.height.toFloat()
        var alpha = 1f
        var cur: View? = v
        while (cur != null) {
            if (!cur.matrix.isIdentity) cur.matrix.mapPoints(pts)
            // What is drawn: an animation matrix ([CardsContinuity]) applies on top of the view's own.
            cur.animationMatrix?.mapPoints(pts)
            val dx = cur.left.toFloat()
            val dy = cur.top.toFloat()
            pts[0] += dx; pts[2] += dx; pts[1] += dy; pts[3] += dy
            alpha *= if (cur.visibility == View.VISIBLE) cur.alpha else 0f
            val p = cur.parent as? View ?: break
            pts[0] -= p.scrollX; pts[2] -= p.scrollX; pts[1] -= p.scrollY; pts[3] -= p.scrollY
            cur = p
        }
        return pts.copyOf() to alpha
    }

    private fun code(state: Any?): Char = when (state?.javaClass?.simpleName) {
        "LiveTile" -> 'L'
        "Snapshot" -> 'S'
        "SnapshotSplash" -> 'P'
        "BackgroundOnly" -> 'B'
        "Uninitialized" -> 'U'
        "AppLocked" -> 'A'
        null -> '-'
        else -> '?'
    }

    private fun frame(rv: View) {
        if (!rv.isAttachedToWindow) return
        val sb = StringBuilder()
        val (_, rvAlpha) = rect(rv)
        val ca = runCatching { contentAlpha?.get(rv) as Float }.getOrDefault(-1f)
        sb.append("st=").append(state(rv)).append(" rv a=").append(fmt(rvAlpha)).append(" ca=").append(fmt(ca))
            .append(" s=").append(fmt(rv.scaleX)).append(" ty=").append(rv.translationY.toInt())
            .append(" x=").append(rv.scrollX)
        if (rvAlpha > 0f) {
            val group = rv as ViewGroup
            val w = rv.rootView.width
            for (i in 0 until group.childCount) {
                val c = group.getChildAt(i)
                if (taskViewClass?.isInstance(c) != true) continue
                val (r, a) = rect(c)
                if (r[2] < 0 || r[0] > w || a <= 0.004f) continue
                val id = (taskIds?.invoke(c) as? IntArray)?.firstOrNull() ?: -1
                val u = runCatching {
                    @Suppress("UNCHECKED_CAST")
                    val list = containers?.invoke(c) as List<Any>
                    list.joinToString("") { code(uiState?.get(snapshotView?.invoke(it))).toString() }
                }.getOrDefault("?")
                sb.append(" | ").append(id).append(':').append(r[0].toInt()).append(',').append(r[1].toInt())
                    .append(',').append(r[2].toInt()).append(',').append(r[3].toInt()).append(" a").append(fmt(a)).append(' ').append(u)
            }
        }
        val line = sb.toString()
        if (line == last) return
        last = line
        val frameMs = SystemClock.uptimeMillis()
        LauncherTrace.write("R f=${frameMs % 1_000_000} $line")
    }

    private fun fmt(f: Float): String = if (f == 1f) "1" else if (f == 0f) "0" else "%.3f".format(f)
}
