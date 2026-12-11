package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.view.SurfaceControl
import io.github.kev1nweng.nothingkit.director.CatchUp
import io.github.kev1nweng.nothingkit.director.EdgeFit
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.ref.WeakReference

/**
 * The swipe's start (docs/gesture-start.md §4.4, F1–F5). The window can only move once the
 * recents animation hands the launcher its leash, 95–120 ms after the touch-down, by when the
 * finger is far ahead; stock jumps there in one frame. Here the window stays at full screen until
 * the gesture's first frame is on screen (the launcher's frames wait ≈60 ms behind the shell's
 * sync barrier: a clock from the first build was mostly spent before anything showed), then the
 * gap between the full window and the tracking, frozen at that frame, is added to the tracking as
 * an offset that decays from rest ([CatchUp]): the finger's moves reach the window 1:1.
 *
 * Applied in `TaskViewSimulator.onBuildTargetParams` (matrix and crop, put back after the build:
 * the release reads the tracking's), only for a fresh swipe over an app ([DirectorShadow.swipe]
 * active and not continuing a previous gesture) on a full-screen closing task with a new leash,
 * while no flight or interrupted launch holds the window (those blend on their own).
 *
 * It also keeps the tracking's own rect per frame: a release in the catch-up carries on at the
 * finger's pace ([hostVelocity]), from the window as drawn ([startRect]); a flight released
 * before the first frame showed waits for it ([awaitingFirstFrame]). Trace flag `1` switches it
 * off. Main thread, except the commit report.
 */
internal object DragCatchup {
    /** A first frame that never reports back must not hold the window at full screen. */
    private const val LAND_TIMEOUT_NANOS = 250_000_000L

    /** A release's flight waits at most this for the first frame. */
    private const val HOLD_MAX_NANOS = 150_000_000L

    /** After the catch-up, the tracking is still sampled this long (the drawn fit holds catch-up frames). */
    private const val TAIL_NANOS = 70_000_000L

    private var installed = false

    /** Set at the gesture's start until its first frame is built. */
    private var armed = false
    private var active = false
    private var leash: WeakReference<SurfaceControl>? = null
    private var firstBuild = 0L
    @Volatile private var landed = false
    @Volatile private var since = 0L
    @Volatile private var generation = 0
    private var tailUntil = 0L

    /** The window's rect in the frame built last while catching up. */
    private var built: RectF? = null

    // The offset, frozen from the tracking that stood behind the first frame shown.
    private val lastHost = FloatArray(9)
    private val lastCrop = Rect()
    private var hasLast = false
    private val offset = FloatArray(9)
    private val cropOffset = IntArray(4)
    private var frozen = false

    private val identity = FloatArray(9).also { Matrix().getValues(it) }
    private val values = FloatArray(9)
    private val shown = Matrix()
    private val keptMatrix = Matrix()
    private val keptCrop = Rect()
    private val rect = RectF()
    private val edges = Array(4) { EdgeFit() }

    /** A gesture starts (`AbsSwipeUpHandler.onGestureStarted`). */
    fun begin() {
        armed = installed
        active = false
    }

    /**
     * Where a release's flight starts: the window as on screen. [host] (the tracking's rect) once
     * the window follows the finger; [full] while no frame of the gesture showed; during the
     * catch-up the rect of the frame built last (the flight starts a frame back).
     */
    fun startRect(host: RectF, full: RectF): RectF {
        if (!installed) return host
        if (armed) return full
        if (!active) return host
        return if (landed) built ?: full else full
    }

    /** The gesture's first frame is built but not on screen yet (§4.4). */
    fun awaitingFirstFrame(): Boolean =
        installed && !armed && active && !landed && System.nanoTime() - firstBuild < HOLD_MAX_NANOS

    /**
     * The velocity (px/ms) of the tracking rect's left, top, right and bottom edges while the
     * window catches up or just has: the finger's pace, not the catching-up window's (which starts
     * from rest, F5). Null outside that or with fewer than 3 frames.
     */
    fun hostVelocity(): FloatArray? {
        if (!installed || edges[0].size < 3) return null
        if (!active && System.nanoTime() > tailUntil) return null
        val out = FloatArray(4)
        for (e in 0 until 4) {
            val s = edges[e].slope()
            if (s.isNaN()) return null
            out[e] = s.toFloat()
        }
        return out
    }

    private fun sample(matrix: Matrix, crop: Rect, bounds: Rect) {
        if (crop.isEmpty) rect.set(0f, 0f, bounds.width().toFloat(), bounds.height().toFloat()) else rect.set(crop)
        matrix.mapRect(rect)
        val now = System.nanoTime()
        edges[0].add(now, rect.left.toDouble())
        edges[1].add(now, rect.top.toDouble())
        edges[2].add(now, rect.right.toDouble())
        edges[3].add(now, rect.bottom.toDouble())
    }

    /** The share of the offset left now: 1 until the first frame shows. */
    private fun remaining(now: Long): Double {
        if (!landed) {
            if (now - firstBuild < LAND_TIMEOUT_NANOS) return 1.0
            landed = true
            since = now
        }
        return CatchUp.remaining((now - since) / 1e9)
    }

