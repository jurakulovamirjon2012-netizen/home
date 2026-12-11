package com.amirjon.smarthome

import android.Manifest
import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Android phone controls (volume, Wi-Fi, Bluetooth, brightness, Do Not Disturb, settings, status) built on the official APIs. Nothing here pretends to succeed: when
 * Android forbids a direct change (Wi-Fi on Android 10+, Bluetooth on Android 13+, brightness
 * without WRITE_SETTINGS, Do Not Disturb without policy access) the result says so and the
 * matching settings screen is opened instead.
 */
class PhoneController(private val host: PhoneHost) {

    private val ctx: Context get() = host.context.applicationContext
    private val audio: AudioManager get() = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    // ------------------------------------------------------------------ volume

    private fun streamOf(name: String?): Int = when (name?.lowercase(Locale.ROOT)) {
        "ring", "ringer", "ringtone" -> AudioManager.STREAM_RING
        "alarm" -> AudioManager.STREAM_ALARM
        "notification", "notifications" -> AudioManager.STREAM_NOTIFICATION
        "call", "voice", "voice_call" -> AudioManager.STREAM_VOICE_CALL
        else -> AudioManager.STREAM_MUSIC
    }

    private fun streamLabel(s: Int) = when (s) {
        AudioManager.STREAM_RING -> "ringer"
        AudioManager.STREAM_ALARM -> "alarm"
        AudioManager.STREAM_NOTIFICATION -> "notification"
        AudioManager.STREAM_VOICE_CALL -> "call"
        else -> "media"
    }

    private fun percent(s: Int): Int {
        val max = audio.getStreamMaxVolume(s).coerceAtLeast(1)
        return (audio.getStreamVolume(s) * 100f / max).roundToInt()
    }

    fun setVolume(stream: String?, levelPercent: Int?, changePercent: Int?, mute: Boolean?): ToolResult {
        val s = streamOf(stream)
        val label = streamLabel(s)
        val am = audio
        val max = am.getStreamMaxVolume(s).coerceAtLeast(1)
        return try {
            if (mute != null) {
                am.adjustStreamVolume(s, if (mute) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE, 0)
                val nowMuted = am.isStreamMute(s)
                return if (nowMuted == mute) ToolResult.ok("The $label volume is now ${if (mute) "muted" else "unmuted"}.", volumeData(s))
                else ToolResult.fail("Android did not ${if (mute) "mute" else "unmute"} the $label volume.", volumeData(s))
            }
            val cur = am.getStreamVolume(s)
            val target = when {
                levelPercent != null -> (levelPercent.coerceIn(0, 100) / 100f * max).roundToInt()
                changePercent != null -> {
                    var step = (changePercent / 100f * max).roundToInt()
                    if (step == 0 && changePercent != 0) step = if (changePercent > 0) 1 else -1
                    cur + step
                }
                else -> return ToolResult.fail("Tell me the volume level or how much to change it.")
            }.coerceIn(0, max)
            am.setStreamVolume(s, target, 0)
            val after = am.getStreamVolume(s)
            if (after == target) ToolResult.ok("The $label volume is now ${percent(s)} percent.", volumeData(s))
            else ToolResult.fail("I asked for ${(target * 100f / max).roundToInt()} percent but the $label volume is ${percent(s)} percent.", volumeData(s))
        } catch (e: SecurityException) {
            ToolResult.action("Android blocked this volume change. Do Not Disturb is probably on; the app needs Do Not Disturb access to change the $label volume.")
        } catch (e: Exception) {
            ToolResult.fail("Could not change the $label volume: ${e.message?.take(60) ?: "unknown error"}.")
        }
    }

    private fun volumeData(s: Int) = JSONObject()
        .put("stream", streamLabel(s))
        .put("percent", percent(s))
        .put("muted", try { audio.isStreamMute(s) } catch (_: Exception) { false })

