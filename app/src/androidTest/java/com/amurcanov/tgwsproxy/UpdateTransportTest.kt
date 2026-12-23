package com.amurcanov.tgwsproxy

import java.io.ByteArrayInputStream
import java.net.URL
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateTransportTest {
    private val hash = "ab".repeat(32)

    private fun release(version: String = "1.3.18", size: Any = 128L, digest: String = "sha256:$hash"): JSONObject {
        val name = "tg-ws-proxy-android-$version-universal.apk"
        val download = "https://github.com/yavasilek/tg-ws-proxy-android/releases/download/v$version/$name"
        val asset = JSONObject()
            .put("state", "uploaded").put("name", name).put("browser_download_url", download)
            .put("size", size).put("digest", digest)
        return JSONObject().put("tag_name", "v$version").put("assets", JSONArray().put(asset))
    }

    @Test fun validMetadataIsRequiredBeforeDownloading() {
        assertNotNull(release(size = MAX_UPDATE_APK_BYTES).toAppReleaseInfo())
        assertNull(release(digest = hash).toAppReleaseInfo())
        assertNull(release(size = "128").toAppReleaseInfo())
        assertNull(release(size = 128.5).toAppReleaseInfo())
        assertNull(release(version = "2147483648.3.18").toAppReleaseInfo())
        val info = checkNotNull(release().toAppReleaseInfo())
        assertFalse(info.copy(apkUrl = "https://github.com/other.apk").isValidUpdate())
        assertFalse(info.copy(size = 0).isValidUpdate())
    }

    @Test fun redirectsStayOnKnownHttpsHosts() {
        assertTrue(URL("https://release-assets.githubusercontent.com/file?token=example").isUpdateDownloadUrl())
        assertTrue(URL("https://objects.githubusercontent.com:443/file").isUpdateDownloadUrl())
        for (url in listOf(
            "http://github.com/file", "https://github.com.example.org/file",
            "https://user@github.com/file", "https://github.com:8443/file"
        )) {
            assertFalse(url, URL(url).isUpdateDownloadUrl())
        }
    }

    @Test fun metadataLimitCountsBytesAcrossReads() = runBlocking {
        val text = "я".repeat(9_000)
        val bytes = text.toByteArray()
        assertEquals(text, ByteArrayInputStream(bytes).readReleaseMetadata(bytes.size))
        val result = runCatching { ByteArrayInputStream(bytes).readReleaseMetadata(bytes.size - 1) }
        assertTrue(result.exceptionOrNull() is IllegalStateException)
    }
}
