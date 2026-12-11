package com.amirjon.smarthome

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.amirjon.smarthome.databinding.ActivityMemoryBinding
import com.amirjon.smarthome.databinding.ItemMemoryBinding

/** What Ultron remembers: the built-in facts (fixed), and your saved memories (add, delete, wipe). */
class MemoryActivity : AppCompatActivity() {

    private lateinit var b: ActivityMemoryBinding
    private lateinit var store: MemoryStore
    private var items: List<MemoryList.Item> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMemoryBinding.inflate(layoutInflater)
        setContentView(b.root)
        store = (application as SmartHomeApp).memory

        b.tvBuiltIn.text = "Built in (cannot be deleted):\n" + Identity.builtIn.joinToString("\n") { "• $it" }
        b.btnBack.setOnClickListener { finish() }
        b.rvMemory.layoutManager = LinearLayoutManager(this)
        b.rvMemory.adapter = Adapter()
        b.btnAddFact.setOnClickListener { addFact() }
        b.etFact.setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_DONE) { addFact(); true } else false }
        b.btnWipe.setOnClickListener {
            if (items.isEmpty()) return@setOnClickListener
            AlertDialog.Builder(this)
                .setTitle("Delete all memories?")
                .setMessage("Ultron will forget everything you asked it to remember. Its name and yours stay.")
                .setPositiveButton("Delete") { _, _ -> store.clear(); reload() }
                .setNegativeButton("Cancel", null)
                .show()
        }
        reload()
    }

    private fun addFact() {
        val t = b.etFact.text.toString().trim()
        if (t.isEmpty()) return
        val msg = when (val r = store.add(t)) {
            is MemoryList.AddResult.Added -> { b.etFact.setText(""); "Saved" }
            is MemoryList.AddResult.Updated -> { b.etFact.setText(""); "Updated" }
            is MemoryList.AddResult.Duplicate -> "Already remembered"
            MemoryList.AddResult.Full -> "Memory is full. Delete something first."
            is MemoryList.AddResult.Rejected -> r.reason
        }
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        reload()
    }

    private fun reload() {
        items = store.all()
        b.tvEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        b.rvMemory.adapter?.notifyDataSetChanged()
    }

    private inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {
        inner class VH(val v: ItemMemoryBinding) : RecyclerView.ViewHolder(v.root)

        override fun getItemCount() = items.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(ItemMemoryBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(h: VH, position: Int) {
            val m = items[position]
            h.v.tvFact.text = m.text
            h.v.btnDelete.setOnClickListener { store.remove(m.id); reload() }
        }
    }
}
