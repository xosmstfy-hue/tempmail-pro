package com.bhnsoftech.tempmailpro

import android.content.Context
import java.io.IOException

/**
 * One place that decides what a failed request means, so every screen tells the user the same story: the address
 * is gone, the message itself is gone, we are being throttled, the network is down, or it is simply unexpected.
 */
internal enum class FailureKind { DEAD, GONE, THROTTLED, OFFLINE, GENERIC }

internal object Failures {
    fun kind(t: Throwable): FailureKind =
        when {
            SessionRecovery.isDeadSession(t) -> FailureKind.DEAD
            t is ApiException && t.status == 404 -> FailureKind.GONE
            RateLimit.isThrottled(t) -> FailureKind.THROTTLED
            t is IOException -> FailureKind.OFFLINE
            else -> FailureKind.GENERIC
        }

    /** The label for the action button: only a message that no longer exists is not worth retrying. */
    fun actionRes(kind: FailureKind): Int = if (kind == FailureKind.GONE) R.string.back else R.string.retry

    /**
     * A sentence that names the provider instead of showing a bare status code. The retry button belongs to the
     * caller, so the text only has to explain what happened and what the user can do.
     */
    fun message(
        context: Context,
        t: Throwable,
        provider: String,
    ): String {
        val name = provider.takeIf { it.isNotBlank() } ?: context.getString(R.string.provider_unknown)
        return when (kind(t)) {
            FailureKind.DEAD -> context.getString(R.string.error_provider_session, name)
            FailureKind.GONE -> context.getString(R.string.error_provider_not_found, name)
            FailureKind.THROTTLED -> context.getString(R.string.error_provider_busy, name, RateLimit.seconds(t))
            FailureKind.OFFLINE -> context.getString(R.string.error_provider_offline, name)
            FailureKind.GENERIC ->
                if (t is ApiException) {
                    context.getString(R.string.error_provider_status, name, t.status)
                } else {
                    context.getString(R.string.error_provider_generic, name)
                }
        }
    }
}
