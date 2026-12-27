package io.github.opentouchpad

import kotlin.math.hypot
import org.junit.Assert.*
import org.junit.Test

class PredictiveSnapTest {
    private val icon = SnapRect(100, 100, 132, 132)
    private val targets = buildSnapTargetSnapshot(listOf(icon), 1f, 400, 800)
    private val full = AssistSnapConfig.AUTOMATIC

    private fun MutableSnapAssistState.move(
        x: Float,
        y: Float,
        dx: Float,
        dy: Float = 0f,
        config: AssistSnapConfig = full,
        snapshot: SnapTargetSnapshot = targets,
        dragging: Boolean = false,
        allowCenter: Boolean = true,
    ) = adjustStep(
        x, y, dx, dy, hypot(dx, dy) / 0.016f, 1f, 0.016f, 1f, snapshot, dragging, config,
        vxDpPerSec = dx / 0.016f, vyDpPerSec = dy / 0.016f, allowCenter = allowCenter,
    )

    private val grid = buildSnapTargetSnapshot(
        (0..1).flatMap { col ->
            (-1..1).map { row ->
                SnapRect(100 + 36 * col, 100 + 36 * row, 132 + 36 * col, 132 + 36 * row)
            }
        }, 1f, 400, 800,
    )

    @Test
    fun automaticPolicyLimitsBrakingAndCenteringOnLargeOrUncertainTargets() {
        val small = targets.smallTargets.single()
        val card = small.copy(rect = SnapRect(0, 0, 160, 120))
        fun response(target: SnapTarget, stability: Float = 1f, speed: Float = 45f) =
            TargetStepResult().apply {
                updateSnapResponse(target, full.maxOuterRadiusDp, 1f, 0.85f, 1f, 1f, stability, speed)
            }
        val clear = response(small)
        assertEquals(1f, clear.centerFraction, 0.001f)
        val large = response(card)
        val uncertain = response(small, stability = 0.25f)
        for (weaker in listOf(large, uncertain)) {
            assertTrue(weaker.radiusDp < clear.radiusDp)
            assertTrue(weaker.centerFraction < clear.centerFraction)
            assertTrue(weaker.pullWeight < clear.pullWeight)
            assertTrue(weaker.brakeWeight < clear.brakeWeight)
        }
        val crossing = response(small, speed = 150f)
        assertTrue(crossing.centerSpeedDpPerSec < clear.centerSpeedDpPerSec)
        assertTrue(crossing.brakeWeight < clear.brakeWeight)
        assertTrue(uncertain.centerSpeedDpPerSec < clear.centerSpeedDpPerSec)
        clear.setPassthrough(0f, 0f)
        assertEquals(0f, clear.centerSpeedDpPerSec, 0f)
        assertEquals(0f, clear.centerFraction, 0f)
        assertEquals(0f, clear.brakeWeight, 0f)
    }

    @Test
    fun automaticAimingDoesNotDependOnHighlightAndNeverContinuesOnLift() {
        val visible = MutableSnapAssistState(predictIntent = true)
        val hidden = MutableSnapAssistState(predictIntent = true)
        val silent = full.copy(showHighlight = false)
        var x = 85f
        visible.beginTouch()
        hidden.beginTouch()
        repeat(12) {
            val guided = visible.move(x, 116f, 0.5f)
            assertEquals(guided, hidden.move(x, 116f, 0.5f, config = silent))
            assertNull(hidden.highlightedTarget)
            x += guided.first
        }
        assertEquals(icon, visible.highlightedTarget?.rect)
        assertEquals(116f, x, 2f)
        hidden.endTouch()
        assertNull(hidden.resolveReleaseSnapPoint(x, 116f, 1f, targets, silent))
    }

