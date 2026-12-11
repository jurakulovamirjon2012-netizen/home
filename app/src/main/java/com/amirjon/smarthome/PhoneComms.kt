package com.amirjon.smarthome

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.telephony.SmsManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.amirjon.callcore.CallCommand
import com.amirjon.callcore.ui.CallUi
import java.util.Locale

/**
 * Timers, alarms, internet (WebRTC) calls and text messages.
 * Nothing pretends to succeed: the result says exactly what was done and what was only handed over
 * to another app. Messages are never sent without the user's confirmation ([sendSms]).
 */
class PhoneComms(private val host: PhoneHost) {

    private val ctx: Context get() = host.context.applicationContext

    data class Contact(val name: String, val number: String)

    private fun granted(p: String) = ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED

    // ------------------------------------------------------------------ timers and alarms

    fun setTimer(seconds: Int, label: String?): ToolResult {
        if (seconds !in 1..86_400) return ToolResult.fail("A timer must be between 1 second and 24 hours.")
        val i = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            .putExtra(AlarmClock.EXTRA_MESSAGE, label?.take(40) ?: "Ultron")
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return if (host.launch(i)) ToolResult.ok("Timer for ${TimeParser.describeTimer(seconds)} started in the Clock app.")
        else ToolResult.fail("No Clock app on this phone accepted the timer.")
    }

