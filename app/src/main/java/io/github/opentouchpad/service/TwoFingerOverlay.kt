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
import io.github.opentouchpad.cursorWindowOriginForHotspot
import io.github.opentouchpad.R
import io.github.opentouchpad.TrailPoint
import io.github.opentouchpad.resolveOnAccentColor
import io.github.opentouchpad.TwoFingerFrame
import kotlin.math.hypot
import kotlin.math.roundToInt

/** All three windows use physical screen coordinates, including the cutout and system bars. */
@SuppressLint("RtlHardcoded")
internal fun cursorOverlayParams(width: Int, height: Int, left: Int, top: Int) =
    WindowManager.LayoutParams(
        width, height,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        x = left
        y = top
        windowAnimations = 0
        if (Build.VERSION.SDK_INT >= 30) {
            setFitInsetsTypes(0)
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= 28) {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

/** Each surface keeps one immutable coordinate system for its whole lifetime. */
internal class TwoFingerOverlay(private val host: GestureDispatchHost) {
    var pin: AnchorPinView? = null
        private set
    var guide: TwoFingerGuideView? = null
        private set

    fun show(frame: TwoFingerFrame) {
        if (frame.anchored) {
            if (pin == null) attachPin(frame.first.single())
        } else removePin()
        // The pin and the regular cursor already draw both hands during an anchor drag.
        if (frame.pinOnly || (frame.anchored && frame.handsOnly)) {
            removeGuide()
            return
        }

        val wm = host.windowManager ?: return
        val context = host.panel?.context ?: return
        val v = guide ?: TwoFingerGuideView(context).apply { applyTheme(host.accent, host.darkTheme) }
        v.frame = frame
        v.source = host.cursor
        if (guide == null) {
            val lp = cursorOverlayParams(host.screenW, host.screenH, 0, 0)
            if (runCatching { wm.addView(v, lp) }.isFailure) return
            guide = v
        } else v.invalidate()
        host.cursor?.previewOccluded = !frame.anchored
    }

    private fun attachPin(a: TrailPoint) {
        val wm = host.windowManager ?: return
        val cursor = host.cursor ?: return
        val size = cursor.configuredSidePx
        if (size <= 0) return
        val hotspot = cursor.windowHotspotPx
        val lp = cursorOverlayParams(
            size, size,
            cursorWindowOriginForHotspot(a.x, hotspot),
            cursorWindowOriginForHotspot(a.y, hotspot),
        )
        val v = AnchorPinView(cursor.context).apply { source = cursor }
        if (runCatching { wm.addView(v, lp) }.isSuccess) pin = v
    }

    fun refreshAppearance(anchor: TrailPoint?) {
        if (anchor != null) {
            removePin()
            attachPin(anchor)
        }
        guide?.apply {
            source = host.cursor
            source?.previewOccluded = !frame.anchored
            applyTheme(host.accent, host.darkTheme)
        }
    }

    private fun detach(v: View) {
        v.visibility = View.GONE
        runCatching { host.windowManager?.removeViewImmediate(v) }
            .onFailure { runCatching { host.windowManager?.removeView(v) } }
    }

    fun removeGuide() {
        host.cursor?.previewOccluded = false
        guide?.let(::detach)
        guide = null
    }

    private fun removePin() {
        pin?.let(::detach)
        pin = null
    }

    fun clear() {
        removeGuide()
        removePin()
    }
}

internal class AnchorPinView(context: Context) : View(context) {
    lateinit var source: CursorArrowView

    // A size change may finish baking the new raster on the next cursor layout.
    private val onCursorLayout = OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> invalidate() }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        source.addOnLayoutChangeListener(onCursorLayout)
    }

    override fun onDetachedFromWindow() {
        source.removeOnLayoutChangeListener(onCursorLayout)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) = source.drawPinnedHand(canvas)
}

internal class TwoFingerGuideView(context: Context) : View(context) {
    private lateinit var currentFrame: TwoFingerFrame
    var frame: TwoFingerFrame
        get() = currentFrame
        set(value) {
            currentFrame = value
            updateLabel(value)
            if (value.handsOnly || value.pinOnly) {
                segmentFloatCount = 0
                return
            }
            val needed = (value.first.lastIndex + value.second.lastIndex) * 4
            if (needed > segments.size) segments = FloatArray(maxOf(needed, segments.size * 2))
            val firstEnd = packTrail(value.first, 0)
            segmentFloatCount = packTrail(value.second, firstEnd)
        }
    var source: CursorArrowView? = null
    private val d = resources.displayMetrics.density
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

