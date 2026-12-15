package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.content.res.Resources
import android.util.SparseIntArray
import android.util.TypedValue
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * Nothing OS 2611271550's launcher was built against another framework: its resources that point
 * at hidden framework dimens (`@*android:dimen/…`) carry ids that are 9–13 off on this build's
 * `framework-res`. `taskbar_stashed_size` (the gesture handle's strip, 24dp) reads
 * `status_bar_system_icon_size` (15dp), so the handle, centered in that strip
 * (`StashedHandleViewController`'s outline), sat 4.5dp lower than before, and the gesture strip
 * reported to apps shrank with it. The others: `taskbar_size` (`status_bar_system_icon_intrinsic_size`),
 * `taskbar_phone_size` (a watch-only letter spacing), `taskbar_phone_rounded_corner_content_margin`
 * (a resolver height, 300dp) and `config_wallpaperMaxScale` (17).
 *
 * Each such launcher resource is read from the framework dimen it was meant to name, by name.
 * Only where the reference is wrong: a launcher built right is left alone.
 */
object LauncherSystemDimensHook : Hook {
    override val feature = Features.LAUNCHER_SYSTEM_DIMENS
    override val targets = setOf(Packages.NOTHING_LAUNCHER)

    /** Launcher dimen → the framework dimen it references in AOSP. */
    private val NAMES = mapOf(
        "taskbar_stashed_size" to "taskbar_stashed_size",
        "taskbar_size" to "taskbar_frame_height",
        "taskbar_phone_size" to "navigation_bar_frame_height",
        "taskbar_phone_rounded_corner_content_margin" to "rounded_corner_content_padding",
        "config_wallpaperMaxScale" to "config_wallpaperMaxScale",
    )

    /** Launcher id → framework id; null until the first read resolves it. */
    @Volatile
    private var redirect: SparseIntArray? = null
    private var resolving = false

    override fun install(ctx: HookContext) {
        val impl = Class.forName("android.content.res.ResourcesImpl")
        val getValue = impl.getDeclaredMethod("getValue", Int::class.javaPrimitiveType, TypedValue::class.java, Boolean::class.javaPrimitiveType)
        val getIdentifier = impl.getDeclaredMethod("getIdentifier", String::class.java, String::class.java, String::class.java).apply { isAccessible = true }
        ctx.module.hook(getValue).intercept { chain ->
            val id = chain.getArg(0) as Int
            // Only the app's own package (0x7f) can need it.
            if (id ushr 24 != 0x7f) return@intercept chain.proceed()
            val map = redirect ?: synchronized(this) {
                redirect ?: if (resolving) null else {
                    resolving = true
                    try {
                        resolve(ctx, chain.thisObject, getIdentifier, getValue).also { redirect = it }
                    } finally {
                        resolving = false
                    }
                }
            } ?: return@intercept chain.proceed()
            val to = map.get(id, 0)
            if (to == 0) return@intercept chain.proceed()
            val args = chain.args.toTypedArray()
            args[0] = to
            chain.proceed(args)
        }
    }

    private fun resolve(ctx: HookContext, impl: Any, getIdentifier: java.lang.reflect.Method, getValue: java.lang.reflect.Method): SparseIntArray {
        val map = SparseIntArray()
        val system = Resources.getSystem()
        for ((own, android) in NAMES) {
            runCatching {
                val from = getIdentifier.invoke(impl, own, "dimen", Packages.NOTHING_LAUNCHER) as Int
                val to = system.getIdentifier(android, "dimen", "android")
                if (from == 0 || to == 0) return@runCatching
                val raw = TypedValue()
                getValue.invoke(impl, from, raw, false)
                if (raw.type != TypedValue.TYPE_REFERENCE || raw.data == to) return@runCatching
                map.put(from, to)
                ctx.log("Launcher dimen $own read from android:dimen/$android (its reference 0x${Integer.toHexString(raw.data)} is ${runCatching { system.getResourceEntryName(raw.data) }.getOrDefault("?")})")
            }.onFailure { ctx.logError("Launcher dimen $own not checked", it) }
        }
        return map
    }
}
