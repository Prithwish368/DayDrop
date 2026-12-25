package com.example

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.Locale

/**
 * Raw SQLiteOpenHelper storage engine for ultra-low RAM footprint (Android Go Edition).
 * Enforces strict 24-hour retention on open, every write/read, and via AlarmManager cleanup.
 */
class DatabaseHelper private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DATABASE_NAME, null, DATABASE_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE_MESSAGES (
                $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COL_PACKAGE_NAME TEXT NOT NULL,
                $COL_CHAT_TITLE TEXT NOT NULL,
                $COL_SENDER TEXT NOT NULL,
                $COL_BODY TEXT NOT NULL,
                $COL_DELETED_SNAPSHOT TEXT,
                $COL_IS_REVOKED INTEGER NOT NULL DEFAULT 0,
                $COL_TIMESTAMP_MS INTEGER NOT NULL,
                $COL_NOTIF_KEY TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX idx_messages_timestamp ON $TABLE_MESSAGES ($COL_TIMESTAMP_MS DESC)"
        )
        db.execSQL(
            "CREATE INDEX idx_messages_notif_key ON $TABLE_MESSAGES ($COL_NOTIF_KEY)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS $TABLE_MESSAGES")
        onCreate(db)
    }

    /**
     * Permanently deletes every row whose timestamp is older than 24 hours.
     * Returns the number of purged rows.
     */
    @Synchronized
    fun purgeExpired(nowMs: Long = System.currentTimeMillis()): Int {
        val cutoffMs = nowMs - RETENTION_MS
        val db = writableDatabase
        return db.delete(
            TABLE_MESSAGES,
            "$COL_TIMESTAMP_MS <= ?",
            arrayOf(cutoffMs.toString())
        )
    }

    /**
     * Inserts a new message, ignores exact duplicates, or preserves the previously captured
     * message text in [COL_DELETED_SNAPSHOT] when a deletion/revocation update arrives.
     *
     * Returns true if the database changed (caller can trigger a lightweight UI refresh).
     */
    @Synchronized
    fun upsertNotificationMessage(
        packageName: String,
        chatTitle: String,
        sender: String,
        rawBody: String?,
        timestampMs: Long,
        notifKey: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val purged = purgeExpired(nowMs) > 0
        val effectiveTimestamp = if (timestampMs > 0L) timestampMs else nowMs
        if (effectiveTimestamp <= nowMs - RETENTION_MS) {
            return purged
        }

        val cleanedBody = rawBody?.trim().orEmpty()
        val safeChat = chatTitle.trim().ifEmpty { sender.trim().ifEmpty { "Unknown Chat" } }
        val safeSender = sender.trim().ifEmpty { safeChat }

        val db = writableDatabase
        if (cleanedBody.isEmpty() || isDeletionNotice(cleanedBody)) {
            val changed = handleRevocation(
                db = db,
                packageName = packageName,
                chatTitle = safeChat,
                sender = safeSender,
                incomingBody = cleanedBody,
                timestampMs = effectiveTimestamp,
                notifKey = notifKey
            )
            return purged || changed
        }

        if (isDuplicate(db, packageName, safeChat, safeSender, cleanedBody, effectiveTimestamp, notifKey)) {
            return purged
        }

        val values = ContentValues().apply {
            put(COL_PACKAGE_NAME, packageName)
            put(COL_CHAT_TITLE, safeChat)
            put(COL_SENDER, safeSender)
            put(COL_BODY, cleanedBody)
            putNull(COL_DELETED_SNAPSHOT)
            put(COL_IS_REVOKED, 0)
            put(COL_TIMESTAMP_MS, effectiveTimestamp)
            put(COL_NOTIF_KEY, notifKey)
        }
        val rowId = db.insert(TABLE_MESSAGES, null, values)
        return purged || rowId != -1L
    }

    private fun handleRevocation(
        db: SQLiteDatabase,
        packageName: String,
        chatTitle: String,
        sender: String,
        incomingBody: String,
        timestampMs: Long,
        notifKey: String
    ): Boolean {
        // 1. Prefer the most recent message with the exact same notification key.
        var target = findLatestNonRevokedByKey(db, notifKey)

        // 2. If WhatsApp changed the notification key for a deletion alert, fall back to
        //    the latest non-revoked message from the same package/chat/sender.
        if (target == null && incomingBody.isNotEmpty()) {
            target = findLatestNonRevokedByChat(db, packageName, chatTitle, sender)
        }

        val displayRevokedText = incomingBody.ifEmpty { DEFAULT_REVOKED_LABEL }

        if (target != null) {
            val snapshotToPreserve = when {
                !target.deletedSnapshot.isNullOrBlank() -> target.deletedSnapshot
                target.body.isNotBlank() && !isDeletionNotice(target.body) -> target.body
                else -> null
            }
            val values = ContentValues().apply {
                put(COL_IS_REVOKED, 1)
                put(COL_BODY, displayRevokedText)
                if (snapshotToPreserve != null) {
                    put(COL_DELETED_SNAPSHOT, snapshotToPreserve)
                }
            }
            val updated = db.update(
                TABLE_MESSAGES,
                values,
                "$COL_ID = ?",
                arrayOf(target.id.toString())
            )
            return updated > 0
        }

        // Only record an unmatched deletion notice if it explicitly said "deleted" (not empty noise).
        if (incomingBody.isNotEmpty() && isDeletionNotice(incomingBody)) {
            if (hasRecentRevokedNotice(db, notifKey, displayRevokedText)) {
                return false
            }
            val values = ContentValues().apply {
                put(COL_PACKAGE_NAME, packageName)
                put(COL_CHAT_TITLE, chatTitle)
                put(COL_SENDER, sender)
                put(COL_BODY, displayRevokedText)
                putNull(COL_DELETED_SNAPSHOT)
                put(COL_IS_REVOKED, 1)
                put(COL_TIMESTAMP_MS, timestampMs)
                put(COL_NOTIF_KEY, notifKey)
            }
            return db.insert(TABLE_MESSAGES, null, values) != -1L
        }

        return false
    }

    private fun isDuplicate(
        db: SQLiteDatabase,
        packageName: String,
        chatTitle: String,
        sender: String,
        body: String,
        timestampMs: Long,
        notifKey: String
    ): Boolean {
        // Check exact match by notif_key + sender + body within the last 2 minutes or exact timestamp.
        val windowStart = timestampMs - DUPLICATE_WINDOW_MS
        val selection = """
            ($COL_NOTIF_KEY = ? AND $COL_SENDER = ? AND $COL_BODY = ? AND $COL_IS_REVOKED = 0
                AND ($COL_TIMESTAMP_MS = ? OR $COL_TIMESTAMP_MS >= ?))
            OR
            ($COL_PACKAGE_NAME = ? AND $COL_CHAT_TITLE = ? AND $COL_SENDER = ? AND $COL_BODY = ?
                AND $COL_IS_REVOKED = 0 AND $COL_TIMESTAMP_MS = ?)
        """.trimIndent()
        val args = arrayOf(
            notifKey, sender, body, timestampMs.toString(), windowStart.toString(),
            packageName, chatTitle, sender, body, timestampMs.toString()
        )
        db.rawQuery("SELECT 1 FROM $TABLE_MESSAGES WHERE $selection LIMIT 1", args).use { cursor ->
            return cursor.moveToFirst()
        }
    }

    private fun hasRecentRevokedNotice(
        db: SQLiteDatabase,
        notifKey: String,
        body: String
    ): Boolean {
        db.rawQuery(
            "SELECT 1 FROM $TABLE_MESSAGES WHERE $COL_NOTIF_KEY = ? AND $COL_BODY = ? AND $COL_IS_REVOKED = 1 LIMIT 1",
            arrayOf(notifKey, body)
        ).use { cursor ->
            return cursor.moveToFirst()
        }
    }

    private fun findLatestNonRevokedByKey(db: SQLiteDatabase, notifKey: String): CapturedMessage? {
        db.query(
            TABLE_MESSAGES,
            ALL_COLUMNS,
            "$COL_NOTIF_KEY = ? AND $COL_IS_REVOKED = 0",
            arrayOf(notifKey),
            null,
            null,
            "$COL_TIMESTAMP_MS DESC, $COL_ID DESC",
            "1"
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.toCapturedMessage() else null
        }
    }

    private fun findLatestNonRevokedByChat(
        db: SQLiteDatabase,
        packageName: String,
        chatTitle: String,
        sender: String
    ): CapturedMessage? {
        db.query(
            TABLE_MESSAGES,
            ALL_COLUMNS,
            "$COL_PACKAGE_NAME = ? AND $COL_CHAT_TITLE = ? AND $COL_SENDER = ? AND $COL_IS_REVOKED = 0",
            arrayOf(packageName, chatTitle, sender),
            null,
            null,
            "$COL_TIMESTAMP_MS DESC, $COL_ID DESC",
            "1"
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.toCapturedMessage() else null
        }
    }

    /**
     * Purges expired entries and returns remaining messages ordered newest-first.
     */
    @Synchronized
    fun getMessages(
        filter: MessageFilter = MessageFilter.ALL,
        nowMs: Long = System.currentTimeMillis()
    ): List<CapturedMessage> {
        purgeExpired(nowMs)
        val db = readableDatabase
        val (selection, args) = when (filter) {
            MessageFilter.ALL -> null to null
            MessageFilter.WHATSAPP ->
                "$COL_PACKAGE_NAME = ?" to arrayOf(CapturedMessage.PACKAGE_WHATSAPP)
            MessageFilter.BUSINESS ->
                "$COL_PACKAGE_NAME = ?" to arrayOf(CapturedMessage.PACKAGE_WHATSAPP_BUSINESS)
            MessageFilter.REVOKED ->
                "$COL_IS_REVOKED = 1" to null
        }

        val items = ArrayList<CapturedMessage>()
        db.query(
            TABLE_MESSAGES,
            ALL_COLUMNS,
            selection,
            args,
            null,
            null,
            "$COL_TIMESTAMP_MS DESC, $COL_ID DESC",
            MAX_UI_ROWS.toString()
        ).use { cursor ->
            while (cursor.moveToNext()) {
                items.add(cursor.toCapturedMessage())
            }
        }
        return items
    }

    @Synchronized
    fun getStats(nowMs: Long = System.currentTimeMillis()): MessageStats {
        purgeExpired(nowMs)
        val db = readableDatabase
        var total = 0
        var revoked = 0
        db.rawQuery(
            "SELECT COUNT(*), COALESCE(SUM($COL_IS_REVOKED), 0) FROM $TABLE_MESSAGES",
            null
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                total = cursor.getInt(0)
                revoked = cursor.getInt(1)
            }
        }
        return MessageStats(totalCount = total, revokedCount = revoked)
    }

    @Synchronized
    fun clearAll(): Int {
        return writableDatabase.delete(TABLE_MESSAGES, null, null)
    }

    private fun Cursor.toCapturedMessage(): CapturedMessage {
        return CapturedMessage(
            id = getLong(0),
            packageName = getString(1),
            chatTitle = getString(2),
            sender = getString(3),
            body = getString(4),
            deletedSnapshot = if (isNull(5)) null else getString(5),
            isRevoked = getInt(6) == 1,
            timestampMs = getLong(7),
            notifKey = getString(8)
        )
    }

    companion object {
        const val DATABASE_NAME = "ephemeral_ping.db"
        const val DATABASE_VERSION = 1
        const val TABLE_MESSAGES = "captured_messages"

        const val COL_ID = "id"
        const val COL_PACKAGE_NAME = "package_name"
        const val COL_CHAT_TITLE = "chat_title"
        const val COL_SENDER = "sender"
        const val COL_BODY = "body"
        const val COL_DELETED_SNAPSHOT = "deleted_snapshot"
        const val COL_IS_REVOKED = "is_revoked"
        const val COL_TIMESTAMP_MS = "timestamp_ms"
        const val COL_NOTIF_KEY = "notif_key"

        /** Strict 24-hour retention period. */
        const val RETENTION_MS = 24L * 60L * 60L * 1000L

        /** Window to ignore identical notification re-posts for the same key. */
        private const val DUPLICATE_WINDOW_MS = 2L * 60L * 1000L

        /** Cap list size to protect 1 GB RAM devices from oversized cursor allocations. */
        private const val MAX_UI_ROWS = 500

        private const val DEFAULT_REVOKED_LABEL = "This message was deleted"

        private val ALL_COLUMNS = arrayOf(
            COL_ID,
            COL_PACKAGE_NAME,
            COL_CHAT_TITLE,
            COL_SENDER,
            COL_BODY,
            COL_DELETED_SNAPSHOT,
            COL_IS_REVOKED,
            COL_TIMESTAMP_MS,
            COL_NOTIF_KEY
        )

        private val REVOKED_PATTERNS = listOf(
            "this message was deleted",
            "you deleted this message",
            "message was deleted",
            "deleted this message"
        )

        fun isDeletionNotice(text: String): Boolean {
            val normalized = text.trim().lowercase(Locale.ROOT)
            return REVOKED_PATTERNS.any { normalized.contains(it) }
        }

        @Volatile
        private var instance: DatabaseHelper? = null

        fun getInstance(context: Context): DatabaseHelper {
            return instance ?: synchronized(this) {
                instance ?: DatabaseHelper(context.applicationContext).also { instance = it }
            }
        }
    }
}
