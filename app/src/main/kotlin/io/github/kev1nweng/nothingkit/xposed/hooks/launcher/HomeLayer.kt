package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.Rect
import android.view.SurfaceControl
import android.view.SurfaceControlViewHost
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * M0 experiment (trace flag `I`, `docs/home-layer.md`): the home screen's icons (every visible
 * workspace page and the hotseat) drawn in a layer of their own under the launcher window's
 * buffer (a child of the window surface at z −2, under [HomeDim] at −1), so the window's own
 * background blur blurs them with the wallpaper while the cards, the tip and the launch icon in
 * the window stay sharp above it: the icons never have to be hidden for the cards.
 *
 * The layer draws the pages' `ShortcutAndWidgetContainer`s and the hotseat's children at their
 * layout positions with `View.draw` (which skips the drawn view's own RenderNode properties: the
 * alpha / translation Nothing hides them with). Scale and alpha go on the layer's SurfaceControl,
 * merged into the launcher frame's own transaction, so they move in the same commit as the
 * window; the content is redrawn only when the workspace or hotseat subtree changed. While the
 * layer shows them, the window records the pages and the hotseat without their children
 * (`CellLayout.dispatchDraw` skipped), so each child is in the layer's tree only.
 *
 * Hand-over both ways in one launcher frame: the layer is kept drawn (hidden) at all times, and
 * shown in the transaction of the frame that records the pages empty; hidden in the frame that
 * draws them again. Main thread.
 */
internal object HomeLayer {
    @Volatile var on = false
        private set

    private lateinit var ctx: HookContext

    private var host: SurfaceControlViewHost? = null
    private var surface: SurfaceControl? = null
    private var proxy: Proxy? = null
    private var token: android.os.IBinder? = null
    private var width = 0
    private var height = 0

    private var decor: View? = null
    private var workspace: ViewGroup? = null
    private var hotseat: ViewGroup? = null

    /** Content generations: drawn by the proxy, committed by SurfaceFlinger. */
    private var drawnGen = 0
    private var committedGen = -1
    /** The content changed while hidden; redrawn at the next hand-in. */
    private var stale = false
    /** The redraw a hand-in waits for at least. */
    private var freshGen = 0

    /** The layer shows the icons (the window's copies are clipped away). */
    private var shown = false
    private var wanted = false
    private var waited = 0
    private var placedBase: SurfaceControl? = null
    private var placedCarrier: SurfaceControl? = null
    private val setRelativeLayer by lazy {
        SurfaceControl.Transaction::class.java.getMethod("setRelativeLayer", SurfaceControl::class.java, SurfaceControl::class.java, Int::class.javaPrimitiveType)
    }

    private var lastScale = Float.NaN
    private var lastAlpha = Float.NaN
    private var lastPx = Float.NaN
    private var lastPy = Float.NaN
    private var sentShown = false

    /**
     * At rest the layer is hidden but kept a full-screen buffer or two (≈21 MB of the launcher's
     * graphics memory, 14 MB each on SurfaceFlinger). After [RELEASE_AT_REST_MS] down, the whole
     * host is released; a hand-in makes it anew, and waits for its first redraw to be committed
     * as for any hand-in (the window draws the icons meanwhile).
     */
    private const val RELEASE_AT_REST_MS = 10_000L
    private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private var releasePosted = false
    private var obtainPosted = false
    private var warmed = false

    /** Hand back without waiting for an unscaled, opaque frame (a host state took the icons). */
    private var urgent = false
    private val releaseAtRest = Runnable {
        releasePosted = false
        if (on && !wanted && !shown && host != null) dropHost("released at rest")
    }