    fun install(ctx: HookContext) {
        if (installed || LauncherTrace.has('1')) return
        val simulator = ctx.findClass("com.android.quickstep.util.TaskViewSimulator")
        val matrixField = simulator.getDeclaredField("mMatrix").apply { isAccessible = true }
        val cropField = simulator.getDeclaredField("mTmpCropRect").apply { isAccessible = true }
        val dataField = simulator.getDeclaredField("mTransitionData").apply { isAccessible = true }
        val target = ctx.findClass("android.view.RemoteAnimationTarget")
        val leashField = target.getField("leash")
        val boundsField = target.getField("screenSpaceBounds")
        val modeField = target.getField("mode")
        val build = simulator.declaredMethods.single { it.name == "onBuildTargetParams" }
        val properties = ctx.findClass("com.android.quickstep.util.SurfaceTransaction\$SurfaceProperties")
        val outer = properties.getDeclaredField("this\$0").apply { isAccessible = true }
        val txField = ctx.findClass("com.android.quickstep.util.SurfaceTransaction").getDeclaredField("mTransaction").apply { isAccessible = true }
        val propsArg = build.parameterTypes.indexOfFirst { properties.isAssignableFrom(it) }
        val targetArg = build.parameterTypes.indexOfFirst { it == target }
        installed = true
        ctx.module.hook(build).intercept { chain ->
            // The share of the offset left; −1: not ours; −2: not ours but sampled (the tail).
            val left = runCatching {
                val t = chain.getArg(targetArg)
                val sc = leashField.get(t) as? SurfaceControl
                if (armed) {
                    armed = false
                    val bounds = boundsField.get(t) as Rect
                    val dm = android.content.res.Resources.getSystem().displayMetrics
                    val fresh = sc != null && leash?.get() !== sc
                    val swipe = DirectorShadow.swipe
                    // Mode 1: closing (the app the gesture swipes away).
                    active = fresh && swipe.active && !swipe.continued && modeField.getInt(t) == 1 &&
                        dataField.get(chain.thisObject) == null && !FluidWindowHook.windowHeld() &&
                        bounds.left == 0 && bounds.top == 0 && bounds.width() == dm.widthPixels && bounds.height() >= dm.heightPixels
                    leash = sc?.let(::WeakReference)
                    firstBuild = System.nanoTime()
                    built = null
                    hasLast = false
                    frozen = false
                    edges.forEach { it.clear() }
                    tailUntil = 0L
                    landed = false
                    generation++
                    LauncherTrace.log { "catch-up ${if (active) "on" else "off"} fresh=$fresh continued=${swipe.continued}" }
                }
                when {
                    leash?.get() !== sc -> -1.0
                    !active -> if (System.nanoTime() < tailUntil) -2.0 else -1.0
                    // An interrupted launch's blend took over.
                    dataField.get(chain.thisObject) != null -> {
                        active = false
                        -1.0
                    }
                    else -> remaining(System.nanoTime()).let {
                        if (it <= 0.0) {
                            active = false
                            tailUntil = System.nanoTime() + TAIL_NANOS
                            -2.0
                        } else it
                    }
                }
            }.getOrElse {
                active = false
                ctx.logError("Drag catch-up off", it)
                -1.0
            }
            if (left < 0.0) {
                if (left == -2.0) runCatching {
                    sample(matrixField.get(chain.thisObject) as Matrix, cropField.get(chain.thisObject) as Rect, boundsField.get(chain.getArg(targetArg)) as Rect)
                }
                return@intercept chain.proceed()
            }
            // The tracking's values are the simulator's own (the release reads them): put back after.
            val matrix = matrixField.get(chain.thisObject) as Matrix
            val crop = cropField.get(chain.thisObject) as Rect
            keptMatrix.set(matrix)
            keptCrop.set(crop)
            try {
                val bounds = boundsField.get(chain.getArg(targetArg)) as Rect
                sample(matrix, crop, bounds)
                matrix.getValues(values)
                val fw = bounds.width()
                val fh = bounds.height()
                if (!landed) {
                    // Not on screen yet: the full window, remembering the tracking behind it.
                    System.arraycopy(values, 0, lastHost, 0, 9)
                    lastCrop.set(crop)
                    hasLast = true
                    System.arraycopy(identity, 0, values, 0, 9)
                    if (!crop.isEmpty) crop.set(0, 0, fw, fh)
                } else {
                    if (!frozen) {
                        frozen = true
                        val h = if (hasLast) lastHost else values
                        for (i in 0 until 9) offset[i] = identity[i] - h[i]
                        val c = if (hasLast) lastCrop else crop
                        if (c.isEmpty) cropOffset.fill(0) else {
                            cropOffset[0] = -c.left; cropOffset[1] = -c.top; cropOffset[2] = fw - c.right; cropOffset[3] = fh - c.bottom
                        }
                    }
                    val d = left.toFloat()
                    for (i in 0 until 9) values[i] += offset[i] * d
                    if (!crop.isEmpty) crop.set(
                        (crop.left + cropOffset[0] * d).toInt(), (crop.top + cropOffset[1] * d).toInt(),
                        (crop.right + cropOffset[2] * d).toInt(), (crop.bottom + cropOffset[3] * d).toInt(),
                    )
                }
                shown.setValues(values)
                matrix.set(shown)
                built = RectF(crop).also {
                    if (it.isEmpty) it.set(0f, 0f, fw.toFloat(), fh.toFloat())
                    matrix.mapRect(it)
                }
                if (!landed) {
                    val gen = generation
                    // On the thread that reports it: the main thread is busy around a release, and
                    // a callback posted there came three frames late.
                    (txField.get(outer.get(chain.getArg(propsArg))) as SurfaceControl.Transaction)
                        .addTransactionCommittedListener({ it.run() }) {
                            if (gen == generation && !landed) {
                                since = System.nanoTime()
                                landed = true
                                LauncherTrace.log { "catch-up first frame committed" }
                            }
                        }
                }
                chain.proceed()
            } finally {
                matrix.set(keptMatrix)
                crop.set(keptCrop)
            }
        }
    }
}
