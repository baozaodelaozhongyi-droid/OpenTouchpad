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

    private var enteringView: View? = null
    private val runningOutgoing = mutableListOf<View>()

    val hasRunningOutgoing: Boolean
        get() = runningOutgoing.isNotEmpty()

    /** 把当前面板/悬浮球从状态里摘出来（窗口暂不移除），供退场动画使用。 */
    fun detachPanelForTransition(): Outgoing? {
        cancelEntrance(settle = false)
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
        cancelEntrance()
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
        o.view.animate().setListener(null).cancel()
        o.view.animate()
            .setStartDelay(0L)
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
        startEntrance(incoming, incomingIsBall, outCx - inLp.x, outCy - inLp.y)
    }

    /** 无退场窗时从中心展开。 */
    fun playEntrance() {
        val incoming = host.currentPanel ?: return
        startEntrance(incoming, host.isMiniBall(incoming))
    }

    // 入场完成后释放根视图的动画器，避免菜单和下次退场继承监听器、延迟或插值器。
    private fun settleEntrance(view: View) {
        enteringView = null
        view.animate().setListener(null).setStartDelay(0L).setInterpolator(null)
        if (view !== host.currentPanel) return
        view.scaleX = 1f
        view.scaleY = 1f
        view.alpha = resolveBallRestAlphaForTransition(host.isMiniBall(view), host.ballRestingAlpha())
    }

    fun cancelEntrance(settle: Boolean = true) {
        val view = enteringView ?: return
        enteringView = null
        view.animate().setListener(null).setStartDelay(0L).cancel()
        if (settle) settleEntrance(view)
    }

    private fun startEntrance(view: View, ball: Boolean, fromX: Float? = null, fromY: Float? = null) {
        enteringView = view
        if (!ValueAnimator.areAnimatorsEnabled()) {
            settleEntrance(view)
            return
        }
        val paired = fromX != null
        view.alpha = 0f
        view.scaleX = when {
            ball -> 0.4f
            paired -> 0.2f
            else -> 0.72f
        }
        view.scaleY = view.scaleX
        view.post {
            if (enteringView !== view || host.currentPanel !== view) return@post
            if (!ValueAnimator.areAnimatorsEnabled()) {
                settleEntrance(view)
                return@post
            }
            view.pivotX = fromX?.coerceIn(0f, view.width.toFloat()) ?: view.width / 2f
            view.pivotY = fromY?.coerceIn(0f, view.height.toFloat()) ?: view.height / 2f
            view.animate()
                .scaleX(1f).scaleY(1f)
                .alpha(resolveBallRestAlphaForTransition(ball, host.ballRestingAlpha()))
                .setStartDelay(if (!paired) 0L else if (ball) 120L else 40L)
                .setDuration(if (ball) 200L else if (paired) 260L else 240L)
                .setInterpolator(if (ball) OVERSHOOT_160 else TRANSITION_INTERPOLATOR)
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (enteringView === view) settleEntrance(view)
                    }
                })
                .start()
        }
    }
}
