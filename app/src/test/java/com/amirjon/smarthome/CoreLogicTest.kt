package com.amirjon.smarthome

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SentenceSplitterTest {

    private fun run(chunks: List<String>): List<String> {
        val sp = SentenceSplitter()
        val out = ArrayList<String>()
        for (c in chunks) out += sp.feed(c)
        out += sp.flush()
        return out
    }

    @Test fun splitsSimpleSentences() {
        assertEquals(listOf("Hello there.", "How can I help?"), run(listOf("Hello there. How can I help?")))
    }

    @Test fun waitsForWhitespaceAfterPunctuation() {
        val sp = SentenceSplitter()
        assertEquals(emptyList<String>(), sp.feed("The temperature is 23."))
        // "23.5" must not be split at the dot
        val sp2 = SentenceSplitter()
        assertEquals(emptyList<String>(), sp2.feed("It is 23."))
        assertEquals(emptyList<String>(), sp2.feed("5 degrees"))
        assertEquals(listOf("It is 23.5 degrees"), sp2.flush())
    }

    @Test fun streamedInTinyChunks() {
        val text = "Turning on the light. Done! Anything else?"
        val chunks = text.chunked(3)
        assertEquals(listOf("Turning on the light.", "Done!", "Anything else?"), run(chunks))
    }

    @Test fun abbreviationsAndInitialsDoNotSplit() {
        assertEquals(listOf("Dr. Smith called today.", "He will call again."), run(listOf("Dr. Smith called today. He will call again.")))
        assertEquals(listOf("J. Smith is here."), run(listOf("J. Smith is here.")))
    }

    @Test fun newlineIsABoundary() {
        assertEquals(listOf("First line", "Second line"), run(listOf("First line\nSecond line")))
    }

    @Test fun longFirstSentenceSplitsAtClauseForFasterSpeech() {
        val sp = SentenceSplitter()
        val first = sp.feed("The weather in Tashkent tomorrow will be mostly sunny with a high of twenty degrees, and a light breeze from the north in the evening")
        assertEquals(1, first.size)
        assertTrue(first[0].endsWith("degrees,"))
        assertEquals(listOf("and a light breeze from the north in the evening"), sp.flush())
    }

    @Test fun unfinishedTextIsFlushed() {
        assertEquals(listOf("No punctuation here"), run(listOf("No punctuation ", "here")))
    }

    @Test fun russianAndUzbek() {
        assertEquals(listOf("Привет!", "Чем могу помочь?"), run(listOf("Привет! Чем могу помочь?")))
        assertEquals(listOf("Chiroq yoqildi.", "Yana nima kerak?"), run(listOf("Chiroq yoqildi. Yana nima kerak?")))
    }
}

class LangDetectTest {
    private fun lang(s: String) = LangDetect.detect(s).lang

    @Test fun english() {
        assertEquals("en", lang("Hello! How can I help you today?"))
        assertEquals("en", lang("The bedroom light is on."))
    }

    @Test fun russian() {
        assertEquals("ru", lang("Привет! Как дела?"))
        assertEquals("ru", lang("Свет включён."))
    }

    @Test fun uzbekLatin() {
        assertEquals("uz", lang("Salom! Sizga qanday yordam beraman?"))
        assertEquals("uz", lang("Yotoqxona chirog'i yoqildi."))
        assertEquals("uz", lang("Hozirgi harorat 23 daraja, namlik 45 foiz."))
        assertEquals("uz", lang("Musiqa ovozi balandlashtirildi."))
    }

    @Test fun turkish() {
        assertEquals("tr", lang("Merhaba! Size nasıl yardımcı olabilirim?"))
        assertEquals("tr", lang("Işık açıldı."))
    }

    @Test fun otherLanguagesAndScripts() {
        assertEquals("es", lang("Hola, ¿cómo estás? Gracias por la ayuda"))
        assertEquals("de", lang("Hallo, ich kann Ihnen helfen. Danke"))
        assertEquals("ar", lang("مرحبا كيف حالك"))
        assertEquals("zh", lang("你好，今天天气很好"))
    }

    @Test fun uncertainReturnsNull() {
        assertNull(lang("1234"))
        assertNull(lang("???"))
        assertNull(lang("Xyzzy plugh"))
    }
}

