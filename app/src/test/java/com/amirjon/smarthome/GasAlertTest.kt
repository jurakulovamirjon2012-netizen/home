package com.amirjon.smarthome

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GasAlertPolicyTest {

    private val safe = SensorLevels.Gas.SAFE
    private val warn = SensorLevels.Gas.ELEVATED
    private val danger = SensorLevels.Gas.DANGER
    private val unknown = SensorLevels.Gas.UNKNOWN

    /** Simulates one reading: announce if the policy says so and the alert was "delivered". */
    private fun step(p: GasAlertPolicy, level: SensorLevels.Gas, t: Long, delivered: Boolean = true): Boolean {
        val say = p.shouldAnnounce(level, t)
        if (say && delivered) p.markAnnounced(level, t)
        return say
    }

    @Test fun safeAndUnknownNeverAnnounce() {
        val p = GasAlertPolicy()
        assertFalse(step(p, unknown, 0))
        assertFalse(step(p, safe, 1000))
    }

    @Test fun warningThenDangerBothAnnouncedEvenSecondsApart() {
        val p = GasAlertPolicy()
        assertTrue(step(p, warn, 0))
        assertFalse(step(p, warn, 5_000))          // same level, no repeat for a warning
        assertTrue(step(p, danger, 8_000))         // escalation is never held back
    }

    @Test fun firstReadingAlreadyDangerousAnnounces() {
        val p = GasAlertPolicy()
        assertTrue(step(p, danger, 0))
    }

    @Test fun dangerRepeatsEveryInterval() {
        val p = GasAlertPolicy(repeatDangerMs = 45_000L)
        assertTrue(step(p, danger, 0))
        assertFalse(step(p, danger, 30_000))
        assertTrue(step(p, danger, 45_000))
        assertFalse(step(p, danger, 60_000))
        assertTrue(step(p, danger, 90_000))
    }

    @Test fun undeliveredAlertIsRetriedUntilDelivered() {
        val p = GasAlertPolicy()
        assertTrue(step(p, danger, 0, delivered = false))
        assertTrue(step(p, danger, 5_000, delivered = false))
        assertTrue(step(p, danger, 10_000, delivered = true))
        assertFalse(step(p, danger, 15_000))
    }

    @Test fun undeliveredWarningDoesNotBlockLaterDanger() {
        val p = GasAlertPolicy()
        assertTrue(step(p, warn, 0, delivered = false))
        assertTrue(step(p, danger, 3_000))
        assertFalse(step(p, danger, 6_000))
    }

    @Test fun flickerAroundTheLimitDoesNotNag() {
        val p = GasAlertPolicy(clearAfterMs = 60_000L)
        assertTrue(step(p, warn, 0))
        assertFalse(step(p, safe, 20_000))
        assertFalse(step(p, warn, 30_000))         // still the same episode
    }

    @Test fun announcesAgainAfterBeingSafeLongEnough() {
        val p = GasAlertPolicy(clearAfterMs = 60_000L)
        assertTrue(step(p, warn, 0))
        assertFalse(step(p, safe, 30_000))
        assertFalse(step(p, safe, 70_000))         // clears the episode here
        assertTrue(step(p, warn, 80_000))
    }

    @Test fun missingReadingDoesNotClearTheEpisode() {
        val p = GasAlertPolicy()
        assertTrue(step(p, danger, 0))
        assertFalse(step(p, unknown, 100_000))
        assertFalse(step(p, warn, 101_000))        // DANGER was already announced; no downgrade chatter
    }

    @Test fun resetStartsOver() {
        val p = GasAlertPolicy()
        assertTrue(step(p, warn, 0))
        p.reset()
        assertTrue(step(p, warn, 1_000))
    }
}

class GasAlertTextTest {

    @Test fun languageNormalisation() {
        assertEquals("ru", GasAlertText.language("ru-RU"))
        assertEquals("uz", GasAlertText.language("uz-TR"))
        assertEquals("uz", GasAlertText.language("uz_UZ"))
        assertEquals("tr", GasAlertText.language("tr-TR"))
        assertEquals("en", GasAlertText.language(""))
        assertEquals("en", GasAlertText.language("auto"))
        assertEquals("en", GasAlertText.language("de"))
    }

    @Test fun englishWarningAndDangerDiffer() {
        val w = GasAlertText.message("en", SensorLevels.Gas.ELEVATED, 650.0)
        val d = GasAlertText.message("en", SensorLevels.Gas.DANGER, 1250.4)
        assertTrue(w.startsWith("Warning! The gas level is elevated, 650."))
        assertTrue(d.startsWith("Warning! Dangerous gas level, 1250."))
        assertTrue(d.contains("Ventilate"))
    }

    @Test fun everyLanguageMentionsTheValue() {
        for (lang in listOf("en", "ru", "uz", "tr")) {
            for (lvl in listOf(SensorLevels.Gas.ELEVATED, SensorLevels.Gas.DANGER)) {
                assertTrue("$lang $lvl", GasAlertText.message(lang, lvl, 777.0).contains("777"))
            }
        }
    }

    @Test fun missingOrInvalidValueIsLeftOut() {
        assertFalse(GasAlertText.message("en", SensorLevels.Gas.DANGER, null).contains(","  + " "))
        assertFalse(GasAlertText.message("en", SensorLevels.Gas.DANGER, Double.NaN).any { it.isDigit() })
        assertFalse(GasAlertText.message("ru", SensorLevels.Gas.ELEVATED, Double.POSITIVE_INFINITY).any { it.isDigit() })
    }
}
