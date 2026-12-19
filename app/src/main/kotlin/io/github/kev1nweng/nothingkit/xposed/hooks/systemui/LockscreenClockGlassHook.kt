package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.content.SharedPreferences
import android.graphics.BitmapShader
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.view.Display
import android.view.View
import android.view.ViewTreeObserver
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.IconGlass
import io.github.kev1nweng.nothingkit.shared.ModulePrefs
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.util.NothingFrosted
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * The lockscreen clock becomes frosted glass: its digits are filled with Nothing's frosted wallpaper
 * backdrop (see [NothingFrosted]) and get a lit rim, instead of a flat color.
 *
 * This is done on the clock's view, as a [RenderEffect]: the shader takes the pixels the clock draws as
 * the glyph mask, so it does not matter how the clock face draws them. Views are found by name
 * (a class or id containing "clock", plus the user's own names) and by size, so the status bar clock
 * stays as it is. The effect is dropped while the display is dozing (AOD keeps its own look).
 *
 * The AGSL follows the idea of GlassLayer's lockscreen clock glass (GPL-3.0, github.com/Mahmud0808/GlassLayer).
 */
object LockscreenClockGlassHook : Hook {
    override val feature = Features.LOCKSCREEN_CLOCK_GLASS

    /** The clock as the view draws it is the mask; only its alpha counts. */
    private const val GLASS = """
uniform shader content;
uniform shader backdrop;
uniform float edge;
uniform float veil;
uniform float rim;

half4 main(float2 xy) {
    half4 c = content.eval(xy);
    float a = c.a;
    if (a <= 0.004) return half4(0.0);
    half3 bg = backdrop.eval(xy).rgb;
    half3 glass = mix(bg, half3(1.0), half(veil));
    float n = content.eval(xy + float2(edge, 0.0)).a + content.eval(xy - float2(edge, 0.0)).a
            + content.eval(xy + float2(0.0, edge)).a + content.eval(xy - float2(0.0, edge)).a;
    float e = clamp(1.0 - n * 0.25, 0.0, 1.0);
    float lit = clamp(content.eval(xy - float2(edge, edge)).a - content.eval(xy + float2(edge, edge)).a, -1.0, 1.0);
    half3 col = glass + half3(rim * (0.45 * e + 0.30 * max(lit, 0.0))) - half3(0.12 * rim * max(-lit, 0.0));
    return half4(clamp(col, 0.0, 1.0) * a, a);
}
"""

    private val skip = listOf("statusbar", "weather", "alarm", "battery", "carrier", "notification", "smartspace")

    @Volatile private var names: List<String> = IconGlass.DEFAULT_CLOCK_NAMES
    private val states = WeakHashMap<View, State>()
    private var kit: NothingFrosted.Kit? = null
    private var logged = 0

    // The prefs object holds its listeners weakly: keep this one.
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, _ -> read(prefs) }

    private class State(val view: View, val frosted: NothingFrosted.Frosted) {
        val shader = RuntimeShader(GLASS)
        var x = Int.MIN_VALUE
        var y = Int.MIN_VALUE
        var w = 0
        var h = 0
        var applied = false
        val preDraw = ViewTreeObserver.OnPreDrawListener { update(this); true }
    }

    override fun install(ctx: HookContext) {
        kit = NothingFrosted.kit(ctx) ?: error("no frosted backdrop on this firmware")
        runCatching { ctx.module.getRemotePreferences(ModulePrefs.GROUP) }.getOrNull()?.let {
            read(it)
            it.registerOnSharedPreferenceChangeListener(listener)
        }
        ctx.module.hook(View::class.java.getDeclaredMethod("onAttachedToWindow")).intercept { chain ->
            val result = chain.proceed()
            (chain.thisObject as? View)?.let { attach(ctx, it) }
            result
        }
        ctx.module.hook(View::class.java.getDeclaredMethod("onDetachedFromWindow")).intercept { chain ->
            (chain.thisObject as? View)?.let(::detach)
            chain.proceed()
        }
        ctx.log("Clock glass: matching ${names.joinToString()}")
    }

    private fun read(prefs: SharedPreferences) {
        val extra = prefs.getString(IconGlass.CLOCK_NAMES, "").orEmpty()
            .split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        names = (IconGlass.DEFAULT_CLOCK_NAMES + extra).distinct()
        byClass.clear()
        byId.clear()
    }

    // Every view in System UI passes through here: remember the answer per class and per id.
    private val byClass = ConcurrentHashMap<Class<*>, Boolean>()
    private val byId = ConcurrentHashMap<Int, Boolean>()

    private fun matches(view: View): Boolean {
        val cls = view.javaClass
        if (byClass.getOrPut(cls) { nameMatches(cls.name.lowercase()) }) return true
        val id = view.id
        if (id == View.NO_ID) return false
        return byId.getOrPut(id) {
            nameMatches(runCatching { view.resources.getResourceEntryName(id) }.getOrNull().orEmpty().lowercase())
        }
    }

    private fun nameMatches(name: String): Boolean = name.isNotEmpty() && skip.none { it in name } && names.any { it in name }

    /** The clock itself, not a piece of it: no ancestor within a few levels matches as well. */
    private fun isClock(view: View): Boolean {
        if (!matches(view)) return false
        var p = view.parent
        var up = 0
        while (p is View && up++ < 5) {
            if (matches(p)) return false
            p = p.parent
        }
        return true
    }

    private fun attach(ctx: HookContext, view: View) {
        if (states.containsKey(view) || !matches(view) || !isClock(view)) return
        val frosted = kit?.frosted(view.context) ?: return
        val state = State(view, frosted)
        states[view] = state
        view.viewTreeObserver.addOnPreDrawListener(state.preDraw)
        if (logged++ < 8) ctx.log("Clock glass: ${view.javaClass.name} id=${view.id}")
    }

    private fun detach(view: View) {
        val state = states.remove(view) ?: return
        runCatching { view.viewTreeObserver.removeOnPreDrawListener(state.preDraw) }
        if (state.applied) view.setRenderEffect(null)
    }

    private fun update(s: State) {
        val view = s.view
        val dozing = view.display?.state?.let { it != Display.STATE_ON } == true
        val big = view.width >= view.resources.displayMetrics.density * 100f && view.height >= view.resources.displayMetrics.density * 40f
        if (dozing || !view.isShown || !big) {
            if (s.applied) { view.setRenderEffect(null); s.applied = false }
            return
        }
        val at = IntArray(2)
        view.getLocationOnScreen(at)
        if (s.applied && s.w == view.width && s.h == view.height && abs(at[0] - s.x) < 1 && abs(at[1] - s.y) < 1) return
        val backdrop = s.frosted.backdrop(view.width, view.height, at[0].toFloat(), at[1].toFloat()) ?: return
        s.x = at[0]; s.y = at[1]; s.w = view.width; s.h = view.height
        val d = view.resources.displayMetrics.density
        s.shader.setInputShader("backdrop", BitmapShader(backdrop, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP))
        s.shader.setFloatUniform("edge", 1.2f * d)
        s.shader.setFloatUniform("veil", 0.30f)
        s.shader.setFloatUniform("rim", 1.0f)
        view.setRenderEffect(RenderEffect.createRuntimeShaderEffect(s.shader, "content"))
        s.applied = true
    }
}