    fun install(ctx: HookContext) {
        this.ctx = ctx
        // While the layer shows the icons, the window records its pages and the hotseat without
        // their children (the layer draws those through `View.draw`, which skips this call).
        // An empty clip instead left them in the window's tree: a frosted card's blur region,
        // shared by both trees' RenderNode, was then placed from both, a second region at the
        // window's (scaled) place on the layer.
        val cell = ctx.findClassOrNull("com.android.launcher3.CellLayout")
            ?: throw IllegalStateException("CellLayout not found")
        ctx.module.hook(cell.getDeclaredMethod("dispatchDraw", android.graphics.Canvas::class.java)).intercept { chain ->
            if (shown && covers(chain.thisObject as View)) null else chain.proceed()
        }
        on = true
        ctx.log("Home layer on")
    }

    /**
     * While the icons are (or are about to be) drawn by the layer, Lucent's frosted cards in them
     * put their blur regions on the layer's own surface (its view root): a region belongs to the
     * surface of the view root it was made for, and the launcher window's would sit at the card's
     * unscaled place there, not under the layer's content. On the layer it scales with the icons
     * and blurs what is under the layer, as the window's did: the same look on both sides.
     */
    /** 0: regions in the window only; 1: also on the layer (being prepared); 2: on the layer only. */
    @Volatile private var frost = 0

    private fun underHome(view: View): Boolean {
        var v: View? = view
        while (v != null) {
            if (v === workspace || v === hotseat) return true
            v = v.parent as? View
        }
        return false
    }

    fun frostLayerRoot(view: View): Pair<Any, Boolean>? {
        if (frost == 0 || !underHome(view)) return null
        val p = proxy ?: return null
        val root = runCatching { getViewRoot.invoke(p) }.getOrNull() ?: return null
        return root to (frost == 2)
    }

    /** The views the layer draws from (their own and their ancestors' alpha / visibility are skipped). */
    fun frostAlphaRoot(view: View): Boolean {
        if (frost == 0) return false
        val parent = view.parent as? View ?: return false
        if (parent === hotseat) return true
        val grand = parent.parent as? View ?: return false
        return grand === workspace
    }

    private fun setFrost(mode: Int) {
        if (frost == mode) return
        frost = mode
        val w = proxy?.width?.takeIf { it > 0 } ?: decor?.width ?: return
        forEachDrawn(w) { v, _, _ -> invalidateTree(v) }
    }

    private fun invalidateTree(v: View) {
        v.invalidate()
        if (v is ViewGroup) for (i in 0 until v.childCount) invalidateTree(v.getChildAt(i))
    }

    /**
     * [t] goes with the layer's next frame, the first whose content shows what the window just
     * changed under it (a view shown again in the icons): false if the layer doesn't show them.
     * The flown close icon's layer is hidden this way as the real icon comes back, in one commit.
     */
    fun withContentFrame(t: SurfaceControl.Transaction): Boolean {
        if (!on || !shown) return false
        val p = proxy ?: return false
        val vri = runCatching { getViewRoot.invoke(p) }.getOrNull() ?: return false
        sendOnFrame(vri, t)
        redraw()
        return true
    }

    /** Whether a hand-over is pending or the layer shows the icons (the director keeps its frames). */
    fun busy(): Boolean = on && (shown != wanted || shown && alphaShown != alphaGoal)

    /** Whether the layer shows the icons now. */
    fun showing(): Boolean = on && shown

    /**
     * Called by [DirectorDrive.frame] every driven frame (and once more as it goes idle): [want]
     * whether home is away from rest. Decor / workspace / hotseat are the launcher's.
     */
    fun tick(launcherDecor: View?, ws: View?, hs: View?, want: Boolean, urgent: Boolean = false) {
        if (!on) return
        runCatching {
            adopt(launcherDecor, ws, hs)
            wanted = want && decor != null
            this.urgent = urgent
            if (wanted) {
                if (releasePosted) {
                    main.removeCallbacks(releaseAtRest)
                    releasePosted = false
                }
            } else if (!shown && host != null) {
                main.removeCallbacks(releaseAtRest)
                main.postDelayed(releaseAtRest, RELEASE_AT_REST_MS)
                releasePosted = true
            }
            if (wanted && !shown) setFrost(1) else if (!wanted && !shown) setFrost(0)
            if (wanted != shown) decor?.invalidate()
        }.onFailure { fail(it) }
    }

