package com.dincer552.tvremote

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Restores the saved local TV session after a reboot or app update.
 * The user must enable Xiaomi background autostart for the receiver to run.
 */
class TvRemoteBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return

        val preferences = context.getSharedPreferences("tv_wifi_profile", Context.MODE_PRIVATE)
        val host = preferences.getString("host", null)
        val token = preferences.getString("token", null)
        val tokenRejected = preferences.getBoolean("token_rejected", false)
        if (host.isNullOrBlank() || token.isNullOrBlank() || tokenRejected) return

        runCatching {
            TvRemoteKeepAliveService.start(context, bootRestore = action == Intent.ACTION_BOOT_COMPLETED)
        }
    }
}
