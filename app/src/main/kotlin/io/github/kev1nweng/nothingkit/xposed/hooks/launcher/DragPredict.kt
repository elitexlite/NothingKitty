package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.view.MotionEvent
import android.view.VelocityTracker
import io.github.kev1nweng.nothingkit.director.DragAhead
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.ref.WeakReference

/**
 * The drag runs ahead of the finger (docs/gesture-start.md §4.6, F13–F15). The dragged window
 * shows the finger as of ≈30 ms ago, and that pipeline is SurfaceFlinger's (the native launcher
 * measures the same); applying the window's transaction outside the launcher's frame would gain
 * nothing and put the window ahead of the home screen and the cards. So the gesture's
 * displacement goes [DragAhead.AHEAD_MS] ahead along the finger's velocity (the consumer's own
 * `VelocityTracker`, computed for every move), and window, cards and home screen follow it
 * together. The touch stream, the pause detector, the release velocity and the verdict read the
 * real finger. A held finger sends no events: the frame driver ([frame], [DirectorDrive]) decays
 * a stale prediction. Only while the drive runs, which owns that clock; trace flag `5` switches
 * it off.
 */
internal object DragPredict {
    private var consumer: WeakReference<Any>? = null
    private lateinit var tracker: java.lang.reflect.Field
    private lateinit var pointer: java.lang.reflect.Field
    private lateinit var navBar: java.lang.reflect.Field
    private lateinit var update: java.lang.reflect.Method

    // The last displacement given, for the decay. Main thread.
    private var handler: WeakReference<Any>? = null
    private var lastRaw = 0f
    private var lastAhead = 0.0
    private var shownAhead = 0.0
    private var lastEventNanos = 0L
    private var dragging = false

    /** Trace flag `L` (the latency probe): every prediction and decay step is logged. */
    private var logged = false

    /** A prediction stands and may still have to decay. */
    val busy: Boolean get() = dragging && shownAhead != 0.0

    fun install(ctx: HookContext) {
        if (LauncherTrace.has('5')) return
        logged = LauncherTrace.has('L')
        val consumerClass = ctx.findClass("com.android.quickstep.inputconsumers.OtherActivityInputConsumer")
        tracker = consumerClass.getDeclaredField("mVelocityTracker").apply { isAccessible = true }
        pointer = consumerClass.getDeclaredField("mActivePointerId").apply { isAccessible = true }
        navBar = consumerClass.getDeclaredField("mNavBarPosition").apply { isAccessible = true }
        ctx.module.hook(consumerClass.getDeclaredMethod("onMotionEvent", MotionEvent::class.java)).intercept { chain ->
            val ev = chain.getArg(0) as? MotionEvent
            val action = ev?.actionMasked
            val track = action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP
            if (ev != null) {
                lastEventNanos = ev.eventTimeNanos
                dragging = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE
            }
            if (track) consumer = WeakReference(chain.thisObject)
            try {
                chain.proceed()
            } finally {
                if (track) consumer = null
            }
        }
        val handlerClass = ctx.findClass("com.android.quickstep.AbsSwipeUpHandler")
        update = handlerClass.getDeclaredMethod("updateDisplacement", Float::class.javaPrimitiveType)
        ctx.module.hook(update).intercept { chain ->
            val c = consumer?.get() ?: return@intercept chain.proceed()
            handler = WeakReference(chain.thisObject)
            lastRaw = chain.getArg(0) as Float
            val ahead = if (!DirectorDrive.isOn() || !DirectorShadow.swipe.active) 0.0 else runCatching {
                val vt = tracker.get(c) as VelocityTracker
                // The consumer computed it for this event (px/ms), on the displacement's axis
                // as `getDisplacement` takes it: y, or x with the navigation bar on a side.
                val id = pointer.getInt(c)
                val nav = navBar.get(c)
                val v = when {
                    nav.javaClass.getMethod("isRightEdge").invoke(nav) == true -> vt.getXVelocity(id)
                    nav.javaClass.getMethod("isLeftEdge").invoke(nav) == true -> -vt.getXVelocity(id)
                    else -> vt.getYVelocity(id)
                }
                DragAhead.ahead(v.toDouble())
            }.getOrDefault(0.0)
            lastAhead = ahead
            shownAhead = ahead
            if (ahead == 0.0) return@intercept chain.proceed()
            if (logged) LauncherTrace.write("L predict ${"%.1f".format(ahead)}")
            if (dragging) DirectorDrive.wake()
            val args = chain.args.toTypedArray()
            args[0] = lastRaw + ahead.toFloat()
            chain.proceed(args)
        }
        ctx.log("Drag prediction on (${DragAhead.AHEAD_MS} ms ahead)")
    }

    /** Each drive frame: a prediction no event renewed decays toward the finger. */
    fun frame(frameNanos: Long) {
        if (!busy) return
        val h = handler?.get() ?: return
        val a = DragAhead.decayed(lastAhead, (frameNanos - lastEventNanos) / 1e6)
        if (a == shownAhead) return
        shownAhead = a
        if (logged) LauncherTrace.write("L decay ${"%.1f".format(a)}")
        runCatching { update.invoke(h, lastRaw + a.toFloat()) }
    }
}