    @Test
    fun adaptiveResponseScalesWithConfidenceSpaceAndDensityIndependentDistance() {
        val result = TargetStepResult()
        val isolated = targets.smallTargets.single()
        val crowded = grid.smallTargets.single { it.rect == icon }
        result.updateSnapResponse(isolated, 12f, 1f, 0.48f, 1f, 1f)
        assertTrue(result.radiusDp in 1f..10f)
        val weakPull = result.pullWeight
        result.updateSnapResponse(isolated, 12f, 1f, 0.8f, 1f, 1f)
        assertEquals(21f, result.radiusDp, 0.001f)
        assertTrue(result.pullWeight > weakPull)
        result.updateSnapResponse(isolated, 24f, 1f, 0.8f, 1f, 1f)
        assertEquals(24f, result.radiusDp, 0.001f)
        result.updateSnapResponse(crowded, 12f, 1f, 0.8f, 1f, 1f)
        assertTrue(result.radiusDp < 12f && result.pullWeight < 1f)
        val radius = result.radiusDp
        val scaled = crowded.copy(nearestGapPx = crowded.nearestGapPx * 3f)
        result.updateSnapResponse(scaled, 12f, 3f, 0.8f, 1f, 1f)
        assertEquals(radius, result.radiusDp, 0.001f)
        result.setPassthrough(1f, 0f)
        assertEquals(0f, result.radiusDp, 0f)
        assertEquals(0f, result.pullWeight, 0f)
    }

    @Test
    fun steadyApproachExtendsReachWithoutExtendingTapRescueOrPullingOnExit() {
        val state = MutableSnapAssistState(predictIntent = true)
        state.beginTouch()
        // A single sample at 18 dp cannot trigger a 12 dp baseline.
        assertEquals(0.5f to 0f, state.move(82f, 116f, 0.5f))
        assertNull(state.lockedTarget)
        var x = 82.5f
        repeat(5) { x += state.move(x, 116f, 0.5f).first }
        assertEquals(icon, state.lockedTarget?.rect)
        assertTrue("Pull must start outside the baseline at x=$x", x > 85f)
        assertFalse(state.resolveClickPoint(84f, 116f, 1f, targets, full).wasEdgeSnapped)
        assertEquals(-1f to 0f, state.move(x, 116f, -1f))
        assertNull(state.lockedTarget)
        state.endTouch()
        assertNull(state.resolveReleaseSnapPoint(x, 116f, 1f, targets, full))

        val capped = AssistSnapConfig.fromSettings(100, 45, 24)
        state.beginTouch()
        repeat(8) { assertEquals(0.5f to 0f, state.move(70f + it * 0.5f, 116f, 0.5f, config = capped)) }
        assertNull(state.lockedTarget)
    }

    @Test
    fun identicalApproachEngagesLaterAndMoreGentlyInAGrid() {
        val open = MutableSnapAssistState(predictIntent = true)
        val dense = MutableSnapAssistState(predictIntent = true)
        open.beginTouch()
        dense.beginTouch()
        repeat(6) {
            val x = 82f + it * 0.5f
            open.move(x, 116f, 0.5f)
            assertEquals(0.5f to 0f, dense.move(x, 116f, 0.5f, snapshot = grid))
        }
        assertEquals(icon, open.lockedTarget?.rect)
        assertNull(dense.lockedTarget)

        open.beginTouch()
        dense.beginTouch()
        var a = 93f
        var b = 93f
        repeat(6) {
            a += open.move(a, 116f, 0.5f).first
            b += dense.move(b, 116f, 0.5f, snapshot = grid).first
        }
        assertEquals(icon, dense.lockedTarget?.rect)
        assertTrue("Center pull should be weaker in the grid ($b vs $a)", b > 96f && b < a)
    }

    @Test
    fun predictionSelectsTheFartherButtonAndCentersBeforeLift() {
        val behind = SnapRect(56, 100, 88, 132)
        val pair = buildSnapTargetSnapshot(listOf(behind, icon), 1f, 400, 800)
        val state = MutableSnapAssistState(predictIntent = true)
        state.beginTouch()
        var x = 90f
        assertEquals(behind, state.updateHover(x, 116f, 1f, pair, true, full).target?.rect)
        repeat(10) { frame ->
            val (dx, dy) = state.move(x, 116f, 0.5f, snapshot = pair)
            assertEquals(0f, dy, 0.0001f)
            x += dx
            if (frame == 2) {
                assertTrue(behind.distanceTo(x, 116f) < icon.distanceTo(x, 116f))
                assertEquals(icon, state.lockedTarget?.rect)
                assertEquals(icon, state.highlightedTarget?.rect)
                assertEquals(icon, state.updateHover(x, 116f, 1f, pair, true, full).target?.rect)
            }
        }
        assertEquals(icon, state.centeredTargetRect)
        assertEquals(116f, x, 1f)
        state.endTouch()
        assertNull(state.resolveReleaseSnapPoint(x, 116f, 1f, pair, full))
        state.beginTouch()
        // The cursor remains free to fine-tune the same target after capture.
        assertTrue(state.move(108f, 116f, 1f, snapshot = pair).first <= 1f)
        assertNull(state.resolveReleaseSnapPoint(109f, 116f, 1f, pair, full))
    }

