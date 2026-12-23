package com.amurcanov.tgwsproxy

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ConnectionSettingsTest {
    private val local = ConnectionSettings("127.0.0.1", "1443", 4, true, "", true, false, emptyMap(), "{}")
    private val key = "bA".repeat(16)

    @Test fun neverBuildLinkFromAPlaceholderOrInvalidEndpoint() {
        for (input in listOf("", "LOADING", "０".repeat(32), "x".repeat(32))) {
            assertNull(local.telegramLink(input))
        }
        for (host in listOf("", "1.2.3", "1.2.3.4.5", "00.2.3.4", "256.0.0.1", "1.2.3.4&port=99")) {
            assertNull(local.copy(bindIp = host).telegramLink(key))
        }
        for (port in listOf("", "0", "-1", "65536", "١٢٣")) {
            assertNull(local.copy(port = port).telegramLink(key))
        }
    }

    @Test fun linkUsesTheValidatedLocalEndpointAndSelectedMode() {
        assertEquals("https://t.me/proxy?server=127.0.0.1&port=1443&secret=dd$key",
            local.copy(bindIp = "0.0.0.0").telegramLink(key))
        val settings = local.copy(port = "65535", engineJson = EngineOptions(fakeTls = "a.test").toJson())
        assertEquals("https://t.me/proxy?server=127.0.0.1&port=65535&secret=ee${key}612e74657374",
            settings.telegramLink(key))
    }

    @Test fun onlyActiveDcOverridesAreValidatedAndPassedToTheService() {
        val custom = local.copy(dcAuto = false, addresses = mapOf(2 to "127.0.0.2", -2 to "bad", 4 to ""))
        assertEquals("2:127.0.0.2", custom.dcList())
        assertNull(custom.validationError())
        assertEquals(R.string.invalid_address, custom.copy(experimental = true).validationError())
        assertEquals("", custom.copy(dcAuto = true).dcList())
        assertEquals("dc203m", dcKeys.getValue(-203).name)
    }

    @Test fun simultaneousClientsObserveTheSameKeyAndSavingSettingsDoesNotRotateIt() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val stores = List(8) { SettingsStore(context) }
        val keys = stores.map { async { it.secretKey.first() } }.awaitAll().distinct()
        assertNotNull(validSecret(keys.single()))
        val store = stores.first()
        store.saveConnection(store.connection.first())
        assertEquals(keys.single(), store.secretKey.first())
    }
}
