package com.example

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Lightweight main screen built with standard AppCompatActivity, RecyclerView, and SwipeRefreshLayout
 * to stay fast and responsive on 1 GB RAM Android Go devices (e.g., Samsung Galaxy A2 Core).
 */
class MainActivity : AppCompatActivity() {

    private lateinit var dbExecutor: ExecutorService
    private lateinit var mainHandler: Handler
    private lateinit var adapter: MessageAdapter

    private lateinit var rootContainer: LinearLayout
    private lateinit var headerContainer: LinearLayout
    private lateinit var listenerBanner: LinearLayout
    private lateinit var listenerStatusDot: View
    private lateinit var tvListenerTitle: TextView
    private lateinit var tvListenerDesc: TextView
    private lateinit var btnNotificationSettings: TextView
    private lateinit var btnClearAll: TextView
    private lateinit var tvStats: TextView
    private lateinit var swipeRefresh: SwipeRefreshLayout
    private lateinit var recyclerMessages: RecyclerView
    private lateinit var emptyState: LinearLayout
    private lateinit var tvEmptySubtitle: TextView

    private lateinit var chipAll: TextView
    private lateinit var chipWhatsapp: TextView
    private lateinit var chipBusiness: TextView
    private lateinit var chipRevoked: TextView

    private var activeFilter: MessageFilter = MessageFilter.ALL
    private var totalSavedCount: Int = 0
    private var isReceiverRegistered: Boolean = false

