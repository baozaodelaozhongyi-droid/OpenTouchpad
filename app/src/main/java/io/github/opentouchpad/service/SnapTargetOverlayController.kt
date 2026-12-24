package io.github.opentouchpad.service

import android.annotation.SuppressLint
import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.view.Gravity
import android.view.WindowManager
import io.github.opentouchpad.SnapRect
import io.github.opentouchpad.SnapTargetHighlightView
import io.github.opentouchpad.computeSnapHighlightWindowBounds

/**
 * Reusable accessibility overlay window for the iPadOS-style target highlight halo:
 * - Tightly sized to the active small clickable target + glow padding (zero full-screen overdraw);
 * - Single non-touchable hardware-accelerated window repositioned in place;
 * - Auto-removes after idle timeout, screen-off, suspend, or memory trim.
 */
internal class SnapTargetOverlayController(
    private val context: Context,
    private val handler: Handler,
    private val windowManagerProvider: () -> WindowManager?,
    private val dpToPx: (Int) -> Int,
    private val resolveAccentColor: () -> Int,
    private val onWindowAttached: () -> Unit,
    private val onWindowRemoved: () -> Unit = {},
    private val onWindowBoundsUpdated: () -> Unit = {},
) {
    companion object {
        private const val HIGHLIGHT_PADDING_DP = 6
        private const val IDLE_REMOVE_DELAY_MS = 8_000L
    }

    private var highlightView: SnapTargetHighlightView? = null
    private var highlightParams: WindowManager.LayoutParams? = null
    private var currentTarget: SnapRect? = null
    private var currentEdgeCapture: Boolean = false
    private var visible: Boolean = false

    private val idleRemoveRunnable = Runnable {
        if (!visible) remove()
    }

    internal val viewForTest: SnapTargetHighlightView? get() = highlightView
    internal val currentTargetRectForTest: SnapRect? get() = if (visible) currentTarget else null
    internal val isEdgeCaptureForTest: Boolean get() = visible && currentEdgeCapture

    private fun applyCutoutMode(lp: WindowManager.LayoutParams) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    private fun ensureView(bounds: SnapRect, paddingPx: Int): SnapTargetHighlightView? {
        highlightView?.let { return it }
        val wm = windowManagerProvider() ?: return null
        val v = SnapTargetHighlightView(context).apply {
            accent = resolveAccentColor()
            this.paddingPx = paddingPx.toFloat()
        }
        val lp = WindowManager.LayoutParams(
            bounds.width.coerceAtLeast(1),
            bounds.height.coerceAtLeast(1),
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
            x = bounds.left
            y = bounds.top
        }
        if (runCatching { wm.addView(v, lp) }.isFailure) return null
        highlightView = v
        highlightParams = lp
        onWindowAttached()
        return v
    }

    fun showTarget(target: SnapRect, edgeCapture: Boolean) {
        if (target.isEmpty) {
            hide()
            return
        }
        handler.removeCallbacks(idleRemoveRunnable)
        if (visible && currentTarget == target && currentEdgeCapture == edgeCapture) {
            return
        }
        val paddingPx = dpToPx(HIGHLIGHT_PADDING_DP).coerceAtLeast(1)
        val bounds = computeSnapHighlightWindowBounds(target, paddingPx)
        val newlyCreated = highlightView == null
        val v = ensureView(bounds, paddingPx) ?: return
        val lp = highlightParams ?: return
        v.paddingPx = paddingPx.toFloat()

        val layoutChanged = lp.x != bounds.left ||
            lp.y != bounds.top ||
            lp.width != bounds.width ||
            lp.height != bounds.height
        if (!newlyCreated && layoutChanged) {
            lp.x = bounds.left
            lp.y = bounds.top
            lp.width = bounds.width.coerceAtLeast(1)
            lp.height = bounds.height.coerceAtLeast(1)
            val wm = windowManagerProvider()
            if (wm != null) {
                if (runCatching { wm.updateViewLayout(v, lp) }.isSuccess) {
                    onWindowBoundsUpdated()
                } else if (!v.isAttachedToWindow) {
                    if (runCatching { wm.addView(v, lp) }.isFailure) {
                        remove()
                        return
                    }
                    onWindowAttached()
                }
            }
        }
        currentTarget = target
        currentEdgeCapture = edgeCapture
        visible = true
        v.showHighlight(isEdgeCapture = edgeCapture)
    }

    fun hide(immediate: Boolean = false) {
        currentTarget = null
        currentEdgeCapture = false
        if (!visible && highlightView == null) return
        visible = false
        highlightView?.hideHighlight(immediate = immediate)
        handler.removeCallbacks(idleRemoveRunnable)
        if (highlightView != null) {
            handler.postDelayed(idleRemoveRunnable, IDLE_REMOVE_DELAY_MS)
        }
    }

    fun pulseClick() {
        if (visible) highlightView?.pulseClick()
    }

    fun updateAccent(color: Int) {
        highlightView?.accent = color
    }

    fun onScreenOff() {
        remove()
    }

    fun onTrimMemory(level: Int, isFullPanelVisible: Boolean) {
        if (!isFullPanelVisible || (!visible && level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)) {
            remove()
        }
    }

    fun remove() {
        handler.removeCallbacks(idleRemoveRunnable)
        visible = false
        currentTarget = null
        currentEdgeCapture = false
        val wm = windowManagerProvider()
        highlightView?.let { v ->
            v.clear()
            if (wm != null) {
                runCatching { wm.removeViewImmediate(v) }.onFailure { runCatching { wm.removeView(v) } }
                onWindowRemoved()
            }
        }
        highlightView = null
        highlightParams = null
    }

    fun destroy() {
        remove()
    }
}
