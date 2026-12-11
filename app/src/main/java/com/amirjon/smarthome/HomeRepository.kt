package com.amirjon.smarthome

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.Locale

/**
 * The smart-home BACK END: state, polling, the live event stream, switching with read-back, the
 * assistant's view of the home, the setup test and the gas-alert policy. It knows nothing about
 * views; [HomePanel] draws whatever it reports through [onChanged].
 *
 * Every failure is turned into a short plain sentence here, so the screen never has to show raw errors.
 */
class HomeRepository(
    private val prefs: Prefs,
    private val sinric: SinricClient,
    private val scope: CoroutineScope,
    /** Announces a gas alert. Returns true if it was delivered; false means "busy, try again shortly". */
    private val onGasAlert: (SensorLevels.Gas, Double?) -> Boolean,
    /** Called on every gas check with the current level (lets the app phone the saved number on DANGER). */
    private val onGasLevel: (SensorLevels.Gas, Double?) -> Unit = { _, _ -> },
    /** Something changed (a reading, a switch or the connection): redraw. */
    private val onChanged: () -> Unit
) {
    enum class RefreshResult { NO_KEY, NOTHING_READ, GAS_MISSING, OK }

    var light: Boolean? = null; private set
    var vent: Boolean? = null; private set
    var temp: Double? = null; private set
    var hum: Double? = null; private set
    var gas: Double? = null; private set
    var updatedAt = 0L; private set
    var online = false; private set
    var visible = false

    /** The numbers in the last live event from the gas sensor, for the setup test. */
    private var lastGasEvent = ""

    private var pollJob: Job? = null
    private var alertJob: Job? = null
    private var sseJob: Job? = null
    private var refreshJob: Job? = null

    // ------------------------------------------------------------------ lifecycle

    fun start() {
        if (pollJob?.isActive != true) {
            pollJob = scope.launch {
                while (true) {
                    refresh()
                    delay(if (visible) 30_000L else 90_000L)
                }
            }
        }
        if (alertJob?.isActive != true) {
            // Retries an alert that could not be delivered and repeats a DANGER alert while it lasts.
            alertJob = scope.launch {
                while (true) {
                    delay(5_000L)
                    checkGasAlert()
                }
            }
        }
        if (sseJob?.isActive != true) {
            sseJob = scope.launch {
                sinric.listen(
                    onStatus = { ok -> scope.launch { online = ok; onChanged() } },
                    onEvent = { ev -> scope.launch { handleEvent(ev) } }
                )
            }
        }
    }

    fun stop() {
        pollJob?.cancel(); pollJob = null
        sseJob?.cancel(); sseJob = null
        alertJob?.cancel(); alertJob = null
        refreshJob?.cancel()
    }

    // ------------------------------------------------------------------ reading

    /** Reads all four devices. [done] gets what happened (only for user-triggered refreshes). */
    fun refresh(done: ((RefreshResult) -> Unit)? = null) {
        if (prefs.sinricKey.isBlank()) { onChanged(); done?.invoke(RefreshResult.NO_KEY); return }
        if (refreshJob?.isActive == true) return
        refreshJob = scope.launch {
            val jobs = try {
                listOf(
                    async { prefs.lightId.takeIf { it.isNotBlank() }?.let { sinric.readDevice(it) } },
                    async { prefs.ventId.takeIf { it.isNotBlank() }?.let { sinric.readDevice(it) } },
                    async { prefs.tempId.takeIf { it.isNotBlank() }?.let { sinric.readDevice(it) } },
                    async { prefs.gasId.takeIf { it.isNotBlank() }?.let { sinric.readGasDevice(it) } }
                ).awaitAll()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                listOf(null, null, null, null)
            }
            jobs[0]?.let { light = it.power }
            jobs[1]?.let { vent = it.power }
            jobs[2]?.let { it.temperature?.let { v -> temp = v }; it.humidity?.let { v -> hum = v } }
            jobs[3]?.let { r -> r.gas?.let { gas = it } }          // a poll without a gas number keeps the last value
            if (jobs.any { it != null }) { updatedAt = System.currentTimeMillis(); ReadingsStore.record(gas, temp, hum) }
            onChanged()
            done?.invoke(
                when {
                    jobs.all { it == null } -> RefreshResult.NOTHING_READ
                    prefs.gasId.isNotBlank() && gas == null -> RefreshResult.GAS_MISSING
                    else -> RefreshResult.OK
                }
            )
        }
    }

    private fun handleEvent(ev: JSONObject) {
        val id = (SensorParser.find(ev, "deviceId") as? String) ?: return
        val r = SensorParser.readSensors(ev)
        var changed = false
        if (id == prefs.lightId && r.power != null) { light = r.power; changed = true }
        if (id == prefs.ventId && r.power != null) { vent = r.power; changed = true }
        if (id == prefs.tempId) { r.temperature?.let { temp = it; changed = true }; r.humidity?.let { hum = it; changed = true } }
        if (id == prefs.gasId) {
            lastGasEvent = SensorParser.describeNumbers(ev)
            SensorParser.readGas(ev, prefs.gasField)?.let { gas = it; changed = true }
        }
        if (changed) { updatedAt = System.currentTimeMillis(); ReadingsStore.record(gas, temp, hum); onChanged() }
    }

    fun resetReadings() {
        light = null; vent = null; temp = null; hum = null; gas = null
        lastGasEvent = ""
        GasMonitor.policy.reset()
        GasMonitor.callPolicy.reset()
        onChanged()
    }

    // ------------------------------------------------------------------ switching

    /**
     * Switches a device and waits for it to confirm. Returns null on success, otherwise one plain
     * sentence saying why it did not work (the caller shows it and snaps the switch back).
     */
    suspend fun switchDevice(isLight: Boolean, on: Boolean): String? {
        val id = if (isLight) prefs.lightId else prefs.ventId
        val name = if (isLight) "Light" else "Ventilation"
        if (prefs.sinricKey.isBlank()) return "Add your SinricPro API key in Settings first."
        if (id.isBlank()) return "Enter the $name Device ID below first."
        val sent = sinric.setPower(id, on)
        if (sent.isFailure) return "$name did not respond. Check your internet and the Device ID."
        delay(700)
        val back = sinric.readDevice(id)?.power
        if (back != null && back != on) return "$name did not change (it still reports ${if (back) "on" else "off"})."
        if (isLight) light = on else vent = on
        updatedAt = System.currentTimeMillis()
        onChanged()
        return null
    }

    /** Used by the assistant. Names: "light" or "vent". Returns what really happened. */
    suspend fun setDevice(device: String, on: Boolean): String {
        val isLight = device == "light"
        val id = if (isLight) prefs.lightId else prefs.ventId
        val name = if (isLight) "Light" else "Ventilation"
        if (prefs.sinricKey.isBlank()) return "The SinricPro API key is not set."
        if (id.isBlank()) return "The $name Device ID is not set on the Home tab."
        val sent = sinric.setPower(id, on)
        if (sent.isFailure) return "$name did not respond. Check your internet and the Device ID."
        delay(700)
        val back = sinric.readDevice(id)?.power
        onDeviceState(id, back ?: on)
        return when (back) {
            on -> "$name is ${if (on) "on" else "off"}."
            null -> "The command was sent to $name but I could not confirm it."
            else -> "$name did not change; it still reports ${if (back) "on" else "off"}."
        }
    }

    fun onDeviceState(deviceId: String, on: Boolean?) {
        if (on == null) return
        scope.launch {
            if (deviceId == prefs.lightId) light = on
            if (deviceId == prefs.ventId) vent = on
            updatedAt = System.currentTimeMillis()
            onChanged()
        }
    }

    // ------------------------------------------------------------------ what the assistant sees

    fun status(): String {
        fun s(v: Boolean?) = when (v) { true -> "on"; false -> "off"; null -> "unknown" }
        val t = temp?.let { "%.0f°C".format(Locale.US, it) } ?: "unknown"
        val h = hum?.let { "%.0f%%".format(Locale.US, it) } ?: "unknown"
        val g = gas?.let { "%.0f (${SensorLevels.gasLabel(SensorLevels.gas(it, prefs.gasWarn, prefs.gasDanger)).lowercase()})".format(Locale.US) } ?: "unknown"
        return "Light ${s(light)}, ventilation ${s(vent)}, temperature $t, humidity $h, gas $g."
    }

    fun climate(): JSONObject {
        val o = JSONObject()
        temp?.let { o.put("temperature_c", it) }
        hum?.let { o.put("humidity_percent", it) }
        gas?.let { o.put("gas", it) }
        light?.let { o.put("light", if (it) "on" else "off") }
        vent?.let { o.put("ventilation", if (it) "on" else "off") }
        return o
    }

    // ------------------------------------------------------------------ gas alert

    /** Announces the gas level when the policy says so; an undelivered alert is retried by the 5 s ticker. */
    fun checkGasAlert() {
        val level = SensorLevels.gas(gas, prefs.gasWarn, prefs.gasDanger)
        val now = System.currentTimeMillis()
        try { onGasLevel(level, gas) } catch (_: Exception) {}
        if (GasMonitor.policy.shouldAnnounce(level, now)) {
            val delivered = try { onGasAlert(level, gas) } catch (_: Exception) { false }
            if (delivered) GasMonitor.policy.markAnnounced(level, now)
        }
    }
}
