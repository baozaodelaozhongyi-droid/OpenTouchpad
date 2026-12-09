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

/**
 * VSync 合并提交 WindowManager.updateViewLayout 与悬浮球拉扯位移，
 * 消除 240Hz/360Hz 触控下的冗余 Binder IPC 风暴，热路径零堆分配。
 */
internal class OverlayLayoutBatcher(
    private val onFlushCursor: () -> Unit,
    private val onFlushRing: () -> Unit,
    private val onFlushPanel: () -> Boolean,
    private val onFlushHintPill: () -> Unit,
    private val onFlushBallHubPull: (tx: Float, ty: Float) -> Unit,
    private val shouldFlushTouchableRegion: (hasPendingRegion: Boolean, panelMovedOrResized: Boolean) -> Boolean,
    private val onFlushTouchableRegion: (panelMovedOrResized: Boolean) -> Unit,
    private val frameScheduler: OverlayFrameScheduler = ChoreographerFrameScheduler(),
) {
    private var pendingCursorLayout = false
    private var pendingRingLayout = false
    private var pendingPanelLayout = false
    private var pendingHintPillLayout = false
    private var pendingTouchableRegionUpdate = false
    private var pendingBallHubPull = false
    private var pendingBallHubPullX = 0f
    private var pendingBallHubPullY = 0f
    private var layoutFlushScheduled = false

    private val frameRunnable = Runnable {
        layoutFlushScheduled = false
        flushNow()
    }

    fun markCursorDirty() {
        pendingCursorLayout = true
    }

    fun clearCursorDirty() {
        pendingCursorLayout = false
    }

    fun markRingDirty() {
        pendingRingLayout = true
    }

    fun clearRingDirty() {
        pendingRingLayout = false
    }

    fun markPanelDirty() {
        pendingPanelLayout = true
    }

    fun clearPanelDirty() {
        pendingPanelLayout = false
    }

    fun hasPendingPanel(): Boolean = pendingPanelLayout

    fun consumePanelDirty(): Boolean {
        val hadPending = pendingPanelLayout
        pendingPanelLayout = false
        return hadPending
    }

    fun markHintPillDirty() {
        pendingHintPillLayout = true
    }

    fun clearHintPillDirty() {
        pendingHintPillLayout = false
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
        if (pendingCursorLayout) {
            pendingCursorLayout = false
            onFlushCursor()
        }
        if (pendingRingLayout) {
            pendingRingLayout = false
            onFlushRing()
        }
        if (pendingPanelLayout) {
            pendingPanelLayout = false
            panelMovedOrResized = onFlushPanel()
        }
        if (pendingHintPillLayout) {
            pendingHintPillLayout = false
            onFlushHintPill()
        }
        if (pendingBallHubPull) {
            pendingBallHubPull = false
            onFlushBallHubPull(pendingBallHubPullX, pendingBallHubPullY)
        }
        if (shouldFlushTouchableRegion(pendingTouchableRegionUpdate, panelMovedOrResized)) {
            onFlushTouchableRegion(panelMovedOrResized)
        }
    }

    fun cancelAll() {
        if (layoutFlushScheduled) {
            layoutFlushScheduled = false
            frameScheduler.removeFrame(frameRunnable)
        }
        pendingCursorLayout = false
        pendingRingLayout = false
        pendingPanelLayout = false
        pendingHintPillLayout = false
        pendingTouchableRegionUpdate = false
        pendingBallHubPull = false
        pendingBallHubPullX = 0f
        pendingBallHubPullY = 0f
    }
}