    // Independent segments keep the round caps and never join the two contacts.
    // Pack once for both paint passes, growing only when a longer path arrives.
    private var segments = FloatArray(8)
    private var segmentFloatCount = 0
    private var label: String? = null
    private var labelWidth = 0f
    private var labelKind = 0
    private var labelValue = 0

    // Only format and measure when the displayed degree or hundredth changes.
    private fun updateLabel(frame: TwoFingerFrame) {
        val kind: Int
        val value: Int
        when {
            frame.degrees != null -> {
                kind = R.string.two_stage_rotate
                value = frame.degrees.roundToInt()
            }
            frame.scale != null -> {
                kind = R.string.two_stage_zoom
                value = (frame.scale.toDouble() * 100).roundToInt()
            }
            else -> {
                label = null
                return
            }
        }
        if (label != null && labelKind == kind && labelValue == value) return
        labelKind = kind
        labelValue = value
        val suffix = if (frame.degrees != null) {
            if (value >= 0) "+$value°" else "$value°"
        } else {
            "${value / 100}.${value / 10 % 10}${value % 10}×"
        }
        val text = context.getString(kind) + "  " + suffix
        label = text
        labelWidth = pen.measureText(text) / 2 + 12 * d
    }

    private fun packTrail(points: List<TrailPoint>, offset: Int): Int {
        var index = offset
        for (i in 1 until points.size) {
            val from = points[i - 1]
            val to = points[i]
            segments[index++] = from.x
            segments[index++] = from.y
            segments[index++] = to.x
            segments[index++] = to.y
        }
        return index
    }

    override fun onDraw(canvas: Canvas) {
        val frame = currentFrame
        if (frame.pinOnly) return
        val a = frame.first.last()
        val b = frame.second.last()
        val x = (a.x + b.x) / 2
        val y = (a.y + b.y) / 2
        val radius = if (frame.degrees != null) hypot(a.x - x, a.y - y) else 0f
        if (!frame.handsOnly) {
            pen.style = Paint.Style.STROKE
            for (pass in 0..1) {
                pen.color = if (pass == 0) contrast else accent
                pen.alpha = if (pass == 0) 150 else 210
                pen.strokeWidth = (if (pass == 0) 2.5f else 1f) * d
                pen.pathEffect = dash
                canvas.drawLine(a.x, a.y, b.x, b.y, pen)
                if (frame.degrees != null) canvas.drawCircle(x, y, radius, pen)
                pen.pathEffect = null
                pen.strokeWidth += 0.8f * d
                if (segmentFloatCount > 0) canvas.drawLines(segments, 0, segmentFloatCount, pen)
            }
        }
        if (frame.anchored) return
        source?.drawContactHand(canvas, a)
        source?.drawContactHand(canvas, b)
        val text = label ?: return
        val w = labelWidth
        val cx = x.coerceIn(w, maxOf(w, width - w))
        val startA = frame.first.first()
        val extent = if (frame.degrees != null) {
            maxOf(radius, hypot(startA.x - x, startA.y - y))
        } else {
            maxOf(kotlin.math.abs(a.y - y), kotlin.math.abs(startA.y - y))
        }
        val hand = source?.twoFingerHandSizePx ?: 0
        val above = y - extent - hand * 0.15f - 18 * d
        val below = y + extent + hand * 0.85f + 18 * d
        val cy = (if (above >= 16 * d) above else below).coerceIn(16 * d, maxOf(16 * d, height - 16 * d))
        pen.style = Paint.Style.FILL
        pen.color = surface
        canvas.drawRoundRect(cx - w, cy - 14 * d, cx + w, cy + 14 * d, 14 * d, 14 * d, pen)
        pen.style = Paint.Style.STROKE
        pen.color = accent
        pen.strokeWidth = d
        canvas.drawRoundRect(cx - w, cy - 14 * d, cx + w, cy + 14 * d, 14 * d, 14 * d, pen)
        pen.style = Paint.Style.FILL
        pen.color = ink
        canvas.drawText(text, cx, cy - (pen.ascent() + pen.descent()) / 2, pen)
    }
}