class SpokenTextTest {
    @Test fun stripsMarkdownAndEmoji() {
        assertEquals("Hello world", SpokenText.clean("**Hello** `world` 😀"))
        assertEquals("Item one\nItem two", SpokenText.clean("- Item one\n- Item two"))
    }

    @Test fun removesLinksUrlsAndTags() {
        assertEquals("See the docs", SpokenText.clean("See [the docs](https://example.com/a)"))
        assertEquals("Visit", SpokenText.clean("Visit https://example.com/page"))
        assertEquals("Hi", SpokenText.clean("<<uz>> Hi"))
    }

    @Test fun dropsRawJson() {
        assertEquals("Done.", SpokenText.clean("{\"ok\": true} Done."))
    }

    @Test fun speakable() {
        assertTrue(SpokenText.isSpeakable("Hi."))
        assertFalse(SpokenText.isSpeakable("..."))
        assertFalse(SpokenText.isSpeakable("— —"))
    }
}

class DeviceMatcherTest {
    private val devices = listOf(
        DeviceInfo("1", "Bedroom Light", "Smart Light"),
        DeviceInfo("2", "Living Room Light", "Smart Light"),
        DeviceInfo("3", "Ventilation", "Smart Fan"),
        DeviceInfo("4", "Front Door Lock", "Smart Lock"),
        DeviceInfo("5", "Garden Light", "Smart Light")
    )
    private val aliases = mapOf("light" to "2", "vent" to "3", "fan" to "3")

    private fun id(r: MatchResult) = (r as? MatchResult.Found)?.device?.id

    @Test fun exactName() {
        assertEquals("1", id(DeviceMatcher.match("bedroom light", devices)))
        assertEquals("2", id(DeviceMatcher.match("The Living Room Light", devices)))
    }

    @Test fun partialName() {
        assertEquals("1", id(DeviceMatcher.match("bedroom", devices)))
        assertEquals("5", id(DeviceMatcher.match("garden", devices)))
    }

    @Test fun nameInsideLongerQuery() {
        assertEquals("1", id(DeviceMatcher.match("turn on bedroom light now", devices)))
    }

    @Test fun ambiguousIsReportedNotGuessed() {
        val r = DeviceMatcher.match("light", devices)
        assertTrue(r is MatchResult.Ambiguous)
        assertEquals(3, (r as MatchResult.Ambiguous).candidates.size)
    }

    @Test fun aliasesResolvePanelDevices() {
        assertEquals("3", id(DeviceMatcher.match("vent", devices, aliases)))
        assertEquals("3", id(DeviceMatcher.match("fan", devices, aliases)))
    }

    @Test fun typoTolerance() {
        assertEquals("1", id(DeviceMatcher.match("bedrom light", devices)))
    }

    @Test fun unknownDeviceIsNotInvented() {
        assertTrue(DeviceMatcher.match("kitchen toaster", devices) is MatchResult.NotFound)
        assertTrue(DeviceMatcher.match("", devices) is MatchResult.NotFound)
        assertTrue(DeviceMatcher.match("bedroom light", emptyList()) is MatchResult.NotFound)
    }

    @Test fun sensitiveDevices() {
        assertTrue(DeviceMatcher.isSensitive(devices[3]))
        assertFalse(DeviceMatcher.isSensitive(devices[0]))
    }
}

class ConversationWindowTest {
    @Test fun keepsOnlyRecentExchanges() {
        val w = ConversationWindow(maxExchanges = 3)
        for (i in 1..5) w.add("q$i", "a$i")
        assertEquals(listOf("q3", "q4", "q5"), w.snapshot().map { it.user })
    }

    @Test fun trimsToCharacterBudget() {
        val w = ConversationWindow(maxExchanges = 10, maxChars = 100, maxReplyChars = 60)
        for (i in 1..6) w.add("question number $i", "x".repeat(50))
        assertTrue(w.snapshot().sumOf { it.user.length + it.model.length } <= 100 || w.size() == 1)
    }

    @Test fun clearChangesEpochSoStaleRepliesCanBeDropped() {
        val w = ConversationWindow()
        val e = w.epoch
        w.add("hi", "hello")
        w.clear()
        assertEquals(0, w.size())
        assertTrue(w.epoch != e)
    }

    @Test fun ignoresBlankEntries() {
        val w = ConversationWindow()
        w.add("", "x")
        w.add("x", " ")
        assertEquals(0, w.size())
    }
}

