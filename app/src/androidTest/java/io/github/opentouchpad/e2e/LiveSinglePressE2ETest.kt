package io.github.opentouchpad.e2e

import android.annotation.SuppressLint
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import io.github.opentouchpad.LIVE_PAD_HOLD_MS
import io.github.opentouchpad.Prefs
import io.github.opentouchpad.TouchpadService
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Only Android's own long-click recognizer can enable movement of the target View. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 36)
class LiveSinglePressE2ETest : LiveTrialTestBase() {
    private val positions = CopyOnWriteArrayList<Float>()
    private val pointerIds = CopyOnWriteArrayList<Int>()
    @Volatile private var longClicks = 0
    @Volatile private var clicks = 0
    @Volatile private var longClickMs = -1L
    @Volatile private var receivedDownNs = 0L
    @Volatile private var drops = 0

    @SuppressLint("ClickableViewAccessibility")
    private fun bindTarget(view: View) {
        var downAt = 0L
        var origin = 0f
        var held = false
        view.setOnClickListener { clicks++ }
        view.setOnLongClickListener {
            held = true
            longClickMs = SystemClock.uptimeMillis() - downAt
            longClicks++
            true
        }
        view.setOnTouchListener { target, event ->
            pointerIds += event.getPointerId(0)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    receivedDownNs = SystemClock.elapsedRealtimeNanos()
                    downAt = SystemClock.uptimeMillis()
                    origin = event.rawX
                }
                MotionEvent.ACTION_MOVE -> if (held) {
                    target.translationX = event.rawX - origin
                    positions += target.translationX
                }
                MotionEvent.ACTION_UP -> if (held) {
                    held = false
                    drops++
                }
                MotionEvent.ACTION_CANCEL -> held = false
            }
            // Let View handle DOWN, its long-click timer and the eventual UP.
            false
        }
    }

    private fun awaitLongClick(service: TouchpadService) {
        assertTrue("Target never received a long click", waitUntil(9_000, 25) { longClicks > 0 })
        // Keep the pad stationary past the ordinary drag-lock deadline.
        SystemClock.sleep(500)
        val state = snapshotOnMain(service)
        assertTrue(state.padFingerDown && state.gestureBusy && !state.dragging && state.activeMode == null)
        assertEquals(listOf(MotionEvent.ACTION_DOWN), actions.filter { it != MotionEvent.ACTION_MOVE })
        assertEquals(1, longClicks)
        assertEquals(0, clicks + drops)
    }

    private fun assertOneRelease(service: TouchpadService) {
        assertTrue("Target did not release cleanly", waitUntil(10_000, 50) {
            val state = snapshotOnMain(service)
            actions.lastOrNull() == MotionEvent.ACTION_UP && !state.padFingerDown &&
                !state.gestureBusy && !state.dragging && state.activeMode == null
        })
        instrumentation.waitForIdleSync()
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), actions.filter { it != MotionEvent.ACTION_MOVE })
        assertEquals(1, pointerIds.distinct().size)
        assertEquals(1, longClicks)
        assertEquals(1, drops)
        assertEquals(0, clicks)
    }

    @Test fun physicalFingerHoldsUntilViewLongClicksThenDragsAndDrops() = trial(pressTarget = ::bindTarget) { service ->
        try {
            status(touchRequest(service))
            awaitLongClick(service)
            assertTrue(positions.all { kotlin.math.abs(it) < 2f })
            status("press targetLongClicks=$longClicks delayMs=$longClickMs sourceDown=true locked=false")
            status("move")
            assertTrue("No live drag and reversal", waitUntil(9_000, 25) {
                val xs = positions.toList()
                xs.any { it > 10f } && xs.lastOrNull()?.let { it < -10f } == true
            })
            assertTrue(snapshotOnMain(service).padFingerDown)
            assertEquals(0, drops)
            status("press dragBeforeLift=true targetMoves=${positions.size} range=${positions.min()}..${positions.max()}")
        } finally {
            status("lift")
        }
        assertOneRelease(service)
        status("press pointers=${pointerIds.distinct().size} drops=$drops clicks=$clicks")
        status("result=trial-live-press-drag-single-lift")
    }

    @Test fun stationaryLongClickDoesNotRepeatOnRelease() = trial(pressTarget = ::bindTarget) { service ->
        // The first contact uses the live default. Alternate it with the
        // previous 600 ms threshold on the same Android long-click recognizer.
        val prefs = Prefs(targetContext)
        assertEquals(LIVE_PAD_HOLD_MS, prefs.longPressMs)
        repeat(8) { index ->
            val threshold = if (index % 4 in 1..2) 600 else LIVE_PAD_HOLD_MS
            instrumentation.runOnMainSync {
                actions.clear()
                pointerIds.clear()
                longClicks = 0
                drops = 0
                if (index > 0) prefs.longPressMs = threshold
            }
            assertTrue(waitUntil {
                var ready = false
                instrumentation.runOnMainSync { ready = service.padHoldMsForTest == threshold }
                ready
            })
            val contact = press(service)
            awaitLongClick(service)
            val sent = service.lastGestureDispatchNsForTest
            val holdUs = (sent - contact.dispatchedNs) / 1_000L
            val deliveryUs = (receivedDownNs - sent) / 1_000L
            assertTrue("Early press $holdUs us", holdUs >= (threshold - 2) * 1_000L)
            assertTrue(deliveryUs >= 0L)
            status("hold thresholdMs=$threshold inputToSubmitUs=$holdUs submitToDownUs=$deliveryUs targetMs=$longClickMs")
            contact.send(MotionEvent.ACTION_UP, 0f)
            assertOneRelease(service)
        }
        status("press stationary longClicks=$longClicks clicks=$clicks releases=$drops")
    }

    @Test fun switchingOffWhileStationaryReleasesAndConsumesOldInput() = trial(pressTarget = ::bindTarget) { service ->
        val contact = press(service)
        awaitLongClick(service)
        instrumentation.runOnMainSync { Prefs(targetContext).realtimeSingleSwipe = false }
        contact.send(MotionEvent.ACTION_MOVE, 80f)
        contact.send(MotionEvent.ACTION_UP, 80f)
        assertOneRelease(service)
        status("press optOut=clean")
    }

    @Test fun screenOffWhileHoldingEndsThePressBeforeWindowRebuild() = trial(pressTarget = ::bindTarget) { service ->
        val contact = press(service)
        awaitLongClick(service)
        instrumentation.runOnMainSync {
            service.simulateScreenPowerForTest(true)
            service.onInterrupt()
            service.simulateScreenPowerForTest(false)
            service.reload()
        }
        assertTrue(waitForPadReady(service))
        contact.send(MotionEvent.ACTION_UP, 0f)
        assertOneRelease(service)
        status("press screenOff=simulated interrupt=true reload=true staleUp=ignored")
    }
}
