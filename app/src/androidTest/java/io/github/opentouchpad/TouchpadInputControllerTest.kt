package io.github.opentouchpad

import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.opentouchpad.service.GestureClock
import io.github.opentouchpad.service.GestureDispatchScheduler
import io.github.opentouchpad.service.TouchRingOverlayController
import io.github.opentouchpad.service.TouchpadDrag
import io.github.opentouchpad.service.TouchpadGestureEngine
import io.github.opentouchpad.service.TouchpadGestureHost
import io.github.opentouchpad.service.TouchpadGesturePrefs
import io.github.opentouchpad.service.TouchpadInputController
import io.github.opentouchpad.service.TouchpadInputHost
import io.github.opentouchpad.service.TwoFingerSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TouchpadInputControllerTest {

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    private class Harness(
        val pad: View,
        override val panel: View,
        override val cursor: CursorArrowView,
        override val padControlRect: ControlRect,
        val panelLocation: IntArray,
        var allowTouchDown: Boolean = true,
    ) : TouchpadInputHost, TouchpadGestureHost, TouchpadDrag {
        override val padArea: View get() = pad
        override val panelLocationOnScreen: IntArray get() = panelLocation
        override fun prepareTouchDown(): Boolean = allowTouchDown

        override val screenW: Int = 1080
        override val screenH: Int = 2400
        override val density: Float = 2f
        override val padCornerRadius: Float = 20f
        override val isPassThroughActive: Boolean = false
        override val isFullPanelVisible: Boolean = true
        override val hasPendingTouchableRegion: Boolean = false
        override val isTrailingPinholeScheduled: Boolean = false
        override var cursorX: Float = 540f
        override var cursorY: Float = 1200f

        var taps = 0
        var moves = 0

        override fun dpToPx(dp: Int): Int = (dp * density).toInt()
        override fun onCancelPanelGlide() = Unit
        override fun onSyncScreenBounds() = Unit
        override fun onCursorMoved(nextX: Float, nextY: Float) {
            cursorX = nextX
            cursorY = nextY
            moves++
        }
        override fun onEdgeHapticTick() = Unit
        override fun onHapticLatch() = Unit
        override fun onTapClick() { taps++ }
        override fun onLongPressAtCursor() = Unit
        override fun onCustomSwipe(startX: Float, startY: Float, endX: Float, endY: Float, vx: Float, vy: Float) = Unit
        override fun onFlushTouchableRegion(force: Boolean) = Unit
        override fun onScheduleTouchableRegionUpdate() = Unit
        override fun onFlushCancelledTapsIfIdle() = Unit
        override fun onFlushPendingBoundsRebuild() = Unit

        override var twoFinger: TwoFingerSession? = null
        override fun finishTwoFinger(moved: Boolean, held: Boolean, vx: Float, vy: Float) {
            requireNotNull(twoFinger).finish(moved, held, vx, vy, 800, 96, 260)
        }
        override var dragging: Boolean = false
        override fun startDrag(armTimeout: Boolean) { dragging = true }
        override fun endDrag() { dragging = false }
        override fun cancelDrag() { dragging = false }
        override fun pauseDragTimeout() = Unit
        override fun refreshDragTimeout() = Unit
        override fun appendDragTrailPoint(x: Float, y: Float) = Unit
    }

    private fun buildEnv(allowTouchDown: Boolean = true): Triple<Harness, TouchpadInputController, TouchpadGestureEngine> {
        val panel = FrameLayout(context)
        val pad = View(context)
        val cursor = CursorArrowView(context)
        val wSpec = View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY)
        pad.measure(wSpec, hSpec)
        pad.layout(0, 0, 300, 240)
        panel.measure(wSpec, hSpec)
        panel.layout(0, 0, 300, 240)

        val harness = Harness(
            pad = pad,
            panel = panel,
            cursor = cursor,
            padControlRect = ControlRect(x = 50, y = 60, w = 300, h = 240),
            panelLocation = intArrayOf(100, 200),
            allowTouchDown = allowTouchDown,
        )
        val touchRing = TouchRingOverlayController(
            context = context,
            handler = Handler(Looper.getMainLooper()),
            windowManagerProvider = { null },
            dpToPx = { it * 2 },
            isEnabled = { false },
            isBusy = { false },
            resolveAccentColor = { Color.RED },
            isConservePower = { false },
            onMarkLayoutDirty = {},
            onClearLayoutDirty = {},
        )
        val controller = TouchpadInputController(touchRing, harness)
        val gesturePrefs = object : TouchpadGesturePrefs {
            override val sensitivity: Float = 1.5f
            override val cursorStartDeadzoneDp: Int = 0
            override val pointerSmoothingMs: Int = 0
            override val pointerSmoothingDragOnly: Boolean = true
            override val dragPrecisionFloor: Float = 1f
            override val dragLockDropGuardMs: Int = 0
            override val pointerAccelEnabled: Boolean = false
            override val pointerAccelMinMul: Float = 1f
            override val pointerAccelMaxMul: Float = 1f
            override val pointerAccelThresholdDpPerSec: Float = 160f
            override val pressFeedback: Boolean = true
            override val touchRingEnabled: Boolean = false
            override val padEdgeDeadZoneDp: Int = 12
            override val twoFingerOrientation = io.github.opentouchpad.TwoFingerOrientation.HORIZONTAL
            override val twoFingerSpacingDp = 64
            override val twoFingerLongPressMs: Int = 450
            override val longPressMs: Int = 600
            override val padDragLockGestureEnabled: Boolean = true
            override val padDragLockExtraHoldMs: Int = 400
            override val haptics: Boolean = false
            override val edgeHaptics: Boolean = false
        }
        val scheduler = object : GestureDispatchScheduler {
            override fun post(r: Runnable) = Unit
            override fun postDelayed(r: Runnable, delayMs: Long) = Unit
            override fun removeCallbacks(r: Runnable) = Unit
        }
        val engine = TouchpadGestureEngine(
            host = harness,
            prefs = gesturePrefs,
            feedback = controller,
            drag = harness,
            scheduler = scheduler,
            clock = GestureClock { SystemClock.uptimeMillis() },
        )
        return Triple(harness, controller, engine)
    }

    @Test
    fun prepareTouchDownGuardAndRestVsScaledCoordinateModesWorkCorrectly() {
        instrumentation.runOnMainSync {
            // 1. prepareTouchDown == false ignores ACTION_DOWN completely
            val (blockedHarness, blockedCtrl, blockedEngine) = buildEnv(allowTouchDown = false)
            val now = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 250f, 350f, 0)
            try {
                blockedCtrl.handleTouch(down, blockedEngine)
                assertEquals(TouchpadGestureEngine.INVALID_POINTER_ID, blockedEngine.activePointerId)
                assertEquals(0, blockedHarness.moves)
            } finally {
                down.recycle()
            }

            // 2. Panel at rest scale (scale=1f) uses un-deformed padControlRect + panelLocationOnScreen
            // Pad screen origin is (100+50, 200+60) = (150, 260), size 300x240, deadzone = 24px.
            // Touch at raw=(155, 380) -> localX=5 (inside 24px deadzone) -> rejected!
            val (_, restCtrl, restEngine) = buildEnv(allowTouchDown = true)
            val edgeDown = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 155f, 380f, 0)
            try {
                restCtrl.handleTouch(edgeDown, restEngine)
                assertEquals(TouchpadGestureEngine.INVALID_POINTER_ID, restEngine.activePointerId)
            } finally {
                edgeDown.recycle()
            }

            // Touch at center raw=(300, 380) -> local=(150, 120) -> accepted, moves cursor, then tap/cancel works
            val (moveHarness, moveCtrl, moveEngine) = buildEnv(allowTouchDown = true)
            val t0 = SystemClock.uptimeMillis()
            fun sendSingle(action: Int, elapsedMs: Long, rawX: Float, rawY: Float) {
                val ev = MotionEvent.obtain(t0, t0 + elapsedMs, action, rawX, rawY, 0)
                try {
                    ev.offsetLocation(-150f, -260f)
                    moveCtrl.handleTouch(ev, moveEngine)
                } finally {
                    ev.recycle()
                }
            }
            sendSingle(MotionEvent.ACTION_DOWN, 0L, 300f, 380f)
            assertTrue(moveEngine.activePointerId != TouchpadGestureEngine.INVALID_POINTER_ID)
            val startCursorX = moveHarness.cursorX
            sendSingle(MotionEvent.ACTION_MOVE, 16L, 360f, 380f)
            assertTrue("Cursor should move right", moveHarness.cursorX > startCursorX + 20f)
            sendSingle(MotionEvent.ACTION_CANCEL, 32L, 360f, 380f)
            assertEquals(TouchpadGestureEngine.INVALID_POINTER_ID, moveEngine.activePointerId)

            // 3. Scaled panel (scaleX=0.8f) falls back to local event coordinates & accepts center local touch
            val (scaledHarness, scaledCtrl, scaledEngine) = buildEnv(allowTouchDown = true)
            scaledHarness.panel.scaleX = 0.8f
            val sDown = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, 150f, 120f, 0)
            val sUp = MotionEvent.obtain(t0, t0 + 40L, MotionEvent.ACTION_UP, 150f, 120f, 0)
            try {
                scaledCtrl.handleTouch(sDown, scaledEngine)
                assertTrue(scaledEngine.activePointerId != TouchpadGestureEngine.INVALID_POINTER_ID)
                scaledCtrl.handleTouch(sUp, scaledEngine)
                assertEquals(1, scaledHarness.taps)
            } finally {
                sDown.recycle()
                sUp.recycle()
            }
        }
    }

    @Test
    fun padUpDeliversTwoFingerTapsSynchronouslyAndSkipsStationaryAdjustments() {
        instrumentation.runOnMainSync {
            val (host, controller, engine) = buildEnv()
            val plans = mutableListOf<TwoFingerPlan>()
            val backend = object : TwoFingerBackend {
                override fun preview(frame: TwoFingerFrame) = Unit
                override fun clear() = Unit
                override fun release(plan: TwoFingerPlan) { plans += plan }
            }
            for (mode in TwoFingerState.entries) {
                plans.clear()
                host.twoFinger = TwoFingerSession(1080, 2400, 2f, backend, mode, 400f, 900f)
                val down = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(down, down, action, 300f, 380f, 0)
                    try {
                        event.offsetLocation(-150f, -260f)
                        controller.handleTouch(event, engine)
                    } finally {
                        event.recycle()
                    }
                }
                assertEquals(if (mode.adjusting) 0 else 1, plans.size)
                if (mode == TwoFingerState.ANCHOR) {
                    assertEquals(TrailPoint(400f, 900f), plans.single().frame.first.single())
                    assertEquals(TrailPoint(host.cursorX, host.cursorY), plans.single().frame.second.single())
                }
                assertEquals(0, host.taps)
                host.twoFinger?.close()
            }
        }
    }

    @Test
    fun multiPointerMoveAndPointerUpTrackActivePointerAccurately() {
        instrumentation.runOnMainSync {
            val (harness, controller, engine) = buildEnv(allowTouchDown = true)
            val t0 = SystemClock.uptimeMillis()

            // Primary finger (id=3) down at center raw=(300, 380)
            val pProps1 = arrayOf(MotionEvent.PointerProperties().apply { id = 3 })
            val pCoords1 = arrayOf(MotionEvent.PointerCoords().apply { x = 300f; y = 380f })
            val down = MotionEvent.obtain(
                t0, t0, MotionEvent.ACTION_DOWN, 1, pProps1, pCoords1,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
            )
            down.offsetLocation(-150f, -260f)

            // Two fingers in MOVE where active id=3 is at index 1 (reordered)
            val pProps2 = arrayOf(
                MotionEvent.PointerProperties().apply { id = 9 },
                MotionEvent.PointerProperties().apply { id = 3 },
            )
            val pCoords2 = arrayOf(
                MotionEvent.PointerCoords().apply { x = 200f; y = 300f },
                MotionEvent.PointerCoords().apply { x = 350f; y = 380f },
            )
            val move = MotionEvent.obtain(
                t0, t0 + 20L, MotionEvent.ACTION_MOVE, 2, pProps2, pCoords2,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
            )
            move.offsetLocation(-150f, -260f)

            // Active pointer (index 1 -> id=3) lifts via ACTION_POINTER_UP
            val pointerUpAction = MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            val pointerUp = MotionEvent.obtain(
                t0, t0 + 40L, pointerUpAction, 2, pProps2, pCoords2,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
            )
            pointerUp.offsetLocation(-150f, -260f)

            try {
                controller.handleTouch(down, engine)
                assertEquals(3, engine.activePointerId)
                val xBefore = harness.cursorX
                controller.handleTouch(move, engine)
                assertTrue("Primary pointer id=3 moved right", harness.cursorX > xBefore + 20f)
                controller.handleTouch(pointerUp, engine)
                assertEquals(TouchpadGestureEngine.INVALID_POINTER_ID, engine.activePointerId)
                assertEquals(0, harness.taps) // moved past slop -> not a tap
            } finally {
                down.recycle()
                move.recycle()
                pointerUp.recycle()
            }
        }
    }
}
