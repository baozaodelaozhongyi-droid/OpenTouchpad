package io.github.opentouchpad.e2e

import android.os.SystemClock
import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.opentouchpad.BallRadialInteractionMode
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.Prefs
import io.github.opentouchpad.service.RadialMenuKind
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Real-service E2E suite for [io.github.opentouchpad.service.FloatingBallController],
 * [io.github.opentouchpad.service.BallHintPillController], and
 * [io.github.opentouchpad.service.RadialMenuController] on API 28 and API 35 emulators.
 */
@RunWith(AndroidJUnit4::class)
class FloatingBallAndRadialMenuE2ETest : ServiceE2ETestBase() {

    @Test
    fun floatingBallSwipeExecutesActionAndLongPressDragRelocatesAndPersists() {
        Prefs(targetContext).apply {
            minimized = true
            ballGesturesEnabled = true
            ballGestureHintEnabled = true
            ballActionSingleTap = PadAction.NONE
            ballActionDoubleTap = PadAction.NONE
            ballActionSwipeUp = PadAction.MINIMIZE
            ballActionHeavyPress = PadAction.NONE
            ballActionLongPress = PadAction.MOVE_BALL
            ballLongPressMs = 220
        }
        val service = enableAccessibilityService()
        assertTrue(
            "Floating ball should attach and finish entrance transition in minimized state",
            waitUntil(timeoutMs = 5_000L) {
                var ready = false
                instrumentation.runOnMainSync {
                    val s = service.snapshotOverlayStateForTest()
                    val ball = service.floatingBallForTest()
                    ready = s.floatingBallAttached && ball != null && ball.width > 20 && ball.alpha > 0.5f
                }
                ready
            },
        )
        instrumentation.waitForIdleSync()

        // 1. Upward swipe on floating ball triggers ballActionSwipeUp (MINIMIZE -> expands full panel)
        instrumentation.runOnMainSync {
            val ball = requireNotNull(service.floatingBallForTest())
            val loc = IntArray(2)
            ball.getLocationOnScreen(loc)
            val cx = loc[0] + ball.width * 0.5f
            val cy = loc[1] + ball.height * 0.5f
            val down = SystemClock.uptimeMillis()
            val swipePx = 160f * targetContext.resources.displayMetrics.density / 2f
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_DOWN, down, down, cx, cy)
            for (step in 1..4) {
                val frac = step / 4f
                dispatchScreenTouch(ball, loc, MotionEvent.ACTION_MOVE, down, down + step * 16L, cx, cy - swipePx * frac)
            }
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_UP, down, down + 80L, cx, cy - swipePx)
        }
        assertTrue(
            "Upward swipe bound to MINIMIZE should expand full panel cleanly",
            waitUntil(timeoutMs = 5_000L) {
                val s = snapshotOnMain(service)
                s.isFullPanelVisible && !s.floatingBallAttached && s.cursorVisible
            },
        )

        // 2. Minimize back to floating ball and relocate it via simple drag mode (ballGesturesEnabled = false)
        Prefs(targetContext).ballGesturesEnabled = false
        instrumentation.runOnMainSync {
            service.reload()
            service.toggleMinimize()
        }
        assertTrue(
            "Floating ball should re-attach and finish entrance transition",
            waitUntil(timeoutMs = 5_000L) {
                var ready = false
                instrumentation.runOnMainSync {
                    val s = service.snapshotOverlayStateForTest()
                    val ball = service.floatingBallForTest()
                    ready = s.floatingBallAttached && ball != null && ball.width > 20 && ball.alpha > 0.5f
                }
                ready
            },
        )
        val beforeDrag = snapshotOnMain(service)
        instrumentation.runOnMainSync {
            val ball = requireNotNull(service.floatingBallForTest())
            val loc = IntArray(2)
            ball.getLocationOnScreen(loc)
            val sx = loc[0] + ball.width * 0.5f
            val sy = loc[1] + ball.height * 0.5f
            val dy = if (beforeDrag.ballY > beforeDrag.screenH / 2) -180f else 180f
            val down = SystemClock.uptimeMillis()
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_DOWN, down, down, sx, sy)
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_MOVE, down, down + 30L, sx, sy + dy * 0.5f)
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_MOVE, down, down + 60L, sx, sy + dy)
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_UP, down, down + 90L, sx, sy + dy)
        }
        assertTrue(
            "Dragging floating ball should relocate and persist portrait coordinates",
            waitUntil(timeoutMs = 4_000L) {
                val after = snapshotOnMain(service)
                abs(after.ballY - beforeDrag.ballY) >= 40
            },
        )
        val saved = Prefs(targetContext).resolveBallPosition(
            landscape = false,
            ballSize = 180,
            screenW = beforeDrag.screenW,
            screenH = beforeDrag.screenH,
        )
        assertNotNull("Relocated floating ball position should be persisted in Prefs", saved)
    }

    @Test
    fun radialMenuLifecycleRepeatableKeepOpenRotationSwitchAndCleanDismiss() {
        Prefs(targetContext).apply {
            minimized = true
            ballRadialInteractionMode = BallRadialInteractionMode.HYBRID
            ballRadialKeepOpenRepeatable = true
            ballRadialSlotCount = 4
            setBallRadialSlotAction(0, PadAction.VOLUME_UP)
            setBallRadialSlotAction(1, PadAction.ROTATION_CONTROL)
            setBallRadialSlotAction(2, PadAction.MINIMIZE)
            setBallRadialSlotAction(3, PadAction.HOME)
        }
        val service = enableAccessibilityService()
        assertTrue(
            "Floating ball should attach before opening radial menu",
            waitUntil(timeoutMs = 5_000L) { snapshotOnMain(service).floatingBallAttached },
        )

        // 1. Open QUICK_TOOLS in tap mode
        instrumentation.runOnMainSync {
            service.openRadialMenuForTest(dragSession = false, kind = RadialMenuKind.QUICK_TOOLS)
        }
        assertTrue(
            "Radial QUICK_TOOLS overlay should open and attach",
            waitUntil(timeoutMs = 4_000L) {
                val s = snapshotOnMain(service)
                s.radialOpen && s.radialOverlayAttached && s.radialKind == RadialMenuKind.QUICK_TOOLS
            },
        )

        // 2. Tapping repeatable VOLUME_UP item keeps radial menu open
        instrumentation.runOnMainSync {
            val actions = service.radialActionsForTest()
            val views = service.radialItemButtonViewsForTest()
            val volIdx = actions.indexOf(PadAction.VOLUME_UP)
            assertTrue("Expected VOLUME_UP in radial actions: $actions", volIdx >= 0)
            views[volIdx].performClick()
        }
        SystemClock.sleep(200L)
        val afterRepeatable = snapshotOnMain(service)
        assertTrue("Repeatable radial action should keep menu open", afterRepeatable.radialOpen)
        assertTrue("Radial overlay should remain attached", afterRepeatable.radialOverlayAttached)

        // 3. Tapping ROTATION_CONTROL switches seamlessly into rotation sub-menu
        instrumentation.runOnMainSync {
            val actions = service.radialActionsForTest()
            val views = service.radialItemButtonViewsForTest()
            val rotIdx = actions.indexOf(PadAction.ROTATION_CONTROL)
            assertTrue("Expected ROTATION_CONTROL in radial actions: $actions", rotIdx >= 0)
            views[rotIdx].performClick()
        }
        assertTrue(
            "Radial menu should switch seamlessly to ROTATION_CONTROL",
            waitUntil(timeoutMs = 4_000L) {
                val s = snapshotOnMain(service)
                s.radialOpen && s.radialOverlayAttached && s.radialKind == RadialMenuKind.ROTATION_CONTROL
            },
        )

        // 4. Dismissing radial menu detaches overlay cleanly with zero leaked windows
        instrumentation.runOnMainSync {
            service.dismissRadialMenuForTest(immediate = false)
        }
        assertTrue(
            "Radial overlay should detach completely after dismiss",
            waitUntil(timeoutMs = 4_000L) {
                val s = snapshotOnMain(service)
                !s.radialOpen && !s.radialOverlayAttached
            },
        )

        // 5. Re-open QUICK_TOOLS and tap MINIMIZE -> dismisses radial menu and expands full panel
        instrumentation.runOnMainSync {
            service.openRadialMenuForTest(dragSession = false, kind = RadialMenuKind.QUICK_TOOLS)
        }
        assertTrue(waitUntil(timeoutMs = 4_000L) { snapshotOnMain(service).radialOverlayAttached })
        instrumentation.runOnMainSync {
            val actions = service.radialActionsForTest()
            val views = service.radialItemButtonViewsForTest()
            val minIdx = actions.indexOf(PadAction.MINIMIZE)
            assertTrue("Expected MINIMIZE in radial actions: $actions", minIdx >= 0)
            views[minIdx].performClick()
        }
        assertTrue(
            "Tapping MINIMIZE from radial menu should dismiss menu and expand full panel",
            waitUntil(timeoutMs = 5_000L) {
                val s = snapshotOnMain(service)
                !s.radialOpen && !s.radialOverlayAttached && s.isFullPanelVisible && s.cursorVisible
            },
        )
        assertFalse(Prefs(targetContext).minimized)
    }

    @Test
    fun radialMenuDragSessionOpensAndImmediateDismissCleansUp() {
        Prefs(targetContext).apply {
            minimized = true
            ballRadialInteractionMode = BallRadialInteractionMode.DRAG_ONLY
        }
        val service = enableAccessibilityService()
        assertTrue(waitUntil(timeoutMs = 5_000L) { snapshotOnMain(service).floatingBallAttached })

        instrumentation.runOnMainSync {
            service.openRadialMenuForTest(dragSession = true, kind = RadialMenuKind.QUICK_TOOLS)
        }
        assertTrue(
            "Drag-session radial menu should attach with radialDragSession = true",
            waitUntil(timeoutMs = 4_000L) {
                val s = snapshotOnMain(service)
                s.radialOpen && s.radialOverlayAttached && s.radialDragSession
            },
        )
        assertEquals(RadialMenuKind.QUICK_TOOLS, snapshotOnMain(service).radialKind)

        instrumentation.runOnMainSync {
            service.dismissRadialMenuForTest(immediate = true)
        }
        val after = snapshotOnMain(service)
        assertFalse("Immediate dismiss must close radial state", after.radialOpen)
        assertFalse("Immediate dismiss must detach radial overlay", after.radialOverlayAttached)
    }
}
