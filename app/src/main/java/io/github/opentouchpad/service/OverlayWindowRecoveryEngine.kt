package io.github.opentouchpad.service

internal enum class OverlayRecoveryTarget {
    PANEL,
    CURSOR,
}

internal data class OverlayRecoveryEnvironment(
    val destroyed: Boolean,
    val screenOff: Boolean,
    val landscapeAutoHidden: Boolean,
    val minimized: Boolean,
    val hideFloatingBall: Boolean,
    val interacting: Boolean,
    val hasPanelWindow: Boolean,
    val isFullPanelVisible: Boolean,
    val hasCursorWindow: Boolean,
)

internal fun isPanelWindowRequired(env: OverlayRecoveryEnvironment): Boolean =
    !env.destroyed &&
        !env.screenOff &&
        !env.landscapeAutoHidden &&
        !(env.minimized && env.hideFloatingBall)

internal fun isCursorWindowRequired(env: OverlayRecoveryEnvironment): Boolean =
    !env.destroyed &&
        !env.screenOff &&
        !env.landscapeAutoHidden &&
        !env.minimized &&
        env.isFullPanelVisible

/**
 * 纯 JVM 可测的悬浮窗（完整面板 / 悬浮球 / 光标）有限延迟恢复协调器：
 * - 初建、光标提层或重挂失败后按退避序列有限次延迟恢复，达到上限即停止，避免无限重试；
 * - 通过单调代数屏蔽过期定时回调；
 * - 恢复前检查窗口是否已挂载避免重复窗口；
 * - 面板未成功挂载时同步隐藏/取消光标，杜绝孤立光标；
 * - 严格尊重横屏自动隐藏、收起隐藏悬浮球、息屏、服务销毁与正在交互状态。
 */