    @Test
    fun interruptedMotionNeverSchedulesCenteringOnLift() {
        val state = MutableSnapAssistState(predictIntent = true)
        state.beginTouch()
        var x = 89f
        repeat(4) { x += state.move(x, 116f, 1f).first }
        assertTrue("Pull must begin while moving", x > 94f)
        assertTrue(x < icon.centerX)
        state.endTouch()
        assertNull(state.resolveReleaseSnapPoint(x, 116f, 1f, targets, full, idleMs = 500))
        assertNull(state.lockedTarget)
        state.beginTouch()
        repeat(12) { assertTrue(state.move(94f, 116f, 1f, allowCenter = false).first <= 1f) }
        assertNull(state.centeredTargetRect)
        assertEquals(0f to 0f, state.move(94f, 116f, 0f))
    }

    @Test
    fun subpixelApproachKeepsItsLockAcrossTheEdgeButReversalReleasesIt() {
        val state = MutableSnapAssistState(predictIntent = true)
        state.beginTouch()
        repeat(5) { state.move(97f + 0.5f * it, 116f, 0.5f, allowCenter = false) }
        for (x in listOf(99.9f, 99.98f, 100f)) {
            val step = state.move(x, 116f, 0.08f, allowCenter = false)
            assertEquals("Lost a straight approach at x=$x", icon, state.lockedTarget?.rect)
            assertTrue(step.first in 0f..0.0799f)
        }
        assertEquals(-0.08f to 0f, state.move(99.98f, 116f, -0.08f))
        assertNull(state.lockedTarget)
    }

    @Test
    fun liveCenteringRespectsStrengthAndInputRate() {
        fun approach(hz: Int, strength: Int): Float {
            val state = MutableSnapAssistState(predictIntent = true)
            val config = AssistSnapConfig.fromSettings(strength, 45)
            val dt = 1f / hz
            var x = 89f
            state.beginTouch()
            repeat((0.16f * hz).toInt()) {
                val (dx, _) = state.adjustStep(
                    x, 116f, 24f * dt, 0f, 24f, 1f, dt, 1f, targets, false, config,
                )
                x += dx
            }
            return x
        }
        val weak = approach(120, 20)
        val normal = approach(120, 60)
        assertTrue(weak > approach(120, 0) && weak < normal && normal < 115f)
        for (hz in listOf(60, 120, 240)) {
            assertEquals("Sample rate $hz", 116f, approach(hz, 100), 1f)
        }
    }

    @Test
    fun movingAwayOrTurningCancelsBrakingAndReleaseButKeepsClickRescue() {
        val state = MutableSnapAssistState(predictIntent = true)
        state.beginTouch()
        repeat(6) { state.move(90f + it, 116f, 1f) }
        assertEquals(icon, state.lockedTarget?.rect)
        assertEquals(-1f to 0f, state.move(96f, 116f, -1f))
        assertNull(state.lockedTarget)
        assertNull(state.resolveReleaseSnapPoint(95f, 116f, 1f, targets, full, idleMs = 250))
        assertTrue(state.resolveClickPoint(95f, 116f, 1f, targets, full).wasEdgeSnapped)
        assertEquals(0f to 1f, state.move(95f, 116f, 0f, 1f))
        assertEquals(14f to 0f, state.move(116f, 116f, 14f))
        assertEquals(0f, state.targetLockBoost, 0f)
        assertNull(state.resolveReleaseSnapPoint(130f, 116f, 1f, targets, full))

        val omni = MutableSnapAssistState(predictIntent = false)
        assertTrue(omni.move(96f, 116f, -1f).first > -1f)
        assertEquals(116f to 116f, omni.resolveReleaseSnapPoint(95f, 116f, 1f, targets, full))
    }

