package com.musebridge.agent.service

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
import com.musebridge.agent.R
import com.musebridge.agent.accessibility.MuseAccessibilityService
import com.musebridge.agent.network.ConnectionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * Foreground service keeping the reverse WebSocket connection alive, rendering the
 * persistent notification with emergency-lock and disconnect actions, and driving the
 * optional floating stop pill.
 */
class BridgeForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var container: MuseBridgeAppContainer
    private lateinit var notificationManager: NotificationManager
    private lateinit var overlay: FloatingStopOverlay
    private var isObserving: Boolean = false

    override fun onCreate() {
        super.onCreate()
        container = MuseBridgeAppContainer.getInstance(this)
        notificationManager = getSystemService(NotificationManager::class.java)
        overlay = FloatingStopOverlay(this) {
            handleToggleLock()
        }
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat(buildNotification())

        if (intent?.action == ACTION_DISCONNECT) {
            container.workflowRunner.abortActive()
            container.webSocketClient.disconnect()
            overlay.hide()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        if (!isObserving) {
            isObserving = true
            observeStateChanges()
        }

        when (intent?.action) {
            ACTION_TOGGLE_LOCK -> {
                handleToggleLock()
                overlay.show(
                    isLocked = container.lockStore.isLocked(),
                    isConnected = container.webSocketClient.connectionState.value is ConnectionState.Connected,
                )
            }

            ACTION_CONNECT, ACTION_START, null -> {
                val wsUrl = intent?.getStringExtra(EXTRA_WS_URL)?.trim()
                val deviceToken = intent?.getStringExtra(EXTRA_DEVICE_TOKEN)?.trim()
                if (!wsUrl.isNullOrEmpty() && !deviceToken.isNullOrEmpty()) {
                    container.webSocketClient.connect(
                        wsUrl = wsUrl,
                        deviceId = container.deviceId,
                        deviceToken = deviceToken,
                    )
                }
                overlay.show(
                    isLocked = container.lockStore.isLocked(),
                    isConnected = container.webSocketClient.connectionState.value is ConnectionState.Connected,
                )
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        serviceScope.cancel()
        overlay.hide()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun observeStateChanges() {
        serviceScope.launch {
            combine(
                container.lockStore.isLockedFlow,
                container.webSocketClient.connectionState,
                MuseAccessibilityService.currentInstance,
            ) { isLocked, connState, serviceInstance ->
                Triple(isLocked, connState, serviceInstance != null)
            }.collect { (isLocked, connState, _) ->
                notificationManager.notify(NOTIFICATION_ID, buildNotification())
                overlay.update(
                    isLocked = isLocked,
                    isConnected = connState is ConnectionState.Connected,
                )
            }
        }

        serviceScope.launch {
            container.lockStore.isLockedFlow
                .drop(1)
                .collect {
                    container.pushDeviceState()
                }
        }

        serviceScope.launch {
            MuseAccessibilityService.currentInstance
                .drop(1)
                .collect {
                    container.pushDeviceState()
                }
        }
    }

    private fun handleToggleLock() {
        container.toggleEmergencyLock()
        notificationManager.notify(NOTIFICATION_ID, buildNotification())
        overlay.update(
            isLocked = container.lockStore.isLocked(),
            isConnected = container.webSocketClient.connectionState.value is ConnectionState.Connected,
        )
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun ensureNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_description)
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val isLocked = container.lockStore.isLocked()
        val connState = container.webSocketClient.connectionState.value
        val accessibilityEnabled = MuseAccessibilityService.currentInstance.value != null

        val (title, text) = when {
            isLocked -> "MuseBridge 已急停锁定" to "所有远程操作已暂停，点此恢复控制"
            connState is ConnectionState.Connected -> {
                val sub = if (accessibilityEnabled) "无障碍已就绪 · 可接收指令" else "等待开启无障碍服务"
                "MuseBridge 已连接" to sub
            }
            connState is ConnectionState.Connecting -> "MuseBridge 连接中…" to "正在建立网关连接"
            connState is ConnectionState.Error -> "MuseBridge 连接异常" to connState.message
            else -> "MuseBridge 未连接" to "服务待命"
        }

        val contentIntent = packageManager.getLaunchIntentForPackage(packageName)?.let { launchIntent ->
            PendingIntent.getActivity(
                this,
                REQUEST_CODE_OPEN_APP,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        val toggleLockIntent = Intent(this, BridgeForegroundService::class.java).apply {
            action = ACTION_TOGGLE_LOCK
        }
        val toggleLockPendingIntent = PendingIntent.getService(
            this,
            REQUEST_CODE_TOGGLE_LOCK,
            toggleLockIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val toggleLabel = if (isLocked) "恢复控制" else "急停锁定"

        val disconnectIntent = Intent(this, BridgeForegroundService::class.java).apply {
            action = ACTION_DISCONNECT
        }
        val disconnectPendingIntent = PendingIntent.getService(
            this,
            REQUEST_CODE_DISCONNECT,
            disconnectIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val smallIcon = if (isLocked) {
            android.R.drawable.ic_lock_lock
        } else {
            android.R.drawable.stat_notify_sync
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(smallIcon)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, toggleLabel, toggleLockPendingIntent)
            .addAction(0, "断开连接", disconnectPendingIntent)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "musebridge_connection_channel"
        const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.musebridge.agent.action.START"
        const val ACTION_CONNECT = "com.musebridge.agent.action.CONNECT"
        const val ACTION_TOGGLE_LOCK = "com.musebridge.agent.action.TOGGLE_LOCK"
        const val ACTION_DISCONNECT = "com.musebridge.agent.action.DISCONNECT"

        const val EXTRA_WS_URL = "extra_ws_url"
        const val EXTRA_DEVICE_TOKEN = "extra_device_token"

        private const val REQUEST_CODE_OPEN_APP = 2000
        private const val REQUEST_CODE_TOGGLE_LOCK = 2001
        private const val REQUEST_CODE_DISCONNECT = 2002

        fun connectIntent(context: Context, wsUrl: String, deviceToken: String): Intent =
            Intent(context, BridgeForegroundService::class.java).apply {
                action = ACTION_CONNECT
                putExtra(EXTRA_WS_URL, wsUrl)
                putExtra(EXTRA_DEVICE_TOKEN, deviceToken)
            }

        fun disconnectIntent(context: Context): Intent =
            Intent(context, BridgeForegroundService::class.java).apply {
                action = ACTION_DISCONNECT
            }
    }
}
