package io.github.opentouchpad.service

import io.github.opentouchpad.CONFIG_BOUNDS_SETTLE_DELAY_MS
import io.github.opentouchpad.UNLOCK_BOUNDS_SETTLE_DELAY_MS
import io.github.opentouchpad.WAKE_BOUNDS_SETTLE_DELAYS_MS
import io.github.opentouchpad.shouldRebuildPanelForDisplayState

internal data class DisplaySyncSnapshot(
    val screenW: Int,
    val screenH: Int,
    val isLandscape: Boolean,
    val displayRotation: Int,
    val metricsChanged: Boolean,
    val lastPanelScreenW: Int,
    val lastPanelScreenH: Int,
    val lastPanelLandscape: Boolean,
    val lastPanelDisplayRotation: Int,
    val landscapeAutoHidden: Boolean,
    val expectedAutoHidden: Boolean,
    val attachedWindowRotation: Int = displayRotation,
    val isBallWindowOutOfBounds: Boolean = false,
)

internal interface DisplayStateSyncHost {
    val isReady: Boolean
    val isDestroyed: Boolean
    val isScreenOff: Boolean
    val isInteracting: Boolean
    val hasPendingKeyboardMinimizeSync: Boolean

    fun refreshDisplayMetrics(): DisplaySyncSnapshot
    fun onMetricsChanged(screenW: Int, screenH: Int)
    fun onRebuildPanelForSync(landscape: Boolean, syncKeyboardAfter: Boolean)
    fun onDeferRotationVisibility(landscape: Boolean)
    fun onRelayoutAttachedBallOnWake()
    fun onFlushKeyboardMinimizeSync()
    fun onInteractionIdle()
}

/**
 * 纯 JVM 可测的屏幕方向 / 尺寸 / 息屏唤醒 / 解锁同步协调器：
 * - 息屏期间拦截所有配置变更与窗口回调，绝不重建窗口或污染坐标，而是标记待重建并在亮屏后按实时 Display 校正；
 * - 息屏若打断尚未触发的 120ms 配置兜底校验，自动保留待重建标记，避免旧横屏尺寸残留；
 * - 亮屏与解锁后安排有界延迟校正并在下次息屏/销毁时彻底取消，保证息屏零定时唤醒；
 * - 手势/触摸交互期间延后窗口重建至交互空闲后的下一消息循环，杜绝手势中途拆窗。
 */
