package com.bhnsoftech.tempmailpro

import com.bhnsoftech.tempmailpro.provider.BackendProvider
import com.bhnsoftech.tempmailpro.provider.CustomDomainProvider
import com.bhnsoftech.tempmailpro.provider.GuerrillaProvider
import com.bhnsoftech.tempmailpro.provider.LinshiProvider
import com.bhnsoftech.tempmailpro.provider.ProviderHealth
import com.bhnsoftech.tempmailpro.provider.Providers
import com.bhnsoftech.tempmailpro.provider.TempMailPlusProvider
import com.bhnsoftech.tempmailpro.provider.TempmEmailProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderRegistryTest {
    private fun account(
        address: String,
        provider: String = "",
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
    fun everyDomainRoutesToItsOwnProvider() {
        assertEquals(TempMailPlusProvider, Providers.forDomain("rover.info"))
        assertEquals(TempMailPlusProvider, Providers.forDomain("ROVER.INFO"))
        assertEquals(LinshiProvider, Providers.forDomain("linshi.xyz"))
        assertEquals(TempmEmailProvider, Providers.forDomain("tempm.email"))
        assertEquals(GuerrillaProvider, Providers.forDomain("grr.la"))
        assertNull(Providers.forDomain("unknown.example"))
    }

    @Test
    fun aStoredProviderWinsOverTheDomain() {
        val bound = account("user@rover.info", provider = "linshi")
        assertEquals(LinshiProvider, Providers.of(bound))
    }

    @Test
    fun anAddressWithoutAStoredProviderFallsBackToItsDomain() {
        assertEquals(TempMailPlusProvider, Providers.of(account("user@rover.info")))
        assertEquals(GuerrillaProvider, Providers.of(account("user@sharklasers.com")))
    }

    @Test
    fun anUnknownAddressUsesTheNeutralBackendProvider() {
        assertEquals(BackendProvider, Providers.of(account("user@nothing.example")))
        assertEquals(BackendProvider, Providers.of(null))
        assertEquals("TempMail Pro", Providers.displayName(null))
    }

    @Test
    fun newAddressesAreOnlyOfferedByRealProviders() {
        val ids = Providers.selectable().map { it.id }
        assertTrue(ids.contains(TempMailPlusProvider.id))
        assertFalse(ids.contains(CustomDomainProvider.id))
        assertFalse(ids.contains(BackendProvider.id))
        assertFalse(ids.contains("mail.gw"))
    }

    @Test
    fun healthLabelsMatchTheThreeVisibleStates() {
        assertEquals(ProviderHealth.WORKING, ProviderHealth.from("healthy"))
        assertEquals(ProviderHealth.SLOW, ProviderHealth.from("slow"))
        assertEquals(ProviderHealth.SLOW, ProviderHealth.from("degraded"))
        assertEquals(ProviderHealth.DOWN, ProviderHealth.from("unhealthy"))
        assertEquals(ProviderHealth.DOWN, ProviderHealth.from("unavailable"))
        assertEquals(ProviderHealth.UNKNOWN, ProviderHealth.from(null))
    }
}
