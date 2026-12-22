package io.github.opentouchpad

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin

internal const val LIVE_GESTURE_MIN_API = BuildConfig.LIVE_GESTURE_MIN_API
internal const val TWO_FINGER_ZOOM_MIN_SCALE = 0.20f
internal const val TWO_FINGER_ZOOM_CORE_LOCK_SCALE = 0.35f
internal const val TWO_FINGER_ZOOM_MIN_CONTROL_RADIUS_DP = 48f
internal const val TWO_FINGER_SHRINK_MIN_END_DP = 88f
internal const val TWO_FINGER_SHRINK_MAX_START_RADIUS_DP = 270f
internal const val TWO_FINGER_SHRINK_EDGE_INSET_X_DP = 24f
internal const val TWO_FINGER_SHRINK_EDGE_INSET_Y_DP = 56f
internal const val TWO_FINGER_SHRINK_BOOST_SPAN = 0.15f
private const val ROTATION_DEGREES_PER_DP = 1.5f

// GestureDescription rounds path samples to pixels. A continuation with no
// pixel change and no lift produces zero events and Android cancels it.
internal fun pixelPoint(x: Float, y: Float) = TrailPoint(Math.round(x).toFloat(), Math.round(y).toFloat())
internal fun TrailPoint.pixel() = pixelPoint(x, y)

internal data class FingerPair(val a: TrailPoint, val b: TrailPoint)

/** A frame in screen coordinates. A singleton path means stationary contact. */
internal class TwoFingerFrame(
    val first: List<TrailPoint>,
    val second: List<TrailPoint>,
    val degrees: Float? = null,
    val scale: Float? = null,
    val anchored: Boolean = false,
    val pinOnly: Boolean = false,
    val handsOnly: Boolean = false,
)

internal class TwoFingerPlan(
    val frame: TwoFingerFrame,
    val durationMs: Long,
    val holdMs: Long = 0,
    val settleMs: Long = 0,
)

internal interface TwoFingerBackend {
    val needsReleasePath: Boolean get() = true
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
    if (requested && api >= LIVE_GESTURE_MIN_API && verifiedStream != null) verifiedStream else release

internal object TwoFingerTiming {
    val longPress = CursorTuning.Slider("twoFingerLongPressMs", 150..1500, 50, 450)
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
}

internal val twoFingerSliders = listOf(
    TwoFingerLayout.handSize, TwoFingerLayout.spacing, TwoFingerTiming.longPress,
).associateBy { it.key }

internal enum class TwoFingerState(val adjusting: Boolean = false) {
    DEFAULT, ANCHOR, ZOOM(true), ROTATE(true)
}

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
    private val liveZoom: Boolean = false,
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
    private val diameterLimit = if (mode.adjusting) minOf(right, bottom) else limit
    private val radius = minOf(TwoFingerLayout.spacing.normalize(spacingDp) * density, diameterLimit) / 2f
    // Keep a comfortable virtual lever arm for zoom input even at minimum fingertip spacing.
    private val controlRadius = maxOf(radius, TWO_FINGER_ZOOM_MIN_CONTROL_RADIUS_DP * density)
    private val coreLockRadius = controlRadius * TWO_FINGER_ZOOM_CORE_LOCK_SCALE
    // Reserve the entire circle up front so the pivot never walks during a turn.
    private val marginX = if (horizontal || mode == TwoFingerState.ROTATE) radius else 0f
    private val marginY = if (!horizontal || mode == TwoFingerState.ROTATE) radius else 0f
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
    private var zoomAngleRad = baseAngleRad
    private var liveAxis: TrailPoint? = null
    private var zoomLine: ZoomLine? = null
    private var handsOnly = false
    private var coreLocked = false
    private var degrees = 0f
    private var zoomScale = 1f
    val anchored get() = mode == TwoFingerState.ANCHOR
    val pan get() = mode == TwoFingerState.DEFAULT
    var position = origin
        private set

    // Keep a live endpoint independent of the density-spaced path knots.
    private fun sample(tip: TrailPoint) {
        position = tip
        // Once live injection owns a held pan or anchor, the preview uses
        // only its first and latest points. Avoid compacting a never-replayed trail.
        if (handsOnly && !backend.needsReleasePath) return
        appendTrailPoint(trail, tip.x, tip.y, 4f * density)
    }

