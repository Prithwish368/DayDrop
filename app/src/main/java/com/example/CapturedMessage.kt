package com.example

/**
 * Immutable row model representing a captured WhatsApp / WhatsApp Business notification.
 */
data class CapturedMessage(
    val id: Long,
    val packageName: String,
    val chatTitle: String,
    val sender: String,
    val body: String,
    val deletedSnapshot: String?,
    val isRevoked: Boolean,
    val timestampMs: Long,
    val notifKey: String
) {
    val isBusiness: Boolean
        get() = packageName == PACKAGE_WHATSAPP_BUSINESS

    /**
     * Returns the remaining retention duration formatted as "Expires in Xh Ym".
     */
    fun remainingText(nowMs: Long = System.currentTimeMillis()): String {
        val remainingMs = (timestampMs + DatabaseHelper.RETENTION_MS) - nowMs
        if (remainingMs <= 0L) return "Expired"
        val totalMinutes = remainingMs / 60_000L
        val hours = totalMinutes / 60L
        val minutes = totalMinutes % 60L
        return when {
            hours > 0L -> "Expires in ${hours}h ${minutes}m"
            minutes > 0L -> "Expires in ${minutes}m"
            else -> "Expires in <1m"
        }
    }

    /**
     * True when less than one hour remains before strict 24-hour deletion.
     */
    fun isExpiringSoon(nowMs: Long = System.currentTimeMillis()): Boolean {
        val remainingMs = (timestampMs + DatabaseHelper.RETENTION_MS) - nowMs
        return remainingMs in 1L..3_600_000L
    }

    /**
     * Primary text to copy to clipboard (prefers preserved snapshot for revoked messages).
     */
    fun copyableText(): String {
        return if (isRevoked && !deletedSnapshot.isNullOrBlank()) {
            deletedSnapshot
        } else {
            body
        }
    }

    companion object {
        const val PACKAGE_WHATSAPP = "com.whatsapp"
        const val PACKAGE_WHATSAPP_BUSINESS = "com.whatsapp.w4b"
    }
}

enum class MessageFilter {
    ALL,
    WHATSAPP,
    BUSINESS,
    REVOKED
}

data class MessageStats(
    val totalCount: Int,
    val revokedCount: Int
)
