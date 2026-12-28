package com.rootdeck.espdroid.espdroidflash.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.rootdeck.espdroid.espdroidflash.AppContainer
import com.rootdeck.espdroid.espdroidflash.MainActivity
import com.rootdeck.espdroid.espdroidflash.R
import com.rootdeck.espdroid.espdroidflash.domain.ActiveOperationKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class EspFlashForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collectorJob: kotlinx.coroutines.Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                AppContainer.getCoordinator(applicationContext).cancelActiveSession()
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                collectorJob?.cancel()
                collectorJob = null
                stopForegroundAndRelease()
                stopSelf()
                return START_NOT_STICKY
            }
        }

        val notification = buildNotification(
            title = "Esp_Droid_Flash Active",
            content = "Preparing USB OTG session...",
            percent = null
        )
        if (!startForegroundCompat(notification)) {
            stopSelf()
            return START_NOT_STICKY
        }
        acquireWakeLock()

        val coordinator = AppContainer.getCoordinator(applicationContext)
        collectorJob?.cancel()
        collectorJob = serviceScope.launch {
            coordinator.uiState.collectLatest { state ->
                val session = state.session
                if (!session.isRunning) {
                    stopForegroundAndRelease()
                    stopSelf()
                    return@collectLatest
                }
                val title = when (session.operation) {
                    ActiveOperationKind.IDENTIFYING -> "Identifying ESP32 Target"
                    ActiveOperationKind.FLASHING -> "Flashing Firmware"
                    ActiveOperationKind.VERIFYING -> "Verifying Flash"
                    ActiveOperationKind.ERASING_ALL -> "Erasing SPI Flash"
                    ActiveOperationKind.ERASING_REGION -> "Erasing Flash Region"
                    ActiveOperationKind.NONE -> "Esp_Droid_Flash"
                }
                val progress = session.progress
                val detail = if (progress != null) {
                    "${session.flashState.name} · ${progress.overallPercent}% · ${progress.segmentName}"
                } else {
                    session.flashState.name
                }
                if (canPostNotificationUpdate()) {
                    try {
                        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                        nm?.notify(
                            NOTIFICATION_ID,
                            buildNotification(title, detail, progress?.overallPercent)
                        )
                    } catch (_: SecurityException) {
                    }
                }
            }
        }

        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        collectorJob?.cancel()
        collectorJob = null
        serviceScope.cancel()
        stopForegroundAndRelease()
        super.onDestroy()
    }

    private fun canPostNotificationUpdate(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
    }

    private fun startForegroundCompat(notification: Notification): Boolean {
        return try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
            true
        } catch (_: SecurityException) {
            releaseWakeLock()
            false
        } catch (_: IllegalStateException) {
            releaseWakeLock()
            false
        }
    }

    private fun stopForegroundAndRelease() {
        releaseWakeLock()
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: RuntimeException) {
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "EspDroidFlash::FlashSessionLock").apply {
                setReferenceCounted(false)
                acquire(MAX_WAKELOCK_MS)
            }
        } catch (_: RuntimeException) {
            wakeLock = null
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: RuntimeException) {
        }
        wakeLock = null
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.fgs_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.fgs_channel_description)
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(
        title: String,
        content: String,
        percent: Int?
    ): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            100,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cancelIntent = Intent(this, EspFlashForegroundService::class.java).apply {
            action = ACTION_CANCEL
        }
        val cancelPending = PendingIntent.getService(
            this,
            101,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(title)
            .setContentText(content)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .setProgress(100, percent ?: 0, percent == null)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.action_cancel),
                cancelPending
            )
            .build()
    }

    companion object {
        const val CHANNEL_ID = "esp_droid_flash_session"
        const val NOTIFICATION_ID = 4001
        const val ACTION_START = "com.rootdeck.espdroid.espdroidflash.action.START_FLASH_SERVICE"
        const val ACTION_CANCEL = "com.rootdeck.espdroid.espdroidflash.action.CANCEL_FLASH_SERVICE"
        const val ACTION_STOP = "com.rootdeck.espdroid.espdroidflash.action.STOP_FLASH_SERVICE"
        private const val MAX_WAKELOCK_MS = 30L * 60L * 1000L
    }
}
