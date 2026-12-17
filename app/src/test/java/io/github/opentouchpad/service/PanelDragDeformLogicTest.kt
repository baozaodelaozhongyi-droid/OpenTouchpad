package io.github.opentouchpad.service

import io.github.opentouchpad.PANEL_GLIDE_HIT_BOTTOM
import io.github.opentouchpad.PANEL_GLIDE_HIT_LEFT
import io.github.opentouchpad.PANEL_GLIDE_HIT_RIGHT
import io.github.opentouchpad.PANEL_GLIDE_HIT_TOP
import io.github.opentouchpad.controlWidthRange
import io.github.opentouchpad.panelExtraHeightLimitDp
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
    fun wallBumpAxesDecodeAllEdgeAndCornerCombinations() {
        assertEquals(0f to 0f, computeWallBumpAxes(0))
        assertEquals(-1f to 0f, computeWallBumpAxes(PANEL_GLIDE_HIT_LEFT))
        assertEquals(1f to 0f, computeWallBumpAxes(PANEL_GLIDE_HIT_RIGHT))
        assertEquals(0f to -1f, computeWallBumpAxes(PANEL_GLIDE_HIT_TOP))
        assertEquals(0f to 1f, computeWallBumpAxes(PANEL_GLIDE_HIT_BOTTOM))
        assertEquals(-1f to 1f, computeWallBumpAxes(PANEL_GLIDE_HIT_LEFT or PANEL_GLIDE_HIT_BOTTOM))
        assertEquals(1f to -1f, computeWallBumpAxes(PANEL_GLIDE_HIT_RIGHT or PANEL_GLIDE_HIT_TOP))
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
