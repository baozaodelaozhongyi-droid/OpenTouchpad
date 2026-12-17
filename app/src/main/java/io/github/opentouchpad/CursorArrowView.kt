package io.github.opentouchpad

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.CornerPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.view.Choreographer
import android.view.View
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 箭头光标：实心圆角三角箭头（尖端朝左上，底部有一个向内的缺口），
 * 外面一圈对比色描边 + 柔和投影。尖端固定在视图左上角，保证点击位置和尖端对齐。
 *
 * 采用按尺寸与颜色按需预渲染的 2× 超采样位图缓存：
 * - 去除 View 级 LAYER_TYPE_SOFTWARE，消除软件图层合成开销；
 * - 仅在光标尺寸或颜色变更时以 2× 超采样渲染一次（含圆角路径与柔和阴影，API 26–36 视觉完全一致）；
 * - 显式指定 DENSITY_NONE 与目标矩形绘制，杜绝密度变更时的二次缩放模糊；
 * - 物理微动效严格以尖端热点 `(hx, hy)` 为锚点执行 Canvas 变换，完全复用 `cachedBitmap`，
 *   动力学收敛后立即停帧，保持 LTPO/VRR 日常静置 0 唤醒。
 */
class CursorArrowView(context: Context) : View(context) {
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL_AND_STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val reticle = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val pinpoint = Paint()
    private var reticleAccent = 0xFFC96442.toInt()
    private val pointer = Path()
    private val dstRect = Rect()

