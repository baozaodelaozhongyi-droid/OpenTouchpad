package io.github.opentouchpad.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import io.github.opentouchpad.TrailPoint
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
        val v = view ?: TwoFingerView(context)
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
        val margin = host.dpToPx(24)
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
        }.onFailure { clear() }
    }

    fun clear() {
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
    private val d = resources.displayMetrics.density
    private val location = IntArray(2)
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        textAlign = Paint.Align.CENTER
        textSize = 15 * d
        isFakeBoldText = true
    }

    override fun onDraw(canvas: Canvas) {
        getLocationOnScreen(location)
        canvas.translate(-location[0].toFloat(), -location[1].toFloat())
        val a = frame.first.last()
        val b = if (frame.pinOnly) a else frame.second.last()
        val x = (a.x + b.x) / 2
        val y = (a.y + b.y) / 2
        val radius = hypot(a.x - x, a.y - y)
        fun trail(points: List<TrailPoint>) {
            for (i in 1 until points.size) {
                val from = points[i - 1]
                val to = points[i]
                canvas.drawLine(from.x, from.y, to.x, to.y, pen)
            }
        }
        pen.style = Paint.Style.STROKE
        for (outline in listOf(true, false)) {
            pen.color = if (outline) Color.BLACK else Color.WHITE
            pen.alpha = 120
            pen.strokeWidth = (if (outline) 3f else 1f) * d
            canvas.drawLine(a.x, a.y, b.x, b.y, pen)
            if (frame.degrees != null) canvas.drawCircle(x, y, radius, pen)
            pen.strokeWidth += d
            pen.alpha = 220
            trail(frame.first)
            if (!frame.pinOnly) trail(frame.second)
            canvas.drawCircle(a.x, a.y, 10 * d, pen)
            if (frame.anchored) canvas.drawCircle(a.x, a.y, 15 * d, pen)
            canvas.drawCircle(b.x, b.y, 10 * d, pen)
        }
        pen.style = Paint.Style.FILL
        pen.color = 0xff36bffa.toInt()
        canvas.drawCircle(a.x, a.y, 6 * d, pen)
        canvas.drawCircle(b.x, b.y, 6 * d, pen)
        val label = frame.degrees?.let { String.format(Locale.ROOT, "%+d°", it.roundToInt()) }
            ?: frame.scale?.let { String.format(Locale.ROOT, "%.2f×", it) } ?: return
        val w = pen.measureText(label) / 2 + 9 * d
        val cx = x.coerceIn(w, maxOf(w, width - w))
        val cy = (if (y > 48 * d) y - 32 * d else y + 32 * d).coerceIn(14 * d, maxOf(14 * d, height - 14 * d))
        pen.color = 0xdd101820.toInt()
        canvas.drawRoundRect(cx - w, cy - 13 * d, cx + w, cy + 13 * d, 13 * d, 13 * d, pen)
        pen.color = Color.WHITE
        canvas.drawText(label, cx, cy + 5 * d, pen)
    }
}
