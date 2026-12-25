package com.bhnsoftech.tempmailpro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RetryPolicyTest {
    @Test
    fun transientFailuresAreRetryable() {
        assertTrue(RetryPolicy.retryable(ApiException(429, "slow down")))
        assertTrue(RetryPolicy.retryable(ApiException(500, "boom")))
        assertTrue(RetryPolicy.retryable(ApiException(503, "overloaded")))
    }

    @Test
    fun authAndNotFoundAreFinal() {
        assertFalse(RetryPolicy.retryable(ApiException(401, "expired")))
        assertFalse(RetryPolicy.retryable(ApiException(404, "gone")))
        assertFalse(RetryPolicy.retryable(ApiException(422, "invalid")))
    }

    @Test
    fun theBackoffIsTwoThenFiveThenTenSeconds() {
        assertEquals(2_000L, RetryPolicy.delayMillis(0, null))
        assertEquals(5_000L, RetryPolicy.delayMillis(1, null))
        assertEquals(10_000L, RetryPolicy.delayMillis(2, null))
    }

    @Test
    fun retryAfterWinsAndIsCapped() {
        assertEquals(7_000L, RetryPolicy.delayMillis(0, 7))
        assertEquals(RetryPolicy.MAX_RETRY_AFTER_MS, RetryPolicy.delayMillis(0, 3_600))
    }
}
