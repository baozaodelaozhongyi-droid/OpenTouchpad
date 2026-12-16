package io.github.opentouchpad

import android.app.UiAutomation
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * End-to-end instrumentation suite running in an isolated GMD emulator job.
 * Enables the real AccessibilityService via UiAutomation shell commands to test
 * WindowManager overlay lifecycle, cursor movement, real dispatchGesture() clicks,
 * minimize/expand transitions, live appearance/geometry reloads, and screen rotation.
 */
@RunWith(AndroidJUnit4::class)
class TouchpadServiceE2ETest {

    private val instrumentation
        get() = InstrumentationRegistry.getInstrumentation()

    private val targetContext: Context
        get() = instrumentation.targetContext

    private val serviceComponent: String
        get() = "${targetContext.packageName}/${TouchpadService::class.java.name}"

    @Before
    fun setUp() {
        disableAccessibilityService()
        restoreDisplayRotation()
        resetPrefs()
    }

    @After
    fun tearDown() {
        restoreDisplayRotation()
        disableAccessibilityService()
        resetPrefs()
    }

    private fun resetPrefs() {
        targetContext.getSharedPreferences("opentouchpad", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    private fun shell(command: String): String {
        val uiAutomation = instrumentation.getUiAutomation(
            UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES,
        )
        val pfd = uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().use { it.readText() }
    }

    private fun enableAccessibilityService(): TouchpadService {
        shell("settings put secure enabled_accessibility_services $serviceComponent")
        shell("settings put secure accessibility_enabled 1")
        val connected = waitUntil(timeoutMs = 15_000L) {
            val svc = TouchpadService.instance ?: return@waitUntil false
            val snap = snapshotOnMain(svc)
            snap.panelAttached && snap.screenW > 0 && snap.screenH > 0
        }
        if (!connected) {
            val enabledVal = runCatching { shell("settings get secure enabled_accessibility_services").trim() }.getOrDefault("err")
            val enabledFlag = runCatching { shell("settings get secure accessibility_enabled").trim() }.getOrDefault("err")
            val a11yDump = runCatching { shell("dumpsys accessibility").lineSequence().take(40).joinToString("\n") }.getOrDefault("err")
            throw AssertionError(
                "TouchpadService did not connect within timeout (service=$serviceComponent, " +
                    "enabled_accessibility_services=$enabledVal, accessibility_enabled=$enabledFlag, " +
                    "instance=${TouchpadService.instance})\n$a11yDump",
            )
        }
        return requireNotNull(TouchpadService.instance)
    }

    private fun disableAccessibilityService() {
        runCatching { shell("settings put secure accessibility_enabled 0") }
        runCatching { shell("settings delete secure enabled_accessibility_services") }
        waitUntil(timeoutMs = 10_000L) { TouchpadService.instance == null }
    }

    private fun setUserRotation(rotation: Int) {
        shell("settings put system accelerometer_rotation 0")
        shell("settings put system user_rotation $rotation")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            shell("wm user-rotation lock $rotation")
        }
    }

    private fun restoreDisplayRotation() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                shell("wm user-rotation free")
            }
            shell("settings put system user_rotation 0")
            shell("settings put system accelerometer_rotation 1")
        }
    }

    private fun snapshotOnMain(service: TouchpadService): ServiceOverlaySnapshotForTest {
        val ref = AtomicReference<ServiceOverlaySnapshotForTest>()
        instrumentation.runOnMainSync {
            ref.set(service.snapshotOverlayStateForTest())
        }
        return requireNotNull(ref.get())
    }

    private fun waitUntil(timeoutMs: Long = 6_000L, stepMs: Long = 100L, predicate: () -> Boolean): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (predicate()) return true
            SystemClock.sleep(stepMs)
        }
        return predicate()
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
    fun dragLockInjectsPreviewedPixelsWithAndWithoutInitialHold() {
        val service = enableAccessibilityService()
        val prefs = Prefs(targetContext)
        data class Sample(val action: Int, val x: Float, val y: Float, val time: Long)
        val result = AtomicReference<List<Sample>?>(null)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val content = activity.findViewById<ViewGroup>(android.R.id.content)
                content.addView(object : View(activity) {
                    private val samples = mutableListOf<Sample>()
                    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                        samples += Sample(event.actionMasked, event.rawX, event.rawY, event.eventTime)
                        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                            result.set(samples.toList())
                            samples.clear()
                        }
                        return true
                    }
                }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }
            instrumentation.waitForIdleSync()
            assertTrue(waitUntil {
                val ready = AtomicReference(false)
                instrumentation.runOnMainSync { ready.set((service.padAreaForTest()?.width ?: 0) > 40) }
                ready.get()
            })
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
                    fun send(action: Int, elapsed: Long, dx: Float) {
                        val event = MotionEvent.obtain(down, down + elapsed, action, x + dx, y, 0)
                        try {
                            event.offsetLocation(-loc[0].toFloat(), -loc[1].toFloat())
                            pad.dispatchTouchEvent(event)
                        } finally {
                            event.recycle()
                        }
                    }
                    send(MotionEvent.ACTION_DOWN, 0L, 0f)
                    send(MotionEvent.ACTION_MOVE, 220L, 6f)
                    send(MotionEvent.ACTION_UP, 236L, 10f)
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
                    // At three pixels of travel the last distinct MOVE can be
                    // one pixel before UP. Allow a sampling interval as well.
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
            fun dispatch(action: Int, elapsed: Long) {
                val event = MotionEvent.obtain(
                    down, down + elapsed, action,
                    loc[0] + ball.width / 2f, loc[1] + ball.height / 2f, 0,
                )
                try {
                    event.offsetLocation(-loc[0].toFloat(), -loc[1].toFloat())
                    ball.dispatchTouchEvent(event)
                } finally {
                    event.recycle()
                }
            }
            // A backdated DOWN enqueues both overdue timers on the real main
            // Looper before UP, without blocking the emulator's UI thread.
            dispatch(MotionEvent.ACTION_DOWN, 0L)
            ball.post { dispatch(MotionEvent.ACTION_UP, 90L) }
        }
        assertTrue("Short hardware tap should expand the ball", waitUntil {
            val snap = snapshotOnMain(service)
            snap.isFullPanelVisible && !snap.floatingBallAttached && snap.cursorVisible
        })
        assertFalse(Prefs(targetContext).minimized)
    }

    @Test
    fun touchpadSwipeMovesCursorAndToggleMinimizeSwitchesToFloatingBallAndBack() {
        val service = enableAccessibilityService()
        assertTrue(
            "Touchpad surface should be laid out with positive bounds",
            waitUntil(timeoutMs = 5_000L) {
                val ready = AtomicReference(false)
                instrumentation.runOnMainSync {
                    val pad = service.padAreaForTest()
                    ready.set(pad != null && pad.isAttachedToWindow && pad.width > 40 && pad.height > 40)
                }
                ready.get()
            },
        )

        val before = snapshotOnMain(service)
        instrumentation.runOnMainSync {
            val pad = requireNotNull(service.padAreaForTest())
            val padLoc = IntArray(2)
            pad.getLocationOnScreen(padLoc)
            val startRawX = padLoc[0] + pad.width * 0.35f
            val startRawY = padLoc[1] + pad.height * 0.65f
            val downTime = SystemClock.uptimeMillis()

            fun dispatchScreenEvent(action: Int, eventTime: Long, rawX: Float, rawY: Float) {
                val ev = MotionEvent.obtain(downTime, eventTime, action, rawX, rawY, 0)
                try {
                    ev.offsetLocation(-padLoc[0].toFloat(), -padLoc[1].toFloat())
                    pad.dispatchTouchEvent(ev)
                } finally {
                    ev.recycle()
                }
            }

            dispatchScreenEvent(MotionEvent.ACTION_DOWN, downTime, startRawX, startRawY)
            val steps = 6
            for (i in 1..steps) {
                val frac = i.toFloat() / steps
                dispatchScreenEvent(
                    MotionEvent.ACTION_MOVE,
                    downTime + i * 16L,
                    startRawX + 90f * frac,
                    startRawY - 60f * frac,
                )
            }
            dispatchScreenEvent(
                MotionEvent.ACTION_UP,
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

            // Exercise live preference mutations, appearance/geometry refresh, page preview, and lifecycle callbacks.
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

            // Rotate display to landscape and back to portrait, verifying overlay recovery and metrics sync.
            setUserRotation(1)
            assertTrue(
                "Service should adapt to landscape rotation with valid dimensions (state=${snapshotOnMain(service)})",
                waitUntil(timeoutMs = 8_000L, stepMs = 150L) {
                    val s = snapshotOnMain(service)
                    s.isLandscape && s.screenW > s.screenH && s.panelAttached
                },
            )

            setUserRotation(0)
            assertTrue(
                "Service should adapt back to portrait rotation with valid dimensions (state=${snapshotOnMain(service)})",
                waitUntil(timeoutMs = 8_000L, stepMs = 150L) {
                    val s = snapshotOnMain(service)
                    !s.isLandscape && s.screenH > s.screenW && s.panelAttached && s.isFullPanelVisible
                },
            )
            assertEquals("Service singleton should remain the same healthy instance", service, TouchpadService.instance)
        }
    }
}