internal class DisplayStateSyncEngine(
    private val host: DisplayStateSyncHost,
    private val scheduler: GestureDispatchScheduler,
    private val configSettleDelayMs: Long = CONFIG_BOUNDS_SETTLE_DELAY_MS,
    private val unlockSettleDelayMs: Long = UNLOCK_BOUNDS_SETTLE_DELAY_MS,
    private val wakeSettleDelaysMs: LongArray = WAKE_BOUNDS_SETTLE_DELAYS_MS,
) {
    var pendingBoundsRebuild: Boolean = false
        private set

    private var deferredBoundsCheckPending: Boolean = false
    private var wakeBoundsSettleStep: Int = 0

    val isDeferredCheckPending: Boolean
        get() = deferredBoundsCheckPending

    private val deferredBoundsCheckRunnable = Runnable {
        deferredBoundsCheckPending = false
        if (host.isDestroyed || host.isScreenOff) {
            pendingBoundsRebuild = true
            return@Runnable
        }
        val rebuildNow = !host.isInteracting
        syncBoundsIfChanged(rebuildNow = rebuildNow)
        if (rebuildNow) {
            flushPendingRebuild()
        }
    }

    private val wakeBoundsSettleRunnable: Runnable = object : Runnable {
        override fun run() {
            if (host.isDestroyed || host.isScreenOff) {
                wakeBoundsSettleStep = 0
                return
            }
            val rebuildNow = !host.isInteracting
            syncBoundsIfChanged(rebuildNow = rebuildNow)
            if (rebuildNow) {
                flushPendingRebuild()
            }
            val nextStep = wakeBoundsSettleStep + 1
            if (nextStep < wakeSettleDelaysMs.size) {
                wakeBoundsSettleStep = nextStep
                val deltaMs = (wakeSettleDelaysMs[nextStep] - wakeSettleDelaysMs[nextStep - 1])
                    .coerceAtLeast(16L)
                scheduler.postDelayed(this, deltaMs)
            } else {
                wakeBoundsSettleStep = 0
            }
        }
    }

    private val flushBoundsRebuildRunnable = Runnable {
        if (host.isDestroyed || host.isInteracting || host.isScreenOff) return@Runnable
        if (pendingBoundsRebuild) {
            pendingBoundsRebuild = false
            val snapshot = host.refreshDisplayMetrics()
            host.onMetricsChanged(snapshot.screenW, snapshot.screenH)
            host.onRebuildPanelForSync(landscape = snapshot.isLandscape, syncKeyboardAfter = true)
        } else if (host.hasPendingKeyboardMinimizeSync) {
            host.onFlushKeyboardMinimizeSync()
        }
    }

    fun onPanelRebuildStarted() {
        pendingBoundsRebuild = false
        scheduler.removeCallbacks(flushBoundsRebuildRunnable)
    }

    fun markPendingBoundsRebuild() {
        if (!host.isDestroyed) {
            pendingBoundsRebuild = true
        }
    }

    fun requestPanelRebuild() {
        if (!host.isReady || host.isDestroyed) return
        pendingBoundsRebuild = true
        flushPendingRebuild()
    }

    fun syncBoundsIfChanged(rebuildNow: Boolean): Boolean {
        if (!host.isReady || host.isDestroyed) return false
        if (host.isScreenOff) {
            pendingBoundsRebuild = true
            return false
        }
        val snapshot = host.refreshDisplayMetrics()
        val panelDesynced = isSnapshotDesynced(snapshot)
        if (snapshot.metricsChanged) {
            host.onMetricsChanged(snapshot.screenW, snapshot.screenH)
        }
        if (snapshot.metricsChanged || panelDesynced) {
            if (rebuildNow && !host.isInteracting && !host.isScreenOff) {
                pendingBoundsRebuild = false
                scheduler.removeCallbacks(flushBoundsRebuildRunnable)
                host.onRebuildPanelForSync(landscape = snapshot.isLandscape, syncKeyboardAfter = false)
                return true
            } else {
                pendingBoundsRebuild = true
            }
        }
        return false
    }

    fun onConfigurationChanged(
        refreshWithNewConfig: () -> DisplaySyncSnapshot,
        extraVisualChanged: () -> Boolean,
    ) {
        cancelDeferredChecks(preservePendingOnDeferred = false)
        if (host.isDestroyed || !host.isReady) return
        if (host.isScreenOff) {
            pendingBoundsRebuild = true
            return
        }
        val snapshot = refreshWithNewConfig()
        host.onMetricsChanged(snapshot.screenW, snapshot.screenH)
        val visualChanged = isSnapshotDesynced(snapshot) || extraVisualChanged()
        if (visualChanged) {
            if (host.isInteracting) {
                pendingBoundsRebuild = true
                host.onDeferRotationVisibility(snapshot.isLandscape)
            } else {
                pendingBoundsRebuild = false
                scheduler.removeCallbacks(flushBoundsRebuildRunnable)
                host.onRebuildPanelForSync(landscape = snapshot.isLandscape, syncKeyboardAfter = false)
            }
        }
        scheduleDeferredCheck(configSettleDelayMs)
    }

    fun onOverlayWindowConfigurationChanged() {
        if (!host.isReady || host.isDestroyed) return
        if (host.isScreenOff) {
            pendingBoundsRebuild = true
            return
        }
        val rebuildNow = !host.isInteracting
        syncBoundsIfChanged(rebuildNow = rebuildNow)
        scheduleDeferredCheck(configSettleDelayMs)
    }

    fun onScreenOff() {
        cancelDeferredChecks(preservePendingOnDeferred = true)
        scheduler.removeCallbacks(flushBoundsRebuildRunnable)
    }

    fun onInterrupt() {
        cancelDeferredChecks(preservePendingOnDeferred = true)
        scheduler.removeCallbacks(flushBoundsRebuildRunnable)
    }

    fun onScreenOn(): Boolean {
        if (host.isDestroyed) return false
        val rebuilt = syncBoundsIfChanged(rebuildNow = true)
        val hadPendingRebuild = pendingBoundsRebuild
        flushPendingRebuild()
        if (!rebuilt && !hadPendingRebuild && !host.isInteracting && !host.isScreenOff) {
            host.onRelayoutAttachedBallOnWake()
        }
        scheduleWakeSettleChecks()
        return rebuilt
    }

    fun onUserPresent(): Boolean {
        if (host.isDestroyed || host.isScreenOff) return false
        val rebuilt = syncBoundsIfChanged(rebuildNow = true)
        val hadPendingRebuild = pendingBoundsRebuild
        flushPendingRebuild()
        if (!rebuilt && !hadPendingRebuild && !host.isInteracting) {
            host.onRelayoutAttachedBallOnWake()
        }
        scheduleDeferredCheck(unlockSettleDelayMs)
        return rebuilt
    }

    fun flushPendingRebuild() {
        if (host.isDestroyed || host.isScreenOff || host.isInteracting) return
        host.onInteractionIdle()
        if (!pendingBoundsRebuild && !host.hasPendingKeyboardMinimizeSync) return
        scheduler.removeCallbacks(flushBoundsRebuildRunnable)
        scheduler.post(flushBoundsRebuildRunnable)
    }

    fun destroy() {
        cancelDeferredChecks(preservePendingOnDeferred = false)
        scheduler.removeCallbacks(flushBoundsRebuildRunnable)
        pendingBoundsRebuild = false
    }

    private fun isSnapshotDesynced(snapshot: DisplaySyncSnapshot): Boolean =
        shouldRebuildPanelForDisplayState(
            screenW = snapshot.screenW,
            screenH = snapshot.screenH,
            isLandscape = snapshot.isLandscape,
            displayRotation = snapshot.displayRotation,
            lastPanelScreenW = snapshot.lastPanelScreenW,
            lastPanelScreenH = snapshot.lastPanelScreenH,
            lastPanelLandscape = snapshot.lastPanelLandscape,
            lastPanelDisplayRotation = snapshot.lastPanelDisplayRotation,
            landscapeAutoHidden = snapshot.landscapeAutoHidden,
            expectedAutoHidden = snapshot.expectedAutoHidden,
            attachedWindowRotation = snapshot.attachedWindowRotation,
            isBallWindowOutOfBounds = snapshot.isBallWindowOutOfBounds,
        )

    private fun scheduleDeferredCheck(delayMs: Long) {
        if (host.isDestroyed || host.isScreenOff) {
            pendingBoundsRebuild = true
            return
        }
        scheduler.removeCallbacks(deferredBoundsCheckRunnable)
        deferredBoundsCheckPending = true
        scheduler.postDelayed(deferredBoundsCheckRunnable, delayMs)
    }

    private fun scheduleWakeSettleChecks() {
        if (host.isDestroyed || host.isScreenOff || wakeSettleDelaysMs.isEmpty()) return
        scheduler.removeCallbacks(wakeBoundsSettleRunnable)
        wakeBoundsSettleStep = 0
        scheduler.postDelayed(wakeBoundsSettleRunnable, wakeSettleDelaysMs[0])
    }

    private fun cancelDeferredChecks(preservePendingOnDeferred: Boolean) {
        if (preservePendingOnDeferred && deferredBoundsCheckPending) {
            pendingBoundsRebuild = true
        }
        deferredBoundsCheckPending = false
        wakeBoundsSettleStep = 0
        scheduler.removeCallbacks(deferredBoundsCheckRunnable)
        scheduler.removeCallbacks(wakeBoundsSettleRunnable)
    }
}
