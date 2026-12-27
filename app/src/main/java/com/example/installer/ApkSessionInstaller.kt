package com.example.installer

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.util.DisplayMetrics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.util.Locale
import java.util.zip.ZipInputStream

sealed interface InstallState {
    data object Idle : InstallState
    data class Streaming(
        val fileName: String,
        val bytesWritten: Long,
        val totalBytes: Long
    ) : InstallState
    data class AwaitingConfirmation(val fileName: String) : InstallState
    data class Success(val message: String) : InstallState
    data class Error(val message: String) : InstallState
}

object InstallStateStore {
    private val _state = MutableStateFlow<InstallState>(InstallState.Idle)
    val state: StateFlow<InstallState> = _state.asStateFlow()

    fun update(newState: InstallState) {
        _state.value = newState
    }
}

object ApkSessionInstaller {
    private const val BUFFER_SIZE = 64 * 1024

    private val BUNDLE_EXTENSIONS = listOf(".apks", ".apkm", ".xapk", ".zip")

    private val ABI_TOKENS = setOf(
        "armeabi", "armeabi_v7a", "arm64_v8a", "x86", "x86_64", "mips", "mips64"
    )

    private val DENSITY_TOKENS = setOf(
        "ldpi", "mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi", "tvdpi", "nodpi", "anydpi"
    )

    suspend fun installFromUri(context: Context, uri: Uri) = withContext(Dispatchers.IO) {
        val (fileName, totalBytes) = queryFileMeta(context, uri)
        val mimeType = runCatching { context.contentResolver.getType(uri) }.getOrNull().orEmpty()
        val isBundle = isBundleFile(fileName, mimeType)

        val packageInstaller = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            if (!isBundle && totalBytes > 0L) {
                setSize(totalBytes)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }

        var sessionId = -1
        var session: PackageInstaller.Session? = null

        try {
            InstallStateStore.update(InstallState.Streaming(fileName, 0L, totalBytes))

            sessionId = packageInstaller.createSession(params)
            session = packageInstaller.openSession(sessionId)

            val inputStream = context.contentResolver.openInputStream(uri)
                ?: error("Could not open input stream for shared file.")

            if (isBundle) {
                val installedCount = streamBundle(context, uri, inputStream, session, fileName, totalBytes)
                if (installedCount == 0) {
                    error("No compatible APK splits found in $fileName.")
                }
            } else {
                streamSingleApk(inputStream, session, fileName, totalBytes)
            }

            val callbackIntent = Intent(context, InstallStatusReceiver::class.java).apply {
                putExtra(InstallStatusReceiver.EXTRA_FILE_NAME, fileName)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE
            } else {
                0
            }
            val pendingIntent = PendingIntent.getBroadcast(context, sessionId, callbackIntent, flags)

            InstallStateStore.update(InstallState.AwaitingConfirmation(fileName))
            session.commit(pendingIntent.intentSender)
        } catch (t: Throwable) {
            if (sessionId != -1) {
                runCatching { packageInstaller.abandonSession(sessionId) }
            }
            InstallStateStore.update(
                InstallState.Error(t.message ?: "Failed to stream APK into PackageInstaller.")
            )
        } finally {
            runCatching { session?.close() }
        }
    }

    private fun isBundleFile(fileName: String, mimeType: String): Boolean {
        val lowerName = fileName.lowercase(Locale.ROOT)
        if (BUNDLE_EXTENSIONS.any { lowerName.endsWith(it) }) return true
        if (mimeType.equals("application/zip", ignoreCase = true) ||
            mimeType.equals("application/x-zip-compressed", ignoreCase = true)
        ) {
            return true
        }
        return false
    }

