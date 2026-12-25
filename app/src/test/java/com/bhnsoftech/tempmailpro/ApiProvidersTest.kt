package com.bhnsoftech.tempmailpro

import com.bhnsoftech.tempmailpro.provider.ProviderHealth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApiProvidersTest {
    @Test
    fun theCatalogCarriesEachProviderState() {
        val json =
            """
            {"multiProviders":[
              {"id":"temp-mail.plus","name":"Temp-Mail.plus","status":"healthy","active":true,"latencyMs":120,"domains":["rover.info"]},
              {"id":"mail.tm","name":"Mail.tm","status":"slow","active":true,"latencyMs":4100,"domains":[]},
              {"id":"guerrilla","name":"Guerrilla Mail","status":"unhealthy","active":false,"error":"timeout","domains":[]}
            ]}
            """.trimIndent()
        val providers = Api.parseProviders(json)
        assertEquals(3, providers.size)
        assertEquals("temp-mail.plus", providers[0].id)
        assertEquals(120L, providers[0].latencyMs)
        assertEquals(listOf("rover.info"), providers[0].domains)
        assertEquals(ProviderHealth.SLOW, ProviderHealth.from(providers[1].status))
        assertEquals("timeout", providers[2].error)
        assertTrue(!providers[2].active)
    }

    @Test
    fun theLegacyShapeStillMapsToWorkingOrDown() {
        val json =
            """
            {"providers":[
              {"id":"linshi","name":"Linshi","active":true,"domains":["linshi.xyz"]},
              {"id":"custom","name":"Custom","active":false}
            ]}
            """.trimIndent()
        val providers = Api.parseProviders(json)
        assertEquals(2, providers.size)
        assertEquals(ProviderHealth.WORKING, ProviderHealth.from(providers[0].status))
        assertEquals(ProviderHealth.DOWN, ProviderHealth.from(providers[1].status))
        assertNull(providers[0].latencyMs)
    }
}
