package io.github.opentouchpad.e2e

import android.content.ComponentCallbacks2
import android.gesture.Gesture
import android.gesture.GesturePoint
import android.gesture.GestureStroke
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.opentouchpad.CustomBackgroundManager
import io.github.opentouchpad.DEFAULT_PANEL_WIDTH_DP
import io.github.opentouchpad.DRAG_END_SETTLE_MS
import io.github.opentouchpad.GestureShortcuts
import io.github.opentouchpad.MainActivity
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.TwoFingerState
import io.github.opentouchpad.TwoFingerOrientation
import io.github.opentouchpad.TWO_FINGER_SHRINK_MAX_START_RADIUS_DP
import io.github.opentouchpad.Prefs
import io.github.opentouchpad.ThemeMode
import io.github.opentouchpad.TouchpadService
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Core end-to-end instrumentation suite running against the real AccessibilityService:
 * overlay lifecycle, click/pinhole pass-through, drag-lock, native pad gestures,
 * panel move/lock/multi-page auto-return, live reload, and screen rotation.
 */
@RunWith(AndroidJUnit4::class)
class TouchpadServiceE2ETest : ServiceE2ETestBase() {

    private data class TouchSample(
        val action: Int,
        val x: Float,
        val y: Float,
        val time: Long,
        val pointerCount: Int,
    )

