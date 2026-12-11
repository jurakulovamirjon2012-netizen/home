package com.amirjon.smarthome

import kotlin.math.roundToInt

/**
 * Instant commands that need no AI: the light, the ventilation, the music buttons, and reading the
 * sensors, in English, Russian and Uzbek. Pure Kotlin (unit-tested).
 *
 * It only accepts short, clear, non-negated, non-question sentences. Anything else (questions,
 * "don't...", long requests, mixed requests) returns null and goes to the AI as before, so this can
 * only make clear commands faster, never misread unclear ones.
 */
object LocalCommands {

    sealed class Cmd {
        data class Device(val device: String, val on: Boolean) : Cmd()
        data class DeviceState(val device: String) : Cmd()
        data class Sensors(val temperature: Boolean, val humidity: Boolean, val gas: Boolean) : Cmd()
        data class Music(val action: String) : Cmd()   // pause | resume | next | previous | stop
        data class Play(val query: String) : Cmd()     // play a song / video on YouTube inside the app
        data class OpenSettings(val page: String) : Cmd()
        data class Timer(val seconds: Int) : Cmd()
        data class Alarm(val hour: Int, val minute: Int) : Cmd()
        data class Call(val target: String, val message: String? = null) : Cmd()
        data class Scene(val id: String) : Cmd()
        data class Search(val query: String) : Cmd()
    }

    class Parsed(val cmds: List<Cmd>, val lang: String)

    /** What the sensors and devices last reported (for answering instantly from the cache). */
    class Snapshot(
        val temperature: Double?, val humidity: Double?, val gas: Double?,
        val light: Boolean?, val vent: Boolean?,
        val gasWarn: Int, val gasDanger: Int
    )

    // ------------------------------------------------------------------ parsing

