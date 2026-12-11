package com.amirjon.smarthome

/**
 * Turns a spoken music request ("relaxing music", "something energetic", "jazz") into
 * genre tags understood by the radio directory. Pure Kotlin (unit-tested).
 */
object MusicQuery {

    private val filler = setOf(
        "some", "any", "a", "the", "music", "songs", "song", "play", "please", "something", "playlist",
        "tracks", "track", "radio", "station", "me", "for", "to", "listen", "put", "on", "i", "want",
        "музыку", "музыка", "включи", "песни", "musiqa", "qo'ng'iroq", "qo'yib", "qo'y", "ijro", "eshitaman"
    )

    private val moods: List<Pair<Set<String>, List<String>>> = listOf(
        setOf("relax", "relaxing", "relaxed", "calm", "chill", "chillout", "sleep", "sleeping", "peaceful", "soft", "quiet", "slow",
            "spokoynaya", "спокойная", "расслабляющая", "расслабляющую", "спокойную", "tinch", "tinchlantiruvchi") to listOf("chillout", "ambient", "lounge", "relax"),
        setOf("energetic", "energy", "energizing", "workout", "gym", "party", "dance", "upbeat", "fast", "motivation", "motivational", "pump",
            "энергичная", "энергичную", "бодрая", "танцевальная", "tezkor", "energiyali", "raqs") to listOf("dance", "electronic", "edm", "pop"),
        setOf("focus", "study", "studying", "work", "concentration", "reading", "lofi", "lo-fi") to listOf("lofi", "chillhop", "jazz"),
        setOf("jazz", "джаз") to listOf("jazz"),
        setOf("classical", "classic", "orchestra", "piano", "классическая", "классику") to listOf("classical"),
        setOf("rock", "рок") to listOf("rock"),
        setOf("pop", "поп") to listOf("pop"),
        setOf("hiphop", "hip-hop", "rap", "рэп") to listOf("hiphop", "rap"),
        setOf("metal") to listOf("metal"),
        setOf("blues") to listOf("blues"),
        setOf("country") to listOf("country"),
        setOf("reggae") to listOf("reggae"),
        setOf("latin", "salsa") to listOf("latin"),
        setOf("arabic", "arab") to listOf("arabic"),
        setOf("turkish", "turk") to listOf("turkish"),
        setOf("uzbek", "o'zbek", "uzbekcha", "узбекская", "ozbek") to listOf("uzbek"),
        setOf("russian", "русская", "русскую") to listOf("russian"),
        setOf("classic rock") to listOf("classic rock"),
        setOf("news", "новости") to listOf("news")
    )

    /** Radio tags to try, in order. Never empty. */
    fun tagsFor(query: String?): List<String> {
        val q = (query ?: "").lowercase().replace(Regex("[^\\p{L}\\p{N}'\\-\\s]"), " ").replace(Regex("\\s+"), " ").trim()
        if (q.isEmpty()) return listOf("pop", "top40", "hits")
        val words = q.split(' ').filter { it.isNotEmpty() }
        val out = LinkedHashSet<String>()
        for ((keys, tags) in moods) {
            if (words.any { it in keys } || keys.any { it.contains(' ') && q.contains(it) }) out.addAll(tags)
        }
        if (out.isEmpty()) {
            val rest = words.filter { it !in filler }
            if (rest.isNotEmpty()) out.add(rest.joinToString(""))
            else out.addAll(listOf("pop", "top40", "hits"))
        }
        return out.toList()
    }

    /** Free-text name to fall back to when no tag gives results (artist or station name). */
    fun nameFor(query: String?): String =
        (query ?: "").split(Regex("\\s+")).filter { it.lowercase() !in filler }.joinToString(" ").trim()
}
