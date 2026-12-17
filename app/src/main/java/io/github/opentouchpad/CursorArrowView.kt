package io.github.opentouchpad

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.CornerPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.Choreographer
import android.view.View
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The arrow tip and the center of the closed hand share one screen hotspot.
 * Prepare both supersampled bitmaps together so latching, dropping and decorative
 * motion only switch the source or transform a single bitmap draw.
 */
class CursorArrowView(context: Context) : View(context) {
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL_AND_STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val crease = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val pointer = Path()
    private val arrowDst = RectF()
    private val handDst = RectF()
    private var hotspot = 0f
    private var cachedArrow: Bitmap? = null
    private var cachedHand: Bitmap? = null
    private var cachedHandSize = 0
    private var cachedWidth = 0
    private var cachedHeight = 0
    private var cachedColor = 0

    private val dynamics = MutableCursorDynamicsState()
    private var padFingerDown = false
    private var padMoved = false
    private var longPressArmed = false
        set(value) {
            if (field != value) invalidate()
            field = value
        }
    private var dragArmed = false
    private var padDownTimeNs = 0L
    private var longPressDurationMs = 600L
    private var targetBankDeg = 0f
    private var targetSquishX = 0f
    private var targetSquishY = 0f
    private var lastMotionEventNs = 0L
    private var frameLoopActive = false
    private var lastFrameNanos = 0L
    private var decorativeFrameIntervalNs: Long = DECORATIVE_FRAME_INTERVAL_NORMAL_NS
    private var chargeStartScheduled = false

    private val startChargeRunnable = Runnable {
        chargeStartScheduled = false
        if (padFingerDown && !padMoved && !dragArmed && !longPressArmed && canAnimate()) {
            ensureFrameLoopRunning()
        }
    }

