package io.github.opentouchpad.service

import io.github.opentouchpad.MutablePanelSpringState
import io.github.opentouchpad.PANEL_GLIDE_HIT_BOTTOM
import io.github.opentouchpad.PANEL_GLIDE_HIT_LEFT
import io.github.opentouchpad.PANEL_GLIDE_HIT_RIGHT
import io.github.opentouchpad.PANEL_GLIDE_HIT_TOP
import io.github.opentouchpad.controlWidthRange
import io.github.opentouchpad.panelExtraHeightLimitDp
import io.github.opentouchpad.stepPanelGlideInPlace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PanelDragDeformLogicTest {

    @Test
    fun positionLockedToastHonorsThrottleInterval() {
        assertFalse(shouldEmitPositionLockedToast(nowMs = 1500L, lastToastMs = 0L, intervalMs = 2000L))
        assertFalse(shouldEmitPositionLockedToast(nowMs = 2000L, lastToastMs = 0L, intervalMs = 2000L))
        assertTrue(shouldEmitPositionLockedToast(nowMs = 2001L, lastToastMs = 0L, intervalMs = 2000L))
    }

    @Test
    fun wallBumpsOpposeNormalVelocityAtEveryEdgeAndCorner() {
        val impact = FloatArray(2)
        for (dx in -1..1) {
            for (dy in -1..1) {
                val glide = floatArrayOf(5f, 5f, dx * 800f, dy * 500f)
                val hits = stepPanelGlideInPlace(glide, 0.020f, 10f, 10f, 1f, impactOut = impact)
                val horizontal = listOf(PANEL_GLIDE_HIT_LEFT, 0, PANEL_GLIDE_HIT_RIGHT)[dx + 1]
                val vertical = listOf(PANEL_GLIDE_HIT_TOP, 0, PANEL_GLIDE_HIT_BOTTOM)[dy + 1]
                assertEquals(horizontal or vertical, hits)
                val spring = MutablePanelSpringState()
                applyPanelGlideImpact(spring, impact[0], impact[1], 1f)
                assertEquals(-dx.toFloat(), kotlin.math.sign(spring.vx), 0f)
                assertEquals(-dy.toFloat(), kotlin.math.sign(spring.vy), 0f)
                if (dx != 0 && dy != 0) {
                    assertTrue(kotlin.math.abs(spring.vx) > kotlin.math.abs(spring.vy))
                }
            }
        }
    }

    @Test
    fun dragTorqueClampsAndMatchesCrossProductSign() {
        val cw = computePanelDragTorque(
            anchorX = 1f, anchorY = 0f,
            targetX = 0f, targetY = 0.8f,
            springX = 0f, springY = 0.2f,
        )
        assertTrue("Expected positive torque, got $cw", cw > 0f)
        val extreme = computePanelDragTorque(
            anchorX = 10f, anchorY = 0f,
            targetX = 0f, targetY = 10f,
            springX = 0f, springY = 0f,
        )
        assertEquals(1.35f, extreme, 0.0001f)
        val negExtreme = computePanelDragTorque(
            anchorX = 10f, anchorY = 0f,
            targetX = 0f, targetY = -10f,
            springX = 0f, springY = 0f,
        )
        assertEquals(-1.35f, negExtreme, 0.0001f)
    }

    @Test
    fun resizeHelpersClampWidthPercentVisibleExtraAndTargets() {
        assertEquals(96, computePanelWidthPercent(widthPx = 500, screenW = 0))
        assertEquals(10, computePanelWidthPercent(widthPx = 10, screenW = 1080))
        assertEquals(100, computePanelWidthPercent(widthPx = 2000, screenW = 1080))
        assertEquals(50, computePanelWidthPercent(widthPx = 540, screenW = 1080))

        // Saved extra height exceeding visible screen room clamps down cleanly
        assertEquals(50, computeVisibleStartExtraHeightDp(savedExtraDp = 200, screenH = 1000, gridHeightPx = 850, density = 3f))
        assertEquals(0, computeVisibleStartExtraHeightDp(savedExtraDp = 100, screenH = 800, gridHeightPx = 900, density = 3f))
        assertEquals(40, computeVisibleStartExtraHeightDp(savedExtraDp = 40, screenH = 2400, gridHeightPx = 600, density = 3f))

        val widthRange = controlWidthRange(1080, 3f)
        val maxExtra = panelExtraHeightLimitDp(1080, 2400, 3f)
        val (wUp, eUp) = computePanelResizeTarget(
            startWidthPx = widthRange.first,
            startExtraDp = 10,
            deltaX = 5000f,
            deltaY = 5000f,
            screenW = 1080,
            screenH = 2400,
            density = 3f,
        )
        assertEquals(widthRange.last, wUp)
        assertEquals(maxExtra, eUp)

        val (wDown, eDown) = computePanelResizeTarget(
            startWidthPx = widthRange.last,
            startExtraDp = 20,
            deltaX = -5000f,
            deltaY = -5000f,
            screenW = 1080,
            screenH = 2400,
            density = 3f,
        )
        assertEquals(widthRange.first, wDown)
        assertEquals(0, eDown)
    }
}