internal class OverlayWindowRecoveryEngine(
    private val scheduler: GestureDispatchScheduler,
    private val readEnvironment: () -> OverlayRecoveryEnvironment,
    private val onRecoverPanel: () -> Boolean,
    private val onRecoverCursor: () -> Boolean,
    private val onHideOrphanCursor: () -> Unit = {},
    private val retryDelaysMs: LongArray = DEFAULT_RETRY_DELAYS_MS,
) {
    companion object {
        val DEFAULT_RETRY_DELAYS_MS: LongArray = longArrayOf(150L, 350L, 750L)
    }

    private class SlotState {
        var generation: Int = 0
        var attemptsUsed: Int = 0
        var pendingRunnable: Runnable? = null
        var deferredUntilIdle: Boolean = false
    }

    private val panelSlot = SlotState()
    private val cursorSlot = SlotState()
    private var destroyed: Boolean = false

    val maxRetryAttempts: Int
        get() = retryDelaysMs.size

    fun attemptsUsed(target: OverlayRecoveryTarget): Int = slotFor(target).attemptsUsed

    fun isScheduled(target: OverlayRecoveryTarget): Boolean = slotFor(target).pendingRunnable != null

    fun isDeferredUntilIdle(target: OverlayRecoveryTarget): Boolean = slotFor(target).deferredUntilIdle

    fun isPending(target: OverlayRecoveryTarget): Boolean {
        val slot = slotFor(target)
        return slot.pendingRunnable != null || slot.deferredUntilIdle
    }

    fun onBeginAttempt(target: OverlayRecoveryTarget, fromRecovery: Boolean) {
        if (destroyed) return
        val slot = slotFor(target)
        clearPendingTimer(slot)
        slot.deferredUntilIdle = false
        if (!fromRecovery) {
            slot.attemptsUsed = 0
        }
    }

    fun onSucceeded(target: OverlayRecoveryTarget) {
        val slot = slotFor(target)
        clearPendingTimer(slot)
        slot.deferredUntilIdle = false
        slot.attemptsUsed = 0
    }

    fun onFailure(target: OverlayRecoveryTarget) {
        if (destroyed) return
        val env = readEnvironment()
        if (target == OverlayRecoveryTarget.PANEL && !env.isFullPanelVisible) {
            onHideOrphanCursor()
            cancel(OverlayRecoveryTarget.CURSOR)
        }
        if (!isTargetEligibleForRecovery(target, env)) {
            cancel(target)
            return
        }
        val slot = slotFor(target)
        if (slot.pendingRunnable != null || slot.deferredUntilIdle) {
            return
        }
        if (slot.attemptsUsed >= maxRetryAttempts) {
            return
        }
        if (env.interacting) {
            slot.deferredUntilIdle = true
            return
        }
        scheduleSlot(target, slot)
    }

    fun onInteractionIdle() {
        if (destroyed) return
        val env = readEnvironment()
        if (env.destroyed || env.screenOff || env.interacting) return
        resumeIfDeferred(OverlayRecoveryTarget.PANEL, env)
        resumeIfDeferred(OverlayRecoveryTarget.CURSOR, env)
    }

    fun recoverMissingOnResume() {
        if (destroyed) return
        val env = readEnvironment()
        if (env.destroyed || env.screenOff || env.interacting) return
        if (isPanelWindowRequired(env) && !env.hasPanelWindow && !isPending(OverlayRecoveryTarget.PANEL)) {
            panelSlot.attemptsUsed = 0
            val ok = onRecoverPanel()
            if (ok) {
                onSucceeded(OverlayRecoveryTarget.PANEL)
            } else {
                onFailure(OverlayRecoveryTarget.PANEL)
            }
        }
        val afterPanelEnv = readEnvironment()
        if (isCursorWindowRequired(afterPanelEnv) && !afterPanelEnv.hasCursorWindow && !isPending(OverlayRecoveryTarget.CURSOR)) {
            cursorSlot.attemptsUsed = 0
            val ok = onRecoverCursor()
            if (ok) {
                onSucceeded(OverlayRecoveryTarget.CURSOR)
            } else {
                onFailure(OverlayRecoveryTarget.CURSOR)
            }
        }
    }

    fun cancel(target: OverlayRecoveryTarget) {
        val slot = slotFor(target)
        clearPendingTimer(slot)
        slot.deferredUntilIdle = false
        slot.attemptsUsed = 0
    }

    fun cancelAll() {
        cancel(OverlayRecoveryTarget.PANEL)
        cancel(OverlayRecoveryTarget.CURSOR)
    }

    fun destroy() {
        destroyed = true
        cancelAll()
    }

    private fun slotFor(target: OverlayRecoveryTarget): SlotState = when (target) {
        OverlayRecoveryTarget.PANEL -> panelSlot
        OverlayRecoveryTarget.CURSOR -> cursorSlot
    }

    private fun isTargetEligibleForRecovery(
        target: OverlayRecoveryTarget,
        env: OverlayRecoveryEnvironment,
    ): Boolean = when (target) {
        OverlayRecoveryTarget.PANEL -> isPanelWindowRequired(env) && !env.hasPanelWindow
        OverlayRecoveryTarget.CURSOR -> isCursorWindowRequired(env) && !env.hasCursorWindow
    }

    private fun resumeIfDeferred(
        target: OverlayRecoveryTarget,
        env: OverlayRecoveryEnvironment,
    ) {
        val slot = slotFor(target)
        if (!slot.deferredUntilIdle) return
        if (!isTargetEligibleForRecovery(target, env)) {
            cancel(target)
            return
        }
        if (slot.attemptsUsed >= maxRetryAttempts) {
            slot.deferredUntilIdle = false
            return
        }
        slot.deferredUntilIdle = false
        scheduleSlot(target, slot)
    }

    private fun clearPendingTimer(slot: SlotState) {
        slot.generation++
        slot.pendingRunnable?.let { scheduler.removeCallbacks(it) }
        slot.pendingRunnable = null
    }

    private fun scheduleSlot(target: OverlayRecoveryTarget, slot: SlotState) {
        if (retryDelaysMs.isEmpty()) return
        val delayIdx = slot.attemptsUsed.coerceIn(0, retryDelaysMs.lastIndex)
        val delayMs = retryDelaysMs[delayIdx].coerceAtLeast(0L)
        val expectedGen = ++slot.generation
        val task = Runnable {
            if (destroyed || slot.generation != expectedGen) return@Runnable
            slot.pendingRunnable = null
            val env = readEnvironment()
            if (env.destroyed || env.screenOff) {
                cancel(target)
                return@Runnable
            }
            if (target == OverlayRecoveryTarget.PANEL && env.hasPanelWindow) {
                onSucceeded(target)
                return@Runnable
            }
            if (target == OverlayRecoveryTarget.CURSOR && env.hasCursorWindow) {
                onSucceeded(target)
                return@Runnable
            }
            if (!isTargetEligibleForRecovery(target, env)) {
                cancel(target)
                return@Runnable
            }
            if (env.interacting) {
                slot.deferredUntilIdle = true
                return@Runnable
            }
            if (slot.attemptsUsed >= maxRetryAttempts) {
                return@Runnable
            }
            slot.attemptsUsed++
            val succeeded = when (target) {
                OverlayRecoveryTarget.PANEL -> onRecoverPanel()
                OverlayRecoveryTarget.CURSOR -> onRecoverCursor()
            }
            if (destroyed || slot.generation != expectedGen) return@Runnable
            if (succeeded) {
                onSucceeded(target)
            } else {
                val postEnv = readEnvironment()
                if (target == OverlayRecoveryTarget.PANEL && !postEnv.isFullPanelVisible) {
                    onHideOrphanCursor()
                    cancel(OverlayRecoveryTarget.CURSOR)
                }
                if (isTargetEligibleForRecovery(target, postEnv) && slot.attemptsUsed < maxRetryAttempts) {
                    if (postEnv.interacting) {
                        slot.deferredUntilIdle = true
                    } else {
                        scheduleSlot(target, slot)
                    }
                }
            }
        }
        slot.pendingRunnable = task
        scheduler.postDelayed(task, delayMs)
    }
}