    private fun fail(e: Throwable) {
        ctx.logError("Home layer failed", e)
        on = false
        shown = false
        runCatching { rerecord() }
        runCatching { SurfaceControl.Transaction().use { t -> restoreSurfaces(t); t.apply() } }
        runCatching { surface?.takeIf { it.isValid }?.let { SurfaceControl.Transaction().setVisibility(it, false).apply() } }
        shown = false
    }

    private val preDraw = ViewTreeObserver.OnPreDrawListener {
        if (on) runCatching { beforeDraw() }.onFailure { fail(it) }
        true
    }
    private val onDraw = ViewTreeObserver.OnDrawListener {
        if (on) runCatching { duringDraw() }.onFailure { fail(it) }
    }

    private fun adopt(d: View?, ws: View?, hs: View?) {
        if (d == null) return
        if (decor !== d) {
            decor?.viewTreeObserver?.let {
                if (it.isAlive) {
                    it.removeOnPreDrawListener(preDraw)
                    it.removeOnDrawListener(onDraw)
                }
            }
            if (shown) {
                shown = false
                rerecord()
            }
            decor = d
            d.viewTreeObserver.addOnPreDrawListener(preDraw)
            d.viewTreeObserver.addOnDrawListener(onDraw)
        }
        workspace = ws as? ViewGroup ?: workspace
        hotseat = hs as? ViewGroup ?: hotseat
    }

    /** Pre-draw: the frame's clip goes with the frame's layer visibility. */
    private fun beforeDraw() {
        val d = decor ?: return
        if (wanted && !shown) {
            if (host == null) {
                // Made after this frame (≈4 ms on the main thread, in a launch's first frame
                // otherwise); the hand-in waits for its first redraw regardless.
                if (!obtainPosted) {
                    obtainPosted = true
                    main.post {
                        obtainPosted = false
                        val now = decor
                        if (on && wanted && host == null && now != null) runCatching { if (obtain(now)) now.invalidate() }.onFailure { fail(it) }
                    }
                }
                return
            }
            if (!obtain(d)) return
            if (drawnGen == 0 || stale) {
                stale = false
                redraw()
                freshGen = drawnGen
            }
            // Shown once the latest content is on SurfaceFlinger. Content that keeps changing
            // (a ripple, a widget) is taken a redraw behind after 4 frames, never older than the
            // redraw made for this hand-in.
            if (committedGen != drawnGen && !(committedGen >= freshGen && ++waited > 4)) return
            setFrost(2)
            shown = true
            // From what the window drew (a swipe up from home hands in ≈65 ms into overview,
            // while the host fades the icons out: the layer's own goal brought them back for a
            // frame, a full-screen flash of sharper, brighter icons), then on to its goal.
            alphaShown = (workspace?.alpha ?: 1f).coerceIn(0f, 1f)
            alphaVel = 0f
            alphaNanos = System.nanoTime()
            rerecord()
            LauncherTrace.write("H layer in gen=$committedGen/$drawnGen waited=$waited")
            waited = 0
        } else if (!wanted && shown) {
            // Handed back once a frame showed the layer unscaled and opaque: SurfaceFlinger's
            // resampling of a layer at 0.9997 softens every edge, and the window's crisp frame
            // right after read as a step 4× the motion's last.
            if (sentShown != shown || !urgent && (lastScale != 1f || lastAlpha != 1f)) {
                d.invalidate()
                return
            }
            setFrost(0)
            shown = false
            rerecord()
            workspace?.let(HomeScalePresenter::syncFrost)
            LauncherTrace.write("H layer out")
        }
    }

