package com.amurcanov.tgwsproxy

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppUpdateTest {
    @Test fun automaticCheckIsDueAfterTheConfiguredInterval() {
        val hour = 60 * 60 * 1000L
        val now = 20 * hour
        assertEquals(0L, updateCheckDelay(0L, now, 12 * hour))
        assertEquals(0L, updateCheckDelay(now + hour, now, 12 * hour))
        assertEquals(11 * hour, updateCheckDelay(now - hour, now, 12 * hour))
        assertEquals(0L, updateCheckDelay(now - 12 * hour, now, 12 * hour))
    }

    private val digest = "ab".repeat(32)
    private val url = "https://github.com/yavasilek/tg-ws-proxy-android/releases/download/v1.3.7/tg-ws-proxy-android-1.3.7-universal.apk"

    private fun asset() = JSONObject()
        .put("name", "tg-ws-proxy-android-1.3.7-universal.apk")
        .put("state", "uploaded")
        .put("browser_download_url", url)
        .put("size", 5_600_000)
        .put("digest", "sha256:$digest")

    private fun release(asset: JSONObject = asset()) = JSONObject()
        .put("tag_name", "v1.3.7")
        .put("assets", JSONArray().put(asset))

    @Test fun acceptsUploadedUniversalApkFromPublishedRelease() {
        assertEquals(AppReleaseInfo("v1.3.7", url, 5_600_000, digest), release().toAppReleaseInfo())
    }

    @Test fun rejectsNonInstallableAndUntrustedReleases() {
        assertNull(release().put("draft", true).toAppReleaseInfo())
        assertNull(release().put("prerelease", true).toAppReleaseInfo())
        assertNull(release().put("assets", JSONArray()).toAppReleaseInfo())
        assertNull(release(asset().put("digest", "")).toAppReleaseInfo())
        assertNull(release(asset().put("browser_download_url", "https://example.com/app.apk")).toAppReleaseInfo())
        assertNull(release(asset().put("size", MAX_UPDATE_APK_BYTES + 1)).toAppReleaseInfo())
    }
}
