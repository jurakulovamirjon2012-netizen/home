package com.amirjon.callcore.ui

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.amirjon.callcore.CallController
import com.amirjon.callcore.CallPhase
import com.amirjon.callcore.CallUiState
import com.amirjon.callcore.CommandLogEntry
import com.amirjon.callcore.IdFormat
import com.amirjon.callcore.R
import com.amirjon.callcore.databinding.CcActivityCallBinding
import com.amirjon.callcore.databinding.CcActivityIncomingBinding
import com.amirjon.callcore.databinding.CcItemLogBinding
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Initials for the gradient avatar: "Living Room" -> "LR", "739104" -> "#". */
internal fun initials(name: String): String {
    val words = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() && it[0].isLetter() }
    return when {
        words.isEmpty() -> "#"
        words.size == 1 -> words[0].take(1).uppercase()
        else -> (words[0].take(1) + words[1].take(1)).uppercase()
    }
}

/** Shows the activity above the lock screen and turns the screen on (API 27+ API, older window flags). */
internal fun AppCompatActivity.showOverLockScreen() {
    if (Build.VERSION.SDK_INT >= 27) {
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        (getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.requestDismissKeyguard(this, null)
    } else {
        @Suppress("DEPRECATION")
        window.addFlags(
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
        )
    }
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
}

// ====================================================================== incoming

/** Full-screen ringing screen: pulsing rings, caller name and number, Answer / Decline. */
class IncomingCallActivity : AppCompatActivity() {
    private lateinit var b: CcActivityIncomingBinding
    private var autoAnswerPending = false

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) answerNow() else {
            Toast.makeText(this, "Microphone permission is needed to answer.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showOverLockScreen()
        b = CcActivityIncomingBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.rings.start(2000)
        b.btnAccept.setOnClickListener { answer() }
        b.btnDecline.setOnClickListener { CallController.decline(); finish() }
        // Gentle bounce on the answer button so it reads as "tap me".
        b.btnAccept.animate().translationY(-14f).setDuration(600).withEndAction(object : Runnable {
            override fun run() {
                if (isFinishing) return
                b.btnAccept.animate().translationY(if (b.btnAccept.translationY < 0) 0f else -14f).setDuration(600).withEndAction(this).start()
            }
        }).start()
        autoAnswerPending = intent.getBooleanExtra(EXTRA_AUTO_ANSWER, false)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                CallController.state.collect { render(it) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_AUTO_ANSWER, false)) answer()
    }

    override fun onResume() {
        super.onResume()
        if (autoAnswerPending) { autoAnswerPending = false; b.root.postDelayed({ answer() }, 600) }
    }

    private fun render(s: CallUiState) {
        when (s.phase) {
            CallPhase.INCOMING_RINGING -> {
                b.tvName.text = s.peerName
                b.tvNumber.text = IdFormat.pretty(s.peerId)
                b.tvAvatar.text = initials(s.peerName)
            }
            CallPhase.CONNECTING, CallPhase.CONNECTED, CallPhase.RECONNECTING -> {
                startActivity(Intent(this, CallActivity::class.java))
                finish()
            }
            else -> finish()      // caller hung up, missed, idle
        }
    }

    private fun answer() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) answerNow()
        else micPermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun answerNow() = CallController.accept()

    companion object {
        const val EXTRA_AUTO_ANSWER = "callcore.autoAnswer"
    }
}

// ====================================================================== in call

/** In-call screen: status/timer, connection route, mute, speaker, command console, hang up. */
class CallActivity : AppCompatActivity() {
    private lateinit var b: CcActivityCallBinding
    private val adapter = LogAdapter()
    private var consoleOpen = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showOverLockScreen()
        b = CcActivityCallBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.rvLog.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        b.rvLog.adapter = adapter
        b.rings.start(2400)

