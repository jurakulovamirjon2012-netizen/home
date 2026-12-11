package com.amirjon.smarthome

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.IBinder
import android.speech.tts.TextToSpeech
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.Locale

/**
 * Watches the gas sensor while the app is closed or the screen is off, and raises an alarm
 * notification (with the alarm sound, vibration and a spoken message) when the level crosses the
 * warning or danger limit. It is only a watcher: while the app is on screen, the screen itself
 * announces alerts ([GasMonitor.uiVisible]) and this service stays quiet, so nothing is said twice.
 *
 * It runs as a foreground service (a low-key "watching" notification) so Android keeps it alive.
 */
class GasMonitorService : Service() {

    companion object {
        private const val CH_MONITOR = "gas_monitor"
        private const val CH_ALARM = "gas_alarm_v1"
        private const val ID_MONITOR = 77
        private const val ID_ALARM = 78

        fun wanted(prefs: Prefs) =
            prefs.gasMonitorBackground && prefs.sinricKey.isNotBlank() && prefs.gasId.isNotBlank()

        /** Starts or stops the service to match the settings. Safe to call any time the app is on screen. */
        fun sync(context: Context, prefs: Prefs) {
            val intent = Intent(context, GasMonitorService::class.java)
            try {
                if (wanted(prefs)) ContextCompat.startForegroundService(context, intent)
                else context.stopService(intent)
            } catch (_: Exception) {
                // Android refused to start it right now (background restrictions); the screen still alerts.
            }
        }
    }

    private lateinit var prefs: Prefs
    private lateinit var sinric: SinricClient
    private var scope: CoroutineScope? = null
    private var gas: Double? = null
    private var lastMonitorText = ""
    private var alarmShown = false
    private var monitoredId = ""

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pendingSpeech: (() -> Unit)? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = (application as SmartHomeApp).prefs
        sinric = SinricClient(prefs)
        monitoredId = prefs.gasId
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Must be called promptly after startForegroundService, even if we stop right after.
        try {
            val n = monitorNotification("Watching the gas sensor")
            when {
                Build.VERSION.SDK_INT >= 34 -> startForeground(ID_MONITOR, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                Build.VERSION.SDK_INT >= 29 -> startForeground(ID_MONITOR, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST)
                else -> startForeground(ID_MONITOR, n)
            }
        } catch (_: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }
        lastMonitorText = ""                    // startForeground just reset the text; refresh it on the next reading
        if (!wanted(prefs)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (scope == null) beginMonitoring()   // onStartCommand can run many times; never start twice
        return START_STICKY
    }

    override fun onDestroy() {
        scope?.cancel(); scope = null
        pendingSpeech = null
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
        tts = null
        ttsReady = false
        super.onDestroy()
    }

    // ------------------------------------------------------------------ monitoring

    private fun beginMonitoring() {
        val sc = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = sc
        initTts()

        // Live events from SinricPro (their callbacks run on a background thread).
        sc.launch {
            sinric.listen(
                onStatus = { },
                onEvent = { ev -> sc.launch { onEvent(ev) } }
            )
        }
        // Periodic read, in case a live event is missed.
        sc.launch {
            while (true) {
                val id = prefs.gasId
                if (id.isNotBlank()) {
                    sinric.readGasDevice(id)?.gas?.let { gas = it }
                }
                evaluate()
                delay(30_000L)
            }
        }
        // Retries and repeats even when no new reading arrives (DANGER is repeated while it lasts).
        sc.launch {
            while (true) {
                delay(5_000L)
                if (!wanted(prefs)) { stopSelf(); return@launch }
                evaluate()
            }
        }
    }

    private fun onEvent(ev: JSONObject) {
        val id = (SensorParser.find(ev, "deviceId") as? String) ?: return
        if (id != prefs.gasId) return
        SensorParser.readGas(ev, prefs.gasField)?.let { gas = it; evaluate() }
    }

    private fun evaluate() {
        if (prefs.gasId != monitoredId) {            // the gas device was changed: forget the old reading and alert state
            monitoredId = prefs.gasId
            gas = null
            alarmShown = false
            GasMonitor.policy.reset()
            try { notificationManager().cancel(ID_ALARM) } catch (_: Exception) {}
        }
        val value = gas
        val level = SensorLevels.gas(value, prefs.gasWarn, prefs.gasDanger)
        updateMonitorText(value, level)
        if (level == SensorLevels.Gas.SAFE && alarmShown) {
            alarmShown = false
            try { notificationManager().cancel(ID_ALARM) } catch (_: Exception) {}
        }
        ReadingsStore.record(value, null, null)
        GasCaller.maybeCall(this, prefs, level, value)
        if (GasMonitor.uiVisible) return   // the screen announces alerts itself while it is open
        val now = System.currentTimeMillis()
        if (GasMonitor.policy.shouldAnnounce(level, now)) {
            announce(level, value)
            GasMonitor.policy.markAnnounced(level, now)
        }
    }

    // ------------------------------------------------------------------ alerting

    private fun alertLanguage(): String = when (val f = prefs.voiceLang) {
        "", "auto" -> Locale.getDefault().language
        else -> f
    }

    private fun announce(level: SensorLevels.Gas, value: Double?) {
        val danger = level == SensorLevels.Gas.DANGER
        val lang = GasAlertText.language(alertLanguage())
        val msg = GasAlertText.message(lang, level, value)
        postAlarm(if (danger) "GAS ALARM" else "Gas warning", msg)
        if (prefs.gasAlertSpoken) speak(lang, level, value, msg)
    }

    private fun postAlarm(title: String, text: String) {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(this, CH_ALARM)
            .setSmallIcon(R.drawable.ic_warning)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setColor(0xFFEF4444.toInt())
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .setContentIntent(open)
            .build()
        try {
            notificationManager().notify(ID_ALARM, n)
            alarmShown = true
        } catch (_: Exception) {
            // No notification permission: the spoken alert below still plays.
        }
    }

    // ------------------------------------------------------------------ speech

    private fun initTts() {
        try {
            tts = TextToSpeech(applicationContext) { status ->
                ttsReady = status == TextToSpeech.SUCCESS
                if (!ttsReady) {
                    try { tts?.shutdown() } catch (_: Exception) {}
                    tts = null                    // lets the next alert try to start the engine again
                }
                if (ttsReady) {
                    try {
                        tts?.setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ALARM)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                    } catch (_: Exception) {}
                    pendingSpeech?.invoke()
                }
                pendingSpeech = null
            }
        } catch (_: Exception) {
            tts = null
        }
    }

