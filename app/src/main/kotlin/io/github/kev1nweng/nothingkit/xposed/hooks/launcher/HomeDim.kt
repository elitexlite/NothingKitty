package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.graphics.Bitmap
import android.graphics.Color
import android.view.SurfaceControl
import io.github.kev1nweng.nothingkit.director.HomeDemand
import kotlin.math.exp
import kotlin.math.pow

/**
 * iOS's dimming of the home screen under an app (docs/motion-research/19, M7): measured on iOS 27,
 * the home screen's mean luma under a full-screen app is 0.49 of its rest value, and it follows the
 * window's size: a close (drag and flight) dims by min(1, 1.25 p), an open by p^1.5, p the window's
 * width progress from the icon (0) to the screen (1). Drawn as a black layer at [MAX] over the blur
 * ([LauncherBlurGate.dimParent]), so it dims the icons with the wallpaper while they are blurred
 * with it and only the wallpaper under the cards. None in overview / pass-through (the host's own
 * look), and none without the director. Main thread, from [DirectorDrive]'s frame.
 *
 * AOSP makes each new blur layer (`setupBlurSurface`) without a parent and moves it under the
 * launcher window in a transaction that goes out with the launcher's next frame, which at a
 * swipe's start waits ≈40 ms behind the transition's sync. Until then it is a root layer of the
 * display: the dim, moved onto it at once, darkened the whole screen, app included, for a frame
 * (the blur's one layer goes off and on whenever the host's quick-switch verdict flickers at a
 * swipe's start). So the dim joins a new blur layer in that same transaction ([joinNewBlur]) and
 * never on its own before it is committed.
 */
internal object HomeDim {
    /** Black alpha at full: luma × 0.49 (blending in the encoded space, like iOS). */
    const val MAX = 0.51f

    /** The dim follows its target on a critically damped spring this fast (s): smooths hand-overs only. */
    private const val RESPONSE = 0.08

    /** Into overview the dim clears on this slower spring (s): at [RESPONSE] the wallpaper flashed bright. */
    private const val OVERVIEW_RESPONSE = 0.35

    private var flightP = -1f
    private var flightOpening = false
    private var flightFrame = -1L

    private var value = 0f
    private var velocity = 0f
    private var lastNanos = 0L
    private var frameNo = 0L

    private var layer: SurfaceControl? = null
    private var parent: SurfaceControl? = null
    private var z = 0
    private var shown = -1f
    private var failed = false

    /** A flight's window this frame ([FluidWindowHook.dispatch]): its width, the icon's, the screen's. */
    fun flight(width: Float, icon: Float, screen: Float, opening: Boolean) {
        val span = screen - icon
        flightP = if (span > 1f) ((width - icon) / span).coerceIn(0f, 1f) else 1f
        flightOpening = opening
        flightFrame = frameNo
        DirectorDrive.wake()
    }

    private fun closeCurve(p: Float) = (1.25f * p).coerceIn(0f, 1f)
    private fun openCurve(p: Float) = p.coerceIn(0f, 1f).toDouble().pow(1.5).toFloat()

    /**
     * While a flight's window was evaluated this frame or the last: how far the home screen is
     * covered by it, 0–1 on the dim's curves, else null ([DirectorDrive] binds the blur to it).
     */
    /** The flight [flightCover] follows is a close (its window only uncovers the home screen). */
    fun flightClosing(): Boolean = flightP >= 0f && frameNo - flightFrame <= 1 && !flightOpening

    fun flightCover(): Float? =
        if (flightP >= 0f && frameNo - flightFrame <= 1) (if (flightOpening) openCurve(flightP) else closeCurve(flightP)) else null

    /** The dim wanted now, 0–1. */
    private fun target(demand: HomeDemand, screen: Float, icon: Float): Float {
        // Overview is the host's look (faded out on [OVERVIEW_RESPONSE]); the switcher verdict still
        // has the window over the home screen (and released back to the app, it grows back).
        if (demand == HomeDemand.OVERVIEW || demand == HomeDemand.PASS_THROUGH) return 0f
        // A flight evaluated this frame or the last (dispatch runs in the host's animation pass).
        if (flightP >= 0f && frameNo - flightFrame <= 1) return if (flightOpening) openCurve(flightP) else closeCurve(flightP)
        WindowVelocity.width()?.let { w ->
            val span = screen - icon
            if (span > 1f) return closeCurve(((w - icon) / span).coerceIn(0f, 1f))
        }
        return if (demand == HomeDemand.HOME) 0f else 1f
    }

