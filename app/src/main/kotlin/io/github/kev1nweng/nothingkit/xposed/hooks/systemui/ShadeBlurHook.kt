package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.view.WindowManager
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.ModulePrefs
import io.github.kev1nweng.nothingkit.shared.GlassOptions
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.util.WeakHashMap

/**
 * Turns on AOSP's translucent, blurred notification shade / QS (`com.android.systemui
 * .notification_shade_blur`). Nothing builds it disabled and read-only, so `Flags
 * .notificationShadeBlur()` is a constant `false`, but every code path behind it ships: scrim
 * alphas (`ScrimController` / `ScrimState`), the window blur in `NotificationShadeDepthController`
 * (otherwise zeroed while the scrims are visible, and by Nothing's `ntOpaqueShadeCoversScreen`
 * once the shade is fully open), and the shade / QS / footer colors. The blur itself is
 * SurfaceFlinger's background blur on the shade window. The separate shade's overlay view models
 * also gate transparency on blur support, and its Compose colors are independent of `ShadeColors`;
 * both paths are handled here too.
 *
 * The flag method is trivial, so callers compiled ahead of time may have inlined `false`; every
 * method of the classes that read it is deoptimized.
 *
 * Nothing also rewrote `shade.ui.ShadeColors`. Its colors are restored to AOSP's (16 QPR2) logic:
 * panel = framework `shade_panel_fg` over `shade_panel_bg` (composited over
 * `shade_panel_scrim` with `withScrim`), notifications = `notification_scrim_base`. The no-blur
 * fallbacks keep the same Material colors but have their alpha reduced, so disabling window blur
 * does not silently restore an opaque Material 3 surface.
 *
 * The QS panel is scaled to ≈60% ([PANEL_ALPHA_SCALE]); the notification scrim keeps AOSP's 50%
 * alpha ([NOTIFICATION_SCRIM_ALPHA]). The previous 80% notification alpha looked nearly opaque
 * even with blur behind it, defeating the feature's transparency.
 *
 * Notification cards: AOSP's `notification_row_transparency` is on in Nothing's build, but
 * `ActivatableNotificationView.updateColors` sets both its translucent and opaque color to
 * Nothing's solid `notification_background_color`. They are set back to AOSP's `surfaceEffect1`
 * (dark `#8a131313`) when blur is supported, and a translucent
 * `materialColorSurfaceContainer` fallback otherwise.
 */
object ShadeBlurHook : Hook {
    override val feature = Features.SHADE_BLUR

    /** The user's sliders (GlassOptions): the blur radius and the tint, as fractions of the values below. */
    @Volatile private var blurScale = 1f
    @Volatile private var opacityScale = 1f

    // The prefs object holds its listeners weakly: keep this one.
    private val prefsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { prefs, _ -> readOptions(prefs) }

    private fun readOptions(prefs: android.content.SharedPreferences) {
        blurScale = prefs.getInt(GlassOptions.SHADE_BLUR, GlassOptions.DEFAULT_SHADE_BLUR) / 100f
        opacityScale = prefs.getInt(GlassOptions.SHADE_OPACITY, GlassOptions.DEFAULT_SHADE_OPACITY) / 100f
    }

    /** Notification scrim alpha with blur (AOSP: 0.5). */
    private const val NOTIFICATION_SCRIM_ALPHA = 0.5f

    /** Window blur radius of a fully open shade. */
    private const val MAX_SHADE_BLUR_PX = 165

    /** Shade panel alpha scale with blur: AOSP's ≈0.72 → ≈0.60. */
    private const val PANEL_ALPHA_SCALE = 0.83f
    private const val PANEL_FALLBACK_ALPHA = 0.60f
    private const val NOTIFICATION_FALLBACK_ALPHA = 0.50f
    private const val NOTIFICATION_CARD_FALLBACK_ALPHA = 0.75f

