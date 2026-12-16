package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.content.SharedPreferences
import com.nothing.layer.IconsBlurHook
import io.github.kev1nweng.nothingkit.legacy.XC_LoadPackage
import io.github.kev1nweng.nothingkit.legacy.XposedBridge
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.IconGlass
import io.github.kev1nweng.nothingkit.shared.ModulePrefs
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext

/** Frosted glass icons: the built-in NothingLayer icon engine, through the libxposed adapter. */
object IconBlurHook : Hook {
    override val feature = Features.ICON_BLUR

    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        if (key == null || key in ICON_PREFERENCE_KEYS) push(prefs)
    }

    private val ICON_PREFERENCE_KEYS = setOf(
        IconGlass.HOME_FROSTED,
        IconGlass.HOME_FOLDERS,
        IconGlass.HOME_DRAG,
        IconGlass.HOME_STYLE,
        IconGlass.HOME_SCALE,
        IconGlass.HOME_CONTRAST,
        IconGlass.DRAWER_FROSTED,
        IconGlass.DRAWER_STYLE,
        IconGlass.DRAWER_SCALE,
        IconGlass.DRAWER_CONTRAST,
    )

    override fun install(ctx: HookContext) {
        XposedBridge.attach(ctx.module)
        val prefs = runCatching { ctx.module.getRemotePreferences(ModulePrefs.GROUP) }
            .onFailure { ctx.logError("Icon glass preferences unavailable", it) }
            .getOrNull()
        if (prefs != null) {
            push(prefs)
            prefs.registerOnSharedPreferenceChangeListener(listener)
        }
        if (ctx.packageName == Packages.ICON_GEN) {
            IconsBlurHook.hookIconGen(XC_LoadPackage.LoadPackageParam(ctx.packageName, ctx.classLoader))
        } else {
            IconsBlurHook.initLauncher(ctx.classLoader)
        }
    }

    private fun push(prefs: SharedPreferences) {
        IconsBlurHook.updatePrefs(
            prefs.getBoolean(IconGlass.HOME_FROSTED, true),
            prefs.getBoolean(IconGlass.HOME_FOLDERS, true),
            prefs.getBoolean(IconGlass.HOME_DRAG, true),
            prefs.getBoolean(IconGlass.DRAWER_FROSTED, true),
            prefs.getString(IconGlass.HOME_STYLE, IconGlass.MONOCHROME),
            prefs.getInt(IconGlass.HOME_SCALE, IconGlass.DEFAULT_SCALE),
            prefs.getInt(IconGlass.HOME_CONTRAST, IconGlass.DEFAULT_CONTRAST),
            prefs.getString(IconGlass.DRAWER_STYLE, IconGlass.MONOCHROME),
            prefs.getInt(IconGlass.DRAWER_SCALE, IconGlass.DEFAULT_SCALE),
            prefs.getInt(IconGlass.DRAWER_CONTRAST, IconGlass.DEFAULT_CONTRAST),
        )
    }
}
