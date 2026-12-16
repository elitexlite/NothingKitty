package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.drawable.Drawable
import android.view.View
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.IconGlass
import io.github.kev1nweng.nothingkit.shared.ModulePrefs
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.util.concurrent.ConcurrentHashMap

/**
 * The app drawer's search bar, the hidden apps button and the hidden apps page keep a solid
 * background of their own, so the frosted drawer behind them doesn't show. Views whose id or class
 * name contains one of [IconGlass.DRAWER_NAMES] (the defaults plus the user's own) get their
 * background alpha lowered to the 45% of the drawer's cards, once attached inside the launcher
 * proper (not its settings).
 *
 * Names are matched, not classes: this launcher's drawer is partly obfuscated Compose, and the view
 * names are the part that stays put.
 */
object DrawerGlassHook : Hook {
    override val feature = Features.DRAWER_GLASS_EXTRAS

    private const val ALPHA = 115

    @Volatile private var names: List<String> = IconGlass.DEFAULT_DRAWER_NAMES
    private val byId = ConcurrentHashMap<Int, Boolean>()
    private val byClass = ConcurrentHashMap<Class<*>, Boolean>()

    // The prefs object holds its listeners weakly: keep this one.
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, _ -> read(prefs) }

    override fun install(ctx: HookContext) {
        runCatching { ctx.module.getRemotePreferences(ModulePrefs.GROUP) }.getOrNull()?.let {
            read(it)
            it.registerOnSharedPreferenceChangeListener(listener)
        }
        val attach = View::class.java.getDeclaredMethod("onAttachedToWindow")
        ctx.module.hook(attach).intercept { chain ->
            val result = chain.proceed()
            (chain.thisObject as? View)?.let(::glassify)
            result
        }
        val setBackground = View::class.java.getDeclaredMethod("setBackground", Drawable::class.java)
        ctx.module.hook(setBackground).intercept { chain ->
            val result = chain.proceed()
            (chain.thisObject as? View)?.takeIf { it.isAttachedToWindow }?.let(::glassify)
            result
        }
        ctx.log("Drawer glass: matching ${names.joinToString()}")
    }

    private fun read(prefs: SharedPreferences) {
        val extra = prefs.getString(IconGlass.DRAWER_NAMES, "").orEmpty()
            .split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        names = (IconGlass.DEFAULT_DRAWER_NAMES + extra).distinct()
        byId.clear()
        byClass.clear()
    }

    private fun matches(view: View): Boolean {
        val id = view.id
        if (id != View.NO_ID) {
            byId[id]?.let { return it }
            val name = runCatching { view.resources.getResourceEntryName(id) }.getOrNull()?.lowercase()
            val hit = name != null && names.any { it in name }
            if (hit) return true.also { byId[id] = true }
            byId[id] = false
        }
        return byClass.getOrPut(view.javaClass) {
            val simple = view.javaClass.simpleName.lowercase()
            names.any { it in simple }
        }
    }

    private fun glassify(view: View) {
        val background = view.background ?: return
        if (background.alpha <= ALPHA || !matches(view) || inSettings(view.context)) return
        background.mutate().alpha = ALPHA
    }

    /** The launcher's own settings screens share the process but must keep their solid rows. */
    private fun inSettings(context: Context): Boolean {
        var c: Context? = context
        while (c is ContextWrapper) {
            if (c is android.app.Activity) return c.javaClass.name.contains("Settings")
            c = c.baseContext
        }
        return false
    }
}
