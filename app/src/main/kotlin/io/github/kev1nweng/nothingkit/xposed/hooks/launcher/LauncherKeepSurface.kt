package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.view.SurfaceControl
import android.view.View
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.reflect.Field

/**
 * The home screen stays drawn under apps (docs/gesture-start.md §11). A stopped launcher's
 * `ViewRootImpl` destroys its window surface (`setWindowStopped(true)`, and `updateSurfaceControl`
 * on the relayout that hides it); a swipe up from an app then made WM show the old, emptied
 * surface ≈45 ms in, the launcher a new one ≈90 ms in, drawn ≈110 ms in and shown with the
 * transition's sync ≈150 ms in. Meanwhile the app's window was already moving over the bare,
 * sharp wallpaper (no icons, no blur: those are the window's children).
 *
 * Here the launcher's own window keeps its surface, its last buffer and its child layers (the
 * blur and dim) while stopped; its view caches are still freed. Shown again, it is the same
 * surface (WM's `setClientSurface` keeps the drawn state for it), so the blurred home screen is
 * there from WM's show, before the app's window moves, and the next frames draw into it. iOS keeps
 * the home screen alive under apps the same way. Trace flag `7` switches it off.
 */
internal object LauncherKeepSurface {
    fun install(ctx: HookContext) {
        if (LauncherTrace.has('7')) return
        val vri = ctx.findClass("android.view.ViewRootImpl")
        val launcherClass = ctx.findClass("com.android.launcher3.Launcher")
        val viewField = vri.getDeclaredField("mView").apply { isAccessible = true }
        val stoppedField = vri.getDeclaredField("mStopped").apply { isAccessible = true }
        val scField = vri.getDeclaredField("mSurfaceControl").apply { isAccessible = true }
        val attachField = vri.getDeclaredField("mAttachInfo").apply { isAccessible = true }
        val rendererField = ctx.findClass("android.view.View\$AttachInfo").getDeclaredField("mThreadedRenderer").apply { isAccessible = true }
        val renderer = ctx.findClass("android.view.ThreadedRenderer")
        val setStopped = ctx.findClass("android.graphics.HardwareRenderer").getDeclaredMethod("setStopped", Boolean::class.javaPrimitiveType).apply { isAccessible = true }
        val destroyResources = renderer.getDeclaredMethod("destroyHardwareResources", View::class.java).apply { isAccessible = true }
        val windowStopped = vri.getDeclaredMethod("setWindowStopped", Boolean::class.javaPrimitiveType)
        val updateSurface = vri.getDeclaredMethod("updateSurfaceControl", Int::class.javaPrimitiveType)

        // The decor's context is a DecorContext over the application: the activity is its window's.
        val decorWindow = ctx.findClass("com.android.internal.policy.DecorView").getDeclaredField("mWindow").apply { isAccessible = true }
        fun isLauncher(root: Any): Boolean {
            val decor = viewField.get(root) as? View ?: return false
            if (!decorWindow.declaringClass.isInstance(decor)) return false
            val c = (decorWindow.get(decor) as? android.view.Window)?.context ?: return false
            return launcherClass.isInstance(c)
        }

        ctx.module.hook(windowStopped).intercept { chain ->
            val stopping = chain.getArg(0) as Boolean
            val root = chain.thisObject
            if (!stopping || stoppedField.getBoolean(root) || !runCatching { isLauncher(root) }.getOrDefault(false)) {
                return@intercept chain.proceed()
            }
            // Stopped as the host does, minus the surface: rendering stops, view caches go.
            runCatching {
                stoppedField.setBoolean(root, true)
                val r = rendererField.get(attachField.get(root))
                if (r != null) {
                    setStopped.invoke(r, true)
                    destroyResources.invoke(r, viewField.get(root))
                }
                LauncherTrace.log { "keep surface: stopped, surface kept" }
                // No frame takes what waits for the next one now ([WindowChannel]).
                runCatching { WindowChannel.flush("window stopped") }.onFailure { ctx.logError("Window channel: flush", it) }
            }.onFailure {
                ctx.logError("Launcher keep surface: stop", it)
                // Half-applied: the host's own stop (it checks mStopped, so reset it first).
                stoppedField.setBoolean(root, false)
                return@intercept chain.proceed()
            }
            null
        }
        ctx.module.hook(updateSurface).intercept { chain ->
            val visibility = chain.getArg(0) as Int
            val root = chain.thisObject
            // Hidden (GONE / INVISIBLE): the host releases the surface. The launcher's stays.
            if (visibility != View.VISIBLE && runCatching {
                    (scField.get(root) as SurfaceControl).isValid && isLauncher(root)
                }.getOrDefault(false)
            ) {
                LauncherTrace.log { "keep surface: hidden, surface kept" }
                return@intercept 0
            }
            chain.proceed()
        }
        // The fast show: WM shows the kept surface as it commits the window visible, with no sync
        // draw, only while the window's view visibility is not VISIBLE (`WindowState.prepareSync`
        // skips such windows). WM makes the window visible (`dispatchAppVisibility(true)`) before
        // the activity starts and shows its decor; a traversal in between (any frame request: ours
        // write the home screen's scale) relayouted with the stopped decor's INVISIBLE, WM took the
        // window as exiting (`tryStartExitingAnimation`) and showed it only after the start's
        // VISIBLE relayout and a new draw (≈105 ms in, not ≈45: 2 flicks in 8 over the bare
        // wallpaper; showing the decor early instead made the VISIBLE relayout join the
        // transition's sync, as slow). A stopped launcher window reports GONE, as before the
        // visibility came, so only the start's relayout changes it, as in stock.
        val hostVisibility = vri.getDeclaredMethod("getHostVisibility")
        ctx.module.hook(hostVisibility).intercept { chain ->
            val result = chain.proceed() as Int
            if (result != View.INVISIBLE) return@intercept result
            val root = chain.thisObject
            val hold = runCatching {
                stoppedField.getBoolean(root) && (scField.get(root) as SurfaceControl).isValid && isLauncher(root)
            }.getOrDefault(false)
            if (hold) View.GONE else result
        }
        // getHostVisibility is tiny: keep its callers from inlining it past the hook.
        runCatching { ctx.deoptimize(vri.getDeclaredMethod("performTraversals")) }
        runCatching { ctx.deoptimize(vri.getDeclaredMethod("handleAppVisibility", Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType)) }
        keepBlur(ctx)
        keepAiWidgetSurface(ctx, { root -> runCatching { isLauncher(root) }.getOrDefault(false) }, scField)
        ctx.log("Launcher keeps its window surface while stopped")
    }