    private var cachedBitmap: Bitmap? = null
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
            if (!value) {
                resetDynamics()
            } else if (!canAnimate()) {
                resetDynamics()
            }
        }

    var pointerColor: Int = 0xFF141413.toInt()
        set(value) {
            if (field == value) return
            field = value
            prepareArrow()
            invalidate()
        }

    // Apply opacity to the arrow alone so a translucent cursor retains a solid sight.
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
                prepareArrow()
                invalidate()
            }
        }
        return size
    }

    var pinpointColor: Int = 0xFFC96442.toInt()
        set(value) {
            if (field == value) return
            field = value
            reticleAccent = precisionMarkColor(value)
            if (longPressArmed || dragArmed) invalidate()
        }

    private val dynamicsFrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!frameLoopActive) return
            if (!canAnimate()) {
                stopDynamics(resetVisuals = true)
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

    private fun stopDynamics(resetVisuals: Boolean) {
        cancelScheduledChargeStart()
        if (frameLoopActive) {
            frameLoopActive = false
            runCatching { Choreographer.getInstance().removeFrameCallback(dynamicsFrameCallback) }
        }
        lastFrameNanos = 0L
        Api35FrameRate.voteNoPreference(this)
        if (resetVisuals) {
            val hadTransform = !dynamics.isIdentity
            padFingerDown = false
            padMoved = false
            longPressArmed = false
            padDownTimeNs = 0L
            targetBankDeg = 0f
            targetSquishX = 0f
            targetSquishY = 0f
            lastMotionEventNs = 0L
            dynamics.reset()
            if (hadTransform) invalidate()
        }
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
            stopDynamics(resetVisuals = true)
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
            if (!armed) resetDynamics()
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
            stopDynamics(resetVisuals = true)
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
        stopDynamics(resetVisuals = true)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (changed || cachedBitmap == null) prepareArrow()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        prepareArrow()
    }

    // Cache misses belong to layout, appearance changes and reattachment, never a draw.
    private fun prepareArrow() {
        val w = width - 2 * windowInsetPx
        val h = height - 2 * windowInsetPx
        if (visibility != VISIBLE || w <= 0 || h <= 0) return
        dstRect.set(windowInsetPx, windowInsetPx, width - windowInsetPx, height - windowInsetPx)
        val existing = cachedBitmap
        if (existing != null && !existing.isRecycled &&
            cachedWidth == w && cachedHeight == h && cachedColor == pointerColor
        ) {
            return
        }
        // View 仍附着窗口时不调用 recycle()，避免硬件加速下 RenderThread 回放上一帧 DisplayList 产生竞态
        cachedBitmap = null

        val targetScale = cursorSupersampleScale(w, h)
        val bw = (w * targetScale).roundToInt().coerceAtLeast(w)
        val bh = (h * targetScale).roundToInt().coerceAtLeast(h)
        val bmp = runCatching { Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888) }.getOrNull()
            ?: (if (bw != w || bh != h) runCatching { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) }.getOrNull() else null)
            ?: return
        bmp.density = Bitmap.DENSITY_NONE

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
        val lightFill = Color.luminance(pointerColor) > 0.5f
        // 描边：用同一路径加粗画一层，圆角更饱满
        outline.pathEffect = corner
        outline.strokeWidth = ring * 2f
        outline.color = if (lightFill) 0xF2141413.toInt() else 0xFFFAF9F5.toInt()
        outline.setShadowLayer(size * 0.06f, 0f, size * 0.03f, 0x59141413)
        c.drawPath(pointer, outline)

        fill.pathEffect = corner
        fill.color = pointerColor
        c.drawPath(pointer, fill)

        cachedBitmap = bmp
        cachedWidth = w
        cachedHeight = h
        cachedColor = pointerColor
    }

    /**
     * 安全释放光标预渲染缓存引用（供隐藏/最小化/内存紧张时调用）：
     * 不在 View 仍附着窗口时同步调用 recycle()，避免 RenderThread 仍在回放上一帧 DisplayList 产生竞态崩溃；
     * API 26+ Bitmap 像素由 NativeAllocationRegistry 自动回收，彻底脱离窗口后再在 onDetachedFromWindow 立即 recycle。
     */
    fun releaseCachedBitmap() {
        cachedBitmap = null
        cachedWidth = 0
        cachedHeight = 0
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE) {
            stopDynamics(resetVisuals = true)
        } else {
            prepareArrow()
        }
    }

    override fun onDetachedFromWindow() {
        stopDynamics(resetVisuals = true)
        cachedBitmap?.recycle()
        cachedBitmap = null
        cachedWidth = 0
        cachedHeight = 0
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = cachedBitmap
        val side = min(width, height)
        if (side <= 0) return
        val hx = cursorWindowHotspotPx(side, dstRect.left).toFloat()
        val armed = longPressArmed || dragArmed
        val c = hx + 0.5f
        // Standalone views may have no extra margin. Fit the complete casing
        // inside the nearer edge, keeping the hotspot at the original pixel.
        val unit = if (armed) {
            val clearance = min(c, side - c).coerceAtLeast(0f)
            min(resources.displayMetrics.density, clearance / CURSOR_RETICLE_RADIUS_DP)
        } else 0f
        if (armed) {
            // The square's corners lie under the ring. Punch out the arrow
            // itself so the target remains visible inside the open reticle.
            val gap = 4.5f * unit
            canvas.save()
            canvas.clipOutRect(c - gap, c - gap, c + gap, c + gap)
        }
        if (bmp != null) {
            if (!dynamicsEnabled || dynamics.isIdentity) {
                canvas.drawBitmap(bmp, null, dstRect, bitmapPaint)
            } else {
                drawTransformed(canvas, bmp, hx)
            }
        }
        if (armed) {
            canvas.restore()
            drawReticle(canvas, c, unit, 3f, 0xFF141413.toInt())
            drawReticle(canvas, c, unit, 1.6f, reticleAccent)
            // Integer pixel boundaries, independent of the arrow's transforms.
            pinpoint.color = Color.WHITE
            canvas.drawRect(hx - 1f, hx - 1f, hx + 2f, hx + 2f, pinpoint)
            pinpoint.color = Color.BLACK
            canvas.drawRect(hx, hx, hx + 1f, hx + 1f, pinpoint)
        }
    }

    private fun drawReticle(canvas: Canvas, c: Float, unit: Float, strokeDp: Float, color: Int) {
        val radius = 5.5f * unit
        val tip = (CURSOR_RETICLE_RADIUS_DP - 1.5f) * unit
        reticle.strokeWidth = strokeDp * unit
        reticle.color = color
        canvas.drawCircle(c, c, radius, reticle)
        canvas.drawLine(c - tip, c, c - radius, c, reticle)
        canvas.drawLine(c + radius, c, c + tip, c, reticle)
        canvas.drawLine(c, c - tip, c, c - radius, reticle)
        canvas.drawLine(c, c + radius, c, c + tip, reticle)
    }

    private fun drawTransformed(canvas: Canvas, bmp: Bitmap, hx: Float) {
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
        canvas.drawBitmap(bmp, null, dstRect, bitmapPaint)
        canvas.restore()
    }
}
