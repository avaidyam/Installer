package com.example.installer

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private var canInstall by mutableStateOf(false)
    private var pendingUri: Uri? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        canInstall = packageManager.canRequestPackageInstalls()
        handleIncomingIntent(intent)

        setContent {
            MaterialTheme {
                val state by InstallStateStore.state.collectAsState()
                MinimalInstallerUi(
                    canInstallUnknownApps = canInstall,
                    installState = state,
                    onRequestPermission = { openUnknownSourcesSettings() },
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

        if (packageManager.canRequestPackageInstalls()) {
            startInstall(uri)
        } else {
            pendingUri = uri
            InstallStateStore.update(
                InstallState.Error("Allow \"Install unknown apps\" to continue.")
            )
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
private fun MinimalInstallerUi(
    canInstallUnknownApps: Boolean,
    installState: InstallState,
    onRequestPermission: () -> Unit,
    onClose: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = onClose
            ),
        contentAlignment = Alignment.BottomCenter
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 16.dp)
                .navigationBarsPadding()
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                    onClick = {}
                ),
            shape = RoundedCornerShape(24.dp),
            tonalElevation = 6.dp,
            shadowElevation = 8.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                if (!canInstallUnknownApps) {
                    Text(
                        text = "Permission required",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Button(onClick = onRequestPermission) {
                        Text("Allow unknown apps")
                    }
                    TextButton(onClick = onClose) {
                        Text("Cancel")
                    }
                } else {
                    when (installState) {
                        InstallState.Idle -> {
                            Text(
                                text = "Preparing…",
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }

                        is InstallState.Streaming -> {
                            Text(
                                text = installState.fileName,
                                style = MaterialTheme.typography.titleSmall
                            )
                            if (installState.totalBytes > 0L) {
                                val progress = (installState.bytesWritten.toFloat() / installState.totalBytes.toFloat())
                                    .coerceIn(0f, 1f)
                                LinearProgressIndicator(
                                    progress = { progress },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            } else {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            }
                        }

                        is InstallState.AwaitingConfirmation -> {
                            Text(
                                text = "Confirm install in system dialog",
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }

                        is InstallState.Success -> {
                            Text(
                                text = installState.message,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                            TextButton(onClick = onClose) {
                                Text("Done")
                            }
                        }

                        is InstallState.Error -> {
                            Text(
                                text = installState.message,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error
                            )
                            TextButton(onClick = onClose) {
                                Text("Close")
                            }
                        }
                    }
                }
            }
        }
    }
}
