package io.github.opentouchpad.e2e

import android.os.SystemClock
import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.opentouchpad.BallLongSwipeMode
import io.github.opentouchpad.BallRadialInteractionMode
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.Prefs
import io.github.opentouchpad.TouchpadService
import io.github.opentouchpad.service.RadialMenuKind
import java.util.concurrent.atomic.AtomicReference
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
            landscape = beforeDrag.isLandscape,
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

    private fun waitForBallReady(service: TouchpadService, timeoutMs: Long = 5_000L): Boolean =
        waitUntil(timeoutMs = timeoutMs) {
            var ready = false
            instrumentation.runOnMainSync {
                val s = service.snapshotOverlayStateForTest()
                val ball = service.floatingBallForTest()
                ready = s.floatingBallAttached && ball != null && ball.width > 20 && ball.alpha > 0.5f
            }
            ready
        }

    @Test
    fun radialMenuContinuousFingerDragHoverExecutesAndCenterReleaseTransitionsToTapMode() {
        Prefs(targetContext).apply {
            minimized = true
            ballGesturesEnabled = true
            ballRadialInteractionMode = BallRadialInteractionMode.HYBRID
            ballActionSingleTap = PadAction.NONE
            ballActionDoubleTap = PadAction.NONE
            ballActionHeavyPress = PadAction.QUICK_TOOLS
            ballActionLongPress = PadAction.NONE
            ballHeavyPressMs = 150
            ballRadialSlotCount = 4
            setBallRadialSlotAction(0, PadAction.MINIMIZE)
            setBallRadialSlotAction(1, PadAction.VOLUME_UP)
            setBallRadialSlotAction(2, PadAction.HOME)
            setBallRadialSlotAction(3, PadAction.BACK)
        }
        val service = enableAccessibilityService()
        assertTrue("Floating ball should be ready", waitForBallReady(service))

        // 1. Hold ball past heavyPressMs -> radial opens in drag session -> lift at center -> HYBRID transitions to tap mode
        val down1 = SystemClock.uptimeMillis()
        val loc1 = IntArray(2)
        val center1 = FloatArray(2)
        instrumentation.runOnMainSync {
            val ball = requireNotNull(service.floatingBallForTest())
            ball.getLocationOnScreen(loc1)
            center1[0] = loc1[0] + ball.width * 0.5f
            center1[1] = loc1[1] + ball.height * 0.5f
            dispatchScreenTouch(ball, loc1, MotionEvent.ACTION_DOWN, down1, down1, center1[0], center1[1])
        }
        assertTrue(
            "Heavy press on ball should open radial menu in drag session",
            waitUntil(timeoutMs = 3_000L, stepMs = 40L) {
                val s = snapshotOnMain(service)
                s.radialOpen && s.radialOverlayAttached && s.radialDragSession
            },
        )
        instrumentation.runOnMainSync {
            val ball = requireNotNull(service.floatingBallForTest())
            dispatchScreenTouch(ball, loc1, MotionEvent.ACTION_UP, down1, SystemClock.uptimeMillis(), center1[0], center1[1])
        }
        assertTrue(
            "HYBRID empty-center release should keep radial menu open in tap mode (state=${snapshotOnMain(service)})",
            waitUntil(timeoutMs = 3_000L, stepMs = 40L) {
                val s = snapshotOnMain(service)
                s.radialOpen && s.radialOverlayAttached && !s.radialDragSession
            },
        )
        instrumentation.runOnMainSync { service.dismissRadialMenuForTest(immediate = true) }
        assertTrue(waitUntil { !snapshotOnMain(service).radialOpen && !snapshotOnMain(service).radialOverlayAttached })
        assertTrue(waitForBallReady(service))

        // 2. Hold ball -> radial opens in drag session -> slide finger onto MINIMIZE item -> lift executes MINIMIZE and expands panel
        val down2 = SystemClock.uptimeMillis()
        val loc2 = IntArray(2)
        val center2 = FloatArray(2)
        instrumentation.runOnMainSync {
            val ball = requireNotNull(service.floatingBallForTest())
            ball.getLocationOnScreen(loc2)
            center2[0] = loc2[0] + ball.width * 0.5f
            center2[1] = loc2[1] + ball.height * 0.5f
            dispatchScreenTouch(ball, loc2, MotionEvent.ACTION_DOWN, down2, down2, center2[0], center2[1])
        }
        assertTrue(
            "Second heavy press should open radial menu in drag session",
            waitUntil(timeoutMs = 3_000L, stepMs = 40L) {
                val s = snapshotOnMain(service)
                s.radialOpen && s.radialOverlayAttached && s.radialDragSession
            },
        )
        // Wait for radial entrance animation & layout so item view coordinates settle at resting positions
        SystemClock.sleep(260L)
        val targetItemCenter = AtomicReference<Pair<Float, Float>?>(null)
        instrumentation.runOnMainSync {
            val actions = service.radialActionsForTest()
            val views = service.radialItemButtonViewsForTest()
            val idx = actions.indexOf(PadAction.MINIMIZE)
            assertTrue("Expected MINIMIZE in radial actions: $actions", idx in views.indices)
            val itemView = views[idx]
            val itemLoc = IntArray(2)
            itemView.getLocationOnScreen(itemLoc)
            val tx = itemLoc[0] + itemView.width * 0.5f
            val ty = itemLoc[1] + itemView.height * 0.5f
            targetItemCenter.set(tx to ty)

            val ball = requireNotNull(service.floatingBallForTest())
            val now = SystemClock.uptimeMillis()
            for (step in 1..4) {
                val frac = step / 4f
                val mx = center2[0] + (tx - center2[0]) * frac
                val my = center2[1] + (ty - center2[1]) * frac
                dispatchScreenTouch(ball, loc2, MotionEvent.ACTION_MOVE, down2, now + step * 12L, mx, my)
            }
            dispatchScreenTouch(ball, loc2, MotionEvent.ACTION_UP, down2, now + 70L, tx, ty)
        }
        assertNotNull(targetItemCenter.get())
        assertTrue(
            "Releasing continuous drag over radial MINIMIZE item should dismiss radial menu and expand full panel (state=${snapshotOnMain(service)})",
            waitUntil(timeoutMs = 5_000L) {
                val s = snapshotOnMain(service)
                !s.radialOpen && !s.radialOverlayAttached && s.isFullPanelVisible && s.cursorVisible
            },
        )
        assertFalse(Prefs(targetContext).minimized)
    }

    @Test
    fun floatingBallGestureModeSupportsDoubleTapLongSwipeAndLongPressMoveDrag() {
        Prefs(targetContext).apply {
            minimized = true
            ballGesturesEnabled = true
            ballActionSingleTap = PadAction.NONE
            ballActionDoubleTap = PadAction.MINIMIZE
            ballActionHeavyPress = PadAction.NONE
            ballActionLongPress = PadAction.MOVE_BALL
            ballLongPressMs = 200
            ballLongSwipeMode = BallLongSwipeMode.DISTANCE
            ballLongSwipeDistanceDp = 64
            ballActionSwipeUp = PadAction.NONE
            ballActionLongSwipeUp = PadAction.MINIMIZE
        }
        val service = enableAccessibilityService()
        assertTrue("Floating ball should be ready for gesture-mode interactions", waitForBallReady(service))

        // 1. Double-tap on floating ball triggers ballActionDoubleTap (MINIMIZE -> expands panel)
        instrumentation.runOnMainSync {
            val ball = requireNotNull(service.floatingBallForTest())
            val loc = IntArray(2)
            ball.getLocationOnScreen(loc)
            val cx = loc[0] + ball.width * 0.5f
            val cy = loc[1] + ball.height * 0.5f
            val t1 = SystemClock.uptimeMillis()
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_DOWN, t1, t1, cx, cy)
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_UP, t1, t1 + 25L, cx, cy)
            val t2 = t1 + 75L
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_DOWN, t2, t2, cx, cy)
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_UP, t2, t2 + 25L, cx, cy)
        }
        assertTrue(
            "Double-tap on floating ball should expand full panel",
            waitUntil(timeoutMs = 5_000L) {
                val s = snapshotOnMain(service)
                s.isFullPanelVisible && !s.floatingBallAttached && s.cursorVisible
            },
        )

        // 2. Minimize back and perform distance-mode long upward swipe (> 64dp) -> triggers ballActionLongSwipeUp (MINIMIZE)
        instrumentation.runOnMainSync { service.toggleMinimize() }
        assertTrue("Floating ball should re-attach for long-swipe test", waitForBallReady(service))
        instrumentation.runOnMainSync {
            val ball = requireNotNull(service.floatingBallForTest())
            val loc = IntArray(2)
            ball.getLocationOnScreen(loc)
            val cx = loc[0] + ball.width * 0.5f
            val cy = loc[1] + ball.height * 0.5f
            val longDistPx = 110f * targetContext.resources.displayMetrics.density
            val down = SystemClock.uptimeMillis()
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_DOWN, down, down, cx, cy)
            for (step in 1..6) {
                val frac = step / 6f
                dispatchScreenTouch(ball, loc, MotionEvent.ACTION_MOVE, down, down + step * 16L, cx, cy - longDistPx * frac)
            }
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_UP, down, down + 120L, cx, cy - longDistPx)
        }
        assertTrue(
            "Long upward swipe bound to MINIMIZE (with short swipe = NONE) should expand full panel",
            waitUntil(timeoutMs = 5_000L) {
                val s = snapshotOnMain(service)
                s.isFullPanelVisible && !s.floatingBallAttached && s.cursorVisible
            },
        )

        // 3. Minimize back and perform long-press (200ms) -> MOVE_BALL drag with ballGesturesEnabled = true
        instrumentation.runOnMainSync { service.toggleMinimize() }
        assertTrue("Floating ball should re-attach for long-press drag test", waitForBallReady(service))
        val beforeDrag = snapshotOnMain(service)
        val loc3 = IntArray(2)
        val start3 = FloatArray(2)
        val down3 = SystemClock.uptimeMillis()
        instrumentation.runOnMainSync {
            val ball = requireNotNull(service.floatingBallForTest())
            ball.getLocationOnScreen(loc3)
            start3[0] = loc3[0] + ball.width * 0.5f
            start3[1] = loc3[1] + ball.height * 0.5f
            dispatchScreenTouch(ball, loc3, MotionEvent.ACTION_DOWN, down3, down3, start3[0], start3[1])
        }
        // Hold past ballLongPressMs (200ms) so gesture engine arms MOVE_BALL drag
        SystemClock.sleep(280L)
        val dy = if (beforeDrag.ballY > beforeDrag.screenH / 2) -180f else 180f
        instrumentation.runOnMainSync {
            val ball = requireNotNull(service.floatingBallForTest())
            val now = SystemClock.uptimeMillis()
            for (step in 1..4) {
                val frac = step / 4f
                dispatchScreenTouch(ball, loc3, MotionEvent.ACTION_MOVE, down3, now + step * 16L, start3[0], start3[1] + dy * frac)
            }
            dispatchScreenTouch(ball, loc3, MotionEvent.ACTION_UP, down3, now + 90L, start3[0], start3[1] + dy)
        }
        assertTrue(
            "Long-press MOVE_BALL drag with gestures enabled should relocate floating ball (before=${beforeDrag.ballY}, after=${snapshotOnMain(service).ballY})",
            waitUntil(timeoutMs = 4_000L) {
                abs(snapshotOnMain(service).ballY - beforeDrag.ballY) >= 40
            },
        )
        assertNotNull(
            "Long-press dragged floating ball coordinates must persist in Prefs",
            Prefs(targetContext).resolveBallPosition(
                landscape = beforeDrag.isLandscape,
                ballSize = 180,
                screenW = beforeDrag.screenW,
                screenH = beforeDrag.screenH,
            ),
        )
    }
}
