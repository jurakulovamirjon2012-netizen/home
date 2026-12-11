package com.amirjon.smarthome

import org.json.JSONArray

/**
 * A bounded history of gas / temperature / humidity readings for the Home chart.
 * Pure Kotlin plus org.json (unit-tested). [ReadingsStore] keeps it on disk.
 */
class ReadingsLog(private val maxSamples: Int = 2_880, private val minGapMs: Long = 60_000L) {

    data class Sample(val ts: Long, val gas: Double?, val temp: Double?, val hum: Double?)

    private val items = ArrayList<Sample>()

    @Synchronized fun size() = items.size

    /** Adds a sample unless the previous one is too recent. A gas jump of 25% or more is always stored. */
    @Synchronized fun add(s: Sample): Boolean {
        if (s.gas == null && s.temp == null && s.hum == null) return false
        val last = items.lastOrNull()
        if (last != null) {
            if (s.ts < last.ts) return false
            val jumped = s.gas != null && last.gas != null && last.gas > 0 && kotlin.math.abs(s.gas - last.gas) / last.gas >= 0.25
            if (s.ts - last.ts < minGapMs && !jumped) return false
        }
        items.add(s)
        while (items.size > maxSamples) items.removeAt(0)
        return true
    }

    @Synchronized fun since(fromTs: Long): List<Sample> = items.filter { it.ts >= fromTs }

    @Synchronized fun clear() = items.clear()

    /** Averages into at most [maxPoints] buckets so a day of data still draws as a smooth line. */
    fun downsample(list: List<Sample>, maxPoints: Int): List<Sample> {
        if (list.size <= maxPoints || maxPoints < 2) return list
        val per = Math.ceil(list.size / maxPoints.toDouble()).toInt()
        return list.chunked(per).map { c ->
            fun avg(f: (Sample) -> Double?): Double? = c.mapNotNull(f).takeIf { it.isNotEmpty() }?.average()
            Sample(c[c.size / 2].ts, avg { it.gas }, avg { it.temp }, avg { it.hum })
        }
    }

    data class Stats(val min: Double, val max: Double, val avg: Double)

    fun gasStats(list: List<Sample>): Stats? {
        val v = list.mapNotNull { it.gas }
        return if (v.isEmpty()) null else Stats(v.min(), v.max(), v.average())
    }

    @Synchronized fun toJson(): String {
        val a = JSONArray()
        for (s in items) a.put(JSONArray().put(s.ts).put(s.gas ?: JSONObjectNull).put(s.temp ?: JSONObjectNull).put(s.hum ?: JSONObjectNull))
        return a.toString()
    }

    @Synchronized fun load(json: String) {
        items.clear()
        try {
            val a = JSONArray(json)
            for (i in 0 until a.length()) {
                val r = a.optJSONArray(i) ?: continue
                fun d(k: Int): Double? = if (r.isNull(k)) null else r.optDouble(k).takeIf { !it.isNaN() }
                items.add(Sample(r.optLong(0), d(1), d(2), d(3)))
            }
        } catch (_: Exception) {
            items.clear()      // a damaged file just starts a fresh history
        }
        while (items.size > maxSamples) items.removeAt(0)
    }

    private companion object { val JSONObjectNull: Any = org.json.JSONObject.NULL }
}
