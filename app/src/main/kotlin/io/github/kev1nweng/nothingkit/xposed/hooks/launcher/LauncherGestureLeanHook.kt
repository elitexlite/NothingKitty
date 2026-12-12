package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.content.Context
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * Work the launcher redoes at the start of every navigation gesture, on its main thread while the
 * finger is already moving (a profile of repeated open / swipe-home put each at ~4% of the
 * gesture's input handling):
 *
 * - `Utilities.getTrimmedStackTrace` (`StateManager.cancelAnimation` / `createAtomicAnimation` /
 *   `goToState`, `RecentsView.finishRecentsAnimation`, …) formats a whole `Exception` stack with
 *   `Log.getStackTraceString` and splits it, only to put five lines into a log message. It returns
 *   its tag instead.
 * - Every gesture builds `TaskViewSimulator`s, whose `FullscreenDrawParams` read the window corner
 *   radius through `ScreenDecorationsUtils.getWindowCornerRadius`: five `obtainTypedArray` reads of
 *   the rounded-corner arrays plus their adjustments. The result only depends on the resources'
 *   configuration and the display, so it is cached by those.
 *
 * And work Nothing's AI widget (`LauncherAIWidgetHostView`, a `SurfaceView` of the AI widget
 * plugin) adds to every frame in which the home screen's alpha changes (each launch and close
 * fades it; ≈0.7 ms per frame at the median, up to 5 ms):
 *
 * - Its wrapper sets the alpha both on the SurfaceControl, in the frame's transaction, and on the
 *   `SurfaceView`. On the view, AOSP treats any alpha change as needing a redraw (`updateSurface`:
 *   a `SurfaceSyncGroup` and `surfaceRedrawNeededAsync` to the widget, an accessibility matrix
 *   sent over binder, an event log write). For the widget's own view only, `onSetAlpha` just
 *   records the alpha (`mAlpha`): the surface already has it from the wrapper's transaction, the
 *   view still invalidates (its punched hole reads `getAlpha()`), and any later `updateSurface`
 *   applies the current `getAlpha()`.
 * - `updateWidgetsAlpha` builds a debug message from the widgets' `toString`, whose
 *   `isSurfaceViewShowing` writes a log line of its own, even with debug logging off. Inside it,
 *   with `NT-` debug logging off, the host view's `toString` is a short one.
 *
 * And the order of the launcher's and the taskbar's draws. Both windows live on the launcher's main
 * thread and share its one RenderThread. While the nav handle moves (it follows every gesture) the
 * taskbar draws each frame too, and its traversal came after the launcher's in 97% of frames: its
 * `syncAndDrawFrame` then waited (`postAndWait`) for the RenderThread to finish drawing the
 * launcher's frame, ≈2.5 ms of the main thread per frame (≈3 s in a 70 s run of launches and
 * swipes; 18 of 46 frames that missed their deadline would have made it without the wait). The
 * taskbar's traversal now runs first when both are due in the same frame, so it syncs while the
 * RenderThread is free and the launcher's sync only waits for the taskbar's tiny frame.
 */
object LauncherGestureLeanHook : Hook {
    override val feature = Features.LAUNCHER_GESTURE_LEAN

    override fun install(ctx: HookContext) {
        runCatching {
            val utilities = ctx.findClass("com.android.launcher3.Utilities")
            ctx.module.hook(utilities.getMethod("getTrimmedStackTrace", String::class.java)).intercept { chain ->
                chain.getArg(0) ?: ""
            }
        }.onFailure { ctx.logError("Launcher trace logging left as is", it) }

        runCatching { cacheCornerRadius(ctx) }
            .onFailure { ctx.logError("Window corner radius not cached", it) }

        runCatching { taskbarFirst(ctx) }
            .onFailure { ctx.logError("Taskbar traversal order left as is", it) }

        runCatching { aiWidgetSurfaceAlpha(ctx) }
            .onFailure { ctx.logError("AI widget: surface alpha left as is", it) }
        runCatching { aiWidgetQuietLog(ctx) }
            .onFailure { ctx.logError("AI widget: alpha log left as is", it) }
    }

    private fun aiWidgetSurfaceAlpha(ctx: HookContext) {
        val surfaceView = android.view.SurfaceView::class.java
        val recorded = surfaceView.getDeclaredField("mAlpha").apply { isAccessible = true }
        val onSetAlpha = surfaceView.getDeclaredMethod("onSetAlpha", Int::class.javaPrimitiveType)
        ctx.module.hook(onSetAlpha).intercept { chain ->
            val view = chain.thisObject as android.view.SurfaceView
            if (!view.javaClass.name.startsWith(AI_WIDGET_PACKAGE)) return@intercept chain.proceed()
            recorded.setFloat(view, view.alpha)
            true
        }
    }

