package com.amirjon.smarthome

import org.json.JSONArray
import org.json.JSONObject

/**
 * Reads SinricPro documents and live events: power state, temperature, humidity and gas.
 * No network and no Android UI here, so it can be unit-tested.
 *
 * SinricPro has no "gas sensor" device type, so people register their MQ-style sensor as an Air
 * Quality sensor (pm1 / pm2_5 / pm10), a Temperature sensor, or a custom device. [readGas] therefore
 * accepts gas-like names first, then those fields, and an explicit field name can be forced.
 */
object SensorParser {

    data class Reading(val power: Boolean?, val temperature: Double?, val humidity: Double?, val gas: Double?) {
        val hasAny: Boolean get() = power != null || temperature != null || humidity != null || gas != null
    }

    /** First value stored under [key] anywhere in the tree (also inside JSON written as a string). */
    fun find(node: Any?, key: String): Any? {
        when (node) {
            is JSONObject -> {
                if (node.has(key)) return node.get(key)
                for (k in node.keys()) find(node.get(k), key)?.let { return it }
            }
            is JSONArray -> for (i in 0 until node.length()) find(node.get(i), key)?.let { return it }
            is String -> if (node.startsWith("{")) {
                try { return find(JSONObject(node), key) } catch (_: Exception) {}
            }
        }
        return null
    }

    fun number(node: Any?, key: String): Double? =
        when (val v = find(node, key)) {
            is Number -> v.toDouble()
            is String -> v.toDoubleOrNull()
            else -> null
        }

    /** "On"/"Off" from a device document or an event, or null if it has no power state. */
    fun powerOn(node: Any?): Boolean? {
        val s = (find(node, "state") as? String) ?: (find(node, "powerState") as? String) ?: return null
        return when {
            s.equals("On", true) -> true
            s.equals("Off", true) -> false
            else -> null
        }
    }

    /** Pulls power, temperature and humidity out of a device document or live event (loose key matching). */
    fun readSensors(node: Any?): Reading {
        var t: Double? = null
        var h: Double? = null
        for ((key, num) in numericLeaves(node)) {
            if (t == null && key.contains("temp")) t = num
            else if (h == null && key.contains("humid")) h = num
        }
        return Reading(powerOn(node), t, h, readGas(node, loose = false))
    }

    private val metaKeys = setOf(
        "id", "_id", "deviceid", "version", "lastseen", "lastactive", "timestamp", "created_at",
        "page", "limit", "total", "count", "status", "code"
    )

    private fun isMeta(key: String) =
        key in metaKeys || key.endsWith("id") || key.endsWith("at") || key.contains("time") || key.contains("date")

    /** Every numeric value in a document/event as (lowercased key, value), without ids and timestamps. */
    fun numericLeaves(node: Any?): List<Pair<String, Double>> {
        val out = ArrayList<Pair<String, Double>>()
        fun walk(n: Any?) {
            when (n) {
                is JSONObject -> for (k in n.keys()) {
                    val v = n.opt(k)
                    val key = k.lowercase()
                    val num = when (v) { is Number -> v.toDouble(); is String -> v.toDoubleOrNull(); else -> null }
                    if (num != null && !num.isNaN() && !isMeta(key)) out += key to num
                    if (v is JSONObject || v is JSONArray) walk(v)
                    else if (v is String && v.startsWith("{")) { try { walk(JSONObject(v)) } catch (_: Exception) {} }
                }
                is JSONArray -> for (i in 0 until n.length()) walk(n.opt(i))
            }
        }
        walk(node)
        return out
    }

    private val gasLike = listOf("gas", "ppm", "mq", "airquality", "air_quality", "smoke", "lpg", "methane")
    private val gasExact = listOf("aqi", "co", "co2", "pm2_5", "pm25", "pm2.5", "pm10", "pm1", "value", "level", "rangevalue", "temperature", "humidity")

    /** The gas reading, or null if the document/event carries none. A non-blank [field] is used first. */
    fun readGas(node: Any?, field: String = "", loose: Boolean = true): Double? {
        val leaves = numericLeaves(node)
        val f = field.trim().lowercase()
        if (f.isNotEmpty()) leaves.firstOrNull { it.first == f }?.let { return it.second }
        for (p in gasLike) leaves.firstOrNull { it.first.contains(p) }?.let { return it.second }
        if (!loose) return null
        for (p in gasExact) leaves.firstOrNull { it.first == p }?.let { return it.second }
        return null
    }

    /** Short text of what a device reported, e.g. "pm2_5=120, pm10=140". For the setup test. */
    fun describeNumbers(node: Any?): String =
        numericLeaves(node).distinctBy { it.first }.take(8)
            .joinToString(", ") { "${it.first}=${if (it.second % 1.0 == 0.0) it.second.toLong() else it.second}" }

    /** Account device list: may be wrapped in "devices" or "data", or be a bare array. */
    fun parseDevices(raw: String): List<DeviceInfo> {
        val trimmed = raw.trim()
        val arr: JSONArray = try {
            if (trimmed.startsWith("[")) JSONArray(trimmed)
            else {
                val o = JSONObject(trimmed)
                o.optJSONArray("devices")
                    ?: o.optJSONArray("data")
                    ?: o.optJSONObject("data")?.optJSONArray("devices")
                    ?: JSONArray()
            }
        } catch (_: Exception) {
            JSONArray()
        }
        val out = ArrayList<DeviceInfo>()
        for (i in 0 until arr.length()) {
            val d = arr.optJSONObject(i) ?: continue
            val id = d.optString("id").ifBlank { d.optString("_id") }
            val name = d.optString("name")
            if (id.isBlank() || name.isBlank()) continue
            out += DeviceInfo(id, name, label(d.opt("deviceType")).ifBlank { label(d.opt("product")) }, label(d.opt("room")))
        }
        return out
    }

    private fun label(v: Any?): String = when (v) {
        is String -> v
        is JSONObject -> v.optString("name").ifBlank { v.optString("code") }
        else -> ""
    }
}