    @Test
    fun slidersLimitOneMotionCorrectionAndHighlightIsIndependent() {
        val state = MutableSnapAssistState(predictIntent = true)
        val highlightOnly = AssistSnapConfig.fromSettings(0, 0, 0)
        assertEquals(1f to 0f, state.move(110f, 116f, 1f, config = highlightOnly))
        assertEquals(icon, state.highlightedTarget?.rect)
        assertNull(state.resolveReleaseSnapPoint(111f, 116f, 1f, targets, highlightOnly))
        val brakeOnly = AssistSnapConfig.fromSettings(0, 45, 0, showHighlight = false)
        val slowed = state.move(116f, 116f, 1f, config = brakeOnly)
        assertTrue(slowed.first in 0.55f..0.99f)
        assertTrue(state.targetLockBoost > 0.1f)
        assertNull(state.highlightedTarget)
        state.invalidatePrediction()
        assertEquals(0f, state.targetLockBoost, 0f)
        assertNull(state.resolveReleaseSnapPoint(108f, 116f, 1f, targets, full))
        assertEquals(1f to 0f, state.move(116f, 116f, 1f, dragging = true))
        assertEquals(0f, state.targetLockBoost, 0f)

        val noExterior = AssistSnapConfig.fromSettings(100, 80, 0)
        repeat(6) { assertEquals(1f to 0f, state.move(90f + it, 102f, 1f, config = noExterior)) }
        assertNull(state.resolveReleaseSnapPoint(96f, 102f, 1f, targets, noExterior))
        assertFalse(state.resolveClickPoint(96f, 102f, 1f, targets, noExterior).wasEdgeSnapped)
    }

    @Test
    fun centerPullCannotUndoBrakingAndBriefTremorReversalsHoldWithoutDrift() {
        val state = MutableSnapAssistState(predictIntent = true)
        val (dx, dy) = state.move(102f, 106f, 1f, config = AssistSnapConfig.DEFAULT)
        assertTrue(dx > 0f && dy > 0f)
        assertTrue(hypot(dx, dy) <= state.currentGain + 0.0001f)
        assertTrue(state.currentGain < 1f)
        val pause = SnapMotion(vxDpPerSec = 0f, vyDpPerSec = 0f, dtSec = 0.016f, tremorConfidence = 0.8f)
        repeat(2) { frame ->
            assertEquals(0f to 0f, state.adjustMotion(103f, 106f, 0f, 0f, pause, 1f, targets, full))
            assertEquals(frame == 0, state.targetLockBoost > 0f)
        }
        state.endTouch()
        assertEquals(0f, state.targetLockBoost, 0f)
    }

    @Test
    fun previewSteerStaysBoundedAndDoesNotCrossNarrowGaps() {
        val state = MutableSnapAssistState(predictIntent = true)
        var lateral = 0f
        repeat(8) {
            val (dx, dy) = state.move(89f + it, 102f, 1f, allowCenter = false)
            assertTrue(dx > 0f && hypot(dx, dy) <= 1.0001f)
            lateral += dy
        }
        assertTrue("Approach near the top edge should steer inwards", lateral > 0.1f)
        val adjacent = buildSnapTargetSnapshot(listOf(icon, SnapRect(100, 140, 132, 172)), 1f, 400, 800)
        state.beginTouch()
        repeat(24) { assertEquals(1f to 0f, state.move(94f + it, 136f, 1f, snapshot = adjacent)) }
        assertNull(state.resolveReleaseSnapPoint(118f, 136f, 1f, adjacent, full))
        assertFalse(state.resolveClickPoint(118f, 136f, 1f, adjacent, full).wasEdgeSnapped)
    }

    @Test
    fun windowOcclusionAndPanelExclusionsApplyToPredictionAndHighlightTogether() {
        val popup = SnapRect(240, 100, 276, 136)
        val panel = SnapRect(150, 300, 300, 480)
        val visible = buildSnapTargetSnapshotFromWindows(
            listOf(
                SnapWindowLayer(SnapRect(90, 90, 290, 150), listOf(popup)),
                SnapWindowLayer(SnapRect(0, 0, 400, 800), listOf(icon, panel, SnapRect(241, 100, 276, 136))),
            ),
            density = 1f, screenW = 400, screenH = 800, panelRect = panel,
        )
        assertEquals(popup, visible.smallTargets.single().rect)
        assertEquals(1, visible.intentRects.count)
        assertEquals(240f, visible.intentRects.left[0], 0f)
        val state = MutableSnapAssistState(predictIntent = true)
        state.move(116f, 116f, 1f)
        assertTrue(state.targetLockBoost > 0f)
        assertEquals(1f to 0f, state.move(116f, 116f, 1f, snapshot = visible))
        assertEquals(0f, state.targetLockBoost, 0f)
        assertNull(state.highlightedTarget)
    }

