package io.github.opentouchpad.service

import io.github.opentouchpad.AssistSnapConfig
import io.github.opentouchpad.CursorTuning
import io.github.opentouchpad.MutableSnapAssistState
import io.github.opentouchpad.SnapRect
import io.github.opentouchpad.buildSnapTargetSnapshot
import io.github.opentouchpad.SnapMotion
import io.github.opentouchpad.TREMOR_STRENGTH_DEFAULT_PERCENT
import io.github.opentouchpad.TargetIntentPredictor
import io.github.opentouchpad.TargetRectSnapshot
import io.github.opentouchpad.TargetStepResult
import io.github.opentouchpad.TrailPoint
import io.github.opentouchpad.pixel
import io.github.opentouchpad.TwoFingerBackend
import io.github.opentouchpad.TwoFingerFrame
import io.github.opentouchpad.TwoFingerState
import io.github.opentouchpad.TwoFingerPlan
import io.github.opentouchpad.POINTER_ACCEL_DEFAULT_MAX_MULTIPLIER
import io.github.opentouchpad.POINTER_ACCEL_DEFAULT_MIN_MULTIPLIER
import io.github.opentouchpad.POINTER_ACCEL_DEFAULT_THRESHOLD_DP_PER_SEC
import io.github.opentouchpad.computePointerAccelerationMultiplier
import io.github.opentouchpad.dragPrecisionMultiplier
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchpadGestureEngineTest {

    private class FakeClock(var nowMs: Long = 10_000L) : GestureClock {
        override fun uptimeMillis(): Long = nowMs
        val nowNs: Long get() = nowMs * 1_000_000L
    }

    private class FakeScheduler(private val clock: FakeClock) : GestureDispatchScheduler {
        private data class ScheduledTask(
            val runAtMs: Long,
            val seq: Long,
            val runnable: Runnable,
        )

        private var nextSeq = 0L
        private val tasks = mutableListOf<ScheduledTask>()

        override fun post(r: Runnable) {
            tasks += ScheduledTask(clock.nowMs, nextSeq++, r)
        }

        override fun postDelayed(r: Runnable, delayMs: Long) {
            tasks += ScheduledTask(clock.nowMs + delayMs.coerceAtLeast(0L), nextSeq++, r)
        }

        override fun removeCallbacks(r: Runnable) {
            tasks.removeAll { it.runnable === r }
        }

        fun pendingCount(): Int = tasks.size

        fun advanceBy(deltaMs: Long) {
            val targetMs = clock.nowMs + deltaMs.coerceAtLeast(0L)
            while (true) {
                val next = tasks
                    .filter { it.runAtMs <= targetMs }
                    .minWithOrNull(compareBy<ScheduledTask> { it.runAtMs }.thenBy { it.seq })
                    ?: break
                tasks.remove(next)
                if (next.runAtMs > clock.nowMs) {
                    clock.nowMs = next.runAtMs
                }
                next.runnable.run()
            }
            if (targetMs > clock.nowMs) {
                clock.nowMs = targetMs
            }
        }
    }

    private data class CustomSwipeCall(
        val startX: Float,
        val startY: Float,
        val endX: Float,
        val endY: Float,
        val vx: Float,
        val vy: Float,
    )

    private open class FakeTouchpadGestureHost :
        TouchpadGestureHost, TouchpadGesturePrefs, TouchpadFeedback, TouchpadDrag {
        override var screenW: Int = 1080
        override var screenH: Int = 2400
        override var density: Float = 2f
        override var padCornerRadius: Float = 24f
        override var dragging: Boolean = false
        override var singleSwipe: LiveStrokeStream<TrailPoint>? = null
        val liveInput = mutableListOf<Boolean>()
        override fun setLiveSwipeInput(active: Boolean) { liveInput += active }
        override var dwellClickEnabled = false
        override var targetLockBoost = 0f
        var adjustedStep: Pair<Float, Float>? = null
        var adjustHandler: ((Float, Float, Boolean, SnapMotion) -> Pair<Float, Float>?)? = null
        var lastMotion = SnapMotion()
        override fun adjustCursorStep(dx: Float, dy: Float, direct: Boolean, motion: SnapMotion): Pair<Float, Float>? {
            lastMotion = motion
            return adjustHandler?.invoke(dx, dy, direct, motion) ?: adjustedStep
        }
        override var twoFinger: TwoFingerSession? = null
        override fun finishTwoFinger(moved: Boolean, held: Boolean, vx: Float, vy: Float) {
            twoFinger!!.finish(moved, held, vx, vy, 800, 96, 260)
        }
        override var isPassThroughActive: Boolean = false
        override var isFullPanelVisible: Boolean = true
        override var hasPendingTouchableRegion: Boolean = false
        override var isTrailingPinholeScheduled: Boolean = false
        override var cursorX: Float = 540f
        override var cursorY: Float = 1200f

        override var sensitivity: Float = 1.5f
        override var cursorStartDeadzoneDp = CursorTuning.startDeadzone.default
        override var pointerSmoothingMs = CursorTuning.smoothing.default
        override var pointerSmoothingDragOnly = CursorTuning.DRAG_ONLY_DEFAULT
        override var dragPrecisionFloor = CursorTuning.defaultFloor
        override var dragLockDropGuardMs = CursorTuning.dropGuard.default
        override var pointerAccelEnabled: Boolean = false
        override var pointerAccelMinMul: Float = POINTER_ACCEL_DEFAULT_MIN_MULTIPLIER
        override var pointerAccelMaxMul: Float = POINTER_ACCEL_DEFAULT_MAX_MULTIPLIER
        override var pointerAccelThresholdDpPerSec: Float = POINTER_ACCEL_DEFAULT_THRESHOLD_DP_PER_SEC
        override var pressFeedback: Boolean = true
        override var touchRingEnabled: Boolean = true
        override var padEdgeDeadZoneDp: Int = 8
        override var twoFingerOrientation = io.github.opentouchpad.TwoFingerOrientation.HORIZONTAL
        override var twoFingerSpacingDp = 64
        override var twoFingerLongPressMs: Int = 450
        override var longPressMs: Int = 500
        override var padDragLockGestureEnabled: Boolean = true
        override var padDragLockExtraHoldMs: Int = 400
        override var haptics: Boolean = true
        override var edgeHaptics: Boolean = true
        override var tremorEnabled: Boolean = false
        override var tremorStrengthPercent: Int = TREMOR_STRENGTH_DEFAULT_PERCENT

        override fun dpToPx(dp: Int): Int = (dp * density).roundToInt()

        var cancelPanelGlideCount = 0
        var syncScreenBoundsCount = 0
        var cursorMovedCount = 0
        var cursorEdgeMotionCount = 0
        var lastEdgePushX = 0f
        var lastEdgePushY = 0f
        var lastCursorVxDpPerSec = 0f
        var edgeHapticTickCount = 0
        var hapticLatchCount = 0
        var padPressDownCount = 0
        var padPressMoveCount = 0
        var resetFeedbackCount = 0
        var padPressReleaseCount = 0
        var cursorTouchDownCount = 0
        var cursorMovedPastSlopCount = 0
        var cursorLongPressLatchedCount = 0
        var cursorTouchUpCount = 0
        var previewCount = 0
        var touchRingReleaseCount = 0
        var dragStartCalls = mutableListOf<Boolean>()
        var dragEndCount = 0
        var dragCancelCount = 0
        var dragPauseTimeoutCount = 0
        var dragRefreshTimeoutCount = 0
        var dragTrailPoints = mutableListOf<Pair<Float, Float>>()
        var tapClickCount = 0
        var longPressAtCursorCount = 0
        val customSwipes = mutableListOf<CustomSwipeCall>()
        var flushTouchableRegionCount = 0
        var scheduleTouchableRegionUpdateCount = 0
        var flushCancelledTapsCount = 0
        var flushPendingBoundsRebuildCount = 0

        override fun onCancelPanelGlide() {
            cancelPanelGlideCount++
        }

        override fun onSyncScreenBounds() {
            syncScreenBoundsCount++
        }

        override fun onCursorMoved(nextX: Float, nextY: Float) {
            cursorX = nextX
            cursorY = nextY
            cursorMovedCount++
        }

        override fun onCursorEdgeMotion(
            vxDpPerSec: Float,
            edgePushX: Float,
            edgePushY: Float,
            eventTimeNs: Long,
        ) {
            lastCursorVxDpPerSec = vxDpPerSec
            lastEdgePushX = edgePushX
            lastEdgePushY = edgePushY
            cursorEdgeMotionCount++
        }

        override fun onEdgeHapticTick() {
            edgeHapticTickCount++
        }

        override fun onHapticLatch() {
            hapticLatchCount++
        }

        override fun onPadPressDown(rawX: Float, rawY: Float, localX: Float, localY: Float) {
            padPressDownCount++
        }

        override fun onPadPressMove(rawX: Float, rawY: Float, localX: Float, localY: Float) {
            padPressMoveCount++
        }

        override fun resetPressFeedback() { resetFeedbackCount++ }
        override fun onPadPressRelease() {
            padPressReleaseCount++
        }

        var chargeMs = 0L
        override fun onCursorTouchDown(eventTimeNs: Long, longPressMs: Long) {
            chargeMs = longPressMs
            cursorTouchDownCount++
        }

        override fun onCursorMovedPastSlop() {
            cursorMovedPastSlopCount++
        }

        override fun onCursorLongPressLatched() {
            cursorLongPressLatchedCount++
        }

        var lastAllowReleaseSnap: Boolean? = null
        override fun onCursorTouchUp(allowReleaseSnap: Boolean) {
            lastAllowReleaseSnap = allowReleaseSnap
            cursorTouchUpCount++
        }

        override fun onSwipePreview(startX: Float, startY: Float, x: Float, y: Float) {
            previewCount++
        }

        override fun onTouchRingRelease() {
            touchRingReleaseCount++
        }

        override fun startDrag(armTimeout: Boolean) {
            dragging = true
            dragStartCalls += armTimeout
        }

        override fun endDrag() {
            dragging = false
            dragEndCount++
        }

        override fun cancelDrag() {
            twoFinger?.close()
            twoFinger = null
            dragging = false
            dragCancelCount++
            dragTrailPoints.clear()
        }

        override fun pauseDragTimeout() {
            dragPauseTimeoutCount++
        }

        override fun refreshDragTimeout() {
            dragRefreshTimeoutCount++
        }

        override fun appendDragTrailPoint(x: Float, y: Float) {
            dragTrailPoints += x to y
        }

        override fun onTapClick() {
            tapClickCount++
        }

        override fun onLongPressAtCursor() {
            longPressAtCursorCount++
        }

        override fun onCustomSwipe(
            startX: Float,
            startY: Float,
            endX: Float,
            endY: Float,
            vx: Float,
            vy: Float,
        ) {
            customSwipes += CustomSwipeCall(startX, startY, endX, endY, vx, vy)
        }

        override fun onFlushTouchableRegion(force: Boolean) {
            flushTouchableRegionCount++
        }

        override fun onScheduleTouchableRegionUpdate() {
            scheduleTouchableRegionUpdateCount++
        }

        override fun onFlushCancelledTapsIfIdle() {
            flushCancelledTapsCount++
        }

        override fun onFlushPendingBoundsRebuild() {
            flushPendingBoundsRebuildCount++
        }
    }

    private fun FakeTouchpadGestureHost.engine(scheduler: GestureDispatchScheduler, clock: GestureClock) =
        TouchpadGestureEngine(
            host = this, prefs = this, feedback = this, drag = this,
            scheduler = scheduler, clock = clock,
        )

    private fun newRig(): Triple<TouchpadGestureEngine, FakeTouchpadGestureHost, FakeScheduler> {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = FakeTouchpadGestureHost()
        val engine = host.engine(scheduler, clock)
        return Triple(engine, host, scheduler)
    }

    private fun downInsidePad(
        engine: TouchpadGestureEngine,
        clock: FakeClock,
        pointerId: Int = 0,
        rawX: Float = 300f,
        rawY: Float = 1500f,
        inputAgeMs: Long = 0L,
    ) {
        engine.onTouchDown(
            pointerId = pointerId,
            rawX = rawX,
            rawY = rawY,
            localX = 200f,
            localY = 200f,
            padW = 400f,
            padH = 400f,
            hasPad = true,
            eventTimeNs = clock.nowNs - inputAgeMs * 1_000_000L,
        )
    }

    private data class Segment(
        val from: TrailPoint, val to: TrailPoint, val lift: Boolean, val done: (Boolean) -> Unit,
    )

    private inner class SingleRig(enabled: Boolean = true) : LiveStrokeSink<TrailPoint> {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = FakeTouchpadGestureHost()
        val segments = mutableListOf<Segment>()
        val failures = mutableListOf<LiveGestureFailure>()
        var allowed = true
        var stops = 0
        var pipeline = false
        override val maxPendingMoves = 2
        override fun continuationDelayMs(pending: Long, lift: Boolean) = if (pipeline) 0L else null
        val stream = LiveStrokeStream(scheduler, this, { allowed }, {}, { failures += it })
        val engine = host.engine(scheduler, clock)
        init {
            if (enabled) host.singleSwipe = stream
        }
        override fun send(from: TrailPoint, to: TrailPoint, lift: Boolean, done: (Boolean) -> Unit): Boolean {
            segments += Segment(from, to, lift, done)
            return true
        }
        override fun stop() { stops++ }
        fun down() = downInsidePad(engine, clock)
        fun hold() {
            down()
            scheduler.advanceBy(500)
        }
        fun move(dy: Float) {
            scheduler.advanceBy(16)
            engine.onTouchMove(0, 300f, 1500f + dy, 200f, 200f + dy, clock.nowNs)
        }
        fun up() = engine.onTouchUp(clock.nowNs)
        fun cursor() = TrailPoint(host.cursorX, host.cursorY).pixel()
    }

    @Test fun liveHoldUsesDownTimeAndRespectsCustomThresholdsAndEarlyRelease() {
        for (threshold in listOf(200, 250, 600, 1450)) {
            for (age in listOf(-15L, 0L, 96L, 180L)) with(SingleRig()) {
                host.longPressMs = threshold
                downInsidePad(engine, clock, inputAgeMs = age)
                assertEquals(threshold.toLong(), host.chargeMs)
                scheduler.advanceBy(threshold - age.coerceAtLeast(0) - 1)
                assertTrue(segments.isEmpty())
                scheduler.advanceBy(1)
                assertEquals(1, segments.size)
                engine.onTouchCancel()
            }
            with(SingleRig()) {
                host.longPressMs = threshold
                downInsidePad(engine, clock, inputAgeMs = 80)
                scheduler.advanceBy(threshold - 81L)
                up()
                scheduler.advanceBy(500)
                assertEquals(1, host.tapClickCount)
                assertTrue(segments.isEmpty())
            }
        }
        with(SingleRig()) {
            downInsidePad(engine, clock, inputAgeMs = 800)
            assertTrue(segments.isEmpty())
            engine.onTouchCancel()
            scheduler.advanceBy(1)
            assertTrue(segments.isEmpty())
        }
        with(SingleRig(enabled = false)) {
            downInsidePad(engine, clock, inputAgeMs = 140)
            scheduler.advanceBy(499)
            assertEquals(0, host.hapticLatchCount)
            scheduler.advanceBy(1)
            assertEquals(1, host.hapticLatchCount)
        }
    }

    @Test fun livePressBeginsOnlyOnLatchAndStaysDownThroughTheSecondHold() = with(SingleRig()) {
        down()
        scheduler.advanceBy(499)
        assertTrue(segments.isEmpty())
        assertTrue(host.liveInput.isEmpty())
        scheduler.advanceBy(1)
        assertEquals(listOf(true), host.liveInput)
        val press = segments.single()
        assertEquals(cursor(), press.from)
        assertEquals(press.from, press.to)
        assertFalse(press.lift)
        press.done(true)
        move(1f)
        scheduler.advanceBy(6_500)
        assertTrue(stream.busy)
        assertTrue(host.dragStartCalls.isEmpty())
        assertEquals(1, segments.size)
        move(-65f)
        val drag = segments.last()
        assertEquals(press.to, drag.from)
        assertTrue(drag.to.y < press.to.y)
        assertFalse(drag.lift)
        drag.done(true)
        up()
        assertEquals(listOf(true, false), host.liveInput)
        assertEquals(3, segments.size)
        assertTrue(segments.last().lift)
        assertEquals(drag.to, segments.last().to)
        segments.last().done(true)
        assertFalse(stream.busy)
        assertEquals(0, host.tapClickCount + host.longPressAtCursorCount + host.previewCount)
        assertTrue(host.customSwipes.isEmpty())
        assertEquals(0, scheduler.pendingCount())
    }

    @Test fun releaseWhilePressIsPendingEndsTheSameStrokeExactlyOnce() {
        for (moving in listOf(false, true)) with(SingleRig()) {
            hold()
            if (moving) move(60f)
            up()
            val press = segments.single()
            press.done(true)
            press.done(false)
            assertEquals(2, segments.size)
            val release = segments.last()
            assertEquals(press.to, release.from)
            assertEquals(cursor(), release.to)
            assertTrue(release.lift)
            release.done(true)
            assertFalse(stream.busy)
            assertEquals(0, host.longPressAtCursorCount + host.tapClickCount)
            assertTrue(host.customSwipes.isEmpty())
        }
    }

    @Test fun livePressLeavesOrdinaryTouchAndUnavailableOriginsAlone() = with(SingleRig()) {
        down()
        up()
        down()
        move(-60f)
        scheduler.advanceBy(1_500)
        up()
        assertEquals(1, host.tapClickCount)
        allowed = false
        hold()
        up()
        assertEquals(1, host.longPressAtCursorCount)
        hold()
        scheduler.advanceBy(400)
        assertTrue(host.dragging)
        assertTrue(segments.isEmpty())
        assertTrue(host.customSwipes.isEmpty())
    }

    @Test fun stationaryPressFailureOrInterruptCannotRearmLockOrReplayTheHold() {
        for (mode in listOf("cancel", "timeout", "interrupt", "screenOff", "rebuild", "pointerCancel")) {
            with(SingleRig()) {
                hold()
                val first = segments.single()
                when (mode) {
                    "cancel" -> first.done(false)
                    "timeout" -> scheduler.advanceBy(6_000)
                    "interrupt" -> engine.onInterrupt()
                    "screenOff" -> engine.onScreenOff()
                    "rebuild" -> engine.onPanelRemoved()
                    "pointerCancel" -> engine.onTouchCancel()
                }
                scheduler.advanceBy(1_000)
                up()
                assertFalse(stream.busy)
                assertTrue(host.dragStartCalls.isEmpty())
                assertEquals(0, host.tapClickCount + host.longPressAtCursorCount)
                assertTrue(host.customSwipes.isEmpty())
                hold()
                first.done(true)
                assertTrue(stream.busy)
                assertEquals(2, segments.size)
                engine.onTouchCancel()
            }
        }
    }

    @Test fun liveSwipeFollowsCursorAndCoalescesToTheActualUpPosition() = with(SingleRig()) {
        val origin = cursor()
        hold()
        assertTrue(engine.hasLiveSwipe)
        segments.single().done(true)
        move(1f)
        assertEquals(1, segments.size)
        move(-45f)
        val first = segments[1]
        assertEquals(origin, first.from)
        assertEquals(cursor(), first.to)
        assertFalse(first.lift)
        first.done(true)
        scheduler.advanceBy(6_500)
        assertTrue(stream.busy)
        assertFalse(host.dragging)
        move(30f)
        val second = segments.last()
        assertEquals(first.to, second.from)
        assertEquals(cursor(), second.to)
        assertTrue(second.to.y > first.to.y)
        assertTrue("Precision gain after rest can keep the cursor short of its origin", second.to.y < origin.y)
        move(70f)
        scheduler.advanceBy(16)
        engine.onTouchUp(clock.nowNs, 300f, 1620f)
        assertEquals(3, segments.size)
        second.done(true)
        val last = segments.last()
        assertEquals(4, segments.size)
        assertTrue(last.lift)
        assertEquals(second.to, last.from)
        assertEquals(cursor(), last.to)
        assertTrue(last.to.y > second.to.y)
        last.done(true)
        assertFalse(stream.busy)
        assertEquals(0, host.previewCount)
        assertEquals(0, host.tapClickCount + host.longPressAtCursorCount)
        assertTrue(host.customSwipes.isEmpty())
        assertEquals(0, scheduler.pendingCount())
    }

    @Test fun liveReversalAndLiftDoNotWaitForOverlayFeedbackOrAQueuedCallback() = with(SingleRig()) {
        pipeline = true
        hold()
        segments.single().done(true)
        move(-55f)
        val forward = segments.last()
        move(60f)
        val reverse = segments[2]
        assertEquals(forward.to, reverse.from)
        assertEquals(cursor(), reverse.to)
        move(90f)
        assertEquals(3, segments.size)
        up()
        val lift = segments[3]
        assertTrue(lift.lift)
        assertEquals(reverse.to, lift.from)
        assertEquals(cursor(), lift.to)
        lift.done(true)
        forward.done(false)
        reverse.done(true)
        assertFalse(stream.busy)
        assertTrue(failures.isEmpty())
        assertEquals(0, scheduler.pendingCount())
        assertEquals(4, segments.size)
    }

    @Test fun optingOutKeepsTapCursorMotionStationaryHoldAndDragLock() = with(SingleRig(enabled = false)) {
        down()
        up()
        down()
        move(-80f)
        up()
        assertEquals(1, host.tapClickCount)
        hold()
        up()
        assertEquals(1, host.longPressAtCursorCount)
        hold()
        scheduler.advanceBy(400)
        assertTrue(host.dragging)
        assertFalse(engine.hasLiveSwipe)
        move(40f)
        up()
        assertTrue(segments.isEmpty())
        assertTrue(host.customSwipes.isEmpty())
    }

    @Test fun unavailableStartAndUpOnlyFlickKeepReleaseBehavior() {
        for (upOnly in listOf(false, true)) with(SingleRig()) {
            allowed = false
            hold()
            assertTrue(host.liveInput.isEmpty())
            if (!upOnly) {
                move(-60f)
                allowed = true
                move(-80f)
            }
            scheduler.advanceBy(16)
            engine.onTouchUp(clock.nowNs, 300f, 1380f)
            assertTrue(segments.isEmpty())
            assertEquals(1, host.customSwipes.size)
        }
    }

    @Test fun upOnlyFlickFinishesTheExistingLivePress() = with(SingleRig()) {
        hold()
        val press = segments.single()
        press.done(true)
        scheduler.advanceBy(16)
        engine.onTouchUp(clock.nowNs, 300f, 1380f)
        val release = segments.last()
        assertEquals(2, segments.size)
        assertEquals(press.to, release.from)
        assertTrue(release.to.y < press.to.y)
        assertTrue(release.lift)
        release.done(true)
        assertTrue(host.customSwipes.isEmpty())
    }

    @Test fun interruptedLiveContactCannotReplayOrEndNextDrag() {
        val interruptions = listOf<TouchpadGestureEngine.() -> Unit>(
            { onTouchCancel() }, { onScreenOff() }, { onInterrupt() }, { onPanelRemoved() },
            { onLandscapeAutoHide() }, { onPassThroughEntered() }, { onPointerUp(0, 0, canceled = true) },
        )
        for (interrupt in interruptions) with(SingleRig()) {
            hold()
            segments.single().done(true)
            move(-50f)
            val old = segments[1]
            engine.interrupt()
            up()
            assertEquals(listOf(true, false), host.liveInput)
            assertFalse(stream.busy)
            assertEquals(1, stops)
            assertEquals(0, host.tapClickCount + host.longPressAtCursorCount)
            assertTrue(host.customSwipes.isEmpty())
            hold()
            segments.last().done(true)
            move(60f)
            old.done(false)
            assertTrue(stream.busy)
            assertTrue(failures.isEmpty())
            up()
            segments.last().done(true)
            assertTrue(segments.last().lift)
            segments.last().done(true)
            assertFalse(stream.busy)
        }
    }

    @Test fun liveFailureDoesNotSendASecondSwipeOnRelease() = with(SingleRig()) {
        hold()
        segments.single().done(true)
        move(-50f)
        segments.last().done(false)
        move(-90f)
        up()
        assertEquals(listOf(LiveGestureFailure.CANCELLED), failures)
        assertEquals(2, segments.size)
        assertTrue(host.customSwipes.isEmpty())
        assertEquals(0, host.tapClickCount + host.longPressAtCursorCount)
    }

    private class PreviewFrames : OverlayFrameScheduler {
        val pending = mutableListOf<Runnable>()
        override fun postFrame(callback: Runnable) { pending += callback }
        override fun removeFrame(callback: Runnable) { pending.remove(callback) }
        fun draw() = pending.removeAt(0).run()
    }

    private inner class DualRig(
        state: TwoFingerState = TwoFingerState.DEFAULT,
        frames: OverlayFrameScheduler? = null,
    ) : TwoFingerBackend {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = FakeTouchpadGestureHost().apply { padDragLockGestureEnabled = false }
        val engine = host.engine(scheduler, clock)
        val plans = mutableListOf<TwoFingerPlan>()
        var visible: TwoFingerFrame? = null
        val session = TwoFingerSession(1080, 2400, 2f, this, state, host.cursorX, host.cursorY, frames)
        init { host.twoFinger = session }
        override fun preview(frame: TwoFingerFrame) { visible = frame }
        override fun release(plan: TwoFingerPlan) { plans += plan }
        override fun clear() { visible = null }
        fun down() = downInsidePad(engine, clock)
        fun up() = engine.onTouchUp(clock.nowNs)
        fun tap() { down(); up() }
        fun advance(ms: Long) = scheduler.advanceBy(ms)
        fun move(dx: Float = 60f, dy: Float = -60f) {
            advance(16)
            engine.onTouchMove(0, 300f + dx, 1500f + dy, 200f + dx, 200f + dy, clock.nowNs)
        }
    }

    @Test fun dwellSuppressesSingleTapAndHoldButNotExplicitTwoFingerHolds() {
        with(SingleRig()) {
            host.dwellClickEnabled = true
            host.cursorStartDeadzoneDp = 0
            down()
            assertEquals(0L, host.chargeMs)
            val start = cursor()
            move(dy = -10f)
            val aimed = cursor()
            assertTrue(aimed.y < start.y)
            up()
            assertEquals(aimed, cursor())
            hold()
            up()
            assertEquals(0, host.tapClickCount + host.longPressAtCursorCount)
            assertTrue(segments.isEmpty())
        }
        for (mode in TwoFingerState.entries) with(DualRig(mode)) {
            host.dwellClickEnabled = true
            down()
            assertEquals(if (mode == TwoFingerState.ROTATE) 0L else host.twoFingerLongPressMs.toLong(), host.chargeMs)
            advance(host.twoFingerLongPressMs - 1L)
            assertFalse(engine.isLongPressFired)
            advance(1L)
            assertEquals(mode != TwoFingerState.ROTATE, engine.isLongPressFired)
            engine.onTouchCancel()
        }
    }

    @Test fun cursorAssistanceResumesAfterLiveDragAndCannotBendAnAnchorGesture() {
        with(SingleRig()) {
            host.adjustedStep = 0f to 0f
            hold()
            val start = cursor()
            segments.single().done(true)
            move(-65f)
            val end = cursor()
            assertTrue(end.y < start.y)
            segments.last().done(true)
            up()
            segments.last().done(true)
            down()
            move(65f)
            assertEquals(end, cursor())
            up()
        }
        with(DualRig(TwoFingerState.ANCHOR)) {
            host.adjustedStep = 0f to 0f
            down()
            advance(host.twoFingerLongPressMs.toLong())
            val start = host.cursorX
            move()
            assertTrue(host.cursorX > start)
            up()
            assertTrue(plans.single().frame.anchored)
        }
    }

    @Test fun cursorAssistanceReceivesPhysicalSpeedBallisticsAndDt() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = FakeTouchpadGestureHost()
        val engine = host.engine(scheduler, clock)
        host.pointerAccelEnabled = true
        host.pointerAccelMinMul = 0.5f
        host.pointerSmoothingMs = 0
        host.sensitivity = 1.5f
        downInsidePad(engine, clock, rawX = 300f, rawY = 1500f)
        clock.nowMs += 16L
        engine.onTouchMove(0, 340f, 1500f, 240f, 200f, clock.nowNs)
        assertTrue("Expected positive cursor speed in dp/s, got ${host.lastMotion.cursorSpeedDpPerSec}", host.lastMotion.cursorSpeedDpPerSec > 100f)
        assertTrue("Expected finite ballistics multiplier, got ${host.lastMotion.ballisticsMultiplier}", host.lastMotion.ballisticsMultiplier in 0.49f..2.5f)
        assertEquals(0.016f, host.lastMotion.dtSec, 0.001f)
        assertEquals(1.5f, host.lastMotion.sensitivity, 0.001f)
        engine.onTouchUp(clock.nowNs, 340f, 1500f)
    }

    @Test fun coalescedPreviewsKeepEveryTurnAndReleaseBeforeTheNextFrame() {
        for (mode in TwoFingerState.entries) {
            val frames = PreviewFrames()
            val live = DualRig(mode)
            val batched = DualRig(mode, frames)
            for (rig in listOf(live, batched)) {
                rig.down()
                if (!mode.adjusting) rig.advance(500)
            }
            val initial = batched.visible
            for ((x, y) in listOf(40f to 60f, -70f to 10f, -120f to -24f, 50f to 90f)) {
                live.move(x, y)
                batched.move(x, y)
                assertEquals(live.session.position, batched.session.position)
                assertTrue(initial === batched.visible)
            }
            assertEquals(1, frames.pending.size)
            frames.draw()
            assertEquals(live.visible!!.first, batched.visible!!.first)
            assertEquals(live.visible!!.second, batched.visible!!.second)
            for (rig in listOf(live, batched)) {
                rig.move(90f, 50f)
                rig.advance(100)
                rig.up()
            }
            assertTrue(frames.pending.isEmpty())
            val expected = live.plans.single()
            val actual = batched.plans.single()
            assertEquals(expected.frame.first, actual.frame.first)
            assertEquals(expected.frame.second, actual.frame.second)
            assertEquals(expected.durationMs, actual.durationMs)
            assertEquals(expected.settleMs, actual.settleMs)
            if (mode == TwoFingerState.ANCHOR) assertTrue(batched.visible!!.pinOnly)
            else assertNull(batched.visible)
        }
    }

    @Test fun pendingPreviewCannotReopenGuideAfterCancelNewContactOrModeExit() {
        val frames = PreviewFrames()
        with(DualRig(TwoFingerState.ROTATE, frames)) {
            down()
            move()
            val stale = frames.pending.single()
            engine.onTouchCancel()
            assertTrue(frames.pending.isEmpty())
            stale.run()
            assertNull(visible)
            down()
            move()
            down()
            assertTrue(frames.pending.isEmpty())
            assertEquals(0f, visible!!.degrees!!, 0f)
            move()
            assertEquals(1, frames.pending.size)
            session.close()
            assertTrue(frames.pending.isEmpty())
            assertNull(visible)
            assertTrue(plans.isEmpty())
        }
    }

    @Test fun layoutIsCapturedOnDownAndUpdatesOnNextContact() = with(DualRig()) {
        tap()
        host.twoFingerOrientation = io.github.opentouchpad.TwoFingerOrientation.VERTICAL
        host.twoFingerSpacingDp = 88
        val tap = plans.single().frame
        assertEquals(128f, tap.second.single().x - tap.first.single().x, 0f)
        down()
        advance(450)
        host.twoFingerSpacingDp = 24
        up()
        val hold = plans.last().frame
        assertEquals(176f, hold.second.single().y - hold.first.single().y, 0f)
        assertEquals(hold.first.single().x, hold.second.single().x, 0f)
    }

    @Test fun eachTapReleasesSynchronouslyWithoutChangingMode() {
        for (mode in listOf(TwoFingerState.DEFAULT, TwoFingerState.ANCHOR)) with(DualRig(mode)) {
            repeat(3) { index ->
                tap()
                assertEquals(index + 1, plans.size)
                assertEquals(io.github.opentouchpad.TAP_STROKE_DURATION_MS, plans.last().durationMs)
                assertEquals(mode == TwoFingerState.ANCHOR, plans.last().frame.anchored)
                assertEquals(0, scheduler.pendingCount())
            }
            advance(6000)
            assertEquals(3, plans.size)
            assertEquals(mode, session.state)
            down()
            advance(2500)
            assertEquals(0, scheduler.pendingCount())
            up()
            assertEquals(800L, plans.last().durationMs)
            session.close()
            assertNull(visible)
            host.twoFinger = null
            tap()
            assertEquals(1, host.tapClickCount)
        }
    }

    @Test fun defaultMovesNormallyAndFirstHoldPansWithoutMovingCursor() = with(DualRig()) {
        down()
        move()
        advance(1500)
        up()
        assertTrue(plans.isEmpty())
        val x = host.cursorX
        assertTrue(x > 540f)
        down()
        advance(500)
        up()
        assertEquals(800L, plans.single().durationMs)
        down()
        advance(500)
        move()
        advance(1000)
        assertEquals(TwoFingerState.DEFAULT, session.state)
        up()
        assertEquals(x, host.cursorX, 0f)
        assertEquals(96L, plans.last().settleMs)
        assertTrue(plans.last().frame.first.size >= 2)
        assertEquals(0, host.dragPauseTimeoutCount + host.dragRefreshTimeoutCount)
    }

    @Test fun adjustmentsLatchImmediatelyAndMirrorWithoutSpuriousTaps() {
        for (mode in listOf(TwoFingerState.ZOOM, TwoFingerState.ROTATE)) with(DualRig(mode)) {
            host.sensitivity = 2f
            tap()
            down()
            assertEquals(if (mode == TwoFingerState.ZOOM) 1 else 0, scheduler.pendingCount())
            advance(6500)
            if (mode == TwoFingerState.ZOOM) assertNull(visible)
            up()
            down()
            move(4f, 4f)
            up()
            down()
            move()
            assertEquals(0, scheduler.pendingCount())
            if (mode == TwoFingerState.ZOOM) {
                val advance = 12f / hypot(60f, -60f)
                move(60f * advance, -60f * advance)
            } else {
                move(0f, 0f)
            }
            up()
            assertTrue(plans.isEmpty())
            for (dx in listOf(24f, -24f)) {
                down()
                val dy = if (mode == TwoFingerState.ZOOM) 0f else -180f
                move(dx, dy)
                assertEquals(0, scheduler.pendingCount())
                val preview = requireNotNull(visible)
                up()
                assertNull(visible)
                val plan = plans.last()
                assertEquals(preview.first, plan.frame.first)
                assertEquals(preview.second, plan.frame.second)
                assertEquals(260L, plan.durationMs)
                if (mode == TwoFingerState.ZOOM) {
                    val expectedScale = if (dx > 0f) 1.25f else 2.0.pow(-0.25).toFloat()
                    assertEquals(expectedScale, plan.frame.scale!!, 0.001f)
                    assertNull(plan.frame.degrees)
                } else {
                    assertEquals(dx * 1.5f, plan.frame.degrees!!, 0.001f)
                    assertNull(plan.frame.scale)
                }
            }
            if (mode == TwoFingerState.ZOOM) {
                // Crossing slop inward starts smoothly near 1.0x without a first-frame jump.
                down()
                move(-13f, 0f)
                assertEquals(0, scheduler.pendingCount())
                assertEquals(2.0.pow(-2.0 / 96.0).toFloat(), visible!!.scale!!, 0.001f)
                up()
                // Pure vertical movement in HORIZONTAL orientation still arms via 360-degree radial slop.
                down()
                move(0f, -13f)
                assertEquals(0, scheduler.pendingCount())
                assertTrue(visible!!.scale!! in 1f..1.01f)
                move(0f, -36f)
                up()
                val vertical = plans.last().frame
                assertTrue(vertical.scale!! > 1.1f)
                assertNull(vertical.degrees)
                assertTrue(vertical.second.first().y < vertical.first.first().y)

                down()
                move(24f, -48f)
                up()
                val diag = plans.last().frame
                assertTrue(diag.scale!! > 1f)
                assertNull(diag.degrees)
                assertTrue(diag.second.first().y < diag.first.first().y)
            }
            assertEquals(if (mode == TwoFingerState.ZOOM) 5 else 2, plans.size)
            assertEquals(mode, session.state)
            assertEquals(540f, host.cursorX, 0f)
            assertEquals(1200f, host.cursorY, 0f)
            assertEquals(0, scheduler.pendingCount())
            assertTrue(host.dragStartCalls.isEmpty())
        }
    }

    @Test fun zoomLongPressSlidesCursorAndRepositionsNextZoomCenter() = with(DualRig(TwoFingerState.ZOOM)) {
        host.twoFingerLongPressMs = 450
        down()
        assertEquals(1, scheduler.pendingCount())
        assertTrue(visible != null)
        advance(449)
        assertTrue(visible != null)
        assertFalse(engine.isLongPressFired)
        advance(1)
        assertTrue(engine.isLongPressFired)
        assertFalse(engine.isCustomSwipeArmed)
        assertNull(visible)
        assertEquals(1, host.cursorLongPressLatchedCount)
        assertEquals(1, host.hapticLatchCount)
        assertEquals(0, scheduler.pendingCount())
        up()
        assertTrue(plans.isEmpty())
        assertEquals(540f, host.cursorX, 0f)
        assertEquals(1200f, host.cursorY, 0f)
        assertEquals(TwoFingerState.ZOOM, session.state)

        // Small deliberate post-hold nudge (< 6 dp tap slop) commits instead of rolling back.
        down()
        advance(450)
        assertNull(visible)
        move(6f, 0f)
        assertTrue(engine.isMoved)
        assertNull(visible)
        assertEquals(549f, host.cursorX, 0.01f)
        up()
        assertTrue(plans.isEmpty())
        assertEquals(549f, host.cursorX, 0.01f)

        // Full cursor slide runs at normal speed without reviving the zoom preview.
        down()
        advance(450)
        assertNull(visible)
        move(60f, -40f)
        assertNull(visible)
        assertEquals(639f, host.cursorX, 0.01f)
        assertEquals(1140f, host.cursorY, 0.01f)
        up()
        assertTrue(plans.isEmpty())
        assertEquals(TwoFingerState.ZOOM, session.state)
        assertEquals(639f, host.cursorX, 0.01f)
        assertEquals(1140f, host.cursorY, 0.01f)

        // Subsequent zoom contact centers around the new cursor position.
        down()
        val start = requireNotNull(visible)
        assertEquals(639f, (start.first.first().x + start.second.first().x) / 2f, 0.01f)
        assertEquals(1140f, (start.first.first().y + start.second.first().y) / 2f, 0.01f)
        move(24f, 0f)
        up()
        val zoomed = plans.single().frame
        assertEquals(639f, (zoomed.first.first().x + zoomed.second.first().x) / 2f, 0.01f)
        assertEquals(1140f, (zoomed.first.first().y + zoomed.second.first().y) / 2f, 0.01f)

        // Cancelling after hold clears longPressFired and leaves no plan.
        down()
        advance(450)
        assertTrue(engine.isLongPressFired)
        engine.onTouchCancel()
        assertFalse(engine.isLongPressFired)
        assertNull(visible)
        assertEquals(1, plans.size)
    }

    @Test fun verticalZoomSnapshotsDirectionAndUsesFinalUpPosition() = with(DualRig(TwoFingerState.ZOOM)) {
        host.twoFingerOrientation = io.github.opentouchpad.TwoFingerOrientation.VERTICAL
        down()
        host.twoFingerOrientation = io.github.opentouchpad.TwoFingerOrientation.HORIZONTAL
        move(0f, 16f)
        assertEquals(1.0625f, visible!!.scale!!, 0.001f)
        assertEquals(visible!!.first.first().x, visible!!.second.first().x, 0.01f)
        engine.onTouchUp(clock.nowNs, 300f, 1532f)
        assertEquals(1.3125f, plans.single().frame.scale!!, 0.001f)
        assertEquals(plans.single().frame.first.first().x, plans.single().frame.second.first().x, 0.01f)
        assertNull(plans.single().frame.degrees)
    }

    @Test fun timingIsCapturedPerContactAndNeverChangesSingleFingerCharging() = with(DualRig()) {
        host.longPressMs = 1200
        host.padDragLockExtraHoldMs = 950
        host.twoFingerLongPressMs = 150
        down()
        assertEquals(150L, host.chargeMs)
        host.twoFingerLongPressMs = 1500
        advance(149)
        assertNull(visible)
        advance(1)
        assertTrue(visible != null)
        advance(2000)
        assertEquals(TwoFingerState.DEFAULT, session.state)
        up()
        assertEquals(800L, plans.single().durationMs)
        session.close()
        host.twoFinger = null
        down()
        assertEquals(1200L, host.chargeMs)
        up()
        assertEquals(1, host.tapClickCount)
        assertEquals(0, scheduler.pendingCount())
    }

    @Test fun anchorKeepsAbsolutePositionAcrossFidgetsMovesAndPassThrough() = with(DualRig(TwoFingerState.ANCHOR)) {
        host.twoFingerLongPressMs = 250
        val pin = requireNotNull(session.anchor)
        repeat(3) {
            val before = host.cursorX
            down()
            move(2f, 0f)
            assertEquals(before, host.cursorX, 0f)
            move(40f, 0f)
            assertEquals(pin, visible!!.first.single())
            assertEquals(host.cursorX, visible!!.second.single().x, 0f)
            up()
            assertTrue(visible!!.pinOnly)
        }
        val b = host.cursorX
        down()
        advance(250)
        assertEquals(0, scheduler.pendingCount())
        move(16f, 35f)
        up()
        val plan = plans.single().frame
        assertEquals(pin, plan.first.single())
        assertEquals(b, plan.second.first().x, 0f)
        assertEquals(host.cursorX, plan.second.last().x, 0f)
        down()
        engine.onPassThroughEntered()
        assertTrue(visible!!.pinOnly)
        assertEquals(pin, session.anchor)
        tap()
        tap()
        assertEquals(3, plans.size)
        assertEquals(pin, plans.last().frame.first.single())
        assertEquals(host.cursorX, plans.last().frame.second.single().x, 0f)
        assertTrue(visible!!.pinOnly)
    }

    @Test fun overlappingSuspensionsDropOldInputAndLeaveTheNextContactUsable() {
        for (mode in TwoFingerState.entries) for (beforeHold in listOf(true, false)) {
            for (first in 0..2) for (second in 0..2) {
                val frames = PreviewFrames()
                with(DualRig(mode, frames)) {
                    down()
                    if (beforeHold) {
                        advance(100)
                    } else {
                        if (!mode.adjusting) advance(500)
                        move()
                        assertEquals(1, frames.pending.size)
                    }
                    val staleFrame = frames.pending.singleOrNull()
                    fun interrupt(hook: Int) = when (hook) {
                        0 -> engine.onScreenOff()
                        1 -> engine.onPanelRemoved()
                        else -> engine.onInterrupt()
                    }
                    interrupt(first)
                    interrupt(second)
                    assertEquals(1, host.dragCancelCount)
                    assertFalse(engine.isFingerDown)
                    assertFalse(engine.isCustomSwipeArmed)
                    assertTrue(frames.pending.isEmpty())
                    assertEquals(0, scheduler.pendingCount())
                    staleFrame?.run()
                    engine.onPointerUp(0, clock.nowNs)
                    engine.onTouchUp(clock.nowNs, 420f, 1500f)
                    engine.onTouchCancel()
                    advance(2000)
                    assertNull(visible)
                    assertTrue(plans.isEmpty())
                    assertTrue(host.customSwipes.isEmpty())
                    assertEquals(0, host.tapClickCount + host.longPressAtCursorCount)
                    tap()
                    assertEquals(1, host.tapClickCount)
                    assertEquals(0, scheduler.pendingCount())
                }
            }
        }
    }

    @Test fun everyInterruptionDisarmsCurrentContactWithoutInjection() {
        for (mode in TwoFingerState.entries) for (hook in 0..5) with(DualRig(mode)) {
            down()
            advance(510L)
            move()
            when (hook) {
                0 -> engine.onTouchCancel()
                1 -> engine.onPassThroughEntered()
                2 -> engine.onInterrupt()
                3 -> engine.onScreenOff()
                4 -> engine.onPanelRemoved()
                else -> engine.onLandscapeAutoHide()
            }
            assertEquals(0, scheduler.pendingCount())
            advance(6000)
            assertTrue(plans.isEmpty())
        }
    }

    @Test
    fun landscapeHideWaitsForFinalUpWithoutClickingAfterQuickPortraitReturn() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = FakeTouchpadGestureHost()
        val engine = host.engine(scheduler, clock)
        downInsidePad(engine, clock)
        engine.onLandscapeAutoHide()
        engine.onLandscapeAutoHide()
        assertTrue(engine.isFingerDown)
        assertTrue(engine.isTouchIgnored)
        assertEquals(TouchpadGestureEngine.INVALID_POINTER_ID, engine.activePointerId)
        assertEquals(1, host.padPressReleaseCount)
        assertEquals(0, scheduler.pendingCount())

        // Old MOVE/POINTER_UP events can arrive after the portrait panel is visible again.
        scheduler.advanceBy(1500L)
        engine.onTouchMove(0, 430f, 1570f, 330f, 270f, clock.nowNs)
        engine.onPointerUp(0, clock.nowNs)
        assertTrue(engine.isFingerDown)
        assertEquals(0, host.cursorMovedCount)
        assertEquals(0, host.flushPendingBoundsRebuildCount)
        engine.onTouchUp(clock.nowNs)
        assertFalse(engine.isFingerDown)
        assertFalse(engine.isTouchIgnored)
        assertEquals(1, host.flushPendingBoundsRebuildCount)
        assertEquals(0, host.tapClickCount)
        assertEquals(0, host.previewCount)
        assertTrue(host.dragStartCalls.isEmpty())

        downInsidePad(engine, clock, pointerId = 1)
        scheduler.advanceBy(30L)
        engine.onTouchUp(clock.nowNs)
        assertEquals(1, host.tapClickCount)
    }

    @Test
    fun landscapeHideReleasesLongPressAndSuppressesSwipeAndStageTwo() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = FakeTouchpadGestureHost()
        val engine = host.engine(scheduler, clock)
        downInsidePad(engine, clock)
        scheduler.advanceBy(host.longPressMs.toLong())
        assertTrue(engine.isCustomSwipeArmed)
        assertEquals(1, scheduler.pendingCount())
        engine.onLandscapeAutoHide()
        assertFalse(engine.isCustomSwipeArmed)
        assertEquals(1, host.touchRingReleaseCount)
        assertEquals(0, scheduler.pendingCount())
        scheduler.advanceBy(1500L)
        engine.onTouchCancel()
        assertFalse(engine.isFingerDown)
        assertEquals(1, host.flushPendingBoundsRebuildCount)
        assertEquals(0, host.longPressAtCursorCount)
        assertTrue(host.customSwipes.isEmpty())
        assertTrue(host.dragStartCalls.isEmpty())
    }

    @Test
    fun landscapeHideCancelsDragWithoutDroppingWithOrWithoutFingerDown() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = FakeTouchpadGestureHost()
        val engine = host.engine(scheduler, clock)
        downInsidePad(engine, clock)
        scheduler.advanceBy((host.longPressMs + host.padDragLockExtraHoldMs).toLong())
        assertTrue(host.dragging)
        engine.onLandscapeAutoHide()
        assertFalse(host.dragging)
        assertFalse(engine.isDragLockTriggeredByPadHold)
        assertEquals(1, host.dragCancelCount)
        engine.onTouchUp(clock.nowNs)
        assertEquals(0, host.dragRefreshTimeoutCount)
        assertEquals(0, host.tapClickCount)

        host.dragging = true
        engine.onLandscapeAutoHide()
        engine.onLandscapeAutoHide()
        assertFalse(host.dragging)
        assertFalse(engine.isFingerDown)
        assertEquals(2, host.dragCancelCount)
        assertEquals(0, host.dragEndCount)
    }

    @Test
    fun edgeDeadzoneRejectsTouchAndRecoversOnUpAndCancel() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = FakeTouchpadGestureHost()
        val engine = host.engine(scheduler, clock)

        // Touch in corner / edge dead zone (localX = 2px < 8dp * 2 = 16px)
        engine.onTouchDown(
            pointerId = 0,
            rawX = 102f,
            rawY = 1302f,
            localX = 2f,
            localY = 2f,
            padW = 400f,
            padH = 400f,
            hasPad = true,
            eventTimeNs = clock.nowNs,
        )
        assertTrue(engine.isTouchIgnored)
        assertFalse(engine.isFingerDown)
        assertEquals(TouchpadGestureEngine.INVALID_POINTER_ID, engine.activePointerId)
        assertEquals(0, scheduler.pendingCount())
        assertEquals(1, host.cancelPanelGlideCount)
        assertEquals(1, host.syncScreenBoundsCount)

        // Move while ignored does nothing
        clock.nowMs += 16L
        engine.onTouchMove(0, 180f, 1380f, 80f, 80f, clock.nowNs)
        assertEquals(0, host.cursorMovedCount)

        // UP recovers cleanly without firing click
        clock.nowMs += 16L
        engine.onTouchUp(clock.nowNs)
        assertFalse(engine.isTouchIgnored)
        assertEquals(0, host.tapClickCount)
        assertEquals(1, host.flushCancelledTapsCount)
        assertEquals(1, host.flushPendingBoundsRebuildCount)

        // Edge rejection also recovers cleanly on CANCEL
        engine.onTouchDown(
            pointerId = 1,
            rawX = 102f,
            rawY = 1302f,
            localX = 4f,
            localY = 200f,
            padW = 400f,
            padH = 400f,
            hasPad = true,
            eventTimeNs = clock.nowNs,
        )
        assertTrue(engine.isTouchIgnored)
        engine.onTouchCancel()
        assertFalse(engine.isTouchIgnored)
        assertEquals(2, host.flushCancelledTapsCount)
        assertEquals(2, host.flushPendingBoundsRebuildCount)

        // Subsequent interior tap works normally
        downInsidePad(engine, clock, pointerId = 2)
        assertFalse(engine.isTouchIgnored)
        assertTrue(engine.isFingerDown)
        clock.nowMs += 40L
        engine.onTouchUp(clock.nowNs)
        assertEquals(1, host.tapClickCount)
    }

    @Test
    fun tapClickWithinSlopVsDragPastSlopWithAccelerationAndEdgeHaptics() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = FakeTouchpadGestureHost()
        val engine = host.engine(scheduler, clock)

        // 1. Short tap within slop (6dp = 12px) triggers CLICK
        downInsidePad(engine, clock, pointerId = 0, rawX = 300f, rawY = 1500f)
        clock.nowMs += 20L
        engine.onTouchMove(0, 305f, 1504f, 205f, 204f, clock.nowNs)
        assertFalse(engine.isMoved)
        assertEquals(0, host.cursorMovedPastSlopCount)
        clock.nowMs += 20L
        engine.onTouchUp(clock.nowNs)
        assertEquals(1, host.tapClickCount)
        assertEquals(0, host.longPressAtCursorCount)
        assertEquals(0, scheduler.pendingCount())

        // 2. Move past slop cancels long press, applies pointer acceleration, and triggers edge haptics at screen edge
        host.pointerAccelEnabled = true
        host.sensitivity = 2f
        host.cursorX = 1040f
        host.cursorY = 1200f
        downInsidePad(engine, clock, pointerId = 1, rawX = 300f, rawY = 1500f)
        assertEquals(1, scheduler.pendingCount())

        // Fast movement right past slop into right screen boundary (1079)
        clock.nowMs += 8L
        engine.onTouchMove(1, 330f, 1500f, 230f, 200f, clock.nowNs)
        assertTrue(engine.isMoved)
        assertEquals(1, host.cursorMovedPastSlopCount)
        assertEquals(0, scheduler.pendingCount())
        assertEquals(1079f, host.cursorX, 0.01f)
        assertEquals(1, host.edgeHapticTickCount)
        assertTrue("Expected positive right edge push", host.lastEdgePushX > 0f)

        // Lift produces MOVE_ONLY (no click, no long press)
        host.hasPendingTouchableRegion = true
        clock.nowMs += 16L
        engine.onTouchUp(clock.nowNs)
        assertEquals(1, host.tapClickCount)
        assertEquals(0, host.longPressAtCursorCount)
        assertTrue(host.customSwipes.isEmpty())
        assertEquals(1, host.flushTouchableRegionCount)
    }

    @Test
    fun pointerAccelerationComparisonShowsHigherGainForFastMovement() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = FakeTouchpadGestureHost().apply {
            pointerAccelEnabled = true
            sensitivity = 1f
            pointerAccelMinMul = 0.6f
            pointerAccelMaxMul = 2.4f
            pointerAccelThresholdDpPerSec = 250f
            cursorX = 200f
            cursorY = 1000f
        }
        val engine = host.engine(scheduler, clock)

        // Slow drag at about 83 dp/s, below the boost threshold.
        downInsidePad(engine, clock, pointerId = 0, rawX = 300f, rawY = 1500f)
        for (step in 1..5) {
            clock.nowMs += 60L
            engine.onTouchMove(0, 300f + step * 10f, 1500f, 200f + step * 10f, 200f, clock.nowNs)
        }
        val slowDelta = host.cursorX - 200f
        engine.onTouchUp(clock.nowNs)

        // A 30 ms burst at about 833 dp/s must already feel faster.
        host.cursorX = 200f
        downInsidePad(engine, clock, pointerId = 1, rawX = 300f, rawY = 1500f)
        for (step in 1..5) {
            clock.nowMs += 6L
            engine.onTouchMove(1, 300f + step * 10f, 1500f, 200f + step * 10f, 200f, clock.nowNs)
        }
        val fastDelta = host.cursorX - 200f
        engine.onTouchUp(clock.nowNs)

        assertTrue("Expected fast delta ($fastDelta) > slow delta ($slowDelta)", fastDelta > slowDelta * 1.5f)
    }

    @Test
    fun ordinaryMotionAndUnitFloorDragsKeepExactTravelThroughThresholdThenBoost() {
        fun trace(precision: Boolean, locked: Boolean): List<Float> {
            val clock = FakeClock()
            val scheduler = FakeScheduler(clock)
            val host = FakeTouchpadGestureHost().apply {
                sensitivity = 1f
                pointerAccelEnabled = true
                dragPrecisionFloor = 1f
                pointerSmoothingMs = 0
                dragging = locked
                padDragLockGestureEnabled = false
            }
            val engine = host.engine(scheduler, clock)
            downInsidePad(engine, clock)
            if (precision && !locked) scheduler.advanceBy(host.longPressMs.toLong())
            assertEquals(precision, engine.isCustomSwipeArmed || host.dragging)
            var rawX = 300f
            val deltas = mutableListOf<Float>()
            fun move(dx: Float) {
                val before = host.cursorX
                rawX += dx
                scheduler.advanceBy(25L)
                engine.onTouchMove(0, rawX, 1500f, 200f, 200f, clock.nowNs)
                deltas += host.cursorX - before
            }
            repeat(8) { move(8f) } // 160 dp/s at density 2
            repeat(8) { move(16f) }
            move(-16f)
            engine.onTouchUp(clock.nowNs)
            return deltas
        }
        val ordinary = trace(precision = false, locked = false)
        for (i in 0..7) assertEquals(8f, ordinary[i], 0f)
        val boosted = 16f * computePointerAccelerationMultiplier(320f)
        assertTrue(ordinary[8] > 16f)
        assertEquals(boosted, ordinary[15], 0.0001f)
        assertEquals(-boosted, ordinary.last(), 0.0001f)
        assertEquals(ordinary, trace(precision = true, locked = false))
        assertEquals(ordinary, trace(precision = true, locked = true))
    }

    @Test
    fun multitouchIgnoresSecondaryPointerAndFinalizesOnActivePointerUpWithZeroJump() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = FakeTouchpadGestureHost()
        val engine = host.engine(scheduler, clock)

        downInsidePad(engine, clock, pointerId = 10, rawX = 300f, rawY = 1500f)
        assertEquals(10, engine.activePointerId)

        // Secondary pointer (id=20) move and pointer-up are completely ignored
        clock.nowMs += 16L
        engine.onTouchMove(20, 600f, 1800f, 350f, 350f, clock.nowNs)
        assertEquals(0, host.cursorMovedCount)
        assertEquals(540f, host.cursorX, 0.01f)
        engine.onPointerUp(20, clock.nowNs)
        assertTrue(engine.isFingerDown)
        assertEquals(0, host.tapClickCount)

        // Active pointer (id=10) moves slightly past slop, then lifts while secondary finger remains down
        clock.nowMs += 16L
        engine.onTouchMove(10, 330f, 1500f, 230f, 200f, clock.nowNs)
        val cursorAfterPrimaryMove = host.cursorX
        assertTrue(cursorAfterPrimaryMove > 540f)

        clock.nowMs += 16L
        engine.onPointerUp(10, clock.nowNs)
        assertFalse(engine.isFingerDown)
        assertTrue(engine.isTouchIgnored)
        assertEquals(TouchpadGestureEngine.INVALID_POINTER_ID, engine.activePointerId)

        // Residual secondary finger moves dramatically — must NOT jump cursor
        clock.nowMs += 16L
        engine.onTouchMove(20, 50f, 1100f, 50f, 50f, clock.nowNs)
        assertEquals(cursorAfterPrimaryMove, host.cursorX, 0.01f)

        // Final UP clears padTouchIgnored without extra click or swipe
        clock.nowMs += 16L
        engine.onTouchUp(clock.nowNs)
        assertFalse(engine.isTouchIgnored)
        assertEquals(0, host.tapClickCount)
        assertTrue(host.customSwipes.isEmpty())
    }

    @Test
    fun stage1LongPressReleaseTriggersLongPressAtCursor() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = FakeTouchpadGestureHost().apply {
            longPressMs = 500
            padDragLockGestureEnabled = false
        }
        val engine = host.engine(scheduler, clock)

        downInsidePad(engine, clock, pointerId = 0)
        scheduler.advanceBy(500L)

        assertTrue(engine.isLongPressFired)
        assertTrue(engine.isCustomSwipeArmed)
        assertEquals(1, host.cursorLongPressLatchedCount)
        assertEquals(1, host.hapticLatchCount)
        assertEquals(1, host.previewCount)
        assertEquals(1, host.flushTouchableRegionCount)
        // Stage 2 must not be scheduled when padDragLockGestureEnabled == false
        assertEquals(0, scheduler.pendingCount())

        clock.nowMs += 50L
        engine.onTouchUp(clock.nowNs)
        assertEquals(1, host.longPressAtCursorCount)
        assertEquals(0, host.tapClickCount)
        assertTrue(host.customSwipes.isEmpty())
        assertEquals(1, host.touchRingReleaseCount)
        assertFalse(engine.isCustomSwipeArmed)
    }

    /**
     * Independent reference for fast straight segments (duration in ms to travel in px).
     * At density 2 and sensitivity 1 these flicks pass through position smoothing.
     * Superpose rectangular speed pulses using the continuous unit step response,
     * then apply the default 35% precision curve without pointer acceleration.
     */
    private fun precisionFlickDistance(vararg segments: Pair<Int, Int>): Float {
        fun response(ms: Int) = 1.0 - 5.0 * exp(-ms / 20.0) + 4.0 * exp(-ms / 16.0)
        var distance = 0.0
        for (i in segments.indices) {
            var speed = 0.0
            var age = 0
            for (j in i downTo 0) {
                val (ms, px) = segments[j]
                speed += (500.0 * px / ms) * (response(age + ms) - response(age))
                age += ms
            }
            distance += segments[i].second * (1.0 - 0.65 / hypot(1.0, speed / 60.0))
        }
        return distance.toFloat()
    }

    @Test
    fun stage1LongPressThenDragTriggersCustomSwipeWithFlingVelocity() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = FakeTouchpadGestureHost().apply {
            longPressMs = 500
            padDragLockExtraHoldMs = 400
            sensitivity = 1f
            cursorX = 500f
            cursorY = 1200f
        }
        val engine = host.engine(scheduler, clock)

        downInsidePad(engine, clock, pointerId = 0, rawX = 300f, rawY = 1500f)
        scheduler.advanceBy(500L)
        assertTrue(engine.isCustomSwipeArmed)
        // Stage-2 timer should be pending now
        assertEquals(1, scheduler.pendingCount())

        // Drag upward before stage-2 expires: cancels stage-2 timer and tracks custom swipe + velocity
        clock.nowMs += 20L
        engine.onTouchMove(0, 300f, 1450f, 200f, 150f, clock.nowNs)
        assertEquals(0, scheduler.pendingCount())

        clock.nowMs += 16L
        engine.onTouchMove(0, 300f, 1380f, 200f, 80f, clock.nowNs)
        clock.nowMs += 16L
        engine.onTouchMove(0, 300f, 1300f, 200f, 0f, clock.nowNs)
        val previewY = host.cursorY

        clock.nowMs += 8L
        engine.onTouchUp(clock.nowNs)

        assertEquals(1, host.customSwipes.size)
        val swipe = host.customSwipes.single()
        assertEquals(500f, swipe.startX, 0.01f)
        assertEquals(1200f, swipe.startY, 0.01f)
        assertEquals(500f, swipe.endX, 0.01f)
        assertEquals(1200f - precisionFlickDistance(20 to 50, 16 to 70, 16 to 80), swipe.endY, 0.001f)
        assertEquals(previewY, swipe.endY, 0f)
        assertTrue("Expected strong negative Y fling velocity, got ${swipe.vy}", swipe.vy < -500f)
        assertEquals(1, host.touchRingReleaseCount)
        assertFalse(engine.isCustomSwipeArmed)
        assertEquals(0, host.longPressAtCursorCount)
    }

    @Test
    fun stage2DragLockHoldThenMoveThenTapCommitsDrop() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = FakeTouchpadGestureHost().apply {
            longPressMs = 500
            padDragLockGestureEnabled = true
            padDragLockExtraHoldMs = 400
        }
        val engine = host.engine(scheduler, clock)

        // Touch 1: hold past stage 1 (500ms) + stage 2 (400ms) -> activates drag lock
        downInsidePad(engine, clock, pointerId = 0, rawX = 300f, rawY = 1500f)
        scheduler.advanceBy(900L)

        assertTrue(host.dragging)
        assertEquals(listOf(false), host.dragStartCalls)
        assertTrue(engine.isDragLockTriggeredByPadHold)
        assertFalse(engine.isCustomSwipeArmed)
        assertEquals(1, host.touchRingReleaseCount)

        // Release Touch 1 without moving -> must NOT drop immediately (stays armed & refreshes drag timeout)
        clock.nowMs += 30L
        engine.onTouchUp(clock.nowNs)
        assertTrue(host.dragging)
        assertEquals(0, host.dragEndCount)
        assertEquals(1, host.dragRefreshTimeoutCount)

        // Touch 2: slide cursor to destination -> pauses timeout on down, appends trail, refreshes timeout on up
        clock.nowMs += 50L
        downInsidePad(engine, clock, pointerId = 1, rawX = 300f, rawY = 1500f)
        assertEquals(1, host.dragPauseTimeoutCount)
        assertEquals(0, scheduler.pendingCount())
        clock.nowMs += 16L
        engine.onTouchMove(1, 360f, 1540f, 260f, 240f, clock.nowNs)
        assertTrue(host.dragTrailPoints.isNotEmpty())
        clock.nowMs += 16L
        engine.onTouchUp(clock.nowNs)
        assertTrue(host.dragging)
        assertEquals(0, host.dragEndCount)
        assertEquals(2, host.dragRefreshTimeoutCount)

        // Touch 3: tap in place (not moved) -> commits drop (endDrag)
        clock.nowMs += 50L
        downInsidePad(engine, clock, pointerId = 2, rawX = 300f, rawY = 1500f)
        clock.nowMs += 30L
        engine.onTouchUp(clock.nowNs)
        assertFalse(host.dragging)
        assertEquals(1, host.dragEndCount)
        assertEquals(0, host.tapClickCount)
    }

    @Test
    fun passThroughScreenOffPanelRemovedAndInterruptResetAllTimersAndTrackers() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = FakeTouchpadGestureHost()
        val engine = host.engine(scheduler, clock)

        // 1. Pass-through cancels pending long press & UP cancels touch state cleanly
        downInsidePad(engine, clock, pointerId = 0)
        assertEquals(1, scheduler.pendingCount())
        host.isPassThroughActive = true
        engine.onPassThroughEntered()
        assertEquals(0, scheduler.pendingCount())
        assertTrue(engine.isFingerDown)
        // Moves during pass-through are ignored
        clock.nowMs += 16L
        engine.onTouchMove(0, 350f, 1550f, 250f, 250f, clock.nowNs)
        assertEquals(0, host.cursorMovedCount)
        // UP during pass-through cancels touch state and flushes
        engine.onTouchUp(clock.nowNs)
        assertFalse(engine.isFingerDown)
        assertEquals(1, host.padPressReleaseCount)
        assertEquals(1, host.cursorTouchUpCount)
        assertEquals(1, host.flushCancelledTapsCount)
        assertEquals(1, host.flushPendingBoundsRebuildCount)
        host.isPassThroughActive = false

        // 2. Screen off while finger down during active drag refreshes drag timeout & clears timers
        host.dragging = true
        downInsidePad(engine, clock, pointerId = 1)
        assertTrue(engine.isFingerDown)
        engine.onScreenOff()
        assertFalse(engine.isFingerDown)
        assertEquals(TouchpadGestureEngine.INVALID_POINTER_ID, engine.activePointerId)
        assertEquals(0, scheduler.pendingCount())
        assertEquals(1, host.dragRefreshTimeoutCount)
        host.dragging = false

        // 3. Panel removed while custom swipe armed releases touch ring & clears state
        downInsidePad(engine, clock, pointerId = 2)
        scheduler.advanceBy(500L)
        assertTrue(engine.isCustomSwipeArmed)
        assertEquals(1, scheduler.pendingCount())
        engine.onPanelRemoved()
        assertEquals(1, host.resetFeedbackCount)
        assertFalse(engine.isFingerDown)
        assertFalse(engine.isCustomSwipeArmed)
        assertEquals(0, scheduler.pendingCount())
        assertEquals(1, host.touchRingReleaseCount)

        // 4. Interrupt clears all active state & timers
        downInsidePad(engine, clock, pointerId = 3)
        assertEquals(1, scheduler.pendingCount())
        engine.onInterrupt()
        assertEquals(2, host.resetFeedbackCount)
        assertFalse(engine.isFingerDown)
        assertFalse(engine.isTouchIgnored)
        assertEquals(TouchpadGestureEngine.INVALID_POINTER_ID, engine.activePointerId)
        assertEquals(0, scheduler.pendingCount())
    }

    @Test
    fun cancelTouchStateSchedulesTouchableRegionWhenPanelNotFullVisible() {
        val (engine, host, _) = newRig()
        host.isFullPanelVisible = false
        host.hasPendingTouchableRegion = true
        engine.cancelTouchState()
        assertEquals(0, host.flushTouchableRegionCount)
        assertEquals(1, host.scheduleTouchableRegionUpdateCount)
        assertEquals(1, host.cursorTouchUpCount)
        assertEquals(0, host.padPressReleaseCount)
    }

    @Test
    fun resetHelpersClearBallisticsAndEdgeHapticsWithoutCrash() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = FakeTouchpadGestureHost()
        val engine = host.engine(scheduler, clock)

        host.cursorX = 1079f
        host.cursorY = 1200f
        engine.syncEdgeHapticPosition(host.cursorX, host.cursorY)
        engine.resetBallistics()
        engine.resetEdgeHaptics()
        engine.resetPointerTrackers()
        assertFalse(engine.isFingerDown)
    }

    @Test
    fun cancelTouchStateClearsCustomSwipeArmedBeforeReleasingTouchRing() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        var armedAtRelease: Boolean? = null
        lateinit var engine: TouchpadGestureEngine
        val host = object : FakeTouchpadGestureHost() {
            override fun onTouchRingRelease() {
                super.onTouchRingRelease()
                armedAtRelease = engine.isCustomSwipeArmed
            }
        }
        engine = host.engine(scheduler, clock)

        downInsidePad(engine, clock, pointerId = 0)
        scheduler.advanceBy(500L)
        assertTrue(engine.isCustomSwipeArmed)

        engine.cancelTouchState()
        assertEquals(1, host.touchRingReleaseCount)
        assertEquals(false, armedAtRelease)
        assertFalse(engine.isCustomSwipeArmed)
    }

    @Test
    fun firstPixelIsImmediateAndClickRestoresExactDownCoordinatesAfterClipping() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = object : FakeTouchpadGestureHost() {
            override fun onTapClick() {
                assertEquals(1077.625f, cursorX, 0f)
                assertEquals(0.375f, cursorY, 0f)
                super.onTapClick()
            }
        }.apply {
            sensitivity = 1f
            cursorX = 1077.625f
            cursorY = 0.375f
        }
        val engine = host.engine(scheduler, clock)
        downInsidePad(engine, clock)
        scheduler.advanceBy(4L)
        engine.onTouchMove(0, 301f, 1500f, 201f, 200f, clock.nowNs)
        assertEquals(1078.625f, host.cursorX, 0f)
        scheduler.advanceBy(4L)
        engine.onTouchMove(0, 312f, 1488f, 212f, 188f, clock.nowNs)
        assertEquals(1079f, host.cursorX, 0f)
        assertEquals(0f, host.cursorY, 0f)
        assertFalse(engine.isMoved)
        assertEquals(0, host.edgeHapticTickCount)
        assertEquals(1, scheduler.pendingCount())
        engine.onPointerUp(0, clock.nowNs)
        engine.onTouchUp(clock.nowNs)
        assertEquals(1, host.tapClickCount)
        assertEquals(0, scheduler.pendingCount())
    }

    @Test
    fun deadzoneBreaksOutOnceAndCrossingTapSlopNeverReplaysThePreview() {
        for (deadzone in 0..6) {
            val clock = FakeClock()
            val scheduler = FakeScheduler(clock)
            val host = FakeTouchpadGestureHost().apply {
                sensitivity = 1f
                cursorStartDeadzoneDp = deadzone
            }
            val engine = host.engine(scheduler, clock)
            downInsidePad(engine, clock)
            for (px in 1..16) {
                scheduler.advanceBy(20L) // 25 dp/s, slow breakout only consumes the deadzone
                engine.onTouchMove(0, 300f + px, 1500f, 200f + px, 200f, clock.nowNs)
                assertEquals(540f + (px - 2 * deadzone).coerceAtLeast(0), host.cursorX, 0.001f)
                assertEquals(px > 12, engine.isMoved)
                assertEquals(if (px > 12) 0 else 1, scheduler.pendingCount())
            }
            assertEquals(1, host.cursorMovedPastSlopCount)
            engine.onTouchUp(clock.nowNs)
            assertEquals(0, host.tapClickCount)
            assertEquals(556f - 2 * deadzone, host.cursorX, 0.001f)
        }
    }

    @Test
    fun provisionalMotionRestoresFractionalAnchorsBeforeBothHoldStages() {
        for (deadzone in listOf(0, 3, 6)) {
            val clock = FakeClock()
            val scheduler = FakeScheduler(clock)
            val host = object : FakeTouchpadGestureHost() {
                override fun startDrag(armTimeout: Boolean) {
                    assertEquals(426.75f, cursorX, 0f)
                    assertEquals(701.25f, cursorY, 0f)
                    super.startDrag(armTimeout)
                }
            }.apply {
                cursorStartDeadzoneDp = deadzone
                cursorX = 426.75f
                cursorY = 701.25f
                pointerAccelEnabled = true
                pointerSmoothingDragOnly = false
            }
            val engine = host.engine(scheduler, clock)
            downInsidePad(engine, clock)
            scheduler.advanceBy(60L)
            engine.onTouchMove(0, 310f, 1493f, 210f, 193f, clock.nowNs)
            assertEquals(deadzone < 6, host.cursorX > 426.75f)
            scheduler.advanceBy(440L)
            assertEquals(426.75f, engine.swipeStartX, 0f)
            assertEquals(701.25f, engine.swipeStartY, 0f)
            assertEquals(engine.swipeStartX, host.cursorX, 0f)
            assertEquals(engine.swipeStartY, host.cursorY, 0f)
            engine.onTouchMove(0, 311f, 1494f, 211f, 194f, clock.nowNs)
            scheduler.advanceBy(400L)
            assertTrue(host.dragging)
            assertTrue(host.dragTrailPoints.isEmpty())
        }
    }

    @Test
    fun smoothingScopeCanChangeDuringPreviewAndCancellationRestoresAnchor() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = FakeTouchpadGestureHost().apply {
            sensitivity = 1f
            pointerSmoothingDragOnly = false
        }
        val engine = host.engine(scheduler, clock)
        downInsidePad(engine, clock)
        scheduler.advanceBy(4L)
        engine.onTouchMove(0, 301f, 1500f, 201f, 200f, clock.nowNs)
        val partial = host.cursorX
        assertTrue(partial in 540.2f..540.3f)
        host.pointerSmoothingDragOnly = true
        scheduler.advanceBy(4L)
        engine.onTouchMove(0, 302f, 1500f, 202f, 200f, clock.nowNs)
        assertEquals(partial + 1f, host.cursorX, 0f)
        host.pointerSmoothingDragOnly = false
        scheduler.advanceBy(20L)
        engine.onTouchMove(0, 302f, 1500f, 202f, 200f, clock.nowNs)
        assertEquals(partial + 1f, host.cursorX, 0f)
        engine.onTouchCancel()
        assertEquals(540f, host.cursorX, 0f)
        assertEquals(0, host.tapClickCount)
    }

    @Test
    fun smoothingAndSlowdownAreIndependentOfEachOtherAndOfNormalDeadzone() {
        fun drag(strength: Int, floor: Float): Float {
            val clock = FakeClock()
            val scheduler = FakeScheduler(clock)
            val host = FakeTouchpadGestureHost().apply {
                sensitivity = 1f
                cursorStartDeadzoneDp = 6
                pointerSmoothingMs = strength
                dragPrecisionFloor = floor
            }
            val engine = host.engine(scheduler, clock)
            downInsidePad(engine, clock)
            scheduler.advanceBy(504L)
            engine.onTouchMove(0, 304f, 1500f, 204f, 200f, clock.nowNs)
            assertTrue(engine.isMoved)
            assertEquals(0, scheduler.pendingCount())
            return host.cursorX - 540f
        }
        val light = drag(14, 1f)
        assertTrue(light in 1f..3f)
        assertTrue(drag(30, 1f) < light)
        assertEquals(4f, drag(0, 1f), 0f)
        val reduced = drag(0, 0.6f)
        assertTrue(reduced in 2.4f..2.6f)
        assertEquals(light * reduced / 4f, drag(14, 0.6f), 0.001f)
    }

    @Test
    fun suspensionAndPanelRemovalCannotLeaveAnUncommittedCorrection() {
        for (hook in 0..2) {
            val clock = FakeClock()
            val scheduler = FakeScheduler(clock)
            val host = FakeTouchpadGestureHost()
            val engine = host.engine(scheduler, clock)
            downInsidePad(engine, clock)
            scheduler.advanceBy(10L)
            engine.onTouchMove(0, 304f, 1500f, 204f, 200f, clock.nowNs)
            assertEquals(546f, host.cursorX, 0f)
            when (hook) {
                0 -> engine.onInterrupt()
                1 -> engine.onScreenOff()
                else -> engine.onPanelRemoved()
            }
            assertEquals(540f, host.cursorX, 0f)
            assertEquals(0, scheduler.pendingCount())
            assertEquals(0, host.tapClickCount)
        }
    }

    @Test
    fun disablingSmoothingAndDragSlowdownKeepsFastTailButRejectsPeel() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = FakeTouchpadGestureHost().apply {
            sensitivity = 1f
            pointerSmoothingMs = 0
            dragPrecisionFloor = 1f
        }
        val engine = host.engine(scheduler, clock)
        downInsidePad(engine, clock)
        scheduler.advanceBy(700L)
        engine.onTouchMove(0, 304f, 1500f, 204f, 200f, clock.nowNs)
        assertEquals(544f, host.cursorX, 0f)
        scheduler.advanceBy(8L)
        engine.onTouchUp(clock.nowNs, 310f, 1500f)
        assertEquals(544f, host.customSwipes.single().endX, 0f)
        assertEquals(0f, host.customSwipes.single().vx, 0f)

        downInsidePad(engine, clock)
        scheduler.advanceBy(520L)
        engine.onTouchMove(0, 330f, 1500f, 230f, 200f, clock.nowNs)
        scheduler.advanceBy(5L)
        engine.onTouchUp(clock.nowNs, 335f, 1500f)
        val flick = host.customSwipes.last()
        assertEquals(35f, flick.endX - flick.startX, 0f)
        assertTrue(flick.vx > 500f)
    }

    @Test
    fun guardWindowScalesContactRollAndZeroAllowsImmediateFineAdjustment() {
        for (guard in listOf(0, 10, 20, 40, 140, 200)) {
            val clock = FakeClock()
            val scheduler = FakeScheduler(clock)
            val host = FakeTouchpadGestureHost().apply {
                dragging = true
                sensitivity = 1f
                dragPrecisionFloor = 1f
                pointerSmoothingMs = 0
                dragLockDropGuardMs = guard
            }
            val engine = host.engine(scheduler, clock)
            downInsidePad(engine, clock)
            if (guard > 0) {
                val roll = minOf(60L, guard / 2L)
                scheduler.advanceBy(roll - 1L)
                engine.onTouchMove(0, 303f, 1500f, 203f, 200f, clock.nowNs)
                scheduler.advanceBy(guard - roll)
                engine.onTouchMove(0, 306f, 1500f, 206f, 200f, clock.nowNs)
                assertEquals(540f, host.cursorX, 0f)
                assertFalse(engine.isMoved)
                scheduler.advanceBy(1L)
            }
            val dx = if (guard == 0) 4f else 7f
            engine.onTouchMove(0, 300f + dx, 1500f, 200f + dx, 200f, clock.nowNs)
            assertEquals(544f, host.cursorX, 0f)
            assertTrue(engine.isMoved)
            engine.onTouchUp(clock.nowNs)
            assertTrue(host.dragging)
            downInsidePad(engine, clock)
            scheduler.advanceBy(5L)
            engine.onTouchMove(0, 302f, 1500f, 202f, 200f, clock.nowNs)
            engine.onTouchUp(clock.nowNs, 305f, 1500f)
            assertEquals(544f, host.cursorX, 0f)
            assertEquals(1, host.dragEndCount)
        }
    }

    @Test
    fun releaseCoordinatesCountOnlyForActivePointerAndOnlyOnce() {
        val clock = FakeClock()
        val host = FakeTouchpadGestureHost().apply { sensitivity = 1f }
        val engine = host.engine(FakeScheduler(clock), clock)
        val start = host.cursorX
        downInsidePad(engine, clock)
        engine.onTouchMove(0, 308f, 1500f, 208f, 200f, clock.nowNs)
        engine.onPointerUp(1, clock.nowNs, 800f, 900f)
        assertEquals(start + 8f, host.cursorX, 0.01f) // preview is still eligible for a tap
        assertFalse(engine.isMoved)
        engine.onPointerUp(0, clock.nowNs, 324f, 1500f)
        engine.onTouchUp(clock.nowNs, 800f, 900f)
        assertEquals(start + 24f, host.cursorX, 0.01f)
        assertEquals(0, host.tapClickCount)

        downInsidePad(engine, clock)
        engine.onTouchUp(clock.nowNs, 320f, 1500f)
        assertEquals(start + 44f, host.cursorX, 0.01f)
        assertEquals(0, host.tapClickCount)

        host.dragging = true
        host.padDragLockGestureEnabled = true
        downInsidePad(engine, clock)
        engine.onTouchUp(clock.nowNs, 320f, 1500f)
        assertTrue(host.dragging)
    }

    @Test
    fun releaseIncludesLastSwipeSegmentWithoutReanimatingPausedSwipe() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = FakeTouchpadGestureHost().apply { sensitivity = 1f }
        val engine = host.engine(scheduler, clock)
        downInsidePad(engine, clock)
        scheduler.advanceBy(host.longPressMs.toLong())
        clock.nowMs += 25L
        engine.onTouchUp(clock.nowNs, 340f, 1500f)
        val swipe = host.customSwipes.single()
        assertEquals(precisionFlickDistance(25 to 40), swipe.endX - swipe.startX, 0.001f)
        assertTrue(swipe.vx > 0f)

        downInsidePad(engine, clock)
        scheduler.advanceBy(host.longPressMs.toLong())
        clock.nowMs += 25L
        engine.onTouchMove(0, 340f, 1500f, 240f, 200f, clock.nowNs)
        clock.nowMs += 100L
        engine.onTouchUp(clock.nowNs, 340f, 1500f)
        assertEquals(0f, host.customSwipes.last().vx, 0f)
    }

    @Test
    fun chargeRollDoesNotMoveAnchorAndSlowStageOneMovementWinsOverStageTwo() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = FakeTouchpadGestureHost().apply { sensitivity = 1f }
        val engine = host.engine(scheduler, clock)
        downInsidePad(engine, clock)
        scheduler.advanceBy(470L)
        engine.onTouchMove(0, 310f, 1496f, 210f, 196f, clock.nowNs)
        assertEquals(550f, host.cursorX, 0f)
        assertEquals(1196f, host.cursorY, 0f)
        assertFalse(engine.isMoved)
        assertEquals(0, host.cursorEdgeMotionCount)
        assertEquals(1, host.padPressMoveCount)
        scheduler.advanceBy(30L)
        assertEquals(540f, engine.swipeStartX, 0f)
        assertEquals(1200f, engine.swipeStartY, 0f)
        scheduler.advanceBy(200L)
        engine.onTouchMove(0, 314f, 1496f, 214f, 196f, clock.nowNs)
        assertTrue(engine.isMoved)
        assertEquals(0, scheduler.pendingCount())
        scheduler.advanceBy(500L)
        assertTrue(engine.isCustomSwipeArmed)
        assertFalse(host.dragging)
        val preview = host.cursorX
        assertEquals(541, preview.roundToInt())
        engine.onTouchUp(clock.nowNs, 320f, 1496f)
        val swipe = host.customSwipes.single()
        assertEquals(preview, swipe.endX, 0f)
        assertEquals(1200f, swipe.endY, 0f)
        assertEquals(0f, swipe.vx, 0f)
        assertEquals(0, host.longPressAtCursorCount)
    }

    @Test
    fun stageTwoRebasesAgainAndDropTapRollCannotChangeEndpoint() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = FakeTouchpadGestureHost()
        val engine = host.engine(scheduler, clock)
        downInsidePad(engine, clock)
        engine.onTouchMove(0, 309f, 1500f, 209f, 200f, clock.nowNs)
        scheduler.advanceBy(600L)
        engine.onTouchMove(0, 310f, 1500f, 210f, 200f, clock.nowNs)
        scheduler.advanceBy(300L)
        assertTrue(engine.isDragLockTriggeredByPadHold)
        assertEquals(540f, host.cursorX, 0f)
        assertTrue(host.dragTrailPoints.isEmpty())
        scheduler.advanceBy(200L)
        engine.onTouchMove(0, 314f, 1500f, 214f, 200f, clock.nowNs)
        val end = host.cursorX
        assertEquals(542, end.roundToInt())
        assertEquals(end, host.dragTrailPoints.single().first, 0f)
        scheduler.advanceBy(12L)
        engine.onTouchUp(clock.nowNs, 319f, 1500f)
        assertTrue(host.dragging)
        downInsidePad(engine, clock)
        scheduler.advanceBy(48L)
        engine.onTouchMove(0, 309f, 1505f, 209f, 205f, clock.nowNs)
        scheduler.advanceBy(22L)
        engine.onTouchUp(clock.nowNs, 311f, 1505f)
        assertEquals(end, host.cursorX, 0f)
        assertEquals(1200f, host.cursorY, 0f)
        assertEquals(1, host.dragTrailPoints.size)
        assertEquals(1, host.dragEndCount)
        assertFalse(host.dragging)
    }

    @Test
    fun buttonLockSupportsFineRepositioningWithEitherTapPolicy() {
        for (tapToDrop in listOf(false, true)) {
            val clock = FakeClock()
            val scheduler = FakeScheduler(clock)
            val host = FakeTouchpadGestureHost().apply {
                dragging = true
                padDragLockGestureEnabled = tapToDrop
                touchRingEnabled = false
            }
            val engine = host.engine(scheduler, clock)
            downInsidePad(engine, clock)
            scheduler.advanceBy(if (tapToDrop) 180L else 75L)
            engine.onTouchMove(0, 300f, 1496f, 200f, 196f, clock.nowNs)
            val end = host.cursorY
            assertTrue(end in 1197f..1199f)
            scheduler.advanceBy(16L)
            engine.onPointerUp(0, clock.nowNs, 300f, 1491f)
            engine.onTouchUp(clock.nowNs, 900f, 2000f)
            assertEquals(end, host.cursorY, 0f)
            assertEquals(0, host.previewCount)
            assertTrue(host.dragging)
            assertEquals(1, host.dragRefreshTimeoutCount)
            downInsidePad(engine, clock)
            engine.onTouchUp(clock.nowNs)
            assertEquals(!tapToDrop, host.dragging)
        }
    }

    @Test
    fun bothDragModesKeepSteadyGainThroughReversalWithAndWithoutAcceleration() {
        for (locked in listOf(false, true)) {
            for (enabled in listOf(false, true)) {
                val clock = FakeClock()
                val scheduler = FakeScheduler(clock)
                val host = FakeTouchpadGestureHost().apply {
                    sensitivity = 1f
                    pointerAccelEnabled = enabled
                    dragging = locked
                    padDragLockGestureEnabled = false
                }
                val engine = host.engine(scheduler, clock)
                downInsidePad(engine, clock)
                if (!locked) scheduler.advanceBy(host.longPressMs.toLong())
                var rawX = 300f
                fun step(delta: Float): Float {
                    val before = host.cursorX
                    rawX += delta
                    scheduler.advanceBy(10L)
                    engine.onTouchMove(0, rawX, 1500f, 200f, 200f, clock.nowNs)
                    return host.cursorX - before
                }
                repeat(40) { step(4f) }
                val expected = 4f * dragPrecisionMultiplier(200f, enabled)
                assertEquals(expected, step(4f), 0.002f)
                repeat(10) { assertEquals(-expected, step(-4f), 0.002f) }
                engine.onTouchUp(clock.nowNs)
                if (locked) {
                    assertEquals(host.cursorX, host.dragTrailPoints.last().first, 0f)
                } else {
                    assertEquals(host.cursorX, host.customSwipes.single().endX, 0f)
                }
            }
        }
    }

    @Test
    fun slowReleaseRejectsPeelButFastReleaseKeepsAlignedTail() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = FakeTouchpadGestureHost().apply { sensitivity = 1f }
        val engine = host.engine(scheduler, clock)
        downInsidePad(engine, clock)
        scheduler.advanceBy(500L)
        scheduler.advanceBy(160L)
        engine.onTouchMove(0, 306f, 1500f, 206f, 200f, clock.nowNs)
        scheduler.advanceBy(16L)
        engine.onTouchMove(0, 307f, 1500f, 207f, 200f, clock.nowNs)
        val x = host.cursorX
        scheduler.advanceBy(8L)
        engine.onTouchUp(clock.nowNs, 313f, 1500f)
        assertEquals(x, host.customSwipes.single().endX, 0f)
        assertTrue(host.customSwipes.single().vx < 100f)

        downInsidePad(engine, clock)
        scheduler.advanceBy(520L)
        engine.onTouchMove(0, 330f, 1500f, 230f, 200f, clock.nowNs)
        val preview = host.cursorX
        scheduler.advanceBy(5L)
        engine.onTouchUp(clock.nowNs, 335f, 1500f)
        val flick = host.customSwipes.last()
        assertEquals(precisionFlickDistance(20 to 30, 5 to 5), flick.endX - flick.startX, 0.001f)
        assertTrue(flick.endX > preview)
        assertTrue(flick.vx > 500f)
    }

    @Test
    fun slowBreakoutAvoidsSlopJumpAndCancelDiscardsResiduals() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = FakeTouchpadGestureHost().apply {
            sensitivity = 1f
            cursorStartDeadzoneDp = 6
            pointerSmoothingDragOnly = false
            pointerSmoothingMs = 30
        }
        val engine = host.engine(scheduler, clock)
        downInsidePad(engine, clock)
        scheduler.advanceBy(300L)
        engine.onTouchMove(0, 313f, 1500f, 213f, 200f, clock.nowNs)
        assertEquals(541f, host.cursorX, 0.01f)
        scheduler.advanceBy(4L)
        engine.onTouchMove(0, 314f, 1500f, 214f, 200f, clock.nowNs)
        engine.onTouchCancel()
        val x = host.cursorX
        downInsidePad(engine, clock)
        scheduler.advanceBy(10L)
        engine.onTouchMove(0, Float.NaN, 1500f, 200f, 200f, clock.nowNs)
        engine.onTouchMove(0, 340f, 1500f, 240f, 200f, clock.nowNs)
        assertEquals(x + 40f, host.cursorX, 0.001f)
        engine.onTouchUp(clock.nowNs)
        assertEquals(0, host.tapClickCount)
    }

    @Test
    fun highSensitivityCannotTurnShortFingerTravelIntoFling() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = FakeTouchpadGestureHost().apply { sensitivity = 4f }
        val engine = host.engine(scheduler, clock)
        downInsidePad(engine, clock)
        scheduler.advanceBy(520L)
        engine.onTouchMove(0, 312f, 1500f, 212f, 200f, clock.nowNs)
        val preview = host.cursorX
        scheduler.advanceBy(6L)
        engine.onTouchUp(clock.nowNs, 317f, 1500f)
        val swipe = host.customSwipes.single()
        assertEquals(preview, swipe.endX, 0f)
        assertTrue(swipe.endX - swipe.startX > 20f)
        assertEquals(0f, swipe.vx, 0f)
    }

    @Test
    fun restingAfterInitialDropRollDoesNotReplayTheRoll() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = FakeTouchpadGestureHost().apply { dragging = true }
        val engine = host.engine(scheduler, clock)
        downInsidePad(engine, clock)
        scheduler.advanceBy(40L)
        engine.onTouchMove(0, 310f, 1500f, 210f, 200f, clock.nowNs)
        scheduler.advanceBy(160L)
        engine.onTouchMove(0, 311f, 1501f, 211f, 201f, clock.nowNs)
        engine.onTouchUp(clock.nowNs)
        assertEquals(1, host.dragEndCount)
        assertEquals(0, host.cursorMovedCount)
        assertTrue(host.dragTrailPoints.isEmpty())
    }

    @Test
    fun canceledActivePointerUpAbortsWithoutClickOrSwipeAndIgnoresRemainingPointers() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = FakeTouchpadGestureHost().apply { sensitivity = 1f }
        val engine = host.engine(scheduler, clock)

        // 1. Secondary pointer canceled while primary stays down -> ignored, primary still clicks normally
        downInsidePad(engine, clock, pointerId = 0)
        engine.onPointerUp(pointerId = 1, eventTimeNs = clock.nowNs, canceled = true)
        assertTrue(engine.isFingerDown)
        assertEquals(1, scheduler.pendingCount())
        engine.onTouchUp(clock.nowNs)
        assertEquals(1, host.tapClickCount)

        // 2. Active pointer canceled (API 33+ FLAG_CANCELED) -> cancels timers & click, ignores subsequent secondary UP
        downInsidePad(engine, clock, pointerId = 0)
        scheduler.advanceBy(10L)
        engine.onTouchMove(0, 304f, 1500f, 204f, 200f, clock.nowNs)
        assertEquals(544f, host.cursorX, 0f)
        engine.onPointerUp(pointerId = 0, eventTimeNs = clock.nowNs, rawX = 304f, rawY = 1500f, canceled = true)
        assertFalse(engine.isFingerDown)
        assertTrue(engine.isTouchIgnored)
        assertEquals(0, scheduler.pendingCount())
        assertEquals("Canceled pointer-up must roll back tentative motion", 540f, host.cursorX, 0f)
        assertEquals("Canceled pointer-up must NOT commit a click", 1, host.tapClickCount)

        // Secondary pointer finally lifts -> must NOT commit a click either
        engine.onTouchUp(clock.nowNs, 304f, 1500f)
        assertFalse(engine.isTouchIgnored)
        assertEquals(1, host.tapClickCount)

        // 3. Active pointer canceled after custom swipe armed -> cancels swipe without dispatching
        downInsidePad(engine, clock, pointerId = 0)
        scheduler.advanceBy(host.longPressMs.toLong())
        assertTrue(engine.isCustomSwipeArmed)
        engine.onTouchMove(0, 350f, 1500f, 250f, 200f, clock.nowNs)
        engine.onPointerUp(pointerId = 0, eventTimeNs = clock.nowNs, rawX = 350f, rawY = 1500f, canceled = true)
        engine.onTouchUp(clock.nowNs)
        assertTrue("Canceled active pointer-up must NOT dispatch custom swipe", host.customSwipes.isEmpty())
        assertFalse(engine.isCustomSwipeArmed)

        // 4. Active pointer canceled WHILE pass-through is armed -> must still cancel before pass-through aborts!
        downInsidePad(engine, clock, pointerId = 0)
        host.isPassThroughActive = true
        engine.onPassThroughEntered()
        assertTrue(engine.isFingerDown)
        engine.onPointerUp(pointerId = 0, eventTimeNs = clock.nowNs, rawX = 300f, rawY = 1500f, canceled = true)
        assertFalse("Canceled pointer-up during pass-through must clear active finger", engine.isFingerDown)
        assertTrue(engine.isTouchIgnored)
        // Pass-through fails/aborts before injecting, then secondary finger lifts -> must NOT click!
        host.isPassThroughActive = false
        engine.onTouchUp(clock.nowNs, 300f, 1500f)
        assertFalse(engine.isTouchIgnored)
        assertEquals("Secondary finger UP after pass-through cancel must NOT click", 1, host.tapClickCount)
    }

    @Test
    fun touchCancelDuringPassThroughDragAndUpWithoutDownFlushCleanly() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = FakeTouchpadGestureHost().apply {
            dragging = true
            hasPendingTouchableRegion = true
        }
        val engine = host.engine(scheduler, clock)

        // 1. onTouchCancel while pass-through is active cancels state and flushes
        downInsidePad(engine, clock, pointerId = 0)
        host.isPassThroughActive = true
        engine.onTouchCancel()
        assertFalse(engine.isFingerDown)
        assertTrue(host.flushCancelledTapsCount >= 1)
        assertTrue(host.flushPendingBoundsRebuildCount >= 1)
        assertTrue(host.dragRefreshTimeoutCount >= 1)
        host.isPassThroughActive = false

        // 2. onPanelRemoved while finger down during active drag refreshes drag timeout
        downInsidePad(engine, clock, pointerId = 1)
        val beforeRefresh = host.dragRefreshTimeoutCount
        engine.onPanelRemoved()
        assertEquals(beforeRefresh + 1, host.dragRefreshTimeoutCount)

        // 3. Orphan onTouchUp when !wasDown still refreshes drag timeout and flushes pending regions/taps
        val beforeFlush = host.flushTouchableRegionCount
        engine.onTouchUp(clock.nowNs)
        assertEquals(beforeRefresh + 2, host.dragRefreshTimeoutCount)
        assertEquals(beforeFlush + 1, host.flushTouchableRegionCount)
    }

    @Test
    fun tremorStabilizationProtectsRestingTapsDebouncesBouncesAndCapsAcceleration() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = FakeTouchpadGestureHost().apply {
            density = 2f
            sensitivity = 1.5f
            pointerAccelEnabled = true
            pointerAccelMaxMul = 2.0f
            tremorEnabled = true
            tremorStrengthPercent = 80
        }
        val engine = host.engine(scheduler, clock)

        // 1. Resting 5.5 Hz +/- 7dp shake (> 6dp raw tap slop) should NOT cancel a tap
        val startX = host.cursorX
        val startY = host.cursorY
        var tNs = clock.nowNs
        downInsidePad(engine, clock, rawX = 300f, rawY = 1500f)
        val stepNs = 8_333_333L
        for (i in 1..48) {
            tNs += stepNs
            val shakePx = (7f * sin(2.0 * PI * 5.5 * (i / 120.0)).toFloat()) * host.density
            engine.onTouchMove(0, 300f + shakePx, 1500f, 200f + shakePx, 200f, tNs)
        }
        engine.onTouchUp(tNs + stepNs, 300f, 1500f)
        assertEquals("Resting tremor should still register a clean tap click", 1, host.tapClickCount)
        assertEquals("Tap anchor must stay at original cursor X", startX, host.cursorX, 0.5f)
        assertEquals("Tap anchor must stay at original cursor Y", startY, host.cursorY, 0.5f)

        // 2. Accidental micro-bounce 25ms later at the same spot is ignored
        val bounceNs = tNs + stepNs + 25_000_000L
        engine.onTouchDown(0, 301f, 1501f, 201f, 201f, 400f, 400f, true, bounceNs)
        assertTrue("Rapid close re-contact should be rejected as tremor touch bounce", engine.isTouchIgnored)
        engine.onTouchUp(bounceNs + 10_000_000L, 301f, 1501f)
        assertEquals("Ignored bounce must not double-click", 1, host.tapClickCount)

        // 3. Deliberate move + tremor after bounce window passes clean velocity & tremor confidence to target predictor
        val sweepStartNs = bounceNs + 200_000_000L
        clock.nowMs = sweepStartNs / 1_000_000L
        engine.resetTremorFilter()
        engine.onTouchDown(0, 260f, 1500f, 160f, 200f, 400f, 400f, true, sweepStartNs)
        var curNs = sweepStartNs
        for (i in 1..90) {
            curNs += stepNs
            val t = i / 120.0
            val rawX = 260f + (90f * t.toFloat() + 5f * sin(2.0 * PI * 5.5 * t).toFloat()) * host.density
            engine.onTouchMove(0, rawX, 1500f, rawX - 100f, 200f, curNs)
        }
        assertTrue("Deliberate sweep under tremor must commit movement", engine.isMoved)
        assertTrue("Host adjustCursorStep must receive positive filtered screen velocity", host.lastMotion.vxDpPerSec > 10f)
        assertTrue("Host adjustCursorStep must receive active tremorConfidence", host.lastMotion.tremorConfidence > 0.1f)
        assertTrue("Host adjustCursorStep must receive realistic dtSec", host.lastMotion.dtSec in 0.005f..0.02f)
        engine.onTouchUp(curNs + stepNs, 440f, 1500f)
        assertEquals("Move-only lift must not click", 1, host.tapClickCount)
    }

    @Test
    fun bidirectionalCouplingBetweenTremorAndTargetPredictorKeepsCursorSteadyInsideSmallTarget() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val density = 2f
        val snapshot = TargetRectSnapshot().apply {
            beginBuild()
            // 32x32dp small clickable button centered at (620, 1200) -> [588..652, 1168..1232]
            addRect(588f, 1168f, 652f, 1232f, density, 1080f * 2400f)
            finishBuild()
        }
        val predictor = TargetIntentPredictor()
        val stepResult = TargetStepResult()
        val host = FakeTouchpadGestureHost().apply {
            this.density = density
            sensitivity = 1.0f
            cursorX = 620f
            cursorY = 1200f
            tremorEnabled = true
            tremorStrengthPercent = 80
        }
        host.adjustHandler = { dx, dy, direct, motion ->
            if (direct) {
                null
            } else {
                predictor.step(
                    host.cursorX, host.cursorY, dx, dy, motion.vxDpPerSec, motion.vyDpPerSec,
                    motion.dtSec, density, snapshot, motion.tremorConfidence, stepResult,
                )
                host.targetLockBoost = predictor.terminalLockBoost
                stepResult.dx to stepResult.dy
            }
        }
        val engine = host.engine(scheduler, clock)

        // Start inside small target and tremble at 5.5 Hz with +/- 8dp amplitude, then finish with lift-off jerk
        val startNs = clock.nowNs
        engine.onTouchDown(0, 300f, 1500f, 200f, 200f, 400f, 400f, true, startNs)
        var tNs = startNs
        val stepNs = 8_333_333L
        var maxDeviationFromCenter = 0f
        for (i in 1..120) {
            tNs += stepNs
            val shakePx = (8f * sin(2.0 * PI * 5.5 * (i / 120.0)).toFloat()) * density
            engine.onTouchMove(0, 300f + shakePx, 1500f, 200f + shakePx, 200f, tNs)
            maxDeviationFromCenter = maxOf(maxDeviationFromCenter, kotlin.math.abs(host.cursorX - 620f))
        }
        assertTrue(
            "Coupled tremor + target lock must keep cursor safely inside 32dp target (+/- 32px), maxDev=$maxDeviationFromCenter",
            maxDeviationFromCenter < 24f,
        )
        engine.onTouchUp(tNs + stepNs, 300f, 1500f)
    }

    @Test
    fun coupledTremorAndPredictorReleaseCleanlyOnIntentionalExitAndZeroInputStop() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val density = 2f
        val snapshot = buildSnapTargetSnapshot(listOf(SnapRect(588, 1168, 652, 1232)), density, 1080, 2400)
        val snap = MutableSnapAssistState(predictIntent = true)
        snap.beginTouch()
        val host = FakeTouchpadGestureHost().apply {
            this.density = density
            sensitivity = 1.0f
            cursorX = 620f
            cursorY = 1200f
            tremorEnabled = true
            tremorStrengthPercent = 80
        }
        host.adjustHandler = { dx, dy, direct, motion ->
            if (direct) {
                null
            } else {
                val adjusted = snap.adjustMotion(
                    host.cursorX, host.cursorY, dx, dy, motion, density, snapshot, AssistSnapConfig.DEFAULT,
                )
                host.targetLockBoost = snap.targetLockBoost
                adjusted
            }
        }
        val engine = host.engine(scheduler, clock)

        val startNs = clock.nowNs
        engine.onTouchDown(0, 300f, 1500f, 200f, 200f, 400f, 400f, true, startNs)
        var tNs = startNs
        val stepNs = 8_333_333L
        var lastRawX = 300f
        for (i in 1..80) {
            tNs += stepNs
            lastRawX = 300f + (6f * sin(2.0 * PI * 5.5 * (i / 120.0)).toFloat()) * density
            engine.onTouchMove(0, lastRawX, 1500f, lastRawX - 100f, 200f, tNs)
        }
        assertTrue("Precondition: lock boost active during tremor inside button", host.targetLockBoost > 0.1f)

        // Hold completely still for 10 frames: cursor must not drift or ring
        val cursorAtStop = host.cursorX
        for (i in 1..10) {
            tNs += stepNs
            engine.onTouchMove(0, lastRawX, 1500f, lastRawX - 100f, 200f, tNs)
            assertEquals("Zero-input hold must not drift on frame $i", cursorAtStop, host.cursorX, 0.0001f)
        }
        assertEquals("Stop must clear stale terminal lock boost", 0f, host.targetLockBoost, 0.0001f)

        // Deliberate straight rightward exit at 180 dp/s must leave button cleanly and not roll back on lift
        val exitStepPx = 180f * (1f / 120f) * density
        for (i in 1..45) {
            tNs += stepNs
            lastRawX += exitStepPx
            engine.onTouchMove(0, lastRawX, 1500f, lastRawX - 100f, 200f, tNs)
        }
        assertTrue("Deliberate exit must clear right edge (652px), got ${host.cursorX}", host.cursorX > 652f)
        assertTrue("Terminal lock boost must release after exit, got ${host.targetLockBoost}", host.targetLockBoost < 0.05f)
        val cursorBeforeUp = host.cursorX
        engine.onTouchUp(tNs + stepNs, lastRawX, 1500f)
        assertEquals("Release anchor must not roll back intentional exit", cursorBeforeUp, host.cursorX, 0.0001f)
    }

    @Test
    fun cursorTouchUpAllowsReleaseSnapOnlyForCommittedMovesNotTapsOrCancels() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = FakeTouchpadGestureHost().apply {
            cursorStartDeadzoneDp = 0
        }
        val engine = host.engine(scheduler, clock)

        // 1. Sub-slop tap (with slight tentative finger roll < 6dp) must NOT allow release snap.
        downInsidePad(engine, clock, pointerId = 0)
        scheduler.advanceBy(16L)
        engine.onTouchMove(0, 306f, 1500f, 206f, 200f, clock.nowNs)
        scheduler.advanceBy(16L)
        engine.onTouchUp(clock.nowNs, 306f, 1500f)
        assertEquals(1, host.tapClickCount)
        assertEquals(false, host.lastAllowReleaseSnap)

        // 2. Normal cursor move past tap slop MUST allow release snap.
        downInsidePad(engine, clock, pointerId = 0)
        scheduler.advanceBy(16L)
        engine.onTouchMove(0, 330f, 1500f, 230f, 200f, clock.nowNs)
        scheduler.advanceBy(16L)
        engine.onTouchUp(clock.nowNs, 330f, 1500f)
        assertEquals(1, host.tapClickCount)
        assertEquals(true, host.lastAllowReleaseSnap)

        // 3. Cancelled touch after moving must NOT allow release snap.
        downInsidePad(engine, clock, pointerId = 0)
        scheduler.advanceBy(16L)
        engine.onTouchMove(0, 330f, 1500f, 230f, 200f, clock.nowNs)
        scheduler.advanceBy(16L)
        engine.onTouchCancel()
        assertEquals(false, host.lastAllowReleaseSnap)
    }
}
