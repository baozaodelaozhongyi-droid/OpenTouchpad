package io.github.opentouchpad.service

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
    private var distance = 0f
    private var startMs = 0L
    private var dueMs = 0L

    fun setCharge(distance: Float, startMs: Long, dueMs: Long) {
        if (this.distance == distance && this.startMs == startMs && this.dueMs == dueMs) return
        this.distance = distance
        this.startMs = startMs
        this.dueMs = dueMs
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (dueMs == 0L && distance == 0f) return
        val now = SystemClock.uptimeMillis()
        val progress = resolveBallChargeProgress(distance, startMs, dueMs, now)
        if (now < dueMs && isAttachedToWindow && isShown) {
            if (now < startMs) postInvalidateDelayed(startMs - now) else postInvalidateOnAnimation()
        }
        if (progress <= 0f) return

        // Fit the existing 6% halo. The dark keyline keeps the light stroke
        // visible against both wallpaper and a light custom ball color.
        val size = minOf(width, height).toFloat()
        val inset = size * 0.034f
        val start = -90f - rotation
        val sweep = 360f * progress
        arc.strokeWidth = size * 0.06f
        arc.color = 0xA6141413.toInt()
        canvas.drawArc(inset, inset, width - inset, height - inset, start, sweep, false, arc)
        arc.strokeWidth = size * 0.036f
        arc.color = 0xFFFAF9F5.toInt()
        canvas.drawArc(inset, inset, width - inset, height - inset, start, sweep, false, arc)
    }
}
