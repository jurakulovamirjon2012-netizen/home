package com.amirjon.smarthome

import kotlin.math.roundToInt

/**
 * Decides WHEN a gas alert must be announced. Pure Kotlin (unit-tested), no Android classes.
 *
 * Rules:
 *  - A level worse than anything announced so far is announced immediately (SAFE -> ELEVATED, and
 *    ELEVATED -> DANGER, even a second later: escalation is never held back).
 *  - DANGER is repeated every [repeatDangerMs] for as long as it lasts.
 *  - ELEVATED is announced once; it is announced again only after the gas has been SAFE for
 *    [clearAfterMs], so a reading that flickers around the limit does not nag.
 *  - A missing reading (UNKNOWN) never clears or triggers anything.
 *  - The caller must call [markAnnounced] only when the alert was really delivered. If delivery was
 *    not possible (assistant busy, etc.) [shouldAnnounce] keeps returning true, so it is retried.
 */
class GasAlertPolicy(
    private val repeatDangerMs: Long = 45_000L,
    private val clearAfterMs: Long = 60_000L
) {
    private var announced = SensorLevels.Gas.UNKNOWN
    private var lastAt = 0L

    fun reset() {
        announced = SensorLevels.Gas.UNKNOWN
        lastAt = 0L
    }

    fun shouldAnnounce(level: SensorLevels.Gas, now: Long): Boolean = when (level) {
        SensorLevels.Gas.UNKNOWN -> false
        SensorLevels.Gas.SAFE -> {
            if (announced != SensorLevels.Gas.UNKNOWN && now - lastAt >= clearAfterMs) announced = SensorLevels.Gas.UNKNOWN
            false
        }
        SensorLevels.Gas.ELEVATED, SensorLevels.Gas.DANGER ->
            level.ordinal > announced.ordinal ||
                (level == SensorLevels.Gas.DANGER && now - lastAt >= repeatDangerMs)
    }

    fun markAnnounced(level: SensorLevels.Gas, now: Long) {
        if (level.ordinal > announced.ordinal) announced = level
        lastAt = now
    }
}

/** The sentence spoken (and shown) for a gas alert, in the language of the app voice. */
object GasAlertText {

    /** "ru-RU" -> "ru"; "", "auto" or anything unknown -> "en". */
    fun language(tagOrLang: String): String {
        val l = tagOrLang.trim().lowercase().substringBefore('-').substringBefore('_')
        return if (l in setOf("ru", "uz", "tr", "en")) l else "en"
    }

    fun message(lang: String, level: SensorLevels.Gas, value: Double?): String {
        val danger = level == SensorLevels.Gas.DANGER
        val n = value?.takeIf { !it.isNaN() && !it.isInfinite() }?.roundToInt()
        return when (language(lang)) {
            "ru" -> (if (danger) "Внимание! Опасный уровень газа" else "Внимание! Уровень газа повышен") +
                (if (n != null) ", $n" else "") +
                (if (danger) ". Немедленно проветрите помещение." else ". Проверьте помещение и проветрите.")
            "uz" -> (if (danger) "Diqqat! Gaz darajasi xavfli" else "Diqqat! Gaz darajasi oshgan") +
                (if (n != null) ", $n" else "") +
                (if (danger) ". Xonani darhol shamollating." else ". Xonani tekshiring va shamollating.")
            "tr" -> (if (danger) "Dikkat! Tehlikeli gaz seviyesi" else "Dikkat! Gaz seviyesi yükseldi") +
                (if (n != null) ", $n" else "") +
                (if (danger) ". Odayı hemen havalandırın." else ". Odayı kontrol edin ve havalandırın.")
            else -> (if (danger) "Warning! Dangerous gas level" else "Warning! The gas level is elevated") +
                (if (n != null) ", $n" else "") +
                (if (danger) ". Ventilate the room immediately." else ". Check the room and ventilate.")
        }
    }
}

/** State shared between the screen and the background service. */
object GasMonitor {
    /** True while MainActivity is started (on screen). Then the screen announces alerts, not the service. */
    @Volatile var uiVisible = false

    /**
     * One alert policy for the whole process, shared by the screen and the service so that an alert
     * announced by one is never announced again by the other (e.g. when you press Home). Both only
     * touch it from the main thread.
     */
    val policy = GasAlertPolicy()

    /** Shared by the screen and the service so only one of them ever dials for the same danger. */
    val callPolicy = GasCallPolicy()
}
