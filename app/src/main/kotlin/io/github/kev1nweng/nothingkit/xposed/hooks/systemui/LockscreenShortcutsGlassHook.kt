package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.drawable.Drawable
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.util.GlassRim
import java.lang.reflect.Method

/**
 * The lockscreen's two shortcut buttons (flashlight / camera) become frosted glass and lose their
 * solid plate: the plate's `background` calls are dropped, and the callback that draws the blur
 * behind each button draws Nothing's frosted wallpaper backdrop (the material of the lockscreen
 * widgets) instead. That backdrop is a pre-blurred wallpaper bitmap, so it works without system
 * window blur. The thin line around the buttons is [GlassRim]'s: it follows the Glass rim feature.
 *
 * After NothingLayer's lockscreen shortcut hook (Apache License 2.0, github.com/Ak1o-T/NothingLayer).
 */
object LockscreenShortcutsGlassHook : Hook {
    override val feature = Features.LOCKSCREEN_SHORTCUTS_GLASS

    private const val PROVIDER = "com.android.systemui.keyguard.ui.composable.elements.ShortcutElementProvider"
    private const val BACKDROP_PROVIDER = "com.nothing.cardhost.frosted.FrostedBackdropProvider"

    /** True while `shortcutBackground` runs on this thread: the only place a `background` is dropped. */
    private val inPlate = ThreadLocal<Boolean>()

    private var left: Drawable? = null
    private var right: Drawable? = null
    private var lastUiMode = -1
    private val matrix = Matrix()
    private val values = FloatArray(9)
    private val fallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun install(ctx: HookContext) {
        val provider = ctx.findClass(PROVIDER)
        runCatching { forceLockscreenBlurFlag(ctx) }
        runCatching { dropPlate(ctx, provider) }.onFailure { ctx.logError("Shortcuts: the plate stays", it) }
        runCatching { blurStateTrue(ctx, provider) }.onFailure { ctx.logError("Shortcuts: blur state lambdas", it) }
        runCatching { drawFrosted(ctx, provider) }.onFailure { ctx.logError("Shortcuts: no frosted backdrop", it) }
    }

    /** Some builds only draw the blur behind lockscreen elements while this flag is on. */
    private fun forceLockscreenBlurFlag(ctx: HookContext) {
        ctx.findClass("com.android.systemui.Flags").declaredMethods
            .filter { it.name == "enableLockscreenBlur" && it.parameterCount == 0 }
            .forEach { m -> ctx.module.hook(m).intercept { true } }
    }

    private fun dropPlate(ctx: HookContext, provider: Class<*>) {
        val plate = provider.declaredMethods.filter { it.name == "shortcutBackground" }
        check(plate.isNotEmpty()) { "ShortcutElementProvider.shortcutBackground not found" }
        // `background` is a one-line extension: keep the caller interpreted so it can't be inlined past the hook.
        plate.forEach { m ->
            m.isAccessible = true
            ctx.deoptimize(m)
            ctx.module.hook(m).intercept { chain ->
                inPlate.set(true)
                try {
                    chain.proceed()
                    // The Modifier it was called on, without the plate, border and blur it added.
                    chain.getArg(0)
                } finally {
                    inPlate.remove()
                }
            }
        }
        val backgroundKt = provider.classLoader!!.loadClass("androidx.compose.foundation.BackgroundKt")
        for (m in backgroundKt.declaredMethods.filter { it.name.startsWith("background") }) {
            ctx.module.hook(m).intercept { chain -> if (inPlate.get() == true) chain.getArg(0) else chain.proceed() }
        }
    }

    /** The blur-behind callbacks skip themselves unless blur counts as supported. */
    private fun blurStateTrue(ctx: HookContext, provider: Class<*>) {
        val lambdas = provider.declaredMethods.filter {
            it.name.contains("lambda") && it.returnType == Boolean::class.javaPrimitiveType &&
                (it.name.contains("shortcutBackground") || it.name.contains("drawBlurBehind"))
        }
        for (m in lambdas) {
            m.isAccessible = true
            ctx.module.hook(m).intercept { true }
        }
        ctx.log("Shortcuts: ${lambdas.size} blur state lambdas forced on")
    }

