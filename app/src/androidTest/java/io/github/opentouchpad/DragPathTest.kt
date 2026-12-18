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
import io.github.opentouchpad.service.dispatchDragPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DragPathTest : GestureQueueHost, GestureExecutor<GestureDescription> {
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
    override fun onGestureCancelledWhileNotTouching() = Unit

    private val gestures = mutableListOf<GestureDescription>()
    private lateinit var complete: () -> Unit
    private lateinit var cancel: () -> Unit
    private val queue = GestureQueueEngine(
        this,
        this,
        HandlerGestureDispatchScheduler(Handler(Looper.getMainLooper())),
        GestureClock { SystemClock.uptimeMillis() },
    )

    override fun dispatch(gesture: GestureDescription, onCompleted: () -> Unit, onCancelled: () -> Unit): Boolean {
        gestures += gesture
        complete = onCompleted
        cancel = onCancelled
        return true
    }

    private fun stationaryPointOf(path: Path): FloatArray {
        val point = FloatArray(2)
        val probe = Path(path).apply { lineTo(-1f, -1f) }
        assertTrue(PathMeasure(probe, false).getPosTan(0f, point, null))
        return point
    }

    @Test
    fun dispatchDragPathBuildsAllFourHoldAndSettleCombinations() {
        val cases = listOf(
            Triple(0L, 0L, 1),
            Triple(500L, 0L, 2),
            Triple(0L, 96L, 2),
            Triple(500L, 96L, 3),
        )
        for ((holdMs, settleMs, expectedCount) in cases) {
            gestures.clear()
            var completed = 0
            var cancelled = 0
            val path = Path().apply {
                moveTo(120f, 240f)
                lineTo(360f, 480f)
            }
            queue.dispatchDragPath(
                path = path,
                checkPoints = floatArrayOf(120f, 240f, 360f, 480f),
                startPoints = floatArrayOf(120f, 240f),
                endX = 360f,
                endY = 480f,
                holdMs = holdMs,
                moveMs = 200L,
                settleMs = settleMs,
                onCancel = { cancelled++ },
                onComplete = { completed++ },
            )
            for (step in 0 until expectedCount) {
                assertEquals("step=$step hold=$holdMs settle=$settleMs", step + 1, gestures.size)
                val stroke = gestures.last().getStroke(0)
                val isLast = step == expectedCount - 1
                assertEquals(!isLast, stroke.willContinue())
                if (holdMs > 0L && step == 0) {
                    assertEquals(0L, stroke.startTime)
                    assertEquals(1L, stroke.duration)
                } else if (holdMs > 0L && step == 1) {
                    assertEquals(holdMs, stroke.startTime)
                    assertEquals(200L, stroke.duration)
                } else if (settleMs > 0L && isLast) {
                    assertEquals(0L, stroke.startTime)
                    assertEquals(settleMs, stroke.duration)
                } else {
                    assertEquals(0L, stroke.startTime)
                    assertEquals(200L, stroke.duration)
                }
                complete()
            }
            assertEquals("completed for hold=$holdMs settle=$settleMs", 1, completed)
            assertEquals("cancelled for hold=$holdMs settle=$settleMs", 0, cancelled)
            assertFalse(queue.isBusy)
        }
    }

    @Test
    fun resetDuringHoldAndDuringMoveEmitsStationaryTerminationAtActiveCoordinate() {
        // 1. Interrupt during initial hold stroke -> terminal lift MUST be at startPoints (100, 200)
        run {
            gestures.clear()
            val path = Path().apply {
                moveTo(100f, 200f)
                lineTo(400f, 500f)
            }
            queue.dispatchDragPath(
                path = path,
                checkPoints = floatArrayOf(100f, 200f, 400f, 500f),
                startPoints = floatArrayOf(100f, 200f),
                endX = 400f,
                endY = 500f,
                holdMs = 600L,
                moveMs = 180L,
                settleMs = 96L,
            )
            assertEquals(1, gestures.size)
            assertTrue(gestures.last().getStroke(0).willContinue())

            queue.resetState(clearQueue = true)
            assertEquals(2, gestures.size)
            val lift = gestures.last().getStroke(0)
            assertFalse(lift.willContinue())
            assertEquals(1L, lift.duration)
            val pt = stationaryPointOf(lift.path)
            assertEquals(100f, pt[0], 0.01f)
            assertEquals(200f, pt[1], 0.01f)
            assertFalse(queue.isBusy)
        }

        // 2. Interrupt during move stroke (before settle) -> terminal lift MUST be at (endX, endY) = (400, 500)
        run {
            gestures.clear()
            val path = Path().apply {
                moveTo(100f, 200f)
                lineTo(400f, 500f)
            }
            queue.dispatchDragPath(
                path = path,
                checkPoints = floatArrayOf(100f, 200f, 400f, 500f),
                startPoints = floatArrayOf(100f, 200f),
                endX = 400f,
                endY = 500f,
                holdMs = 0L,
                moveMs = 180L,
                settleMs = 96L,
            )
            assertEquals(1, gestures.size)
            assertTrue(gestures.last().getStroke(0).willContinue())

            queue.resetState(clearQueue = true)
            assertEquals(2, gestures.size)
            val lift = gestures.last().getStroke(0)
            assertFalse(lift.willContinue())
            assertEquals(1L, lift.duration)
            val pt = stationaryPointOf(lift.path)
            assertEquals(400f, pt[0], 0.01f)
            assertEquals(500f, pt[1], 0.01f)
            assertFalse(queue.isBusy)
        }

        // 3. Cancellation invokes onCancel and does not schedule continuation
        run {
            gestures.clear()
            var cancelled = 0
            val path = Path().apply {
                moveTo(100f, 200f)
                lineTo(300f, 350f)
            }
            queue.dispatchDragPath(
                path = path,
                checkPoints = floatArrayOf(100f, 200f, 300f, 350f),
                startPoints = floatArrayOf(100f, 200f),
                endX = 300f,
                endY = 350f,
                holdMs = 400L,
                moveMs = 180L,
                settleMs = 96L,
                onCancel = { cancelled++ },
            )
            cancel()
            assertEquals(1, gestures.size)
            assertEquals(1, cancelled)
            assertFalse(queue.isBusy)
        }
    }
}