    private fun attachTouchRecorder(
        scenario: ActivityScenario<MainActivity>,
        completedGestures: AtomicReference<List<TouchSample>?>,
    ) {
        scenario.onActivity { activity ->
            val content = activity.findViewById<ViewGroup>(android.R.id.content)
            content.addView(
                object : View(activity) {
                    private val samples = mutableListOf<TouchSample>()
                    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                        samples += TouchSample(
                            action = event.actionMasked,
                            x = event.rawX,
                            y = event.rawY,
                            time = event.eventTime,
                            pointerCount = event.pointerCount,
                        )
                        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                            completedGestures.set(samples.toList())
                            samples.clear()
                        }
                        return true
                    }
                },
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
            )
        }
        instrumentation.waitForIdleSync()
        SystemClock.sleep(150L)
    }

    @Test
    fun serviceConnectsMountsOverlaysAndCleanlyDisconnects() {
        val service = enableAccessibilityService()
        val snap = snapshotOnMain(service)

        assertTrue("Service should report connected", service.isConnected())
        assertTrue("Full panel should be visible on default launch", snap.isFullPanelVisible)
        assertTrue("Panel overlay should be attached to WindowManager", snap.panelAttached)
        assertTrue("Cursor overlay should be attached to WindowManager", snap.cursorAttached)
        assertTrue("Cursor overlay should be VISIBLE", snap.cursorVisible)
        assertTrue("Cursor X should stay within screen bounds", snap.cursorX in 0f..snap.screenW.toFloat())
        assertTrue("Cursor Y should stay within screen bounds", snap.cursorY in 0f..snap.screenH.toFloat())

        disableAccessibilityService()
        assertNull("TouchpadService.instance must clear on disconnect", TouchpadService.instance)
    }

    @Test
    fun performClickDispatchesRealAccessibilityGestureToTargetActivity() {
        val service = enableAccessibilityService()
        val clicks = AtomicInteger(0)

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            instrumentation.waitForIdleSync()
            val snap = snapshotOnMain(service)

            scenario.onActivity { activity ->
                val content = activity.findViewById<ViewGroup>(android.R.id.content)
                val contentLoc = IntArray(2)
                content.getLocationOnScreen(contentLoc)
                val sizePx = (160 * activity.resources.displayMetrics.density).roundToInt().coerceAtLeast(200)
                val left = (snap.cursorX - contentLoc[0] - sizePx / 2f).roundToInt().coerceAtLeast(0)
                val top = (snap.cursorY - contentLoc[1] - sizePx / 2f).roundToInt().coerceAtLeast(0)

                val targetButton = Button(activity).apply {
                    text = "E2E Target"
                    setOnClickListener { clicks.incrementAndGet() }
                }
                val lp = FrameLayout.LayoutParams(sizePx, sizePx, Gravity.TOP or Gravity.START).apply {
                    leftMargin = left
                    topMargin = top
                }
                content.addView(targetButton, lp)
            }
            instrumentation.waitForIdleSync()
            SystemClock.sleep(250L)

            instrumentation.runOnMainSync {
                service.performAction(PadAction.CLICK, withHaptic = false)
            }

            assertTrue(
                "AccessibilityService.dispatchGesture() click at (${snap.cursorX}, ${snap.cursorY}) should hit target Button",
                waitUntil(timeoutMs = 6_000L, stepMs = 100L) { clicks.get() >= 1 },
            )
        }
    }

    @Test
    fun clickThroughPanelOverlayHitsUnderlyingViewAndRestoresTouchability() {
        val service = enableAccessibilityService()
        assertTrue(waitForPadReady(service))

        val captured = AtomicReference<List<TouchSample>?>(null)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            attachTouchRecorder(scenario, captured)

            // Move cursor directly inside the panel overlay bounds to exercise
            // API 33+ Pinhole touchable region AND API 28 FLAG_NOT_TOUCHABLE pass-through.
            val targetCoord = AtomicReference<Pair<Float, Float>>()
            instrumentation.runOnMainSync {
                val panel = requireNotNull(service.panelViewForTest())
                val loc = IntArray(2)
                panel.getLocationOnScreen(loc)
                val cx = loc[0] + panel.width * 0.5f
                val cy = loc[1] + panel.height * 0.5f
                targetCoord.set(cx to cy)
                service.moveCursorForTest(cx, cy)
            }
            SystemClock.sleep(150L)

            instrumentation.runOnMainSync {
                service.performAction(PadAction.CLICK, withHaptic = false)
            }

            assertTrue(
                "Click through panel overlay at ${targetCoord.get()} must hit underlying Activity view",
                waitUntil(timeoutMs = 6_000L, stepMs = 100L) { captured.get() != null },
            )
            val samples = requireNotNull(captured.get())
            val (tx, ty) = targetCoord.get()
            assertEquals(MotionEvent.ACTION_DOWN, samples.first().action)
            assertEquals(MotionEvent.ACTION_UP, samples.last().action)
            assertTrue("Hit X near cursor (got=${samples.first().x}, expected=$tx)", abs(samples.first().x - tx) < 16f)
            assertTrue("Hit Y near cursor (got=${samples.first().y}, expected=$ty)", abs(samples.first().y - ty) < 16f)

            // Panel must exit pass-through and remain interactive afterward
            assertTrue(waitUntil(timeoutMs = 4_000L) { !snapshotOnMain(service).passThroughActive })
            val beforeSwipe = snapshotOnMain(service)
            instrumentation.runOnMainSync {
                val pad = requireNotNull(service.padAreaForTest())
                val loc = IntArray(2)
                pad.getLocationOnScreen(loc)
                val sx = loc[0] + pad.width * 0.35f
                val sy = loc[1] + pad.height * 0.5f
                val down = SystemClock.uptimeMillis()
                dispatchScreenTouch(pad, loc, MotionEvent.ACTION_DOWN, down, down, sx, sy)
                dispatchScreenTouch(pad, loc, MotionEvent.ACTION_MOVE, down, down + 24L, sx + 70f, sy)
                dispatchScreenTouch(pad, loc, MotionEvent.ACTION_UP, down, down + 40L, sx + 70f, sy)
            }
            val afterSwipe = snapshotOnMain(service)
            assertTrue(
                "Panel must stay touchable after pass-through click (before=${beforeSwipe.cursorX}, after=${afterSwipe.cursorX})",
                afterSwipe.cursorX > beforeSwipe.cursorX + 5f,
            )
        }
    }

    @Test
    fun touchpadTapScrollPageTurnAndPinchDeliverRealGestures() {
        val service = enableAccessibilityService()
        assertTrue(waitForPadReady(service))

        val captured = AtomicReference<List<TouchSample>?>(null)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            attachTouchRecorder(scenario, captured)

            // Position cursor cleanly in the upper-middle of the Activity (above the panel)
            val snap0 = snapshotOnMain(service)
            val cx = snap0.screenW * 0.5f
            val cy = (snap0.screenH * 0.35f).coerceAtLeast(240f)
            instrumentation.runOnMainSync {
                service.moveCursorForTest(cx, cy)
            }
            SystemClock.sleep(120L)

            // 1. Native touchpad tap -> delivers tap gesture at cursor
            captured.set(null)
            instrumentation.runOnMainSync {
                val pad = requireNotNull(service.padAreaForTest())
                val loc = IntArray(2)
                pad.getLocationOnScreen(loc)
                val px = loc[0] + pad.width * 0.5f
                val py = loc[1] + pad.height * 0.5f
                val down = SystemClock.uptimeMillis()
                dispatchScreenTouch(pad, loc, MotionEvent.ACTION_DOWN, down, down, px, py)
                dispatchScreenTouch(pad, loc, MotionEvent.ACTION_UP, down, down + 40L, px, py)
            }
            assertTrue("Native touchpad tap should hit underlying view", waitUntil { captured.get() != null })
            assertEquals(MotionEvent.ACTION_DOWN, captured.get()!!.first().action)
            assertEquals(MotionEvent.ACTION_UP, captured.get()!!.last().action)

            // 2. SCROLL_DOWN -> downward swipe gesture
            captured.set(null)
            instrumentation.runOnMainSync {
                service.performAction(PadAction.SCROLL_DOWN, withHaptic = false)
            }
            assertTrue("SCROLL_DOWN should deliver swipe gesture", waitUntil { captured.get() != null })
            val scrollSamples = requireNotNull(captured.get())
            assertTrue(
                "SCROLL_DOWN should move downward in Y (first=${scrollSamples.first().y}, last=${scrollSamples.last().y})",
                scrollSamples.last().y > scrollSamples.first().y + 30f,
            )

            // 3. PAGE_DOWN -> page turn gesture
            captured.set(null)
            instrumentation.runOnMainSync {
                service.performAction(PadAction.PAGE_DOWN, withHaptic = false)
            }
            assertTrue("PAGE_DOWN should deliver page-turn gesture", waitUntil { captured.get() != null })
            val pageSamples = requireNotNull(captured.get())
            assertTrue(
                "PAGE_DOWN should cover substantial vertical travel",
                abs(pageSamples.last().y - pageSamples.first().y) > 80f,
            )

            // 4. ZOOM_IN -> two-finger simultaneous pinch gesture
            captured.set(null)
            instrumentation.runOnMainSync {
                service.performAction(PadAction.ZOOM_IN, withHaptic = false)
            }
            assertTrue("ZOOM_IN should deliver multi-touch pinch gesture", waitUntil { captured.get() != null })
            val pinchSamples = requireNotNull(captured.get())
            assertTrue(
                "ZOOM_IN should inject 2 simultaneous pointers (max=${pinchSamples.maxOf { it.pointerCount }})",
                pinchSamples.any { it.pointerCount >= 2 },
            )
        }
    }

    @Test
    fun panelMoveDragPersistsPositionLockRejectsDragAndMultiPageAutoReturns() {
        Prefs(targetContext).apply {
            buttonCount = 8
            applyButtonPageCount(2)
            buttonPageAutoReturn = true
            panelPositionLocked = false
        }
        val service = enableAccessibilityService()
        assertTrue(waitForPadReady(service))

        // Ensure page 0 has MOVE_PANEL & NEXT_PAGE and page 1 has CLICK for immediate auto-return
        val page0 = Prefs(targetContext).buttonPages()[0]
        assertTrue(PadAction.MOVE_PANEL in page0)
        assertTrue(PadAction.NEXT_PAGE in page0)
        Prefs(targetContext).setButtonPage(
            1,
            List(8) { idx -> if (idx == 0) PadAction.CLICK else PadAction.VOLUME_UP },
        )
        instrumentation.runOnMainSync { service.reload() }
        assertTrue(waitForPadReady(service))

        // 1. Drag MOVE_PANEL handle -> panel position shifts & persists
        val beforeMove = snapshotOnMain(service)
        instrumentation.runOnMainSync {
            val handle = requireNotNull(service.actionButtonViewForTest(PadAction.MOVE_PANEL))
            val loc = IntArray(2)
            handle.getLocationOnScreen(loc)
            val sx = loc[0] + handle.width * 0.5f
            val sy = loc[1] + handle.height * 0.5f
            val down = SystemClock.uptimeMillis()
            val dy = if (beforeMove.panelY > 250) -90f else 90f
            dispatchScreenTouch(handle, loc, MotionEvent.ACTION_DOWN, down, down, sx, sy)
            dispatchScreenTouch(handle, loc, MotionEvent.ACTION_MOVE, down, down + 40L, sx, sy + dy * 0.5f)
            dispatchScreenTouch(handle, loc, MotionEvent.ACTION_MOVE, down, down + 80L, sx, sy + dy)
            dispatchScreenTouch(handle, loc, MotionEvent.ACTION_UP, down, down + 110L, sx, sy + dy)
        }
        assertTrue(
            "Panel Y should move after dragging MOVE_PANEL handle",
            waitUntil(timeoutMs = 4_000L) {
                abs(snapshotOnMain(service).panelY - beforeMove.panelY) >= 20
            },
        )
        val afterMove = snapshotOnMain(service)
        assertTrue(
            "Moved panel position should persist in Prefs",
            Prefs(targetContext).resolvePadPosition(
                landscape = afterMove.isLandscape,
                panelW = afterMove.panelW,
                panelH = afterMove.panelH,
                screenW = afterMove.screenW,
                screenH = afterMove.screenH,
            ) != null,
        )

        // 2. Locking panel position rejects further dragging
        Prefs(targetContext).applyPanelPositionLock(true)
        instrumentation.waitForIdleSync()
        val lockedBefore = snapshotOnMain(service)
        instrumentation.runOnMainSync {
            val handle = requireNotNull(service.actionButtonViewForTest(PadAction.MOVE_PANEL))
            val loc = IntArray(2)
            handle.getLocationOnScreen(loc)
            val sx = loc[0] + handle.width * 0.5f
            val sy = loc[1] + handle.height * 0.5f
            val down = SystemClock.uptimeMillis()
            dispatchScreenTouch(handle, loc, MotionEvent.ACTION_DOWN, down, down, sx, sy)
            dispatchScreenTouch(handle, loc, MotionEvent.ACTION_MOVE, down, down + 30L, sx, sy - 100f)
            dispatchScreenTouch(handle, loc, MotionEvent.ACTION_UP, down, down + 60L, sx, sy - 100f)
        }
        SystemClock.sleep(150L)
        val lockedAfter = snapshotOnMain(service)
        assertEquals("Locked panel must not move horizontally", lockedBefore.panelX, lockedAfter.panelX)
        assertEquals("Locked panel must not move vertically", lockedBefore.panelY, lockedAfter.panelY)

        // 3. Clicking NEXT_PAGE switches to page 1; performing CLICK on page 1 auto-returns to page 0
        instrumentation.runOnMainSync {
            val nextBtn = requireNotNull(service.actionButtonViewForTest(PadAction.NEXT_PAGE))
            nextBtn.performClick()
        }
        assertTrue(
            "Clicking NEXT_PAGE should switch to page 1",
            waitUntil(timeoutMs = 3_000L) { snapshotOnMain(service).activePage == 1 },
        )

        instrumentation.runOnMainSync {
            val clickBtn = service.actionButtonViewForTest(PadAction.CLICK)
            assertNotNull("Page 1 should have CLICK button", clickBtn)
            clickBtn!!.performClick()
        }
        assertTrue(
            "Executing non-repeatable action on secondary page should auto-return to page 0",
            waitUntil(timeoutMs = 4_000L) { snapshotOnMain(service).activePage == 0 },
        )
    }

    @Test
    fun panelResizeDragUpdatesDimensionsAndPersistsInPrefs() {
        val startWidthDp = DEFAULT_PANEL_WIDTH_DP
        Prefs(targetContext).apply {
            buttonCount = 8
            setButtonPage(
                0,
                listOf(
                    PadAction.MOVE_PANEL,
                    PadAction.RESIZE_PANEL,
                    PadAction.BACK,
                    PadAction.HOME,
                    PadAction.CLICK,
                    PadAction.LONG_PRESS,
                    PadAction.SCROLL_UP,
                    PadAction.SCROLL_DOWN,
                ),
            )
            panelWidthDp = startWidthDp
            extraHeightDp = 0
        }
        val service = enableAccessibilityService()
        assertTrue(waitForPadReady(service))

        val before = snapshotOnMain(service)
        val beforeWidthDp = Prefs(targetContext).panelWidthDp
        val beforeExtraDp = Prefs(targetContext).extraHeightDp
        assertEquals(0, beforeExtraDp)

        val deltaPx = 120f * (targetContext.resources.displayMetrics.density / 2f).coerceAtLeast(1f)
        instrumentation.runOnMainSync {
            val handle = requireNotNull(service.actionButtonViewForTest(PadAction.RESIZE_PANEL)) {
                "Expected RESIZE_PANEL handle button in panel"
            }
            val loc = IntArray(2)
            handle.getLocationOnScreen(loc)
            val sx = loc[0] + handle.width * 0.5f
            val sy = loc[1] + handle.height * 0.5f
            val down = SystemClock.uptimeMillis()
            dispatchScreenTouch(handle, loc, MotionEvent.ACTION_DOWN, down, down, sx, sy)
            for (step in 1..4) {
                val frac = step / 4f
                dispatchScreenTouch(
                    handle,
                    loc,
                    MotionEvent.ACTION_MOVE,
                    down,
                    down + step * 20L,
                    sx + deltaPx * frac,
                    sy + deltaPx * frac,
                )
            }
            dispatchScreenTouch(handle, loc, MotionEvent.ACTION_UP, down, down + 110L, sx + deltaPx, sy + deltaPx)
        }

        assertTrue(
            "Dragging RESIZE_PANEL handle should grow panel width and height (before=${before.panelW}x${before.panelH}, after=${snapshotOnMain(service).panelW}x${snapshotOnMain(service).panelH})",
            waitUntil(timeoutMs = 5_000L) {
                val after = snapshotOnMain(service)
                after.panelW > before.panelW + 15 && after.panelH > before.panelH + 15
            },
        )
        assertTrue(
            "Resized panelWidthDp should persist larger than $beforeWidthDp (got=${Prefs(targetContext).panelWidthDp})",
            Prefs(targetContext).panelWidthDp > beforeWidthDp,
        )
        assertTrue(
            "Resized extraHeightDp should persist positive (got=${Prefs(targetContext).extraHeightDp})",
            Prefs(targetContext).extraHeightDp > beforeExtraDp,
        )
    }

    @Test
    fun twoFingerButtonStaysOnPageUntilExitAndCannotStrandTheMode() {
        val modes = PadAction.entries.filter { it.isTwoFinger }
        val prefs = Prefs(targetContext).apply {
            buttonCount = 8
            applyButtonPageCount(2)
            buttonPageAutoReturn = true
            dragLockTimeoutMs = 1000
            setButtonPage(1, modes + List(4) { PadAction.NONE })
        }
        val service = enableAccessibilityService()
        assertTrue(waitForPadReady(service))
        fun click(action: PadAction) {
            instrumentation.runOnMainSync { requireNotNull(service.actionButtonViewForTest(action)).performClick() }
        }
        click(PadAction.NEXT_PAGE)
        for (action in modes) {
            click(action)
            assertEquals(action, snapshotOnMain(service).activeMode)
            assertEquals(action.twoFingerState, snapshotOnMain(service).twoFingerState)
        }
        SystemClock.sleep(1650)
        assertEquals(1, snapshotOnMain(service).activePage)
        assertEquals(PadAction.TWO_FINGER_ANCHOR, snapshotOnMain(service).activeMode)
        click(PadAction.TWO_FINGER_ANCHOR)
        assertNull(snapshotOnMain(service).activeMode)
        assertTrue(waitUntil { snapshotOnMain(service).activePage == 0 })
        click(PadAction.NEXT_PAGE)
        click(PadAction.TWO_FINGER_ROTATE)
        prefs.setButtonPage(1, listOf(PadAction.TWO_FINGER_PAN) + List(7) { PadAction.CLICK })
        assertTrue(waitUntil { snapshotOnMain(service).activeMode == null })
        instrumentation.runOnMainSync {
            service.performAction(PadAction.TWO_FINGER_PAN, false)
            service.onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        }
        assertEquals(TwoFingerState.DEFAULT, snapshotOnMain(service).twoFingerState)
        instrumentation.runOnMainSync { service.onInterrupt() }
        assertNull(snapshotOnMain(service).activeMode)
    }

    @Test
    fun independentButtonsPanZoomRotateAndPinAcrossContacts() {
        val prefs = Prefs(targetContext).apply {
            longPressMs = 1100
            twoFingerHandSizeDp = 60
            twoFingerSpacingDp = 80
            twoFingerOrientation = TwoFingerOrientation.VERTICAL
            twoFingerLongPressMs = 300
            padDragLockExtraHoldMs = 650
            padDragLockGestureEnabled = false
        }
        val service = enableAccessibilityService()
        val captured = AtomicReference<List<TouchSample>?>(null)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            attachTouchRecorder(scenario, captured)
            assertTrue(waitForPadReady(service))
            val initial = snapshotOnMain(service)
            val cx = initial.screenW / 2f
            val cy = initial.screenH * 0.35f
            instrumentation.runOnMainSync {
                service.moveCursorForTest(cx, cy)
                service.performAction(PadAction.DRAG_LOCK, false)
                service.performAction(PadAction.TWO_FINGER_PAN, false)
            }
            fun state() = snapshotOnMain(service).twoFingerState
            fun select(action: PadAction) {
                instrumentation.runOnMainSync { service.performAction(action, false) }
                assertEquals(action, snapshotOnMain(service).activeMode)
            }
            fun tap() {
                instrumentation.runOnMainSync {
                    val pad = requireNotNull(service.padAreaForTest())
                    val loc = IntArray(2)
                    pad.getLocationOnScreen(loc)
                    val x = loc[0] + pad.width / 2f
                    val y = loc[1] + pad.height / 2f
                    val down = SystemClock.uptimeMillis()
                    dispatchScreenTouch(pad, loc, MotionEvent.ACTION_DOWN, down, down, x, y)
                    dispatchScreenTouch(pad, loc, MotionEvent.ACTION_UP, down, down + 30, x, y)
                }
            }
            var pinned: View? = null
            fun checkPin(active: Boolean) {
                val pin = requireNotNull(service.anchorPinForTest)
                assertTrue(pin === pinned)
                assertFalse(pin.source.previewOccluded)
                val lp = pin.layoutParams as WindowManager.LayoutParams
                assertEquals(pin.source.layoutParams.width, lp.width)
                assertEquals(lp.width, lp.height)
                assertEquals(cx.roundToInt(), lp.x + pin.source.windowHotspotPx)
                assertEquals(cy.roundToInt(), lp.y + pin.source.windowHotspotPx)
                val guide = service.twoFingerGuideForTest
                if (!active) {
                    assertNull(guide)
                    return
                }
                requireNotNull(guide)
                val bounds = guide.layoutParams as WindowManager.LayoutParams
                assertEquals(0, bounds.x)
                assertEquals(0, bounds.y)
                assertEquals(initial.screenW, bounds.width)
                assertEquals(initial.screenH, bounds.height)
                val location = IntArray(2)
                guide.getLocationOnScreen(location)
                assertEquals(0, location[0])
                assertEquals(0, location[1])
                pin.getLocationOnScreen(location)
                assertEquals(lp.x, location[0])
                assertEquals(lp.y, location[1])
                assertEquals(cx, guide.frame.first.single().x, 0f)
                assertEquals(cy, guide.frame.first.single().y, 0f)
            }
            fun stroke(dx: Float, dy: Float, hold: Boolean = false) {
                val pad = requireNotNull(service.padAreaForTest())
                val loc = IntArray(2)
                val down = SystemClock.uptimeMillis()
                var x = 0f
                var y = 0f
                instrumentation.runOnMainSync {
                    pad.getLocationOnScreen(loc)
                    x = loc[0] + pad.width / 2f
                    y = loc[1] + pad.height / 2f
                    dispatchScreenTouch(pad, loc, MotionEvent.ACTION_DOWN, down, down, x, y)
                }
                if (hold) SystemClock.sleep(prefs.twoFingerLongPressMs + 120L)
                instrumentation.runOnMainSync {
                    val now = SystemClock.uptimeMillis()
                    dispatchScreenTouch(pad, loc, MotionEvent.ACTION_MOVE, down, now, x + dx, y + dy)
                }
                SystemClock.sleep(85L)
                assertNull(captured.get())
                instrumentation.runOnMainSync {
                    if (pinned != null && hold) {
                        // The fixed hand and cursor suffice. No full-screen guide during a drag.
                        checkPin(active = false)
                        dispatchScreenTouch(pad, loc, MotionEvent.ACTION_UP, down, SystemClock.uptimeMillis(), x + dx, y + dy)
                        checkPin(active = false)
                        return@runOnMainSync
                    }
                    val guide = requireNotNull(service.twoFingerGuideForTest)
                    val cursor = requireNotNull(guide.source)
                    assertEquals(hold, guide.frame.handsOnly)
                    val density = cursor.resources.displayMetrics.density
                    if (pinned != null) {
                        checkPin(active = true)
                    } else {
                        assertTrue(cursor.previewOccluded)
                        assertEquals((60 * density).roundToInt(), cursor.twoFingerHandSizePx)
                        val a = guide.frame.first.first()
                        val b = guide.frame.second.first()
                        val startSpan = hypot(b.x - a.x, b.y - a.y)
                        if (cursor.twoFingerState == TwoFingerState.ROTATE) {
                            assertEquals(a.x, b.x, 0.01f)
                            assertNull(guide.frame.scale)
                            assertTrue(requireNotNull(guide.frame.degrees) * dx > 0f)
                            assertTrue(guide.frame.first.size > 2)
                        } else {
                            assertNull(guide.frame.degrees)
                            if (cursor.twoFingerState == TwoFingerState.ZOOM) {
                                assertEquals(2, guide.frame.first.size)
                                val ea = guide.frame.first.last()
                                val eb = guide.frame.second.last()
                                assertEquals(0f, (b.x - a.x) * (eb.y - ea.y) - (b.y - a.y) * (eb.x - ea.x), 1f)
                                if (dx != 0f) {
                                    assertTrue(b.x > a.x)
                                    assertTrue(requireNotNull(guide.frame.scale) > 1f)
                                } else {
                                    assertEquals(a.x, b.x, 0.01f)
                                    assertTrue((requireNotNull(guide.frame.scale) - 1f) * dy > 0f)
                                }
                            } else {
                                assertEquals(a.x, b.x, 0.01f)
                            }
                        }
                        val shrinking = (guide.frame.scale ?: 1f) < 1f
                        if (shrinking) {
                            assertTrue(startSpan > 80 * density)
                            assertTrue(startSpan <= TWO_FINGER_SHRINK_MAX_START_RADIUS_DP * 2f * density + 0.5f)
                        } else {
                            assertEquals(80 * density, startSpan, 0.01f)
                        }
                    }
                    dispatchScreenTouch(pad, loc, MotionEvent.ACTION_UP, down, SystemClock.uptimeMillis(), x + dx, y + dy)
                    assertFalse(cursor.previewOccluded)
                    assertNull(service.twoFingerGuideForTest)
                    if (pinned != null) checkPin(active = false)
                }
            }
            fun delivered(): List<TouchSample> {
                assertTrue("Expected dual gesture in ${state()}", waitUntil { captured.get() != null })
                assertTrue(waitUntil { !snapshotOnMain(service).passThroughActive })
                val events = requireNotNull(captured.getAndSet(null))
                assertEquals(MotionEvent.ACTION_UP, events.last().action)
                assertEquals(1, events.count { it.action == MotionEvent.ACTION_POINTER_DOWN })
                assertEquals(1, events.count { it.action == MotionEvent.ACTION_POINTER_UP })
                return events
            }

            assertEquals(TwoFingerState.DEFAULT, state())
            tap()
            delivered()
            stroke(64f, -48f, hold = true)
            delivered()
            assertEquals(cx, snapshotOnMain(service).cursorX, 0.01f)
            select(PadAction.TWO_FINGER_ZOOM)
            tap()
            assertEquals(TwoFingerState.ZOOM, state())
            stroke(64f, 48f)
            delivered()
            stroke(0f, -48f)
            delivered()
            run {
                val pad = requireNotNull(service.padAreaForTest())
                val loc = IntArray(2)
                val down = SystemClock.uptimeMillis()
                var x = 0f
                var y = 0f
                lateinit var cursor: io.github.opentouchpad.CursorArrowView
                instrumentation.runOnMainSync {
                    pad.getLocationOnScreen(loc)
                    x = loc[0] + pad.width / 2f
                    y = loc[1] + pad.height / 2f
                    dispatchScreenTouch(pad, loc, MotionEvent.ACTION_DOWN, down, down, x, y)
                    cursor = requireNotNull(service.twoFingerGuideForTest?.source)
                    assertTrue(cursor.previewOccluded)
                }
                SystemClock.sleep(prefs.twoFingerLongPressMs + 120L)
                instrumentation.runOnMainSync {
                    assertNull(service.twoFingerGuideForTest)
                    assertFalse(cursor.previewOccluded)
                    dispatchScreenTouch(pad, loc, MotionEvent.ACTION_MOVE, down, SystemClock.uptimeMillis(), x + 48f, y)
                    assertNull(service.twoFingerGuideForTest)
                    assertFalse(cursor.previewOccluded)
                    dispatchScreenTouch(pad, loc, MotionEvent.ACTION_UP, down, SystemClock.uptimeMillis(), x + 48f, y)
                }
                SystemClock.sleep(85L)
                assertNull(captured.get())
                assertTrue(snapshotOnMain(service).cursorX > cx)
                assertEquals(TwoFingerState.ZOOM, state())
                instrumentation.runOnMainSync { service.moveCursorForTest(cx, cy) }
            }
            assertEquals(TwoFingerState.ZOOM, state())
            select(PadAction.TWO_FINGER_ROTATE)
            tap()
            assertEquals(TwoFingerState.ROTATE, state())
            stroke(64f, -48f)
            delivered()
            stroke(-64f, 48f)
            delivered()
            assertEquals(TwoFingerState.ROTATE, state())
            select(PadAction.TWO_FINGER_ANCHOR)
            assertEquals(TwoFingerState.ANCHOR, state())
            instrumentation.runOnMainSync {
                pinned = service.anchorPinForTest
                checkPin(active = false)
            }
            instrumentation.runOnMainSync {
                prefs.previewTwoFingerHandSizeDp(120)
                service.updateCursorAppearance()
                val resized = requireNotNull(service.anchorPinForTest)
                assertTrue(resized !== pinned)
                val density = resized.resources.displayMetrics.density
                assertEquals((120 * density).roundToInt(), resized.source.twoFingerHandSizePx)
                prefs.twoFingerHandSizeDp = 120
                service.updateCursorAppearance()
                pinned = service.anchorPinForTest
            }
            instrumentation.waitForIdleSync()
            stroke(48f, 0f)
            stroke(0f, -32f)
            tap()
            delivered()
            instrumentation.runOnMainSync { checkPin(active = false) }
            assertTrue(snapshotOnMain(service).cursorX > cx)
            stroke(0f, 48f, hold = true)
            val moves = delivered().filter { it.action == MotionEvent.ACTION_MOVE }
            assertTrue(moves.isNotEmpty())
            for (move in moves) {
                assertEquals(2, move.pointerCount)
                assertEquals(cx, move.x, 1f)
                assertEquals(cy, move.y, 1f)
            }
            instrumentation.runOnMainSync { service.performAction(PadAction.TWO_FINGER_ANCHOR, false) }
            assertNull(state())
            instrumentation.runOnMainSync {
                assertNull(service.anchorPinForTest)
                assertNull(service.twoFingerGuideForTest)
                assertFalse(requireNotNull(pinned).isAttachedToWindow)
            }
            select(PadAction.TWO_FINGER_ANCHOR)
            select(PadAction.DRAG_LOCK)
            instrumentation.runOnMainSync { assertNull(service.anchorPinForTest) }
            assertTrue(snapshotOnMain(service).dragging)
            SystemClock.sleep(300)
            assertNull(captured.get())
        }
    }

    @Test
    fun dragLockInjectsPreviewedPixelsWithAndWithoutInitialHold() {
        val service = enableAccessibilityService()
        val prefs = Prefs(targetContext)
        val result = AtomicReference<List<TouchSample>?>(null)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            attachTouchRecorder(scenario, result)
            assertTrue(waitForPadReady(service))
            assertEquals(14, prefs.pointerSmoothingMs)
            assertTrue(prefs.pointerSmoothingDragOnly)
            assertEquals(96, prefs.dragEndSettleMs)
            for ((hold, settle) in listOf(0 to 96, 600 to 96, 0 to 0, 600 to 0)) {
                prefs.dragLockHoldMs = hold
                if (prefs.dragEndSettleMs != settle) prefs.dragEndSettleMs = settle
                instrumentation.waitForIdleSync()
                val before = snapshotOnMain(service)
                result.set(null)
                instrumentation.runOnMainSync {
                    service.performAction(PadAction.DRAG_LOCK, withHaptic = false)
                    val pad = requireNotNull(service.padAreaForTest())
                    val loc = IntArray(2)
                    pad.getLocationOnScreen(loc)
                    val x = loc[0] + pad.width / 2f
                    val y = loc[1] + pad.height / 2f
                    val down = SystemClock.uptimeMillis()
                    dispatchScreenTouch(pad, loc, MotionEvent.ACTION_DOWN, down, down, x, y)
                    dispatchScreenTouch(pad, loc, MotionEvent.ACTION_MOVE, down, down + 220L, x + 6f, y)
                    dispatchScreenTouch(pad, loc, MotionEvent.ACTION_UP, down, down + 236L, x + 10f, y)
                    service.performAction(PadAction.DRAG_LOCK, withHaptic = false)
                }
                val preview = snapshotOnMain(service)
                assertTrue(preview.cursorX - before.cursorX in 1f..5f)
                assertTrue("No release for hold=$hold settle=$settle", waitUntil { result.get() != null })
                val samples = requireNotNull(result.get())
                val first = samples.first()
                val last = samples.last()
                assertEquals(MotionEvent.ACTION_DOWN, first.action)
                assertEquals(MotionEvent.ACTION_UP, last.action)
                assertEquals(1, samples.count { it.action == MotionEvent.ACTION_DOWN })
                val move = samples.first { it.action == MotionEvent.ACTION_MOVE }
                assertTrue("Early movement: $samples", move.time - first.time >= hold)
                val arrival = samples.last { it.action == MotionEvent.ACTION_MOVE }
                if (settle > 0) {
                    assertTrue("Missing settle: $samples", last.time - arrival.time >= settle - 20L)
                } else {
                    assertTrue("Unexpected settle: $samples", last.time - arrival.time < DRAG_END_SETTLE_MS)
                }
                assertEquals(before.cursorX.roundToInt(), first.x.roundToInt())
                assertEquals(before.cursorY.roundToInt(), first.y.roundToInt())
                assertEquals(preview.cursorX.roundToInt(), last.x.roundToInt())
                assertEquals(preview.cursorY.roundToInt(), last.y.roundToInt())
            }
        }
    }

    @Test
    fun delayedBallTapExpandsPanelWhenBothPressTimersAreAlreadyOverdue() {
        Prefs(targetContext).apply {
            minimized = true
            ballGesturesEnabled = true
            ballActionSingleTap = PadAction.MINIMIZE
            ballActionDoubleTap = PadAction.NONE
            ballActionHeavyPress = PadAction.MOVE_BALL
            ballActionLongPress = PadAction.QUICK_TOOLS
            ballHeavyPressMs = 200
            ballLongPressMs = 500
        }
        val service = enableAccessibilityService()
        assertTrue(waitUntil { snapshotOnMain(service).floatingBallAttached })
        instrumentation.waitForIdleSync()
        instrumentation.runOnMainSync {
            val ball = requireNotNull(service.floatingBallForTest())
            val loc = IntArray(2)
            ball.getLocationOnScreen(loc)
            val down = SystemClock.uptimeMillis() - 800L
            val cx = loc[0] + ball.width / 2f
            val cy = loc[1] + ball.height / 2f
            dispatchScreenTouch(ball, loc, MotionEvent.ACTION_DOWN, down, down, cx, cy)
            ball.post { dispatchScreenTouch(ball, loc, MotionEvent.ACTION_UP, down, down + 90L, cx, cy) }
        }
        assertTrue("Short hardware tap should expand the ball", waitUntil {
            val snap = snapshotOnMain(service)
            snap.isFullPanelVisible && !snap.floatingBallAttached && snap.cursorVisible
        })
        assertFalse(Prefs(targetContext).minimized)
    }

    @Test
    fun cancelledGestureShortcutLeavesCursorInPlaceAndRestoresNormalPadMotion() {
        Prefs(targetContext).setFeatureEnabled("gestures", true)
        val service = enableAccessibilityService()
        assertTrue(waitForPadReady(service))
        val before = snapshotOnMain(service)

        instrumentation.runOnMainSync {
            val pad = requireNotNull(service.padAreaForTest())
            val location = IntArray(2)
            pad.getLocationOnScreen(location)
            val x = location[0] + pad.width * 0.3f
            val y = location[1] + pad.height * 0.5f
            val endX = location[0] + pad.width * 0.7f
            val time = SystemClock.uptimeMillis()

            service.performAction(PadAction.GESTURE_SHORTCUT, withHaptic = false)
            dispatchScreenTouch(pad, location, MotionEvent.ACTION_DOWN, time, time, x, y)
            dispatchScreenTouch(pad, location, MotionEvent.ACTION_MOVE, time, time + 16L, endX, y)
            dispatchScreenTouch(pad, location, MotionEvent.ACTION_CANCEL, time, time + 32L, endX, y)
        }

        val afterCancel = snapshotOnMain(service)
        assertEquals(before.cursorX, afterCancel.cursorX, 0.01f)
        assertEquals(before.cursorY, afterCancel.cursorY, 0.01f)

        // Switching into and out of a two-finger mode must clear any armed shortcut drawing state.
        instrumentation.runOnMainSync {
            service.performAction(PadAction.GESTURE_SHORTCUT, withHaptic = false)
            service.performAction(PadAction.TWO_FINGER_PAN, withHaptic = false)
            service.performAction(PadAction.TWO_FINGER_PAN, withHaptic = false)
            val pad = requireNotNull(service.padAreaForTest())
            val location = IntArray(2)
            pad.getLocationOnScreen(location)
            val x = location[0] + pad.width * 0.3f
            val y = location[1] + pad.height * 0.5f
            val endX = location[0] + pad.width * 0.7f
            val time = SystemClock.uptimeMillis()

            dispatchScreenTouch(pad, location, MotionEvent.ACTION_DOWN, time, time, x, y)
            dispatchScreenTouch(pad, location, MotionEvent.ACTION_MOVE, time, time + 16L, endX, y)
            dispatchScreenTouch(pad, location, MotionEvent.ACTION_UP, time, time + 32L, endX, y)
        }
        assertTrue(snapshotOnMain(service).cursorX > before.cursorX)
    }

    @Test
    fun sloppyWideGestureShortcutMatchesViaButtonAndTwoFingerTapEntry() {
        val prefs = Prefs(targetContext)
        val gestureName = "e2e-l-${SystemClock.uptimeMillis()}"
        val template = Gesture().apply {
            addStroke(
                GestureStroke(
                    arrayListOf(
                        GesturePoint(0f, 0f, 0L),
                        GesturePoint(0f, 200f, 40L),
                        GesturePoint(160f, 200f, 80L),
                    ),
                ),
            )
        }
        prefs.setFeatureEnabled("gestures", true)
        prefs.setFeatureEnabled("dwell", false)
        prefs.gestureTwoFingerEntryEnabled = true
        prefs.setGestureAction(gestureName, "dwell_toggle")
        assertTrue(GestureShortcuts.save(targetContext, gestureName, template))
        try {
            val service = enableAccessibilityService()
            assertTrue(waitForPadReady(service))

            fun drawWideSloppyL(pad: View, loc: IntArray, startTime: Long) {
                val p0x = loc[0] + pad.width * 0.22f
                val p0y = loc[1] + pad.height * 0.25f
                val p1x = loc[0] + pad.width * 0.27f
                val p1y = loc[1] + pad.height * 0.72f
                val p2x = loc[0] + pad.width * 0.84f
                val p2y = loc[1] + pad.height * 0.76f
                dispatchScreenTouch(pad, loc, MotionEvent.ACTION_DOWN, startTime, startTime, p0x, p0y)
                dispatchScreenTouch(pad, loc, MotionEvent.ACTION_MOVE, startTime, startTime + 16L, p1x, p1y)
                dispatchScreenTouch(pad, loc, MotionEvent.ACTION_MOVE, startTime, startTime + 32L, (p1x + p2x) * 0.5f, (p1y + p2y) * 0.5f)
                dispatchScreenTouch(pad, loc, MotionEvent.ACTION_UP, startTime, startTime + 48L, p2x, p2y)
            }

            // 1. Trigger via button arming with a wide, slightly tilted freehand L.
            instrumentation.runOnMainSync {
                val pad = requireNotNull(service.padAreaForTest())
                val loc = IntArray(2)
                pad.getLocationOnScreen(loc)
                service.performAction(PadAction.GESTURE_SHORTCUT, withHaptic = false)
                drawWideSloppyL(pad, loc, SystemClock.uptimeMillis())
            }
            assertTrue("Sloppy wide L should match and toggle dwell on", waitUntil { prefs.featureEnabled("dwell") })
            instrumentation.waitForIdleSync()

            // 2. Trigger via two-finger tap to arm, followed by single-finger sloppy L.
            instrumentation.runOnMainSync {
                val pad = requireNotNull(service.padAreaForTest())
                val loc = IntArray(2)
                pad.getLocationOnScreen(loc)
                val t0 = SystemClock.uptimeMillis()
                val x1 = loc[0] + pad.width * 0.35f
                val y1 = loc[1] + pad.height * 0.5f
                val x2 = loc[0] + pad.width * 0.65f
                val y2 = loc[1] + pad.height * 0.5f
                val props = arrayOf(
                    MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER },
                    MotionEvent.PointerProperties().apply { id = 1; toolType = MotionEvent.TOOL_TYPE_FINGER },
                )
                val coords = arrayOf(
                    MotionEvent.PointerCoords().apply { x = x1; y = y1; pressure = 1f; size = 1f },
                    MotionEvent.PointerCoords().apply { x = x2; y = y2; pressure = 1f; size = 1f },
                )
                dispatchScreenTouch(pad, loc, MotionEvent.ACTION_DOWN, t0, t0, x1, y1)
                val pDown = MotionEvent.obtain(
                    t0, t0 + 12L,
                    MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    2, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
                )
                try {
                    pDown.offsetLocation(-loc[0].toFloat(), -loc[1].toFloat())
                    pad.dispatchTouchEvent(pDown)
                } finally {
                    pDown.recycle()
                }
                val pUp = MotionEvent.obtain(
                    t0, t0 + 28L,
                    MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    2, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
                )
                try {
                    pUp.offsetLocation(-loc[0].toFloat(), -loc[1].toFloat())
                    pad.dispatchTouchEvent(pUp)
                } finally {
                    pUp.recycle()
                }
                dispatchScreenTouch(pad, loc, MotionEvent.ACTION_UP, t0, t0 + 40L, x1, y1)
                drawWideSloppyL(pad, loc, t0 + 80L)
            }
            assertTrue("Two-finger tap then single-finger L should toggle dwell off", waitUntil { !prefs.featureEnabled("dwell") })
        } finally {
            GestureShortcuts.remove(targetContext, gestureName, prefs)
            prefs.setFeatureEnabled("dwell", false)
            prefs.gestureTwoFingerEntryEnabled = false
            prefs.setFeatureEnabled("gestures", false)
        }
    }

    private fun dispatchPointerList(
        view: View,
        loc: IntArray,
        downTime: Long,
        eventTime: Long,
        action: Int,
        pointers: List<Triple<Int, Float, Float>>,
        flags: Int = 0,
    ) {
        val props = Array(pointers.size) { i ->
            MotionEvent.PointerProperties().apply {
                id = pointers[i].first
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(pointers.size) { i ->
            MotionEvent.PointerCoords().apply {
                x = pointers[i].second
                y = pointers[i].third
                pressure = 1f
                size = 1f
            }
        }
        val ev = MotionEvent.obtain(
            downTime,
            eventTime,
            action,
            pointers.size,
            props,
            coords,
            0,
            0,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            flags,
        )
        try {
            ev.offsetLocation(-loc[0].toFloat(), -loc[1].toFloat())
            view.dispatchTouchEvent(ev)
        } finally {
            ev.recycle()
        }
    }

    @Test
    fun unboundGestureShapeDoesNotExecuteUntilExplicitlyRebound() {
        val prefs = Prefs(targetContext)
        val gestureName = "e2e-unbound-${SystemClock.uptimeMillis()}"
        val template = Gesture().apply {
            addStroke(
                GestureStroke(
                    arrayListOf(
                        GesturePoint(0f, 0f, 0L),
                        GesturePoint(0f, 200f, 40L),
                        GesturePoint(160f, 200f, 80L),
                    ),
                ),
            )
        }
        prefs.setFeatureEnabled("gestures", true)
        prefs.setFeatureEnabled("dwell", false)
        prefs.setGestureAction(gestureName, "dwell_toggle")
        assertTrue(GestureShortcuts.save(targetContext, gestureName, template))
        try {
            val service = enableAccessibilityService()
            assertTrue(waitForPadReady(service))

            fun armAndDrawL() {
                assertTrue(
                    "Shortcut mode should arm once gestures feature is active",
                    waitUntil {
                        var armed = false
                        instrumentation.runOnMainSync {
                            service.performAction(PadAction.GESTURE_SHORTCUT, withHaptic = false)
                            armed = service.isShortcutDrawingForTest
                        }
                        armed
                    },
                )
                instrumentation.runOnMainSync {
                    val pad = requireNotNull(service.padAreaForTest())
                    val loc = IntArray(2)
                    pad.getLocationOnScreen(loc)
                    val t0 = SystemClock.uptimeMillis()
                    val p0x = loc[0] + pad.width * 0.25f
                    val p0y = loc[1] + pad.height * 0.25f
                    val p1x = loc[0] + pad.width * 0.25f
                    val p1y = loc[1] + pad.height * 0.75f
                    val p2x = loc[0] + pad.width * 0.78f
                    val p2y = loc[1] + pad.height * 0.75f
                    dispatchScreenTouch(pad, loc, MotionEvent.ACTION_DOWN, t0, t0, p0x, p0y)
                    dispatchScreenTouch(pad, loc, MotionEvent.ACTION_MOVE, t0, t0 + 16L, p1x, p1y)
                    dispatchScreenTouch(pad, loc, MotionEvent.ACTION_MOVE, t0, t0 + 32L, (p1x + p2x) * 0.5f, p2y)
                    dispatchScreenTouch(pad, loc, MotionEvent.ACTION_UP, t0, t0 + 48L, p2x, p2y)
                }
                instrumentation.waitForIdleSync()
            }

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                instrumentation.waitForIdleSync()
                assertEquals(Lifecycle.State.RESUMED, scenario.state)

                // 1. After resetAll(), the saved shape remains on disk but has no binding and must not run Home.
                prefs.resetAll()
                prefs.autoHideLandscape = false
                prefs.setFeatureEnabled("gestures", true)
                prefs.setFeatureEnabled("dwell", false)
                assertTrue(GestureShortcuts.names(targetContext).contains(gestureName))
                assertNull(prefs.gestureAction(gestureName))
                instrumentation.runOnMainSync { service.reload() }
                assertTrue(waitForPadReady(service))

                val dispatchBeforeResetDraw = service.lastGestureDispatchNsForTest
                armAndDrawL()
                SystemClock.sleep(250L)
                assertEquals("Unbound shape after resetAll must not navigate Home", Lifecycle.State.RESUMED, scenario.state)
                assertFalse(prefs.featureEnabled("dwell"))
                assertEquals(dispatchBeforeResetDraw, service.lastGestureDispatchNsForTest)

                // 2. Importing a JSON snapshot without assistGesture_* also keeps shape inactive.
                assertTrue(prefs.applyPortableSnapshot(mapOf("assist_gestures" to true, "autoHideLandscape" to false)))
                assertTrue(GestureShortcuts.names(targetContext).contains(gestureName))
                assertNull(prefs.gestureAction(gestureName))
                instrumentation.runOnMainSync { service.reload() }
                assertTrue(waitForPadReady(service))

                armAndDrawL()
                SystemClock.sleep(250L)
                assertEquals("Unbound shape after import must not navigate Home", Lifecycle.State.RESUMED, scenario.state)
                assertFalse(prefs.featureEnabled("dwell"))

                // 3. Rebinding the preserved shape makes it execute again.
                prefs.setGestureAction(gestureName, "dwell_toggle")
                armAndDrawL()
                assertTrue("Rebound gesture should execute dwell_toggle", waitUntil { prefs.featureEnabled("dwell") })
            }
        } finally {
            GestureShortcuts.remove(targetContext, gestureName, prefs)
            prefs.setFeatureEnabled("dwell", false)
            prefs.setFeatureEnabled("gestures", false)
        }
    }

    @Test
    fun twoFingerShortcutNormalHandoffMatchesDrawnStroke() {
        val prefs = Prefs(targetContext)
        val gestureName = "e2e-handoff-${SystemClock.uptimeMillis()}"
        val template = Gesture().apply {
            addStroke(
                GestureStroke(
                    arrayListOf(
                        GesturePoint(0f, 0f, 0L),
                        GesturePoint(0f, 200f, 40L),
                        GesturePoint(160f, 200f, 80L),
                    ),
                ),
            )
        }
        prefs.setFeatureEnabled("gestures", true)
        prefs.setFeatureEnabled("dwell", false)
        prefs.gestureTwoFingerEntryEnabled = true
        prefs.setGestureAction(gestureName, "dwell_toggle")
        assertTrue(GestureShortcuts.save(targetContext, gestureName, template))
        try {
            val service = enableAccessibilityService()
            assertTrue(waitForPadReady(service))

            // 1. Two-finger entry -> first finger lifts normally -> second finger (id=1) hands off and draws L.
            instrumentation.runOnMainSync {
                val pad = requireNotNull(service.padAreaForTest())
                val loc = IntArray(2)
                pad.getLocationOnScreen(loc)
                val t0 = SystemClock.uptimeMillis()
                val f0x = loc[0] + pad.width * 0.68f
                val f0y = loc[1] + pad.height * 0.30f
                val p0x = loc[0] + pad.width * 0.28f
                val p0y = loc[1] + pad.height * 0.26f
                val p1x = loc[0] + pad.width * 0.28f
                val p1y = loc[1] + pad.height * 0.74f
                val p2x = loc[0] + pad.width * 0.78f
                val p2y = loc[1] + pad.height * 0.74f

                dispatchPointerList(pad, loc, t0, t0, MotionEvent.ACTION_DOWN, listOf(Triple(0, f0x, f0y)))
                dispatchPointerList(
                    pad, loc, t0, t0 + 12L,
                    MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    listOf(Triple(0, f0x, f0y), Triple(1, p0x, p0y)),
                )
                assertTrue(service.isShortcutDrawingForTest)
                dispatchPointerList(
                    pad, loc, t0, t0 + 24L,
                    MotionEvent.ACTION_POINTER_UP or (0 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    listOf(Triple(0, f0x, f0y), Triple(1, p0x, p0y)),
                )
                dispatchPointerList(pad, loc, t0, t0 + 40L, MotionEvent.ACTION_MOVE, listOf(Triple(1, p1x, p1y)))
                dispatchPointerList(pad, loc, t0, t0 + 56L, MotionEvent.ACTION_MOVE, listOf(Triple(1, (p1x + p2x) * 0.5f, p2y)))
                dispatchPointerList(pad, loc, t0, t0 + 72L, MotionEvent.ACTION_UP, listOf(Triple(1, p2x, p2y)))
            }
            assertTrue("Normal handoff to second finger should match and toggle dwell on", waitUntil { prefs.featureEnabled("dwell") })

            // 2. Two-finger entry -> finger 0 starts drawing L (> 6dp) -> resting finger 1 lifts normally -> finger 0 finishes L.
            instrumentation.runOnMainSync {
                val pad = requireNotNull(service.padAreaForTest())
                val loc = IntArray(2)
                pad.getLocationOnScreen(loc)
                val t0 = SystemClock.uptimeMillis()
                val f1x = loc[0] + pad.width * 0.72f
                val f1y = loc[1] + pad.height * 0.30f
                val p0x = loc[0] + pad.width * 0.28f
                val p0y = loc[1] + pad.height * 0.26f
                val p1x = loc[0] + pad.width * 0.28f
                val p1y = loc[1] + pad.height * 0.74f
                val p2x = loc[0] + pad.width * 0.78f
                val p2y = loc[1] + pad.height * 0.74f

                dispatchPointerList(pad, loc, t0, t0, MotionEvent.ACTION_DOWN, listOf(Triple(0, p0x, p0y)))
                dispatchPointerList(
                    pad, loc, t0, t0 + 12L,
                    MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    listOf(Triple(0, p0x, p0y), Triple(1, f1x, f1y)),
                )
                dispatchPointerList(
                    pad, loc, t0, t0 + 28L,
                    MotionEvent.ACTION_MOVE,
                    listOf(Triple(0, p1x, p1y), Triple(1, f1x, f1y)),
                )
                dispatchPointerList(
                    pad, loc, t0, t0 + 40L,
                    MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    listOf(Triple(0, p1x, p1y), Triple(1, f1x, f1y)),
                )
                dispatchPointerList(pad, loc, t0, t0 + 56L, MotionEvent.ACTION_MOVE, listOf(Triple(0, (p1x + p2x) * 0.5f, p2y)))
                dispatchPointerList(pad, loc, t0, t0 + 72L, MotionEvent.ACTION_UP, listOf(Triple(0, p2x, p2y)))
            }
            assertTrue("Normal non-drawing pointer lift should let drawing finger complete L", waitUntil { !prefs.featureEnabled("dwell") })
        } finally {
            GestureShortcuts.remove(targetContext, gestureName, prefs)
            prefs.setFeatureEnabled("dwell", false)
            prefs.gestureTwoFingerEntryEnabled = false
            prefs.setFeatureEnabled("gestures", false)
        }
    }

    @Test
    fun shortcutPointerUpCanceledAbortsSafelyAndConsumesRemainingStream() {
        Assume.assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
        val cancelFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) MotionEvent.FLAG_CANCELED else 0
        val prefs = Prefs(targetContext)
        val gestureName = "e2e-cancel-${SystemClock.uptimeMillis()}"
        val template = Gesture().apply {
            addStroke(
                GestureStroke(
                    arrayListOf(
                        GesturePoint(0f, 0f, 0L),
                        GesturePoint(0f, 200f, 40L),
                        GesturePoint(160f, 200f, 80L),
                    ),
                ),
            )
        }
        prefs.setFeatureEnabled("gestures", true)
        prefs.setFeatureEnabled("dwell", false)
        prefs.gestureTwoFingerEntryEnabled = true
        prefs.setGestureAction(gestureName, "dwell_toggle")
        assertTrue(GestureShortcuts.save(targetContext, gestureName, template))
        try {
            val service = enableAccessibilityService()
            assertTrue(waitForPadReady(service))

            // 1. Button-armed active drawing finger draws L, then gets ACTION_POINTER_UP | FLAG_CANCELED.
            val before1 = snapshotOnMain(service)
            val dispatchBefore1 = service.lastGestureDispatchNsForTest
            instrumentation.runOnMainSync {
                val pad = requireNotNull(service.padAreaForTest())
                val loc = IntArray(2)
                pad.getLocationOnScreen(loc)
                val t0 = SystemClock.uptimeMillis()
                val p0x = loc[0] + pad.width * 0.25f
                val p0y = loc[1] + pad.height * 0.25f
                val p1x = loc[0] + pad.width * 0.25f
                val p1y = loc[1] + pad.height * 0.75f
                val p2x = loc[0] + pad.width * 0.78f
                val p2y = loc[1] + pad.height * 0.75f
                val f1x = loc[0] + pad.width * 0.55f
                val f1y = loc[1] + pad.height * 0.45f

                service.performAction(PadAction.GESTURE_SHORTCUT, withHaptic = false)
                assertTrue(service.isShortcutDrawingForTest)
                dispatchPointerList(pad, loc, t0, t0, MotionEvent.ACTION_DOWN, listOf(Triple(0, p0x, p0y)))
                dispatchPointerList(pad, loc, t0, t0 + 16L, MotionEvent.ACTION_MOVE, listOf(Triple(0, p1x, p1y)))
                dispatchPointerList(pad, loc, t0, t0 + 32L, MotionEvent.ACTION_MOVE, listOf(Triple(0, p2x, p2y)))
                dispatchPointerList(
                    pad, loc, t0, t0 + 44L,
                    MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    listOf(Triple(0, p2x, p2y), Triple(1, f1x, f1y)),
                )
                dispatchPointerList(
                    pad, loc, t0, t0 + 56L,
                    MotionEvent.ACTION_POINTER_UP or (0 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    listOf(Triple(0, p2x, p2y), Triple(1, f1x, f1y)),
                    flags = cancelFlag,
                )
                assertFalse(service.isShortcutDrawingForTest)
                assertTrue(service.isShortcutConsumingCanceledStreamForTest)
                dispatchPointerList(pad, loc, t0, t0 + 72L, MotionEvent.ACTION_MOVE, listOf(Triple(1, f1x + 50f, f1y)))
                dispatchPointerList(pad, loc, t0, t0 + 88L, MotionEvent.ACTION_UP, listOf(Triple(1, f1x + 50f, f1y)))
                assertFalse(service.isShortcutDrawingForTest)
                assertFalse(service.isShortcutConsumingCanceledStreamForTest)
            }
            instrumentation.waitForIdleSync()
            val after1 = snapshotOnMain(service)
            assertFalse("Canceled drawing finger must not match gesture", prefs.featureEnabled("dwell"))
            assertEquals("Canceled stream must not dispatch a click", dispatchBefore1, service.lastGestureDispatchNsForTest)
            assertEquals(before1.cursorX, after1.cursorX, 0.5f)
            assertEquals(before1.cursorY, after1.cursorY, 0.5f)

            // 2. Two-finger entry canceled before picking pointer: remaining finger drawing L must be consumed.
            val before2 = snapshotOnMain(service)
            val dispatchBefore2 = service.lastGestureDispatchNsForTest
            instrumentation.runOnMainSync {
                val pad = requireNotNull(service.padAreaForTest())
                val loc = IntArray(2)
                pad.getLocationOnScreen(loc)
                val t0 = SystemClock.uptimeMillis()
                val p0x = loc[0] + pad.width * 0.28f
                val p0y = loc[1] + pad.height * 0.26f
                val p1x = loc[0] + pad.width * 0.28f
                val p1y = loc[1] + pad.height * 0.74f
                val p2x = loc[0] + pad.width * 0.78f
                val p2y = loc[1] + pad.height * 0.74f
                val f1x = loc[0] + pad.width * 0.68f
                val f1y = loc[1] + pad.height * 0.30f

                dispatchPointerList(pad, loc, t0, t0, MotionEvent.ACTION_DOWN, listOf(Triple(0, p0x, p0y)))
                dispatchPointerList(
                    pad, loc, t0, t0 + 12L,
                    MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    listOf(Triple(0, p0x, p0y), Triple(1, f1x, f1y)),
                )
                assertTrue(service.isShortcutDrawingForTest)
                dispatchPointerList(
                    pad, loc, t0, t0 + 24L,
                    MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    listOf(Triple(0, p0x, p0y), Triple(1, f1x, f1y)),
                    flags = cancelFlag,
                )
                assertFalse(service.isShortcutDrawingForTest)
                assertTrue(service.isShortcutConsumingCanceledStreamForTest)
                dispatchPointerList(pad, loc, t0, t0 + 40L, MotionEvent.ACTION_MOVE, listOf(Triple(0, p1x, p1y)))
                dispatchPointerList(pad, loc, t0, t0 + 56L, MotionEvent.ACTION_MOVE, listOf(Triple(0, p2x, p2y)))
                dispatchPointerList(pad, loc, t0, t0 + 72L, MotionEvent.ACTION_UP, listOf(Triple(0, p2x, p2y)))
                assertFalse(service.isShortcutDrawingForTest)
                assertFalse(service.isShortcutConsumingCanceledStreamForTest)
            }
            instrumentation.waitForIdleSync()
            val after2 = snapshotOnMain(service)
            assertFalse("Canceled two-finger entry must not hand off or match", prefs.featureEnabled("dwell"))
            assertEquals(dispatchBefore2, service.lastGestureDispatchNsForTest)
            assertEquals(before2.cursorX, after2.cursorX, 0.5f)
            assertEquals(before2.cursorY, after2.cursorY, 0.5f)

            // 3. Two-finger entry canceled before moving + remaining finger lifts stationary: must not re-arm or click.
            val dispatchBefore3 = service.lastGestureDispatchNsForTest
            instrumentation.runOnMainSync {
                val pad = requireNotNull(service.padAreaForTest())
                val loc = IntArray(2)
                pad.getLocationOnScreen(loc)
                val t0 = SystemClock.uptimeMillis()
                val x1 = loc[0] + pad.width * 0.35f
                val y1 = loc[1] + pad.height * 0.45f
                val x2 = loc[0] + pad.width * 0.65f
                val y2 = loc[1] + pad.height * 0.45f

                dispatchPointerList(pad, loc, t0, t0, MotionEvent.ACTION_DOWN, listOf(Triple(0, x1, y1)))
                dispatchPointerList(
                    pad, loc, t0, t0 + 12L,
                    MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    listOf(Triple(0, x1, y1), Triple(1, x2, y2)),
                )
                dispatchPointerList(
                    pad, loc, t0, t0 + 24L,
                    MotionEvent.ACTION_POINTER_UP or (0 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    listOf(Triple(0, x1, y1), Triple(1, x2, y2)),
                    flags = cancelFlag,
                )
                assertFalse(service.isShortcutDrawingForTest)
                assertTrue(service.isShortcutConsumingCanceledStreamForTest)
                dispatchPointerList(pad, loc, t0, t0 + 40L, MotionEvent.ACTION_UP, listOf(Triple(1, x2, y2)))
                assertFalse("Canceled two-finger tap must not re-arm shortcut drawing", service.isShortcutDrawingForTest)
                assertFalse(service.isShortcutConsumingCanceledStreamForTest)
            }
            instrumentation.waitForIdleSync()
            assertEquals(dispatchBefore3, service.lastGestureDispatchNsForTest)
            assertFalse(prefs.featureEnabled("dwell"))

            // 4. Two-finger entry after finger 0 starts drawing L, then second entry finger gets FLAG_CANCELED.
            val before4 = snapshotOnMain(service)
            val dispatchBefore4 = service.lastGestureDispatchNsForTest
            instrumentation.runOnMainSync {
                val pad = requireNotNull(service.padAreaForTest())
                val loc = IntArray(2)
                pad.getLocationOnScreen(loc)
                val t0 = SystemClock.uptimeMillis()
                val f1x = loc[0] + pad.width * 0.72f
                val f1y = loc[1] + pad.height * 0.30f
                val p0x = loc[0] + pad.width * 0.28f
                val p0y = loc[1] + pad.height * 0.26f
                val p1x = loc[0] + pad.width * 0.28f
                val p1y = loc[1] + pad.height * 0.74f
                val p2x = loc[0] + pad.width * 0.78f
                val p2y = loc[1] + pad.height * 0.74f

                dispatchPointerList(pad, loc, t0, t0, MotionEvent.ACTION_DOWN, listOf(Triple(0, p0x, p0y)))
                dispatchPointerList(
                    pad, loc, t0, t0 + 12L,
                    MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    listOf(Triple(0, p0x, p0y), Triple(1, f1x, f1y)),
                )
                dispatchPointerList(
                    pad, loc, t0, t0 + 28L,
                    MotionEvent.ACTION_MOVE,
                    listOf(Triple(0, p1x, p1y), Triple(1, f1x, f1y)),
                )
                dispatchPointerList(
                    pad, loc, t0, t0 + 44L,
                    MotionEvent.ACTION_MOVE,
                    listOf(Triple(0, p2x, p2y), Triple(1, f1x, f1y)),
                )
                dispatchPointerList(
                    pad, loc, t0, t0 + 56L,
                    MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    listOf(Triple(0, p2x, p2y), Triple(1, f1x, f1y)),
                    flags = cancelFlag,
                )
                assertFalse(service.isShortcutDrawingForTest)
                assertTrue(service.isShortcutConsumingCanceledStreamForTest)
                dispatchPointerList(pad, loc, t0, t0 + 72L, MotionEvent.ACTION_UP, listOf(Triple(0, p2x, p2y)))
                assertFalse(service.isShortcutDrawingForTest)
                assertFalse(service.isShortcutConsumingCanceledStreamForTest)
            }
            instrumentation.waitForIdleSync()
            val after4 = snapshotOnMain(service)
            assertFalse("Canceled second entry finger must abort active two-finger shortcut", prefs.featureEnabled("dwell"))
            assertEquals(dispatchBefore4, service.lastGestureDispatchNsForTest)
            assertEquals(before4.cursorX, after4.cursorX, 0.5f)
            assertEquals(before4.cursorY, after4.cursorY, 0.5f)

            // 5. Next fresh touch stream behaves normally as touchpad cursor movement.
            val beforeFresh = snapshotOnMain(service)
            instrumentation.runOnMainSync {
                val pad = requireNotNull(service.padAreaForTest())
                val loc = IntArray(2)
                pad.getLocationOnScreen(loc)
                val t0 = SystemClock.uptimeMillis()
                val sx = loc[0] + pad.width * 0.30f
                val sy = loc[1] + pad.height * 0.50f
                dispatchScreenTouch(pad, loc, MotionEvent.ACTION_DOWN, t0, t0, sx, sy)
                dispatchScreenTouch(pad, loc, MotionEvent.ACTION_MOVE, t0, t0 + 16L, sx + 80f, sy)
                dispatchScreenTouch(pad, loc, MotionEvent.ACTION_UP, t0, t0 + 32L, sx + 80f, sy)
            }
            assertTrue(
                "Fresh touch after canceled shortcut should move cursor normally",
                snapshotOnMain(service).cursorX > beforeFresh.cursorX + 5f,
            )
        } finally {
            GestureShortcuts.remove(targetContext, gestureName, prefs)
            prefs.setFeatureEnabled("dwell", false)
            prefs.gestureTwoFingerEntryEnabled = false
            prefs.setFeatureEnabled("gestures", false)
        }
    }

    @Test
    fun touchpadSwipeMovesCursorAndToggleMinimizeSwitchesToFloatingBallAndBack() {
        val service = enableAccessibilityService()
        assertTrue("Touchpad surface should be laid out with positive bounds", waitForPadReady(service))

        val before = snapshotOnMain(service)
        instrumentation.runOnMainSync {
            val pad = requireNotNull(service.padAreaForTest())
            val padLoc = IntArray(2)
            pad.getLocationOnScreen(padLoc)
            val startRawX = padLoc[0] + pad.width * 0.35f
            val startRawY = padLoc[1] + pad.height * 0.65f
            val downTime = SystemClock.uptimeMillis()

            dispatchScreenTouch(pad, padLoc, MotionEvent.ACTION_DOWN, downTime, downTime, startRawX, startRawY)
            val steps = 6
            for (i in 1..steps) {
                val frac = i.toFloat() / steps
                dispatchScreenTouch(
                    pad,
                    padLoc,
                    MotionEvent.ACTION_MOVE,
                    downTime,
                    downTime + i * 16L,
                    startRawX + 90f * frac,
                    startRawY - 60f * frac,
                )
            }
            dispatchScreenTouch(
                pad,
                padLoc,
                MotionEvent.ACTION_UP,
                downTime,
                downTime + (steps + 1) * 16L,
                startRawX + 90f,
                startRawY - 60f,
            )
        }

        val afterSwipe = snapshotOnMain(service)
        assertTrue(
            "Swiping right on touchpad should increase cursorX (before=${before.cursorX}, after=${afterSwipe.cursorX})",
            afterSwipe.cursorX > before.cursorX + 5f,
        )
        assertTrue(
            "Swiping up on touchpad should decrease cursorY (before=${before.cursorY}, after=${afterSwipe.cursorY})",
            afterSwipe.cursorY < before.cursorY - 5f,
        )

        instrumentation.runOnMainSync { service.toggleMinimize() }
        assertTrue(
            "toggleMinimize() should minimize panel into attached floating ball and hide cursor",
            waitUntil(timeoutMs = 5_000L) {
                val s = snapshotOnMain(service)
                s.floatingBallAttached && !s.isFullPanelVisible && !s.cursorVisible
            },
        )
        assertTrue("Prefs.minimized should persist as true", Prefs(targetContext).minimized)

        instrumentation.runOnMainSync { service.toggleMinimize() }
        assertTrue(
            "Second toggleMinimize() should expand back to full panel and visible cursor",
            waitUntil(timeoutMs = 5_000L) {
                val s = snapshotOnMain(service)
                s.isFullPanelVisible && s.panelAttached && s.cursorVisible
            },
        )
        assertFalse("Prefs.minimized should persist as false after expand", Prefs(targetContext).minimized)
    }

    @Test
    fun liveReloadAppearanceAndDisplayRotationKeepOverlaysHealthy() {
        val service = enableAccessibilityService()

        ActivityScenario.launch(MainActivity::class.java).use {
            instrumentation.waitForIdleSync()

            val prefs = Prefs(targetContext)
            prefs.themeMode = ThemeMode.DARK
            prefs.opacityPercent = 45
            prefs.autoHideLandscape = false
            prefs.applyButtonPageCount(2)

            instrumentation.runOnMainSync {
                service.updatePanelAppearance()
                service.updatePanelGeometry()
                service.updateCursorAppearance()
                service.updateTouchRingAppearance()
                service.updateRadialMenuAppearance()
                service.reload()
                service.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
                service.onInterrupt()
            }

            assertTrue(
                "Service overlays should stay healthy and reset to page 0 after reload, trimMemory, and interrupt (state=${snapshotOnMain(service)})",
                waitUntil(timeoutMs = 5_000L) {
                    val s = snapshotOnMain(service)
                    s.panelAttached && s.isFullPanelVisible && s.activePage == 0
                },
            )

            instrumentation.runOnMainSync {
                service.previewButtonPage(1, animate = false)
            }
            assertTrue(
                "previewButtonPage(1) should switch activePage in-place without detaching panel (state=${snapshotOnMain(service)})",
                waitUntil(timeoutMs = 5_000L) {
                    val s = snapshotOnMain(service)
                    s.panelAttached && s.isFullPanelVisible && s.activePage == 1
                },
            )

            val initialLandscape = snapshotOnMain(service).isLandscape
            setUserRotation(1)
            assertTrue(
                "Service should adapt to rotated orientation with valid dimensions (state=${snapshotOnMain(service)})",
                waitUntil(timeoutMs = 8_000L, stepMs = 150L) {
                    val s = snapshotOnMain(service)
                    val flipped = s.isLandscape != initialLandscape
                    val dimsMatch = if (s.isLandscape) s.screenW > s.screenH else s.screenH > s.screenW
                    flipped && dimsMatch && s.panelAttached
                },
            )

            setUserRotation(0)
            assertTrue(
                "Service should adapt back to natural orientation with valid dimensions (state=${snapshotOnMain(service)})",
                waitUntil(timeoutMs = 8_000L, stepMs = 150L) {
                    val s = snapshotOnMain(service)
                    val restored = s.isLandscape == initialLandscape
                    val dimsMatch = if (s.isLandscape) s.screenW > s.screenH else s.screenH > s.screenW
                    restored && dimsMatch && s.panelAttached && s.isFullPanelVisible
                },
            )
            assertEquals("Service singleton should remain the same healthy instance", service, TouchpadService.instance)
        }
    }

    @Test
    fun actionButtonTouchPressFeedbackLongPressActionPickerAndCommitWorkEndToEnd() {
        Prefs(targetContext).apply {
            buttonCount = 8
            longPressButtonToCustomize = true
            buttonCustomizeHoldMs = 300
            pressFeedback = true
            setButtonPage(
                0,
                listOf(
                    PadAction.MOVE_PANEL,
                    PadAction.CLICK,
                    PadAction.SCROLL_UP,
                    PadAction.SCROLL_DOWN,
                    PadAction.BACK,
                    PadAction.HOME,
                    PadAction.RECENTS,
                    PadAction.MINIMIZE,
                ),
            )
        }
        val service = enableAccessibilityService()
        assertTrue(waitForPadReady(service))

        // 1. Real touch down -> move -> up on CLICK button exercises attachActionButtonBehavior + PressFeedback
        instrumentation.runOnMainSync {
            val btn = requireNotNull(service.actionButtonViewForTest(PadAction.CLICK))
            val loc = IntArray(2)
            btn.getLocationOnScreen(loc)
            val cx = loc[0] + btn.width * 0.5f
            val cy = loc[1] + btn.height * 0.5f
            val down = SystemClock.uptimeMillis()
            dispatchScreenTouch(btn, loc, MotionEvent.ACTION_DOWN, down, down, cx, cy)
            dispatchScreenTouch(btn, loc, MotionEvent.ACTION_MOVE, down, down + 20L, cx + 2f, cy + 2f)
            dispatchScreenTouch(btn, loc, MotionEvent.ACTION_UP, down, down + 45L, cx + 2f, cy + 2f)
        }
        instrumentation.waitForIdleSync()

        // 2. Long-press SCROLL_UP button -> opens in-overlay ActionPicker & raises panel/cursor above dialog
        val holdLoc = IntArray(2)
        val holdCenter = FloatArray(2)
        var holdDown = 0L
        instrumentation.runOnMainSync {
            val btn = requireNotNull(service.actionButtonViewForTest(PadAction.SCROLL_UP))
            btn.getLocationOnScreen(holdLoc)
            holdCenter[0] = holdLoc[0] + btn.width * 0.5f
            holdCenter[1] = holdLoc[1] + btn.height * 0.5f
            holdDown = SystemClock.uptimeMillis()
            dispatchScreenTouch(btn, holdLoc, MotionEvent.ACTION_DOWN, holdDown, holdDown, holdCenter[0], holdCenter[1])
        }
        assertTrue(
            "Long-pressing an action button should show ActionPicker overlay dialog",
            waitUntil(timeoutMs = 4_000L) {
                var showing = false
                instrumentation.runOnMainSync { showing = service.activeDialogForTest()?.isShowing == true }
                showing
            },
        )
        instrumentation.runOnMainSync {
            val btn = service.actionButtonViewForTest(PadAction.SCROLL_UP)
            if (btn != null) {
                dispatchScreenTouch(btn, holdLoc, MotionEvent.ACTION_UP, holdDown, SystemClock.uptimeMillis(), holdCenter[0], holdCenter[1])
            }
        }

        // 3. Pick an alternate action row from the overlay ActionPicker and confirm Prefs updated
        var pickedAction: PadAction? = null
        instrumentation.runOnMainSync {
            val dialog = requireNotNull(service.activeDialogForTest())
            val decor = requireNotNull(dialog.window?.decorView)
            fun findListView(v: View): android.widget.ListView? {
                if (v is android.widget.ListView) return v
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) {
                        findListView(v.getChildAt(i))?.let { return it }
                    }
                }
                return null
            }
            val listView = requireNotNull(findListView(decor)) { "Expected ActionPicker ListView" }
            for (i in 0 until listView.childCount) {
                val row = listView.getChildAt(i) as? ViewGroup ?: continue
                val card = row.getChildAt(0) ?: continue
                val tag = card.tag as? String ?: continue
                if (!tag.startsWith("action_picker_item_")) continue
                val candidate = PadAction.fromId(tag.removePrefix("action_picker_item_")) ?: continue
                if (candidate != PadAction.SCROLL_UP && candidate != PadAction.MOVE_PANEL) {
                    val local = Rect()
                    if (!card.getLocalVisibleRect(local)) continue
                    val position = IntArray(2)
                    card.getLocationOnScreen(position)
                    pickedAction = candidate
                    service.moveCursorForTest(
                        position[0] + local.exactCenterX(),
                        position[1] + local.exactCenterY(),
                    )
                    service.performAction(PadAction.CLICK)
                    break
                }
            }
        }
        assertNotNull("Expected an alternate ActionPicker row to commit", pickedAction)
        assertTrue(
            "ActionPicker dialog should dismiss and persist committed slot action",
            waitUntil(timeoutMs = 4_000L) {
                var closed = false
                instrumentation.runOnMainSync { closed = service.activeDialogForTest() == null }
                closed && Prefs(targetContext).buttonPages()[0][2] == pickedAction
            },
        )
    }

    @Test
    fun screenOffOnLifecycleCustomBgAndCustomSwipeRecoverCleanly() {
        // Save a real custom touchpad wallpaper so TouchpadBgMemoryController + loadBackgroundBitmapForCrop run live
        val srcPng = File(targetContext.cacheDir, "e2e_pad_bg.png")
        val bmp = Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(40, 90, 140))
        }
        try {
            FileOutputStream(srcPng).use { fos -> bmp.compress(Bitmap.CompressFormat.PNG, 90, fos) }
        } finally {
            bmp.recycle()
        }
        assertTrue(
            CustomBackgroundManager.saveBackgroundFromUri(
                targetContext,
                Uri.fromFile(srcPng),
                CustomBackgroundManager.getTouchpadBgSaveFile(targetContext),
                maxDim = 1200,
            ),
        )
        srcPng.delete()

        Prefs(targetContext).apply {
            buttonPageCount = 2
            padDragLockGestureEnabled = false
            longPressMs = 300
        }
        val service = enableAccessibilityService()
        assertTrue(waitForPadReady(service))

        try {
            // 1. Custom swipe gesture (padDragLockGestureEnabled=false: long hold on pad -> drag -> release)
            val padLoc = IntArray(2)
            val padStart = FloatArray(2)
            var swipeDown = 0L
            instrumentation.runOnMainSync {
                service.reloadTouchpadBackground()
                service.updateCursorAppearance(previewHand = true)
                val pad = requireNotNull(service.padAreaForTest())
                pad.getLocationOnScreen(padLoc)
                padStart[0] = padLoc[0] + pad.width * 0.35f
                padStart[1] = padLoc[1] + pad.height * 0.5f
                swipeDown = SystemClock.uptimeMillis()
                dispatchScreenTouch(pad, padLoc, MotionEvent.ACTION_DOWN, swipeDown, swipeDown, padStart[0], padStart[1])
            }
            SystemClock.sleep(420L)
            instrumentation.runOnMainSync {
                val pad = requireNotNull(service.padAreaForTest())
                val t = SystemClock.uptimeMillis()
                dispatchScreenTouch(pad, padLoc, MotionEvent.ACTION_MOVE, swipeDown, t, padStart[0] + 60f, padStart[1] - 40f)
                dispatchScreenTouch(pad, padLoc, MotionEvent.ACTION_MOVE, swipeDown, t + 20L, padStart[0] + 120f, padStart[1] - 80f)
                dispatchScreenTouch(pad, padLoc, MotionEvent.ACTION_UP, swipeDown, t + 40L, padStart[0] + 120f, padStart[1] - 80f)
            }
            instrumentation.waitForIdleSync()

            // 2. Switch to sub-page 1, then simulate screen OFF -> ON + USER_PRESENT
            instrumentation.runOnMainSync {
                service.previewButtonPage(1, animate = false)
            }
            assertTrue(waitUntil { snapshotOnMain(service).activePage == 1 })

            instrumentation.runOnMainSync {
                service.simulateScreenPowerForTest(screenOff = true)
            }
            assertEquals("Screen-off must reset active page back to 0", 0, snapshotOnMain(service).activePage)

            instrumentation.runOnMainSync {
                service.simulateScreenPowerForTest(screenOff = false)
            }
            assertTrue(
                "Panel should remain healthy after screen wake",
                waitUntil { snapshotOnMain(service).panelAttached && snapshotOnMain(service).isFullPanelVisible },
            )

            // 3. Minimize to floating ball, trim memory (releases bg bitmap), then screen off -> wake relayout
            instrumentation.runOnMainSync {
                service.toggleMinimize()
            }
            assertTrue(waitUntil { snapshotOnMain(service).floatingBallAttached })
            instrumentation.runOnMainSync {
                service.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
                service.simulateScreenPowerForTest(screenOff = true)
                service.simulateScreenPowerForTest(screenOff = false)
            }
            assertTrue(
                "Floating ball should stay attached and healthy after wake relayout",
                waitUntil { snapshotOnMain(service).floatingBallAttached },
            )
        } finally {
            CustomBackgroundManager.clearTouchpadBg(targetContext)
        }
    }

    @Test
    fun panelFlickGlideCancelCustomLayoutPinholeAutoReturnAndAllActionsWorkEndToEnd() {
        Prefs(targetContext).apply {
            customLayoutEnabled = true
            buttonPageCount = 2
            buttonPageAutoReturn = true
            setButtonPage(
                0,
                listOf(
                    PadAction.MOVE_PANEL,
                    PadAction.NEXT_PAGE,
                    PadAction.NONE,
                    PadAction.CLICK,
                    PadAction.SCROLL_UP,
                    PadAction.SCROLL_DOWN,
                    PadAction.BACK,
                    PadAction.HOME,
                    PadAction.RESIZE_PANEL,
                    PadAction.DRAG_LOCK,
                ),
            )
            setButtonPage(
                1,
                listOf(
                    PadAction.MOVE_PANEL,
                    PadAction.SCROLL_UP,
                    PadAction.NONE,
                    PadAction.CLICK,
                    PadAction.BACK,
                    PadAction.HOME,
                    PadAction.ZOOM_IN,
                    PadAction.MINIMIZE,
                ),
            )
        }
        val service = enableAccessibilityService()
        assertTrue(waitForPadReady(service))

        // 1. Fast flick on MOVE_PANEL triggers inertial panel glide -> let it naturally decelerate & persist position
        val screenH = snapshotOnMain(service).screenH
        instrumentation.runOnMainSync {
            val handle = requireNotNull(service.actionButtonViewForTest(PadAction.MOVE_PANEL))
            val loc = IntArray(2)
            handle.getLocationOnScreen(loc)
            val sx = loc[0] + handle.width * 0.5f
            val sy = loc[1] + handle.height * 0.5f
            val dy = if (sy > screenH * 0.5f) -220f else 220f
            val down = SystemClock.uptimeMillis()
            dispatchScreenTouch(handle, loc, MotionEvent.ACTION_DOWN, down, down, sx, sy)
            dispatchScreenTouch(handle, loc, MotionEvent.ACTION_MOVE, down, down + 12L, sx + 40f, sy + dy * 0.4f)
            dispatchScreenTouch(handle, loc, MotionEvent.ACTION_MOVE, down, down + 24L, sx + 90f, sy + dy)
            dispatchScreenTouch(handle, loc, MotionEvent.ACTION_UP, down, down + 32L, sx + 90f, sy + dy)
        }
        // Wait for natural glide settle + subpixel decay
        SystemClock.sleep(480L)
        // Second flick interrupted early by pad touch -> exercises cancelPanelGlide
        instrumentation.runOnMainSync {
            val handle = requireNotNull(service.actionButtonViewForTest(PadAction.MOVE_PANEL))
            val loc = IntArray(2)
            handle.getLocationOnScreen(loc)
            val sx = loc[0] + handle.width * 0.5f
            val sy = loc[1] + handle.height * 0.5f
            val dy = if (sy > screenH * 0.5f) -200f else 200f
            val down = SystemClock.uptimeMillis()
            dispatchScreenTouch(handle, loc, MotionEvent.ACTION_DOWN, down, down, sx, sy)
            dispatchScreenTouch(handle, loc, MotionEvent.ACTION_MOVE, down, down + 12L, sx - 40f, sy + dy * 0.5f)
            dispatchScreenTouch(handle, loc, MotionEvent.ACTION_MOVE, down, down + 24L, sx - 80f, sy + dy)
            dispatchScreenTouch(handle, loc, MotionEvent.ACTION_UP, down, down + 32L, sx - 80f, sy + dy)
        }
        SystemClock.sleep(60L)
        // Touching pad interrupts active glide and persists position
        instrumentation.runOnMainSync {
            val pad = requireNotNull(service.padAreaForTest())
            val loc = IntArray(2)
            pad.getLocationOnScreen(loc)
            val cx = loc[0] + pad.width * 0.5f
            val cy = loc[1] + pad.height * 0.5f
            val down = SystemClock.uptimeMillis()
            dispatchScreenTouch(pad, loc, MotionEvent.ACTION_DOWN, down, down, cx, cy)
            dispatchScreenTouch(pad, loc, MotionEvent.ACTION_CANCEL, down, down + 20L, cx, cy)
        }

        // 2. Live MOVE_PANEL drag across Choreographer frames -> exercises doFrame(movingPanel) + commitActiveInteractionIfAny(cancelActiveMove)
        instrumentation.runOnMainSync {
            val handle = requireNotNull(service.actionButtonViewForTest(PadAction.MOVE_PANEL))
            val loc = IntArray(2)
            handle.getLocationOnScreen(loc)
            val sx = loc[0] + handle.width * 0.5f
            val sy = loc[1] + handle.height * 0.5f
            val down = SystemClock.uptimeMillis()
            dispatchScreenTouch(handle, loc, MotionEvent.ACTION_DOWN, down, down, sx, sy)
            dispatchScreenTouch(handle, loc, MotionEvent.ACTION_MOVE, down, down + 16L, sx + 55f, sy + 35f)
        }
        // Sleep across several Choreographer frames so both active-motion & pause-decay branches execute
        SystemClock.sleep(110L)
        // Minimizing mid-drag exercises commitActiveInteractionIfAny -> cancelActiveMove
        instrumentation.runOnMainSync {
            service.performAction(PadAction.MINIMIZE, withHaptic = false)
        }
        assertTrue(waitUntil(timeoutMs = 3_000L) { snapshotOnMain(service).floatingBallAttached })
        instrumentation.runOnMainSync {
            service.performAction(PadAction.MINIMIZE, withHaptic = false)
        }
        assertTrue(waitForPadReady(service))

        // 2b. Live RESIZE_PANEL drag interrupted by minimize -> exercises cancelActiveResize
        instrumentation.runOnMainSync {
            val resizeHandle = service.actionButtonViewForTest(PadAction.RESIZE_PANEL)
            if (resizeHandle != null) {
                val loc = IntArray(2)
                resizeHandle.getLocationOnScreen(loc)
                val sx = loc[0] + resizeHandle.width * 0.5f
                val sy = loc[1] + resizeHandle.height * 0.5f
                val down = SystemClock.uptimeMillis()
                dispatchScreenTouch(resizeHandle, loc, MotionEvent.ACTION_DOWN, down, down, sx, sy)
                dispatchScreenTouch(resizeHandle, loc, MotionEvent.ACTION_MOVE, down, down + 16L, sx + 30f, sy + 20f)
                service.performAction(PadAction.MINIMIZE, withHaptic = false)
            }
        }
        if (snapshotOnMain(service).floatingBallAttached) {
            instrumentation.runOnMainSync { service.performAction(PadAction.MINIMIZE, withHaptic = false) }
            assertTrue(waitForPadReady(service))
        }

        // 2c. Exercise DRAG_LOCK refreshDragButtons, live previewDivider, updateCursorAppearance, updatePanelAppearance,
        //     updateTouchRingAppearance, cancelKeepAliveNotification, onConfigurationChanged, and 2-pointer ACTION_POINTER_UP on action button
        instrumentation.runOnMainSync {
            service.performAction(PadAction.DRAG_LOCK, withHaptic = false)
            service.performAction(PadAction.DRAG_LOCK, withHaptic = false)
            service.previewDivider(0, Prefs(targetContext).customLayoutForPage(0))
            Prefs(targetContext).cursorSizeDp = 34
            service.updateCursorAppearance(previewHand = true)
            service.updateCursorAppearance(previewHand = false)
            service.updatePanelAppearance()
            service.updateTouchRingAppearance()
            service.cancelKeepAliveNotification()
            service.onConfigurationChanged(android.content.res.Configuration(service.resources.configuration))

            val backBtn = requireNotNull(service.actionButtonViewForTest(PadAction.BACK))
            val loc = IntArray(2)
            backBtn.getLocationOnScreen(loc)
            val cx = loc[0] + backBtn.width * 0.5f
            val cy = loc[1] + backBtn.height * 0.5f
            val cancelFlag = if (android.os.Build.VERSION.SDK_INT >= 33) MotionEvent.FLAG_CANCELED else 0
            fun sendBtnPointerUp(downTs: Long, flags: Int) {
                dispatchScreenTouch(backBtn, loc, MotionEvent.ACTION_DOWN, downTs, downTs, cx, cy)
                val props = arrayOf(
                    MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER },
                    MotionEvent.PointerProperties().apply { id = 1; toolType = MotionEvent.TOOL_TYPE_FINGER },
                )
                val coords = arrayOf(
                    MotionEvent.PointerCoords().apply { x = cx; y = cy; pressure = 1f; size = 1f },
                    MotionEvent.PointerCoords().apply { x = cx + 40f; y = cy; pressure = 1f; size = 1f },
                )
                val ev = MotionEvent.obtain(
                    downTs, downTs + 20L,
                    MotionEvent.ACTION_POINTER_UP or (0 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    2, props, coords, 0, 0, 1f, 1f, 0, 0, 0, flags,
                )
                try {
                    ev.offsetLocation(-loc[0].toFloat(), -loc[1].toFloat())
                    backBtn.dispatchTouchEvent(ev)
                } finally {
                    ev.recycle()
                }
            }
            val now = SystemClock.uptimeMillis()
            sendBtnPointerUp(now, cancelFlag)
            sendBtnPointerUp(now + 40L, 0)
        }

        // 3. Switch to page 1: exercise ZOOM_IN hold, repeatable SCROLL_UP auto-return, and ActionPicker dismiss -> resumeAutoReturnAfterPicker
        instrumentation.runOnMainSync {
            service.previewButtonPage(1, animate = false)
        }
        assertTrue(waitUntil { snapshotOnMain(service).activePage == 1 })
        var zoomDownTs = 0L
        val zoomLoc = IntArray(2)
        val zoomCenter = FloatArray(2)
        instrumentation.runOnMainSync {
            val zoomBtn = service.actionButtonViewForTest(PadAction.ZOOM_IN)
            if (zoomBtn != null) {
                zoomBtn.getLocationOnScreen(zoomLoc)
                zoomCenter[0] = zoomLoc[0] + zoomBtn.width * 0.5f
                zoomCenter[1] = zoomLoc[1] + zoomBtn.height * 0.5f
                zoomDownTs = SystemClock.uptimeMillis()
                dispatchScreenTouch(zoomBtn, zoomLoc, MotionEvent.ACTION_DOWN, zoomDownTs, zoomDownTs, zoomCenter[0], zoomCenter[1])
            }
        }
        SystemClock.sleep(420L)
        instrumentation.runOnMainSync {
            val zoomBtn = service.actionButtonViewForTest(PadAction.ZOOM_IN)
            if (zoomBtn != null && zoomDownTs > 0L) {
                dispatchScreenTouch(zoomBtn, zoomLoc, MotionEvent.ACTION_UP, zoomDownTs, SystemClock.uptimeMillis(), zoomCenter[0], zoomCenter[1])
            }
        }
        // Long-press action button on page 1 -> open ActionPicker & dismiss -> covers resumeAutoReturnAfterPicker
        instrumentation.runOnMainSync {
            val homeBtn = service.actionButtonViewForTest(PadAction.HOME)
            if (homeBtn != null) {
                val loc = IntArray(2)
                homeBtn.getLocationOnScreen(loc)
                val cx = loc[0] + homeBtn.width * 0.5f
                val cy = loc[1] + homeBtn.height * 0.5f
                val t = SystemClock.uptimeMillis()
                dispatchScreenTouch(homeBtn, loc, MotionEvent.ACTION_DOWN, t, t, cx, cy)
            }
        }
        if (waitUntil(timeoutMs = 2_000L) {
                var shown = false
                instrumentation.runOnMainSync { shown = service.activeDialogForTest()?.isShowing == true }
                shown
            }
        ) {
            instrumentation.runOnMainSync { service.activeDialogForTest()?.dismiss() }
            instrumentation.waitForIdleSync()
        }
        instrumentation.runOnMainSync {
            val scrollBtn = requireNotNull(service.actionButtonViewForTest(PadAction.SCROLL_UP))
            val loc = IntArray(2)
            scrollBtn.getLocationOnScreen(loc)
            val cx = loc[0] + scrollBtn.width * 0.5f
            val cy = loc[1] + scrollBtn.height * 0.5f
            val down = SystemClock.uptimeMillis()
            dispatchScreenTouch(scrollBtn, loc, MotionEvent.ACTION_DOWN, down, down, cx, cy)
            dispatchScreenTouch(scrollBtn, loc, MotionEvent.ACTION_UP, down, down + 30L, cx, cy)
        }
        instrumentation.waitForIdleSync()

        // 4. Exercise ServiceActionDispatcher platform paths (focusEditable, media, volume, flashlight, rotation, settings)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                val content = activity.findViewById<ViewGroup>(android.R.id.content)
                content.addView(
                    android.widget.EditText(activity).apply {
                        isFocusable = true
                        isFocusableInTouchMode = true
                    },
                    FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                )
                // Toggle theme while live TouchpadService is attached -> covers MainActivity.onServiceThemeChanged
                activity.window.decorView.findViewWithTag<View>("theme_mode_dark")?.performClick()
            }
            instrumentation.waitForIdleSync()
            SystemClock.sleep(150L)

            instrumentation.runOnMainSync {
                service.performAction(PadAction.KEYBOARD, withHaptic = false)
                service.performAction(PadAction.MEDIA_PLAY_PAUSE, withHaptic = false)
                service.performAction(PadAction.MEDIA_NEXT, withHaptic = false)
                service.performAction(PadAction.MEDIA_PREVIOUS, withHaptic = false)
                service.performAction(PadAction.VOLUME_UP, withHaptic = false)
                service.performAction(PadAction.VOLUME_DOWN, withHaptic = false)
                service.performAction(PadAction.VOLUME_MUTE, withHaptic = false)
                service.performAction(PadAction.VOLUME_PANEL, withHaptic = false)
                service.performAction(PadAction.FLASHLIGHT, withHaptic = false)
                service.performAction(PadAction.ROTATE_CLOCKWISE, withHaptic = false)
                service.performAction(PadAction.SETTINGS, withHaptic = false)
                // Exercise coalesced tap replay & TouchRingOverlay raise-on-panel-rebuild path (without remove())
                service.flushCoalescedTapsForTest(floatArrayOf(120f, 120f, 150f, 150f))
                service.performAction(PadAction.CLICK, withHaptic = false)
                service.performAction(PadAction.MINIMIZE, withHaptic = false)
                service.performAction(PadAction.MINIMIZE, withHaptic = false)
                service.performAction(PadAction.CLICK, withHaptic = false)
            }
            instrumentation.waitForIdleSync()
            assertTrue("Service overlays must remain healthy after full action sweep", snapshotOnMain(service).panelAttached)
        }
    }
}
