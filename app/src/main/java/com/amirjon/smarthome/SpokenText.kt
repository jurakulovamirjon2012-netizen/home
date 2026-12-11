package com.amirjon.smarthome

/**
 * Cleans assistant text before it is spoken or shown: removes markdown, links, emoji, internal
 * tags and anything that looks like raw JSON/tool output. Pure Kotlin (unit-tested).
 */
object SpokenText {

    private val link = Regex("\\[([^\\]]+)\\]\\((?:[^)]+)\\)")
    private val url = Regex("https?://\\S+|www\\.\\S+")
    private val tag = Regex("<<[^>]*>>|\\[\\[[^\\]]*\\]\\]")
    private val jsonBlock = Regex("\\{[^\\{\\}]*\":[^\\{\\}]*\\}")
    private val bullet = Regex("(?m)^\\s*(?:[-*•]|\\d+[.)])\\s+")
    private val spaces = Regex("[ \\t\\u00A0]+")

    fun clean(raw: String): String {
        var s = raw
        s = link.replace(s, "$1")
        s = url.replace(s, "")
        s = tag.replace(s, "")
        s = jsonBlock.replace(s, "")
        s = bullet.replace(s, "")
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            i += Character.charCount(cp)
            when {
                cp == '*'.code || cp == '#'.code || cp == '`'.code || cp == '~'.code -> {}
                cp == '_'.code -> sb.append(' ')
                cp in 0x1F000..0x1FAFF || cp in 0x2600..0x27BF || cp in 0x2B00..0x2BFF ||
                    cp == 0xFE0F || cp == 0x200D || cp in 0x1F1E6..0x1F1FF -> {}
                else -> sb.appendCodePoint(cp)
            }
        }
        return spaces.replace(sb.toString(), " ").replace(Regex(" ?\\n ?"), "\n").trim()
    }

    /** Same as [clean] but flattens line breaks, for a single spoken sentence. */
    fun forSpeech(raw: String): String = clean(raw).replace('\n', ' ').replace(spaces, " ").trim()

    /** True when the sentence contains something that can actually be pronounced. */
    fun isSpeakable(s: String): Boolean = s.any { it.isLetterOrDigit() }
}
