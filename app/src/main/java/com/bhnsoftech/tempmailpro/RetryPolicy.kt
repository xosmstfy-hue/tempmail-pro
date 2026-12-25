package com.bhnsoftech.tempmailpro

/**
 * The transport retry policy shared by every request: a transient failure is retried after 2, then 5,
 * then 10 seconds. A 429 waits as long as the server's `Retry-After` asks (capped), and 401/404 are
 * final because repeating the same request cannot change them.
 */
object RetryPolicy {
    val DELAYS_MS = longArrayOf(2_000L, 5_000L, 10_000L)
    const val MAX_RETRY_AFTER_MS = 30_000L

    fun retryable(error: ApiException): Boolean = error.status == 429 || error.status >= 500

    fun delayMillis(
        attempt: Int,
        retryAfterSeconds: Int?,
    ): Long =
        if (retryAfterSeconds != null) {
            (retryAfterSeconds * 1000L).coerceAtMost(MAX_RETRY_AFTER_MS)
        } else {
            DELAYS_MS[attempt.coerceIn(0, DELAYS_MS.lastIndex)]
        }
}
