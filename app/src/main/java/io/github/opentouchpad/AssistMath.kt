package io.github.opentouchpad

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Translation/scale independent, direction-preserving unistroke path comparison
 * for recorded gesture shortcuts.
 *
 * Tolerates natural hand tilt (bounded ±24° rotation), rectangular-pad aspect stretch,
 * leg-length proportion shifts (symmetric banded DTW with position + tangent direction),
 * and arbitrary starting points on closed loops (circles, triangles, squares).
 */
internal object GesturePaths {
    const val DEFAULT_SAMPLE_COUNT = 32
    const val MATCH_THRESHOLD = 0.28f

    private const val MAX_ROTATION_RAD = (24.0 * PI / 180.0).toFloat()
    private const val DTW_BAND = 10
    private const val TANGENT_WEIGHT = 0.65f
    private const val ROTATION_PENALTY = 0.08f
    private const val ASPECT_PENALTY = 0.03f
    private const val CLOSED_SHIFT_PENALTY = 0.02f
    private const val MIN_2D_EXTENT = 0.45f
    private const val MIN_ASPECT_RATIO = 0.45f
    private const val MAX_ASPECT_RATIO = 2.25f
    private const val MIN_ASPECT_LOG_DELTA = 0.04f
    private const val CLOSED_MIN_PATH_LEN = 2.5f
    private const val CLOSED_MAX_END_GAP = 0.95f

    fun pathLength(points: List<Pair<Float, Float>>): Float {
        if (points.size < 2) return 0f
        var total = 0f
        for (i in 0 until points.lastIndex) {
            val a = points[i]
            val b = points[i + 1]
            if (!a.first.isFinite() || !a.second.isFinite() || !b.first.isFinite() || !b.second.isFinite()) continue
            total += hypot(b.first - a.first, b.second - a.second)
        }
        return total
    }

    fun normalize(points: List<Pair<Float, Float>>, count: Int = DEFAULT_SAMPLE_COUNT): List<Pair<Float, Float>> {
        if (points.size < 2 || count < 2) return emptyList()
        val finite = if (points.all { it.first.isFinite() && it.second.isFinite() }) {
            points
        } else {
            points.filter { it.first.isFinite() && it.second.isFinite() }
        }
        if (finite.size < 2) return emptyList()
        val (spanX, spanY) = computeExtents(finite)
        if (maxOf(spanX, spanY) < 1f) return emptyList()
        return centerAndScaleRms(resample(finite, count))
    }

    fun distance(a: List<Pair<Float, Float>>, b: List<Pair<Float, Float>>): Float {
        if (a.isEmpty() || a.size != b.size) return Float.POSITIVE_INFINITY
        val bTangents = computeTangents(b)
        val bExtents = computeExtents(b)
        var best = pairDistance(a, b, bTangents, bExtents)
        if (best > CLOSED_SHIFT_PENALTY && isClosedLoop(a) && isClosedLoop(b)) {
            val loopSize = a.size - 1
            var shift = 2
            while (shift < loopSize) {
                val shifted = List(a.size) { i -> a[(i + shift) % loopSize] }
                val score = pairDistance(shifted, b, bTangents, bExtents) + CLOSED_SHIFT_PENALTY
                if (score < best) best = score
                shift += 2
            }
        }
        return best
    }

    fun matchBest(
        candidatePoints: List<Pair<Float, Float>>,
        templates: Map<String, List<List<Pair<Float, Float>>>>,
        threshold: Float = MATCH_THRESHOLD,
    ): String? {
        if (templates.isEmpty()) return null
        val candidate = normalize(candidatePoints)
        if (candidate.isEmpty()) return null
        var bestName: String? = null
        var bestScore = threshold
        for ((name, gestures) in templates) {
            for (template in gestures) {
                val score = distance(candidate, template)
                if (score < bestScore) {
                    bestScore = score
                    bestName = name
                }
            }
        }
        return bestName
    }

    private fun resample(points: List<Pair<Float, Float>>, count: Int): List<Pair<Float, Float>> {
        val lengths = FloatArray(points.lastIndex) { i ->
            hypot(points[i + 1].first - points[i].first, points[i + 1].second - points[i].second)
        }
        var total = 0f
        for (len in lengths) total += len
        val sampled = ArrayList<Pair<Float, Float>>(count)
        var segment = 0
        var traversed = 0f
        for (i in 0 until count) {
            val target = total * i / (count - 1)
            while (segment < lengths.lastIndex && traversed + lengths[segment] < target) {
                traversed += lengths[segment++]
            }
            val a = points[segment]
            val b = points[segment + 1]
            val t = ((target - traversed) / lengths[segment].coerceAtLeast(1e-5f)).coerceIn(0f, 1f)
            sampled += (a.first + (b.first - a.first) * t) to (a.second + (b.second - a.second) * t)
        }
        return sampled
    }

    private fun centerAndScaleRms(points: List<Pair<Float, Float>>): List<Pair<Float, Float>> {
        val n = points.size
        var sumX = 0.0
        var sumY = 0.0
        for ((x, y) in points) {
            sumX += x
            sumY += y
        }
        val cx = (sumX / n).toFloat()
        val cy = (sumY / n).toFloat()
        var sqSum = 0.0
        for ((x, y) in points) {
            val dx = x - cx
            val dy = y - cy
            sqSum += dx * dx + dy * dy
        }
        val rms = sqrt(sqSum / n).toFloat().coerceAtLeast(1e-3f)
        val invRms = 1f / rms
        return List(n) { i ->
            val p = points[i]
            (p.first - cx) * invRms to (p.second - cy) * invRms
        }
    }