    private fun streamSingleApk(
        inputStream: java.io.InputStream,
        session: PackageInstaller.Session,
        fileName: String,
        totalBytes: Long
    ) {
        inputStream.use { input ->
            val sizeArg = if (totalBytes > 0L) totalBytes else -1L
            session.openWrite("base.apk", 0L, sizeArg).use { output ->
                val buffer = ByteArray(BUFFER_SIZE)
                var bytesWritten = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    output.write(buffer, 0, read)
                    bytesWritten += read
                    InstallStateStore.update(
                        InstallState.Streaming(fileName, bytesWritten, totalBytes)
                    )
                }
                session.fsync(output)
            }
        }
    }

    private val DENSITY_DPI_MAP = mapOf(
        "ldpi" to 120,
        "mdpi" to 160,
        "tvdpi" to 213,
        "hdpi" to 240,
        "xhdpi" to 320,
        "xxhdpi" to 480,
        "xxxhdpi" to 640
    )

    private fun streamBundle(
        context: Context,
        uri: Uri,
        inputStream: java.io.InputStream,
        session: PackageInstaller.Session,
        bundleName: String,
        totalBytes: Long
    ): Int {
        val deviceAbis = Build.SUPPORTED_ABIS.map { it.lowercase(Locale.ROOT).replace('-', '_') }.toSet()
        val deviceDpi = context.resources.displayMetrics.densityDpi
        val deviceLangs = currentLanguageTokens(context)

        // Pass 1: collect split entry names (zero disk, no byte copy)
        val entryNames = mutableListOf<String>()
        ZipInputStream(BufferedInputStream(inputStream)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val simpleName = entry.name.substringAfterLast('/')
                if (!entry.isDirectory && simpleName.endsWith(".apk", ignoreCase = true)) {
                    entryNames.add(entry.name)
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }

        // Determine the single closest available density split to the device DPI
        val availableDensities = entryNames.mapNotNull { entryName ->
            val suffix = extractConfigSuffix(entryName.substringAfterLast('/'))
            if (suffix != null && suffix in DENSITY_DPI_MAP) suffix else null
        }.toSet()
        val bestDensity = availableDensities.minByOrNull { token ->
            kotlin.math.abs((DENSITY_DPI_MAP[token] ?: Int.MAX_VALUE) - deviceDpi)
        }

        // Pass 2: stream only the matching splits directly into PackageInstaller.Session
        val selectedEntries = entryNames.filter { entryName ->
            shouldIncludeSplit(
                fileName = entryName.substringAfterLast('/'),
                deviceAbis = deviceAbis,
                bestDensity = bestDensity,
                deviceLangs = deviceLangs
            )
        }.toSet()

        var splitsWritten = 0
        var totalWritten = 0L
        val buffer = ByteArray(BUFFER_SIZE)

        val stream2 = context.contentResolver.openInputStream(uri)
            ?: error("Could not re-open input stream for bundle.")

        ZipInputStream(BufferedInputStream(stream2)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && entry.name in selectedEntries) {
                    val simpleName = entry.name.substringAfterLast('/')
                    val safeName = simpleName.replace(Regex("[^A-Za-z0-9._-]"), "_")
                    session.openWrite(safeName, 0L, -1L).use { output ->
                        while (true) {
                            val read = zip.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            totalWritten += read
                            InstallStateStore.update(
                                InstallState.Streaming(bundleName, totalWritten, totalBytes)
                            )
                        }
                        session.fsync(output)
                    }
                    splitsWritten++
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        return splitsWritten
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

        // ABI split
        if (configSuffix in ABI_TOKENS) {
            return configSuffix in deviceAbis
        }

        // Density split: keep nodpi/anydpi or the single closest available density
        if (configSuffix in DENSITY_TOKENS) {
            return configSuffix == "anydpi" || configSuffix == "nodpi" || configSuffix == bestDensity
        }

        // Language split (2-letter code like "en", or with region like "pt_rbr" / "en_us")
        if (configSuffix.matches(Regex("[a-z]{2}(_[a-z0-9]+)?"))) {
            val baseLang = configSuffix.substringBefore('_')
            return configSuffix in deviceLangs || baseLang in deviceLangs
        }

        return true
    }

    private fun currentLanguageTokens(context: Context): Set<String> {
        val locales = context.resources.configuration.locales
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

    private fun queryFileMeta(context: Context, uri: Uri): Pair<String, Long> {
        var name = "shared.apk"
        var size = -1L
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIndex >= 0 && !cursor.isNull(nameIndex)) {
                    name = cursor.getString(nameIndex)
                }
                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                    size = cursor.getLong(sizeIndex)
                }
            }
        }
        return name to size
    }
}
