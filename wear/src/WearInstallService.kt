package com.example.installer

import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale
import java.util.zip.ZipFile
import kotlin.math.abs

class WearInstallService : WearableListenerService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onChannelOpened(channel: ChannelClient.Channel) {
        if (channel.path != PATH_INSTALL_APK) return

        scope.launch {
            val channelClient = Wearable.getChannelClient(this@WearInstallService)
            val packageInstaller = packageManager.packageInstaller
            val tempFile = File(cacheDir, "incoming_install.tmp")

            var sessionId = -1
            var session: PackageInstaller.Session? = null

            try {
                // Save incoming stream briefly to inspect whether it is a single APK or a split bundle
                val inputStream = channelClient.getInputStream(channel).await()
                inputStream.use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                        }
                        output.flush()
                    }
                }

                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                    }
                }

                sessionId = packageInstaller.createSession(params)
                session = packageInstaller.openSession(sessionId)

                val wroteBundle = tryWriteBundle(tempFile, session)
                if (!wroteBundle) {
                    writeSingleApk(tempFile, session)
                }

                val callbackIntent = Intent(this@WearInstallService, InstallStatusReceiver::class.java)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_MUTABLE
                } else {
                    0
                }
                val pendingIntent = PendingIntent.getBroadcast(this@WearInstallService, sessionId, callbackIntent, flags)
                session.commit(pendingIntent.intentSender)
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to prepare watch install", t)
                if (sessionId != -1) {
                    runCatching { packageInstaller.abandonSession(sessionId) }
                }
                sendErrorToPhone(t.message ?: "Failed to prepare install on watch.")
            } finally {
                runCatching { session?.close() }
                runCatching { channelClient.close(channel) }
                runCatching { tempFile.delete() }
            }
        }
    }

    private fun writeSingleApk(file: File, session: PackageInstaller.Session) {
        FileInputStream(file).use { input ->
            session.openWrite("base.apk", 0L, file.length()).use { output ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    output.write(buffer, 0, read)
                }
                session.fsync(output)
            }
        }
    }

    private fun tryWriteBundle(file: File, session: PackageInstaller.Session): Boolean {
        return runCatching {
            ZipFile(file).use { zip ->
                val apkEntries = zip.entries().asSequence()
                    .filter { !it.isDirectory && it.name.endsWith(".apk", ignoreCase = true) }
                    .toList()

                if (apkEntries.isEmpty()) {
                    return false
                }

                val deviceAbis = Build.SUPPORTED_ABIS.map { it.lowercase(Locale.ROOT).replace('-', '_') }.toSet()
                val deviceDpi = resources.displayMetrics.densityDpi
                val deviceLangs = currentLanguageTokens()

                val availableDensities = apkEntries.mapNotNull { entry ->
                    val suffix = extractConfigSuffix(entry.name.substringAfterLast('/'))
                    if (suffix != null && suffix in DENSITY_DPI_MAP) suffix else null
                }.toSet()
                val bestDensity = availableDensities.minByOrNull { token ->
                    abs((DENSITY_DPI_MAP[token] ?: Int.MAX_VALUE) - deviceDpi)
                }

                val selected = apkEntries.filter { entry ->
                    shouldIncludeSplit(
                        fileName = entry.name.substringAfterLast('/'),
                        deviceAbis = deviceAbis,
                        bestDensity = bestDensity,
                        deviceLangs = deviceLangs
                    )
                }

                if (selected.isEmpty()) {
                    error("No compatible splits found for watch ABIs ${deviceAbis.joinToString()}.")
                }

                val buffer = ByteArray(BUFFER_SIZE)
                for (entry in selected) {
                    val simpleName = entry.name.substringAfterLast('/')
                    val safeName = simpleName.replace(Regex("[^A-Za-z0-9._-]"), "_")
                    val sizeArg = if (entry.size >= 0L) entry.size else -1L
                    zip.getInputStream(entry).use { input ->
                        session.openWrite(safeName, 0L, sizeArg).use { output ->
                            while (true) {
                                val read = input.read(buffer)
                                if (read == -1) break
                                output.write(buffer, 0, read)
                            }
                            session.fsync(output)
                        }
                    }
                }
                true
            }
        }.getOrElse { false }
    }

    private fun extractConfigSuffix(fileName: String): String? {
        val stem = fileName.removeSuffix(".apk").lowercase(Locale.ROOT)
        return when {
            stem.startsWith("split_config.") -> stem.removePrefix("split_config.")
            stem.startsWith("config.") -> stem.removePrefix("config.")
            stem.contains(".config.") -> stem.substringAfterLast(".config.")
            else -> null
        }
    }

    private fun shouldIncludeSplit(
        fileName: String,
        deviceAbis: Set<String>,
        bestDensity: String?,
        deviceLangs: Set<String>
    ): Boolean {
        val stem = fileName.removeSuffix(".apk").lowercase(Locale.ROOT)
        if (stem == "base" || stem == "main") return true

        val configSuffix = extractConfigSuffix(fileName) ?: return true

        if (configSuffix in ABI_TOKENS) {
            return configSuffix in deviceAbis
        }

        if (configSuffix in DENSITY_TOKENS) {
            return configSuffix == "anydpi" || configSuffix == "nodpi" || configSuffix == bestDensity
        }

        if (configSuffix.matches(Regex("[a-z]{2}(_[a-z0-9]+)?"))) {
            val baseLang = configSuffix.substringBefore('_')
            return configSuffix in deviceLangs || baseLang in deviceLangs
        }

        return true
    }

    private fun currentLanguageTokens(): Set<String> {
        val locales = resources.configuration.locales
        val tokens = mutableSetOf<String>()
        for (i in 0 until locales.size()) {
            val locale = locales[i]
            val lang = locale.language.lowercase(Locale.ROOT)
            val country = locale.country.lowercase(Locale.ROOT)
            if (lang.isNotEmpty()) {
                tokens.add(lang)
                if (country.isNotEmpty()) {
                    tokens.add("${lang}_$country")
                    tokens.add("${lang}_r$country")
                }
            }
        }
        return tokens
    }

    private fun sendErrorToPhone(message: String) {
        val nodeClient = Wearable.getNodeClient(this)
        val messageClient = Wearable.getMessageClient(this)
        nodeClient.connectedNodes.addOnSuccessListener { nodes ->
            val bytes = "ERR:$message".toByteArray(Charsets.UTF_8)
            nodes.forEach { node ->
                messageClient.sendMessage(node.id, InstallStatusReceiver.PATH_INSTALL_RESULT, bytes)
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "WearInstallService"
        const val PATH_INSTALL_APK = "/install_apk"
        private const val BUFFER_SIZE = 64 * 1024

        private val ABI_TOKENS = setOf(
            "armeabi", "armeabi_v7a", "arm64_v8a", "x86", "x86_64", "mips", "mips64"
        )

        private val DENSITY_TOKENS = setOf(
            "ldpi", "mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi", "tvdpi", "nodpi", "anydpi"
        )

        private val DENSITY_DPI_MAP = mapOf(
            "ldpi" to 120,
            "mdpi" to 160,
            "tvdpi" to 213,
            "hdpi" to 240,
            "xhdpi" to 320,
            "xxhdpi" to 480,
            "xxxhdpi" to 640
        )
    }
}
