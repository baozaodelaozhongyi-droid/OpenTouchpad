package io.github.opentouchpad.service

import io.github.opentouchpad.CancelledTapTracker
import io.github.opentouchpad.resolveGestureWatchdogTimeoutMs
import io.github.opentouchpad.resolvePinholeSettleDelayMs
import io.github.opentouchpad.shouldSkipPassThroughDelay

internal interface GesturePointSink {
    fun isPointScratchFull(pointCount: Int): Boolean
    fun appendPoints(startIndex: Int, points: FloatArray): Int
}

internal interface GestureDispatchScheduler {
    fun post(r: Runnable)
    fun postDelayed(r: Runnable, delayMs: Long)
    fun removeCallbacks(r: Runnable)
}

internal fun interface GestureClock {
    fun uptimeMillis(): Long
}

internal interface GestureExecutor<G> {
    fun dispatch(gesture: G, onCompleted: () -> Unit, onCancelled: () -> Unit): Boolean
}

internal interface GestureQueueHost {
    val isCleanedUp: Boolean
    val isApi33FullPanelVisible: Boolean
    val isBallSnappingBack: Boolean get() = false
    val hasPanelWindow: Boolean
    val isPanelFlagNotTouchable: Boolean
    val pinholeLastCommitUptimeMs: Long

    fun isUserTouchingOverlay(): Boolean
    fun isAnyPointInsidePanel(points: FloatArray): Boolean
    fun flushPinholeRegionNow(force: Boolean)
    fun scheduleTouchableRegionUpdate()
    fun areStartPointsCoveredByPinhole(startPoints: FloatArray): Boolean
    fun onEnterPassThrough() {}
    fun setOverlayTouchable(touchable: Boolean)
    fun flushPendingBoundsRebuild()
    fun onGestureCancelledWhileNotTouching()
}

internal class QueuedGesture<G>(
    val gesture: G,
    val checkPoints: FloatArray,
    val startPoints: FloatArray,
    val expectedMs: Long = 500L,
    val keepPassThroughAfterComplete: Boolean = false,
    val isContinuation: Boolean = false,
    val cancelOnUserInput: Boolean = false,
    val isShortTap: Boolean = false,
    val isCoalescedReplay: Boolean = false,
    val tapX: Float = 0f,
    val tapY: Float = 0f,
    val terminationGesture: (() -> G)? = null,
    val onCancel: (() -> Unit)? = null,
    val onComplete: (() -> Unit)? = null,
)

/**
 * 纯 JVM 可测的手势派发队列状态机：
 * 1. 仅当光标位于触控板面板范围内时才短暂切换穿透态，API 33+ 优先走针孔零延时/短等待快路径；
 * 2. 穿透期间锁定 isPassThroughActive，支持连续穿透跳过 50ms 等待、20ms 延迟恢复与续接保活；
 * 3. 所有手势均受单调代数 gestureDispatchGen 与统一看门狗保护，杜绝丢回调或窗口重建引发的 isDispatching 永久死锁。
 */