    fun volumes(): JSONObject {
        val o = JSONObject()
        for (s in intArrayOf(AudioManager.STREAM_MUSIC, AudioManager.STREAM_RING, AudioManager.STREAM_ALARM, AudioManager.STREAM_NOTIFICATION)) {
            o.put(streamLabel(s), percent(s))
        }
        return o
    }

    // ------------------------------------------------------------------ Wi-Fi

    suspend fun wifi(action: String, confirmed: Boolean): ToolResult {
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return ToolResult.fail("This device has no Wi-Fi.")
        return when (action) {
            "status" -> ToolResult.ok(
                "Wi-Fi is ${if (wm.isWifiEnabled) "on" else "off"}${if (isOnWifi()) " and connected" else ""}.",
                JSONObject().put("enabled", wm.isWifiEnabled).put("connected", isOnWifi())
            )
            "open_settings" -> openSettings("wifi")
            "on", "off" -> {
                val want = action == "on"
                if (!want && !confirmed) {
                    return ToolResult.confirm("Turning Wi-Fi off may disconnect me from the internet. Ask the user to confirm, then call again with confirmed=true.")
                }
                if (Build.VERSION.SDK_INT >= 29) {
                    val panel = if (Build.VERSION.SDK_INT >= 30) Settings.Panel.ACTION_WIFI else Settings.Panel.ACTION_INTERNET_CONNECTIVITY
                    val opened = host.launch(Intent(panel)) || host.launch(Intent(Settings.ACTION_WIFI_SETTINGS))
                    ToolResult.action(
                        "Android 10 and newer does not let apps switch Wi-Fi. " +
                            if (opened) "I opened the Wi-Fi panel so the user can switch it ${if (want) "on" else "off"} themselves."
                            else "The Wi-Fi settings could not be opened."
                    )
                } else {
                    @Suppress("DEPRECATION")
                    val accepted = try { wm.setWifiEnabled(want) } catch (e: SecurityException) { false }
                    if (!accepted) return ToolResult.fail("Android refused to switch Wi-Fi ${action}.")
                    repeat(8) { if (wm.isWifiEnabled == want) return ToolResult.ok("Wi-Fi is now $action."); delay(250) }
                    ToolResult.fail("I asked Android to turn Wi-Fi $action but it has not changed yet.")
                }
            }
            else -> ToolResult.fail("Unknown Wi-Fi action '$action'.")
        }
    }

