package com.amirjon.smarthome

/**
 * One-word routines: "good night", "I'm leaving", "I'm home". Each scene is a short list of steps the
 * app runs through the same tools as single commands, so every step is confirmed by its device.
 * Pure Kotlin (unit-tested).
 */
object Scenes {

    sealed class Step {
        data class Device(val device: String, val on: Boolean) : Step()
        object StopMusic : Step()
    }

    class Scene(val id: String, val title: String, val steps: List<Step>)

    val all: List<Scene> = listOf(
        Scene("night", "Good night", listOf(Step.Device("light", false), Step.Device("vent", false), Step.StopMusic)),
        Scene("away", "Leaving", listOf(Step.Device("light", false), Step.Device("vent", false), Step.StopMusic)),
        Scene("home", "I'm home", listOf(Step.Device("light", true))),
        Scene("fresh", "Fresh air", listOf(Step.Device("vent", true), Step.Device("light", true)))
    )

    fun byId(id: String): Scene? = all.firstOrNull { it.id == id }

    private fun tokens(s: String) = s.lowercase().replace(Regex("[ʻʼ’‘`´']"), "").split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }

    /** The scene a short sentence asks for, or null. */
    fun match(text: String): Scene? {
        val t = tokens(text)
        if (t.isEmpty() || t.size > 6) return null
        val s = t.joinToString(" ")
        return when {
            Regex("good night|goodnight|night mode|спокойной ночи|спокойной|доброй ночи|xayrli tun|xayrli tun").containsMatchIn(s) -> byId("night")
            Regex("^(i am |im )?(leaving|going out|going to work)|ухожу|ухожу из дома|ketyapman|ketdim|uydan ketyapman").containsMatchIn(s) -> byId("away")
            Regex("^(i am |im )?(home|back)\\b|\\bi am home\\b|\\bim home\\b|я дома|я вернулся|uydaman|keldim").containsMatchIn(s) -> byId("home")
            Regex("scene fresh|fresh air|свежий воздух|toza havo").containsMatchIn(s) -> byId("fresh")
            else -> null
        }
    }
}
