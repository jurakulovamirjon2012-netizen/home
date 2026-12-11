package com.amirjon.smarthome

/** Pure helpers for web-search requests (unit-tested): spotting "search ..." commands, weather questions and languages. */
object SearchQuery {

    private val verbs = listOf(
        "search the web for", "search the internet for", "search online for", "search for", "google", "look up", "lookup", "search", "find out",
        "найди в интернете", "поищи в интернете", "найди в сети", "поищи", "найди", "загугли", "гугл",
        "internetdan qidir", "internetdan top", "qidir", "google dan qidir"
    )

    /** "search the web for best pizza" -> "best pizza". Null when the text is not a clear search command. */
    fun fromCommand(text: String): String? {
        val t = text.trim().trimEnd('.', '!', '?')
        val lower = t.lowercase()
        for (v in verbs) {
            if (lower.startsWith("$v ")) {
                val q = t.substring(v.length).trim().removePrefix("on the internet").removePrefix("on the web").removePrefix("in the internet").trim()
                return q.takeIf { it.length >= 2 }
            }
        }
        // "X on the internet" / "найди X в интернете" handled by the AI instead.
        return null
    }

    private val weatherWords = listOf("weather", "forecast", "temperature in", "погода", "погоду", "прогноз", "ob-havo", "obhavo", "havo harorati")

    fun isWeather(q: String): Boolean = weatherWords.any { q.lowercase().contains(it) }

    private val stop = setOf(
        "weather", "forecast", "in", "for", "at", "the", "of", "today", "tomorrow", "now", "current", "what", "whats", "is", "like", "how", "temperature",
        "погода", "погоду", "прогноз", "в", "на", "сегодня", "завтра", "сейчас", "какая", "какой", "для",
        "ob", "havo", "obhavo", "bugun", "ertaga", "qanday", "da", "dagi"
    )

    /** "weather in Tashkent today" -> "Tashkent". Null if no place is left. */
    fun weatherPlace(q: String): String? {
        val words = q.split(Regex("[^\\p{L}\\p{N}-]+")).filter { it.isNotEmpty() && it.lowercase() !in stop }
        return words.joinToString(" ").takeIf { it.length >= 2 }
    }

    private val cyr = Regex("[Ѐ-ӿ]")

    /** Which Wikipedia to ask: Russian for Cyrillic questions, English otherwise. */
    fun wikiLang(q: String) = if (cyr.containsMatchIn(q)) "ru" else "en"

    fun weatherText(code: Int): String = when (code) {
        0 -> "clear sky"
        1, 2 -> "mostly clear"
        3 -> "overcast"
        45, 48 -> "fog"
        51, 53, 55, 56, 57 -> "drizzle"
        61, 63, 65, 66, 67 -> "rain"
        71, 73, 75, 77 -> "snow"
        80, 81, 82 -> "rain showers"
        85, 86 -> "snow showers"
        95, 96, 99 -> "thunderstorm"
        else -> "unsettled weather"
    }

    /** First two sentences of an encyclopedia extract, ready to be spoken. */
    fun shorten(extract: String, maxChars: Int = 320): String {
        val clean = extract.replace(Regex("\\s*\\([^)]*\\)"), "").replace(Regex("\\s+"), " ").trim()
        val sentences = Regex("(?<=[.!?])\\s+").split(clean)
        var out = ""
        for (s in sentences.take(2)) { if ((out + " " + s).length > maxChars && out.isNotEmpty()) break; out = (out + " " + s).trim() }
        return out.take(maxChars)
    }
}
