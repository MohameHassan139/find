package com.example.myapplication.chat.ui.chat

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.myapplication.R
import com.example.myapplication.auth.TokenManager
import com.example.myapplication.chat.model.Message
import com.example.myapplication.chat.utils.DateUtils

class MessagesAdapter(private val context: Context) :
    ListAdapter<Message, MessagesAdapter.VH>(DIFF) {

    private val myUserId = TokenManager.getUserId(context)

    companion object {
        val DIFF = object : DiffUtil.ItemCallback<Message>() {
            override fun areItemsTheSame(a: Message, b: Message) = a.id == b.id
            override fun areContentsTheSame(a: Message, b: Message) = a == b
        }
    }

    fun isMine(msg: Message): Boolean {
        if (myUserId.isNotEmpty()) {
            if (!msg.senderId.isNullOrEmpty() && myUserId == msg.senderId) return true
            if (msg.senderUserId != null && msg.senderUserId != 0 && myUserId == msg.senderUserId.toString()) return true
        }
        return false
    }

    private fun isRtl(): Boolean {
        val config = context.resources.configuration
        return config.layoutDirection == View.LAYOUT_DIRECTION_RTL
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = VH(
        LayoutInflater.from(parent.context).inflate(R.layout.item_message, parent, false)
    )

    override fun submitList(list: List<Message>?) {
        submitList(list, null)
    }

    override fun submitList(list: List<Message>?, commitCallback: Runnable?) {
        val oldList = currentList.toList()
        super.submitList(list) {
            val newList = currentList
            if (oldList.isNotEmpty()) {
                for (i in 0 until newList.size) {
                    val oldNextSenderId = oldList.getOrNull(i + 1)?.senderId
                    val newNextSenderId = newList.getOrNull(i + 1)?.senderId
                    if (oldNextSenderId != newNextSenderId) {
                        notifyItemChanged(i)
                    }
                }
            }
            commitCallback?.run()
        }
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val msg = getItem(position)
        val nextMsg = if (position < itemCount - 1) getItem(position + 1) else null
        val showTail = nextMsg == null || nextMsg.senderId != msg.senderId
        holder.bind(msg, showTail)
    }

    inner class VH(view: View) : RecyclerView.ViewHolder(view) {
        private val layoutSent: View = view.findViewById(R.id.layoutSent)
        private val layoutReceived: View = view.findViewById(R.id.layoutReceived)
        private val tvSent: TextView = view.findViewById(R.id.tvMessageSent)
        private val tvReceived: TextView = view.findViewById(R.id.tvMessageReceived)
        private val tvTimeSent: TextView = view.findViewById(R.id.tvTimeSent)
        private val tvTimeReceived: TextView = view.findViewById(R.id.tvTimeReceived)
        private val ivRead: ImageView = view.findViewById(R.id.ivReadStatus)

        fun bind(msg: Message, showTail: Boolean) {
            val rtl = isRtl()
            val density = context.resources.displayMetrics.density

            val fillColorSent = ContextCompat.getColor(context, R.color.bubble_sent)
            val strokeColorSent = ContextCompat.getColor(context, R.color.bubble_stroke_sent)
            val fillColorReceived = ContextCompat.getColor(context, R.color.bubble_received)
            val strokeColorReceived = ContextCompat.getColor(context, R.color.bubble_stroke_received)

            val padTop = (5f * density).toInt()
            val padBottom = ((if (showTail) 8f else 5f) * density).toInt()

            if (isMine(msg)) {
                layoutSent.visibility = View.VISIBLE
                layoutReceived.visibility = View.GONE
                layoutSent.setPadding(layoutSent.paddingLeft, padTop, layoutSent.paddingRight, padBottom)
                tvSent.text = msg.text?.trim()
                tvTimeSent.text = DateUtils.formatMessageTime(msg.createdAt)
                val status = msg.status ?: if (msg.isRead) "read" else "sent"
                when (status) {
                    "read" -> {
                        ivRead.setImageResource(R.drawable.ic_double_check)
                        ivRead.setColorFilter(
                            ContextCompat.getColor(context, R.color.chats_chip_selected_border),
                            android.graphics.PorterDuff.Mode.SRC_IN
                        )
                    }
                    "delivered" -> {
                        ivRead.setImageResource(R.drawable.ic_double_check)
                        ivRead.setColorFilter(
                            ContextCompat.getColor(context, R.color.text_secondary),
                            android.graphics.PorterDuff.Mode.SRC_IN
                        )
                    }
                    else -> { // "sent"
                        ivRead.setImageResource(R.drawable.ic_single_check)
                        ivRead.setColorFilter(
                            ContextCompat.getColor(context, R.color.text_secondary),
                            android.graphics.PorterDuff.Mode.SRC_IN
                        )
                    }
                }

                // Sent message bubble tail: bottom-left in RTL (AR), bottom-right in LTR (EN)
                val tailOnLeft = rtl
                val drawable = BubbleDrawable(
                    fillColor = fillColorSent,
                    strokeColor = strokeColorSent,
                    strokeWidth = 1f * density,
                    cornerRadius = 16f * density,
                    tailWidth = 10f * density,
                    tailHeight = 10f * density,
                    isTailOnLeft = tailOnLeft,
                    drawTail = showTail
                )
                layoutSent.background = drawable

            } else {
                layoutSent.visibility = View.GONE
                layoutReceived.visibility = View.VISIBLE
                layoutReceived.setPadding(layoutReceived.paddingLeft, padTop, layoutReceived.paddingRight, padBottom)
                tvReceived.text = msg.text?.trim()
                tvTimeReceived.text = DateUtils.formatMessageTime(msg.createdAt)

                // Received message bubble tail: bottom-right in RTL (AR), bottom-left in LTR (EN)
                val tailOnLeft = !rtl
                val drawable = BubbleDrawable(
                    fillColor = fillColorReceived,
                    strokeColor = strokeColorReceived,
                    strokeWidth = 1f * density,
                    cornerRadius = 16f * density,
                    tailWidth = 10f * density,
                    tailHeight = 10f * density,
                    isTailOnLeft = tailOnLeft,
                    drawTail = showTail
                )
                layoutReceived.background = drawable
            }
        }
    }
}
