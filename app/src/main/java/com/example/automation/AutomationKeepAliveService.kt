package com.example.automation

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.data.local.SettingsStore
import com.example.domain.DispatchSettings
import com.example.scheduler.DailyScheduleManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Lightweight persistent Foreground Service (START_STICKY) that keeps Tasa Bisu's process
 * in foreground priority so Xiaomi HyperOS / MIUI and Android battery managers do NOT kill
 * the process overnight or unbind [WhatsAppAutoSendService].
 *
 * Uses a silent low-priority notification channel so it stays unobtrusive while guaranteeing
 * that the scheduled 9:00 AM WhatsApp Business dispatch executes hands-free every morning.
 */
class AutomationKeepAliveService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        _isRunningFlow.value = true
        ensureKeepAliveChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }

        val groupName = intent?.getStringExtra(EXTRA_GROUP_NAME).orEmpty()
        val timeLabel = intent?.getStringExtra(EXTRA_TIME_LABEL).orEmpty()

        // Must call startForeground immediately to satisfy Android 8+/14+ FGS timing rules
        val initialNotification = buildNotification(
            groupName = groupName.ifBlank { DispatchSettings.DEFAULT_TARGET_GROUP },
            timeLabel = timeLabel.ifBlank { "9:00 AM" },
            accessibilityConnected = WhatsAppAutoSendService.isServiceConnected(),
        )
        startForegroundCompat(initialNotification)
        _isRunningFlow.value = true

        // Refresh notification with live DataStore settings and ensure daily alarm is armed
        serviceScope.launch {
            val settings = runCatching { SettingsStore(applicationContext).getSettingsSnapshot() }
                .getOrNull() ?: return@launch

            if (!settings.scheduleEnabled || !settings.autoSendEnabled) {
                stopForegroundCompat()
                stopSelf()
                return@launch
            }

            DailyScheduleManager.scheduleNextDailyWindow(
                context = applicationContext,
                settings = settings,
                forceNextDay = false,
            )

            val updatedNotification = buildNotification(
                groupName = settings.targetGroupName,
                timeLabel = DailyScheduleManager.formatClockTime(
                    settings.exactSendHour,
                    settings.exactSendMinute,
                ),
                accessibilityConnected = WhatsAppAutoSendService.isServiceConnected(),
            )
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            runCatching { manager.notify(KEEP_ALIVE_NOTIFICATION_ID, updatedNotification) }
        }

        return START_STICKY
    }

    override fun onDestroy() {
        _isRunningFlow.value = false
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                KEEP_ALIVE_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(KEEP_ALIVE_NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun buildNotification(
        groupName: String,
        timeLabel: String,
        accessibilityConnected: Boolean,
    ): Notification {
        ensureKeepAliveChannel(this)
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            KEEP_ALIVE_REQUEST_CODE,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val statusPrefix = if (accessibilityConnected) {
            "Sesión activa · Auto-envío $timeLabel"
        } else {
            "Programado $timeLabel · Esperando Accesibilidad"
        }
        val targetHint = groupName.ifBlank { "Sin grupo asignado" }

        return NotificationCompat.Builder(this, KEEP_ALIVE_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Tasa Bisu · $statusPrefix")
            .setContentText("Grupo: $targetHint")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setContentIntent(openPending)
            .build()
    }

    companion object {
        const val KEEP_ALIVE_CHANNEL_ID = "tasa_bisu_keep_alive_channel"
        private const val KEEP_ALIVE_NOTIFICATION_ID = 8890
        private const val KEEP_ALIVE_REQUEST_CODE = 8891
        private const val ACTION_STOP = "com.example.action.STOP_KEEP_ALIVE"
        private const val EXTRA_GROUP_NAME = "extra_group_name"
        private const val EXTRA_TIME_LABEL = "extra_time_label"

        private val _isRunningFlow = MutableStateFlow(false)
        val isRunningFlow: StateFlow<Boolean> = _isRunningFlow.asStateFlow()

        fun isRunning(): Boolean = _isRunningFlow.value

        fun ensureKeepAliveChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val manager =
                    context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val channel = NotificationChannel(
                    KEEP_ALIVE_CHANNEL_ID,
                    context.getString(R.string.keep_alive_channel_name),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = context.getString(R.string.keep_alive_channel_desc)
                    setShowBadge(false)
                    enableVibration(false)
                    setSound(null, null)
                }
                manager.createNotificationChannel(channel)
            }
        }

        /**
         * Starts or updates the persistent Keep-Alive service when daily auto-send is active,
         * or stops it cleanly when disabled by the user.
         */
        fun sync(context: Context, settings: DispatchSettings) {
            val appCtx = context.applicationContext
            val shouldRun = settings.scheduleEnabled && settings.autoSendEnabled
            if (!shouldRun) {
                stop(appCtx)
                return
            }
            val intent = Intent(appCtx, AutomationKeepAliveService::class.java).apply {
                putExtra(EXTRA_GROUP_NAME, settings.targetGroupName)
                putExtra(
                    EXTRA_TIME_LABEL,
                    DailyScheduleManager.formatClockTime(
                        settings.exactSendHour,
                        settings.exactSendMinute,
                    ),
                )
            }
            runCatching {
                ContextCompat.startForegroundService(appCtx, intent)
            }
        }

        fun syncFromBackground(context: Context) {
            val appCtx = context.applicationContext
            CoroutineScope(Dispatchers.IO).launch {
                val settings = runCatching { SettingsStore(appCtx).getSettingsSnapshot() }
                    .getOrNull() ?: return@launch
                sync(appCtx, settings)
            }
        }

        fun stop(context: Context) {
            if (!_isRunningFlow.value) return
            val appCtx = context.applicationContext
            runCatching {
                appCtx.stopService(Intent(appCtx, AutomationKeepAliveService::class.java))
            }
            _isRunningFlow.value = false
        }
    }
}
