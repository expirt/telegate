package desu.inugram.proxy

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
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.FileLog
import org.telegram.messenger.LocaleController
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.R
import org.telegram.messenger.SharedConfig
import org.telegram.tgnet.ConnectionsManager
import org.telegram.ui.LaunchActivity
import org.telegram.utils.proxy.ProxySettings

/**
 * Lean foreground service keeping the built-in TG-WS Proxy alive while the
 * app task exists in Recents, without holding permanent wakelocks or polling
 * a hidden notification.
 */
class TgWsProxyService : Service() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var commandJob: Job? = null

    @Volatile
    private var stopInProgress = false
    private var notificationStartedAtMs: Long = 0L
    private var lastNotificationContent: String = ""

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> handleStopAction()
            ACTION_RESTART -> handleRestartAction()
            ACTION_START, null -> handleStartAction()
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        stopForTaskRemoval()
        super.onTaskRemoved(rootIntent)
    }

    private fun handleStartAction() {
        stopInProgress = false
        commandJob?.cancel()
        commandJob = null
        if (notificationStartedAtMs == 0L) {
            notificationStartedAtMs = System.currentTimeMillis()
        }

        val initialText = if (TgWsProxyBridge.getState() == TgWsProxyBridge.State.RUNNING) {
            formatRunningText(TgWsProxyBridge.getBoundPort())
        } else {
            "Starting built-in proxy..."
        }

        startForegroundCompat(buildNotification(initialText))
        lastNotificationContent = initialText

        if (TgWsProxyBridge.getState() == TgWsProxyBridge.State.STOPPED) {
            commandJob = serviceScope.launch {
                val config = TgWsProxyConfig.load(this@TgWsProxyService)
                val result = TgWsProxyBridge.ensureStarted(
                    this@TgWsProxyService,
                    config,
                    startService = false
                )
                ensureActive()
                if (stopInProgress) {
                    return@launch
                }
                if (result.ok) {
                    updateNotification(formatRunningText(result.boundPort), force = true)
                } else {
                    updateNotification("Error: ${result.error ?: "start failed"}", force = true)
                    delay(ERROR_STOP_DELAY_MS)
                    ensureActive()
                    if (!stopInProgress && TgWsProxyBridge.getState() == TgWsProxyBridge.State.STOPPED) {
                        stopForegroundAndSelf()
                    }
                }
            }
        }
    }

    private fun handleRestartAction() {
        if (stopInProgress) {
            return
        }
        startForegroundCompat(buildNotification("Restarting proxy..."))
        updateNotification("Restarting proxy...", force = true)

        commandJob?.cancel()
        commandJob = serviceScope.launch {
            val config = TgWsProxyConfig.load(this@TgWsProxyService)
            val result = if (TgWsProxyBridge.getState() == TgWsProxyBridge.State.STOPPED) {
                TgWsProxyBridge.ensureStarted(this@TgWsProxyService, config, startService = false)
            } else {
                TgWsProxyBridge.reconfigure(this@TgWsProxyService, config)
            }
            ensureActive()
            if (stopInProgress) {
                return@launch
            }
            if (result.ok) {
                syncActiveTgWsProxyIfSelected(result)
                updateNotification(formatRunningText(result.boundPort), force = true)
            } else {
                updateNotification("Error: ${result.error ?: "restart failed"}", force = true)
            }
        }
    }

    private fun handleStopAction() {
        if (stopInProgress) {
            return
        }
        stopInProgress = true
        commandJob?.cancel()

        commandJob = serviceScope.launch {
            ensureActive()
            if (!stopInProgress) {
                return@launch
            }
            disableActiveTgWsProxyCleanly()
            ensureActive()
            if (!stopInProgress) {
                return@launch
            }
            TgWsProxyBridge.stop(this@TgWsProxyService)
            ensureActive()
            if (!stopInProgress) {
                return@launch
            }
            stopForegroundAndSelf()
        }
    }

    /**
     * Stops the proxy engine when the user swipes Telegator away from Recents,
     * keeping the user's saved TG-WS config intact so reopening the app
     * reconnects seamlessly.
     */
    private fun stopForTaskRemoval() {
        if (stopInProgress) {
            return
        }
        stopInProgress = true
        commandJob?.cancel()
        try {
            TgWsProxyBridge.stop(this@TgWsProxyService)
        } catch (t: Throwable) {
            FileLog.e("TgWsProxyService: failed to stop proxy on task removal", t)
        }
        stopForegroundAndSelf()
    }

    private fun disableActiveTgWsProxyCleanly() {
        try {
            val cfg = TgWsProxyConfig.load(this)
            TgWsProxyHelper.purgeInjectedProxy(this, cfg.bindIp, TgWsProxyBridge.getBoundPort())
            ConnectionsManager.setProxySettings(false, null)
            AndroidUtilities.runOnUIThread {
                NotificationCenter.getGlobalInstance()
                    .postNotificationName(NotificationCenter.proxySettingsChanged)
            }
        } catch (t: Throwable) {
            FileLog.e("TgWsProxyService: failed to disable active proxy cleanly", t)
        }
    }

    private fun syncActiveTgWsProxyIfSelected(result: TgWsProxyBridge.StartResult) {
        try {
            val cfg = TgWsProxyConfig.load(this)
            TgWsProxyHelper.applyProxyToTelegram(this, cfg.bindIp, result.boundPort, result.secretWithPrefix)
        } catch (t: Throwable) {
            FileLog.e("TgWsProxyService: failed to sync restarted proxy", t)
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (t: Throwable) {
            FileLog.e("TgWsProxyService: startForeground failed", t)
        }
    }

    private fun stopForegroundAndSelf() {
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (t: Throwable) {
            FileLog.e(t)
        }
        stopSelf()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            // Remove legacy visible channel so the new silent channel takes effect cleanly.
            runCatching { manager?.deleteNotificationChannel("tgwsproxy_channel") }
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Built-in TG-WS Proxy",
                NotificationManager.IMPORTANCE_NONE
            ).apply {
                description = "Keeps the built-in Telegram WebSocket proxy running silently"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
            manager?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(content: String): Notification {
        val openIntent = Intent(this, LaunchActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_PROXY, true)
        }
        val openPendingIntent = PendingIntent.getActivity(
            this,
            REQ_OPEN,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val restartIntent = Intent(this, TgWsProxyService::class.java).apply {
            action = ACTION_RESTART
        }
        val restartPendingIntent = PendingIntent.getService(
            this,
            REQ_RESTART,
            restartIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, TgWsProxyService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            REQ_STOP,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val disconnectTitle = try {
            LocaleController.getString(R.string.Disable)
        } catch (_: Throwable) {
            "Disable"
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("TG-WS Proxy")
            .setContentText(content)
            .setContentIntent(openPendingIntent)
            .addAction(android.R.drawable.ic_popup_sync, "Restart", restartPendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, disconnectTitle, stopPendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setWhen(notificationStartedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis())
            .setShowWhen(false)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED)

        builder.setSmallIcon(R.drawable.notification)

        return builder.build()
    }

    private fun updateNotification(content: String, force: Boolean = false) {
        if (!force && content == lastNotificationContent) {
            return
        }
        lastNotificationContent = content
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            manager?.notify(NOTIFICATION_ID, buildNotification(content))
        } catch (t: Throwable) {
            FileLog.w("TgWsProxyService: notification update failed: ${t.message}")
        }
    }

    private fun formatRunningText(port: Int): String {
        return if (port > 0) "Running on 127.0.0.1:$port" else "Running"
    }

    override fun onDestroy() {
        stopInProgress = true
        commandJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "desu.inugram.proxy.tgws.START"
        const val ACTION_STOP = "desu.inugram.proxy.tgws.STOP"
        const val ACTION_RESTART = "desu.inugram.proxy.tgws.RESTART"
        const val EXTRA_OPEN_PROXY = "open_proxy"

        const val CHANNEL_ID = "tgwsproxy_silent_channel"
        private const val NOTIFICATION_ID = 1443

        private const val REQ_STOP = 100
        private const val REQ_OPEN = 101
        private const val REQ_RESTART = 102

        private const val ERROR_STOP_DELAY_MS = 3_000L
    }
}
