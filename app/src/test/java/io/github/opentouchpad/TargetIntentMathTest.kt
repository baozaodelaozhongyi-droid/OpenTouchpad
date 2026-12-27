package io.github.opentouchpad

import kotlin.math.abs
import kotlin.math.hypot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TargetIntentMathTest {

    private val density = 2f

    private fun buildSnapshot(vararg rectsDp: FloatArray, screenAreaDp: Float = 400f * 800f): TargetRectSnapshot {
        val snap = TargetRectSnapshot()
        snap.beginBuild()
        val areaPx = screenAreaDp * density * density
        for (r in rectsDp) {
            snap.addRect(r[0] * density, r[1] * density, r[2] * density, r[3] * density, density, areaPx)
        }
        snap.finishBuild()
        return snap
    }

    @Test
    fun snapshotFiltersOversizedAndMarksNestedParentContainers() {
        val snap = TargetRectSnapshot()
        snap.beginBuild()
        val screenAreaPx = 400f * 800f * density * density
        // Oversized giant card (320x220dp) and huge screen-area fraction rejected
        assertFalse(snap.addRect(0f, 0f, 320f * density, 220f * density, density, screenAreaPx))
        assertFalse(snap.addRect(0f, 0f, 150f * density, 150f * density, density, 100f * 100f * density * density))
        // Slim full-width bar (360x48dp) and tall narrow slider (36x240dp) accepted
        val slim = TargetRectSnapshot()
        slim.beginBuild()
        assertTrue(slim.addRect(10f * density, 20f * density, 370f * density, 68f * density, density, screenAreaPx))
        assertTrue(slim.addRect(340f * density, 100f * density, 376f * density, 340f * density, density, screenAreaPx))
        slim.finishBuild()
        assertEquals(2, slim.count)
        // Window occlusion helper accurately detects lower-window controls under higher dialogs
        val higherWindows = floatArrayOf(100f, 100f, 300f, 300f)
        assertFalse(isRectOccludedByWindowBounds(120f, 120f, 160f, 160f, higherWindows, 0))
        assertTrue(isRectOccludedByWindowBounds(120f, 120f, 160f, 160f, higherWindows, 1))
        assertFalse(isRectOccludedByWindowBounds(320f, 120f, 360f, 160f, higherWindows, 1))
        // Capacity limit respected
        val tiny = TargetRectSnapshot(capacity = 1)
        tiny.beginBuild()
        assertTrue(tiny.addRect(0f, 0f, 40f, 40f, density, screenAreaPx))
        assertFalse(tiny.addRect(50f, 50f, 90f, 90f, density, screenAreaPx))
        tiny.clear()
        assertEquals(0, tiny.count)
        // Empty/invalid rejected
        assertFalse(snap.addRect(10f, 10f, 10f, 50f, density, screenAreaPx))
        assertFalse(snap.addRect(Float.NaN, 0f, 40f, 40f, density, screenAreaPx))
        // Valid outer clickable card (180x100dp) and inner small button (32x32dp)
        assertTrue(snap.addRect(100f * density, 100f * density, 280f * density, 200f * density, density, screenAreaPx))
        assertTrue(snap.addRect(220f * density, 130f * density, 252f * density, 162f * density, density, screenAreaPx))
        snap.finishBuild()

        assertEquals(2, snap.count)
        // Sorted ascending by area: index 0 is inner leaf button, index 1 is outer card
        assertEquals(32f * density, snap.minDim[0], 0.01f)
        assertFalse(snap.hasSmallerChild[0])
        assertTrue(snap.hasSmallerChild[1])
        assertTrue(snap.containsPoint(0, 236f * density, 146f * density))
        assertEquals(0f, snap.distanceToRect(0, 236f * density, 146f * density), 0.001f)
    }

    @Test
    fun highSpeedPassThroughOverToolbarStaysFreeWithoutStickiness() {
        val snap = buildSnapshot(
            floatArrayOf(80f, 200f, 120f, 240f),
            floatArrayOf(130f, 200f, 170f, 240f),
            floatArrayOf(180f, 200f, 220f, 240f),
            floatArrayOf(230f, 200f, 270f, 240f),
        )
        val predictor = TargetIntentPredictor()
        val out = TargetStepResult()
        val dt = 1f / 120f
        val speedDp = 450f

        var x = 40f * density
        val y = 220f * density
        var minGain = 1f
        for (i in 0 until 80) {
            val stepPx = speedDp * dt * density
            predictor.step(x, y, stepPx, 0f, speedDp, 0f, dt, density, snap, out = out)
            minGain = minOf(minGain, out.gainApplied)
            x += out.dx
        }

        assertTrue("High-speed pass-through must not slow cursor down, minGain=$minGain", minGain > 0.96f)
    }

    @Test
    fun deceleratingApproachLocksAndExpandsMotorSpaceInsideSmallTarget() {
        val snap = buildSnapshot(floatArrayOf(200f, 200f, 232f, 232f)) // 32x32dp small icon
        val predictor = TargetIntentPredictor()
        val out = TargetStepResult()
        val dt = 1f / 120f

        var x = 135f * density
        val y = 216f * density
        var minGainInside = 1f
        var sawLock = false

        // Approach from 135dp to 220dp with realistic deceleration (320 dp/s -> 60 dp/s)
        for (i in 0 until 120) {
            val frac = (i / 119f)
            val speedDp = 320f * (1f - frac) + 55f * frac
            val stepPx = speedDp * dt * density
            predictor.step(x, y, stepPx, 0f, speedDp, 0f, dt, density, snap, out = out)
            if (out.lockedIndex == 0 && out.confidence >= 0.48f) sawLock = true
            if (out.insideLocked) minGainInside = minOf(minGainInside, out.gainApplied)
            x += out.dx
            if (x > 224f * density) break
        }

        assertTrue("Predictor should lock onto approached small target", sawLock)
        assertTrue("Motor-space expansion should noticeably slow cursor inside small button, minGain=$minGainInside", minGainInside < 0.72f)
        assertTrue("Terminal lock boost should report positive feedback while locked inside", predictor.terminalLockBoost > 0.1f)
    }

    @Test
    fun movingAwayFromTargetHasZeroDragAndZeroBackwardPull() {
        val snap = buildSnapshot(floatArrayOf(200f, 200f, 236f, 236f))
        val predictor = TargetIntentPredictor()
        val out = TargetStepResult()
        val dt = 1f / 120f

        // Start 8dp to the right of the button and move further right (away from button)
        var x = 244f * density
        val y = 218f * density
        for (i in 0 until 20) {
            val stepPx = 100f * dt * density
            predictor.step(x, y, stepPx, 0f, 100f, 0f, dt, density, snap, out = out)
            assertEquals("Moving away must have gain 1.0", 1f, out.gainApplied, 0.001f)
            assertEquals("Moving away must never pull backward", stepPx, out.dx, 0.001f)
            x += out.dx
        }
    }

    @Test
    fun exitingFromInsideButtonReleasesSmoothlyWithoutSticking() {
        val snap = buildSnapshot(floatArrayOf(200f, 200f, 240f, 240f))
        val predictor = TargetIntentPredictor()
        val out = TargetStepResult()
        val dt = 1f / 120f

        // Seed lock near center
        var x = 220f * density
        val y = 220f * density
        predictor.step(x, y, 0.5f * density, 0f, 30f, 0f, dt, density, snap, out = out)
        assertTrue("Micro-motion inside target should engage immediately", out.gainApplied < 0.9f)

        // Now deliberately push rightward past center toward exit edge at 160 dp/s
        x = 236f * density
        var exitGain = 0f
        for (i in 0 until 15) {
            val stepPx = 160f * dt * density
            predictor.step(x, y, stepPx, 0f, 160f, 0f, dt, density, snap, out = out)
            exitGain = out.gainApplied
        }
        assertTrue("Deliberate outward push near exit edge should release drag, exitGain=$exitGain", exitGain > 0.78f)
    }

    @Test
    fun nestedLeafButtonAlwaysBeatsOuterClickableCard() {
        val snap = buildSnapshot(
            floatArrayOf(100f, 100f, 280f, 200f), // outer card
            floatArrayOf(220f, 130f, 252f, 162f), // inner 32x32dp leaf button
        )
        val predictor = TargetIntentPredictor()
        val out = TargetStepResult()
        val dt = 1f / 120f

        // Cursor inside BOTH outer card and inner leaf button
        val x = 236f * density
        val y = 146f * density
        for (i in 0 until 10) {
            predictor.step(x, y, 0.6f * density, 0f, 40f, 0f, dt, density, snap, out = out)
        }
        assertEquals("Inner leaf button (index 0 after area sort) must win over parent card", 0, out.lockedIndex)
        assertTrue(out.insideLocked)
    }

    @Test
    fun denseAdjacentButtonsMaintainHysteresisAndSamplingRateConsistency() {
        val snap = buildSnapshot(
            floatArrayOf(200f, 200f, 232f, 232f),
            floatArrayOf(238f, 200f, 270f, 232f),
        )
        // Approach first button at 60Hz vs 120Hz vs 240Hz and compare total travel
        fun simulate(fps: Int): Pair<Float, Int> {
            val predictor = TargetIntentPredictor()
            val out = TargetStepResult()
            val dt = 1f / fps
            var x = 165f * density
            val y = 216f * density
            val steps = (0.35f * fps).toInt()
            var switches = 0
            var lastLock = -1
            for (i in 0 until steps) {
                val speed = 120f
                predictor.step(x, y, speed * dt * density, 0f, speed, 0f, dt, density, snap, out = out)
                if (out.lockedIndex >= 0 && lastLock >= 0 && out.lockedIndex != lastLock) switches++
                if (out.lockedIndex >= 0) lastLock = out.lockedIndex
                x += out.dx
            }
            return (x / density - 165f) to switches
        }

        val (travel60, switches60) = simulate(60)
        val (travel120, switches120) = simulate(120)
        val (travel240, switches240) = simulate(240)

        assertEquals(0, switches60)
        assertEquals(0, switches120)
        assertEquals(0, switches240)
        assertTrue("60Hz vs 120Hz travel should stay closely aligned ($travel60 vs $travel120)", abs(travel60 - travel120) < 3.5f)
        assertTrue("120Hz vs 240Hz travel should stay closely aligned ($travel120 vs $travel240)", abs(travel120 - travel240) < 3.5f)

        // Switching smoothly from first button to second button when deliberately crossing over
        val switcher = TargetIntentPredictor()
        val out = TargetStepResult()
        val dt = 1f / 120f
        switcher.step(216f * density, 216f * density, 1f, 0f, 30f, 0f, dt, density, snap, out = out)
        assertEquals(0, out.lockedIndex)
        for (i in 0 until 20) {
            switcher.step(254f * density, 216f * density, 1f, 0f, 40f, 0f, dt, density, snap, out = out)
        }
        assertEquals("Deliberately entering second button must switch lock cleanly", 1, out.lockedIndex)
    }

    @Test
    fun directionalFittsBrakesVerticallyOnFullWidthSlimBarWhileGlidingLightlyHorizontally() {
        val snap = buildSnapshot(floatArrayOf(20f, 200f, 380f, 240f)) // 360x40dp slim full-width row/input
        val dt = 1f / 120f

        // 1. Vertical approach across the 40dp narrow axis -> strong precision braking
        val vertPredictor = TargetIntentPredictor()
        val vertOut = TargetStepResult()
        var y = 175f * density
        var minVertGain = 1f
        for (i in 0 until 60) {
            val speed = 80f
            vertPredictor.step(200f * density, y, 0f, speed * dt * density, 0f, speed, dt, density, snap, out = vertOut)
            if (vertOut.insideLocked) minVertGain = minOf(minVertGain, vertOut.gainApplied)
            y += vertOut.dy
        }

        // 2. Horizontal glide along the 360dp wide axis inside the bar -> noticeably lighter braking
        val horizPredictor = TargetIntentPredictor()
        val horizOut = TargetStepResult()
        var x = 60f * density
        var minHorizGain = 1f
        for (i in 0 until 60) {
            val speed = 80f
            horizPredictor.step(x, 220f * density, speed * dt * density, 0f, speed, 0f, dt, density, snap, out = horizOut)
            if (horizOut.insideLocked) minHorizGain = minOf(minHorizGain, horizOut.gainApplied)
            x += horizOut.dx
        }

        assertTrue("Vertical landing on 40dp slim bar should decelerate firmly, minVertGain=$minVertGain", minVertGain < 0.72f)
        assertTrue(
            "Horizontal glide along 360dp wide bar should stay lighter than vertical landing ($minHorizGain vs $minVertGain)",
            minHorizGain > minVertGain + 0.12f,
        )
    }

    @Test
    fun emptySnapshotInvalidationAndNonFiniteInputsPassThroughSafely() {
        val empty = TargetRectSnapshot()
        val predictor = TargetIntentPredictor()
        val out = TargetStepResult()

        predictor.step(100f, 100f, 5f, -3f, 50f, -30f, 0.016f, density, empty, out = out)
        assertEquals(5f, out.dx, 0.0001f)
        assertEquals(-3f, out.dy, 0.0001f)
        assertEquals(-1, out.lockedIndex)
        assertEquals(0f, predictor.terminalLockBoost, 0.0001f)

        val snap = buildSnapshot(floatArrayOf(100f, 100f, 140f, 140f))
        predictor.step(120f * density, 120f * density, 1f, 0f, 20f, 0f, 0.016f, density, snap, out = out)
        assertTrue(predictor.lockedIndex == 0)

        // Window scroll/invalidation immediately drops stale lock
        predictor.onTargetsInvalidated()
        assertEquals(-1, predictor.lockedIndex)
        assertEquals(0f, predictor.lockConfidence, 0.0001f)

        // Non-finite input safely clears lock and does not produce NaN
        predictor.step(Float.NaN, 120f, 2f, 3f, Float.NaN, Float.NaN, Float.NaN, Float.NaN, snap, Float.NaN, out)
        assertEquals(2f, out.dx, 0.0001f)
        assertEquals(3f, out.dy, 0.0001f)
        assertEquals(-1, out.lockedIndex)

        predictor.onStrokeStart()
        predictor.onStrokeEnd()
        predictor.reset()
        assertEquals(-1, predictor.lockedIndex)
        assertTrue(hypot(out.dx, out.dy).isFinite())
    }

    @Test
    fun slimBarEdgeVerticalApproachHasZeroLongAxisDriftAndGuidesOutsideRimLocally() {
        val snap = buildSnapshot(floatArrayOf(20f, 200f, 380f, 240f)) // 360x40dp slim bar, center x=200dp
        val dt = 1f / 120f

        // 1. Vertical approach near left edge (x=40dp, 160dp away from geometric center)
        val insideEdgePredictor = TargetIntentPredictor()
        val out = TargetStepResult()
        val startX = 40f * density
        var y = 175f * density
        var minVertGain = 1f
        for (i in 0 until 60) {
            val stepPx = 80f * dt * density
            insideEdgePredictor.step(startX, y, 0f, stepPx, 0f, 80f, dt, density, snap, out = out)
            assertEquals("Vertical approach into slim bar safe span must not drift along long axis", 0f, out.dx, 0.0001f)
            assertTrue("Approach must not push backward", out.dy >= 0f)
            assertTrue("Approach must not add forward propulsion", out.dy <= stepPx + 0.001f)
            if (out.insideLocked) minVertGain = minOf(minVertGain, out.gainApplied)
            y += out.dy
        }
        assertTrue("Vertical landing on 40dp slim bar must brake firmly, minVertGain=$minVertGain", minVertGain < 0.72f)

        // 2. Vertical approach 5dp outside the left rim nudges toward safe local edge, never center x=200dp
        val rimPredictor = TargetIntentPredictor()
        var rimX = 15f * density
        var rimY = 175f * density
        for (i in 0 until 60) {
            val stepPx = 80f * dt * density
            rimPredictor.step(rimX, rimY, 0f, stepPx, 0f, 80f, dt, density, snap, out = out)
            assertTrue("Outside rim steering must not boost forward progress", out.dy <= stepPx + 0.001f)
            assertTrue("Outside rim steering must never pull backward", out.dy >= 0f)
            assertTrue("Outside step magnitude must remain bounded", hypot(out.dx, out.dy) <= stepPx + 0.001f)
            rimX += out.dx
            rimY += out.dy
        }
        val rimXDp = rimX / density
        assertTrue("Outside left rim should gently guide inward off the edge, got ${rimXDp}dp", rimXDp > 16.5f)
        assertTrue("Outside left rim must stay local instead of drifting toward center x=200dp, got ${rimXDp}dp", rimXDp <= 28.5f)

        // 3. Parallel horizontal glide 5dp above the slim bar must pass freely
        val parallelPredictor = TargetIntentPredictor()
        var px = 80f * density
        val py = 195f * density
        for (i in 0 until 60) {
            val stepPx = 80f * dt * density
            parallelPredictor.step(px, py, stepPx, 0f, 80f, 0f, dt, density, snap, out = out)
            assertEquals("Parallel glide outside slim bar must not lock", -1, out.lockedIndex)
            assertEquals("Parallel glide must keep gain 1.0", 1f, out.gainApplied, 0.0001f)
            assertEquals(stepPx, out.dx, 0.0001f)
            assertEquals(0f, out.dy, 0.0001f)
            px += out.dx
        }
    }

    @Test
    fun slowSmallTargetSlightMissGetsBoundedEffectiveCorrectionWithoutPrematureBraking() {
        for (d in listOf(1f, 2f, 3f)) {
            val snap = TargetRectSnapshot().apply {
                beginBuild()
                addRect(200f * d, 200f * d, 232f * d, 232f * d, d, 400f * 800f * d * d)
                finishBuild()
            }
            val predictor = TargetIntentPredictor()
            val out = TargetStepResult()
            val dt = 1f / 120f
            var x = 170f * d
            var y = 196f * d // 4dp above top edge
            var enteredInside = false
            var minGainInside = 1f
            for (i in 0 until 70) {
                val stepPx = 80f * dt * d
                val distPx = snap.distanceToRect(0, x, y)
                predictor.step(x, y, stepPx, 0f, 80f, 0f, dt, d, snap, out = out)
                if (distPx > 16f * d) {
                    assertTrue("Must not brake heavily far outside target at d=$d (gain=${out.gainApplied})", out.gainApplied > 0.88f)
                }
                assertTrue("Forward projection must not exceed raw step at d=$d", out.dx <= stepPx + 0.001f)
                assertTrue("Must never pull backward at d=$d", out.dx >= 0f)
                assertTrue("Total corrected step must stay within raw step magnitude at d=$d", hypot(out.dx, out.dy) <= stepPx + 0.001f)
                x += out.dx
                y += out.dy
                if (snap.containsPoint(0, x, y)) enteredInside = true
                if (out.insideLocked) minGainInside = minOf(minGainInside, out.gainApplied)
            }
            assertTrue("Gentle bounded lateral correction should guide 4dp slight miss into 32dp target at d=$d (y=${y / d})", enteredInside)
            assertTrue("Inside small target must still brake noticeably at d=$d (minGain=$minGainInside)", minGainInside < 0.72f)
        }
    }

    @Test
    fun tangentialPassStaleVelocityStopAndSuddenFlickReleaseLockAndBoost() {
        val snap = buildSnapshot(floatArrayOf(200f, 200f, 232f, 232f))
        val dt = 1f / 120f
        val out = TargetStepResult()

        // 1. Tangential vertical pass 6dp left of button must not lock or brake
        val tanPredictor = TargetIntentPredictor()
        var ty = 255f * density
        for (i in 0 until 70) {
            val stepPx = -80f * dt * density
            tanPredictor.step(194f * density, ty, 0f, stepPx, 0f, -80f, dt, density, snap, out = out)
            assertEquals("Tangential pass 6dp beside button must not lock", -1, out.lockedIndex)
            assertEquals(1f, out.gainApplied, 0.0001f)
            assertEquals(0f, out.dx, 0.0001f)
            assertEquals(0f, tanPredictor.terminalLockBoost, 0.0001f)
            ty += out.dy
        }

        // 2. Stop with stale non-zero velocity drops lock and terminal boost
        val predictor = TargetIntentPredictor()
        predictor.step(216f * density, 216f * density, 0.5f * density, 0f, 30f, 0f, dt, density, snap, out = out)
        assertTrue("Precondition: locked inside target should report positive boost", predictor.terminalLockBoost > 0.1f)
        predictor.step(216f * density, 216f * density, 0f, 0f, 120f, 0f, dt, density, snap, out = out)
        assertEquals(-1, out.lockedIndex)
        assertEquals(1f, out.gainApplied, 0.0001f)
        assertEquals(0f, predictor.terminalLockBoost, 0.0001f)

        // 3. Sudden reversal against stale velocity releases lock immediately without braking
        for (i in 0 until 8) {
            predictor.step(190f * density, 216f * density, 1f * density, 0f, 60f, 0f, dt, density, snap, out = out)
        }
        val revStep = -2f * density
        predictor.step(190f * density, 216f * density, revStep, 0f, 150f, 0f, dt, density, snap, out = out)
        assertEquals("Reversal against stale velocity must pass through freely", 1f, out.gainApplied, 0.0001f)
        assertEquals(revStep, out.dx, 0.0001f)
        assertEquals(-1, out.lockedIndex)
        assertEquals(0f, predictor.terminalLockBoost, 0.0001f)

        // 4. Sudden orthogonal tangential turn against stale approaching velocity passes freely
        for (i in 0 until 8) {
            predictor.step(190f * density, 216f * density, 1f * density, 0f, 60f, 0f, dt, density, snap, out = out)
        }
        val tanStep = -2f * density
        predictor.step(190f * density, 216f * density, 0f, tanStep, 150f, 0f, dt, density, snap, out = out)
        assertEquals(1f, out.gainApplied, 0.0001f)
        assertEquals(0f, out.dx, 0.0001f)
        assertEquals(tanStep, out.dy, 0.0001f)
        assertEquals(0f, predictor.terminalLockBoost, 0.0001f)

        // 5. Sudden high-speed flick with stale slow velocity passes freely and clears boost
        predictor.step(216f * density, 216f * density, 0.5f * density, 0f, 30f, 0f, dt, density, snap, out = out)
        assertTrue(predictor.terminalLockBoost > 0.1f)
        val fastStep = 450f * dt * density
        predictor.step(216f * density, 216f * density, fastStep, 0f, 60f, 0f, dt, density, snap, out = out)
        assertEquals(1f, out.gainApplied, 0.0001f)
        assertEquals(fastStep, out.dx, 0.0001f)
        assertEquals(-1, out.lockedIndex)
        assertEquals(0f, predictor.terminalLockBoost, 0.0001f)

        // 6. Very slow genuine reversal at mdpi/240Hz (<0.25px step) against stale opposing velocity must not brake
        val mdpi = 1f
        val dt240 = 1f / 240f
        val mdpiSnap = TargetRectSnapshot().apply {
            beginBuild()
            addRect(200f, 200f, 232f, 232f, mdpi, 400f * 800f)
            finishBuild()
        }
        val slowRevPredictor = TargetIntentPredictor()
        for (i in 0 until 20) {
            slowRevPredictor.step(192f, 216f, 0.25f, 0f, 60f, 0f, dt240, mdpi, mdpiSnap, out = out)
        }
        val tinyRevStep = -8f * dt240 // ~0.033px at mdpi/240Hz, 8dp/s genuine reversal
        slowRevPredictor.step(192f, 216f, tinyRevStep, 0f, 150f, 0f, dt240, mdpi, mdpiSnap, out = out)
        assertEquals("Ultra-slow real reversal against stale velocity must not brake", 1f, out.gainApplied, 0.0001f)
        assertEquals(tinyRevStep, out.dx, 0.0001f)
        assertEquals(-1, out.lockedIndex)
        assertEquals(0f, slowRevPredictor.terminalLockBoost, 0.0001f)
    }

    @Test
    fun sustainedModerateOutwardExitAndMultiRateSlightMissStayConsistent() {
        val buttonSnap = buildSnapshot(floatArrayOf(200f, 200f, 240f, 240f))
        val dt = 1f / 120f
        val out = TargetStepResult()
        val exitPredictor = TargetIntentPredictor()
        var x = 220f * density
        val y = 220f * density
        exitPredictor.step(x, y, 0.5f * density, 0f, 30f, 0f, dt, density, buttonSnap, out = out)
        assertTrue(exitPredictor.terminalLockBoost > 0.1f)
        for (i in 0 until 36) {
            val stepPx = 95f * dt * density
            exitPredictor.step(x, y, stepPx, 0f, 95f, 0f, dt, density, buttonSnap, out = out)
            x += out.dx
        }
        assertTrue("Sustained deliberate outward push should release drag, gain=${out.gainApplied}", out.gainApplied > 0.90f)
        assertTrue("Sustained deliberate outward push should release terminal boost, boost=${exitPredictor.terminalLockBoost}", exitPredictor.terminalLockBoost < 0.05f)

        // Wide 80dp button exiting from center at 75dp/s must never re-lock/re-brake before leaving the edge,
        // while re-entering afterwards must engage normally again.
        val wideSnap = buildSnapshot(floatArrayOf(200f, 200f, 280f, 240f))
        val widePredictor = TargetIntentPredictor()
        var wx = 240f * density
        val wy = 220f * density
        widePredictor.step(wx, wy, 0.5f * density, 0f, 30f, 0f, dt, density, wideSnap, out = out)
        assertTrue("Precondition: wide button should lock at center", widePredictor.terminalLockBoost > 0.1f)
        var sawReleaseInside = false
        var wideSteps = 0
        while (wx <= 280f * density && wideSteps < 180) {
            wideSteps++
            val stepPx = 75f * dt * density
            widePredictor.step(wx, wy, stepPx, 0f, 75f, 0f, dt, density, wideSnap, out = out)
            if (sawReleaseInside) {
                assertEquals("Once escaped inside wide button, must not re-lock before exiting (wx=${wx / density})", -1, out.lockedIndex)
                assertEquals("Once escaped inside wide button, must not re-brake before exiting (wx=${wx / density})", 1f, out.gainApplied, 0.0001f)
                assertEquals(0f, widePredictor.terminalLockBoost, 0.0001f)
            } else if (out.gainApplied > 0.99f && out.lockedIndex == -1) {
                sawReleaseInside = true
            }
            wx += out.dx
        }
        assertTrue("Wide button exit must actually clear right edge (wx=${wx / density}, steps=$wideSteps)", wx > 280f * density)
        assertTrue("Exiting 80dp wide button at 75dp/s must release before reaching edge", sawReleaseInside)
        // After leaving past right edge, re-entering must engage normally again
        widePredictor.step(284f * density, wy, 75f * dt * density, 0f, 75f, 0f, dt, density, wideSnap, out = out)
        widePredictor.step(276f * density, wy, -75f * dt * density, 0f, -75f, 0f, dt, density, wideSnap, out = out)
        assertTrue("Re-entering wide button after exiting must brake normally again, gain=${out.gainApplied}", out.gainApplied < 0.85f)

        // mdpi (1f) at 48dp/s across 60/120/240Hz (stepPx = 0.20px at 240Hz) must all correct into 32dp target consistently
        val mdpi = 1f
        val mdpiSmallSnap = TargetRectSnapshot().apply {
            beginBuild()
            addRect(200f, 200f, 232f, 232f, mdpi, 400f * 800f)
            finishBuild()
        }
        fun simulateMdpiMiss(fps: Int): Pair<Float, Boolean> {
            val p = TargetIntentPredictor()
            val stepOut = TargetStepResult()
            val stepDt = 1f / fps
            var sx = 170f
            var sy = 196f
            var entered = false
            val steps = (0.95f * fps).toInt()
            for (i in 0 until steps) {
                p.step(sx, sy, 48f * stepDt * mdpi, 0f, 48f, 0f, stepDt, mdpi, mdpiSmallSnap, out = stepOut)
                sx += stepOut.dx
                sy += stepOut.dy
                if (mdpiSmallSnap.containsPoint(0, sx, sy)) entered = true
            }
            return sy to entered
        }
        val (y60, entered60) = simulateMdpiMiss(60)
        val (y120, entered120) = simulateMdpiMiss(120)
        val (y240, entered240) = simulateMdpiMiss(240)
        assertTrue("60Hz mdpi 48dp/s slight miss must enter target (y=$y60)", entered60)
        assertTrue("120Hz mdpi 48dp/s slight miss must enter target (y=$y120)", entered120)
        assertTrue("240Hz mdpi 48dp/s slight miss must enter target (y=$y240)", entered240)
        assertTrue("60Hz vs 120Hz mdpi 48dp/s slight-miss correction should align ($y60 vs $y120)", abs(y60 - y120) < 1.5f)
        assertTrue("120Hz vs 240Hz mdpi 48dp/s slight-miss correction should align ($y120 vs $y240)", abs(y120 - y240) < 1.5f)
    }

    @Test
    fun snapshotDeduplicatesExactRectsWithoutConsumingCapacityAndPreservesDistinctNeighbors() {
        val snap = TargetRectSnapshot(capacity = 2)
        val screenAreaPx = 400f * 800f * density * density
        snap.beginBuild()
        // Adding exact duplicates of rect A must succeed without consuming extra slots.
        for (i in 0 until 5) {
            assertTrue(snap.addRect(100f * density, 100f * density, 132f * density, 132f * density, density, screenAreaPx))
        }
        assertEquals(1, snap.count)
        // A 1px-shifted distinct neighbor must be kept in the second slot.
        assertTrue(snap.addRect(100f * density + 1f, 100f * density, 132f * density + 1f, 132f * density, density, screenAreaPx))
        assertEquals(2, snap.count)
        // Repeating an existing rect still succeeds when full, while a new distinct rect is rejected.
        assertTrue(snap.addRect(100f * density, 100f * density, 132f * density, 132f * density, density, screenAreaPx))
        assertFalse(snap.addRect(200f * density, 100f * density, 232f * density, 132f * density, density, screenAreaPx))
        snap.finishBuild()
        assertEquals(2, snap.count)
    }

    @Test
    fun steadyMidHighCruisePassesFreelyWithoutLockOrDrag() {
        val snap = buildSnapshot(floatArrayOf(200f, 200f, 232f, 232f))
        val dt = 1f / 120f
        val out = TargetStepResult()
        val predictor = TargetIntentPredictor()
        var x = 135f * density
        for (i in 0 until 60) {
            val speedDp = 260f
            val stepPx = speedDp * dt * density
            predictor.step(x, 216f * density, stepPx, 0f, speedDp, 0f, dt, density, snap, out = out)
            assertEquals("Steady 260dp/s cruise must not lock", -1, out.lockedIndex)
            assertEquals("Steady 260dp/s cruise must stay unbraked", 1f, out.gainApplied, 0.0001f)
            x += out.dx
        }
    }

    @Test
    fun fastFlickThenCruiseSingleDipAndInvalidationLeaveNoStaleBraking() {
        val snap = buildSnapshot(floatArrayOf(200f, 200f, 232f, 232f))
        val out = TargetStepResult()

        // 1. Across 60/120/240Hz: fast 600dp/s flick -> 200ms steady 280dp/s cruise -> continue straight across target.
        for (fps in listOf(60, 120, 240)) {
            val predictor = TargetIntentPredictor()
            val dt = 1f / fps
            var x = 86f * density
            val flickSteps = (0.08f * fps).toInt().coerceAtLeast(1)
            for (i in 0 until flickSteps) {
                val stepPx = 600f * dt * density
                predictor.step(x, 216f * density, stepPx, 0f, 600f, 0f, dt, density, snap, out = out)
                x += out.dx
            }
            val cruiseSteps = (0.20f * fps).toInt().coerceAtLeast(1)
            for (i in 0 until cruiseSteps) {
                val stepPx = 280f * dt * density
                predictor.step(x, 216f * density, stepPx, 0f, 280f, 0f, dt, density, snap, out = out)
                x += out.dx
            }
            var guard = 0
            while (x <= 240f * density && guard++ < fps) {
                val stepPx = 280f * dt * density
                predictor.step(x, 216f * density, stepPx, 0f, 280f, 0f, dt, density, snap, out = out)
                assertEquals("Post-flick cruise at ${fps}Hz must not lock", -1, out.lockedIndex)
                assertEquals("Post-flick cruise at ${fps}Hz must stay unbraked", 1f, out.gainApplied, 0.0001f)
                x += out.dx
            }
            assertTrue("Post-flick cruise at ${fps}Hz must exit past target (x=${x / density})", x > 232f * density)
        }

        // 2. Single isolated 60Hz speed dip during steady 280dp/s pass must not trigger braking.
        val dipPredictor = TargetIntentPredictor()
        val dt60 = 1f / 60f
        var dx = 185f * density
        for (i in 0 until 12) {
            val speedDp = if (i == 3) 220f else 280f
            val stepPx = speedDp * dt60 * density
            dipPredictor.step(dx, 216f * density, stepPx, 0f, speedDp, 0f, dt60, density, snap, out = out)
            assertEquals("Isolated 60Hz dip must not lock", -1, out.lockedIndex)
            assertEquals("Isolated 60Hz dip must not brake", 1f, out.gainApplied, 0.0001f)
            dx += out.dx
        }

        // 3. Target invalidation, generation bump, and invalid/empty input clear stale deceleration trend.
        val dt120 = 1f / 120f
        fun primeDecel(p: TargetIntentPredictor, s: TargetRectSnapshot = snap) {
            for (i in 0 until 24) {
                val speedDp = 320f - i * 4f
                p.step(160f * density, 216f * density, speedDp * dt120 * density, 0f, speedDp, 0f, dt120, density, s, out = out)
            }
        }
        val checkPass = { p: TargetIntentPredictor, s: TargetRectSnapshot, label: String ->
            p.step(216f * density, 216f * density, 280f * dt120 * density, 0f, 280f, 0f, dt120, density, s, out = out)
            assertEquals("$label must clear stale lock", -1, out.lockedIndex)
            assertEquals("$label must clear stale braking", 1f, out.gainApplied, 0.0001f)
        }

        // Control predictor proves primeDecel measurably carries stale lock/braking when not reset.
        val controlPredictor = TargetIntentPredictor()
        primeDecel(controlPredictor)
        controlPredictor.step(216f * density, 216f * density, 280f * dt120 * density, 0f, 280f, 0f, dt120, density, snap, out = out)
        assertEquals("Control without reset must retain stale lock", 0, out.lockedIndex)
        assertTrue("Control without reset must retain stale braking (gain=${out.gainApplied})", out.gainApplied < 0.80f)

        val invPredictor = TargetIntentPredictor()
        primeDecel(invPredictor)
        invPredictor.onTargetsInvalidated()
        checkPass(invPredictor, snap, "onTargetsInvalidated")

        val genSnap = buildSnapshot(floatArrayOf(200f, 200f, 232f, 232f))
        val prevGen = genSnap.generation
        val genPredictor = TargetIntentPredictor()
        primeDecel(genPredictor, genSnap)
        genSnap.beginBuild()
        assertTrue(genSnap.addRect(200f * density, 200f * density, 232f * density, 232f * density, density, 400f * 800f * density * density))
        genSnap.finishBuild()
        assertTrue("finishBuild must increment snapshot generation", genSnap.generation > prevGen)
        checkPass(genPredictor, genSnap, "generation bump")

        val emptyPredictor = TargetIntentPredictor()
        primeDecel(emptyPredictor)
        emptyPredictor.step(216f * density, 216f * density, 1f, 0f, 200f, 0f, dt120, density, TargetRectSnapshot(), out = out)
        checkPass(emptyPredictor, snap, "empty snapshot")

        val nanPredictor = TargetIntentPredictor()
        primeDecel(nanPredictor)
        nanPredictor.step(Float.NaN, 216f * density, 1f, 0f, 200f, 0f, dt120, density, snap, out = out)
        checkPass(nanPredictor, snap, "invalid input")
    }

    @Test
    fun approachingLockReleasesCleanlyOnSuddenOrthogonalTurn() {
        val snap = buildSnapshot(
            floatArrayOf(104f, 100f, 216f, 148f),
            floatArrayOf(104f, 150f, 132f, 178f),
        )
        val dt = 1f / 120f
        val out = TargetStepResult()
        val predictor = TargetIntentPredictor()
        var x = 80f * density
        var y = 124f * density
        for (i in 0 until 20) {
            val stepPx = 120f * dt * density
            predictor.step(x, y, stepPx, 0f, 120f, 0f, dt, density, snap, out = out)
            x += out.dx
            y += out.dy
        }
        assertTrue("Precondition: approaching straight into large button must establish lock", out.lockedIndex >= 0)

        val turnStep = -120f * dt * density
        predictor.step(x, y, 0f, turnStep, 120f, 0f, dt, density, snap, out = out)
        assertEquals("Sudden orthogonal turn must release lock", -1, out.lockedIndex)
        assertEquals("Sudden orthogonal turn must pass freely", 1f, out.gainApplied, 0.0001f)
        assertEquals(0f, out.dx, 0.0001f)
        assertEquals(turnStep, out.dy, 0.0001f)
    }

    @Test
    fun pureTangentialPassCloseToEdgeStaysFree() {
        val snap = buildSnapshot(floatArrayOf(52f, 36f, 84f, 68f))
        val dt = 1f / 120f
        val out = TargetStepResult()
        val predictor = TargetIntentPredictor()
        var tx = 54f * density
        val ty = 32.8f * density // 3.2dp parallel outside top edge
        for (i in 0 until 30) {
            val stepPx = 70f * dt * density
            predictor.step(tx, ty, stepPx, 0f, 70f, 0f, dt, density, snap, out = out)
            assertEquals("Pure tangential glide beside edge must not lock", -1, out.lockedIndex)
            assertEquals("Pure tangential glide beside edge must keep gain 1.0", 1f, out.gainApplied, 0.0001f)
            assertEquals(0f, out.dy, 0.0001f)
            tx += out.dx
        }
    }

    @Test
    fun noisyDeceleratingApproachBrakesInsideTargetWhileNoisyCruiseStaysFree() {
        val snap = buildSnapshot(floatArrayOf(200f, 200f, 232f, 232f))
        val out = TargetStepResult()
        val jitterAngleRad = Math.toRadians(1.2)
        val cosJitter = kotlin.math.cos(jitterAngleRad).toFloat()
        val sinJitter = kotlin.math.sin(jitterAngleRad).toFloat()

        for (fps in listOf(60, 120, 240)) {
            val dt = 1f / fps
            for (phase in listOf(1f, -1f)) {
                // 1. Sustained deceleration (~320 - 270*t) with alternating ±8dp/s noise and ±1.2 deg wobble.
                // Braking is only counted while speed >= 225dp/s (strictly outside the slow-speed regime).
                val decelPredictor = TargetIntentPredictor()
                var dx = 135f * density
                var dy = 216f * density
                var tSec = 0f
                var sawLockFast = false
                var minGainInsideFast = 1f
                var step = 0
                while (dx <= 224f * density && tSec < 0.40f && step < fps) {
                    val sign = if (step % 2 == 0) phase else -phase
                    val speedDp = (320f - 270f * tSec) + sign * 8f
                    val stepPx = speedDp * dt * density
                    val dirX = cosJitter
                    val dirY = sign * sinJitter
                    decelPredictor.step(
                        dx, dy,
                        dirX * stepPx, dirY * stepPx,
                        dirX * speedDp, dirY * speedDp,
                        dt, density, snap, out = out,
                    )
                    if (speedDp >= 225f) {
                        if (out.lockedIndex == 0 && out.confidence >= 0.48f) {
                            sawLockFast = true
                        }
                        if (out.insideLocked) {
                            minGainInsideFast = minOf(minGainInsideFast, out.gainApplied)
                        }
                    }
                    dx += out.dx
                    dy += out.dy
                    tSec += dt
                    step++
                }
                assertTrue(
                    "Noisy deceleration (${fps}Hz, phase=$phase) must lock before slow regime",
                    sawLockFast,
                )
                assertTrue(
                    "Noisy deceleration (${fps}Hz, phase=$phase) must brake inside target while >=225dp/s, minGain=$minGainInsideFast",
                    minGainInsideFast < 0.72f,
                )

                // 2. Comparable noisy steady cruise (260 ± 8dp/s) with identical wobble must stay free.
                val cruisePredictor = TargetIntentPredictor()
                var cx = 135f * density
                var cy = 216f * density
                var cStep = 0
                while (cx <= 224f * density && cStep < fps) {
                    val sign = if (cStep % 2 == 0) phase else -phase
                    val speedDp = 260f + sign * 8f
                    val stepPx = speedDp * dt * density
                    val dirX = cosJitter
                    val dirY = sign * sinJitter
                    cruisePredictor.step(
                        cx, cy,
                        dirX * stepPx, dirY * stepPx,
                        dirX * speedDp, dirY * speedDp,
                        dt, density, snap, out = out,
                    )
                    assertEquals("Noisy cruise (${fps}Hz, phase=$phase) must not lock", -1, out.lockedIndex)
                    assertEquals("Noisy cruise (${fps}Hz, phase=$phase) must not brake", 1f, out.gainApplied, 0.0001f)
                    cx += out.dx
                    cy += out.dy
                    cStep++
                }
                assertTrue(
                    "Noisy cruise (${fps}Hz, phase=$phase) must pass target end",
                    cx > 224f * density,
                )
            }
        }
    }

    @Test
    fun mediumCruiseOverFrontButtonPassesThroughAndDecelToRearLocksRear() {
        val snap = buildSnapshot(
            floatArrayOf(140f, 200f, 176f, 236f),
            floatArrayOf(188f, 202f, 220f, 234f),
        )
        val frontIdx = (0 until snap.count).first { abs(snap.left[it] - 140f * density) < 0.5f }
        val rearIdx = (0 until snap.count).first { abs(snap.left[it] - 188f * density) < 0.5f }
        val dt = 1f / 120f
        val out = TargetStepResult()

        // 1. Steady 180dp/s pass across both buttons must stay unlocked and unbraked.
        val cruise = TargetIntentPredictor()
        var cx = 100f * density
        while (cx <= 230f * density) {
            val stepPx = 180f * dt * density
            cruise.step(cx, 218f * density, stepPx, 0f, 180f, 0f, dt, density, snap, out = out)
            assertEquals("Steady 180dp/s pass must not lock", -1, out.lockedIndex)
            assertEquals("Steady 180dp/s pass must stay unbraked", 1f, out.gainApplied, 0.0001f)
            cx += out.dx
        }

        // 2. Cruise at 180dp/s across front button, then decelerate to 48dp/s into rear small button.
        val aimRear = TargetIntentPredictor()
        var x = 100f * density
        val y = 218f * density
        var minFrontGain = 1f
        var minRearGain = 1f
        val rawEndX = 204f * density
        var rawX = 100f * density
        val cruiseEndX = 174f * density
        while (rawX < rawEndX) {
            val speed = if (rawX <= cruiseEndX) {
                180f
            } else {
                val frac = ((rawX - cruiseEndX) / (rawEndX - cruiseEndX)).coerceIn(0f, 1f)
                180f + (48f - 180f) * frac
            }
            val stepPx = minOf(speed * dt * density, rawEndX - rawX)
            val stepDt = stepPx / (speed * density)
            val inFront = snap.containsPoint(frontIdx, x, y)
            val inRear = snap.containsPoint(rearIdx, x, y)
            aimRear.step(x, y, stepPx, 0f, speed, 0f, stepDt, density, snap, out = out)
            if (inFront && out.lockedIndex == frontIdx) minFrontGain = minOf(minFrontGain, out.gainApplied)
            if (inRear && out.lockedIndex == rearIdx && out.insideLocked) minRearGain = minOf(minRearGain, out.gainApplied)
            x += out.dx
            rawX += stepPx
        }
        assertTrue("Front button must not brake hard while aiming at rear, minFrontGain=$minFrontGain", minFrontGain > 0.96f)
        assertTrue("Cursor must reach rear button after passing front button (x=${x / density})", snap.containsPoint(rearIdx, x, y))
        assertTrue("Rear small button must still brake firmly, minRearGain=$minRearGain", minRearGain < 0.72f)
    }

    @Test
    fun deliberateTurnInsideButtonReleasesWithoutRelockAndAllowsReaim() {
        val snap = buildSnapshot(
            floatArrayOf(100f, 100f, 144f, 144f), // target A (44x44dp)
            floatArrayOf(134f, 162f, 182f, 210f), // target B (48x48dp)
        )
        val idxA = (0 until snap.count).first { abs(snap.top[it] - 100f * density) < 0.5f }
        val idxB = (0 until snap.count).first { abs(snap.top[it] - 162f * density) < 0.5f }
        val dt = 1f / 120f
        val out = TargetStepResult()
        val predictor = TargetIntentPredictor()

        // Establish lock while entering target A horizontally at 45dp/s.
        var x = 116f * density
        var y = 122f * density
        for (i in 0 until 6) {
            val stepPx = 45f * dt * density
            predictor.step(x, y, stepPx, 0f, 45f, 0f, dt, density, snap, out = out)
            x += out.dx
        }
        assertEquals("Precondition: must lock inside target A", idxA, out.lockedIndex)

        // Deliberately turn 60 deg downward-right at 105dp/s toward target B, then slow inside B.
        val ang = Math.toRadians(60.0)
        val dxUnit = kotlin.math.cos(ang).toFloat()
        val dyUnit = kotlin.math.sin(ang).toFloat()
        var releasedInsideA = false
        var relockedInsideA = false
        var brakedInB = false
        for (i in 0 until 120) {
            val speed = if (i < 60) 105f else 55f
            val stepPx = speed * dt * density
            val wasInA = snap.containsPoint(idxA, x, y)
            predictor.step(x, y, dxUnit * stepPx, dyUnit * stepPx, dxUnit * speed, dyUnit * speed, dt, density, snap, out = out)
            if (wasInA) {
                if (!releasedInsideA && out.lockedIndex == -1) {
                    releasedInsideA = true
                } else if (releasedInsideA && out.lockedIndex == idxA) {
                    relockedInsideA = true
                }
            }
            if (snap.containsPoint(idxB, x, y) && out.lockedIndex == idxB && out.insideLocked && out.gainApplied < 0.72f) {
                brakedInB = true
            }
            x += out.dx
            y += out.dy
            if (y > 195f * density) break
        }
        assertTrue("Sustained 60-deg turn must release target A while still inside", releasedInsideA)
        assertFalse("Escaped target A must not immediately re-lock before exit", relockedInsideA)
        assertTrue("Re-aiming into target B after turn must lock and brake", brakedInB)
    }

    @Test
    fun sCurveWeaveAroundDistractorsAvoidsSevereDistractorBrakingAndLandsTarget() {
        val snap = buildSnapshot(
            floatArrayOf(34f, 182f, 66f, 214f), // distractor 1 (below chord)
            floatArrayOf(96f, 146f, 128f, 178f), // distractor 2 (above chord)
            floatArrayOf(158f, 166f, 194f, 198f), // intended target
        )
        val targetIdx = (0 until snap.count).first { abs(snap.left[it] - 158f * density) < 0.5f }
        val dt = 1f / 120f
        val out = TargetStepResult()
        val predictor = TargetIntentPredictor()

        var x = 0f
        var y = 180f * density
        var prevRawX = 0f
        var prevRawY = 180f
        var s = 0f
        val approxLen = 205f
        var minDistractorGain = 1f
        var minTargetGain = 1f
        while (s < 1f) {
            val speed = if (s <= 0.55f) 165f else 165f + (45f - 165f) * ((s - 0.55f) / 0.45f)
            val rem = 1f - s
            val stepDs = speed * dt / approxLen
            val isLast = rem <= 1.5f * stepDs
            val ds = if (isLast) rem else stepDs
            val stepDt = (ds * approxLen / speed).coerceIn(0.0015f, 0.10f)
            s = if (isLast) 1f else s + ds
            val rawX = 176f * s
            val rawY = 180f - 22f * kotlin.math.sin(2.0 * Math.PI * s).toFloat()
            val rawDxPx = (rawX - prevRawX) * density
            val rawDyPx = (rawY - prevRawY) * density
            val stepSpeed = hypot(rawDxPx, rawDyPx) / (stepDt * density)
            val vx = rawDxPx / (stepDt * density)
            val vy = rawDyPx / (stepDt * density)
            predictor.step(x, y, rawDxPx, rawDyPx, vx, vy, stepDt, density, snap, out = out)
            if (out.lockedIndex >= 0 && out.lockedIndex != targetIdx) {
                minDistractorGain = minOf(minDistractorGain, out.gainApplied)
            }
            if (out.lockedIndex == targetIdx && out.insideLocked) {
                minTargetGain = minOf(minTargetGain, out.gainApplied)
            }
            x += out.dx
            y += out.dy
            prevRawX = rawX
            prevRawY = rawY
            assertTrue("Raw curve step speed must stay positive", stepSpeed > 10f)
        }
        assertTrue("S-curve distractors must avoid severe wrong braking, minDistractorGain=$minDistractorGain", minDistractorGain > 0.85f)
        assertTrue("S-curve must finish inside intended target (x=${x / density}, y=${y / density})", snap.containsPoint(targetIdx, x, y))
        assertTrue("S-curve landing inside intended target must brake, minTargetGain=$minTargetGain", minTargetGain < 0.72f)
    }

    @Test
    fun frameOneModerateTurnReleasesBrakingWhileSlowMicroAdjustStaysLocked() {
        val snap = buildSnapshot(floatArrayOf(100f, 100f, 148f, 148f))
        val dt = 1f / 120f
        val out = TargetStepResult()

        // 1. Lock while moving horizontally at 80dp/s inside target, then deflect 48 deg on a single frame at 90dp/s.
        val turnPredictor = TargetIntentPredictor()
        for (i in 0 until 10) {
            turnPredictor.step(118f * density, 124f * density, 80f * dt * density, 0f, 80f, 0f, dt, density, snap, out = out)
        }
        assertEquals("Precondition: must lock inside target before turn", 0, out.lockedIndex)
        val ang48 = Math.toRadians(48.0)
        val tx = kotlin.math.cos(ang48).toFloat()
        val ty = kotlin.math.sin(ang48).toFloat()
        val turnStep = 90f * dt * density
        turnPredictor.step(126f * density, 124f * density, tx * turnStep, ty * turnStep, tx * 90f, ty * 90f, dt, density, snap, out = out)
        assertEquals("Frame 1 of 48-deg deliberate turn must immediately drop drag", 1f, out.gainApplied, 0.0001f)
        assertEquals("Frame 1 of 48-deg deliberate turn must clear terminalLockBoost", 0f, turnPredictor.terminalLockBoost, 0.0001f)

        // 2. Slow 30dp/s 60-deg micro-adjustment inside target must preserve lock and steady braking.
        val microPredictor = TargetIntentPredictor()
        for (i in 0 until 6) {
            microPredictor.step(120f * density, 124f * density, 30f * dt * density, 0f, 30f, 0f, dt, density, snap, out = out)
        }
        assertEquals(0, out.lockedIndex)
        val ang60 = Math.toRadians(60.0)
        val mx = kotlin.math.cos(ang60).toFloat()
        val my = kotlin.math.sin(ang60).toFloat()
        val microStep = 30f * dt * density
        microPredictor.step(122f * density, 124f * density, mx * microStep, my * microStep, mx * 30f, my * 30f, dt, density, snap, out = out)
        assertEquals("Slow micro-adjustment inside target must stay locked", 0, out.lockedIndex)
        assertTrue("Slow micro-adjustment must retain braking, gain=${out.gainApplied}", out.gainApplied < 0.72f)
        assertTrue("Slow micro-adjustment must retain positive terminalLockBoost, boost=${microPredictor.terminalLockBoost}", microPredictor.terminalLockBoost > 0.1f)
    }

    @Test
    fun curvedCornerSkimSuppressesGrabWhileStraightEdgeAimStillEngages() {
        val snap = buildSnapshot(floatArrayOf(100f, 100f, 132f, 132f))
        val dt = 1f / 120f
        val speedDp = 115f
        val out = TargetStepResult()

        // 1. Arc-length parameterized circular tangent skim: center (116, 62.5), radius 40dp,
        //    sweeping symmetrically -65..+65 deg with apex (116, 102.5) dipping 2.5dp inside top edge.
        val centerX = 116f
        val centerY = 62.5f
        val radius = 40f
        val startAngle = Math.toRadians(-65.0).toFloat()
        val endAngle = Math.toRadians(65.0).toFloat()
        val startRawX = centerX + radius * kotlin.math.sin(startAngle)
        val startRawY = centerY + radius * kotlin.math.cos(startAngle)
        assertFalse("Arc must start outside button", snap.containsPoint(0, startRawX * density, startRawY * density))

        val curvePredictor = TargetIntentPredictor()
        var cx = startRawX * density
        var cy = startRawY * density
        var prevRawX = startRawX
        var prevRawY = startRawY
        var theta = startAngle
        var rawEntered = false
        var minCurvedGain = 1f
        while (theta < endAngle) {
            val remAng = endAngle - theta
            val stepAng = speedDp * dt / radius
            val isLast = remAng <= 1.5f * stepAng
            val dAng = if (isLast) remAng else stepAng
            val stepDt = (dAng * radius / speedDp).coerceIn(0.0015f, 0.10f)
            theta = if (isLast) endAngle else theta + dAng
            val rawX = centerX + radius * kotlin.math.sin(theta)
            val rawY = centerY + radius * kotlin.math.cos(theta)
            if (snap.containsPoint(0, rawX * density, rawY * density)) rawEntered = true
            val rawDxPx = (rawX - prevRawX) * density
            val rawDyPx = (rawY - prevRawY) * density
            val vx = rawDxPx / (stepDt * density)
            val vy = rawDyPx / (stepDt * density)
            curvePredictor.step(cx, cy, rawDxPx, rawDyPx, vx, vy, stepDt, density, snap, out = out)
            minCurvedGain = minOf(minCurvedGain, out.gainApplied)
            cx += out.dx
            cy += out.dy
            prevRawX = rawX
            prevRawY = rawY
        }
        assertTrue("Arc raw trajectory must skim through top edge", rawEntered)
        assertFalse("Arc must finish outside button", snap.containsPoint(0, prevRawX * density, prevRawY * density))
        assertTrue("Curved tangent skim at 115dp/s must avoid heavy braking, minCurvedGain=$minCurvedGain", minCurvedGain > 0.85f)

        // 2. Causal control: straight approach 3dp inside the same top edge at identical 115dp/s.
        val straightPredictor = TargetIntentPredictor()
        var sx = 60f * density
        var sy = 103f * density
        var minStraightGain = 1f
        for (i in 0 until 65) {
            val stepPx = speedDp * dt * density
            straightPredictor.step(sx, sy, stepPx, 0f, speedDp, 0f, dt, density, snap, out = out)
            if (out.lockedIndex == 0 && out.insideLocked) {
                minStraightGain = minOf(minStraightGain, out.gainApplied)
            }
            sx += out.dx
            sy += out.dy
        }
        assertTrue("Straight edge aim at 115dp/s must still brake firmly inside button, minStraightGain=$minStraightGain", minStraightGain < 0.72f)
    }

    private data class LinearRunStats(
        val endXDp: Float,
        val minFirstGain: Float,
        val minSecondGain: Float,
        val lockedSecond: Boolean,
    )

    private fun runLinearDecelHorizontal(
        snap: TargetRectSnapshot,
        d: Float,
        fps: Int,
        startXDp: Float,
        endXDp: Float,
        yDp: Float,
        startSpeedDp: Float,
        endSpeedDp: Float,
        firstIdx: Int,
        secondIdx: Int,
        requireInsideSecond: Boolean = true,
    ): LinearRunStats {
        val predictor = TargetIntentPredictor()
        val out = TargetStepResult()
        val dt = 1f / fps
        var x = startXDp * d
        val y = yDp * d
        var rawX = startXDp
        var minFirstGain = 1f
        var minSecondGain = 1f
        var lockedSecond = false
        var guard = 0
        while (rawX < endXDp && guard++ < fps * 4) {
            val frac = ((rawX - startXDp) / (endXDp - startXDp)).coerceIn(0f, 1f)
            val speed = startSpeedDp + (endSpeedDp - startSpeedDp) * frac
            val stepDp = minOf(speed * dt, endXDp - rawX)
            val stepDt = (stepDp / speed).coerceIn(0.0015f, 0.10f)
            predictor.step(x, y, stepDp * d, 0f, speed, 0f, stepDt, d, snap, out = out)
            if (out.lockedIndex == firstIdx) minFirstGain = minOf(minFirstGain, out.gainApplied)
            if (out.lockedIndex == secondIdx) {
                lockedSecond = true
                if (!requireInsideSecond || out.insideLocked) {
                    minSecondGain = minOf(minSecondGain, out.gainApplied)
                }
            }
            x += out.dx
            rawX += stepDp
        }
        return LinearRunStats(x / d, minFirstGain, minSecondGain, lockedSecond)
    }

    @Test
    fun nestedCardYieldsToForwardChildWhileBlankSpaceAndUnrelatedLeafStillWork() {
        val dt = 1f / 120f
        val out = TargetStepResult()

        // 1. Nested card (170x100dp) with inner child button (32x32dp) ahead on path, decelerating 140 -> 40dp/s.
        val nestedSnap = buildSnapshot(
            floatArrayOf(20f, 100f, 190f, 200f), // parent card
            floatArrayOf(132f, 134f, 164f, 166f), // child leaf button
        )
        val childIdx = (0 until nestedSnap.count).first { !nestedSnap.hasSmallerChild[it] }
        val cardIdx = (0 until nestedSnap.count).first { nestedSnap.hasSmallerChild[it] }
        assertEquals("Child must record enclosing card as parent", cardIdx, nestedSnap.parentIndex[childIdx])

        val traverse = runLinearDecelHorizontal(
            nestedSnap, density, 120, 10f, 148f, 150f, 140f, 40f, cardIdx, childIdx,
        )
        assertTrue("Parent card must yield without braking while traversing toward child, minCardGain=${traverse.minFirstGain}", traverse.minFirstGain > 0.96f)
        assertTrue("Cursor must reach inner child button (x=${traverse.endXDp})", nestedSnap.containsPoint(childIdx, traverse.endXDp * density, 150f * density))
        assertTrue("Inner child button must lock and brake firmly, minChildGain=${traverse.minSecondGain}", traverse.minSecondGain < 0.72f)

        // 2. Locked parent releases promptly when cursor accelerates toward its true forward child.
        val handoff = TargetIntentPredictor()
        var hx = 36f * density
        val hy = 150f * density
        for (i in 0 until 20) {
            handoff.step(hx, hy, 42f * dt * density, 0f, 42f, 0f, dt, density, nestedSnap, out = out)
            hx += out.dx
        }
        assertEquals("Precondition: slow blank-space aim must lock parent card", cardIdx, out.lockedIndex)
        var releasedCard = false
        for (i in 0 until 10) {
            handoff.step(hx, hy, 95f * dt * density, 0f, 95f, 0f, dt, density, nestedSnap, out = out)
            if (out.lockedIndex != cardIdx) {
                releasedCard = true
                break
            }
            hx += out.dx
        }
        assertTrue("Locked parent card must release promptly when heading toward child", releasedCard)

        // 3. Escaping a child button while remaining inside the parent card must not snap onto high-drag parent.
        val escapeChild = TargetIntentPredictor()
        var ex = 148f * density
        for (i in 0 until 10) {
            escapeChild.step(ex, hy, 35f * dt * density, 0f, 35f, 0f, dt, density, nestedSnap, out = out)
            ex += out.dx
        }
        assertEquals("Precondition: must lock inside child before escaping", childIdx, out.lockedIndex)
        for (i in 0 until 10) {
            escapeChild.step(ex, hy, -35f * dt * density, 0f, -35f, 0f, dt, density, nestedSnap, out = out)
            assertTrue("Escaping child inside parent must stay inside parent", nestedSnap.containsPoint(cardIdx, ex, hy))
            assertEquals("Escaping child must not hand lock to parent card", -1, out.lockedIndex)
            assertEquals("Escaping child must pass freely without parent drag", 1f, out.gainApplied, 0.0001f)
            assertEquals(0f, escapeChild.terminalLockBoost, 0.0001f)
            ex += out.dx
        }

        // 4. Slow blank-space aim with an off-path true child AND an unrelated leaf strictly outside card
        //    within directRayLenPx (but outside lookaheadPx) must still relax and lock the parent card.
        val unrelatedSnap = buildSnapshot(
            floatArrayOf(20f, 100f, 110f, 200f), // parent card (90x100dp)
            floatArrayOf(68f, 106f, 94f, 132f), // true child off the y=172 path (>=40dp away)
            floatArrayOf(116f, 156f, 146f, 188f), // unrelated leaf strictly outside card, ahead on ray
        )
        val unrelatedCardIdx = (0 until unrelatedSnap.count).first { abs(unrelatedSnap.left[it] - 20f * density) < 0.5f }
        val trueOffPathChildIdx = (0 until unrelatedSnap.count).first { abs(unrelatedSnap.top[it] - 106f * density) < 0.5f }
        val unrelatedLeafIdx = (0 until unrelatedSnap.count).first { abs(unrelatedSnap.left[it] - 116f * density) < 0.5f }
        assertEquals("Off-path inner button must belong to card", unrelatedCardIdx, unrelatedSnap.parentIndex[trueOffPathChildIdx])
        assertEquals("Outside leaf must not inherit unrelated card as parent", -1, unrelatedSnap.parentIndex[unrelatedLeafIdx])
        val unrelatedAim = TargetIntentPredictor()
        var ux = 71.4f * density
        val uy = 172f * density
        val speed45 = 45f
        val lookaheadDp = 36f + speed45 * 0.075f // 39.375dp
        val directRayDp = lookaheadDp + speed45 * 0.12f // 44.775dp
        var sawUnrelatedCardLock = false
        var minUnrelatedCardGain = 1f
        for (i in 0 until 12) {
            val distToUnrelatedDp = unrelatedSnap.distanceToRect(unrelatedLeafIdx, ux, uy) / density
            assertTrue(
                "Precondition: unrelated leaf must sit between lookahead ($lookaheadDp) and directRay ($directRayDp), got $distToUnrelatedDp",
                distToUnrelatedDp > lookaheadDp && distToUnrelatedDp <= directRayDp,
            )
            unrelatedAim.step(ux, uy, speed45 * dt * density, 0f, speed45, 0f, dt, density, unrelatedSnap, out = out)
            if (out.lockedIndex == unrelatedCardIdx && out.insideLocked) {
                sawUnrelatedCardLock = true
                minUnrelatedCardGain = minOf(minUnrelatedCardGain, out.gainApplied)
            }
            ux += out.dx
        }
        assertTrue("Unrelated leaf inside directRay must not suppress card blank-space aim", sawUnrelatedCardLock)
        assertTrue("Card blank-space aim with unrelated leaf outside must brake, minGain=$minUnrelatedCardGain", minUnrelatedCardGain < 0.92f)

        // 5. Very slow micro-aim in blank space far upstream of a true child must still lock the parent card.
        val slowBlank = TargetIntentPredictor()
        var sx = 28f * density
        val sy = 150f * density
        var sawSlowBlankLock = false
        var minSlowBlankGain = 1f
        for (i in 0 until 60) {
            slowBlank.step(sx, sy, 42f * dt * density, 0f, 42f, 0f, dt, density, nestedSnap, out = out)
            if (out.lockedIndex == cardIdx && out.insideLocked) {
                sawSlowBlankLock = true
                minSlowBlankGain = minOf(minSlowBlankGain, out.gainApplied)
            }
            sx += out.dx
        }
        assertTrue("Very slow blank-space micro-aim far from child must still lock parent card", sawSlowBlankLock)
        assertTrue("Very slow blank-space micro-aim must still brake on parent card, minGain=$minSlowBlankGain", minSlowBlankGain < 0.92f)
    }

    @Test
    fun hardStopOnFrontButtonIsNotStolenByRearAndSteadyMidCruiseStaysFree() {
        val dt = 1f / 120f
        val out = TargetStepResult()

        // 1. Hard deceleration (260 -> 40dp/s over 71dp, >340dp/s^2) aimed at front button with rear 8dp behind.
        val pairSnap = buildSnapshot(
            floatArrayOf(55f, 200f, 87f, 232f), // front 32x32dp
            floatArrayOf(95f, 198f, 131f, 234f), // rear 36x36dp
        )
        val frontIdx = (0 until pairSnap.count).first { abs(pairSnap.left[it] - 55f * density) < 0.5f }
        val rearIdx = (0 until pairSnap.count).first { abs(pairSnap.left[it] - 95f * density) < 0.5f }
        val hardStop = runLinearDecelHorizontal(
            pairSnap, density, 120, 0f, 71f, 216f, 260f, 40f, frontIdx, rearIdx, requireInsideSecond = false,
        )
        assertTrue("Hard stop at front button must finish inside front (x=${hardStop.endXDp})", pairSnap.containsPoint(frontIdx, hardStop.endXDp * density, 216f * density))
        assertTrue("Hard stop at front button must brake firmly on front, minFrontGain=${hardStop.minFirstGain}", hardStop.minFirstGain < 0.72f)
        assertFalse("Rear button must not steal lock during hard stop on front", hardStop.lockedSecond)
        assertTrue("Rear button must not brake hard stop on front, minRearGain=${hardStop.minSecondGain}", hardStop.minSecondGain > 0.96f)

        // 2. Cruise at 150dp/s across a standalone small button with zero deceleration must stay unlocked and unbraked.
        val singleSnap = buildSnapshot(floatArrayOf(120f, 200f, 152f, 232f))
        val cruise = TargetIntentPredictor()
        var cx = 80f * density
        while (cx <= 170f * density) {
            val speed = 150f
            val stepPx = speed * dt * density
            cruise.step(cx, 216f * density, stepPx, 0f, speed, 0f, dt, density, singleSnap, out = out)
            assertEquals("Steady 150dp/s cruise must not lock", -1, out.lockedIndex)
            assertEquals("Steady 150dp/s cruise must stay unbraked", 1f, out.gainApplied, 0.0001f)
            cx += out.dx
        }
    }

    @Test
    fun staleHintVelocityOnReversalPreservesTurnEscapeAtModerateSpeedAndTremor() {
        val snap = buildSnapshot(floatArrayOf(100f, 100f, 140f, 140f))
        val dt = 1f / 120f
        val out = TargetStepResult()

        // 1. Reversal at 35dp/s (below LOCK_TURN_MIN_SPEED_DP=45) with opposing stale hint velocity (120, 0).
        val moderate = TargetIntentPredictor()
        var x = 115f * density
        val y = 120f * density
        for (i in 0 until 10) {
            val stepPx = 35f * dt * density
            moderate.step(x, y, stepPx, 0f, 35f, 0f, dt, density, snap, out = out)
            x += out.dx
        }
        assertEquals("Precondition: must lock inside button before reversal", 0, out.lockedIndex)
        assertTrue("Precondition: terminal lock boost active before reversal", moderate.terminalLockBoost > 0.1f)

        var stepCount = 0
        while (x >= 100f * density && stepCount++ < 120) {
            val stepPx = -35f * dt * density
            // First reversal frame carries opposing stale smoothed velocity; subsequent frames align leftward.
            val hintVx = if (stepCount == 1) 120f else -35f
            moderate.step(x, y, stepPx, 0f, hintVx, 0f, dt, density, snap, out = out)
            assertEquals("Reversal against stale hint at 35dp/s must stay unlocked (step=$stepCount)", -1, out.lockedIndex)
            assertEquals("Reversal against stale hint at 35dp/s must stay unbraked (step=$stepCount)", 1f, out.gainApplied, 0.0001f)
            assertEquals(0f, moderate.terminalLockBoost, 0.0001f)
            x += out.dx
        }
        assertTrue("Cursor must cleanly exit left edge after stale-hint reversal (x=${x / density})", x < 100f * density)

        // 2. Reversal at 60dp/s with tremorConfidence=0.32 (between 0.30 and 0.35) against opposing stale hint velocity.
        val tremorRev = TargetIntentPredictor()
        var tx = 115f * density
        for (i in 0 until 10) {
            val stepPx = 35f * dt * density
            tremorRev.step(tx, y, stepPx, 0f, 35f, 0f, dt, density, snap, tremorConfidence = 0.20f, out = out)
            tx += out.dx
        }
        assertEquals("Precondition: must lock before tremor reversal", 0, out.lockedIndex)
        val revPx = -60f * dt * density
        tremorRev.step(tx, y, revPx, 0f, 120f, 0f, dt, density, snap, tremorConfidence = 0.32f, out = out)
        assertEquals("Reversal at tremor=0.32 against stale hint must release lock on frame 1", -1, out.lockedIndex)
        assertEquals("Reversal at tremor=0.32 against stale hint must pass freely on frame 1", 1f, out.gainApplied, 0.0001f)
        assertEquals(0f, tremorRev.terminalLockBoost, 0.0001f)
    }

    @Test
    fun lowMidSpeedSCurveSuppressesSmallDistractorsWhileStraightSlowAimStillBrakes() {
        val snap = buildSnapshot(
            floatArrayOf(32f, 136f, 56f, 160f), // small 24x24dp distractor grazed at first crest (44, 158)
            floatArrayOf(120f, 200f, 144f, 224f), // small 24x24dp distractor grazed at second trough (132, 202)
            floatArrayOf(158f, 166f, 194f, 198f), // intended target
        )
        val d1Idx = (0 until snap.count).first { abs(snap.left[it] - 32f * density) < 0.5f }
        val d2Idx = (0 until snap.count).first { abs(snap.left[it] - 120f * density) < 0.5f }
        val targetIdx = (0 until snap.count).first { abs(snap.left[it] - 158f * density) < 0.5f }
        val dt = 1f / 120f
        val out = TargetStepResult()
        val predictor = TargetIntentPredictor()

        var x = 0f
        var y = 180f * density
        var prevRawX = 0f
        var prevRawY = 180f
        var s = 0f
        val approxLen = 205f
        var rawEnteredD1 = false
        var rawEnteredD2 = false
        var minDistractorGain = 1f
        var worstDistractorInfo = "none"
        var minTargetGain = 1f
        while (s < 1f) {
            val speed = if (s <= 0.55f) 125f else 125f + (35f - 125f) * ((s - 0.55f) / 0.45f)
            val rem = 1f - s
            val stepDs = speed * dt / approxLen
            val isLast = rem <= 1.5f * stepDs
            val ds = if (isLast) rem else stepDs
            val stepDt = (ds * approxLen / speed).coerceIn(0.0015f, 0.10f)
            s = if (isLast) 1f else s + ds
            val rawX = 176f * s
            val rawY = 180f - 22f * kotlin.math.sin(2.0 * Math.PI * s).toFloat()
            if (snap.containsPoint(d1Idx, rawX * density, rawY * density)) rawEnteredD1 = true
            if (snap.containsPoint(d2Idx, rawX * density, rawY * density)) rawEnteredD2 = true
            val rawDxPx = (rawX - prevRawX) * density
            val rawDyPx = (rawY - prevRawY) * density
            val stepMag = hypot(rawDxPx, rawDyPx).coerceAtLeast(1e-5f)
            val vx = rawDxPx / (stepDt * density)
            val vy = rawDyPx / (stepDt * density)
            predictor.step(x, y, rawDxPx, rawDyPx, vx, vy, stepDt, density, snap, out = out)
            if (out.lockedIndex >= 0 && out.lockedIndex != targetIdx) {
                if (out.gainApplied < minDistractorGain) {
                    minDistractorGain = out.gainApplied
                    val label = if (out.lockedIndex == d1Idx) "d1" else if (out.lockedIndex == d2Idx) "d2" else "idx${out.lockedIndex}"
                    worstDistractorInfo = "target=$label inside=${out.insideLocked} s=$s x=${x / density} y=${y / density} " +
                        "dir=(${rawDxPx / stepMag},${rawDyPx / stepMag}) speed=${hypot(vx, vy)} gain=${out.gainApplied}"
                }
            }
            if (out.lockedIndex == targetIdx && out.insideLocked) {
                minTargetGain = minOf(minTargetGain, out.gainApplied)
            }
            x += out.dx
            y += out.dy
            prevRawX = rawX
            prevRawY = rawY
        }
        assertTrue("S-curve raw path must graze first crest distractor", rawEnteredD1)
        assertTrue("S-curve raw path must graze second trough distractor", rawEnteredD2)
        assertTrue(
            "Low/mid-speed S-curve must avoid braking on small distractors, minDistractorGain=$minDistractorGain ($worstDistractorInfo)",
            minDistractorGain > 0.85f,
        )
        assertTrue("Low/mid-speed S-curve must reach intended target (x=${x / density}, y=${y / density})", snap.containsPoint(targetIdx, x, y))
        assertTrue("Low/mid-speed S-curve landing inside target must brake, minTargetGain=$minTargetGain", minTargetGain < 0.72f)

        // Straight slow control into the same 24x24dp button size must still brake firmly.
        val smallSnap = buildSnapshot(floatArrayOf(100f, 154f, 124f, 178f))
        val straight = TargetIntentPredictor()
        var sx = 72f * density
        val sy = 166f * density
        var minStraightGain = 1f
        for (i in 0 until 75) {
            val stepPx = 85f * dt * density
            straight.step(sx, sy, stepPx, 0f, 85f, 0f, dt, density, smallSnap, out = out)
            if (out.lockedIndex == 0 && out.insideLocked) {
                minStraightGain = minOf(minStraightGain, out.gainApplied)
            }
            sx += out.dx
        }
        assertTrue("Straight 85dp/s aim into 24dp button must still brake firmly, minStraightGain=$minStraightGain", minStraightGain < 0.72f)
    }

    @Test
    fun nestedParentYieldStaysConsistentAcrossRefreshRatesAndDensities() {
        for (d in listOf(1f, 2f, 3f)) {
            val snap = TargetRectSnapshot().apply {
                beginBuild()
                val areaPx = 400f * 800f * d * d
                addRect(20f * d, 100f * d, 190f * d, 200f * d, d, areaPx)
                addRect(132f * d, 134f * d, 164f * d, 166f * d, d, areaPx)
                finishBuild()
            }
            val childIdx = (0 until snap.count).first { !snap.hasSmallerChild[it] }
            val cardIdx = (0 until snap.count).first { snap.hasSmallerChild[it] }
            val travels = listOf(60, 120, 240).map { fps ->
                val stats = runLinearDecelHorizontal(
                    snap, d, fps, 10f, 148f, 150f, 160f, 45f, cardIdx, childIdx,
                )
                assertTrue("Card must yield at ${fps}Hz d=$d, minCardGain=${stats.minFirstGain}", stats.minFirstGain > 0.96f)
                assertTrue("Cursor must reach child at ${fps}Hz d=$d (x=${stats.endXDp})", snap.containsPoint(childIdx, stats.endXDp * d, 150f * d))
                assertTrue("Child must brake at ${fps}Hz d=$d, minChildGain=${stats.minSecondGain}", stats.minSecondGain < 0.72f)
                stats.endXDp - 10f
            }
            assertTrue("60Hz vs 120Hz travel mismatch at d=$d (${travels[0]} vs ${travels[1]})", abs(travels[0] - travels[1]) < 3.5f)
            assertTrue("120Hz vs 240Hz travel mismatch at d=$d (${travels[1]} vs ${travels[2]})", abs(travels[1] - travels[2]) < 3.5f)
        }
    }

    @Test
    fun nestedCardSiblingPassReachesChildWhileHardStopOnSiblingStaysLocal() {
        val snap = buildSnapshot(
            floatArrayOf(20f, 100f, 190f, 200f), // enclosing card
            floatArrayOf(42f, 136f, 70f, 164f), // front sibling 28x28dp
            floatArrayOf(114f, 134f, 146f, 166f), // rear child 32x32dp
        )
        val sibIdx = (0 until snap.count).first { abs(snap.left[it] - 42f * density) < 0.5f }
        val childIdx = (0 until snap.count).first { abs(snap.left[it] - 114f * density) < 0.5f }
        val cardIdx = (0 until snap.count).first { snap.hasSmallerChild[it] }

        // 1. Slow long deceleration across card and front sibling toward rear child must reach and brake on child.
        val pass = runLinearDecelHorizontal(
            snap, density, 120, 10f, 130f, 150f, 165f, 40f, sibIdx, childIdx,
        )
        assertTrue(
            "Cursor must reach rear child after passing front sibling (x=${pass.endXDp}, minFirstGain=${pass.minFirstGain}, minSecondGain=${pass.minSecondGain})",
            snap.containsPoint(childIdx, pass.endXDp * density, 150f * density),
        )
        assertTrue("Front sibling must avoid heavy braking during slow pass to rear child, minSibGain=${pass.minFirstGain}", pass.minFirstGain > 0.72f)
        assertTrue("Rear child must lock and brake firmly, minChildGain=${pass.minSecondGain}", pass.minSecondGain < 0.72f)

        // 2. Hard deceleration aimed directly at the front sibling inside the same card must stop on sibling without rear theft.
        val stopFront = runLinearDecelHorizontal(
            snap, density, 120, 10f, 56f, 150f, 180f, 40f, sibIdx, childIdx, requireInsideSecond = false,
        )
        assertTrue("Hard stop at front sibling must finish inside sibling (x=${stopFront.endXDp})", snap.containsPoint(sibIdx, stopFront.endXDp * density, 150f * density))
        assertTrue("Hard stop at front sibling must brake firmly on sibling, minSibGain=${stopFront.minFirstGain}", stopFront.minFirstGain < 0.72f)
        assertFalse("Rear child must not steal lock during hard stop on front sibling", stopFront.lockedSecond)
        assertEquals("Front sibling must belong to enclosing card", cardIdx, snap.parentIndex[sibIdx])
        assertEquals("Rear child must belong to enclosing card", cardIdx, snap.parentIndex[childIdx])
    }

    @Test
    fun twoFrameTurnInsideButtonReleasesWithoutRelockAndPreservesSlowAndTremorControls() {
        val snap = buildSnapshot(
            floatArrayOf(100f, 100f, 144f, 144f), // button A (44x44dp)
            floatArrayOf(140f, 162f, 180f, 202f), // button B (40x40dp)
        )
        val idxA = (0 until snap.count).first { abs(snap.top[it] - 100f * density) < 0.5f }
        val idxB = (0 until snap.count).first { abs(snap.top[it] - 162f * density) < 0.5f }
        val dt = 1f / 120f
        val out = TargetStepResult()

        // 1. Two-frame turn inside A (28 deg then 52 deg) must release A without re-locking inside A and engage B.
        val twoFrame = TargetIntentPredictor()
        var x = 116f * density
        var y = 122f * density
        for (i in 0 until 8) {
            twoFrame.step(x, y, 60f * dt * density, 0f, 60f, 0f, dt, density, snap, out = out)
            x += out.dx
        }
        assertEquals("Precondition: must lock inside button A", idxA, out.lockedIndex)
        val a28 = Math.toRadians(28.0)
        val a52 = Math.toRadians(52.0)
        var releasedInA = false
        var relockedInA = false
        var brakedInB = false
        for (i in 0 until 130) {
            val ang = if (i == 0) a28 else a52
            val speed = if (i == 0) 80f else if (i < 70) 85f else 45f
            val dxu = kotlin.math.cos(ang).toFloat()
            val dyu = kotlin.math.sin(ang).toFloat()
            val stepPx = speed * dt * density
            val wasInA = snap.containsPoint(idxA, x, y)
            twoFrame.step(x, y, dxu * stepPx, dyu * stepPx, dxu * speed, dyu * speed, dt, density, snap, out = out)
            if (wasInA) {
                if (!releasedInA && out.lockedIndex == -1) releasedInA = true
                else if (releasedInA && out.lockedIndex == idxA) relockedInA = true
            }
            if (snap.containsPoint(idxB, x, y) && out.lockedIndex == idxB && out.insideLocked && out.gainApplied < 0.72f) {
                brakedInB = true
            }
            x += out.dx
            y += out.dy
            if (y > 195f * density) break
        }
        assertTrue("Two-frame turn must release button A while still inside", releasedInA)
        assertFalse("Button A must not re-lock after two-frame turn escape", relockedInA)
        assertTrue("Continuing into button B after turn escape must lock and brake", brakedInB)

        // 2. Brief high-speed pulse drops lock while inside A; subsequent 50-deg turn inside A must latch escape without re-lock.
        val postClear = TargetIntentPredictor()
        var px = 118f * density
        var py = 122f * density
        for (i in 0 until 8) {
            postClear.step(px, py, 40f * dt * density, 0f, 40f, 0f, dt, density, snap, out = out)
            px += out.dx
        }
        assertEquals("Precondition: must lock inside A before transient high-speed frame", idxA, out.lockedIndex)
        postClear.step(px, py, 320f * dt * density, 0f, 320f, 0f, dt, density, snap, out = out)
        assertEquals("High-speed frame must temporarily clear lock", -1, out.lockedIndex)
        val dx50 = kotlin.math.cos(Math.toRadians(50.0)).toFloat()
        val dy50 = kotlin.math.sin(Math.toRadians(50.0)).toFloat()
        var exitSteps = 0
        while (snap.containsPoint(idxA, px, py) && exitSteps++ < 60) {
            val stepPx = 75f * dt * density
            postClear.step(px, py, dx50 * stepPx, dy50 * stepPx, dx50 * 75f, dy50 * 75f, dt, density, snap, out = out)
            assertEquals("Post-clear 50-deg turn inside A must not re-lock A (step=$exitSteps)", -1, out.lockedIndex)
            assertEquals("Post-clear 50-deg turn inside A must pass freely", 1f, out.gainApplied, 0.0001f)
            px += out.dx
            py += out.dy
        }
        assertFalse("Cursor must exit A after post-clear turn", snap.containsPoint(idxA, px, py))

        // 3. Slow two-frame micro-adjustment (30dp/s) and tremor-present 50-deg wobble (60dp/s, tremor=0.32) stay locked.
        for ((speed, tremor, label) in listOf(Triple(30f, 0f, "slow"), Triple(60f, 0.32f, "tremor"))) {
            val hold = TargetIntentPredictor()
            for (i in 0 until 8) {
                hold.step(120f * density, 122f * density, 30f * dt * density, 0f, 30f, 0f, dt, density, snap, tremorConfidence = tremor, out = out)
            }
            assertEquals("Precondition ($label): must lock inside A", idxA, out.lockedIndex)
            val ang = Math.toRadians(50.0)
            val dxu = kotlin.math.cos(ang).toFloat()
            val dyu = kotlin.math.sin(ang).toFloat()
            val stepPx = speed * dt * density
            hold.step(122f * density, 122f * density, dxu * stepPx, dyu * stepPx, dxu * speed, dyu * speed, dt, density, snap, tremorConfidence = tremor, out = out)
            assertEquals("Control ($label) must keep button A locked", idxA, out.lockedIndex)
            assertTrue("Control ($label) must preserve braking, gain=${out.gainApplied}", out.gainApplied < 0.72f)
        }
    }

    @Test
    fun multiFrameTurnAndSpeedPulsePreserveEscapeUntilExitAndUnclippedNestedChordWorks() {
        val dt = 1f / 120f
        val out = TargetStepResult()
        val boxSnap = buildSnapshot(floatArrayOf(100f, 100f, 144f, 144f))

        // 1. 45-deg then 90-deg two-frame turn followed by continuous 80dp/s inside the same rect must stay escaped,
        //    and re-entering after exiting must engage normally again.
        val turn90 = TargetIntentPredictor()
        var x = 114f * density
        var y = 114f * density
        for (i in 0 until 8) {
            turn90.step(x, y, 50f * dt * density, 0f, 50f, 0f, dt, density, boxSnap, out = out)
            x += out.dx
            y += out.dy
        }
        assertEquals("Precondition: must lock inside button before 45->90 turn", 0, out.lockedIndex)
        val c45 = kotlin.math.cos(Math.toRadians(45.0)).toFloat()
        val s45 = kotlin.math.sin(Math.toRadians(45.0)).toFloat()
        var steps = 0
        while (boxSnap.containsPoint(0, x, y) && steps++ < 90) {
            val (dxu, dyu) = if (steps == 1) c45 to s45 else 0f to 1f
            val stepPx = 80f * dt * density
            turn90.step(x, y, dxu * stepPx, dyu * stepPx, dxu * 80f, dyu * 80f, dt, density, boxSnap, out = out)
            assertEquals("45->90 turn must stay unlocked inside button (step=$steps)", -1, out.lockedIndex)
            assertEquals("45->90 turn must stay unbraked inside button (step=$steps)", 1f, out.gainApplied, 0.0001f)
            assertEquals(0f, turn90.terminalLockBoost, 0.0001f)
            x += out.dx
            y += out.dy
        }
        assertTrue("Cursor must exit bottom edge after 45->90 turn (y=${y / density})", y > 144f * density)
        // Re-entering upward from outside must lock and brake again.
        var reenterMinGain = 1f
        for (i in 0 until 20) {
            val stepPx = -45f * dt * density
            turn90.step(x, y, 0f, stepPx, 0f, -45f, dt, density, boxSnap, out = out)
            if (out.lockedIndex == 0 && out.insideLocked) reenterMinGain = minOf(reenterMinGain, out.gainApplied)
            y += out.dy
        }
        assertTrue("Re-entering button after exiting must brake normally, minGain=$reenterMinGain", reenterMinGain < 0.72f)

        // 2. Escape at 45 deg, brief high-speed pulse while still inside, then slow to 75dp/s along escape must not re-lock;
        //    reversing back inside the rect must release escape and re-engage braking.
        val pulse = TargetIntentPredictor()
        var px = 112f * density
        var py = 112f * density
        for (i in 0 until 8) {
            pulse.step(px, py, 45f * dt * density, 0f, 45f, 0f, dt, density, boxSnap, out = out)
            px += out.dx
            py += out.dy
        }
        assertEquals("Precondition: must lock before pulse escape", 0, out.lockedIndex)
        var pSteps = 0
        while (boxSnap.containsPoint(0, px, py) && pSteps++ < 90) {
            val speed = if (pSteps in 2..3) 320f else 75f
            val stepPx = speed * dt * density
            pulse.step(px, py, c45 * stepPx, s45 * stepPx, c45 * speed, s45 * speed, dt, density, boxSnap, out = out)
            assertEquals("Escape must survive high-speed pulse (step=$pSteps, speed=$speed)", -1, out.lockedIndex)
            assertEquals("Escape must stay unbraked after pulse (step=$pSteps)", 1f, out.gainApplied, 0.0001f)
            assertEquals(0f, pulse.terminalLockBoost, 0.0001f)
            px += out.dx
            py += out.dy
        }
        assertFalse("Cursor must exit rect after post-pulse escape", boxSnap.containsPoint(0, px, py))

        val reaim = TargetIntentPredictor()
        var rx = 122f * density
        var ry = 122f * density
        for (i in 0 until 8) {
            reaim.step(rx, ry, 45f * dt * density, 0f, 45f, 0f, dt, density, boxSnap, out = out)
            rx += out.dx
            ry += out.dy
        }
        reaim.step(rx, ry, c45 * 75f * dt * density, s45 * 75f * dt * density, c45 * 75f, s45 * 75f, dt, density, boxSnap, out = out)
        assertEquals(-1, out.lockedIndex)
        var reaimMinGain = 1f
        for (i in 0 until 15) {
            val stepPx = 45f * dt * density
            reaim.step(rx, ry, -c45 * stepPx, -s45 * stepPx, -c45 * 45f, -s45 * 45f, dt, density, boxSnap, out = out)
            if (out.lockedIndex == 0 && out.insideLocked) reaimMinGain = minOf(reaimMinGain, out.gainApplied)
            rx += out.dx
            ry += out.dy
        }
        assertTrue("Reversing back inside button must clear turn-escape and brake, minGain=$reaimMinGain", reaimMinGain < 0.72f)

        // 3. Downstream child entering only 2dp inside directRayLenPx (55.5dp at 100dp/s) must still use unclipped chord
        //    so the front sibling is bypassed instead of misclassified as a corner graze.
        val chordSnap = buildSnapshot(
            floatArrayOf(10f, 100f, 200f, 200f), // enclosing card
            floatArrayOf(40f, 136f, 68f, 164f), // front sibling 28x28dp
            floatArrayOf(99.5f, 134f, 131.5f, 166f), // rear child entering 53.5dp ahead of x=46 (2dp inside directRay=55.5dp)
        )
        val sibIdx = (0 until chordSnap.count).first { abs(chordSnap.left[it] - 40f * density) < 0.5f }
        val childIdx = (0 until chordSnap.count).first { abs(chordSnap.left[it] - 99.5f * density) < 0.5f }
        val pass = TargetIntentPredictor()
        var cx = 46f * density
        val cy = 150f * density
        var minSibGain = 1f
        var minChildGain = 1f
        var cSteps = 0
        while (cx < 115f * density && cSteps++ < 150) {
            val stepPx = 100f * dt * density
            pass.step(cx, cy, stepPx, 0f, 100f, 0f, dt, density, chordSnap, out = out)
            if (out.lockedIndex == sibIdx) minSibGain = minOf(minSibGain, out.gainApplied)
            if (out.lockedIndex == childIdx && out.insideLocked) minChildGain = minOf(minChildGain, out.gainApplied)
            cx += out.dx
        }
        assertTrue("Front sibling must bypass when downstream child barely enters directRay, minSibGain=$minSibGain", minSibGain > 0.96f)
        assertTrue("Cursor must reach downstream child (x=${cx / density})", chordSnap.containsPoint(childIdx, cx, cy))
        for (i in 0 until 20) {
            pass.step(cx, cy, 45f * dt * density, 0f, 45f, 0f, dt, density, chordSnap, out = out)
            if (out.lockedIndex == childIdx && out.insideLocked) minChildGain = minOf(minChildGain, out.gainApplied)
            cx += out.dx
        }
        assertTrue("Slowing inside downstream child must brake firmly, minChildGain=$minChildGain", minChildGain < 0.72f)
    }

    @Test
    fun noisyGapAndEdgeGrazeStayFreeWhilePairedSlightMissesStillLockAndBrake() {
        val out = TargetStepResult()
        val jitterFactors = floatArrayOf(0.78f, 1.19f, 0.84f, 1.22f, 0.93f, 1.11f, 0.81f, 1.15f)
        val wobbleFreqHz = 12.0

        // 1. Symmetric 8dp gap pass with ±6 deg 12Hz wobble and ±22% dt jitter across refresh rates & densities.
        for (d in listOf(1f, 2f, 3.5f)) {
            val gapSnap = TargetRectSnapshot().apply {
                beginBuild()
                val areaPx = 400f * 800f * d * d
                addRect(200f * d, 160f * d, 232f * d, 192f * d, d, areaPx)
                addRect(200f * d, 200f * d, 232f * d, 232f * d, d, areaPx)
                finishBuild()
            }
            for (fps in listOf(60, 90, 120, 240)) {
                val p = TargetIntentPredictor()
                val dtBase = 1f / fps
                var x = 162f * d
                var y = 196f * d
                var rawY = 196f * d
                var tSec = 0.0
                var i = 0
                while (x <= 240f * d && i < fps * 2) {
                    val dt = (dtBase * jitterFactors[i % jitterFactors.size]).coerceIn(0.0015f, 0.10f)
                    val ang = Math.toRadians(6.0 * kotlin.math.sin(2.0 * Math.PI * wobbleFreqHz * tSec))
                    val dxu = kotlin.math.cos(ang).toFloat()
                    val dyu = kotlin.math.sin(ang).toFloat()
                    val stepPx = 80f * dt * d
                    rawY += dyu * stepPx
                    p.step(x, y, dxu * stepPx, dyu * stepPx, dxu * 80f, dyu * 80f, dt, d, gapSnap, out = out)
                    assertEquals(
                        "Noisy 8dp gap pass (${fps}Hz d=$d i=$i x=${x / d} y=${y / d} rawY=${rawY / d} conf=${out.confidence} gain=${out.gainApplied}) must not lock",
                        -1,
                        out.lockedIndex,
                    )
                    assertEquals("Noisy 8dp gap pass (${fps}Hz d=$d i=$i) must keep gain 1.0", 1f, out.gainApplied, 0.0001f)
                    x += out.dx
                    y += out.dy
                    tSec += dt
                    i++
                }
                val latDriftDp = abs(y - rawY) / d
                assertTrue("Noisy 8dp gap pass (${fps}Hz d=$d) must have negligible drift, got ${latDriftDp}dp", latDriftDp < 0.25f)
            }
        }

        // 2. Parallel 6.0dp edge graze with ±6 deg 12Hz wobble and ±22% dt jitter stays free at 0 deg and 45 deg.
        val singleSnap = buildSnapshot(floatArrayOf(200f, 200f, 232f, 232f))
        val dt120 = 1f / 120f
        for (fps in listOf(60, 90, 120, 240)) {
            val p = TargetIntentPredictor()
            val dtBase = 1f / fps
            var x = 165f * density
            var y = 194f * density
            var rawY = 194f * density
            var tSec = 0.0
            var i = 0
            while (x <= 238f * density && i < fps * 2) {
                val dt = (dtBase * jitterFactors[i % jitterFactors.size]).coerceIn(0.0015f, 0.10f)
                val ang = Math.toRadians(6.0 * kotlin.math.sin(2.0 * Math.PI * wobbleFreqHz * tSec))
                val dxu = kotlin.math.cos(ang).toFloat()
                val dyu = kotlin.math.sin(ang).toFloat()
                val stepPx = 75f * dt * density
                rawY += dyu * stepPx
                p.step(x, y, dxu * stepPx, dyu * stepPx, dxu * 75f, dyu * 75f, dt, density, singleSnap, out = out)
                assertEquals("Noisy 6dp edge graze (${fps}Hz i=$i) must not lock", -1, out.lockedIndex)
                assertEquals("Noisy 6dp edge graze (${fps}Hz i=$i) must stay unbraked", 1f, out.gainApplied, 0.0001f)
                x += out.dx
                y += out.dy
                tSec += dt
                i++
            }
            assertTrue("Noisy 6dp edge graze (${fps}Hz) must not drift laterally", abs(y - rawY) / density < 0.25f)
        }

        // 45-deg diagonal parallel graze 6.0dp outside top-right corner (232, 200) with ±6 deg 12Hz wobble.
        run {
            val p = TargetIntentPredictor()
            val invSqrt2 = (1.0 / kotlin.math.sqrt(2.0)).toFloat()
            val missDp = 6.0f
            val baseStartX = 232f + missDp * invSqrt2 - 35f * invSqrt2
            val baseStartY = 200f - missDp * invSqrt2 - 35f * invSqrt2
            var x = baseStartX * density
            var y = baseStartY * density
            var tSec = 0.0
            for (i in 0 until 120) {
                val dt = (dt120 * jitterFactors[i % jitterFactors.size]).coerceIn(0.0015f, 0.10f)
                val ang = Math.toRadians(45.0 + 6.0 * kotlin.math.sin(2.0 * Math.PI * wobbleFreqHz * tSec))
                val dxu = kotlin.math.cos(ang).toFloat()
                val dyu = kotlin.math.sin(ang).toFloat()
                val stepPx = 75f * dt * density
                p.step(x, y, dxu * stepPx, dyu * stepPx, dxu * 75f, dyu * 75f, dt, density, singleSnap, out = out)
                assertEquals("Diagonal noisy 6dp graze (i=$i) must not lock", -1, out.lockedIndex)
                assertEquals("Diagonal noisy 6dp graze (i=$i) must stay unbraked", 1f, out.gainApplied, 0.0001f)
                x += out.dx
                y += out.dy
                tSec += dt
            }
        }

        // 3. Brief 2-frame +14 deg noise blip at 105dp/s while 6.2dp above edge clips the raw/fast ray shallowly
        //    but must not trigger a false lock or pull into the button.
        run {
            val p = TargetIntentPredictor()
            var x = 160f * density
            var y = 193.8f * density
            var rawY = y
            val c14 = kotlin.math.cos(Math.toRadians(14.0)).toFloat()
            val s14 = kotlin.math.sin(Math.toRadians(14.0)).toFloat()
            for (i in 0 until 40) {
                val (dxu, dyu) = if (i in 8..9) c14 to s14 else 1f to 0f
                val stepPx = 105f * dt120 * density
                rawY += dyu * stepPx
                p.step(x, y, dxu * stepPx, dyu * stepPx, dxu * 105f, dyu * 105f, dt120, density, singleSnap, out = out)
                assertEquals("Shallow 2-frame noise corner graze (i=$i) must not lock", -1, out.lockedIndex)
                assertEquals("Shallow 2-frame noise corner graze (i=$i) must stay unbraked", 1f, out.gainApplied, 0.0001f)
                x += out.dx
                y += out.dy
            }
            assertTrue("Shallow blip graze must not introduce lateral pull", abs(y - rawY) / density < 0.25f)
        }

        // 4. Paired positive controls under the exact same ±6 deg 12Hz wobble and ±22% dt jitter:
        //    (a) 4dp slight-miss on standalone 32x32dp target must enter and brake.
        for (fps in listOf(60, 90, 120, 240)) {
            val p = TargetIntentPredictor()
            val dtBase = 1f / fps
            var x = 170f * density
            var y = 196f * density
            var entered = false
            var minGainInside = 1f
            var tSec = 0.0
            var i = 0
            while (tSec < 0.62 && i < fps * 2) {
                val dt = (dtBase * jitterFactors[i % jitterFactors.size]).coerceIn(0.0015f, 0.10f)
                val ang = Math.toRadians(6.0 * kotlin.math.sin(2.0 * Math.PI * wobbleFreqHz * tSec))
                val dxu = kotlin.math.cos(ang).toFloat()
                val dyu = kotlin.math.sin(ang).toFloat()
                val stepPx = 80f * dt * density
                p.step(x, y, dxu * stepPx, dyu * stepPx, dxu * 80f, dyu * 80f, dt, density, singleSnap, out = out)
                x += out.dx
                y += out.dy
                if (singleSnap.containsPoint(0, x, y)) entered = true
                if (out.insideLocked) minGainInside = minOf(minGainInside, out.gainApplied)
                tSec += dt
                i++
            }
            assertTrue("Noisy 4dp slight-miss (${fps}Hz) must still enter target (y=${y / density})", entered)
            assertTrue("Noisy 4dp slight-miss (${fps}Hz) must still brake inside target, minGain=$minGainInside", minGainInside < 0.72f)
        }

        //    (b) Neighbor competition (8dp gap, 2.5dp miss from intended B and 5.5dp from neighbor A) with wobble.
        run {
            val nbrSnap = buildSnapshot(
                floatArrayOf(200f, 160f, 232f, 192f), // neighbor A
                floatArrayOf(200f, 200f, 232f, 232f), // intended B
            )
            val idxA = (0 until nbrSnap.count).first { abs(nbrSnap.top[it] - 160f * density) < 0.5f }
            val idxB = (0 until nbrSnap.count).first { abs(nbrSnap.top[it] - 200f * density) < 0.5f }
            val p = TargetIntentPredictor()
            var x = 170f * density
            var y = 197.5f * density
            var enteredB = false
            var minGainInB = 1f
            var tSec = 0.0
            for (i in 0 until 75) {
                val dt = (dt120 * jitterFactors[i % jitterFactors.size]).coerceIn(0.0015f, 0.10f)
                val ang = Math.toRadians(6.0 * kotlin.math.sin(2.0 * Math.PI * wobbleFreqHz * tSec))
                val dxu = kotlin.math.cos(ang).toFloat()
                val dyu = kotlin.math.sin(ang).toFloat()
                val stepPx = 80f * dt * density
                p.step(x, y, dxu * stepPx, dyu * stepPx, dxu * 80f, dyu * 80f, dt, density, nbrSnap, out = out)
                assertTrue("Noisy 2.5dp neighbor-miss (i=$i) must not lock wrong neighbor A", out.lockedIndex != idxA)
                x += out.dx
                y += out.dy
                if (nbrSnap.containsPoint(idxB, x, y)) enteredB = true
                if (out.lockedIndex == idxB && out.insideLocked) minGainInB = minOf(minGainInB, out.gainApplied)
                tSec += dt
            }
            assertTrue("Noisy 2.5dp neighbor-miss must enter intended B (y=${y / density})", enteredB)
            assertTrue("Noisy 2.5dp neighbor-miss must brake inside B, minGain=$minGainInB", minGainInB < 0.72f)
        }
    }

    @Test
    fun slightPullReleasesOnAwayDriftAndInvalidationClearsRawSteerReference() {
        val snap = buildSnapshot(floatArrayOf(200f, 200f, 232f, 232f))
        val dt = 1f / 120f
        val out = TargetStepResult()

        // 1. After slight-miss lock pulls cursor closer, drifting upward away from the edge must release without entering.
        val p = TargetIntentPredictor()
        var x = 165f * density
        var y = 196f * density
        for (i in 0 until 28) {
            val stepPx = 80f * dt * density
            p.step(x, y, stepPx, 0f, 80f, 0f, dt, density, snap, out = out)
            x += out.dx
            y += out.dy
        }
        assertTrue("Precondition: slight-miss lock must have pulled cursor closer (y=${y / density})", y > 196.5f * density)

        val cUp = kotlin.math.cos(Math.toRadians(-10.0)).toFloat()
        val sUp = kotlin.math.sin(Math.toRadians(-10.0)).toFloat()
        var entered = false
        val trace = StringBuilder()
        for (i in 0 until 16) {
            val stepPx = 80f * dt * density
            p.step(x, y, cUp * stepPx, sUp * stepPx, cUp * 80f, sUp * 80f, dt, density, snap, out = out)
            x += out.dx
            y += out.dy
            if (snap.containsPoint(0, x, y)) entered = true
            trace.append("[$i:l=${out.lockedIndex},y=${"%.2f".format(y / density)},g=${"%.2f".format(out.gainApplied)}]")
        }
        assertFalse("Drifting away after slight pull must not drag cursor into button", entered)
        assertEquals(
            "Drifting away after slight pull must release lock (x=${x / density} y=${y / density} conf=${out.confidence} gain=${out.gainApplied} trace=$trace)",
            -1,
            out.lockedIndex,
        )
        assertEquals("Drifting away after slight pull must leave gain at 1.0", 1f, out.gainApplied, 0.0001f)

        // 2. Reset/invalidation clears accumulated raw lateral offset so subsequent episodes match a fresh predictor.
        fun runFreshMiss(predictor: TargetIntentPredictor): Pair<Float, Float> {
            val stepOut = TargetStepResult()
            var rx = 170f * density
            var ry = 196f * density
            var minG = 1f
            for (i in 0 until 70) {
                val stepPx = 80f * dt * density
                predictor.step(rx, ry, stepPx, 0f, 80f, 0f, dt, density, snap, out = stepOut)
                rx += stepOut.dx
                ry += stepOut.dy
                if (stepOut.insideLocked) minG = minOf(minG, stepOut.gainApplied)
            }
            return (ry / density) to minG
        }

        val (refY, refMinG) = runFreshMiss(TargetIntentPredictor())
        val reused = TargetIntentPredictor()
        var sx = 165f * density
        var sy = 196f * density
        for (i in 0 until 28) {
            reused.step(sx, sy, 80f * dt * density, 0f, 80f, 0f, dt, density, snap, out = out)
            sx += out.dx
            sy += out.dy
        }
        assertTrue("Precondition: reused predictor must accumulate lateral pull before reset", sy > 196.5f * density)
        reused.onTargetsInvalidated()
        val (invY, invMinG) = runFreshMiss(reused)
        assertEquals("onTargetsInvalidated must clear raw steer reference", refY, invY, 0.001f)
        assertEquals("onTargetsInvalidated must match fresh minGain", refMinG, invMinG, 0.001f)

        reused.onStrokeEnd()
        reused.onStrokeStart()
        val (strokeY, strokeMinG) = runFreshMiss(reused)
        assertEquals("onStrokeStart/End must clear raw steer reference", refY, strokeY, 0.001f)
        assertEquals("onStrokeStart/End must match fresh minGain", refMinG, strokeMinG, 0.001f)
    }

    @Test
    fun steerVetoAllowsReapproachToSameTargetAndSwitchingToNeighbor() {
        val dt = 1f / 120f
        val out = TargetStepResult()
        val cUp = kotlin.math.cos(Math.toRadians(-10.0)).toFloat()
        val sUp = kotlin.math.sin(Math.toRadians(-10.0)).toFloat()

        fun pullAndDrift(
            snap: TargetRectSnapshot,
            startYDp: Float,
            expectedLockAfterDrift: Int,
        ): Pair<TargetIntentPredictor, Pair<Float, Float>> {
            val p = TargetIntentPredictor()
            var x = 165f * density
            var y = startYDp * density
            for (i in 0 until 28) {
                p.step(x, y, 80f * dt * density, 0f, 80f, 0f, dt, density, snap, out = out)
                x += out.dx
                y += out.dy
            }
            assertTrue("Precondition: slight pull must shift toward lower target (y=${y / density})", y > (startYDp + 0.5f) * density)
            for (i in 0 until 16) {
                val stepPx = 80f * dt * density
                p.step(x, y, cUp * stepPx, sUp * stepPx, cUp * 80f, sUp * 80f, dt, density, snap, out = out)
                x += out.dx
                y += out.dy
            }
            assertEquals("Precondition: away drift lock mismatch", expectedLockAfterDrift, out.lockedIndex)
            return p to (x to y)
        }

        // 1. Re-approaching the same vetoed target must promptly clear the veto, re-lock, and brake inside.
        val singleSnap = buildSnapshot(floatArrayOf(200f, 200f, 232f, 232f))
        val (sameP, samePos) = pullAndDrift(singleSnap, 196f, expectedLockAfterDrift = -1)
        var sx = samePos.first
        var sy = samePos.second
        val dxDown = kotlin.math.cos(Math.toRadians(40.0)).toFloat()
        val dyDown = kotlin.math.sin(Math.toRadians(40.0)).toFloat()
        var enteredSame = false
        var minSameGain = 1f
        for (i in 0 until 55) {
            val stepPx = 55f * dt * density
            sameP.step(sx, sy, dxDown * stepPx, dyDown * stepPx, dxDown * 55f, dyDown * 55f, dt, density, singleSnap, out = out)
            sx += out.dx
            sy += out.dy
            if (singleSnap.containsPoint(0, sx, sy)) enteredSame = true
            if (out.lockedIndex == 0 && out.insideLocked) minSameGain = minOf(minSameGain, out.gainApplied)
        }
        assertTrue("Re-approaching vetoed target must enter (x=${sx / density}, y=${sy / density})", enteredSame)
        assertTrue("Re-approaching vetoed target must brake inside, minGain=$minSameGain", minSameGain < 0.72f)

        // 2. Veto on lower target B must not freeze switching onto upper neighbor A.
        val nbrSnap = buildSnapshot(
            floatArrayOf(200f, 160f, 232f, 192f),
            floatArrayOf(200f, 200f, 232f, 232f),
        )
        val idxA = (0 until nbrSnap.count).first { abs(nbrSnap.top[it] - 160f * density) < 0.5f }
        val (nbrP, nbrPos) = pullAndDrift(nbrSnap, 197.5f, expectedLockAfterDrift = idxA)
        var nx = nbrPos.first
        var ny = nbrPos.second
        val tx = 216f * density - nx
        val ty = 176f * density - ny
        val tMag = hypot(tx, ty).coerceAtLeast(1f)
        val ux = tx / tMag
        val uy = ty / tMag
        var enteredA = false
        var minGainA = 1f
        for (i in 0 until 75) {
            val stepPx = 55f * dt * density
            nbrP.step(nx, ny, ux * stepPx, uy * stepPx, ux * 55f, uy * 55f, dt, density, nbrSnap, out = out)
            nx += out.dx
            ny += out.dy
            if (nbrSnap.containsPoint(idxA, nx, ny)) enteredA = true
            if (out.lockedIndex == idxA && out.insideLocked) minGainA = minOf(minGainA, out.gainApplied)
        }
        assertTrue("Veto on B must not block entering upper neighbor A (x=${nx / density}, y=${ny / density})", enteredA)
        assertTrue("Switching to upper neighbor A must lock and brake inside, minGain=$minGainA", minGainA < 0.72f)
    }

    @Test
    fun sharpTurnInsideUnlockedTargetAfterHighSpeedEntryPreventsRelockAndAllowsSwitch() {
        val snap = buildSnapshot(
            floatArrayOf(100f, 100f, 136f, 136f),
            floatArrayOf(100f, 48f, 136f, 84f),
        )
        val idxA = (0 until snap.count).first { abs(snap.top[it] - 100f * density) < 0.5f }
        val idxB = (0 until snap.count).first { abs(snap.top[it] - 48f * density) < 0.5f }
        val dt = 1f / 120f
        val out = TargetStepResult()
        val predictor = TargetIntentPredictor()
        var x = 68f * density
        val yStart = 118f * density
        var y = yStart
        while (x < 118f * density) {
            val stepPx = 300f * dt * density
            predictor.step(x, y, stepPx, 0f, 300f, 0f, dt, density, snap, out = out)
            assertEquals("High-speed entry must stay unlocked", -1, out.lockedIndex)
            x += out.dx
            y += out.dy
        }
        assertTrue("Precondition: turn must start inside A (x=${x / density})", snap.containsPoint(idxA, x, y))
        var minGainB = 1f
        for (i in 0 until 180) {
            val speed = if (y > 84f * density) 85f else 50f
            val stepPx = -speed * dt * density
            predictor.step(x, y, 0f, stepPx, 0f, -speed, dt, density, snap, out = out)
            if (snap.containsPoint(idxA, x, y)) {
                assertTrue("Must not re-lock A while turning out", out.lockedIndex != idxA)
                if (out.lockedIndex == -1) assertEquals("Must not brake A while turning out", 1f, out.gainApplied, 0.0001f)
            }
            if (out.lockedIndex == idxB && out.insideLocked) minGainB = minOf(minGainB, out.gainApplied)
            x += out.dx
            y += out.dy
            if (y < 66f * density) break
        }
        assertTrue("Switching up into B must lock and brake, minGainB=$minGainB", minGainB < 0.72f)
    }

    @Test
    fun outsideEntranceTurnBeforeTargetDoesNotRelockClippedCorner() {
        val snap = buildSnapshot(
            floatArrayOf(120f, 100f, 156f, 136f),
            floatArrayOf(136f, 44f, 172f, 80f),
        )
        val idxA = (0 until snap.count).first { abs(snap.top[it] - 100f * density) < 0.5f }
        val idxB = (0 until snap.count).first { abs(snap.top[it] - 44f * density) < 0.5f }
        val dt = 1f / 120f
        val out = TargetStepResult()
        val predictor = TargetIntentPredictor()
        var x = 80f * density
        var y = 114f * density
        while (x < 114.5f * density) {
            val stepPx = 100f * dt * density
            predictor.step(x, y, stepPx, 0f, 100f, 0f, dt, density, snap, out = out)
            x += out.dx
            y += out.dy
        }
        assertEquals("Precondition: approaching A just outside edge must lock A", idxA, out.lockedIndex)
        assertFalse("Precondition: turn must start outside A", snap.containsPoint(idxA, x, y))
        var clippedA = false
        var minGainB = 1f
        for (i in 0 until 180) {
            val speed = if (y > 80f * density) 80f else 50f
            val stepPx = speed * dt * density
            predictor.step(x, y, 0.6f * stepPx, -0.8f * stepPx, 0.6f * speed, -0.8f * speed, dt, density, snap, out = out)
            assertTrue("Outside-entrance turn must not re-lock A (step=$i)", out.lockedIndex != idxA)
            if (snap.containsPoint(idxA, x, y)) {
                clippedA = true
                if (out.lockedIndex == -1) assertEquals("Clipped corner of A must stay unbraked", 1f, out.gainApplied, 0.0001f)
            }
            if (out.lockedIndex == idxB && out.insideLocked) minGainB = minOf(minGainB, out.gainApplied)
            x += out.dx
            y += out.dy
            if (y < 62f * density) break
        }
        assertTrue("Precondition: diagonal turn must clip corner of A", clippedA)
        assertTrue("New target B after outside-entrance turn must lock and brake, minGainB=$minGainB", minGainB < 0.72f)
    }
}
