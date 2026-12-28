package io.github.opentouchpad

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
}
