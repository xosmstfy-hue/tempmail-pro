package com.bhnsoftech.tempmailpro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.UnknownHostException

/** Locks the recovery path: a 401 must replace the address instead of ending on an error screen. */
class SessionRecoveryContractTest {
    private val main = File("src/main/java/com/bhnsoftech/tempmailpro/MainActivity.kt").readText()
    private val res = File("src/main/res")

    @Test
    fun aDeadSessionIsCaughtBeforeTheErrorScreen() {
        assertTrue(main.contains("SessionRecovery.isDeadSession(t)"))
        val recovery = main.indexOf("recoverDeadAddress()")
        val error = main.indexOf("showError(describe(t))")
        assertTrue("recovery must be reached from the catch", recovery in 0 until error)
    }

    @Test
    fun theReplacementUsesFreshDomainsNotTheCache() {
        assertTrue("the inbox asks the shared recovery", main.contains("SessionRecovery.recover(prefs)"))
        val recovery = File("src/main/java/com/bhnsoftech/tempmailpro/SessionRecovery.kt").readText()
        assertTrue(recovery.contains("DomainStore.refresh(prefs)"))
        assertTrue("the old domain must be skipped", recovery.contains("candidate(domains, deadDomain"))
        assertTrue(recovery.contains("prefs.address?.substringAfter('@', \"\")"))
    }

    @Test
    fun theReplacementIsRegisteredAndStored() {
        val recovery = File("src/main/java/com/bhnsoftech/tempmailpro/SessionRecovery.kt").readText()
        assertTrue(recovery.contains("Api.createAccount(address, password)"))
        assertTrue(recovery.contains("Api.login(address, password)"))
        assertTrue(recovery.contains("prefs.saveAccount(address, password, accountId, token"))
    }

    @Test
    fun theUserIsToldWhatHappened() {
        assertTrue(main.contains("R.string.recovering_address"))
        assertTrue(main.contains("getString(R.string.recovered_address, address)"))
        assertTrue(main.contains("R.string.error_session_expired"))
    }

    @Test
    fun recoveryRunsOnceAtATime() {
        assertTrue(main.contains("if (recovering) return"))
        assertTrue(main.contains("recovering = false"))
    }

    @Test
    fun theErrorScreenOffersANewAddressInsteadOfARetry() {
        assertTrue(main.contains("actionLabel: Int = R.string.retry"))
        assertTrue(main.contains("retryButton.setText(actionLabel)"))
        assertTrue(
            main.contains(
                "showError(getString(R.string.error_session_expired), R.string.new_address) { confirmNewAddress() }",
            ),
        )
    }

    @Test
    fun everyLocaleExplainsTheDeadAddress() {
        listOf("values", "values-ar", "values-ru").forEach { locale ->
            val text = File(res, "$locale/strings.xml").readText()
            listOf("recovering_address", "recovered_address", "error_session_expired").forEach { key ->
                assertTrue("$locale missing $key", text.contains("name=\"$key\""))
            }
        }
    }

    @Test
    fun theSheetAndTheRecoveryShareTheirGenerators() {
        val sheet = File("src/main/java/com/bhnsoftech/tempmailpro/CustomAddressSheet.kt").readText()
        assertTrue(sheet.contains("SessionRecovery.randomName()"))
        assertTrue(sheet.contains("SessionRecovery.randomPassword()"))
        assertTrue("one charset, one place", !sheet.contains("ABCDEFGHJKLMNPQRSTUVWXYZ"))
    }

    @Test
    fun onlyUnauthorizedIsRecoverable() {
        assertTrue(SessionRecovery.isDeadSession(ApiException(401, "x")))
        assertTrue(!SessionRecovery.isDeadSession(IOException("offline")))
        assertTrue(!SessionRecovery.isDeadSession(UnknownHostException("dns")))
        assertTrue(!SessionRecovery.isDeadSession(ApiException(403, "forbidden")))
        assertEquals(401, ApiException(401, "x").status)
    }
}
