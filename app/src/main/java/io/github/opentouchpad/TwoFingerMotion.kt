package io.github.opentouchpad

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin

internal const val TWO_FINGER_STREAM_MIN_API = 36
internal const val TWO_FINGER_ZOOM_MIN_SCALE = 0.20f
internal const val TWO_FINGER_ZOOM_MIN_CONTROL_RADIUS_DP = 48f
internal const val TWO_FINGER_SHRINK_MIN_END_DP = 88f
internal const val TWO_FINGER_SHRINK_MAX_START_RADIUS_DP = 210f
internal const val TWO_FINGER_SHRINK_BOOST_SPAN = 0.15f
internal const val TWO_FINGER_ZOOM_DEADZONE_DEG = 12f
internal const val TWO_FINGER_ZOOM_MIN_ROTATE_PERP_DP = 18f
private const val TWO_FINGER_SHRINK_LOCK_TAN = 0.4877326f // tan(26 deg)
internal const val TWO_FINGER_ZOOM_MAX_ROTATE_DEG = 360f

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
    val spacing = CursorTuning.Slider("twoFingerSpacingDp", 24..320, 4, 64)
    val sliders = listOf(handSize, spacing).associateBy { it.key }
}

internal enum class TwoFingerState { DEFAULT, ANCHOR, ZOOM }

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
    private val diameterLimit = if (mode == TwoFingerState.ZOOM) minOf(right, bottom) else limit
    private val radius = minOf(TwoFingerLayout.spacing.normalize(spacingDp) * density, diameterLimit) / 2f
    // Keep a comfortable virtual lever arm for zoom/rotate input even at minimum fingertip spacing.
    private val controlRadius = maxOf(radius, TWO_FINGER_ZOOM_MIN_CONTROL_RADIUS_DP * density)
    private val minControlRadius = controlRadius * TWO_FINGER_ZOOM_MIN_SCALE
    private val marginX = if (horizontal) radius else 0f
    private val marginY = if (!horizontal) radius else 0f
    private fun center(x: Float, y: Float) = TrailPoint(
        x.coerceIn(marginX, right - marginX), y.coerceIn(marginY, bottom - marginY),
    )
    private val pivot = center(origin.x, origin.y)
    private val trail = mutableListOf(origin)
    private val baseAngleRad = if (horizontal) 0.0 else Math.PI / 2.0
    private val v0x = if (horizontal) controlRadius else 0f
    private val v0y = if (horizontal) 0f else controlRadius
    private var prevVx = v0x
    private var prevVy = v0y
    private var lastAngleRad = baseAngleRad
    private var unwrappedDeg = 0f
    private var zoomScale = 1f
    private var coreLocked = false
    private var rotationUnlocked = false
    private var rotationDeadzoneDeg = TWO_FINGER_ZOOM_DEADZONE_DEG
    private var lockedAngleDeg = 0f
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
        prevVx = v0x
        prevVy = v0y
        lastAngleRad = baseAngleRad
        unwrappedDeg = 0f
        zoomScale = 1f
        coreLocked = false
        rotationUnlocked = false
        rotationDeadzoneDeg = TWO_FINGER_ZOOM_DEADZONE_DEG
        lockedAngleDeg = 0f
        if (show) preview()
    }

    fun preview() {
        backend.preview(frame())
    }

    private fun segmentDistanceToOrigin(x0: Float, y0: Float, x1: Float, y1: Float): Float {
        val dx = x1 - x0
        val dy = y1 - y0
        val lenSq = dx * dx + dy * dy
        if (lenSq == 0f) return hypot(x0, y0)
        val t = (-(x0 * dx + y0 * dy) / lenSq).coerceIn(0f, 1f)
        return hypot(x0 + t * dx, y0 + t * dy)
    }

    private fun updateZoom(dx: Float, dy: Float) {
        val vx = v0x + dx
        val vy = v0y + dy
        if (!rotationUnlocked) {
            val along = if (horizontal) dx else dy
            val perp = if (horizontal) dy else -dx
            val absPerp = abs(perp)
            val axial = controlRadius + along
            val minPerp = TWO_FINGER_ZOOM_MIN_ROTATE_PERP_DP * density
            val polarDeg = if (axial > minControlRadius) {
                Math.toDegrees(atan2(perp.toDouble(), axial.toDouble())).toFloat()
            } else 0f
            // Shrinking approaches the center where a fixed polar cone narrows to a few pixels.
            // Require a deliberate sideways break beyond both minPerp and the inward shrink cone.
            val shouldUnlock = axial > minControlRadius && absPerp >= minPerp && if (along < 0f) {
                absPerp > -along * TWO_FINGER_SHRINK_LOCK_TAN
            } else {
                abs(polarDeg) > TWO_FINGER_ZOOM_DEADZONE_DEG
            }
            if (!shouldUnlock) {
                zoomScale = if (along < 0f) {
                    (axial / controlRadius).coerceAtLeast(TWO_FINGER_ZOOM_MIN_SCALE)
                } else {
                    hypot(axial.toDouble(), perp.toDouble()).toFloat() / controlRadius
                }
                if (axial > minControlRadius) lockedAngleDeg = polarDeg
                return
            }
            rotationUnlocked = true
            rotationDeadzoneDeg = maxOf(TWO_FINGER_ZOOM_DEADZONE_DEG, abs(lockedAngleDeg))
            lastAngleRad = baseAngleRad
            unwrappedDeg = 0f
            prevVx = v0x
            prevVy = v0y
        }
        if (coreLocked) {
            val proj = vx * cos(lastAngleRad).toFloat() + vy * sin(lastAngleRad).toFloat()
            if (proj < minControlRadius) {
                zoomScale = TWO_FINGER_ZOOM_MIN_SCALE
                return
            }
            coreLocked = false
        } else if (segmentDistanceToOrigin(prevVx, prevVy, vx, vy) < minControlRadius) {
            // Pulling through the center core clamps to minimum scale instead of flipping 180 degrees.
            coreLocked = true
            zoomScale = TWO_FINGER_ZOOM_MIN_SCALE
            return
        }
        val angleRad = atan2(vy.toDouble(), vx.toDouble())
        var deltaRad = angleRad - lastAngleRad
        if (deltaRad > Math.PI) deltaRad -= 2.0 * Math.PI
        else if (deltaRad < -Math.PI) deltaRad += 2.0 * Math.PI
        lastAngleRad = angleRad
        val maxRaw = TWO_FINGER_ZOOM_MAX_ROTATE_DEG + rotationDeadzoneDeg
        unwrappedDeg = (unwrappedDeg + Math.toDegrees(deltaRad).toFloat()).coerceIn(-maxRaw, maxRaw)
        zoomScale = (hypot(vx.toDouble(), vy.toDouble()).toFloat() / controlRadius)
            .coerceAtLeast(TWO_FINGER_ZOOM_MIN_SCALE)
        prevVx = vx
        prevVy = vy
    }

    private fun effectiveDegrees(): Float = when {
        abs(unwrappedDeg) <= rotationDeadzoneDeg -> 0f
        unwrappedDeg > 0f -> unwrappedDeg - rotationDeadzoneDeg
        else -> unwrappedDeg + rotationDeadzoneDeg
    }

    fun move(dx: Float, dy: Float, x: Float, y: Float, held: Boolean) {
        when (mode) {
            TwoFingerState.ANCHOR -> {
                if (!held) trail.clear()
                sample(point(x, y))
            }
            TwoFingerState.DEFAULT -> sample(center(pivot.x + dx, pivot.y + dy))
            TwoFingerState.ZOOM -> updateZoom(dx, dy)
        }
        backend.preview(frame())
    }

    private fun offset(p: TrailPoint, distance: Float) =
        if (horizontal) point(p.x + distance, p.y) else point(p.x, p.y + distance)

    // Android ScaleGestureDetector ignores pinches below ~27mm (~170dp).
    // When shrinking, open the starting fingertips wide first while preserving scale.
    private fun shrinkPair(scale: Float, maxStart: Float): Pair<Float, Float> {
        val boost = ((1f - scale) / TWO_FINGER_SHRINK_BOOST_SPAN).coerceIn(0f, 1f)
        val cap = minOf(maxStart, minOf(right, bottom) / 2f, TWO_FINGER_SHRINK_MAX_START_RADIUS_DP * density)
        val targetEnd = minOf(cap, maxOf(radius, TWO_FINGER_SHRINK_MIN_END_DP * density))
        val desiredEnd = radius + (targetEnd - radius) * boost
        val start = (desiredEnd / scale).coerceIn(radius, cap)
        return start to start * scale
    }

    private fun zoomFrame(): TwoFingerFrame {
        val deg = effectiveDegrees()
        val rawScale = zoomScale
        if (deg == 0f) {
            // Use the same center for both endpoints. Shift only as far as the wider pair needs.
            val (start, end) = if (rawScale < 1f) {
                shrinkPair(rawScale, limit / 2f)
            } else {
                radius to minOf(radius * rawScale, limit / 2f)
            }
            val reach = maxOf(start, end)
            val mid = if (horizontal) point(origin.x.coerceIn(reach, right - reach), origin.y)
            else point(origin.x, origin.y.coerceIn(reach, bottom - reach))
            fun straight(sign: Float) = listOf(offset(mid, start * sign), offset(mid, end * sign))
            return TwoFingerFrame(straight(-1f), straight(1f), scale = end / start)
        }
        // At most 4 degrees per chord. Radial error between samples is below 0.061%.
        val steps = ceil(abs(deg) / 4f).toInt()
        val halfW = right.toDouble() / 2.0
        val halfH = bottom.toDouble() / 2.0
        val (start, end) = if (rawScale < 1f) {
            val s = rawScale.toDouble()
            var maxStart = Double.POSITIVE_INFINITY
            for (i in 0..steps) {
                val t = i.toDouble() / steps
                val angle = baseAngleRad + Math.toRadians(deg.toDouble() * t)
                val rMax = minOf(halfW / abs(cos(angle)), halfH / abs(sin(angle)))
                maxStart = minOf(maxStart, rMax / s.pow(t))
            }
            shrinkPair(rawScale, maxStart.toFloat())
        } else {
            val r0 = radius.toDouble()
            var maxEnd = hypot(halfW, halfH)
            for (i in 1..steps) {
                val t = i.toDouble() / steps
                val angle = baseAngleRad + Math.toRadians(deg.toDouble() * t)
                val rMax = minOf(halfW / abs(cos(angle)), halfH / abs(sin(angle)))
                maxEnd = minOf(maxEnd, r0 * (rMax / r0).pow(1.0 / t))
            }
            radius to minOf(radius * rawScale, maxEnd.toFloat())
        }
        val r0 = start.toDouble()
        val ratio = (end / start).toDouble()
        val ox = FloatArray(steps + 1)
        val oy = FloatArray(steps + 1)
        var maxAbsX = 0f
        var maxAbsY = 0f
        for (i in 0..steps) {
            val t = i.toDouble() / steps
            val r = r0 * ratio.pow(t)
            val angle = baseAngleRad + Math.toRadians(deg.toDouble() * t)
            val dx = (r * cos(angle)).toFloat()
            val dy = (r * sin(angle)).toFloat()
            ox[i] = dx
            oy[i] = dy
            maxAbsX = maxOf(maxAbsX, abs(dx))
            maxAbsY = maxOf(maxAbsY, abs(dy))
        }
        val clampedX = minOf(maxAbsX, right / 2f)
        val clampedY = minOf(maxAbsY, bottom / 2f)
        val midX = origin.x.coerceIn(clampedX, right - clampedX)
        val midY = origin.y.coerceIn(clampedY, bottom - clampedY)
        fun spiral(sign: Float) = List(steps + 1) { i ->
            point(midX + sign * ox[i], midY + sign * oy[i])
        }
        return TwoFingerFrame(spiral(-1f), spiral(1f), degrees = deg, scale = end / start)
    }

    private fun frame(): TwoFingerFrame = when (mode) {
        TwoFingerState.ANCHOR -> TwoFingerFrame(listOf(origin), path().toList(), anchored = true)
        TwoFingerState.DEFAULT -> path().let { samples ->
            TwoFingerFrame(samples.map { offset(it, -radius) }, samples.map { offset(it, radius) })
        }
        TwoFingerState.ZOOM -> zoomFrame()
    }

    fun finish(
        moved: Boolean, held: Boolean, vx: Float, vy: Float,
        longPressMs: Int, settleMs: Int, pinchMs: Long,
    ) {
        if (trail.last() != position) appendTrailPoint(trail, position.x, position.y, 0f)
        val plan = when {
            mode == TwoFingerState.ZOOM -> {
                val zoom = zoomFrame()
                val unchanged = zoom.degrees == null && abs(zoom.scale!! - 1f) < 1e-4f
                if (!moved || unchanged) null else {
                    val deg = abs(zoom.degrees ?: 0f)
                    TwoFingerPlan(zoom, maxOf(pinchMs, (deg * 3f).toLong()))
                }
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