    /** During the launcher's draw: content redraw if the icons changed, the layer's state with this frame. */
    private fun duringDraw() {
        val d = decor ?: return
        // Released at rest: made again only for a hand-in (posted from pre-draw). The first one
        // in a process costs ≈40 ms (class loading, a cold renderer), so it is made once while
        // idle at rest and released after the usual delay.
        if (host == null) {
            if (!warmed && !wanted) {
                warmed = true
                main.post {
                    val now = decor
                    if (on && !wanted && host == null && now != null) runCatching {
                        if (obtain(now)) {
                            main.removeCallbacks(releaseAtRest)
                            main.postDelayed(releaseAtRest, RELEASE_AT_REST_MS)
                            releasePosted = true
                        }
                    }.onFailure { fail(it) }
                }
            }
            return
        }
        val ws = workspace ?: return
        val dirty = contentDirty() || drawnGen == 0
        // Hidden at rest: the window draws the icons, and nothing is shown from the layer until
        // a hand-in, which redraws it first. Redrawing it with every widget update there was
        // most of its frames.
        if (dirty && !wanted && !shown) {
            stale = true
        } else if (dirty) {
            redraw()
        }
        val sc = surface?.takeIf { it.isValid } ?: return
        val (base, carrier) = LauncherBlurGate.blurCarrier() ?: return
        val s = ws.scaleX
        // Pivot in window px (layout positions: the scale is about the display center or the host's pivot).
        var x = 0f
        var y = 0f
        var v: View? = ws
        while (v != null && v !== d) {
            x += v.left
            y += v.top
            v = v.parent as? View
        }
        val px = x + ws.pivotX
        val py = y + ws.pivotY
        val a = followAlpha(if (shown) 1f - 0.4f * DirectorDrive.cardsShown() else 1f, shown)
        if (alphaShown != alphaGoal) d.postInvalidateOnAnimation()
        val surfacesChanged = surfacesChanged()
        if (!surfacesChanged && placedBase === base && placedCarrier === carrier && sentShown == shown && s == lastScale && a == lastAlpha && px == lastPx && py == lastPy) return
        val t = SurfaceControl.Transaction()
        if (surfacesChanged) if (shown) moveSurfaces(t, sc) else restoreSurfaces(t)
        if (placedBase !== base || placedCarrier !== carrier) {
            // Under the surface that carries the blur, so it blurs the icons: the window, or
            // overview's live tile (the app's task, under the whole launcher window).
            t.reparent(sc, base)
            if (carrier === base) t.setLayer(sc, -2) else setRelativeLayer.invoke(t, sc, carrier, -2)
            LauncherTrace.write("H layer under ${if (carrier === base) "window" else carrier}")
            placedBase = base
            placedCarrier = carrier
        }
        t.setScale(sc, s, s)
        t.setPosition(sc, px - s * px, py - s * py)
        t.setAlpha(sc, a)
        t.setVisibility(sc, shown)
        lastScale = s
        lastAlpha = a
        lastPx = px
        lastPy = py
        sentShown = shown
        withFrame(d, t)
    }

    private var alphaShown = 1f
    private var alphaGoal = 1f
    private var alphaVel = 0f
    private var alphaNanos = 0L

    /**
     * The layer's alpha follows its goal (under the cards' share) on a critically damped spring
     * (response [ALPHA_RESPONSE]): the host snaps RecentsView's alpha (overview cut back from a
     * going home: the icons went 1 → 0.6 in a frame). Hidden, it is the goal at once.
     */
    private fun followAlpha(goal: Float, shown: Boolean): Float {
        val now = System.nanoTime()
        alphaGoal = goal
        if (!shown || alphaNanos == 0L) {
            alphaShown = goal
            alphaVel = 0f
        } else {
            val dt = ((now - alphaNanos) / 1e9f).coerceIn(0f, 0.05f)
            val w = (2.0 * Math.PI / ALPHA_RESPONSE).toFloat()
            val x = alphaShown - goal
            val e = kotlin.math.exp(-w * dt)
            val nx = (x + (alphaVel + w * x) * dt) * e
            alphaVel = ((alphaVel - (alphaVel + w * x) * w * dt) * e)
            alphaShown = goal + nx
            if (kotlin.math.abs(nx) < 0.002f && kotlin.math.abs(alphaVel) < 0.05f) {
                alphaShown = goal
                alphaVel = 0f
            }
        }
        alphaNanos = now
        return alphaShown
    }

