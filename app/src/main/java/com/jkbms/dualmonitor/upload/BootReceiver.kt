package com.jkbms.dualmonitor.upload

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Restarts the Battery 2 uploader after a reboot / power loss if it was enabled. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED && B2UploaderService.isEnabled(context)) {
            B2UploaderService.setEnabled(context, true)
        }
    }
}
