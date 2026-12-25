package com.bhnsoftech.tempmailpro

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The failure text names the provider and never exposes a bare status code. */
class ProviderErrorTextTest {
    private fun arabic() = File("src/main/res/values-ar/strings.xml").readText()

    @Test
    fun everyProviderFailureNamesTheProvider() {
        val ar = arabic()
        listOf(
            "error_provider_generic",
            "error_provider_status",
            "error_provider_not_found",
            "error_provider_busy",
            "error_provider_offline",
            "error_provider_session",
        ).forEach { name ->
            assertTrue("$name is missing", ar.contains("name=\"$name\""))
        }
        assertTrue(ar.contains("%1\$s"))
        assertTrue(ar.contains("أعد المحاولة"))
    }

    @Test
    fun theInboxNoLongerPrintsTheRawHttpCode() {
        val main = File("src/main/java/com/bhnsoftech/tempmailpro/MainActivity.kt").readText()
        val sheet = File("src/main/java/com/bhnsoftech/tempmailpro/CustomAddressSheet.kt").readText()
        assertFalse(main.contains("(HTTP "))
        assertFalse(sheet.contains("(HTTP "))
        assertTrue(main.contains("Failures.message("))
        assertTrue(sheet.contains("Failures.message("))
    }
}
