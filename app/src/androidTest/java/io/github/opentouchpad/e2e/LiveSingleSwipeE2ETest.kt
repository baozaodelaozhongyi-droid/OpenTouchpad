package io.github.opentouchpad.e2e

import android.os.SystemClock
import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import io.github.opentouchpad.Prefs
import io.github.opentouchpad.TouchpadService
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 36)
class LiveSingleSwipeE2ETest : LiveTrialTestBase() {
    // Keep ordinary Android frame batching for the virtual touchscreen. For
    // endpoint measurements, request raw delivery and retain any batched data.
    override var unbufferedTarget = false
    private data class Sample(val count: Int, val x: Float, val y: Float, val history: Boolean = false)
    private val samples = CopyOnWriteArrayList<Sample>()
    override fun recordTarget(event: MotionEvent) {
        if (event.actionMasked == MotionEvent.ACTION_MOVE) {
            val offsetX = event.rawX - event.x
            val offsetY = event.rawY - event.y
            for (i in 0 until event.historySize) {
                samples += Sample(
                    event.pointerCount, event.getHistoricalX(i) + offsetX, event.getHistoricalY(i) + offsetY, true,
                )
            }
        }
        samples += Sample(event.pointerCount, event.rawX, event.rawY)
    }

    private fun awaitHold(service: TouchpadService) {
        assertTrue("Single swipe never armed", waitUntil(8_000, 20) {
            var ready = false
            instrumentation.runOnMainSync { ready = service.singleSwipeArmedForTest }
            ready
        })
        val state = snapshotOnMain(service)
        assertTrue(state.padFingerDown && state.activeMode == null && !state.gestureBusy)
        assertTrue("Stationary hold injected early: $actions", actions.isEmpty())
    }

    private fun assertReleased(service: TouchpadService) {
        assertTrue("No clean lift", waitUntil(10_000) {
            val state = snapshotOnMain(service)
            actions.lastOrNull() == MotionEvent.ACTION_UP && !state.gestureBusy && !state.padFingerDown
        })
        assertTrue(samples.all { it.count == 1 })
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), actions.filter { it != MotionEvent.ACTION_MOVE })
    }

    @Test fun physicalHoldAndReversalUseOnePointerBeforeLift() = trial { service ->
        try {
            status(touchRequest(service))
            awaitHold(service)
            status("move")
            assertTrue("No live reversal", waitUntil(9_000, 25) {
                val path = samples.toList()
                path.size >= 3 && path.maxOf { it.x } > path.first().x + 10f &&
                    path.last().x < path.first().x - 10f
            })
            val state = snapshotOnMain(service)
            assertTrue(state.padFingerDown && state.gestureBusy)
            assertEquals(listOf(MotionEvent.ACTION_DOWN), actions.filter { it != MotionEvent.ACTION_MOVE })
            status("single sourceDown=true reversal=true moves=${actions.count { it == MotionEvent.ACTION_MOVE }}")
        } finally {
            status("lift")
        }
        assertReleased(service)
        status("result=trial-live-single-swipe-single-lift")
    }

    private fun verticalSwipe(service: TouchpadService): Contact {
        val contact = press(service)
        awaitHold(service)
        contact.send(MotionEvent.ACTION_MOVE, 0f, -80f)
        assertTrue("No upward motion", waitUntil {
            samples.size >= 2 && samples.last().y < samples.first().y - 10f
        })
        return contact
    }

    @Test fun verticalSwipeCanPauseAndResumeOnTheSameContact() = trial { service ->
        unbufferedTarget = true
        val contact = verticalSwipe(service)
        SystemClock.sleep(6_500)
        val paused = snapshotOnMain(service)
        assertTrue(paused.gestureBusy && paused.padFingerDown)
        val atRest = samples.minBy { abs(it.y - paused.cursorY) }
        status("single vertical start=${samples.first().y} paused=${paused.cursorY} target=${atRest.y} history=${atRest.history}")
        assertEquals("Paused trace: $samples", paused.cursorY, atRest.y, 1f)
        val before = samples.size
        contact.send(MotionEvent.ACTION_MOVE, 0f, 80f)
        // Precision gain decreases after a long pause. The first correction
        // must reverse at the resting point and reach the new cursor pixel.
        val resumed = snapshotOnMain(service)
        assertTrue(resumed.cursorY > atRest.y + 10f)
        val followed = waitUntil {
            samples.drop(before).any { abs(it.y - resumed.cursorY) <= 1f }
        }
        status("single vertical resumed=${resumed.cursorY} samples=${samples.drop(before).map { it.y }}")
        assertTrue("Target missed the cursor after rest: $samples", followed)
        assertTrue(snapshotOnMain(service).padFingerDown)
        assertEquals(listOf(MotionEvent.ACTION_DOWN), actions.filter { it != MotionEvent.ACTION_MOVE })
        contact.send(MotionEvent.ACTION_UP, 0f, 80f)
        assertReleased(service)
        assertEquals("Lift trace: $samples", resumed.cursorY, samples.last().y, 1f)
        status("single vertical=true restMs=6500 resumed=true liftY=${samples.last().y}")
    }

    @Test fun optingOutDuringMotionConsumesTheOldRelease() = trial { service ->
        val contact = verticalSwipe(service)
        // The default frame-batched receiver must see the reversal, even
        // when its latest reported coordinate has been resampled by Android.
        SystemClock.sleep(6_500)
        val rest = samples.last().y
        val before = samples.size
        contact.send(MotionEvent.ACTION_MOVE, 0f, 80f)
        val reversed = waitUntil { samples.drop(before).any { it.y > rest + 10f } }
        status("single buffered rest=$rest resumed=${samples.last().y} history=${samples.count { it.history }}")
        assertTrue("No buffered reversal: $samples", reversed)
        assertTrue(snapshotOnMain(service).padFingerDown)
        instrumentation.runOnMainSync { Prefs(targetContext).realtimeSingleSwipe = false }
        contact.send(MotionEvent.ACTION_UP, 0f, 100f)
        assertReleased(service)
        status("single optOut=clean")
    }

    @Test fun screenOffInterruptAndWindowReplacementRetireTheOldContact() = trial { service ->
        val old = verticalSwipe(service)
        instrumentation.runOnMainSync {
            service.simulateScreenPowerForTest(true)
            service.onInterrupt()
            service.simulateScreenPowerForTest(false)
            service.reload()
        }
        assertTrue(waitForPadReady(service))
        assertReleased(service)
        val fresh = press(service)
        old.send(MotionEvent.ACTION_UP, 0f, -100f)
        assertTrue(snapshotOnMain(service).padFingerDown)
        fresh.send(MotionEvent.ACTION_CANCEL, 0f)
        assertReleased(service)
        status("single screenOff=simulated interrupt=true reload=true staleUp=ignored")
    }
}
