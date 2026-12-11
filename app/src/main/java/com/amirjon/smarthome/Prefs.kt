package com.amirjon.smarthome

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class Prefs(context: Context) {
    companion object {
        const val DEFAULT_GEMINI_MODEL = "gemini-2.5-flash"
        private const val KEY_ALIAS = "SmartHomeProMasterKey"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }

    private val sp = context.getSharedPreferences("smarthome_pro", Context.MODE_PRIVATE)

    var sinricKey: String
        get() = getSecret("sinricKey")
        set(v) = putSecret("sinricKey", v.trim())

    var claudeKey: String
        get() = getSecret("claudeKey")
        set(v) = putSecret("claudeKey", v.trim())

    var geminiKey: String
        get() = getSecret("geminiKey")
        set(v) = putSecret("geminiKey", v.trim())

    var geminiModel: String
        get() = sp.getString("geminiModel", DEFAULT_GEMINI_MODEL) ?: DEFAULT_GEMINI_MODEL
        set(v) = sp.edit().putString("geminiModel", v.trim().ifBlank { DEFAULT_GEMINI_MODEL }).apply()

    var lightId: String
        get() = sp.getString("lightId", "") ?: ""
        set(v) = sp.edit().putString("lightId", v.trim()).apply()

    var ventId: String
        get() = sp.getString("ventId", "") ?: ""
        set(v) = sp.edit().putString("ventId", v.trim()).apply()

    var tempId: String
        get() = sp.getString("tempId", "") ?: ""
        set(v) = sp.edit().putString("tempId", v.trim()).apply()

    /** DHT11 temperature + humidity sensor device. */
    // (tempId above is the DHT11 sensor)

    /** Gas sensor device (readings are interpreted with the thresholds below). */
    var gasId: String
        get() = sp.getString("gasId", "") ?: ""
        set(v) = sp.edit().putString("gasId", v.trim()).apply()

    /** Gas level (ppm or sensor units) at which the Home screen shows a warning. */
    /** Name of the field that holds the gas value (e.g. "pm2_5"); blank = detect automatically. */
    var gasField: String
        get() = sp.getString("gasField", "") ?: ""
        set(v) = sp.edit().putString("gasField", v.trim().lowercase()).apply()

    /** Run clear device/status commands locally and instantly, without waiting for the AI. */
    var fastCommands: Boolean
        get() = sp.getBoolean("fastCommands", true)
        set(v) = sp.edit().putBoolean("fastCommands", v).apply()

    /** "gemini" = send the recording to Gemini (accurate, multilingual); "phone" = Android speech recognition (fastest). */
    /** The name the assistant uses for the user. Asked on first launch; empty until then. */
    var userName: String
        get() = sp.getString("userName", "") ?: ""
        set(v) = sp.edit().putString("userName", Identity.cleanName(v)).apply()

    var nameAsked: Boolean
        get() = sp.getBoolean("nameAsked", false)
        set(v) = sp.edit().putBoolean("nameAsked", v).apply()

    /** Internet-call the phonebook contact in [gasCallTarget] when the gas level is DANGEROUS. */
    var gasCallEnabled: Boolean
        get() = sp.getBoolean("gasCallEnabled", false)
        set(v) = sp.edit().putBoolean("gasCallEnabled", v).apply()

    /** Phonebook name ("Living Room") or receiver number (6-8 digits) to call on dangerous gas. */
    var gasCallTarget: String
        get() = sp.getString("gasCallTarget", "") ?: ""
        set(v) = sp.edit().putString("gasCallTarget", v.trim()).apply()

    var wakeWord: Boolean
        get() = sp.getBoolean("wakeWord", false)
        set(v) = sp.edit().putBoolean("wakeWord", v).apply()

    var voiceEngine: String
        get() = sp.getString("voiceEngine", "auto") ?: "auto"
        set(v) = sp.edit().putString("voiceEngine", v).apply()

    var gasWarn: Int
        get() = sp.getInt("gasWarn", 400)
        set(v) = sp.edit().putInt("gasWarn", v.coerceAtLeast(1)).apply()

    /** Gas level at which the Home screen and the assistant raise an alarm. */
    var gasDanger: Int
        get() = sp.getInt("gasDanger", 1000)
        set(v) = sp.edit().putInt("gasDanger", v.coerceAtLeast(2)).apply()

    var gasAlertSpoken: Boolean
        get() = sp.getBoolean("gasAlertSpoken", true)
        set(v) = sp.edit().putBoolean("gasAlertSpoken", v).apply()

    /** Keep watching the gas sensor (and raise a notification alarm) while the app is closed or the screen is off. */
    var gasMonitorBackground: Boolean
        get() = sp.getBoolean("gasMonitorBackground", true)
        set(v) = sp.edit().putBoolean("gasMonitorBackground", v).apply()

    var voiceLang: String
        get() = sp.getString("voiceLang", "") ?: ""
        set(v) = sp.edit().putString("voiceLang", v.trim()).apply()

    var speechSpeed: Float
        get() = sp.getFloat("speechSpeed", 1.0f).coerceIn(0.5f, 2.0f)
        set(v) = sp.edit().putFloat("speechSpeed", v.coerceIn(0.5f, 2.0f)).apply()

    var speechVolume: Float
        get() = sp.getFloat("speechVolume", 1.0f).coerceIn(0.0f, 1.0f)
        set(v) = sp.edit().putFloat("speechVolume", v.coerceIn(0.0f, 1.0f)).apply()

    var handsFree: Boolean
        get() = sp.getBoolean("handsFree", false)
        set(v) = sp.edit().putBoolean("handsFree", v).apply()

    var fullscreen: Boolean
        get() = sp.getBoolean("fullscreen", false)
        set(v) = sp.edit().putBoolean("fullscreen", v).apply()

    var sfxEnabled: Boolean
        get() = sp.getBoolean("sfxEnabled", true)
        set(v) = sp.edit().putBoolean("sfxEnabled", v).apply()

    var sfxVolume: Float
        get() = sp.getFloat("sfxVolume", 0.55f).coerceIn(0.0f, 1.0f)
        set(v) = sp.edit().putFloat("sfxVolume", v.coerceIn(0.0f, 1.0f)).apply()

    var darkTheme: Boolean
        get() = sp.getBoolean("darkTheme", true)
        set(v) = sp.edit().putBoolean("darkTheme", v).apply()

    /** YouTube Data API v3 key (optional). Lets the assistant find a track and open it directly in YouTube Music. */
    var youtubeKey: String
        get() = getSecret("youtubeKey")
        set(v) = putSecret("youtubeKey", v.trim())

    /** "youtube" (plays inside the app, default), "radio" (built-in internet radio) or "youtube_music" (opens the YouTube Music app). */
    var musicSource: String
        get() = sp.getString("musicSource", "youtube") ?: "youtube"
        set(v) = sp.edit().putString("musicSource", v).apply()

    var musicVolumeDuck: Boolean
        get() = sp.getBoolean("musicDuck", true)
        set(v) = sp.edit().putBoolean("musicDuck", v).apply()

    /** Let Gemini use Google Search grounding for current information. */
    var searchEnabled: Boolean
        get() = sp.getBoolean("searchEnabled", true)
        set(v) = sp.edit().putBoolean("searchEnabled", v).apply()

    /** How long you must stay silent before the recording is sent (ms). */
    var endSilenceMs: Int
        get() = sp.getInt("endSilenceMs", 700).coerceIn(450, 1500)
        set(v) = sp.edit().putInt("endSilenceMs", v.coerceIn(450, 1500)).apply()

    /** Experimental: speak over the assistant to interrupt it. */
    var voiceBargeIn: Boolean
        get() = sp.getBoolean("voiceBargeIn", false)
        set(v) = sp.edit().putBoolean("voiceBargeIn", v).apply()

    /** Ask Gemini to answer in the language it hears, and pick the matching voice per sentence. */
    val autoVoiceLanguage: Boolean get() = voiceLang.isBlank() || voiceLang == "auto"

    /** True once the user has asked to keep conversations on this device. */
    var saveHistory: Boolean
        get() = sp.getBoolean("saveHistory", true)
        set(v) = sp.edit().putBoolean("saveHistory", v).apply()

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun putSecret(key: String, plain: String) {
        if (plain.isEmpty()) {
            sp.edit().remove(key).apply()
            return
        }
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val enc = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(iv.size + enc.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(enc, 0, combined, iv.size, enc.size)
            sp.edit().putString(key, "enc:" + Base64.encodeToString(combined, Base64.NO_WRAP)).apply()
        } catch (_: Exception) {
            sp.edit().putString(key, plain).apply()
        }
    }

    private fun getSecret(key: String): String {
        val stored = sp.getString(key, "") ?: ""
        if (!stored.startsWith("enc:")) return stored
        return try {
            val raw = Base64.decode(stored.removePrefix("enc:"), Base64.NO_WRAP)
            val iv = raw.copyOfRange(0, 12)
            val enc = raw.copyOfRange(12, raw.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(enc), Charsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }
}
