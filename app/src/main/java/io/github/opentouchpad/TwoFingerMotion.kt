package io.github.opentouchpad

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

internal const val TWO_FINGER_STREAM_MIN_API = 36

/** A frame in screen coordinates. A singleton path means stationary contact. */
internal class TwoFingerFrame(
    val first: List<TrailPoint>,
    val second: List<TrailPoint>,
    val degrees: Float? = null,
    val scale: Float? = null,
    val anchored: Boolean = false,
    val pinOnly: Boolean = false,
)

internal class TwoFingerPlan(
    val frame: TwoFingerFrame,
    val durationMs: Long,
    val holdMs: Long = 0,
    val settleMs: Long = 0,
)

internal interface TwoFingerBackend {
    fun preview(frame: TwoFingerFrame)
    fun release(plan: TwoFingerPlan)
    fun clear()
}

// API level alone does not establish that physical input and injection can coexist.
internal fun selectTwoFingerBackend(
    api: Int,
    requested: Boolean,
    release: TwoFingerBackend,
    verifiedStream: TwoFingerBackend? = null,
): TwoFingerBackend =
    if (requested && api >= TWO_FINGER_STREAM_MIN_API && verifiedStream != null) verifiedStream else release

/** One mode selection, potentially many independent pad strokes. */
internal class TwoFingerMotion(
    val mode: PadAction,
    x: Float,
    y: Float,
    width: Int,
    height: Int,
    private val density: Float,
    private val backend: TwoFingerBackend,
) {
    init {
        require(mode.isTwoFinger && width >= 2 && height >= 2 && density > 0f && density.isFinite())
        require(x.isFinite() && y.isFinite())
    }

    private val right = width - 1f
    private val bottom = height - 1f
    private fun point(x: Float, y: Float) = TrailPoint(x.coerceIn(0f, right), y.coerceIn(0f, bottom))
    private val origin = point(x, y)
    private val roomX = minOf(origin.x, right - origin.x)
    private val roomY = minOf(origin.y, bottom - origin.y)
    private val horizontal = roomX >= roomY
    private val limit = if (horizontal) right else bottom
    private val room = maxOf(roomX, roomY)
    private val radius = when (mode) {
        PadAction.TWO_FINGER_ROTATE -> minOf(72f * density, maxOf(28f * density, minOf(roomX, roomY)), minOf(right, bottom) / 2)
        PadAction.TWO_FINGER_ZOOM -> minOf(144f * density, maxOf(64f * density, room), limit / 2)
        else -> minOf(24f * density, limit / 2)
    }
    private val marginX = if (horizontal || mode == PadAction.TWO_FINGER_ROTATE) radius else 0f
    private val marginY = if (!horizontal || mode == PadAction.TWO_FINGER_ROTATE) radius else 0f
    private fun center(x: Float, y: Float) = TrailPoint(
        x.coerceIn(marginX, right - marginX), y.coerceIn(marginY, bottom - marginY),
    )
    private val pivot = center(origin.x, origin.y)
    private val trail = mutableListOf(origin)
    private var value = 0f
    val anchored get() = mode == PadAction.TWO_FINGER_ANCHOR
    val pan get() = mode == PadAction.TWO_FINGER_PAN
    val position get() = trail.last()

    fun begin(x: Float, y: Float) {
        trail.clear()
        trail += if (anchored) point(x, y) else pivot
        value = 0f
        backend.preview(frame())
    }

    fun move(dx: Float, dy: Float, x: Float, y: Float, held: Boolean) {
        when (mode) {
            PadAction.TWO_FINGER_ANCHOR -> {
                if (!held) trail.clear()
                val tip = point(x, y)
                appendTrailPoint(trail, tip.x, tip.y, 0.5f)
            }
            PadAction.TWO_FINGER_PAN -> {
                val tip = center(pivot.x + dx, pivot.y + dy)
                appendTrailPoint(trail, tip.x, tip.y, 0.5f)
            }
            PadAction.TWO_FINGER_ZOOM -> value = (-dy / density / 72f).coerceIn(-2f, 1.5f)
            else -> value = (dx / density * 1.5f).coerceIn(-360f, 360f)
        }
        backend.preview(frame())
    }

    private fun offset(p: TrailPoint, distance: Float) =
        if (horizontal) point(p.x + distance, p.y) else point(p.x, p.y + distance)

    private fun frame(): TwoFingerFrame = when (mode) {
        PadAction.TWO_FINGER_ANCHOR -> TwoFingerFrame(listOf(origin), trail.toList(), anchored = true)
        PadAction.TWO_FINGER_PAN -> TwoFingerFrame(trail.map { offset(it, -radius) }, trail.map { offset(it, radius) })
        PadAction.TWO_FINGER_ZOOM -> {
            val scale = 2f.pow(value)
            val start = radius / 3f
            fun zoom(sign: Float) = listOf(offset(pivot, start * sign), offset(pivot, start * sign * scale))
            TwoFingerFrame(zoom(-1f), zoom(1f), scale = scale)
        }
        else -> {
            // At most 4 degrees per chord. Radial error between samples is below 0.061%.
            val steps = ceil(abs(value) / 4f).toInt().coerceAtLeast(1)
            fun arc(sign: Float) = List(steps + 1) { i ->
                val angle = Math.toRadians(value.toDouble() * i / steps)
                point(pivot.x + sign * radius * cos(angle).toFloat(), pivot.y + sign * radius * sin(angle).toFloat())
            }
            TwoFingerFrame(arc(-1f), arc(1f), degrees = value)
        }
    }

    fun finish(
        moved: Boolean, held: Boolean, vx: Float, vy: Float,
        longPressMs: Int, holdMs: Int, settleMs: Int, pinchMs: Long,
    ) {
        val plan = when {
            !pan && !anchored -> if (!moved || value == 0f) null else {
                val duration = if (mode == PadAction.TWO_FINGER_ROTATE) {
                    maxOf(pinchMs, (abs(value) * 3).toLong())
                } else pinchMs
                TwoFingerPlan(frame(), duration)
            }
            // Moving without a hold positions B. A hold without a move only arms the drag.
            anchored && (held != moved) -> null
            !moved -> TwoFingerPlan(frame(), if (held) longPressMs.toLong() else TAP_STROKE_DURATION_MS)
            trail.size < 2 -> null
            else -> {
                val swipe = if (pan && !held) planCustomSwipe(
                    pivot.x, pivot.y, position.x, position.y, vx, vy, MIN_DRAG_DISTANCE_PX,
                    density, right.toInt() + 1, bottom.toInt() + 1, settleMs,
                ) else null
                if (swipe?.isInertial == true) trail += center(swipe.targetX, swipe.targetY)
                TwoFingerPlan(
                    frame(), swipe?.durationMs ?: dragMoveDurationMs(trailLength(trail)),
                    if (held && pan) holdMs.toLong() else 0L,
                    swipe?.settleDurationMs ?: settleMs.toLong(),
                )
            }
        }
        idle()
        if (plan != null) backend.release(plan)
    }

    fun idle() {
        // Between contacts keep only the pin. Even opposite corners must
        // never leave a screen-sized surface allocated while idle.
        if (anchored) {
            backend.preview(TwoFingerFrame(listOf(origin), listOf(position), anchored = true, pinOnly = true))
        } else backend.clear()
    }

    fun close() = backend.clear()
}
