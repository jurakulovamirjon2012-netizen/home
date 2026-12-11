package com.amirjon.smarthome

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.amirjon.callcore.AppRole
import com.amirjon.callcore.CallController
import com.amirjon.callcore.FirebaseGate
import com.amirjon.callcore.IdFormat
import com.amirjon.callcore.SignalingClient
import com.amirjon.callcore.SignalingListenerService
import com.amirjon.callcore.UniqueIdManager
import com.amirjon.callcore.ui.CallNetworkSettingsActivity
import com.amirjon.callcore.ui.CallUi
import com.amirjon.smarthome.databinding.ActivityContactsBinding
import com.amirjon.smarthome.databinding.DialogContactBinding
import com.amirjon.smarthome.databinding.ItemContactBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch

/**
 * Main App phonebook: this phone's own number (for Receivers to call back), saved receivers with
 * custom names, tap-to-call, long-press to edit/delete, and "call <name>" by voice or text.
 */
class ContactsActivity : AppCompatActivity() {
    private lateinit var b: ActivityContactsBinding
    private lateinit var repo: MainAppContactsRepository
    private val adapter = ContactsAdapter()
    private var voice: VoiceInput? = null
    private var pendingCall: CallContact? = null
    private val presence = HashMap<String, Boolean>()
    private val presenceRegs = ArrayList<SignalingClient.Registration>()

    private val permissions = CallUi.registerPermissionLauncher(this) { _ ->
        val c = pendingCall; pendingCall = null
        if (c != null) {
            if (CallUi.hasMic(this)) call(c) else toast("Allow the microphone to make calls.")
        }
        SignalingListenerService.sync(this)
    }