    /**
     * Nothing's AI widget (`com.nothing.aiwidget…CustomSurfaceView`, its content drawn into the
     * surface by the AI service) released its surface as the stopped window went GONE and built it
     * again as the home screen showed (`createBlastSurfaceControls`, its owners' `surfaceCreated`):
     * 4–5 ms in the first frames of every swipe up from an app (stock: 0.25–1.75 ms, its window
     * surface already gone). Its rendering pauses through its own lifecycle (`RNLifeCycle`), not the
     * surface, so while the window surface is kept the widget keeps its surface too: the hidden
     * window's visibility change is not passed on, and shown again it has nothing to rebuild.
     */
    private fun keepAiWidgetSurface(ctx: HookContext, isLauncher: (Any) -> Boolean, sc: Field) {
        runCatching {
            val vis = android.view.SurfaceView::class.java.getDeclaredMethod("onWindowVisibilityChanged", Int::class.javaPrimitiveType)
            val getRoot = View::class.java.getDeclaredMethod("getViewRootImpl").apply { isAccessible = true }
            ctx.module.hook(vis).intercept { chain ->
                val v = chain.thisObject as? View
                if (v == null || chain.getArg(0) as Int == View.VISIBLE || v.javaClass.name != AI_WIDGET_SURFACE) return@intercept chain.proceed()
                val keep = runCatching {
                    val root = getRoot.invoke(v) ?: return@runCatching false
                    // As [updateSurface] keeps the window's: the GONE arrives with WM's
                    // `dispatchAppVisibility(false)` traversal, before the window counts as stopped.
                    (sc.get(root) as SurfaceControl).isValid && isLauncher(root)
                }.getOrDefault(false)
                if (!keep) return@intercept chain.proceed()
                LauncherTrace.log { "keep surface: AI widget surface kept" }
                null
            }
        }.onFailure { ctx.logError("Launcher keep surface: AI widget", it) }
    }

    private const val AI_WIDGET_SURFACE = "com.nothing.aiwidget.features.widget.ui.plugin.CustomSurfaceView"

    /**
     * The depth controller's blur layer ("Overview Blur", a child of the window surface) stays too.
     * Stock drops it on stop (`DepthController.setActivityStarted(false)` → `setBaseSurface(null)`),
     * but the removal is lost (`applyDepthAndBlur` returns early with no base surface), which only
     * the destroyed window surface used to cover: kept, every stop left a layer at its last radius
     * under the home screen (all of it blurred) and the next start made another. So while the
     * window surface is alive the base stays; a replaced base takes the old layer off itself.
     */
    private fun keepBlur(ctx: HookContext) {
        val depth = ctx.findClass("com.android.quickstep.util.BaseDepthControllerImpl")
        val baseField = depth.getDeclaredField("mBaseSurface").apply { isAccessible = true }
        val blurField = depth.getDeclaredField("mBlurSurface").apply { isAccessible = true }
        val setBase = depth.getDeclaredMethod("setBaseSurface", SurfaceControl::class.java)
        ctx.module.hook(setBase).intercept { chain ->
            val next = chain.getArg(0) as SurfaceControl?
            val self = chain.thisObject
            val base = baseField.get(self) as SurfaceControl?
            val blur = blurField.get(self) as SurfaceControl?
            if (next == null && base != null && base.isValid) {
                LauncherTrace.log { "keep surface: blur kept (base stays)" }
                return@intercept null
            }
            if (next != null && base != null && next !== base && blur != null) {
                // A new window surface: the old layer would stay parented to the old one.
                runCatching { SurfaceControl.Transaction().reparent(blur, null).apply(); blur.release() }
                blurField.set(self, null)
                LauncherTrace.log { "keep surface: blur moved to a new base" }
            }
            chain.proceed()
        }
    }
}
