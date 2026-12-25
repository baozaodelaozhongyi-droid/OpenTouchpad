package io.github.opentouchpad.service

import io.github.opentouchpad.BALL_CARDINAL_DIR_MASK
import io.github.opentouchpad.BALL_LONG_SWIPE_DISTANCE_DEFAULT_DP
import io.github.opentouchpad.BALL_LONG_SWIPE_HOLD_DEFAULT_MS
import io.github.opentouchpad.DRAG_LOCK_TIMEOUT_DEFAULT_MS
import io.github.opentouchpad.PAD_DRAG_LOCK_EXTRA_HOLD_DEFAULT_MS
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.Prefs
import io.github.opentouchpad.StrictFakeSharedPreferences
import io.github.opentouchpad.SwipeDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceOptimizationControllersTest {

    private class FakeFrameScheduler : OverlayFrameScheduler {
        var postCount = 0
        var removeCount = 0
        var pending: Runnable? = null

        override fun postFrame(callback: Runnable) {
            postCount++
            pending = callback
        }

        override fun removeFrame(callback: Runnable) {
            removeCount++
            if (pending === callback) {
                pending = null
            }
        }

        fun fireNextFrame() {
            val cb = pending ?: return
            pending = null
            cb.run()
        }
    }

    private class FakeDispatchScheduler(var nowMs: Long = 1_000L) : GestureDispatchScheduler {
        private data class ScheduledTask(
            val runAtMs: Long,
            val seq: Long,
            val runnable: Runnable,
        )

        private var nextSeq = 0L
        private val tasks = mutableListOf<ScheduledTask>()

        override fun post(r: Runnable) {
            tasks += ScheduledTask(nowMs, nextSeq++, r)
        }

        override fun postDelayed(r: Runnable, delayMs: Long) {
            tasks += ScheduledTask(nowMs + delayMs.coerceAtLeast(0L), nextSeq++, r)
        }

        override fun removeCallbacks(r: Runnable) {
            tasks.removeAll { it.runnable === r }
        }

        fun pendingCount(): Int = tasks.size

        fun advanceBy(deltaMs: Long) {
            val targetMs = nowMs + deltaMs.coerceAtLeast(0L)
            while (true) {
                val next = tasks
                    .filter { it.runAtMs <= targetMs }
                    .minWithOrNull(compareBy<ScheduledTask> { it.runAtMs }.thenBy { it.seq })
                    ?: break
                tasks.remove(next)
                if (next.runAtMs > nowMs) {
                    nowMs = next.runAtMs
                }
                next.runnable.run()
            }
            if (targetMs > nowMs) {
                nowMs = targetMs
            }
        }
    }

    @Test
    fun classifyHotPrefKeyRoutesEveryCategoryAccurately() {
        assertEquals(HotPrefKeyGroup.ALL, classifyHotPrefKey(null))

        for (k in listOf(
            "sensitivity",
            "pointerAccelEnabled",
            "pointerAccelMinPercent",
            "pointerAccelMaxPercent",
            "pointerAccelThresholdDpPerSec",
            "cursorStartDeadzoneDp",
            "pointerSmoothingMs",
            "pointerSmoothingDragOnly",
            "dragPrecisionPercent",
            "dragEndSettleMs",
            "dragLockDropGuardMs",
            "assist_tremor",
            "assistTremorStrength",
        )) {
            assertEquals("key=$k", HotPrefKeyGroup.POINTER, classifyHotPrefKey(k))
        }

        for (k in listOf(
            "pressFeedback",
            "touchRingEnabled",
            "padEdgeDeadZone",
            "longPressMs",
            "padDragLockGestureEnabled",
            "padDragLockExtraHoldMs",
            "twoFingerHandSizeDp",
            "twoFingerOrientation",
            "twoFingerSpacingDp",
            "twoFingerLongPressMs",
            "realtimeTwoFinger",
            "realtimeSingleSwipe",
            "dragLockTimeoutMs",
            "haptics",
            "edgeHaptics",
        )) {
            assertEquals("key=$k", HotPrefKeyGroup.PAD_FEEDBACK, classifyHotPrefKey(k))
        }

        assertEquals(HotPrefKeyGroup.FLOATING_BALL_SIZE, classifyHotPrefKey("floatingBallSize"))

        for (k in listOf(
            "ballX",
            "ballXLand",
            "ballY",
            "ballYLand",
            "ballXFrac_portrait",
            "ballXFrac_landscape",
            "ballYFrac_portrait",
            "ballYFrac_landscape",
            "dynamicColor",
            "opacityPercent",
        )) {
            assertEquals("key=$k", HotPrefKeyGroup.IGNORE, classifyHotPrefKey(k))
        }

        for (k in listOf("ballRadialInteractionMode", "ballRadialRadiusDp", "ballRadialSlotCount", "ballRadialSlot0")) {
            assertEquals("key=$k", HotPrefKeyGroup.BALL_RADIAL, classifyHotPrefKey(k))
        }

        for (k in listOf(
            "ballGesturesEnabled",
            "ballActionSwipeUp",
            "ballLongSwipeMode",
            "ballDiagonalSwipesEnabled",
            "ballSwipeCancelOnReturn",
            "ballSwipeCancelOnOtherDirection",
        )) {
            assertEquals("key=$k", HotPrefKeyGroup.BALL_GESTURE, classifyHotPrefKey(k))
        }
    }

    @Test
    fun hotPrefsCacheDefaultsAndResolversMatchContract() {
        val cache = HotPrefsCache()
        assertTrue(cache.padDragLockGestureEnabled)
        assertFalse(cache.pointerAccelEnabled)
        assertEquals(0, cache.cursorStartDeadzoneDp)
        assertEquals(14, cache.pointerSmoothingMs)
        assertTrue(cache.pointerSmoothingDragOnly)
        assertEquals(0.35f, cache.dragPrecisionFloor, 0f)
        assertEquals(96, cache.dragEndSettleMs)
        assertEquals(140, cache.dragLockDropGuardMs)
        assertEquals(1f, cache.pointerAccelMinMul, 0f)
        assertEquals(0.25f, pointerMinMultiplier(0), 0f)
        assertEquals(0.25f, pointerMinMultiplier(25), 0f)
        assertEquals(0.45f, pointerMinMultiplier(45), 0f)
        assertEquals(0.5f, pointerMinMultiplier(50), 0f)
        assertEquals(1f, pointerMinMultiplier(101), 0f)
        assertTrue(cache.ballSwipeCancelOnReturn)
        assertTrue(cache.ballSwipeCancelOnOtherDirection)
        assertEquals(PAD_DRAG_LOCK_EXTRA_HOLD_DEFAULT_MS, cache.padDragLockExtraHoldMs)
        assertEquals(450, cache.twoFingerLongPressMs)
        assertEquals(DRAG_LOCK_TIMEOUT_DEFAULT_MS, cache.dragLockTimeoutMs)

        assertEquals(BALL_CARDINAL_DIR_MASK, cache.ballActiveDirectionMask)
        assertEquals(PadAction.HOME, cache.resolveBallShortSwipeAction(SwipeDirection.UP))
        assertEquals(PadAction.NOTIFICATIONS, cache.resolveBallShortSwipeAction(SwipeDirection.DOWN))
        assertEquals(PadAction.RECENTS, cache.resolveBallShortSwipeAction(SwipeDirection.LEFT))
        assertEquals(PadAction.RECENTS, cache.resolveBallShortSwipeAction(SwipeDirection.RIGHT))
        assertEquals(PadAction.NONE, cache.resolveBallShortSwipeAction(SwipeDirection.UP_LEFT))
        assertEquals(PadAction.NONE, cache.resolveBallShortSwipeAction(SwipeDirection.UP_RIGHT))
        assertEquals(PadAction.NONE, cache.resolveBallShortSwipeAction(SwipeDirection.DOWN_LEFT))
        assertEquals(PadAction.NONE, cache.resolveBallShortSwipeAction(SwipeDirection.DOWN_RIGHT))

        for (dir in SwipeDirection.entries) {
            assertEquals(PadAction.NONE, cache.resolveBallLongSwipeAction(dir))
            assertEquals(BALL_LONG_SWIPE_HOLD_DEFAULT_MS, cache.resolveBallLongSwipeHoldMs(dir))
            assertEquals(BALL_LONG_SWIPE_DISTANCE_DEFAULT_DP, cache.resolveBallLongSwipeDistanceDp(dir))
            assertFalse(cache.isBallLongSwipeRepeatEffective(dir, PadAction.VOLUME_UP))
        }

        val directActions = cache.collectBallDirectActions()
        assertEquals(12, directActions.size)
        assertEquals(PadAction.BACK, directActions[0])
        assertEquals(PadAction.MINIMIZE, directActions[1])
        assertEquals(PadAction.NONE, directActions[2])
        assertEquals(PadAction.MOVE_BALL, directActions[3])
    }

    @Test
    fun dragLockTimeoutTrackerFiresPausesRefreshesAndGuardsTouch() {
        val scheduler = FakeDispatchScheduler()
        var dragging = false
        var touching = false
        var timeoutMs = 5_000
        var timeoutCount = 0
        val tracker = DragLockTimeoutTracker(
            scheduler = scheduler,
            isDragging = { dragging },
            isUserTouchingOverlay = { touching },
            resolveTimeoutMs = { timeoutMs },
            onTimeout = {
                timeoutCount++
                dragging = false
            },
        )

        // 1. Not dragging -> refresh does not schedule
        tracker.refresh()
        assertEquals(0, scheduler.pendingCount())

        // 2. Dragging with timeoutMs = 0 -> never schedules
        dragging = true
        timeoutMs = 0
        tracker.refresh()
        assertEquals(0, scheduler.pendingCount())
        scheduler.advanceBy(10_000)
        assertEquals(0, timeoutCount)

        // 3. Fires after configured delay (5s)
        timeoutMs = 5_000
        tracker.refresh()
        assertEquals(1, scheduler.pendingCount())
        scheduler.advanceBy(4_999)
        assertEquals(0, timeoutCount)
        assertTrue(dragging)
        scheduler.advanceBy(1)
        assertEquals(1, timeoutCount)
        assertFalse(dragging)

        // 4. pause() prevents firing
        dragging = true
        tracker.refresh()
        scheduler.advanceBy(3_000)
        tracker.pause()
        assertEquals(0, scheduler.pendingCount())
        scheduler.advanceBy(10_000)
        assertEquals(1, timeoutCount)

        // 5. refresh() resets deadline
        tracker.refresh()
        scheduler.advanceBy(3_000)
        tracker.refresh()
        scheduler.advanceBy(4_000)
        assertEquals(1, timeoutCount) // only 4s since refresh, not 5s
        scheduler.advanceBy(1_000)
        assertEquals(2, timeoutCount)
        assertFalse(dragging)

        // 6. !isDragging when runnable fires skips onTimeout
        dragging = true
        tracker.refresh()
        dragging = false
        scheduler.advanceBy(5_000)
        assertEquals(2, timeoutCount)

        // 7. isUserTouchingOverlay = true reschedules instead of cancelling
        dragging = true
        touching = true
        tracker.refresh()
        scheduler.advanceBy(5_000)
        assertEquals(2, timeoutCount)
        assertTrue(dragging)
        assertEquals(1, scheduler.pendingCount())
        // Release overlay touch -> fires on next full timeout
        touching = false
        scheduler.advanceBy(4_999)
        assertEquals(2, timeoutCount)
        scheduler.advanceBy(1)
        assertEquals(3, timeoutCount)
        assertFalse(dragging)
    }

    @Test
    fun resizeUsesLatestDimensionsBeforeWindowAndRegionAndDrainsOnRelease() {
        val scheduler = FakeFrameScheduler()
        val log = mutableListOf<String>()
        val batcher = OverlayLayoutBatcher(
            onFlushCursor = { true },
            onFlushRing = { true },
            onFlushPanel = { log.add("window"); WindowFlushOutcome.APPLIED },
            onFlushHintPill = { true },
            onFlushBallHubPull = { _, _ -> },
            shouldFlushTouchableRegion = { _, moved -> moved },
            onFlushTouchableRegion = { log.add("region") },
            onResize = { w, extra -> log.add("$w/$extra"); true },
            frameScheduler = scheduler,
        )
        repeat(12) { batcher.scheduleResize(320 + it, it) }
        assertEquals(1, scheduler.postCount)
        assertTrue(log.isEmpty())
        scheduler.fireNextFrame()
        assertEquals(listOf("331/11", "window", "region"), log)
        log.clear()
        batcher.scheduleResize(380, 21)
        batcher.flushNow()
        scheduler.fireNextFrame()
        assertEquals(listOf("380/21", "window", "region"), log)
        log.clear()
        batcher.scheduleResize(440, 11)
        batcher.clearPanelDirty()
        scheduler.fireNextFrame()
        batcher.scheduleResize(520, 17)
        batcher.cancelAll()
        scheduler.fireNextFrame()
        assertTrue(log.isEmpty())
    }

    @Test
    fun overlayLayoutBatcherCoalescesMultipleDirtyMarksIntoSingleFrame() {
        val scheduler = FakeFrameScheduler()
        var cursorFlushes = 0
        var ringFlushes = 0
        var panelFlushes = 0
        var hintFlushes = 0
        var lastPullX = Float.NaN
        var lastPullY = Float.NaN
        var pullFlushes = 0
        var regionFlushes = 0
        var lastRegionPanelMoved = false

        lateinit var batcher: OverlayLayoutBatcher
        batcher = OverlayLayoutBatcher(
            onFlushCursor = {
                cursorFlushes++
                true
            },
            onFlushRing = {
                ringFlushes++
                true
            },
            onFlushPanel = {
                panelFlushes++
                WindowFlushOutcome.APPLIED
            },
            onFlushHintPill = {
                hintFlushes++
                true
            },
            onFlushBallHubPull = { tx, ty ->
                pullFlushes++
                lastPullX = tx
                lastPullY = ty
            },
            shouldFlushTouchableRegion = { hasPending, panelMoved -> hasPending || panelMoved },
            onFlushTouchableRegion = { panelMoved ->
                regionFlushes++
                lastRegionPanelMoved = panelMoved
                batcher.clearTouchableRegionDirty()
            },
            frameScheduler = scheduler,
        )

        batcher.markCursorDirty()
        batcher.scheduleFlush()
        batcher.markRingDirty()
        batcher.scheduleFlush()
        batcher.markPanelDirty()
        batcher.scheduleFlush()
        batcher.markHintPillDirty()
        batcher.scheduleFlush()
        batcher.scheduleBallHubPull(12.5f, -7.25f)
        batcher.scheduleBallHubPull(18.0f, -3.5f)
        batcher.markTouchableRegionDirty()
        batcher.scheduleFlush()

        assertEquals(1, scheduler.postCount)
        assertTrue(batcher.isFlushScheduled())
        assertTrue(batcher.hasPendingPanel())
        assertTrue(batcher.hasPendingTouchableRegion())

        scheduler.fireNextFrame()

        assertFalse(batcher.isFlushScheduled())
        assertFalse(batcher.hasPendingPanel())
        assertFalse(batcher.hasPendingTouchableRegion())
        assertEquals(1, cursorFlushes)
        assertEquals(1, ringFlushes)
        assertEquals(1, panelFlushes)
        assertEquals(1, hintFlushes)
        assertEquals(1, pullFlushes)
        assertEquals(18.0f, lastPullX, 0.001f)
        assertEquals(-3.5f, lastPullY, 0.001f)
        assertEquals(1, regionFlushes)
        assertTrue(lastRegionPanelMoved)
    }

    @Test
    fun overlayLayoutBatcherCancelAllAndConsumeAndDirectFlushWorkCorrectly() {
        val scheduler = FakeFrameScheduler()
        var panelFlushes = 0
        var regionFlushes = 0
        var allowRegionFlush = false

        lateinit var batcher: OverlayLayoutBatcher
        batcher = OverlayLayoutBatcher(
            onFlushCursor = { true },
            onFlushRing = { true },
            onFlushPanel = {
                panelFlushes++
                WindowFlushOutcome.APPLIED
            },
            onFlushHintPill = { true },
            onFlushBallHubPull = { _, _ -> },
            shouldFlushTouchableRegion = { hasPending, panelMoved ->
                allowRegionFlush && (hasPending || panelMoved)
            },
            onFlushTouchableRegion = {
                regionFlushes++
                batcher.clearTouchableRegionDirty()
            },
            frameScheduler = scheduler,
        )

        batcher.markPanelDirty()
        assertTrue(batcher.consumePanelDirty())
        assertFalse(batcher.consumePanelDirty())

        // Direct flushNow cancels pending scheduled frame callback and preserves region dirty flag when gated off
        batcher.markPanelDirty()
        batcher.markTouchableRegionDirty()
        batcher.scheduleFlush()
        assertEquals(1, scheduler.postCount)

        batcher.flushNow()
        assertFalse(batcher.isFlushScheduled())
        assertEquals(1, scheduler.removeCount)
        assertEquals(1, panelFlushes)
        assertEquals(0, regionFlushes)
        assertTrue(batcher.hasPendingTouchableRegion())

        // Enabling region flush flushes pending touchable region on next flushNow
        allowRegionFlush = true
        batcher.flushNow()
        assertEquals(1, regionFlushes)
        assertFalse(batcher.hasPendingTouchableRegion())

        // cancelAll clears flags and removes scheduled frame callback
        batcher.markPanelDirty()
        batcher.markTouchableRegionDirty()
        batcher.scheduleBallHubPull(5f, 6f)
        assertTrue(batcher.isFlushScheduled())
        batcher.cancelAll()
        assertFalse(batcher.isFlushScheduled())
        assertFalse(batcher.hasPendingPanel())
        assertFalse(batcher.hasPendingTouchableRegion())
        assertEquals(2, scheduler.removeCount)
    }

    @Test
    fun overlayLayoutBatcherRetriesTransientWindowUpdateFailuresAndCapsPersistentFailures() {
        val scheduler = FakeFrameScheduler()
        var cursorAttempts = 0
        var panelAttempts = 0
        var ringAttempts = 0
        var hintAttempts = 0
        var regionFlushes = 0

        lateinit var batcher: OverlayLayoutBatcher
        batcher = OverlayLayoutBatcher(
            onFlushCursor = {
                cursorAttempts++
                cursorAttempts >= 2 // transient failure on attempt 1, succeeds on attempt 2
            },
            onFlushRing = {
                ringAttempts++
                false // persistent failure -> must stop after MAX_RETRY_FRAMES retries
            },
            onFlushPanel = {
                panelAttempts++
                if (panelAttempts < 3) WindowFlushOutcome.RETRY else WindowFlushOutcome.APPLIED
            },
            onFlushHintPill = {
                hintAttempts++
                hintAttempts >= 2
            },
            onFlushBallHubPull = { _, _ -> },
            shouldFlushTouchableRegion = { hasPending, panelMoved -> hasPending || panelMoved },
            onFlushTouchableRegion = {
                regionFlushes++
                batcher.clearTouchableRegionDirty()
            },
            frameScheduler = scheduler,
        )

        batcher.markCursorDirty()
        batcher.markRingDirty()
        batcher.markPanelDirty()
        batcher.markHintPillDirty()
        batcher.scheduleFlush()

        // Frame 1: all 4 fail -> panelMovedOrResized must be false (no premature region flush), retry scheduled
        scheduler.fireNextFrame()
        assertEquals(1, cursorAttempts)
        assertEquals(1, panelAttempts)
        assertEquals(1, ringAttempts)
        assertEquals(1, hintAttempts)
        assertEquals(0, regionFlushes)
        assertTrue(batcher.isFlushScheduled())
        assertTrue(batcher.hasPendingPanel())

        // Frame 2: cursor & hint recover; panel still retries; ring still fails
        scheduler.fireNextFrame()
        assertEquals(2, cursorAttempts)
        assertEquals(2, hintAttempts)
        assertEquals(2, panelAttempts)
        assertEquals(2, ringAttempts)
        assertEquals(0, regionFlushes)
        assertTrue(batcher.isFlushScheduled())

        // Frame 3: panel recovers -> triggers touchable region flush; ring fails retry 3
        scheduler.fireNextFrame()
        assertEquals(2, cursorAttempts)
        assertEquals(2, hintAttempts)
        assertEquals(3, panelAttempts)
        assertEquals(3, ringAttempts)
        assertEquals(1, regionFlushes)
        assertFalse(batcher.hasPendingPanel())
        assertTrue(batcher.isFlushScheduled()) // ring still has its final retry attempt

        // Frame 4: ring exhausts MAX_RETRY_FRAMES -> stops scheduling (no infinite Choreographer spin!)
        scheduler.fireNextFrame()
        assertEquals(OverlayLayoutBatcher.MAX_RETRY_FRAMES + 1, ringAttempts)
        assertFalse(batcher.isFlushScheduled())
    }

    @Test
    fun prefRefreshCoalescerDeduplicatesBatchKeyBurstsAndClearPending() {
        val scheduler = FakeDispatchScheduler()
        var hotAll = 0
        var pointer = 0
        var padFeedback = 0
        var ballSize = 0
        var ballRadial = 0
        var ballGesture = 0
        var theme = 0
        var a11y = 0
        var torch = 0
        var assist = 0

        val coalescer = PrefRefreshCoalescer(
            scheduler = scheduler,
            onRefreshHotAll = { hotAll++ },
            onRefreshPointer = { pointer++ },
            onRefreshPadFeedback = { padFeedback++ },
            onRefreshFloatingBallSize = { ballSize++ },
            onRefreshBallRadial = { ballRadial++ },
            onRefreshBallGesture = { ballGesture++ },
            onInvalidateThemeCache = { theme++ },
            onSyncA11yEvents = { a11y++ },
            onSyncTorchCallback = { torch++ },
            onRefreshAssist = { assist++ },
        )

        // Ignored keys schedule nothing
        coalescer.onKeyChanged("ballX")
        coalescer.onKeyChanged("padY_portrait")
        assertFalse(coalescer.hasPending)
        assertEquals(0, scheduler.pendingCount())

        // Batch burst (simulating applyPortableSnapshot / resetBallActions): 30+ keys -> 1 posted flush
        listOf(
            "sensitivity", "pointerAccelEnabled", "pointerAccelMaxPercent",
            "cursorStartDeadzoneDp", "pointerSmoothingMs", "pointerSmoothingDragOnly",
            "dragPrecisionPercent", "dragEndSettleMs", "dragLockDropGuardMs",
            "haptics", "edgeHaptics", "pressFeedback", "longPressMs",
            "floatingBallSize",
            "ballGesturesEnabled", "ballActionSingleTap", "ballActionSwipeUp", "ballActionLongSwipeUp",
            "ballRadialRadiusDp", "ballRadialSlot0", "ballRadialSlot1",
            "themeMode", "dynamicColor", "uiAccentColor",
            "minimizeOnKeyboard", "minimized", "autoHideLandscape",
            "assist_dwell", "assist_switch", "assist_snap", "assistDwellDelay",
            "buttonCount", "buttons_16", "customLayout",
        ).forEach { coalescer.onKeyChanged(it) }

        assertTrue(coalescer.hasPending)
        assertEquals("Burst must coalesce into a single posted flush", 1, scheduler.pendingCount())

        scheduler.advanceBy(0L)
        assertFalse(coalescer.hasPending)
        assertEquals(0, hotAll)
        assertEquals(1, pointer)
        assertEquals(1, padFeedback)
        assertEquals("floatingBallSize skipped when ballGesture already refreshes it", 0, ballSize)
        assertEquals(1, ballGesture)
        assertEquals(1, ballRadial)
        assertEquals(1, theme)
        assertEquals(1, a11y)
        assertEquals(1, torch)
        assertEquals(1, assist)

        // Floating ball size alone refreshes only floatingBallSize
        coalescer.onKeyChanged("floatingBallSize")
        scheduler.advanceBy(0L)
        assertEquals(1, ballSize)
        assertEquals(1, ballGesture)

        // key == null (SharedPreferences.clear()) + individual keys collapses into single hotAll
        coalescer.onKeyChanged(null)
        coalescer.onKeyChanged("sensitivity")
        coalescer.onKeyChanged("ballActionSwipeUp")
        coalescer.onKeyChanged("themeMode")
        assertEquals(1, scheduler.pendingCount())
        scheduler.advanceBy(0L)
        assertEquals(1, hotAll)
        assertEquals(1, pointer)
        assertEquals(1, ballGesture)
        assertEquals(2, theme)
        assertEquals(2, a11y)
        assertEquals(2, torch)
        assertEquals(2, assist)

        // Assist-only burst coalesces into one a11y + assist refresh
        coalescer.onKeyChanged("assist_voice")
        coalescer.onKeyChanged("assist_gyro")
        assertEquals(1, scheduler.pendingCount())
        scheduler.advanceBy(0L)
        assertEquals(3, a11y)
        assertEquals(3, assist)

        // clearPending cancels queued work before Looper runs
        coalescer.onKeyChanged("sensitivity")
        assertTrue(coalescer.hasPending)
        coalescer.clearPending()
        assertFalse(coalescer.hasPending)
        assertEquals(0, scheduler.pendingCount())
        scheduler.advanceBy(0L)
        assertEquals(1, pointer)
    }

    @Test
    fun prefRefreshCoalescerFlushesPendingOnInterruptAndContinuesRefreshingAfterInterrupt() {
        val dedicatedScheduler = FakeDispatchScheduler()
        val serviceMainScheduler = FakeDispatchScheduler()
        var pointerRefreshes = 0
        var themeRefreshes = 0

        val coalescer = PrefRefreshCoalescer(
            scheduler = dedicatedScheduler,
            onRefreshHotAll = {},
            onRefreshPointer = { pointerRefreshes++ },
            onRefreshPadFeedback = {},
            onRefreshFloatingBallSize = {},
            onRefreshBallRadial = {},
            onRefreshBallGesture = {},
            onInvalidateThemeCache = { themeRefreshes++ },
            onSyncA11yEvents = {},
            onSyncTorchCallback = {},
        )

        // Queue preference updates before TouchpadService.onInterrupt()
        coalescer.onKeyChanged("sensitivity")
        coalescer.onKeyChanged("themeMode")
        assertTrue(coalescer.hasPending)
        assertEquals(1, dedicatedScheduler.pendingCount())

        // Simulate onInterrupt(): flush pending preferences synchronously, then clear unrelated service main queue
        val unrelatedMainTask = Runnable {}
        serviceMainScheduler.postDelayed(unrelatedMainTask, 100L)
        coalescer.flushNow()
        serviceMainScheduler.removeCallbacks(unrelatedMainTask)

        assertFalse("Pending preferences must be flushed on interrupt", coalescer.hasPending)
        assertEquals(0, dedicatedScheduler.pendingCount())
        assertEquals(1, pointerRefreshes)
        assertEquals(1, themeRefreshes)

        // Subsequent preference changes after interrupt MUST still schedule and flush cleanly
        coalescer.onKeyChanged("sensitivity")
        coalescer.onKeyChanged("uiAccentColor")
        assertTrue(coalescer.hasPending)
        assertEquals(1, dedicatedScheduler.pendingCount())

        dedicatedScheduler.advanceBy(0L)
        assertFalse(coalescer.hasPending)
        assertEquals(2, pointerRefreshes)
        assertEquals(2, themeRefreshes)
    }

    private class FakeA11yNode(
        val id: String,
        val editableVisible: Boolean = false,
        val children: MutableList<FakeA11yNode?> = mutableListOf(),
    ) {
        var recycled = false
    }

    @Test
    fun findEditableNodeBoundedEnforcesStrictChildReadBudgetAndRecyclesAllNonResultNodes() {
        // Case 1: Flat container with 5,000 children -> getChild must stop at maxNodes - 1 (not 5,000!)
        val wideRoot = FakeA11yNode("root")
        repeat(5_000) { idx ->
            wideRoot.children += FakeA11yNode("c$idx", editableVisible = (idx == 4_999))
        }
        var getChildCalls = 0
        val foundWide = findEditableNodeBounded(
            root = wideRoot,
            maxNodes = 25,
            maxDepth = 10,
            isEditableVisible = { it.editableVisible },
            childCount = { it.children.size },
            getChild = { n, i ->
                getChildCalls++
                n.children[i]
            },
            recycle = { it.recycled = true },
        )
        assertEquals(null, foundWide)
        assertEquals("getChild IPC calls must be strictly bounded by maxNodes - 1", 24, getChildCalls)
        assertFalse("Root must not be recycled by findEditableNodeBounded", wideRoot.recycled)
        for (i in 0 until 24) {
            assertTrue("Read child $i must be recycled", wideRoot.children[i]!!.recycled)
        }

        // Case 2: 5,000 null children also respect read budget
        val nullRoot = FakeA11yNode("null-root")
        repeat(5_000) { nullRoot.children += null }
        var nullGetChildCalls = 0
        findEditableNodeBounded(
            root = nullRoot,
            maxNodes = 15,
            maxDepth = 5,
            isEditableVisible = { it.editableVisible },
            childCount = { it.children.size },
            getChild = { n, i ->
                nullGetChildCalls++
                n.children[i]
            },
            recycle = { it.recycled = true },
        )
        assertEquals(14, nullGetChildCalls)

        // Case 3: Finds editable node within budget, keeps target unrecycled, recycles siblings/queued nodes
        val root = FakeA11yNode("root")
        val target = FakeA11yNode("target", editableVisible = true)
        val sibling1 = FakeA11yNode("s1")
        val sibling2 = FakeA11yNode("s2")
        val sibling3 = FakeA11yNode("s3")
        root.children += listOf(sibling1, target, sibling2, sibling3)
        val found = findEditableNodeBounded(
            root = root,
            maxNodes = 10,
            maxDepth = 5,
            isEditableVisible = { it.editableVisible },
            childCount = { it.children.size },
            getChild = { n, i -> n.children[i] },
            recycle = { it.recycled = true },
        )
        assertEquals(target, found)
        assertFalse("Returned target node must not be recycled", target.recycled)
        assertTrue(sibling1.recycled)
        assertTrue(sibling2.recycled)
        assertTrue(sibling3.recycled)
        assertFalse(root.recycled)

        // Case 4: Respects maxDepth and maxNodes <= 0
        val deepRoot = FakeA11yNode("d0")
        val d1 = FakeA11yNode("d1")
        val d2 = FakeA11yNode("d2", editableVisible = true)
        d1.children += d2
        deepRoot.children += d1
        assertEquals(
            null,
            findEditableNodeBounded(
                root = deepRoot,
                maxNodes = 10,
                maxDepth = 1,
                isEditableVisible = { it.editableVisible },
                childCount = { it.children.size },
                getChild = { n, i -> n.children[i] },
                recycle = { it.recycled = true },
            ),
        )
        assertTrue(d1.recycled)
        assertFalse(d2.recycled)
        assertEquals(
            null,
            findEditableNodeBounded(
                root = deepRoot,
                maxNodes = 0,
                maxDepth = 5,
                isEditableVisible = { it.editableVisible },
                childCount = { it.children.size },
                getChild = { n, i -> n.children[i] },
                recycle = { it.recycled = true },
            ),
        )
    }

    @Test
    fun overlayTouchableFlagControllerRetriesRollsBackAndRebuildsOnceOnExhaustedRestore() {
        val scheduler = FakeDispatchScheduler()
        val flagMask = 0x10
        var hasWindow = true
        var attached = true
        var currentFlags = 0
        var remainingFailures = 0
        var updateCalls = 0
        var successCalls = 0
        var rebuildRequests = 0

        val controller = OverlayTouchableFlagController(
            scheduler = scheduler,
            flagNotTouchableMask = flagMask,
            maxRetries = 3,
            hasWindow = { hasWindow },
            isAttached = { attached },
            readFlags = { currentFlags },
            writeFlags = { currentFlags = it },
            updateWindowLayout = {
                updateCalls++
                if (remainingFailures > 0) {
                    remainingFailures--
                    false
                } else {
                    true
                }
            },
            onUpdateSucceeded = { successCalls++ },
            onRequestPanelRebuild = { rebuildRequests++ },
        )

        // 1. Entering pass-through (touchable = false) fails all retries -> rolls back flag, NO panel rebuild
        remainingFailures = 10
        controller.apply(touchable = false)
        assertEquals(0, currentFlags and flagMask)
        assertTrue(controller.isRetryScheduled)
        scheduler.advanceBy(0L)
        assertFalse(controller.isRetryScheduled)
        assertEquals("Initial attempt + 3 retries = 4 attempts", 4, updateCalls)
        assertEquals("Failed FLAG_NOT_TOUCHABLE must remain rolled back", 0, currentFlags and flagMask)
        assertEquals("Entering pass-through failure must NOT request panel rebuild", 0, rebuildRequests)

        // 2. Entering pass-through fails once then succeeds on retry #1 -> flag applied cleanly
        updateCalls = 0
        remainingFailures = 1
        controller.apply(touchable = false)
        assertEquals(0, currentFlags and flagMask)
        scheduler.advanceBy(0L)
        assertEquals(2, updateCalls)
        assertEquals(flagMask, currentFlags and flagMask)
        assertEquals(1, successCalls)
        assertEquals(0, rebuildRequests)

        // 3. Restoring touchability (touchable = true) exhausts all retries -> rolls back flag & requests rebuild ONCE
        updateCalls = 0
        remainingFailures = 10
        controller.apply(touchable = true)
        assertEquals(flagMask, currentFlags and flagMask)
        assertTrue(controller.isRetryScheduled)
        scheduler.advanceBy(0L)
        assertFalse(controller.isRetryScheduled)
        assertEquals(4, updateCalls)
        assertEquals(flagMask, currentFlags and flagMask)
        assertEquals("Exhausted touch restore must request a single panel rebuild", 1, rebuildRequests)

        // Repeated restore attempts before panel rebuild completes must NOT spam rebuild requests
        remainingFailures = 10
        controller.apply(touchable = true)
        scheduler.advanceBy(0L)
        assertEquals(1, rebuildRequests)

        // After panel rebuild resets lifecycle, subsequent failures can request rebuild again if needed
        controller.onPanelLifecycleReset()
        currentFlags = flagMask
        remainingFailures = 10
        attached = false
        controller.apply(touchable = true)
        assertEquals(2, rebuildRequests)

        // Successful restore clears flag and resets rebuild guard
        attached = true
        remainingFailures = 0
        controller.apply(touchable = true)
        assertEquals(0, currentFlags and flagMask)
        assertEquals(2, successCalls)
    }

    @Test
    fun touchRingIdleControllerStopsScreenOffTimersAndReclaimsAfterBusyReleaseWithoutPolling() {
        val scheduler = FakeDispatchScheduler()
        var attached = true
        var idle = false
        var busy = true
        var clearCount = 0
        var releaseCount = 0
        var removeCount = 0

        lateinit var controller: TouchRingIdleController
        controller = TouchRingIdleController(
            scheduler = scheduler,
            isRingAttached = { attached },
            isRingIdle = { idle },
            isBusy = { busy },
            onClearRing = {
                clearCount++
                val wasActive = !idle
                idle = true
                if (wasActive) controller.onRingBecameIdle()
            },
            onReleaseRing = { releaseCount++ },
            onRemoveRing = {
                removeCount++
                attached = false
                idle = true
                controller.cancelIdleRemoval()
            },
            idleRemoveDelayMs = 10_000L,
        )

        // 1. Active ring finishes burst during drag-lock (busy = true): must NOT busy-poll every 10s
        idle = true
        controller.onRingBecameIdle()
        assertEquals(0, scheduler.pendingCount())
        scheduler.advanceBy(60_000L)
        assertEquals(0, removeCount)
        assertTrue(attached)

        // 2. Active ring on screen-off while dragging: clears animation and leaves ZERO pending timers
        idle = false
        controller.onScreenOff(isDragging = true)
        assertEquals(1, clearCount)
        assertTrue(idle)
        assertEquals(0, removeCount)
        assertEquals(0, scheduler.pendingCount())
        scheduler.advanceBy(60_000L)
        assertEquals(0, removeCount)
        assertEquals(0, scheduler.pendingCount())

        // 3. When drag-lock later ends (busy = false) and release() runs on already-idle ring, schedules 10s cleanup
        busy = false
        controller.release()
        assertEquals(1, releaseCount)
        assertEquals(1, scheduler.pendingCount())
        scheduler.advanceBy(9_999L)
        assertEquals(0, removeCount)
        scheduler.advanceBy(1L)
        assertEquals(1, removeCount)
        assertFalse(attached)
        assertEquals(0, scheduler.pendingCount())

        // 4. Active ring on screen-off when NOT dragging removes immediately with zero timers left
        attached = true
        idle = false
        controller.onScreenOff(isDragging = false)
        assertEquals(2, removeCount)
        assertFalse(attached)
        assertEquals(0, scheduler.pendingCount())

        // 5. clear() on active ring while not busy schedules single 10s removal; while busy leaves zero timers
        attached = true
        idle = false
        busy = false
        controller.clear()
        assertEquals(2, clearCount)
        assertEquals(1, scheduler.pendingCount())
        scheduler.advanceBy(10_000L)
        assertEquals(3, removeCount)
        assertFalse(attached)

        attached = true
        idle = false
        busy = true
        controller.clear()
        assertEquals(3, clearCount)
        assertEquals(0, scheduler.pendingCount())
    }

    @Test
    fun ballSuspensionResubmitRequiresPendingLayoutAndUnchangedCoordinates() {
        // Idle ball (even in simple mode) has no pending layout -> zero redundant IPC
        assertFalse(
            shouldResubmitBallLayoutAfterSuspension(
                hadPendingPanelLayout = false,
                isPanelThisBall = true,
                prevX = 100,
                prevY = 200,
                currentX = 100,
                currentY = 200,
            ),
        )
        // Pending layout flushed already because suspension moved lp.x/y -> no duplicate IPC
        assertFalse(
            shouldResubmitBallLayoutAfterSuspension(
                hadPendingPanelLayout = true,
                isPanelThisBall = true,
                prevX = 120,
                prevY = 200,
                currentX = 100,
                currentY = 200,
            ),
        )
        // Pending layout dropped before flush and suspension kept lp.x/y at target -> must resubmit once
        assertTrue(
            shouldResubmitBallLayoutAfterSuspension(
                hadPendingPanelLayout = true,
                isPanelThisBall = true,
                prevX = 100,
                prevY = 200,
                currentX = 100,
                currentY = 200,
            ),
        )
        // Non-ball panel never resubmits ball layout
        assertFalse(
            shouldResubmitBallLayoutAfterSuspension(
                hadPendingPanelLayout = true,
                isPanelThisBall = false,
                prevX = 100,
                prevY = 200,
                currentX = 100,
                currentY = 200,
            ),
        )
    }

    @Test
    fun cursorCommitTrackerDetectsDesyncWhenBatchedLayoutCancelledBeforeFlush() {
        val frameScheduler = FakeFrameScheduler()
        val batcher = OverlayLayoutBatcher(
            onFlushCursor = { true },
            onFlushRing = { true },
            onFlushPanel = { WindowFlushOutcome.NO_OP },
            onFlushHintPill = { true },
            onFlushBallHubPull = { _, _ -> },
            shouldFlushTouchableRegion = { _, _ -> false },
            onFlushTouchableRegion = {},
            frameScheduler = frameScheduler,
        )
        val tracker = CursorLayoutCommitTracker()

        // 1. Initial cursor window committed at A (100, 200)
        tracker.onCommitted(100, 200)
        assertFalse(tracker.isDesynced)
        assertFalse(tracker.needsUpdate(paramX = 100, paramY = 200, targetX = 100, targetY = 200))

        // 2. Cursor moves A -> B (300, 400): local LayoutParams mutated immediately, WM commit deferred
        assertTrue(tracker.needsUpdate(paramX = 100, paramY = 200, targetX = 300, targetY = 400))
        tracker.markDesynced()
        batcher.markCursorDirty()
        batcher.scheduleFlush()
        assertTrue(batcher.hasPendingCursor())

        // 3. Screen turns off / onInterrupt cancels pending Choreographer batch before flush
        if (batcher.hasPendingCursor()) {
            tracker.markDesynced()
        }
        batcher.cancelAll()
        assertFalse(batcher.hasPendingCursor())

        // 4. On wake: local LayoutParams already equal target (300, 400), yet tracker MUST still require commit!
        assertTrue(tracker.isDesynced)
        assertTrue(tracker.needsUpdate(paramX = 300, paramY = 400, targetX = 300, targetY = 400))

        // 5. Immediate commit succeeds -> synchronized again
        tracker.onCommitted(300, 400)
        assertFalse(tracker.isDesynced)
        assertFalse(tracker.needsUpdate(paramX = 300, paramY = 400, targetX = 300, targetY = 400))

        // 6. Reset clears committed state
        tracker.reset()
        assertFalse(tracker.isDesynced)
        assertTrue(tracker.needsUpdate(paramX = 300, paramY = 400, targetX = 300, targetY = 400))
    }

    @Test
    fun hotPrefsCacheRefreshForKeyDisableCallbacksAndDiagonalActionCollectionCoverAllGroups() {
        val prefs = Prefs(StrictFakeSharedPreferences())
        var smoothingChanges = 0
        var accelDisabled = 0
        var edgeHapticsDisabled = 0
        var hintDisabled = 0
        val cache = HotPrefsCache(
            onSmoothingChanged = { smoothingChanges++ },
            onPointerAccelDisabled = { accelDisabled++ },
            onEdgeHapticsDisabled = { edgeHapticsDisabled++ },
            onBallGestureHintDisabled = { hintDisabled++ },
        )

        // Initial refresh with enabled flags
        prefs.pointerAccelEnabled = true
        prefs.edgeHaptics = true
        prefs.ballGestureHintEnabled = true
        prefs.pointerSmoothingMs = 12
        cache.refreshForKey(prefs, null) // HotPrefKeyGroup.ALL

        // Toggle pointer settings off -> triggers smoothing & accel-disabled callbacks
        prefs.pointerSmoothingMs = 0
        prefs.pointerSmoothingDragOnly = true
        prefs.pointerAccelEnabled = false
        cache.refreshForKey(prefs, "sensitivity") // POINTER
        assertTrue(smoothingChanges >= 1)
        assertEquals(1, accelDisabled)

        // Pad feedback -> triggers edge-haptics-disabled callback
        prefs.edgeHaptics = false
        cache.refreshForKey(prefs, "pressFeedback") // PAD_FEEDBACK
        assertEquals(1, edgeHapticsDisabled)

        // Floating ball size + ball radial groups
        prefs.floatingBallSizeDp = 72
        cache.refreshForKey(prefs, "floatingBallSize") // FLOATING_BALL_SIZE
        assertEquals(72, cache.floatingBallSizeDp)
        prefs.ballRadialColor = 0xFF336699.toInt()
        cache.refreshForKey(prefs, "ballRadialColor") // BALL_RADIAL
        assertEquals(0xFF336699.toInt(), cache.ballRadialColor)

        // Ball gesture hint disable callback + 8-way diagonal actions + repeat flags
        prefs.ballGestureHintEnabled = false
        prefs.ballDiagonalSwipesEnabled = true
        prefs.ballActionSwipeUpLeft = PadAction.BACK
        prefs.ballActionSwipeUpRight = PadAction.HOME
        prefs.ballActionSwipeDownLeft = PadAction.RECENTS
        prefs.ballActionSwipeDownRight = PadAction.CLICK
        prefs.ballActionLongSwipeUpLeft = PadAction.FLASHLIGHT
        prefs.ballActionLongSwipeUpRight = PadAction.LOCK_SCREEN
        prefs.ballActionLongSwipeDownLeft = PadAction.VOLUME_UP
        prefs.ballActionLongSwipeDownRight = PadAction.VOLUME_DOWN
        prefs.ballLongSwipeRepeatUp = true
        prefs.ballLongSwipeRepeatDown = true
        prefs.ballLongSwipeRepeatLeft = true
        prefs.ballLongSwipeRepeatRight = true
        prefs.ballLongSwipeRepeatUpLeft = true
        prefs.ballLongSwipeRepeatUpRight = true
        prefs.ballLongSwipeRepeatDownLeft = true
        prefs.ballLongSwipeRepeatDownRight = true
        cache.refreshForKey(prefs, "ballGestureHintEnabled") // BALL_GESTURE
        assertEquals(1, hintDisabled)
        assertTrue(cache.ballLongSwipeRepeatUp && cache.ballLongSwipeRepeatDownRight)

        val referenced = cache.collectBallDirectActions()
        assertTrue(PadAction.BACK in referenced)
        assertTrue(PadAction.HOME in referenced)
        assertTrue(PadAction.RECENTS in referenced)
        assertTrue(PadAction.CLICK in referenced)
        assertTrue(PadAction.FLASHLIGHT in referenced)
        assertTrue(PadAction.LOCK_SCREEN in referenced)
        assertTrue(PadAction.VOLUME_UP in referenced)
        assertTrue(PadAction.VOLUME_DOWN in referenced)

        // Ignored key does not crash or alter state
        cache.refreshForKey(prefs, "unrelated_unknown_key")
    }

    @Test
    fun overlayLayoutBatcherClearMethodsAndRetryOutcomesResetRetryCounters() {
        val frameScheduler = FakeFrameScheduler()
        var cursorOk = true
        var panelOutcome = WindowFlushOutcome.NO_OP
        var ringOk = true
        var hintOk = true
        val batcher = OverlayLayoutBatcher(
            onFlushCursor = { cursorOk },
            onFlushRing = { ringOk },
            onFlushPanel = { panelOutcome },
            onFlushHintPill = { hintOk },
            onFlushBallHubPull = { _, _ -> },
            shouldFlushTouchableRegion = { _, _ -> false },
            onFlushTouchableRegion = {},
            frameScheduler = frameScheduler,
            onResize = PanelResizeConsumer { _, _ -> false },
        )

        batcher.markCursorDirty()
        assertTrue(batcher.hasPendingCursor())
        batcher.clearCursorDirty()
        assertFalse(batcher.hasPendingCursor())

        batcher.markRingDirty()
        batcher.clearRingDirty()

        batcher.markHintPillDirty()
        batcher.clearHintPillDirty()

        batcher.scheduleBallHubPull(10f, 20f)
        batcher.clearBallHubPull()
        batcher.cancelAll()

        // NO_OP / true clears pending dirty flags without rescheduling
        batcher.markCursorDirty()
        batcher.markPanelDirty()
        batcher.markRingDirty()
        batcher.markHintPillDirty()
        batcher.flushNow()
        assertFalse(batcher.hasPendingCursor())
        assertFalse(batcher.hasPendingPanel())
        assertFalse(batcher.isFlushScheduled())

        // Transient failure / RETRY schedules next frame, then APPLIED / true resets retry counters cleanly
        cursorOk = false
        panelOutcome = WindowFlushOutcome.RETRY
        ringOk = false
        hintOk = false
        batcher.markCursorDirty()
        batcher.markPanelDirty()
        batcher.markRingDirty()
        batcher.markHintPillDirty()
        batcher.flushNow()
        assertTrue(batcher.isFlushScheduled())

        cursorOk = true
        panelOutcome = WindowFlushOutcome.APPLIED
        ringOk = true
        hintOk = true
        frameScheduler.fireNextFrame()
        assertFalse(batcher.isFlushScheduled())
    }
}
