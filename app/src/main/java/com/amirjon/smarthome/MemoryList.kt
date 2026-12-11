package com.amirjon.smarthome

/** Who the assistant is and who it talks to. Built in: always known, cannot be deleted. */
object Identity {
    const val AI_NAME = "Ultron"
    /** Who built the assistant. The user's own name is asked for on first launch and kept in Settings, not here. */
    const val CREATOR = "Amirjon"

    val builtIn: List<String> = listOf(
        "The assistant's name is $AI_NAME.",
        "$AI_NAME was created by $CREATOR."
    )

    /** Cleans a typed name: letters, spaces, hyphen and apostrophe only, at most 30 characters, first letter capital. */
    fun cleanName(raw: String): String {
        val kept = raw.filter { it.isLetter() || it == ' ' || it == '-' || it == '\'' }.trim().replace(Regex("\\s+"), " ").take(30).trim()
        return kept.replaceFirstChar { it.uppercase() }
    }
}

/**
 * The assistant's long-term memory as a plain list of short facts. Pure Kotlin (unit-tested); the
 * file handling lives in [MemoryStore]. Rules: facts are short, duplicates are not stored twice,
 * anything that looks like a password or API key is refused, and the list has a size cap so the
 * prompt stays small and fast.
 */
class MemoryList(private val max: Int = 60) {

    data class Item(val id: Long, val text: String, val ts: Long)

    sealed class AddResult {
        class Added(val item: Item) : AddResult()
        class Updated(val item: Item) : AddResult()
        class Duplicate(val item: Item) : AddResult()
        object Full : AddResult()
        class Rejected(val reason: String) : AddResult()
    }

    private val items = ArrayList<Item>()
    private var nextId = 1L

    fun all(): List<Item> = items.toList()
    fun size() = items.size

    fun load(list: List<Item>) {
        items.clear()
        items.addAll(list)
        nextId = (items.maxOfOrNull { it.id } ?: 0L) + 1
    }

    fun clear() = items.clear()

    fun add(raw: String, now: Long = System.currentTimeMillis()): AddResult {
        val text = clean(raw)
        if (text.length < 3) return AddResult.Rejected("There is nothing to remember in that.")
        if (looksSecret(text)) return AddResult.Rejected("It looks like a password or secret key, which I never store.")
        val n = normalize(text)
        for ((i, it) in items.withIndex()) {
            val on = normalize(it.text)
            if (on == n || on.contains(n)) return AddResult.Duplicate(it)
            if (n.contains(on)) { // the new version says more: replace the old one
                val updated = Item(it.id, text, now)
                items[i] = updated
                return AddResult.Updated(updated)
            }
        }
        if (items.size >= max) return AddResult.Full
        val item = Item(nextId++, text, now)
        items.add(item)
        return AddResult.Added(item)
    }

    fun removeById(id: Long): Boolean = items.removeAll { it.id == id }

    /** Facts that contain every word of [query]. */
    fun find(query: String): List<Item> {
        val words = tokens(query)
        if (words.isEmpty()) return emptyList()
        return items.filter { val t = normalize(it.text); words.all { w -> t.contains(w) } }
    }

    /** Prompt text: one line per fact, newest last, capped in size. */
    fun promptLines(maxChars: Int = 3000): String {
        val sb = StringBuilder()
        for (it in items) {
            val line = "- ${it.text}\n"
            if (sb.length + line.length > maxChars) break
            sb.append(line)
        }
        return sb.toString().trimEnd()
    }

    companion object {
        const val MAX_FACT_CHARS = 220

        fun clean(s: String): String = s.replace(Regex("\\s+"), " ").trim().take(MAX_FACT_CHARS)

        /** Lowercase letters and digits (any language), single spaces. */
        fun normalize(s: String): String =
            s.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

        private fun tokens(s: String): List<String> = normalize(s).split(' ').filter { it.length >= 2 }

        fun looksSecret(text: String): Boolean {
            if (Regex("AIza[0-9A-Za-z_\\-]{20,}").containsMatchIn(text)) return true
            if (Regex("\\bsk-[A-Za-z0-9_\\-]{16,}").containsMatchIn(text)) return true
            if (Regex("Bearer\\s+[A-Za-z0-9_\\-.]{20,}").containsMatchIn(text)) return true
            val l = text.lowercase()
            val hint = listOf("password", "passcode", "parol", "пароль", "api key", "secret key", "private key")
            if (hint.any { l.contains(it) } && Regex("[A-Za-z0-9_\\-]{8,}").findAll(text).any { m -> m.value.any { c -> c.isDigit() } && m.value.any { c -> c.isLetter() } }) return true
            return false
        }
    }
}
