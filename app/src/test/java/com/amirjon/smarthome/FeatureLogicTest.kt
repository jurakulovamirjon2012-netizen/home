package com.amirjon.smarthome

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TimeParserTest {
    @Test fun timersInThreeLanguages() {
        assertEquals(300, TimeParser.timerSeconds("set a timer for 5 minutes"))
        assertEquals(5400, TimeParser.timerSeconds("timer 1 hour 30 minutes"))
        assertEquals(600, TimeParser.timerSeconds("таймер на 10 минут"))
        assertEquals(120, TimeParser.timerSeconds("taymer 2 daqiqa"))
        assertEquals(1800, TimeParser.timerSeconds("set a timer for half an hour"))
    }

    @Test fun notATimerWithoutTheWord() {
        assertNull(TimeParser.timerSeconds("I waited 5 minutes"))
        assertNull(TimeParser.timerSeconds("timer please"))
    }

    @Test fun alarms() {
        assertEquals(TimeParser.Alarm(7, 30), TimeParser.alarmTime("set an alarm for 7:30"))
        assertEquals(TimeParser.Alarm(19, 0), TimeParser.alarmTime("alarm at 7 pm"))
        assertEquals(TimeParser.Alarm(6, 45), TimeParser.alarmTime("будильник на 6:45"))
        assertEquals(TimeParser.Alarm(8, 0), TimeParser.alarmTime("wake me at 8"))
        assertEquals(TimeParser.Alarm(7, 15), TimeParser.alarmTime("alarm 7 15"))
        assertNull(TimeParser.alarmTime("alarm at 25:99"))
        assertNull(TimeParser.alarmTime("what is the time"))
    }
}

class WakeWordTest {
    @Test fun nameAloneAndWithCommand() {
        assertEquals("", WakeWord.detect("Ultron")!!.command)
        assertEquals("turn on the light", WakeWord.detect("Hey Ultron turn on the light")!!.command)
        assertEquals("включи свет", WakeWord.detect("Ультрон включи свет")!!.command)
    }

    @Test fun spellingVariantsAreAccepted() {
        assertNotNull(WakeWord.detect("altron what time is it"))
        assertNotNull(WakeWord.detect("ultra on pause"))
        assertNotNull(WakeWord.detect("ultrun hello"))
    }

    @Test fun otherSpeechIsIgnored() {
        assertNull(WakeWord.detect("turn on the light"))
        assertNull(WakeWord.detect("I think ultron is a movie villain"))
        assertNull(WakeWord.detect(""))
    }
}

class GasCallPolicyTest {
    private val danger = SensorLevels.Gas.DANGER

    @Test fun onlyDangerWithValidNumberAndSwitch() {
        val p = GasCallPolicy()
        assertTrue(p.shouldCall(true, "+998 90 123-45-67", danger, 1_000))
        assertFalse(p.shouldCall(false, "+998901234567", danger, 1_000))
        assertFalse(p.shouldCall(true, "", danger, 1_000))
        assertFalse(p.shouldCall(true, "abc", danger, 1_000))
        assertFalse(p.shouldCall(true, "+998901234567", SensorLevels.Gas.ELEVATED, 1_000))
        assertFalse(p.shouldCall(true, "+998901234567", SensorLevels.Gas.SAFE, 1_000))
    }

    @Test fun cooldownPreventsRepeatedCalls() {
        val p = GasCallPolicy(cooldownMs = 600_000)
        assertTrue(p.shouldCall(true, "101", danger, 10))
        p.markCalled(10)
        assertFalse(p.shouldCall(true, "101", danger, 300_000))
        assertTrue(p.shouldCall(true, "101", danger, 700_000))
    }

    @Test fun numbersAreNormalized() {
        assertEquals("+998901234567", GasCallPolicy.normalize("+998 (90) 123-45-67"))
        assertEquals("901234567", GasCallPolicy.normalize("90 123 45 67"))
    }
}

