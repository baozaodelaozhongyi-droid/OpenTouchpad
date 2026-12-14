package io.github.opentouchpad.service

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.view.View
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator

internal fun resolveBallRestAlphaForTransition(
    isMiniBall: Boolean,
    ballRestingAlpha: Float,
): Float = if (isMiniBall) ballRestingAlpha else 1f

internal fun isPanelTransitionCollapsing(
    hasIncoming: Boolean,
    isIncomingMiniBall: Boolean,
): Boolean = !hasIncoming || isIncomingMiniBall

internal fun shouldAnimatePanelEntrance(
    animate: Boolean,
    hasOutgoing: Boolean,
    isMinimized: Boolean,
    hideFloatingBall: Boolean,
): Boolean {
    if (!animate) return false
    if (isMinimized && hideFloatingBall) return false
    return hasOutgoing || !isMinimized
}

internal interface PanelTransitionHost {
    val windowManager: WindowManager?
    val currentPanel: View?
    val currentPanelParams: WindowManager.LayoutParams?

    fun isMiniBall(view: View?): Boolean
    fun ballRestingAlpha(): Float
    fun onBeforeDetachPanelForTransition()
    fun clearCurrentPanelRefs()
}

/**
 * 触控板 ⇄ 悬浮球展开/收起过渡控制器：
 * 管理退场窗口剥离、双向中心缩放过渡动画、无动画缩放降级落位以及息屏/销毁期的安全退场回收。
 */
