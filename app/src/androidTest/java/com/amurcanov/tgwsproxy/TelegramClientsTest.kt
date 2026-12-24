package com.amurcanov.tgwsproxy

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import androidx.test.platform.app.InstrumentationRegistry
import com.amurcanov.tgwsproxy.ui.TelegramClient
import com.amurcanov.tgwsproxy.ui.automaticClient
import com.amurcanov.tgwsproxy.ui.discoverTelegramClients
import com.amurcanov.tgwsproxy.ui.launchProxy
import org.junit.Assert.*
import org.junit.Test
import org.xmlpull.v1.XmlPullParser

class TelegramClientsTest {
    private val play = TelegramClient("org.telegram.messenger", "Telegram")
    private val direct = TelegramClient("org.telegram.messenger.web", "Telegram")
    private val beta = TelegramClient("org.telegram.messenger.beta", "Telegram Beta")
    private val url = "https://t.me/proxy?server=127.0.0.1&port=1443&secret=dd${"ab".repeat(16)}"

    @Test fun allOfficialDistributionsCanLaunchDirectly() {
        for (client in listOf(play, direct, beta)) {
            assertEquals(client, listOf(client).automaticClient())
        }
    }

    @Test fun multipleClientsOrAnUnknownHandlerRequireExplicitSelection() {
        assertNull(emptyList<TelegramClient>().automaticClient())
        assertNull(listOf(play, direct).automaticClient())
        assertNull(listOf(TelegramClient("other.app", "Telegram")).automaticClient())
    }

    @Test fun installedAndUnlistedClientsAreBothSelectableWithoutDisclosingTheKey() {
        val fork = TelegramClient("other.app", "Telegram")
        val clients = discoverTelegramClients(
            installedLabel = { if (it == direct.packageName) direct.label else null },
            proxyHandlers = { probe ->
                assertEquals(Intent.ACTION_VIEW, probe.action)
                assertEquals("tg://proxy", probe.dataString)
                assertNull(probe.extras)
                listOf(fork, direct, fork)
            },
        )
        assertEquals(listOf(direct, fork), clients)
        assertNull(clients.automaticClient())
        val attempts = mutableListOf<Intent>()
        assertTrue(clients.last().launchProxy(url) { attempts.add(it) })
        assertEquals(fork.packageName, attempts.single().`package`)
    }

    @Test fun duplicateMatchesDoNotForceAChooserAndARestrictedQueryKeepsKnownClients() {
        val installed = { name: String ->
            when (name) {
                play.packageName -> throw SecurityException()
                beta.packageName -> beta.label
                else -> throw PackageManager.NameNotFoundException()
            }
        }
        assertEquals(beta, discoverTelegramClients(installed) { listOf(beta, beta) }.automaticClient())
        assertEquals(beta, discoverTelegramClients(installed) { throw SecurityException() }.automaticClient())
    }

    @Test fun mergedManifestAllowsOfficialPackagesAndNativeProxyDiscovery() {
        val assets = InstrumentationRegistry.getInstrumentation().targetContext.assets
        val android = "http://schemas.android.com/apk/res/android"
        val packages = mutableSetOf<String>()
        var proxy = false
        assets.openXmlResourceParser("AndroidManifest.xml").use { xml ->
            var queries = false
            while (xml.next() != XmlPullParser.END_DOCUMENT) {
                if (xml.eventType == XmlPullParser.END_TAG && xml.name == "queries") break
                if (xml.eventType != XmlPullParser.START_TAG) continue
                if (xml.name == "queries") queries = true
                if (!queries) continue
                if (xml.name == "package") packages += xml.getAttributeValue(android, "name")
                if (xml.name == "data" && xml.getAttributeValue(android, "scheme") == "tg" &&
                    xml.getAttributeValue(android, "host") == "proxy") proxy = true
            }
        }
        for (client in listOf(play, direct, beta)) assertTrue(client.packageName in packages)
        assertTrue(proxy)
    }

    @Test fun opensNativeLinkFirstWithExactLocalEndpointAndSecret() {
        for (link in listOf(url, url.replace("secret=dd", "secret=ee") + "612e74657374")) {
            val calls = mutableListOf<Intent>()
            assertTrue(direct.launchProxy(link) { calls.add(it) })
            val intent = calls.single()
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals(direct.packageName, intent.`package`)
            assertEquals("tg://proxy?" + link.substringAfter('?'), intent.dataString)
        }
    }

    @Test fun olderClientGetsHttpsFallbackRestrictedToTheSamePackage() {
        val attempts = mutableListOf<Intent>()
        assertTrue(play.launchProxy(url) {
            attempts.add(it)
            if (it.scheme == "tg") throw ActivityNotFoundException()
        })
        assertEquals(listOf("tg", "https"), attempts.map { it.scheme })
        assertTrue(attempts.all { it.`package` == play.packageName })
        assertEquals(url, attempts.last().dataString)
    }

    @Test fun blockedOrRemovedClientNeverSendsTheLinkToTheBrowser() {
        val attempts = mutableListOf<Intent>()
        assertFalse(beta.launchProxy(url) {
            attempts.add(it)
            if (it.scheme == "tg") throw SecurityException()
            throw ActivityNotFoundException()
        })
        assertEquals(2, attempts.size)
        assertTrue(attempts.all { it.`package` == beta.packageName })
    }
}
