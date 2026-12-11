package com.amirjon.smarthome

/**
 * Finds the assistant's name ("Ultron") at the start of a recognized sentence and returns what
 * follows it. Speech recognizers spell the name many ways, so near matches are accepted.
 * Pure Kotlin (unit-tested).
 */
object WakeWord {

    /** [command] is the text after the name ("turn on the light"), empty if only the name was said. */
    class Hit(val command: String)

    private val aliases = setOf("ultron", "ultrone", "ultran", "ultren", "altron", "ultrun", "ультрон", "алтрон", "ультран", "ультрой", "ултрон", "ultronn", "ultr")
    private val fillers = setOf("hey", "hi", "ok", "okay", "hello", "yo", "эй", "привет", "хей", "окей", "ey", "salom", "hoy")

    private fun tokens(s: String) = s.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }

    private fun distance(a: String, b: String): Int {
        val d = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) d[i][0] = i
        for (j in 0..b.length) d[0][j] = j
        for (i in 1..a.length) for (j in 1..b.length)
            d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
        return d[a.length][b.length]
    }

    private fun isName(tok: String) = tok in aliases || (tok.length in 5..8 && distance(tok, "ultron") <= 1)

    fun detect(text: String): Hit? {
        val t = tokens(text)
        if (t.isEmpty()) return null
        // "ultra on" is how some recognizers hear "Ultron"
        var i = 0
        while (i < t.size && i < 2 && t[i] in fillers) i++
        if (i >= t.size) return null
        val skip = when {
            isName(t[i]) -> 1
            t[i] == "ultra" && i + 1 < t.size && t[i + 1] == "on" -> 2
            else -> return null
        }
        return Hit(t.drop(i + skip).joinToString(" "))
    }
}
