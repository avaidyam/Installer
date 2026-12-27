package com.example.installer

import android.content.Context
import android.net.Uri
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

object WearSender {
    private const val PATH_INSTALL_APK = "/install_apk"
    private const val BUFFER_SIZE = 64 * 1024

    suspend fun sendApkToWatch(context: Context, uri: Uri) = withContext(Dispatchers.IO) {
        val nodeClient = Wearable.getNodeClient(context)
        val channelClient = Wearable.getChannelClient(context)

        val nodes = nodeClient.connectedNodes.await()
        if (nodes.isEmpty()) {
            InstallStateStore.update(InstallState.Error("No connected Wear OS watch found."))
            return@withContext
        }

        val targetNode = nodes.firstOrNull { it.isNearby } ?: nodes.first()
        val fileName = uri.lastPathSegment?.substringAfterLast('/') ?: "app.apk"
        InstallStateStore.update(InstallState.Streaming("Sending $fileName to ${targetNode.displayName}…", 0L, -1L))

        val channel = channelClient.openChannel(targetNode.id, PATH_INSTALL_APK).await()
        try {
            val outputStream = channelClient.getOutputStream(channel).await()
            val inputStream = context.contentResolver.openInputStream(uri)
                ?: error("Could not open input stream for shared APK.")

            inputStream.use { input ->
                outputStream.use { output ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    var bytesSent = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        bytesSent += read
                        InstallStateStore.update(
                            InstallState.Streaming("Sending to ${targetNode.displayName}…", bytesSent, -1L)
                        )
                    }
                    output.flush()
                }
            }

            InstallStateStore.update(InstallState.AwaitingConfirmation("Installing on ${targetNode.displayName}…"))
        } catch (t: Throwable) {
            InstallStateStore.update(InstallState.Error(t.message ?: "Failed to send APK to watch."))
        } finally {
            runCatching { channelClient.close(channel) }
        }
    }

    const val PATH_INSTALL_RESULT = "/install_result"
}