    private val voicePermission = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) listen() else toast("Allow the microphone to dial by voice.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityContactsBinding.inflate(layoutInflater)
        setContentView(b.root)
        repo = MainAppContactsRepository(this)

        b.rvContacts.layoutManager = LinearLayoutManager(this)
        b.rvContacts.adapter = adapter
        b.btnBack.setOnClickListener { finish() }
        b.btnNetwork.setOnClickListener { startActivity(Intent(this, CallNetworkSettingsActivity::class.java)) }
        b.fabAdd.setOnClickListener { edit(null) }
        b.btnVoice.setOnClickListener { listen() }
        b.btnCopy.setOnClickListener { copyNumber() }
        b.btnShare.setOnClickListener { shareNumber() }
        b.rvContacts.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) { if (dy > 6) b.fabAdd.shrink() else if (dy < -6) b.fabAdd.extend() }
        })
        b.etQuery.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) {}
            override fun afterTextChanged(s: Editable?) { refresh() }
        })
        b.etQuery.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_GO) { dialText(b.etQuery.text.toString()); true } else false
        }

        val missing = CallUi.missingPermissions(this)
        if (missing.isNotEmpty()) permissions.launch(missing)
        loadMyNumber()
    }

    override fun onResume() {
        super.onResume()
        refresh()
        b.tvBanner.visibility = View.GONE
        when {
            !FirebaseGate.isConfigured(this) -> banner("Internet calling is off in this build: add google-services.json (see README) and rebuild.")
            CallUi.fullScreenSettingsIntent(this) != null -> banner("Allow full-screen calls so incoming calls can ring on the lock screen. Tap to open settings.") {
                CallUi.fullScreenSettingsIntent(this)?.let { startActivity(it) }
            }
            !CallUi.isIgnoringBatteryOptimizations(this) -> banner("Tip: allow background use so calls from receivers always reach this phone. Tap to allow.") {
                try { startActivity(CallUi.batteryOptimizationIntent(this)) } catch (_: Exception) {}
            }
        }
    }

    override fun onDestroy() {
        voice?.stop()
        presenceRegs.forEach { it.remove() }
        super.onDestroy()
    }

    private fun banner(text: String, action: (() -> Unit)? = null) {
        b.tvBanner.text = text
        b.tvBanner.visibility = View.VISIBLE
        b.tvBanner.setOnClickListener { action?.invoke() }
    }

    // ------------------------------------------------------------------ my number

    private fun loadMyNumber() {
        val ids = UniqueIdManager(this, AppRole.MAIN)
        ids.currentId?.let { showMyNumber(it) }
        if (!FirebaseGate.isConfigured(this)) { b.tvOnline.text = "Not set up"; return }
        lifecycleScope.launch {
            when (val r = ids.ensureId()) {
                is UniqueIdManager.Result.Ready -> {
                    showMyNumber(r.id)
                    CallController.connect(r.id)
                    b.tvOnline.text = "● Online"
                    watchPresence()
                }
                is UniqueIdManager.Result.Failed -> { b.tvOnline.text = "Offline"; if (ids.currentId == null) b.tvMyHint.text = r.reason }
            }
        }
    }

    private fun showMyNumber(id: String) { b.tvMyNumber.text = IdFormat.pretty(id) }

    private fun copyNumber() {
        val id = UniqueIdManager(this, AppRole.MAIN).currentId ?: return toast("Your number is not ready yet.")
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Main App number", id))
        toast("Copied $id")
    }

    private fun shareNumber() {
        val id = UniqueIdManager(this, AppRole.MAIN).currentId ?: return toast("Your number is not ready yet.")
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, "My SmartHome Main App number: $id\nEnter it in the Receiver App as the paired Main App."), "Share number"))
    }

    // ------------------------------------------------------------------ list

    private fun refresh() {
        val q = b.etQuery.text.toString()
        val all = repo.all()
        val shown = if (q.isBlank() || ContactMatcher.isCallCommand(q)) all
        else all.filter { ContactMatcher.norm(it.name).contains(ContactMatcher.norm(q)) || it.number.contains(IdFormat.normalize(q).ifEmpty { "\u0000" }) }
        adapter.submit(shown)
        b.emptyState.visibility = if (all.isEmpty()) View.VISIBLE else View.GONE
        watchPresence()
    }

    private fun watchPresence() {
        val sig = CallController.signalingClient() ?: return
        presenceRegs.forEach { it.remove() }; presenceRegs.clear()
        repo.all().forEach { c ->
            presenceRegs += sig.observePresence(c.number) { online ->
                if (presence[c.number] != online) { presence[c.number] = online; adapter.notifyDataSetChanged() }
            }
        }
    }

    // ------------------------------------------------------------------ dialing

    private fun dialText(text: String) {
        if (text.isBlank()) return
        val m = repo.resolve(text) ?: return toast("No receiver matches \"${ContactMatcher.stripCommand(text)}\".")
        if (m.ambiguous.size > 1) {
            MaterialAlertDialogBuilder(this).setTitle("Which one?")
                .setItems(m.ambiguous.map { it.name }.toTypedArray()) { _, i -> call(m.ambiguous[i]) }.show()
            return
        }
        b.etQuery.setText("")
        call(m.contact)
    }

    private fun call(c: CallContact) {
        val missing = CallUi.missingPermissions(this)
        if (!CallUi.hasMic(this)) { pendingCall = c; permissions.launch(missing); return }
        CallUi.startCall(this, c.number, c.name)?.let { toast(it) }
    }

    private fun listen() {
        if (!CallUi.hasMic(this)) { voicePermission.launch(android.Manifest.permission.RECORD_AUDIO); return }
        voice?.stop()
        val v = VoiceInput(this, object : VoiceInput.Callback {
            override fun onLevel(level: Float) { b.btnVoice.scaleX = 1f + level * 0.25f; b.btnVoice.scaleY = b.btnVoice.scaleX }
            override fun onPartial(text: String) { b.etQuery.setText(text) }
            override fun onFinal(text: String) { resetVoiceButton(); b.etQuery.setText(text); dialText(text) }
            override fun onFail(code: Int) { resetVoiceButton(); toast("Didn't catch that. Say \"call\" and a saved name.") }
        })
        voice = v
        if (!v.available()) return toast("Speech recognition is not available on this phone.")
        b.etQuery.hint = "Listening… say \"call Friend\""
        v.start(java.util.Locale.getDefault().toLanguageTag())
    }

    private fun resetVoiceButton() {
        b.btnVoice.scaleX = 1f; b.btnVoice.scaleY = 1f
        b.etQuery.hint = "Search, or type \"call Friend\""
    }

    // ------------------------------------------------------------------ add / edit

    private fun edit(existing: CallContact?) {
        val d = DialogContactBinding.inflate(layoutInflater)
        existing?.let { d.etName.setText(it.name); d.etNumber.setText(it.number) }
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(if (existing == null) "Add receiver" else "Edit receiver")
            .setView(d.root)
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
        if (existing != null) builder.setNeutralButton("Delete") { _, _ -> confirmDelete(existing) }
        val dlg = builder.create()
        dlg.setOnShowListener {
            dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                d.tilName.error = null; d.tilNumber.error = null
                when (val r = repo.save(d.etName.text.toString(), d.etNumber.text.toString(), existing?.id)) {
                    is MainAppContactsRepository.SaveResult.Ok -> { dlg.dismiss(); refresh(); verifyExists(r.contact) }
                    is MainAppContactsRepository.SaveResult.Invalid ->
                        if (r.reason.contains("digit") || r.reason.contains("saved as")) d.tilNumber.error = r.reason else d.tilName.error = r.reason
                }
            }
        }
        dlg.show()
    }

    /** Warns (but keeps the contact) when the number was never registered by a Receiver App. */
    private fun verifyExists(c: CallContact) {
        val sig = CallController.signalingClient() ?: return
        lifecycleScope.launch {
            if (sig.numberExists(c.number) == false)
                toast("Saved. Note: ${IdFormat.pretty(c.number)} is not registered yet — check the number on the Receiver.")
        }
    }

    private fun confirmDelete(c: CallContact) {
        MaterialAlertDialogBuilder(this).setTitle("Delete ${c.name}?")
            .setMessage("${c.name} will no longer be able to call this phone.")
            .setPositiveButton("Delete") { _, _ -> repo.delete(c.id); refresh() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private inner class ContactsAdapter : RecyclerView.Adapter<ContactsAdapter.VH>() {
        private var items: List<CallContact> = emptyList()
        fun submit(list: List<CallContact>) { items = list; notifyDataSetChanged() }
        inner class VH(val v: ItemContactBinding) : RecyclerView.ViewHolder(v.root)
        override fun onCreateViewHolder(p: ViewGroup, t: Int) = VH(ItemContactBinding.inflate(LayoutInflater.from(p.context), p, false))
        override fun getItemCount() = items.size
        override fun onBindViewHolder(h: VH, i: Int) {
            val c = items[i]
            h.v.tvName.text = c.name
            h.v.tvNumber.text = IdFormat.pretty(c.number) + if (presence[c.number] == true) "  ·  online" else ""
            h.v.tvInitials.text = c.name.split(Regex("\\s+")).filter { it.isNotEmpty() }.take(2).joinToString("") { it.take(1).uppercase() }
            h.v.dot.setBackgroundResource(if (presence[c.number] == true) com.amirjon.callcore.R.drawable.cc_dot_online else com.amirjon.callcore.R.drawable.cc_dot_offline)
            h.v.btnCall.setOnClickListener { call(c) }
            h.v.card.setOnClickListener { call(c) }
            h.v.card.setOnLongClickListener { edit(c); true }
        }
    }
}
