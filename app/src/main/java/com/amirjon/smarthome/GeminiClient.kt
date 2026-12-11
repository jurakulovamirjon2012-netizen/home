package com.amirjon.smarthome

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

class GeminiException(
    val kind: Kind,
    message: String,
    /** True when some text had already been streamed to the user before the failure. */
    val partial: Boolean = false,
    /** Technical detail for logs and the Settings test only; never shown in the chat. */
    val detail: String = ""
) : Exception(message) {
    enum class Kind { NO_KEY, AUTH, RATE_LIMIT, NOT_FOUND, SERVER, BAD_REQUEST, NETWORK, TIMEOUT, EMPTY }
}

/**
 * Talks to the Gemini API. One shared OkHttp client (HTTP/2, pooled connections) is reused for
 * every request so only the first call pays the TLS handshake. Responses are streamed
 * (streamGenerateContent + SSE) so the first sentence can be spoken before the answer is complete.
 *
 * The API key travels only in the x-goog-api-key header and is never logged.
 */
class GeminiClient(private val prefs: Prefs) {

    data class FunctionCall(val name: String, val args: JSONObject, val rawPart: JSONObject)

    data class StreamResult(
        val text: String,
        val modelParts: JSONArray,
        val calls: List<FunctionCall>,
        val model: String,
        val firstTokenMs: Long,
        val totalMs: Long
    )

    data class Grounded(
        val text: String,
        val verified: Boolean,
        val queries: List<String>,
        val sources: List<String>,
        val totalMs: Long
    )

