package com.example.installer

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import com.google.android.gms.wearable.Wearable

class InstallStatusReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)

        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirmIntent != null) {
                    confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(confirmIntent)
                } else {
                    sendResultToPhone(context, "ERR:Missing confirmation intent.")
                }
            }

            PackageInstaller.STATUS_SUCCESS -> {
                Log.i(TAG, "Watch install succeeded")
                sendResultToPhone(context, "OK:Installed on watch.")
            }

            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                Log.w(TAG, "Watch install cancelled")
                sendResultToPhone(context, "ERR:Install cancelled on watch.")
            }

            else -> {
                val detail = message ?: "Install failed (status $status)."
                Log.e(TAG, "Watch install failed: $detail")
                sendResultToPhone(context, "ERR:$detail")
            }
        }
    }

    private fun sendResultToPhone(context: Context, payload: String) {
        val pendingResult = goAsync()
        val nodeClient = Wearable.getNodeClient(context)
        val messageClient = Wearable.getMessageClient(context)
        nodeClient.connectedNodes
            .addOnSuccessListener { nodes ->
                val bytes = payload.toByteArray(Charsets.UTF_8)
                nodes.forEach { node ->
                    messageClient.sendMessage(node.id, PATH_INSTALL_RESULT, bytes)
                }
            }
            .addOnCompleteListener {
                pendingResult.finish()
            }
    }

    companion object {
        private const val TAG = "WearInstallReceiver"
        const val PATH_INSTALL_RESULT = "/install_result"
    }
}