        b.btnHangup.setOnClickListener { CallController.hangup() }
        b.btnMute.setOnClickListener { CallController.toggleMute() }
        b.btnSpeaker.setOnClickListener { CallController.toggleSpeaker() }
        b.btnConsole.setOnClickListener { setConsole(!consoleOpen) }
        b.btnSend.setOnClickListener { send() }
        b.etCommand.setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_SEND) { send(); true } else false }
        setConsole(true)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { CallController.state.collect { render(it) } }
                launch { while (true) { tick(); delay(1000) } }
            }
        }
    }

    private fun setConsole(open: Boolean) {
        consoleOpen = open
        b.btnConsole.isActivated = open
        b.console.visibility = if (open) View.VISIBLE else View.INVISIBLE
    }

    private fun send() {
        val t = b.etCommand.text.toString()
        if (t.isBlank()) return
        if (CallController.sendCommand(t)) b.etCommand.setText("")
    }

    private var last: CallUiState? = null

    private fun render(s: CallUiState) {
        last = s
        b.tvName.text = s.peerName
        b.tvAvatar.text = initials(s.peerName)
        b.btnMute.isActivated = s.muted
        b.btnSpeaker.isActivated = s.speaker
        b.tvRoute.text = if (s.route.isNotBlank()) "\uD83D\uDD12 " + s.route else "\uD83D\uDD12 Encrypted · WebRTC"
        b.rings.intensity = if (s.phase == CallPhase.CONNECTED) 0.25f else 1f
        adapter.submit(s.log)
        b.tvLogEmpty.visibility = if (s.log.isEmpty()) View.VISIBLE else View.GONE
        if (s.log.isNotEmpty()) b.rvLog.scrollToPosition(s.log.size - 1)
        tick()
        when (s.phase) {
            CallPhase.IDLE -> finish()
            CallPhase.ENDED -> { b.rings.stop(); b.btnHangup.isEnabled = false; b.btnHangup.alpha = 0.4f }
            CallPhase.INCOMING_RINGING -> { startActivity(Intent(this, IncomingCallActivity::class.java)); finish() }
            else -> { b.btnHangup.isEnabled = true; b.btnHangup.alpha = 1f }
        }
    }

    private fun tick() {
        val s = last ?: return
        b.tvStatus.text = when (s.phase) {
            CallPhase.OUTGOING_DIALING -> "Calling…"
            CallPhase.OUTGOING_RINGING -> "Ringing…"
            CallPhase.CONNECTING -> "Connecting…"
            CallPhase.RECONNECTING -> "Reconnecting…"
            CallPhase.CONNECTED -> {
                val sec = ((System.currentTimeMillis() - s.connectedAt) / 1000).coerceAtLeast(0)
                "%02d:%02d".format(sec / 60, sec % 60)
            }
            CallPhase.ENDED -> s.endReason?.label ?: "Call ended"
            else -> ""
        }
    }

    /** Back does not hang up: the call keeps running and is reachable from the notification. */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (last?.phase == CallPhase.ENDED) super.onBackPressed() else moveTaskToBack(true)
    }

    private class LogAdapter : RecyclerView.Adapter<LogAdapter.VH>() {
        private var items: List<CommandLogEntry> = emptyList()
        fun submit(list: List<CommandLogEntry>) { if (list !== items) { items = list; notifyDataSetChanged() } }
        class VH(val v: CcItemLogBinding) : RecyclerView.ViewHolder(v.root)
        override fun onCreateViewHolder(p: ViewGroup, t: Int) = VH(CcItemLogBinding.inflate(LayoutInflater.from(p.context), p, false))
        override fun getItemCount() = items.size
        override fun onBindViewHolder(h: VH, i: Int) {
            val e = items[i]
            h.v.tvText.text = e.text
            h.v.tvText.setBackgroundResource(if (e.incoming) R.drawable.cc_bubble_in else R.drawable.cc_bubble_out)
            h.v.row.gravity = if (e.incoming) Gravity.START else Gravity.END
        }
    }

}
