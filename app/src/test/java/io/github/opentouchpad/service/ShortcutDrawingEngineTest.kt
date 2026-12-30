package io.github.opentouchpad.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShortcutDrawingEngineTest {

    private class FakeMotionEvent(
        override val action: ShortcutTouchAction,
        override val actionIndex: Int = 0,
        val pointers: List<Pointer> = emptyList(),
        override val isPointerUpCanceled: Boolean = false,
        val history: List<List<Pair<Float, Float>>> = emptyList(),
    ) : ShortcutMotionEvent {
        data class Pointer(val id: Int, val x: Float, val y: Float)

        override val pointerCount: Int get() = pointers.size
        override val historySize: Int get() = history.size

        override fun pointerIdAt(pointerIndex: Int): Int = pointers[pointerIndex].id
        override fun findPointerIndex(pointerId: Int): Int = pointers.indexOfFirst { it.id == pointerId }
        override fun xAt(pointerIndex: Int): Float = pointers[pointerIndex].x
        override fun yAt(pointerIndex: Int): Float = pointers[pointerIndex].y
        override fun historicalXAt(pointerIndex: Int, historyPos: Int): Float = history[historyPos][pointerIndex].first
        override fun historicalYAt(pointerIndex: Int, historyPos: Int): Float = history[historyPos][pointerIndex].second
    }

    private class FakeHost : ShortcutDrawingHost {
        override var isGesturesEnabled: Boolean = true
        override var canDrawNow: Boolean = true
        override var isTwoFingerEntryEnabled: Boolean = true
        override var isPadFingerDown: Boolean = true
        override var padActivePointerId: Int = 10
        override var pickSlopPx: Float = 6f
        override var minStrokePx: Float = 16f

        var templatesAvailable: Boolean = true
        var matchResult: Any? = null
        var lastMatchedPoints: List<Pair<Float, Float>> = emptyList()
        var throwOnHasTemplates: RuntimeException? = null
        var throwOnMatch: RuntimeException? = null
        var onMatchCallback: (() -> Unit)? = null
        var onExecuteCallback: ((Any) -> Unit)? = null

        val events = mutableListOf<String>()
        val trailBegins = mutableListOf<Pair<Float, Float>>()
        val trailAppends = mutableListOf<Pair<Float, Float>>()
        val feedbacks = mutableListOf<ShortcutFeedback>()
        val executed = mutableListOf<Any>()
        var armedStates = mutableListOf<Boolean>()
        var cancelPadCount = 0
        var clearOverlayCount = 0
        var hapticLatchCount = 0
        var hapticRejectCount = 0
        var flushBoundsCount = 0

        override fun hasTemplates(): Boolean {
            events += "hasTemplates"
            throwOnHasTemplates?.let { throw it }
            return templatesAvailable
        }

        override fun matchShortcut(points: List<Pair<Float, Float>>): Any? {
            events += "matchShortcut"
            lastMatchedPoints = points.toList()
            onMatchCallback?.invoke()
            throwOnMatch?.let { throw it }
            return matchResult
        }

        override fun executeShortcut(matched: Any) {
            events += "executeShortcut"
            executed += matched
            onExecuteCallback?.invoke(matched)
        }

        override fun cancelPadTouchState() {
            events += "cancelPadTouchState"
            cancelPadCount++
        }

        override fun setShortcutArmed(armed: Boolean) {
            events += "setShortcutArmed:$armed"
            armedStates += armed
        }

        override fun beginShortcutTrail(x: Float, y: Float) {
            trailBegins += x to y
        }

        override fun appendShortcutTrail(x: Float, y: Float) {
            trailAppends += x to y
        }

        override fun clearShortcutOverlay() {
            events += "clearShortcutOverlay"
            clearOverlayCount++
        }

        override fun hapticLatch() {
            events += "hapticLatch"
            hapticLatchCount++
        }

        override fun hapticReject() {
            events += "hapticReject"
            hapticRejectCount++
        }

        override fun showFeedback(feedback: ShortcutFeedback) {
            events += "feedback:$feedback"
            feedbacks += feedback
        }

        override fun flushPendingBoundsRebuild() {
            events += "flushPendingBoundsRebuild"
            flushBoundsCount++
        }
    }

    private fun twoFingerDownEvent(
        p1: FakeMotionEvent.Pointer = FakeMotionEvent.Pointer(10, 100f, 100f),
        p2: FakeMotionEvent.Pointer = FakeMotionEvent.Pointer(20, 200f, 100f),
        actionIndex: Int = 1,
    ) = FakeMotionEvent(
        action = ShortcutTouchAction.POINTER_DOWN,
        actionIndex = actionIndex,
        pointers = listOf(p1, p2),
    )

    @Test
    fun armRejectsWhenGesturesDisabledOrCannotDraw() {
        val host = FakeHost().apply { isGesturesEnabled = false }
        val engine = ShortcutDrawingEngine(host)

        assertFalse(engine.arm())
        assertFalse(engine.isDrawing)
        assertEquals(listOf(ShortcutFeedback.GESTURES_DISABLED), host.feedbacks)

        host.isGesturesEnabled = true
        host.canDrawNow = false
        assertFalse(engine.arm())
        assertFalse(engine.isDrawing)
        assertEquals(0, host.cancelPadCount)

        host.canDrawNow = true
        assertTrue(engine.arm())
        assertTrue(engine.isDrawing)
        assertFalse(engine.isStrokeActive)
        assertEquals(1, host.cancelPadCount)
        assertEquals(listOf(true), host.armedStates)
        assertEquals(ShortcutFeedback.DRAW_PROMPT, host.feedbacks.last())
    }

    @Test
    fun canDrawTurningFalseMidStrokeResetsAndReturnsFalse() {
        val host = FakeHost()
        val engine = ShortcutDrawingEngine(host)
        assertTrue(engine.onTouch(twoFingerDownEvent()))
        assertTrue(engine.isDrawing)
        assertTrue(engine.isStrokeActive)

        host.canDrawNow = false
        val move = FakeMotionEvent(
            action = ShortcutTouchAction.MOVE,
            pointers = listOf(
                FakeMotionEvent.Pointer(10, 120f, 100f),
                FakeMotionEvent.Pointer(20, 200f, 100f),
            ),
        )
        assertFalse(engine.onTouch(move))
        assertFalse(engine.isDrawing)
        assertFalse(engine.isStrokeActive)
        assertEquals(0, engine.pointCount)
        assertEquals(1, host.clearOverlayCount)
    }

    @Test
    fun canceledPointerUpWithMultiPointerConsumesEntireStreamUntilUpOrCancelOrDown() {
        val host = FakeHost()
        val engine = ShortcutDrawingEngine(host)
        assertTrue(engine.onTouch(twoFingerDownEvent()))

        // FLAG_CANCELED on two-finger POINTER_UP while still disambiguating
        val canceledPointerUp = FakeMotionEvent(
            action = ShortcutTouchAction.POINTER_UP,
            actionIndex = 1,
            pointers = listOf(
                FakeMotionEvent.Pointer(10, 100f, 100f),
                FakeMotionEvent.Pointer(20, 200f, 100f),
            ),
            isPointerUpCanceled = true,
        )
        assertTrue(engine.onTouch(canceledPointerUp))
        assertFalse(engine.isDrawing)
        assertTrue(engine.isConsumingCanceledStream)
        assertTrue(engine.isStrokeActive)
        assertEquals(0, host.flushBoundsCount)

        // Intermediate MOVE events are swallowed
        assertTrue(
            engine.onTouch(
                FakeMotionEvent(
                    action = ShortcutTouchAction.MOVE,
                    pointers = listOf(FakeMotionEvent.Pointer(10, 150f, 150f)),
                ),
            ),
        )
        assertTrue(engine.isConsumingCanceledStream)

        // Final UP releases canceled stream and flushes pending bounds rebuild
        assertTrue(
            engine.onTouch(
                FakeMotionEvent(
                    action = ShortcutTouchAction.UP,
                    pointers = listOf(FakeMotionEvent.Pointer(10, 150f, 150f)),
                ),
            ),
        )
        assertFalse(engine.isConsumingCanceledStream)
        assertFalse(engine.isStrokeActive)
        assertEquals(1, host.flushBoundsCount)

        // Also verify ACTION_DOWN clears canceled stream and falls through cleanly
        assertTrue(engine.onTouch(twoFingerDownEvent()))
        assertTrue(engine.onTouch(canceledPointerUp))
        assertTrue(engine.isConsumingCanceledStream)
        assertFalse(
            engine.onTouch(
                FakeMotionEvent(
                    action = ShortcutTouchAction.DOWN,
                    pointers = listOf(FakeMotionEvent.Pointer(30, 50f, 50f)),
                ),
            ),
        )
        assertFalse(engine.isConsumingCanceledStream)

        // Also verify ACTION_CANCEL releases canceled stream and flushes
        assertTrue(engine.onTouch(twoFingerDownEvent()))
        assertTrue(engine.onTouch(canceledPointerUp))
        assertTrue(engine.onTouch(FakeMotionEvent(action = ShortcutTouchAction.CANCEL)))
        assertFalse(engine.isConsumingCanceledStream)
        assertEquals(2, host.flushBoundsCount)
    }

    @Test
    fun canceledPointerUpWithSinglePointerFlushesImmediatelyWithoutConsuming() {
        val host = FakeHost()
        val engine = ShortcutDrawingEngine(host)
        assertTrue(engine.onTouch(twoFingerDownEvent()))

        val canceledSingle = FakeMotionEvent(
            action = ShortcutTouchAction.POINTER_UP,
            actionIndex = 0,
            pointers = listOf(FakeMotionEvent.Pointer(10, 100f, 100f)),
            isPointerUpCanceled = true,
        )
        assertTrue(engine.onTouch(canceledSingle))
        assertFalse(engine.isDrawing)
        assertFalse(engine.isConsumingCanceledStream)
        assertEquals(1, host.flushBoundsCount)
    }

    @Test
    fun canceledPointerUpWhileTrackingActiveOrEntryPointerConsumesStream() {
        val host = FakeHost()
        val engine = ShortcutDrawingEngine(host)
        assertTrue(engine.onTouch(twoFingerDownEvent()))

        // Move second finger beyond slop to lock active pointer = 20
        assertTrue(
            engine.onTouch(
                FakeMotionEvent(
                    action = ShortcutTouchAction.MOVE,
                    pointers = listOf(
                        FakeMotionEvent.Pointer(10, 100f, 100f),
                        FakeMotionEvent.Pointer(20, 220f, 100f),
                    ),
                ),
            ),
        )
        assertEquals(20, engine.activePointerId)

        // Canceled lift of the other entry pointer (10) still aborts & consumes stream
        assertTrue(
            engine.onTouch(
                FakeMotionEvent(
                    action = ShortcutTouchAction.POINTER_UP,
                    actionIndex = 0,
                    pointers = listOf(
                        FakeMotionEvent.Pointer(10, 100f, 100f),
                        FakeMotionEvent.Pointer(20, 220f, 100f),
                    ),
                    isPointerUpCanceled = true,
                ),
            ),
        )
        assertFalse(engine.isDrawing)
        assertTrue(engine.isConsumingCanceledStream)
    }

    @Test
    fun invalidPointerIndicesAndNonFiniteCoordsAreIgnoredSafely() {
        val host = FakeHost()
        val engine = ShortcutDrawingEngine(host)

        // Entry rejects out-of-range actionIndex
        assertFalse(engine.onTouch(twoFingerDownEvent(actionIndex = 5)))
        assertFalse(engine.isDrawing)

        // Entry rejects when padActivePointerId is missing from event
        host.padActivePointerId = 99
        assertFalse(engine.onTouch(twoFingerDownEvent()))
        assertFalse(engine.isDrawing)

        // Armed single-finger DOWN ignores non-finite start point
        host.padActivePointerId = 10
        assertTrue(engine.arm())
        assertTrue(
            engine.onTouch(
                FakeMotionEvent(
                    action = ShortcutTouchAction.DOWN,
                    pointers = listOf(FakeMotionEvent.Pointer(1, Float.NaN, 10f)),
                ),
            ),
        )
        assertEquals(0, engine.pointCount)
        assertTrue(host.trailBegins.isEmpty())

        // MOVE appends finite historical + current and drops NaN / Infinity
        assertTrue(
            engine.onTouch(
                FakeMotionEvent(
                    action = ShortcutTouchAction.MOVE,
                    pointers = listOf(FakeMotionEvent.Pointer(1, 50f, 50f)),
                    history = listOf(
                        listOf(Float.POSITIVE_INFINITY to 20f),
                        listOf(30f to 30f),
                        listOf(40f to Float.NaN),
                    ),
                ),
            ),
        )
        assertEquals(2, engine.pointCount)
        assertEquals(listOf(30f to 30f, 50f to 50f), host.trailAppends)

        // Missing active pointer index during MOVE is ignored without crashing
        assertTrue(
            engine.onTouch(
                FakeMotionEvent(
                    action = ShortcutTouchAction.MOVE,
                    pointers = listOf(FakeMotionEvent.Pointer(2, 80f, 80f)),
                ),
            ),
        )
        assertEquals(2, engine.pointCount)
    }

    @Test
    fun pointBufferIsCappedAtMaxPoints() {
        val host = FakeHost()
        val engine = ShortcutDrawingEngine(host)
        assertTrue(engine.arm())
        assertTrue(
            engine.onTouch(
                FakeMotionEvent(
                    action = ShortcutTouchAction.DOWN,
                    pointers = listOf(FakeMotionEvent.Pointer(1, 0f, 0f)),
                ),
            ),
        )

        val history = (1..2100).map { i -> listOf(i.toFloat() to 0f) }
        assertTrue(
            engine.onTouch(
                FakeMotionEvent(
                    action = ShortcutTouchAction.MOVE,
                    pointers = listOf(FakeMotionEvent.Pointer(1, 2101f, 0f)),
                    history = history,
                ),
            ),
        )
        assertEquals(ShortcutDrawingEngine.MAX_POINTS, engine.pointCount)
        assertEquals(ShortcutDrawingEngine.MAX_POINTS - 1, host.trailAppends.size)
    }

    @Test
    fun twoFingerDisambiguationPicksRemainingOnPointerUpAndRearmsOnShortStroke() {
        val host = FakeHost().apply { minStrokePx = 20f }
        val engine = ShortcutDrawingEngine(host)
        assertTrue(engine.onTouch(twoFingerDownEvent()))

        // Lift first finger (10) -> track remaining finger (20) starting at (200, 100)
        assertTrue(
            engine.onTouch(
                FakeMotionEvent(
                    action = ShortcutTouchAction.POINTER_UP,
                    actionIndex = 0,
                    pointers = listOf(
                        FakeMotionEvent.Pointer(10, 100f, 100f),
                        FakeMotionEvent.Pointer(20, 205f, 100f),
                    ),
                ),
            ),
        )
        assertEquals(20, engine.activePointerId)
        assertEquals(listOf(200f to 100f), host.trailBegins)
        assertEquals(2, engine.pointCount)

        // Short stroke (< 20px) re-arms for single-finger retry instead of rejecting
        assertTrue(
            engine.onTouch(
                FakeMotionEvent(
                    action = ShortcutTouchAction.UP,
                    pointers = listOf(FakeMotionEvent.Pointer(20, 205f, 100f)),
                ),
            ),
        )
        assertTrue(engine.isDrawing)
        assertFalse(engine.isFromTwoFinger)
        assertEquals(ShortcutDrawingEngine.INVALID_POINTER_ID, engine.activePointerId)
        assertEquals(0, engine.pointCount)
        assertEquals(1, host.clearOverlayCount)
        assertEquals(0, host.hapticRejectCount)
        assertEquals(ShortcutFeedback.DRAW_PROMPT, host.feedbacks.last())
        assertEquals(1, host.flushBoundsCount)
    }

    @Test
    fun matchedActionResetsEngineBeforeExecutingSoReentrantArmIsPreserved() {
        val host = FakeHost().apply {
            minStrokePx = 10f
            templatesAvailable = true
            matchResult = "HOME_ACTION"
        }
        val engine = ShortcutDrawingEngine(host)
        var drawingDuringMatch = false
        var drawingDuringExecute = true
        host.onMatchCallback = {
            drawingDuringMatch = engine.isDrawing
        }
        host.onExecuteCallback = {
            drawingDuringExecute = engine.isDrawing
            // Simulate re-entrant arm inside executed action
            engine.arm()
        }

        assertTrue(engine.arm())
        assertTrue(
            engine.onTouch(
                FakeMotionEvent(
                    action = ShortcutTouchAction.DOWN,
                    pointers = listOf(FakeMotionEvent.Pointer(1, 0f, 0f)),
                ),
            ),
        )
        assertTrue(
            engine.onTouch(
                FakeMotionEvent(
                    action = ShortcutTouchAction.UP,
                    pointers = listOf(FakeMotionEvent.Pointer(1, 100f, 0f)),
                ),
            ),
        )

        assertTrue(drawingDuringMatch)
        assertFalse(drawingDuringExecute)
        assertEquals(listOf<Any>("HOME_ACTION"), host.executed)
        assertEquals(2, host.lastMatchedPoints.size)
        // Re-entrant arm must NOT be wiped out after executeShortcut returns
        assertTrue(engine.isDrawing)
        assertEquals(1, host.flushBoundsCount)
    }

    @Test
    fun unmatchedAndNoTemplatesAndCanceledUpPathsReportProperFeedback() {
        val host = FakeHost().apply {
            minStrokePx = 10f
            templatesAvailable = false
        }
        val engine = ShortcutDrawingEngine(host)

        // No templates
        assertTrue(engine.arm())
        engine.onTouch(FakeMotionEvent(ShortcutTouchAction.DOWN, pointers = listOf(FakeMotionEvent.Pointer(1, 0f, 0f))))
        engine.onTouch(FakeMotionEvent(ShortcutTouchAction.UP, pointers = listOf(FakeMotionEvent.Pointer(1, 50f, 0f))))
        assertFalse(engine.isDrawing)
        assertEquals(1, host.hapticRejectCount)
        assertEquals(ShortcutFeedback.NO_TEMPLATES, host.feedbacks.last())

        // Has templates, no match
        host.templatesAvailable = true
        host.matchResult = null
        assertTrue(engine.arm())
        engine.onTouch(FakeMotionEvent(ShortcutTouchAction.DOWN, pointers = listOf(FakeMotionEvent.Pointer(1, 0f, 0f))))
        engine.onTouch(FakeMotionEvent(ShortcutTouchAction.UP, pointers = listOf(FakeMotionEvent.Pointer(1, 50f, 0f))))
        assertFalse(engine.isDrawing)
        assertEquals(2, host.hapticRejectCount)
        assertEquals(ShortcutFeedback.NO_MATCH, host.feedbacks.last())

        // Single-finger short stroke silently resets without reject feedback
        assertTrue(engine.arm())
        engine.onTouch(FakeMotionEvent(ShortcutTouchAction.DOWN, pointers = listOf(FakeMotionEvent.Pointer(1, 0f, 0f))))
        engine.onTouch(FakeMotionEvent(ShortcutTouchAction.UP, pointers = listOf(FakeMotionEvent.Pointer(1, 3f, 0f))))
        assertFalse(engine.isDrawing)
        assertEquals(2, host.hapticRejectCount)

        // Canceled ACTION_UP resets cleanly without matching or rejecting
        assertTrue(engine.arm())
        engine.onTouch(FakeMotionEvent(ShortcutTouchAction.DOWN, pointers = listOf(FakeMotionEvent.Pointer(1, 0f, 0f))))
        engine.onTouch(
            FakeMotionEvent(
                ShortcutTouchAction.UP,
                pointers = listOf(FakeMotionEvent.Pointer(1, 80f, 0f)),
                isPointerUpCanceled = true,
            ),
        )
        assertFalse(engine.isDrawing)
        assertEquals(2, host.hapticRejectCount)
    }

    @Test
    fun exceptionInHasTemplatesOrMatchResetsStateAndFlushesBounds() {
        val host = FakeHost().apply {
            minStrokePx = 10f
            throwOnHasTemplates = IllegalStateException("storage failed")
        }
        val engine = ShortcutDrawingEngine(host)
        assertTrue(engine.arm())
        engine.onTouch(FakeMotionEvent(ShortcutTouchAction.DOWN, pointers = listOf(FakeMotionEvent.Pointer(1, 0f, 0f))))

        var thrown: Throwable? = null
        try {
            engine.onTouch(FakeMotionEvent(ShortcutTouchAction.UP, pointers = listOf(FakeMotionEvent.Pointer(1, 50f, 0f))))
        } catch (t: Throwable) {
            thrown = t
        }
        assertTrue(thrown is IllegalStateException)
        assertFalse(engine.isDrawing)
        assertEquals(0, engine.pointCount)
        assertEquals(1, host.flushBoundsCount)

        host.throwOnHasTemplates = null
        host.templatesAvailable = true
        host.throwOnMatch = IllegalStateException("corrupt template")
        assertTrue(engine.arm())
        engine.onTouch(FakeMotionEvent(ShortcutTouchAction.DOWN, pointers = listOf(FakeMotionEvent.Pointer(1, 0f, 0f))))

        thrown = null
        try {
            engine.onTouch(FakeMotionEvent(ShortcutTouchAction.UP, pointers = listOf(FakeMotionEvent.Pointer(1, 50f, 0f))))
        } catch (t: Throwable) {
            thrown = t
        }
        assertTrue(thrown is IllegalStateException)
        assertFalse(engine.isDrawing)
        assertEquals(0, engine.pointCount)
        assertEquals(2, host.flushBoundsCount)
    }

    @Test
    fun entryGuardsRejectNonTwoFingerOrDisabledEntryAndCancelResets() {
        val host = FakeHost().apply { isTwoFingerEntryEnabled = false }
        val engine = ShortcutDrawingEngine(host)
        assertFalse(engine.onTouch(twoFingerDownEvent()))

        host.isTwoFingerEntryEnabled = true
        host.isPadFingerDown = false
        assertFalse(engine.onTouch(twoFingerDownEvent()))

        host.isPadFingerDown = true
        assertFalse(
            engine.onTouch(
                FakeMotionEvent(
                    action = ShortcutTouchAction.POINTER_DOWN,
                    actionIndex = 2,
                    pointers = listOf(
                        FakeMotionEvent.Pointer(10, 0f, 0f),
                        FakeMotionEvent.Pointer(20, 10f, 0f),
                        FakeMotionEvent.Pointer(30, 20f, 0f),
                    ),
                ),
            ),
        )

        assertFalse(
            engine.onTouch(
                FakeMotionEvent(
                    action = ShortcutTouchAction.MOVE,
                    pointers = listOf(FakeMotionEvent.Pointer(10, 0f, 0f)),
                ),
            ),
        )

        // Two-finger entry succeeds, then ACTION_CANCEL resets and flushes
        assertTrue(engine.onTouch(twoFingerDownEvent()))
        assertTrue(engine.onTouch(FakeMotionEvent(action = ShortcutTouchAction.CANCEL)))
        assertFalse(engine.isDrawing)
        assertEquals(1, host.flushBoundsCount)
    }

    @Test
    fun twoFingerDisambiguationChoosesFasterMovingFingerWithNonFiniteStartFallback() {
        val host = FakeHost().apply { pickSlopPx = 5f }
        val engine = ShortcutDrawingEngine(host)
        assertTrue(
            engine.onTouch(
                twoFingerDownEvent(
                    p1 = FakeMotionEvent.Pointer(10, Float.NaN, 100f),
                    p2 = FakeMotionEvent.Pointer(20, 200f, 100f),
                ),
            ),
        )

        // Pointer 10 has NaN start so d1 stays 0f; pointer 20 moves 10px >= 5px slop
        assertTrue(
            engine.onTouch(
                FakeMotionEvent(
                    action = ShortcutTouchAction.MOVE,
                    pointers = listOf(
                        FakeMotionEvent.Pointer(10, 150f, 150f),
                        FakeMotionEvent.Pointer(20, 210f, 100f),
                    ),
                    history = listOf(
                        listOf(150f to 150f, 205f to 100f),
                    ),
                ),
            ),
        )
        assertEquals(20, engine.activePointerId)
        assertEquals(listOf(200f to 100f), host.trailBegins)
        assertEquals(listOf(205f to 100f, 210f to 100f), host.trailAppends)
        assertEquals(3, engine.pointCount)

        // Normal non-canceled pointer up of non-active entry pointer clears candidate ID cleanly
        assertTrue(
            engine.onTouch(
                FakeMotionEvent(
                    action = ShortcutTouchAction.POINTER_UP,
                    actionIndex = 0,
                    pointers = listOf(
                        FakeMotionEvent.Pointer(10, 150f, 150f),
                        FakeMotionEvent.Pointer(20, 215f, 100f),
                    ),
                ),
            ),
        )
        assertEquals(20, engine.activePointerId)
        assertEquals(4, engine.pointCount)
    }

    @Test
    fun resetClearsAllStateAndNotifyNullMatchResult() {
        val host = FakeHost()
        val engine = ShortcutDrawingEngine(host)
        assertTrue(engine.onTouch(twoFingerDownEvent()))
        engine.reset()
        assertFalse(engine.isDrawing)
        assertFalse(engine.isConsumingCanceledStream)
        assertFalse(engine.isFromTwoFinger)
        assertEquals(ShortcutDrawingEngine.INVALID_POINTER_ID, engine.activePointerId)
        assertEquals(0, engine.pointCount)
        assertNull(host.matchResult)
    }

    @Test
    fun twoFingerDisambiguationLiftsSecondAndPicksFirstWhenMovedFaster() {
        val host = FakeHost().apply { pickSlopPx = 5f }
        val engine = ShortcutDrawingEngine(host)

        // Lifting second pointer selects first pointer starting at (100, 100)
        assertTrue(engine.onTouch(twoFingerDownEvent()))
        assertTrue(
            engine.onTouch(
                FakeMotionEvent(
                    action = ShortcutTouchAction.POINTER_UP,
                    actionIndex = 1,
                    pointers = listOf(
                        FakeMotionEvent.Pointer(10, 102f, 100f),
                        FakeMotionEvent.Pointer(20, 200f, 100f),
                    ),
                ),
            ),
        )
        assertEquals(10, engine.activePointerId)
        assertEquals(listOf(100f to 100f), host.trailBegins)
        assertTrue(engine.onTouch(FakeMotionEvent(ShortcutTouchAction.OTHER, pointers = listOf(FakeMotionEvent.Pointer(10, 102f, 100f)))))
        engine.reset()

        // Sub-slop movement keeps disambiguation pending; moving first finger picks first
        assertTrue(engine.onTouch(twoFingerDownEvent()))
        assertTrue(
            engine.onTouch(
                FakeMotionEvent(
                    action = ShortcutTouchAction.MOVE,
                    pointers = listOf(
                        FakeMotionEvent.Pointer(10, 101f, 100f),
                        FakeMotionEvent.Pointer(20, 201f, 100f),
                    ),
                ),
            ),
        )
        assertEquals(ShortcutDrawingEngine.INVALID_POINTER_ID, engine.activePointerId)

        assertTrue(
            engine.onTouch(
                FakeMotionEvent(
                    action = ShortcutTouchAction.MOVE,
                    pointers = listOf(
                        FakeMotionEvent.Pointer(10, 120f, 100f),
                        FakeMotionEvent.Pointer(20, 202f, 100f),
                    ),
                ),
            ),
        )
        assertEquals(10, engine.activePointerId)

        // Normal lift of second entry pointer clears second ID cleanly
        assertTrue(
            engine.onTouch(
                FakeMotionEvent(
                    action = ShortcutTouchAction.POINTER_UP,
                    actionIndex = 1,
                    pointers = listOf(
                        FakeMotionEvent.Pointer(10, 125f, 100f),
                        FakeMotionEvent.Pointer(20, 202f, 100f),
                    ),
                ),
            ),
        )
        assertEquals(10, engine.activePointerId)
    }
}