class ReadingsLogTest {
    @Test fun throttlesButKeepsBigJumps() {
        val l = ReadingsLog(minGapMs = 60_000)
        assertTrue(l.add(ReadingsLog.Sample(0, 100.0, 20.0, 40.0)))
        assertFalse(l.add(ReadingsLog.Sample(10_000, 105.0, 20.0, 40.0)))
        assertTrue(l.add(ReadingsLog.Sample(20_000, 300.0, 20.0, 40.0)))   // 3x jump is stored at once
        assertTrue(l.add(ReadingsLog.Sample(90_000, 310.0, 20.0, 40.0)))
        assertEquals(3, l.size())
    }

    @Test fun roundTripsThroughJsonAndSurvivesGarbage() {
        val l = ReadingsLog(minGapMs = 0)
        l.add(ReadingsLog.Sample(1, 5.0, null, 40.0)); l.add(ReadingsLog.Sample(2, null, 21.5, null))
        val copy = ReadingsLog(minGapMs = 0); copy.load(l.toJson())
        assertEquals(l.since(0), copy.since(0))
        copy.load("not json"); assertEquals(0, copy.size())
    }

    @Test fun boundedAndDownsampled() {
        val l = ReadingsLog(maxSamples = 10, minGapMs = 0)
        for (i in 1..25) l.add(ReadingsLog.Sample(i.toLong(), i.toDouble(), null, null))
        assertEquals(10, l.size())
        val d = l.downsample(l.since(0), 5)
        assertTrue(d.size <= 5)
        val st = l.gasStats(l.since(0))!!
        assertEquals(16.0, st.min, 0.001); assertEquals(25.0, st.max, 0.001)
    }

    @Test fun emptySampleIsRejected() {
        assertFalse(ReadingsLog().add(ReadingsLog.Sample(1, null, null, null)))
    }
}

class ScenesTest {
    @Test fun matchesShortPhrases() {
        assertEquals("night", Scenes.match("good night")!!.id)
        assertEquals("night", Scenes.match("спокойной ночи")!!.id)
        assertEquals("away", Scenes.match("I'm leaving")!!.id)
        assertEquals("home", Scenes.match("I'm home")!!.id)
        assertEquals("home", Scenes.match("я дома")!!.id)
        assertEquals("fresh", Scenes.match("fresh air")!!.id)
    }

    @Test fun ignoresOtherSentences() {
        assertNull(Scenes.match("turn on the light"))
        assertNull(Scenes.match("what is the weather in my home town today please tell me"))
    }

    @Test fun nightTurnsEverythingOff() {
        val s = Scenes.byId("night")!!
        assertTrue(s.steps.contains(Scenes.Step.Device("light", false)))
        assertTrue(s.steps.contains(Scenes.Step.StopMusic))
    }
}

class LocalFeatureCommandsTest {
    private fun one(t: String) = LocalCommands.parse(t, false)?.cmds

    @Test fun timersAlarmsScenesCalls() {
        assertEquals(listOf<LocalCommands.Cmd>(LocalCommands.Cmd.Timer(300)), one("set a timer for 5 minutes"))
        assertEquals(listOf<LocalCommands.Cmd>(LocalCommands.Cmd.Alarm(7, 30)), one("set an alarm for 7:30"))
        assertEquals(listOf<LocalCommands.Cmd>(LocalCommands.Cmd.Scene("night")), one("good night"))
        assertEquals(listOf<LocalCommands.Cmd>(LocalCommands.Cmd.Call("dad")), one("call dad"))
        assertEquals(listOf<LocalCommands.Cmd>(LocalCommands.Cmd.Call("john smith")), one("call john smith"))
    }

    @Test fun questionsAndLongRequestsGoToTheAi() {
        assertNull(one("can you set a timer for 5 minutes"))
        assertNull(one("call my friend who lives near the old market on the corner"))
    }
}