    /** Inside `updateWidgetsAlpha` (main thread). */
    private var inAlphaUpdate = 0

    private fun aiWidgetQuietLog(ctx: HookContext) {
        val update = ctx.dex(io.github.kev1nweng.nothingkit.xposed.dex.DexQueries.AI_WIDGET_ALPHA).method("update")
        ctx.module.hook(update).intercept { chain ->
            inAlphaUpdate++
            try {
                chain.proceed()
            } finally {
                inAlphaUpdate--
            }
        }
        val host = ctx.findClass("com.nothing.launcher.card.ai.LauncherAIWidgetHostView")
        ctx.module.hook(host.getDeclaredMethod("toString")).intercept { chain ->
            if (inAlphaUpdate > 0 && !android.util.Log.isLoggable("NT-", android.util.Log.DEBUG)) {
                "LauncherAIWidgetHostView@" + Integer.toHexString(System.identityHashCode(chain.thisObject))
            } else {
                chain.proceed()
            }
        }
    }

    private var taskbarRef: java.lang.ref.WeakReference<Any>? = null
    private var taskbarScan = 0L
    private var runningFirst = false

    private fun taskbarFirst(ctx: HookContext) {
        val vri = Class.forName("android.view.ViewRootImpl")
        val doTraversal = vri.getDeclaredMethod("doTraversal", Long::class.javaPrimitiveType).apply { isAccessible = true }
        val scheduled = vri.getDeclaredField("mTraversalScheduled").apply { isAccessible = true }
        val added = vri.getDeclaredField("mAdded").apply { isAccessible = true }
        val owner = vri.getDeclaredField("mThread").apply { isAccessible = true }
        val attrs = vri.getDeclaredField("mWindowAttributes").apply { isAccessible = true }
        val wmg = Class.forName("android.view.WindowManagerGlobal")
        val global = wmg.getMethod("getInstance").invoke(null)
        val roots = wmg.getDeclaredField("mRoots").apply { isAccessible = true }
        val lock = wmg.getDeclaredField("mLock").apply { isAccessible = true }.get(global)!!

        fun isTaskbar(root: Any) = (attrs.get(root) as? android.view.WindowManager.LayoutParams)?.title?.toString() == "Taskbar"

        fun taskbar(): Any? {
            taskbarRef?.get()?.let { if (added.getBoolean(it)) return it }
            val now = android.os.SystemClock.uptimeMillis()
            if (now - taskbarScan < 1000) return null
            taskbarScan = now
            val found = synchronized(lock) { (roots.get(global) as List<*>).firstOrNull { it != null && isTaskbar(it) } }
            taskbarRef = found?.let { java.lang.ref.WeakReference(it) }
            return found
        }

        ctx.module.hook(doTraversal).intercept { chain ->
            if (!runningFirst) {
                val bar = taskbar()
                if (bar != null && bar !== chain.thisObject && scheduled.getBoolean(bar) && owner.get(bar) === Thread.currentThread()) {
                    runningFirst = true
                    try {
                        doTraversal.invoke(bar, chain.getArg(0))
                    } catch (e: java.lang.reflect.InvocationTargetException) {
                        throw e.cause ?: e
                    } finally {
                        runningFirst = false
                    }
                }
            }
            chain.proceed()
        }
        runCatching { ctx.deoptimize(Class.forName("android.view.ViewRootImpl\$TraversalCallback").getDeclaredMethod("onVsync", android.view.Choreographer.FrameData::class.java)) }
        ctx.log("Taskbar traverses before the launcher in a shared frame")
    }

    private const val AI_WIDGET_PACKAGE = "com.nothing.aiwidget."

    /** (display id, configuration hash) → radius; main thread mostly, so synchronized but tiny. */
    private val radii = HashMap<Long, Float>()

    private fun cacheCornerRadius(ctx: HookContext) {
        val utils = Class.forName("com.android.internal.policy.ScreenDecorationsUtils")
        val method = utils.getMethod("getWindowCornerRadius", Context::class.java)
        val displayOf = Context::class.java.getMethod("getDisplayNoVerify")
        ctx.module.hook(method).intercept { chain ->
            val context = chain.getArg(0) as? Context ?: return@intercept chain.proceed()
            val display = try {
                (displayOf.invoke(context) as? android.view.Display)?.displayId ?: -1
            } catch (_: ReflectiveOperationException) {
                return@intercept chain.proceed()
            }
            val key = (display.toLong() shl 32) or (context.resources.configuration.hashCode().toLong() and 0xFFFFFFFFL)
            synchronized(radii) { radii[key] }?.let { return@intercept it }
            val radius = chain.proceed() as Float
            synchronized(radii) {
                if (radii.size >= 16) radii.clear()
                radii[key] = radius
            }
            radius
        }
    }
}
