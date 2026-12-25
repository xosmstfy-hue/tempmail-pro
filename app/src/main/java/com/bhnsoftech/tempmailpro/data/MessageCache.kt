package com.bhnsoftech.tempmailpro.data

import android.content.Context
import com.bhnsoftech.tempmailpro.MailSummary
import kotlinx.coroutines.runBlocking

/**
 * The local mirror of every inbox. Callers run on a background thread; the blocking bridge keeps the
 * call sites simple and never touches the UI thread.
 */
object MessageCache {
    private const val RETENTION_MS = 7L * 24 * 60 * 60 * 1000

    fun save(
        context: Context,
        account: String,
        messages: List<MailSummary>,
    ) {
        if (account.isBlank()) return
        val dao = MailDatabase.get(context).messages()
        val now = System.currentTimeMillis()
        val rows =
            messages.map {
                CachedMessage(
                    account = account,
                    id = it.id,
                    senderName = it.senderName,
                    senderAddress = it.senderAddress,
                    subject = it.subject,
                    intro = it.intro,
                    seen = it.seen,
                    hasAttachments = it.hasAttachments,
                    createdAt = it.createdAt,
                    cachedAt = now,
                )
            }
        runCatching {
            runBlocking {
                if (rows.isNotEmpty()) dao.upsertAll(rows)
                dao.pruneOlderThan(now - RETENTION_MS)
            }
        }
    }

    fun load(
        context: Context,
        account: String,
    ): List<MailSummary> {
        if (account.isBlank()) return emptyList()
        val dao = MailDatabase.get(context).messages()
        return runCatching { runBlocking { dao.forAccount(account) } }.getOrDefault(emptyList()).map { it.toSummary() }
    }

    private fun CachedMessage.toSummary() =
        MailSummary(
            id = id,
            senderName = senderName,
            senderAddress = senderAddress,
            subject = subject,
            intro = intro,
            seen = seen,
            hasAttachments = hasAttachments,
            createdAt = createdAt,
        )
}