class SensorLevelsTest {
    @Test fun gasLevels() {
        assertEquals(SensorLevels.Gas.UNKNOWN, SensorLevels.gas(null, 400, 1000))
        assertEquals(SensorLevels.Gas.SAFE, SensorLevels.gas(120.0, 400, 1000))
        assertEquals(SensorLevels.Gas.ELEVATED, SensorLevels.gas(400.0, 400, 1000))
        assertEquals(SensorLevels.Gas.DANGER, SensorLevels.gas(1500.0, 400, 1000))
        assertEquals("DANGER", SensorLevels.gasLabel(SensorLevels.Gas.DANGER))
    }

    @Test fun comfortLabels() {
        assertEquals("COMFORTABLE", SensorLevels.temperatureLabel(23.0))
        assertEquals("HOT", SensorLevels.temperatureLabel(35.0))
        assertEquals("SENSOR?", SensorLevels.temperatureLabel(99.0))
        assertEquals("DRY", SensorLevels.humidityLabel(20.0))
        assertEquals("HUMID", SensorLevels.humidityLabel(75.0))
        assertEquals("NO DATA", SensorLevels.humidityLabel(null))
    }

    @Test fun gaugeFraction() {
        assertEquals(0.5f, SensorLevels.fraction(25.0, 0.0, 50.0))
        assertEquals(1f, SensorLevels.fraction(80.0, 0.0, 50.0))
        assertEquals(0f, SensorLevels.fraction(null, 0.0, 50.0))
    }
}

class MusicQueryTest {
    @Test fun moodsMapToGenres() {
        assertTrue(MusicQuery.tagsFor("relaxing music").contains("chillout"))
        assertTrue(MusicQuery.tagsFor("something energetic").contains("dance"))
        assertEquals(listOf("jazz"), MusicQuery.tagsFor("play some jazz"))
    }

    @Test fun emptyQueryHasDefaults() {
        assertTrue(MusicQuery.tagsFor("").isNotEmpty())
        assertTrue(MusicQuery.tagsFor(null).isNotEmpty())
    }

    @Test fun unknownWordBecomesTag() {
        assertEquals(listOf("shakira"), MusicQuery.tagsFor("play Shakira"))
        assertEquals("Shakira", MusicQuery.nameFor("play Shakira"))
    }
}

class MemoryListTest {
    @Test fun addsAndDeduplicates() {
        val m = MemoryList()
        assertTrue(m.add("Amirjon's sister's birthday is May 3.") is MemoryList.AddResult.Added)
        assertTrue(m.add("amirjon's sister's birthday is may 3") is MemoryList.AddResult.Duplicate)
        assertEquals(1, m.size())
    }

    @Test fun moreDetailedFactReplacesOlderOne() {
        val m = MemoryList()
        m.add("I like jazz")
        assertTrue(m.add("I like jazz in the evening") is MemoryList.AddResult.Updated)
        assertEquals(1, m.size())
        assertEquals("I like jazz in the evening", m.all()[0].text)
    }

    @Test fun refusesSecretsAndEmpty() {
        val m = MemoryList()
        assertTrue(m.add("my key is AIzaSyA1234567890abcdefghijklmnop") is MemoryList.AddResult.Rejected)
        assertTrue(m.add("wifi password is hunter2024x") is MemoryList.AddResult.Rejected)
        assertTrue(m.add("  ") is MemoryList.AddResult.Rejected)
        assertEquals(0, m.size())
    }

    @Test fun normalFactsWithNumbersAreAccepted() {
        val m = MemoryList()
        assertTrue(m.add("Gas sensor is next to the stove, warning at 400") is MemoryList.AddResult.Added)
        assertTrue(m.add("Mening tug'ilgan kunim 12 mart") is MemoryList.AddResult.Added)
        assertTrue(m.add("Мой любимый чай зелёный") is MemoryList.AddResult.Added)
    }

    @Test fun capIsEnforced() {
        val m = MemoryList(max = 2)
        m.add("fact number one"); m.add("fact number two")
        assertTrue(m.add("fact number three") is MemoryList.AddResult.Full)
    }

