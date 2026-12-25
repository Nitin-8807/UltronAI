package com.ultron.agent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED && BrainStorage.loadKeep24x7(context)) {
            AgentForegroundService.startStandby(context, autoStartLive = true)
        }
    }
}