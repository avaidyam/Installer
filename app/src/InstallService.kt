package com.example.installer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.Locale

class InstallService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null
    private var stateCollectorJob: Job? = null
    private var currentUri: Uri? = null
    private var isWatchTarget = false
    private lateinit var notificationManager: NotificationManager

    private val watchResultListener = MessageClient.OnMessageReceivedListener { event ->
        if (event.path == WearSender.PATH_INSTALL_RESULT) {
            val payload = String(event.data, Charsets.UTF_8)
            if (payload.startsWith("OK:")) {
                InstallStateStore.update(InstallState.Success(payload.removePrefix("OK:")))
            } else {
                InstallStateStore.update(InstallState.Error(payload.removePrefix("ERR:")))
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(NotificationManager::class.java)
        ensureChannel()
        InstallStateStore.update(InstallState.Idle)
        Wearable.getMessageClient(this).addListener(watchResultListener)

        stateCollectorJob = scope.launch {
            InstallStateStore.state.collectLatest { state ->
                handleStateUpdate(state)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                activeJob?.cancel()
                InstallStateStore.update(InstallState.Error("Cancelled."))
                stopForeground(STOP_FOREGROUND_DETACH)
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_SEND_TO_WATCH -> {
                val uri = getUriExtra(intent) ?: currentUri
                if (uri != null) {
                    isWatchTarget = true
                    startForegroundCompat(buildProgressNotification("Preparing transfer…", 0L, -1L, false))
                    activeJob?.cancel()
                    activeJob = scope.launch {
                        WearSender.sendApkToWatch(applicationContext, uri)
                    }
                }
                return START_NOT_STICKY
            }

            ACTION_START -> {
                val uri = getUriExtra(intent)
                if (uri == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                currentUri = uri
                isWatchTarget = false
                startForegroundCompat(buildProgressNotification("Inspecting APK…", 0L, -1L, false))

                activeJob?.cancel()
                activeJob = scope.launch {
                    try {
                        val watchApk = ApkTargetDetector.isWatchApk(applicationContext, uri)
                        isWatchTarget = watchApk
                        if (watchApk) {
                            WearSender.sendApkToWatch(applicationContext, uri)
                        } else if (packageManager.canRequestPackageInstalls()) {
                            ApkSessionInstaller.installFromUri(applicationContext, uri)
                        } else {
                            InstallStateStore.update(
                                InstallState.Error("Allow \"Install unknown apps\" in settings to install on phone.")
                            )
                        }
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        InstallStateStore.update(
                            InstallState.Error(t.message ?: "Failed to process shared APK.")
                        )
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun handleStateUpdate(state: InstallState) {
        when (state) {
            InstallState.Idle -> Unit

            is InstallState.Streaming -> {
                val notification = buildProgressNotification(
                    title = state.fileName,
                    written = state.bytesWritten,
                    total = state.totalBytes,
                    offerSendToWatch = !isWatchTarget && currentUri != null
                )
                notificationManager.notify(NOTIFICATION_ID, notification)
            }

            is InstallState.AwaitingConfirmation -> {
                val notification = buildStatusNotification(
                    title = state.fileName,
                    text = "Confirm install in system prompt",
                    ongoing = false,
                    offerSendToWatch = !isWatchTarget && currentUri != null
                )
                notificationManager.notify(NOTIFICATION_ID, notification)
                if (!isWatchTarget) {
                    stopForeground(STOP_FOREGROUND_DETACH)
                    stopSelf()
                }
            }

            is InstallState.Success -> {
                val notification = buildStatusNotification(
                    title = "Antigravity Installer",
                    text = state.message,
                    ongoing = false,
                    offerSendToWatch = false
                )
                stopForeground(STOP_FOREGROUND_DETACH)
                notificationManager.notify(NOTIFICATION_ID, notification)
                stopSelf()
            }

            is InstallState.Error -> {
                val notification = buildStatusNotification(
                    title = "Install failed",
                    text = state.message,
                    ongoing = false,
                    offerSendToWatch = !isWatchTarget && currentUri != null
                )
                stopForeground(STOP_FOREGROUND_DETACH)
                notificationManager.notify(NOTIFICATION_ID, notification)
                stopSelf()
            }
        }
    }

    private fun buildProgressNotification(
        title: String,
        written: Long,
        total: Long,
        offerSendToWatch: Boolean
    ): Notification {
        val pct = if (total > 0L) {
            ((written.toDouble() / total.toDouble()) * 100.0).toInt().coerceIn(0, 100)
        } else {
            -1
        }
        val sizeText = if (total > 0L) {
            "${formatMb(written)}   ${formatMb(total)}"
        } else if (written > 0L) {
            formatMb(written)
        } else {
            "Starting…"
        }

        if (Build.VERSION.SDK_INT >= 36) {
            val style = Notification.ProgressStyle()
                .setStyledByProgress(true)
                .setProgressSegments(
                    listOf(
                        Notification.ProgressStyle.Segment(100)
                    )
                )
            if (pct >= 0) {
                style.setProgress(pct)
            } else {
                style.setProgressIndeterminate(true)
            }

            val builder = Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title)
                .setContentText(sizeText)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setStyle(style)
                .setShortCriticalText(if (pct >= 0) "$pct%" else "…")
                .addAction(
                    Notification.Action.Builder(null, "Cancel", cancelPendingIntent()).build()
                )
            builder.extras.putBoolean("android.requestPromotedOngoing", true)

            if (offerSendToWatch) {
                builder.addAction(
                    Notification.Action.Builder(null, "Send to Watch", sendToWatchPendingIntent()).build()
                )
            }
            return builder.build()
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(sizeText)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, "Cancel", cancelPendingIntent())

        if (pct >= 0) {
            builder.setProgress(100, pct, false)
        } else {
            builder.setProgress(100, 0, true)
        }

        if (offerSendToWatch) {
            builder.addAction(0, "Send to Watch", sendToWatchPendingIntent())
        }

        return builder.build()
    }

    private fun buildStatusNotification(
        title: String,
        text: String,
        ongoing: Boolean,
        offerSendToWatch: Boolean
    ): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)

        if (offerSendToWatch) {
            builder.addAction(0, "Send to Watch", sendToWatchPendingIntent())
        }

        return builder.build()
    }

    private fun cancelPendingIntent(): PendingIntent {
        val intent = Intent(this, InstallService::class.java).apply { action = ACTION_CANCEL }
        return PendingIntent.getService(
            this,
            1,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun sendToWatchPendingIntent(): PendingIntent {
        val intent = Intent(this, InstallService::class.java).apply {
            action = ACTION_SEND_TO_WATCH
            putExtra(EXTRA_URI, currentUri)
        }
        return PendingIntent.getService(
            this,
            2,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun ensureChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "APK Installer",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows APK install and Wear OS transfer progress"
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun getUriExtra(intent: Intent): Uri? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_URI, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_URI)
        }
    }

    private fun formatMb(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 10.0) {
            String.format(Locale.US, "%.0f MB", mb)
        } else {
            String.format(Locale.US, "%.1f MB", mb)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        Wearable.getMessageClient(this).removeListener(watchResultListener)
        stateCollectorJob?.cancel()
        activeJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "installer_progress"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START = "com.example.installer.ACTION_START"
        const val ACTION_CANCEL = "com.example.installer.ACTION_CANCEL"
        const val ACTION_SEND_TO_WATCH = "com.example.installer.ACTION_SEND_TO_WATCH"
        const val EXTRA_URI = "extra_uri"
    }
}
