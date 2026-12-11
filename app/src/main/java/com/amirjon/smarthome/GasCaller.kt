package com.amirjon.smarthome

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import com.amirjon.callcore.CallCommand
import com.amirjon.callcore.CallController
import com.amirjon.callcore.FirebaseGate
import com.amirjon.callcore.ui.CallActivity
import com.amirjon.callcore.ui.CallUi

/**
 * On a DANGEROUS gas level, places an *internet* call (WebRTC) to the phonebook contact chosen in
 * Settings and, as soon as the data channel opens, sends a loud spoken alert to that phone.
 * The carrier-call version (CALL_PHONE + speakerphone) was removed.
 *
 * If the call cannot start (Firebase not set up, microphone not allowed, Android refusing a
 * background microphone on 14+), a high-priority notification is shown instead.
 * This is a convenience, not a certified safety device.
 */
object GasCaller {
    private const val TAG = "GasCaller"
    private const val CHANNEL = "gas_call"

    /** Returns true if a call was started or a notification was shown. */
    fun maybeCall(ctx: Context, prefs: Prefs, level: SensorLevels.Gas, value: Double?): Boolean {
        val now = System.currentTimeMillis()
        val target = MainAppContactsRepository(ctx).resolve(prefs.gasCallTarget)?.contact
        val number = target?.number.orEmpty()
        if (!GasMonitor.callPolicy.shouldCall(prefs.gasCallEnabled, number, level, now)) return false
        val lang = speechLang(prefs)
        val script = CallScript.gasWarning(lang, prefs.userName, value?.toInt())
        val done = place(ctx.applicationContext, number, target?.name ?: number, script, value)
        if (done) GasMonitor.callPolicy.markCalled(now)
        return done
    }

    /** Settings "Test" button: calls the chosen contact once with a short test alert. */
    fun testCall(ctx: Context, target: String, prefs: Prefs): String? {
        val c = MainAppContactsRepository(ctx).resolve(target)?.contact ?: return "\"$target\" is not in your phonebook."
        return CallUi.startCall(ctx, c.number, c.name, listOf(CallCommand.alert("test", CallScript.gasTest(speechLang(prefs)))))
    }

    private fun speechLang(prefs: Prefs): String {
        val forced = prefs.voiceLang.take(2).lowercase()
        val l = if (forced in setOf("en", "ru", "uz")) forced else java.util.Locale.getDefault().language
        return if (l in setOf("ru", "uz")) l else "en"
    }

    private fun place(ctx: Context, number: String, name: String, script: String, value: Double?): Boolean {
        if (FirebaseGate.isConfigured(ctx) && CallUi.hasMic(ctx) && !CallController.busy) {
            val started = CallController.startOutgoing(number, name, listOf(CallCommand.alert("gas", script)))
            if (started) {
                try { ctx.startActivity(Intent(ctx, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
                return true
            }
        }
        Log.w(TAG, "internet call could not start; showing a notification")
        return notify(ctx, name, value)
    }

    private fun notify(ctx: Context, name: String, value: Double?): Boolean = try {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel(CHANNEL, "Gas danger call", NotificationManager.IMPORTANCE_HIGH))
        val open = Intent(ctx, ContactsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivity(ctx, 77, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val text = "Dangerous gas level" + (value?.let { " (${it.toInt()})" } ?: "") + ". Tap to call $name."
        nm.notify(
            7701, NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_warning)
                .setContentTitle("Gas danger")
                .setContentText(text)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
        )
        true
    } catch (e: Exception) {
        false
    }
}