    /** One frame at [nanos]; [screen] / [icon] widths for a dragged window's progress. */
    fun frame(nanos: Long, demand: HomeDemand, screen: Float, icon: Float): Boolean {
        frameNo++
        val goal = target(demand, screen, icon)
        val dt = if (lastNanos == 0L) 0.0 else ((nanos - lastNanos) / 1e9).coerceIn(0.0, 0.05)
        lastNanos = nanos
        // Critically damped step (exact for a constant goal over dt).
        val w = 2.0 * Math.PI / (if (demand == HomeDemand.OVERVIEW) OVERVIEW_RESPONSE else RESPONSE)
        val x0 = (value - goal).toDouble()
        val c = velocity + w * x0
        val e = exp(-w * dt)
        value = (goal + e * (x0 + c * dt)).toFloat()
        velocity = (e * (velocity - w * c * dt)).toFloat()
        if (kotlin.math.abs(value - goal) < 0.002f && kotlin.math.abs(velocity) < 0.05f) {
            value = goal
            velocity = 0f
        }
        apply(value * MAX)
        return value != goal
    }

    /** Drops the dim at once (the launcher's window is going away, or the director is off). */
    fun clear() {
        value = 0f
        velocity = 0f
        lastNanos = 0L
        apply(0f)
    }

    private var logged = -1f
    private var lastNull = true

    private fun apply(alpha: Float) {
        if (failed) return
        if (LauncherTrace.on && (kotlin.math.abs(alpha - logged) >= 0.05f || (alpha == 0f) != (logged == 0f))) {
            logged = alpha
            LauncherTrace.write("D dim ${"%.2f".format(alpha)} where=${LauncherBlurGate.dimParent()?.second} shown=$shown")
        }
        runCatching {
            val where = if (alpha > 0.001f) LauncherBlurGate.dimParent()?.let(::attachable) else null
            if ((where == null) != lastNull) {
                lastNull = where == null
                if (LauncherTrace.on) LauncherTrace.write("D dim parent ${where?.second} alpha=${"%.2f".format(alpha)} layer=${layer?.isValid}")
            }
            val l: SurfaceControl
            if (where == null) {
                l = layer?.takeIf { it.isValid } ?: return@runCatching
                if (shown == 0f) return@runCatching
                shown = 0f
            } else {
                l = ensure(where.first)
                if (parent !== where.first) parent = where.first
                if (z != where.second) z = where.second
                // Called every frame the director drives: a transaction only when something changed.
                if (alpha == shown && parent === sentParent && z == sentZ) return@runCatching
                shown = alpha
            }
            commit(state(l))
        }.onFailure {
            failed = true
            LauncherTrace.write("D dim failed: $it")
        }
    }

    // The parent and z the last transaction put the dim at.
    private var sentParent: SurfaceControl? = null
    private var sentZ = Int.MIN_VALUE

    /**
     * The dim's whole state in one transaction, so any one of them can be dropped for a newer one
     * ([commit]). No move onto a blur layer whose own placement isn't committed ([joinNewBlur]
     * moves it there in that blur's transaction): on its own it would hang the dim at the
     * display's root for a frame.
     */
    private fun state(l: SurfaceControl): SurfaceControl.Transaction {
        val t = SurfaceControl.Transaction()
        if (shown <= 0f) {
            t.setVisibility(l, false)
        } else {
            val p = parent
            if (p != null && p.isValid && !(pendingBlur != null && p === pendingBlur)) t.reparent(l, p)
            t.setLayer(l, z)
            t.setAlpha(l, shown)
            t.setVisibility(l, true)
        }
        sentParent = parent
        sentZ = z
        return t
    }

    /**
     * Sends [t] with the launcher's next frame: merged into that frame's own transaction, as the
     * depth controller sends the blur (`SurfaceTransactionApplier`), so the dim lands in the same
     * commit as the blur and the home screen it darkens, with no transaction of its own (each
     * `apply` is a synchronous binder call to SurfaceFlinger, ≈0.2 ms of the main thread per frame
     * of a flight). The launcher draws every frame of a flight anyway; the decor is invalidated in
     * case it would not. A launcher that doesn't draw (stopped, hidden, detached) gets it applied
     * now; a frame's transaction still in flight then is dropped when it runs (each carries the
     * whole state), and the state is sent again two frames later in case one had already merged.
     */
    private fun commit(t: SurfaceControl.Transaction) {
        val my = ++seq
        latest = my
        val target = runCatching { frameTarget() }.onFailure { if (LauncherTrace.on) LauncherTrace.write("D dim frameTarget failed: $it") }.getOrNull()
        if (target == null && LauncherTrace.on) LauncherTrace.write("D dim direct: ${whyNoTarget()}")
        if (target == null) {
            t.apply()
            t.close()
            if (inFlight > 0) mainHandler.postDelayed({ if (latest == my) layer?.takeIf { it.isValid }?.let { l -> state(l).use { it.apply() } } }, 34)
            return
        }
        val (vri, decor) = target
        inFlight++
        val callback = frameCallbackCtor.newInstance(java.lang.reflect.InvocationHandler { proxy, m, args ->
            when (m.name) {
                "onFrameDraw" -> {
                    val frame = args!!.last() as Long
                    if (latest == my) mergeWithNext.invoke(vri, t, frame) else t.close()
                    mainHandler.post { inFlight-- }
                    null
                }
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.get(0)
                "toString" -> "NothingKit home dim frame"
                else -> null
            }
        })
        registerRtFrame.invoke(vri, callback)
        decor.invalidate()
    }

