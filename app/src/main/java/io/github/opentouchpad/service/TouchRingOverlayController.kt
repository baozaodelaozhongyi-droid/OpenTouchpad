package io.github.opentouchpad.service

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.view.Gravity
import android.view.WindowManager
import io.github.opentouchpad.TouchRingView
import io.github.opentouchpad.computeSparkWindowSizePx
import kotlin.math.roundToInt

/**
 * Pure-JVM idle-removal coordinator for the touch-ring overlay:
 * - Never busy-polls every 10s while drag-lock / custom-swipe is active;
 * - Re-arms idle removal on [release] when the ring is already idle and no longer busy;
 * - On screen-off, immediately removes the overlay when not dragging and guarantees zero timers when dragging.
 */
internal class TouchRingIdleController(
    private val scheduler: GestureDispatchScheduler,
    private val isRingAttached: () -> Boolean,
    private val isRingIdle: () -> Boolean,
    private val isBusy: () -> Boolean,
    private val onClearRing: () -> Unit,
    private val onReleaseRing: () -> Unit,
    private val onRemoveRing: () -> Unit,
    private val idleRemoveDelayMs: Long = 10_000L,
) {
    private val removeIdleRunnable = Runnable { removeIfIdle() }

    fun scheduleIdleRemoval() {
        scheduler.removeCallbacks(removeIdleRunnable)
        if (isRingAttached()) {
            scheduler.postDelayed(removeIdleRunnable, idleRemoveDelayMs)
        }
    }

    fun cancelIdleRemoval() {
        scheduler.removeCallbacks(removeIdleRunnable)
    }

    fun onRingBecameIdle() {
        if (isRingAttached() && isRingIdle() && !isBusy()) {
            scheduleIdleRemoval()
        } else {
            cancelIdleRemoval()
        }
    }

    fun release() {
        if (!isRingAttached()) return
        onReleaseRing()
        if (isRingIdle() && !isBusy()) {
            scheduleIdleRemoval()
        }
    }

    fun clear() {
        if (!isRingAttached()) return
        if (isRingIdle()) {
            if (!isBusy()) scheduleIdleRemoval() else cancelIdleRemoval()
        } else {
            onClearRing()
            if (isBusy()) {
                cancelIdleRemoval()
            } else if (isRingIdle()) {
                scheduleIdleRemoval()
            }
        }
    }

    fun removeIfIdle() {
        if (!isRingAttached() || !isRingIdle()) return
        if (!isBusy()) onRemoveRing()
    }

    fun onScreenOff(isDragging: Boolean) {
        cancelIdleRemoval()
        if (!isDragging) {
            onRemoveRing()
        } else {
            if (isRingAttached()) onClearRing()
            cancelIdleRemoval()
        }
    }
}

/**
 * 光标点击/长按视觉光环悬浮窗控制器：
 * - 复用单个不可触摸窗口（零反复 add/remove）；
 * - 空闲 10s 后自动移除窗口释放 GPU Surface 内存；
 * - 息屏、切为悬浮球、横屏自动隐藏及系统内存紧缩时按安全条件回收。
 */