    private fun drawFrosted(ctx: HookContext, provider: Class<*>) {
        val drawScopeClass = ctx.findClass("androidx.compose.ui.graphics.drawscope.DrawScope")
        val getSize = drawScopeClass.getMethod("getSize-NH-jbRc")
        val getDrawContext = drawScopeClass.getMethod("getDrawContext")
        val getCanvas = ctx.findClass("androidx.compose.ui.graphics.drawscope.DrawContext").getMethod("getCanvas")
        val nativeCanvas = ctx.findClass("androidx.compose.ui.graphics.AndroidCanvas_androidKt")
            .getMethod("getNativeCanvas", ctx.findClass("androidx.compose.ui.graphics.Canvas"))

        val backdropProviderClass = ctx.findClass(BACKDROP_PROVIDER)
        val drawableClass = ctx.findClass(io.github.kev1nweng.nothingkit.xposed.util.LucentBlur.DRAWABLE)
        val clipRadius = drawableClass.getMethod("setClipRadius", Float::class.javaPrimitiveType)
        val updateOffset = drawableClass.getMethod("updateOffset", Float::class.javaPrimitiveType, Float::class.javaPrimitiveType)
        val animateEntrance = drawableClass.getMethod("setAnimateEntrance", Boolean::class.javaPrimitiveType)
        val completeNow = drawableClass.getMethod("completeTransitionNow")
        val onTheme = runCatching { drawableClass.getMethod("onThemeChanged") }.getOrNull()
        val constructor = drawableClass.constructors.first { it.parameterCount == 2 && Context::class.java.isAssignableFrom(it.parameterTypes[0]) }

        // The callback is a synthetic lambda of the provider; its number is build-specific, so fall back to
        // its shape: (…, viewModel, …, DrawScope) -> Unit named after drawBlurBehind.
        val drawer: Method = provider.declaredMethods.firstOrNull { it.name.contains("lambda$49\$lambda$48") }
            ?: provider.declaredMethods.firstOrNull {
                it.name.startsWith("drawBlurBehind\$lambda") && it.parameterCount == 6 && drawScopeClass.isAssignableFrom(it.parameterTypes[5])
            }
            ?: error("the draw callback of drawBlurBehind not found")
        drawer.isAccessible = true

        fun app(): Context? = runCatching {
            Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null) as Application?
        }.getOrNull()

        fun backdrop(): Any? = runCatching {
            val companion = backdropProviderClass.getField("Companion").get(null)
            companion.javaClass.getMethod("getInstance").invoke(companion)
        }.getOrNull()

        ctx.module.hook(drawer).intercept { chain ->
            runCatching {
                val scope = chain.getArg(5)!!
                val view = chain.getArg(3)
                val canvas = nativeCanvas.invoke(null, getCanvas.invoke(getDrawContext.invoke(scope))) as Canvas
                val context = app() ?: return@runCatching
                val mode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
                if (lastUiMode != -1 && lastUiMode != mode) {
                    listOfNotNull(left, right).forEach { d -> onTheme?.invoke(d) }
                    left = null; right = null
                }
                lastUiMode = mode

                val bits = getSize.invoke(scope) as Long
                val w = Float.fromBits((bits shr 32).toInt())
                val h = Float.fromBits(bits.toInt())
                val radius = minOf(w, h) / 2f

                // Where the button is on screen, so the backdrop lines up with the wallpaper.
                canvas.getMatrix(matrix)
                matrix.getValues(values)
                var x = values[Matrix.MTRANS_X]
                var y = values[Matrix.MTRANS_Y]
                val clip = canvas.clipBounds
                if (x == 0f && clip != null && clip.left > 0) { x = clip.left.toFloat(); y = clip.top.toFloat() }
                val id = view.toString()
                val isLeft = !(x > 500f || id.contains("end") || id.contains("camera") || id.contains("qr"))

                var frosted = if (isLeft) left else right
                if (frosted == null) {
                    val source = backdrop()
                    if (source != null) {
                        frosted = (constructor.newInstance(context, source) as Drawable).also { d ->
                            d.callback = null
                            animateEntrance.invoke(d, false)
                            completeNow.invoke(d)
                            onTheme?.invoke(d)
                        }
                        if (isLeft) left = frosted else right = frosted
                    }
                }
                if (frosted != null) {
                    clipRadius.invoke(frosted, radius)
                    updateOffset.invoke(frosted, x, y)
                    frosted.setBounds(0, 0, w.toInt(), h.toInt())
                    frosted.draw(canvas)
                } else {
                    fallbackPaint.color = if (GlassRim.isDark(context)) 0x33FFFFFF else 0x33000000
                    canvas.drawCircle(w / 2f, h / 2f, radius, fallbackPaint)
                }
                if (GlassRim.enabled) GlassRim.draw(canvas, context, 0f, 0f, w, h, radius)
            }.onFailure { ctx.logError("Shortcuts: frosted draw", it) }
            null
        }
        ctx.log("Shortcuts: frosted backdrop hooked at ${drawer.name}")
    }
}
