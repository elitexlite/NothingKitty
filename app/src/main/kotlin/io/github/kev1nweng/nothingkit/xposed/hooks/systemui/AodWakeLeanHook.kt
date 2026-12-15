package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import android.view.SurfaceControl
import android.view.View
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * Work Nothing's SystemUI does on its main thread in the first ≈100 ms of a wake from AOD, where
 * every millisecond is a frame of the wake animation (the main thread is fully busy there):
 *
 * - `AODClockCoverController.destroySurface`: the AOD clock cover is a CPU-drawn black buffer the
 *   size of the long edge × the space above the fingerprint sensor. Destroyed at wake, its
 *   `Surface.release()` / `BLASTBufferQueue.destroy()` free that buffer synchronously (≈0.6 ms,
 *   up to 8 ms in the kernel freeing it). The layer is still removed at once; the buffers are
 *   freed on a background thread.
 * - `NTDepthEffectContainer.setAlpha` (depth-effect wallpaper) formats a debug message with
 *   `Debug.getCallers(5)` (a full stack trace) on every alpha change, i.e. on every step of the
 *   AOD → lockscreen transition, whether or not the message is logged: ≈1.7 ms per wake. The
 *   view's own `View.setAlpha` is called instead.
 * - `Looper.isLooperClearsThreadInterruptedEnabled`, asked by `Looper.loopOnce` after every message
 *   (Android 17), is a full `CompatChanges.isChangeEnabled`: a `getuid` syscall, the change
 *   reporter's `Log.isLoggable` and a synchronized set insert: ≈2.4 ms of a wake's first 150 ms,
 *   and the same share of every busy moment. The report (made once already) is taken off it.
 * - `NTStatusIconShowHideController.ntAuditBlankReservations`, run from every layout of a status
 *   icon container, audits every controller's slots and formats a probe snapshot string (debug
 *   diagnostics read only by dumps): ≈0.7 ms in the wake's first layout. Skipped.
 */
object AodWakeLeanHook : Hook {
    override val feature = Features.AOD_WAKE_LEAN

    private val releaser by lazy {
        Handler(HandlerThread("NothingKit-AodCoverRelease").apply { start() }.looper)
    }

    override fun install(ctx: HookContext) {
        hookCoverRelease(ctx)
        hookDepthEffectAlpha(ctx)
        hookLooperCompat(ctx)
        hookStatusIconAudit(ctx)
    }

    /**
     * The check's cost is the change reporter's, not the answer: SystemUI's `AppCompatCallbacks` lists
     * the Looper change as loggable (or logs every check to statsd), so each check also takes the
     * uid, asks `Log.isLoggable` and inserts into a synchronized set to dedupe a report already made.
     * Hooking the check costs as much again (Vector's callback per message), so the reporter is
     * taken off it once instead: the answer still comes from the same lists and target SDK.
     */
    // Runs in SystemUI, where the framework lifts the hidden-API checks for the module.
    @android.annotation.SuppressLint("BlockedPrivateApi")
    private fun hookLooperCompat(ctx: HookContext) {
        runCatching {
            val compat = Class.forName("android.compat.Compatibility")
            val callbacks = compat.getDeclaredField("sCallbacks").apply { isAccessible = true }.get(null)
                ?: error("no compat callbacks")
            val cls = callbacks.javaClass
            if (cls.name != "android.app.AppCompatCallbacks") error("compat callbacks are ${cls.name}")
            val changeId = Looper::class.java.getDeclaredField("LOOPER_CLEARS_THREAD_INTERRUPTED")
                .apply { isAccessible = true }.getLong(null)
            val statsd = cls.getDeclaredField("mLogChangeChecksToStatsD").apply { isAccessible = true }
            val loggable = cls.getDeclaredField("mLoggableChanges").apply { isAccessible = true }
            val wasStatsd = statsd.getBoolean(callbacks)
            val list = loggable.get(callbacks) as LongArray?
            val listed = list != null && java.util.Arrays.binarySearch(list, changeId) >= 0
            if (wasStatsd) statsd.setBoolean(callbacks, false)
            if (listed) loggable.set(callbacks, list!!.filter { it != changeId }.toLongArray())
            ctx.log("Looper compat check unreported (statsd per check: $wasStatsd, listed loggable: $listed)")
        }.onFailure { ctx.logError("Looper compat check stays reported", it) }
    }

