package com.amirjon.smarthome

data class DeviceInfo(
    val id: String,
    val name: String,
    val type: String = "",
    val room: String = ""
)

sealed class MatchResult {
    data class Found(val device: DeviceInfo) : MatchResult()
    data class Ambiguous(val candidates: List<DeviceInfo>) : MatchResult()
    object NotFound : MatchResult()
}

/**
 * Resolves a spoken device name ("bedroom light", "the fan") to a real SinricPro device.
 * Never invents devices: it only ever returns one of the devices it was given.
 * Pure Kotlin (unit-tested).
 */
object DeviceMatcher {

    private val noise = setOf("the", "my", "a", "an", "please", "to", "in", "of")

    fun normalize(s: String): String =
        s.lowercase()
            .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun tokens(s: String): List<String> =
        normalize(s).split(' ').filter { it.isNotEmpty() && it !in noise }

    /**
     * @param aliases normalized word -> device id, used only when no device name matches
     *                (for the two panel devices "light" and "vent").
     */
    fun match(
        query: String,
        devices: List<DeviceInfo>,
        aliases: Map<String, String> = emptyMap()
    ): MatchResult {
        if (devices.isEmpty()) return MatchResult.NotFound
        val q = tokens(query)
        if (q.isEmpty()) return MatchResult.NotFound
        val qNorm = q.joinToString(" ")

        // 1. exact name
        val exact = devices.filter { tokens(it.name).joinToString(" ") == qNorm }
        if (exact.size == 1) return MatchResult.Found(exact[0])
        if (exact.size > 1) return MatchResult.Ambiguous(exact)

        // 2. all query words appear in the device name (query "bedroom" -> "Bedroom Light")
        val contains = devices.filter { d ->
            val t = tokens(d.name) + tokens(d.room)
            q.all { it in t }
        }
        if (contains.size == 1) return MatchResult.Found(contains[0])
        if (contains.size > 1) {
            val minLen = contains.minOf { tokens(it.name).size }
            val tightest = contains.filter { tokens(it.name).size == minLen }
            return if (tightest.size == 1) MatchResult.Found(tightest[0]) else MatchResult.Ambiguous(contains)
        }

        // 3. all device-name words appear in the query ("turn on bedroom light")
        val inQuery = devices.filter { d ->
            val t = tokens(d.name)
            t.isNotEmpty() && t.all { it in q }
        }
        if (inQuery.isNotEmpty()) {
            val maxLen = inQuery.maxOf { tokens(it.name).size }
            val best = inQuery.filter { tokens(it.name).size == maxLen }
            return if (best.size == 1) MatchResult.Found(best[0]) else MatchResult.Ambiguous(best)
        }

        // 4. configured aliases ("light", "vent")
        for (w in q) {
            val id = aliases[w] ?: continue
            devices.firstOrNull { it.id == id }?.let { return MatchResult.Found(it) }
        }

        // 5. typo tolerance on single words (edit distance <= 1 for words of 5+ letters)
        // Score = query words that match a device word exactly or with one typo. At least one
        // word must be a genuine near-miss, otherwise this is just a vague query, not a typo.
        var bestScore = 0
        val best = ArrayList<DeviceInfo>()
        for (d in devices) {
            val t = tokens(d.name)
            var score = 0
            var typos = 0
            for (qw in q) {
                if (qw in t) {
                    score++
                } else if (qw.length >= 5 && t.any { dw -> dw.length >= 5 && editDistance(qw, dw) <= 1 }) {
                    score++
                    typos++
                }
            }
            if (typos == 0) continue
            if (score > bestScore) {
                bestScore = score
                best.clear()
                best.add(d)
            } else if (score == bestScore) {
                best.add(d)
            }
        }
        if (best.size == 1) return MatchResult.Found(best[0])
        if (best.size > 1) return MatchResult.Ambiguous(best)

        return MatchResult.NotFound
    }

    private fun editDistance(a: String, b: String): Int {
        if (a == b) return 0
        if (kotlin.math.abs(a.length - b.length) > 1) return 2
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]
            dp[0] = i
            for (j in 1..b.length) {
                val tmp = dp[j]
                dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1)
                prev = tmp
            }
        }
        return dp[b.length]
    }

    private val sensitiveWords = setOf(
        "lock", "door", "garage", "gate", "heater", "oven", "stove", "boiler", "alarm", "siren",
        "замок", "дверь", "ворота", "гараж", "печь", "плита", "эшик", "eshik", "darvoza", "qulf"
    )

    /** Devices where a wrong command could be unsafe: the assistant must ask for confirmation. */
    fun isSensitive(device: DeviceInfo): Boolean {
        val all = tokens(device.name) + tokens(device.type) + tokens(device.room)
        return all.any { it in sensitiveWords }
    }
}