    @Test
    fun longApproachSuppressesPrematureCenterJumpAndKeepsBraking() {
        val state = MutableSnapAssistState(predictIntent = true)
        val dt = 1f / 120f
        val stepDp = 70f * dt
        var rawX = 40f
        var x = rawX
        state.beginTouch()
        repeat(120) {
            val (dx, _) = state.adjustStep(
                x, 116f, stepDp, 0f, 70f, 1f, dt, 1f, targets, false, full,
                vxDpPerSec = 70f, vyDpPerSec = 0f, allowCenter = true,
            )
            x += dx
            rawX += stepDp
            if (rawX < 100f) {
                assertTrue("Cursor lunged ahead of raw input before entering target (x=$x rawX=$rawX)", x <= rawX + 1.5f)
            }
        }
        assertTrue("Raw input should end inside icon", icon.contains(rawX, 116f))
        assertTrue("Assisted cursor should remain inside icon (x=$x)", icon.contains(x, 116f))
        assertNull("Long continuous approach must not latch centeredTargetRect", state.centeredTargetRect)
        assertTrue("Inside braking must stay active (gain=${state.currentGain})", state.currentGain < 0.72f)
        val errBeforeFine = kotlin.math.abs(x - icon.centerX)
        val fineStep = 12f * dt
        repeat(30) {
            val (dx, _) = state.adjustStep(
                x, 116f, fineStep, 0f, 12f, 1f, dt, 1f, targets, false, full,
                vxDpPerSec = 12f, vyDpPerSec = 0f, allowCenter = true,
            )
            x += dx
        }
        val errAfterFine = kotlin.math.abs(x - icon.centerX)
        assertTrue(
            "Slow terminal fine-tune should settle close to center (before=$errBeforeFine after=$errAfterFine x=$x)",
            errAfterFine <= 2.5f && errAfterFine < errBeforeFine * 0.4f,
        )
    }

    @Test
    fun deceleratingLongApproachSlightlyPastFrontButtonStaysOnFrontButton() {
        val rear = SnapRect(142, 100, 174, 132)
        val pair = buildSnapTargetSnapshot(listOf(icon, rear), 1f, 400, 800)
        val state = MutableSnapAssistState(predictIntent = true)
        val dt = 1f / 120f
        val steps = 96 // 0.80s, linear decel 220 -> 40 dp/s (total 104 dp: 30 -> 134)
        var rawX = 30f
        var x = rawX
        var hvx = 220f
        state.beginTouch()
        for (i in 1..steps) {
            val t = i * dt
            val nextRawX = 30f + 220f * t - 112.5f * t * t
            val rdx = nextRawX - rawX
            val instVx = rdx / dt
            hvx += (instVx - hvx) * (1f - kotlin.math.exp(-dt / 0.025f))
            val (dx, _) = state.adjustStep(
                x, 116f, rdx, 0f, hvx, 1f, dt, 1f, pair, false, full,
                vxDpPerSec = hvx, vyDpPerSec = 0f, allowCenter = true,
            )
            x += dx
            rawX = nextRawX
        }
        assertFalse("Precondition: raw endpoint must overshoot front button (rawX=$rawX)", icon.contains(rawX, 116f))
        assertTrue("Assisted cursor must stay inside front button (x=$x rawX=$rawX)", icon.contains(x, 116f))
        assertNotEquals("Must not switch lock to rear button", rear, state.lockedTarget?.rect)
    }

