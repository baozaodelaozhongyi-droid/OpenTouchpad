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
    private data class Sample(
        val count: Int, val x: Float, val y: Float, val receivedNs: Long, val eventMs: Long, val history: Boolean = false,
    )
    private val samples = CopyOnWriteArrayList<Sample>()
    override fun recordTarget(event: MotionEvent) {
        val received = SystemClock.elapsedRealtimeNanos()
        if (event.actionMasked == MotionEvent.ACTION_MOVE) {
            val offsetX = event.rawX - event.x
            val offsetY = event.rawY - event.y
            for (i in 0 until event.historySize) {
                samples += Sample(
                    event.pointerCount, event.getHistoricalX(i) + offsetX, event.getHistoricalY(i) + offsetY,
                    received, event.getHistoricalEventTime(i), true,
                )
            }
        }
        samples += Sample(event.pointerCount, event.rawX, event.rawY, received, event.eventTime)
    }

    private fun awaitHold(service: TouchpadService) {
        assertTrue("No target press before motion", waitUntil(8_000, 20) {
            actions.firstOrNull() == MotionEvent.ACTION_DOWN
        })
        val state = snapshotOnMain(service)
        assertTrue(state.padFingerDown && state.activeMode == null && state.gestureBusy)
        assertEquals(listOf(MotionEvent.ACTION_DOWN), actions.filter { it != MotionEvent.ACTION_MOVE })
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

    // Compare against the previous fixed 3 ms continuation policy on the
    // same contact. ABBA balances direction and drift. Exclude two warm-up moves.
    @Test fun compareSegmentDeliveryTimesOnReversals() = trial { service ->
        unbufferedTarget = true
        val contact = press(service)
        awaitHold(service)
        var hz = 0f
        instrumentation.runOnMainSync { hz = requireNotNull(service.padAreaForTest()?.display).refreshRate }
        fun awaitCallbacks() {
            assertTrue("Live dispatch did not settle", waitUntil(5_000, 5) {
                var idle = false
                instrumentation.runOnMainSync { idle = service.pendingLiveSwipeForTest == 0L }
                idle
            })
        }
        try {
            for (scenario in listOf("isolated", "spaced", "burst")) {
                val old = mutableListOf<Long>()
                val current = mutableListOf<Long>()
                val oldEvents = mutableListOf<Long>()
                val currentEvents = mutableListOf<Long>()
                val oldGaps = mutableListOf<Long>()
                val currentGaps = mutableListOf<Long>()
                val oldSubmissions = mutableListOf<Long>()
                val currentSubmissions = mutableListOf<Long>()
                var overlapped = 0
                var oldOverlapped = 0
                repeat(42) { index ->
                    awaitCallbacks()
                    val legacy = index % 4 in 1..2
                    val sign = if (index % 2 == 0) 1f else -1f
                    instrumentation.runOnMainSync { service.legacyLiveTimingForTest = legacy }
                    if (scenario == "spaced") {
                        // Put a fresh sample behind a moving stroke. Let the
                        // service handle callbacks freely during this interval.
                        contact.send(MotionEvent.ACTION_MOVE, sign * 20f)
                        SystemClock.sleep(5)
                    }
                    var start = 0
                    var expected = 0f
                    var firstDispatch = 0L
                    instrumentation.runOnMainSync {
                        if (scenario == "burst") contact.sendOnMain(MotionEvent.ACTION_MOVE, sign * 20f)
                        firstDispatch = service.lastGestureDispatchNsForTest
                        start = samples.size
                        contact.sendOnMain(MotionEvent.ACTION_MOVE, sign * 50f)
                        expected = service.snapshotOverlayStateForTest().cursorX
                        if (index >= 2 && service.pendingLiveSwipeForTest == 2L) {
                            if (legacy) oldOverlapped++ else overlapped++
                        }
                    }
                    var hit: Sample? = null
                    val matched = waitUntil(5_000, 5) {
                        hit = samples.drop(start).firstOrNull { abs(it.x - expected) <= 1f }
                        hit != null
                    }
                    assertTrue("No endpoint for sample $index at $expected: ${samples.drop(start)}", matched)
                    if (index >= 2) {
                        val endpoint = requireNotNull(hit)
                        val us = (endpoint.receivedNs - contact.dispatchedNs) / 1_000L
                        val sent = service.lastGestureDispatchNsForTest
                        assertTrue(sent >= contact.dispatchedNs && sent <= endpoint.receivedNs)
                        (if (legacy) oldSubmissions else currentSubmissions).add((sent - contact.dispatchedNs) / 1_000L)
                        if (scenario != "isolated") {
                            (if (legacy) oldGaps else currentGaps).add((sent - firstDispatch) / 1_000L)
                        }
                        (if (legacy) old else current).add(us)
                        (if (legacy) oldEvents else currentEvents).add(endpoint.eventMs - contact.dispatchedMs)
                    }
                }
                assertEquals(20, old.size)
                assertEquals(old.size, current.size)
                // Scheduling noise on a shared emulator is not a pass/fail condition.
                val tag = "hz=$hz scenario=$scenario"
                status("latency inputToEndpointUs $tag previous=$old live=$current")
                status("latency inputToEventMs $tag previous=$oldEvents live=$currentEvents")
                status("latency inputToSubmitUs $tag previous=$oldSubmissions live=$currentSubmissions")
                if (scenario != "isolated") {
                    status("latency submitGapUs $tag previous=$oldGaps live=$currentGaps")
                    status("latency overlapped $tag previous=$oldOverlapped live=$overlapped")
                    if (scenario == "burst") assertEquals(current.size, overlapped)
                }
            }
            awaitCallbacks()
        } finally {
            instrumentation.runOnMainSync { service.legacyLiveTimingForTest = false }
        }
        // Deliberately hold callbacks for one short burst, outside the timed
        // comparisons. Three moves and the single UP must already be submitted.
        var pending = 0L
        var finalX = 0f
        instrumentation.runOnMainSync {
            contact.sendOnMain(MotionEvent.ACTION_MOVE, 25f)
            contact.sendOnMain(MotionEvent.ACTION_MOVE, -20f)
            SystemClock.sleep(3)
            contact.sendOnMain(MotionEvent.ACTION_MOVE, 20f)
            contact.sendOnMain(MotionEvent.ACTION_UP, -45f)
            pending = service.pendingLiveSwipeForTest
            finalX = service.snapshotOverlayStateForTest().cursorX
        }
        assertEquals(4L, pending)
        assertReleased(service)
        assertEquals(finalX, samples.last().x, 1f)
        status("single pendingBeforeCallback=$pending reversalAndLift=true liftX=${samples.last().x}")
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
