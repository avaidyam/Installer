package com.example.installer

import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

class WearInstallService : WearableListenerService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onChannelOpened(channel: ChannelClient.Channel) {
        if (channel.path != PATH_INSTALL_APK) return

        scope.launch {
            val channelClient = Wearable.getChannelClient(this@WearInstallService)
            val packageInstaller = packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
            }

            var sessionId = -1
            var session: PackageInstaller.Session? = null

            try {
                sessionId = packageInstaller.createSession(params)
                session = packageInstaller.openSession(sessionId)

                val inputStream = channelClient.getInputStream(channel).await()
                inputStream.use { input ->
                    session.openWrite("base.apk", 0L, -1L).use { output ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                        }
                        session.fsync(output)
                    }
                }

                val callbackIntent = Intent(this@WearInstallService, InstallStatusReceiver::class.java)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_MUTABLE
                } else {
                    0
                }
                val pendingIntent = PendingIntent.getBroadcast(this@WearInstallService, sessionId, callbackIntent, flags)
                session.commit(pendingIntent.intentSender)
            } catch (_: Throwable) {
                if (sessionId != -1) {
                    runCatching { packageInstaller.abandonSession(sessionId) }
                }
            } finally {
                runCatching { session?.close() }
                runCatching { channelClient.close(channel) }
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val PATH_INSTALL_APK = "/install_apk"
        private const val BUFFER_SIZE = 64 * 1024
    }
}
