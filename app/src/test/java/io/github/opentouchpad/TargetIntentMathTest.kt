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
}
