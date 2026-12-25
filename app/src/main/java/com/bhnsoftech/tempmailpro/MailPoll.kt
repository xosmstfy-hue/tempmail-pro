package com.bhnsoftech.tempmailpro

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

/** Keeps the background poll in step with the setting: one unique periodic job, cancelled when switched off. */
object MailPoll {
    private const val WORK = "mail_poll"
    private const val NOW = "mail_poll_now"

    fun sync(context: Context) {
        val manager = WorkManager.getInstance(context.applicationContext)
        if (!Prefs(context).notifyMail) {
            manager.cancelUniqueWork(WORK)
            manager.cancelUniqueWork(NOW)
            MailWatchService.stop(context)
            return
        }
        val request =
            PeriodicWorkRequestBuilder<MailPollWorker>(MailAlerts.INTERVAL_MINUTES, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
        manager.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.UPDATE, request)
        MailWatchService.start(context)
    }

    /** Runs one poll immediately, e.g. the moment connectivity returns. */
    fun pollNow(context: Context) {
        if (!Prefs(context).notifyMail) return
        val request =
            OneTimeWorkRequestBuilder<MailPollWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
        WorkManager
            .getInstance(context.applicationContext)
            .enqueueUniqueWork(NOW, ExistingWorkPolicy.REPLACE, request)
    }
}
