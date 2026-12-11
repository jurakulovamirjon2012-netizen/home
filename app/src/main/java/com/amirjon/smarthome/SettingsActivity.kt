package com.amirjon.smarthome

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.amirjon.smarthome.databinding.ActivitySettingsBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Settings. Saved keys are never shown again: a masked placeholder stands in for them, and leaving it
 * untouched keeps the stored key. The test buttons use the key typed in the field (or the stored one).
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var b: ActivitySettingsBinding
    private lateinit var prefs: Prefs
    private lateinit var sfx: UiSfx

    private val mask = "••••••••••"

    private val models = listOf("gemini-3.5-flash", "gemini-3.5-flash-lite", "gemini-2.5-flash", "gemini-2.5-flash-lite", "gemini-2.5-pro", "gemini-2.0-flash")

    private val languages = listOf(
        "Automatic (match the language of each answer)" to "",
        "Always O'zbekcha (Turkish voice, better sound)" to "uz-TR",
        "Always O'zbekcha (uz-UZ)" to "uz-UZ",
        "Always Русский (ru-RU)" to "ru-RU",
        "Always English (en-US)" to "en-US",
        "Always Türkçe (tr-TR)" to "tr-TR"
    )

    private val musicSources = listOf(
        "YouTube inside the app" to "youtube",
        "Internet radio" to "radio",
        "YouTube Music app" to "youtube_music"
    )

    private val http = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()

    /** Stores the SinricPro device IDs, the gas limits and the gas value name. */
    private fun saveDevices() {
        prefs.lightId = b.etLightId.text.toString()
        prefs.ventId = b.etVentId.text.toString()
        prefs.tempId = b.etDhtId.text.toString()
        prefs.gasId = b.etGasId.text.toString()
        prefs.gasField = b.etGasField.text.toString().trim()
        val warn = b.etGasWarn.text.toString().toIntOrNull()?.coerceIn(1, 100000) ?: prefs.gasWarn
        val danger = b.etGasDanger.text.toString().toIntOrNull()?.coerceIn(warn + 1, 200000) ?: prefs.gasDanger
        prefs.gasWarn = warn
        prefs.gasDanger = danger
        b.etGasWarn.setText(warn.toString())
        b.etGasDanger.setText(danger.toString())
        GasMonitor.policy.reset()
        GasMonitor.callPolicy.reset()
        GasMonitorService.sync(this, prefs)
    }

    private fun saveDevicesAndTest() {
        // The API key may still be unsaved in this screen: use what is typed.
        val typedKey = b.etSinricKey.text.toString()
        if (typedKey != mask && typedKey.isNotBlank()) prefs.sinricKey = typedKey.trim()
        saveDevices()
        if (prefs.sinricKey.isBlank()) { b.tvSetupResult.text = "Saved. Add your SinricPro API key above to test the devices."; return }
        b.tvSetupResult.text = "Saved. Testing..."
        lifecycleScope.launch {
            val lines = try { SetupTester(prefs, SinricClient(prefs)).run() }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { listOf("The test could not finish. Check your internet and try again.") }
            b.tvSetupResult.text = lines.joinToString("\n")
        }
    }

    private val micPermission = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { ok ->
        if (!ok) Toast.makeText(this, "Microphone permission is needed for internet calls.", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(b.root)
        prefs = Prefs(this)
        sfx = UiSfx().apply { enabled = prefs.sfxEnabled; masterVolume = prefs.sfxVolume }

        b.btnBack.setOnClickListener { sfx.playTap(); finish() }

        b.etGeminiKey.setText(if (prefs.geminiKey.isNotBlank()) mask else "")
        b.etSinricKey.setText(if (prefs.sinricKey.isNotBlank()) mask else "")
        b.etYoutubeKey.setText(if (prefs.youtubeKey.isNotBlank()) mask else "")
        b.etClaudeKey.setText(if (prefs.claudeKey.isNotBlank()) mask else "")

        b.actvGeminiModel.setAdapter(ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, models))
        b.actvGeminiModel.setText(prefs.geminiModel, false)
        b.actvVoiceLang.setAdapter(ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, languages.map { it.first }))
        b.actvVoiceLang.setText(languages.firstOrNull { it.second == if (prefs.autoVoiceLanguage) "" else prefs.voiceLang }?.first ?: languages[0].first, false)
        b.actvMusicSource.setAdapter(ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, musicSources.map { it.first }))
        b.actvMusicSource.setText(musicSources.firstOrNull { it.second == prefs.musicSource }?.first ?: musicSources[0].first, false)

        b.switchSearch.isChecked = prefs.searchEnabled
        b.switchDuck.isChecked = prefs.musicVolumeDuck
        b.switchHandsFree.isChecked = prefs.handsFree
        b.switchFast.isChecked = prefs.fastCommands
        b.etUserName.setText(prefs.userName)
        b.etLightId.setText(prefs.lightId)
        b.etVentId.setText(prefs.ventId)
        b.etDhtId.setText(prefs.tempId)
        b.etGasId.setText(prefs.gasId)
        b.etGasWarn.setText(prefs.gasWarn.toString())
        b.etGasDanger.setText(prefs.gasDanger.toString())
        b.etGasField.setText(prefs.gasField)
        b.switchWake.isChecked = prefs.wakeWord
        b.switchGasCall.isChecked = prefs.gasCallEnabled
        b.etGasCallNumber.setText(prefs.gasCallTarget)
        b.switchPhoneVoice.isChecked = prefs.voiceEngine != "gemini"
        b.switchBargeIn.isChecked = prefs.voiceBargeIn
        b.switchGasAlert.isChecked = prefs.gasAlertSpoken
        b.switchGasBackground.isChecked = prefs.gasMonitorBackground
        b.switchSfx.isChecked = prefs.sfxEnabled
        b.switchSaveHistory.isChecked = prefs.saveHistory

        b.sliderSpeechSpeed.value = prefs.speechSpeed.coerceIn(0.5f, 1.8f)
        b.tvSpeechSpeedVal.text = String.format(Locale.US, "%.2fx", b.sliderSpeechSpeed.value)
        b.sliderSpeechSpeed.addOnChangeListener { _, v, _ -> b.tvSpeechSpeedVal.text = String.format(Locale.US, "%.2fx", v) }

        b.sliderSpeechVolume.value = (prefs.speechVolume * 100f).coerceIn(10f, 100f)
        b.tvSpeechVolumeVal.text = "${b.sliderSpeechVolume.value.toInt()}%"
        b.sliderSpeechVolume.addOnChangeListener { _, v, _ -> b.tvSpeechVolumeVal.text = "${v.toInt()}%" }

        b.sliderSilence.value = prefs.endSilenceMs.toFloat().coerceIn(450f, 1500f)
        b.tvSilenceVal.text = "${b.sliderSilence.value.toInt()} ms"
        b.sliderSilence.addOnChangeListener { _, v, _ -> b.tvSilenceVal.text = "${v.toInt()} ms" }

        b.sliderSfxVolume.value = (prefs.sfxVolume * 100f).coerceIn(0f, 100f)
        b.tvSfxVolumeVal.text = "${b.sliderSfxVolume.value.toInt()}%"
        b.sliderSfxVolume.addOnChangeListener { _, v, fromUser ->
            b.tvSfxVolumeVal.text = "${v.toInt()}%"
            if (fromUser) { sfx.enabled = b.switchSfx.isChecked; sfx.masterVolume = v / 100f; sfx.playTap() }
        }
        b.switchSfx.setOnCheckedChangeListener { _, on -> sfx.enabled = on; if (on) sfx.playTap() }

        b.btnTestGasCall.setOnClickListener {
            val t = b.etGasCallNumber.text.toString().trim()
            if (t.isEmpty()) { Toast.makeText(this, "Enter a phonebook name first.", Toast.LENGTH_SHORT).show(); return@setOnClickListener }
            AlertDialog.Builder(this).setTitle("Test internet call")
                .setMessage("This calls \"$t\" now and plays a short test alert on that phone. Continue?")
                .setPositiveButton("Call") { _, _ ->
                    if (!com.amirjon.callcore.ui.CallUi.hasMic(this)) { micPermission.launch(android.Manifest.permission.RECORD_AUDIO); return@setPositiveButton }
                    GasCaller.testCall(this, t, prefs)?.let { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
                }
                .setNegativeButton("Cancel", null).show()
        }
        b.btnCallNetwork.setOnClickListener { sfx.playTap(); startActivity(android.content.Intent(this, com.amirjon.callcore.ui.CallNetworkSettingsActivity::class.java)) }
        b.btnPhonebook.setOnClickListener { sfx.playTap(); startActivity(android.content.Intent(this, ContactsActivity::class.java)) }
        b.btnSaveIds.setOnClickListener { saveDevicesAndTest() }
        b.btnTestGemini.setOnClickListener { testGemini() }
        b.btnTestSinric.setOnClickListener { testSinric() }
        b.btnTestYoutube.setOnClickListener { testYoutube() }
        b.btnClearHistory.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Delete all history?")
                .setMessage("All saved conversations on this phone will be removed.")
                .setPositiveButton("Delete") { _, _ -> (application as SmartHomeApp).conversations.clearAll(); Toast.makeText(this, "History deleted", Toast.LENGTH_SHORT).show() }
                .setNegativeButton("Cancel", null)
                .show()
        }
        b.btnOpenMemory.setOnClickListener { sfx.playTap(); startActivity(android.content.Intent(this, MemoryActivity::class.java)) }
        b.btnSave.setOnClickListener { save() }

        b.tvConnInfo.text = connectionSummary()
        b.tvMetrics.text = "Last response: ${Metrics.last}"
    }

    /** The key typed in [field], or the stored one if the field still shows the mask. */
    private fun keyOf(field: String, stored: String): String = if (field == mask) stored else field.trim()

    private fun save() {
        val g = b.etGeminiKey.text.toString(); if (g != mask) prefs.geminiKey = g.trim()
        val s = b.etSinricKey.text.toString(); if (s != mask) prefs.sinricKey = s.trim()
        val y = b.etYoutubeKey.text.toString(); if (y != mask) prefs.youtubeKey = y.trim()
        val c = b.etClaudeKey.text.toString(); if (c != mask) prefs.claudeKey = c.trim()
        prefs.geminiModel = b.actvGeminiModel.text.toString()
        prefs.voiceLang = languages.firstOrNull { it.first == b.actvVoiceLang.text.toString() }?.second ?: ""
        prefs.musicSource = musicSources.firstOrNull { it.first == b.actvMusicSource.text.toString() }?.second ?: "youtube"
        prefs.searchEnabled = b.switchSearch.isChecked
        prefs.musicVolumeDuck = b.switchDuck.isChecked
        prefs.handsFree = b.switchHandsFree.isChecked
        prefs.fastCommands = b.switchFast.isChecked
        prefs.userName = b.etUserName.text.toString()
        prefs.nameAsked = true
        saveDevices()
        prefs.wakeWord = b.switchWake.isChecked
        val callTarget = b.etGasCallNumber.text.toString().trim()
        if (b.switchGasCall.isChecked && MainAppContactsRepository(this).resolve(callTarget) == null) {
            Toast.makeText(this, "Save the receiver in Calls first, then enter its name here (or turn that switch off).", Toast.LENGTH_LONG).show()
            return
        }
        prefs.gasCallTarget = callTarget
        prefs.gasCallEnabled = b.switchGasCall.isChecked
        GasMonitor.callPolicy.reset()
        prefs.voiceEngine = if (b.switchPhoneVoice.isChecked) "auto" else "gemini"
        prefs.voiceBargeIn = b.switchBargeIn.isChecked
        prefs.gasAlertSpoken = b.switchGasAlert.isChecked
        prefs.gasMonitorBackground = b.switchGasBackground.isChecked
        prefs.sfxEnabled = b.switchSfx.isChecked
        prefs.sfxVolume = b.sliderSfxVolume.value / 100f
        prefs.saveHistory = b.switchSaveHistory.isChecked
        prefs.speechSpeed = b.sliderSpeechSpeed.value
        prefs.speechVolume = b.sliderSpeechVolume.value / 100f
        prefs.endSilenceMs = b.sliderSilence.value.toInt()
        sfx.enabled = prefs.sfxEnabled
        sfx.masterVolume = prefs.sfxVolume
        sfx.playSuccess()
        Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun testGemini() {
        val key = keyOf(b.etGeminiKey.text.toString(), prefs.geminiKey)
        if (key.isBlank()) { b.tvTestGemini.text = "Enter a Gemini API key first."; return }
        b.tvTestGemini.text = "Testing..."
        val model = b.actvGeminiModel.text.toString().ifBlank { Prefs.DEFAULT_GEMINI_MODEL }
        lifecycleScope.launch {
            val client = GeminiClient(prefs)
            var firstFail: Throwable? = null
            var result: String? = null
            for (m in ModelChain().candidates(model).take(4)) {
                val r = client.ping(key, m)
                val ms = r.getOrNull()
                if (ms != null) {
                    result = if (m == model) "Gemini works ($m, $ms ms)."
                    else "Your model \"$model\" is not available for this key, but $m works ($ms ms). The app switches to it automatically."
                    break
                }
                if (firstFail == null) firstFail = r.exceptionOrNull()
                val kind = (r.exceptionOrNull() as? GeminiException)?.kind
                if (kind == GeminiException.Kind.AUTH || kind == GeminiException.Kind.NETWORK) break   // another model will not help
            }
            b.tvTestGemini.text = result ?: run {
                val ge = firstFail as? GeminiException
                "Failed: ${firstFail?.message ?: "unknown problem"}" + (ge?.detail?.takeIf { it.isNotBlank() }?.let { " [$it]" } ?: "")
            }
        }
    }

    private fun testSinric() {
        val key = keyOf(b.etSinricKey.text.toString(), prefs.sinricKey)
        if (key.isBlank()) { b.tvTestSinric.text = "Enter a SinricPro API key first."; return }
        b.tvTestSinric.text = "Testing..."
        lifecycleScope.launch {
            val r = SinricClient(prefs).testKey(key)
            b.tvTestSinric.text = r.fold(
                { "Connected. $it device(s) found on your account." },
                { "Failed: ${it.message}" }
            )
        }
    }

    private fun testYoutube() {
        val typed = keyOf(b.etYoutubeKey.text.toString(), prefs.youtubeKey)
        val key = typed.ifBlank { keyOf(b.etGeminiKey.text.toString(), prefs.geminiKey) }
        if (key.isBlank()) { b.tvTestYoutube.text = "Enter a YouTube or Gemini API key first."; return }
        b.tvTestYoutube.text = "Testing..."
        lifecycleScope.launch {
            val msg = withContext(Dispatchers.IO) {
                try {
                    val req = Request.Builder()
                        .url("https://www.googleapis.com/youtube/v3/search?part=snippet&type=video&maxResults=1&videoEmbeddable=true&q=music")
                        .header("x-goog-api-key", key)
                        .build()
                    http.newCall(req).execute().use { r ->
                        when {
                            r.isSuccessful -> "YouTube search works."
                            r.code == 403 -> "Rejected (403). Enable \"YouTube Data API v3\" for this key in Google Cloud Console, or enter a separate YouTube key."
                            r.code == 400 -> "Rejected (400). The key looks invalid."
                            else -> "YouTube returned HTTP ${r.code}."
                        }
                    }
                } catch (e: Exception) {
                    "Could not reach YouTube (${e.javaClass.simpleName})."
                }
            }
            b.tvTestYoutube.text = msg
        }
    }

    private fun connectionSummary(): String {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val net = when {
            caps == null -> "offline"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile data"
            else -> "online"
        }
        val ai = when {
            prefs.geminiKey.isNotBlank() -> "Gemini (${prefs.geminiModel})"
            prefs.claudeKey.isNotBlank() -> "Claude fallback only"
            else -> "none (offline commands only)"
        }
        return "Network: $net\nAI: $ai\nSinricPro key: ${if (prefs.sinricKey.isNotBlank()) "set" else "missing"}\nKeys are encrypted with the Android Keystore."
    }

    override fun onDestroy() {
        sfx.release()
        super.onDestroy()
    }
}
