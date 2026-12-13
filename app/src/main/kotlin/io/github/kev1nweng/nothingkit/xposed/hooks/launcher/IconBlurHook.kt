package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import com.nothing.bluricons.XposedInit
import io.github.kev1nweng.nothingkit.legacy.XC_LoadPackage
import io.github.kev1nweng.nothingkit.legacy.XposedBridge
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext

/** Frosted glass behind app icons: NothingBlurIcons, run through the legacy adapter. */
object IconBlurHook : Hook {
    override val feature = Features.ICON_BLUR

    override fun install(ctx: HookContext) {
        XposedBridge.attach(ctx.module)
        XposedInit().handleLoadPackage(XC_LoadPackage.LoadPackageParam(ctx.packageName, ctx.classLoader))
    }
}