    var conservePower: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            decorativeFrameIntervalNs = resolveDecorativeFrameIntervalNs(
                if (value) PowerThermalMode.CONSERVE else PowerThermalMode.NORMAL,
            )
            if (frameLoopActive) {
                Api35FrameRate.voteDecorative(this, value)
            }
        }

    var dynamicsEnabled: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            if (!canAnimate()) stopDynamics()
        }

    var pointerColor: Int = 0xFF141413.toInt()
        set(value) {
            if (field == value) return
            field = value
            prepareCursors()
            invalidate()
        }

    // One paint keeps opacity identical across both shapes without a view layer.
    internal var pointerOpacityPercent: Int = 100
        set(value) {
            if (field == value) return
            field = value
            bitmapPaint.alpha = (value.coerceIn(10, 100) * 255 + 50) / 100
            invalidate()
        }

    internal var windowInsetPx: Int = 0
        private set

    /** The window can stay the same size when a change in inset offsets an arrow resize. */
    internal fun fitArrow(arrowSizePx: Int): Int {
        val inset = cursorWindowInsetPx(arrowSizePx, resources.displayMetrics.density)
        val size = cursorWindowSizePx(arrowSizePx, inset)
        if (inset != windowInsetPx) {
            windowInsetPx = inset
            if (width == size && height == size) {
                prepareCursors()
                invalidate()
            }
        }
        return size
    }

    private val dynamicsFrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!frameLoopActive) return
            if (!canAnimate()) {
                stopDynamics()
                return
            }
            if (lastFrameNanos > 0L && !shouldStepPacedFrame(frameTimeNanos, lastFrameNanos, decorativeFrameIntervalNs)) {
                Choreographer.getInstance().postFrameCallback(this)
                return
            }

            val dtSec = if (lastFrameNanos == 0L) {
                1f / 60f
            } else {
                ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0.001f, 0.040f)
            }
            lastFrameNanos = frameTimeNanos

            val decayDelayNs = resolveDeformDecayDelayMs(dtSec) * 1_000_000L
            if (lastMotionEventNs <= 0L || frameTimeNanos - lastMotionEventNs >= decayDelayNs) {
                targetBankDeg = 0f
                targetSquishX = 0f
                targetSquishY = 0f
            }

            val targetScale = resolveTargetScale(frameTimeNanos)
            val activelyCharging = isActivelyCharging(frameTimeNanos)

            val wasIdentity = dynamics.isIdentity
            stepCursorDynamicsInPlace(
                state = dynamics,
                targetScale = targetScale,
                targetBankDeg = targetBankDeg,
                targetSquishX = targetSquishX,
                targetSquishY = targetSquishY,
                dtSec = dtSec,
            )
            if (!wasIdentity || !dynamics.isIdentity) {
                invalidate()
            }

            if (!activelyCharging && dynamics.canStopFrames(targetScale, targetBankDeg, targetSquishX, targetSquishY)) {
                dynamics.snapTo(targetScale, targetBankDeg, targetSquishX, targetSquishY)
                if (!wasIdentity || !dynamics.isIdentity) {
                    invalidate()
                }
                frameLoopActive = false
                lastFrameNanos = 0L
                Api35FrameRate.voteNoPreference(this@CursorArrowView)
                if (padFingerDown && !padMoved && !dragArmed && !longPressArmed && padDownTimeNs > 0L) {
                    val elapsedMs = ((frameTimeNanos - padDownTimeNs).coerceAtLeast(0L)) / 1_000_000L
                    val remainingMs = resolveCursorChargeDelayRemainingMs(elapsedMs, longPressDurationMs)
                    if (remainingMs > 0L) {
                        scheduleChargeStart(remainingMs)
                    }
                }
            } else {
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
    }

    init {
        background = null
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        contentDescription = context.getString(R.string.cursor_content_description)
        Api35FrameRate.voteNoPreference(this)
    }

    private fun canAnimate(): Boolean =
        dynamicsEnabled && ValueAnimator.areAnimatorsEnabled() && isAttachedToWindow && visibility == VISIBLE

    private fun isActivelyCharging(nowNs: Long): Boolean {
        if (!padFingerDown || padMoved || dragArmed || longPressArmed) return false
        if (padDownTimeNs <= 0L || longPressDurationMs <= CURSOR_LONG_PRESS_CHARGE_DELAY_MS) return false
        val elapsedMs = ((nowNs - padDownTimeNs).coerceAtLeast(0L)) / 1_000_000L
        return elapsedMs in CURSOR_LONG_PRESS_CHARGE_DELAY_MS until (longPressDurationMs + 50L)
    }

    private fun scheduleChargeStart(delayMs: Long) {
        if (!canAnimate()) return
        if (chargeStartScheduled) {
            removeCallbacks(startChargeRunnable)
        }
        chargeStartScheduled = true
        postDelayed(startChargeRunnable, delayMs.coerceAtLeast(1L))
    }

    private fun cancelScheduledChargeStart() {
        if (chargeStartScheduled) {
            chargeStartScheduled = false
            removeCallbacks(startChargeRunnable)
        }
    }

    private fun resolveTargetScale(nowNs: Long): Float {
        if (dragArmed || longPressArmed) return CURSOR_ARMED_GRIP_SCALE
        if (padFingerDown && !padMoved && padDownTimeNs > 0L) {
            val elapsedMs = ((nowNs - padDownTimeNs).coerceAtLeast(0L)) / 1_000_000L
            val progress = computeCursorLongPressChargeProgress(elapsedMs, longPressDurationMs)
            return computeCursorLongPressChargeScale(progress)
        }
        return 1f
    }

    private fun ensureFrameLoopRunning() {
        if (!canAnimate()) return
        if (!frameLoopActive) {
            frameLoopActive = true
            lastFrameNanos = 0L
            Api35FrameRate.voteDecorative(this, conservePower)
            Choreographer.getInstance().postFrameCallback(dynamicsFrameCallback)
        }
    }

    // A change to decorative motion must not disarm a gesture owned by the pad.
    private fun stopDynamics() {
        cancelScheduledChargeStart()
        if (frameLoopActive) {
            frameLoopActive = false
            runCatching { Choreographer.getInstance().removeFrameCallback(dynamicsFrameCallback) }
        }
        lastFrameNanos = 0L
        Api35FrameRate.voteNoPreference(this)
        val hadTransform = !dynamics.isIdentity
        padFingerDown = false
        padMoved = false
        padDownTimeNs = 0L
        targetBankDeg = 0f
        targetSquishX = 0f
        targetSquishY = 0f
        lastMotionEventNs = 0L
        dynamics.reset()
        if (hadTransform) invalidate()
    }

    fun onPadTouchDown(eventTimeNs: Long, longPressMs: Long) {
        cancelScheduledChargeStart()
        padFingerDown = true
        padMoved = false
        longPressArmed = false
        padDownTimeNs = eventTimeNs
        longPressDurationMs = longPressMs.coerceAtLeast(1L)
        targetBankDeg = 0f
        targetSquishX = 0f
        targetSquishY = 0f
        lastMotionEventNs = 0L
        if (!canAnimate()) {
            stopDynamics()
            return
        }
        val targetScale = resolveTargetScale(eventTimeNs)
        if (!dynamics.isSettled(targetScale, 0f, 0f, 0f)) {
            ensureFrameLoopRunning()
        } else if (!dragArmed) {
            val remainingMs = resolveCursorChargeDelayRemainingMs(0L, longPressDurationMs)
            if (remainingMs > 0L) {
                scheduleChargeStart(remainingMs)
            }
        }
    }

    fun onPadMovedPastSlop() {
        if (!padFingerDown || padMoved) return
        padMoved = true
        cancelScheduledChargeStart()
        if (canAnimate()) {
            val restScale = if (dragArmed || longPressArmed) CURSOR_ARMED_GRIP_SCALE else 1f
            if (!dynamics.isSettled(restScale, targetBankDeg, targetSquishX, targetSquishY)) {
                ensureFrameLoopRunning()
            }
        }
    }

    fun onCursorMotion(
        vxDpPerSec: Float,
        edgePushX: Float,
        edgePushY: Float,
        eventTimeNs: Long,
    ) {
        if (!canAnimate()) return
        targetBankDeg = computeCursorVelocityBankDeg(vxDpPerSec)
        targetSquishX = edgePushX.coerceIn(0f, 1f)
        targetSquishY = edgePushY.coerceIn(0f, 1f)
        lastMotionEventNs = eventTimeNs
        if (targetBankDeg != 0f || targetSquishX != 0f || targetSquishY != 0f ||
            !dynamics.isSettled(resolveTargetScale(eventTimeNs), targetBankDeg, targetSquishX, targetSquishY)
        ) {
            ensureFrameLoopRunning()
        }
    }

    fun onLongPressLatched() {
        // The gesture engine owns the latch even with decorative motion disabled.
        cancelScheduledChargeStart()
        val wasCharging = !padMoved && !dragArmed && !longPressArmed
        longPressArmed = true
        if (!canAnimate()) return
        dynamics.triggerLatchPop(fromCharge = wasCharging)
        ensureFrameLoopRunning()
    }

    fun setDragArmed(armed: Boolean, triggerPop: Boolean = false) {
        if (dragArmed != armed) invalidate()
        dragArmed = armed
        if (armed) {
            cancelScheduledChargeStart()
        }
        if (!canAnimate()) {
            if (!armed) stopDynamics()
            return
        }
        if (armed && triggerPop) {
            dynamics.triggerLatchPop(fromCharge = false)
        }
        ensureFrameLoopRunning()
    }

    fun onPadTouchUp() {
        cancelScheduledChargeStart()
        padFingerDown = false
        padMoved = false
        longPressArmed = false
        padDownTimeNs = 0L
        targetBankDeg = 0f
        targetSquishX = 0f
        targetSquishY = 0f
        lastMotionEventNs = 0L
        if (!canAnimate()) {
            stopDynamics()
            return
        }
        val restScale = if (dragArmed) CURSOR_ARMED_GRIP_SCALE else 1f
        if (!dynamics.isSettled(restScale, 0f, 0f, 0f)) {
            ensureFrameLoopRunning()
        }
    }

    fun triggerClickPeck() {
        if (!canAnimate()) return
        dynamics.triggerClickPeck()
        ensureFrameLoopRunning()
    }

    fun triggerBlockedShake() {
        if (!canAnimate()) return
        dynamics.triggerBlockedShake()
        ensureFrameLoopRunning()
    }

    fun resetDynamics() {
        longPressArmed = false
        stopDynamics()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (changed || cachedArrow == null || cachedHand == null) prepareCursors()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        prepareCursors()
    }

    // Cache misses belong to layout, appearance changes and reattachment, never a draw.
    private fun prepareCursors() {
        val inset = windowInsetPx
        val w = width - inset
        val h = height - inset
        if (visibility != VISIBLE || w <= 0 || h <= 0) return
        val side = min(width, height)
        hotspot = cursorWindowHotspotPx(side, inset).toFloat()
        val handSize = cursorHandSizePx(side, inset)
        val radius = handSize * 0.5f
        handDst.set(hotspot - radius, hotspot - radius, hotspot + radius, hotspot + radius)
        arrowDst.set(inset.toFloat(), inset.toFloat(), width.toFloat(), height.toFloat())

        // Drop references on replacement. RenderThread may still be replaying
        // the previous display list until the view detaches.
        if (cachedColor != pointerColor) releaseCachedBitmap()
        if (cachedArrow == null || cachedWidth != w || cachedHeight != h) {
            cachedArrow = createCursorBitmap(w, h)?.also { drawArrow(it, w, h) }
            cachedWidth = w
            cachedHeight = h
        }
        if (cachedHand == null || cachedHandSize != handSize) {
            cachedHand = if (handSize > 0) {
                createCursorBitmap(handSize, handSize)?.also { drawHand(it) }
            } else null
            cachedHandSize = handSize
        }
        cachedColor = pointerColor
    }

    private fun createCursorBitmap(w: Int, h: Int): Bitmap? {
        val targetScale = cursorSupersampleScale(w, h)
        val bw = (w * targetScale).roundToInt().coerceAtLeast(w)
        val bh = (h * targetScale).roundToInt().coerceAtLeast(h)
        val bmp = runCatching { Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888) }.getOrNull()
            ?: (if (bw != w || bh != h) runCatching { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) }.getOrNull() else null)
            ?: return null
        bmp.density = Bitmap.DENSITY_NONE
        return bmp
    }

    private fun drawArrow(bmp: Bitmap, w: Int, h: Int) {
        val scale = min(bmp.width.toFloat() / w, bmp.height.toFloat() / h)
        val c = Canvas(bmp)
        val viewSize = min(w, h).toFloat()
        val size = viewSize * scale
        val ring = cursorHotspotOffset(viewSize) * scale
        val o = ring
        val u = (size - ring * 2.6f) / 24f

        // 24 网格：尖端 (0,0)；右侧 (20,8.6)；缺口 (10.6,12.4)；下方 (5.2,21)
        pointer.reset()
        pointer.moveTo(o, o)
        pointer.lineTo(o + 20f * u, o + 8.6f * u)
        pointer.lineTo(o + 10.6f * u, o + 12.4f * u)
        pointer.lineTo(o + 5.2f * u, o + 21f * u)
        pointer.close()

        drawSilhouette(c, size, ring * 2f, CornerPathEffect(u * 2.6f))
    }

    private fun drawHand(bmp: Bitmap) {
        // A 32-unit drawing with a four-unit shadow margin on all sides.
        // The grip at (16, 16) maps exactly to the center of the bitmap.
        val canvas = Canvas(bmp)
        val u = bmp.width / 40f
        canvas.translate(4f * u, 4f * u)

        // Thumb web, staggered knuckles, outer palm, wrist, then folded thumb.
        pointer.reset()
        pointer.moveTo(7.4f * u, 11.75f * u)
        pointer.lineTo(7.05f * u, 9.3f * u)
        pointer.cubicTo(6.7f * u, 5.4f * u, 10.6f * u, 4.2f * u, 12.65f * u, 6.7f * u)
        pointer.cubicTo(13.2f * u, 3.2f * u, 17.9f * u, 2.9f * u, 18.8f * u, 6.15f * u)
        pointer.cubicTo(20.55f * u, 3.7f * u, 24.15f * u, 5.05f * u, 24.1f * u, 8.05f * u)
        pointer.cubicTo(26f * u, 6.35f * u, 28.55f * u, 7.75f * u, 28.55f * u, 10.65f * u)
        pointer.lineTo(28.35f * u, 16.45f * u)
        pointer.cubicTo(28.2f * u, 20.6f * u, 26.8f * u, 21.7f * u, 25.35f * u, 23.9f * u)
        pointer.cubicTo(24.65f * u, 24.95f * u, 24.75f * u, 25.55f * u, 24.6f * u, 26.5f * u)
        pointer.quadTo(24.4f * u, 27.6f * u, 23.25f * u, 27.6f * u)
        pointer.lineTo(12.2f * u, 27.6f * u)
        pointer.quadTo(10.9f * u, 27.6f * u, 10.75f * u, 26.25f * u)
        pointer.cubicTo(10.45f * u, 24.2f * u, 9.05f * u, 23.4f * u, 7.3f * u, 21.4f * u)
        pointer.lineTo(3.9f * u, 16.35f * u)
        pointer.cubicTo(2.5f * u, 14.1f * u, 3.65f * u, 12.45f * u, 5.45f * u, 12.15f * u)
        pointer.lineTo(7.4f * u, 11.75f * u)
        pointer.close()
        drawSilhouette(canvas, bmp.width.toFloat(), 3.1f * u)

        // Carry each crease around the curled fingertip. The index finger
        // ends behind the thumb, leaving the center of the palm uninterrupted.
        pointer.reset()
        pointer.moveTo(12.65f * u, 5.9f * u)
        pointer.lineTo(12.95f * u, 10.85f * u)
        pointer.moveTo(18.8f * u, 5.35f * u)
        pointer.lineTo(18.9f * u, 10.9f * u)
        pointer.cubicTo(18.85f * u, 13.2f * u, 17f * u, 14.35f * u, 14.95f * u, 13.3f * u)
        pointer.moveTo(24.1f * u, 7.3f * u)
        pointer.lineTo(23.9f * u, 11.35f * u)
        pointer.cubicTo(23.65f * u, 15.5f * u, 18.9f * u, 15.05f * u, 18.9f * u, 10.9f * u)
        pointer.moveTo(23.9f * u, 11.35f * u)
        pointer.cubicTo(23.8f * u, 14.6f * u, 26.7f * u, 15.05f * u, 28.8f * u, 13.5f * u)
        pointer.moveTo(6.75f * u, 11.9f * u)
        pointer.lineTo(11.8f * u, 10.8f * u)
        pointer.cubicTo(15.2f * u, 10.1f * u, 16.1f * u, 14.8f * u, 13.1f * u, 15.65f * u)
        pointer.quadTo(12f * u, 16f * u, 10.05f * u, 16.55f * u)
        pointer.cubicTo(12.3f * u, 17.1f * u, 13.9f * u, 18.45f * u, 14.45f * u, 20.35f * u)
        crease.color = outline.color
        crease.strokeWidth = 1.55f * u
        canvas.drawPath(pointer, crease)
    }

    private fun drawSilhouette(canvas: Canvas, size: Float, stroke: Float, corner: CornerPathEffect? = null) {
        outline.pathEffect = corner
        outline.strokeWidth = stroke
        outline.color = if (Color.luminance(pointerColor) > 0.5f) 0xF2141413.toInt() else 0xFFFAF9F5.toInt()
        outline.setShadowLayer(size * 0.06f, 0f, size * 0.03f, 0x59141413)
        canvas.drawPath(pointer, outline)
        fill.pathEffect = corner
        fill.color = pointerColor
        canvas.drawPath(pointer, fill)
    }

    /**
     * 安全释放光标预渲染缓存引用（供隐藏/最小化/内存紧张时调用）：
     * 不在 View 仍附着窗口时同步调用 recycle()，避免 RenderThread 仍在回放上一帧 DisplayList 产生竞态崩溃；
     * API 26+ Bitmap 像素由 NativeAllocationRegistry 自动回收，彻底脱离窗口后再在 onDetachedFromWindow 立即 recycle。
     */
    fun releaseCachedBitmap() {
        cachedArrow = null
        cachedHand = null
        cachedWidth = 0
        cachedHeight = 0
        cachedHandSize = 0
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE) {
            resetDynamics()
        } else {
            prepareCursors()
        }
    }

    override fun onDetachedFromWindow() {
        resetDynamics()
        cachedArrow?.recycle()
        cachedHand?.recycle()
        releaseCachedBitmap()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        val armed = longPressArmed || dragArmed
        val bmp = (if (armed) cachedHand else cachedArrow) ?: return
        val dst = if (armed) handDst else arrowDst
        if (!dynamicsEnabled || dynamics.isIdentity) {
            canvas.drawBitmap(bmp, null, dst, bitmapPaint)
        } else {
            drawTransformed(canvas, bmp, dst, hotspot)
        }
    }

    private fun drawTransformed(canvas: Canvas, bmp: Bitmap, dst: RectF, hx: Float) {
        val angle = dynamics.renderAngleDeg
        val sx = dynamics.renderScaleX
        val sy = dynamics.renderScaleY
        canvas.save()
        canvas.translate(hx, hx)
        if (angle != 0f) {
            canvas.rotate(angle)
        }
        if (sx != 1f || sy != 1f) {
            canvas.scale(sx, sy)
        }
        canvas.translate(-hx, -hx)
        canvas.drawBitmap(bmp, null, dst, bitmapPaint)
        canvas.restore()
    }
}
