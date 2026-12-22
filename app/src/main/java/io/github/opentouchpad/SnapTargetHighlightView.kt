package io.github.opentouchpad

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Lightweight hardware-accelerated rounded target halo for iPadOS-style pointer assist.
 * Frames the active small clickable control without obscuring its label/icon,
 * visually distinguishing direct hover vs. edge-capture readiness and flashing briefly on tap.
 */
internal class SnapTargetHighlightView(context: Context) : View(context) {

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val innerRect = RectF()
    private val rimRect = RectF()

    var accent: Int = 0xFFC96442.toInt()
        set(value) {
            if (field == value) return
            field = value
            if (visibility == VISIBLE) invalidate()
        }

    var paddingPx: Float = 0f
        set(value) {
            val safe = value.coerceAtLeast(0f)
            if (field == safe) return
            field = safe
            if (visibility == VISIBLE) invalidate()
        }

    var edgeCapture: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (visibility == VISIBLE) invalidate()
        }

    private var presence: Float = 0f
    private var clickFlash: Float = 0f
    private var showing: Boolean = false
    private var fadeAnim: ValueAnimator? = null
    private var pulseAnim: ValueAnimator? = null

    internal val isShowingForTest: Boolean get() = showing && visibility == VISIBLE
    internal val clickFlashForTest: Float get() = clickFlash

    init {
        background = null
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = GONE
    }

    fun showHighlight(isEdgeCapture: Boolean) {
        edgeCapture = isEdgeCapture
        val wasShowing = showing && visibility == VISIBLE && presence >= 0.99f
        showing = true
        visibility = VISIBLE
        if (wasShowing) {
            invalidate()
            return
        }
        cancelFadeAnim()
        if (!ValueAnimator.areAnimatorsEnabled()) {
            presence = 1f
            invalidate()
            return
        }
        // Seed initial opacity so frame 0 renders immediately without a 1-frame empty flash.
        presence = maxOf(presence, 0.25f)
        invalidate()
        fadeAnim = ValueAnimator.ofFloat(presence, 1f).apply {
            duration = FADE_IN_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                presence = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    fun hideHighlight(immediate: Boolean = false) {
        showing = false
        cancelFadeAnim()
        if (immediate || !ValueAnimator.areAnimatorsEnabled() || presence <= 0.01f) {
            cancelPulseAnim()
            presence = 0f
            clickFlash = 0f
            visibility = GONE
            return
        }
        fadeAnim = ValueAnimator.ofFloat(presence, 0f).apply {
            duration = FADE_OUT_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                presence = it.animatedValue as Float
                invalidate()
            }
            addListener(
                object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (!showing) {
                            presence = 0f
                            clickFlash = 0f
                            visibility = GONE
                        }
                    }
                },
            )
            start()
        }
    }

    fun pulseClick() {
        if (!showing || visibility != VISIBLE) return
        cancelPulseAnim()
        if (!ValueAnimator.areAnimatorsEnabled()) {
            clickFlash = 0f
            invalidate()
            return
        }
        clickFlash = 1f
        invalidate()
        pulseAnim = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = CLICK_PULSE_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                clickFlash = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    fun clear() {
        showing = false
        cancelFadeAnim()
        cancelPulseAnim()
        presence = 0f
        clickFlash = 0f
        visibility = GONE
    }

    private fun cancelFadeAnim() {
        fadeAnim?.cancel()
        fadeAnim = null
    }

    private fun cancelPulseAnim() {
        pulseAnim?.cancel()
        pulseAnim = null
    }

    override fun onDetachedFromWindow() {
        clear()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (visibility != VISIBLE || presence <= 0.01f) return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 2f || h <= 2f) return

        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        val inset = (paddingPx - density).coerceAtLeast(density * 1.5f)
        val left = inset.coerceAtMost(w * 0.4f)
        val top = inset.coerceAtMost(h * 0.4f)
        val right = (w - left).coerceAtLeast(left + 1f)
        val bottom = (h - top).coerceAtLeast(top + 1f)
        innerRect.set(left, top, right, bottom)

        val innerMin = min(innerRect.width(), innerRect.height())
        val radius = min(12f * density, innerMin * 0.30f).coerceAtLeast(4f * density)

        val fillAlpha = ((if (edgeCapture) 0.16f else 0.12f) + 0.22f * clickFlash) * presence
        fillPaint.color = withAlpha(accent, fillAlpha)
        canvas.drawRoundRect(innerRect, radius, radius, fillPaint)

        val haloAlpha = ((if (edgeCapture) 0.28f else 0.18f) + 0.24f * clickFlash) * presence
        haloPaint.strokeWidth = (if (edgeCapture) 4.4f else 3.4f) * density
        haloPaint.color = withAlpha(accent, haloAlpha)
        canvas.drawRoundRect(innerRect, radius, radius, haloPaint)

        val strokeAlpha = ((if (edgeCapture) 0.92f else 0.78f) + 0.08f * clickFlash) * presence
        strokePaint.strokeWidth = (if (edgeCapture) 2.2f else 1.8f) * density
        strokePaint.color = withAlpha(accent, strokeAlpha)
        canvas.drawRoundRect(innerRect, radius, radius, strokePaint)

        val rimInset = strokePaint.strokeWidth * 0.55f
        rimRect.set(
            innerRect.left + rimInset,
            innerRect.top + rimInset,
            (innerRect.right - rimInset).coerceAtLeast(innerRect.left + 1f),
            (innerRect.bottom - rimInset).coerceAtLeast(innerRect.top + 1f),
        )
        rimPaint.strokeWidth = 0.85f * density
        rimPaint.color = withAlpha(Color.WHITE, (0.34f + 0.30f * clickFlash) * presence)
        canvas.drawRoundRect(rimRect, (radius - rimInset).coerceAtLeast(2f), (radius - rimInset).coerceAtLeast(2f), rimPaint)
    }

    private fun withAlpha(color: Int, alpha: Float): Int {
        val a = (alpha.coerceIn(0f, 1f) * 255f).roundToInt()
        return (a shl 24) or (color and 0x00FFFFFF)
    }

    private companion object {
        private const val FADE_IN_MS = 100L
        private const val FADE_OUT_MS = 120L
        private const val CLICK_PULSE_MS = 170L
    }
}
