package com.amirjon.smarthome

import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.recyclerview.widget.RecyclerView
import com.amirjon.smarthome.databinding.ItemMessageBinding

/** Chat bubbles: user (right), assistant (left), tool actions (green, small) and errors (red). */
class ChatAdapter : RecyclerView.Adapter<ChatAdapter.VH>() {

    private val items = ArrayList<ChatMessage>()

    class VH(val b: ItemMessageBinding) : RecyclerView.ViewHolder(b.root)

    fun setAll(list: List<ChatMessage>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    fun add(m: ChatMessage): Int {
        items.add(m)
        notifyItemInserted(items.size - 1)
        return items.size - 1
    }

    fun replace(index: Int, m: ChatMessage) {
        if (index in items.indices) {
            items[index] = m
            notifyItemChanged(index)
        }
    }

    fun lastIndex() = items.size - 1

    override fun getItemCount() = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(ItemMessageBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(h: VH, position: Int) {
        val m = items[position]
        val b = h.b
        val maxW = (b.root.resources.displayMetrics.widthPixels * 0.82f).toInt()
        b.tvText.maxWidth = maxW
        val lp = b.bubble.layoutParams as FrameLayout.LayoutParams
        b.tvText.text = when (m.role) {
            "tool_run" -> "\u27F3  " + m.text
            "tool_ok" -> "\u2713  " + m.text
            "tool_fail" -> "\u26A0  " + m.text
            else -> m.text
        }
        lp.gravity = if (m.role == "user") Gravity.END else Gravity.START
        when (m.role) {
            "user" -> { b.bubble.setBackgroundResource(R.drawable.bg_bubble_user); b.tvText.textSize = 15f; b.tvText.setTextColor(0xFFFFFFFF.toInt()) }
            "tool_run" -> { b.bubble.setBackgroundResource(R.drawable.bg_bubble_run); b.tvText.textSize = 12.5f; b.tvText.setTextColor(0xFFBFEFFF.toInt()) }
            "tool_ok", "tool" -> { b.bubble.setBackgroundResource(R.drawable.bg_bubble_tool); b.tvText.textSize = 12.5f; b.tvText.setTextColor(0xFFB8F5DC.toInt()) }
            "tool_fail" -> { b.bubble.setBackgroundResource(R.drawable.bg_bubble_warn); b.tvText.textSize = 12.5f; b.tvText.setTextColor(0xFFFFE3A3.toInt()) }
            "error" -> { b.bubble.setBackgroundResource(R.drawable.bg_bubble_error); b.tvText.textSize = 13f; b.tvText.setTextColor(0xFFFFC2CC.toInt()) }
            else -> { b.bubble.setBackgroundResource(R.drawable.bg_bubble_ai); b.tvText.textSize = 15f; b.tvText.setTextColor(0xFFFFFFFF.toInt()) }
        }
        b.bubble.layoutParams = lp
        if (m.sources.isNotEmpty()) {
            b.tvSources.visibility = View.VISIBLE
            b.tvSources.text = "Sources: " + m.sources.take(3).joinToString(", ") { host(it) }
        } else {
            b.tvSources.visibility = View.GONE
        }
    }

    private fun host(url: String): String = try { java.net.URI(url).host?.removePrefix("www.") ?: url } catch (_: Exception) { url }
}
