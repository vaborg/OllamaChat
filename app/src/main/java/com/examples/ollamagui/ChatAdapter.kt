package com.examples.ollamagui

import android.text.SpannableString
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.URLSpan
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
        val activity: TextView = v.findViewById(R.id.activityText)
        val content: TextView = v.findViewById(R.id.contentText)

        init {
            // Selectable first (XML), then the link movement method: links open
            // on tap and long-press selection keeps working.
            for (t in listOf(thinkBody, content)) {
                t.setTextIsSelectable(true)
                t.movementMethod = LinkMovementMethod.getInstance()
            }
        }
    }

    /** Make http(s) URLs tappable; URLSpan opens them with ACTION_VIEW. */
    private fun linkify(text: String): CharSequence {
        val ranges = WebTools.findUrls(text)
        if (ranges.isEmpty()) return text
        val sp = SpannableString(text)
        for (r in ranges) {
            sp.setSpan(
                URLSpan(text.substring(r)), r.first, r.last + 1,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        return sp
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_message, parent, false)
        return VH(v)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(h: VH, position: Int) {
        val m = items[position]

        if (m.role == "system") {
            bindSummary(h, m)
            return
        }
        // Holders are recycled: undo what bindSummary may have set.
        h.role.setOnClickListener(null)
        h.role.isClickable = false
        h.content.visibility = View.VISIBLE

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
                h.thinkBody.text = linkify(m.thinking)
            } else {
                h.thinkBody.visibility = View.GONE
            }
        } else {
            h.thinkHeader.visibility = View.GONE
            h.thinkBody.visibility = View.GONE
        }

        if (m.activity.isNotEmpty()) {
            h.activity.visibility = View.VISIBLE
            h.activity.text = m.activity
        } else {
            h.activity.visibility = View.GONE
        }

        val text = displayText(m)
        h.content.text = if (text.isEmpty() && m.streaming) "\u2026" else linkify(text)
    }

    /** A loaded GitHub summary: one tappable line, full text when expanded. */
    private fun bindSummary(h: VH, m: ChatMessage) {
        h.role.text = (if (m.expanded) "▾ " else "▸ ") +
                "📄 Summary: " + Summary.titleOf(m.content)
        h.role.setTextColor(0xFF6F42C1.toInt())
        h.role.setOnClickListener {
            val pos = h.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) {
                m.expanded = !m.expanded
                notifyItemChanged(pos)
            }
        }
        h.thinkHeader.visibility = View.GONE
        h.thinkBody.visibility = View.GONE
        h.activity.visibility = View.GONE
        if (m.expanded) {
            h.content.visibility = View.VISIBLE
            h.content.text = linkify(m.content)
        } else {
            h.content.visibility = View.GONE
        }
    }

    companion object {
        /** Content plus the image note and error lines (UI and saved file only). */
        fun displayText(m: ChatMessage): String {
            val sb = StringBuilder(m.content)
            if (m.images.isNotEmpty()) {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append("[${m.images.size} image(s) attached]")
            }
            if (m.error.isNotEmpty()) {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(m.error)
            }
            return sb.toString()
        }
    }
}