    private const val ALPHA_RESPONSE = 0.15

    /**
     * Widgets with a surface of their own (Nothing's AI widget: a `SurfaceView` carrying the
     * widget process's `SurfaceControlViewHost`): the surface is a child of the launcher window's
     * bounds layer, above the window by relative z, and the RenderThread places it from the tree
     * that draws the view. While the layer draws it, that is the layer's unscaled tree, so the
     * surface stood still at full size over the scaled icons. While the layer shows the icons,
     * each such surface is a child of the layer (z 1 in it: over the icons, under the blur,
     * scaled with them), moved in the same transaction that shows the layer; handed back, it
     * returns to the bounds layer and its own relative z. A surface the view made anew meanwhile
     * (a launcher stop / start) is moved again.
     */
    private val movedSurfaces = java.util.WeakHashMap<android.view.SurfaceView, SurfaceControl>()
    private val foundSurfaceViews = ArrayList<java.lang.ref.WeakReference<android.view.SurfaceView>>()
    private var foundGen = -1

    private fun findSurfaceViews() {
        if (foundGen == drawnGen) return
        foundGen = drawnGen
        foundSurfaceViews.clear()
        val w = proxy?.width?.takeIf { it > 0 } ?: decor?.width ?: return
        forEachDrawn(w) { v, _, _ -> collectSurfaceViews(v) }
    }

    private fun collectSurfaceViews(v: View) {
        if (v is android.view.SurfaceView) {
            foundSurfaceViews.add(java.lang.ref.WeakReference(v))
        } else if (v is ViewGroup) {
            for (i in 0 until v.childCount) collectSurfaceViews(v.getChildAt(i))
        }
    }

    private fun surfacesChanged(): Boolean {
        if (!shown) return movedSurfaces.isNotEmpty()
        findSurfaceViews()
        for (ref in foundSurfaceViews) {
            val sv = ref.get() ?: continue
            val ssc = sv.surfaceControl ?: continue
            if (ssc.isValid && movedSurfaces[sv] !== ssc) return true
        }
        return false
    }

    private fun moveSurfaces(t: SurfaceControl.Transaction, layer: SurfaceControl) {
        for (ref in foundSurfaceViews) {
            val sv = ref.get() ?: continue
            val ssc = sv.surfaceControl?.takeIf { it.isValid } ?: continue
            if (movedSurfaces[sv] === ssc) continue
            t.reparent(ssc, layer)
            t.setLayer(ssc, 1)
            movedSurfaces[sv] = ssc
            LauncherTrace.write("H layer takes surface ${sv.javaClass.simpleName}")
        }
    }

    private fun restoreSurfaces(t: SurfaceControl.Transaction) {
        for ((sv, ssc) in movedSurfaces) {
            if (!ssc.isValid || sv.surfaceControl !== ssc) continue
            val vri = runCatching { getViewRoot.invoke(sv) }.getOrNull() ?: continue
            runCatching {
                val bounds = updateBoundsLayer.invoke(vri, t) as SurfaceControl
                t.reparent(ssc, bounds)
                updateRelativeZ.invoke(sv, t)
            }.onFailure { ctx.logError("Home layer: surface not handed back", it) }
        }
        movedSurfaces.clear()
    }

    private val updateBoundsLayer by lazy {
        vriClass.getDeclaredMethod("updateAndGetBoundsLayer", SurfaceControl.Transaction::class.java).apply { isAccessible = true }
    }
    private val updateRelativeZ by lazy {
        android.view.SurfaceView::class.java.getDeclaredMethod("updateRelativeZ", SurfaceControl.Transaction::class.java).apply { isAccessible = true }
    }

