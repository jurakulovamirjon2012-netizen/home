package com.amirjon.smarthome

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Saves the assistant's memory ([MemoryList]) as a small JSON file in the app's private storage. Nothing else touches it. */
class MemoryStore(context: Context) {

    private val file = File(context.filesDir, "memory.json")
    private val list = MemoryList()
    private var loaded = false

    @Synchronized
    private fun ensure() {
        if (loaded) return
        loaded = true
        try {
            if (!file.exists()) return
            val arr = JSONArray(file.readText())
            val items = ArrayList<MemoryList.Item>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val t = o.optString("text")
                if (t.isNotBlank()) items += MemoryList.Item(o.optLong("id", (i + 1).toLong()), t, o.optLong("ts"))
            }
            list.load(items)
        } catch (_: Exception) {
            // A damaged file is ignored rather than crashing the app.
        }
    }

    @Synchronized
    private fun save() {
        try {
            val arr = JSONArray()
            for (m in list.all()) arr.put(JSONObject().put("id", m.id).put("text", m.text).put("ts", m.ts))
            val tmp = File(file.parentFile, "memory.json.tmp")
            tmp.writeText(arr.toString())
            if (!tmp.renameTo(file)) { file.writeText(arr.toString()); tmp.delete() }
        } catch (_: Exception) {
        }
    }

    @Synchronized fun all(): List<MemoryList.Item> { ensure(); return list.all() }

    @Synchronized fun add(text: String): MemoryList.AddResult {
        ensure()
        val r = list.add(text)
        if (r is MemoryList.AddResult.Added || r is MemoryList.AddResult.Updated) save()
        return r
    }

    @Synchronized fun find(query: String): List<MemoryList.Item> { ensure(); return list.find(query) }

    @Synchronized fun remove(id: Long): Boolean { ensure(); val r = list.removeById(id); if (r) save(); return r }

    @Synchronized fun clear() { ensure(); list.clear(); save() }

    /** Everything the assistant should know, for its instructions. Built-in facts come first. */
    @Synchronized fun promptBlock(): String {
        ensure()
        val saved = list.promptLines()
        return Identity.builtIn.joinToString("\n") { "- $it" } + if (saved.isNotEmpty()) "\n$saved" else ""
    }
}
