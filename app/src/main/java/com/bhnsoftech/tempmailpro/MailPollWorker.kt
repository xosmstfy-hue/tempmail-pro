package com.bhnsoftech.tempmailpro

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.bhnsoftech.tempmailpro.data.MessageCache

/**
 * Reads every saved inbox, refreshes its unread count and alerts the addresses that got mail since the last
 * run. The first run only records the watermark, so switching alerts on never replays an old inbox.
 */
class MailPollWorker(
    context: Context,
    params: WorkerParameters,
) : Worker(context, params) {
    override fun doWork(): Result {
        val context = applicationContext
        val prefs = Prefs(context)
        if (!prefs.notifyMail || !MailNotifications.allowed(context)) return Result.success()

        var accounts = prefs.accounts
        var retry = false
        accounts.forEach { account ->
            val fetched = InboxFetch.fetch(prefs, accounts, account)
            accounts = fetched.accounts
            val messages = fetched.messages
            if (messages == null) {
                // A dead address is settled; anything else (offline, 429, 503) is worth another run.
                if (!SessionRecovery.isDeadSession(fetched.failure ?: return@forEach)) retry = true
                return@forEach
            }
            MessageCache.save(context, account.address, messages)
            val since = account.notifiedAt
            val fresh = MailAlerts.fresh(messages, since)
            if (since > 0L) MailNotifications.show(context, account, fresh)
            accounts = SavedAccounts.withUnread(accounts, account.address, MailAlerts.unread(messages))
            accounts = SavedAccounts.withNotifiedAt(accounts, account.address, MailAlerts.watermark(since, messages))
        }
        prefs.accounts = accounts
        return if (retry) Result.retry() else Result.success()
    }
}
