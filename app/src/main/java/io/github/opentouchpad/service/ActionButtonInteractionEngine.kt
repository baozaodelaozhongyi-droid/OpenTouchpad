package io.github.opentouchpad.service

import io.github.opentouchpad.isButtonReleaseWithinHitTarget
import kotlin.math.hypot

/** A different child view can own each pointer. Cancellation unregisters the press synchronously. */
internal class ActiveButtonPresses {
    private val active = mutableSetOf<ActionButtonInteractionEngine>()
    val size: Int get() = active.size

    fun register(button: ActionButtonInteractionEngine) { active.add(button) }
    fun unregister(button: ActionButtonInteractionEngine) { active.remove(button) }

    fun cancelAll() {
        if (active.isEmpty()) return
        active.toList().forEach { it.resetState(releaseVisual = true) }
    }
}

internal interface ActionButtonInteractionHost {
    val isPassThroughActive: Boolean
    val isLongPressCustomizeEnabled: Boolean
    val longPressCustomizeHoldMs: Long
    val isButtonActive: Boolean

    val presses: ActiveButtonPresses
    fun onPressedVisualChanged(pressed: Boolean)
    fun onApplyPressReleaseVisual()
    fun onPerformClick()
    fun onLongPressTriggered()
    fun onExecuteClickAction()
    fun onAfterTouchEnded()
}

/**
 * 纯 JVM 可测的普通功能键触摸/长按/点击状态机：
 * - 触摸抬起仅在合法点击时触发 [ActionButtonInteractionHost.onPerformClick]（由标准 `setOnClickListener` 回调 [onClick] 执行业务动作与翻页）；
 * - 严格防护长按、取消、拖出、穿透、失活/退役旧按钮与多指重复抬起，保证一次点击仅执行一次。
 */
