package io.github.opentouchpad

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TremorFilterMathTest {

    @Test
    fun normalizeStrengthClampsAndSnapsToTenPercentSteps() {
        assertEquals(20, normalizeTremorStrengthPercent(-50))
        assertEquals(20, normalizeTremorStrengthPercent(20))
        assertEquals(20, normalizeTremorStrengthPercent(24))
        assertEquals(30, normalizeTremorStrengthPercent(25))
        assertEquals(60, normalizeTremorStrengthPercent(60))
        assertEquals(70, normalizeTremorStrengthPercent(66))
        assertEquals(100, normalizeTremorStrengthPercent(100))
        assertEquals(100, normalizeTremorStrengthPercent(500))
    }

    @Test
    fun touchBounceDetectsRapidCloseRecontactsOnly() {
        val density = 2f
        assertTrue(isTremorTouchBounce(25_000_000L, 4f * density, density, 60))
        assertFalse(isTremorTouchBounce(0L, 2f * density, density, 60))
        assertFalse(isTremorTouchBounce(-5_000_000L, 2f * density, density, 60))
        assertFalse(isTremorTouchBounce(120_000_000L, 2f * density, density, 60))
        assertFalse(isTremorTouchBounce(25_000_000L, 30f * density, density, 60))
        assertFalse(isTremorTouchBounce(25_000_000L, Float.NaN, density, 60))
        assertTrue(isTremorTouchBounce(25_000_000L, 5f, Float.NaN, 100))
    }

    @Test
    fun straightVoluntaryMotionStaysResponsiveWithLowLagAndZeroTremorConfidence() {
        val filter = MutablePointerTremorFilter()
        val density = 2f
        val fps = 120
        val dtSec = 1f / fps
        val dtNs = (dtSec * 1_000_000_000f).toLong()
        val speedDpPerSec = 150f

        var rawTotalDp = 0f
        var filtTotalDp = 0f
        for (i in 1..fps) {
            val stepDp = speedDpPerSec * dtSec
            rawTotalDp += stepDp
            filter.step(stepDp * density, 0f, dtNs, density, strengthPercent = 60)
            filtTotalDp += filter.dx / density
        }

        assertTrue("Clean straight move must keep low tremor confidence: ${filter.tremorConfidence}", filter.tremorConfidence < 0.15f)
        assertTrue("Efficiency ratio must stay high on straight move: ${filter.efficiencyRatio}", filter.efficiencyRatio > 0.90f)
        assertTrue("Lag should stay tiny (< 3dp on 150dp sweep), got ${rawTotalDp - filtTotalDp}", abs(rawTotalDp - filtTotalDp) < 3.0f)
        assertTrue("Acceleration cap must stay near 1.0 on calm motion", filter.accelCapMultiplier(60) > 0.85f)
        assertEquals(1.5f, filter.extraTapSlopDp(60), 0.15f)
    }

    @Test
    fun adaptiveWflcLocksOntoParkinsonianAndEssentialTremorAndAttenuatesOscillation() {
        for (freqHz in listOf(5.0f, 6.5f, 8.5f)) {
            val filter = MutablePointerTremorFilter()
            val density = 2f
            val fps = 120
            val dtSec = 1f / fps
            val dtNs = (dtSec * 1_000_000_000f).toLong()
            val ampDp = 6f

            var prevRawX = 0f
            var filtX = 0f
            val rawSamples = ArrayList<Float>()
            val filtSamples = ArrayList<Float>()

            for (i in 1..(fps * 2)) {
                val t = i * dtSec
                val rawX = ampDp * sin(2.0 * PI * freqHz * t).toFloat()
                val stepDxPx = (rawX - prevRawX) * density
                prevRawX = rawX
                filter.step(stepDxPx, 0f, dtNs, density, strengthPercent = 80)
                filtX += filter.dx / density
                if (t > 0.6f) {
                    rawSamples += rawX
                    filtSamples += filtX
                }
            }

            val rawRms = rmsCentered(rawSamples)
            val filtRms = rmsCentered(filtSamples)
            val attenuation = 1f - filtRms / rawRms
            assertTrue(
                "Expected >= 65% attenuation at ${freqHz}Hz, got ${(attenuation * 100f)}%",
                attenuation >= 0.65f,
            )
            assertTrue(
                "WFLC should track ${freqHz}Hz within 0.8Hz, got ${filter.estimatedFreqHz}Hz",
                abs(filter.estimatedFreqHz - freqHz) < 0.8f,
            )
            assertTrue("Expected high tremor confidence at ${freqHz}Hz: ${filter.tremorConfidence}", filter.tremorConfidence > 0.75f)
            assertTrue("Accel cap must suppress pointer boost during tremor", filter.accelCapMultiplier(80) < 0.45f)
            assertTrue("Extra tap slop cushion should activate during tremor", filter.extraTapSlopDp(80) > 4.0f)
        }
    }

    @Test
    fun simultaneousVoluntarySweepAndTremorPreservesNetProgressWhileSuppressingShake() {
        val filter = MutablePointerTremorFilter()
        val density = 2f
        val fps = 120
        val dtSec = 1f / fps
        val dtNs = (dtSec * 1_000_000_000f).toLong()
        val moveSpeed = 100f
        val freqHz = 5.5f
        val ampDp = 5f

        var prevRawX = 0f
        var filtX = 0f
        val rawErr = ArrayList<Float>()
        val filtErr = ArrayList<Float>()

        for (i in 1..(fps * 3 / 2)) {
            val t = i * dtSec
            val trueX = moveSpeed * t
            val rawX = trueX + ampDp * sin(2.0 * PI * freqHz * t).toFloat()
            val stepDxPx = (rawX - prevRawX) * density
            prevRawX = rawX
            filter.step(stepDxPx, 0f, dtNs, density, strengthPercent = 60)
            filtX += filter.dx / density
            if (t > 0.5f) {
                rawErr += (rawX - trueX)
                filtErr += (filtX - trueX)
            }
        }

        val rawRms = rmsCentered(rawErr)
        val filtRms = rmsCentered(filtErr)
        assertTrue(
            "Expected >= 55% tremor suppression while moving, got ${((1f - filtRms / rawRms) * 100f)}%",
            filtRms < rawRms * 0.45f,
        )
        assertTrue("Net filtered travel should track ~150dp sweep, got ${filter.netTravelDp}", filter.netTravelDp in 140f..156f)
    }

    @Test
    fun terminalLockBoostDeepensSuppressionInsideTargetButReleasesOnClearDeparture() {
        val unlocked = MutablePointerTremorFilter()
        val locked = MutablePointerTremorFilter()
        val density = 2f
        val dtSec = 1f / 120f
        val dtNs = (dtSec * 1_000_000_000f).toLong()

        var prevRaw = 0f
        var uPos = 0f
        var lPos = 0f
        val uSamples = ArrayList<Float>()
        val lSamples = ArrayList<Float>()

        for (i in 1..180) {
            val t = i * dtSec
            val raw = 6f * sin(2.0 * PI * 5.5 * t).toFloat()
            val stepPx = (raw - prevRaw) * density
            prevRaw = raw
            unlocked.step(stepPx, 0f, dtNs, density, strengthPercent = 60, terminalLockBoost = 0f)
            locked.step(stepPx, 0f, dtNs, density, strengthPercent = 60, terminalLockBoost = 0.9f)
            uPos += unlocked.dx / density
            lPos += locked.dx / density
            if (i > 60) {
                uSamples += uPos
                lSamples += lPos
            }
        }
        assertTrue(
            "Locked terminal damping should reduce residual shake further (${rmsCentered(lSamples)} vs ${rmsCentered(uSamples)})",
            rmsCentered(lSamples) < rmsCentered(uSamples) * 0.85f,
        )

        // Now perform a deliberate straight departure at 180 dp/s even while terminalLockBoost > 0
        var escapeTravel = 0f
        for (i in 1..40) {
            val stepPx = 180f * dtSec * density
            locked.step(stepPx, 0f, dtNs, density, strengthPercent = 60, terminalLockBoost = 0.9f)
            escapeTravel += locked.dx / density
        }
        assertTrue("Clear straight departure must escape lock smoothly, got $escapeTravel dp", escapeTravel > 35f)
    }

    @Test
    fun spikeLimiterPauseRecoveryReleaseAnchorAndNonFiniteGuardsWorkCleanly() {
        val filter = MutablePointerTremorFilter()
        val density = 2f
        val dtNs = 8_333_333L

        // Establish slow forward movement, then inject an opposing spasm spike
        for (i in 1..20) {
            filter.step(1.2f * density, 0f, dtNs, density, strengthPercent = 80)
        }
        val spikePx = -25f * density // ~3000 dp/s opposing jerk
        filter.step(spikePx, 0f, dtNs, density, strengthPercent = 80)
        assertTrue("Opposing spasm spike must be heavily damped, got ${filter.dx}", abs(filter.dx) < abs(spikePx) * 0.45f)

        // Long pause decays tremor confidence and clears stale velocities
        filter.step(0f, 0f, 200_000_000L, density, strengthPercent = 80)
        assertTrue(filter.voluntarySpeedDpPerSec.isFinite())

        // Non-finite inputs never poison state
        filter.step(Float.NaN, 1f, dtNs, density, strengthPercent = 80)
        assertEquals(0f, filter.dx, 0.0001f)
        assertEquals(0f, filter.dy, 0.0001f)
        filter.step(1f, Float.POSITIVE_INFINITY, dtNs, Float.NaN, strengthPercent = 80, terminalLockBoost = Float.NaN)
        assertEquals(0f, filter.dx, 0.0001f)
        filter.recordCursorAnchor(100_000_000L, Float.NaN, 50f)

        // Release anchor rollback under active tremor
        filter.reset()
        var nowNs = 1_000_000_000L
        var prevRaw = 0f
        for (i in 1..100) {
            val t = i / 120f
            val raw = 6f * sin(2.0 * PI * 5.5 * t).toFloat()
            filter.step((raw - prevRaw) * density, 0f, dtNs, density, strengthPercent = 80)
            prevRaw = raw
            nowNs += dtNs
            filter.recordCursorAnchor(nowNs, 500f, 600f)
        }
        // Final lift-off jerks cursor 10px away
        val resolved = filter.resolveReleaseAnchor(nowNs + 5_000_000L, 512f, 600f, density, strengthPercent = 80)
        assertNotNull("Expected stabilized pre-lift anchor under active tremor", resolved)
        assertEquals(500f, resolved!!.first, 0.5f)
        assertEquals(600f, resolved.second, 0.5f)

        // Too-far shift and negligible shift (<1.5px) are refused safely
        assertNull(filter.resolveReleaseAnchor(nowNs + 5_000_000L, 650f, 600f, density, strengthPercent = 80))
        assertNull(filter.resolveReleaseAnchor(nowNs + 5_000_000L, 500.5f, 600f, density, strengthPercent = 80))
        // Stale window outside [25ms..100ms] returns null
        assertNull(filter.resolveReleaseAnchor(nowNs + 500_000_000L, 512f, 600f, density, strengthPercent = 80))

        // After reset, no anchor or confidence remains
        filter.reset()
        assertEquals(0f, filter.tremorConfidence, 0.0001f)
        assertEquals(0f, filter.netTravelDp, 0.0001f)
        assertNull(filter.resolveReleaseAnchor(nowNs, 512f, 600f, density, strengthPercent = 80))
    }

    private fun rmsCentered(values: List<Float>): Float {
        if (values.isEmpty()) return 0f
        val mean = values.sum() / values.size
        var sumSq = 0.0
        for (v in values) {
            val d = (v - mean).toDouble()
            sumSq += d * d
        }
        return sqrt(sumSq / values.size).toFloat()
    }
}
