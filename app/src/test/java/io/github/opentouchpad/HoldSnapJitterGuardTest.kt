package io.github.opentouchpad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HoldSnapJitterGuardTest {
    private val targetA = SnapRect(100, 100, 220, 200)
    private val targetB = SnapRect(260, 100, 380, 200)
    private val maxSpeed = AssistSnapConfig.DEFAULT.releaseSpeedCutoffInsideDpPerSec

    private fun accept(
        guard: HoldSnapJitterGuard,
        dxDp: Float,
        dyDp: Float,
        target: SnapRect? = targetA,
        density: Float = 2f,
        speedDpPerSec: Float = 20f,
        sensitivity: Float = SNAP_BASELINE_SENSITIVITY,
        maxSpeedDpPerSec: Float = maxSpeed,
    ): Boolean = guard.tryAccept(
        target = target,
        dx = dxDp * density,
        dy = dyDp * density,
        density = density,
        cursorSpeedDpPerSec = speedDpPerSec,
        sensitivity = sensitivity,
        maxSpeedDpPerSec = maxSpeedDpPerSec,
    )

    @Test
    fun backAndForthMicroJitterStaysWithinBoundAcrossManyCycles() {
        val guard = HoldSnapJitterGuard()
        for ((density, sensitivity) in listOf(2f to 1.4f, 2.625f to 1.5f)) {
            val stepDp = 0.25f * sensitivity
            guard.begin(targetA)
            repeat(50) {
                assertTrue(accept(guard, dxDp = 0f, dyDp = stepDp, density = density, sensitivity = sensitivity))
                assertTrue(accept(guard, dxDp = 0f, dyDp = -stepDp, density = density, sensitivity = sensitivity))
            }
            // Symmetric horizontal oscillation around origin also remains bounded.
            assertTrue(accept(guard, dxDp = stepDp, dyDp = 0f, density = density, sensitivity = sensitivity))
            repeat(50) {
                assertTrue(accept(guard, dxDp = -2f * stepDp, dyDp = 0f, density = density, sensitivity = sensitivity))
                assertTrue(accept(guard, dxDp = 2f * stepDp, dyDp = 0f, density = density, sensitivity = sensitivity))
            }
        }
    }

    @Test
    fun unidirectionalMicroStepsAccumulateFromOriginAndRejectBeyondBound() {
        val guard = HoldSnapJitterGuard()
        guard.begin(targetA)

        assertTrue(accept(guard, dxDp = 0.2f, dyDp = 0f))
        assertTrue(accept(guard, dxDp = 0.2f, dyDp = 0f))
        assertTrue(accept(guard, dxDp = 0.2f, dyDp = 0f))
        // Rejected step must not mutate tracked net offset (remains 0.6dp).
        assertFalse(accept(guard, dxDp = 0.2f, dyDp = 0f))
        assertFalse(accept(guard, dxDp = 0.2f, dyDp = 0f))
        // Returning slightly keeps net within bound (0.5dp <= 0.75dp).
        assertTrue(accept(guard, dxDp = -0.1f, dyDp = 0f))
        assertTrue(accept(guard, dxDp = 0.25f, dyDp = 0f))
        assertFalse(accept(guard, dxDp = 0.01f, dyDp = 0f))

        // Steady 40 dp/s slow move at 120Hz (0.333dp/step) and 240Hz (0.167dp/step) breaks out cleanly.
        guard.begin(targetA)
        assertTrue(accept(guard, dxDp = 0.333f, dyDp = 0f, speedDpPerSec = 40f))
        assertTrue(accept(guard, dxDp = 0.333f, dyDp = 0f, speedDpPerSec = 40f))
        assertFalse(accept(guard, dxDp = 0.333f, dyDp = 0f, speedDpPerSec = 40f))

        guard.begin(targetA)
        repeat(4) {
            assertTrue(accept(guard, dxDp = 0.167f, dyDp = 0f, speedDpPerSec = 40f))
        }
        assertFalse(accept(guard, dxDp = 0.167f, dyDp = 0f, speedDpPerSec = 40f))
    }

    @Test
    fun boundaryAndLargeStepChecksStayStrictlySmallerThanCancelDistance() {
        assertTrue(HoldSnapJitterGuard.MAX_NET_DP < 1f)
        val guard = HoldSnapJitterGuard()
        guard.begin(targetA)
        assertTrue(accept(guard, dxDp = 0.75f, dyDp = 0f))
        assertFalse(accept(guard, dxDp = 0.01f, dyDp = 0f))

        guard.begin(targetA)
        assertFalse(accept(guard, dxDp = 0.76f, dyDp = 0f))
        assertFalse(accept(guard, dxDp = 1.5f, dyDp = 0f))
        assertFalse(accept(guard, dxDp = 0.55f, dyDp = 0.55f))
    }

    @Test
    fun targetSwitchBeginAndResetClearTrackedState() {
        val guard = HoldSnapJitterGuard()
        assertFalse(guard.matchesTarget(targetA))
        assertFalse(accept(guard, dxDp = 0.1f, dyDp = 0f))

        guard.begin(targetA)
        assertTrue(guard.matchesTarget(targetA))
        assertFalse(guard.matchesTarget(targetB))
        assertFalse(guard.matchesTarget(null))
        assertTrue(accept(guard, dxDp = 0.6f, dyDp = 0f, target = targetA))
        assertFalse(accept(guard, dxDp = 0.05f, dyDp = 0f, target = targetB))
        assertFalse(accept(guard, dxDp = 0.05f, dyDp = 0f, target = null))

        // begin() for a new target resets net displacement to zero.
        guard.begin(targetB)
        assertFalse(guard.matchesTarget(targetA))
        assertTrue(guard.matchesTarget(targetB))
        assertTrue(accept(guard, dxDp = 0.7f, dyDp = 0f, target = targetB))

        // reset() and begin(null) clear state completely.
        guard.reset()
        assertFalse(guard.matchesTarget(targetB))
        assertFalse(accept(guard, dxDp = 0.05f, dyDp = 0f, target = targetB))

        guard.begin(targetA)
        guard.begin(null)
        assertFalse(guard.matchesTarget(targetA))
        assertFalse(accept(guard, dxDp = 0.05f, dyDp = 0f, target = targetA))
    }

    @Test
    fun fastSpeedAndNonFiniteInputsAreRejectedWithoutCorruptingState() {
        val guard = HoldSnapJitterGuard()
        guard.begin(targetA)
        assertTrue(accept(guard, dxDp = 0.2f, dyDp = 0f))

        assertFalse(accept(guard, dxDp = 0.1f, dyDp = 0f, speedDpPerSec = maxSpeed + 1f))
        // High sensitivity scales the allowed raw cursor speed upward (2.8x -> 2.0x scale).
        assertTrue(accept(guard, dxDp = 0.1f, dyDp = 0f, speedDpPerSec = maxSpeed * 1.8f, sensitivity = 2.8f))
        assertFalse(accept(guard, dxDp = 0.1f, dyDp = 0f, speedDpPerSec = maxSpeed * 2.1f, sensitivity = 2.8f))

        assertFalse(accept(guard, dxDp = Float.NaN, dyDp = 0f))
        assertFalse(accept(guard, dxDp = 0f, dyDp = Float.POSITIVE_INFINITY))
        assertFalse(accept(guard, dxDp = 0.1f, dyDp = 0f, density = 0f))
        assertFalse(accept(guard, dxDp = 0.1f, dyDp = 0f, density = Float.NaN))
        assertFalse(accept(guard, dxDp = 0.1f, dyDp = 0f, speedDpPerSec = Float.NaN))
        assertFalse(accept(guard, dxDp = 0.1f, dyDp = 0f, maxSpeedDpPerSec = -1f))

        // Prior valid net offset remains intact (0.3dp), so +0.4dp still fits.
        assertTrue(accept(guard, dxDp = 0.4f, dyDp = 0f))
        assertFalse(accept(guard, dxDp = 0.1f, dyDp = 0f))
    }

    @Test
    fun sameDirectionDriftFlagsFallbackBeforeBudgetWhileOscillationDoesNot() {
        val guard = HoldSnapJitterGuard()
        assertEquals(0.75f, HoldSnapJitterGuard.MAX_NET_DP, 0f)

        // Back-and-forth jitter (including the 0.25dp * 1.5 E2E pattern and symmetric oscillation) never flags drift.
        guard.begin(targetA)
        repeat(50) {
            assertTrue(accept(guard, dxDp = 0f, dyDp = 0.375f, sensitivity = 1.5f))
            assertFalse(guard.sawSameDirectionDrift)
            assertTrue(accept(guard, dxDp = 0f, dyDp = -0.375f, sensitivity = 1.5f))
            assertFalse(guard.sawSameDirectionDrift)
        }
        assertTrue(accept(guard, dxDp = 0.375f, dyDp = 0f, sensitivity = 1.5f))
        repeat(20) {
            assertTrue(accept(guard, dxDp = -0.75f, dyDp = 0f, sensitivity = 1.5f))
            assertFalse(guard.sawSameDirectionDrift)
            assertTrue(accept(guard, dxDp = 0.75f, dyDp = 0f, sensitivity = 1.5f))
            assertFalse(guard.sawSameDirectionDrift)
        }

        // Steady 10 dp/s slow drift at 120Hz (0.0833dp/step) flags fallback well before 0.75dp.
        guard.begin(targetA)
        repeat(4) {
            assertTrue(accept(guard, dxDp = 10f / 120f, dyDp = 0f, speedDpPerSec = 10f))
            assertFalse(guard.sawSameDirectionDrift)
        }
        assertTrue(accept(guard, dxDp = 10f / 120f, dyDp = 0f, speedDpPerSec = 10f))
        assertTrue(guard.sawSameDirectionDrift)

        // Steady 12 dp/s at 60Hz (0.20dp/step) and angled same-direction drift both flag fallback.
        guard.begin(targetA)
        assertTrue(accept(guard, dxDp = 0.20f, dyDp = 0f, speedDpPerSec = 12f))
        assertFalse(guard.sawSameDirectionDrift)
        assertTrue(accept(guard, dxDp = 0.20f, dyDp = 0f, speedDpPerSec = 12f))
        assertTrue(guard.sawSameDirectionDrift)

        guard.begin(targetA)
        assertTrue(accept(guard, dxDp = 0.30f, dyDp = 0f))
        assertTrue(accept(guard, dxDp = 0.05f, dyDp = 0.25f))
        assertFalse(guard.sawSameDirectionDrift)

        guard.begin(targetA)
        assertTrue(accept(guard, dxDp = 0.30f, dyDp = 0f))
        assertTrue(accept(guard, dxDp = 0.15f, dyDp = 0.05f))
        assertTrue(guard.sawSameDirectionDrift)

        // Rejected step must not flip sawSameDirectionDrift, and begin()/reset() clears it.
        guard.begin(targetA)
        assertTrue(accept(guard, dxDp = 0.35f, dyDp = 0f))
        assertFalse(accept(guard, dxDp = 0.50f, dyDp = 0f))
        assertFalse(guard.sawSameDirectionDrift)
        assertFalse(accept(guard, dxDp = 0.10f, dyDp = 0f, speedDpPerSec = maxSpeed + 1f))
        assertFalse(guard.sawSameDirectionDrift)
        assertTrue(accept(guard, dxDp = 0.10f, dyDp = 0f))
        assertTrue(guard.sawSameDirectionDrift)
        guard.begin(targetB)
        assertFalse(guard.sawSameDirectionDrift)
        guard.reset()
        assertFalse(guard.sawSameDirectionDrift)
    }

    private fun resolveDelay(
        cursorSpeedDpPerSec: Float = 60f,
        dxDp: Float = 1f,
        dyDp: Float = 0f,
        density: Float = 2f,
        dtSec: Float = 0.024f,
        sensitivity: Float = SNAP_BASELINE_SENSITIVITY,
        speedFullDpPerSec: Float = AssistSnapConfig.DEFAULT.speedFullDpPerSec,
    ): Long = HoldSnapTiming.resolveLowSpeedDelayMs(
        cursorSpeedDpPerSec = cursorSpeedDpPerSec,
        dx = dxDp * density,
        dy = dyDp * density,
        density = density,
        dtSec = dtSec,
        sensitivity = sensitivity,
        speedFullDpPerSec = speedFullDpPerSec,
    )

    @Test
    fun holdSnapDelayScalesAcrossRefreshRatesAndStaysConservativeAtLowRates() {
        assertEquals(50L, resolveDelay(dtSec = 1f / 240f, cursorSpeedDpPerSec = 40f, dxDp = 0.1f))
        assertEquals(50L, resolveDelay(dtSec = 1f / 120f, cursorSpeedDpPerSec = 40f, dxDp = 0.3f))
        assertEquals(50L, resolveDelay(dtSec = 1f / 90f, cursorSpeedDpPerSec = 40f, dxDp = 0.4f))
        assertEquals(50L, resolveDelay(dtSec = 1f / 60f, cursorSpeedDpPerSec = 40f, dxDp = 0.6f))
        assertEquals(50L, resolveDelay(dtSec = 0.024f, cursorSpeedDpPerSec = 40f, dxDp = 0.9f))
        assertEquals(50L, resolveDelay(dtSec = 0.025f, cursorSpeedDpPerSec = 40f, dxDp = 0.9f))
        assertEquals(52L, resolveDelay(dtSec = 0.026f, cursorSpeedDpPerSec = 40f, dxDp = 0.9f))
        assertEquals(56L, resolveDelay(dtSec = 0.028f, cursorSpeedDpPerSec = 40f, dxDp = 0.9f))
        assertEquals(60L, resolveDelay(dtSec = 0.030f, cursorSpeedDpPerSec = 40f, dxDp = 0.9f))

        // Low sampling rates, oversized gaps, sub-ms bursts, and non-finite dt remain at 75ms.
        for (badDt in listOf(0.031f, 1f / 30f, 0.040f, 0.050f, 0.100f, 0f, -0.016f, 0.0005f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertEquals("dt=$badDt must keep 75ms", 75L, resolveDelay(dtSec = badDt, dxDp = 0.2f))
        }
    }

    @Test
    fun holdSnapDelayChecksNormalizedSpeedAndInvalidInputs() {
        val speedFull = AssistSnapConfig.DEFAULT.speedFullDpPerSec

        assertEquals(50L, resolveDelay(cursorSpeedDpPerSec = speedFull, dxDp = 0.5f))
        assertEquals(75L, resolveDelay(cursorSpeedDpPerSec = speedFull + 1f, dxDp = 0.5f))
        // Instantaneous step speed catches fast single steps even if reported cursorSpeedDpPerSec is 0.
        assertEquals(75L, resolveDelay(cursorSpeedDpPerSec = 0f, dxDp = 6f, dtSec = 0.016f))
        // High sensitivity scales raw speed downward (2.8x -> 2.0x scale).
        assertEquals(50L, resolveDelay(cursorSpeedDpPerSec = speedFull * 1.8f, dxDp = 0.5f, sensitivity = 2.8f))
        assertEquals(75L, resolveDelay(cursorSpeedDpPerSec = speedFull * 2.1f, dxDp = 0.5f, sensitivity = 2.8f))

        assertEquals(75L, resolveDelay(cursorSpeedDpPerSec = -1f))
        assertEquals(75L, resolveDelay(cursorSpeedDpPerSec = Float.NaN))
        assertEquals(75L, resolveDelay(dxDp = Float.POSITIVE_INFINITY))
        assertEquals(75L, resolveDelay(density = 0f))
        assertEquals(75L, resolveDelay(density = Float.NaN))
        assertEquals(75L, resolveDelay(speedFullDpPerSec = 0f))
        assertEquals(75L, resolveDelay(speedFullDpPerSec = Float.NaN))
    }

    @Test
    fun holdSnapDeferDeadlineUsesOriginalCutoffOnceAndNeverPostponesPastIt() {
        val fallback = 1_075L

        assertEquals(0L, HoldSnapTiming.deferDeadlineMs(fallbackDeadlineMs = 0L, nowMs = 1_050L, fastStillValid = false))
        assertEquals(0L, HoldSnapTiming.deferDeadlineMs(fallbackDeadlineMs = fallback, nowMs = 1_050L, fastStillValid = true))
        assertEquals(fallback, HoldSnapTiming.deferDeadlineMs(fallbackDeadlineMs = fallback, nowMs = 1_050L, fastStillValid = false))
        assertEquals(0L, HoldSnapTiming.deferDeadlineMs(fallbackDeadlineMs = fallback, nowMs = 1_075L, fastStillValid = false))
        assertEquals(0L, HoldSnapTiming.deferDeadlineMs(fallbackDeadlineMs = fallback, nowMs = 1_090L, fastStillValid = false))
    }

    @Test
    fun holdSnapCallbackDecisionSeparatesEarlyStartFromConfirmedFirstFrame() {
        val fallback = 1_075L

        // Normal path and pending-scan callbacks never defer or use the fast first frame.
        assertEquals(
            HoldSnapTiming.CallbackAction.NORMAL,
            HoldSnapTiming.resolveCallbackDecision(false, 0L, 1_050L, lowSpeedInsideEligible = true, scanSettled = true),
        )
        assertEquals(
            HoldSnapTiming.CallbackAction.NORMAL,
            HoldSnapTiming.resolveCallbackDecision(true, fallback, 1_050L, lowSpeedInsideEligible = true, scanSettled = true),
        )

        // Settled early callback runs immediately with fast first frame.
        assertEquals(
            HoldSnapTiming.CallbackAction.FAST,
            HoldSnapTiming.resolveCallbackDecision(false, fallback, 1_050L, lowSpeedInsideEligible = true, scanSettled = true),
        )

        // Unsettled scan before cutoff defers strictly to the original 75ms deadline without fast start yet.
        assertEquals(
            HoldSnapTiming.CallbackAction.DEFER,
            HoldSnapTiming.resolveCallbackDecision(false, fallback, 1_050L, lowSpeedInsideEligible = true, scanSettled = false),
        )

        // At/past cutoff never reschedules; eligible low-speed inside snap may still use fast first frame once confirmed.
        assertEquals(
            HoldSnapTiming.CallbackAction.FAST,
            HoldSnapTiming.resolveCallbackDecision(false, fallback, 1_075L, lowSpeedInsideEligible = true, scanSettled = false),
        )
        assertEquals(
            HoldSnapTiming.CallbackAction.FAST,
            HoldSnapTiming.resolveCallbackDecision(false, fallback, 1_090L, lowSpeedInsideEligible = true, scanSettled = false),
        )

        // Drift or moved-outside defers before cutoff and falls back to normal 80ms animation at/past cutoff.
        assertEquals(
            HoldSnapTiming.CallbackAction.DEFER,
            HoldSnapTiming.resolveCallbackDecision(false, fallback, 1_050L, lowSpeedInsideEligible = false, scanSettled = true),
        )
        assertEquals(
            HoldSnapTiming.CallbackAction.NORMAL,
            HoldSnapTiming.resolveCallbackDecision(false, fallback, 1_075L, lowSpeedInsideEligible = false, scanSettled = true),
        )
        assertEquals(
            HoldSnapTiming.CallbackAction.NORMAL,
            HoldSnapTiming.resolveCallbackDecision(false, fallback, 1_090L, lowSpeedInsideEligible = false, scanSettled = true),
        )
    }

    @Test
    fun fastPathInitialAnimationFractionAndDurationStayBounded() {
        assertEquals(80L, HoldSnapTiming.resolveAnimDurationMs(fastPath = false))
        assertEquals(60L, HoldSnapTiming.resolveAnimDurationMs(fastPath = true))
        assertEquals(0f, HoldSnapTiming.resolveInitialAnimFraction(totalDistancePx = 40f, density = 2f, fastPath = false), 0f)

        for (density in listOf(1f, 2f, 3f)) {
            val shortPx = 10f * density
            val shortFrac = HoldSnapTiming.resolveInitialAnimFraction(shortPx, density, fastPath = true)
            assertEquals(0.15f, shortFrac, 1e-5f)
            assertTrue(shortFrac * shortPx <= 4f * density + 1e-4f)

            val crossPx = (4f / 0.15f) * density
            val crossFrac = HoldSnapTiming.resolveInitialAnimFraction(crossPx, density, fastPath = true)
            assertEquals(0.15f, crossFrac, 1e-5f)
            assertEquals(4f * density, crossFrac * crossPx, 1e-3f)

            val longPx = 100f * density
            val longFrac = HoldSnapTiming.resolveInitialAnimFraction(longPx, density, fastPath = true)
            assertEquals(0.04f, longFrac, 1e-5f)
            assertTrue(longFrac <= 0.15f)
            assertEquals(4f * density, longFrac * longPx, 1e-3f)
        }

        // Invalid dimensions fall back safely to 0f.
        for (bad in listOf(0f, -10f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertEquals(0f, HoldSnapTiming.resolveInitialAnimFraction(bad, density = 2f, fastPath = true), 0f)
            assertEquals(0f, HoldSnapTiming.resolveInitialAnimFraction(40f, density = bad, fastPath = true), 0f)
        }
    }
}