    /** Classes that call `Flags.notificationShadeBlur()` on Nothing OS 5.0 (jadx). */
    private val READERS = listOf(
        "com.android.systemui.keyguard.ui.viewmodel.PrimaryBouncerToDreamingTransitionViewModel",
        "com.android.systemui.keyguard.ui.viewmodel.BouncerToGoneFlows",
        "com.android.systemui.keyguard.ui.viewmodel.PrimaryBouncerToOccludedTransitionViewModel",
        "com.android.systemui.keyguard.ui.viewmodel.PrimaryBouncerToGoneTransitionViewModel",
        "com.android.systemui.keyguard.ui.viewmodel.PrimaryBouncerToLockscreenTransitionViewModel",
        "com.android.systemui.keyguard.dagger.KeyguardModule",
        "com.android.systemui.communal.ui.viewmodel.CommunalViewModel",
        "com.android.systemui.statusbar.NotificationShadeDepthController",
        "com.android.systemui.statusbar.BlurUtils",
        "com.android.systemui.statusbar.notification.footer.ui.viewbinder.FooterViewBinder\$bind\$2",
        "com.android.systemui.statusbar.notification.footer.ui.view.FooterView",
        "com.android.systemui.statusbar.notification.stack.ui.viewmodel.SharedNotificationContainerViewModel",
        "com.android.systemui.statusbar.notification.stack.ui.viewbinder.NotificationScrollViewBinder\$bind\$3",
        "com.android.systemui.statusbar.phone.ScrimState",
        "com.android.systemui.statusbar.phone.CentralSurfacesImpl",
        "com.android.systemui.statusbar.phone.ScrimController",
        "com.android.systemui.qs.ui.viewmodel.QuickSettingsSceneContentViewModel",
        "com.android.systemui.qs.ui.viewmodel.QuickSettingsShadeOverlayContentViewModel",
        "com.android.systemui.qs.footer.ui.compose.FooterActionsKt",
        "com.android.systemui.qs.composefragment.QSFragmentComposeKt",
        "com.android.systemui.qs.composefragment.QSFragmentCompose",
        "com.android.systemui.window.ui.viewmodel.WindowRootViewModel",
        "com.android.systemui.shade.ShadeHeaderController",
        "com.android.systemui.shade.NotificationPanelViewController",
        "com.android.systemui.shade.ui.viewmodel.ShadeSceneContentViewModel",
        "com.android.systemui.notifications.ui.viewmodel.NotificationsShadeOverlayContentViewModel",
        // ShadeColors callers.
        "com.android.systemui.shade.ui.composable.ShadePanelScrimKt",
        "com.android.systemui.shade.ui.composable.ShadeSceneKt",
        "com.android.systemui.shade.ui.composable.OverlayShade",
        "com.android.systemui.bouncer.ui.BouncerColors",
    )

