package com.amurcanov.tgwsproxy

import android.content.ClipData
import android.content.ClipDescription
import android.os.Build
import android.os.Parcel
import com.amurcanov.tgwsproxy.ui.proxyLinkClipboardClip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProxyClipboardTest {
    @Test fun copiesFullLinkAndMarksItSensitiveOnSupportedAndroidVersions() {
        val url = "https://t.me/proxy?server=127.0.0.1&port=1443&secret=dd${"a1".repeat(16)}"
        val parcel = Parcel.obtain()
        val clip = try {
            proxyLinkClipboardClip(url).writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            ClipData.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }

        assertEquals(url, clip.getItemAt(0).text.toString())
        assertTrue(clip.description.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            assertTrue(clip.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            assertTrue(clip.description.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
        }
    }
}
