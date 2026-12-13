package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.os.IBinder
import android.os.UserHandle
import android.view.View
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * The app being swiped up is in the air, so its home screen icon stays hidden under it, as on iOS:
 * [HomePeek] shows the home screen from the gesture's start, and with it the closing app's own
 * icon in its slot, while Nothing hides it only at a release home (when the floating icon takes
 * it). Found as the release finds it (`Launcher.getFirstHomeElementForAppClose` with the running
 * task's package, user and launch cookies), hidden with `BubbleTextView.setIconVisible(false)`
 * (the label stays, as Nothing's floating icon leaves it), and held hidden until the gesture
 * gives it back (anyone else showing it meanwhile is turned around).
 *
 * Released home it is shown again just before the release builds its animation: the floating
 * icon hides it again in that same call, so no frame draws it, and if no floating icon is made
 * (no slot found, a widget) it is simply back. Released elsewhere it fades back in over
 * [FADE_MS] ([HomePeek]'s stop: the home layer keeps the icons on screen in overview, where it
 * popped in at once), through its icon drawable's alpha. Folders keep their icon: an app inside one closes into the
 * folder. Main thread.
 */
internal object ClosingIconHide {
    private lateinit var ctx: HookContext
    private var ready = false
    private lateinit var gestureState: Field
    private lateinit var getRunningTask: Method
    private lateinit var runningTaskInfo: Method
    private lateinit var packageName: Method
    private lateinit var fromCookies: Method
    private lateinit var firstForClose: Method
    private lateinit var folderOpen: Method
    private lateinit var bubble: Class<*>
    private lateinit var setIconVisible: Method

    /** The icon hidden for the running gesture. */
    private var hidden: View? = null

    private const val FADE_MS = 250L
    private var fade: android.animation.ValueAnimator? = null
    private val getIcon by lazy { bubble.getMethod("getIcon") }

    /**
     * Ends a fade-in at once: the animator's end listener (run synchronously by `cancel`) puts its
     * drawable back at full alpha.
     */
    private fun endFade() {
        val a = fade ?: return
        fade = null
        a.cancel()
    }

    fun install(ctx: HookContext) {
        this.ctx = ctx
        runCatching {
            gestureState = ctx.findClass("com.android.quickstep.SwipeUpAnimationLogic")
                .getDeclaredField("mGestureState").apply { isAccessible = true }
            val state = ctx.findClass("com.android.quickstep.GestureState")
            getRunningTask = state.getMethod("getRunningTask")
            val cached = ctx.findClass("com.android.quickstep.TopTaskTracker\$CachedTaskInfo")
            runningTaskInfo = cached.getMethod("getRunningTaskInfo")
            packageName = cached.getMethod("getPackageName")
            val stable = ctx.findClass("com.android.launcher3.util.StableViewInfo")
            fromCookies = stable.getMethod("fromLaunchCookies", List::class.java)
            firstForClose = ctx.findClass("com.android.launcher3.Launcher").getMethod(
                "getFirstHomeElementForAppClose", stable, String::class.java, UserHandle::class.java,
            )
            folderOpen = ctx.findClass("com.android.launcher3.folder.Folder").declaredMethods
                .single { it.name == "getOpen" && it.parameterCount == 1 && java.lang.reflect.Modifier.isStatic(it.modifiers) }
            bubble = ctx.findClass("com.android.launcher3.BubbleTextView")
            setIconVisible = bubble.getMethod("setIconVisible", Boolean::class.javaPrimitiveType)
            // Held hidden while the gesture runs: a launch the swipe cut short finishes its
            // floating icon a little later (Nothing's finish waits for SurfaceFlinger's commit),
            // and that finish shows the original icon again, after or before the hide (half the
            // swipes right after a launch had the icon back under the app).
            ctx.module.hook(setIconVisible).intercept { chain ->
                if (chain.thisObject === hidden && chain.getArg(0) == true) {
                    LauncherTrace.log { "closing icon kept hidden" }
                    chain.proceed(arrayOf(false))
                } else {
                    chain.proceed()
                }
            }
            // Its callers there are small static helpers that inline it.
            ctx.findClassOrNull("com.android.launcher3.views.FloatingIconView")
                ?.declaredMethods?.forEach { ctx.deoptimize(it) }
            ready = true
        }.onFailure { ctx.logError("Closing app's icon stays shown under the gesture", it) }
    }

    /** A swipe up from an app started over [launcher]; [handler] is its swipe handler. */
    fun begin(handler: Any?, launcher: Any?) {
        restore()
        endFade()
        if (!ready || handler == null || launcher == null) return
        runCatching {
            // Looking up closes an open folder that doesn't hold the app: leave that to the release.
            if (folderOpen.invoke(null, launcher) != null) return
            val task = getRunningTask.invoke(gestureState.get(handler)) ?: return
            val pkg = packageName.invoke(task) as? String ?: return
            val info = runningTaskInfo.invoke(task) ?: return
            val userId = info.javaClass.getField("userId").getInt(info)
            val user = UserHandle::class.java.getMethod("of", Int::class.javaPrimitiveType).invoke(null, userId) as UserHandle
            @Suppress("UNCHECKED_CAST")
            val cookies = runCatching { info.javaClass.getField("launchCookies").get(info) as? List<IBinder> }
                .getOrNull() ?: emptyList()
            val icon = firstForClose.invoke(launcher, fromCookies.invoke(null, cookies), pkg, user) as? View ?: return
            if (!bubble.isInstance(icon) || !icon.isAttachedToWindow) return
            setIconVisible.invoke(icon, false)
            hidden = icon
            LauncherTrace.log { "closing icon hidden $pkg" }
        }.onFailure { ctx.logError("Closing app's icon not found", it) }
    }

    /** Shows the icon hidden for the gesture again, if any; [fadeIn] over [FADE_MS], else at once. */
    fun restore(fadeIn: Boolean = false) {
        val icon = hidden ?: return
        hidden = null
        runCatching { setIconVisible.invoke(icon, true) }
            .onFailure { ctx.logError("Closing app's icon not shown again", it) }
        LauncherTrace.log { "closing icon restored fade=$fadeIn" }
        if (!fadeIn) return
        runCatching {
            endFade()
            val d = getIcon.invoke(icon) as? android.graphics.drawable.Drawable ?: return
            // A drawable left part-faded by an older build would read as its own target.
            val target = d.alpha.takeIf { it > 0 } ?: 255
            if (target < 255) LauncherTrace.log { "closing icon drawable alpha was $target" }
            d.alpha = 0
            d.invalidateSelf()
            val anim = android.animation.ValueAnimator.ofFloat(0f, 1f)
            fade = anim
            anim.duration = FADE_MS
            anim.addUpdateListener {
                val t = it.animatedValue as Float
                d.alpha = (target * t * t * (3f - 2f * t)).toInt()
                d.invalidateSelf()
                icon.invalidate()
            }
            // Ended or cancelled (a new gesture, another fade), the icon is left whole.
            anim.addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    d.alpha = target
                    d.invalidateSelf()
                    icon.invalidate()
                    if (fade === animation) fade = null
                }
            })
            anim.start()
        }.onFailure { ctx.logError("Closing app's icon fade-in failed", it) }
    }
}
