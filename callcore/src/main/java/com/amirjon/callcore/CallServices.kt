package com.amirjon.callcore

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import com.amirjon.callcore.ui.CallActivity
import com.amirjon.callcore.ui.IncomingCallActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Notification channels. Created on Android 8+ only (API 26 introduced channels). */
object CallChannels {
    const val ONGOING = "callcore_ongoing"
    const val INCOMING = "callcore_incoming"
    const val LISTEN = "callcore_listen"

    fun ensure(ctx: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(NotificationChannel(ONGOING, "Ongoing call", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Shown while an internet call is active"
            setShowBadge(false)
        })
        nm.createNotificationChannel(NotificationChannel(INCOMING, "Incoming calls", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Rings when someone calls this number"
            setSound(null, null)          // the app plays the ringtone itself (works the same on every Android version)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        })
        nm.createNotificationChannel(NotificationChannel(LISTEN, "Ready for calls", NotificationManager.IMPORTANCE_MIN).apply {
            description = "Keeps the connection open so calls can reach this phone"
            setShowBadge(false)
        })
    }

    fun immutable(): Int = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
}

// ====================================================================== active call

/**
 * Foreground service for the duration of one call: keeps the process alive with the screen off and
 * holds the microphone. Type "microphone" (Android 11+), required for mic access in the background.
 */
class CallService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_HANGUP) { CallController.hangup(); return START_NOT_STICKY }
        CallChannels.ensure(this)
        val n = build(this)
        try {
            if (Build.VERSION.SDK_INT >= 30) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            else startForeground(ID, n)
        } catch (e: Exception) {
            // Android 14+: refused when the app is not visible (while-in-use restriction) or mic permission missing.
            Log.e("CallService", "startForeground refused: ${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }
        if (wakeLock == null) {
            wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "callcore:call").apply { acquire(2 * 60 * 60 * 1000L) }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        try { wakeLock?.release() } catch (_: Exception) {}
        wakeLock = null
        super.onDestroy()
    }

    companion object {
        private const val ID = 4401
        private const val ACTION_HANGUP = "com.amirjon.callcore.HANGUP"

        fun start(ctx: Context) {
            try { ContextCompat.startForegroundService(ctx, Intent(ctx, CallService::class.java)) }
            catch (e: Exception) { Log.e("CallService", "could not start: ${e.message}") }
        }

        fun update(ctx: Context) {
            try { NotificationManagerCompat.from(ctx).notify(ID, build(ctx)) } catch (_: SecurityException) {}
        }

        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, CallService::class.java)) }

        private fun build(ctx: Context): Notification {
            val st = CallController.state.value
            val open = PendingIntent.getActivity(ctx, 1, Intent(ctx, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), CallChannels.immutable())
            val hang = PendingIntent.getService(ctx, 2, Intent(ctx, CallService::class.java).setAction(ACTION_HANGUP), CallChannels.immutable())
            val person = Person.Builder().setName(st.peerName.ifBlank { "Call" }).setImportant(true).build()
            val b = NotificationCompat.Builder(ctx, CallChannels.ONGOING)
                .setSmallIcon(R.drawable.cc_ic_call)
                .setContentTitle(st.peerName.ifBlank { "Internet call" })
                .setContentText(if (st.phase == CallPhase.CONNECTED) "Ongoing call" else "Connecting…")
                .setOngoing(true)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setContentIntent(open)
                .setColor(ContextCompat.getColor(ctx, R.color.cc_accent))
                .setStyle(NotificationCompat.CallStyle.forOngoingCall(person, hang))
            if (st.connectedAt > 0) b.setUsesChronometer(true).setWhen(st.connectedAt)
            return b.build()
        }
    }
}

// ====================================================================== incoming call notification

/** Heads-up / full-screen incoming call notification with Answer and Decline. */
object IncomingCallNotifier {
    private const val ID = 4402