    override fun install(ctx: HookContext) {
        runCatching { ctx.module.getRemotePreferences(ModulePrefs.GROUP) }.getOrNull()?.let {
            readOptions(it)
            it.registerOnSharedPreferenceChangeListener(prefsListener)
        }
        val flag = ctx.findClass("com.android.systemui.Flags").getDeclaredMethod("notificationShadeBlur")
        ctx.module.hook(flag).intercept { true }

        runCatching { hookShadeColors(ctx) }.onFailure { ctx.logError("Shade blur: ShadeColors not restored", it) }
        runCatching { hookShadeDepth(ctx) }
            .onFailure { ctx.logError("Shade blur: depth gate not overridden", it) }
        runCatching { hookTransparencyGates(ctx) }
            .onFailure { ctx.logError("Shade blur: overlay transparency gates not enabled", it) }
        runCatching { hookOverlayColors(ctx) }
            .onFailure { ctx.logError("Shade blur: separate shade colors not made translucent", it) }
        runCatching { hookNotificationRows(ctx) }.onFailure { ctx.logError("Shade blur: notification rows stay opaque", it) }
        runCatching { hookBrightnessCapsule(ctx) }.onFailure { ctx.logError("Shade blur: brightness slider stays opaque", it) }

        var count = 0
        fun deoptimizeAll(cls: Class<*>) {
            for (m in cls.declaredMethods) runCatching { ctx.deoptimize(m); count++ }
            for (c in cls.declaredConstructors) runCatching { ctx.deoptimize(c); count++ }
            cls.declaredClasses.forEach(::deoptimizeAll)
        }
        val missing = READERS.filter { name ->
            val cls = ctx.findClassOrNull(name) ?: return@filter true
            deoptimizeAll(cls)
            false
        }
        if (missing.isNotEmpty()) ctx.logError("Shade blur: flag readers not found: $missing")
        val blurEnabled = runCatching {
            val app = Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication")
                .invoke(null) as? Context
            app?.getSystemService(WindowManager::class.java)?.isCrossWindowBlurEnabled
        }.onFailure { ctx.logError("Shade blur: could not read cross-window blur state", it) }.getOrNull()
        ctx.log("Shade blur on; cross-window blur enabled=$blurEnabled; deoptimized $count methods")
    }

    /**
     * Nothing drops the shade window's blur once an opaque shade covers the screen. Override that
     * gate and scale the radius up to [MAX_SHADE_BLUR_PX].
     * The depth-scaling approach is adapted from NothingGlass's Apache-2.0 ShadeDepthHooks.
     */
    private fun hookShadeDepth(ctx: HookContext) {
        val depth = ctx.findClass("com.android.systemui.statusbar.NotificationShadeDepthController")
        val blurUtils = depth.getDeclaredField("blurUtils").apply { isAccessible = true }
        val supports = blurUtils.type.getMethod("supportsBlursOnWindows")
        val maxRadius = blurUtils.type.getMethod("getMaxBlurRadius")
        val opaque = depth.getDeclaredMethod("getNtOpaqueShadeCoversScreen")
        val compute = depth.getDeclaredMethod("computeBlurAndZoomOut")
        val pair = compute.returnType
        val first = pair.getMethod("getFirst")
        val second = pair.getMethod("getSecond")
        val newPair = pair.getConstructor(Any::class.java, Any::class.java)

        ctx.module.hook(opaque).intercept { chain ->
            val result = chain.proceed()
            if (result == true && supports.invoke(blurUtils.get(chain.thisObject)) == true) false else result
        }
        ctx.module.hook(compute).intercept { chain ->
            val stock = chain.proceed() ?: return@intercept null
            val radius = first.invoke(stock) as Int
            val max = maxRadius.invoke(blurUtils.get(chain.thisObject)) as Float
            if (radius <= 0 || max <= 0f) return@intercept stock
            val cap = (MAX_SHADE_BLUR_PX * blurScale).toInt().coerceAtLeast(1)
            val scaled = minOf(cap, (radius * cap / max).toInt())
            // At or above 100% the stock radius is a floor; below it, the user asked for less blur.
            val boosted = if (blurScale >= 1f) maxOf(radius, scaled) else scaled.coerceAtLeast(1)
            newPair.newInstance(boosted, second.invoke(stock))
        }
        // The class has callers that may have inlined the gate.
        for (method in depth.declaredMethods) runCatching { ctx.deoptimize(method) }
        ctx.log("Shade depth blur capped at $MAX_SHADE_BLUR_PX px")
    }

