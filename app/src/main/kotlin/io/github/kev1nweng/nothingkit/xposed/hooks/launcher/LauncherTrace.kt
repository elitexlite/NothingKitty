package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.os.Looper
import android.os.SystemClock
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * Debugging aid, installed only when the system property [PROP] is set as the launcher starts
 * (`setprop debug.nothingkit.trace e`, then restart the launcher; `logcat -s NothingKit | grep
 * TRACE`). Flags: `e` logs every event source of the transition director's hook table
 * (docs/launcher-director.md §2.2) with thread, arguments and time, plus the hooks' own trace
 * lines; `c` counts the per-frame sources; `d` every depth write with its caller; `N` installs no
 * launcher feature hook (the native launcher); `s` runs the transition director in shadow mode
 * ([DirectorShadow], on its own); `m` lets it drive HomeAlpha, the tip and the card gate ([DirectorDrive],
 * M2); `t` with it draws the tip above the one-layer blur ([TipLift]). Without the property
 * nothing is hooked.
 */
internal object LauncherTrace {
    private const val PROP = "debug.nothingkit.trace"

    private lateinit var ctx: HookContext
    var on = false
        private set

    /** Trace lines are written (the property is set); without it the director runs silently. */
    private var verbose = false

    inline fun log(msg: () -> String) {
        if (on) write(msg())
    }

    /** Whether [write] keeps anything (the property is set, or the motion recorder's ring is on). */
    fun writing(): Boolean = ring != null || verbose

    fun write(msg: String) {
        val r = ring
        if (r == null && !verbose) return
        val thread = if (Looper.myLooper() == Looper.getMainLooper()) "" else " @${Thread.currentThread().name}"
        val now = SystemClock.uptimeMillis()
        if (r != null) synchronized(r) {
            if (r.size >= RING_LINES) r.removeFirst()
            r.addLast("$now$thread $msg")
        }
        if (verbose) ctx.log("TRACE ${now % 1000000}$thread $msg")
    }

    /** The motion recorder's memory ([MotionRecorderHook]): the last [RING_LINES] lines, about a minute of use. */
    private const val RING_LINES = 8000
    @Volatile private var ring: ArrayDeque<String>? = null

    /** Lines are produced and kept in memory from now on, whether or not the property is set. */
    fun enableRecorder() {
        if (ring == null) ring = ArrayDeque(RING_LINES)
        on = true
    }

    fun snapshot(): List<String> = ring?.let { synchronized(it) { it.toList() } } ?: emptyList()

    /** Flag `N`: no launcher feature hook is installed, only this trace (the native launcher, for shadow runs and baselines). */
    fun native(): Boolean = 'N' in flags()

    /** Whether the trace property carries [flag]. */
    fun has(flag: Char): Boolean = flag in flags()

