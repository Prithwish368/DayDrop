package com.example

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import java.util.concurrent.Executors

/**
 * Runs a lightweight 30-minute inexact AlarmManager sweep to permanently delete messages
 * older than 24 hours, and reschedules itself after device reboot.
 */
class CleanupReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val isAllowedAction = action == ACTION_CLEANUP_EXPIRED ||
            action == Intent.ACTION_BOOT_COMPLETED
        if (!isAllowedAction) return

        val appContext = context.applicationContext
        scheduleCleanup(appContext)

        val pendingResult = goAsync()
        val executor = Executors.newSingleThreadExecutor()
        executor.execute {
            try {
                val purged = DatabaseHelper.getInstance(appContext).purgeExpired()
                if (purged > 0) {
                    appContext.sendBroadcast(
                        Intent(PingNotificationService.ACTION_MESSAGES_UPDATED)
                            .setPackage(appContext.packageName)
                    )
                }
            } finally {
                pendingResult.finish()
                executor.shutdown()
            }
        }
    }

    companion object {
        const val ACTION_CLEANUP_EXPIRED = "com.example.action.CLEANUP_EXPIRED"
        private const val REQUEST_CODE_CLEANUP = 2401

        /**
         * Schedules a battery-friendly non-waking repeating sweep every 30 minutes.
         * Uses setInexactRepeating so no SCHEDULE_EXACT_ALARM permission is required.
         */
        fun scheduleCleanup(context: Context) {
            val appContext = context.applicationContext
            val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
                ?: return
            val intent = Intent(appContext, CleanupReceiver::class.java).apply {
                action = ACTION_CLEANUP_EXPIRED
            }
            val pendingIntent = PendingIntent.getBroadcast(
                appContext,
                REQUEST_CODE_CLEANUP,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val triggerAt = SystemClock.elapsedRealtime() + AlarmManager.INTERVAL_HALF_HOUR
            alarmManager.setInexactRepeating(
                AlarmManager.ELAPSED_REALTIME,
                triggerAt,
                AlarmManager.INTERVAL_HALF_HOUR,
                pendingIntent
            )
        }
    }
}
