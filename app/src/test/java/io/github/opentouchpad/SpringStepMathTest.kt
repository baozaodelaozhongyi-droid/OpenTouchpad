package io.github.opentouchpad

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpringStepMathTest {
    @Test
    fun panelMatchesContinuousUnitStepAtEveryRefreshRate() {
        // Closed-form unit step at 1/15 s with omega = 22 rad/s and zeta = 0.62.
        for (hz in listOf(30, 60, 90, 120, 165, 240)) {
            val panel = MutablePanelSpringState()
            repeat(hz / 15) {
                stepPanelDragSpringInPlace(panel, 1f, 0f, 1f, 1f / hz, isDragging = true)
            }
            assertEquals("position at $hz Hz", 0.54511819f, panel.x, 0.000002f)
            assertEquals("velocity at $hz Hz", 10.31238f, panel.vx, 0.00002f)
            assertEquals(0f, panel.y, 0f)
            assertEquals(0f, panel.vy, 0f)
        }
    }

    @Test
    fun splittingFramesPreservesImpulsesAndSwitchesToReleaseCoefficients() {
        fun trace(vararg frameMs: Int): FloatArray {
            val panel = MutablePanelSpringState().apply { applyGrabImpulse() }
            val press = MutablePressSpringState().apply { applyDownImpulse() }
            val cursor = MutableCursorDynamicsState().apply { triggerClickPeck() }
            for (down in listOf(true, false)) {
                val t = if (down) 1f else 0f
                for (ms in frameMs) {
                    val dt = ms / 1000f
                    stepPanelDragSpringInPlace(panel, 0.6f * t, -0.4f * t, t, dt, down, -0.8f * t)
                    stepPressSpringInPlace(press, t, -0.7f * t, 0.4f * t, dt)
                    stepCursorDynamicsInPlace(cursor, 1f, -2f * t, 0.3f * t, 0.7f * t, dt)
                }
            }
            return floatArrayOf(
                panel.x, panel.vx, panel.y, panel.vy, panel.grab, panel.grabVel, panel.swing, panel.swingVel,
                press.press, press.pressVel, press.tiltX, press.tiltVelX, press.tiltY, press.tiltVelY,
                cursor.scale, cursor.scaleVel, cursor.bankDeg, cursor.bankVelDeg,
                cursor.squishX, cursor.squishVelX, cursor.squishY, cursor.squishVelY,
            )
        }
        val single = trace(40)
        assertArrayEquals(single, trace(4, 8, 12, 16), 0.00002f)
        assertArrayEquals(single, trace(7, 13, 20), 0.00002f)
    }

    @Test
    fun constraintsCancelOutwardMotionAndRetainTangentialVelocity() {
        val panel = MutablePanelSpringState(x = 1.34f, vx = 22f, vy = 3f, grabVel = -50f, swingVel = 100f)
        stepPanelDragSpringInPlace(panel, 1f, 0f, 0f, 0.025f, isDragging = true)
        assertEquals(1.35f, kotlin.math.hypot(panel.x, panel.y), 0.00001f)
        assertEquals(0f, panel.x * panel.vx + panel.y * panel.vy, 0.00001f)
        assertTrue(panel.vy > 0f)
        assertEquals(0f, panel.grab, 0f)
        assertEquals(0f, panel.grabVel, 0f)
        assertEquals(1.45f, panel.swing, 0f)
        assertEquals(0f, panel.swingVel, 0f)

        val cursor = MutableCursorDynamicsState(bankVelDeg = -300f, squishVelX = 120f, squishVelY = -120f)
        stepCursorDynamicsInPlace(cursor, 1f, 0f, 0f, 0f, 0.025f)
        assertEquals(-CURSOR_DYNAMICS_MAX_BANK_DEG, cursor.bankDeg, 0f)
        assertEquals(0f, cursor.bankVelDeg, 0f)
        assertEquals(1f, cursor.squishX, 0f)
        assertEquals(0f, cursor.squishVelX, 0f)
        assertEquals(0f, cursor.squishY, 0f)
        assertEquals(0f, cursor.squishVelY, 0f)
        stepCursorDynamicsInPlace(cursor, 1f, 0f, 0f, 0f, 0.004f)
        assertTrue(cursor.squishX < 1f && cursor.bankDeg > -CURSOR_DYNAMICS_MAX_BANK_DEG)
    }
}
