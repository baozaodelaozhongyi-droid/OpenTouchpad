package io.github.opentouchpad.settings

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SettingsLogicTest {

    @Before
    fun setUp() {
        SettingsUiKit.resetCardExpansionState()
    }

    @After
    fun tearDown() {
        SettingsUiKit.resetCardExpansionState()
    }

    @Test
    fun formatPadSummaryCollapsesIdenticalOpacitiesAndSplitsDistinctOnes() {
        assertEquals("280dp · 80%", formatPadSummary(280, 80, 80))
        assertEquals("280dp · 0% / 85%", formatPadSummary(280, 0, 85))
        assertEquals("320dp · 100% / 40%", formatPadSummary(320, 100, 40))
    }

    @Test
    fun formatCursorSummaryFormatsOneDecimalInUsLocale() {
        assertEquals("24dp · 1.5×", formatCursorSummary(24, 1.5f))
        assertEquals("16dp · 2.0×", formatCursorSummary(16, 2f))
    }

    @Test
    fun pixelsToDpHandlesPositiveAndNonPositiveDensity() {
        assertEquals(100, pixelsToDp(300, 3f))
        assertEquals(133, pixelsToDp(400, 3f))
        assertEquals(400, pixelsToDp(400, 0f))
        assertEquals(400, pixelsToDp(400, -1f))
    }

    @Test
    fun cardExpansionDefaultsApplyOnlyUntilMarkedInitialized() {
        assertTrue(SettingsUiKit.ensureCardDefault("appearance", defaultExpanded = true))
        assertFalse(SettingsUiKit.ensureCardDefault("ball", defaultExpanded = false))

        SettingsUiKit.markCardDefaultsInitialized()
        // Simulate user collapsing appearance before recreate: defaultExpanded must NOT re-expand it.
        SettingsUiKit.expandedCardIds.remove("appearance")
        assertFalse(SettingsUiKit.ensureCardDefault("appearance", defaultExpanded = true))

        SettingsUiKit.resetCardExpansionState()
        assertFalse(SettingsUiKit.hasInitializedCardDefaults)
        assertTrue(SettingsUiKit.ensureCardDefault("appearance", defaultExpanded = true))
    }

    @Test
    fun keepAliveSummaryStateResolvesCircuitBreakerSuggestedAndActiveCounts() {
        val paused = resolveKeepAliveSummaryState(
            forceKeepAccessibility = true,
            hasWriteSecureSettings = true,
            circuitBreakerTripped = true,
            keepAliveNotification = true,
            ignoringBatteryOptimizations = true,
        )
        assertEquals(KeepAliveSummaryKind.PAUSED_CIRCUIT_BREAKER, paused.kind)

        // Circuit breaker only pauses summary if force guard itself is active (enabled + granted)
        val notPausedWithoutPerm = resolveKeepAliveSummaryState(
            forceKeepAccessibility = true,
            hasWriteSecureSettings = false,
            circuitBreakerTripped = true,
            keepAliveNotification = false,
            ignoringBatteryOptimizations = false,
        )
        assertEquals(KeepAliveSummaryKind.SUGGESTED, notPausedWithoutPerm.kind)
        assertEquals(0, notPausedWithoutPerm.activeCount)

        val partial = resolveKeepAliveSummaryState(
            forceKeepAccessibility = false,
            hasWriteSecureSettings = true,
            circuitBreakerTripped = false,
            keepAliveNotification = true,
            ignoringBatteryOptimizations = true,
        )
        assertEquals(KeepAliveSummaryKind.ACTIVE, partial.kind)
        assertEquals(2, partial.activeCount)
        assertEquals(KEEP_ALIVE_STRATEGY_COUNT, partial.totalCount)

        val allThree = resolveKeepAliveSummaryState(
            forceKeepAccessibility = true,
            hasWriteSecureSettings = true,
            circuitBreakerTripped = false,
            keepAliveNotification = true,
            ignoringBatteryOptimizations = true,
        )
        assertEquals(KeepAliveSummaryKind.ACTIVE, allThree.kind)
        assertEquals(3, allThree.activeCount)
    }
}