internal class ActionButtonInteractionEngine(
    private val host: ActionButtonInteractionHost,
    private val scheduler: GestureDispatchScheduler,
    private val slopPx: Float,
    private val onZoomHold: ((canContinue: () -> Boolean) -> Unit)? = null,
) {
    companion object {
        const val INVALID_POINTER_ID = -1
        const val ZOOM_HOLD_MS = 350L
    }

    var isDown: Boolean = false
        private set

    var longPressFired: Boolean = false
        private set

    var retired: Boolean = false
        private set

    var activePointerId: Int = INVALID_POINTER_ID
        private set

    private var downRawX: Float = 0f
    private var downRawY: Float = 0f
    private var btnScreenLeft: Int = 0
    private var btnScreenTop: Int = 0
    private var btnWidth: Int = 0
    private var btnHeight: Int = 0

    private var longPressGen: Int = 0
    private var pendingLongPressRunnable: Runnable? = null

    private fun cancelLongPressTimer() {
        longPressGen++
        pendingLongPressRunnable?.let { scheduler.removeCallbacks(it) }
        pendingLongPressRunnable = null
    }

    private fun scheduleLongPressTimer(holdMs: Long) {
        cancelLongPressTimer()
        val expectedGen = longPressGen
        val task = Runnable {
            if (longPressGen != expectedGen) return@Runnable
            pendingLongPressRunnable = null
            if (retired || !isDown || host.isPassThroughActive || !host.isButtonActive) return@Runnable
            longPressFired = true
            isDown = false
            activePointerId = INVALID_POINTER_ID
            host.presses.unregister(this)
            host.onPressedVisualChanged(false)
            host.onApplyPressReleaseVisual()
            if (onZoomHold != null) {
                onZoomHold.invoke { longPressGen == expectedGen && !retired && host.isButtonActive }
            } else {
                host.onLongPressTriggered()
            }
        }
        pendingLongPressRunnable = task
        scheduler.postDelayed(task, holdMs.coerceAtLeast(0L))
    }

    fun resetState(releaseVisual: Boolean) {
        cancelLongPressTimer()
        isDown = false
        activePointerId = INVALID_POINTER_ID
        host.presses.unregister(this)
        longPressFired = false
        host.onPressedVisualChanged(false)
        if (releaseVisual) {
            host.onApplyPressReleaseVisual()
        }
    }

    fun retire() {
        if (retired) return
        retired = true
        resetState(releaseVisual = false)
    }

    fun onDetached() {
        resetState(releaseVisual = false)
    }

    fun onPassThroughTouchEvent(isUpOrCancel: Boolean, isMove: Boolean, isPressed: Boolean): Boolean {
        if (isUpOrCancel) {
            if (isDown || isPressed || (onZoomHold != null && longPressFired)) {
                resetState(releaseVisual = true)
                host.onAfterTouchEnded()
                return true
            }
        } else if (isMove) {
            if (isDown) return true
        }
        return false
    }

    fun onTouchDown(
        pointerId: Int,
        rawX: Float,
        rawY: Float,
        screenLeft: Int,
        screenTop: Int,
        width: Int,
        height: Int,
    ): Boolean {
        if (retired || host.isPassThroughActive || !host.isButtonActive) return false
        btnScreenLeft = screenLeft
        btnScreenTop = screenTop
        btnWidth = width
        btnHeight = height
        activePointerId = pointerId
        downRawX = rawX
        downRawY = rawY
        isDown = true
        host.presses.register(this)
        longPressFired = false
        host.onPressedVisualChanged(true)
        if (onZoomHold != null) {
            scheduleLongPressTimer(ZOOM_HOLD_MS)
        } else if (host.isLongPressCustomizeEnabled) {
            scheduleLongPressTimer(host.longPressCustomizeHoldMs)
        }
        return true
    }

    fun onTouchMove(rawX: Float, rawY: Float): Boolean {
        if (retired || !isDown || activePointerId == INVALID_POINTER_ID) return false
        val dx = rawX - downRawX
        val dy = rawY - downRawY
        val inside = isButtonReleaseWithinHitTarget(
            rawX, rawY,
            downRawX, downRawY,
            btnScreenLeft, btnScreenTop, btnWidth, btnHeight,
            slopPx,
        )
        if (!inside || (onZoomHold == null && hypot(dx, dy) > slopPx * 2f)) {
            cancelLongPressTimer()
            if (!inside) {
                host.onPressedVisualChanged(false)
            }
        } else {
            host.onPressedVisualChanged(true)
        }
        return inside
    }

    fun onTouchUp(rawX: Float, rawY: Float) {
        cancelLongPressTimer()
        val wasDown = isDown
        val wasLongPressed = longPressFired
        isDown = false
        activePointerId = INVALID_POINTER_ID
        host.presses.unregister(this)
        longPressFired = false
        host.onPressedVisualChanged(false)
        host.onApplyPressReleaseVisual()
        if (!retired && !wasLongPressed && wasDown && !host.isPassThroughActive && host.isButtonActive) {
            val inside = isButtonReleaseWithinHitTarget(
                rawX, rawY,
                downRawX, downRawY,
                btnScreenLeft, btnScreenTop, btnWidth, btnHeight,
                slopPx,
            )
            if (inside) {
                host.onPerformClick()
            }
        }
        host.onAfterTouchEnded()
    }

    /** 注入接管时按钮已释放，保留当前长按代数供系统续接，后续新按压或退役会使其失效。 */
    fun onZoomInjectionCancel() {
        longPressFired = false
        host.onAfterTouchEnded()
    }

    fun onTouchCancel() {
        resetState(releaseVisual = true)
        host.onAfterTouchEnded()
    }

    fun onUnhandledUpWhenIdle() {
        activePointerId = INVALID_POINTER_ID
        host.onAfterTouchEnded()
    }

    /** 标准 `OnClickListener` 入口：仅在按钮活跃、未退役、未触发长按且非穿透态时执行业务动作与翻页。 */
    fun onClick(): Boolean {
        if (retired || longPressFired || host.isPassThroughActive || !host.isButtonActive) {
            return false
        }
        host.onExecuteClickAction()
        return true
    }
}
