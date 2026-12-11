package com.amirjon.smarthome.receiver

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.amirjon.callcore.AppRole
import com.amirjon.callcore.CallController
import com.amirjon.callcore.FirebaseGate
import com.amirjon.callcore.IdFormat
import com.amirjon.callcore.SignalingClient
import com.amirjon.callcore.SignalingListenerService
import com.amirjon.callcore.UniqueIdManager
import com.amirjon.callcore.ui.CallNetworkSettingsActivity
import com.amirjon.callcore.ui.CallUi
import com.amirjon.smarthome.receiver.databinding.ActivityReceiverHomeBinding
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Receiver home: the auto-generated unique number (big, copy/share), the ONE paired Main App,
 * auto-answer, and a single "Call Main App" button. No contacts on purpose.
 */
class ReceiverHomeActivity : AppCompatActivity() {
    private lateinit var b: ActivityReceiverHomeBinding
    private lateinit var prefs: ReceiverPrefs
    private val ids by lazy { UniqueIdManager(this, AppRole.RECEIVER) }
    private var presenceReg: SignalingClient.Registration? = null
    private var callAfterPermission = false

    private val permissions = CallUi.registerPermissionLauncher(this) {
        SignalingListenerService.sync(this)
        if (callAfterPermission) { callAfterPermission = false; if (CallUi.hasMic(this)) callMain() }
        refreshWarnings()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityReceiverHomeBinding.inflate(layoutInflater)
        setContentView(b.root)
        prefs = ReceiverPrefs(this)

        b.etMainId.setText(prefs.pairedMainId)
        b.etMainName.setText(prefs.mainName)
        b.switchAuto.isChecked = prefs.autoAnswer
        b.switchAuto.setOnCheckedChangeListener { _, on -> prefs.autoAnswer = on }
        b.btnPair.setOnClickListener { savePairing() }
        b.btnCallMain.setOnClickListener { callMain() }
        b.btnCopy.setOnClickListener { copy() }
        b.btnShare.setOnClickListener { share() }
        b.btnNetwork.setOnClickListener { startActivity(Intent(this, CallNetworkSettingsActivity::class.java)) }
        renderPairing()

        val missing = CallUi.missingPermissions(this)
        if (missing.isNotEmpty()) permissions.launch(missing)
        ensureNumber()
    }

    override fun onResume() {
        super.onResume()
        refreshWarnings()
    }

    override fun onDestroy() {
        presenceReg?.remove()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ unique number

    /** First launch: draws and reserves the number in Firebase; afterwards just shows the saved one. */
    private fun ensureNumber() {
        ids.currentId?.let { b.tvNumber.text = IdFormat.pretty(it) }
        if (!FirebaseGate.isConfigured(this)) { b.tvStatus.text = "Firebase not configured"; return }
        b.tvStatus.text = if (ids.currentId == null) "Creating your number…" else "Connecting…"
        lifecycleScope.launch {
            var attempt = 0
            while (true) {
                when (val r = ids.ensureId()) {
                    is UniqueIdManager.Result.Ready -> {
                        b.tvNumber.text = IdFormat.pretty(r.id)
                        b.tvNumber.alpha = 0f
                        b.tvNumber.animate().alpha(1f).setDuration(500).start()
                        b.tvStatus.text = "● Online · ready for calls"
                        CallController.connect(r.id)
                        SignalingListenerService.sync(this@ReceiverHomeActivity)
                        watchMain()
                        return@launch
                    }
                    is UniqueIdManager.Result.Failed -> {
                        b.tvStatus.text = r.reason
                        if (ids.currentId != null) return@launch
                        b.tvNumberHint.text = "Needs internet once to create your number. Retrying…"
                        delay(minOf(30_000L, 3_000L * (1 shl attempt.coerceAtMost(4))))
                        attempt++
                    }
                }
            }
        }
    }

    private fun copy() {
        val id = ids.currentId ?: return toast("Your number is not ready yet.")
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Receiver number", id))
        toast("Copied $id")
    }

    private fun share() {
        val id = ids.currentId ?: return toast("Your number is not ready yet.")
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, "SmartHome Receiver number: $id"), "Share number"))
    }

    // ------------------------------------------------------------------ pairing

    private fun savePairing() {
        val id = IdFormat.normalize(b.etMainId.text.toString())
        if (!IdFormat.isValid(id)) { b.etMainId.error = "6 to 8 digits, not starting with 0"; return }
        if (id == ids.currentId) { b.etMainId.error = "That is this receiver's own number"; return }
        prefs.pairedMainId = id
        prefs.mainName = b.etMainName.text.toString()
        renderPairing()
        watchMain()
        lifecycleScope.launch {
            val exists = CallController.signalingClient()?.numberExists(id)
            toast(if (exists == false) "Saved, but $id is not registered yet. Open the Main App's Calls screen once." else "Paired with ${prefs.mainName}")
        }
    }

    private fun renderPairing() {
        val id = prefs.pairedMainId
        b.tvMainName.text = if (id.isEmpty()) "Not paired" else prefs.mainName
        b.tvMainNumber.text = if (id.isEmpty()) "Enter the Main App number below" else IdFormat.pretty(id)
        b.tvMainAvatar.text = prefs.mainName.take(1).uppercase()
        b.btnCallMain.isEnabled = id.isNotEmpty()
        b.btnCallMain.alpha = if (id.isNotEmpty()) 1f else 0.5f
    }

    private fun watchMain() {
        presenceReg?.remove()
        val id = prefs.pairedMainId.takeIf { it.isNotEmpty() } ?: return
        presenceReg = CallController.signalingClient()?.observePresence(id) { online ->
            b.dotMain.setBackgroundResource(if (online) com.amirjon.callcore.R.drawable.cc_dot_online else com.amirjon.callcore.R.drawable.cc_dot_offline)
        }
    }

    private fun callMain() {
        val id = prefs.pairedMainId
        if (id.isEmpty()) return toast("Pair a Main App first.")
        if (!CallUi.hasMic(this)) { callAfterPermission = true; permissions.launch(CallUi.neededPermissions()); return }
        CallUi.startCall(this, id, prefs.mainName)?.let { toast(it) }
    }

    // ------------------------------------------------------------------ warnings

    private fun refreshWarnings() {
        val msg = when {
            !FirebaseGate.isConfigured(this) -> "This build has no Firebase config (google-services.json). Calls are disabled until it is added and the app rebuilt."
            !CallUi.hasMic(this) -> "Microphone permission is off. Tap to allow it, otherwise calls have no sound."
            CallUi.fullScreenSettingsIntent(this) != null -> "Full-screen incoming calls are off. Tap to allow them."
            !CallUi.isIgnoringBatteryOptimizations(this) -> "Battery optimisation may delay incoming calls. Tap to allow background use."
            else -> null
        }
        b.cardWarn.visibility = if (msg == null) View.GONE else View.VISIBLE
        b.tvWarn.text = msg ?: ""
        b.cardWarn.setOnClickListener {
            when {
                !CallUi.hasMic(this) -> permissions.launch(CallUi.neededPermissions())
                CallUi.fullScreenSettingsIntent(this) != null -> CallUi.fullScreenSettingsIntent(this)?.let { startActivity(it) }
                !CallUi.isIgnoringBatteryOptimizations(this) -> try { startActivity(CallUi.batteryOptimizationIntent(this)) } catch (_: Exception) {}
            }
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
