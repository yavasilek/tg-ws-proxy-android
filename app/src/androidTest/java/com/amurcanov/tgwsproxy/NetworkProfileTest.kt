package com.amurcanov.tgwsproxy

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class NetworkProfileTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun routeKeysArePrivateStableAndBounded() {
        val dir = File(context.cacheDir, UUID.randomUUID().toString())
        try {
            val wifi = NetworkProfile.file(dir, "wifi|192.0.2.100")
            assertFalse(wifi.name.contains("192.0.2.100"))
            assertEquals(wifi, NetworkProfile.file(dir, "wifi|192.0.2.100"))
            assertNotEquals(wifi, NetworkProfile.file(dir, "vpn|192.0.2.100"))
            assertNotEquals(wifi, NetworkProfile.file(dir, "cell|12345"))
            wifi.writeText("{}")
            wifi.setLastModified(1000L)
            repeat(25) { NetworkProfile.file(dir, "test-" + it).writeText("{}") }
            assertFalse(wifi.exists())
            assertEquals(16, dir.listFiles().orEmpty().count { it.extension == "json" })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun optionalProfileUsesPrivateStorageAndNativeBinding() {
        val path = NetworkProfile.path(context)
        if (path.isNotEmpty()) {
            assertEquals(context.noBackupFilesDir, File(path).parentFile?.parentFile)
            assertTrue(File(path).name.matches(Regex("[A-Za-z0-9_-]{43}[.]json")))
        }
        NativeProxy.setNetworkProfile(path)
        NativeProxy.setNetworkProfile("")
    }
}