    private fun isOnWifi(): Boolean {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    // ------------------------------------------------------------------ Bluetooth

    suspend fun bluetooth(action: String, confirmed: Boolean): ToolResult {
        val adapter: BluetoothAdapter? = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null && action != "open_settings") return ToolResult.fail("This device has no Bluetooth.")
        return when (action) {
            "status" -> {
                val on = try { adapter!!.isEnabled } catch (e: SecurityException) { return ToolResult.action("Bluetooth permission is needed to read the state.") }
                ToolResult.ok("Bluetooth is ${if (on) "on" else "off"}.", JSONObject().put("enabled", on))
            }
            "open_settings" -> openSettings("bluetooth")
            "on", "off" -> {
                val want = action == "on"
                if (!want && !confirmed) {
                    return ToolResult.confirm("Turning Bluetooth off may disconnect headphones or other devices. Ask the user to confirm, then call again with confirmed=true.")
                }
                if (Build.VERSION.SDK_INT >= 33) {
                    val opened = host.launch(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                    return ToolResult.action(
                        "Android 13 and newer does not let apps switch Bluetooth. " +
                            if (opened) "I opened Bluetooth settings so the user can switch it ${if (want) "on" else "off"}." else "Bluetooth settings could not be opened."
                    )
                }
                if (Build.VERSION.SDK_INT >= 31 &&
                    ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
                ) {
                    if (!host.requestPermission(Manifest.permission.BLUETOOTH_CONNECT)) {
                        return ToolResult.fail("Bluetooth permission was denied, so I cannot change Bluetooth. It can be granted in the app settings.")
                    }
                }
                try {
                    @Suppress("DEPRECATION")
                    val accepted = if (want) adapter!!.enable() else adapter!!.disable()
                    if (!accepted) return ToolResult.fail("Android refused to switch Bluetooth $action.")
                    repeat(10) {
                        val state = adapter.isEnabled
                        if (state == want) return ToolResult.ok("Bluetooth is now $action.")
                        delay(250)
                    }
                    ToolResult.fail("I asked Android to turn Bluetooth $action but it has not changed yet.")
                } catch (e: SecurityException) {
                    ToolResult.action("Bluetooth permission is missing.")
                }
            }
            else -> ToolResult.fail("Unknown Bluetooth action '$action'.")
        }
    }

    // ------------------------------------------------------------------ brightness

    fun brightness(action: String, levelPercent: Int?): ToolResult {
        val cr = ctx.contentResolver
        fun current(): Int = try { Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS) } catch (_: Exception) { -1 }
        fun pct(v: Int) = (v * 100f / 255f).roundToInt()
        return when (action) {
            "status" -> {
                val v = current()
                if (v < 0) ToolResult.fail("I could not read the screen brightness.")
                else ToolResult.ok("Screen brightness is ${pct(v)} percent.", JSONObject().put("percent", pct(v)))
            }
            "set", "up", "down" -> {
                if (!Settings.System.canWrite(ctx)) {
                    val intent = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${ctx.packageName}"))
                    val opened = host.launch(intent)
                    return ToolResult.action(
                        "Changing the brightness needs the 'Modify system settings' permission. " +
                            if (opened) "I opened the screen where the user can allow it." else "That settings screen could not be opened."
                    )
                }
                val cur = current().coerceAtLeast(0)
                val target = when (action) {
                    "set" -> ((levelPercent ?: return ToolResult.fail("Tell me the brightness level.")).coerceIn(0, 100) * 255f / 100f).roundToInt()
                    "up" -> cur + (255 * ((levelPercent ?: 20) / 100f)).roundToInt()
                    else -> cur - (255 * ((levelPercent ?: 20) / 100f)).roundToInt()
                }.coerceIn(8, 255)
                try {
                    Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                    Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, target)
                    val after = current()
                    if (kotlin.math.abs(after - target) <= 2) ToolResult.ok("Screen brightness is now ${pct(after)} percent.", JSONObject().put("percent", pct(after)))
                    else ToolResult.fail("I set the brightness but Android reports ${pct(after)} percent.")
                } catch (e: SecurityException) {
                    ToolResult.action("Android refused the brightness change. The 'Modify system settings' permission is missing.")
                }
            }
            else -> ToolResult.fail("Unknown brightness action '$action'.")
        }
    }

    // ------------------------------------------------------------------ Do Not Disturb

    private fun filterName(f: Int) = when (f) {
        NotificationManager.INTERRUPTION_FILTER_ALL -> "off"
        NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "priority only"
        NotificationManager.INTERRUPTION_FILTER_ALARMS -> "alarms only"
        NotificationManager.INTERRUPTION_FILTER_NONE -> "total silence"
        else -> "unknown"
    }

    fun dnd(action: String, confirmed: Boolean): ToolResult {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val granted = nm.isNotificationPolicyAccessGranted
        if (action == "status") {
            return if (!granted) ToolResult.action("I need Do Not Disturb access to read or change it. Use open_settings to grant it.")
            else ToolResult.ok("Do Not Disturb is ${filterName(nm.currentInterruptionFilter)}.", JSONObject().put("mode", filterName(nm.currentInterruptionFilter)))
        }
        if (action == "open_settings") return openSettings("dnd")
        val target = when (action) {
            "off" -> NotificationManager.INTERRUPTION_FILTER_ALL
            "priority" -> NotificationManager.INTERRUPTION_FILTER_PRIORITY
            "alarms" -> NotificationManager.INTERRUPTION_FILTER_ALARMS
            "on", "total_silence" -> NotificationManager.INTERRUPTION_FILTER_NONE
            else -> return ToolResult.fail("Unknown Do Not Disturb action '$action'.")
        }
        if (!granted) {
            val opened = host.launch(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
            return ToolResult.action(
                "Do Not Disturb needs special access. " +
                    if (opened) "I opened the screen where the user can allow SmartHome Pro." else "That settings screen could not be opened."
            )
        }
        if (target != NotificationManager.INTERRUPTION_FILTER_ALL && !confirmed) {
            return ToolResult.confirm("Do Not Disturb may silence calls or alarms. Ask the user to confirm, then call again with confirmed=true.")
        }
        return try {
            nm.setInterruptionFilter(target)
            val now = nm.currentInterruptionFilter
            if (now == target) ToolResult.ok("Do Not Disturb is now ${filterName(now)}.")
            else ToolResult.fail("I asked for Do Not Disturb ${filterName(target)} but Android reports ${filterName(now)}.")
        } catch (e: SecurityException) {
            ToolResult.action("Android refused: Do Not Disturb access is missing.")
        }
    }

    // ------------------------------------------------------------------ settings screens

    fun openSettings(page: String): ToolResult {
        val (action, label) = when (page.lowercase(Locale.ROOT)) {
            "wifi", "wi-fi" -> Settings.ACTION_WIFI_SETTINGS to "Wi-Fi settings"
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS to "Bluetooth settings"
            "sound", "volume" -> Settings.ACTION_SOUND_SETTINGS to "sound settings"
            "display", "brightness" -> Settings.ACTION_DISPLAY_SETTINGS to "display settings"
            "battery" -> Settings.ACTION_BATTERY_SAVER_SETTINGS to "battery settings"
            "dnd", "do_not_disturb" -> Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS to "Do Not Disturb access"
            "location" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS to "location settings"
            "storage" -> Settings.ACTION_INTERNAL_STORAGE_SETTINGS to "storage settings"
            "app", "apps" -> Settings.ACTION_APPLICATION_SETTINGS to "app settings"
            else -> Settings.ACTION_SETTINGS to "Android settings"
        }
        return if (host.launch(Intent(action))) ToolResult.ok("Opened $label.")
        else ToolResult.fail("Could not open $label on this device.")
    }

    // ------------------------------------------------------------------ phone status

    fun status(): JSONObject {
        val o = JSONObject()
        val battery = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (battery != null) {
            val level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            val st = battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            if (level >= 0 && scale > 0) o.put("battery_percent", (level * 100f / scale).roundToInt())
            o.put("charging", st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL)
        }
        o.put("device", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
        o.put("android_version", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")

        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        o.put(
            "network", when {
                caps == null -> "offline"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                else -> "online"
            }
        )
        o.put("internet", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true)

        try {
            val st = StatFs(Environment.getDataDirectory().path)
            o.put("storage_free_gb", String.format(Locale.US, "%.1f", st.availableBytes / 1e9))
            o.put("storage_total_gb", String.format(Locale.US, "%.1f", st.totalBytes / 1e9))
        } catch (_: Exception) {
        }

        o.put("volumes_percent", volumes())
        try {
            val v = Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
            o.put("brightness_percent", (v * 100f / 255f).roundToInt())
        } catch (_: Exception) {
        }
        (ctx.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.let { o.put("wifi_enabled", it.isWifiEnabled) }
        try {
            (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter?.let { o.put("bluetooth_enabled", it.isEnabled) }
        } catch (_: SecurityException) {
        }
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.isNotificationPolicyAccessGranted) o.put("do_not_disturb", filterName(nm.currentInterruptionFilter))
        else o.put("do_not_disturb", "unknown (access not granted)")
        return o
    }
}
