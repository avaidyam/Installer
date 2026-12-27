package com.example.installer

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Typography
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private var canInstall by mutableStateOf(false)
    private var pendingUri: Uri? = null
    private var activeUri by mutableStateOf<Uri?>(null)
    private var isWatchTarget by mutableStateOf(false)

    private val watchResultListener = com.google.android.gms.wearable.MessageClient.OnMessageReceivedListener { event ->
        if (event.path == WearSender.PATH_INSTALL_RESULT) {
            val payload = String(event.data, Charsets.UTF_8)
            if (payload.startsWith("OK:")) {
                InstallStateStore.update(InstallState.Success(payload.removePrefix("OK:")))
            } else {
                InstallStateStore.update(InstallState.Error(payload.removePrefix("ERR:")))
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        canInstall = packageManager.canRequestPackageInstalls()
        handleIncomingIntent(intent)

        setContent {
            ExpressiveInstallerTheme {
                val state by InstallStateStore.state.collectAsState()
                DraggablePopupInstallerUi(
                    canInstallUnknownApps = canInstall || isWatchTarget,
                    installState = state,
                    showSendToWatch = activeUri != null && !isWatchTarget,
                    onRequestPermission = { openUnknownSourcesSettings() },
                    onSendToWatch = {
                        val uri = activeUri
                        if (uri != null) {
                            lifecycleScope.launch {
                                WearSender.sendApkToWatch(applicationContext, uri)
                            }
                        }
                    },
                    onClose = {
                        InstallStateStore.update(InstallState.Idle)
                        finish()
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        com.google.android.gms.wearable.Wearable.getMessageClient(this).addListener(watchResultListener)
        val nowAllowed = packageManager.canRequestPackageInstalls()
        canInstall = nowAllowed
        if (nowAllowed && pendingUri != null) {
            val uri = pendingUri
            pendingUri = null
            if (uri != null) {
                startInstall(uri)
            }
        }
    }

    override fun onPause() {
        com.google.android.gms.wearable.Wearable.getMessageClient(this).removeListener(watchResultListener)
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val uri: Uri? = when (intent?.action) {
            Intent.ACTION_SEND -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                } ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
            }
            Intent.ACTION_VIEW -> intent.data
            else -> null
        }

        if (uri == null) {
            finish()
            return
        }

        activeUri = uri
        isWatchTarget = false
        InstallStateStore.update(InstallState.Idle)

        lifecycleScope.launch {
            val watchApk = ApkTargetDetector.isWatchApk(applicationContext, uri)
            isWatchTarget = watchApk
            if (watchApk) {
                WearSender.sendApkToWatch(applicationContext, uri)
            } else if (packageManager.canRequestPackageInstalls()) {
                startInstall(uri)
            } else {
                pendingUri = uri
                InstallStateStore.update(
                    InstallState.Error("Allow \"Install unknown apps\" to continue.")
                )
            }
        }
    }

    private fun startInstall(uri: Uri) {
        if (!packageManager.canRequestPackageInstalls()) {
            pendingUri = uri
            openUnknownSourcesSettings()
            return
        }
        lifecycleScope.launch {
            ApkSessionInstaller.installFromUri(applicationContext, uri)
        }
    }

    private fun openUnknownSourcesSettings() {
        startActivity(
            Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:$packageName")
            )
        )
    }
}

@Composable
private fun ExpressiveInstallerTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val darkTheme = isSystemInDarkTheme()
    val colorScheme = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    } else {
        if (darkTheme) darkColorScheme() else lightColorScheme()
    }

    val googleSansFallback = FontFamily.SansSerif
    val expressiveTypography = Typography(
        titleMedium = TextStyle(
            fontFamily = googleSansFallback,
            fontWeight = FontWeight.SemiBold,
            fontSize = 18.sp,
            lineHeight = 24.sp,
            letterSpacing = (-0.2).sp
        ),
        titleSmall = TextStyle(
            fontFamily = googleSansFallback,
            fontWeight = FontWeight.Medium,
            fontSize = 15.sp,
            lineHeight = 20.sp
        ),
        bodyMedium = TextStyle(
            fontFamily = googleSansFallback,
            fontWeight = FontWeight.Normal,
            fontSize = 14.sp,
            lineHeight = 20.sp
        ),
        labelLarge = TextStyle(
            fontFamily = googleSansFallback,
            fontWeight = FontWeight.Medium,
            fontSize = 14.sp,
            lineHeight = 20.sp
        )
    )

    val expressiveShapes = Shapes(
        small = RoundedCornerShape(16.dp),
        medium = RoundedCornerShape(24.dp),
        large = RoundedCornerShape(32.dp)
    )

    MaterialTheme(
        colorScheme = colorScheme,
        typography = expressiveTypography,
        shapes = expressiveShapes,
        content = content
    )
}

