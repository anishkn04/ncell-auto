package com.ncell.mod.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build

/** Receives PackageInstaller session status callbacks for in-app self-updates. */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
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
                    try {
                        context.startActivity(confirmIntent)
                        AppUpdater.onInstallStatus(status, null)
                    } catch (t: Throwable) {
                        AppUpdater.onInstallStatus(
                            PackageInstaller.STATUS_FAILURE,
                            t.message ?: "Could not launch system installer",
                        )
                    }
                } else {
                    AppUpdater.onInstallStatus(PackageInstaller.STATUS_FAILURE, "Installer prompt unavailable")
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                AppUpdater.onInstallStatus(status, null)
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                AppUpdater.onInstallStatus(status, null)
            }
            else -> {
                val rawMsg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)?.trim().orEmpty()
                val friendly = when (status) {
                    PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "APK is incompatible with this device"
                    PackageInstaller.STATUS_FAILURE_STORAGE -> "Not enough storage space to install update"
                    PackageInstaller.STATUS_FAILURE_CONFLICT -> "Signature mismatch with installed app"
                    PackageInstaller.STATUS_FAILURE_BLOCKED -> "Installation was blocked by system settings"
                    PackageInstaller.STATUS_FAILURE_INVALID -> "Downloaded APK is invalid or corrupted"
                    else -> rawMsg.ifEmpty { "Update installation failed (code $status)" }
                }
                AppUpdater.onInstallStatus(status, friendly)
            }
        }
    }
}
