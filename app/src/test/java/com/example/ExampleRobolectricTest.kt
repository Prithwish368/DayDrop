package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    private lateinit var context: Context
    private lateinit var db: DatabaseHelper

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = DatabaseHelper.getInstance(context)
        db.clearAll()
    }

    @Test
    fun `read app name from context`() {
        val appName = context.getString(R.string.app_name)
        assertEquals("EphemeralPing", appName)
    }

    @Test
    fun `purges messages older than 24 hours`() {
        val now = 1_700_000_000_000L
        val twentyFiveHoursAgo = now - (25L * 60L * 60L * 1000L)
        val oneHourAgo = now - (60L * 60L * 1000L)

        // Old row inserted directly to verify purgeExpired deletes it
        db.upsertNotificationMessage(
            packageName = CapturedMessage.PACKAGE_WHATSAPP,
            chatTitle = "Old Chat",
            sender = "Alex",
            rawBody = "Expired text",
            timestampMs = twentyFiveHoursAgo,
            notifKey = "k_old",
            nowMs = twentyFiveHoursAgo
        )
        db.upsertNotificationMessage(
            packageName = CapturedMessage.PACKAGE_WHATSAPP_BUSINESS,
            chatTitle = "Shop Support",
            sender = "Shop Support",
            rawBody = "Fresh text",
            timestampMs = oneHourAgo,
            notifKey = "k_fresh",
            nowMs = now
        )

        val remaining = db.getMessages(MessageFilter.ALL, nowMs = now)
        assertEquals(1, remaining.size)
        assertEquals("Fresh text", remaining.first().body)
        assertTrue(remaining.first().isBusiness)
    }

    @Test
    fun `preserves deleted snapshot when notification updates to revoked`() {
        val now = 1_700_000_000_000L
        db.upsertNotificationMessage(
            packageName = CapturedMessage.PACKAGE_WHATSAPP,
            chatTitle = "Family Group",
            sender = "Maya",
            rawBody = "Meet at 6pm near the gate",
            timestampMs = now - 60_000L,
            notifKey = "0|com.whatsapp|42|tag|100",
            nowMs = now
        )

        // Duplicate update should be ignored
        val dupChanged = db.upsertNotificationMessage(
            packageName = CapturedMessage.PACKAGE_WHATSAPP,
            chatTitle = "Family Group",
            sender = "Maya",
            rawBody = "Meet at 6pm near the gate",
            timestampMs = now - 55_000L,
            notifKey = "0|com.whatsapp|42|tag|100",
            nowMs = now
        )
        assertFalse(dupChanged)

        // Revoked update arrives
        val revokedChanged = db.upsertNotificationMessage(
            packageName = CapturedMessage.PACKAGE_WHATSAPP,
            chatTitle = "Family Group",
            sender = "Maya",
            rawBody = "This message was deleted",
            timestampMs = now,
            notifKey = "0|com.whatsapp|42|tag|100",
            nowMs = now
        )
        assertTrue(revokedChanged)

        val revoked = db.getMessages(MessageFilter.REVOKED, nowMs = now)
        assertEquals(1, revoked.size)
        assertTrue(revoked.first().isRevoked)
        assertEquals("Meet at 6pm near the gate", revoked.first().deletedSnapshot)
        assertEquals("This message was deleted", revoked.first().body)
    }

    @Test
    fun `formats remaining retention time accurately`() {
        val now = 1_700_000_000_000L
        val msg = CapturedMessage(
            id = 1L,
            packageName = CapturedMessage.PACKAGE_WHATSAPP,
            chatTitle = "Chat",
            sender = "Sender",
            body = "Hi",
            deletedSnapshot = null,
            isRevoked = false,
            timestampMs = now - ((2L * 60L + 15L) * 60L * 1000L),
            notifKey = "k"
        )
        assertEquals("Expires in 21h 45m", msg.remainingText(now))
    }
}
