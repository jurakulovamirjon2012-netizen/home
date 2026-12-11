package com.amirjon.smarthome

/**
 * Decides which Gemini models to try, in order, so a missing, retired or overloaded model never
 * reaches the user as an error. Pure Kotlin (unit-tested).
 *
 * - The model that last worked goes first, then the one chosen in Settings, then safe fallbacks
 *   (including "-latest" aliases, which Google keeps pointing at a live model).
 * - A model that answered "not found" is skipped for the rest of the session.
 */
class ModelChain(private val fallbacks: List<String> = DEFAULT_FALLBACKS) {

    private val dead = HashSet<String>()
    @Volatile private var preferred: String? = null

    @Synchronized
    fun candidates(configured: String): List<String> {
        val all = (listOfNotNull(preferred, configured.takeIf { it.isNotBlank() }) + fallbacks).distinct()
        val alive = all.filter { it !in dead }
        return alive.ifEmpty { fallbacks }   // never end up with nothing to try
    }

    @Synchronized fun markDead(model: String) { dead.add(model); if (preferred == model) preferred = null }

    @Synchronized fun markGood(model: String) { dead.remove(model); preferred = model }

    @Synchronized fun reset() { dead.clear(); preferred = null }

    companion object {
        val DEFAULT_FALLBACKS = listOf(
            "gemini-2.5-flash",
            "gemini-2.5-flash-lite",
            "gemini-flash-latest",
            "gemini-flash-lite-latest",
            "gemini-2.0-flash"
        )
    }
}