    private fun speak(lang: String, level: SensorLevels.Gas, value: Double?, msg: String) {
        if (tts == null) initTts()
        val engine = tts ?: return
        val job: () -> Unit = {
            try {
                var text = msg
                val first = engine.setLanguage(Locale(lang))
                if (first < TextToSpeech.LANG_AVAILABLE) {
                    if (lang == "uz" && engine.setLanguage(Locale("tr")) >= TextToSpeech.LANG_AVAILABLE) {
                        text = UzbekTts.forTurkishVoice(msg)         // no Uzbek voice: Turkish voice, respelled
                    } else {
                        engine.setLanguage(Locale.US)                 // never read Cyrillic with an English voice
                        text = GasAlertText.message("en", level, value)
                    }
                }
                engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "gas_alert")
                Unit
            } catch (_: Exception) {}
        }
        if (ttsReady) job() else pendingSpeech = job
    }

    // ------------------------------------------------------------------ notifications

    private fun notificationManager() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = notificationManager()
        nm.createNotificationChannel(
            NotificationChannel(CH_MONITOR, "Gas monitoring", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while the gas sensor is being watched in the background"
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_ALARM, "Gas alarm", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Loud alert when the gas level is high"
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 600, 300, 600, 300, 600)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setSound(
                    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                        ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
            }
        )
    }

    private fun monitorNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CH_MONITOR)
            .setSmallIcon(R.drawable.ic_gas)
            .setContentTitle("Gas sensor")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(open)
            .build()
    }

    private fun updateMonitorText(value: Double?, level: SensorLevels.Gas) {
        val text = if (value == null) "Watching the gas sensor"
        else "Gas ${value.toInt()} - ${SensorLevels.gasLabel(level).lowercase()}"
        if (text == lastMonitorText) return
        lastMonitorText = text
        try { notificationManager().notify(ID_MONITOR, monitorNotification(text)) } catch (_: Exception) {}
    }
}
