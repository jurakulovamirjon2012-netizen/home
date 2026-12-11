package com.amirjon.smarthome

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class SinricClient(private val prefs: Prefs) {

    private val api = "https://api.sinric.pro/api/v1"
    private val sseUrl = "https://sse.sinric.pro/sse/stream"

    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(18, TimeUnit.SECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .build()

    private val sseHttp = http.newBuilder()
        .readTimeout(0, TimeUnit.SECONDS)
        .build()

    private val deviceLocks = ConcurrentHashMap<String, Mutex>()
    private fun lockFor(deviceId: String): Mutex = deviceLocks.computeIfAbsent(deviceId) { Mutex() }

    // ---------------------------------------------------------------- commands

    suspend fun setPower(deviceId: String, on: Boolean): Result<Boolean> =
        sendAction(deviceId, "setPowerState", JSONObject().put("state", if (on) "On" else "Off"))
            .map { on }

    /** Brightness 0..100 for dimmable lights. */
    suspend fun setBrightness(deviceId: String, percent: Int): Result<Int> {
        val v = percent.coerceIn(0, 100)
        return sendAction(deviceId, "setBrightness", JSONObject().put("brightness", v)).map { v }
    }

    /** Power level 0..100 (fan speed and similar). */
    suspend fun setPowerLevel(deviceId: String, percent: Int): Result<Int> {
        val v = percent.coerceIn(0, 100)
        return sendAction(deviceId, "setPowerLevel", JSONObject().put("powerLevel", v)).map { v }
    }

    /** Sends one SinricPro action and reports the real outcome (never assumes success). */
    private suspend fun sendAction(deviceId: String, action: String, value: JSONObject): Result<Unit> =
        lockFor(deviceId).withLock {
            withContext(Dispatchers.IO) {
                if (prefs.sinricKey.isBlank()) {
                    return@withContext Result.failure(IllegalStateException("SinricPro API key missing"))
                }
                if (deviceId.isBlank()) {
                    return@withContext Result.failure(IllegalArgumentException("Device ID missing"))
                }
                try {
                    val body = JSONObject()
                        .put("type", "request")
                        .put("action", action)
                        .put("value", value.toString())
                        .toString()
                        .toRequestBody("application/json".toMediaType())

                    val req = Request.Builder()
                        .url("$api/devices/$deviceId/action")
                        .header("X-SINRIC-API-KEY", prefs.sinricKey)
                        .post(body)
                        .build()

                    http.newCall(req).execute().use { resp ->
                        val raw = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) {
                            return@withContext Result.failure(RuntimeException(httpMessage(resp.code, raw)))
                        }
                        val json = try { JSONObject(raw) } catch (_: Exception) { null }
                        val ok = json?.optBoolean("success", true) ?: true
                        if (ok) Result.success(Unit)
                        else Result.failure(RuntimeException(json?.optString("message").orEmpty().take(80).ifBlank { "Device command rejected" }))
                    }
                } catch (e: Exception) {
                    Result.failure(RuntimeException(networkMessage(e)))
                }
            }
        }

    // ---------------------------------------------------------------- reading

    suspend fun getDevice(deviceId: String): JSONObject? = withContext(Dispatchers.IO) {
        if (prefs.sinricKey.isBlank() || deviceId.isBlank()) return@withContext null
        try {
            val req = Request.Builder()
                .url("$api/devices/$deviceId")
                .header("X-SINRIC-API-KEY", prefs.sinricKey)
                .build()
            http.newCall(req).execute().use { r ->
                if (r.isSuccessful) JSONObject(r.body?.string() ?: "{}") else null
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Reads a device and extracts power/temperature/humidity/gas. Null if it could not be read. */
    suspend fun readDevice(deviceId: String): SensorParser.Reading? = getDevice(deviceId)?.let { SensorParser.readSensors(it) }

    /** Reads the gas device, taking the gas value from the field the device reports (or the one chosen in Home setup). */
    suspend fun readGasDevice(deviceId: String): SensorParser.Reading? =
        getDevice(deviceId)?.let { SensorParser.Reading(SensorParser.powerOn(it), null, null, SensorParser.readGas(it, prefs.gasField)) }

    /** Raw numbers a device currently reports, for diagnostics. */
    suspend fun describeDevice(deviceId: String): String? = getDevice(deviceId)?.let { SensorParser.describeNumbers(it) }

    @Volatile private var cached: List<DeviceInfo> = emptyList()
    @Volatile private var cachedAt = 0L

    /** All devices on the account (cached for 5 minutes). Empty list if the key is missing or the call fails. */
    suspend fun listDevices(force: Boolean = false): List<DeviceInfo> {
        val fresh = System.currentTimeMillis() - cachedAt < 5 * 60_000L
        if (!force && fresh && cached.isNotEmpty()) return cached
        val result = fetchDevices(prefs.sinricKey)
        result.getOrNull()?.let {
            cached = it
            cachedAt = System.currentTimeMillis()
        }
        return cached
    }

    /** Devices known right now without any network call. */
    fun knownDevices(): List<DeviceInfo> = cached

    /** Verifies a key (possibly not saved yet) by listing devices. Returns the device count. */
    suspend fun testKey(key: String): Result<Int> = fetchDevices(key).map { it.size }

    private suspend fun fetchDevices(key: String): Result<List<DeviceInfo>> = withContext(Dispatchers.IO) {
        if (key.isBlank()) return@withContext Result.failure(IllegalStateException("SinricPro API key missing"))
        try {
            val req = Request.Builder()
                .url("$api/devices")
                .header("X-SINRIC-API-KEY", key)
                .build()
            http.newCall(req).execute().use { r ->
                val raw = r.body?.string().orEmpty()
                if (!r.isSuccessful) return@withContext Result.failure(RuntimeException(httpMessage(r.code, raw)))
                Result.success(SensorParser.parseDevices(raw))
            }
        } catch (e: Exception) {
            Result.failure(RuntimeException(networkMessage(e)))
        }
    }

    suspend fun listen(onStatus: (Boolean) -> Unit, onEvent: (JSONObject) -> Unit) {
        var wait = 2000L
        while (currentCoroutineContext().isActive) {
            if (prefs.sinricKey.isBlank()) {
                onStatus(false)
                delay(3000)
                continue
            }
            withContext(Dispatchers.IO) {
                val call = sseHttp.newCall(
                    Request.Builder()
                        .url(sseUrl)
                        .header("X-SINRIC-API-KEY", prefs.sinricKey)
                        .header("Accept", "text/event-stream")
                        .build()
                )
                currentCoroutineContext().job.invokeOnCompletion { call.cancel() }
                try {
                    call.execute().use { resp ->
                        if (!resp.isSuccessful) return@use
                        onStatus(true)
                        wait = 2000L
                        val src = resp.body?.source() ?: return@use
                        while (!src.exhausted()) {
                            val line = src.readUtf8Line() ?: break
                            if (line.startsWith("data:")) {
                                val json = line.removePrefix("data:").trim()
                                if (json.startsWith("{")) {
                                    try { onEvent(JSONObject(json)) } catch (_: Exception) {}
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                }
                onStatus(false)
            }
            delay(wait)
            wait = (wait * 2).coerceAtMost(30000L)
        }
    }

    companion object {
        fun httpMessage(code: Int, body: String): String {
            val detail = try { JSONObject(body).optString("message") } catch (_: Exception) { "" }
            val base = when (code) {
                401, 403 -> "SinricPro rejected the API key"
                404 -> "SinricPro could not find that device"
                429 -> "SinricPro rate limit reached, try again shortly"
                in 500..599 -> "SinricPro is unavailable (HTTP $code)"
                else -> "SinricPro error (HTTP $code)"
            }
            return if (detail.isNotBlank() && code !in 401..403) "$base: ${detail.take(80)}" else base
        }

        fun networkMessage(e: Exception): String = when (e) {
            is java.net.UnknownHostException -> "No internet connection to SinricPro"
            is java.net.SocketTimeoutException -> "SinricPro timed out"
            is java.io.IOException -> "Could not reach SinricPro"
            else -> e.message?.take(80) ?: "SinricPro error"
        }
    }
}