internal class GestureQueueEngine<G>(
    private val host: GestureQueueHost,
    private val executor: GestureExecutor<G>,
    private val scheduler: GestureDispatchScheduler,
    private val clock: GestureClock,
) {
    companion object {
        /** 穿透点击前等待 FLAG_NOT_TOUCHABLE 真正同步到系统 InputDispatcher 的安全延时（毫秒）。 */
        const val OVERLAY_PASS_THROUGH_DELAY_MS = 50L
        /** 注入穿透手势完成后延迟恢复可触摸的缓冲时长（毫秒）。 */
        const val RESTORE_TOUCH_DELAY_MS = 20L
        /** 待派发非续接手势队列上限，防止极端连点造成积压。 */
        const val MAX_GESTURE_QUEUE_SIZE = 8
        /** 终止开放续接手势（抬指段）完成屏障的安全超时，防止系统丢回调导致后续队列卡死。 */
        const val TERMINATION_WATCHDOG_MS = 250L
    }

    var isDispatching: Boolean = false
        private set

    var isPassThroughActive: Boolean = false
        private set

    var passThroughSynced: Boolean = false
        private set

    val hasPendingPassThrough: Boolean
        get() = pendingPassThroughDispatchRunnable != null

    val isBusy: Boolean
        get() = isDispatching || pendingPassThroughDispatchRunnable != null

    val activeGestureStartPoints: FloatArray?
        get() = activeGestureItem?.startPoints

    val queueSize: Int
        get() = gestureQueue.size

    val cancelledTapCount: Int
        get() = cancelledTapTracker.size

    private var gestureDispatchGen = 0L
    private var activeGestureItem: QueuedGesture<G>? = null
    private var pendingContinuationTermination: (() -> G)? = null
    private val gestureQueue = ArrayDeque<QueuedGesture<G>>()
    private val cancelledTapTracker = CancelledTapTracker()

    private var pendingPassThroughDispatchRunnable: Runnable? = null
    private var activeGestureWatchdogRunnable: Runnable? = null

    /**
     * Emits a short terminal lift-off continuation stroke if a previously dispatched
     * `willContinue = true` stroke was interrupted or failed to continue before its final
     * lifting stroke ran, preventing Android's MotionEventInjector from leaving an injected
     * pointer stuck DOWN.
     *
     * When [deferDrain] is true and a lift gesture is dispatched, enters a short completion
     * barrier ([TERMINATION_WATCHDOG_MS]) so queued regular gestures wait for the lift to
     * finish instead of preempting it in MotionEventInjector. Returns `true` iff the barrier
     * has taken ownership of draining the remaining queue.
     */
    private fun terminateOpenContinuationIfNeeded(deferDrain: Boolean = false): Boolean {
        val builder = pendingContinuationTermination ?: return false
        pendingContinuationTermination = null
        if (host.isCleanedUp) return false
        val liftGesture = runCatching { builder() }.getOrNull() ?: return false
        if (!deferDrain) {
            runCatching { executor.dispatch(liftGesture, onCompleted = {}, onCancelled = {}) }
            return false
        }
        val termGen = ++gestureDispatchGen
        isDispatching = true
        activeGestureItem = null
        cancelGestureWatchdog()
        val finishBarrier = {
            if (gestureDispatchGen == termGen) {
                gestureDispatchGen++
                cancelGestureWatchdog()
                isDispatching = false
                if (gestureQueue.isNotEmpty()) {
                    drain()
                } else {
                    host.scheduleTouchableRegionUpdate()
                    host.flushPendingBoundsRebuild()
                }
            }
        }
        val termWatchdog = Runnable { finishBarrier() }
        activeGestureWatchdogRunnable = termWatchdog
        scheduler.postDelayed(termWatchdog, TERMINATION_WATCHDOG_MS)
        val dispatched = runCatching {
            executor.dispatch(
                gesture = liftGesture,
                onCompleted = { finishBarrier() },
                onCancelled = { finishBarrier() },
            )
        }.getOrDefault(false)
        if (!dispatched && gestureDispatchGen == termGen) {
            gestureDispatchGen++
            cancelGestureWatchdog()
            isDispatching = false
            return false
        }
        return dispatched
    }

    /** 具名可取消的 20ms 延迟恢复任务，杜绝连续穿透点击时前一次恢复覆盖下一次穿透态。 */
    private val delayedRestoreTouchRunnable = Runnable {
        setOverlayTouchable(true)
        host.flushPendingBoundsRebuild()
    }

    private val drainAfterPanelRemovedRunnable = Runnable {
        drain()
    }

    private fun cancelGestureWatchdog() {
        activeGestureWatchdogRunnable?.let { scheduler.removeCallbacks(it) }
        activeGestureWatchdogRunnable = null
    }

    fun appendQueuedStartPointsInto(sink: GesturePointSink, startIndex: Int): Int {
        var count = startIndex
        activeGestureItem?.let { active ->
            count = sink.appendPoints(count, active.startPoints)
        }
        for (i in gestureQueue.indices) {
            if (sink.isPointScratchFull(count)) break
            count = sink.appendPoints(count, gestureQueue[i].startPoints)
        }
        return count
    }

    fun setOverlayTouchable(touchable: Boolean) {
        if (touchable) {
            passThroughSynced = false
        } else if (!isPassThroughActive) {
            // 切入穿透态瞬间先通知宿主取消当前活跃长按/悬浮球交互，再置位 isPassThroughActive 并更新窗口标志
            host.onEnterPassThrough()
        }
        // 先同步拦截标记：即使此刻没有面板窗口（收起且隐藏悬浮球 / 横屏隐藏），恢复时也要清掉，
        // 否则之后重建出来的面板会一直处于「穿透中」而忽略所有触摸。
        isPassThroughActive = !touchable
        host.setOverlayTouchable(touchable)
    }

    fun resetState(clearQueue: Boolean) {
        gestureDispatchGen++
        scheduler.removeCallbacks(drainAfterPanelRemovedRunnable)
        pendingPassThroughDispatchRunnable?.let { scheduler.removeCallbacks(it) }
        pendingPassThroughDispatchRunnable = null
        cancelGestureWatchdog()
        scheduler.removeCallbacks(delayedRestoreTouchRunnable)
        passThroughSynced = false
        activeGestureItem = null
        isDispatching = false
        if (clearQueue) {
            gestureQueue.clear()
            cancelledTapTracker.clear()
        }
        setOverlayTouchable(true)
        if (host.isApi33FullPanelVisible) {
            host.flushPinholeRegionNow(force = true)
        }
        terminateOpenContinuationIfNeeded()
    }

    fun onPanelDetachedForTransition() {
        passThroughSynced = false
    }

    fun onPanelRemoved() {
        scheduler.removeCallbacks(delayedRestoreTouchRunnable)
        // 若上一笔穿透手势尚处于 50ms 延时等待（尚未调用系统 dispatchGesture），取消它时必须同步解锁 isDispatching，
        // 否则 isDispatching 将永久卡在 true，导致此后所有触控板点击/滑动/桌面点应用全部死锁无响应！
        pendingPassThroughDispatchRunnable?.let { pending ->
            scheduler.removeCallbacks(pending)
            pendingPassThroughDispatchRunnable = null
            cancelGestureWatchdog()
            gestureDispatchGen++
            activeGestureItem = null
            isDispatching = false
            val barrierActive = terminateOpenContinuationIfNeeded(deferDrain = gestureQueue.isNotEmpty())
            if (!barrierActive && gestureQueue.isNotEmpty()) {
                scheduler.removeCallbacks(drainAfterPanelRemovedRunnable)
                scheduler.post(drainAfterPanelRemovedRunnable)
            }
        }
        // 新窗口本来就是可触摸的；同步清掉穿透标记与同步状态，避免重建后面板一直处于穿透态而忽略触摸。
        passThroughSynced = false
        isPassThroughActive = false
    }

    fun onPanelReattached() {
        passThroughSynced = false
        isPassThroughActive = false
    }

    fun dispatch(
        gesture: G,
        checkPoints: FloatArray,
        startPoints: FloatArray,
        expectedMs: Long = 500L,
        keepPassThroughAfterComplete: Boolean = false,
        isShortTap: Boolean = false,
        isCoalescedReplay: Boolean = false,
        tapX: Float = 0f,
        tapY: Float = 0f,
        terminationGesture: (() -> G)? = null,
        onCancel: (() -> Unit)? = null,
        onComplete: (() -> Unit)? = null,
    ) {
        if (gestureQueue.size >= MAX_GESTURE_QUEUE_SIZE) {
            val dropIdx = gestureQueue.indexOfFirst { !it.isContinuation }
            if (dropIdx >= 0) {
                gestureQueue.removeAt(dropIdx)
            } else {
                gestureQueue.removeFirstOrNull()
            }
        }
        gestureQueue.addLast(
            QueuedGesture(
                gesture = gesture,
                checkPoints = checkPoints,
                startPoints = startPoints,
                expectedMs = expectedMs,
                keepPassThroughAfterComplete = keepPassThroughAfterComplete,
                isContinuation = false,
                isShortTap = isShortTap,
                isCoalescedReplay = isCoalescedReplay,
                tapX = tapX,
                tapY = tapY,
                terminationGesture = terminationGesture,
                onCancel = onCancel,
                onComplete = onComplete,
            ),
        )
        drain()
    }

    /** 拖拽续接（continueStroke）必须紧跟在 holdStroke 之后立即派发，绝不可被排队手势插队导致穿透态泄漏或断触。 */
    fun dispatchFront(
        gesture: G,
        checkPoints: FloatArray,
        startPoints: FloatArray,
        expectedMs: Long = 500L,
        keepPassThroughAfterComplete: Boolean = false,
        cancelOnUserInput: Boolean = false,
        terminationGesture: (() -> G)? = null,
        onCancel: (() -> Unit)? = null,
        onComplete: (() -> Unit)? = null,
    ) {
        gestureQueue.addFirst(
            QueuedGesture(
                gesture = gesture,
                checkPoints = checkPoints,
                startPoints = startPoints,
                expectedMs = expectedMs,
                keepPassThroughAfterComplete = keepPassThroughAfterComplete,
                isContinuation = true,
                cancelOnUserInput = cancelOnUserInput,
                terminationGesture = terminationGesture,
                onCancel = onCancel,
                onComplete = onComplete,
            ),
        )
        drain()
    }

    fun drainCancelledTapsInto(
        outCoords: FloatArray,
        includeNewTap: Boolean,
        newX: Float = 0f,
        newY: Float = 0f,
    ): Int {
        if (host.isUserTouchingOverlay() || cancelledTapTracker.size <= 0) return 0
        return cancelledTapTracker.drainForCoalescedTapInto(
            outCoords = outCoords,
            nowUptimeMs = clock.uptimeMillis(),
            includeNewTap = includeNewTap,
            newX = newX,
            newY = newY,
        )
    }

    private fun recordCancelledTapIfNeeded(item: QueuedGesture<G>) {
        if (item.isShortTap && !item.isCoalescedReplay && host.isUserTouchingOverlay()) {
            cancelledTapTracker.recordCancelledTap(item.tapX, item.tapY, clock.uptimeMillis())
        }
    }

    private fun handleGestureCancelled(item: QueuedGesture<G>) {
        runCatching { item.onCancel?.invoke() }
        recordCancelledTapIfNeeded(item)
        if (!item.cancelOnUserInput && !host.isCleanedUp && !host.isUserTouchingOverlay()) {
            host.onGestureCancelledWhileNotTouching()
        }
    }

    fun drain() {
        if (isDispatching) return
        val item = gestureQueue.removeFirstOrNull() ?: run {
            activeGestureItem = null
            host.scheduleTouchableRegionUpdate()
            host.flushPendingBoundsRebuild()
            return
        }
        isDispatching = true
        activeGestureItem = item
        val gen = ++gestureDispatchGen

        val api33FullPanel = host.isApi33FullPanelVisible
        if (api33FullPanel) {
            host.flushPinholeRegionNow(force = true)
        }
        if (api33FullPanel && host.areStartPointsCoveredByPinhole(item.startPoints)) {
            if (isPassThroughActive) {
                scheduler.removeCallbacks(delayedRestoreTouchRunnable)
                setOverlayTouchable(true)
            }
            val startInsidePanel = host.isAnyPointInsidePanel(item.startPoints)
            val settleDelayMs = if (startInsidePanel) {
                resolvePinholeSettleDelayMs(host.pinholeLastCommitUptimeMs, clock.uptimeMillis())
            } else {
                0L
            }

            cancelGestureWatchdog()
            val watchdogTimeout = resolveGestureWatchdogTimeoutMs(
                expectedMs = item.expectedMs,
                needsPassThrough = settleDelayMs > 0L,
                passThroughDelayMs = settleDelayMs,
            )
            val watchdog = Runnable {
                if (gestureDispatchGen != gen) return@Runnable
                gestureDispatchGen++
                activeGestureWatchdogRunnable = null
                pendingPassThroughDispatchRunnable?.let { scheduler.removeCallbacks(it) }
                pendingPassThroughDispatchRunnable = null
                scheduler.removeCallbacks(delayedRestoreTouchRunnable)
                activeGestureItem = null
                isDispatching = false
                setOverlayTouchable(true)
                host.scheduleTouchableRegionUpdate()
                if (!terminateOpenContinuationIfNeeded(deferDrain = gestureQueue.isNotEmpty())) {
                    drain()
                }
            }
            activeGestureWatchdogRunnable = watchdog
            scheduler.postDelayed(watchdog, watchdogTimeout)

            val runPinholeDispatch = Runnable {
                if (gestureDispatchGen != gen) return@Runnable
                pendingPassThroughDispatchRunnable = null
                val prevTermination = pendingContinuationTermination
                pendingContinuationTermination = item.terminationGesture
                val ok = runCatching {
                    executor.dispatch(
                        gesture = item.gesture,
                        onCompleted = {
                            if (gestureDispatchGen == gen) {
                                val completedGen = ++gestureDispatchGen
                                cancelGestureWatchdog()
                                activeGestureItem = null
                                isDispatching = false
                                runCatching { item.onComplete?.invoke() }
                                if (gestureDispatchGen == completedGen && !isDispatching) {
                                    val barrierActive = if (gestureQueue.isEmpty() || !gestureQueue.first().isContinuation) {
                                        terminateOpenContinuationIfNeeded(deferDrain = gestureQueue.isNotEmpty())
                                    } else {
                                        false
                                    }
                                    if (!barrierActive) {
                                        if (gestureQueue.isNotEmpty()) {
                                            drain()
                                        } else {
                                            host.scheduleTouchableRegionUpdate()
                                            host.flushPendingBoundsRebuild()
                                        }
                                    }
                                }
                            }
                        },
                        onCancelled = {
                            if (gestureDispatchGen == gen) {
                                val cancelledGen = ++gestureDispatchGen
                                cancelGestureWatchdog()
                                pendingContinuationTermination = null
                                activeGestureItem = null
                                isDispatching = false
                                handleGestureCancelled(item)
                                if (gestureDispatchGen == cancelledGen && !isDispatching) {
                                    if (gestureQueue.isNotEmpty()) {
                                        drain()
                                    } else {
                                        host.scheduleTouchableRegionUpdate()
                                        host.flushPendingBoundsRebuild()
                                    }
                                }
                            }
                        },
                    )
                }.getOrDefault(false)
                if (!ok && gestureDispatchGen == gen) {
                    val failedGen = ++gestureDispatchGen
                    cancelGestureWatchdog()
                    pendingContinuationTermination = if (item.isContinuation) prevTermination else null
                    activeGestureItem = null
                    isDispatching = false
                    runCatching { item.onCancel?.invoke() }
                    if (gestureDispatchGen == failedGen && !isDispatching) {
                        val barrierActive = terminateOpenContinuationIfNeeded(deferDrain = gestureQueue.isNotEmpty())
                        if (!barrierActive) {
                            if (gestureQueue.isNotEmpty()) {
                                drain()
                            } else {
                                host.scheduleTouchableRegionUpdate()
                                host.flushPendingBoundsRebuild()
                            }
                        }
                    }
                }
            }

            if (settleDelayMs <= 0L) {
                runPinholeDispatch.run()
            } else {
                pendingPassThroughDispatchRunnable = runPinholeDispatch
                scheduler.postDelayed(runPinholeDispatch, settleDelayMs)
            }
            return
        }

        // The moving window can cover an injection start between this check and DOWN.
        val needsPassThroughNow = host.isBallSnappingBack || host.isAnyPointInsidePanel(item.checkPoints)

        // 统一看门狗保护（覆盖穿透与直发两条路径）：若系统异常丢弃 GestureResultCallback，到期自动解锁队列并恢复面板可触摸
        cancelGestureWatchdog()
        val watchdogTimeout = resolveGestureWatchdogTimeoutMs(
            expectedMs = item.expectedMs,
            needsPassThrough = needsPassThroughNow,
            passThroughDelayMs = OVERLAY_PASS_THROUGH_DELAY_MS,
        )
        val watchdog = Runnable {
            if (gestureDispatchGen != gen) return@Runnable
            gestureDispatchGen++
            activeGestureWatchdogRunnable = null
            pendingPassThroughDispatchRunnable?.let { scheduler.removeCallbacks(it) }
            pendingPassThroughDispatchRunnable = null
            scheduler.removeCallbacks(delayedRestoreTouchRunnable)
            activeGestureItem = null
            isDispatching = false
            setOverlayTouchable(true)
            if (!terminateOpenContinuationIfNeeded(deferDrain = gestureQueue.isNotEmpty())) {
                drain()
            }
        }
        activeGestureWatchdogRunnable = watchdog
        scheduler.postDelayed(watchdog, watchdogTimeout)

        if (needsPassThroughNow && host.hasPanelWindow) {
            // 取消上一笔手势可能尚未执行的 20ms 恢复回调与等待派发任务，杜绝恢复竞态
            scheduler.removeCallbacks(delayedRestoreTouchRunnable)
            pendingPassThroughDispatchRunnable?.let { scheduler.removeCallbacks(it) }
            pendingPassThroughDispatchRunnable = null

            // 仅当上一次 FLAG_NOT_TOUCHABLE 已完成 50ms 窗口同步且仍处于穿透态时才可跳过等待
            val alreadySyncedNonTouchable = passThroughSynced &&
                isPassThroughActive &&
                host.isPanelFlagNotTouchable
            setOverlayTouchable(false)

            val runDispatch = Runnable {
                if (gestureDispatchGen != gen) return@Runnable
                pendingPassThroughDispatchRunnable = null
                if (host.hasPanelWindow && !host.isPanelFlagNotTouchable) {
                    val failedGen = ++gestureDispatchGen
                    cancelGestureWatchdog()
                    scheduler.removeCallbacks(delayedRestoreTouchRunnable)
                    setOverlayTouchable(true)
                    activeGestureItem = null
                    isDispatching = false
                    runCatching { item.onCancel?.invoke() }
                    if (gestureDispatchGen == failedGen && !isDispatching) {
                        if (!terminateOpenContinuationIfNeeded(deferDrain = gestureQueue.isNotEmpty())) {
                            drain()
                        }
                    }
                    return@Runnable
                }
                passThroughSynced = isPassThroughActive
                val prevTermination = pendingContinuationTermination
                pendingContinuationTermination = item.terminationGesture
                val ok = runCatching {
                    executor.dispatch(
                        gesture = item.gesture,
                        onCompleted = {
                            if (gestureDispatchGen == gen) {
                                val completedGen = ++gestureDispatchGen
                                cancelGestureWatchdog()
                                activeGestureItem = null
                                isDispatching = false
                                runCatching { item.onComplete?.invoke() }
                                if (gestureDispatchGen == completedGen) {
                                    val barrierActive = if (!isDispatching && (gestureQueue.isEmpty() || !gestureQueue.first().isContinuation)) {
                                        terminateOpenContinuationIfNeeded(deferDrain = gestureQueue.isNotEmpty())
                                    } else {
                                        false
                                    }
                                    if (!barrierActive && gestureQueue.isNotEmpty() && !isDispatching) {
                                        drain()
                                    }
                                    if (!barrierActive && gestureDispatchGen == completedGen && !isDispatching) {
                                        if (item.keepPassThroughAfterComplete) {
                                            // 续接回调未能启动下一笔手势：立即恢复可触摸，杜绝穿透态残留
                                            scheduler.removeCallbacks(delayedRestoreTouchRunnable)
                                            setOverlayTouchable(true)
                                            host.flushPendingBoundsRebuild()
                                        } else {
                                            // 延迟 20ms 恢复可触摸，确保注入手势的 UP 事件在底层应用中完全处理完毕
                                            scheduler.removeCallbacks(delayedRestoreTouchRunnable)
                                            scheduler.postDelayed(delayedRestoreTouchRunnable, RESTORE_TOUCH_DELAY_MS)
                                        }
                                    }
                                }
                            }
                        },
                        onCancelled = {
                            if (gestureDispatchGen == gen) {
                                val cancelledGen = ++gestureDispatchGen
                                cancelGestureWatchdog()
                                pendingContinuationTermination = null
                                scheduler.removeCallbacks(delayedRestoreTouchRunnable)
                                setOverlayTouchable(true)
                                activeGestureItem = null
                                isDispatching = false
                                handleGestureCancelled(item)
                                if (gestureDispatchGen == cancelledGen && !isDispatching) {
                                    drain()
                                }
                            }
                        },
                    )
                }.getOrDefault(false)
                if (!ok && gestureDispatchGen == gen) {
                    val failedGen = ++gestureDispatchGen
                    cancelGestureWatchdog()
                    pendingContinuationTermination = if (item.isContinuation) prevTermination else null
                    scheduler.removeCallbacks(delayedRestoreTouchRunnable)
                    setOverlayTouchable(true)
                    activeGestureItem = null
                    isDispatching = false
                    runCatching { item.onCancel?.invoke() }
                    if (gestureDispatchGen == failedGen && !isDispatching) {
                        if (!terminateOpenContinuationIfNeeded(deferDrain = gestureQueue.isNotEmpty())) {
                            drain()
                        }
                    }
                }
            }

            if (shouldSkipPassThroughDelay(alreadySyncedNonTouchable)) {
                // 面板已处于同步完成的 FLAG_NOT_TOUCHABLE（例如拖拽 continueStroke 续接或连续穿透点击），立即派发零间隙
                runDispatch.run()
            } else {
                pendingPassThroughDispatchRunnable = runDispatch
                scheduler.postDelayed(runDispatch, OVERLAY_PASS_THROUGH_DELAY_MS)
            }
        } else {
            // 光标在触控板外部，直接派发手势；若上一笔遗留了穿透恢复计时，立即恢复可触摸，
            // 绝不在直发手势期间保持 FLAG_NOT_TOUCHABLE。
            if (isPassThroughActive) {
                scheduler.removeCallbacks(delayedRestoreTouchRunnable)
                setOverlayTouchable(true)
            }
            val prevTermination = pendingContinuationTermination
            pendingContinuationTermination = item.terminationGesture
            val ok = runCatching {
                executor.dispatch(
                    gesture = item.gesture,
                    onCompleted = {
                        if (gestureDispatchGen == gen) {
                            val completedGen = ++gestureDispatchGen
                            cancelGestureWatchdog()
                            activeGestureItem = null
                            isDispatching = false
                            runCatching { item.onComplete?.invoke() }
                            if (gestureDispatchGen == completedGen && !isDispatching) {
                                val barrierActive = if (gestureQueue.isEmpty() || !gestureQueue.first().isContinuation) {
                                    terminateOpenContinuationIfNeeded(deferDrain = gestureQueue.isNotEmpty())
                                } else {
                                    false
                                }
                                if (!barrierActive) {
                                    drain()
                                }
                            }
                        }
                    },
                    onCancelled = {
                        if (gestureDispatchGen == gen) {
                            val cancelledGen = ++gestureDispatchGen
                            cancelGestureWatchdog()
                            pendingContinuationTermination = null
                            activeGestureItem = null
                            isDispatching = false
                            handleGestureCancelled(item)
                            if (gestureDispatchGen == cancelledGen && !isDispatching) {
                                drain()
                            }
                        }
                    },
                )
            }.getOrDefault(false)
            if (!ok && gestureDispatchGen == gen) {
                val failedGen = ++gestureDispatchGen
                cancelGestureWatchdog()
                pendingContinuationTermination = if (item.isContinuation) prevTermination else null
                activeGestureItem = null
                isDispatching = false
                runCatching { item.onCancel?.invoke() }
                if (gestureDispatchGen == failedGen && !isDispatching) {
                    if (!terminateOpenContinuationIfNeeded(deferDrain = gestureQueue.isNotEmpty())) {
                        drain()
                    }
                }
            }
        }
    }
}
