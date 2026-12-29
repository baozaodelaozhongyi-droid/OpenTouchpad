package io.github.opentouchpad

import org.junit.Assert.assertEquals
import org.junit.Test

class TargetScanTimingTest {
    @Test
    fun firstEventAndRegularExtensionDebounceBy90Ms() {
        assertEquals(1_090L, TargetScanTiming.resolveDebouncedDeadlineUptimeMs(1_000L, 0L))
        assertEquals(1_090L, TargetScanTiming.resolveDebouncedDeadlineUptimeMs(1_000L, 1_000L))
        assertEquals(1_140L, TargetScanTiming.resolveDebouncedDeadlineUptimeMs(1_050L, 1_000L))
    }

    @Test
    fun deferCapClampsThenReturnsZeroAtBoundary() {
        val firstDirty = 1_000L
        assertEquals(1_249L, TargetScanTiming.resolveDebouncedDeadlineUptimeMs(1_159L, firstDirty))
        assertEquals(1_250L, TargetScanTiming.resolveDebouncedDeadlineUptimeMs(1_160L, firstDirty))
        assertEquals(1_250L, TargetScanTiming.resolveDebouncedDeadlineUptimeMs(1_249L, firstDirty))
        assertEquals(0L, TargetScanTiming.resolveDebouncedDeadlineUptimeMs(1_250L, firstDirty))
        assertEquals(0L, TargetScanTiming.resolveDebouncedDeadlineUptimeMs(1_251L, firstDirty))
    }

    @Test
    fun strongInvalidationResetsWindowEvenPastCap() {
        val firstDirty = 1_000L
        assertEquals(1_290L, TargetScanTiming.resolveDebouncedDeadlineUptimeMs(1_200L, firstDirty, resetWindow = true))
        assertEquals(1_350L, TargetScanTiming.resolveDebouncedDeadlineUptimeMs(1_260L, firstDirty, resetWindow = true))
        assertEquals(1_510L, TargetScanTiming.resolveDebouncedDeadlineUptimeMs(1_450L, 1_260L))
        assertEquals(0L, TargetScanTiming.resolveDebouncedDeadlineUptimeMs(1_510L, 1_260L))
    }
}
