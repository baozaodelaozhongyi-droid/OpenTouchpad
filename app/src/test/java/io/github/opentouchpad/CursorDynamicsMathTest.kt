package io.github.opentouchpad

import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CursorDynamicsMathTest {
    @Test
    fun settledMotionWaitsForDecayButStaticGripMayStop() {
        val state = MutableCursorDynamicsState()
        state.snapTo(1f, 3.5f, 0f, 0f)
        assertTrue(state.isSettled(1f, 3.5f, 0f, 0f))
        assertTrue(!state.canStopFrames(1f, 3.5f, 0f, 0f))
        state.snapTo(1f, 0f, 1f, 0.5f)
        assertTrue(!state.canStopFrames(1f, 0f, 1f, 0.5f))
        repeat(120) { stepCursorDynamicsInPlace(state, 1f, 0f, 0f, 0f, 1f / 120f) }
        assertTrue(state.canStopFrames(1f, 0f, 0f, 0f))
        state.snapTo(CURSOR_ARMED_GRIP_SCALE, 0f, 0f, 0f)
        assertTrue(state.canStopFrames(CURSOR_ARMED_GRIP_SCALE, 0f, 0f, 0f))
    }

    @Test
    fun ordinaryBoostStartsOnlyAboveThresholdWithUnitMinimum() {
        assertEquals(1f, POINTER_ACCEL_DEFAULT_MIN_MULTIPLIER, 0f)
        assertEquals(1.45f, POINTER_ACCEL_DEFAULT_MAX_MULTIPLIER, 0f)
        assertEquals(160f, POINTER_ACCEL_DEFAULT_THRESHOLD_DP_PER_SEC, 0f)
        for (threshold in 60..400 step 10) {
            val t = threshold.toFloat()
            for (speed in 0..threshold) {
                assertEquals(1f, computePointerAccelerationMultiplier(speed.toFloat(), 1f, 2.5f, t), 0f)
            }
            assertTrue(computePointerAccelerationMultiplier(t * 1.01f, 1f, 2.5f, t) > 1f)
        }
        assertEquals(1.009502f, computePointerAccelerationMultiplier(200f), 0.000001f)
        assertEquals(1.124377f, computePointerAccelerationMultiplier(320f), 0.000001f)
        assertEquals(1.330232f, computePointerAccelerationMultiplier(900f), 0.000001f)
        assertEquals(1.45f, computePointerAccelerationMultiplier(Float.MAX_VALUE), 0f)
    }

    @Test
    fun ordinarySlowdownRecoversGraduallyAndScalesWithThreshold() {
        for (threshold in listOf(60f, 160f, 400f)) {
            fun slow(v: Float) = computePointerAccelerationMultiplier(v, 0.35f, 1f, threshold)
            assertEquals(0.35f, slow(0f), 0f)
            assertEquals(0.61f, slow(threshold / 2), 0.000001f)
            assertEquals(0.771770f, slow(threshold), 0.000001f)
            assertTrue(slow(threshold) < slow(threshold * 2))
            assertTrue(slow(threshold * 20) < 1f)
            assertEquals(1f, slow(Float.MAX_VALUE), 0f)
            // Changing the ceiling only affects the excess speed above T.
            assertEquals(slow(threshold), computePointerAccelerationMultiplier(threshold, 0.35f, 2.5f, threshold), 0f)
        }
        for (speed in 0..800 step 5) {
            val v = speed.toFloat()
            assertEquals(dragPrecisionMultiplier(v), computePointerAccelerationMultiplier(v, 0.35f, 1f), 0f)
        }
    }

    @Test
    fun ordinaryOutputHasMonotoneBoundedMarginalSensitivityAcrossBothRises() {
        // For a convex output, each measured secant lies between the analytic
        // derivatives at its endpoints. Check the production Float gain, with
        // Double differences so the only significant rounding is in the gain.
        fun marginalRise(ratio: Double): Double {
            val inverse = 1.0 / kotlin.math.sqrt(1.0 + ratio * ratio)
            return 1.0 - inverse * inverse * inverse
        }
        for (floor in listOf(0.25f, 0.35f, 0.75f, 0.9999f, 1f)) {
            for (ceiling in listOf(1f, 1.0001f, 1.45f, 2.5f)) {
                for (t in listOf(60f, 123f, 160f, 400f)) {
                    fun slope(v: Double) = floor + (1.0 - floor) * marginalRise(v / (0.375 * t)) +
                        (ceiling - 1.0) * marginalRise(maxOf(0.0, v - t) / (0.5 * t))
                    val step = t / 64.0
                    var previousGain = floor
                    var previousOutput = 0.0
                    var previousSlope = floor.toDouble()
                    for (i in 1..1024) {
                        val v = i * step
                        val gain = computePointerAccelerationMultiplier(v.toFloat(), floor, ceiling, t)
                        val output = v * gain
                        val secant = (output - previousOutput) / step
                        val tolerance = 0.0003
                        assertTrue(gain >= previousGain && gain <= ceiling)
                        assertTrue(secant >= previousSlope - 2 * tolerance)
                        assertTrue(secant <= ceiling + tolerance)
                        assertTrue(secant >= slope(v - step) - tolerance)
                        assertTrue(secant <= slope(v) + tolerance)
                        previousGain = gain
                        previousOutput = output
                        previousSlope = secant
                    }
                }
            }
        }
    }

    @Test
    fun ordinaryThresholdHasMatchingOneSidedOutputSlopes() {
        for (t in listOf(60f, 160f, 400f)) {
            for (floor in listOf(0.25f, 1f)) {
                fun output(v: Float) = v.toDouble() * computePointerAccelerationMultiplier(v, floor, 2.5f, t)
                val h = t / 256f
                val left = (output(t) - output(t - h)) / h
                val right = (output(t + h) - output(t)) / h
                assertEquals(left, right, 0.0005)
                if (floor == 1f) assertEquals(1.0, left, 0.0)
            }
        }
    }

    @Test
    fun pointerCurveClampsInvalidInputsWithoutIgnoringSmallValidAdjustments() {
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            assertEquals(1f, computePointerAccelerationMultiplier(bad, 0.25f, 2.5f), 0f)
            for (v in listOf(0f, 90f, 300f, 700f)) {
                assertEquals(computePointerAccelerationMultiplier(v), computePointerAccelerationMultiplier(v, bad, bad, bad), 0f)
            }
        }
        for (v in listOf(-10f, 0f, 15f, 90f, 400f, 750f, Float.MAX_VALUE)) {
            fun gain(min: Float, max: Float, t: Float) = computePointerAccelerationMultiplier(v, min, max, t)
            assertEquals(gain(0.25f, 2.5f, 60f), gain(-1f, 5f, 10f), 0f)
            assertEquals(gain(1f, 1f, 400f), gain(2f, -5f, 500f), 0f)
            assertEquals(gain(0.5f, 2f, 400f), gain(0.5f, 2f, 999f), 0f)
        }
        assertEquals(0.25f, computePointerAccelerationMultiplier(-10f, 0.25f), 0f)
        assertEquals(0.9999f, computePointerAccelerationMultiplier(0f, 0.9999f), 0f)
        assertTrue(computePointerAccelerationMultiplier(600f, 1f, 1.0001f) > 1f)
    }

    @Test
    fun pointerBallisticsSeedsAtFloorAndCoalescesUnsignedTravelFromTimeZero() {
        val state = MutablePointerBallisticsState()
        fun step(dx: Float, ns: Long) = state.onMove(dx, 0f, ns, 3f, minMultiplier = 0.7f)
        assertEquals(0.7f, step(0f, 0L), 0f)
        assertEquals(0.7f, step(3.6f, 800_000L), 0f)
        assertEquals(3.6f, state.pendingDxPx, 0f)
        assertEquals(0f, state.smoothedSpeedDpPerSec, 0f)
        val gain = step(-3.6f, 1_500_000L)
        assertEquals(0f, state.pendingDxPx, 0f)
        assertEquals(0f, state.smoothedVxDpPerSec, 0f)
        assertTrue(state.smoothedSpeedDpPerSec > 0f)
        assertTrue(gain > 0.7f)
        state.reset()
        assertEquals(0L, state.lastEventTimeNs)
        assertEquals(1f, state.multiplier, 0f)
        assertEquals(0.7f, step(0f, 0L), 0f)
    }

    @Test
    fun ordinarySpeedAndGainMatchAtEverySharedFrameDuringSpeedChangesAndReversals() {
        val rates = listOf(60, 120, 240)
        val states = rates.map { MutablePointerBallisticsState() }
        val reference = states.first()
        var time = 0L
        fun move(state: MutablePointerBallisticsState, dx: Float, t: Long) =
            state.onMove(dx, 0f, t, 2f, 0.35f, 2.5f, 160f)
        for (state in states) move(state, 0f, time)
        // Round to a common frame duration divisible by four.
        // Compare transient values, including crossings of the old 40..180 ramp.
        for (speed in listOf(25f, 90f, 160f, 420f, 800f, -800f, 0f, -150f, 40f)) {
            val duration = 16_666_668L
            val dx = speed * 2f / 60f
            for ((index, hz) in rates.withIndex()) {
                val state = states[index]
                val count = hz / 60
                for (part in 1..count) move(state, dx / count, time + duration * part / count)
                assertEquals(reference.smoothedSpeedDpPerSec, state.smoothedSpeedDpPerSec, 0.0003f)
                assertEquals(reference.multiplier, state.multiplier, 0.000002f)
            }
            time += duration
        }
    }

    @Test
    fun ordinaryEstimatorHasTheSameStepResponseAtSlowAndFastSpeeds() {
        for (speed in listOf(10f, 80f, 160f, 350f, 1200f)) {
            val state = MutablePointerBallisticsState()
            var time = 0L
            state.onMove(0f, 0f, time, 1f)
            for (ms in listOf(4, 8, 10, 22, 44, 60, 60)) {
                time += ms * 1_000_000L
                val gain = state.onMove(speed * ms / 1000f, 0f, time, 1f)
                val r = time / 11_000_000.0
                val expected = (speed * (1.0 - (1.0 + r) * kotlin.math.exp(-r))).toFloat()
                assertEquals(expected, state.smoothedSpeedDpPerSec, 0.0003f)
                assertEquals(computePointerAccelerationMultiplier(expected), gain, 0.000002f)
            }
            assertEquals(computePointerAccelerationMultiplier(speed), state.multiplier, 0.000002f)
        }
    }

    @Test
    fun ordinaryPauseClearsPendingTravelAndBothVelocityHistoriesAtEightyMs() {
        val state = MutablePointerBallisticsState()
        val fresh = MutablePointerBallisticsState()
        state.onMove(0f, 0f, 0L, 2f)
        assertTrue(state.onMove(80f, 40f, 10_000_000L, 2f) > 1f)
        state.onMove(4f, 4f, 11_000_000L, 2f)
        fresh.onMove(0f, 0f, 10_000_000L, 2f)
        for (time in listOf(90_000_000L, 98_000_000L, 102_000_000L)) {
            val expected = fresh.onMove(1f, 0f, time, 2f, minMultiplier = 0.25f)
            assertEquals(expected, state.onMove(1f, 0f, time, 2f, minMultiplier = 0.25f), 0f)
            assertEquals(fresh.smoothedSpeedDpPerSec, state.smoothedSpeedDpPerSec, 0f)
            assertEquals(fresh.smoothedVxDpPerSec, state.smoothedVxDpPerSec, 0f)
            assertEquals(0f, state.smoothedVyDpPerSec, 0f)
        }
    }

    @Test
    fun invalidOrStaleReportsCannotPoisonVelocityOrRewindTheClock() {
        val state = MutablePointerBallisticsState()
        state.onMove(0f, 0f, 8_000_000L, 1f)
        val gain = state.onMove(24f, 0f, 16_000_000L, Float.NaN)
        assertTrue(gain > 1f)
        val speed = state.smoothedSpeedDpPerSec
        assertEquals(gain, state.onMove(50f, 0f, 9_000_000L, 1f), 0f)
        assertEquals(gain, state.onMove(Float.NaN, 0f, 18_000_000L, 1f), 0f)
        assertEquals(gain, state.onMove(0f, Float.POSITIVE_INFINITY, 20_000_000L, 1f), 0f)
        assertEquals(16_000_000L, state.lastEventTimeNs)
        assertEquals(gain, state.onMove(Float.MAX_VALUE, 0f, 24_000_000L, 1f), 0f)
        assertEquals(speed, state.smoothedSpeedDpPerSec, 0f)
        assertTrue(state.onMove(24f, 0f, 32_000_000L, -1f) > gain)
        assertTrue(state.smoothedVxDpPerSec.isFinite())
    }

    @Test
    fun pointerBallisticsReversalDoesNotBrakeAndCrossesZeroForCursorBank() {
        val state = MutablePointerBallisticsState()
        val density = 3f
        val minMul = 0.70f
        val maxMul = 1.80f
        val thresh = 140f
        val dtNs = 1_000_000_000L / 120L
        var t = 1_000_000_000L
        state.onMove(0f, 0f, t, density, minMul, maxMul, thresh)

        // Steady fast rightward swipe at +350 dp/s
        val stepRightPx = (350f * density) / 120f
        repeat(24) {
            t += dtNs
            state.onMove(stepRightPx, 0f, t, density, minMul, maxMul, thresh)
        }
        val speedBeforeReversal = state.smoothedSpeedDpPerSec
        val mulBeforeReversal = state.multiplier
        assertTrue("Expected signed vx > 300 dp/s, got ${state.smoothedVxDpPerSec}", state.smoothedVxDpPerSec > 300f)
        assertTrue("Expected scalar speed ~350 dp/s, got $speedBeforeReversal", speedBeforeReversal in 335f..355f)
        val steadyGain = computePointerAccelerationMultiplier(350f, minMul, maxMul, thresh)
        assertTrue(steadyGain > 1.25f)
        assertEquals(steadyGain, mulBeforeReversal, 0.0001f)

        // Immediately reverse leftward at -350 dp/s:
        // 1) Signed vx crosses zero immediately so cursor visual banking flips without lag;
        // 2) Unsigned scalar speed and acceleration multiplier stay in the high-speed boost zone (NEVER brake to minMul!).
        repeat(6) { idx ->
            t += dtNs
            val mul = state.onMove(-stepRightPx, 0f, t, density, minMul, maxMul, thresh)
            assertTrue(
                "Expected negative signed vx on reversal frame $idx, got ${state.smoothedVxDpPerSec}",
                state.smoothedVxDpPerSec < 0f,
            )
            assertTrue(
                "Expected scalar speed to stay near 350 dp/s on reversal frame $idx, got ${state.smoothedSpeedDpPerSec}",
                state.smoothedSpeedDpPerSec in 330f..360f,
            )
            assertEquals("Reversal frame $idx", mulBeforeReversal, mul, 0.0001f)
        }

        // Rapid back-and-forth oscillation (+350 / -350 dp/s alternating) must also never brake
        repeat(10) { idx ->
            t += dtNs
            val dir = if (idx % 2 == 0) 1f else -1f
            val mul = state.onMove(dir * stepRightPx, 0f, t, density, minMul, maxMul, thresh)
            assertTrue(
                "Scalar speed must stay high during oscillation step $idx, got ${state.smoothedSpeedDpPerSec}",
                state.smoothedSpeedDpPerSec > 330f,
            )
            assertEquals("Oscillation step $idx", mulBeforeReversal, mul, 0.0001f)
        }
    }

    @Test
    fun pressSpringShortTapMomentumContinuesSmoothlyAndSettlesWithoutOvershoot() {
        fun simulateTap(hz: Int, tapMs: Float): Triple<Float, Float, Boolean> {
            val state = MutablePressSpringState()
            state.applyDownImpulse()
            // Position must never jump instantaneously on ACTION_DOWN
            assertEquals(0f, state.press, 0.0001f)

            val dtSec = 1f / hz
            var elapsedMs = 0f
            var peakPress = 0f
            var minAfterPeak = 1f
            var passedPeak = false
            val totalSteps = (0.65f * hz).roundToInt()

            repeat(totalSteps) {
                elapsedMs += dtSec * 1000f
                val isDown = elapsedMs <= tapMs
                stepPressSpringInPlace(
                    state = state,
                    targetPress = if (isDown) 1f else 0f,
                    targetTiltX = if (isDown) 0.6f else 0f,
                    targetTiltY = if (isDown) -0.4f else 0f,
                    dtSec = dtSec,
                )
                if (state.press > peakPress) {
                    peakPress = state.press
                } else if (!isDown && state.press < peakPress - 0.02f) {
                    passedPeak = true
                }
                if (passedPeak) {
                    minAfterPeak = minOf(minAfterPeak, state.press)
                }
            }
            return Triple(peakPress, minAfterPeak, state.isSettled(0f, 0f, 0f))
        }

        val (peak35_60, min35_60, settled35_60) = simulateTap(60, 35f)
        val (peak35_120, min35_120, settled35_120) = simulateTap(120, 35f)
        val (peak35_240, min35_240, settled35_240) = simulateTap(240, 35f)

        // 35ms short tap continues downward via momentum into ~0.60..0.82 cushion arc
        assertTrue("Expected 35ms tap peak in 0.60..0.82 at 60Hz, got $peak35_60", peak35_60 in 0.60f..0.82f)
        assertTrue("Expected 35ms tap peak in 0.60..0.82 at 120Hz, got $peak35_120", peak35_120 in 0.60f..0.82f)
        assertTrue("Expected 35ms tap peak in 0.60..0.82 at 240Hz, got $peak35_240", peak35_240 in 0.60f..0.82f)
        assertEquals(peak35_120, peak35_240, 0.02f)

        // Near-critical damping returns cleanly without bouncy overshoot
        assertTrue("Unexpected release overshoot at 60Hz: $min35_60", min35_60 >= -0.01f)
        assertTrue("Unexpected release overshoot at 120Hz: $min35_120", min35_120 >= -0.01f)
        assertTrue("Unexpected release overshoot at 240Hz: $min35_240", min35_240 >= -0.01f)
        assertTrue(settled35_60)
        assertTrue(settled35_120)
        assertTrue(settled35_240)
    }

    @Test
    fun cursorLongPressChargeProgressAndScaleRampSmoothlyAfterDelay() {
        assertEquals(0f, computeCursorLongPressChargeProgress(0L, 600L), 0.0001f)
        assertEquals(0f, computeCursorLongPressChargeProgress(150L, 600L), 0.0001f)
        assertEquals(CURSOR_PRESENCE_LIFT_SCALE, computeCursorLongPressChargeScale(0f), 0.0001f)

        var prevProg = 0f
        var prevScale = CURSOR_PRESENCE_LIFT_SCALE
        for (ms in 200L..600L step 50L) {
            val prog = computeCursorLongPressChargeProgress(ms, 600L)
            val scale = computeCursorLongPressChargeScale(prog)
            assertTrue("Charge progress should increase at $ms ms", prog > prevProg)
            assertTrue("Charge scale should contract at $ms ms", scale < prevScale)
            assertTrue(scale in CURSOR_DYNAMICS_MIN_SCALE..CURSOR_DYNAMICS_MAX_SCALE)
            prevProg = prog
            prevScale = scale
        }

        assertEquals(1f, computeCursorLongPressChargeProgress(600L, 600L), 0.0001f)
        assertEquals(1f, computeCursorLongPressChargeProgress(900L, 600L), 0.0001f)
        assertEquals(CURSOR_LONG_PRESS_CHARGE_MIN_SCALE, computeCursorLongPressChargeScale(1f), 0.0001f)
        assertEquals(0f, computeCursorLongPressChargeProgress(200L, 120L), 0.0001f)
    }

    @Test
    fun cursorVelocityBankEdgePushAndBlockedShakeStayWithinEnvelope() {
        // Deadzone keeps slow micro-aiming completely upright
        assertEquals(0f, computeCursorVelocityBankDeg(0f), 0.0001f)
        assertEquals(0f, computeCursorVelocityBankDeg(55f), 0.0001f)
        assertEquals(0f, computeCursorVelocityBankDeg(-55f), 0.0001f)

        // Symmetric bounded bank within ±3.5°
        val bankRight = computeCursorVelocityBankDeg(450f)
        val bankLeft = computeCursorVelocityBankDeg(-450f)
        assertTrue(bankRight in 1f..CURSOR_DYNAMICS_MAX_BANK_DEG)
        assertEquals(-bankRight, bankLeft, 0.0001f)
        assertTrue(kotlin.math.abs(computeCursorVelocityBankDeg(5000f)) <= CURSOR_DYNAMICS_MAX_BANK_DEG)

        // Edge push is 0 unless actively pushing outward past min/max boundary
        assertEquals(0f, computeCursorEdgePushAmount(100f, 1079f, -10f, 3f), 0.0001f)
        assertEquals(0f, computeCursorEdgePushAmount(-5f, 1079f, 5f, 3f), 0.0001f) // moving back inside
        assertEquals(0f, computeCursorEdgePushAmount(0f, 1079f, 0f, 3f), 0.0001f)  // sliding parallel
        val pushLeft = computeCursorEdgePushAmount(-12f, 1079f, -12f, 3f)
        val pushRight = computeCursorEdgePushAmount(1091f, 1079f, 12f, 3f)
        assertTrue(pushLeft in 0.1f..1f)
        assertEquals(pushLeft, pushRight, 0.0001f)

        // Blocked shake starts at 0, oscillates strictly inside ±3.5°, returns to 0 after duration
        assertEquals(0f, computeCursorBlockedShakeDeg(0f), 0.0001f)
        var maxShake = 0f
        for (i in 1..21) {
            val deg = computeCursorBlockedShakeDeg(i * 0.01f)
            assertTrue(kotlin.math.abs(deg) <= CURSOR_DYNAMICS_MAX_ANGLE_DEG)
            maxShake = maxOf(maxShake, kotlin.math.abs(deg))
        }
        assertTrue(maxShake > 1.8f)
        assertEquals(0f, computeCursorBlockedShakeDeg(CURSOR_BLOCKED_SHAKE_DURATION_SEC), 0.0001f)
    }

    @Test
    fun cursorDynamicsSpringClickPeckLatchAndShakeRespectEnvelopeAndSettle() {
        val state = MutableCursorDynamicsState()

        // 1. Click peck never jumps position, dips gently near 0.90f then settles smoothly to 1.0f without overshoot flicker
        state.triggerClickPeck()
        assertEquals(1f, state.scale, 0.0001f)
        var minScaleSeen = 1f
        var maxScaleSeen = 1f
        repeat(80) {
            stepCursorDynamicsInPlace(state, targetScale = 1f, targetBankDeg = 0f, targetSquishX = 0f, targetSquishY = 0f, dtSec = 1f / 120f)
            minScaleSeen = minOf(minScaleSeen, state.renderScaleX)
            maxScaleSeen = maxOf(maxScaleSeen, state.renderScaleX)
            assertTrue(state.renderScaleX in CURSOR_DYNAMICS_MIN_SCALE..CURSOR_DYNAMICS_MAX_SCALE)
            assertTrue(state.renderScaleY in CURSOR_DYNAMICS_MIN_SCALE..CURSOR_DYNAMICS_MAX_SCALE)
        }
        assertTrue("Click peck should dip smoothly near 0.90f (actual $minScaleSeen)", minScaleSeen in 0.88f..0.92f)
        assertTrue("Click peck should settle cleanly without jarring overshoot (max $maxScaleSeen)", maxScaleSeen in 1.00f..1.005f)
        repeat(60) {
            stepCursorDynamicsInPlace(state, targetScale = 1f, targetBankDeg = 0f, targetSquishX = 0f, targetSquishY = 0f, dtSec = 1f / 120f)
        }
        assertTrue(state.isSettled(1f, 0f, 0f, 0f))

        // 2. Latch pop from charged 0.89f expands gently then settles at 0.94f grip scale
        state.snapTo(CURSOR_LONG_PRESS_CHARGE_MIN_SCALE, 0f, 0f, 0f)
        state.triggerLatchPop(fromCharge = true)
        var peakLatch = 0f
        repeat(100) {
            stepCursorDynamicsInPlace(state, targetScale = CURSOR_ARMED_GRIP_SCALE, targetBankDeg = 0f, targetSquishX = 0f, targetSquishY = 0f, dtSec = 1f / 120f)
            peakLatch = maxOf(peakLatch, state.renderScaleX)
            assertTrue(state.renderScaleX in CURSOR_DYNAMICS_MIN_SCALE..CURSOR_DYNAMICS_MAX_SCALE)
        }
        assertTrue("Latch pop should expand smoothly to >= 0.94f (peak $peakLatch)", peakLatch in CURSOR_ARMED_GRIP_SCALE..0.96f)
        assertTrue(state.isSettled(CURSOR_ARMED_GRIP_SCALE, 0f, 0f, 0f))

        // 3. Combined max bank + blocked shake + squish never breaches envelope bounds and settles completely
        state.snapTo(CURSOR_PRESENCE_LIFT_SCALE, CURSOR_DYNAMICS_MAX_BANK_DEG, 1f, 1f)
        state.triggerBlockedShake()
        repeat(100) {
            stepCursorDynamicsInPlace(state, targetScale = 1f, targetBankDeg = 0f, targetSquishX = 0f, targetSquishY = 0f, dtSec = 1f / 120f)
            assertTrue(state.renderScaleX in CURSOR_DYNAMICS_MIN_SCALE..CURSOR_DYNAMICS_MAX_SCALE)
            assertTrue(state.renderScaleY in CURSOR_DYNAMICS_MIN_SCALE..CURSOR_DYNAMICS_MAX_SCALE)
            assertTrue(kotlin.math.abs(state.renderAngleDeg) <= CURSOR_DYNAMICS_MAX_ANGLE_DEG)
        }
        assertTrue(state.isSettled(1f, 0f, 0f, 0f))
    }

    @Test
    fun edgeHapticTrackerEnforces14DpHysteresisAnd180MsCooldownPerAxis() {
        val tracker = CursorEdgeHapticTracker()
        val density = 3f // 14dp = 42px
        val maxX = 1079f
        val maxY = 1919f

        tracker.syncInitialPosition(500f, 900f, maxX, maxY)

        // 1. First hit on left edge triggers CURSOR_EDGE_LEFT
        assertEquals(CURSOR_EDGE_LEFT, tracker.onCursorMoved(0f, 900f, maxX, maxY, density, nowMs = 1000L))

        // 2. Sliding vertically along left edge does not re-trigger even well after 180ms
        assertEquals(CURSOR_EDGE_NONE, tracker.onCursorMoved(0f, 600f, maxX, maxY, density, nowMs = 1500L))
        assertEquals(CURSOR_EDGE_NONE, tracker.onCursorMoved(0f, 300f, maxX, maxY, density, nowMs = 2000L))

        // 3. Moving away < 14dp (e.g., 30px < 42px) and back to edge does NOT re-arm or trigger
        assertEquals(CURSOR_EDGE_NONE, tracker.onCursorMoved(30f, 300f, maxX, maxY, density, nowMs = 2100L))
        assertEquals(CURSOR_EDGE_NONE, tracker.onCursorMoved(0f, 300f, maxX, maxY, density, nowMs = 2300L))

        // 4. Moving >= 14dp (50px >= 42px) then hitting edge BEFORE 180ms cooldown still suppresses buzz
        assertEquals(CURSOR_EDGE_LEFT, tracker.onCursorMoved(0f, 300f, maxX, maxY, density, nowMs = 2300L).let {
            // Re-arm properly first after waiting >= 180ms since 1000L -> wait, 2300L didn't trigger because leftArmed was false!
            // Now move to 50px at 2400L (re-arms), hit left at 2500L (triggers), then quickly bounce to 50px and back within 180ms:
            tracker.onCursorMoved(50f, 300f, maxX, maxY, density, nowMs = 2400L)
            tracker.onCursorMoved(0f, 300f, maxX, maxY, density, nowMs = 2500L)
        })
        assertEquals(CURSOR_EDGE_NONE, tracker.onCursorMoved(50f, 300f, maxX, maxY, density, nowMs = 2550L))
        assertEquals(CURSOR_EDGE_NONE, tracker.onCursorMoved(0f, 300f, maxX, maxY, density, nowMs = 2600L)) // only 100ms < 180ms

        // 5. After leaving >= 14dp AND >= 180ms since last trigger (2500L), hitting edge re-triggers
        assertEquals(CURSOR_EDGE_NONE, tracker.onCursorMoved(50f, 300f, maxX, maxY, density, nowMs = 2620L))
        assertEquals(CURSOR_EDGE_LEFT, tracker.onCursorMoved(0f, 300f, maxX, maxY, density, nowMs = 2700L))

        // 6. Y-axis triggers independently right after X-axis trigger
        assertEquals(CURSOR_EDGE_TOP, tracker.onCursorMoved(0f, 0f, maxX, maxY, density, nowMs = 2710L))

        // 7. Starting touch while already at right/bottom edge suppresses initial false tick
        tracker.syncInitialPosition(maxX, maxY, maxX, maxY)
        assertEquals(CURSOR_EDGE_NONE, tracker.onCursorMoved(maxX, maxY, maxX, maxY, density, nowMs = 3000L))

        // 8. Reset clears cooldown and re-arms edges cleanly (used when edgeHaptics is toggled)
        tracker.reset()
        assertEquals(CURSOR_EDGE_RIGHT, tracker.onCursorMoved(maxX, 500f, maxX, maxY, density, nowMs = 3010L))
    }

    @Test
    fun disabledGainPreservesBankVelocityAndClearsScalarHistory() {
        val state = MutablePointerBallisticsState()
        val reference = MutablePointerBallisticsState()
        for (i in 0..10) {
            val t = 1_000_000_000L + i * 8_000_000L
            val enabled = i < 4 || i > 8
            val gain = state.onMove(12f, 4f, t, 2f, accelerationEnabled = enabled)
            reference.onMove(12f, 4f, t, 2f)
            assertEquals(reference.smoothedVxDpPerSec, state.smoothedVxDpPerSec, 0.001f)
            if (!enabled) {
                assertEquals(0f, state.smoothedSpeedDpPerSec, 0f)
                assertEquals(1f, gain, 0f)
            }
        }
        assertTrue(state.multiplier > 1f)
    }

    @Test
    fun smoothingScalesWithStrengthAndBypassForgetsResidualButTracksFlicks() {
        val filter = MutablePointerFilter()
        var previous = 1f
        for (strength in 2..30 step 2) {
            filter.reset()
            filter.step(1f, 0f, 4_000_000L, 2f, strength)
            assertTrue(filter.dx > 0f && filter.dx < previous)
            previous = filter.dx
            filter.step(0f, 0f, 500_000_000L, 2f, strength)
            assertEquals(1f, previous + filter.dx, 0.0001f)
        }
        filter.reset()
        filter.step(1f, -1f, 4_000_000L, 2f)
        assertTrue(filter.dx in 0.24f..0.26f)
        // This would normally be deferred as a possible last MOVE before UP.
        filter.step(4f, -2f, 8_000_000L, 2f, 0)
        assertEquals(4f, filter.dx, 0f)
        assertEquals(-2f, filter.dy, 0f)
        filter.step(0f, 0f, 16_000_000L, 2f, 14)
        assertEquals(0f, filter.dx, 0f)
        assertEquals(0f, filter.dy, 0f)
        filter.step(30f, 0f, 8_000_000L, 2f, 0)
        assertTrue(filter.speed > 145f)
        val signedSpeed = filter.speed
        filter.clearSmoothing()
        assertEquals(signedSpeed, filter.speed, 0f)
    }

    @Test
    fun lightSmoothingNeverInheritsTheTwelveMillisecondReleaseFloor() {
        for (strength in listOf(2, 6, 10, 14, 30)) {
            val filter = MutablePointerFilter()
            filter.step(1f, 0f, 4_000_000L, 2f, strength)
            val stored = 1f - filter.dx
            filter.step(40f, 0f, 4_000_000L, 2f, strength)
            val release = computeVrrEmaAlpha(0.004f, minOf(strength, 12) / 1000f)
            assertEquals(40f + stored * release, filter.dx, 0.00001f)
        }
    }

    @Test
    fun dragFloorRespectsLowerPointerMinimumAndKeepsTheSameSmoothShape() {
        for (percent in 25..95 step 5) {
            val floor = percent / 100f
            assertEquals(floor, dragPrecisionMultiplier(0f, precisionFloor = floor), 0f)
            assertEquals(0.25f, dragPrecisionMultiplier(0f, true, 0.25f, precisionFloor = floor), 0f)
            for (speed in listOf(10f, 60f, 150f, 400f, 1200f)) {
                val expected = 1f - (1f - floor) / kotlin.math.sqrt(1f + speed * speed / 3600f)
                assertEquals(expected, dragPrecisionMultiplier(speed, precisionFloor = floor), 0.00001f)
            }
        }
        assertEquals(0.25f, dragPrecisionMultiplier(0f, precisionFloor = -1f), 0f)
        assertEquals(0.35f, dragPrecisionMultiplier(0f, precisionFloor = Float.NaN), 0f)
        assertEquals(1f, dragPrecisionMultiplier(0f, precisionFloor = 1f), 0f)
        assertEquals(
            computePointerAccelerationMultiplier(20f, 0.4f),
            dragPrecisionMultiplier(20f, true, 0.4f, precisionFloor = 1f),
            0f,
        )
    }

    @Test
    fun disablingDragSlowdownIsIdenticalToNormalBallisticsOnEveryPacket() {
        for (enabled in listOf(false, true)) {
            val normal = MutablePointerBallisticsState()
            val drag = MutablePointerBallisticsState()
            var now = 1L
            for ((step, elapsed) in listOf(
                0f to 0L, 1f to 800_000L, 2f to 16_000_000L, 25f to 8_000_000L,
                -40f to 4_000_000L, 2f to 150_000_000L,
            )) {
                now += elapsed
                val expected = normal.onMove(step, 0f, now, 2f, 0.5f, 1.8f, 130f, enabled)
                val actual = drag.onMove(step, 0f, now, 2f, 0.5f, 1.8f, 130f, enabled, true, 1f)
                assertEquals(expected, actual, 0f)
                assertEquals(normal.smoothedSpeedDpPerSec, drag.smoothedSpeedDpPerSec, 0f)
                if (!enabled) assertEquals(1f, actual, 0f)
            }
        }
    }

    @Test
    fun strongestFilterRejectsAlternatingNoiseAndConservesFractionalTravelAcrossRates() {
        for (hz in listOf(60, 120, 240)) {
            val filter = MutablePointerFilter()
            val dt = 1_000_000_000L / hz
            var x = 0f
            var raw = 0f
            repeat(hz) { i ->
                val next = if (i % 2 == 0) 1.5f else -1.5f
                filter.step(next - raw, 0f, dt, 2f, strengthMs = 30)
                raw = next
                x += filter.dx
                assertTrue("jitter at $hz Hz: $x", kotlin.math.abs(x) < 0.7f)
            }
            filter.reset()
            assertEquals(0f, filter.dx, 0f)
            assertEquals(0f, filter.speed, 0f)
            var y = 0f
            repeat(hz) {
                filter.step(0f, 12f / hz, dt, 2f, strengthMs = 30)
                assertTrue(filter.dy > 0f)
                y += filter.dy
            }
            assertTrue(y in 11.5f..12f)
            filter.step(0f, 0f, 500_000_000L, 2f, strengthMs = 30)
            assertEquals(12f, y + filter.dy, 0.001f)
            assertEquals(0f, filter.dx, 0f)
        }
    }

    @Test
    fun filterFollowsFastReversalsAndResetsPendingMotion() {
        val f = MutablePointerFilter()
        f.step(1f, 0f, 4_000_000L, 3f)
        assertTrue(f.dx in 0.24f..0.26f)
        f.reset()
        f.step(32f, -20f, 8_000_000L, 3f)
        assertEquals(32f, f.dx, 0f)
        assertEquals(-20f, f.dy, 0f)
        f.step(-32f, 20f, 8_000_000L, 3f)
        assertEquals(-32f, f.dx, 0f)
        assertEquals(20f, f.dy, 0f)
        // This is the signed jitter estimator, independent from gain.
        assertTrue(f.speed in 20f..60f)
        f.step(0f, 0f, 0L, 3f)
        assertTrue(f.speed.isFinite())
    }

    @Test
    fun quantizedSlowStepsStayInSlowZoneAndDragGainBlendsBackToFullSpeed() {
        for (hz in listOf(60, 120, 240)) {
            val state = MutablePointerBallisticsState()
            val dt = 1_000_000_000L / hz
            state.onMove(0f, 0f, 1L, 2f)
            repeat(hz) { i ->
                val step = if (i % (hz / 15) == 0) 1f else 0f
                val gain = state.onMove(step, 0f, 1L + (i + 1) * dt, 2f, minMultiplier = 0.25f)
                assertTrue(state.smoothedSpeedDpPerSec <= 18f)
                assertTrue(gain in 0.25f..0.28f)
            }
            state.reset()
            assertEquals(0f, state.smoothedSpeedDpPerSec, 0f)
        }
        assertEquals(0.25f, dragPrecisionMultiplier(0f, true, 0.25f), 0f)
        assertEquals(0.35f, dragPrecisionMultiplier(0f), 0f)
        assertTrue(dragPrecisionMultiplier(10f) < 0.36f)
        assertTrue(dragPrecisionMultiplier(1500f) > 0.97f)
    }

    @Test
    fun dragOutputHasSmoothIncreasingMarginalSensitivityAcrossBothTransitions() {
        for (enabled in listOf(false, true)) {
            for (threshold in listOf(60f, 160f, 400f)) {
                for (max in listOf(1f, 1.45f, 2.5f)) {
                    val ceiling = if (enabled) max else 1f
                    var previousGain = if (enabled) 0.25f else 0.35f
                    var previousOutput = 0f
                    var previousSlope = previousGain
                    // Check the derivative of output speed, including the old
                    // 110 dp/s peak and the 145..160 dp/s plateau.
                    for (v in 2..2000 step 2) {
                        val gain = dragPrecisionMultiplier(v.toFloat(), enabled, 0.25f, max, threshold)
                        val output = v * gain
                        val slope = (output - previousOutput) / 2f
                        assertTrue(gain in previousGain..ceiling)
                        assertTrue("slope fell at $v: $previousSlope -> $slope", slope >= previousSlope - 0.001f)
                        assertTrue(slope <= ceiling + 0.001f)
                        assertTrue(slope - previousSlope < 0.065f)
                        previousGain = gain
                        previousSlope = slope
                        previousOutput = output
                    }
                }
            }
        }
        assertEquals(0.35f, dragPrecisionMultiplier(Float.NaN, true, Float.NaN), 0f)
        assertEquals(2.5f, dragPrecisionMultiplier(Float.MAX_VALUE, true, 0f, 9f), 0.0001f)
        assertEquals(dragPrecisionMultiplier(160f, true), dragPrecisionMultiplier(160f, true, 1f, Float.NaN, Float.NaN), 0f)
        assertEquals(dragPrecisionMultiplier(110f), dragPrecisionMultiplier(110f, false, 0.25f, 2.5f, 60f), 0f)
    }

    @Test
    fun rawDragSpeedFollowsPathLengthAcrossCurvesReversalsAndPauses() {
        for (enabled in listOf(false, true)) {
            for (hz in listOf(60, 120, 240)) {
                val state = MutablePointerBallisticsState()
                var time = 1L
                val dt = 1_000_000_000L / hz
                val step = 240f / hz
                fun move(x: Float, y: Float) =
                    state.onMove(x, y, time, 2f, accelerationEnabled = enabled, precision = true)
                assertEquals(0.35f, move(0f, 0f), 0f)
                repeat(hz / 2) {
                    time += dt
                    move(step, 0f)
                }
                repeat(20) { i ->
                    time += dt
                    val gain = when (i % 4) {
                        0 -> move(-step, 0f)
                        1 -> move(step, 0f)
                        2 -> move(0f, -step)
                        else -> move(0f, step)
                    }
                    assertEquals(120f, state.smoothedSpeedDpPerSec, 0.01f)
                    assertEquals(dragPrecisionMultiplier(120f, enabled), gain, 0.0001f)
                }
                time += 100_000_000L
                assertTrue(move(1f, 0f) in 0.35f..0.36f)
                assertTrue(state.smoothedSpeedDpPerSec <= 5f)
            }
        }
    }

    @Test
    fun precisionSpeedAndGainAgreeAcrossUnevenReportsAtSharedTimes() {
        for (enabled in listOf(false, true)) {
            val whole = MutablePointerBallisticsState()
            val split = MutablePointerBallisticsState()
            fun move(state: MutablePointerBallisticsState, dx: Float, ms: Int) =
                state.onMove(dx, 0f, ms * 1_000_000L, 2f, accelerationEnabled = enabled, precision = true)
            move(whole, 0f, 0)
            move(split, 0f, 0)
            var time = 0
            for (speed in listOf(120f, 450f, -90f, 0f, -700f, 25f)) {
                val pxPerMs = speed * 2f / 1000f
                val gain = move(whole, pxPerMs * 16, time + 16)
                for (ms in listOf(2, 3, 7, 4)) {
                    time += ms
                    move(split, pxPerMs * ms, time)
                }
                if (time == 16) {
                    // Unit step response 1 - 5 exp(-t/20ms) + 4 exp(-t/16ms).
                    assertEquals(26.984753f, whole.smoothedSpeedDpPerSec, 0.0001f)
                }
                assertEquals(whole.smoothedSpeedDpPerSec, split.smoothedSpeedDpPerSec, 0.0002f)
                assertEquals(gain, split.multiplier, 0.000002f)
            }
        }
    }

    @Test
    fun precisionCoalescesUnsignedTravelAndDoesNotSpikeAtOldFastPacketBoundary() {
        val state = MutablePointerBallisticsState()
        fun sample(x: Float, ns: Long) =
            state.onMove(x, 0f, ns, 2f, accelerationEnabled = false, precision = true)
        sample(0f, 1L)
        assertEquals(0.35f, sample(1f, 800_001L), 0f)
        sample(-1f, 2_000_001L)
        assertEquals(0f, state.smoothedVxDpPerSec, 0f)
        // 1 dp of unsigned travel over 2 ms gives a 500 dp/s step despite zero net motion.
        val expected = 500.0 * (1.0 - 5.0 * kotlin.math.exp(-0.1) + 4.0 * kotlin.math.exp(-0.125))
        assertEquals(expected.toFloat(), state.smoothedSpeedDpPerSec, 0.00001f)
        state.reset()
        sample(0f, 1L)
        // Equal speed across uneven reports, crossing the old 3..6dp trigger.
        var time = 1L
        var previous = 0.35f
        repeat(40) { i ->
            val ms = if (i % 2 == 0) 20 else 8
            time += ms * 1_000_000L
            val gain = sample(0.6f * ms, time)
            assertTrue(gain >= previous - 0.00001f)
            assertTrue(gain <= dragPrecisionMultiplier(300f) + 0.00001f)
            previous = gain
        }
        assertEquals(300f, state.smoothedSpeedDpPerSec, 0.001f)

        val filter = MutablePointerFilter()
        filter.step(1f, 0f, 4_000_000L, 2f)
        val stored = 1f - filter.dx
        filter.step(12f, 0f, 8_000_000L, 2f)
        assertTrue(filter.dx > 11f && filter.dx < 12f + stored * 0.55f)
        assertTrue(filter.speed < 200f)
    }

    @Test
    fun isolatedCentroidSpikeIsDeferredWithoutDiscardingRealDisplacement() {
        val filter = MutablePointerFilter()
        filter.step(0f, 0f, 40_000_000L, 2f)
        filter.step(4f, 0f, 16_000_000L, 2f)
        assertEquals(0f, filter.dx, 0f)
        filter.step(-4f, 0f, 16_000_000L, 2f)
        assertEquals(0f, filter.dx, 0f)
        filter.step(0f, 0f, 200_000_000L, 2f)
        filter.step(0f, 5f, 8_000_000L, 2f)
        assertEquals(0f, filter.dy, 0f)
        filter.step(0f, 5f, 8_000_000L, 2f)
        val reported = filter.dy
        assertTrue(reported > 0f)
        filter.step(0f, 0f, 500_000_000L, 2f)
        assertEquals(10f, reported + filter.dy, 0.001f)
    }

    @Test
    fun firstCorrectionAfterPauseDoesNotInheritFastGain() {
        val filter = MutablePointerFilter()
        val state = MutablePointerBallisticsState()
        state.onMove(0f, 0f, 1L, 2f)
        filter.step(120f, 0f, 8_000_000L, 2f)
        assertTrue(state.onMove(filter.dx, 0f, 8_000_001L, 2f) > 1f)
        filter.step(1f, 0f, 90_000_000L, 2f)
        val gain = state.onMove(filter.dx, 0f, 98_000_001L, 2f, minMultiplier = 0.25f)
        assertTrue(gain in 0.25f..0.254f)
        assertTrue(state.smoothedSpeedDpPerSec <= 6f)
        assertTrue(filter.speed < 6f)
    }

    @Test
    fun pressAndCursorSpringClampsProtectExtremeVelocitiesAcrossBothBounds() {
        val pressState = MutablePressSpringState(
            press = -0.02f,
            pressVel = -80f,
            tiltX = -1.05f,
            tiltVelX = -80f,
            tiltY = -1.05f,
            tiltVelY = -80f,
        )
        stepPressSpringInPlace(pressState, targetPress = 0f, targetTiltX = -1f, targetTiltY = -1f, dtSec = 0.02f)
        assertTrue(pressState.press >= -0.04f)
        assertTrue(pressState.tiltX >= -1.1f && pressState.tiltY >= -1.1f)

        val highPressState = MutablePressSpringState(
            press = 1.05f,
            pressVel = 80f,
            tiltX = 1.05f,
            tiltVelX = 80f,
            tiltY = 1.05f,
            tiltVelY = 80f,
        )
        stepPressSpringInPlace(highPressState, targetPress = 1f, targetTiltX = 1f, targetTiltY = 1f, dtSec = 0.02f)
        assertTrue(highPressState.press <= 1.08f)
        assertTrue(highPressState.tiltX <= 1.1f && highPressState.tiltY <= 1.1f)

        val lowCursor = MutableCursorDynamicsState().apply {
            snapTo(CURSOR_DYNAMICS_MIN_SCALE + 0.01f, 0f, 0f, 0f)
            scaleVel = -80f
        }
        stepCursorDynamicsInPlace(lowCursor, targetScale = CURSOR_DYNAMICS_MIN_SCALE, targetBankDeg = 0f, targetSquishX = 0f, targetSquishY = 0f, dtSec = 0.02f)
        assertTrue(lowCursor.scale >= CURSOR_DYNAMICS_MIN_SCALE)

        val highCursor = MutableCursorDynamicsState().apply {
            snapTo(CURSOR_DYNAMICS_MAX_SCALE - 0.01f, 0f, 0f, 0f)
            scaleVel = 80f
        }
        stepCursorDynamicsInPlace(highCursor, targetScale = CURSOR_DYNAMICS_MAX_SCALE, targetBankDeg = 0f, targetSquishX = 0f, targetSquishY = 0f, dtSec = 0.02f)
        assertTrue(highCursor.scale <= CURSOR_DYNAMICS_MAX_SCALE)
    }
}
