package com.amirjon.smarthome

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

data class ChatMessage(
    /** "user", "assistant", "tool" (an action the assistant ran) or "error". */
    val role: String,
    val text: String,
    val ts: Long = System.currentTimeMillis(),
    val sources: List<String> = emptyList()
)

class Conversation(
    val id: String,
    var title: String,
    val startedAt: Long,
    var updatedAt: Long,
    val messages: MutableList<ChatMessage> = ArrayList()
)

/**
 * Keeps the conversation shown on screen and past conversations (history screen). Stored as one
 * JSON file in the app's private storage; nothing leaves the device. If [Prefs.saveHistory] is off
 * the current conversation stays in memory only.
 */
class ConversationStore(private val context: Context) {

    private val file = File(context.filesDir, "conversations.json")
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "conversation-writer").apply { isDaemon = true } }
    private val all = ArrayList<Conversation>()
    private var current: Conversation? = null
    private var loaded = false

    private val maxConversations = 40
    private val maxMessages = 200

    private fun persistEnabled() = Prefs(context).saveHistory

    @Synchronized
    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        try {
            if (!file.exists()) return
            val arr = JSONArray(file.readText())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val c = Conversation(o.optString("id"), o.optString("title"), o.optLong("startedAt"), o.optLong("updatedAt"))
                val ms = o.optJSONArray("messages") ?: JSONArray()
                for (k in 0 until ms.length()) {
                    val m = ms.optJSONObject(k) ?: continue
                    val src = ArrayList<String>()
                    m.optJSONArray("sources")?.let { a -> for (j in 0 until a.length()) src += a.optString(j) }
                    c.messages += ChatMessage(m.optString("role"), m.optString("text"), m.optLong("ts"), src)
                }
                if (c.id.isNotBlank()) all += c
            }
        } catch (_: Exception) {
            // A corrupt file must never crash the app; start fresh.
            all.clear()
        }
    }

    @Synchronized
    fun current(): Conversation {
        ensureLoaded()
        current?.let { return it }
        val c = Conversation(UUID.randomUUID().toString(), "New conversation", System.currentTimeMillis(), System.currentTimeMillis())
        all.add(0, c)
        current = c
        return c
    }

    /** Starts a fresh conversation (the previous one stays in history if it has any messages). */
    @Synchronized
    fun startNew(): Conversation {
        ensureLoaded()
        current?.let { if (it.messages.isEmpty()) all.remove(it) }
        current = null
        return current()
    }

    @Synchronized
    fun append(msg: ChatMessage) {
        val c = current()
        c.messages += msg
        while (c.messages.size > maxMessages) c.messages.removeAt(0)
        c.updatedAt = msg.ts
        if (msg.role == "user" && c.title == "New conversation") c.title = msg.text.trim().replace('\n', ' ').take(48)
        save()
    }

    @Synchronized
    fun updateLast(role: String, text: String, sources: List<String>) {
        val c = current()
        val idx = c.messages.indexOfLast { it.role == role }
        if (idx >= 0) c.messages[idx] = c.messages[idx].copy(text = text, sources = sources)
        save()
    }

    @Synchronized
    fun list(): List<Conversation> {
        ensureLoaded()
        return all.filter { it.messages.isNotEmpty() }.sortedByDescending { it.updatedAt }
    }

    @Synchronized
    fun get(id: String): Conversation? {
        ensureLoaded()
        return all.firstOrNull { it.id == id }
    }

    @Synchronized
    fun resume(id: String): Conversation? {
        val c = get(id) ?: return null
        current = c
        return c
    }

    @Synchronized
    fun delete(id: String) {
        ensureLoaded()
        all.removeAll { it.id == id }
        if (current?.id == id) current = null
        save()
    }

    @Synchronized
    fun clearAll() {
        ensureLoaded()
        all.clear()
        current = null
        save()
        try { file.delete() } catch (_: Exception) {}
    }

    @Synchronized
    private fun save() {
        if (!persistEnabled()) return
        while (all.size > maxConversations) all.removeAt(all.lastIndex)
        val snapshot = JSONArray()
        for (c in all) {
            if (c.messages.isEmpty()) continue
            val ms = JSONArray()
            for (m in c.messages) {
                ms.put(JSONObject().put("role", m.role).put("text", m.text).put("ts", m.ts).put("sources", JSONArray(m.sources)))
            }
            snapshot.put(JSONObject().put("id", c.id).put("title", c.title).put("startedAt", c.startedAt).put("updatedAt", c.updatedAt).put("messages", ms))
        }
        val text = snapshot.toString()
        io.execute {
            try {
                val tmp = File(file.parentFile, "conversations.json.tmp")
                tmp.writeText(text)
                if (!tmp.renameTo(file)) { file.writeText(text); tmp.delete() }
            } catch (_: Exception) {
            }
        }
    }
}
