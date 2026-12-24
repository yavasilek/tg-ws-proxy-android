package com.amurcanov.tgwsproxy

import android.content.ComponentName
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecurityDefaultsTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val engine = stringPreferencesKey("engine_options_v1")
    private val autoStart = booleanPreferencesKey("auto_start_on_boot")

    @Test fun delayedBootOnFreshInstallOrAfterForceStopDoesNotStartTheProxy() {
        assertFalse(shouldHandleBoot(null, 10, installedBeforeBoot = false))
        assertFalse(shouldHandleBoot(10, 10, installedBeforeBoot = true))
        assertFalse(shouldHandleBoot(null, -1, installedBeforeBoot = false))
    }

    @Test fun realRebootWorksForExistingInstallsAndSurvivesClockChanges() {
        assertTrue(shouldHandleBoot(null, 10, installedBeforeBoot = true))
        assertTrue(shouldHandleBoot(10, 11, installedBeforeBoot = true))
        assertTrue(shouldHandleBoot(10, 11, installedBeforeBoot = false))
    }

    @Test fun defaultTransportDoesNotDowngrade() = runBlocking {
        val preferences = FreshInstallDefaults(context).migrate(emptyPreferences())
        val options = EngineOptions.fromJson(requireNotNull(preferences[engine]))
        assertFalse(options.noSecure)
        assertFalse(options.cfPort80Fallback)
    }

    @Test fun backupOmitsSecretAndKeepsExplicitChoices() = runBlocking {
        val secret = stringPreferencesKey("secret_key")
        val port = stringPreferencesKey("port")
        val boot = androidx.datastore.preferences.core.intPreferencesKey("last_handled_boot")
        for (fallback in listOf(true, false)) {
            val old = preferencesOf(
                secret to "local-only",
                boot to 9,
                port to "8443",
                autoStart to false,
                engine to EngineOptions(cfPort80Fallback = fallback).toJson()
            )
            val migrated = FreshInstallDefaults(context).migrate(backupPreferences(old))
            assertNull(migrated[secret])
            assertNull(migrated[boot])
            assertEquals("local-only", old[secret])
            assertEquals("8443", migrated[port])
            assertEquals(false, migrated[autoStart])
            assertEquals(old[engine], migrated[engine])
        }
    }

    @Suppress("DEPRECATION")
    @Test fun bootReceiverIsPrivate() {
        val component = ComponentName(context, BootReceiver::class.java)
        assertFalse(context.packageManager.getReceiverInfo(component, 0).exported)
    }
}
