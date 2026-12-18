package io.github.opentouchpad.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import io.github.opentouchpad.CursorArrowView
import io.github.opentouchpad.R
import io.github.opentouchpad.TrailPoint
import io.github.opentouchpad.resolveOnAccentColor
import io.github.opentouchpad.TwoFingerFrame
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.roundToInt

/** While idle, only the anchor pin keeps a small window. */
internal class TwoFingerOverlay(private val host: GestureDispatchHost) {
    private var view: TwoFingerView? = null
    private var params: WindowManager.LayoutParams? = null

    @SuppressLint("RtlHardcoded")
    fun show(frame: TwoFingerFrame) {
        val wm = host.windowManager ?: return
        val context = host.panel?.context ?: return
        val v = view ?: TwoFingerView(context).apply { applyTheme(host.accent, host.darkTheme) }
        v.cursor = host.cursor
        val lp = params ?: WindowManager.LayoutParams(
            host.screenW, host.screenH,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            windowAnimations = 0
            if (Build.VERSION.SDK_INT >= 30) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        val crop = frame.pinOnly
        val a = frame.first.last()
        val b = if (frame.pinOnly) a else frame.second.last()
        val margin = maxOf(host.dpToPx(22), (host.cursor?.extendedSize ?: 0f).roundToInt())
        val left = if (crop) maxOf(0, minOf(a.x, b.x).toInt() - margin) else 0
        val top = if (crop) maxOf(0, minOf(a.y, b.y).toInt() - margin) else 0
        val width = if (crop) minOf(host.screenW, maxOf(a.x, b.x).toInt() + margin) - left else host.screenW
        val height = if (crop) minOf(host.screenH, maxOf(a.y, b.y).toInt() + margin) - top else host.screenH
        val changed = lp.x != left || lp.y != top || lp.width != width || lp.height != height
        lp.x = left
        lp.y = top
        lp.width = width
        lp.height = height
        v.frame = frame
        v.invalidate()
        runCatching {
            if (view == null) {
                wm.addView(v, lp)
                view = v
                params = lp
            } else if (changed) wm.updateViewLayout(v, lp)
            host.cursor?.previewOccluded = frame.scale != null || frame.degrees != null
        }.onFailure { clear() }
    }

    fun clear() {
        host.cursor?.previewOccluded = false
        val v = view ?: return
        view = null
        params = null
        v.visibility = View.GONE
        runCatching { host.windowManager?.removeViewImmediate(v) }
            .onFailure { runCatching { host.windowManager?.removeView(v) } }
    }
}

internal class TwoFingerView(context: Context) : View(context) {
    lateinit var frame: TwoFingerFrame
    var cursor: CursorArrowView? = null
    private val d = resources.displayMetrics.density
    private val location = IntArray(2)
    private var accent = 0
    private var contrast = 0
    private var surface = 0
    private var ink = 0

    fun applyTheme(accent: Int, dark: Boolean) {
        this.accent = accent
        contrast = resolveOnAccentColor(accent)
        surface = if (dark) 0xed202126.toInt() else 0xf5faf9f5.toInt()
        ink = resolveOnAccentColor(surface)
        invalidate()
    }

    private val dash = DashPathEffect(floatArrayOf(4f * d, 4f * d), 0f)
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        textAlign = Paint.Align.CENTER
        textSize = 14 * d
        isFakeBoldText = true
    }

    private fun trail(canvas: Canvas, points: List<TrailPoint>) {
        for (i in 1 until points.size) {
            val from = points[i - 1]
            val to = points[i]
            canvas.drawLine(from.x, from.y, to.x, to.y, pen)
        }
    }

    private fun ring(canvas: Canvas, p: TrailPoint, locked: Boolean) {
        pen.style = Paint.Style.STROKE
        pen.color = contrast
        pen.strokeWidth = 4 * d
        canvas.drawCircle(p.x, p.y, 10 * d, pen)
        pen.color = accent
        pen.strokeWidth = 2.2f * d
        canvas.drawCircle(p.x, p.y, 10 * d, pen)
        if (locked) {
            pen.alpha = 160
            pen.strokeWidth = d
            canvas.drawCircle(p.x, p.y, 14 * d, pen)
        }
        pen.style = Paint.Style.FILL
        pen.alpha = 52
        canvas.drawCircle(p.x, p.y, 9 * d, pen)
        pen.color = cursor?.pointerColor ?: ink
        canvas.drawCircle(p.x, p.y, 3 * d, pen)
    }

    override fun onDraw(canvas: Canvas) {
        getLocationOnScreen(location)
        canvas.translate(-location[0].toFloat(), -location[1].toFloat())
        val a = frame.first.last()
        val b = frame.second.last()
        val x = (a.x + b.x) / 2
        val y = (a.y + b.y) / 2
        if (!frame.pinOnly) {
            pen.style = Paint.Style.STROKE
            for (pass in 0..1) {
                pen.color = if (pass == 0) contrast else accent
                pen.alpha = if (pass == 0) 150 else 210
                pen.strokeWidth = (if (pass == 0) 2.5f else 1f) * d
                pen.pathEffect = dash
                canvas.drawLine(a.x, a.y, b.x, b.y, pen)
                if (frame.degrees != null) canvas.drawCircle(x, y, hypot(a.x - x, a.y - y), pen)
                pen.pathEffect = null
                pen.strokeWidth += 0.8f * d
                trail(canvas, frame.first)
                trail(canvas, frame.second)
            }
        }
        ring(canvas, a, frame.anchored)
        if (frame.anchored) {
            cursor?.drawPinnedHand(canvas, a.x.roundToInt().toFloat(), a.y.roundToInt().toFloat())
            return
        }
        ring(canvas, b, false)
        val label = frame.degrees?.let {
            context.getString(R.string.two_stage_rotate) + String.format(Locale.ROOT, "  %+d°", it.roundToInt())
        } ?: frame.scale?.let {
            context.getString(R.string.two_stage_zoom) + String.format(Locale.ROOT, "  %.2f×", it)
        } ?: return
        val w = pen.measureText(label) / 2 + 12 * d
        val cx = x.coerceIn(w, maxOf(w, width - w))
        val offset = if (frame.degrees != null || a.x == b.x) hypot(a.x - x, a.y - y) + 32 * d else 32 * d
        val cy = (if (y > offset + 16 * d) y - offset else y + offset).coerceIn(16 * d, maxOf(16 * d, height - 16 * d))
        pen.color = surface
        canvas.drawRoundRect(cx - w, cy - 14 * d, cx + w, cy + 14 * d, 14 * d, 14 * d, pen)
        pen.style = Paint.Style.STROKE
        pen.color = accent
        pen.strokeWidth = d
        canvas.drawRoundRect(cx - w, cy - 14 * d, cx + w, cy + 14 * d, 14 * d, 14 * d, pen)
        pen.style = Paint.Style.FILL
        pen.color = ink
        canvas.drawText(label, cx, cy - (pen.ascent() + pen.descent()) / 2, pen)
    }
}
