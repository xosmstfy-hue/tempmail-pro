package com.bhnsoftech.tempmailpro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Guards the wiring: the sweep decides by status, the workers retry, and the countdown exists in every locale. */
class RateLimitContractTest {
    private fun source(path: String): String = File(path).readText()

    private fun strings(folder: String): Map<String, String> {
        val file = File("src/main/res/$folder/strings.xml")
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        return (0 until nodes.length).associate { i ->
            val node = nodes.item(i)
            node.attributes.getNamedItem("name").nodeValue to node.textContent
        }
    }

    @Test
    fun theInboxReadsTheSharedOutcomeInsteadOfCatchingEverythingAsDead() {
        val inbox = source("src/main/java/com/bhnsoftech/tempmailpro/InboxFetch.kt")
        assertTrue(inbox.contains("InboxFetch.outcome(") || inbox.contains("outcome(failure"))
        assertTrue(inbox.contains("Outcome.SKIP"))
        assertTrue(inbox.contains("SessionRecovery.isDeadSession"))
    }

    @Test
    fun bothWorkersRetryTransientFailures() {
        listOf("MailPollWorker.kt", "WidgetSyncWorker.kt").forEach { name ->
            val text = source("src/main/java/com/bhnsoftech/tempmailpro/$name")
            assertTrue("$name must retry", text.contains("Result.retry()"))
            assertTrue("$name must skip dead sessions", text.contains("SessionRecovery.isDeadSession"))
        }
    }

    @Test
    fun theInboxReschedulesAfterAThrottledAnswer() {
        val main = source("src/main/java/com/bhnsoftech/tempmailpro/MainActivity.kt")
        val failures = source("src/main/java/com/bhnsoftech/tempmailpro/Failures.kt")
        assertTrue(failures.contains("RateLimit.isThrottled(t)"))
        assertTrue(main.contains("scheduleAutoRefresh(RateLimit.delayMillis(t))"))
        assertTrue(failures.contains("R.string.error_provider_busy"))
    }

    @Test
    fun theCountdownCarriesTheSecondsInEveryLocale() {
        listOf("values", "values-ar", "values-ru").forEach { folder ->
            val text = strings(folder)["error_rate_limited_seconds"]
            assertTrue("$folder is missing the countdown", text != null)
            assertTrue("$folder lost the placeholder", text!!.contains("%1\$d"))
        }
    }

    @Test
    fun theApiReadsRetryAfter() {
        val api = source("src/main/java/com/bhnsoftech/tempmailpro/Api.kt")
        assertTrue(api.contains("getHeaderField(\"Retry-After\")"))
        assertEquals(45, Api.retryAfter("45"))
    }
}