    private fun path(snapshot: Boolean, tipsOnly: Boolean): List<TrailPoint> = when {
        // No trail to paint. The live backend needs both the initial and current tips.
        tipsOnly -> listOf(trail.first(), position)
        trail.last() != position -> trail + position
        snapshot -> trail.toList()
        else -> trail
    }

    fun begin(x: Float, y: Float, show: Boolean = true) {
        trail.clear()
        position = if (anchored) point(x, y) else pivot
        trail += position
        prevVx = v0x
        prevVy = v0y
        zoomAngleRad = baseAngleRad
        liveAxis = null
        zoomLine = null
        handsOnly = false
        coreLocked = false
        degrees = 0f
        zoomScale = 1f
        if (show) preview()
    }

    fun preview() {
        backend.preview(frame())
    }

    fun hold() {
        handsOnly = pan || anchored
        preview()
    }

    private fun segmentDistanceToOrigin(x0: Float, y0: Float, x1: Float, y1: Float): Float {
        val dx = x1 - x0
        val dy = y1 - y0
        val lenSq = dx * dx + dy * dy
        if (lenSq == 0f) return hypot(x0, y0)
        val t = (-(x0 * dx + y0 * dy) / lenSq).coerceIn(0f, 1f)
        return hypot(x0 + t * dx, y0 + t * dy)
    }

    private fun mapZoomScale(raw: Float): Float = if (raw < 1f) {
        2.0.pow((raw - 1f).toDouble()).toFloat().coerceAtLeast(TWO_FINGER_ZOOM_MIN_SCALE)
    } else {
        raw
    }

    private fun updateZoom(dx: Float, dy: Float) {
        // The input engine has removed the initial slop. Choose the line once,
        // before DOWN, so a curved drag cannot rotate an ongoing pinch.
        if (liveZoom && liveAxis == null) {
            val distance = hypot(dx, dy)
            if (distance > 0f) {
                val along = if (horizontal) dx else dy
                val signedDistance = if (along < 0f) -distance else distance
                liveAxis = TrailPoint(dx / signedDistance, dy / signedDistance)
                zoomLine = null
            }
        }
        val vx = v0x + dx
        val vy = v0y + dy
        if (coreLocked) {
            val proj = vx * cos(zoomAngleRad).toFloat() + vy * sin(zoomAngleRad).toFloat()
            if (proj < coreLockRadius) {
                zoomScale = mapZoomScale(proj / controlRadius)
                return
            }
            coreLocked = false
        } else if (segmentDistanceToOrigin(prevVx, prevVy, vx, vy) < coreLockRadius) {
            // Pulling through the center core freezes the pinch axis and clamps scale cleanly instead of flipping.
            coreLocked = true
            val proj = vx * cos(zoomAngleRad).toFloat() + vy * sin(zoomAngleRad).toFloat()
            zoomScale = mapZoomScale(proj / controlRadius)
            return
        }
        zoomAngleRad = atan2(vy.toDouble(), vx.toDouble())
        zoomScale = mapZoomScale(hypot(vx.toDouble(), vy.toDouble()).toFloat() / controlRadius)
        prevVx = vx
        prevVy = vy
    }

    fun move(dx: Float, dy: Float, x: Float, y: Float, held: Boolean, show: Boolean = true) {
        handsOnly = held && (pan || anchored)
        when (mode) {
            TwoFingerState.ANCHOR -> {
                if (!held) trail.clear()
                sample(point(x, y))
            }
            TwoFingerState.DEFAULT -> sample(center(pivot.x + dx, pivot.y + dy))
            TwoFingerState.ZOOM -> updateZoom(dx, dy)
            TwoFingerState.ROTATE -> degrees = (dx / density * ROTATION_DEGREES_PER_DP).coerceIn(-360f, 360f)
        }
        if (show) preview()
    }

    private fun offset(p: TrailPoint, distance: Float) =
        if (horizontal) point(p.x + distance, p.y) else point(p.x, p.y + distance)

