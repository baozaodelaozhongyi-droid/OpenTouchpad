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

// Reserved outside the opaque RGB range used by custom cursor colors.
internal const val CURSOR_SPLIT_WHITE = 0x00FFFFFF

/**
 * The arrow tip and the center of the closed hand share one screen hotspot.
 * Prepare both supersampled bitmaps together so latching, dropping and decorative
 * motion only switch the source or transform a single bitmap draw.
 */
class CursorArrowView(context: Context) : View(context) {
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val handPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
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
    private var pairedHand: Bitmap? = null
    private var indexHand: Bitmap? = null
    private val pairedDst = RectF()
    private val indexDst = RectF()
    internal var configuredSidePx = 0
        private set
    internal var twoFingerHandSizePx = 0
        private set
    internal var twoFingerState: TwoFingerState? = null
        set(value) {
            if (value == field) return
            if (value == null) {
                indexHand = null
                pairedHand = null
            }
            field = value
            if (value == null) previewOccluded = false
            prepareCursors()
            invalidate()
        }
    internal var previewOccluded = false
        set(value) {
            if (field != value) invalidate()
            field = value
        }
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
    private var handPreviewActive = false
    private var padDownTimeNs = 0L
    private var longPressDurationMs = 600L
    private var chargeDelayMs = CURSOR_LONG_PRESS_CHARGE_DELAY_MS
    private var targetBankDeg = 0f
    private var targetSquishX = 0f
    private var targetSquishY = 0f
    private var lastMotionEventNs = 0L
    private var frameLoopActive = false
    private var lastFrameNanos = 0L
    private var decorativeFrameIntervalNs: Long = DECORATIVE_FRAME_INTERVAL_NORMAL_NS
    private var chargeStartScheduled = false

    internal var drawCountForTest: Int = 0
        private set
    internal var arrowBitmapCreateCountForTest: Int = 0
        private set
    internal var handBitmapCreateCountForTest: Int = 0
        private set
    internal var preserveCacheAcrossNextDetach: Boolean = false
    internal val isFrameLoopActiveForTest: Boolean get() = frameLoopActive
    internal val isChargeStartScheduledForTest: Boolean get() = chargeStartScheduled

    private val isShowingHand: Boolean
        get() = twoFingerState != null || longPressArmed || dragArmed || handPreviewActive

    private val clearHandPreviewRunnable = Runnable { clearHandPreview() }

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
                Choreographer.getInstance().removeFrameCallback(dynamicsFrameCallback)
                postDecorativeFrame(dynamicsFrameCallback, lastFrameNanos, decorativeFrameIntervalNs)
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

    // Independent paints let the idle arrow and grabbing hand use distinct opacities with zero view layers.
    internal var pointerOpacityPercent: Int = 100
        set(value) {
            val clamped = value.coerceIn(10, 100)
            if (field == clamped) return
            field = clamped
            arrowPaint.alpha = (clamped * 255 + 50) / 100
            if (!isShowingHand || twoFingerState != null) invalidate()
        }

    internal var handOpacityPercent: Int = DRAG_HAND_OPACITY_DEFAULT_PERCENT
        set(value) {
            val clamped = value.coerceIn(DRAG_HAND_OPACITY_MIN_PERCENT, DRAG_HAND_OPACITY_MAX_PERCENT)
            if (field == clamped) return
            field = clamped
            handPaint.alpha = (clamped * 255 + 50) / 100
            if (isShowingHand) invalidate()
        }

    private var configuredArrowSizePx = 0
    private var configuredHandSizePx = 0

    internal var windowInsetPx: Int = 0
        private set

    internal var windowHotspotPx: Int = 0
        private set

    internal fun fitArrow(arrowSizePx: Int): Int = fitCursor(arrowSizePx, arrowSizePx)

    /** Size the overlay window to fit independent arrow and grabbing-hand dimensions cleanly. */
    internal fun fitCursor(arrowSizePx: Int, handSizePx: Int = arrowSizePx, dualSizePx: Int = 0): Int {
        val spec = computeCursorWindowSpec(arrowSizePx, handSizePx, resources.displayMetrics.density, dualSizePx)
        if (twoFingerHandSizePx != dualSizePx) {
            pairedHand = null
            indexHand = null
        }
        val changed = twoFingerHandSizePx != dualSizePx || configuredSidePx != spec.windowSizePx ||
            configuredArrowSizePx != spec.arrowSizePx ||
            configuredHandSizePx != spec.handSizePx ||
            windowInsetPx != spec.insetPx ||
            windowHotspotPx != spec.hotspotPx
        configuredSidePx = spec.windowSizePx
        twoFingerHandSizePx = dualSizePx
        configuredArrowSizePx = spec.arrowSizePx
        configuredHandSizePx = spec.handSizePx
        windowInsetPx = spec.insetPx
        windowHotspotPx = spec.hotspotPx
        if (changed && width > 0 && height > 0) {
            prepareCursors()
            invalidate()
        }
        return spec.windowSizePx
    }

