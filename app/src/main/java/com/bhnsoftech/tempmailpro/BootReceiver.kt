package com.bhnsoftech.tempmailpro

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Restarts the watch after a reboot or an app update, when no activity has run yet. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (!Prefs(context).notifyMail) return
        MailPoll.sync(context)
        MailPoll.pollNow(context)
    }
}
