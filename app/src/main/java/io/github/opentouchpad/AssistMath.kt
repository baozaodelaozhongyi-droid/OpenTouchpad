package io.github.opentouchpad

import kotlin.math.hypot

/** Small movements are smoothed more strongly while deliberate movements stay responsive. */
internal class TremorFilter {
    private var x = 0f
    private var y = 0f

    fun reset() {
        x = 0f
        y = 0f
    }

    fun filter(dx: Float, dy: Float, density: Float): Pair<Float, Float> {
        val alpha = (hypot(dx, dy) / (8f * density)).coerceIn(0.25f, 1f)
        x += alpha * (dx - x)
        y += alpha * (dy - y)
        return x to y
    }
}

/** Translation/scale independent, ordered path comparison for recorded shortcuts. */
internal object GesturePaths {
    fun normalize(points: List<Pair<Float, Float>>, count: Int = 32): List<Pair<Float, Float>> {
        if (points.size < 2) return emptyList()
        val lengths = points.zipWithNext { a, b -> hypot(b.first - a.first, b.second - a.second) }
        val total = lengths.sum()
        if (total < 1f) return emptyList()
        val sampled = ArrayList<Pair<Float, Float>>(count)
        var segment = 0
        var traversed = 0f
        for (i in 0 until count) {
            val distance = total * i / (count - 1)
            while (segment < lengths.lastIndex && traversed + lengths[segment] < distance) {
                traversed += lengths[segment++]
            }
            val a = points[segment]
            val b = points[segment + 1]
            val t = ((distance - traversed) / lengths[segment].coerceAtLeast(0.001f)).coerceIn(0f, 1f)
            sampled += (a.first + (b.first - a.first) * t) to (a.second + (b.second - a.second) * t)
        }
        val minX = sampled.minOf { it.first }
        val minY = sampled.minOf { it.second }
        val scale = maxOf(sampled.maxOf { it.first } - minX, sampled.maxOf { it.second } - minY)
        if (scale < 1f) return emptyList()
        return sampled.map { (it.first - minX) / scale to (it.second - minY) / scale }
    }

    fun distance(a: List<Pair<Float, Float>>, b: List<Pair<Float, Float>>): Float {
        if (a.isEmpty() || a.size != b.size) return Float.POSITIVE_INFINITY
        return a.indices.sumOf { hypot(a[it].first - b[it].first, a[it].second - b[it].second).toDouble() }.toFloat() / a.size
    }
}