    internal fun previewHandBriefly(durationMs: Long = HAND_PREVIEW_DURATION_MS) {
        removeCallbacks(clearHandPreviewRunnable)
        val changed = !handPreviewActive
        handPreviewActive = true
        if (changed) invalidate()
        if (isAttachedToWindow) {
            postDelayed(clearHandPreviewRunnable, durationMs.coerceAtLeast(1L))
        }
    }

    internal fun clearHandPreview() {
        removeCallbacks(clearHandPreviewRunnable)
        if (handPreviewActive) {
            handPreviewActive = false
            invalidate()
        }
    }

    private val dynamicsFrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!frameLoopActive) return
            if (!canAnimate()) {
                stopDynamics()
                return
            }
            if (lastFrameNanos > 0L && !shouldStepPacedFrame(frameTimeNanos, lastFrameNanos, decorativeFrameIntervalNs)) {
                postDecorativeFrame(this, lastFrameNanos, decorativeFrameIntervalNs)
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
                    val remainingMs = resolveCursorChargeDelayRemainingMs(elapsedMs, longPressDurationMs, chargeDelayMs)
                    if (remainingMs > 0L) {
                        scheduleChargeStart(remainingMs)
                    }
                }
            } else {
                postDecorativeFrame(this, lastFrameNanos, decorativeFrameIntervalNs)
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
        if (padDownTimeNs <= 0L || longPressDurationMs <= chargeDelayMs) return false
        val elapsedMs = ((nowNs - padDownTimeNs).coerceAtLeast(0L)) / 1_000_000L
        return elapsedMs in chargeDelayMs until (longPressDurationMs + 50L)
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
            val progress = computeCursorLongPressChargeProgress(elapsedMs, longPressDurationMs, chargeDelayMs)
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
        clearHandPreview()
        cancelScheduledChargeStart()
        if (twoFingerState?.adjusting == true) return
        padFingerDown = true
        padMoved = false
        longPressArmed = false
        padDownTimeNs = eventTimeNs
        longPressDurationMs = longPressMs.coerceAtLeast(0L)
        chargeDelayMs = if (twoFingerState != null && longPressDurationMs > 0L) {
            minOf(CURSOR_LONG_PRESS_CHARGE_DELAY_MS, longPressDurationMs / 2)
        } else CURSOR_LONG_PRESS_CHARGE_DELAY_MS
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
            val remainingMs = resolveCursorChargeDelayRemainingMs(0L, longPressDurationMs, chargeDelayMs)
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
        clearHandPreview()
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
        // A resized pin can be drawn before the cursor receives its new layout.
        val side = if (configuredSidePx > 0) configuredSidePx else min(width, height)
        if (visibility != VISIBLE || side <= 0) return
        val inset = windowInsetPx.coerceIn(0, side)
        val w = if (configuredArrowSizePx > 0) configuredArrowSizePx else width - inset
        val h = if (configuredArrowSizePx > 0) configuredArrowSizePx else height - inset
        if (w <= 0 || h <= 0) return
        val arrowSide = min(w, h)
        val hx = inset + cursorHotspotOffset(arrowSide.toFloat()).toInt()
        hotspot = hx.toFloat()
        windowHotspotPx = hx
        val desiredHand = if (configuredHandSizePx > 0) configuredHandSizePx else arrowSide
        val handSize = cursorFittedHandSizePx(side, hx, desiredHand)
        val radius = handSize * 0.5f
        handDst.set(hotspot - radius, hotspot - radius, hotspot + radius, hotspot + radius)
        arrowDst.set(inset.toFloat(), inset.toFloat(), (inset + w).toFloat(), (inset + h).toFloat())

        // Drop references on replacement. RenderThread may still be replaying
        // the previous display list until the view detaches.
        if (cachedColor != pointerColor) releaseCachedBitmap()
        if (cachedArrow == null || cachedWidth != w || cachedHeight != h) {
            cachedArrow = createCursorBitmap(w, h)?.also {
                arrowBitmapCreateCountForTest++
                drawArrow(it, w, h)
            }
            cachedWidth = w
            cachedHeight = h
        }
        if (cachedHand == null || cachedHandSize != handSize) {
            cachedHand = if (handSize > 0) {
                createCursorBitmap(handSize, handSize)?.also {
                    handBitmapCreateCountForTest++
                    drawHand(it)
                }
            } else null
            cachedHandSize = handSize
        }
        if (twoFingerState != null && twoFingerHandSizePx > 0) {
            val size = twoFingerHandSizePx
            val unit = size / 40f
            val top = hotspot - unit * 6f
            val leftIndex = hotspot - unit * 14f
            val leftPair = hotspot - unit * 17.5f
            indexDst.set(leftIndex, top, leftIndex + size, top + size)
            pairedDst.set(leftPair, top, leftPair + size, top + size)
            // Preserve 2x up to 160 dp at xxxhdpi. Both contacts share one index bitmap.
            val cap = CURSOR_MAX_DP * 4 * CURSOR_SUPERSAMPLE_FACTOR
            if (indexHand == null) indexHand = createCursorBitmap(size, size, cap)?.also { drawExtendedHand(it, false) }
            if (pairedHand == null) pairedHand = createCursorBitmap(size, size, cap)?.also { drawExtendedHand(it, true) }
        }
        cachedColor = pointerColor
    }

    private fun createCursorBitmap(w: Int, h: Int, cap: Int = CURSOR_MAX_BITMAP_DIM_PX): Bitmap? {
        val targetScale = cursorSupersampleScale(w, h, maxBitmapDimPx = cap)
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

        val corner = CornerPathEffect(u * 2.6f)
        if (pointerColor != CURSOR_SPLIT_WHITE) {
            drawSilhouette(c, size, ring * 2f, corner)
            return
        }

        val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.35f * u
            strokeJoin = Paint.Join.ROUND
            pathEffect = corner
            color = Color.WHITE
            setShadowLayer(size * 0.06f, 0f, size * 0.03f, 0x80141413.toInt())
        }
        c.drawPath(pointer, rim)
        // Clip along the tip-to-notch diagonal in the supersampled bitmap.
        val lowerHalf = Path().apply {
            moveTo(o, o)
            lineTo(o + 21.2f * u, o + 24.8f * u)
            lineTo(0f, o + 24.8f * u)
            lineTo(0f, o)
            close()
        }
        c.clipPath(lowerHalf)
        fill.pathEffect = corner
        fill.color = Color.WHITE
        c.drawPath(pointer, fill)
    }

    /** Tip centers are (14, 6) and (21, 6) on this 40-unit grid. */
    private fun drawExtendedHand(bmp: Bitmap, pair: Boolean) {
        val canvas = Canvas(bmp)
        val unit = bmp.width / 40f
        canvas.scale(unit, unit)
        pointer.reset()
        pointer.moveTo(11f, 21f)
        pointer.lineTo(11f, 9f)
        pointer.cubicTo(11f, 5f, 17f, 5f, 17f, 9f)
        if (pair) {
            pointer.lineTo(17f, 16f)
            pointer.quadTo(17.5f, 17f, 18f, 16f)
            pointer.lineTo(18f, 9f)
            pointer.cubicTo(18f, 5f, 24f, 5f, 24f, 9f)
        } else {
            pointer.lineTo(17f, 16.5f)
            pointer.cubicTo(18.2f, 13f, 23f, 13.5f, 24f, 17f)
        }
        pointer.lineTo(24f, 18f)
        pointer.cubicTo(25f, 15.5f, 29f, 16f, 29.5f, 19.4f)
        pointer.cubicTo(31.5f, 18f, 34.5f, 19.7f, 34f, 23f)
        pointer.cubicTo(33.7f, 28.5f, 30.8f, 30f, 30.2f, 33f)
        pointer.quadTo(30f, 34.7f, 28.5f, 34.7f)
        pointer.lineTo(16.8f, 34.7f)
        pointer.cubicTo(15f, 34.7f, 15.4f, 33f, 13.5f, 31.3f)
        pointer.lineTo(5.8f, 23.6f)
        pointer.cubicTo(3.1f, 20.6f, 6.8f, 17.4f, 9.6f, 20f)
        pointer.lineTo(11f, 21f)
        pointer.close()
        drawSilhouette(canvas, 40f, 3.1f)

        pointer.reset()
        pointer.moveTo(11f, 21f)
        pointer.quadTo(12.3f, 22.6f, 13.2f, 23.1f)
        pointer.moveTo(if (pair) 17.5f else 17f, 9f)
        pointer.lineTo(if (pair) 17.5f else 17f, 19f)
        if (!pair) pointer.cubicTo(17f, 23.2f, 23.5f, 23.2f, 24f, 20f)
        pointer.moveTo(24f, 17.5f)
        pointer.lineTo(24f, 20.7f)
        pointer.cubicTo(24f, 24f, 29.2f, 24.4f, 29.5f, 21f)
        pointer.lineTo(29.5f, 19.2f)
        pointer.moveTo(29.3f, 22f)
        pointer.quadTo(30.6f, 25.4f, 33.7f, 23f)
        crease.color = outline.color
        crease.strokeWidth = 1.45f
        canvas.drawPath(pointer, crease)
    }

    /** Share the exact raster and contact pixel with the active index finger. */
    internal fun drawPinnedHand(canvas: Canvas) {
        canvas.drawBitmap(indexHand ?: return, null, indexDst, arrowPaint)
    }

    internal fun drawContactHand(canvas: Canvas, point: TrailPoint) {
        canvas.save()
        canvas.translate(point.x.roundToInt() - hotspot, point.y.roundToInt() - hotspot)
        drawPinnedHand(canvas)
        canvas.restore()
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
        val bodyColor = if (pointerColor == CURSOR_SPLIT_WHITE) Color.WHITE else pointerColor
        outline.color = if (Color.luminance(bodyColor) > 0.5f) 0xF2141413.toInt() else 0xFFFAF9F5.toInt()
        outline.setShadowLayer(size * 0.06f, 0f, size * 0.03f, 0x59141413)
        canvas.drawPath(pointer, outline)
        fill.pathEffect = corner
        fill.color = bodyColor
        canvas.drawPath(pointer, fill)
    }

    /**
     * 安全释放光标预渲染缓存引用（供隐藏/最小化/内存紧张时调用）：
     * 不在 View 仍附着窗口时同步调用 recycle()，避免 RenderThread 仍在回放上一帧 DisplayList 产生竞态崩溃；
     * API 26+ Bitmap 像素由 NativeAllocationRegistry 自动回收，彻底脱离窗口后再在 onDetachedFromWindow 立即 recycle。
     */
    /**
     * 安全释放光标预渲染缓存引用（供隐藏/最小化/内存紧张/重挂失败时调用）：
     * 不在 View 仍可能附着窗口或双指引导窗仍持有 indexHand 绘制命令时强制 recycle()；
     * API 26+ Bitmap 像素由 NativeAllocationRegistry 自动回收，仅在确认彻底脱离窗口的
     * onDetachedFromWindow 中回收单指 cachedArrow/cachedHand。
     */
    fun releaseCachedBitmap() {
        cachedArrow = null
        cachedHand = null
        pairedHand = null
        indexHand = null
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
        if (!preserveCacheAcrossNextDetach) {
            cachedArrow?.recycle()
            cachedHand?.recycle()
            releaseCachedBitmap()
        }
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        if (previewOccluded) return
        drawCountForTest++
        val showHand = isShowingHand
        // Hiding the single-finger drag grip must not hide both injected contacts.
        val paint = if (showHand && twoFingerState == null) handPaint else arrowPaint
        if (paint.alpha <= 0) return
        val bmp = when {
            twoFingerState == TwoFingerState.ANCHOR -> indexHand
            twoFingerState != null -> pairedHand
            showHand -> cachedHand
            else -> cachedArrow
        } ?: return
        val dst = when {
            twoFingerState == TwoFingerState.ANCHOR -> indexDst
            twoFingerState != null -> pairedDst
            showHand -> handDst
            else -> arrowDst
        }
        if (!dynamicsEnabled || dynamics.isIdentity) {
            canvas.drawBitmap(bmp, null, dst, paint)
        } else {
            drawTransformed(canvas, bmp, dst, hotspot, paint)
        }
    }

    private fun drawTransformed(canvas: Canvas, bmp: Bitmap, dst: RectF, hx: Float, paint: Paint) {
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
        canvas.drawBitmap(bmp, null, dst, paint)
        canvas.restore()
    }

    private companion object {
        private const val HAND_PREVIEW_DURATION_MS = 1_200L
    }
}
