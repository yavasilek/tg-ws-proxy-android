package com.amurcanov.tgwsproxy

import android.content.ActivityNotFoundException
import android.content.Intent
import com.amurcanov.tgwsproxy.ui.TelegramClient
import com.amurcanov.tgwsproxy.ui.automaticClient
import com.amurcanov.tgwsproxy.ui.launchProxy
import org.junit.Assert.*
import org.junit.Test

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