    /**
     * The views the layer draws: each on-screen page's children and the hotseat's, with their
     * positions in the layer. Pages off screen are never drawn by anyone while the layer shows
     * them (the window skips their children), so their dirty flags are never cleared: only
     * what is drawn may tell the layer to redraw, or it redrew every frame.
     */
    private inline fun forEachDrawn(width: Int, action: (View, Float, Float) -> Unit) {
        val root = decor ?: return
        workspace?.let { ws ->
            val (x, y) = origin(ws, root)
            for (i in 0 until ws.childCount) {
                val page = ws.getChildAt(i) as? ViewGroup ?: continue
                val pageX = x + page.left - ws.scrollX
                if (pageX + page.width <= 0 || pageX >= width) continue
                for (j in 0 until page.childCount) {
                    val c = page.getChildAt(j)
                    action(c, pageX + c.left - page.scrollX, y + page.top - ws.scrollY + c.top - page.scrollY)
                }
            }
        }
        hotseat?.let { hs ->
            val (x, y) = origin(hs, root)
            for (j in 0 until hs.childCount) {
                val c = hs.getChildAt(j)
                if (c.visibility != View.VISIBLE && c !is ViewGroup) continue
                action(c, x + c.left - hs.scrollX, y + c.top - hs.scrollY)
            }
        }
    }

    /** [v]'s layout position in the window (no transforms). */
    private fun origin(v: View, root: View): Pair<Float, Float> {
        var x = v.left.toFloat()
        var y = v.top.toFloat()
        var p = v.parent as? View
        while (p != null && p !== root) {
            x += p.left - p.scrollX
            y += p.top - p.scrollY
            p = p.parent as? View
        }
        return x to y
    }

    private fun contentDirty(): Boolean {
        val w = proxy?.width?.takeIf { it > 0 } ?: decor?.width ?: return false
        forEachDrawn(w) { v, _, _ -> if (v.isDirty) return true }
        return false
    }

    /** A page of the workspace or the hotseat: what the layer draws the children of. */
    private fun covers(v: View): Boolean = v === hotseat || (v.parent != null && v.parent === workspace)

    /** The pages and the hotseat re-record: with their children while shown is false, without while true. */
    private fun rerecord() {
        workspace?.let { ws -> for (i in 0 until ws.childCount) ws.getChildAt(i).invalidate() }
        hotseat?.invalidate()
    }

    /** Redraws the layer's content; [committedGen] follows once SurfaceFlinger has it. */
    private fun redraw() {
        val p = proxy ?: return
        val gen = ++drawnGen
        val vri = runCatching { getViewRoot.invoke(p) }.getOrNull()
        if (vri != null) {
            val t = SurfaceControl.Transaction()
            t.addTransactionCommittedListener(p.context.mainExecutor) {
                if (gen > committedGen) committedGen = gen
                if (wanted && !shown) decor?.invalidate()
            }
            sendOnFrame(vri, t)
        }
        p.invalidate()
    }

    /** Sends [t] merged into [view]'s window's next frame (as [HomeDim] does), else now. */
    private fun withFrame(view: View, t: SurfaceControl.Transaction) {
        val vri = runCatching { getViewRoot.invoke(view) }.getOrNull()
        if (vri == null) {
            t.apply()
            t.close()
            return
        }
        sendOnFrame(vri, t)
    }

    private fun sendOnFrame(vri: Any, t: SurfaceControl.Transaction) {
        val callback = java.lang.reflect.Proxy.newProxyInstance(frameCallbackClass.classLoader, arrayOf(frameCallbackClass)) { proxy, m, args ->
            when (m.name) {
                "onFrameDraw" -> {
                    mergeWithNext.invoke(vri, t, args!!.last() as Long)
                    null
                }
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.get(0)
                "toString" -> "NothingKit home layer frame"
                else -> null
            }
        }
        registerRtFrame.invoke(vri, callback)
    }

