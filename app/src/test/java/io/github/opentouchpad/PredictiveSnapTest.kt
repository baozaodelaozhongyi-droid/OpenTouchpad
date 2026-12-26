package io.github.opentouchpad

import kotlin.math.hypot
import org.junit.Assert.*
import org.junit.Test

class PredictiveSnapTest {
    private val icon = SnapRect(100, 100, 132, 132)
    private val targets = buildSnapTargetSnapshot(listOf(icon), 1f, 400, 800)
    private val full = AssistSnapConfig.fromSettings(strengthPercent = 100, brakePercent = 80)

    private fun MutableSnapAssistState.move(
        x: Float,
        y: Float,
        dx: Float,
        dy: Float = 0f,
        config: AssistSnapConfig = full,
        snapshot: SnapTargetSnapshot = targets,
        dragging: Boolean = false,
    ) = adjustStep(
        x, y, dx, dy, hypot(dx, dy) / 0.016f, 1f, 0.016f, 1f, snapshot, dragging, config,
        vxDpPerSec = dx / 0.016f, vyDpPerSec = dy / 0.016f,
    )

    @Test
    fun predictedApproachSettlesOnlyOnTheConfirmedTargetAndOnlyOnce() {
        val state = MutableSnapAssistState(predictIntent = true)
        state.beginTouch()
        var x = 89f
        repeat(6) {
            val (dx, dy) = state.move(x, icon.centerY, 1f)
            assertTrue(dx in 0.8f..1f)
            assertEquals(0f, dy, 0.0001f)
            x += dx
        }
        assertEquals(icon, state.highlightedTarget?.rect)
        assertEquals(icon, state.lockedTarget?.rect)
        state.endTouch()
        val shifted = buildSnapTargetSnapshot(listOf(SnapRect(101, 100, 133, 132)), 1f, 400, 800)
        assertNull(state.resolveReleaseSnapPoint(x, icon.centerY, 1f, shifted, full))
        assertEquals(116f to 116f, state.resolveReleaseSnapPoint(x, icon.centerY, 1f, targets, full))
        state.beginTouch()
        state.move(108f, 116f, 1f)
        assertNull(state.resolveReleaseSnapPoint(109f, 116f, 1f, targets, full))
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
    fun exteriorSteerStaysBoundedAndDoesNotCrossNarrowGaps() {
        val state = MutableSnapAssistState(predictIntent = true)
        var lateral = 0f
        repeat(8) {
            val (dx, dy) = state.move(89f + it, 102f, 1f)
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
}
