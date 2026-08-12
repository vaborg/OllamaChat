package com.examples.ollamagui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

class ChatAdapter(private val items: List<ChatMessage>) :
    RecyclerView.Adapter<ChatAdapter.VH>() {

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val role: TextView = v.findViewById(R.id.roleLabel)
        val thinkHeader: TextView = v.findViewById(R.id.thinkHeader)
        val thinkBody: TextView = v.findViewById(R.id.thinkBody)
        val content: TextView = v.findViewById(R.id.contentText)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_message, parent, false)
        return VH(v)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(h: VH, position: Int) {
        val m = items[position]

        if (m.role == "user") {
            h.role.text = "You"
            h.role.setTextColor(0xFF1A7F37.toInt())
        } else {
            h.role.text = "Assistant"
            h.role.setTextColor(0xFF0D6EFD.toInt())
        }

        if (m.thinking.isNotEmpty()) {
            h.thinkHeader.visibility = View.VISIBLE
            h.thinkHeader.text = if (m.expanded) "\u25BE thinking" else "\u25B8 thinking"
            h.thinkHeader.setOnClickListener {
                val pos = h.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    m.expanded = !m.expanded
                    notifyItemChanged(pos)
                }
            }
            if (m.expanded) {
                h.thinkBody.visibility = View.VISIBLE
                h.thinkBody.text = m.thinking
            } else {
                h.thinkBody.visibility = View.GONE
            }
        } else {
            h.thinkHeader.visibility = View.GONE
            h.thinkBody.visibility = View.GONE
        }

        h.content.text = if (m.content.isEmpty() && m.streaming) "\u2026" else m.content
    }
}
