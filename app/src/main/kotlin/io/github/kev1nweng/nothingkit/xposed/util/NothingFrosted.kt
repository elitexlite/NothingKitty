package io.github.kev1nweng.nothingkit.xposed.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.reflect.Constructor
import java.lang.reflect.Method

/**
 * Nothing's frosted backdrop: a pre-blurred copy of the wallpaper that the lockscreen widgets draw
 * through `FrostedBackdropDrawable`, which cuts out the part behind a screen position. It needs no
 * system window blur, so it works where that is off.
 *
 * [Frosted] renders that cut-out into a bitmap the size of any view, for shaders to sample.
 */
object NothingFrosted {
    private const val PROVIDER = "com.nothing.cardhost.frosted.FrostedBackdropProvider"

    class Kit(
        private val constructor: Constructor<*>,
        private val provider: Class<*>,
        private val clipRadius: Method,
        private val updateOffset: Method,
        private val animateEntrance: Method,
        private val completeNow: Method,
        private val onTheme: Method?,
    ) {
        /** One per view: each keeps its own drawable, so a theme change can refresh them all. */
        fun frosted(context: Context): Frosted? = runCatching {
            val companion = provider.getField("Companion").get(null)
            val source = companion.javaClass.getMethod("getInstance").invoke(companion) ?: return null
            val drawable = constructor.newInstance(context, source) as Drawable
            drawable.callback = null
            animateEntrance.invoke(drawable, false)
            completeNow.invoke(drawable)
            onTheme?.invoke(drawable)
            Frosted(drawable, this)
        }.getOrNull()

        internal fun draw(drawable: Drawable, canvas: Canvas, w: Int, h: Int, x: Float, y: Float) {
            clipRadius.invoke(drawable, 0f)
            updateOffset.invoke(drawable, x, y)
            drawable.setBounds(0, 0, w, h)
            drawable.draw(canvas)
        }

        internal fun refreshTheme(drawable: Drawable) {
            onTheme?.invoke(drawable)
        }
    }

    class Frosted internal constructor(private val drawable: Drawable, private val kit: Kit) {
        private var bitmap: Bitmap? = null

        /** The backdrop behind a [w] x [h] rect whose top left is at [x], [y] on the screen. */
        fun backdrop(w: Int, h: Int, x: Float, y: Float): Bitmap? = runCatching {
            val target = bitmap?.takeIf { it.width == w && it.height == h }
                ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bitmap = it }
            target.eraseColor(0)
            kit.draw(drawable, Canvas(target), w, h, x, y)
            target
        }.getOrNull()

        fun themeChanged() = kit.refreshTheme(drawable)
    }

    /** Null where this firmware has no frosted backdrop (the classes are Nothing's). */
    fun kit(ctx: HookContext, drawableName: String = LucentBlur.DRAWABLE): Kit? = runCatching {
        val provider = ctx.findClass(PROVIDER)
        val drawable = ctx.findClass(drawableName)
        val float = Float::class.javaPrimitiveType
        Kit(
            constructor = drawable.constructors.first { it.parameterCount == 2 && Context::class.java.isAssignableFrom(it.parameterTypes[0]) },
            provider = provider,
            clipRadius = drawable.getMethod("setClipRadius", float),
            updateOffset = drawable.getMethod("updateOffset", float, float),
            animateEntrance = drawable.getMethod("setAnimateEntrance", Boolean::class.javaPrimitiveType),
            completeNow = drawable.getMethod("completeTransitionNow"),
            onTheme = runCatching { drawable.getMethod("onThemeChanged") }.getOrNull(),
        )
    }.onFailure { ctx.logError("Frosted backdrop classes not found", it) }.getOrNull()
}
