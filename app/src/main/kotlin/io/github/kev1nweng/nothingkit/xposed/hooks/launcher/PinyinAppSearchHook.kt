package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import io.github.kev1nweng.nothingkit.xposed.dex.DexQueries
import java.util.concurrent.ConcurrentHashMap

/**
 * Pinyin for app search: Essential Search's app category and the drawer's search both rank apps by
 * one score (`DexQueries.APP_NAME_SCORE`, ≥ 0.9 a hit) that only compares characters, so 微信 is
 * found by 微 but never by `weixin`. Where that score misses and the name has Chinese characters,
 * a query of Latin letters and digits is matched against the name's syllables (ICU's `Han-Latin`,
 * tones dropped; Latin words and numbers in the name are syllables too): from some syllable on,
 * each takes a prefix of its own (at least its first letter) and the prefixes, in order, spell the
 * query. So full pinyin, initials and any mix match (`wx`, `weix`, `wxin`, `weixin` → 微信), and so
 * does a later word (`yinle` → QQ音乐). Scores: whole syllables from the start 1.2 (stock's exact
 * prefix), any prefix match from the start 1.15, from a later syllable 1.0 (queries of two letters
 * or more). Polyphones get ICU's one reading. Runs on the launcher's model thread.
 */
object PinyinAppSearchHook : Hook {
    override val feature = Features.PINYIN_APP_SEARCH
    override val targets = setOf(Packages.NOTHING_LAUNCHER)

    private const val HIT = 0.9f
    private const val CACHE_MAX = 4096

    private val transliterator by lazy {
        android.icu.text.Transliterator.getInstance("Han-Latin; Latin-ASCII; Lower")
    }
    private val syllableOf = ConcurrentHashMap<Char, String>()
    private val tokensOf = ConcurrentHashMap<String, List<String>>()

    override fun install(ctx: HookContext) {
        val stockScore = ctx.dex(DexQueries.APP_NAME_SCORE).method("score")
        ctx.module.hook(stockScore).intercept { chain ->
            val stock = chain.proceed() as Float
            if (stock >= HIT) return@intercept stock
            val keyword = chain.getArg(0) as? String ?: return@intercept stock
            val target = chain.getArg(1) as? String ?: return@intercept stock
            val pinyin: Float = runCatching { score(keyword, target) }
                .onFailure { ctx.logError("Pinyin app search failed for $target", it) }
                .getOrDefault(0f)
            if (pinyin > stock) pinyin else stock
        }
    }

    private fun isHan(c: Char) = Character.UnicodeScript.of(c.code) == Character.UnicodeScript.HAN

    /** The pinyin score of [keyword] against [target], 0 if it doesn't match. */
    private fun score(keyword: String, target: String): Float {
        if (target.none(::isHan)) return 0f
        val query = keyword.lowercase().filterNot { it.isWhitespace() }
        if (query.isEmpty() || query.any { !(it in 'a'..'z' || it in '0'..'9') }) return 0f
        val tokens = tokens(target)
        if (tokens.isEmpty()) return 0f
        // Whole syllables from the start.
        val whole = StringBuilder()
        for (t in tokens) {
            whole.append(t)
            if (whole.length >= query.length) break
        }
        if (whole.toString() == query) return 1.2f
        if (matches(tokens, 0, query)) return 1.15f
        if (query.length >= 2) for (start in 1 until tokens.size) if (matches(tokens, start, query)) return 1.0f
        return 0f
    }

    /** Whether syllables from [start] on, each giving a non-empty prefix in turn, spell [query]. */
    private fun matches(tokens: List<String>, start: Int, query: String): Boolean {
        // reach[p]: the query's first p letters are spelled by syllables up to the current one.
        var reach = BooleanArray(query.length + 1).also { it[0] = true }
        for (i in start until tokens.size) {
            val t = tokens[i]
            val next = BooleanArray(query.length + 1)
            for (p in 0 until query.length) {
                if (!reach[p]) continue
                var k = 0
                while (k < t.length && p + k < query.length && t[k] == query[p + k]) {
                    k++
                    next[p + k] = true
                }
            }
            if (next[query.length]) return true
            if (next.none { it }) return false
            reach = next
        }
        return false
    }

    /** [name]'s syllables: one per Chinese character, and each run of Latin letters or digits. */
    private fun tokens(name: String): List<String> = tokensOf[name] ?: run {
        val out = ArrayList<String>()
        val word = StringBuilder()
        fun flush() {
            if (word.isNotEmpty()) out += word.toString()
            word.setLength(0)
        }
        for (c in name) {
            when {
                isHan(c) -> {
                    flush()
                    val s = syllable(c)
                    if (s.isNotEmpty()) out += s
                }
                c in 'a'..'z' || c in '0'..'9' -> word.append(c)
                c in 'A'..'Z' -> word.append(c.lowercaseChar())
                else -> flush()
            }
        }
        flush()
        if (tokensOf.size > CACHE_MAX) tokensOf.clear()
        tokensOf[name] = out
        out
    }

    private fun syllable(c: Char): String = syllableOf.getOrPut(c) {
        transliterator.transliterate(c.toString()).filter { it in 'a'..'z' }
    }
}