    /**
     * Overlay view models keep their own transparency gate, separate from the flag above. Promote
     * that gate only when SystemUI reports cross-window blur support, so panels never become
     * transparent over a sharp background when blur is unavailable.
     */
    private fun hookTransparencyGates(ctx: HookContext) {
        val interactor = ctx.findClass("com.android.systemui.window.domain.interactor.WindowRootViewBlurInteractor")
        val blurState = interactor.getMethod("isBlurCurrentlySupported")
        val getValue = blurState.returnType.getMethod("getValue")
        val states = WeakHashMap<Any, Any>()
        val stateLock = Any()

        fun supportsBlur(state: Any?): Boolean =
            state != null && getValue.invoke(state) == true

        val models = listOf(
            "com.android.systemui.notifications.ui.viewmodel.NotificationsShadeOverlayContentViewModel",
            "com.android.systemui.qs.ui.viewmodel.QuickSettingsShadeOverlayContentViewModel",
            "com.android.systemui.shade.ui.viewmodel.ShadeSceneContentViewModel",
            "com.android.systemui.qs.ui.viewmodel.QuickSettingsSceneContentViewModel",
        )
        for (name in models) {
            val model = ctx.findClassOrNull(name)
            if (model == null) {
                ctx.logError("Shade blur: transparency model not found: $name")
                continue
            }
            val field = runCatching {
                model.getDeclaredField("windowRootViewBlurInteractor").apply { isAccessible = true }
            }.getOrNull()
            val constructors = if (field == null) {
                model.declaredConstructors.mapNotNull { constructor ->
                    constructor.parameterTypes.indexOf(interactor).takeIf { it >= 0 }?.let { constructor to it }
                }
            } else {
                emptyList()
            }
            if (field == null && constructors.isEmpty()) {
                ctx.logError("Shade blur: no blur interactor found on $name")
                continue
            }
            for ((constructor, index) in constructors) {
                ctx.module.hook(constructor).intercept { chain ->
                    val result = chain.proceed()
                    val state = blurState.invoke(chain.getArg(index))
                    synchronized(stateLock) { states[chain.thisObject!!] = state }
                    result
                }
            }
            val enabled = model.getDeclaredMethod("isTransparencyEnabled")
            var failureLogged = false
            ctx.module.hook(enabled).intercept { chain ->
                val result = chain.proceed()
                if (result == true) return@intercept result
                runCatching {
                    val state = if (field != null) {
                        blurState.invoke(field.get(chain.thisObject))
                    } else {
                        synchronized(stateLock) { states[chain.thisObject!!] }
                    }
                    if (supportsBlur(state)) true else result
                }.onFailure {
                    if (!failureLogged) {
                        ctx.logError("Shade blur: could not read transparency state from $name", it)
                        failureLogged = true
                    }
                }.getOrDefault(result)
            }
            ctx.log("Shade blur transparency gate hooked: $name")
        }
    }

    /**
     * The separate shade uses colors from OverlayShade.Colors instead of ShadeColors. Cap only
     * their alpha: their original tint is retained, and opacity is reduced only while SF blur is
     * supported.
     */
    private fun hookOverlayColors(ctx: HookContext) {
        val colors = ctx.findClass("com.android.systemui.shade.ui.composable.OverlayShade\$Colors")
        val composer = ctx.findClass("androidx.compose.runtime.Composer")
        val bool = Boolean::class.javaPrimitiveType
        val int = Int::class.javaPrimitiveType
        val methods = listOf(
            Triple("getScrimBackground", 28, 36),
            Triple("panelBackground-XeAY9LY", 94, 105),
            Triple("panelBackgroundOpaque-XeAY9LY", 38, 44),
        )
        val app = ctx.findClass("android.app.ActivityThread").getMethod("currentApplication")
        for ((name, darkAlpha, lightAlpha) in methods) {
            val method = when (name) {
                "getScrimBackground" -> colors.getDeclaredMethod(name, composer, int)
                else -> colors.getDeclaredMethod(name, bool, composer, int)
            }
            ctx.module.hook(method).intercept { chain ->
                val result = chain.proceed()
                if (result !is Long || (result and 0xFFFFFFFFL) != 0L) return@intercept result
                val context = app.invoke(null) as? Context ?: return@intercept result
                val windows = context.getSystemService(WindowManager::class.java)
                if (windows?.isCrossWindowBlurEnabled != true) return@intercept result
                val dark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                    Configuration.UI_MODE_NIGHT_YES
                val cap = if (dark) darkAlpha else lightAlpha
                val alpha = ((result ushr 56) and 0xFF).toInt()
                (result and 0x00FFFFFFFFFFFFFFL) or (minOf(alpha, cap).toLong() shl 56)
            }
        }
        ctx.log("Shade blur translucent overlay colors hooked")
    }

