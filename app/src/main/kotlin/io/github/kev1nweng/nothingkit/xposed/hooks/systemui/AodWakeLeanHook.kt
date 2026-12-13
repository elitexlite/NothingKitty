package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.os.Handler
import android.os.HandlerThread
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
 */
object AodWakeLeanHook : Hook {
    override val feature = Features.AOD_WAKE_LEAN

    private val releaser by lazy {
        Handler(HandlerThread("NothingKit-AodCoverRelease").apply { start() }.looper)
    }

    override fun install(ctx: HookContext) {
        hookCoverRelease(ctx)
        hookDepthEffectAlpha(ctx)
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
