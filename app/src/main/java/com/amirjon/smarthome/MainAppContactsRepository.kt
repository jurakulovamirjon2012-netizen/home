package com.amirjon.smarthome

import android.content.Context
import com.amirjon.callcore.IdFormat
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale
import java.util.UUID

/** A receiver saved in the Main App's own phonebook (not the Android contacts). */
data class CallContact(val id: String, val name: String, val number: String, val createdAt: Long = System.currentTimeMillis())

/**
 * The Main App phonebook: receiver numbers with custom names ("739104" = "Living Room").
 * Stored privately in SharedPreferences as JSON. Resolves "call <name>" by voice or text.
 */
class MainAppContactsRepository(ctx: Context) {
    private val sp = ctx.applicationContext.getSharedPreferences("main_phonebook", Context.MODE_PRIVATE)

    sealed class SaveResult {
        data class Ok(val contact: CallContact) : SaveResult()
        data class Invalid(val reason: String) : SaveResult()
    }

    fun all(): List<CallContact> = load().sortedBy { it.name.lowercase(Locale.ROOT) }

    fun byNumber(number: String): CallContact? = load().firstOrNull { it.number == IdFormat.normalize(number) }

    fun byId(id: String): CallContact? = load().firstOrNull { it.id == id }

    /** Adds or updates (when [existingId] is given). Names and numbers must be unique. */
    @Synchronized
    fun save(name: String, number: String, existingId: String? = null): SaveResult {
        val n = name.trim().replace(Regex("\\s+"), " ")
        val num = IdFormat.normalize(number)
        if (n.isEmpty()) return SaveResult.Invalid("Enter a name, for example \"Living Room\".")
        if (n.length > 40) return SaveResult.Invalid("The name is too long (40 characters max).")
        if (!IdFormat.isValid(num)) return SaveResult.Invalid("A receiver number has 6 to 8 digits and does not start with 0.")
        val list = load().toMutableList()
        if (list.any { it.id != existingId && ContactMatcher.norm(it.name) == ContactMatcher.norm(n) })
            return SaveResult.Invalid("\"$n\" is already in your phonebook.")
        list.firstOrNull { it.id != existingId && it.number == num }?.let {
            return SaveResult.Invalid("${IdFormat.pretty(num)} is already saved as \"${it.name}\".")
        }
        val c = if (existingId != null) {
            val i = list.indexOfFirst { it.id == existingId }
            if (i < 0) return SaveResult.Invalid("That contact no longer exists.")
            list[i].copy(name = n, number = num).also { list[i] = it }
        } else {
            CallContact(UUID.randomUUID().toString(), n, num).also { list += it }
        }
        store(list)
        return SaveResult.Ok(c)
    }

    @Synchronized
    fun delete(id: String) = store(load().filterNot { it.id == id })

    /** "call Friend" / "Friend" / "739104" -> the contact, or null. */
    fun resolve(spoken: String): ContactMatcher.Match? = ContactMatcher.resolve(spoken, load())

    private fun load(): List<CallContact> = try {
        val arr = JSONArray(sp.getString(KEY, "[]"))
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val num = o.optString("number")
            if (!IdFormat.isValid(num)) null
            else CallContact(o.optString("id").ifBlank { UUID.randomUUID().toString() }, o.optString("name"), num, o.optLong("createdAt"))
        }
    } catch (_: Exception) {
        emptyList()
    }

    private fun store(list: List<CallContact>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("id", it.id).put("name", it.name).put("number", it.number).put("createdAt", it.createdAt)) }
        sp.edit().putString(KEY, arr.toString()).apply()
    }

    private companion object { const val KEY = "contacts_v1" }
}

/**
 * Pure matching rules (unit-tested): case-insensitive, accent-insensitive, ignores "call / позвони /
 * qo'ng'iroq qil", "my", "the", and tolerates small speech-recognition mistakes ("living rom").
 */
object ContactMatcher {

    enum class How { NUMBER, EXACT, PREFIX, CONTAINS, FUZZY }

    data class Match(val contact: CallContact, val how: How, val ambiguous: List<CallContact> = emptyList())

    private val callWords = setOf(
        "call", "phone", "ring", "dial", "video", "voice", "please", "now",
        "позвони", "позвонить", "набери", "звони", "вызови",
        "qongiroq", "qongirok", "qil", "qiling", "qilib", "ber", "telefon"
    )
    private val filler = setOf("to", "my", "the", "a", "up", "at", "in", "мне", "моему", "моей", "в", "на", "ga", "ni", "ka", "uchun")

    fun norm(s: String): String {
        val d = Normalizer.normalize(s.lowercase(Locale.ROOT), Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")
        return d.replace(Regex("[ʻʼ’‘`´']"), "").replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
    }

    /** Strips the command words: "please call my Living Room" -> "living room". */
    fun stripCommand(text: String): String {
        val words = norm(text).split(" ").filter { it.isNotEmpty() }
        var i = 0
        while (i < words.size && (words[i] in callWords || words[i] in filler)) i++
        var end = words.size
        while (end > i && (words[end - 1] in callWords || words[end - 1] in filler)) end--   // Uzbek: "Friendga qo'ng'iroq qil"
        return words.subList(i, end).joinToString(" ").trim()
    }

    /** True when the text starts with a call verb ("call …", "позвони …", "… qo'ng'iroq qil"). */
    fun isCallCommand(text: String): Boolean {
        val w = norm(text).split(" ").filter { it.isNotEmpty() }
        if (w.isEmpty()) return false
        return w.first() in setOf("call", "phone", "ring", "dial", "позвони", "позвонить", "набери", "вызови") ||
            (w.size >= 2 && w.takeLast(2).joinToString(" ") in setOf("qongiroq qil", "qongiroq qiling"))
    }

    fun resolve(spoken: String, contacts: List<CallContact>): Match? {
        if (contacts.isEmpty()) return null
        val digits = IdFormat.normalize(spoken)
        if (digits.length in IdFormat.MIN..IdFormat.MAX) contacts.firstOrNull { it.number == digits }?.let { return Match(it, How.NUMBER) }

        val q = stripCommand(spoken)
        if (q.isEmpty()) return null
        val qq = q.removeSuffix("ga").trim()
        fun n(c: CallContact) = norm(c.name)

        contacts.filter { n(it) == q || n(it) == qq }.let { if (it.size == 1) return Match(it[0], How.EXACT) }
        contacts.filter { n(it).startsWith(q) }.let {
            if (it.size == 1) return Match(it[0], How.PREFIX)
            if (it.size > 1) return Match(it.minBy { c -> n(c).length }, How.PREFIX, it)
        }
        contacts.filter { (" " + n(it) + " ").contains(" $q ") || (q.length >= 3 && n(it).contains(q)) }.let {
            if (it.size == 1) return Match(it[0], How.CONTAINS)
            if (it.size > 1) return Match(it[0], How.CONTAINS, it)
        }
        // Fuzzy: allow about one wrong letter per 4 characters (speech recognizer typos).
        val scored = contacts.map { it to distance(n(it), q) }.sortedBy { it.second }
        val best = scored.first()
        val allowed = maxOf(1, maxOf(q.length, n(best.first).length) / 4)
        if (best.second <= allowed) {
            val ties = scored.filter { it.second == best.second }.map { it.first }
            return Match(best.first, How.FUZZY, if (ties.size > 1) ties else emptyList())
        }
        return null
    }

    /** Levenshtein distance. */
    fun distance(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(cur[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
            }
            val t = prev; prev = cur; cur = t
        }
        return prev[b.length]
    }
}
