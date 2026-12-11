package com.amirjon.smarthome

/**
 * Understands "timer for 5 minutes" and "alarm at 7:30" in English, Russian and Uzbek.
 * Pure Kotlin (unit-tested). Returns null when the sentence is not clearly a timer or an alarm.
 */
object TimeParser {

    data class Alarm(val hour: Int, val minute: Int)

    private fun norm(s: String) = s.lowercase().replace(Regex("[ʻʼ’‘`´']"), "")

    private val timerWords = listOf("timer", "таймер", "taymer", "remind me in", "напомни через", "eslatib qoy")
    private val alarmWords = listOf("alarm", "wake me", "будильник", "разбуди", "budilnik", "budilnik", "uygot", "uygotib")

    private val units = listOf(
        Regex("""(\d+)\s*(?:hours?|hrs?|h|час\p{L}*|ч|soat\p{L}*)(?![\p{L}\p{N}])"""),
        Regex("""(\d+)\s*(?:minutes?|mins?|min|минут\p{L}*|мин|daqiqa\p{L}*|daq)(?![\p{L}\p{N}])"""),
        Regex("""(\d+)\s*(?:seconds?|secs?|sec|секунд\p{L}*|сек|soniya\p{L}*)(?![\p{L}\p{N}])""")
    )

    fun isTimer(text: String): Boolean { val t = norm(text); return timerWords.any { t.contains(it) } }
    fun isAlarm(text: String): Boolean { val t = norm(text); return alarmWords.any { t.contains(it) } }

    /** Length of a timer in seconds (1 second to 24 hours), or null. */
    fun timerSeconds(text: String): Int? {
        val t = norm(text)
        if (timerWords.none { t.contains(it) }) return null
        var total = 0L
        val mult = longArrayOf(3600, 60, 1)
        for (i in units.indices) for (m in units[i].findAll(t)) total += m.groupValues[1].toLong() * mult[i]
        if (total == 0L) {
            total = when {
                Regex("""half an hour|полчаса|yarim soat""").containsMatchIn(t) -> 1800
                Regex("""\b(an|one|1) hour\b|(?<![\p{L}\p{N}])час(?![\p{L}\p{N}])|bir soat""").containsMatchIn(t) -> 3600
                Regex("""\b(a|one) minute\b|(?<![\p{L}\p{N}])минуту(?![\p{L}\p{N}])|bir daqiqa""").containsMatchIn(t) -> 60
                else -> 0
            }
        }
        return if (total in 1..86_400) total.toInt() else null
    }

    /** Clock time for an alarm ("7:30", "7 30", "7 pm", "at 7", "на 7 утра"), or null. */
    fun alarmTime(text: String): Alarm? {
        val t = norm(text)
        if (alarmWords.none { t.contains(it) }) return null
        val pm = Regex("""\bpm\b|вечера|дня|кечкурун""").containsMatchIn(t)
        val am = Regex("""\bam\b|утра|ertalab""").containsMatchIn(t)
        var h: Int; var m = 0
        val full = Regex("""(\d{1,2})\s*[:.]\s*(\d{2})""").find(t)
        if (full != null) {
            h = full.groupValues[1].toInt(); m = full.groupValues[2].toInt()
        } else {
            val spaced = Regex("""\b(\d{1,2})\s+(\d{2})\b""").find(t)
            val single = Regex("""(?:\bat\b|\bна\b|\bв\b|\bsoat\b|\bto\b)?\s*\b(\d{1,2})\b\s*(?:am|pm|утра|вечера|дня|ertalab|кечкурун|soatga|часов|час)?""").find(t)
            when {
                spaced != null -> { h = spaced.groupValues[1].toInt(); m = spaced.groupValues[2].toInt() }
                single != null -> h = single.groupValues[1].toInt()
                else -> return null
            }
        }
        if (pm && h in 1..11) h += 12
        if (am && h == 12) h = 0
        return if (h in 0..23 && m in 0..59) Alarm(h, m) else null
    }

    fun describeTimer(seconds: Int): String {
        val h = seconds / 3600; val m = (seconds % 3600) / 60; val s = seconds % 60
        val parts = ArrayList<String>()
        if (h > 0) parts += "$h hour" + if (h > 1) "s" else ""
        if (m > 0) parts += "$m minute" + if (m > 1) "s" else ""
        if (s > 0) parts += "$s second" + if (s > 1) "s" else ""
        return parts.joinToString(" ")
    }

    fun describeAlarm(a: Alarm) = "%02d:%02d".format(a.hour, a.minute)
}