    // Android ScaleGestureDetector ignores pinches below ~27mm (~170dp).
    // When shrinking, open the starting fingertips wide first while preserving scale.
    private fun shrinkPair(scale: Float, maxStart: Float): Pair<Float, Float> {
        val boost = ((1f - scale) / TWO_FINGER_SHRINK_BOOST_SPAN).coerceIn(0f, 1f)
        val cap = minOf(maxStart, TWO_FINGER_SHRINK_MAX_START_RADIUS_DP * density)
        val targetEnd = minOf(cap, maxOf(radius, TWO_FINGER_SHRINK_MIN_END_DP * density))
        val desiredEnd = radius + (targetEnd - radius) * boost
        val start = (desiredEnd / scale).coerceIn(radius, cap)
        return start to start * scale
    }

    private fun zoomFrame(): TwoFingerFrame {
        val cosAngle = cos(zoomAngleRad)
        val sinAngle = sin(zoomAngleRad)
        val ux = cosAngle.toFloat()
        val uy = sinAngle.toFloat()
        val shrinking = zoomScale < 1f
        // Keep shrink start points off status/nav bars and side back-gesture edges so Android
        // delivers both pointers to the target app instead of pulling the notification shade.
        val insetX = if (shrinking) minOf(TWO_FINGER_SHRINK_EDGE_INSET_X_DP * density, right / 2f - radius) else 0f
        val insetY = if (shrinking) minOf(TWO_FINGER_SHRINK_EDGE_INSET_Y_DP * density, bottom / 2f - radius) else 0f
        val halfW = right / 2f - insetX
        val halfH = bottom / 2f - insetY
        val rMax = minOf(
            halfW.toDouble() / abs(cosAngle),
            halfH.toDouble() / abs(sinAngle),
        ).toFloat()
        val (start, end) = if (shrinking) {
            shrinkPair(zoomScale, rMax)
        } else {
            radius to minOf(radius * zoomScale, rMax)
        }
        val reach = maxOf(start, end)
        val loX = minOf(insetX + reach * abs(ux), right / 2f)
        val loY = minOf(insetY + reach * abs(uy), bottom / 2f)
        val midX = origin.x.coerceIn(loX, right - loX)
        val midY = origin.y.coerceIn(loY, bottom - loY)
        return mirrorZoom(midX, midY, ux, uy, start, end)
    }

    private fun mirrorZoom(midX: Float, midY: Float, ux: Float, uy: Float, start: Float, end: Float): TwoFingerFrame {
        fun straight(sign: Float) = listOf(
            point(midX + sign * start * ux, midY + sign * start * uy),
            point(midX + sign * end * ux, midY + sign * end * uy),
        )
        return TwoFingerFrame(straight(-1f), straight(1f), scale = end / start)
    }

    private fun rotationFrame(tipsOnly: Boolean = false): TwoFingerFrame {
        // A full preview/release uses chords of at most 4 degrees. Live
        // dispatch only needs the two endpoints, even for a full turn.
        val steps = if (tipsOnly) 1 else ceil(abs(degrees) / 4f).toInt()
        val first = ArrayList<TrailPoint>(steps + 1)
        val second = ArrayList<TrailPoint>(steps + 1)
        val radians = Math.toRadians(degrees.toDouble())
        for (i in 0..steps) {
            val angle = baseAngleRad + radians * i / steps.coerceAtLeast(1)
            val dx = radius * cos(angle).toFloat()
            val dy = radius * sin(angle).toFloat()
            first += point(pivot.x - dx, pivot.y - dy)
            second += point(pivot.x + dx, pivot.y + dy)
        }
        return TwoFingerFrame(first, second, degrees = degrees)
    }

    private class ZoomLine(
        val cx: Float, val cy: Float, val ux: Float, val uy: Float, val neutral: Float, val maxEnd: Float,
    ) {
        fun end(scale: Float) = minOf(neutral * scale, maxEnd)
    }