    @Test
    fun shortDeliberateMicroMoveKeepsFullCentering() {
        val state = MutableSnapAssistState(predictIntent = true)
        val dt = 1f / 120f
        val stepDp = 60f * dt
        var rawX = 86f
        var x = rawX
        var latchedX: Float? = null
        state.beginTouch()
        repeat(24) { // 0.20s, 12 dp total travel at 60 dp/s
            val (dx, _) = state.adjustStep(
                x, 116f, stepDp, 0f, 60f, 1f, dt, 1f, targets, false, full,
                vxDpPerSec = 60f, vyDpPerSec = 0f, allowCenter = true,
            )
            x += dx
            rawX += stepDp
            if (latchedX == null && state.centeredTargetRect == icon) {
                latchedX = x
                assertEquals("Centered latch must be at target center", icon.centerX, x, 0.5f)
            }
        }
        assertFalse("Precondition: raw endpoint stays outside icon", icon.contains(rawX, 116f))
        assertNotNull("Short deliberate micro-move must latch centeredTargetRect", latchedX)
        assertTrue("Post-center frames should allow small forward fine-tune", x > latchedX!!)
        assertTrue("Final cursor must stay inside icon (x=$x)", icon.contains(x, 116f))
        assertEquals(icon, state.centeredTargetRect)
    }

    @Test
    fun autoOffRaySteerHelpsSlightMissWithoutAttractingFastParallelGraze() {
        val above = SnapRect(100, 60, 132, 92)
        val below = SnapRect(100, 140, 132, 172)
        val dense = buildSnapTargetSnapshot(listOf(above, icon, below), 1f, 400, 800)
        val pos = MutableSnapAssistState(predictIntent = true)
        val dt = 1f / 120f
        var px = 40f
        var py = 97.5f
        pos.beginTouch()
        repeat(134) { // 75 dp/s along y=97.5 (2.5dp miss above icon, 5.5dp below above)
            val step = 75f * dt
            val (dx, dy) = pos.adjustStep(
                px, py, step, 0f, 75f, 1f, dt, 1f, dense, false, full,
                vxDpPerSec = 75f, vyDpPerSec = 0f, allowCenter = true,
            )
            px += dx
            py += dy
        }
        assertTrue("Auto off-ray steer should guide slight miss into icon (x=$px y=$py)", icon.contains(px, py))

        val neg = MutableSnapAssistState(predictIntent = true)
        var nx = 40f
        var ny = 95.2f
        neg.beginTouch()
        repeat(156) { // 115 dp/s steady parallel graze 4.8dp above isolated icon
            val step = 115f * dt
            val (dx, dy) = neg.adjustStep(
                nx, ny, step, 0f, 115f, 1f, dt, 1f, targets, false, full,
                vxDpPerSec = 115f, vyDpPerSec = 0f, allowCenter = true,
            )
            nx += dx
            ny += dy
        }
        assertTrue("Fast parallel graze 4.8dp away must not pull toward icon (y=$ny)", kotlin.math.abs(ny - 95.2f) <= 0.5f)
    }

    @Test
    fun autoParallelGrazeAtMidSpeedStaysFreeWhileSlightApproachRescues() {
        val dt = 1f / 120f
        val neg = MutableSnapAssistState(predictIntent = true)
        var nx = 40f
        var ny = 96f
        neg.beginTouch()
        repeat(240) { frame -> // 75 dp/s steady parallel pass 4.0dp above icon
            val step = 75f * dt
            val (dx, dy) = neg.adjustStep(
                nx, ny, step, 0f, 75f, 1f, dt, 1f, targets, false, full,
                vxDpPerSec = 75f, vyDpPerSec = 0f, allowCenter = true,
            )
            nx += dx
            ny += dy
            assertNull("Mid-speed parallel graze 4.0dp away must not lock icon (frame=$frame)", neg.lockedTarget)
            assertTrue("Mid-speed parallel graze 4.0dp away must stay within 0.5dp (frame=$frame y=$ny)", kotlin.math.abs(ny - 96f) <= 0.5f)
        }
        assertNull("Mid-speed parallel graze 4.0dp away must not lock icon", neg.lockedTarget)
        assertTrue("Mid-speed parallel graze 4.0dp away must not attract (y=$ny)", kotlin.math.abs(ny - 96f) <= 0.5f)

        val pos = MutableSnapAssistState(predictIntent = true)
        var px = 40f
        var py = 93.5f
        val len = kotlin.math.hypot(84f, 4f)
        val ux = 84f / len
        val uy = 4f / len
        pos.beginTouch()
        repeat(135) { // 75 dp/s with slight ~2.7deg inward approach ending 2.5dp above icon
            val step = 75f * dt
            val (dx, dy) = pos.adjustStep(
                px, py, ux * step, uy * step, 75f, 1f, dt, 1f, targets, false, full,
                vxDpPerSec = ux * 75f, vyDpPerSec = uy * 75f, allowCenter = true,
            )
            px += dx
            py += dy
        }
        assertTrue("Slightly converging approach must rescue into icon (x=$px y=$py)", icon.contains(px, py))
    }

