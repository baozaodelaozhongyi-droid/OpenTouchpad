package io.github.opentouchpad

import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.PathMeasure
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.opentouchpad.service.GestureClock
import io.github.opentouchpad.service.GestureExecutor
import io.github.opentouchpad.service.GestureQueueEngine
import io.github.opentouchpad.service.GestureQueueHost
import io.github.opentouchpad.service.HandlerGestureDispatchScheduler
import io.github.opentouchpad.service.pinch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CursorPinchTest : GestureQueueHost, GestureExecutor<GestureDescription> {
    override val isCleanedUp = false
    override val isApi33FullPanelVisible = false
    override val hasPanelWindow = false
    override val isPanelFlagNotTouchable = false
    override val pinholeLastCommitUptimeMs = 0L
    override fun isUserTouchingOverlay() = false
    override fun isAnyPointInsidePanel(points: FloatArray) = false
    override fun flushPinholeRegionNow(force: Boolean) = Unit
    override fun scheduleTouchableRegionUpdate() = Unit
    override fun areStartPointsCoveredByPinhole(startPoints: FloatArray) = false
    override fun setOverlayTouchable(touchable: Boolean) = Unit
    override fun flushPendingBoundsRebuild() = Unit
    override fun onGestureCancelledWhileNotTouching() { blocked++ }

    private var blocked = 0
    private val gestures = mutableListOf<GestureDescription>()
    private lateinit var complete: () -> Unit
    private lateinit var cancel: () -> Unit
    private val queue = GestureQueueEngine(
        this, this, HandlerGestureDispatchScheduler(Handler(Looper.getMainLooper())), GestureClock { SystemClock.uptimeMillis() },
    )

    override fun dispatch(gesture: GestureDescription, onCompleted: () -> Unit, onCancelled: () -> Unit): Boolean {
        gestures += gesture
        complete = onCompleted
        cancel = onCancelled
        return true
    }

    @Test
    fun tapUsesSimultaneousStrokesAndHoldContinuesOnlyUntilInterrupted() {
        val plan = planCursorPinch(200f, 400f, 800, 1200, 2f, true)!!
        val timing = PinchTiming(180, 96)
        queue.pinch(plan, timing)
        val tap = gestures.single()
        assertEquals(180L, tap.getStroke(0).duration)
        assertEquals(2, tap.strokeCount)
        for ((i, finger) in listOf(plan.first, plan.second).withIndex()) {
            val stroke = tap.getStroke(i)
            assertFalse(stroke.willContinue())
            assertEquals(0L, stroke.startTime)
            assertEquals(tap.getStroke(0).duration, stroke.duration)
            val path = PathMeasure(stroke.path, false)
            val point = FloatArray(2)
            assertTrue(path.getPosTan(0f, point, null))
            assertEquals(finger.startY, point[1], 0.01f)
            assertTrue(path.getPosTan(path.length, point, null))
            assertEquals(finger.endY, point[1], 0.01f)
        }
        complete()
        assertFalse(queue.isBusy)

        queue.pinch(plan, timing) { true }
        assertTrue(gestures.last().getStroke(0).willContinue())
        complete()
        val second = gestures.last()
        assertEquals(4, second.strokeCount)
        for (i in 0..1) {
            assertFalse(second.getStroke(i).willContinue())
            assertTrue(second.getStroke(i + 2).willContinue())
            assertEquals(96L, second.getStroke(i + 2).startTime)
            assertEquals(180L, second.getStroke(i + 2).duration)
            assertTrue(second.getStroke(i + 2).startTime > second.getStroke(i).duration)
        }
        cancel()
        complete() // stale callback cannot restart the hold
        assertEquals(3, gestures.size)
        assertEquals(0, blocked)
        assertFalse(queue.isBusy)
    }

    @Test
    fun releaseFinishesOnlyTheExistingPairAndDoesNotQueueAnotherHold() {
        var held = true
        val plan = planCursorPinch(250f, 300f, 600, 800, 2f, false)!!
        queue.pinch(plan) { held }
        queue.pinch(plan) { true }
        assertEquals(0, queue.queueSize)
        held = false
        complete()
        assertEquals(2, gestures.last().strokeCount)
        assertFalse(gestures.last().getStroke(0).willContinue())
        complete()
        assertEquals(2, gestures.size)
        assertFalse(queue.isBusy)
    }

    @Test
    fun resetDuringContinuousPinchDispatchesTwoFingerTerminalLift() {
        val plan = planCursorPinch(250f, 300f, 600, 800, 2f, true)!!
        val timing = PinchTiming(180, 96)
        queue.pinch(plan, timing) { true }
        assertEquals(1, gestures.size)
        assertTrue(gestures.last().getStroke(0).willContinue())

        queue.resetState(clearQueue = true)
        assertEquals(2, gestures.size)
        val lift = gestures.last()
        assertEquals(2, lift.strokeCount)
        val fingers = listOf(plan.first, plan.second)
        val point = FloatArray(2)
        for (i in 0..1) {
            val stroke = lift.getStroke(i)
            assertFalse(stroke.willContinue())
            assertEquals(0L, stroke.startTime)
            assertEquals(timing.lift, stroke.duration)
            val measure = PathMeasure(stroke.path, false)
            assertEquals(0f, measure.length, 0.01f)
            // Single-point moveTo paths have zero length so PathMeasure.getPosTan returns false;
            // mirror AOSP StrokeDescription's probe line to read the stationary lift coordinate.
            val probe = Path(stroke.path).apply { lineTo(-1f, -1f) }
            assertTrue(PathMeasure(probe, false).getPosTan(0f, point, null))
            assertEquals(fingers[i].endX, point[0], 0.01f)
            assertEquals(fingers[i].endY, point[1], 0.01f)
        }
        assertFalse(queue.isBusy)
    }
}