    private fun flags(): String = runCatching {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java, String::class.java)
            .invoke(null, PROP, "") as String
    }.getOrDefault("")

    private fun short(a: Any?): String = when (a) {
        null -> "null"
        is Boolean, is Number, is Enum<*> -> a.toString()
        is CharSequence -> if (a.length > 60) "${a.subSequence(0, 60)}…" else a.toString()
        is android.graphics.RectF -> a.toShortString()
        is Array<*> -> "${a.javaClass.componentType?.simpleName}[${a.size}]"
        is android.graphics.PointF -> "(${a.x},${a.y})"
        else -> a.javaClass.simpleName.ifEmpty { a.toString().substringAfterLast('.').take(40) }
    }

    private val sigs = HashMap<String, Int>()
    private var lastSigLogged = 0

    fun install(ctx: HookContext) {
        val flags = flags()
        if (flags.isEmpty() || flags == "0") {
            // The transition director by default (plan M5's switch), silent.
            if (LauncherDirector.byDefault) {
                runCatching { DirectorShadow.install(ctx, drive = true) }
                    .onSuccess { ctx.log("Launcher director on") }
                    .onFailure { ctx.logError("Launcher director failed", it) }
                // The tip flies in with the icons' fade-out, drawn above the one layer.
                runCatching { TipLift.install(ctx) }.onFailure { ctx.logError("Tip lift failed", it) }
                // The icons on a layer of their own under the window (docs/home-layer.md §8, M1).
                runCatching { HomeLayer.install(ctx) }.onFailure { ctx.logError("Home layer failed", it) }
            }
            return
        }
        this.ctx = ctx
        verbose = true
        // Shadow mode alone keeps the hooks' own per-frame trace lines off.
        on = flags.any { it != 's' && it != 'N' && it != 'm' && it != 't' && it != 'I' && it != 'i' }
        ctx.log("TRACE on: $flags")
        // `m`: the director drives HomeAlpha, the tip and the card gate (M2), on top of the shadow.
        if ('s' in flags || 'm' in flags || LauncherDirector.byDefault) runCatching { DirectorShadow.install(ctx, drive = 'm' in flags || LauncherDirector.byDefault) }.onFailure { ctx.logError("TRACE shadow", it) }
        // The small-window tip drawn above the one-layer blur: with the director, or `t` (with `m`).
        if ('t' in flags || 'm' in flags || LauncherDirector.byDefault) runCatching { TipLift.install(ctx) }.onFailure { ctx.logError("TRACE tip lift", it) }
        // With the director by default unless `i`; `I` turns it on without the director's default.
        if ('I' in flags || LauncherDirector.byDefault && 'i' !in flags && 'o' !in flags) {
            runCatching { HomeLayer.install(ctx) }.onFailure { ctx.logError("Home layer failed", it) }
        }
        if ('d' in flags) installDepth(ctx)
        if ('b' in flags) installSurfaceWrites(ctx)
        if ('g' in flags) installGenieWrites(ctx)
        if ('L' in flags) runCatching { LatencyProbe.install(ctx) }.onFailure { ctx.logError("TRACE latency probe", it) }
        if ('R' in flags) runCatching { RecentsProbe.install(ctx) }.onFailure { ctx.logError("TRACE recents probe", it) }
        if ('e' in flags) installEvents(ctx)
        if ('c' in flags) installCounters(ctx)
    }

    private fun installEvents(ctx: HookContext) {
        val targets = mapOf(
            "com.android.quickstep.AbsSwipeUpHandler" to setOf(
                "onGestureStarted", "onGestureEnded", "onGestureCancelled", "animateToProgressInternal",
                "onSettledOnEndTarget", "finishCurrentTransitionToHome", "finishCurrentTransitionToRecents",
                "reset", "invalidateHandler", "onRecentsAnimationStart", "onRecentsAnimationCanceled",
                "onRecentsAnimationFinished", "cancelCurrentAnimation", "onConsumerAboutToBeSwitched",
                "cleanUpOnFailedRecentsAnimation",
            ),
            "com.android.quickstep.SwipeUpAnimationLogic" to setOf("getWindowAnimationToHomeInternal"),
            "com.android.quickstep.GestureState" to setOf("setEndTarget"),
            "com.android.quickstep.util.MotionPauseDetector" to setOf(
                "updatePaused", "setOnMotionPauseListener", "clear",
            ),
            "com.nothing.launcher.NTLauncher" to setOf("setTipsViewState", "onIdpChanged"),
            "com.android.quickstep.BaseContainerInterface\$AnimationFactory" to setOf("setRecentsAttachedToAppWindow"),
            "com.android.quickstep.RecentsAnimationController" to setOf("finishController", "finish"),
            "com.android.quickstep.TaskAnimationManager" to setOf(
                "startRecentsAnimation", "finishRunningRecentsAnimation", "onLauncherDestroyed", "cleanUpRecentsAnimation",
            ),
            "com.android.launcher3.Launcher" to setOf("startActivitySafely", "onResume", "onPause", "onStop", "onStart"),
            "com.android.launcher3.uioverrides.QuickstepLauncher" to setOf("onActivityFlagsChanged"),
            "com.android.launcher3.QuickstepTransitionManager" to setOf("getActivityLaunchOptions", "getClosingWindowAnimators"),
            "com.android.quickstep.NTQuickstepTransitionManager" to setOf(
                "getActivityLaunchOptions", "getClosingWindowAnimators", "startOpenAppAnim", "getOpeningWindowSpringAnim",
            ),
            "com.android.launcher3.LauncherAnimationRunner" to setOf("onAnimationStart", "onAnimationCancelled"),
            "com.android.launcher3.LauncherAnimationRunner\$AnimationResult" to setOf("setAnimation"),
            "com.android.quickstep.LauncherBackAnimationController" to setOf(
                "tryStartBackAnimation", "startTransition", "onCancelFinished", "finishAnimation",
            ),
            "com.android.launcher3.statemanager.StateManager" to setOf(
                "onStateTransitionStart", "onStateTransitionEnd", "createAtomicAnimation", "goToStateAnimated",
            ),
            "com.android.launcher3.touch.AbstractStateChangeTouchController" to setOf("onDragStart", "onDragEnd"),
            "com.android.launcher3.uioverrides.touchcontrollers.NoButtonQuickSwitchTouchController" to
                setOf("onDragStart", "onDragEnd"),
            "com.android.quickstep.util.RectFSpringAnim" to setOf("start", "end", "cancel", "reverseToOpen"),
            "com.android.quickstep.utils.TransitionSmoothHelper" to setOf(
                "buildStartTransaction", "buildFinishTransaction", "putData", "removeData", "clear",
            ),
            "com.android.quickstep.BaseActivityInterface\$DefaultAnimationFactory" to setOf("onAttachedToWindowStateUpdated"),
            "com.android.quickstep.InputConsumerUtils" to setOf("newConsumer"),
            "com.android.quickstep.TouchInteractionService" to setOf("newConsumer", "onConsumerInactive"),
        )
        for ((cls, names) in targets) {
            val c = ctx.findClassOrNull(cls) ?: run { ctx.log("TRACE no $cls"); continue }
            val found = c.declaredMethods.filter { it.name in names && !it.isBridge && !it.isSynthetic }
            (names - found.map { it.name }.toSet()).forEach { ctx.log("TRACE no ${c.simpleName}.$it") }
            found.forEach { m ->
                runCatching {
                    ctx.module.hook(m).intercept { chain ->
                        val t0 = android.os.SystemClock.uptimeMillis()
                        val r = chain.proceed()
                        val dt = android.os.SystemClock.uptimeMillis() - t0
                        val args = chain.args.joinToString(",") { short(it) }
                        log { "${c.simpleName}.${m.name}($args)${if (r != null) " -> ${short(r)}" else ""}${if (dt > 4) " [${dt}ms]" else ""}" }
                        r
                    }
                    runCatching { ctx.deoptimize(m) }
                }.onFailure { ctx.log("TRACE hook failed ${c.simpleName}.${m.name}: $it") }
            }
        }
    }

    /**
     * Per-frame sources are only counted (flag `c`), reported once a second: how often each is
     * reached tells whether background dexopt inlined it into its callers.
     */
    private fun installCounters(ctx: HookContext) {
        val targets = mapOf(
            "com.android.quickstep.util.SurfaceTransaction" to setOf("forSurface"),
            "com.android.quickstep.util.TaskViewSimulator" to setOf("onBuildTargetParams", "apply"),
            "com.android.quickstep.util.TransformParams" to setOf("createSurfaceParams", "applySurfaceParams"),
            "com.android.quickstep.SwipeUpAnimationLogic" to setOf("updateDisplacement"),
            "com.android.quickstep.AbsSwipeUpHandler" to setOf(
                "updateDisplacement", "applyScrollAndTransform", "onCurrentShiftUpdated",
            ),
            "com.android.quickstep.util.RectFSpringAnim" to setOf("onUpdate"),
            "com.android.quickstep.GestureState" to setOf("getEndTarget"),
        )
        val names = ArrayList<String>()
        val counts = ArrayList<IntArray>()
        var last = 0L
        for ((cls, wanted) in targets) {
            val c = ctx.findClassOrNull(cls) ?: run { ctx.log("TRACE no $cls"); continue }
            val found = c.declaredMethods.filter { it.name in wanted && !it.isBridge && !it.isSynthetic }
            (wanted - found.map { it.name }.toSet()).forEach { ctx.log("TRACE no counter ${c.simpleName}.$it") }
            found.groupBy { it.name }.forEach { (name, overloads) ->
                val slot = IntArray(1)
                names += "${c.simpleName}.$name"
                counts += slot
                overloads.forEach { m ->
                    runCatching {
                        ctx.module.hook(m).intercept { chain ->
                            slot[0]++
                            val now = SystemClock.uptimeMillis()
                            if (now - last > 1000 && Looper.myLooper() == Looper.getMainLooper()) {
                                last = now
                                val line = names.indices.filter { counts[it][0] > 0 }
                                    .joinToString(" ") { "${names[it]}×${counts[it][0]}" }
                                counts.forEach { it[0] = 0 }
                                write("counts: $line")
                            }
                            chain.proceed()
                        }
                    }.onFailure { ctx.log("TRACE hook failed ${c.simpleName}.$name: $it") }
                }
            }
        }
    }

    /** Flag `b`: every blur radius, alpha and visibility the launcher puts in a transaction, by surface. */
    private fun installSurfaceWrites(ctx: HookContext) {
        runCatching {
            val t = android.view.SurfaceControl.Transaction::class.java
            val sc = android.view.SurfaceControl::class.java
            fun name(o: Any?): String = o?.toString()?.substringAfter("Surface(name=")?.substringBefore(")/@")?.take(48) ?: "null"
            for ((m, tag) in listOf(
                t.getMethod("setBackgroundBlurRadius", sc, Int::class.javaPrimitiveType) to "blur",
                t.getMethod("setAlpha", sc, Float::class.javaPrimitiveType) to "alpha",
                t.getMethod("setVisibility", sc, Boolean::class.javaPrimitiveType) to "vis",
            )) {
                ctx.module.hook(m).intercept { chain ->
                    log { "SF $tag ${chain.getArg(1)} ${name(chain.getArg(0))} t@${System.identityHashCode(chain.thisObject)}" }
                    chain.proceed()
                }
            }
            // Blur regions (BackgroundBlurDrawable: radius, alpha, l, t, r, b, …) below 2300 px:
            // the hotseat's frosted search box, per surface.
            runCatching {
                val m = t.getDeclaredMethod("setBlurRegions", sc, Array<FloatArray>::class.java)
                ctx.module.hook(m).intercept { chain ->
                    @Suppress("UNCHECKED_CAST")
                    val regions = chain.getArg(1) as? Array<FloatArray>
                    val low = regions?.filter { it.size >= 6 && it[3] > 2300f }.orEmpty()
                    if (low.isNotEmpty() || regions.isNullOrEmpty()) log {
                        "SF regions ${name(chain.getArg(0))} n=${regions?.size ?: 0} " +
                            low.joinToString(" ") { "[r${it[0].toInt()} a${"%.2f".format(it[1])} ${it[2].toInt()},${it[3].toInt()},${it[4].toInt()},${it[5].toInt()}]" }
                    }
                    chain.proceed()
                }
            }.onFailure { ctx.logError("TRACE blur regions", it) }
            val apply = t.getMethod("apply")
            ctx.module.hook(apply).intercept { chain ->
                log { "SF apply t@${System.identityHashCode(chain.thisObject)}" }
                chain.proceed()
            }
        }.onFailure { ctx.logError("TRACE surface writes", it) }
    }

    /** Flag `g`: every stretch (genie), matrix, crop and corner radius the launcher puts on a task / leash / icon layer. */
    private fun installGenieWrites(ctx: HookContext) {
        runCatching {
            val t = android.view.SurfaceControl.Transaction::class.java
            val sc = android.view.SurfaceControl::class.java
            val f = Float::class.javaPrimitiveType
            fun name(o: Any?): String? = o?.toString()?.substringAfter("Surface(name=")?.substringBefore(")/@")
                ?.takeIf { "Task=" in it || "leash" in it || "icon layer" in it }?.take(40)
            // Who releases a task's handle (a gesture handed a released one moves nothing).
            ctx.module.hook(sc.getDeclaredMethod("release")).intercept { chain ->
                val n = chain.thisObject?.toString()?.substringAfter("Surface(name=")?.substringBefore(")/@")
                if (n != null && "Task=" in n) {
                    val st = Throwable().stackTrace.drop(1).filter { !it.className.startsWith("io.github.libxposed") && !it.className.startsWith("org.lsposed") && "LSPHooker" !in it.className }
                        .drop(4).take(16).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}" }
                    log { "GW release ${n.take(40)} id@${System.identityHashCode(chain.thisObject)} by $st" }
                }
                chain.proceed()
            }
            val stretch = t.getDeclaredMethod("setStretchEffect", sc, *Array(10) { f })
            ctx.module.hook(stretch).intercept { chain ->
                name(chain.getArg(0))?.let { n ->
                    val a = chain.args
                    val kind = if (a[3] == 0f && a[5] == 1f && a[6] == 1f) "clear" else if ((a[5] as Float) < 0f) "genie" else "stretch"
                    log { "GW $kind $n maxX ${a[5]} rect ${a[7]} ${a[8]} ${a[9]} ${a[10]} t@${System.identityHashCode(chain.thisObject)}" }
                }
                chain.proceed()
            }
            ctx.module.hook(t.getMethod("setMatrix", sc, f, f, f, f)).intercept { chain ->
                name(chain.getArg(0))?.let { n -> log { "GW matrix $n ${chain.getArg(1)} ${chain.getArg(4)} t@${System.identityHashCode(chain.thisObject)}" } }
                chain.proceed()
            }
            ctx.module.hook(t.getMethod("setPosition", sc, f, f)).intercept { chain ->
                name(chain.getArg(0))?.let { n -> log { "GW pos $n ${chain.getArg(1)} ${chain.getArg(2)} t@${System.identityHashCode(chain.thisObject)}" } }
                chain.proceed()
            }
            ctx.module.hook(t.getMethod("setAlpha", sc, f)).intercept { chain ->
                name(chain.getArg(0))?.let { n -> log { "GW alpha $n ${chain.getArg(1)} t@${System.identityHashCode(chain.thisObject)}" } }
                chain.proceed()
            }
            ctx.module.hook(t.getMethod("setCornerRadius", sc, f)).intercept { chain ->
                name(chain.getArg(0))?.let { n -> log { "GW corner $n ${chain.getArg(1)} t@${System.identityHashCode(chain.thisObject)}" } }
                chain.proceed()
            }
            ctx.module.hook(t.getMethod("setWindowCrop", sc, android.graphics.Rect::class.java)).intercept { chain ->
                name(chain.getArg(0))?.let { n -> log { "GW crop $n ${chain.getArg(1)} t@${System.identityHashCode(chain.thisObject)}" } }
                chain.proceed()
            }
        }.onFailure { ctx.logError("TRACE genie writes", it) }
    }

    private fun installDepth(ctx: HookContext) {
        runCatching {
            val depth = ctx.findClass("com.android.quickstep.util.BaseDepthControllerImpl")
            val m = depth.getDeclaredMethod("setDepth", Float::class.javaPrimitiveType)
            ctx.module.hook(m).intercept { chain ->
                val st = Throwable().stackTrace
                val frames = st.map { "${it.className.substringAfterLast('.')}.${it.methodName}" }
                    .filter { !it.startsWith("LSP") && !it.contains("Hooker") && !it.startsWith("Method.") && !it.startsWith("LauncherTrace") }
                val sig = frames.take(14).joinToString("<")
                val id = sigs.getOrPut(sig) { sigs.size + 1 }
                if (id > lastSigLogged) { lastSigLogged = id; log { "depthsig#$id $sig" } }
                log { "depth ${chain.getArg(0)} sig#$id" }
                chain.proceed()
            }
            runCatching { ctx.deoptimize(m) }
        }.onFailure { ctx.logError("TRACE depth", it) }
    }
}
