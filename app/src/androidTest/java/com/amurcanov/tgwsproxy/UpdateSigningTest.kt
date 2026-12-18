package com.amurcanov.tgwsproxy

import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateSigningTest {
    private val original = listOf(ORIGINAL_CERT_SHA256)
    private val rotated = original + PRODUCTION_CERT_SHA256
    private val foreign = "de".repeat(32)

    @Test fun olderAndroidRequiresOriginalSignerEvenAfterRotation() {
        for (sdk in 21..32) {
            for (code in listOf(144L, 145L, 146L)) {
                assertTrue(acceptsUpdateSigners(sdk, code, original, original))
                assertFalse(acceptsUpdateSigners(sdk, code, original, rotated))
            }
        }
    }

    @Test fun android13SupportsSkippedBridgeOsUpgradeAndRepeatedUpdates() {
        for (sdk in listOf(33, 34, 35, 36)) {
            assertTrue(acceptsUpdateSigners(sdk, 144, original, original))
            assertFalse(acceptsUpdateSigners(sdk, 144, original, rotated))
            assertTrue(acceptsUpdateSigners(sdk, 145, original, rotated))
            assertTrue(acceptsUpdateSigners(sdk, 146, original, rotated))
            assertTrue(acceptsUpdateSigners(sdk, 146, rotated, rotated))
            assertFalse(acceptsUpdateSigners(sdk, 145, original, original))
            assertFalse(acceptsUpdateSigners(sdk, 146, rotated, original))
        }
    }

    @Test fun rejectUntrustedSignersIncompleteHistoriesAndUnexpectedRotations() {
        val invalid = listOf(
            emptyList(), listOf(foreign), listOf(PRODUCTION_CERT_SHA256),
            rotated.reversed(), original + foreign, listOf(foreign) + rotated,
            original + original, rotated + foreign
        )
        for (sdk in listOf(21, 28, 32, 33, 36)) {
            val expected = if (sdk >= 33) rotated else original
            for (history in invalid) {
                assertFalse(acceptsUpdateSigners(sdk, 146, history, expected))
                assertFalse(acceptsUpdateSigners(sdk, 146, original, history))
                assertFalse(acceptsUpdateSigners(sdk, 146, history, history))
            }
        }
    }

    @Suppress("DEPRECATION")
    @Test fun packageManagerReportsConsistentHistoryForInstalledAndArchivedApk() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val pm = context.packageManager
        val sdk = Build.VERSION.SDK_INT
        val flags = if (sdk >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val installed = pm.getPackageInfo(context.packageName, flags).signerHistory()
        val path = InstrumentationRegistry.getArguments().getString("candidateApk")
        val archive = checkNotNull(pm.getPackageArchiveInfo(path ?: context.applicationInfo.sourceDir, flags))
        val history = archive.signerHistory()
        assertEquals(if (path == null) context.packageName else "com.yavasilek.tgwsproxy", archive.packageName)
        assertTrue(history.all { it.matches(Regex("[a-f0-9]{64}")) })
        if (path == null) {
            // Development devices may use a different debug keystore.
            assertEquals(installed, history)
        } else {
            val code = PackageInfoCompat.getLongVersionCode(archive)
            assertTrue(acceptsUpdateSigners(sdk, code, original, history))
            // Simulate the GET_SIGNATURES view used through 1.3.13.
            val legacy = checkNotNull(pm.getPackageArchiveInfo(path, PackageManager.GET_SIGNATURES))
            assertEquals(original, legacy.signatures?.map { signature ->
                java.security.MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
                    .joinToString("") { "%02x".format(it) }
            })
        }
    }
}
