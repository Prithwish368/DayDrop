package com.example

import android.graphics.Typeface
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lightweight ListAdapter + DiffUtil for captured notifications.
 * Supports partial payload updates to tick "Expires in Xh Ym" without rebinding whole cards.
 */
class MessageAdapter(
    private val onLongClick: (CapturedMessage) -> Unit
) : ListAdapter<CapturedMessage, MessageAdapter.MessageViewHolder>(DiffCallback) {

    private var referenceTimeMs: Long = System.currentTimeMillis()
    private val timeFormat = SimpleDateFormat("MMM d · HH:mm", Locale.getDefault())

    fun updateReferenceTime(nowMs: Long) {
        referenceTimeMs = nowMs
        if (itemCount > 0) {
            notifyItemRangeChanged(0, itemCount, PAYLOAD_EXPIRY)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MessageViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_message, parent, false)
        return MessageViewHolder(view)
    }

    override fun onBindViewHolder(holder: MessageViewHolder, position: Int) {
        holder.bind(getItem(position), referenceTimeMs)
    }

    override fun onBindViewHolder(
        holder: MessageViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        if (payloads.contains(PAYLOAD_EXPIRY)) {
            holder.bindExpiry(getItem(position), referenceTimeMs)
        } else {
            super.onBindViewHolder(holder, position, payloads)
        }
    }

    inner class MessageViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val cardContainer: LinearLayout = itemView.findViewById(R.id.cardContainer)
        private val tvSourceBadge: TextView = itemView.findViewById(R.id.tvSourceBadge)
        private val tvChatTitle: TextView = itemView.findViewById(R.id.tvChatTitle)
        private val tvExpiry: TextView = itemView.findViewById(R.id.tvExpiry)
        private val tvSender: TextView = itemView.findViewById(R.id.tvSender)
        private val revokedBadgeRow: LinearLayout = itemView.findViewById(R.id.revokedBadgeRow)
        private val tvRevokedLabel: TextView = itemView.findViewById(R.id.tvRevokedLabel)
        private val snapshotContainer: LinearLayout = itemView.findViewById(R.id.snapshotContainer)
        private val tvDeletedSnapshot: TextView = itemView.findViewById(R.id.tvDeletedSnapshot)
        private val tvBody: TextView = itemView.findViewById(R.id.tvBody)
        private val tvTimestamp: TextView = itemView.findViewById(R.id.tvTimestamp)

        fun bind(item: CapturedMessage, nowMs: Long) {
            val ctx = itemView.context

            if (item.isRevoked) {
                cardContainer.setBackgroundResource(R.drawable.bg_card_revoked)
            } else {
                cardContainer.setBackgroundResource(R.drawable.bg_card_normal)
            }

            if (item.isBusiness) {
                tvSourceBadge.setText(R.string.badge_business)
                tvSourceBadge.setBackgroundResource(R.drawable.bg_badge_w4b)
                tvSourceBadge.setTextColor(ContextCompat.getColor(ctx, R.color.w4b_text))
            } else {
                tvSourceBadge.setText(R.string.badge_whatsapp)
                tvSourceBadge.setBackgroundResource(R.drawable.bg_badge_wa)
                tvSourceBadge.setTextColor(ContextCompat.getColor(ctx, R.color.wa_text))
            }

            tvChatTitle.text = item.chatTitle

            val showSeparateSender = item.sender.isNotBlank() &&
                !item.sender.equals(item.chatTitle, ignoreCase = true)
            if (showSeparateSender) {
                tvSender.visibility = View.VISIBLE
                tvSender.text = ctx.getString(R.string.label_sender_prefix, item.sender)
            } else {
                tvSender.visibility = View.GONE
            }

            if (item.isRevoked) {
                revokedBadgeRow.visibility = View.VISIBLE
                val hasSnapshot = !item.deletedSnapshot.isNullOrBlank()
                if (hasSnapshot) {
                    tvRevokedLabel.setText(R.string.badge_revoked_recovered)
                    snapshotContainer.visibility = View.VISIBLE
                    tvDeletedSnapshot.text = item.deletedSnapshot
                } else {
                    tvRevokedLabel.setText(R.string.badge_revoked_no_snapshot)
                    snapshotContainer.visibility = View.GONE
                }
                tvBody.text = item.body
                tvBody.setTypeface(null, Typeface.ITALIC)
                tvBody.setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
            } else {
                revokedBadgeRow.visibility = View.GONE
                snapshotContainer.visibility = View.GONE
                tvBody.text = item.body
                tvBody.setTypeface(null, Typeface.NORMAL)
                tvBody.setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
            }

            tvTimestamp.text = timeFormat.format(Date(item.timestampMs))
            bindExpiry(item, nowMs)

            cardContainer.setOnLongClickListener {
                onLongClick(item)
                true
            }
        }

        fun bindExpiry(item: CapturedMessage, nowMs: Long) {
            val ctx = itemView.context
            tvExpiry.text = item.remainingText(nowMs)
            if (item.isExpiringSoon(nowMs)) {
                tvExpiry.setBackgroundResource(R.drawable.bg_badge_expiry_soon)
                tvExpiry.setTextColor(ContextCompat.getColor(ctx, R.color.expiry_soon_text))
            } else {
                tvExpiry.setBackgroundResource(R.drawable.bg_badge_expiry)
                tvExpiry.setTextColor(ContextCompat.getColor(ctx, R.color.expiry_text))
            }
        }
    }

    private companion object {
        const val PAYLOAD_EXPIRY = "expiry_tick"

        val DiffCallback = object : DiffUtil.ItemCallback<CapturedMessage>() {
            override fun areItemsTheSame(oldItem: CapturedMessage, newItem: CapturedMessage): Boolean {
                return oldItem.id == newItem.id
            }

            override fun areContentsTheSame(oldItem: CapturedMessage, newItem: CapturedMessage): Boolean {
                return oldItem == newItem
            }
        }
    }
}
