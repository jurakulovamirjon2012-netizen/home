package com.amirjon.smarthome.receiver

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import com.amirjon.callcore.AppRole
import com.amirjon.callcore.CallCommand
import com.amirjon.callcore.CallController
import com.amirjon.callcore.CallHost
import com.amirjon.callcore.CallTts
import com.amirjon.callcore.IdFormat
import com.amirjon.callcore.SignalingListenerService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ReceiverApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CallController.init(this, ReceiverCallHost(this))
        SignalingListenerService.sync(this)
    }
}

/** Receiver settings: exactly ONE paired Main App number, no contacts. */
class ReceiverPrefs(ctx: Context) {
    private val sp = ctx.applicationContext.getSharedPreferences("receiver", Context.MODE_PRIVATE)

    var pairedMainId: String
        get() = sp.getString("pairedMain", "") ?: ""
        set(v) = sp.edit().putString("pairedMain", IdFormat.normalize(v)).apply()

    /** Unattended home phone: pick up calls from the paired Main App automatically. */
    var autoAnswer: Boolean
        get() = sp.getBoolean("autoAnswer", false)
        set(v) = sp.edit().putBoolean("autoAnswer", v).apply()

    var mainName: String
        get() = sp.getString("mainName", "Main App") ?: "Main App"
        set(v) = sp.edit().putString("mainName", v.trim().ifBlank { "Main App" }).apply()
}

class ReceiverCallHost(private val app: Context) : CallHost {
    override val role = AppRole.RECEIVER
    override val homeActivity: Class<*> = ReceiverHomeActivity::class.java
    private val prefs get() = ReceiverPrefs(app)
    private val executor by lazy { ReceiverCommandExecutor(app) }

    /** Only the paired Main App may ring this phone. */
    override fun isAllowedCaller(fromId: String) = prefs.pairedMainId.isNotEmpty() && fromId == prefs.pairedMainId

    override fun displayName(id: String): String? = if (id == prefs.pairedMainId) prefs.mainName else null

    override fun autoAnswer(fromId: String) = prefs.autoAnswer && fromId == prefs.pairedMainId

    override suspend fun executeCommand(fromId: String, command: CallCommand): Pair<Boolean, String> =
        executor.run(command)
}

/**
 * Commands a Receiver understands (from the data channel). Pure parsing is in [ReceiverCommands]
 * so it can be unit-tested; this class performs them on the phone.
 */
class ReceiverCommandExecutor(ctx: Context) {
    private val app = ctx.applicationContext
    private val tts by lazy { CallTts(app) }
    private var finder: MediaPlayer? = null
    private val main = Handler(Looper.getMainLooper())

    fun run(c: CallCommand): Pair<Boolean, String> {
        when (c.type) {
            CallCommand.SAY -> { tts.speak(c.text); return true to "Spoken on ${deviceLabel()}" }
            CallCommand.ALERT -> { tts.speak(c.text, loud = true); return true to "Alert played on ${deviceLabel()}" }
        }
        val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return when (val a = ReceiverCommands.parse(c.text)) {
            is ReceiverCommands.Action.Say -> { tts.speak(a.text); true to "Spoken" }
            ReceiverCommands.Action.Battery -> true to "Battery ${battery()}%" + if (charging()) " (charging)" else ""
            ReceiverCommands.Action.Status -> true to "Online · battery ${battery()}% · volume ${volumePercent(am)}%"
            ReceiverCommands.Action.Time -> true to "Time here: " + SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
            ReceiverCommands.Action.Ping -> true to "pong"
            is ReceiverCommands.Action.Volume -> {
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val now = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                val target = when {
                    a.percent != null -> max * a.percent / 100
                    a.delta > 0 -> now + maxOf(1, max / 5)
                    else -> now - maxOf(1, max / 5)
                }.coerceIn(0, max)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
                true to "Volume ${target * 100 / maxOf(1, max)}%"
            }
            ReceiverCommands.Action.Ring -> { ring(); true to "Ringing for 15 seconds" }
            ReceiverCommands.Action.Stop -> { stopRing(); true to "Stopped" }
            null -> false to "Unknown command. Try: say <text>, battery, status, volume up/down/50, ring, stop, time"
        }
    }

    private fun deviceLabel() = android.os.Build.MODEL ?: "the receiver"

    private fun battery(): Int = (app.getSystemService(Context.BATTERY_SERVICE) as BatteryManager)
        .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)

    private fun charging(): Boolean {
        val i = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return false
        val s = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        return s == BatteryManager.BATTERY_STATUS_CHARGING || s == BatteryManager.BATTERY_STATUS_FULL
    }

    private fun volumePercent(am: AudioManager) =
        am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / maxOf(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC))

    /** "Find my phone": plays the alarm sound for 15 s. */
    private fun ring() {
        stopRing()
        try {
            finder = MediaPlayer().apply {
                setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_ALARM).build())
                setDataSource(app, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM) ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE))
                isLooping = true
                prepare(); start()
            }
            main.postDelayed({ stopRing() }, 15_000)
        } catch (_: Exception) { finder = null }
    }

    private fun stopRing() {
        try { finder?.stop(); finder?.release() } catch (_: Exception) {}
        finder = null
    }
}

/** Pure parser for Receiver commands (unit-tested). English, Russian and Uzbek keywords. */
object ReceiverCommands {
    sealed class Action {
        data class Say(val text: String) : Action()
        object Battery : Action()
        object Status : Action()
        object Time : Action()
        object Ping : Action()
        data class Volume(val delta: Int, val percent: Int?) : Action()
        object Ring : Action()
        object Stop : Action()
    }

    fun parse(raw: String): Action? {
        val text = raw.trim()
        val t = text.lowercase(Locale.ROOT)
        Regex("(?iu)^(say|speak|скажи|ayt)\\s+(.+)$").find(text)?.let { return Action.Say(it.groupValues[2].trim()) }
        return when {
            t.matches(Regex("^(battery|charge|батарея|заряд|batareya|quvvat)\\??$")) -> Action.Battery
            t.matches(Regex("^(status|state|статус|holat)\\??$")) -> Action.Status
            t.matches(Regex("^(time|what time is it|время|vaqt|soat necha)\\??$")) -> Action.Time
            t == "ping" -> Action.Ping
            t.matches(Regex("^(ring|find( my phone)?|beep|найди( телефон)?|qidir)$")) -> Action.Ring
            t.matches(Regex("^(stop|silence|quiet|стоп|тихо|toxta|tuxta)$")) -> Action.Stop
            else -> parseVolume(t)
        }
    }

    private fun parseVolume(t: String): Action? {
        if (!Regex("(volume|громкость|ovoz|louder|quieter|громче|тише|balandroq|pastroq)").containsMatchIn(t)) return null
        Regex("(\\d{1,3})\\s*%?").find(t)?.let { return Action.Volume(0, it.groupValues[1].toInt().coerceIn(0, 100)) }
        return when {
            Regex("(up|louder|громче|balandroq|increase|выше)").containsMatchIn(t) -> Action.Volume(+1, null)
            Regex("(down|quieter|тише|pastroq|decrease|ниже)").containsMatchIn(t) -> Action.Volume(-1, null)
            else -> null
        }
    }
}
