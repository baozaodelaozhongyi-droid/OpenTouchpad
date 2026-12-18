package io.github.opentouchpad

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.view.Display
import android.view.MotionEvent
import android.view.View
import android.widget.ScrollView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.opentouchpad.service.PowerThermalController
import io.github.opentouchpad.settings.ThemeRevealController
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MotionInteractionTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private fun send(target: View, action: Int, x: Float = 40f): Boolean {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, x, 40f, 0)
        return try {
            target.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    @Test
    fun stationaryHoldWakesOnMovementAndReleaseAndStopsWhenIdle() {
        org.junit.Assume.assumeTrue(ValueAnimator.areAnimatorsEnabled())
        val idle = CountDownLatch(1)
        lateinit var ring: TouchRingView
        instrumentation.runOnMainSync {
            ring = TouchRingView(instrumentation.targetContext)
            ring.onIdleListener = { idle.countDown() }
            ring.press(10_000L)
            assertFalse(ring.slowHoldPending)
        }
        fun awaitSlowFrame() {
            val deadline = SystemClock.uptimeMillis() + 3_000L
            var slow = false
            while (!slow && SystemClock.uptimeMillis() < deadline) {
                SystemClock.sleep(50L)
                instrumentation.runOnMainSync { slow = ring.slowHoldPending }
            }
            assertTrue("hold should reach low frame rate", slow)
        }
        try {
            awaitSlowFrame()
            instrumentation.runOnMainSync {
                ring.offsetParticles(3f, 0f)
                assertFalse(ring.slowHoldPending)
                ring.conservePower = true
            }
            awaitSlowFrame()
            instrumentation.runOnMainSync {
                ring.release()
                assertFalse(ring.slowHoldPending)
            }
            assertTrue(idle.await(3, TimeUnit.SECONDS))
            instrumentation.runOnMainSync {
                assertTrue(ring.isIdle)
                assertEquals(View.GONE, ring.visibility)
            }
        } finally {
            instrumentation.runOnMainSync { ring.clear() }
        }
    }

    @Test
    fun invisibleDownIsConsumedUntilNextGesture() {
        instrumentation.runOnMainSync {
            val actions = mutableListOf<Int>()
            val root = object : PanelWindowLayout(instrumentation.targetContext) {
                override fun onTouchEvent(event: MotionEvent): Boolean {
                    actions.add(event.actionMasked)
                    return true
                }
            }
            root.alpha = 0f
            assertTrue(send(root, MotionEvent.ACTION_DOWN))
            root.alpha = 0.3f
            assertTrue(send(root, MotionEvent.ACTION_MOVE))
            assertTrue(send(root, MotionEvent.ACTION_UP))
            assertTrue(actions.isEmpty())
            // After terminal UP/CANCEL, ignoreGesture resets so non-DOWN events are not swallowed.
            assertTrue(send(root, MotionEvent.ACTION_OUTSIDE))
            assertEquals(listOf(MotionEvent.ACTION_OUTSIDE), actions)
            actions.clear()
            root.alpha = 0f
            assertTrue(send(root, MotionEvent.ACTION_DOWN))
            root.alpha = 1f
            assertTrue(send(root, MotionEvent.ACTION_CANCEL))
            assertTrue(actions.isEmpty())
            assertTrue(send(root, MotionEvent.ACTION_OUTSIDE))
            assertTrue(send(root, MotionEvent.ACTION_DOWN))
            assertTrue(send(root, MotionEvent.ACTION_UP))
            assertEquals(
                listOf(MotionEvent.ACTION_OUTSIDE, MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP),
                actions,
            )
        }
    }

    @Test
    fun revealKeepsGestureAfterLeavingCircleAndForwardsCancelAtZeroRadius() {
        instrumentation.runOnMainSync {
            val actions = mutableListOf<Int>()
            val context = instrumentation.targetContext
            val scroll = object : ScrollView(context) {
                override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                    actions.add(ev.actionMasked)
                    return true
                }
            }
            val root = ThemeRevealController.RevealLayout(context, scroll, Color.WHITE, null, 0)
            val spec = View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY)
            root.measure(spec, spec)
            root.layout(0, 0, 200, 200)
            root.cx = 40f
            root.cy = 40f
            root.maxRadius = 300f
            for (end in listOf(MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL)) {
                actions.clear()
                root.radius = 30f
                assertFalse(send(root, MotionEvent.ACTION_DOWN, 150f))
                assertTrue(send(root, MotionEvent.ACTION_DOWN))
                assertTrue(send(root, MotionEvent.ACTION_MOVE, 150f))
                root.radius = 0f
                assertTrue(send(root, end, 150f))
                assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, end), actions)
            }
        }
    }

    @Test
    fun panelWindowLayoutForwardsWindowConfigurationChangesUntilCleared() {
        instrumentation.runOnMainSync {
            val context = instrumentation.targetContext
            val root = PanelWindowLayout(context)
            var callbackCount = 0
            root.onWindowConfigChanged = { callbackCount++ }
            val landscapeConfig = Configuration(context.resources.configuration).apply {
                orientation = Configuration.ORIENTATION_LANDSCAPE
            }

            root.dispatchConfigurationChanged(landscapeConfig)
            assertEquals(1, callbackCount)

            root.onWindowConfigChanged = null
            root.dispatchConfigurationChanged(landscapeConfig)
            assertEquals(1, callbackCount)
        }
    }

    @Test
    fun powerThermalControllerUserUnlockedHealsScreenOffAndFiresInOrder() {
        instrumentation.runOnMainSync {
            val context = instrumentation.targetContext
            val events = mutableListOf<String>()
            val controller = PowerThermalController(
                context = context,
                onScreenOff = { events += "off" },
                onScreenOn = { events += "on" },
                onConservePowerChanged = {},
                onUserPresent = { events += "userPresent" },
            )
            try {
                controller.initScreenState()
                controller.register()
                controller.onScreenTurnedOff()
                assertTrue(controller.isScreenOff)

                controller.onUserUnlocked()
                assertFalse(controller.isScreenOff)
                assertEquals(listOf("off", "on", "userPresent"), events)

                controller.onUserUnlocked()
                assertEquals(listOf("off", "on", "userPresent", "userPresent"), events)
            } finally {
                controller.destroy()
            }
        }
    }

    @Test
    fun prefsAndLiveDisplayMetricsKeepPortraitAndLandscapeBallPositionsIsolated() {
        val context = instrumentation.targetContext
        val sp = context.getSharedPreferences("opentouchpad", Context.MODE_PRIVATE)
        sp.edit().clear().commit()
        try {
            val prefs = Prefs(context)
            val ballSize = 180
            prefs.setBallPosition(landscape = false, x = 900, y = 1800, screenW = 1080, screenH = 2400, ballSize = ballSize)
            prefs.setBallPosition(landscape = true, x = 2000, y = 400, screenW = 2400, screenH = 1080, ballSize = ballSize)

            assertEquals(
                PanelPosition(900, 1800),
                prefs.resolveBallPosition(landscape = false, ballSize = ballSize, screenW = 1080, screenH = 2400),
            )
            assertEquals(
                PanelPosition(2000, 400),
                prefs.resolveBallPosition(landscape = true, ballSize = ballSize, screenW = 2400, screenH = 1080),
            )

            // Cross-check against live emulator DisplayManager dimensions with simulated stale transposed WindowMetrics
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            val display = dm.getDisplay(Display.DEFAULT_DISPLAY)
            assertTrue(display != null)
            val realSize = Point()
            @Suppress("DEPRECATION")
            display!!.getRealSize(realSize)
            assertTrue(realSize.x > 0 && realSize.y > 0)
            val staleOrient = if (realSize.x > realSize.y) ORIENTATION_PORTRAIT_VALUE else ORIENTATION_LANDSCAPE_VALUE
            val resolved = resolveDisplayMetrics(
                metricsWidth = realSize.y,
                metricsHeight = realSize.x,
                displayWidth = realSize.x,
                displayHeight = realSize.y,
                configOrientation = staleOrient,
                fromConfigChange = false,
                trustWindowMetrics = true,
            )
            assertEquals(realSize.x, resolved.width)
            assertEquals(realSize.y, resolved.height)
            if (realSize.x != realSize.y) {
                assertEquals(realSize.x > realSize.y, resolved.isLandscape)
            }
        } finally {
            sp.edit().clear().commit()
        }
    }
}