    private val vriClass by lazy { Class.forName("android.view.ViewRootImpl") }
    private val frameCallbackClass by lazy { Class.forName("android.graphics.HardwareRenderer\$FrameDrawingCallback") }
    private val getViewRoot by lazy { View::class.java.getDeclaredMethod("getViewRootImpl").apply { isAccessible = true } }
    private val registerRtFrame by lazy { vriClass.getDeclaredMethod("registerRtFrameCallback", frameCallbackClass).apply { isAccessible = true } }
    private val mergeWithNext by lazy {
        vriClass.getDeclaredMethod("mergeWithNextTransaction", SurfaceControl.Transaction::class.java, Long::class.javaPrimitiveType).apply { isAccessible = true }
    }

    /** The layer for the launcher window, its size. */
    private fun obtain(d: View): Boolean {
        val w = d.width
        val h = d.height
        if (w <= 0 || h <= 0 || !d.isAttachedToWindow) return false
        if (host != null && (token !== d.windowToken || surface?.isValid != true)) dropHost("dropped")
        host?.let {
            if (width != w || height != h) {
                it.relayout(w, h)
                width = w
                height = h
            }
            return true
        }
        val context = d.context
        val display = context.display ?: return false
        val t0 = android.os.SystemClock.uptimeNanos()
        val newHost = SurfaceControlViewHost(context, display, d.windowToken)
        val newProxy = Proxy(context)
        val lp = WindowManager.LayoutParams(
            w, h, WindowManager.LayoutParams.TYPE_APPLICATION,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply { title = "NothingKit home layer" }
        runCatching {
            val f = WindowManager.LayoutParams::class.java.getField("inputFeatures")
            f.setInt(lp, f.getInt(lp) or (1 shl 1)) // INPUT_FEATURE_NO_INPUT_CHANNEL
        }
        runCatching {
            SurfaceControlViewHost::class.java.getMethod("setView", View::class.java, WindowManager.LayoutParams::class.java)
                .invoke(newHost, newProxy, lp)
        }.getOrElse { newHost.setView(newProxy, w, h) }
        val sc = newHost.surfacePackage?.surfaceControl ?: run {
            newHost.release()
            return false
        }
        SurfaceControl.Transaction().use { t ->
            t.setVisibility(sc, false)
            LauncherBlurGate.dimBase()?.first?.let { base ->
                t.reparent(sc, base)
                t.setLayer(sc, -2)
                placedBase = base
                placedCarrier = base
            }
            t.apply()
        }
        sentShown = false
        host = newHost
        surface = sc
        proxy = newProxy
        token = d.windowToken
        width = w
        height = h
        val ms = (android.os.SystemClock.uptimeNanos() - t0) / 1e6
        ctx.log("Home layer: created ${w}x$h in ${"%.1f".format(ms)} ms")
        LauncherTrace.write("H layer created ${"%.1f".format(ms)}ms")
        return true
    }

    private fun dropHost(why: String) {
        val current = host ?: return
        ctx.log("Home layer: layer $why")
        LauncherTrace.write("H layer $why")
        surface?.takeIf { it.isValid }?.let { sc -> runCatching { SurfaceControl.Transaction().use { it.reparent(sc, null).apply() } } }
        runCatching { current.release() }
        host = null
        surface = null
        proxy = null
        placedBase = null
        placedCarrier = null
        drawnGen = 0
        committedGen = -1
        sentShown = false
        lastScale = Float.NaN
        lastAlpha = Float.NaN
        lastPx = Float.NaN
        lastPy = Float.NaN
    }

    private class Proxy(context: android.content.Context) : View(context) {
        init {
            setWillNotDraw(false)
        }

        override fun onDraw(canvas: Canvas) {
            forEachDrawn(width) { v, x, y -> draw(canvas, v, x, y) }
        }

        private fun draw(canvas: Canvas, v: View, x: Float, y: Float) {
            val count = canvas.save()
            canvas.translate(x - v.scrollX, y - v.scrollY)
            try {
                v.draw(canvas)
            } finally {
                canvas.restoreToCount(count)
            }
        }
    }
}
