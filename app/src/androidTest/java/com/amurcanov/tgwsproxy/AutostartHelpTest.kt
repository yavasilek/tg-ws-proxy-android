package com.amurcanov.tgwsproxy

import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.provider.Settings
import androidx.test.platform.app.InstrumentationRegistry
import com.amurcanov.tgwsproxy.ui.autostartFirmwareHint
import com.amurcanov.tgwsproxy.ui.openAutostartAppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AutostartHelpTest {
    @Test fun choosesFirmwareHintFromBrandOrManufacturer() {
        assertEquals(R.string.autostart_help_xiaomi, autostartFirmwareHint(" Xiaomi ", "android"))
        assertEquals(R.string.autostart_help_xiaomi, autostartFirmwareHint("unknown", "POCO"))
        assertEquals(R.string.autostart_help_huawei, autostartFirmwareHint("Huawei", "HONOR"))
        assertEquals(R.string.autostart_help_oem, autostartFirmwareHint("unknown", "oneplus"))
        assertEquals(R.string.autostart_help_oem, autostartFirmwareHint("Vivo", "iQOO"))
        assertEquals(R.string.autostart_help_samsung, autostartFirmwareHint("samsung", "samsung"))
        assertNull(autostartFirmwareHint("Google", "google"))
    }

    @Test fun opensAndroidAppDetailsForThisPackage() {
        val context = RecordingSettingsContext()
        openAutostartAppSettings(context)

        val intent = context.intents.single()
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
        assertEquals("package:${context.packageName}", intent.dataString)
        assertNull(intent.component)
    }

    @Test fun fallsBackToGeneralSettingsWhenAppDetailsCannotOpen() {
        for (failure in listOf(ActivityNotFoundException(), SecurityException())) {
            val context = RecordingSettingsContext(failure)
            openAutostartAppSettings(context)

            assertEquals(
                listOf(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Settings.ACTION_SETTINGS),
                context.intents.map { it.action }
            )
        }
    }

    private class RecordingSettingsContext(
        private val appDetailsFailure: RuntimeException? = null
    ) : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
        val intents = mutableListOf<Intent>()

        override fun startActivity(intent: Intent) {
            intents.add(intent)
            if (intent.action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS) {
                appDetailsFailure?.let { throw it }
            }
        }
    }
}