    fun setAlarm(hour: Int, minute: Int, label: String?): ToolResult {
        if (hour !in 0..23 || minute !in 0..59) return ToolResult.fail("That is not a valid time.")
        val i = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, minute)
            .putExtra(AlarmClock.EXTRA_MESSAGE, label?.take(40) ?: "Ultron")
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return if (host.launch(i)) ToolResult.ok("Alarm set for ${"%02d:%02d".format(hour, minute)} in the Clock app.")
        else ToolResult.fail("No Clock app on this phone accepted the alarm.")
    }

    // ------------------------------------------------------------------ contacts

    private fun looksLikeNumber(s: String) = s.any { it.isDigit() } && s.none { it.isLetter() } && GasCallPolicy.isValid(s)

    /** A phone number or a contact name -> exactly one contact, or a plain-language reason it failed. */
    private suspend fun resolve(target: String): Pair<Contact?, ToolResult?> {
        val t = target.trim()
        if (t.isEmpty()) return null to ToolResult.fail("Who should I contact?")
        if (looksLikeNumber(t)) return Contact(t, GasCallPolicy.normalize(t)) to null
        if (!host.requestPermission(Manifest.permission.READ_CONTACTS))
            return null to ToolResult.action("I need permission to read your contacts to find \"$t\". You can also say the phone number.")
        val found = withContext(Dispatchers.IO) { findContacts(t) }
        if (found.isEmpty()) return null to ToolResult.fail("I could not find \"$t\" in your contacts.")
        val names = found.map { it.name }.distinctBy { it.lowercase(Locale.ROOT) }
        val exact = found.filter { it.name.equals(t, ignoreCase = true) }
        val pool = if (exact.isNotEmpty()) exact else found
        val poolNames = pool.map { it.name }.distinctBy { it.lowercase(Locale.ROOT) }
        if (poolNames.size > 1) return null to ToolResult.fail("More than one contact matches \"$t\": ${names.take(3).joinToString(", ")}. Say the full name.")
        val numbers = pool.map { it.number }.distinct()
        if (numbers.size > 1 && exact.isEmpty()) return null to ToolResult.fail("${poolNames[0]} has several numbers. Say the number to use.")
        return pool.first() to null
    }

    private fun findContacts(query: String): List<Contact> {
        val cap = query.replaceFirstChar { it.uppercase() }
        val out = ArrayList<Contact>()
        try {
            ctx.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ? OR ${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
                arrayOf("%$query%", "%$cap%"),
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
            )?.use { c ->
                while (c.moveToNext() && out.size < 20) {
                    val n = c.getString(0) ?: continue
                    val num = GasCallPolicy.normalize(c.getString(1) ?: continue)
                    if (num.isNotBlank()) out += Contact(n, num)
                }
            }
        } catch (_: SecurityException) {
        } catch (_: Exception) {
        }
        return out.distinctBy { it.name.lowercase(Locale.ROOT) + "|" + it.number }
    }

    // ------------------------------------------------------------------ internet calls (WebRTC)

    /**
     * "call Friend" -> looks the name up in the Main App phonebook (not the Android contacts), then
     * starts a WebRTC voice + command call to that receiver. With [message] ("call Friend and say the
     * plants are watered") the message is sent over the data channel once connected and the receiver
     * speaks it aloud. Carrier calls (CALL_PHONE) were removed.
     */
    suspend fun call(target: String, message: String? = null, language: String? = null): ToolResult {
        val book = MainAppContactsRepository(ctx)
        val match = book.resolve(target)
            ?: return if (book.all().isEmpty())
                ToolResult.action("Your phonebook is empty. Open Calls (phone icon at the top) and save the receiver's number with a name first.")
            else ToolResult.fail("\"${target.trim()}\" is not in your phonebook. Saved: ${book.all().take(5).joinToString(", ") { it.name }}.")
        if (match.ambiguous.size > 1)
            return ToolResult.fail("More than one contact matches \"${target.trim()}\": ${match.ambiguous.take(3).joinToString(", ") { it.name }}. Say the full name.")
        val c = match.contact
        if (!host.requestPermission(Manifest.permission.RECORD_AUDIO))
            return ToolResult.action("I need the microphone to make internet calls.")
        if (Build.VERSION.SDK_INT >= 33) host.requestPermission(Manifest.permission.POST_NOTIFICATIONS)
        val say = message?.trim()?.takeIf { it.isNotEmpty() }
        val initial = if (say != null) {
            val detected: String? = language ?: LangDetect.detect(say).lang
            val lang: String = when (detected) { "ru" -> "ru"; "uz" -> "uz"; else -> "en" }
            listOf(CallCommand.say(CallScript.relay(lang, Prefs(ctx).userName, say)))
        } else emptyList()
        val problem = withContext(Dispatchers.Main) { CallUi.startCall(host.context, c.number, c.name, initial) }
        return when {
            problem != null -> ToolResult.fail(problem)
            say != null -> ToolResult.ok("Calling ${c.name} over the internet. Your message will be spoken on their phone as soon as the call connects.")
            else -> ToolResult.ok("Calling ${c.name}.")
        }
    }

    // ------------------------------------------------------------------ text messages

    suspend fun sendSms(target: String, text: String, confirmed: Boolean): ToolResult {
        val body = text.trim().take(600)
        if (body.isEmpty()) return ToolResult.fail("What should the message say?")
        val (contact, problem) = resolve(target)
        if (contact == null) return problem ?: ToolResult.fail("I could not work out who to message.")
        if (!confirmed) {
            return ToolResult.confirm("Ask the user to confirm: send \"$body\" to ${contact.name}? Call this tool again with confirmed=true only after they say yes.")
        }
        if (!host.requestPermission(Manifest.permission.SEND_SMS)) {
            val compose = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(contact.number))).putExtra("sms_body", body).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            host.launch(compose)
            return ToolResult.action("SMS permission was not granted, so I opened the message to ${contact.name} for you to send.")
        }
        return try {
            val sms = if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(SmsManager::class.java)
            else @Suppress("DEPRECATION") SmsManager.getDefault()
            val parts = sms.divideMessage(body)
            sms.sendMultipartTextMessage(contact.number, null, parts, null, null)
            ToolResult.ok("Message handed to the network for ${contact.name}. Delivery is not confirmed.")
        } catch (e: Exception) {
            ToolResult.fail("The message could not be sent. Check that the phone has a SIM and signal.")
        }
    }
}
