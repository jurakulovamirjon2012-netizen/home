package com.amirjon.smarthome

import android.content.res.ColorStateList
import android.graphics.Color
import android.view.View
import com.amirjon.smarthome.databinding.ActivityMainBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The HOME tab as a pure VIEW: two switches, three gauges and the device-setup box. It draws what
 * [HomeRepository] reports and forwards taps to it. All device, network and alert logic lives in
 * the repository, so nothing here can fail because of a network problem.
 */
class HomePanel(
    private val b: ActivityMainBinding,
    private val prefs: Prefs,
    sinric: SinricClient,
    private val scope: CoroutineScope,
    /** Announces a gas alert. Returns true if it was delivered; false means "busy, try again shortly". */
    onGasAlert: (SensorLevels.Gas, Double?) -> Boolean,
    onGasLevel: (SensorLevels.Gas, Double?) -> Unit = { _, _ -> },
    /** Runs a scene by id ("night", "away", ...) and says how it went. */
    private val onScene: (String) -> Unit = {},
) {
    private val repo = HomeRepository(prefs, sinric, scope, onGasAlert, onGasLevel) { render() }

    var visible: Boolean
        get() = repo.visible
        set(v) { repo.visible = v }

    private var updating = false
    private var chartHours = 6

    private val light get() = repo.light
    private val vent get() = repo.vent
    private val temp get() = repo.temp
    private val hum get() = repo.hum
    private val gas get() = repo.gas
    private val updatedAt get() = repo.updatedAt
    private val online get() = repo.online

    fun bind() {
        b.gaugeTemp.apply { min = 0.0; max = 50.0; unit = "°C"; decimals = 0 }
        b.gaugeHum.apply { min = 0.0; max = 100.0; unit = "%"; decimals = 0 }
        b.gaugeGas.apply { min = 0.0; unit = "ppm"; decimals = 0 }
        b.switchLight.setOnCheckedChangeListener { _, on -> if (!updating) toggle(on, true) }
        b.switchVent.setOnCheckedChangeListener { _, on -> if (!updating) toggle(on, false) }
        b.btnRefresh.setOnClickListener { refresh(userAction = true) }
        b.btnSceneNight.setOnClickListener { onScene("night") }
        b.btnSceneAway.setOnClickListener { onScene("away") }
        b.btnSceneHome.setOnClickListener { onScene("home") }
        b.btnSceneFresh.setOnClickListener { onScene("fresh") }
        b.btnRange1.setOnClickListener { chartHours = 1; renderChart() }
        b.btnRange6.setOnClickListener { chartHours = 6; renderChart() }
        b.btnRange24.setOnClickListener { chartHours = 24; renderChart() }
        render()
    }

    private var configSignature = ""

    /** Call when returning from Settings: forgets old readings if the device IDs or the sensor field changed. */
    fun onSettingsMayHaveChanged() {
        val sig = listOf(prefs.lightId, prefs.ventId, prefs.tempId, prefs.gasId, prefs.gasField, prefs.gasWarn, prefs.gasDanger).joinToString("|")
        if (configSignature.isNotEmpty() && sig != configSignature) repo.resetReadings()
        configSignature = sig
    }

    fun start() = repo.start()
    fun stop() = repo.stop()

    // The assistant's view of the home (MainActivity forwards HomeActions here).
    suspend fun setDevice(device: String, on: Boolean): String = repo.setDevice(device, on)
    fun status(): String = repo.status()
    fun climate(): JSONObject = repo.climate()
    fun onDeviceState(deviceId: String, on: Boolean?) = repo.onDeviceState(deviceId, on)

    fun refresh(userAction: Boolean) {
        if (userAction) b.tvUpdated.text = "Updating..."
        repo.refresh { result ->
            if (!userAction) return@refresh
            when (result) {
                HomeRepository.RefreshResult.NO_KEY -> b.tvUpdated.text = "Add your SinricPro API key in Settings first."
                HomeRepository.RefreshResult.NOTHING_READ -> b.tvUpdated.text = "Could not read the devices. Check the SinricPro key and Device IDs."
                HomeRepository.RefreshResult.GAS_MISSING -> b.tvUpdated.text = "Devices answered, but there is no gas reading yet. Tap Save and test for details."
                HomeRepository.RefreshResult.OK -> {}
            }
        }
    }

    private fun toggle(on: Boolean, isLight: Boolean) {
        setPending(isLight, true)
        scope.launch {
            val problem = repo.switchDevice(isLight, on)
            setPending(isLight, false)
            render()
            if (problem != null) b.tvUpdated.text = problem
        }
    }

    private fun snap(isLight: Boolean, state: Boolean) {
        updating = true
        (if (isLight) b.switchLight else b.switchVent).isChecked = state
        updating = false
    }

    private fun setPending(isLight: Boolean, p: Boolean) {
        val sw = if (isLight) b.switchLight else b.switchVent
        sw.isEnabled = !p
        (if (isLight) b.tvLightState else b.tvVentState).text = if (p) "Sending..." else ""
    }

    // ------------------------------------------------------------------ rendering

    private fun render() {
        snap(true, light == true); snap(false, vent == true)
        b.tvLightState.text = stateText(prefs.lightId, light)
        b.tvVentState.text = stateText(prefs.ventId, vent)
        b.iconLight.imageTintList = ColorStateList.valueOf(if (light == true) Color.parseColor("#FACC15") else Color.parseColor("#94A3B8"))
        b.iconVent.imageTintList = ColorStateList.valueOf(if (vent == true) Color.parseColor("#00E5FF") else Color.parseColor("#94A3B8"))

        val dangerAt = prefs.gasDanger.coerceAtLeast(prefs.gasWarn + 1)
        b.gaugeGas.max = dangerAt * 1.5

        b.gaugeTemp.setValue(temp?.takeIf { it in 0.0..60.0 })
        val tLabel = SensorLevels.temperatureLabel(temp)
        b.tvTempLabel.text = if (prefs.tempId.isBlank()) "NO ID" else tLabel
        b.gaugeTemp.accent = when (tLabel) { "COOL" -> 0xFF38BDF8.toInt(); "COMFORTABLE" -> 0xFF10B981.toInt(); "WARM" -> 0xFFF59E0B.toInt(); "HOT" -> 0xFFEF4444.toInt(); else -> 0xFF64748B.toInt() }

        b.gaugeHum.setValue(hum?.takeIf { it in 0.0..100.0 })
        val hLabel = SensorLevels.humidityLabel(hum)
        b.tvHumLabel.text = if (prefs.tempId.isBlank()) "NO ID" else hLabel
        b.gaugeHum.accent = when (hLabel) { "DRY" -> 0xFFF59E0B.toInt(); "COMFORTABLE" -> 0xFF00E5FF.toInt(); "HUMID" -> 0xFF3B82F6.toInt(); else -> 0xFF64748B.toInt() }

        val level = SensorLevels.gas(gas, prefs.gasWarn, prefs.gasDanger)
        b.gaugeGas.setValue(gas)
        b.tvGasLabel.text = if (prefs.gasId.isBlank()) "NO ID" else SensorLevels.gasLabel(level)
        b.gaugeGas.accent = when (level) {
            SensorLevels.Gas.SAFE -> 0xFF10B981.toInt(); SensorLevels.Gas.ELEVATED -> 0xFFF59E0B.toInt()
            SensorLevels.Gas.DANGER -> 0xFFEF4444.toInt(); else -> 0xFF64748B.toInt()
        }
        b.tvGasLabel.setTextColor(b.gaugeGas.accent)

        when (level) {
            SensorLevels.Gas.DANGER, SensorLevels.Gas.ELEVATED -> {
                val danger = level == SensorLevels.Gas.DANGER
                b.alertBanner.visibility = View.VISIBLE
                b.alertBanner.setBackgroundResource(if (danger) R.drawable.bg_alert_danger else R.drawable.bg_alert_warn)
                b.icAlert.imageTintList = ColorStateList.valueOf(if (danger) 0xFFEF4444.toInt() else 0xFFF59E0B.toInt())
                b.tvAlert.text = if (danger) "Dangerous gas level (${gas?.toInt()}). Ventilate and leave the area if you smell gas."
                else "Gas level is elevated (${gas?.toInt()}). Consider ventilating."
            }
            else -> b.alertBanner.visibility = View.GONE
        }
        repo.checkGasAlert()
        renderChart()

        if (updatedAt > 0) b.tvUpdated.text = "Updated " + SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(updatedAt))
        renderConnection()
    }

    private fun renderChart() {
        val samples = ReadingsStore.downsample(ReadingsStore.last(chartHours), 120)
        b.chartGas.setData(samples, prefs.gasWarn, prefs.gasDanger)
        val st = ReadingsStore.gasStats(samples)
        b.tvChartStats.text = if (st == null) "No gas readings stored yet. They appear here while the app or the background monitor is running."
        else "Last ${chartHours} h:  min ${st.min.toInt()}   avg ${st.avg.toInt()}   max ${st.max.toInt()}"
        for ((btn, hrs) in listOf(b.btnRange1 to 1, b.btnRange6 to 6, b.btnRange24 to 24)) {
            btn.setBackgroundResource(if (hrs == chartHours) R.drawable.bg_tab_on else R.drawable.bg_tab_off)
        }
    }

    private fun stateText(id: String, s: Boolean?) = when {
        id.isBlank() -> "Set the ID in Settings"
        s == true -> "ON"
        s == false -> "OFF"
        else -> "Unknown"
    }

    private fun renderConnection() {
        val color = when {
            prefs.sinricKey.isBlank() -> 0xFF475569.toInt()
            online -> 0xFF10B981.toInt()
            else -> 0xFFEF4444.toInt()
        }
        b.dotConn.backgroundTintList = ColorStateList.valueOf(color)
        b.tvHomeStatus.text = when {
            prefs.sinricKey.isBlank() -> "SinricPro: add the API key in Settings"
            online -> "SinricPro: live connection"
            else -> "SinricPro: polling (live link offline)"
        }
    }
}