    private fun hookStatusIconAudit(ctx: HookContext) {
        val audit = ctx.findClassOrNull("com.nothing.systemui.statusbar.phone.NTStatusIconShowHideController")
            ?.declaredMethods?.singleOrNull { it.name == "ntAuditBlankReservations" && it.parameterCount == 0 }
        if (audit == null) {
            ctx.logError("NTStatusIconShowHideController.ntAuditBlankReservations not found; status icon audit stays")
            return
        }
        ctx.module.hook(audit).intercept { null }
    }

    private fun hookCoverRelease(ctx: HookContext) {
        val cover = ctx.findClassOrNull("com.nothing.systemui.doze.AODClockCoverController")
        val queueClass = ctx.findClassOrNull("android.graphics.BLASTBufferQueue")
        val destroySurface = cover?.declaredMethods?.singleOrNull {
            it.name == "destroySurface" && it.parameterTypes.contentEquals(
                arrayOf(Surface::class.java, SurfaceControl::class.java, queueClass),
            )
        }
        val lock = cover?.runCatching { getDeclaredField("mLock").apply { isAccessible = true } }?.getOrNull()
        val destroyQueue = queueClass?.runCatching { getMethod("destroy") }?.getOrNull()
        val remove = runCatching {
            SurfaceControl.Transaction::class.java.getMethod("remove", SurfaceControl::class.java)
        }.getOrNull()
        if (destroySurface == null || lock == null || destroyQueue == null || remove == null) {
            ctx.logError("AODClockCoverController.destroySurface not found; cover freed on the main thread")
            return
        }
        ctx.module.hook(destroySurface).intercept { chain ->
            val surface = chain.getArg(0) as Surface?
            val control = chain.getArg(1) as SurfaceControl? ?: return@intercept null
            val queue = chain.getArg(2)
            synchronized(lock.get(chain.thisObject)!!) {
                val t = SurfaceControl.Transaction()
                remove.invoke(t, control)
                t.apply()
            }
            releaser.post {
                runCatching {
                    surface?.release()
                    if (queue != null) destroyQueue.invoke(queue)
                }.onFailure { ctx.logError("AOD cover release failed", it) }
            }
            null
        }
    }

    private fun hookDepthEffectAlpha(ctx: HookContext) {
        val container = ctx.findClassOrNull("com.nothing.wallpaper.NTDepthEffectContainer")
        val setAlpha = container?.declaredMethods?.singleOrNull {
            it.name == "setAlpha" && it.parameterTypes.contentEquals(arrayOf(Float::class.javaPrimitiveType))
        }
        if (setAlpha == null) {
            ctx.logError("NTDepthEffectContainer.setAlpha not found; its debug message stays")
            return
        }
        val viewSetAlpha = View::class.java.getMethod("setAlpha", Float::class.javaPrimitiveType)
        val invoker = runCatching { ctx.module.getInvoker(viewSetAlpha) }
            .onFailure { ctx.logError("No invoker for View.setAlpha; depth-effect debug message stays", it) }
            .getOrNull() ?: return
        ctx.module.hook(setAlpha).intercept { chain ->
            val view = chain.thisObject as View
            val alpha = chain.getArg(0) as Float
            // Its only other work is a z-order dump, logged when the view starts / stops fading.
            if (view.alpha == alpha) return@intercept chain.proceed()
            invoker.invokeSpecial(view, alpha)
            null
        }
    }
}
