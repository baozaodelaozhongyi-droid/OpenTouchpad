package io.github.opentouchpad

import kotlin.math.hypot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PinchMathTest {
    @Test
    fun timingKeepsDefaultsAndBoundsEachHold() {
        val original = PinchTiming()
        assertEquals(260L, original.duration)
        assertEquals(32L, original.gap)
        assertEquals(30, original.maxPairs)
        assertEquals(5.0, PinchTiming(160, 40).perSecond, 0.0001)
        for (timing in listOf(original, PinchTiming(0, -100), PinchTiming(9999, 9999))) {
            assertTrue(timing.duration.toInt() in PINCH_DURATION_MS)
            assertTrue(timing.gap.toInt() in PINCH_GAP_MS)
            assertTrue(timing.lift in 1L until timing.gap)
            assertTrue(timing.maxPairs > 1)
            val total = timing.maxPairs * (timing.duration + timing.gap) - timing.gap + timing.lift
            assertTrue(total <= 9000L)
        }
    }

    @Test
    fun oppositeDirectionsReverseBothFingersAndPreserveTheCursor() {
        for ((x, y) in listOf(249f to 410f, 1f to 500f, 300f to 0f, 599f to 390f, 254f to 999f)) {
            val zoom = planCursorPinch(x, y, 600, 1000, 2f, true)!!
            val shrink = planCursorPinch(x, y, 600, 1000, 2f, false)!!
            val (a, b) = zoom
            assertEquals(x, (a.startX + b.startX) / 2f, 0.01f)
            assertEquals(y, (a.startY + b.startY) / 2f, 0.01f)
            assertEquals(x, (a.endX + b.endX) / 2f, 0.01f)
            assertEquals(y, (a.endY + b.endY) / 2f, 0.01f)
            assertTrue(hypot(a.endX - b.endX, a.endY - b.endY) > hypot(a.startX - b.startX, a.startY - b.startY))
            assertEquals(ScreenStroke(a.endX, a.endY, a.startX, a.startY), shrink.first)
            assertEquals(ScreenStroke(b.endX, b.endY, b.startX, b.startY), shrink.second)
            assertTrue(zoom.startPoints.contentEquals(floatArrayOf(a.startX, a.startY, b.startX, b.startY)))
        }
    }

    @Test
    fun cornersAndSmallScreensKeepBothFingersOnScreenWithoutPanning() {
        for ((w, h) in listOf(1600 to 720, 128 to 240, 29 to 27)) {
            for (x in listOf(-20f, w - 1f)) for (y in listOf(0f, h + 30f)) {
                val plan = planCursorPinch(x, y, w, h, 3f, false)!!
                for ((px, py) in plan.checkPoints.toList().chunked(2)) {
                    assertTrue(px in 0f..(w - 1f) && py in 0f..(h - 1f))
                }
                val (a, b) = plan
                assertEquals(a.startX + b.startX, a.endX + b.endX, 0.01f)
                assertEquals(a.startY + b.startY, a.endY + b.endY, 0.01f)
                assertTrue(a.startX != a.endX || a.startY != a.endY)
            }
        }
        assertNull(planCursorPinch(0f, 0f, 0, 800, 2f, true))
        assertNull(planCursorPinch(Float.NaN, 10f, 400, 800, 2f, true))
        assertNull(planCursorPinch(20f, 10f, 400, 800, 0f, true))
    }

    @Test
    fun zoomActionsAreAssignableOnlyToPanelButtonsAndAllowRepeatedTaps() {
        val actions = listOf(PadAction.ZOOM_IN, PadAction.ZOOM_OUT)
        assertEquals(actions, decodePageSlots("zoomin,zoomout", 2, actions.reversed()))
        assertEquals(actions, PadAction.TOUCHPAD_ACTIONS.filter { it.isZoom })
        for (action in actions) {
            assertTrue(action !in PadAction.BALL_ACTIONS && action !in PadAction.RADIAL_SLOT_ACTIONS)
            assertEquals(PageReturnPolicy.DEBOUNCED, resolvePageAutoReturn(action, 2, 1, true, true, false))
        }
    }
}
