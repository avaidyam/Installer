package com.example.installer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.IBinder
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CancellationException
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
    private var currentFileName: String = "app.apk"
    private var isWatchTarget = false
    private var watchAvailable = false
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
        notificationManager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "APK Installer", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Shows APK install and Wear OS transfer progress"
            }
        )
        InstallStateStore.update(InstallState.Idle)
        Wearable.getMessageClient(this).addListener(watchResultListener)

        stateCollectorJob = scope.launch {
            InstallStateStore.state.collectLatest { handleStateUpdate(it) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                activeJob?.cancel()
                InstallStateStore.update(InstallState.Error("Cancelled."))
                stopForeground(STOP_FOREGROUND_DETACH)
                stopSelf()
            }

            ACTION_SEND_TO_WATCH -> {
                val uri = intent.getParcelableExtra(EXTRA_URI, Uri::class.java) ?: currentUri ?: return START_NOT_STICKY
                currentUri = uri
                currentFileName = queryFileName(uri)
                isWatchTarget = true
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification(
                        title = "Preparing transfer…",
                        text = null,
                        chip = "Starting",
                        progress = -1,
                        ongoing = true,
                        showCancel = true,
                        offerSendToWatch = false,
                        doneIcon = false
                    ),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
                activeJob?.cancel()
                activeJob = scope.launch {
                    try {
                        WearSender.sendApkToWatch(applicationContext, uri)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        InstallStateStore.update(InstallState.Error(t.message ?: "Failed to send APK to watch."))
                    }
                }
            }

            ACTION_START -> {
                val uri = intent.getParcelableExtra(EXTRA_URI, Uri::class.java) ?: run {
                    stopSelf()
                    return START_NOT_STICKY
                }
                currentUri = uri
                currentFileName = queryFileName(uri)
                isWatchTarget = false
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification(
                        title = "Inspecting $currentFileName…",
                        text = null,
                        chip = "Starting",
                        progress = -1,
                        ongoing = true,
                        showCancel = true,
                        offerSendToWatch = false,
                        doneIcon = false
                    ),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
                activeJob?.cancel()
                activeJob = scope.launch {
                    try {
                        val watchApk = ApkTargetDetector.isWatchApk(applicationContext, uri)
                        watchAvailable = WearSender.isWatchConnected(applicationContext)
                        isWatchTarget = watchApk
                        if (watchApk) {
                            if (watchAvailable) {
                                WearSender.sendApkToWatch(applicationContext, uri)
                            } else {
                                InstallStateStore.update(
                                    InstallState.Error("Watch not connected or companion app not installed")
                                )
                            }
                        } else if (packageManager.canRequestPackageInstalls()) {
                            ApkSessionInstaller.installFromUri(applicationContext, uri)
                        } else {
                            InstallStateStore.update(
                                InstallState.Error("Allow \"Install unknown apps\" in settings to install on phone.")
                            )
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        InstallStateStore.update(InstallState.Error(t.message ?: "Failed to process shared APK."))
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
                val title = if (isWatchTarget) state.fileName else "Transferring $currentFileName to this device…"
                notificationManager.notify(
                    NOTIFICATION_ID,
                    buildProgressNotification(
                        title = title,
                        written = state.bytesWritten,
                        total = state.totalBytes,
                        offerSendToWatch = !isWatchTarget && watchAvailable && currentUri != null
                    )
                )
            }

            is InstallState.AwaitingConfirmation -> {
                val title = if (isWatchTarget) {
                    "Waiting for $currentFileName to finish installing on ${WearSender.lastWatchName}…"
                } else {
                    "Waiting for $currentFileName to finish installing on this device…"
                }
                notificationManager.notify(
                    NOTIFICATION_ID,
                    buildNotification(
                        title = title,
                        text = null,
                        chip = "Waiting",
                        progress = -1,
                        ongoing = true,
                        showCancel = !isWatchTarget,
                        offerSendToWatch = !isWatchTarget && watchAvailable && currentUri != null,
                        doneIcon = false
                    )
                )
                if (!isWatchTarget) {
                    stopForeground(STOP_FOREGROUND_DETACH)
                    stopSelf()
                }
            }

            is InstallState.Success -> {
                stopForeground(STOP_FOREGROUND_DETACH)
                val title = if (isWatchTarget) {
                    "$currentFileName installed on ${WearSender.lastWatchName}"
                } else {
                    "$currentFileName installed on this device"
                }
                notificationManager.notify(
                    NOTIFICATION_ID,
                    buildNotification(
                        title = title,
                        text = null,
                        chip = "Installed",
                        progress = 100,
                        ongoing = true,
                        showCancel = false,
                        offerSendToWatch = false,
                        doneIcon = true,
                        timeoutMs = 10_000L
                    )
                )
                stopSelf()
            }

            is InstallState.Error -> {
                stopForeground(STOP_FOREGROUND_DETACH)
                val title = if (isWatchTarget) {
                    "Failed to install $currentFileName on ${WearSender.lastWatchName}"
                } else {
                    "Failed to install $currentFileName on this device"
                }
                notificationManager.notify(
                    NOTIFICATION_ID,
                    buildNotification(
                        title = title,
                        text = state.message,
                        chip = "Failed",
                        progress = 0,
                        ongoing = true,
                        showCancel = false,
                        offerSendToWatch = !isWatchTarget && currentUri != null,
                        doneIcon = true
                    )
                )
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
        val pct = if (total > 0L) ((written.toDouble() / total.toDouble()) * 100.0).toInt().coerceIn(0, 100) else -1
        val sizeText = when {
            total > 0L -> "${formatMb(written)} / ${formatMb(total)}"
            written > 0L -> formatMb(written)
            else -> "Starting…"
        }
        return buildNotification(
            title = title,
            text = sizeText,
            chip = if (pct >= 0) "$pct%" else "…",
            progress = pct,
            ongoing = true,
            showCancel = true,
            offerSendToWatch = offerSendToWatch,
            doneIcon = false
        )
    }

    private fun buildNotification(
        title: String,
        text: String?,
        chip: String,
        progress: Int,
        ongoing: Boolean,
        showCancel: Boolean,
        offerSendToWatch: Boolean,
        doneIcon: Boolean,
        timeoutMs: Long = 0L
    ): Notification {
        val style = Notification.ProgressStyle()
            .setStyledByProgress(true)
            .setProgressSegments(listOf(Notification.ProgressStyle.Segment(100)))
        if (progress >= 0) style.setProgress(progress) else style.setProgressIndeterminate(true)

        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(if (doneIcon) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setOngoing(ongoing)
            .setAutoCancel(false)
            .setLocalOnly(true)
            .setStyle(style)
            .setShortCriticalText(chip)
        if (timeoutMs > 0L) {
            builder.setTimeoutAfter(timeoutMs)
        }
        if (!text.isNullOrEmpty()) {
            builder.setContentText(text)
        }
        if (ongoing) {
            builder.extras.putBoolean("android.requestPromotedOngoing", true)
        }
        if (showCancel) {
            builder.addAction(Notification.Action.Builder(null, "Cancel", cancelPendingIntent()).build())
        }
        if (offerSendToWatch) {
            builder.addAction(Notification.Action.Builder(null, "Install on watch instead", sendToWatchPendingIntent()).build())
        }
        return builder.build()
    }

    private fun cancelPendingIntent(): PendingIntent = PendingIntent.getService(
        this,
        1,
        Intent(this, InstallService::class.java).apply { action = ACTION_CANCEL },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun sendToWatchPendingIntent(): PendingIntent = PendingIntent.getService(
        this,
        2,
        Intent(this, InstallService::class.java).apply {
            action = ACTION_SEND_TO_WATCH
            putExtra(EXTRA_URI, currentUri)
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun queryFileName(uri: Uri): String {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "app.apk"
        runCatching {
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0 && !cursor.isNull(idx)) {
                            name = cursor.getString(idx)
                        }
                    }
                }
        }
        return name
    }

    private fun formatMb(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 10.0) String.format(Locale.US, "%.0f MB", mb) else String.format(Locale.US, "%.1f MB", mb)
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
        const val CHANNEL_ID = "installer_live_updates"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START = "com.example.installer.ACTION_START"
        const val ACTION_CANCEL = "com.example.installer.ACTION_CANCEL"
        const val ACTION_SEND_TO_WATCH = "com.example.installer.ACTION_SEND_TO_WATCH"
        const val EXTRA_URI = "extra_uri"
    }
}