    @Test fun findAndRemove() {
        val m = MemoryList()
        m.add("Sister birthday is May 3")
        m.add("Favorite tea is green")
        assertEquals(1, m.find("birthday").size)
        assertEquals(1, m.find("tea green").size)
        assertEquals(0, m.find("coffee").size)
        assertTrue(m.removeById(m.find("tea")[0].id))
        assertEquals(1, m.size())
    }

    @Test fun builtInKnowsItsCreator() {
        assertTrue(Identity.builtIn.contains("Ultron was created by Amirjon."))
    }

    @Test fun builtInIdentity() {
        assertEquals("Ultron", Identity.AI_NAME)
        assertEquals("Amirjon", Identity.CREATOR)
        assertTrue(Identity.builtIn.none { it.contains("user's name") })
        assertTrue(Identity.builtIn.any { it.contains("Ultron") } && Identity.builtIn.any { it.contains("Amirjon") })
    }
}

class LocalCommandsTest {
    private fun one(t: String, music: Boolean = false) = LocalCommands.parse(t, music)?.cmds

    @Test fun lightAndVentEnglish() {
        assertEquals(listOf<LocalCommands.Cmd>(LocalCommands.Cmd.Device("light", true)), one("turn on the light"))
        assertEquals(listOf<LocalCommands.Cmd>(LocalCommands.Cmd.Device("light", false)), one("Light off"))
        assertEquals(listOf<LocalCommands.Cmd>(LocalCommands.Cmd.Device("vent", true)), one("switch on the ventilation"))
        assertEquals(listOf<LocalCommands.Cmd>(LocalCommands.Cmd.Device("vent", false)), one("turn off the fan"))
        assertEquals(2, one("turn off the light and the fan")?.size)
    }

    @Test fun russianAndUzbek() {
        assertEquals(listOf<LocalCommands.Cmd>(LocalCommands.Cmd.Device("light", true)), one("включи свет"))
        assertEquals(listOf<LocalCommands.Cmd>(LocalCommands.Cmd.Device("light", false)), one("выключи свет"))
        assertEquals(listOf<LocalCommands.Cmd>(LocalCommands.Cmd.Device("vent", true)), one("включи вентилятор"))
        assertEquals(listOf<LocalCommands.Cmd>(LocalCommands.Cmd.Device("light", true)), one("chiroqni yoqing"))
        assertEquals(listOf<LocalCommands.Cmd>(LocalCommands.Cmd.Device("light", false)), one("chiroqni o'chir"))
        assertEquals(listOf<LocalCommands.Cmd>(LocalCommands.Cmd.Device("vent", false)), one("ventilyatorni o'chiring"))
        assertEquals("ru", LocalCommands.parse("включи свет")?.lang)
        assertEquals("uz", LocalCommands.parse("chiroqni yoqing")?.lang)
    }

    @Test fun unclearOrRiskyGoesToTheAi() {
        assertNull(one("don't turn on the light"))
        assertNull(one("не включай свет"))
        assertNull(one("turn the light"))                       // no on/off
        assertNull(one("turn on and off the light"))             // both
        assertNull(one("what is the weather like"))
        assertNull(one("turn on the light and tell me a long story about the history of the city"))
        assertNull(one("how do I turn on the light"))
    }

    @Test fun stateQuestionsAreAnsweredNotExecuted() {
        assertEquals(listOf<LocalCommands.Cmd>(LocalCommands.Cmd.DeviceState("light")), one("is the light on?"))
    }

    @Test fun sensorQuestions() {
        assertEquals(listOf<LocalCommands.Cmd>(LocalCommands.Cmd.Sensors(false, false, true)), one("what is the gas level?"))
        assertEquals(listOf<LocalCommands.Cmd>(LocalCommands.Cmd.Sensors(true, false, false)), one("какая температура"))
        assertEquals(listOf<LocalCommands.Cmd>(LocalCommands.Cmd.Sensors(true, true, true)), one("sensors status"))
    }

    @Test fun musicButtons() {
        assertEquals(listOf<LocalCommands.Cmd>(LocalCommands.Cmd.Music("pause")), one("pause the music"))
        assertEquals(listOf<LocalCommands.Cmd>(LocalCommands.Cmd.Music("next")), one("next song"))
        assertEquals(listOf<LocalCommands.Cmd>(LocalCommands.Cmd.Music("stop")), one("stop", music = true))
        assertNull(one("stop"))                                  // nothing playing: not a music command
        assertEquals(listOf<LocalCommands.Cmd>(LocalCommands.Cmd.Music("next")), one("следующая", music = true))
    }