internal class PanelTransitionController(
    private val host: PanelTransitionHost,
) {
    companion object {
        private val TRANSITION_INTERPOLATOR = PathInterpolator(0.2f, 0f, 0f, 1f)
        private val OVERSHOOT_160 = OvershootInterpolator(1.6f)
    }

    internal class Outgoing(val view: View, val lp: WindowManager.LayoutParams) {
        var finished = false
    }

    var enteringWithTransition: Boolean = false

    private val runningOutgoing = mutableListOf<View>()

    val hasRunningOutgoing: Boolean
        get() = runningOutgoing.isNotEmpty()

    /** 把当前面板/悬浮球从状态里摘出来（窗口暂不移除），供退场动画使用。 */
    fun detachPanelForTransition(): Outgoing? {
        host.onBeforeDetachPanelForTransition()
        val v = host.currentPanel ?: return null
        val lp = host.currentPanelParams ?: return null
        // 退场期间不再接收触摸，避免误触
        val wm = host.windowManager ?: return null
        // If this fails, removePanel still owns the window and removes it without animating.
        if (!wm.trySetOverlayTouchable(v, lp, touchable = false)) return null
        host.clearCurrentPanelRefs()
        return Outgoing(v, lp)
    }

    fun finishOutgoing(o: Outgoing) {
        if (o.finished) return
        o.finished = true
        o.view.animate().setListener(null).cancel()
        // 先让最后一帧变成全透明并提交，再移除窗口，避免系统拿到一张半透明快照
        o.view.alpha = 0f
        o.view.visibility = View.INVISIBLE
        val wm = host.windowManager
        if (!o.view.isAttachedToWindow) {
            runningOutgoing.remove(o.view)
            wm?.let { runCatching { it.removeView(o.view) } }
            return
        }
        o.view.postOnAnimation {
            if (runningOutgoing.remove(o.view) || o.view.isAttachedToWindow) {
                host.windowManager?.let { runCatching { it.removeView(o.view) } }
            }
        }
    }

    /** 当前所有退场中的窗口立即移除（服务销毁、息屏、重建时调用）。 */
    fun cancelTransitions(immediate: Boolean = false) {
        val wm = host.windowManager
        runningOutgoing.toList().forEach { v ->
            v.animate().setListener(null).cancel()
            v.alpha = 0f
            v.visibility = View.INVISIBLE
            if (wm != null) {
                if (immediate) {
                    runCatching { wm.removeViewImmediate(v) }.onFailure { runCatching { wm.removeView(v) } }
                } else {
                    runCatching { wm.removeView(v) }
                }
            }
        }
        runningOutgoing.clear()
    }

    /**
     * 面板 ⇄ 悬浮球：两者都朝对方所在的位置缩放。
     * 收起：面板缩向悬浮球并淡出，悬浮球从小弹出；展开：悬浮球缩小淡出，面板从悬浮球方向长出来。
     * 系统关闭动画时长缩放时直接落位，杜绝新窗口滞留在透明可触摸状态。
     */
    fun playTransition(o: Outgoing) {
        val incoming = host.currentPanel
        val inLp = host.currentPanelParams
        val incomingIsBall = host.isMiniBall(incoming)
        val targetAlpha = resolveBallRestAlphaForTransition(incomingIsBall, host.ballRestingAlpha())
        runningOutgoing += o.view
        if (!ValueAnimator.areAnimatorsEnabled()) {
            finishOutgoing(o)
            if (incoming != null) {
                incoming.alpha = targetAlpha
                incoming.scaleX = 1f
                incoming.scaleY = 1f
            }
            return
        }
        // 两个窗口中心点（屏幕坐标）
        val outW = o.view.width.takeIf { it > 0 } ?: o.lp.width
        val outH = o.view.height.takeIf { it > 0 } ?: o.lp.height
        val outCx = o.lp.x + outW / 2f
        val outCy = o.lp.y + outH / 2f
        val collapsing = isPanelTransitionCollapsing(hasIncoming = incoming != null, isIncomingMiniBall = incomingIsBall)

        // 退场：朝新窗口中心缩放
        val toward = if (inLp != null) {
            val inW = if (inLp.width > 0) inLp.width else outW
            val inH = if (inLp.height > 0) inLp.height else outH
            (inLp.x + inW / 2f) to (inLp.y + inH / 2f)
        } else outCx to outCy
        o.view.pivotX = (toward.first - o.lp.x).coerceIn(0f, outW.toFloat())
        o.view.pivotY = (toward.second - o.lp.y).coerceIn(0f, outH.toFloat())
        o.view.animate()
            .scaleX(if (collapsing) 0.2f else 0.6f)
            .scaleY(if (collapsing) 0.2f else 0.6f)
            .alpha(0f)
            .setDuration(if (collapsing) 220L else 140L)
            .setInterpolator(TRANSITION_INTERPOLATOR)
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    finishOutgoing(o)
                }

                override fun onAnimationCancel(animation: Animator) {
                    finishOutgoing(o)
                }
            })
            .start()

        if (incoming == null || inLp == null) return
        incoming.alpha = 0f
        incoming.scaleX = if (collapsing) 0.4f else 0.2f
        incoming.scaleY = incoming.scaleX
        incoming.post {
            if (host.currentPanel !== incoming) {
                return@post
            }
            if (!ValueAnimator.areAnimatorsEnabled()) {
                incoming.scaleX = 1f
                incoming.scaleY = 1f
                incoming.alpha = targetAlpha
                return@post
            }
            // 新窗口从旧窗口中心方向长出来
            incoming.pivotX = (outCx - inLp.x).coerceIn(0f, incoming.width.toFloat())
            incoming.pivotY = (outCy - inLp.y).coerceIn(0f, incoming.height.toFloat())
            incoming.animate()
                .scaleX(1f).scaleY(1f).alpha(targetAlpha)
                .setStartDelay(if (collapsing) 120L else 40L)
                .setDuration(if (collapsing) 200L else 260L)
                .setInterpolator(if (collapsing) OVERSHOOT_160 else TRANSITION_INTERPOLATOR)
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (host.currentPanel === incoming) {
                            incoming.scaleX = 1f
                            incoming.scaleY = 1f
                            incoming.alpha = targetAlpha
                        }
                    }

                    override fun onAnimationCancel(animation: Animator) {
                        if (host.currentPanel === incoming) {
                            incoming.scaleX = 1f
                            incoming.scaleY = 1f
                            incoming.alpha = targetAlpha
                        }
                    }
                })
                .start()
        }
    }

    /**
     * 无退场窗口时的纯入场过渡动画（例如启用「收起面板时隐藏悬浮球」后，
     * 软键盘收起自动还原或用户手动重新展开触控板）。
     */
    fun playEntrance() {
        val incoming = host.currentPanel ?: return
        val incomingIsBall = host.isMiniBall(incoming)
        val targetAlpha = resolveBallRestAlphaForTransition(incomingIsBall, host.ballRestingAlpha())
        if (!ValueAnimator.areAnimatorsEnabled()) {
            incoming.alpha = targetAlpha
            incoming.scaleX = 1f
            incoming.scaleY = 1f
            return
        }
        incoming.alpha = 0f
        incoming.scaleX = if (incomingIsBall) 0.4f else 0.72f
        incoming.scaleY = incoming.scaleX
        incoming.post {
            if (host.currentPanel !== incoming) {
                return@post
            }
            if (!ValueAnimator.areAnimatorsEnabled()) {
                incoming.scaleX = 1f
                incoming.scaleY = 1f
                incoming.alpha = targetAlpha
                return@post
            }
            incoming.pivotX = incoming.width / 2f
            incoming.pivotY = incoming.height / 2f
            incoming.animate()
                .scaleX(1f).scaleY(1f).alpha(targetAlpha)
                .setDuration(if (incomingIsBall) 200L else 240L)
                .setInterpolator(if (incomingIsBall) OVERSHOOT_160 else TRANSITION_INTERPOLATOR)
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (host.currentPanel === incoming) {
                            incoming.scaleX = 1f
                            incoming.scaleY = 1f
                            incoming.alpha = targetAlpha
                        }
                    }

                    override fun onAnimationCancel(animation: Animator) {
                        if (host.currentPanel === incoming) {
                            incoming.scaleX = 1f
                            incoming.scaleY = 1f
                            incoming.alpha = targetAlpha
                        }
                    }
                })
                .start()
        }
    }
}