    private val updatesReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            loadMessages(showSpinner = false)
        }
    }

    // Updates "Expires in Xh Ym" every 60 seconds and purges any row crossing 24h while open.
    private val expiryTickRunnable = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            adapter.updateReferenceTime(now)
            loadMessages(showSpinner = false)
            mainHandler.postDelayed(this, TICK_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        dbExecutor = Executors.newSingleThreadExecutor()
        mainHandler = Handler(Looper.getMainLooper())

        bindViews()
        applyWindowInsets()
        setupRecyclerView()
        setupActions()

        // Ensure the 30-minute background purge alarm is scheduled.
        CleanupReceiver.scheduleCleanup(this)
    }

    override fun onStart() {
        super.onStart()
        registerUpdatesReceiver()
        updateListenerBanner()
        loadMessages(showSpinner = false)
        mainHandler.removeCallbacks(expiryTickRunnable)
        mainHandler.postDelayed(expiryTickRunnable, TICK_INTERVAL_MS)
    }

    override fun onResume() {
        super.onResume()
        updateListenerBanner()
        loadMessages(showSpinner = false)
    }

    override fun onStop() {
        mainHandler.removeCallbacks(expiryTickRunnable)
        unregisterUpdatesReceiver()
        super.onStop()
    }

    override fun onDestroy() {
        dbExecutor.shutdown()
        super.onDestroy()
    }

    private fun bindViews() {
        rootContainer = findViewById(R.id.rootContainer)
        headerContainer = findViewById(R.id.headerContainer)
        listenerBanner = findViewById(R.id.listenerBanner)
        listenerStatusDot = findViewById(R.id.listenerStatusDot)
        tvListenerTitle = findViewById(R.id.tvListenerTitle)
        tvListenerDesc = findViewById(R.id.tvListenerDesc)
        btnNotificationSettings = findViewById(R.id.btnNotificationSettings)
        btnClearAll = findViewById(R.id.btnClearAll)
        tvStats = findViewById(R.id.tvStats)
        swipeRefresh = findViewById(R.id.swipeRefresh)
        recyclerMessages = findViewById(R.id.recyclerMessages)
        emptyState = findViewById(R.id.emptyState)
        tvEmptySubtitle = findViewById(R.id.tvEmptySubtitle)

        chipAll = findViewById(R.id.chipAll)
        chipWhatsapp = findViewById(R.id.chipWhatsapp)
        chipBusiness = findViewById(R.id.chipBusiness)
        chipRevoked = findViewById(R.id.chipRevoked)

        tvStats.text = getString(R.string.stats_format, 0, 0)
    }

    private fun applyWindowInsets() {
        val initialHeaderTop = headerContainer.paddingTop
        val initialListBottom = recyclerMessages.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { _, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            headerContainer.setPadding(
                headerContainer.paddingLeft,
                initialHeaderTop + systemBars.top,
                headerContainer.paddingRight,
                headerContainer.paddingBottom
            )
            recyclerMessages.setPadding(
                recyclerMessages.paddingLeft,
                recyclerMessages.paddingTop,
                recyclerMessages.paddingRight,
                initialListBottom + systemBars.bottom
            )
            insets
        }
    }

    private fun setupRecyclerView() {
        adapter = MessageAdapter(onLongClick = ::copyMessageToClipboard)
        recyclerMessages.layoutManager = LinearLayoutManager(this)
        recyclerMessages.setHasFixedSize(false)
        // Disable item animations for minimal CPU/RAM overhead on Android Go.
        recyclerMessages.itemAnimator = null
        recyclerMessages.adapter = adapter

        swipeRefresh.setColorSchemeColors(ContextCompat.getColor(this, R.color.brand_primary))
        swipeRefresh.setOnRefreshListener {
            updateListenerBanner()
            loadMessages(showSpinner = true)
        }
    }

    private fun setupActions() {
        btnNotificationSettings.setOnClickListener {
            openNotificationListenerSettings()
        }

        btnClearAll.setOnClickListener {
            if (totalSavedCount == 0) {
                Toast.makeText(this, R.string.toast_nothing_to_clear, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            AlertDialog.Builder(this)
                .setTitle(R.string.dialog_clear_title)
                .setMessage(R.string.dialog_clear_message)
                .setNegativeButton(R.string.dialog_cancel, null)
                .setPositiveButton(R.string.dialog_confirm_clear) { _, _ ->
                    clearAllMessages()
                }
                .show()
        }

        chipAll.setOnClickListener { selectFilter(MessageFilter.ALL) }
        chipWhatsapp.setOnClickListener { selectFilter(MessageFilter.WHATSAPP) }
        chipBusiness.setOnClickListener { selectFilter(MessageFilter.BUSINESS) }
        chipRevoked.setOnClickListener { selectFilter(MessageFilter.REVOKED) }
    }

    private fun selectFilter(filter: MessageFilter) {
        if (activeFilter == filter) return
        activeFilter = filter
        updateFilterChipStyles()
        loadMessages(showSpinner = false)
    }

    private fun updateFilterChipStyles() {
        styleChip(chipAll, activeFilter == MessageFilter.ALL)
        styleChip(chipWhatsapp, activeFilter == MessageFilter.WHATSAPP)
        styleChip(chipBusiness, activeFilter == MessageFilter.BUSINESS)
        styleChip(chipRevoked, activeFilter == MessageFilter.REVOKED)
    }

    private fun styleChip(chip: TextView, selected: Boolean) {
        if (selected) {
            chip.setBackgroundResource(R.drawable.bg_chip_selected)
            chip.setTextColor(ContextCompat.getColor(this, R.color.on_brand))
        } else {
            chip.setBackgroundResource(R.drawable.bg_chip_unselected)
            chip.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        }
    }

    private fun isNotificationAccessEnabled(): Boolean {
        return NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)
    }

    private fun updateListenerBanner() {
        val enabled = isNotificationAccessEnabled()
        if (enabled) {
            listenerBanner.setBackgroundResource(R.drawable.bg_banner_active)
            listenerStatusDot.setBackgroundResource(R.drawable.bg_dot_active)
            tvListenerTitle.setText(R.string.listener_active_title)
            tvListenerTitle.setTextColor(ContextCompat.getColor(this, R.color.status_active_text))
            tvListenerDesc.setText(R.string.listener_active_desc)
            btnNotificationSettings.setText(R.string.action_open_settings)
        } else {
            listenerBanner.setBackgroundResource(R.drawable.bg_banner_inactive)
            listenerStatusDot.setBackgroundResource(R.drawable.bg_dot_inactive)
            tvListenerTitle.setText(R.string.listener_inactive_title)
            tvListenerTitle.setTextColor(ContextCompat.getColor(this, R.color.status_inactive_text))
            tvListenerDesc.setText(R.string.listener_inactive_desc)
            btnNotificationSettings.setText(R.string.action_enable_access)
        }
    }

    private fun openNotificationListenerSettings() {
        try {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            } catch (_: Exception) {
                Toast.makeText(this, R.string.toast_settings_unavailable, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun loadMessages(showSpinner: Boolean) {
        if (showSpinner) {
            swipeRefresh.isRefreshing = true
        }
        val filterSnapshot = activeFilter
        val nowMs = System.currentTimeMillis()
        if (dbExecutor.isShutdown) return

        dbExecutor.execute {
            val db = DatabaseHelper.getInstance(applicationContext)
            val messages = db.getMessages(filter = filterSnapshot, nowMs = nowMs)
            val stats = db.getStats(nowMs = nowMs)
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                totalSavedCount = stats.totalCount
                tvStats.text = getString(R.string.stats_format, stats.totalCount, stats.revokedCount)
                adapter.updateReferenceTime(nowMs)
                adapter.submitList(messages)
                updateEmptyState(messages.isEmpty(), filterSnapshot)
                swipeRefresh.isRefreshing = false
            }
        }
    }

    private fun updateEmptyState(isEmpty: Boolean, filter: MessageFilter) {
        if (!isEmpty) {
            emptyState.visibility = View.GONE
            recyclerMessages.visibility = View.VISIBLE
            return
        }
        recyclerMessages.visibility = View.INVISIBLE
        emptyState.visibility = View.VISIBLE
        val subtitleRes = when {
            filter != MessageFilter.ALL -> R.string.empty_subtitle_filtered
            isNotificationAccessEnabled() -> R.string.empty_subtitle_active
            else -> R.string.empty_subtitle_inactive
        }
        tvEmptySubtitle.setText(subtitleRes)
    }

    private fun clearAllMessages() {
        if (dbExecutor.isShutdown) return
        dbExecutor.execute {
            DatabaseHelper.getInstance(applicationContext).clearAll()
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                Toast.makeText(this, R.string.toast_cleared, Toast.LENGTH_SHORT).show()
                loadMessages(showSpinner = false)
            }
        }
    }

    private fun copyMessageToClipboard(item: CapturedMessage) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = ClipData.newPlainText("EphemeralPing", item.copyableText())
        clipboard.setPrimaryClip(clip)
        Toast.makeText(this, R.string.toast_copied, Toast.LENGTH_SHORT).show()
    }

    private fun registerUpdatesReceiver() {
        if (isReceiverRegistered) return
        val filter = IntentFilter(PingNotificationService.ACTION_MESSAGES_UPDATED)
        ContextCompat.registerReceiver(
            this,
            updatesReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        isReceiverRegistered = true
    }

    private fun unregisterUpdatesReceiver() {
        if (!isReceiverRegistered) return
        try {
            unregisterReceiver(updatesReceiver)
        } catch (_: IllegalArgumentException) {
            // Receiver already detached.
        }
        isReceiverRegistered = false
    }

    private companion object {
        const val TICK_INTERVAL_MS = 60_000L
    }
}