    private fun computeExtents(points: List<Pair<Float, Float>>): Pair<Float, Float> {
        var minX = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for ((x, y) in points) {
            if (x < minX) minX = x
            if (x > maxX) maxX = x
            if (y < minY) minY = y
            if (y > maxY) maxY = y
        }
        return (maxX - minX) to (maxY - minY)
    }

    private fun computeTangents(points: List<Pair<Float, Float>>): List<Pair<Float, Float>> {
        val last = points.lastIndex
        return List(points.size) { i ->
            val p0 = points[(i - 1).coerceAtLeast(0)]
            val p1 = points[(i + 1).coerceAtMost(last)]
            val dx = p1.first - p0.first
            val dy = p1.second - p0.second
            val len = hypot(dx, dy)
            if (len >= 1e-5f) (dx / len) to (dy / len) else 0f to 0f
        }
    }

    private fun rotateClamped(
        a: List<Pair<Float, Float>>,
        b: List<Pair<Float, Float>>,
    ): Pair<List<Pair<Float, Float>>, Float> {
        var num = 0.0
        var den = 0.0
        for (i in a.indices) {
            val p = a[i]
            val q = b[i]
            num += p.first * q.second - p.second * q.first
            den += p.first * q.first + p.second * q.second
        }
        val theta = atan2(num, den).toFloat().coerceIn(-MAX_ROTATION_RAD, MAX_ROTATION_RAD)
        val c = cos(theta)
        val s = sin(theta)
        val rotated = List(a.size) { i ->
            val p = a[i]
            (p.first * c - p.second * s) to (p.first * s + p.second * c)
        }
        return rotated to abs(theta)
    }

    private fun aspectAdjust(
        a: List<Pair<Float, Float>>,
        targetExtents: Pair<Float, Float>,
    ): Pair<List<Pair<Float, Float>>, Float>? {
        val (aw, ah) = computeExtents(a)
        val (bw, bh) = targetExtents
        if (minOf(aw, ah) < MIN_2D_EXTENT || minOf(bw, bh) < MIN_2D_EXTENT) return null
        val ratio = ((bw / bh) / (aw / ah)).coerceIn(MIN_ASPECT_RATIO, MAX_ASPECT_RATIO)
        val logDelta = abs(ln(ratio))
        if (logDelta < MIN_ASPECT_LOG_DELTA) return null
        val sx = sqrt(ratio)
        val sy = 1f / sx
        val scaled = List(a.size) { i ->
            val p = a[i]
            (p.first * sx) to (p.second * sy)
        }
        val normalized = centerAndScaleRms(resample(scaled, a.size))
        return normalized to (ASPECT_PENALTY * logDelta)
    }

    private fun bandedDtw(
        a: List<Pair<Float, Float>>,
        b: List<Pair<Float, Float>>,
        bTangents: List<Pair<Float, Float>>,
    ): Float {
        val n = a.size
        val aTangents = computeTangents(a)
        val inf = 1e9f
        var prev = FloatArray(n) { inf }
        var curr = FloatArray(n) { inf }
        for (i in 0 until n) {
            val jLo = (i - DTW_BAND).coerceAtLeast(0)
            val jHi = (i + DTW_BAND).coerceAtMost(n - 1)
            curr.fill(inf)
            val ax = a[i].first
            val ay = a[i].second
            val tax = aTangents[i].first
            val tay = aTangents[i].second
            for (j in jLo..jHi) {
                val dp = hypot(ax - b[j].first, ay - b[j].second)
                val dot = (tax * bTangents[j].first + tay * bTangents[j].second).coerceIn(-1f, 1f)
                val cost = dp + TANGENT_WEIGHT * 0.5f * (1f - dot)
                curr[j] = if (i == 0 && j == 0) {
                    2f * cost
                } else {
                    var best = inf
                    if (i > 0 && j > 0) best = minOf(best, prev[j - 1] + 2f * cost)
                    if (i > 0) best = minOf(best, prev[j] + cost)
                    if (j > 0) best = minOf(best, curr[j - 1] + cost)
                    best
                }
            }
            val swap = prev
            prev = curr
            curr = swap
        }
        return prev[n - 1] / (2f * n)
    }

    private fun isClosedLoop(points: List<Pair<Float, Float>>): Boolean {
        val start = points.first()
        val end = points.last()
        val endGap = hypot(start.first - end.first, start.second - end.second)
        return endGap < CLOSED_MAX_END_GAP && pathLength(points) > CLOSED_MIN_PATH_LEN
    }

    private fun pairDistance(
        a: List<Pair<Float, Float>>,
        b: List<Pair<Float, Float>>,
        bTangents: List<Pair<Float, Float>>,
        bExtents: Pair<Float, Float>,
    ): Float {
        val (aRot, theta1) = rotateClamped(a, b)
        var best = bandedDtw(aRot, b, bTangents) + ROTATION_PENALTY * theta1

        // 1. Undo rectangular touchpad vs square recorder aspect ratio before rotation.
        aspectAdjust(a, bExtents)?.let { (aScaled, aspectPenalty) ->
            val (aScaledRot, theta2) = rotateClamped(aScaled, b)
            val score = bandedDtw(aScaledRot, b, bTangents) + aspectPenalty + ROTATION_PENALTY * theta2
            if (score < best) best = score
        }

        // 2. Undo hand tilt first, then adjust aspect for tilted wider/narrower strokes.
        aspectAdjust(aRot, bExtents)?.let { (aRotScaled, aspectPenalty) ->
            val score = bandedDtw(aRotScaled, b, bTangents) + aspectPenalty + ROTATION_PENALTY * theta1
            if (score < best) best = score
        }

        return best
    }
}