internal class TouchRingOverlayController(
    private val context: Context,
    private val handler: Handler,
    private val windowManagerProvider: () -> WindowManager?,
    private val dpToPx: (Int) -> Int,
    private val isEnabled: () -> Boolean,
    private val isBusy: () -> Boolean,
    private val resolveAccentColor: () -> Int,
    private val isConservePower: () -> Boolean,
    private val onMarkLayoutDirty: () -> Unit,
    private val onClearLayoutDirty: () -> Unit,
    private val onWindowMutated: () -> Unit = {},
) {
    companion object {
        /** 反馈光环最大扩散半径（dp）：适配旋转光弧与四散三角粒子比例。 */
        private const val TOUCH_RING_RADIUS_DP = 16
        /** 点击特效视图空闲后自动释放悬浮窗的延迟（毫秒），避免长驻空闲 Surface 占用内存。 */
        private const val TOUCH_RING_IDLE_REMOVE_DELAY_MS = 10_000L
    }

    private var touchRing: TouchRingView? = null
    private var touchRingParams: WindowManager.LayoutParams? = null
    private var touchRingNeedsRaise: Boolean = false

    internal val viewForTest: TouchRingView? get() = touchRing

    private val idleController = TouchRingIdleController(
        scheduler = HandlerGestureDispatchScheduler(handler),
        isRingAttached = { touchRing != null },
        isRingIdle = { touchRing?.isIdle == true },
        isBusy = isBusy,
        onClearRing = { touchRing?.clear() },
        onReleaseRing = { touchRing?.release() },
        onRemoveRing = ::remove,
        idleRemoveDelayMs = TOUCH_RING_IDLE_REMOVE_DELAY_MS,
    )

    private fun canShow(staticGuide: Boolean): Boolean {
        if (isEnabled() && (staticGuide || ValueAnimator.areAnimatorsEnabled())) return true
        if (touchRing != null) remove()
        return false
    }

    private fun applyCutoutMode(lp: WindowManager.LayoutParams) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    /** 常驻的反馈圆环窗口（透明、不可触摸，空闲时自动隐藏并超时回收），只移动位置，不反复 add/remove。 */
    private fun ensureTouchRing(): TouchRingView? {
        val wm = windowManagerProvider() ?: return null
        touchRing?.let { v ->
            touchRingParams?.let { lp ->
                if (touchRingNeedsRaise) {
                    touchRingNeedsRaise = false
                    runCatching { wm.removeViewImmediate(v) }
                    if (runCatching { wm.addView(v, lp) }.isFailure) {
                        v.onIdleListener = null
                        v.clear()
                        touchRing = null
                        touchRingParams = null
                        return null
                    }
                }
                return v
            }
        }
        val density = context.resources.displayMetrics.density
        val radius = dpToPx(TOUCH_RING_RADIUS_DP).toFloat()
        val stroke = 2.6f * density
        // 预留充分空间容纳旋转光弧外扩光晕与四散三角粒子火花，确保不发生窗口边缘裁切
        val size = computeSparkWindowSizePx(radius, stroke, density)
        val v = TouchRingView(context).apply {
            accent = resolveAccentColor()
            maxRadius = radius
            strokeWidthPx = stroke
            conservePower = isConservePower()
            onIdleListener = { idleController.onRingBecameIdle() }
        }
        val lp = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            @SuppressLint("RtlHardcoded")
            val topLeft = Gravity.TOP or Gravity.LEFT
            gravity = topLeft
            windowAnimations = 0
            applyCutoutMode(this)
            x = -size
            y = -size
        }
        if (runCatching { wm.addView(v, lp) }.isFailure) return null
        onWindowMutated()
        touchRingNeedsRaise = false
        touchRing = v
        touchRingParams = lp
        return v
    }

    private fun updateRingLayoutOrRecover(wm: WindowManager, v: TouchRingView, lp: WindowManager.LayoutParams): Boolean {
        if (runCatching { wm.updateViewLayout(v, lp) }.isSuccess) {
            return true
        }
        if (!v.isAttachedToWindow) {
            if (runCatching { wm.addView(v, lp) }.isSuccess) {
                return true
            }
            remove()
            return true
        }
        return false
    }

    private fun move(x: Float, y: Float, staticGuide: Boolean = false) {
        if (!canShow(staticGuide)) return
        idleController.cancelIdleRemoval()
        val v = ensureTouchRing() ?: return
        val lp = touchRingParams ?: return
        val nx = x.roundToInt() - lp.width / 2
        val ny = y.roundToInt() - lp.height / 2
        if (lp.x == nx && lp.y == ny) return
        val oldX = lp.x
        val oldY = lp.y
        lp.x = nx
        lp.y = ny
        v.offsetParticles((oldX - nx).toFloat(), (oldY - ny).toFloat())
        onClearLayoutDirty()
        val wm = windowManagerProvider()
        if (wm != null && !updateRingLayoutOrRecover(wm, v, lp)) {
            onMarkLayoutDirty()
        }
    }

    /**
     * 光标处点击 / 长按的视觉反馈：圆环从内向外展开，结束时从外向内收缩消失。
     * [holdMs] < 250 视为点击，否则圆环保持展开直到按住结束。
     */
    fun show(x: Float, y: Float, holdMs: Long = 0L) {
        move(x, y)
        val v = touchRing ?: return
        if (holdMs >= 250) v.press(holdMs) else v.tap()
    }

    /** Keep the window at the anchor. Aiming needs no WindowManager updates. */
    fun previewDrag(startX: Float, startY: Float, x: Float, y: Float) {
        if (touchRing?.aiming != true || touchRingNeedsRaise) {
            move(startX, startY, staticGuide = true)
            touchRing?.pressUntilRelease()
        }
        touchRing?.aimAt(
            (x.roundToInt() - startX.roundToInt()).toFloat(),
            (y.roundToInt() - startY.roundToInt()).toFloat(),
        )
    }

    fun release() {
        idleController.release()
    }

    fun clear() {
        onClearLayoutDirty()
        idleController.clear()
    }

    fun markNeedsRaise() {
        if (touchRing != null) {
            touchRingNeedsRaise = true
        }
    }

    fun updateAccent(color: Int) {
        touchRing?.accent = color
    }

    fun setConservePower(conserve: Boolean) {
        touchRing?.conservePower = conserve
    }

    fun flushLayoutUpdate(): Boolean {
        val wm = windowManagerProvider() ?: return true
        val p = touchRingParams ?: return true
        val v = touchRing ?: return true
        return updateRingLayoutOrRecover(wm, v, p)
    }

    fun removeIfIdle() {
        idleController.removeIfIdle()
    }

    fun cancelIdleRemoval() {
        idleController.cancelIdleRemoval()
    }

    fun onScreenOff(isDragging: Boolean) {
        idleController.onScreenOff(isDragging)
    }

    fun removeGuide() {
        if (touchRing?.aiming == true) remove()
    }

    fun onTrimMemory(level: Int, isFullPanelVisible: Boolean, isBusy: Boolean) {
        if (!isFullPanelVisible || level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            val ring = touchRing ?: return
            if (ring.aiming || (ring.isIdle && !isBusy)) remove()
        }
    }

    fun remove() {
        idleController.cancelIdleRemoval()
        onClearLayoutDirty()
        touchRingNeedsRaise = false
        val wm = windowManagerProvider()
        touchRing?.let { v ->
            v.onIdleListener = null
            v.clear()
            if (wm != null) {
                runCatching { wm.removeViewImmediate(v) }.onFailure { runCatching { wm.removeView(v) } }
                onWindowMutated()
            }
        }
        touchRing = null
        touchRingParams = null
    }

    fun destroy() {
        remove()
    }
}
