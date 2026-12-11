package com.amirjon.callcore.ui

import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.amirjon.callcore.CallSettings
import com.amirjon.callcore.IceConfig
import com.amirjon.callcore.IceTester
import com.amirjon.callcore.SignalingListenerService
import com.amirjon.callcore.databinding.CcActivityNetworkBinding
import kotlinx.coroutines.launch

/** STUN / TURN, relay-only, background listening, ring timeout, optional DB URL, and a live ICE test. */
class CallNetworkSettingsActivity : AppCompatActivity() {
    private lateinit var b: CcActivityNetworkBinding
    private lateinit var settings: CallSettings

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = CcActivityNetworkBinding.inflate(layoutInflater)
        setContentView(b.root)
        settings = CallSettings(this)
        b.toolbar.setNavigationOnClickListener { finish() }

        b.etStun.setText(settings.stunUrls)
        b.etTurn.setText(settings.turnUrls)
        b.etTurnUser.setText(settings.turnUsername)
        b.etTurnPass.setText(settings.turnPassword)
        b.switchRelay.isChecked = settings.forceRelay
        b.switchListen.isChecked = settings.listenInBackground
        b.etDbUrl.setText(settings.databaseUrl)
        b.sliderTimeout.value = settings.ringTimeoutSec.toFloat()
        b.tvTimeout.text = "Ring for ${settings.ringTimeoutSec} seconds"
        b.sliderTimeout.addOnChangeListener { _, v, _ -> b.tvTimeout.text = "Ring for ${v.toInt()} seconds" }

        b.btnSave.setOnClickListener { if (save()) { Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show(); finish() } }
        b.btnTest.setOnClickListener { test() }
        b.btnBattery.setOnClickListener {
            if (CallUi.isIgnoringBatteryOptimizations(this)) Toast.makeText(this, "Already allowed", Toast.LENGTH_SHORT).show()
            else try { startActivity(CallUi.batteryOptimizationIntent(this)) } catch (_: Exception) {}
        }
    }

    override fun onResume() {
        super.onResume()
        val fs = CallUi.fullScreenSettingsIntent(this)
        b.btnFullScreen.visibility = if (fs != null) View.VISIBLE else View.GONE
        b.btnFullScreen.setOnClickListener { fs?.let { try { startActivity(it) } catch (_: Exception) {} } }
        b.btnBattery.text = if (CallUi.isIgnoringBatteryOptimizations(this)) "Background: allowed ✓" else "Allow running in background (battery)"
    }

    private fun save(): Boolean {
        val stun = b.etStun.text.toString()
        val turn = b.etTurn.text.toString()
        val user = b.etTurnUser.text.toString()
        val pass = b.etTurnPass.text.toString()
        val problems = IceConfig.validate(stun, turn, user, pass, b.switchRelay.isChecked)
        if (problems.isNotEmpty()) { b.tvTest.text = problems.joinToString("\n") { "• $it" }; return false }
        settings.stunUrls = stun.ifBlank { CallSettings.DEFAULT_STUN.joinToString("\n") }
        settings.turnUrls = turn
        settings.turnUsername = user
        settings.turnPassword = pass
        settings.forceRelay = b.switchRelay.isChecked
        settings.listenInBackground = b.switchListen.isChecked
        settings.databaseUrl = b.etDbUrl.text.toString()
        settings.ringTimeoutSec = b.sliderTimeout.value.toInt()
        SignalingListenerService.sync(this)
        return true
    }

    private fun test() {
        if (!save()) return
        b.btnTest.isEnabled = false
        b.tvTest.text = "Testing for 8 seconds…"
        lifecycleScope.launch {
            val r = try { IceTester.run(this@CallNetworkSettingsActivity, settings) } catch (e: Exception) { null }
            b.tvTest.text = r?.summary(settings.hasTurn) ?: "The test could not run on this phone."
            b.btnTest.isEnabled = true
        }
    }
}
