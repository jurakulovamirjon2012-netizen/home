package com.amirjon.smarthome

/**
 * Decides when the app may phone the number the user entered because of dangerous gas.
 * Only a DANGER level triggers it, only with a valid number and an enabled switch, and never more
 * than once per cooldown, so a flickering sensor cannot make the phone dial again and again.
 * Pure Kotlin (unit-tested).
 */
class GasCallPolicy(private val cooldownMs: Long = 10 * 60_000L) {

    private var lastCallAt = 0L

    fun shouldCall(enabled: Boolean, number: String, level: SensorLevels.Gas, now: Long): Boolean =
        enabled && isValid(number) && level == SensorLevels.Gas.DANGER &&
            (lastCallAt == 0L || now - lastCallAt >= cooldownMs)

    fun markCalled(now: Long) { lastCallAt = now }

    fun reset() { lastCallAt = 0L }

    companion object {
        /** Keeps a leading + and the digits: "+998 90 123-45-67" -> "+998901234567". */
        fun normalize(raw: String): String {
            val digits = raw.filter { it.isDigit() }
            return if (raw.trim().startsWith("+")) "+$digits" else digits
        }

        /** 5 to 15 digits (the international maximum). Short codes such as 101 or 112 are accepted from 3 digits. */
        fun isValid(raw: String): Boolean {
            val n = normalize(raw).removePrefix("+")
            return n.length in 3..15 && raw.all { it.isDigit() || it in "+ -()." }
        }
    }
}