    // Project both screen limits onto the chosen line. Reserve room for 1.5x
    // before the first segment, since later segments cannot move the pivot.
    private fun liveZoomLine(): ZoomLine {
        zoomLine?.let { return it }
        val ux = liveAxis?.x ?: if (horizontal) 1f else 0f
        val uy = liveAxis?.y ?: if (horizontal) 0f else 1f
        // A zero component imposes no constraint on the length of the line.
        val extent = minOf(right / abs(ux), bottom / abs(uy))
        val inset = minOf(24f * density, extent / 10f)
        val neutral = maxOf(radius, 96f * density).coerceAtMost((extent - 2f * inset) / 3f)
        val reach = neutral * 1.5f + inset
        val mx = minOf(abs(ux) * reach, right / 2f)
        val my = minOf(abs(uy) * reach, bottom / 2f)
        val cx = origin.x.coerceIn(mx, right - mx)
        val cy = origin.y.coerceIn(my, bottom - my)
        fun available(margin: Float, component: Float) =
            if (component == 0f) Float.POSITIVE_INFINITY else margin / abs(component)
        val limit = minOf(available(minOf(cx, right - cx), ux), available(minOf(cy, bottom - cy), uy))
        // At a near-axis angle, subtracting a tiny margin from an edge can
        // round back to that edge. Never lose the room reserved above.
        return ZoomLine(cx, cy, ux, uy, neutral, maxOf(reach, limit) - inset).also { zoomLine = it }
    }

    private fun liveZoomFrame(): TwoFingerFrame = with(liveZoomLine()) {
        mirrorZoom(cx, cy, ux, uy, neutral, end(zoomScale))
    }

    // High-rate input needs just the rounded pair. Build path lists only for
    // the display callback or fallback release. Read the start only on claim.
    fun livePixels(start: Boolean = false): FingerPair {
        val center = if (start) trail.first() else position
        return when (mode) {
            TwoFingerState.ANCHOR -> FingerPair(origin.pixel(), center.pixel())
            TwoFingerState.DEFAULT -> if (horizontal) {
                mirroredPixels(center.x, center.y, radius, 0f)
            } else {
                mirroredPixels(center.x, center.y, 0f, radius)
            }
            TwoFingerState.ROTATE -> {
                val angle = if (start) baseAngleRad else baseAngleRad + Math.toRadians(degrees.toDouble())
                mirroredPixels(pivot.x, pivot.y, radius * cos(angle).toFloat(), radius * sin(angle).toFloat())
            }
            TwoFingerState.ZOOM -> with(liveZoomLine()) {
                val length = if (start) neutral else end(zoomScale)
                mirroredPixels(cx, cy, ux * length, uy * length)
            }
        }
    }

    private fun mirroredPixels(cx: Float, cy: Float, dx: Float, dy: Float): FingerPair {
        fun pixel(x: Float, y: Float) = pixelPoint(x.coerceIn(0f, right), y.coerceIn(0f, bottom))
        return FingerPair(pixel(cx - dx, cy - dy), pixel(cx + dx, cy + dy))
    }

    internal fun frame(tipsOnly: Boolean = handsOnly): TwoFingerFrame = when (mode) {
        TwoFingerState.ANCHOR -> TwoFingerFrame(
            listOf(origin), path(snapshot = true, tipsOnly = tipsOnly), anchored = true, handsOnly = tipsOnly,
        )
        TwoFingerState.DEFAULT -> path(snapshot = false, tipsOnly = tipsOnly).let { samples ->
            TwoFingerFrame(samples.map { offset(it, -radius) }, samples.map { offset(it, radius) }, handsOnly = tipsOnly)
        }
        TwoFingerState.ZOOM -> if (liveZoom) liveZoomFrame() else zoomFrame()
        TwoFingerState.ROTATE -> rotationFrame(tipsOnly)
    }

    fun finish(
        moved: Boolean, held: Boolean, vx: Float, vy: Float,
        longPressMs: Int, settleMs: Int, pinchMs: Long,
    ) {
        if (trail.last() != position) appendTrailPoint(trail, position.x, position.y, 0f)
        val plan = when {
            mode == TwoFingerState.ZOOM && (!moved || held) -> null
            mode == TwoFingerState.ZOOM -> {
                val zoom = zoomFrame()
                if (abs(zoom.scale!! - 1f) < 1e-4f) null else TwoFingerPlan(zoom, pinchMs)
            }
            mode == TwoFingerState.ROTATE -> {
                if (!moved || degrees == 0f) null
                else TwoFingerPlan(rotationFrame(), maxOf(pinchMs, (abs(degrees) * 3f).toLong()))
            }
            moved && !held -> null
            !moved -> TwoFingerPlan(frame(tipsOnly = false), if (held) longPressMs.toLong() else TAP_STROKE_DURATION_MS)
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
                    frame(tipsOnly = false), swipe?.durationMs ?: dragMoveDurationMs(trailLength(trail)),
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
