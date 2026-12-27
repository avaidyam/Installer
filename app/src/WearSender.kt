package com.example.installer

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

object WearSender {
    private const val PATH_INSTALL_APK = "/install_apk"
    private const val BUFFER_SIZE = 64 * 1024
    var lastWatchName: String = "watch"

    suspend fun isWatchConnected(context: Context): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            Wearable.getNodeClient(context).connectedNodes.await().isNotEmpty()
        }.getOrDefault(false)
    }

    suspend fun sendApkToWatch(context: Context, uri: Uri) = withContext(Dispatchers.IO) {
        val nodeClient = Wearable.getNodeClient(context)
        val channelClient = Wearable.getChannelClient(context)

        val nodes = nodeClient.connectedNodes.await()
        if (nodes.isEmpty()) {
            InstallStateStore.update(InstallState.Error("Watch not connected or companion app not installed"))
            return@withContext
        }

        val targetNode = nodes.firstOrNull { it.isNearby } ?: nodes.first()
        lastWatchName = targetNode.displayName
        val fileName = queryFileName(context, uri)
        val totalBytes = queryFileSize(context, uri)
        val label = "Transferring $fileName to ${targetNode.displayName}…"
        InstallStateStore.update(InstallState.Streaming(label, 0L, totalBytes))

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
                            InstallState.Streaming(label, bytesSent, totalBytes)
                        )
                    }
                    output.flush()
                }
            }

            InstallStateStore.update(InstallState.AwaitingConfirmation("Waiting for $fileName to finish installing on ${targetNode.displayName}…"))
        } catch (t: Throwable) {
            InstallStateStore.update(InstallState.Error(t.message ?: "Failed to send APK to watch."))
        } finally {
            runCatching { channelClient.close(channel) }
        }
    }

    private fun queryFileName(context: Context, uri: Uri): String {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "app.apk"
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && !cursor.isNull(idx)) {
                        name = cursor.getString(idx)
                    }
                }
            }
        }
        return name
    }

    private fun queryFileSize(context: Context, uri: Uri): Long {
        var size = -1L
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (idx >= 0 && !cursor.isNull(idx)) {
                        size = cursor.getLong(idx)
                    }
                }
            }
        }
        return size
    }

    const val PATH_INSTALL_RESULT = "/install_result"
}
