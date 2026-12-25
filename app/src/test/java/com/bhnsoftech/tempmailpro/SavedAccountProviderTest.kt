package com.bhnsoftech.tempmailpro

import org.junit.Assert.assertEquals
import org.junit.Test

class SavedAccountProviderTest {
    private fun account(
        address: String,
        provider: String,
    ) = SavedAccount(
        address = address,
        password = "p",
        accountId = "id",
        token = "t",
        domain = address.substringAfter('@'),
        unread = 0,
        addedAt = 1L,
        provider = provider,
    )

    @Test
    fun theProviderSurvivesAJsonRoundTrip() {
        val list = listOf(account("a@rover.info", "temp-mail.plus"), account("b@linshi.xyz", "linshi"))
        assertEquals(list, SavedAccounts.parse(SavedAccounts.encode(list)))
    }

    @Test
    fun anOlderRecordWithoutAProviderStillParses() {
        val parsed = SavedAccounts.parse("""[{"address":"a@x.com","token":"t"}]""")
        assertEquals(1, parsed.size)
        assertEquals("", parsed.first().provider)
    }

    @Test
    fun savingAgainWithoutAProviderKeepsTheKnownOne() {
        val list = listOf(account("a@rover.info", "temp-mail.plus"))
        val saved = SavedAccounts.upsert(list, account("a@rover.info", ""))
        assertEquals("temp-mail.plus", saved.first().provider)
    }
}
