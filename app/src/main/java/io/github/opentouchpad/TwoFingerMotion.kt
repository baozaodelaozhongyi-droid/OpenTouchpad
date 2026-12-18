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

internal object TwoFingerTiming {
    val longPress = CursorTuning.Slider("twoFingerLongPressMs", 150..1500, 50, 450)
    val stageHold = CursorTuning.Slider("twoFingerStageHoldMs", 200..1500, 50, 400)
    val doubleTap = CursorTuning.Slider("twoFingerDoubleTapMs", 140..500, 20, 240)
    val sliders = listOf(longPress, stageHold, doubleTap).associateBy { it.key }
}

enum class TwoFingerOrientation(val id: String) {
    HORIZONTAL("horizontal"), VERTICAL("vertical");

    companion object {
        const val KEY = "twoFingerOrientation"
        fun fromId(id: String?) = entries.firstOrNull { it.id == id } ?: HORIZONTAL
    }
}

internal object TwoFingerLayout {
    val handSize = CursorTuning.Slider("twoFingerHandSizeDp", CURSOR_MIN_DP..CURSOR_MAX_DP, 1, 40)
    val spacing = CursorTuning.Slider("twoFingerSpacingDp", 24..240, 4, 64)
    val sliders = listOf(handSize, spacing).associateBy { it.key }
}

internal enum class TwoFingerState { DEFAULT, ANCHOR, ZOOM, ROTATE }

/** Geometry for one contact. The anchor, when present, remains at the supplied origin. */
internal class TwoFingerMotion(
    val mode: TwoFingerState,
    x: Float,
    y: Float,
    width: Int,
    height: Int,
    private val density: Float,
    private val backend: TwoFingerBackend,
    orientation: TwoFingerOrientation = TwoFingerOrientation.HORIZONTAL,
    spacingDp: Int = TwoFingerLayout.spacing.default,
) {
    init {
        require(width >= 2 && height >= 2 && density > 0f && density.isFinite())
        require(x.isFinite() && y.isFinite())
    }

    private val right = width - 1f
    private val bottom = height - 1f
    private fun point(x: Float, y: Float) = TrailPoint(x.coerceIn(0f, right), y.coerceIn(0f, bottom))
    private val origin = point(x, y)
    private val horizontal = orientation == TwoFingerOrientation.HORIZONTAL
    private val limit = if (horizontal) right else bottom
    private val diameterLimit = if (mode == TwoFingerState.ROTATE) minOf(right, bottom) else limit
    private val radius = minOf(TwoFingerLayout.spacing.normalize(spacingDp) * density, diameterLimit) / 2f
    private val marginX = if (horizontal || mode == TwoFingerState.ROTATE) radius else 0f
    private val marginY = if (!horizontal || mode == TwoFingerState.ROTATE) radius else 0f
    private fun center(x: Float, y: Float) = TrailPoint(
        x.coerceIn(marginX, right - marginX), y.coerceIn(marginY, bottom - marginY),
    )
    private val pivot = center(origin.x, origin.y)
    private val trail = mutableListOf(origin)
    private var value = 0f
    val anchored get() = mode == TwoFingerState.ANCHOR
    val pan get() = mode == TwoFingerState.DEFAULT
    var position = origin
        private set

    // Keep a live endpoint independent of the density-spaced path knots.
    private fun sample(tip: TrailPoint) {
        position = tip
        appendTrailPoint(trail, tip.x, tip.y, 4f * density)
    }

    private fun path() = if (trail.last() == position) trail else trail + position

    fun begin(x: Float, y: Float, show: Boolean = true) {
        trail.clear()
        position = if (anchored) point(x, y) else pivot
        trail += position
        value = 0f
        if (show) preview()
    }

    fun preview() {
        backend.preview(frame())
    }

    fun move(dx: Float, dy: Float, x: Float, y: Float, held: Boolean) {
        when (mode) {
            TwoFingerState.ANCHOR -> {
                if (!held) trail.clear()
                sample(point(x, y))
            }
            TwoFingerState.DEFAULT -> sample(center(pivot.x + dx, pivot.y + dy))
            TwoFingerState.ZOOM -> {
                value = (-dy / density / 72f).coerceIn(-2f, 1.5f)
                if (value > 0f && radius == limit / 2f) value = 0f
            }
            else -> value = (dx / density * 1.5f).coerceIn(-360f, 360f)
        }
        backend.preview(frame())
    }

    private fun offset(p: TrailPoint, distance: Float) =
        if (horizontal) point(p.x + distance, p.y) else point(p.x, p.y + distance)

    private fun frame(): TwoFingerFrame = when (mode) {
        TwoFingerState.ANCHOR -> TwoFingerFrame(listOf(origin), path().toList(), anchored = true)
        TwoFingerState.DEFAULT -> path().let { samples ->
            TwoFingerFrame(samples.map { offset(it, -radius) }, samples.map { offset(it, radius) })
        }
        TwoFingerState.ZOOM -> {
            // Use the same center for both endpoints. Shift only as far as the wider pair needs.
            val end = minOf(radius * 2f.pow(value), limit / 2f)
            val scale = end / radius
            val reach = maxOf(radius, end)
            val mid = if (horizontal) point(origin.x.coerceIn(reach, right - reach), origin.y)
                else point(origin.x, origin.y.coerceIn(reach, bottom - reach))
            fun zoom(sign: Float) = listOf(offset(mid, radius * sign), offset(mid, end * sign))
            TwoFingerFrame(zoom(-1f), zoom(1f), scale = scale)
        }
        else -> {
            // At most 4 degrees per chord. Radial error between samples is below 0.061%.
            val steps = ceil(abs(value) / 4f).toInt().coerceAtLeast(1)
            fun arc(sign: Float) = List(steps + 1) { i ->
                val angle = Math.toRadians((if (horizontal) 0.0 else 90.0) + value.toDouble() * i / steps)
                point(pivot.x + sign * radius * cos(angle).toFloat(), pivot.y + sign * radius * sin(angle).toFloat())
            }
            TwoFingerFrame(arc(-1f), arc(1f), degrees = value)
        }
    }

    fun finish(
        moved: Boolean, held: Boolean, vx: Float, vy: Float,
        longPressMs: Int, settleMs: Int, pinchMs: Long,
    ) {
        if (trail.last() != position) appendTrailPoint(trail, position.x, position.y, 0f)
        val plan = when {
            !pan && !anchored -> if (!moved || value == 0f) null else {
                val duration = if (mode == TwoFingerState.ROTATE) {
                    maxOf(pinchMs, (abs(value) * 3).toLong())
                } else pinchMs
                TwoFingerPlan(frame(), duration)
            }
            moved && !held -> null
            !moved -> TwoFingerPlan(frame(), if (held) longPressMs.toLong() else TAP_STROKE_DURATION_MS)
            trail.size < 2 -> null
            else -> {
                val swipe = if (pan) planCustomSwipe(
                    pivot.x, pivot.y, position.x, position.y, vx, vy, MIN_DRAG_DISTANCE_PX,
                    density, right.toInt() + 1, bottom.toInt() + 1, settleMs,
                ) else null
                if (swipe?.isInertial == true) {
                    position = center(swipe.targetX, swipe.targetY)
                    if (position != trail.last()) appendTrailPoint(trail, position.x, position.y, 0f)
                }
                TwoFingerPlan(
                    frame(), swipe?.durationMs ?: dragMoveDurationMs(trailLength(trail)),
                    settleMs = swipe?.settleDurationMs ?: settleMs.toLong(),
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
}
