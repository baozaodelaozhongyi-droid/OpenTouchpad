package io.github.opentouchpad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceRecoveryTest {
    private val pkg = "io.github.opentouchpad"
    private val cls = "io.github.opentouchpad.TouchpadService"
    private val fullName = "$pkg/$cls"
    private val shortName = "$pkg/.TouchpadService"

    @Test
    fun remindsWhenDisconnectedAndListedInCanonicalShortOrWhitespaceForms() {
        val matchingValues = listOf(
            fullName,
            shortName,
            " $shortName ",
            "com.example.other/.OtherService : $fullName : com.example.b/com.example.b.Svc",
            ":: \t$shortName\n ::",
        )
        for (raw in matchingValues) {
            assertTrue(
                "Expected reminder for enabled services '$raw'",
                ServiceRecovery.shouldRemindDisconnected(
                    recoveryEnabled = true,
                    serviceConnected = false,
                    hasNotificationPermission = true,
                    packageName = pkg,
                    serviceClassName = cls,
                    readEnabledServices = { SecureSettingsReadResult.Success(raw) },
                ),
            )
        }
    }

    @Test
    fun staysSilentOnReadFailureNullOrVoluntaryDisable() {
        val silentResults = listOf(
            SecureSettingsReadResult.Failure(SecurityException("denied")),
            AccessibilityKeepAlive.interpretRawEnabledServicesRead(null),
            SecureSettingsReadResult.Success(""),
            SecureSettingsReadResult.Success("   :::   "),
            SecureSettingsReadResult.Success("com.example.other/.OtherService"),
            SecureSettingsReadResult.Success("$pkg.other/.TouchpadService"),
        )
        for (result in silentResults) {
            assertFalse(
                "Expected silent result for $result",
                ServiceRecovery.shouldRemindDisconnected(
                    recoveryEnabled = true,
                    serviceConnected = false,
                    hasNotificationPermission = true,
                    packageName = pkg,
                    serviceClassName = cls,
                    readEnabledServices = { result },
                ),
            )
        }
    }

    @Test
    fun gatesBeforeReadingSecureSettingsWhenDisabledConnectedOrMissingPermission() {
        var reads = 0
        val reader = {
            reads++
            SecureSettingsReadResult.Success(fullName)
        }

        assertFalse(
            ServiceRecovery.shouldRemindDisconnected(
                recoveryEnabled = false,
                serviceConnected = false,
                hasNotificationPermission = true,
                packageName = pkg,
                serviceClassName = cls,
                readEnabledServices = reader,
            ),
        )
        assertFalse(
            ServiceRecovery.shouldRemindDisconnected(
                recoveryEnabled = true,
                serviceConnected = true,
                hasNotificationPermission = true,
                packageName = pkg,
                serviceClassName = cls,
                readEnabledServices = reader,
            ),
        )
        assertFalse(
            ServiceRecovery.shouldRemindDisconnected(
                recoveryEnabled = true,
                serviceConnected = false,
                hasNotificationPermission = false,
                packageName = pkg,
                serviceClassName = cls,
                readEnabledServices = reader,
            ),
        )
        assertEquals("Gated checks must not query Settings.Secure", 0, reads)
    }
}