    fun show(ctx: Context, callId: String, name: String, number: String, autoAnswer: Boolean) {
        CallChannels.ensure(ctx)
        val full = Intent(ctx, IncomingCallActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION)
            .putExtra(IncomingCallActivity.EXTRA_AUTO_ANSWER, autoAnswer)
        val fullPi = PendingIntent.getActivity(ctx, 10, full, CallChannels.immutable())
        val answerPi = PendingIntent.getActivity(
            ctx, 11, Intent(ctx, IncomingCallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(IncomingCallActivity.EXTRA_AUTO_ANSWER, true), CallChannels.immutable()
        )
        val declinePi = PendingIntent.getBroadcast(ctx, 12, Intent(ctx, CallActionReceiver::class.java).setAction(CallActionReceiver.DECLINE), CallChannels.immutable())
        val person = Person.Builder().setName(name).setImportant(true).build()

        val n = NotificationCompat.Builder(ctx, CallChannels.INCOMING)
            .setSmallIcon(R.drawable.cc_ic_call)
            .setContentTitle(name)
            .setContentText("Incoming internet call · ${IdFormat.pretty(number)}")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setColor(ContextCompat.getColor(ctx, R.color.cc_accent))
            .setFullScreenIntent(fullPi, true)
            .setContentIntent(fullPi)
            .setStyle(NotificationCompat.CallStyle.forIncomingCall(person, declinePi, answerPi))
            .build()
        n.flags = n.flags or Notification.FLAG_INSISTENT
        try { NotificationManagerCompat.from(ctx).notify(ID, n) } catch (_: SecurityException) { /* POST_NOTIFICATIONS denied on 13+ */ }

        // Phones before Android 10 (and any phone with the screen unlocked and this app open) can be
        // brought to the front directly: the full-screen intent only fires when the device is locked.
        if (Build.VERSION.SDK_INT < 29 || autoAnswer) {
            try { ctx.startActivity(full) } catch (_: Exception) {}
        }
    }

    fun cancel(ctx: Context) { NotificationManagerCompat.from(ctx).cancel(ID) }

    /** Android 14+ lets the user switch off full-screen call screens per app. */
    fun canUseFullScreen(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 34) (ctx.getSystemService(NotificationManager::class.java))?.canUseFullScreenIntent() ?: true else true
}

class CallActionReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action == DECLINE) CallController.decline()
    }
    companion object { const val DECLINE = "com.amirjon.callcore.DECLINE" }
}

// ====================================================================== listening for calls

/**
 * Small foreground service that keeps the Firebase connection open so calls reach this phone while
 * the app is closed. Type "specialUse" on Android 14+ (no other type fits a VoIP signaling socket
 * without being the system dialer). Turn it off in the call network settings to save battery.
 */
class SignalingListenerService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        CallChannels.ensure(this)
        val id = UniqueIdManager(this, CallController.host.role).currentId
        val open = PendingIntent.getActivity(this, 20, Intent(this, CallController.host.homeActivity).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), CallChannels.immutable())
        val n = NotificationCompat.Builder(this, CallChannels.LISTEN)
            .setSmallIcon(R.drawable.cc_ic_call)
            .setContentTitle("Ready for calls")
            .setContentText(id?.let { "Your number: ${IdFormat.pretty(it)}" } ?: "Getting your number…")
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .setContentIntent(open)
            .build()
        try {
            when {
                Build.VERSION.SDK_INT >= 34 -> startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                Build.VERSION.SDK_INT >= 29 -> startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST)
                else -> startForeground(ID, n)
            }
        } catch (e: Exception) {
            Log.w("SignalingListener", "startForeground refused: ${e.message}")
            stopSelf(); return START_NOT_STICKY
        }
        scope.launch {
            val r = UniqueIdManager(this@SignalingListenerService, CallController.host.role).ensureId()
            if (r is UniqueIdManager.Result.Ready) CallController.connect(r.id)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val ID = 4403

        /** Starts or stops listening to match the setting. Safe to call from any visible screen. */
        fun sync(ctx: Context) {
            val i = Intent(ctx, SignalingListenerService::class.java)
            try {
                if (CallSettings(ctx).listenInBackground && FirebaseGate.isConfigured(ctx)) ContextCompat.startForegroundService(ctx, i)
                else ctx.stopService(i)
            } catch (e: Exception) {
                Log.w("SignalingListener", "could not start: ${e.message}")
            }
        }
    }
}

/** Restarts call listening after a reboot or an app update. */
class CallBootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            if (CallController.isInitialized) SignalingListenerService.sync(ctx)
        }
    }
}
