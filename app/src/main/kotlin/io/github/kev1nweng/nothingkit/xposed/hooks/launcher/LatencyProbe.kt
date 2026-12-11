package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.view.Choreographer
import android.view.MotionEvent
import android.view.SurfaceControl
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * Debug (trace flag `L`, also with `N`): how far the dragged window lags the finger, per frame.
 * `L ev` lines: each touch event the gesture consumer gets (event time, its batched history);
 * `L build`: each frame's window transform built from the newest event (its age, the frame's
 * vsync age); `L commit`: when SurfaceFlinger latched that frame's transaction.
 */
internal object LatencyProbe {
    private var lastEvent = 0L
    private var lastY = 0f
    private var lastBuild = 0L
    private var seq = 0

    fun install(ctx: HookContext) {
        val consumer = ctx.findClass("com.android.quickstep.inputconsumers.OtherActivityInputConsumer")
        ctx.module.hook(consumer.getDeclaredMethod("onMotionEvent", MotionEvent::class.java)).intercept { chain ->
            runCatching {
                val ev = chain.getArg(0) as MotionEvent
                lastEvent = ev.eventTimeNanos
                lastY = ev.rawY
                val now = System.nanoTime()
                LauncherTrace.write("L ev ${ev.actionMasked} y ${ev.rawY.toInt()} age ${"%.1f".format((now - ev.eventTimeNanos) / 1e6)} hist ${ev.historySize}")
            }
            chain.proceed()
        }
        val simulator = ctx.findClass("com.android.quickstep.util.TaskViewSimulator")
        val build = simulator.declaredMethods.single { it.name == "onBuildTargetParams" }
        val properties = ctx.findClass("com.android.quickstep.util.SurfaceTransaction\$SurfaceProperties")
        val outer = properties.getDeclaredField("this\$0").apply { isAccessible = true }
        val txField = ctx.findClass("com.android.quickstep.util.SurfaceTransaction").getDeclaredField("mTransaction").apply { isAccessible = true }
        val propsArg = build.parameterTypes.indexOfFirst { properties.isAssignableFrom(it) }
        ctx.module.hook(build).intercept { chain ->
            runCatching {
                val now = System.nanoTime()
                if (now - lastBuild > 2_000_000L) {
                    lastBuild = now
                    val frame = runCatching { Choreographer::class.java.getMethod("getFrameTimeNanos").invoke(Choreographer.getInstance()) as Long }.getOrDefault(0L)
                    val n = ++seq
                    LauncherTrace.write(
                        "L build $n evAge ${"%.1f".format((now - lastEvent) / 1e6)} vsyncAge ${if (frame > 0) "%.1f".format((now - frame) / 1e6) else "-"} y ${lastY.toInt()}",
                    )
                    (txField.get(outer.get(chain.getArg(propsArg))) as SurfaceControl.Transaction)
                        .addTransactionCommittedListener({ it.run() }) {
                            LauncherTrace.write("L commit $n ${"%.1f".format((System.nanoTime() - now) / 1e6)}")
                        }
                }
            }
            chain.proceed()
        }
        ctx.log("Latency probe on")
    }
}
