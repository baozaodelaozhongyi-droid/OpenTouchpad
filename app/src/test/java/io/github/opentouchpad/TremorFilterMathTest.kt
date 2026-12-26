package io.github.opentouchpad

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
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

    @Test
    fun zeroInputAfterTremorAndStraightMoveStopsWithoutDriftRingingOrStaleRecovery() {
        val filter = MutablePointerTremorFilter()
        val density = 2f
        val dtSec = 1f / 120f
        val dtNs = (dtSec * 1_000_000_000f).toLong()

        // 1. Active 5.5Hz tremor then abrupt stop (30 frames of raw zero input)
        var prevRaw = 0f
        for (i in 1..120) {
            val raw = 6f * sin(2.0 * PI * 5.5 * (i * dtSec)).toFloat()
            filter.step((raw - prevRaw) * density, 0f, dtNs, density, strengthPercent = 80)
            prevRaw = raw
        }
        assertTrue("Precondition: tremor confidence must be active", filter.tremorConfidence > 0.75f)
        val travelAtStop = filter.netTravelDp
        for (i in 1..30) {
            filter.step(0f, 0f, dtNs, density, strengthPercent = 80)
            assertEquals("Zero input after tremor must not drift or ring on frame $i", 0f, filter.dx, 0.0001f)
            assertEquals(0f, filter.dy, 0.0001f)
            assertEquals(0f, filter.voluntarySpeedDpPerSec, 0.0001f)
            assertEquals(travelAtStop, filter.netTravelDp, 0.0001f)
        }

        // 2. Resuming a clean straight move after 0.25s stillness must have zero stale damping
        var rawResume = 0f
        var filtResume = 0f
        for (i in 1..20) {
            val stepPx = 150f * dtSec * density
            filter.step(stepPx, 0f, dtNs, density, strengthPercent = 80)
            rawResume += stepPx / density
            filtResume += filter.dx / density
            assertEquals(filter.voluntaryVxDpPerSec * dtSec, filter.dx / density, 0.001f)
        }
        assertTrue("Recovered confidence must remain clear: ${filter.tremorConfidence}", filter.tremorConfidence < 0.05f)
        assertTrue("Resumed straight move must not lag from stale state: $rawResume vs $filtResume", abs(rawResume - filtResume) < 0.05f)

        // 3. Abrupt stop after a fast straight move has zero inertia tail
        filter.reset()
        for (i in 1..20) {
            filter.step(300f * dtSec * density, 0f, dtNs, density, strengthPercent = 80)
        }
        val travelAfterFast = filter.netTravelDp
        for (i in 1..10) {
            filter.step(0f, 0f, dtNs, density, strengthPercent = 80)
            assertEquals(0f, filter.dx, 0.0001f)
            assertEquals(0f, filter.voluntarySpeedDpPerSec, 0.0001f)
            assertEquals(travelAfterFast, filter.netTravelDp, 0.0001f)
        }

        // 4. Slow steady drift immediately after active tremor must never ring opposite-phase
        filter.reset()
        prevRaw = 0f
        for (i in 1..120) {
            val raw = 6f * sin(2.0 * PI * 5.5 * (i * dtSec)).toFloat()
            filter.step((raw - prevRaw) * density, 0f, dtNs, density, strengthPercent = 80)
            prevRaw = raw
        }
        for (i in 1..40) {
            filter.step(10f * dtSec * density, 0f, dtNs, density, strengthPercent = 80)
            assertTrue("Post-tremor forward slow drift must never swing backward on frame $i: ${filter.dx}", filter.dx >= 0f)
        }

        // 5. Non-X-positive slow micro-adjustments after tremor with varied initial phases advance cleanly without back-swing
        filter.reset()
        var prevRawY = 6f * sin(1.1).toFloat()
        for (i in 1..120) {
            val rawY = 6f * sin(2.0 * PI * 5.5 * (i * dtSec) + 1.1).toFloat()
            filter.step(0f, (rawY - prevRawY) * density, dtNs, density, strengthPercent = 80)
            prevRawY = rawY
        }
        var sumDyDp = 0f
        for (i in 1..40) {
            filter.step(0f, -10f * dtSec * density, dtNs, density, strengthPercent = 80)
            assertTrue("Post-tremor -Y slow drift must not swing positive on frame $i: ${filter.dy}", filter.dy <= 0f)
            sumDyDp += filter.dy / density
        }
        assertTrue("Post-tremor -Y slow drift must advance meaningfully, got $sumDyDp dp", sumDyDp < -2.5f)

        filter.reset()
        var prevDiagX = 4f * sin(2.3).toFloat()
        var prevDiagY = 4f * sin(2.3 + 0.7).toFloat()
        for (i in 1..120) {
            val angle = 2.0 * PI * 6.5 * (i * dtSec) + 2.3
            val rawX = 4f * sin(angle).toFloat()
            val rawY = 4f * sin(angle + 0.7).toFloat()
            filter.step((rawX - prevDiagX) * density, (rawY - prevDiagY) * density, dtNs, density, strengthPercent = 80)
            prevDiagX = rawX
            prevDiagY = rawY
        }
        var sumDiagXDp = 0f
        var sumDiagYDp = 0f
        for (i in 1..40) {
            filter.step(8f * dtSec * density, -8f * dtSec * density, dtNs, density, strengthPercent = 80)
            assertTrue("Post-tremor diagonal drift must not swing -X on frame $i: ${filter.dx}", filter.dx >= 0f)
            assertTrue("Post-tremor diagonal drift must not swing +Y on frame $i: ${filter.dy}", filter.dy <= 0f)
            sumDiagXDp += filter.dx / density
            sumDiagYDp += filter.dy / density
        }
        assertTrue("Post-tremor diagonal drift must advance on X/Y, got ($sumDiagXDp, $sumDiagYDp) dp", sumDiagXDp > 1.8f && sumDiagYDp < -1.8f)
    }

    @Test
    fun fastStraightStartShortFlickAndBellReachPreserveFidelityAcrossSamplingRates() {
        val density = 2f
        for (fps in listOf(60, 120, 240)) {
            val dtSec = 1f / fps
            val dtNs = (dtSec * 1_000_000_000f).toLong()

            // Fast straight start from rest
            val startFilter = MutablePointerTremorFilter()
            var rawDp = 0f
            var filtDp = 0f
            for (i in 1..(0.15f * fps).toInt()) {
                val stepPx = 350f * dtSec * density
                startFilter.step(stepPx, 0f, dtNs, density, strengthPercent = 80)
                rawDp += stepPx / density
                filtDp += startFilter.dx / density
            }
            assertTrue("Fast straight start at ${fps}Hz must preserve travel ($rawDp vs $filtDp)", abs(rawDp - filtDp) < 0.05f)
            assertTrue("Fast straight start at ${fps}Hz must keep tremor confidence clear", startFilter.tremorConfidence < 0.05f)

            // Short same-direction fast flick (750 dp/s) must not be clamped by spike limiter
            val flickFilter = MutablePointerTremorFilter()
            rawDp = 0f
            filtDp = 0f
            for (i in 1..(0.06f * fps).toInt()) {
                val stepPx = 750f * dtSec * density
                flickFilter.step(stepPx, 0f, dtNs, density, strengthPercent = 80)
                rawDp += stepPx / density
                filtDp += flickFilter.dx / density
            }
            assertTrue("Short same-direction fast flick at ${fps}Hz must not be over-damped ($rawDp vs $filtDp)", abs(rawDp - filtDp) < 0.05f)

            // Realistic bell-curve reach and stop
            val bellFilter = MutablePointerTremorFilter()
            rawDp = 0f
            filtDp = 0f
            val bellSteps = (0.20f * fps).toInt()
            for (i in 1..bellSteps) {
                val t = (i - 0.5f) / bellSteps
                val speed = 300f * sin(PI * t).toFloat()
                val stepPx = speed * dtSec * density
                bellFilter.step(stepPx, 0f, dtNs, density, strengthPercent = 80)
                rawDp += stepPx / density
                filtDp += bellFilter.dx / density
            }
            assertTrue("Bell-curve reach at ${fps}Hz must preserve displacement ($rawDp vs $filtDp)", abs(rawDp - filtDp) < 0.5f)
            assertTrue("Bell-curve reach at ${fps}Hz must not false-trigger tremor: ${bellFilter.tremorConfidence}", bellFilter.tremorConfidence < 0.12f)

            // Slow fine adjustment (15 dp/s) must pass through uncut
            val slowFilter = MutablePointerTremorFilter()
            rawDp = 0f
            filtDp = 0f
            for (i in 1..(0.30f * fps).toInt()) {
                val stepPx = 15f * dtSec * density
                slowFilter.step(stepPx, 0f, dtNs, density, strengthPercent = 80)
                rawDp += stepPx / density
                filtDp += slowFilter.dx / density
            }
            assertTrue("Slow fine adjustment at ${fps}Hz must not be cut ($rawDp vs $filtDp)", abs(rawDp - filtDp) < 0.05f)
        }
    }

    @Test
    fun mixedFastMoveWithTremorSuppressesOscillationAndReleaseAnchorPreservesIntentionalMove() {
        val filter = MutablePointerTremorFilter()
        val density = 2f
        val fps = 120
        val dtSec = 1f / fps
        val dtNs = (dtSec * 1_000_000_000f).toLong()
        val moveSpeed = 150f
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
            filter.step((rawX - prevRawX) * density, 0f, dtNs, density, strengthPercent = 60)
            prevRawX = rawX
            filtX += filter.dx / density
            assertEquals(filter.voluntaryVxDpPerSec * dtSec, filter.dx / density, 0.001f)
            if (t > 0.5f) {
                rawErr += (rawX - trueX)
                filtErr += (filtX - trueX)
            }
        }
        val rawRms = rmsCentered(rawErr)
        val filtRms = rmsCentered(filtErr)
        assertTrue(
            "Mixed fast sweep + tremor should still suppress shake clearly (${filtRms} vs ${rawRms})",
            filtRms < rawRms * 0.65f,
        )
        assertTrue("Mixed fast sweep net travel should stay close to 225dp, got ${filter.netTravelDp}", filter.netTravelDp in 212f..230f)
        assertTrue("Filtered position and netTravelDp must match", abs(filtX - filter.netTravelDp) < 0.05f)

        // Release anchor must never undo an intentional monotonic straight move after tremor
        filter.reset()
        var nowNs = 2_000_000_000L
        prevRawX = 0f
        for (i in 1..100) {
            val raw = 6f * sin(2.0 * PI * 5.5 * (i * dtSec)).toFloat()
            filter.step((raw - prevRawX) * density, 0f, dtNs, density, strengthPercent = 80)
            prevRawX = raw
            nowNs += dtNs
            filter.recordCursorAnchor(nowNs, 500f, 600f)
        }
        assertTrue(filter.tremorConfidence > 0.75f)
        var curX = 500f
        for (i in 1..12) {
            val stepPx = 1.0f * density
            filter.step(stepPx, 0f, dtNs, density, strengthPercent = 80)
            curX += stepPx
            nowNs += dtNs
            filter.recordCursorAnchor(nowNs, curX, 600f)
        }
        assertNull(
            "Release anchor must not roll back an intentional straight displacement",
            filter.resolveReleaseAnchor(nowNs + 4_000_000L, curX, 600f, density, strengthPercent = 80),
        )
    }

    @Test
    fun lowAmplitudeFourHzCircularAndSingleAxisTremorsAreSuppressedWithoutDriftAcrossRates() {
        val density = 2f
        val freqHz = 4.0f
        val ampDp = 1.0f
        for (fps in listOf(60, 120, 240)) {
            val dtSec = 1f / fps
            val dtNs = (dtSec * 1_000_000_000f).toLong()
            val totalSteps = (2.5f * fps).toInt()
            val measureStart = fps // 1.0s settle; [1.0s..2.5s] spans exactly 6 full 4Hz cycles

            // 1. 2D circular tremor (radius 1dp, 4Hz)
            val circFilter = MutablePointerTremorFilter()
            var prevRx = ampDp
            var prevRy = 0f
            var fx = 0f
            var fy = 0f
            val rawCircX = ArrayList<Float>()
            val rawCircY = ArrayList<Float>()
            val filtCircX = ArrayList<Float>()
            val filtCircY = ArrayList<Float>()
            for (i in 1..totalSteps) {
                val angle = 2.0 * PI * freqHz * (i * dtSec)
                val rx = ampDp * cos(angle).toFloat()
                val ry = ampDp * sin(angle).toFloat()
                circFilter.step((rx - prevRx) * density, (ry - prevRy) * density, dtNs, density, strengthPercent = 80)
                prevRx = rx
                prevRy = ry
                fx += circFilter.dx / density
                fy += circFilter.dy / density
                if (i >= measureStart) {
                    rawCircX += rx
                    rawCircY += ry
                    filtCircX += fx
                    filtCircY += fy
                }
            }
            val rawCircRms = rmsCentered2d(rawCircX, rawCircY)
            val filtCircRms = rmsCentered2d(filtCircX, filtCircY)
            val circAtten = 1f - filtCircRms / rawCircRms
            val circDrift = hypot(filtCircX.last() - filtCircX.first(), filtCircY.last() - filtCircY.first())
            assertTrue(
                "2D 1dp/4Hz circular tremor at ${fps}Hz must attenuate >= 40%, got ${(circAtten * 100f)}%",
                circAtten >= 0.40f,
            )
            assertTrue(
                "2D 1dp/4Hz circular tremor at ${fps}Hz must not drift across 6 cycles, got $circDrift dp",
                circDrift < 0.5f,
            )

            // 2. 1D single-axis tremor (amplitude 1dp, 4Hz)
            val lineFilter = MutablePointerTremorFilter()
            var prevLineX = 0f
            var lineFx = 0f
            val rawLineX = ArrayList<Float>()
            val filtLineX = ArrayList<Float>()
            for (i in 1..totalSteps) {
                val rx = ampDp * sin(2.0 * PI * freqHz * (i * dtSec)).toFloat()
                lineFilter.step((rx - prevLineX) * density, 0f, dtNs, density, strengthPercent = 80)
                prevLineX = rx
                lineFx += lineFilter.dx / density
                if (i >= measureStart) {
                    rawLineX += rx
                    filtLineX += lineFx
                }
            }
            val rawLineRms = rmsCentered(rawLineX)
            val filtLineRms = rmsCentered(filtLineX)
            val lineAtten = 1f - filtLineRms / rawLineRms
            val lineDrift = abs(filtLineX.last() - filtLineX.first())
            assertTrue(
                "1D 1dp/4Hz tremor at ${fps}Hz must attenuate >= 40%, got ${(lineAtten * 100f)}%",
                lineAtten >= 0.40f,
            )
            assertTrue(
                "1D 1dp/4Hz tremor at ${fps}Hz must not drift across 6 cycles, got $lineDrift dp",
                lineDrift < 0.5f,
            )
        }
    }

    private fun rmsCentered2d(xs: List<Float>, ys: List<Float>): Float {
        if (xs.isEmpty() || xs.size != ys.size) return 0f
        val meanX = xs.sum() / xs.size
        val meanY = ys.sum() / ys.size
        var sumSq = 0.0
        for (i in xs.indices) {
            val dx = (xs[i] - meanX).toDouble()
            val dy = (ys[i] - meanY).toDouble()
            sumSq += dx * dx + dy * dy
        }
        return sqrt(sumSq / xs.size).toFloat()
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
