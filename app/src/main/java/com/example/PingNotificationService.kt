package com.example

import android.app.Notification
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.regex.Pattern

/**
 * Lightweight NotificationListenerService monitoring only WhatsApp and WhatsApp Business.
 * Runs all SQLite operations on a single background executor to keep RAM usage minimal.
 */
class PingNotificationService : NotificationListenerService() {

    private var dbExecutor: ExecutorService? = null

    override fun onCreate() {
        super.onCreate()
        dbExecutor = Executors.newSingleThreadExecutor()
        CleanupReceiver.scheduleCleanup(applicationContext)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        CleanupReceiver.scheduleCleanup(applicationContext)
        submitTask {
            val purged = DatabaseHelper.getInstance(applicationContext).purgeExpired()
            if (purged > 0) {
                notifyUiUpdated()
            }
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName ?: return
        if (pkg !in TARGET_PACKAGES) return

        val notification = sbn.notification ?: return
        if (shouldIgnoreNotification(notification)) return

        val notifKey = sbn.key?.takeIf { it.isNotBlank() }
            ?: "$pkg|${sbn.tag.orEmpty()}|${sbn.id}"
        val postTime = if (sbn.postTime > 0L) sbn.postTime else System.currentTimeMillis()
        val parsedEntries = try {
            extractEntries(notification, postTime)
        } catch (_: Throwable) {
            emptyList()
        }

        submitTask {
            val db = DatabaseHelper.getInstance(applicationContext)
            var changed = db.purgeExpired() > 0

            if (parsedEntries.isEmpty()) {
                // Empty text update on an existing key may signal a silent deletion/clear.
                changed = db.upsertNotificationMessage(
                    packageName = pkg,
                    chatTitle = "",
                    sender = "",
                    rawBody = "",
                    timestampMs = postTime,
                    notifKey = notifKey
                ) || changed
            } else {
                for (entry in parsedEntries) {
                    if (isIgnoredStatusText(entry.body)) continue
                    val didChange = db.upsertNotificationMessage(
                        packageName = pkg,
                        chatTitle = entry.chatTitle,
                        sender = entry.sender,
                        rawBody = entry.body,
                        timestampMs = entry.timestampMs,
                        notifKey = notifKey
                    )
                    if (didChange) changed = true
                }
            }

            if (changed) {
                notifyUiUpdated()
            }
        }
    }

    override fun onDestroy() {
        dbExecutor?.shutdown()
        dbExecutor = null
        super.onDestroy()
    }

    private fun submitTask(task: () -> Unit) {
        val executor = dbExecutor ?: return
        if (!executor.isShutdown) {
            executor.execute(task)
        }
    }

    private fun notifyUiUpdated() {
        val intent = Intent(ACTION_MESSAGES_UPDATED).setPackage(packageName)
        sendBroadcast(intent)
    }

    private fun shouldIgnoreNotification(notification: Notification): Boolean {
        val flags = notification.flags
        if ((flags and Notification.FLAG_GROUP_SUMMARY) != 0) return true
        if ((flags and Notification.FLAG_ONGOING_EVENT) != 0) return true

        val category = notification.category
        return category == Notification.CATEGORY_CALL ||
            category == Notification.CATEGORY_SERVICE ||
            category == Notification.CATEGORY_PROGRESS ||
            category == Notification.CATEGORY_TRANSPORT ||
            category == Notification.CATEGORY_SYSTEM
    }

    private fun extractEntries(notification: Notification, fallbackTime: Long): List<ParsedEntry> {
        val extras: Bundle = notification.extras ?: return emptyList()

        val rawTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val conversationTitle = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
            ?.toString()?.trim().orEmpty()

        // 1. Prefer MessagingStyle (used by WhatsApp & WA Business on Android 8.1+).
        val messagingStyle = NotificationCompat.MessagingStyle
            .extractMessagingStyleFromNotification(notification)
        if (messagingStyle != null && messagingStyle.messages.isNotEmpty()) {
            val chatTitle = messagingStyle.conversationTitle?.toString()?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: conversationTitle.ifEmpty { rawTitle }
            val result = ArrayList<ParsedEntry>(messagingStyle.messages.size)
            for (msg in messagingStyle.messages) {
                val text = msg.text?.toString()?.trim().orEmpty()
                val sender = msg.person?.name?.toString()?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: rawTitle.ifEmpty { chatTitle }
                val msgTime = if (msg.timestamp > 0L) msg.timestamp else fallbackTime
                result.add(
                    ParsedEntry(
                        chatTitle = chatTitle.ifEmpty { sender },
                        sender = sender.ifEmpty { chatTitle },
                        body = text,
                        timestampMs = msgTime
                    )
                )
            }
            return result
        }

        // 2. Fallback to standard extras (big text / text / inbox lines).
        val (parsedChat, parsedSender) = parseTitle(conversationTitle, rawTitle)
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()
        val normalText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim()
        val body = when {
            !normalText.isNullOrEmpty() && DatabaseHelper.isDeletionNotice(normalText) -> normalText
            !bigText.isNullOrEmpty() -> bigText
            !normalText.isNullOrEmpty() -> normalText
            else -> ""
        }

        if (body.isNotEmpty() && !isIgnoredStatusText(body)) {
            return listOf(
                ParsedEntry(
                    chatTitle = parsedChat,
                    sender = parsedSender,
                    body = body,
                    timestampMs = fallbackTime
                )
            )
        }

        val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
        if (lines != null && lines.isNotEmpty()) {
            val lastLine = lines.lastOrNull()?.toString()?.trim().orEmpty()
            if (lastLine.isNotEmpty() && !isIgnoredStatusText(lastLine)) {
                val colonIndex = lastLine.indexOf(": ")
                val lineSender = if (colonIndex > 0) lastLine.substring(0, colonIndex).trim() else parsedSender
                val lineBody = if (colonIndex > 0) lastLine.substring(colonIndex + 2).trim() else lastLine
                return listOf(
                    ParsedEntry(
                        chatTitle = parsedChat.ifEmpty { lineSender },
                        sender = lineSender,
                        body = lineBody,
                        timestampMs = fallbackTime
                    )
                )
            }
        }

        return emptyList()
    }

    private fun parseTitle(conversationTitle: String, rawTitle: String): Pair<String, String> {
        if (conversationTitle.isNotEmpty()) {
            return conversationTitle to rawTitle.ifEmpty { conversationTitle }
        }
        val atIndex = rawTitle.indexOf(" @ ")
        if (atIndex > 0) {
            val sender = rawTitle.substring(0, atIndex).trim()
            val group = rawTitle.substring(atIndex + 3).trim()
            if (group.isNotEmpty() && sender.isNotEmpty()) {
                return group to sender
            }
        }
        val colonIndex = rawTitle.indexOf(": ")
        if (colonIndex > 0) {
            val group = rawTitle.substring(0, colonIndex).trim()
            val sender = rawTitle.substring(colonIndex + 2).trim()
            if (group.isNotEmpty() && sender.isNotEmpty()) {
                return group to sender
            }
        }
        val clean = rawTitle.ifEmpty { "Unknown Chat" }
        return clean to clean
    }

    private fun isIgnoredStatusText(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        val lower = trimmed.lowercase(Locale.ROOT)
        if (IGNORED_EXACT_OR_SUBSTRINGS.any { lower.contains(it) }) return true
        return SUMMARY_COUNT_PATTERN.matcher(lower).matches()
    }

    private data class ParsedEntry(
        val chatTitle: String,
        val sender: String,
        val body: String,
        val timestampMs: Long
    )

    companion object {
        const val ACTION_MESSAGES_UPDATED = "com.example.action.MESSAGES_UPDATED"

        private val TARGET_PACKAGES = setOf(
            CapturedMessage.PACKAGE_WHATSAPP,
            CapturedMessage.PACKAGE_WHATSAPP_BUSINESS
        )

        private val IGNORED_EXACT_OR_SUBSTRINGS = listOf(
            "checking for new messages",
            "whatsapp web is currently active",
            "backup in progress",
            "backing up messages",
            "finished backup",
            "restoring messages",
            "uploading media",
            "ongoing voice call",
            "ongoing video call"
        )

        private val SUMMARY_COUNT_PATTERN = Pattern.compile(
            "^\\d+\\s+new\\s+messages?(\\s+from\\s+\\d+\\s+chats?)?$"
        )
    }
}
