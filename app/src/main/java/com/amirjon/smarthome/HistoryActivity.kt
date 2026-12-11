package com.amirjon.smarthome

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.amirjon.smarthome.databinding.ActivityHistoryBinding
import com.amirjon.smarthome.databinding.ItemHistoryBinding
import java.text.DateFormat
import java.util.Date

/** Past conversations: tap one to continue it, or delete it. */
class HistoryActivity : AppCompatActivity() {

    private lateinit var b: ActivityHistoryBinding
    private lateinit var store: ConversationStore
    private var items: List<Conversation> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityHistoryBinding.inflate(layoutInflater)
        setContentView(b.root)
        store = (application as SmartHomeApp).conversations
        b.btnBack.setOnClickListener { finish() }
        b.rvHistory.layoutManager = LinearLayoutManager(this)
        b.rvHistory.adapter = Adapter()
        reload()
    }

    private fun reload() {
        items = store.list().filter { it.messages.isNotEmpty() }
        b.tvEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        b.rvHistory.adapter?.notifyDataSetChanged()
    }

    private inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {
        inner class VH(val v: ItemHistoryBinding) : RecyclerView.ViewHolder(v.root)

        override fun getItemCount() = items.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(ItemHistoryBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(h: VH, position: Int) {
            val c = items[position]
            h.v.tvTitle.text = c.title.ifBlank { "Conversation" }
            h.v.tvMeta.text = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(c.updatedAt)) +
                "  •  ${c.messages.count { it.role == "user" }} messages"
            h.v.root.setOnClickListener {
                store.resume(c.id)
                finish() // the main screen reloads the resumed conversation in onResume
            }
            h.v.btnDelete.setOnClickListener {
                store.delete(c.id)
                reload()
            }
        }
    }
}