    private fun hookShadeColors(ctx: HookContext) {
        val colors = ctx.findClass("com.android.systemui.shade.ui.ShadeColors")
        fun helper(name: String) = colors.getDeclaredMethod(name, Context::class.java).apply { isAccessible = true }
        val panelStandard = helper("shadePanelStandard")
        val panelFallback = helper("shadePanelFallback")
        val panelScrimBehind = helper("shadePanelScrimBehind")
        val notifStandard = helper("notificationScrimStandard")
        val notifFallback = helper("notificationScrimFallback")
        val bool = Boolean::class.javaPrimitiveType

        val shadePanel = colors.getDeclaredMethod("shadePanel", Context::class.java, bool, bool)
        ctx.module.hook(shadePanel).intercept { chain ->
            val context = chain.getArg(0) as Context
            if (chain.getArg(1) as Boolean) {
                val standard = panelStandard.invoke(null, context) as Int
                val panel = if (chain.getArg(2) as Boolean) {
                    composite(standard, panelScrimBehind.invoke(null, context) as Int)
                } else {
                    standard
                }
                scaleAlpha(panel, PANEL_ALPHA_SCALE * opacityScale)
            } else {
                scaleAlpha(panelFallback.invoke(null, context) as Int, PANEL_FALLBACK_ALPHA)
            }
        }

        fun notificationScrim(context: Context, blur: Boolean): Int {
            if (!blur) {
                return scaleAlpha(notifFallback.invoke(null, context) as Int, NOTIFICATION_FALLBACK_ALPHA)
            }
            // notificationScrimStandard is notification_scrim_base at 50%; keep its color only.
            val base = notifStandard.invoke(null, context) as Int
            return (base and 0x00FFFFFF) or ((NOTIFICATION_SCRIM_ALPHA * opacityScale * 255).toInt().coerceIn(0, 255) shl 24)
        }
        val notif = colors.getDeclaredMethod("notificationScrim", Context::class.java, bool)
        ctx.module.hook(notif).intercept { chain ->
            notificationScrim(chain.getArg(0) as Context, chain.getArg(1) as Boolean)
        }
        // Android 17's scene-container shade draws its notification area with this one.
        colors.declaredMethods.singleOrNull { it.name == "classicShadeNotificationScrimBg" }?.let { m ->
            ctx.module.hook(m).intercept { chain ->
                notificationScrim(chain.getArg(0) as Context, chain.getArg(1) as Boolean)
            }
        }
    }

    private fun hookNotificationRows(ctx: HookContext) {
        val row = ctx.findClass("com.android.systemui.statusbar.notification.row.ActivatableNotificationView")
        val normal = row.getDeclaredField("mNormalColor").apply { isAccessible = true }
        val opaque = row.getDeclaredField("mOpaqueColor").apply { isAccessible = true }
        val effect1 = ctx.findClass("com.android.systemui.common.shared.colors.SurfaceEffectColors")
            .getDeclaredMethod("surfaceEffect1", Context::class.java)
        val updateTint = row.getDeclaredMethod("updateBackgroundTint").apply { isAccessible = true }

        fun applyAosp(view: android.view.View) {
            val context = view.context
            normal.setInt(view, effect1.invoke(null, context) as Int)
            val container = context.resources.getIdentifier("materialColorSurfaceContainer", "color", "android")
            if (container != 0) {
                val color = context.getColor(container)
                val blurEnabled = context.getSystemService(WindowManager::class.java)?.isCrossWindowBlurEnabled == true
                opaque.setInt(
                    view,
                    if (blurEnabled) color else scaleAlpha(color, NOTIFICATION_CARD_FALLBACK_ALPHA),
                )
            }
        }
        // updateColors runs before the tint is applied; the theme-change path sets the colors and
        // tints itself, so it is re-tinted.
        ctx.module.hook(row.getDeclaredMethod("updateColors")).intercept { chain ->
            val result = chain.proceed()
            val view = chain.thisObject as android.view.View
            applyAosp(view)
            updateTint.invoke(view)
            result
        }
        ctx.module.hook(row.getDeclaredMethod("updateBackgroundColorsForThemeChanged")).intercept { chain ->
            val result = chain.proceed()
            applyAosp(chain.thisObject as android.view.View)
            updateTint.invoke(chain.thisObject)
            result
        }
    }

