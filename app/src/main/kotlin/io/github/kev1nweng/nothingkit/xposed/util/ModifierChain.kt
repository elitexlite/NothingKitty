package io.github.kev1nweng.nothingkit.xposed.util

/**
 * A Compose `Modifier` chain built with `then` (`androidx.compose.ui.CombinedModifier(outer, inner)`).
 *
 * A composable restarted on its own (`$changed` bit 0) is called again with the modifier it got
 * last time, ours already in it: a hook that appends again stacks its modifier (two translating
 * graphics layers moved a QS tile twice as far, the wrong way).
 */
object ModifierChain {
    @Volatile
    private var fields: Pair<java.lang.reflect.Field, java.lang.reflect.Field>? = null

    /** Whether [element] is [modifier] or anywhere in its chain (compared by identity). */
    fun contains(modifier: Any?, element: Any): Boolean {
        if (modifier == null) return false
        if (modifier === element) return true
        val cls = modifier.javaClass
        if (cls.name != "androidx.compose.ui.CombinedModifier") return false
        val (outer, inner) = fields ?: (cls.getDeclaredField("outer").apply { isAccessible = true } to
            cls.getDeclaredField("inner").apply { isAccessible = true }).also { fields = it }
        return contains(outer.get(modifier), element) || contains(inner.get(modifier), element)
    }
}
