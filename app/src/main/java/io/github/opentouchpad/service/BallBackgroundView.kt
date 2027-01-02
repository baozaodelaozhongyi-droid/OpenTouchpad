package io.github.opentouchpad.service

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.view.View

/** Draws above the ripple, sharing the disc's position, opacity and swipe deformation. */
internal class BallBackgroundView(context: Context) : View(context) {
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val charge = BallChargeDisplay()

    fun setCharge(distance: Float, startMs: Long, dueMs: Long, continueHold: Boolean = false) {
        val smooth = isAttachedToWindow && ValueAnimator.areAnimatorsEnabled()
        if (charge.update(distance, startMs, dueMs, SystemClock.uptimeMillis(), smooth, continueHold)) invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = SystemClock.uptimeMillis()
        val progress = charge.progress(now)
        if (charge.needsFrame(now) && isAttachedToWindow && isShown) {
            val delay = charge.frameDelayMs(now)
            if (delay > 0) postInvalidateDelayed(delay) else postInvalidateOnAnimation()
        }
        if (progress <= 0f) return

        // Fit the existing 6% halo. The dark keyline keeps the light stroke
        // visible against both wallpaper and a light custom ball color.
        val size = minOf(width, height).toFloat()
        val inset = size * 0.034f
        val start = -90f - rotation
        val sweep = 360f * progress
        // A round cap has a finite area even when the sweep is nearly zero.
        val opacity = (progress * 24f).coerceAtMost(1f)
        arc.strokeWidth = size * 0.06f
        arc.color = 0xA6141413.toInt()
        arc.alpha = (166 * opacity).toInt()
        canvas.drawArc(inset, inset, width - inset, height - inset, start, sweep, false, arc)
        arc.strokeWidth = size * 0.036f
        arc.color = 0xFFFAF9F5.toInt()
        arc.alpha = (255 * opacity).toInt()
        canvas.drawArc(inset, inset, width - inset, height - inset, start, sweep, false, arc)
    }
}
