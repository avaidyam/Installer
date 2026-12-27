package com.example.installer

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.util.zip.ZipInputStream

object ApkTargetDetector {
    private const val WATCH_FEATURE = "android.hardware.type.watch"
    private val WATCH_BYTES_UTF8 = WATCH_FEATURE.toByteArray(Charsets.UTF_8)
    private val WATCH_BYTES_UTF16 = WATCH_FEATURE.toByteArray(Charsets.UTF_16LE)
    private const val MAX_MANIFEST_BYTES = 2 * 1024 * 1024

    suspend fun isWatchApk(context: Context, uri: Uri): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val input = context.contentResolver.openInputStream(uri) ?: return@withContext false
            input.use { stream ->
                ZipInputStream(BufferedInputStream(stream)).use { zip ->
                    var entry = zip.nextEntry
                    while (entry != null) {
                        val name = entry.name
                        val simpleName = name.substringAfterLast('/')
                        when {
                            name == "AndroidManifest.xml" -> {
                                val bytes = readUpTo(zip, MAX_MANIFEST_BYTES)
                                return@withContext containsWatchFeature(bytes)
                            }
                            simpleName.equals("base.apk", ignoreCase = true) ||
                                simpleName.equals("main.apk", ignoreCase = true) -> {
                                // Stream the nested APK directly without buffering the whole APK in RAM
                                return@withContext inspectNestedApkManifest(zip)
                            }
                        }
                        zip.closeEntry()
                        entry = zip.nextEntry
                    }
                }
            }
            false
        }.getOrDefault(false)
    }

    private fun inspectNestedApkManifest(parentZipStream: java.io.InputStream): Boolean {
        val innerZip = ZipInputStream(BufferedInputStream(parentZipStream))
        var entry = innerZip.nextEntry
        while (entry != null) {
            if (entry.name == "AndroidManifest.xml") {
                val bytes = readUpTo(innerZip, MAX_MANIFEST_BYTES)
                return containsWatchFeature(bytes)
            }
            innerZip.closeEntry()
            entry = innerZip.nextEntry
        }
        return false
    }

    private fun readUpTo(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (total < maxBytes) {
            val read = input.read(buf, 0, minOf(buf.size, maxBytes - total))
            if (read == -1) break
            out.write(buf, 0, read)
            total += read
        }
        return out.toByteArray()
    }

    private fun containsWatchFeature(manifestBytes: ByteArray): Boolean {
        return containsSubarray(manifestBytes, WATCH_BYTES_UTF16) ||
            containsSubarray(manifestBytes, WATCH_BYTES_UTF8)
    }

    private fun containsSubarray(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || haystack.size < needle.size) return false
        val lastStart = haystack.size - needle.size
        outer@ for (i in 0..lastStart) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
    }
}