    private fun tokens(s: String): List<String> =
        s.lowercase().replace(Regex("[ʻʼ’‘`´']"), "")
            .split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }

    private fun any(t: List<String>, exact: Set<String>, prefixes: List<String> = emptyList()) =
        t.any { it in exact || prefixes.any { p -> it.startsWith(p) } }

    private val lightExact = setOf("light", "lights", "lamp", "lamps", "освещение", "yoruglik", "yorugliq")
    private val lightPrefix = listOf("chiroq", "lampa", "lampoch", "свет", "ламп")
    private val ventExact = setOf("vent", "fan", "fans", "ventilation", "ventilator", "exhaust", "вентилятор")
    private val ventPrefix = listOf("вентил", "вытяж", "ventil", "shamollat")

    private val onExact = setOf("on", "enable", "activate", "start", "вкл", "включи", "включить", "включай", "включите", "зажги",
        "och", "ochib", "ochgin", "oching", "yoqing", "yoqib", "yoqgin", "yoqish")
    private val onPrefix = listOf("включ", "зажг")
    private val offExact = setOf("off", "disable", "deactivate", "stop", "kill", "выкл", "выключи", "выключить", "выключай", "выключите",
        "выруби", "погаси", "погасить", "ochir", "ochiring", "ochirib", "ochirgin", "ochirish", "sondir", "toxtat", "tuxtat")
    private val offPrefix = listOf("выключ", "выруб", "погас", "ochir")

    private val negations = setOf("dont", "not", "no", "never", "cant", "wont", "не", "нет", "нельзя", "emas", "yoqma", "ochirma", "yoqmang")
    private val questionWords = setOf("is", "are", "was", "were", "why", "how", "what", "whats", "when", "can", "could", "would", "should", "if",
        "почему", "как", "что", "зачем", "ли", "можно", "nima", "nega", "qanday", "qaysi", "qachon", "bormi", "yonganmi")

    private val tempWords = setOf("temperature", "temp", "harorat", "температура", "температуру", "температуры", "градусов", "degrees")
    private val humWords = setOf("humidity", "humid", "namlik", "влажность", "влажности", "влажность")
    private val gasWords = setOf("gas", "gaz", "газ", "газа", "smoke", "дым")
    private val statusWords = setOf("status", "sensors", "sensor", "датчики", "датчик", "holat", "datchik")

    private val musicNouns = setOf("music", "song", "songs", "video", "youtube", "track", "музыка", "музыку", "песня", "песню", "видео", "musiqa", "qoshiq", "klip")
    private val pauseWords = setOf("pause", "paused", "пауза", "паузу", "поставь", "toxta", "toxtating", "tuxta")
    private val stopWords = setOf("stop", "стоп", "останови", "остановить", "выключи", "off", "ochir", "ochiring", "yopish", "yoping")
    private val nextWords = setOf("next", "skip", "следующая", "следующий", "следующую", "дальше", "keyingi", "keyingisi", "otkazib")
    private val prevWords = setOf("previous", "back", "предыдущая", "предыдущий", "назад", "oldingi", "orqaga")
    private val resumeWords = setOf("resume", "continue", "unpause", "продолжи", "продолжить", "davom", "davom ettir", "davomi")

    private val playVerbs = setOf("play", "плей", "поставь", "запусти", "включи", "qoy", "qoying", "ijro", "ochib")
    private val playFiller = setOf("me", "some", "the", "a", "on", "in", "pls", "please", "youtube", "music", "song", "video", "для", "мне", "на", "в",
        "ютубе", "ютуб", "музыку", "песню", "видео", "youtubeda", "menga", "iltimos")
    private val openVerbs = setOf("open", "show", "открой", "покажи", "oching", "och", "ochib")
    private val settingsWords = setOf("settings", "setting", "настройки", "настройка", "sozlamalar", "sozlama")
    private val settingPages = mapOf(
        "wifi" to "wifi", "wi" to "wifi", "bluetooth" to "bluetooth", "sound" to "sound", "volume" to "sound", "display" to "display",
        "brightness" to "display", "battery" to "battery", "location" to "location", "storage" to "storage", "apps" to "apps",
        "вайфай" to "wifi", "блютуз" to "bluetooth", "звук" to "sound", "экран" to "display", "батарея" to "battery",
        "батареи" to "battery", "геолокация" to "location", "ovoz" to "sound", "ekran" to "display", "batareya" to "battery"
    )

    private val callVerbs = setOf("call", "phone", "ring", "dial", "позвони", "набери", "позвонить", "qongiroq")
    private val callFiller = setOf("to", "up", "my", "the", "please", "мне", "пожалуйста", "моему", "маме", "ga", "qil", "qiling")

    private val cyr = Regex("[Ѐ-ӿ]")

    /**
     * @param musicActive true while something is playing: lets a bare "pause", "stop" or "next" mean the music.
     */
    fun parse(text: String, musicActive: Boolean = false): Parsed? {
        val raw = text.trim()
        // "call Dad and say the plants are watered": the assistant speaks the message once the call connects.
        if (raw.length in 10..200) CallScript.split(raw)?.let { c ->
            if (CallScript.looksFirstPerson(c.message)) return null      // the AI rephrases "I will be late" for the listener
            return Parsed(listOf(Cmd.Call(c.who, c.message)), if (cyr.containsMatchIn(raw)) "ru" else "en")
        }
        if (raw.isEmpty() || raw.length > 80) return null
        val t = tokens(raw)
        if (t.isEmpty() || t.size > 9) return null
        if (t.any { it in negations }) return null

        val lang = when {
            cyr.containsMatchIn(raw) -> "ru"
            t.any { it.startsWith("chiroq") || it in setOf("yoqing", "ochiring", "ochir", "och", "shamollatgich", "ventilyator", "harorat", "namlik", "gaz", "holat", "keyingi", "oldingi", "toxta", "qoshiq", "musiqa") } -> "uz"
            else -> "en"
        }
        val isQuestion = raw.contains('?') || t.any { it in questionWords }

        SearchQuery.fromCommand(raw)?.let { return Parsed(listOf(Cmd.Search(it)), lang) }

        // Timers, alarms, scenes and calls: clear, explicit requests only.
        if (!isQuestion) {
            TimeParser.timerSeconds(raw)?.let { return Parsed(listOf(Cmd.Timer(it)), lang) }
            TimeParser.alarmTime(raw)?.let { return Parsed(listOf(Cmd.Alarm(it.hour, it.minute)), lang) }
            Scenes.match(raw)?.let { return Parsed(listOf(Cmd.Scene(it.id)), lang) }
            if (t[0] in callVerbs && t.size in 2..4) {
                val who = t.drop(1).filter { it !in callFiller }.joinToString(" ")
                if (who.isNotBlank()) return Parsed(listOf(Cmd.Call(who)), lang)
            }
        }

        val light = any(t, lightExact, lightPrefix)
        val vent = any(t, ventExact, ventPrefix)
        val on = any(t, onExact, onPrefix)
        val off = any(t, offExact, offPrefix) && !(t.contains("stop") && !light && !vent)
        val devices = listOfNotNull("light".takeIf { light }, "vent".takeIf { vent })

        // Questions about the sensors: answered from what they last reported.
        val wantT = any(t, tempWords)
        val wantH = any(t, humWords)
        val wantG = any(t, gasWords)
        if ((wantT || wantH || wantG) && !on && !off && devices.isEmpty()) return Parsed(listOf(Cmd.Sensors(wantT, wantH, wantG)), lang)
        if (any(t, statusWords) && !on && !off && devices.isEmpty()) return Parsed(listOf(Cmd.Sensors(true, true, true)), lang)

        // "Is the light on?"
        if (isQuestion) {
            val stateAsk = t[0] in setOf("is", "are", "горит", "yonganmi") ||
                (raw.contains('?') && t.size <= 4 && t[0] !in setOf("how", "why", "can", "could", "would", "should", "what", "when", "как", "почему", "можно", "qanday", "nega"))
            if (devices.size == 1 && (on || off) && stateAsk && t.size <= 6) return Parsed(listOf(Cmd.DeviceState(devices[0])), lang)
            return null
        }

        if (devices.isNotEmpty()) {
            if (on == off) return null            // neither, or both: ambiguous
            return Parsed(devices.map { Cmd.Device(it, on) }, lang)
        }

        // "open wifi settings"
        if (t[0] in openVerbs && t.any { it in settingsWords }) {
            val page = t.firstNotNullOfOrNull { settingPages[it] } ?: "main"
            return Parsed(listOf(Cmd.OpenSettings(page)), lang)
        }

        // "play despacito": a specific song or video, started in the app.
        if (t[0] in playVerbs && t.size >= 2) {
            val q = t.drop(1).filter { it !in playFiller }.joinToString(" ")
            if (q.length >= 2 && t.drop(1).none { it in pauseWords || it in nextWords || it in prevWords }) return Parsed(listOf(Cmd.Play(q)), lang)
        }

        // Music buttons.
        val musicWord = any(t, musicNouns)
        if (musicWord || musicActive) {
            val m = when {
                any(t, nextWords) -> "next"
                any(t, prevWords) -> "previous"
                any(t, resumeWords) -> "resume"
                any(t, pauseWords) && !any(t, stopWords) -> "pause"
                any(t, stopWords) || off -> "stop"
                else -> null
            }
            if (m != null && (musicWord || t.size <= 3)) return Parsed(listOf(Cmd.Music(m)), lang)
        }
        return null
    }

    // ------------------------------------------------------------------ replies

    private fun name(lang: String, device: String) = when (lang) {
        "ru" -> if (device == "light") "Свет" else "Вентиляция"
        "uz" -> if (device == "light") "Chiroq" else "Ventilyator"
        else -> if (device == "light") "Light" else "Ventilation"
    }

    fun deviceDone(lang: String, device: String, on: Boolean): String = when (lang) {
        "ru" -> name(lang, device) + if (device == "light") (if (on) " включён." else " выключен.") else (if (on) " включена." else " выключена.")
        "uz" -> name(lang, device) + if (on) " yoqildi." else " o'chirildi."
        else -> name(lang, device) + if (on) " is on." else " is off."
    }

    fun deviceState(lang: String, device: String, state: Boolean?): String {
        if (state == null) return when (lang) {
            "ru" -> "Пока не знаю, в каком состоянии: " + name(lang, device).lowercase() + "."
            "uz" -> name(lang, device) + " holati hali noma'lum."
            else -> "I don't know the state of the " + (if (device == "light") "light" else "ventilation") + " yet."
        }
        return deviceDone(lang, device, state)
    }

    fun music(lang: String, action: String): String = when (lang) {
        "ru" -> when (action) { "pause" -> "Пауза."; "resume" -> "Продолжаю."; "next" -> "Следующий."; "previous" -> "Предыдущий."; else -> "Остановлено." }
        "uz" -> when (action) { "pause" -> "Pauza."; "resume" -> "Davom etaman."; "next" -> "Keyingisi."; "previous" -> "Oldingisi."; else -> "To'xtatildi." }
        else -> when (action) { "pause" -> "Paused."; "resume" -> "Resuming."; "next" -> "Next."; "previous" -> "Previous."; else -> "Stopped." }
    }

    fun playing(lang: String, q: String): String = when (lang) {
        "ru" -> "Включаю: $q."
        "uz" -> "Ijro etaman: $q."
        else -> "Playing $q."
    }

    fun settingsOpened(lang: String): String = when (lang) {
        "ru" -> "Открываю настройки."
        "uz" -> "Sozlamalar ochilmoqda."
        else -> "Opening settings."
    }

    fun timerSet(lang: String, seconds: Int): String {
        val m = seconds / 60; val s = seconds % 60; val h = m / 60
        return when (lang) {
            "ru" -> "Таймер на " + (if (h > 0) "$h ч " else "") + (if (m % 60 > 0) "${m % 60} мин " else "") + (if (s > 0) "$s сек" else "").trim() + "."
            "uz" -> "Taymer " + (if (h > 0) "$h soat " else "") + (if (m % 60 > 0) "${m % 60} daqiqa " else "") + (if (s > 0) "$s soniya" else "").trim() + "ga qo'yildi."
            else -> "Timer set for ${TimeParser.describeTimer(seconds)}."
        }
    }

    fun alarmSet(lang: String, hour: Int, minute: Int): String {
        val t = "%02d:%02d".format(hour, minute)
        return when (lang) { "ru" -> "Будильник на $t."; "uz" -> "Budilnik $t ga qo'yildi."; else -> "Alarm set for $t." }
    }

    fun sceneDone(lang: String, title: String): String = when (lang) {
        "ru" -> "Готово: $title."
        "uz" -> "Tayyor: $title."
        else -> "Done: $title."
    }

    fun calling(lang: String, who: String): String = when (lang) { "ru" -> "Звоню: $who."; "uz" -> "Qo'ng'iroq qilaman: $who."; else -> "Calling $who." }

    fun searchFailed(lang: String): String = when (lang) {
        "ru" -> "Сейчас не получилось найти это в интернете. Попробуйте ещё раз чуть позже."
        "uz" -> "Hozir internetdan topa olmadim. Birozdan keyin qayta urinib ko'ring."
        else -> "I couldn't find that on the web right now. Please try again in a moment."
    }

    fun failure(lang: String): String = when (lang) {
        "ru" -> "Не получилось выполнить команду. Проверьте подключение к SinricPro."
        "uz" -> "Buyruq bajarilmadi. SinricPro ulanishini tekshiring."
        else -> "I couldn't do that. Please check the SinricPro connection."
    }

    fun sensors(lang: String, c: Cmd.Sensors, s: Snapshot): String {
        val parts = ArrayList<String>()
        fun n(v: Double) = v.roundToInt()
        if (c.temperature) parts += s.temperature?.let {
            when (lang) { "ru" -> "температура ${n(it)} градусов"; "uz" -> "harorat ${n(it)} daraja"; else -> "temperature ${n(it)} degrees" }
        } ?: when (lang) { "ru" -> "температура пока неизвестна"; "uz" -> "harorat hali noma'lum"; else -> "temperature not available yet" }
        if (c.humidity) parts += s.humidity?.let {
            when (lang) { "ru" -> "влажность ${n(it)} процентов"; "uz" -> "namlik ${n(it)} foiz"; else -> "humidity ${n(it)} percent" }
        } ?: when (lang) { "ru" -> "влажность пока неизвестна"; "uz" -> "namlik hali noma'lum"; else -> "humidity not available yet" }
        if (c.gas) parts += s.gas?.let {
            val lvl = SensorLevels.gas(it, s.gasWarn, s.gasDanger)
            val word = when (lang) {
                "ru" -> when (lvl) { SensorLevels.Gas.DANGER -> "опасный уровень"; SensorLevels.Gas.ELEVATED -> "повышен"; else -> "в норме" }
                "uz" -> when (lvl) { SensorLevels.Gas.DANGER -> "xavfli"; SensorLevels.Gas.ELEVATED -> "oshgan"; else -> "xavfsiz" }
                else -> when (lvl) { SensorLevels.Gas.DANGER -> "dangerous"; SensorLevels.Gas.ELEVATED -> "elevated"; else -> "safe" }
            }
            when (lang) { "ru" -> "газ ${n(it)}, $word"; "uz" -> "gaz ${n(it)}, $word"; else -> "gas level ${n(it)}, $word" }
        } ?: when (lang) { "ru" -> "уровень газа пока неизвестен"; "uz" -> "gaz darajasi hali noma'lum"; else -> "gas level not available yet" }
        val text = parts.joinToString(", ")
        return text.replaceFirstChar { it.uppercase() } + "."
    }
}