    @Test fun repliesAreLocalized() {
        assertEquals("Light is on.", LocalCommands.deviceDone("en", "light", true))
        assertEquals("Свет выключен.", LocalCommands.deviceDone("ru", "light", false))
        assertEquals("Chiroq yoqildi.", LocalCommands.deviceDone("uz", "light", true))
        val snap = LocalCommands.Snapshot(23.4, 45.0, 120.0, null, null, 400, 1000)
        assertEquals("Gas level 120, safe.", LocalCommands.sensors("en", LocalCommands.Cmd.Sensors(false, false, true), snap))
        assertTrue(LocalCommands.sensors("en", LocalCommands.Cmd.Sensors(true, true, false), snap).startsWith("Temperature 23 degrees"))
        val none = LocalCommands.Snapshot(null, null, null, null, null, 400, 1000)
        assertTrue(LocalCommands.sensors("en", LocalCommands.Cmd.Sensors(false, false, true), none).contains("not available"))
    }
}

class ModelChainTest {
    @Test fun configuredFirstThenFallbacks() {
        val c = ModelChain().candidates("gemini-3.5-flash")
        assertEquals("gemini-3.5-flash", c[0])
        assertTrue(c.contains("gemini-2.5-flash") && c.contains("gemini-flash-latest"))
    }

    @Test fun deadModelsAreSkippedAndGoodOnesPreferred() {
        val ch = ModelChain()
        ch.markDead("gemini-3.5-flash")
        assertTrue(!ch.candidates("gemini-3.5-flash").contains("gemini-3.5-flash"))
        ch.markGood("gemini-2.5-flash-lite")
        assertEquals("gemini-2.5-flash-lite", ch.candidates("gemini-2.5-flash")[0])
    }

    @Test fun neverEmpty() {
        val ch = ModelChain(listOf("a"))
        ch.markDead("a")
        assertEquals(listOf("a"), ch.candidates(""))
    }
}


class LocalPlayAndSettingsTest {
    private fun one(t: String) = LocalCommands.parse(t, false)?.cmds

    @Test fun playsASongInstantly() {
        assertEquals(listOf<LocalCommands.Cmd>(LocalCommands.Cmd.Play("despacito")), one("play despacito"))
        assertEquals(listOf<LocalCommands.Cmd>(LocalCommands.Cmd.Play("imagine dragons believer")), one("play imagine dragons believer on youtube"))
    }

    @Test fun deviceWordsStillWinOverPlay() {
        assertEquals(listOf<LocalCommands.Cmd>(LocalCommands.Cmd.Device("light", true)), one("включи свет"))
    }

    @Test fun bareMusicWordIsNotAQuery() {
        assertTrue(one("play music")?.firstOrNull() !is LocalCommands.Cmd.Play)
    }

    @Test fun opensSettingsPages() {
        assertEquals(listOf<LocalCommands.Cmd>(LocalCommands.Cmd.OpenSettings("wifi")), one("open wifi settings"))
        assertEquals(listOf<LocalCommands.Cmd>(LocalCommands.Cmd.OpenSettings("main")), one("open settings"))
        assertEquals(listOf<LocalCommands.Cmd>(LocalCommands.Cmd.OpenSettings("bluetooth")), one("открой настройки блютуз"))
    }
}

class ToolLabelsTest {
    @Test fun runningLinesNameTheTool() {
        assertEquals("Searching the web: \"weather tashkent\"...", ToolLabels.running("search_web", org.json.JSONObject().put("query", "weather tashkent")))
        assertEquals("Opening YouTube: \"believer\"...", ToolLabels.running("control_music", org.json.JSONObject().put("action", "play").put("query", "believer")))
        assertEquals("Phone setting: wifi...", ToolLabels.running("control_device_setting", org.json.JSONObject().put("setting", "wifi")))
    }

    @Test fun failuresNeverShowTechnicalText() {
        val line = ToolLabels.finished("search_web", ToolResult.fail("HTTP 404 java.io.IOException"))
        assertEquals("Could not search right now", line)
    }

    @Test fun successIsShort() {
        assertEquals("Web search finished", ToolLabels.finished("search_web", ToolResult.ok("long text")))
    }
}