    @Test
    fun smallRadiusCapPreventsEarlyOffRaySteerBeyondTwiceBaseRadius() {
        val oneDp = AssistSnapConfig.fromSettings(100, 80, 1)
        val state = MutableSnapAssistState(predictIntent = true)
        val dt = 1f / 120f
        val step = 75f * dt
        var x = 40f
        var y = 97.5f // always >= 2.5dp (> 2 * 1dp) above icon
        state.beginTouch()
        repeat(128) {
            assertTrue(icon.distanceTo(x, y) > 2f)
            val (dx, dy) = state.adjustStep(
                x, y, step, 0f, 75f, 1f, dt, 1f, targets, false, oneDp,
                vxDpPerSec = 75f, vyDpPerSec = 0f, allowCenter = true,
            )
            assertNull("radiusDp=1 must not lock beyond 2dp (x=$x y=$y)", state.lockedTarget)
            assertEquals("radiusDp=1 must not brake beyond 2dp", step, dx, 0.0001f)
            assertEquals("radiusDp=1 must not steer beyond 2dp", 0f, dy, 0.0001f)
            x += dx
            y += dy
        }
    }

    @Test
    fun highSensitivityShortMoveFrom21DpOutsideStillCentersWithin4Dp() {
        val plus = SnapRect(100, 100, 134, 134)
        val snap = buildSnapTargetSnapshot(listOf(plus), 1f, 400, 800)
        val state = MutableSnapAssistState(predictIntent = true)
        val dt = 0.024f
        val step = 12f * 1.6f / 16f // 19.2dp cursor displacement from 12dp finger move at 1.6x sensitivity
        val speed = step / dt
        var x = plus.left - 21f
        state.beginTouch()
        repeat(16) { frame ->
            // Match TouchpadGestureEngine's PAD_MOVE_SLOP_DP=6 preview gate before enabling centering.
            val moved = (frame + 1) * 12f / 16f > 6f
            val (dx, _) = state.adjustStep(
                x, plus.centerY, step, 0f, speed, 1f, dt, 1f, snap, false, full,
                sensitivity = 1.6f, vxDpPerSec = speed, vyDpPerSec = 0f, allowCenter = moved,
            )
            x += dx
        }
        assertEquals("High-sensitivity short move from 21dp outside must center within 4dp (x=$x)", plus.centerX, x, 4f)
    }

    @Test
    fun autoGentleDecelToFineAimAt4DpOffsetConvergesTowardTarget() {
        val state = MutableSnapAssistState(predictIntent = true)
        val dt = 1f / 120f
        val steps = 120 // 1.0s linear decel 120 -> 35 dp/s (85 dp/s^2, total 77.5dp: 46 -> 123.5)
        var rawX = 46f
        var x = rawX
        var y = 96f // 4.0dp above icon, contrasting with the steady 75dp/s parallel graze negative
        var hvx = 120f
        state.beginTouch()
        for (i in 1..steps) {
            val t = i * dt
            val nextRawX = 46f + 120f * t - 42.5f * t * t
            val rdx = nextRawX - rawX
            hvx += (rdx / dt - hvx) * (1f - kotlin.math.exp(-dt / 0.025f))
            val (dx, dy) = state.adjustStep(
                x, y, rdx, 0f, hvx, 1f, dt, 1f, targets, false, full,
                vxDpPerSec = hvx, vyDpPerSec = 0f, allowCenter = true,
            )
            x += dx
            y += dy
            rawX = nextRawX
        }
        assertTrue("Gentle decel 4dp off-edge must converge boundedly toward icon (x=$x y=$y)", y > 96.8f && y <= icon.centerY)
    }
}
