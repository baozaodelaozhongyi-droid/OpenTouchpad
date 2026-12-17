package io.github.opentouchpad.service

import android.view.Choreographer

internal interface OverlayFrameScheduler {
    fun postFrame(callback: Runnable)
    fun removeFrame(callback: Runnable)
}

internal class ChoreographerFrameScheduler : OverlayFrameScheduler {
    private var pendingCallback: Runnable? = null

    private val frameCallback = Choreographer.FrameCallback {
        val cb = pendingCallback
        pendingCallback = null
        cb?.run()
    }

    override fun postFrame(callback: Runnable) {
        pendingCallback = callback
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    override fun removeFrame(callback: Runnable) {
        if (pendingCallback === callback) {
            pendingCallback = null
        }
        runCatching { Choreographer.getInstance().removeFrameCallback(frameCallback) }
    }
}

internal fun interface PanelResizeConsumer {
    fun apply(widthPx: Int, extraHeightDp: Int): Boolean
}

internal enum class WindowFlushOutcome {
    APPLIED,
    NO_OP,
    RETRY,
}

/**
 * VSync 合并提交 WindowManager.updateViewLayout 与悬浮球拉扯位移，
 * 消除 240Hz/360Hz 触控下的冗余 Binder IPC 风暴，热路径零堆分配；
 * 当窗口更新发生瞬态失败时在有限帧数内自动重排恢复，避免状态丢同步或无限空转。
 */
internal class OverlayLayoutBatcher(
    private val onFlushCursor: () -> Boolean,
    private val onFlushRing: () -> Boolean,
    private val onFlushPanel: () -> WindowFlushOutcome,
    private val onFlushHintPill: () -> Boolean,
    private val onFlushBallHubPull: (tx: Float, ty: Float) -> Unit,
    private val shouldFlushTouchableRegion: (hasPendingRegion: Boolean, panelMovedOrResized: Boolean) -> Boolean,
    private val onFlushTouchableRegion: (panelMovedOrResized: Boolean) -> Unit,
    private val frameScheduler: OverlayFrameScheduler = ChoreographerFrameScheduler(),
    private val onResize: PanelResizeConsumer = PanelResizeConsumer { _, _ -> false },
) {
    companion object {
        const val MAX_RETRY_FRAMES = 3
    }

    private var pendingCursorLayout = false
    private var pendingRingLayout = false
    private var pendingPanelLayout = false
    private var pendingWidthPx = 0
    private var pendingExtraHeightDp = 0
    private var pendingHintPillLayout = false
    private var pendingTouchableRegionUpdate = false
    private var pendingBallHubPull = false
    private var pendingBallHubPullX = 0f
    private var pendingBallHubPullY = 0f
    private var layoutFlushScheduled = false

    private var cursorRetryCount = 0
    private var ringRetryCount = 0
    private var panelRetryCount = 0
    private var hintPillRetryCount = 0

    private val frameRunnable = Runnable {
        layoutFlushScheduled = false
        flushNow()
    }

    fun markCursorDirty() {
        pendingCursorLayout = true
        cursorRetryCount = 0
    }

    fun clearCursorDirty() {
        pendingCursorLayout = false
        cursorRetryCount = 0
    }

    fun hasPendingCursor(): Boolean = pendingCursorLayout

    fun markRingDirty() {
        pendingRingLayout = true
        ringRetryCount = 0
    }

    fun clearRingDirty() {
        pendingRingLayout = false
        ringRetryCount = 0
    }

    fun scheduleResize(widthPx: Int, extraHeightDp: Int) {
        pendingWidthPx = widthPx
        pendingExtraHeightDp = extraHeightDp
        scheduleFlush()
    }

    fun markPanelDirty() {
        pendingPanelLayout = true
        panelRetryCount = 0
    }

    fun clearPanelDirty() {
        pendingWidthPx = 0
        pendingPanelLayout = false
        panelRetryCount = 0
    }

    fun hasPendingPanel(): Boolean = pendingPanelLayout || pendingWidthPx > 0

    fun consumePanelDirty(): Boolean {
        val hadPending = pendingPanelLayout
        pendingPanelLayout = false
        panelRetryCount = 0
        return hadPending
    }

    fun markHintPillDirty() {
        pendingHintPillLayout = true
        hintPillRetryCount = 0
    }

    fun clearHintPillDirty() {
        pendingHintPillLayout = false
        hintPillRetryCount = 0
    }

    fun markTouchableRegionDirty() {
        pendingTouchableRegionUpdate = true
    }

    fun clearTouchableRegionDirty() {
        pendingTouchableRegionUpdate = false
    }

    fun hasPendingTouchableRegion(): Boolean = pendingTouchableRegionUpdate

    fun scheduleBallHubPull(tx: Float, ty: Float) {
        pendingBallHubPullX = tx
        pendingBallHubPullY = ty
        pendingBallHubPull = true
        scheduleFlush()
    }

    fun clearBallHubPull() {
        pendingBallHubPull = false
        pendingBallHubPullX = 0f
        pendingBallHubPullY = 0f
    }

    fun isFlushScheduled(): Boolean = layoutFlushScheduled

    fun scheduleFlush() {
        if (layoutFlushScheduled) return
        layoutFlushScheduled = true
        frameScheduler.postFrame(frameRunnable)
    }

    fun flushNow() {
        if (layoutFlushScheduled) {
            layoutFlushScheduled = false
            frameScheduler.removeFrame(frameRunnable)
        }
        var panelMovedOrResized = false
        var needsRetry = false
        if (pendingCursorLayout) {
            pendingCursorLayout = false
            if (onFlushCursor()) {
                cursorRetryCount = 0
            } else if (cursorRetryCount < MAX_RETRY_FRAMES) {
                cursorRetryCount++
                pendingCursorLayout = true
                needsRetry = true
            } else {
                cursorRetryCount = 0
            }
        }
        if (pendingRingLayout) {
            pendingRingLayout = false
            if (onFlushRing()) {
                ringRetryCount = 0
            } else if (ringRetryCount < MAX_RETRY_FRAMES) {
                ringRetryCount++
                pendingRingLayout = true
                needsRetry = true
            } else {
                ringRetryCount = 0
            }
        }
        // 同批次先生成最后一次缩放的布局，再提交窗口和触摸区域，不额外延迟一帧。
        if (pendingWidthPx > 0) {
            val width = pendingWidthPx
            pendingWidthPx = 0
            if (onResize.apply(width, pendingExtraHeightDp)) markPanelDirty()
        }
        if (pendingPanelLayout) {
            pendingPanelLayout = false
            when (onFlushPanel()) {
                WindowFlushOutcome.APPLIED -> {
                    panelRetryCount = 0
                    panelMovedOrResized = true
                }
                WindowFlushOutcome.NO_OP -> {
                    panelRetryCount = 0
                }
                WindowFlushOutcome.RETRY -> {
                    if (panelRetryCount < MAX_RETRY_FRAMES) {
                        panelRetryCount++
                        pendingPanelLayout = true
                        needsRetry = true
                    } else {
                        panelRetryCount = 0
                    }
                }
            }
        }
        if (pendingHintPillLayout) {
            pendingHintPillLayout = false
            if (onFlushHintPill()) {
                hintPillRetryCount = 0
            } else if (hintPillRetryCount < MAX_RETRY_FRAMES) {
                hintPillRetryCount++
                pendingHintPillLayout = true
                needsRetry = true
            } else {
                hintPillRetryCount = 0
            }
        }
        if (pendingBallHubPull) {
            pendingBallHubPull = false
            onFlushBallHubPull(pendingBallHubPullX, pendingBallHubPullY)
        }
        if (shouldFlushTouchableRegion(pendingTouchableRegionUpdate, panelMovedOrResized)) {
            onFlushTouchableRegion(panelMovedOrResized)
        }
        if (needsRetry) {
            scheduleFlush()
        }
    }

    fun cancelAll() {
        if (layoutFlushScheduled) {
            layoutFlushScheduled = false
            frameScheduler.removeFrame(frameRunnable)
        }
        pendingCursorLayout = false
        pendingRingLayout = false
        pendingWidthPx = 0
        pendingPanelLayout = false
        pendingHintPillLayout = false
        pendingTouchableRegionUpdate = false
        pendingBallHubPull = false
        pendingBallHubPullX = 0f
        pendingBallHubPullY = 0f
        cursorRetryCount = 0
        ringRetryCount = 0
        panelRetryCount = 0
        hintPillRetryCount = 0
    }
}

/**
 * Pure-JVM tracker comparing the last cursor window origin successfully committed to WindowManager
 * against the desired logical cursor origin. Prevents visual/logical cursor desynchronization when
 * a batched Choreographer layout flush is cancelled by screen-off or `onInterrupt()`.
 */
internal class CursorLayoutCommitTracker {
    private var committedX: Int = Int.MIN_VALUE
    private var committedY: Int = Int.MIN_VALUE
    private var desynced: Boolean = false

    val isDesynced: Boolean
        get() = desynced

    fun reset() {
        committedX = Int.MIN_VALUE
        committedY = Int.MIN_VALUE
        desynced = false
    }

    fun onCommitted(x: Int, y: Int) {
        committedX = x
        committedY = y
        desynced = false
    }

    fun markDesynced() {
        desynced = true
    }

    fun needsUpdate(paramX: Int, paramY: Int, targetX: Int, targetY: Int): Boolean =
        desynced || paramX != targetX || paramY != targetY || committedX != targetX || committedY != targetY
}