    /**
     * Nothing's brightness slider (`NTBrightnessCapsule`, QS and QQS) fills its track with
     * `brightness_color_background`: translucent in light mode but the opaque `system_neutral1_800`
     * in dark, so it was the one solid block in the blurred shade. It gets the tiles' inactive
     * color instead (`TileDefaults.inactiveTileColors`: `surfaceEffect1`). The capsule is the
     * color's only user; it is read through Compose's `colorResource`.
     */
    private fun hookBrightnessCapsule(ctx: HookContext) {
        val capsule = ctx.findClass("com.nothing.systemui.brightness.ui.compose.NTBrightnessCapsuleKt")
        val colorResource = ctx.findClass("androidx.compose.ui.res.ColorResources_androidKt").getMethod(
            "colorResource", Int::class.javaPrimitiveType, ctx.findClass("androidx.compose.runtime.Composer"), Int::class.javaPrimitiveType,
        )
        val effect1 = ctx.findClass("com.android.systemui.common.shared.colors.SurfaceEffectColors")
            .getDeclaredMethod("surfaceEffect1", Context::class.java)
        val app = Class.forName("android.app.ActivityThread").getMethod("currentApplication")
        var id = 0
        ctx.module.hook(colorResource).intercept { chain ->
            if (id == 0) {
                val context = app.invoke(null) as? Context ?: return@intercept chain.proceed()
                @Suppress("DiscouragedApi")
                id = context.resources.getIdentifier("brightness_color_background", "color", context.packageName).takeIf { it != 0 } ?: -1
            }
            if (chain.getArg(0) != id) return@intercept chain.proceed()
            chain.proceed()
            val argb = effect1.invoke(null, app.invoke(null)) as Int
            // Compose's sRGB Color: ARGB in the upper 32 bits.
            (argb.toLong() and 0xFFFFFFFFL) shl 32
        }
        // colorResource is small enough to be inlined into the capsule.
        for (m in capsule.declaredMethods) runCatching { ctx.deoptimize(m) }
    }

    /** Multiplies a packed ARGB color's alpha by a factor. */
    private fun scaleAlpha(color: Int, scale: Float): Int =
        (color and 0x00FFFFFF) or ((Color.alpha(color) * scale).toInt().coerceIn(0, 255) shl 24)

    /** `ColorUtils.compositeColors(foreground, background)`. */
    private fun composite(fg: Int, bg: Int): Int {
        val fa = Color.alpha(fg) / 255f
        val ba = Color.alpha(bg) / 255f
        val a = fa + ba * (1 - fa)
        if (a == 0f) return 0
        fun channel(f: Int, b: Int) = ((f * fa + b * ba * (1 - fa)) / a).toInt().coerceIn(0, 255)
        return Color.argb(
            (a * 255).toInt(),
            channel(Color.red(fg), Color.red(bg)),
            channel(Color.green(fg), Color.green(bg)),
            channel(Color.blue(fg), Color.blue(bg)),
        )
    }
}
