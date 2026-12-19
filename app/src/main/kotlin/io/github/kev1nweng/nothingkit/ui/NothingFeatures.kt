package io.github.kev1nweng.nothingkit.ui

import android.content.Context
import androidx.annotation.StringRes
import io.github.kev1nweng.nothingkit.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.math.BigInteger

/**
 * Nothing's per-phone feature bits, as Nothing Tweaks flips them
 * (github.com/GHOSTxASR/Nothing-tweaks, MIT): the framework asks `NtFeatures` which features this
 * phone has, from a mask of base ^ per-product diffs ^ the override in `persist.sys.config.custom`.
 * A feature is switched by flipping its bit in the override. Nothing Tweaks writes it through
 * NothingProxy because an app can't; with root it is written directly.
 *
 * Bit numbers differ between firmware builds, so they are read from the phone's own framework.jar
 * ([DexFeatures]) and never hard-coded. Takes effect after a reboot.
 */
object NothingFeatures {
    private const val OVERRIDE_PROP = "persist.sys.config.custom"
    private const val BASE_PROP = "ro.build.nothing.feature.base"

    class Feature(val name: String, @param:StringRes val title: Int, @param:StringRes val summary: Int)

    /** The two Nothing Tweaks has tested on a Phone (3a). */
    val ALL = listOf(
        Feature("NTF_ESSENTIAL_VOICE", R.string.ntf_essential_voice_title, R.string.ntf_essential_voice_summary),
        Feature("NTF_SUPPORT_BACKGROUND_BLUR_LITE", R.string.ntf_blur_lite_title, R.string.ntf_blur_lite_summary),
    )

    class State(val ids: Map<String, Int>, val effective: BigInteger, val override: BigInteger) {
        fun on(feature: Feature): Boolean = ids[feature.name]?.let { effective.testBit(it) } == true
        fun known(feature: Feature): Boolean = ids.containsKey(feature.name)
        fun overridden(feature: Feature): Boolean = ids[feature.name]?.let { override.testBit(it) } == true
    }

    sealed interface Result {
        class Ok(val state: State) : Result
        data object NoRoot : Result
        data object NotNothing : Result
        class Failed(val message: String) : Result
    }

    private suspend fun prop(name: String) = RootShell.output("getprop $name").orEmpty()

    private fun mask(value: String): BigInteger {
        val hex = value.replace("0x", "").replace("L", "").trim()
        return if (hex.isEmpty()) BigInteger.ZERO else BigInteger(hex, 16)
    }

    private suspend fun table(context: Context): Map<String, Int> = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences("nothing_features", Context.MODE_PRIVATE)
        val fingerprint = prop("ro.build.fingerprint")
        if (fingerprint.isNotEmpty() && fingerprint == prefs.getString("fingerprint", null)) {
            val json = JSONObject(prefs.getString("table", "{}")!!)
            val cached = json.keys().asSequence().associateWith { json.getInt(it) }
            if (cached.isNotEmpty()) return@withContext cached
        }
        val read = DexFeatures.read("/system/framework/framework.jar")
        if (read.isNotEmpty()) prefs.edit().putString("fingerprint", fingerprint).putString("table", JSONObject(read as Map<*, *>).toString()).apply()
        read
    }

    /** What the framework computes for this phone right now (the same xors as `NtFeatures`). */
    suspend fun read(context: Context): Result {
        if (RootShell.output("id -u") == null) return Result.NoRoot
        if (prop("ro.product.brand") != "Nothing") return Result.NotNothing
        return runCatching {
            val ids = table(context)
            if (ids.isEmpty()) return Result.Failed("No feature table in framework.jar")
            val override = mask(prop(OVERRIDE_PROP))
            var effective = mask(prop(BASE_PROP))
            effective = effective.xor(mask(prop("ro.build.nothing.feature.diff.product." + prop("ro.product.name"))))
            effective = effective.xor(mask(prop("ro.build.nothing.feature.diff.device." + prop("ro.product.device"))))
            effective = effective.xor(override)
            if (prop("ro.boot.pbid").equals("pro", ignoreCase = true)) {
                effective = effective.xor(mask(prop("ro.build.nothing.feature.diff.plus." + prop("ro.product.device"))))
            }
            if (prop("ro.product.os.cmf").equals("true", ignoreCase = true)) {
                effective = effective.xor(mask(prop("ro.build.nothing.feature.diff.os.cmf")))
            }
            effective = effective.xor(mask(prop("persist.custom")))
            Result.Ok(State(ids, effective, override)) as Result
        }.getOrElse { Result.Failed(it.message ?: it.javaClass.simpleName) }
    }

    /** Switches [feature] on or off by flipping its override bit when the effective bit differs. */
    suspend fun set(state: State, feature: Feature, on: Boolean): Boolean {
        val id = state.ids[feature.name] ?: return false
        if (state.effective.testBit(id) == on) return true
        return write(state.override.flipBit(id))
    }

    /** Clears this app's bits again: back to how the phone shipped. */
    suspend fun revert(state: State): Boolean {
        var next = state.override
        for (feature in ALL) state.ids[feature.name]?.let { next = next.clearBit(it) }
        return next == state.override || write(next)
    }

    private suspend fun write(mask: BigInteger): Boolean {
        val value = "0x" + mask.toString(16) + "L"
        for (command in listOf("setprop $OVERRIDE_PROP $value", "resetprop -p $OVERRIDE_PROP $value")) {
            RootShell.output(command)
            if (mask(prop(OVERRIDE_PROP)) == mask) return true
        }
        return false
    }

    suspend fun reboot(): Boolean = RootShell.run("svc power reboot || reboot")
}
