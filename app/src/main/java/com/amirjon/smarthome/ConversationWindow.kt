package com.amirjon.smarthome

/**
 * Sliding conversation memory: the last [maxExchanges] user/assistant exchanges, trimmed so the
 * total size stays within [maxChars] (a cheap stand-in for a token budget). Pure Kotlin.
 *
 * [epoch] changes on every [clear], so a reply that finishes after the user started a new
 * conversation can be recognised and dropped instead of leaking into the new one.
 */
class ConversationWindow(
    private val maxExchanges: Int = 10,
    private val maxChars: Int = 7000,
    private val maxReplyChars: Int = 700
) {
    data class Turn(val user: String, val model: String)

    private val turns = ArrayDeque<Turn>()

    @Volatile
    var epoch: Int = 0
        private set

    @Synchronized
    fun add(user: String, model: String) {
        if (user.isBlank() || model.isBlank()) return
        turns.addLast(Turn(user.trim().take(1200), model.trim().take(maxReplyChars)))
        while (turns.size > maxExchanges) turns.removeFirst()
        while (turns.size > 1 && totalChars() > maxChars) turns.removeFirst()
    }

    @Synchronized
    fun snapshot(): List<Turn> = turns.toList()

    @Synchronized
    fun clear() {
        turns.clear()
        epoch++
    }

    @Synchronized
    fun restore(list: List<Turn>) {
        turns.clear()
        epoch++
        list.takeLast(maxExchanges).forEach { turns.addLast(it) }
    }

    @Synchronized
    fun size(): Int = turns.size

    private fun totalChars(): Int = turns.sumOf { it.user.length + it.model.length }
}
