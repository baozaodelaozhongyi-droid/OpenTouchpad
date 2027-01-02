package io.github.opentouchpad.service

import io.github.opentouchpad.computeBallDeformationInto
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BallVisualMathTest {
    @Test
    fun pressWithTapGraceDoesNotAcquireASecondDelay() {
        val ring = BallChargeDisplay()
        ring.update(0f, 1100, 1500, 1000, smooth = true)
        assertEquals(100L, ring.frameDelayMs(1000))
        assertEquals(0L, ring.frameDelayMs(1100))
        assertEquals(0.5f, ring.progress(1300), 0f)
        ring.update(0f, 0, 0, 1301, smooth = true)
        assertEquals(0f, ring.progress(1301), 0f)
        assertFalse(ring.needsFrame(1301))
    }

    @Test
    fun shortLivedHoldsNeverFlashAndStableHoldFinishesOnTime() {
        val ring = BallChargeDisplay()
        for (now in 1000L..1300L step 30L) {
            ring.update(0f, now, now + 340L, now, smooth = true)
            assertEquals(0f, ring.progress(now + 29), 0f)
        }
        var last = 0f
        for (now in 1300L..1640L) {
            val progress = ring.progress(now)
            assertTrue(progress in last..1f)
            assertTrue(progress - last < 0.01f)
            last = progress
        }
        assertEquals(1f, last, 0f)
        assertFalse(ring.needsFrame(1640L))
    }

    @Test
    fun repeatedDriftDoesNotAccumulateAFullRingAndSettlingStillFinishesOnTime() {
        for (smooth in listOf(true, false)) {
            val ring = BallChargeDisplay()
            ring.update(0f, 1000, 1340, 1000, smooth)
            var previous = 0f
            for (now in 1100L..3000L step 100L) {
                val arc = ring.progress(now)
                assertTrue(arc >= previous && arc < 0.35f)
                ring.update(0f, now, now + 340L, now, smooth, continueHold = true)
                assertEquals(arc, ring.progress(now), 0.0001f)
                previous = arc
            }
            assertTrue(ring.progress(3339) < 1f)
            assertEquals(1f, ring.progress(3340), 0f)
        }
    }

    @Test
    fun lateDriftRetainsEvenANearlyCompleteArcWithoutLatchingIt() {
        for (now in listOf(1333L, 1345L)) {
            val ring = BallChargeDisplay()
            ring.update(0f, 1000, 1340, 1000, smooth = true)
            val before = ring.progress(minOf(now, 1339L))
            ring.update(0f, now, now + 340L, now, smooth = true, continueHold = true)
            assertEquals(before, ring.progress(now + 64L), 0.0001f)
            assertTrue(ring.progress(now + 339L) < 1f)
            assertEquals(1f, ring.progress(now + 340L), 0f)
        }
    }

    @Test
    fun hybridDistanceCanRecedeIndependentlyOfRetainedTime() {
        val ring = BallChargeDisplay()
        ring.update(0.8f, 1000, 1340, 1000, smooth = false)
        ring.update(0.7f, 1198, 1538, 1198, smooth = false, continueHold = true)
        assertEquals(0.7f, ring.progress(1198), 0f)
        ring.update(0.4f, 1198, 1538, 1210, smooth = false)
        assertEquals(0.5f, ring.progress(1210), 0f)
        assertEquals(1f, ring.progress(1538), 0f)
    }

    @Test
    fun distanceAndHoldRestartsBlendFromCurrentArcButCancelAndLatchImmediately() {
        val ring = BallChargeDisplay()
        ring.update(0.65f, 0, 0, 1000, smooth = true)
        assertEquals(0f, ring.progress(1000), 0f)
        val partial = ring.progress(1016)
        assertTrue(partial > 0f && partial < 0.65f)
        ring.update(0.8f, 0, 0, 1016, smooth = true)
        assertEquals(partial, ring.progress(1016), 0.0001f)
        assertEquals(0.8f, ring.progress(1080), 0f)
        assertFalse(ring.needsFrame(1080))

        ring.update(0.2f, 1080, 1420, 1080, smooth = true)
        val held = ring.progress(1300)
        assertTrue(held > 0.2f)
        ring.update(0.2f, 1300, 1640, 1300, smooth = true)
        assertEquals(held, ring.progress(1300), 0.0001f)
        assertEquals(0.2f, ring.progress(1364), 0.001f)
        ring.update(1f, 0, 0, 1370, smooth = true)
        assertEquals(1f, ring.progress(1370), 0f)
        ring.update(0f, 0, 0, 1371, smooth = true)
        assertEquals(0f, ring.progress(1371), 0f)
        assertFalse(ring.needsFrame(1371))
        ring.update(0.8f, 0, 0, 1400, smooth = false)
        assertEquals(0.8f, ring.progress(1400), 0f)
    }

    @Test
    fun swipeAndHoldPopStayInsideBothEdgesAtEvenAndOddFrameSizes() {
        val out = FloatArray(5)
        for (frame in 16..560) {
            val disc = (frame * 0.86f).roundToInt()
            val center = (frame - disc) / 2 + disc / 2f
            computeBallDeformationInto(out, 0f, frame * 2f, frame * 0.45f)
            val short = fitBallSwipeScale(out[0], frame, disc)
            val long = fitBallSwipeScale(out[0] * 1.08f, frame, disc)
            assertTrue(long >= short && short >= 1f)
            if (frame >= 32) assertTrue(long > short)
            assertEquals(out[1], fitBallSwipeScale(out[1], frame, disc), 0f)
            val radius = disc * long / 2
            assertTrue("top clipped at $frame", center - radius >= 0.99f)
            assertTrue("bottom clipped at $frame", center + radius <= frame - 0.99f)
        }
    }
}
