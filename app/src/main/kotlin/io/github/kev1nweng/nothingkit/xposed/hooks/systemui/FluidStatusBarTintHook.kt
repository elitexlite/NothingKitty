package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.shared.StatusBarCoverContract
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * The status bar's icon tint under the launcher's moving windows.
 *
 * AOSP tints when WindowManager reports the top window's appearance: at a launch's start (plus
 * the launcher's delay; the app's dark icons then stood over the blurred home screen ≈150 ms
 * before its window reached the bar) or when a transition finishes (a close reversed onto the
 * app kept the home screen's tint ≈300 ms after the window covered the bar again). The launcher
 * now says when an app window starts / stops covering the bar ([StatusBarCoverContract], sent
 * only on a change); while it does (until its windows rest), every tint the status bar's
 * `LightBarTransitionsController` would play (`setIconsDark`, the deferred `animateIconTint` of
 * `appTransitionStarting`) is held and remembered, and the tint goes to the covering app's or
 * the launcher's own, as each last asked for (the light-status-bar bit of its appearance in
 * `CommandQueue.onSystemBarAttributesChanged`, which names the package), over [FADE_MS] from the
 * crossing frame; a reversal fades back from where it is. When the plan ends (the launcher's
 * windows rest) the status bar's own latest decision is played. Outside a plan,
 * a launch's delayed tint (`appTransitionStarting` with a start in the future) lasts [TINT_MS].
 */
object FluidStatusBarTintHook : Hook {
    override val feature = Features.LAUNCHER_FLUID_WINDOW
    override val targets = setOf(Packages.SYSTEM_UI)

    private const val TINT_MS = 280L
    private const val MIN_DELAY_MS = 20L
    private const val FADE_MS = 200L
    private const val MIN_FADE_MS = 80L

    /** Dark intensity (1 = dark icons) each package last asked for, from its own appearance. */
    private val tintOf = java.util.concurrent.ConcurrentHashMap<String, Float>()
    @Volatile private var lastApp: String? = null
    private const val APPEARANCE_LIGHT_STATUS_BARS = 8

    private var status: Any? = null
    private var inStatus = false
    private var ours = false

    private var planning = false
    private var held: Float? = null
    private var heldAt = 0L

    private lateinit var animate: java.lang.reflect.Method
    private lateinit var nextField: java.lang.reflect.Field
    private var registered = false
    private var launcherUid = -1

    override fun install(ctx: HookContext) {
        val controller = ctx.findClass("com.android.systemui.statusbar.phone.LightBarTransitionsController")
        val starting = controller.declaredMethods.single { it.name == "appTransitionStarting" && it.parameterCount == 4 }
        ctx.module.hook(starting).intercept { chain ->
            val start = chain.getArg(1) as Long
            if (start - SystemClock.uptimeMillis() > MIN_DELAY_MS && (chain.getArg(2) as Long) < TINT_MS) {
                val args = chain.args.toTypedArray()
                args[2] = TINT_MS
                chain.proceed(args)
            } else {
                chain.proceed()
            }
        }

        animate = controller.getDeclaredMethod("animateIconTint", Float::class.javaPrimitiveType, Long::class.javaPrimitiveType, Long::class.javaPrimitiveType)
            .apply { isAccessible = true }
        nextField = controller.getDeclaredField("mNextDarkIntensity").apply { isAccessible = true }
        val contextField = controller.getDeclaredField("mContext").apply { isAccessible = true }

        // Which package each appearance is for (a binder thread; the tint follows on the main thread).
        val queue = ctx.findClass("com.android.systemui.statusbar.CommandQueue")
        val attrs = queue.declaredMethods.first { it.name == "onSystemBarAttributesChanged" && it.parameterTypes.contains(String::class.java) }
        val pkgIndex = attrs.parameterTypes.indexOf(String::class.java)
        // (displayId, appearance, regions, …): read here, with its package. Paired later with the
        // tint the status bar decided, a report that overtook it filed the tint under the wrong app.
        ctx.module.hook(attrs).intercept { chain ->
            val pkg = chain.getArg(pkgIndex) as? String
            val appearance = chain.getArg(1) as? Int
            if (pkg != null && appearance != null && pkg != Packages.SYSTEM_UI) {
                tintOf[pkg] = if (appearance and APPEARANCE_LIGHT_STATUS_BARS != 0) 1f else 0f
                if (pkg != Packages.NOTHING_LAUNCHER) lastApp = pkg
            }
            chain.proceed()
        }

        // The status bar's controller is the one LightBarControllerImpl.updateStatus tints.
        val impl = ctx.findClass("com.android.systemui.statusbar.phone.LightBarControllerImpl")
        val update = impl.declaredMethods.first { it.name == "updateStatus" }
        ctx.module.hook(update).intercept { chain ->
            inStatus = true
            try { chain.proceed() } finally { inStatus = false }
        }

        ctx.module.hook(controller.getMethod("setIconsDark", Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)).intercept { chain ->
            if (inStatus) {
                status = chain.thisObject
                if (!registered) runCatching { register(contextField.get(chain.thisObject) as Context) }
                    .onFailure { ctx.logError("Status bar tint: cover receiver unavailable", it) }
                val dark = if (chain.getArg(0) as Boolean) 1f else 0f
                if (planning) {
                    hold(dark)
                    return@intercept null
                }
            }
            chain.proceed()
        }
        ctx.module.hook(animate).intercept { chain ->
            if (!ours && planning && chain.thisObject === status) {
                hold(chain.getArg(0) as Float)
                return@intercept null
            }
            chain.proceed()
        }
    }

    private fun hold(dark: Float) {
        held = dark
        heldAt = SystemClock.uptimeMillis()
    }

    private fun register(context: Context) {
        registered = true
        launcherUid = runCatching { context.packageManager.getPackageUid(Packages.NOTHING_LAUNCHER, 0) }.getOrDefault(-1)
        context.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                if (sentFromUid != launcherUid) return
                runCatching {
                    onCover(
                        intent.getBooleanExtra(StatusBarCoverContract.EXTRA_COVER, false),
                        intent.getLongExtra(StatusBarCoverContract.EXTRA_AT, SystemClock.uptimeMillis()),
                        intent.getBooleanExtra(StatusBarCoverContract.EXTRA_END, false),
                    )
                }
            }
        }, IntentFilter(StatusBarCoverContract.ACTION_COVER), Context.RECEIVER_EXPORTED)
    }

    private fun onCover(cover: Boolean, at: Long, end: Boolean) {
        val ctl = status ?: return
        if (end) {
            planning = false
            val truth = held
            held = null
            // The windows rest: the status bar's own latest decision is the truth, whenever it
            // came (held back only for its timing; dropped, a wrong guess stayed until the next
            // appearance change). A newer top window reports again and plays as usual.
            if (truth != null) play(ctl, truth, FADE_MS)
            return
        }
        planning = true
        val pkg = if (cover) lastApp else Packages.NOTHING_LAUNCHER
        val target = pkg?.let { tintOf[it] } ?: (if (cover) held else null) ?: return
        val left = FADE_MS - (SystemClock.uptimeMillis() - at)
        play(ctl, target, left.coerceAtLeast(MIN_FADE_MS))
    }

    private fun play(ctl: Any, dark: Float, ms: Long) {
        if (nextField.getFloat(ctl) == dark) return
        ours = true
        try { animate.invoke(ctl, dark, 0L, ms) } finally { ours = false }
    }
}