    companion object {
        private const val TAG = "SmartHomeGemini"

        /** Shared by every client instance, so a model found dead stays skipped for the whole session. */
        val chain = ModelChain()
        private const val BASE = "https://generativelanguage.googleapis.com/v1beta/models"

        private val shared: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectionPool(ConnectionPool(4, 5, TimeUnit.MINUTES))
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .callTimeout(75, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

        /** Streaming requests give up on a silent model after 15 s so the next model can answer instead. */
        private val streamClient: OkHttpClient by lazy { shared.newBuilder().readTimeout(15, TimeUnit.SECONDS).build() }

        @Volatile private var lastWarm = 0L

        /** Models that accept thinkingBudget = 0 (turns reasoning off, which cuts latency a lot). */
        fun supportsThinkingOff(model: String): Boolean =
            model.startsWith("gemini-2.5-flash") || (isGemini3(model) && !model.contains("pro"))

        fun isGemini3(model: String): Boolean = model.startsWith("gemini-3")

        fun mapHttpError(code: Int, body: String): GeminiException {
            val msg = try { JSONObject(body).optJSONObject("error")?.optString("message").orEmpty() } catch (_: Exception) { "" }
            val detail = "HTTP $code ${msg.take(160)}".trim()
            return when {
                code == 400 && (msg.contains("API key", true) || body.contains("API_KEY_INVALID")) ->
                    GeminiException(GeminiException.Kind.AUTH, "My AI key was not accepted. Please check it in Settings.", detail = detail)
                code == 401 || code == 403 ->
                    GeminiException(GeminiException.Kind.AUTH, "My AI is not allowed to answer with this key. Please check the key in Settings.", detail = detail)
                code == 404 ->
                    GeminiException(GeminiException.Kind.NOT_FOUND, "That AI model is not available right now.", detail = detail)
                code == 429 ->
                    GeminiException(GeminiException.Kind.RATE_LIMIT, "I'm getting too many requests right now. Give me a few seconds.", detail = detail)
                code in 500..599 ->
                    GeminiException(GeminiException.Kind.SERVER, "My AI is busy for a moment. Please try again.", detail = detail)
                else ->
                    GeminiException(GeminiException.Kind.BAD_REQUEST, "I couldn't process that one. Please try again.", detail = detail)
            }
        }

        fun mapNetworkError(e: Exception, partial: Boolean): GeminiException = when (e) {
            is UnknownHostException -> GeminiException(GeminiException.Kind.NETWORK, "I can't reach the internet right now.", partial)
            is SocketTimeoutException -> GeminiException(GeminiException.Kind.TIMEOUT, "That took too long. Please try again.", partial)
            is IOException -> GeminiException(GeminiException.Kind.NETWORK, "My connection dropped for a moment. Please try again.", partial)
            else -> GeminiException(GeminiException.Kind.BAD_REQUEST, "Something went wrong on my side. Please try again.", partial, detail = e.javaClass.simpleName + ": " + (e.message?.take(100) ?: ""))
        }
    }

    private fun modelCandidates(): List<String> =
        chain.candidates(prefs.geminiModel.ifBlank { Prefs.DEFAULT_GEMINI_MODEL })

    /** Models tried for Google Search grounding: the 2.5 Flash family supports it on every key, so it goes first. */
    private fun groundingCandidates(): List<String> {
        val configured = prefs.geminiModel.ifBlank { Prefs.DEFAULT_GEMINI_MODEL }
        return (listOf("gemini-2.5-flash", "gemini-2.5-flash-lite", configured) + chain.candidates(configured)).distinct()
            .filter { it in chain.candidates(configured) }
    }

    /** Opens the TLS/HTTP2 connection ahead of time so the first real request is faster. */
    fun warmUp() {
        val now = System.currentTimeMillis()
        if (now - lastWarm < 45_000L) return
        lastWarm = now
        Thread {
            try {
                shared.newCall(Request.Builder().url("https://generativelanguage.googleapis.com/").head().build())
                    .execute().close()
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }
    }

    // ------------------------------------------------------------------ streaming chat

    suspend fun stream(
        system: String,
        contents: JSONArray,
        tools: JSONArray?,
        onText: (String) -> Unit
    ): StreamResult {
        if (prefs.geminiKey.isBlank()) throw GeminiException(GeminiException.Kind.NO_KEY, "To use my AI, add a Gemini key in Settings.")
        var last: GeminiException? = null
        val candidates = modelCandidates()
        for ((i, model) in candidates.withIndex()) {
            try {
                val r = streamOnce(model, system, contents, tools, onText)
                chain.markGood(model)
                return r
            } catch (e: GeminiException) {
                last = e
                Log.w(TAG, "model $model failed: ${e.kind} ${e.detail}")
                if (e.kind == GeminiException.Kind.NOT_FOUND) chain.markDead(model)
                val retryable = e.kind in setOf(
                    GeminiException.Kind.NOT_FOUND, GeminiException.Kind.SERVER, GeminiException.Kind.RATE_LIMIT,
                    GeminiException.Kind.TIMEOUT, GeminiException.Kind.BAD_REQUEST, GeminiException.Kind.EMPTY
                )
                if (e.partial || !retryable || i >= candidates.lastIndex) throw e
            }
        }
        throw last ?: GeminiException(GeminiException.Kind.SERVER, "My AI is busy for a moment. Please try again.")
    }

    private suspend fun streamOnce(
        model: String,
        system: String,
        contents: JSONArray,
        tools: JSONArray?,
        onText: (String) -> Unit,
        thinkingOff: Boolean = supportsThinkingOff(model)
    ): StreamResult = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", contents)
            .put("generationConfig", generationConfig(model, thinkingOff, maxTokens = 450))
        if (tools != null && tools.length() > 0) body.put("tools", tools)

        val req = Request.Builder()
            .url("$BASE/$model:streamGenerateContent?alt=sse")
            .header("x-goog-api-key", prefs.geminiKey)
            .header("Accept", "text/event-stream")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()

        val call = streamClient.newCall(req)
        val handle = currentCoroutineContext().job.invokeOnCompletion { call.cancel() }
        var emitted = false
        val text = StringBuilder()
        val parts = JSONArray()
        val calls = ArrayList<FunctionCall>()
        var firstToken = -1L
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    val err = mapHttpError(resp.code, resp.body?.string().orEmpty())
                    if (err.kind == GeminiException.Kind.BAD_REQUEST && thinkingOff && (err.message ?: "").contains("thinking", true)) {
                        throw RetryWithoutThinking()
                    }
                    throw err
                }
                val src = resp.body?.source() ?: throw GeminiException(GeminiException.Kind.EMPTY, "I didn't get an answer. Please try again.")
                while (true) {
                    val line = src.readUtf8Line() ?: break
                    if (!line.startsWith("data:")) continue
                    val payload = line.substring(5).trim()
                    if (payload.isEmpty() || payload == "[DONE]") continue
                    val chunk = try { JSONObject(payload) } catch (_: Exception) { continue }

                    chunk.optJSONObject("promptFeedback")?.optString("blockReason")?.takeIf { it.isNotBlank() }?.let {
                        throw GeminiException(GeminiException.Kind.BAD_REQUEST, "I can't help with that one.")
                    }
                    val cand = chunk.optJSONArray("candidates")?.optJSONObject(0) ?: continue
                    val ps = cand.optJSONObject("content")?.optJSONArray("parts") ?: continue
                    for (k in 0 until ps.length()) {
                        val p = ps.optJSONObject(k) ?: continue
                        val fc = p.optJSONObject("functionCall")
                        if (fc != null) {
                            calls += FunctionCall(fc.optString("name"), fc.optJSONObject("args") ?: JSONObject(), p)
                            parts.put(p)
                            if (firstToken < 0) firstToken = elapsedMs(started)
                        } else if (p.has("text") && !p.optBoolean("thought", false)) {
                            val t = p.optString("text")
                            if (t.isEmpty()) continue
                            if (firstToken < 0) firstToken = elapsedMs(started)
                            text.append(t)
                            val last = if (parts.length() > 0) parts.optJSONObject(parts.length() - 1) else null
                            if (last != null && last.has("text") && !last.has("functionCall")) {
                                last.put("text", last.optString("text") + t)
                            } else {
                                parts.put(JSONObject().put("text", t))
                            }
                            emitted = true
                            onText(t)
                        }
                    }
                }
            }
        } catch (e: RetryWithoutThinking) {
            handle.dispose()
            return@withContext streamOnce(model, system, contents, tools, onText, thinkingOff = false)
        } catch (e: GeminiException) {
            throw GeminiException(e.kind, e.message ?: "Gemini error", partial = emitted)
        } catch (e: Exception) {
            if (call.isCanceled() && !currentCoroutineContext().job.isActive) throw e
            throw mapNetworkError(e, emitted)
        } finally {
            handle.dispose()
        }

        if (text.isEmpty() && calls.isEmpty()) {
            throw GeminiException(GeminiException.Kind.EMPTY, "I didn't get an answer. Please try again.")
        }
        val total = elapsedMs(started)
        Log.d(TAG, "stream model=$model firstToken=${firstToken}ms total=${total}ms calls=${calls.size}")
        StreamResult(text.toString(), parts, calls, model, firstToken.coerceAtLeast(0), total)
    }

    private class RetryWithoutThinking : RuntimeException()

    // ------------------------------------------------------------------ Google Search grounding

    /**
     * One-shot question answered with Gemini's Google Search grounding. This is a separate request
     * (no function declarations) because the API does not allow every tool combination in one call.
     * [Grounded.verified] is true only if Gemini really returned search sources.
     */
    suspend fun grounded(query: String, language: String?, dateLine: String): Grounded = withContext(Dispatchers.IO) {
        if (prefs.geminiKey.isBlank()) throw GeminiException(GeminiException.Kind.NO_KEY, "To use my AI, add a Gemini key in Settings.")
        val started = System.nanoTime()
        val langRule = if (language.isNullOrBlank()) "the same language as the question" else language
        val system = "Answer using Google Search results. $dateLine Reply in $langRule (Uzbek in Latin letters), " +
            "in at most three short plain-text sentences suitable for reading aloud: no markdown, no lists, no links. " +
            "Mention the source or date briefly when it matters. If the results do not clearly answer, say you could not verify it."
        var firstErr: GeminiException? = null
        var lastErr: GeminiException? = null
        for (model in groundingCandidates().take(3)) {
            if (firstErr != null && elapsedMs(started) > 25_000) break   // keep the whole search under the tool time limit
            val body = JSONObject()
                .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
                .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", query)))))
                .put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
                .put("generationConfig", generationConfig(model, supportsThinkingOff(model), maxTokens = 400))
            val req = Request.Builder()
                .url("$BASE/$model:generateContent")
                .header("x-goog-api-key", prefs.geminiKey)
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
            val call = shared.newBuilder().callTimeout(14, TimeUnit.SECONDS).build().newCall(req)
            val handle = currentCoroutineContext().job.invokeOnCompletion { call.cancel() }
            try {
                call.execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) throw mapHttpError(resp.code, raw)
                    val json = JSONObject(raw)
                    val cand = json.optJSONArray("candidates")?.optJSONObject(0)
                    val ps = cand?.optJSONObject("content")?.optJSONArray("parts")
                    val sb = StringBuilder()
                    if (ps != null) for (i in 0 until ps.length()) {
                        val p = ps.optJSONObject(i) ?: continue
                        if (p.has("text") && !p.optBoolean("thought", false)) sb.append(p.optString("text"))
                    }
                    val meta = cand?.optJSONObject("groundingMetadata")
                    val queries = ArrayList<String>()
                    meta?.optJSONArray("webSearchQueries")?.let { a -> for (i in 0 until a.length()) queries += a.optString(i) }
                    val sources = LinkedHashSet<String>()
                    meta?.optJSONArray("groundingChunks")?.let { a ->
                        for (i in 0 until a.length()) {
                            val w = a.optJSONObject(i)?.optJSONObject("web") ?: continue
                            val t = w.optString("title").ifBlank { w.optString("uri") }
                            if (t.isNotBlank()) sources += t
                        }
                    }
                    val verified = sources.isNotEmpty() || queries.isNotEmpty()
                    val total = elapsedMs(started)
                    Log.d(TAG, "grounded model=$model verified=$verified queries=${queries.size} sources=${sources.size} total=${total}ms")
                    return@withContext Grounded(sb.toString().trim(), verified && sb.isNotBlank(), queries, sources.take(4), total)
                }
            } catch (e: GeminiException) {
                // Access, quota and request errors can be specific to one model (e.g. grounding not allowed on a
                // free key for a newer model), so try the next model before giving up.
                if (e.kind == GeminiException.Kind.NO_KEY) throw e
                if (e.kind == GeminiException.Kind.NOT_FOUND) chain.markDead(model)
                if (firstErr == null) firstErr = e
                lastErr = e
                Log.w(TAG, "grounding with $model failed (${e.kind}: ${e.message}), trying next")
            } catch (e: Exception) {
                if (!currentCoroutineContext().job.isActive) throw e
                throw mapNetworkError(e, false)
            } finally {
                handle.dispose()
            }
        }
        throw firstErr ?: lastErr ?: GeminiException(GeminiException.Kind.SERVER, "I can't search the web right now.")
    }

    // ------------------------------------------------------------------ connection test

    /** Sends a tiny request with the given key (not necessarily saved yet). Returns the round-trip time. */
    suspend fun ping(apiKey: String, model: String): Result<Long> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) return@withContext Result.failure(GeminiException(GeminiException.Kind.NO_KEY, "Enter a Gemini API key first."))
        val m = model.ifBlank { Prefs.DEFAULT_GEMINI_MODEL }
        val started = System.nanoTime()
        try {
            val body = JSONObject()
                .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", "Reply with the single word OK")))))
                .put("generationConfig", generationConfig(m, supportsThinkingOff(m), maxTokens = 16))
            val req = Request.Builder()
                .url("$BASE/$m:generateContent")
                .header("x-goog-api-key", apiKey)
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
            shared.newCall(req).execute().use { r ->
                val raw = r.body?.string().orEmpty()
                if (!r.isSuccessful) Result.failure(mapHttpError(r.code, raw))
                else Result.success(elapsedMs(started))
            }
        } catch (e: Exception) {
            Result.failure(mapNetworkError(e, false))
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun generationConfig(model: String, thinkingOff: Boolean, maxTokens: Int): JSONObject {
        val g = JSONObject().put("maxOutputTokens", maxTokens)
        // Gemini 3.x asks callers to leave temperature at its default and to use thinkingLevel (not thinkingBudget).
        if (!isGemini3(model)) g.put("temperature", 0.7)
        if (thinkingOff) {
            g.put(
                "thinkingConfig",
                if (isGemini3(model)) JSONObject().put("thinkingLevel", "minimal") else JSONObject().put("thinkingBudget", 0)
            )
        } else if (model.startsWith("gemini-2.5-pro")) {
            g.put("thinkingConfig", JSONObject().put("thinkingBudget", 128))   // Pro cannot switch thinking off; 128 is its minimum
        } else if (isGemini3(model) && model.contains("pro")) {
            g.put("thinkingConfig", JSONObject().put("thinkingLevel", "low"))
        }
        return g
    }

    private fun elapsedMs(startNanos: Long) = (System.nanoTime() - startNanos) / 1_000_000L
}