    private var seq = 0
    @Volatile private var latest = 0
    private var inFlight = 0

    private val vriClass by lazy { Class.forName("android.view.ViewRootImpl") }
    private val frameCallbackClass by lazy { Class.forName("android.graphics.HardwareRenderer\$FrameDrawingCallback") }

    // The proxy class's constructor, looked up once (`newProxyInstance` looked it up per frame).
    @Suppress("DEPRECATION")
    private val frameCallbackCtor by lazy {
        java.lang.reflect.Proxy.getProxyClass(frameCallbackClass.classLoader, frameCallbackClass)
            .getConstructor(java.lang.reflect.InvocationHandler::class.java)
    }
    private val getViewRoot by lazy { android.view.View::class.java.getDeclaredMethod("getViewRootImpl").apply { isAccessible = true } }
    private val registerRtFrame by lazy { vriClass.getDeclaredMethod("registerRtFrameCallback", frameCallbackClass).apply { isAccessible = true } }
    private val mergeWithNext by lazy { vriClass.getDeclaredMethod("mergeWithNextTransaction", SurfaceControl.Transaction::class.java, Long::class.javaPrimitiveType).apply { isAccessible = true } }
    private val vriStopped by lazy { vriClass.getDeclaredField("mStopped").apply { isAccessible = true } }
    private val vriAdded by lazy { vriClass.getDeclaredField("mAdded").apply { isAccessible = true } }

    private fun whyNoTarget(): String = runCatching {
        val activity = LauncherBlurGate.launcher() ?: return "no launcher"
        if (activity !is android.app.Activity) return "not an activity: ${activity.javaClass.name}"
        val decor = activity.window?.peekDecorView() ?: return "no decor"
        val vri = getViewRoot.invoke(decor)
        "attached=${decor.isAttachedToWindow} vis=${decor.visibility} hw=${decor.isHardwareAccelerated} vri=${vri != null} stopped=${vri?.let { vriStopped.getBoolean(it) }} added=${vri?.let { vriAdded.getBoolean(it) }}"
    }.getOrElse { "error $it" }

    /** The launcher's view root and decor while it draws frames, else null. */
    private fun frameTarget(): Pair<Any, android.view.View>? {
        val activity = LauncherBlurGate.launcher() as? android.app.Activity ?: return null
        val decor = activity.window?.peekDecorView() ?: return null
        if (!decor.isAttachedToWindow || decor.visibility != android.view.View.VISIBLE || !decor.isHardwareAccelerated) return null
        val vri = getViewRoot.invoke(decor) ?: return null
        if (vriStopped.getBoolean(vri) || !vriAdded.getBoolean(vri)) return null
        return vri to decor
    }

    /** A blur layer made by `setupBlurSurface` whose move under the launcher window isn't committed yet. */
    private var pendingBlur: SurfaceControl? = null

    /** Not onto a blur layer still at the display's root: under the launcher window instead, until it is placed. */
    private fun attachable(where: Pair<SurfaceControl, Int>): Pair<SurfaceControl, Int>? {
        val pending = pendingBlur ?: return where
        if (where.first !== pending) return where
        // Already moved there in the blur's own transaction ([joinNewBlur]): stays.
        if (parent === pending) return where
        return LauncherBlurGate.dimBase()
    }

    /**
     * `setupBlurSurface` made [blur] and moves it under the launcher window in [t]: the dim moves
     * onto it in the same transaction, so both are placed in one commit.
     */
    fun joinNewBlur(t: SurfaceControl.Transaction, blur: SurfaceControl) {
        pendingBlur = blur
        t.addTransactionCommittedListener(java.util.concurrent.Executor { r -> mainHandler.post(r) }) {
            if (pendingBlur === blur) pendingBlur = null
        }
        val l = layer?.takeIf { it.isValid } ?: return
        if (shown <= 0f) return
        t.reparent(l, blur)
        t.setLayer(l, 1)
        parent = blur
        z = 1
        sentParent = blur
        sentZ = 1
        LauncherTrace.write("D dim joins a new blur layer in its own transaction")
    }

    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    /** The dim layer, made (hidden, with its buffer) in a transaction applied at once. */
    private fun ensure(parent: SurfaceControl): SurfaceControl {
        layer?.let { if (it.isValid) return it }
        val t = SurfaceControl.Transaction()
        val l = SurfaceControl.Builder().setName("NothingKit home dim").setParent(parent).setHidden(true).build()
        // A full-screen black: a 1×1 buffer scaled up (no hidden color-layer API needed).
        val bmp = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        val hw = bmp.copy(Bitmap.Config.HARDWARE, false)
        bmp.recycle()
        t.setBuffer(l, hw.hardwareBuffer)
        t.setScale(l, 10000f, 10000f)
        t.setOpaque(l, false)
        t.apply()
        t.close()
        this.parent = parent
        z = 0
        sentParent = parent
        sentZ = 0
        shown = -1f
        layer = l
        return l
    }
}
