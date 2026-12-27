package com.example.installer

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build

class InstallStatusReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        val fileName = intent.getStringExtra(EXTRA_FILE_NAME) ?: "APK"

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
                    InstallStateStore.update(InstallState.Error("System confirmation intent was missing."))
                }
            }

            PackageInstaller.STATUS_SUCCESS -> {
                InstallStateStore.update(InstallState.Success("$fileName installed successfully."))
            }

            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                InstallStateStore.update(InstallState.Error("Installation of $fileName was cancelled."))
            }

            else -> {
                InstallStateStore.update(
                    InstallState.Error(message ?: "Installation failed (status code $status).")
                )
            }
        }
    }

    companion object {
        const val EXTRA_FILE_NAME = "extra_file_name"
    }
}
