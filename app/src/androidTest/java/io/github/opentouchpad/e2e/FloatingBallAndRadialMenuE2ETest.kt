package io.github.opentouchpad.e2e

import android.content.Context
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.opentouchpad.BallLongSwipeMode
import io.github.opentouchpad.BallRadialInteractionMode
import io.github.opentouchpad.MainActivity
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.Prefs
import io.github.opentouchpad.SwipeDirection
import io.github.opentouchpad.TouchpadService
import io.github.opentouchpad.computePageTurnStroke
import io.github.opentouchpad.service.RadialMenuKind
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToInt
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

    private fun waitForFloatingBallReady(service: TouchpadService, message: String) {
        assertTrue(message, waitForBallReady(service))
        instrumentation.waitForIdleSync()
    }

    @Test
    fun floatingBallAccessibilityClickExpandsPanelAndNormalTouchDoesNotDoubleExecute() {
        Prefs(targetContext).apply {
            minimized = true
            ballGesturesEnabled = false
        }
        val service = enableAccessibilityService()
        waitForFloatingBallReady(service, "Floating ball should attach and finish entrance in simple mode")

        // 1. Standard accessibility ACTION_CLICK expands the panel reliably.
        var a11yClicked = false
        instrumentation.runOnMainSync {
            val ball = requireNotNull(service.floatingBallForTest())
            a11yClicked = ball.performAccessibilityAction(
                android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK,
                null,
            )
        }
        assertTrue("Floating ball ACTION_CLICK should succeed", a11yClicked)
        assertTrue(
            "ACTION_CLICK on floating ball should expand the full panel",
            waitUntil(timeoutMs = 5_000L) {
                val s = snapshotOnMain(service)
                s.isFullPanelVisible && !s.floatingBallAttached
            },
        )

        // 2. Normal touch tap in simple mode must expand ONCE (not toggle minimize twice back to ball).
        instrumentation.runOnMainSync { service.toggleMinimize() }
        waitForFloatingBallReady(service, "Floating ball should re-attach and finish entrance before simple tap")
        instrumentation.runOnMainSync {
            val ball = requireNotNull(service.floatingBallForTest())
            val loc = IntArray(2)
            ball.getLocationOnScreen(loc)
            val cx = loc[0] + ball.width * 0.5f
            val cy = loc[1] + ball.height * 0.5f
            val down = SystemClock.uptimeMillis()
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_DOWN, down, down, cx, cy)
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_UP, down, down + 40L, cx, cy)
        }
        assertTrue(
            "Single touch tap in simple mode must expand panel once",
            waitUntil(timeoutMs = 5_000L) {
                val s = snapshotOnMain(service)
                s.isFullPanelVisible && !s.floatingBallAttached
            },
        )
        SystemClock.sleep(300L)
        assertTrue("Panel must remain expanded after single touch tap", snapshotOnMain(service).isFullPanelVisible)

        // 3. Gesture mode single-tap custom action (QUICK_TOOLS) must ACTUALLY execute once
        //    via real ball touch (opening and keeping QUICK_TOOLS attached) and must NOT
        //    double-toggle it closed or expand the full panel via OnClickListener.
        Prefs(targetContext).apply {
            ballGesturesEnabled = true
            ballActionSingleTap = PadAction.QUICK_TOOLS
            ballActionDoubleTap = PadAction.NONE
        }
        instrumentation.runOnMainSync {
            service.reload()
            service.toggleMinimize()
        }
        waitForFloatingBallReady(service, "Floating ball should re-attach and finish entrance before custom tap")
        val beforeCustomTap = snapshotOnMain(service)
        assertFalse("Radial menu should be closed before custom tap", beforeCustomTap.radialOpen)
        assertFalse("Radial overlay should be detached before custom tap", beforeCustomTap.radialOverlayAttached)
        assertTrue(beforeCustomTap.floatingBallAttached && !beforeCustomTap.isFullPanelVisible)

        instrumentation.runOnMainSync {
            val ball = requireNotNull(service.floatingBallForTest())
            val loc = IntArray(2)
            ball.getLocationOnScreen(loc)
            val cx = loc[0] + ball.width * 0.5f
            val cy = loc[1] + ball.height * 0.5f
            val down = SystemClock.uptimeMillis()
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_DOWN, down, down, cx, cy)
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_UP, down, down + 40L, cx, cy)
        }
        assertTrue(
            "Custom single-tap QUICK_TOOLS action must open and attach the radial menu",
            waitUntil(timeoutMs = 4_000L) {
                val s = snapshotOnMain(service)
                s.radialOpen &&
                    s.radialKind == RadialMenuKind.QUICK_TOOLS &&
                    s.radialOverlayAttached &&
                    s.floatingBallAttached &&
                    !s.isFullPanelVisible
            },
        )
        SystemClock.sleep(350L)
        val afterCustomTap = snapshotOnMain(service)
        assertTrue(
            "QUICK_TOOLS must stay open (executed once, not double-toggled closed) and panel must not expand",
            afterCustomTap.radialOpen &&
                afterCustomTap.radialKind == RadialMenuKind.QUICK_TOOLS &&
                afterCustomTap.radialOverlayAttached &&
                afterCustomTap.floatingBallAttached &&
                !afterCustomTap.isFullPanelVisible,
        )
        instrumentation.runOnMainSync {
            service.dismissRadialMenuForTest(immediate = true)
        }
    }

    @Test
    fun floatingBallCustomBackTapDismissesFocusedDialogOnceAndKeepsPanelCollapsed() {
        Prefs(targetContext).apply {
            minimized = true
            ballGesturesEnabled = true
            ballActionSingleTap = PadAction.BACK
            ballActionDoubleTap = PadAction.NONE
        }
        val service = enableAccessibilityService()
        waitForFloatingBallReady(service, "Phase 1 (ball init): floating ball must be attached, visible, and opaque")

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            var activityHasFocus = false
            var lastState: androidx.lifecycle.Lifecycle.State? = null
            val activityFocused = waitUntil(timeoutMs = 5_000L) {
                lastState = scenario.state
                scenario.onActivity { activity ->
                    activityHasFocus = activity.window?.decorView?.hasWindowFocus() == true
                }
                lastState == androidx.lifecycle.Lifecycle.State.RESUMED && activityHasFocus
            }
            assertTrue(
                "Phase 2 (activity focus): MainActivity must reach RESUMED with window focus " +
                    "(sdk=${android.os.Build.VERSION.SDK_INT}, state=$lastState, hasFocus=$activityHasFocus)",
                activityFocused,
            )
            instrumentation.waitForIdleSync()

            scenario.onActivity { activity ->
                activity.window.decorView.findViewWithTag<View>("card_header_about")?.performClick()
            }
            assertTrue(
                "Phase 3 (inflate about): btn_reset_all must be inflated after opening about card",
                waitUntil(timeoutMs = 4_000L) {
                    var found = false
                    scenario.onActivity { activity ->
                        found = activity.window.decorView.findViewWithTag<View>("btn_reset_all") != null
                    }
                    found
                },
            )
            scenario.onActivity { activity ->
                activity.window.decorView.findViewWithTag<View>("btn_reset_all")?.performClick()
            }

            var dialogShowing = false
            var dialogHasFocus = false
            val dialogFocused = waitUntil(timeoutMs = 5_000L) {
                scenario.onActivity { activity ->
                    val dialog = activity.activeDialogForTest
                    dialogShowing = dialog?.isShowing == true
                    dialogHasFocus = dialog?.window?.decorView?.hasWindowFocus() == true
                }
                dialogShowing && dialogHasFocus
            }
            assertTrue(
                "Phase 4 (dialog focus): confirmation dialog must be showing and hold window focus " +
                    "(sdk=${android.os.Build.VERSION.SDK_INT}, showing=$dialogShowing, dialogFocus=$dialogHasFocus)",
                dialogFocused,
            )
            instrumentation.waitForIdleSync()
            waitForFloatingBallReady(service, "Phase 4b (ball pre-tap): floating ball must stay ready over focused dialog")

            var preTapState = ""
            instrumentation.runOnMainSync {
                val ball = requireNotNull(service.floatingBallForTest())
                val snap = service.snapshotOverlayStateForTest()
                val loc = IntArray(2)
                ball.getLocationOnScreen(loc)
                preTapState = "sdk=${android.os.Build.VERSION.SDK_INT}, ballPos=(${loc[0]},${loc[1]}), " +
                    "size=${ball.width}x${ball.height}, alpha=${ball.alpha}, vis=${ball.visibility}, " +
                    "attached=${snap.floatingBallAttached}, fullPanel=${snap.isFullPanelVisible}"
                val cx = loc[0] + ball.width * 0.5f
                val cy = loc[1] + ball.height * 0.5f
                val down = SystemClock.uptimeMillis()
                dispatchScreenTouch(ball, loc, MotionEvent.ACTION_DOWN, down, down, cx, cy)
                dispatchScreenTouch(ball, loc, MotionEvent.ACTION_UP, down, down + 40L, cx, cy)
            }

            var postDialogShowing = true
            var postDialogFocus = true
            var postActivityFocus = false
            val dialogDismissed = waitUntil(timeoutMs = 5_000L) {
                scenario.onActivity { activity ->
                    val dialog = activity.activeDialogForTest
                    postDialogShowing = dialog?.isShowing == true
                    postDialogFocus = dialog?.window?.decorView?.hasWindowFocus() == true
                    postActivityFocus = activity.window?.decorView?.hasWindowFocus() == true
                }
                !postDialogShowing
            }
            assertTrue(
                "Phase 5 (dialog dismiss): single BACK tap on floating ball must dismiss focused dialog " +
                    "(preTap=[$preTapState], postDialogShowing=$postDialogShowing, postDialogFocus=$postDialogFocus, " +
                    "activityState=${scenario.state}, postActivityFocus=$postActivityFocus)",
                dialogDismissed,
            )

            val regainedFocus = waitUntil(timeoutMs = 5_000L) {
                if (scenario.state != androidx.lifecycle.Lifecycle.State.RESUMED) return@waitUntil false
                scenario.onActivity { activity ->
                    postActivityFocus = activity.window?.decorView?.hasWindowFocus() == true
                }
                postActivityFocus
            }
            assertTrue(
                "Phase 6 (activity regain focus): MainActivity must stay RESUMED and regain window focus " +
                    "after single BACK (preTap=[$preTapState], state=${scenario.state}, activityFocus=$postActivityFocus)",
                regainedFocus,
            )
            instrumentation.waitForIdleSync()
            assertEquals(
                "Phase 6b (single execution): BACK must execute once without moving MainActivity to background " +
                    "(preTap=[$preTapState])",
                androidx.lifecycle.Lifecycle.State.RESUMED,
                scenario.state,
            )
            val afterBack = snapshotOnMain(service)
            assertTrue(
                "Phase 7 (panel collapsed): floating ball BACK tap must keep ball attached and panel collapsed " +
                    "(preTap=[$preTapState], ballAttached=${afterBack.floatingBallAttached}, fullPanel=${afterBack.isFullPanelVisible})",
                afterBack.floatingBallAttached && !afterBack.isFullPanelVisible,
            )
        }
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
                ready = s.floatingBallAttached &&
                    ball != null &&
                    ball.isAttachedToWindow &&
                    ball.visibility == View.VISIBLE &&
                    ball.width > 20 &&
                    ball.height > 20 &&
                    ball.alpha > 0.5f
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
    fun changingAccentAndBallColorsKeepsTheAttachedWindow() {
        val prefs = Prefs(targetContext).apply {
            minimized = true
            floatingBallColor = 0
            dynamicColor = false
        }
        val service = enableAccessibilityService()
        assertTrue(waitForBallReady(service))
        instrumentation.runOnMainSync {
            val ball = requireNotNull(service.floatingBallForTest())
            val token = requireNotNull(ball.windowToken)
            val alpha = ball.alpha
            for (color in listOf(0xFF141413.toInt(), 0xFFFAF9F5.toInt())) {
                prefs.uiAccentColor = color
                service.updateThemeAppearance()
                assertTrue(service.floatingBallForTest() === ball && ball.windowToken === token)
                assertTrue(ball.alpha == alpha)
            }
            prefs.floatingBallColor = 0xFFC96442.toInt()
            service.updateBallColor()
            assertTrue(service.floatingBallForTest() === ball && ball.windowToken === token)
            assertTrue(ball.alpha == alpha)
        }
    }

    @Test
    fun mismatchedReleaseCancelsPulledBallWithoutCommittingLongSwipe() {
        Prefs(targetContext).apply {
            minimized = true
            ballGesturesEnabled = true
            ballLongSwipeMode = BallLongSwipeMode.DISTANCE
            ballLongSwipeDistanceDp = 64
            ballActionLongSwipeUp = PadAction.MINIMIZE
        }
        val service = enableAccessibilityService()
        assertTrue(waitForBallReady(service))
        instrumentation.runOnMainSync {
            val ball = requireNotNull(service.floatingBallForTest())
            val loc = IntArray(2)
            ball.getLocationOnScreen(loc)
            val x = loc[0] + ball.width * 0.5f
            val y = loc[1] + ball.height * 0.5f
            val end = y - 110f * targetContext.resources.displayMetrics.density
            val t = SystemClock.uptimeMillis()
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_DOWN, t, t, x, y)
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_MOVE, t, t + 16, x, end)
            assertTrue(ball.isPressed)
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_UP, t + 1, t + 32, x, end)
            assertFalse(ball.isPressed)
            assertTrue(service.floatingBallForTest() === ball)
        }
    }

    @Test
    fun mismatchedPointerUpAndStaleReleaseObeyStreamGuardsAcrossRepeatableActions() {
        val repeatableActions = listOf(PadAction.VOLUME_DOWN, PadAction.VOLUME_UP, PadAction.BACK)
        Prefs(targetContext).apply {
            minimized = true
            ballGesturesEnabled = true
            ballLongSwipeMode = BallLongSwipeMode.DISTANCE
            ballLongSwipeDistanceDp = 64
            ballActionSwipeUp = PadAction.NONE
            ballActionSwipeDown = PadAction.NONE
            ballActionLongSwipeUp = PadAction.MINIMIZE
            ballLongSwipeRepeatDown = true
        }
        val service = enableAccessibilityService()
        assertTrue(waitForBallReady(service))

        // 1. Stale ACTION_UP with eventTime < streamStartTime must be ignored (must not cancel active touch)
        instrumentation.runOnMainSync {
            val ball = requireNotNull(service.floatingBallForTest())
            val loc = IntArray(2)
            ball.getLocationOnScreen(loc)
            val cx = loc[0] + ball.width * 0.5f
            val cy = loc[1] + ball.height * 0.5f
            val endY = cy - 110f * targetContext.resources.displayMetrics.density
            val t = SystemClock.uptimeMillis()
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_DOWN, t, t, cx, cy)
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_MOVE, t, t + 16L, cx, endY)
            assertTrue(ball.isPressed)
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_UP, t - 50L, t - 10L, cx, endY)
            assertTrue("Stale older-stream ACTION_UP must not cancel active touch", ball.isPressed)
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_CANCEL, t, t + 32L, cx, endY)
            assertFalse(ball.isPressed)
            assertTrue(service.floatingBallForTest() === ball)
        }

        // 2. Across all repeatable actions, mismatched non-active POINTER_UP is ignored while active POINTER_UP cancels
        for (action in repeatableActions) {
            Prefs(targetContext).apply {
                ballActionLongSwipeDown = action
                ballLongSwipeRepeatDown = true
            }
            instrumentation.runOnMainSync { service.reload() }
            assertTrue("Ball should be ready for $action", waitForBallReady(service))

            instrumentation.runOnMainSync {
                val ball = requireNotNull(service.floatingBallForTest())
                val loc = IntArray(2)
                ball.getLocationOnScreen(loc)
                val cx = loc[0] + ball.width * 0.5f
                val cy = loc[1] + ball.height * 0.5f
                val endY = cy + 110f * targetContext.resources.displayMetrics.density
                val t = SystemClock.uptimeMillis()
                dispatchScreenTouch(ball, loc, MotionEvent.ACTION_DOWN, t, t, cx, cy)
                dispatchScreenTouch(ball, loc, MotionEvent.ACTION_MOVE, t, t + 16L, cx, endY)
                assertTrue("Ball should stay pressed while repeating $action", ball.isPressed)

                val props = arrayOf(
                    MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER },
                    MotionEvent.PointerProperties().apply { id = 1; toolType = MotionEvent.TOOL_TYPE_FINGER },
                )
                val coords = arrayOf(
                    MotionEvent.PointerCoords().apply { x = cx; y = endY; pressure = 1f; size = 1f },
                    MotionEvent.PointerCoords().apply { x = cx + 40f; y = endY; pressure = 1f; size = 1f },
                )
                val nonActiveUp = MotionEvent.obtain(
                    t + 1L,
                    t + 24L,
                    MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    2,
                    props,
                    coords,
                    0, 0, 1f, 1f, 0, 0, 0, 0,
                )
                try {
                    nonActiveUp.offsetLocation(-loc[0].toFloat(), -loc[1].toFloat())
                    ball.dispatchTouchEvent(nonActiveUp)
                } finally {
                    nonActiveUp.recycle()
                }
                assertTrue("Mismatched non-active POINTER_UP must be ignored for $action", ball.isPressed)

                val activeUp = MotionEvent.obtain(
                    t + 1L,
                    t + 32L,
                    MotionEvent.ACTION_POINTER_UP or (0 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    2,
                    props,
                    coords,
                    0, 0, 1f, 1f, 0, 0, 0, 0,
                )
                try {
                    activeUp.offsetLocation(-loc[0].toFloat(), -loc[1].toFloat())
                    ball.dispatchTouchEvent(activeUp)
                } finally {
                    activeUp.recycle()
                }
                assertFalse("Mismatched active POINTER_UP must cancel repeat for $action", ball.isPressed)
                assertTrue(service.floatingBallForTest() === ball)
            }
            SystemClock.sleep(260L)
            val snap = snapshotOnMain(service)
            assertTrue("Ball should stay attached after cancel for $action", snap.floatingBallAttached)
            assertFalse("Pass-through should remain inactive after cancel for $action", snap.passThroughActive)
        }
    }

    @Test
    fun floatingBallDetachDuringPulledRepeatCancelsStateAndRestoresAnchorParams() {
        Prefs(targetContext).apply {
            minimized = true
            ballGesturesEnabled = true
            ballLongSwipeMode = BallLongSwipeMode.DISTANCE
            ballLongSwipeDistanceDp = 64
            ballActionLongSwipeUp = PadAction.VOLUME_UP
            ballLongSwipeRepeatUp = true
        }
        val service = enableAccessibilityService()
        assertTrue(waitForBallReady(service))

        instrumentation.runOnMainSync {
            val ball = requireNotNull(service.floatingBallForTest())
            val loc = IntArray(2)
            ball.getLocationOnScreen(loc)
            val cx = loc[0] + ball.width * 0.5f
            val cy = loc[1] + ball.height * 0.5f
            val endY = cy - 110f * targetContext.resources.displayMetrics.density
            val t = SystemClock.uptimeMillis()
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_DOWN, t, t, cx, cy)
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_MOVE, t, t + 16L, cx, endY)
            assertTrue(ball.isPressed)
        }
        assertTrue(
            "Pulled swipe should offset ball window before detach",
            waitUntil(timeoutMs = 2_000L, stepMs = 30L) {
                val s = snapshotOnMain(service)
                s.panelY != s.ballY
            },
        )
        instrumentation.runOnMainSync {
            val ball = requireNotNull(service.floatingBallForTest())
            val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.removeViewImmediate(ball)
            assertFalse("Window detach must clear pressed visual immediately", ball.isPressed)
            val afterDetach = service.snapshotOverlayStateForTest()
            assertEquals("Window detach must restore panelX to anchor", afterDetach.ballX, afterDetach.panelX)
            assertEquals("Window detach must restore panelY to anchor", afterDetach.ballY, afterDetach.panelY)
            service.reload()
        }
        assertTrue("Floating ball should recover cleanly after reload", waitForBallReady(service))
    }

    @Test
    fun floatingBallLongSwipeAllPageTurnActionsIsolateSelfInjection() {
        Prefs(targetContext).apply {
            minimized = true
            ballGesturesEnabled = true
            ballActionSingleTap = PadAction.NONE
            ballActionDoubleTap = PadAction.NONE
            ballActionSwipeUp = PadAction.NONE
            ballActionSwipeDown = PadAction.NONE
            ballActionSwipeLeft = PadAction.NONE
            ballActionSwipeRight = PadAction.NONE
            ballLongSwipeMode = BallLongSwipeMode.DISTANCE
            ballLongSwipeDistanceDp = 64
            ballActionLongSwipeRight = PadAction.PAGE_LEFT
            ballActionLongSwipeLeft = PadAction.PAGE_RIGHT
            ballActionLongSwipeDown = PadAction.PAGE_UP
            ballActionLongSwipeUp = PadAction.PAGE_DOWN
        }
        val service = enableAccessibilityService()
        assertTrue(waitForBallReady(service))

        val completedGestures = AtomicInteger(0)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val content = activity.findViewById<ViewGroup>(android.R.id.content)
                content.addView(
                    object : View(activity) {
                        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                            if (event.actionMasked == MotionEvent.ACTION_UP ||
                                event.actionMasked == MotionEvent.ACTION_CANCEL
                            ) {
                                completedGestures.incrementAndGet()
                            }
                            return true
                        }
                    },
                    FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
                )
            }
            instrumentation.waitForIdleSync()
            SystemClock.sleep(150L)

            val longDistPx = 110f * targetContext.resources.displayMetrics.density
            val cases = listOf(
                Triple(SwipeDirection.LEFT, longDistPx, 0f),
                Triple(SwipeDirection.RIGHT, -longDistPx, 0f),
                Triple(SwipeDirection.UP, 0f, longDistPx),
                Triple(SwipeDirection.DOWN, 0f, -longDistPx),
            )
            for ((pageDir, swipeDx, swipeDy) in cases) {
                val snap0 = snapshotOnMain(service)
                val stroke = requireNotNull(computePageTurnStroke(pageDir, snap0.screenW, snap0.screenH))
                val ballSize = snap0.panelW.coerceAtLeast(1)
                val targetX = (stroke.startX - ballSize * 0.5f).roundToInt()
                val targetY = (stroke.startY - ballSize * 0.5f).roundToInt()
                Prefs(targetContext).setBallPosition(
                    snap0.isLandscape,
                    targetX,
                    targetY,
                    snap0.screenW,
                    snap0.screenH,
                    ballSize,
                )
                instrumentation.runOnMainSync { service.reload() }
                assertTrue("Ball should re-attach on $pageDir start point", waitForBallReady(service))
                SystemClock.sleep(100L)
                completedGestures.set(0)

                instrumentation.runOnMainSync {
                    val ball = requireNotNull(service.floatingBallForTest())
                    val loc = IntArray(2)
                    ball.getLocationOnScreen(loc)
                    val cx = loc[0] + ball.width * 0.5f
                    val cy = loc[1] + ball.height * 0.5f
                    val t = SystemClock.uptimeMillis()
                    dispatchScreenTouch(ball, loc, MotionEvent.ACTION_DOWN, t, t, cx, cy)
                    for (step in 1..4) {
                        val frac = step / 4f
                        dispatchScreenTouch(
                            ball,
                            loc,
                            MotionEvent.ACTION_MOVE,
                            t,
                            t + step * 16L,
                            cx + swipeDx * frac,
                            cy + swipeDy * frac,
                        )
                    }
                    dispatchScreenTouch(ball, loc, MotionEvent.ACTION_UP, t, t + 80L, cx + swipeDx, cy + swipeDy)
                    assertTrue(
                        "Page turn $pageDir release must engage floating-ball pass-through immediately",
                        service.snapshotOverlayStateForTest().passThroughActive,
                    )
                }

                assertTrue(
                    "Page turn $pageDir should deliver injected stroke to underlying Activity",
                    waitUntil(timeoutMs = 4_000L) { completedGestures.get() >= 1 },
                )
                SystemClock.sleep(650L)
                assertEquals(
                    "Page turn $pageDir must fire once without self-triggering loop",
                    1,
                    completedGestures.get(),
                )
                assertTrue(
                    "Pass-through should restore cleanly after $pageDir",
                    waitUntil(timeoutMs = 3_000L) { !snapshotOnMain(service).passThroughActive },
                )
                assertTrue(
                    "Ball should settle back at anchor and not remain pressed after $pageDir",
                    waitUntil(timeoutMs = 3_000L) {
                        var settled = false
                        instrumentation.runOnMainSync {
                            val s = service.snapshotOverlayStateForTest()
                            val b = service.floatingBallForTest()
                            settled = b != null && !b.isPressed &&
                                abs(s.panelX - s.ballX) <= 2 && abs(s.panelY - s.ballY) <= 2
                        }
                        settled
                    },
                )
            }
        }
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

    @Test
    fun floatingBallUpdateAppearanceDirectionCancelAndFeedbackVisualsWorkCleanly() {
        Prefs(targetContext).apply {
            minimized = true
            ballGesturesEnabled = true
            ballGestureHintEnabled = true
            ballSwipeCancelOnOtherDirection = true
            ballSwipeCancelOnReturn = true
            ballLongSwipeMode = BallLongSwipeMode.HOLD
            ballLongSwipeHoldMs = 200
            ballHeavyPressMs = 150
            ballLongPressMs = 340
            ballActionSwipeUp = PadAction.VOLUME_UP
            ballActionLongSwipeUp = PadAction.VOLUME_DOWN
            ballActionSwipeRight = PadAction.BACK
            ballActionHeavyPress = PadAction.HOME
            ballActionLongPress = PadAction.BACK
            floatingBallSizeDp = 64
            floatingBallColor = 0
        }
        val service = enableAccessibilityService()
        assertTrue(
            "Floating ball should attach and finish entrance",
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

        // 1. Exercise updateBallAppearance across size change + dark & light color changes
        instrumentation.runOnMainSync {
            val prefs = Prefs(targetContext)
            prefs.floatingBallSizeDp = 76
            prefs.floatingBallColor = 0xFF228866.toInt()
            service.updateBallAppearance()
            prefs.floatingBallColor = 0xFFFAF9F5.toInt()
            service.updateBallAppearance()
            // No-op re-call with unchanged size & color hits fast ring-reset branch
            service.updateBallAppearance()
        }
        instrumentation.waitForIdleSync()

        val density = targetContext.resources.displayMetrics.density

        // 2. Swipe UP past short threshold then turn sharply RIGHT -> triggers enterDirectionCancelledVisual
        instrumentation.runOnMainSync {
            val ball = requireNotNull(service.floatingBallForTest())
            val loc = IntArray(2)
            ball.getLocationOnScreen(loc)
            val cx = loc[0] + ball.width * 0.5f
            val cy = loc[1] + ball.height * 0.5f
            val down = SystemClock.uptimeMillis()
            val upPx = 56f * density
            val turnPx = 140f * density
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_DOWN, down, down, cx, cy)
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_MOVE, down, down + 20L, cx, cy - upPx)
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_MOVE, down, down + 45L, cx + turnPx, cy - upPx)
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_UP, down, down + 70L, cx + turnPx, cy - upPx)
        }
        instrumentation.waitForIdleSync()

        // 3. Swipe UP and hold past ballLongSwipeHoldMs -> triggers animateLongSwipeHoldPop
        val holdLoc = IntArray(2)
        val holdStart = FloatArray(2)
        var holdDown = 0L
        instrumentation.runOnMainSync {
            val ball = requireNotNull(service.floatingBallForTest())
            ball.getLocationOnScreen(holdLoc)
            holdStart[0] = holdLoc[0] + ball.width * 0.5f
            holdStart[1] = holdLoc[1] + ball.height * 0.5f
            holdDown = SystemClock.uptimeMillis()
            dispatchScreenTouch(ball, holdLoc, MotionEvent.ACTION_DOWN, holdDown, holdDown, holdStart[0], holdStart[1])
            dispatchScreenTouch(ball, holdLoc, MotionEvent.ACTION_MOVE, holdDown, holdDown + 20L, holdStart[0], holdStart[1] - 56f * density)
        }
        SystemClock.sleep(280L)
        instrumentation.runOnMainSync {
            val ball = requireNotNull(service.floatingBallForTest())
            dispatchScreenTouch(ball, holdLoc, MotionEvent.ACTION_UP, holdDown, SystemClock.uptimeMillis(), holdStart[0], holdStart[1] - 56f * density)
        }
        instrumentation.waitForIdleSync()

        // 4. Press and hold stationary through heavyPress (150ms) and longPress (340ms) -> triggers feedback visuals
        val pressLoc = IntArray(2)
        val pressCenter = FloatArray(2)
        var pressDown = 0L
        instrumentation.runOnMainSync {
            val ball = requireNotNull(service.floatingBallForTest())
            ball.getLocationOnScreen(pressLoc)
            pressCenter[0] = pressLoc[0] + ball.width * 0.5f
            pressCenter[1] = pressLoc[1] + ball.height * 0.5f
            pressDown = SystemClock.uptimeMillis()
            dispatchScreenTouch(ball, pressLoc, MotionEvent.ACTION_DOWN, pressDown, pressDown, pressCenter[0], pressCenter[1])
        }
        SystemClock.sleep(440L)
        instrumentation.runOnMainSync {
            val ball = requireNotNull(service.floatingBallForTest())
            dispatchScreenTouch(ball, pressLoc, MotionEvent.ACTION_UP, pressDown, SystemClock.uptimeMillis(), pressCenter[0], pressCenter[1])
        }
        instrumentation.waitForIdleSync()
        assertTrue(snapshotOnMain(service).floatingBallAttached)
    }

    @Test
    fun radialMenuTapOnlyModeUpdateAppearanceHubDragAndStandaloneMenuWorkCleanly() {
        Prefs(targetContext).apply {
            minimized = true
            ballRadialInteractionMode = BallRadialInteractionMode.TAP_ONLY
            ballRadialKeepOpenRepeatable = false
            ballRadialSlotCount = 4
            setBallRadialSlotAction(0, PadAction.VOLUME_UP)
            setBallRadialSlotAction(1, PadAction.VOLUME_DOWN)
            setBallRadialSlotAction(2, PadAction.BACK)
            setBallRadialSlotAction(3, PadAction.MINIMIZE)
        }
        val service = enableAccessibilityService()
        assertTrue(waitUntil(timeoutMs = 5_000L) { snapshotOnMain(service).floatingBallAttached })

        // 1. Open in TAP_ONLY mode, updateRadialMenuAppearance live, and tap an item via MotionEvent
        instrumentation.runOnMainSync {
            service.openRadialMenuForTest(dragSession = false)
        }
        assertTrue(
            "Radial menu should open in TAP_ONLY mode",
            waitUntil(timeoutMs = 4_000L) {
                val s = snapshotOnMain(service)
                s.radialOpen && s.radialOverlayAttached
            },
        )
        instrumentation.runOnMainSync {
            val prefs = Prefs(targetContext)
            prefs.ballRadialColor = 0xFF336699.toInt()
            prefs.ballRadialOpacityPercent = 88
            service.updateRadialMenuAppearance()
            prefs.ballRadialColor = io.github.opentouchpad.COLOR_DYNAMIC
            service.updateRadialMenuAppearance()
        }
        instrumentation.runOnMainSync {
            val item = service.radialItemButtonViewsForTest().first()
            val loc = IntArray(2)
            item.getLocationOnScreen(loc)
            val cx = loc[0] + item.width * 0.5f
            val cy = loc[1] + item.height * 0.5f
            val down = SystemClock.uptimeMillis()
            dispatchScreenTouch(item, loc, MotionEvent.ACTION_DOWN, down, down, cx, cy)
            dispatchScreenTouch(item, loc, MotionEvent.ACTION_MOVE, down, down + 16L, cx + 1f, cy + 1f)
            dispatchScreenTouch(item, loc, MotionEvent.ACTION_UP, down, down + 32L, cx + 1f, cy + 1f)
        }
        assertTrue(
            "Tapping item with keepOpenRepeatable=false should dismiss radial menu",
            waitUntil(timeoutMs = 4_000L) { !snapshotOnMain(service).radialOpen },
        )

        // 2. Open again in TAP_ONLY mode and tap center hub to close cleanly
        instrumentation.runOnMainSync { service.openRadialMenuForTest(dragSession = false) }
        assertTrue(waitUntil(timeoutMs = 4_000L) { snapshotOnMain(service).radialOpen })
        instrumentation.runOnMainSync {
            val hub = requireNotNull(service.radialHubViewForTest())
            val loc = IntArray(2)
            hub.getLocationOnScreen(loc)
            val cx = loc[0] + hub.width * 0.5f
            val cy = loc[1] + hub.height * 0.5f
            val down = SystemClock.uptimeMillis()
            dispatchScreenTouch(hub, loc, MotionEvent.ACTION_DOWN, down, down, cx, cy)
            dispatchScreenTouch(hub, loc, MotionEvent.ACTION_UP, down, down + 24L, cx, cy)
        }
        assertTrue(
            "Tapping hub in TAP_ONLY mode should dismiss radial menu",
            waitUntil(timeoutMs = 4_000L) { !snapshotOnMain(service).radialOpen },
        )

        // 3. Switch to HYBRID mode, open menu, drag directly from center hub onto an item and release
        Prefs(targetContext).ballRadialInteractionMode = BallRadialInteractionMode.HYBRID
        instrumentation.runOnMainSync {
            service.reload()
            service.openRadialMenuForTest(dragSession = false)
        }
        assertTrue(waitUntil(timeoutMs = 4_000L) { snapshotOnMain(service).radialOpen })
        instrumentation.runOnMainSync {
            val hub = requireNotNull(service.radialHubViewForTest())
            val item = service.radialItemButtonViewsForTest().first()
            val hubLoc = IntArray(2)
            val itemLoc = IntArray(2)
            hub.getLocationOnScreen(hubLoc)
            item.getLocationOnScreen(itemLoc)
            val sx = hubLoc[0] + hub.width * 0.5f
            val sy = hubLoc[1] + hub.height * 0.5f
            val tx = itemLoc[0] + item.width * 0.5f
            val ty = itemLoc[1] + item.height * 0.5f
            val down = SystemClock.uptimeMillis()
            dispatchScreenTouch(hub, hubLoc, MotionEvent.ACTION_DOWN, down, down, sx, sy)
            dispatchScreenTouch(hub, hubLoc, MotionEvent.ACTION_MOVE, down, down + 20L, (sx + tx) * 0.5f, (sy + ty) * 0.5f)
            dispatchScreenTouch(hub, hubLoc, MotionEvent.ACTION_MOVE, down, down + 40L, tx, ty)
            dispatchScreenTouch(hub, hubLoc, MotionEvent.ACTION_UP, down, down + 60L, tx, ty)
        }
        assertTrue(
            "Dragging from bound hub to item should execute and close cleanly",
            waitUntil(timeoutMs = 4_000L) { !snapshotOnMain(service).radialOpen },
        )

        // 4. Expand full panel and open standalone radial menu (!hasBoundBall -> standalone hub drawing & cancel)
        instrumentation.runOnMainSync { service.toggleMinimize() }
        assertTrue(waitUntil(timeoutMs = 4_000L) { snapshotOnMain(service).isFullPanelVisible })
        instrumentation.runOnMainSync { service.openRadialMenuForTest(dragSession = false) }
        assertTrue(
            "Standalone radial menu should mount without bound floating ball",
            waitUntil(timeoutMs = 4_000L) {
                val s = snapshotOnMain(service)
                s.radialOpen && s.radialOverlayAttached
            },
        )
        instrumentation.runOnMainSync {
            service.updateRadialMenuAppearance()
            val hub = requireNotNull(service.radialHubViewForTest())
            val loc = IntArray(2)
            hub.getLocationOnScreen(loc)
            val cx = loc[0] + hub.width * 0.5f
            val cy = loc[1] + hub.height * 0.5f
            val down = SystemClock.uptimeMillis()
            dispatchScreenTouch(hub, loc, MotionEvent.ACTION_DOWN, down, down, cx, cy)
            dispatchScreenTouch(hub, loc, MotionEvent.ACTION_UP, down, down + 24L, cx, cy)
        }
        assertTrue(
            "Tapping standalone hub should dismiss radial menu cleanly",
            waitUntil(timeoutMs = 4_000L) { !snapshotOnMain(service).radialOpen },
        )
    }

    @Test
    fun radialTitlePillUpdatesCancelPathsAndBallBoundRadialLongPressWorkCleanly() {
        Prefs(targetContext).apply {
            minimized = true
            ballGesturesEnabled = true
            ballHeavyPressMs = 150
            ballLongPressMs = 340
            ballActionHeavyPress = PadAction.QUICK_TOOLS
            ballActionLongPress = PadAction.NONE
            ballRadialInteractionMode = BallRadialInteractionMode.HYBRID
            ballRadialSlotCount = 4
            setBallRadialSlotAction(0, PadAction.VOLUME_UP)
            setBallRadialSlotAction(1, PadAction.VOLUME_DOWN)
            setBallRadialSlotAction(2, PadAction.BACK)
            setBallRadialSlotAction(3, PadAction.HOME)
        }
        val service = enableAccessibilityService()
        assertTrue(
            "Floating ball should attach cleanly",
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

        // 1. Trigger bound radial menu via real heavy-press drag session on floating ball -> exercises onRadialBoundOpenVisual
        val ballLoc = IntArray(2)
        val ballCenter = FloatArray(2)
        var downTime = 0L
        instrumentation.runOnMainSync {
            val ball = requireNotNull(service.floatingBallForTest())
            ball.getLocationOnScreen(ballLoc)
            ballCenter[0] = ballLoc[0] + ball.width * 0.5f
            ballCenter[1] = ballLoc[1] + ball.height * 0.5f
            downTime = SystemClock.uptimeMillis()
            dispatchScreenTouch(ball, ballLoc, MotionEvent.ACTION_DOWN, downTime, downTime, ballCenter[0], ballCenter[1])
        }
        assertTrue(
            "Heavy press bound to QUICK_TOOLS should open drag-session radial menu",
            waitUntil(timeoutMs = 3_000L) {
                val s = snapshotOnMain(service)
                s.radialOpen && s.radialDragSession
            },
        )

        // Hover item 0 (creates title pill) -> hover item 1 (updates title pill in place) -> return to center (hides pill) -> cancel
        instrumentation.runOnMainSync {
            val ball = requireNotNull(service.floatingBallForTest())
            val items = service.radialItemButtonViewsForTest()
            assertTrue(items.size >= 2)
            val loc0 = IntArray(2)
            val loc1 = IntArray(2)
            items[0].getLocationOnScreen(loc0)
            items[1].getLocationOnScreen(loc1)
            val t = SystemClock.uptimeMillis()
            dispatchScreenTouch(ball, ballLoc, MotionEvent.ACTION_MOVE, downTime, t, loc0[0] + items[0].width * 0.5f, loc0[1] + items[0].height * 0.5f)
            dispatchScreenTouch(ball, ballLoc, MotionEvent.ACTION_MOVE, downTime, t + 24L, loc1[0] + items[1].width * 0.5f, loc1[1] + items[1].height * 0.5f)
            dispatchScreenTouch(ball, ballLoc, MotionEvent.ACTION_MOVE, downTime, t + 48L, ballCenter[0], ballCenter[1])
            dispatchScreenTouch(ball, ballLoc, MotionEvent.ACTION_CANCEL, downTime, t + 72L, ballCenter[0], ballCenter[1])
        }
        instrumentation.waitForIdleSync()

        // 2. Open menu in HYBRID mode and exercise hub ACTION_CANCEL + item ACTION_CANCEL
        instrumentation.runOnMainSync {
            service.dismissRadialMenuForTest(immediate = true)
            service.openRadialMenuForTest(dragSession = false)
        }
        assertTrue(waitUntil(timeoutMs = 3_000L) { snapshotOnMain(service).radialOpen })
        instrumentation.runOnMainSync {
            val hub = requireNotNull(service.radialHubViewForTest())
            val item = service.radialItemButtonViewsForTest().first()
            val hubLoc = IntArray(2)
            val itemLoc = IntArray(2)
            hub.getLocationOnScreen(hubLoc)
            item.getLocationOnScreen(itemLoc)
            val t = SystemClock.uptimeMillis()
            dispatchScreenTouch(hub, hubLoc, MotionEvent.ACTION_DOWN, t, t, hubLoc[0] + hub.width * 0.5f, hubLoc[1] + hub.height * 0.5f)
            dispatchScreenTouch(hub, hubLoc, MotionEvent.ACTION_MOVE, t, t + 20L, itemLoc[0] + item.width * 0.5f, itemLoc[1] + item.height * 0.5f)
            dispatchScreenTouch(hub, hubLoc, MotionEvent.ACTION_CANCEL, t, t + 40L, itemLoc[0] + item.width * 0.5f, itemLoc[1] + item.height * 0.5f)

            val t2 = t + 60L
            dispatchScreenTouch(item, itemLoc, MotionEvent.ACTION_DOWN, t2, t2, itemLoc[0] + item.width * 0.5f, itemLoc[1] + item.height * 0.5f)
            dispatchScreenTouch(item, itemLoc, MotionEvent.ACTION_CANCEL, t2, t2 + 20L, itemLoc[0] + item.width * 0.5f, itemLoc[1] + item.height * 0.5f)

            // 2b. Multi-pointer ACTION_POINTER_UP on radial item & hub (non-active, canceled, and normal release)
            fun dispatchTwoPointerUp(
                target: View,
                loc: IntArray,
                downTs: Long,
                eventTs: Long,
                upPointerIndex: Int,
                x0: Float,
                y0: Float,
                x1: Float,
                y1: Float,
                flags: Int = 0,
            ) {
                val props = arrayOf(
                    MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER },
                    MotionEvent.PointerProperties().apply { id = 1; toolType = MotionEvent.TOOL_TYPE_FINGER },
                )
                val coords = arrayOf(
                    MotionEvent.PointerCoords().apply { x = x0; y = y0; pressure = 1f; size = 1f },
                    MotionEvent.PointerCoords().apply { x = x1; y = y1; pressure = 1f; size = 1f },
                )
                val action = MotionEvent.ACTION_POINTER_UP or (upPointerIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                val ev = MotionEvent.obtain(
                    downTs, eventTs, action, 2, props, coords, 0, 0, 1f, 1f, 0, 0, 0, flags,
                )
                try {
                    ev.offsetLocation(-loc[0].toFloat(), -loc[1].toFloat())
                    target.dispatchTouchEvent(ev)
                } finally {
                    ev.recycle()
                }
            }
            val cancelFlag = if (android.os.Build.VERSION.SDK_INT >= 33) MotionEvent.FLAG_CANCELED else 0
            val itemCx = itemLoc[0] + item.width * 0.5f
            val itemCy = itemLoc[1] + item.height * 0.5f
            val t3 = t2 + 40L
            dispatchScreenTouch(item, itemLoc, MotionEvent.ACTION_DOWN, t3, t3, itemCx, itemCy)
            dispatchTwoPointerUp(item, itemLoc, t3, t3 + 10L, 1, itemCx, itemCy, itemCx + 40f, itemCy)
            dispatchTwoPointerUp(item, itemLoc, t3, t3 + 20L, 0, itemCx, itemCy, itemCx + 40f, itemCy, flags = cancelFlag)

            val hubCx = hubLoc[0] + hub.width * 0.5f
            val hubCy = hubLoc[1] + hub.height * 0.5f
            val t4 = t3 + 40L
            dispatchScreenTouch(hub, hubLoc, MotionEvent.ACTION_DOWN, t4, t4, hubCx, hubCy)
            dispatchScreenTouch(hub, hubLoc, MotionEvent.ACTION_MOVE, t4, t4 + 12L, itemCx, itemCy)
            dispatchTwoPointerUp(hub, hubLoc, t4, t4 + 24L, 1, itemCx, itemCy, hubCx + 30f, hubCy)
            dispatchTwoPointerUp(hub, hubLoc, t4, t4 + 36L, 0, itemCx, itemCy, hubCx + 30f, hubCy, flags = cancelFlag)

            val t5 = t4 + 50L
            dispatchScreenTouch(hub, hubLoc, MotionEvent.ACTION_DOWN, t5, t5, hubCx, hubCy)
            dispatchTwoPointerUp(hub, hubLoc, t5, t5 + 16L, 0, hubCx, hubCy, hubCx + 30f, hubCy, flags = 0)
            service.dismissRadialMenuForTest(immediate = true)
        }

        // 3. Gesture-mode MOVE_BALL drag hover-settle + ACTION_CANCEL -> covers animateDragHoverSettle & animateExitDragModeOnCancel
        Prefs(targetContext).apply {
            ballGesturesEnabled = true
            ballActionHeavyPress = PadAction.MOVE_BALL
            ballActionLongPress = PadAction.NONE
            ballHeavyPressMs = 150
        }
        instrumentation.runOnMainSync { service.reload() }
        assertTrue(waitUntil(timeoutMs = 3_000L) { snapshotOnMain(service).floatingBallAttached })
        val dragLoc = IntArray(2)
        val dragCenter = FloatArray(2)
        var dragDown = 0L
        instrumentation.runOnMainSync {
            val ball = requireNotNull(service.floatingBallForTest())
            ball.getLocationOnScreen(dragLoc)
            dragCenter[0] = dragLoc[0] + ball.width * 0.5f
            dragCenter[1] = dragLoc[1] + ball.height * 0.5f
            dragDown = SystemClock.uptimeMillis()
            dispatchScreenTouch(ball, dragLoc, MotionEvent.ACTION_DOWN, dragDown, dragDown, dragCenter[0], dragCenter[1])
        }
        SystemClock.sleep(210L)
        instrumentation.runOnMainSync {
            val ball = requireNotNull(service.floatingBallForTest())
            var ts = SystemClock.uptimeMillis()
            // Fast move, then hold stationary across multiple samples so hover-settle triggers, then cancel
            dispatchScreenTouch(ball, dragLoc, MotionEvent.ACTION_MOVE, dragDown, ts, dragCenter[0], dragCenter[1] + 70f)
            repeat(12) {
                ts += 40L
                dispatchScreenTouch(ball, dragLoc, MotionEvent.ACTION_MOVE, dragDown, ts, dragCenter[0], dragCenter[1] + 70f)
            }
            dispatchScreenTouch(ball, dragLoc, MotionEvent.ACTION_CANCEL, dragDown, ts + 20L, dragCenter[0], dragCenter[1] + 70f)
        }

        // 4. Simple-mode ACTION_CANCEL & ACTION_POINTER_UP (tap expands panel cleanly)
        Prefs(targetContext).ballGesturesEnabled = false
        instrumentation.runOnMainSync { service.reload() }
        assertTrue(waitUntil(timeoutMs = 3_000L) { snapshotOnMain(service).floatingBallAttached })
        instrumentation.runOnMainSync {
            val ball = requireNotNull(service.floatingBallForTest())
            val loc = IntArray(2)
            ball.getLocationOnScreen(loc)
            val cx = loc[0] + ball.width * 0.5f
            val cy = loc[1] + ball.height * 0.5f
            val t = SystemClock.uptimeMillis()
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_DOWN, t, t, cx, cy)
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_MOVE, t, t + 20L, cx, cy + 80f)
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_CANCEL, t, t + 40L, cx, cy + 80f)

            val t2 = t + 80L
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_DOWN, t2, t2, cx, cy)
            val props = arrayOf(
                MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER },
                MotionEvent.PointerProperties().apply { id = 1; toolType = MotionEvent.TOOL_TYPE_FINGER },
            )
            val coords = arrayOf(
                MotionEvent.PointerCoords().apply { x = cx; y = cy; pressure = 1f; size = 1f },
                MotionEvent.PointerCoords().apply { x = cx + 40f; y = cy; pressure = 1f; size = 1f },
            )
            val pUp = MotionEvent.obtain(
                t2,
                t2 + 20L,
                MotionEvent.ACTION_POINTER_UP or (0 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                2,
                props,
                coords,
                0,
                0,
                1f,
                1f,
                0,
                0,
                0,
                0,
            )
            try {
                pUp.offsetLocation(-loc[0].toFloat(), -loc[1].toFloat())
                ball.dispatchTouchEvent(pUp)
            } finally {
                pUp.recycle()
            }
        }
        assertTrue(
            "Simple-mode ACTION_POINTER_UP tap on ball should keep panel overlay attached",
            waitUntil(timeoutMs = 3_000L) { snapshotOnMain(service).panelAttached },
        )
    }

    @Test
    fun reducedMotionModeExercisesNoAnimatorPathsForTransitionsBallSwipeAndRadialMenu() {
        Prefs(targetContext).apply {
            minimized = false
            ballGesturesEnabled = true
            ballGestureHintEnabled = true
            ballSwipeCancelOnOtherDirection = true
            ballActionSwipeUp = PadAction.HOME
            ballActionSwipeLeft = PadAction.BACK
            ballActionSwipeRight = PadAction.BACK
            themeMode = io.github.opentouchpad.ThemeMode.LIGHT
            ballActionHeavyPress = PadAction.QUICK_TOOLS
            ballActionLongPress = PadAction.NONE
            ballHeavyPressMs = 140
            ballRadialInteractionMode = BallRadialInteractionMode.HYBRID
            ballRadialSlotCount = 4
            setBallRadialSlotAction(0, PadAction.VOLUME_UP)
            setBallRadialSlotAction(1, PadAction.VOLUME_DOWN)
            setBallRadialSlotAction(2, PadAction.BACK)
            setBallRadialSlotAction(3, PadAction.HOME)
        }
        val service = enableAccessibilityService()
        assertTrue(waitForPadReady(service))

        shell("settings put global animator_duration_scale 0")
        try {
            waitUntil(timeoutMs = 3_000L) { !android.animation.ValueAnimator.areAnimatorsEnabled() }

            // 1. Panel -> Floating Ball -> Panel -> Floating Ball transition without animators
            instrumentation.runOnMainSync { service.performAction(PadAction.MINIMIZE, withHaptic = false) }
            assertTrue(waitUntil(timeoutMs = 3_000L) { snapshotOnMain(service).floatingBallAttached })
            instrumentation.runOnMainSync { service.performAction(PadAction.MINIMIZE, withHaptic = false) }
            assertTrue(waitForPadReady(service))
            instrumentation.runOnMainSync { service.performAction(PadAction.MINIMIZE, withHaptic = false) }
            assertTrue(waitUntil(timeoutMs = 3_000L) { snapshotOnMain(service).floatingBallAttached })

            // 2. Ball swipe UP -> veer RIGHT (direction-cancel visual without animators) -> release (snapBack without animators)
            val loc = IntArray(2)
            val center = FloatArray(2)
            instrumentation.runOnMainSync {
                val ball = requireNotNull(service.floatingBallForTest())
                ball.getLocationOnScreen(loc)
                center[0] = loc[0] + ball.width * 0.5f
                center[1] = loc[1] + ball.height * 0.5f
                val t = SystemClock.uptimeMillis()
                val veerDx = if (center[0] > 300f) -120f else 120f
                dispatchScreenTouch(ball, loc, MotionEvent.ACTION_DOWN, t, t, center[0], center[1])
                dispatchScreenTouch(ball, loc, MotionEvent.ACTION_MOVE, t, t + 16L, center[0], center[1] - 110f)
                dispatchScreenTouch(ball, loc, MotionEvent.ACTION_MOVE, t, t + 32L, center[0] + veerDx, center[1] - 20f)
                dispatchScreenTouch(ball, loc, MotionEvent.ACTION_UP, t, t + 48L, center[0] + veerDx, center[1] - 20f)
            }
            instrumentation.waitForIdleSync()

            // 3. Bound radial menu open, hover two items, return center, and dismiss without animators
            var downTs = 0L
            instrumentation.runOnMainSync {
                val ball = requireNotNull(service.floatingBallForTest())
                ball.getLocationOnScreen(loc)
                center[0] = loc[0] + ball.width * 0.5f
                center[1] = loc[1] + ball.height * 0.5f
                downTs = SystemClock.uptimeMillis()
                dispatchScreenTouch(ball, loc, MotionEvent.ACTION_DOWN, downTs, downTs, center[0], center[1])
            }
            assertTrue(
                "Reduced-motion heavy press should open bound radial menu",
                waitUntil(timeoutMs = 3_000L) { snapshotOnMain(service).radialOpen },
            )
            instrumentation.runOnMainSync {
                val ball = requireNotNull(service.floatingBallForTest())
                val items = service.radialItemButtonViewsForTest()
                if (items.size >= 2) {
                    val l0 = IntArray(2)
                    val l1 = IntArray(2)
                    items[0].getLocationOnScreen(l0)
                    items[1].getLocationOnScreen(l1)
                    val t = SystemClock.uptimeMillis()
                    dispatchScreenTouch(ball, loc, MotionEvent.ACTION_MOVE, downTs, t, l0[0] + items[0].width * 0.5f, l0[1] + items[0].height * 0.5f)
                    dispatchScreenTouch(ball, loc, MotionEvent.ACTION_MOVE, downTs, t + 20L, l1[0] + items[1].width * 0.5f, l1[1] + items[1].height * 0.5f)
                    dispatchScreenTouch(ball, loc, MotionEvent.ACTION_MOVE, downTs, t + 40L, center[0], center[1])
                }
                dispatchScreenTouch(ball, loc, MotionEvent.ACTION_CANCEL, downTs, SystemClock.uptimeMillis() + 60L, center[0], center[1])
                service.dismissRadialMenuForTest(immediate = false)
            }
            assertTrue(waitUntil(timeoutMs = 3_000L) { !snapshotOnMain(service).radialOpen })

            // 4. Reduced-motion MainActivity theme toggle exercises fallback immediate switch + service theme hook
            androidx.test.core.app.ActivityScenario.launch(io.github.opentouchpad.MainActivity::class.java).use { scenario ->
                instrumentation.waitForIdleSync()
                scenario.onActivity { activity ->
                    activity.window.decorView.findViewWithTag<View>("theme_mode_dark")?.performClick()
                }
                instrumentation.waitForIdleSync()
            }
        } finally {
            shell("settings put global animator_duration_scale 1")
            waitUntil(timeoutMs = 3_000L) { android.animation.ValueAnimator.areAnimatorsEnabled() }
        }
    }
}