@Composable
private fun DraggablePopupInstallerUi(
    canInstallUnknownApps: Boolean,
    installState: InstallState,
    showSendToWatch: Boolean,
    onRequestPermission: () -> Unit,
    onSendToWatch: () -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val isTransferring = installState is InstallState.Streaming
    androidx.compose.runtime.DisposableEffect(isTransferring) {
        val window = (context as? android.app.Activity)?.window
        if (isTransferring) {
            window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.36f))
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = onClose
            ),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            modifier = Modifier
                .padding(24.dp)
                .widthIn(min = 280.dp, max = 380.dp)
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                    onClick = {}
                ),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 8.dp,
            shadowElevation = 12.dp
        ) {
            Box(modifier = Modifier.fillMaxWidth()) {
                TextButton(
                    onClick = onClose,
                    shape = CircleShape,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 6.dp, end = 6.dp)
                ) {
                    Text(
                        text = "✕",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (!canInstallUnknownApps) {
                        Text(
                            text = "Permission required",
                            style = MaterialTheme.typography.titleMedium,
                            textAlign = TextAlign.Center
                        )
                        Button(
                            onClick = onRequestPermission,
                            shape = CircleShape
                        ) {
                            Text("Allow unknown apps")
                        }
                        TextButton(
                            onClick = onClose,
                            shape = CircleShape
                        ) {
                            Text("Cancel")
                        }
                    } else {
                        when (installState) {
                            InstallState.Idle -> {
                                Text(
                                    text = "Preparing…",
                                    style = MaterialTheme.typography.bodyMedium,
                                    textAlign = TextAlign.Center
                                )
                            }

                            is InstallState.Streaming -> {
                                Text(
                                    text = installState.fileName,
                                    style = MaterialTheme.typography.titleSmall,
                                    textAlign = TextAlign.Start,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = 36.dp)
                                )
                                androidx.compose.foundation.layout.Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Text(
                                        text = formatMb(installState.bytesWritten),
                                        style = MaterialTheme.typography.labelLarge
                                    )
                                    if (installState.totalBytes > 0L) {
                                        val progress = (installState.bytesWritten.toFloat() / installState.totalBytes.toFloat())
                                            .coerceIn(0f, 1f)
                                        LinearProgressIndicator(
                                            progress = { progress },
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(6.dp)
                                                .clip(CircleShape)
                                        )
                                        Text(
                                            text = formatMb(installState.totalBytes),
                                            style = MaterialTheme.typography.labelLarge
                                        )
                                    } else {
                                        LinearProgressIndicator(
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(6.dp)
                                                .clip(CircleShape)
                                        )
                                    }
                                }
                            }

                            is InstallState.AwaitingConfirmation -> {
                                Text(
                                    text = installState.fileName,
                                    style = MaterialTheme.typography.bodyMedium,
                                    textAlign = TextAlign.Center
                                )
                            }

                            is InstallState.Success -> {
                                Text(
                                    text = installState.message,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    textAlign = TextAlign.Center
                                )
                                Button(
                                    onClick = onClose,
                                    shape = CircleShape
                                ) {
                                    Text("Done")
                                }
                            }

                            is InstallState.Error -> {
                                Text(
                                    text = installState.message,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.error,
                                    textAlign = TextAlign.Center
                                )
                                TextButton(
                                    onClick = onClose,
                                    shape = CircleShape
                                ) {
                                    Text("Close")
                                }
                            }
                        }

                        if (showSendToWatch && installState !is InstallState.Streaming) {
                            TextButton(
                                onClick = onSendToWatch,
                                shape = CircleShape
                            ) {
                                Text("Send to Watch")
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun formatMb(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 10.0) {
        String.format(java.util.Locale.US, "%.0f MB", mb)
    } else {
        String.format(java.util.Locale.US, "%.1f MB", mb)
    }
}