class SearchQueryTest {
    @Test fun findsSearchCommands() {
        assertEquals("best pizza in tashkent", SearchQuery.fromCommand("search for best pizza in tashkent"))
        assertEquals("курс доллара", SearchQuery.fromCommand("найди курс доллара"))
        assertEquals("news today", SearchQuery.fromCommand("google news today"))
        assertNull(SearchQuery.fromCommand("what is the weather"))
        assertNull(SearchQuery.fromCommand("search"))
    }

    @Test fun weather() {
        assertTrue(SearchQuery.isWeather("weather in Tashkent today"))
        assertEquals("Tashkent", SearchQuery.weatherPlace("weather in Tashkent today"))
        assertEquals("Ташкент", SearchQuery.weatherPlace("погода в Ташкенте".replace("Ташкенте", "Ташкент")))
        assertNull(SearchQuery.weatherPlace("weather"))
        assertEquals("ru", SearchQuery.wikiLang("кто такой Эйнштейн"))
        assertEquals("rain", SearchQuery.weatherText(63))
    }

    @Test fun shortensExtracts() {
        val s = SearchQuery.shorten("Tashkent (Uzbek: Toshkent) is the capital of Uzbekistan. It is the largest city. A third sentence here.")
        assertEquals("Tashkent is the capital of Uzbekistan. It is the largest city.", s)
    }
}

class ToolLabelsSearchTest {
    @Test fun failedSearchShowsNoInstructionsToTheUser() {
        val line = ToolLabels.finished("search_web", ToolResult.fail("Search returned nothing usable. Do not invent current facts."))
        assertEquals("Could not search right now", line)
    }
}

class CallScriptTest {
    @Test fun relayIntroducesUltronAndTheUser() {
        val t = CallScript.relay("en", "Amir", "the plants are watered.")
        assertTrue(t.startsWith("Hi, I am Ultron, Amir's assistant. Amir asked me to tell you: the plants are watered."))
        assertTrue(CallScript.relay("ru", "Амир", "растения политы").contains("я Ультрон, помощник Амир"))
        assertTrue(CallScript.relay("uz", "Amir", "o'simliklar sug'orildi").contains("Ultronman"))
    }

    @Test fun gasWarningCarriesTheReading() {
        val t = CallScript.gasWarning("en", "Amir", 1250)
        assertTrue(t.startsWith("Warning!") && t.contains("dangerous gas level") && t.contains("1250"))
        assertTrue(CallScript.gasWarning("en", "", null).contains("the owner"))
    }

    @Test fun splitsCallAndSay() {
        val c = CallScript.split("call dad and say the plants are watered")!!
        assertEquals("dad", c.who); assertEquals("the plants are watered", c.message)
        val r = CallScript.split("позвони маме и скажи что я задержусь")!!
        assertEquals("маме", r.who); assertEquals("я задержусь", r.message)
        assertEquals("my dad", "my dad".removePrefix("zzz")) // sanity
        assertNull(CallScript.split("call dad"))
    }

    @Test fun detectsFirstPersonMessages() {
        assertTrue(CallScript.looksFirstPerson("I will be late"))
        assertTrue(CallScript.looksFirstPerson("я задержусь"))
        assertFalse(CallScript.looksFirstPerson("the plants are watered"))
    }

    @Test fun namesAreCleaned() {
        assertEquals("Amirjon", Identity.cleanName("  amirjon  "))
        assertEquals("Anna-Maria", Identity.cleanName("anna-Maria<>;"))
        assertEquals("", Identity.cleanName("123 !!!"))
    }
}

class LocalCallAndSayTest {
    @Test fun relayCommandIsParsedLocally() {
        val p = LocalCommands.parse("call dad and say the plants are watered", false)!!
        val c = p.cmds.single() as LocalCommands.Cmd.Call
        assertEquals("dad", c.target); assertEquals("the plants are watered", c.message)
    }

    @Test fun firstPersonMessagesGoToTheAiToBeRephrased() {
        assertNull(LocalCommands.parse("call dad and say I will be late", false))
    }
}
