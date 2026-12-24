package io.github.opentouchpad

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class AssistMathTest {
    private fun arcPoints(
        cx: Float,
        cy: Float,
        rx: Float,
        ry: Float,
        startRad: Double,
        endRad: Double,
        steps: Int = 40,
    ): List<Pair<Float, Float>> = List(steps + 1) { i ->
        val angle = startRad + (endRad - startRad) * i / steps
        (cx + rx * cos(angle).toFloat()) to (cy + ry * sin(angle).toFloat())
    }

    private fun rotateAndScale(
        points: List<Pair<Float, Float>>,
        degrees: Double,
        sx: Float = 1f,
        sy: Float = 1f,
        dx: Float = 0f,
        dy: Float = 0f,
    ): List<Pair<Float, Float>> {
        val cx = points.sumOf { it.first.toDouble() }.toFloat() / points.size
        val cy = points.sumOf { it.second.toDouble() }.toFloat() / points.size
        val rad = degrees * PI / 180.0
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()
        return points.map { (x, y) ->
            val lx = (x - cx) * sx
            val ly = (y - cy) * sy
            (lx * c - ly * s + dx) to (lx * s + ly * c + dy)
        }
    }

    @Test fun recordedPathsMatchAfterTranslationAndScaling() {
        val shape = listOf(0f to 0f, 100f to 0f, 0f to 100f, 100f to 100f)
        val transformed = shape.map { (it.first * 3 + 200) to (it.second * 3 + 80) }
        assertEquals(0f, GesturePaths.distance(GesturePaths.normalize(shape), GesturePaths.normalize(transformed)), 0.001f)
        assertTrue(
            GesturePaths.distance(GesturePaths.normalize(shape), GesturePaths.normalize(shape.reversed())) >
                GesturePaths.MATCH_THRESHOLD,
        )
    }

    @Test fun tiltedStretchedAndReproportionedFreehandStrokesStillMatch() {
        val lineRight = listOf(0f to 50f, 200f to 50f)
        val lineRightTilted = rotateAndScale(lineRight, degrees = 20.0, dx = 120f, dy = 80f)
        val lineDown = listOf(50f to 0f, 50f to 200f)
        val lineLeft = listOf(200f to 50f, 0f to 50f)

        val normRight = GesturePaths.normalize(lineRight)
        assertTrue(GesturePaths.distance(GesturePaths.normalize(lineRightTilted), normRight) < GesturePaths.MATCH_THRESHOLD)
        assertTrue(GesturePaths.distance(GesturePaths.normalize(lineDown), normRight) > GesturePaths.MATCH_THRESHOLD)
        assertTrue(GesturePaths.distance(GesturePaths.normalize(lineLeft), normRight) > GesturePaths.MATCH_THRESHOLD)

        val lTemplate = listOf(0f to 0f, 0f to 200f, 160f to 200f)
        val lWidePad = listOf(0f to 0f, 8f to 90f, 200f to 95f)
        val lShortHoriz = listOf(0f to 0f, 0f to 200f, 75f to 200f)
        val lTiltedWide = rotateAndScale(listOf(0f to 0f, 10f to 170f, 150f to 185f), degrees = -15.0, sx = 1.4f, sy = 0.8f)

        val normL = GesturePaths.normalize(lTemplate)
        assertTrue(GesturePaths.distance(GesturePaths.normalize(lWidePad), normL) < GesturePaths.MATCH_THRESHOLD)
        assertTrue(GesturePaths.distance(GesturePaths.normalize(lShortHoriz), normL) < GesturePaths.MATCH_THRESHOLD)
        assertTrue(GesturePaths.distance(GesturePaths.normalize(lTiltedWide), normL) < GesturePaths.MATCH_THRESHOLD)

        val vTemplate = listOf(0f to 0f, 80f to 200f, 160f to 0f)
        val vWideTilted = rotateAndScale(listOf(0f to 0f, 95f to 130f, 110f to 132f, 220f to 10f), degrees = 12.0)
        val caret = listOf(0f to 200f, 80f to 0f, 160f to 200f)

        val normV = GesturePaths.normalize(vTemplate)
        assertTrue(GesturePaths.distance(GesturePaths.normalize(vWideTilted), normV) < GesturePaths.MATCH_THRESHOLD)
        assertTrue(GesturePaths.distance(GesturePaths.normalize(caret), normV) > GesturePaths.MATCH_THRESHOLD)
        assertTrue(GesturePaths.distance(normV, normL) > GesturePaths.MATCH_THRESHOLD)
    }

    @Test fun closedLoopsMatchRegardlessOfStartPointWhilePreservingDirection() {
        val circleCw = arcPoints(100f, 100f, 80f, 80f, -PI / 2, 1.5 * PI, steps = 48)
        val circleCwOvalFromRight = arcPoints(200f, 120f, 110f, 65f, 0.0, 2.0 * PI, steps = 48)
        val circleCwSlightGap = arcPoints(100f, 100f, 100f, 65f, -0.4 * PI, 1.45 * PI, steps = 48)
        val circleCcw = arcPoints(100f, 100f, 80f, 80f, -PI / 2, -2.5 * PI, steps = 48)
        val openC = arcPoints(100f, 100f, 80f, 80f, -0.25 * PI, -1.75 * PI, steps = 40)

        val normCw = GesturePaths.normalize(circleCw)
        // Exact closed loop takes the fast early-exit path without cyclic shift penalty.
        assertEquals(0f, GesturePaths.distance(normCw, normCw), 0.001f)
        assertTrue(GesturePaths.distance(GesturePaths.normalize(circleCwOvalFromRight), normCw) < GesturePaths.MATCH_THRESHOLD)
        assertTrue(GesturePaths.distance(GesturePaths.normalize(circleCwSlightGap), normCw) < GesturePaths.MATCH_THRESHOLD)
        assertTrue(GesturePaths.distance(GesturePaths.normalize(circleCcw), normCw) > GesturePaths.MATCH_THRESHOLD)
        assertTrue(GesturePaths.distance(GesturePaths.normalize(openC), normCw) > GesturePaths.MATCH_THRESHOLD)

        val triTop = listOf(100f to 0f, 200f to 180f, 0f to 180f, 100f to 0f)
        val triBottomLeft = listOf(0f to 180f, 100f to 0f, 200f to 180f, 0f to 180f)
        assertTrue(
            GesturePaths.distance(GesturePaths.normalize(triBottomLeft), GesturePaths.normalize(triTop)) <
                GesturePaths.MATCH_THRESHOLD,
        )
    }

    @Test fun matchBestSelectsClosestTemplateAndRejectsUnrelatedScribbles() {
        val templates = mapOf(
            "L" to listOf(GesturePaths.normalize(listOf(0f to 0f, 0f to 200f, 160f to 200f))),
            "V" to listOf(GesturePaths.normalize(listOf(0f to 0f, 80f to 200f, 160f to 0f))),
            "Z" to listOf(GesturePaths.normalize(listOf(0f to 0f, 180f to 0f, 0f to 180f, 180f to 180f))),
            "O" to listOf(GesturePaths.normalize(arcPoints(100f, 100f, 80f, 80f, -PI / 2, 1.5 * PI, 48))),
        )

        assertNull(GesturePaths.matchBest(listOf(0f to 0f, 100f to 0f), emptyMap()))
        assertNull(GesturePaths.matchBest(listOf(5f to 5f), templates))
        assertEquals("L", GesturePaths.matchBest(listOf(0f to 0f, 8f to 90f, 200f to 95f), templates))
        assertEquals("V", GesturePaths.matchBest(listOf(0f to 0f, 60f to 180f, 170f to 30f), templates))
        assertEquals("Z", GesturePaths.matchBest(rotateAndScale(listOf(0f to 10f, 160f to 0f, 20f to 120f, 200f to 110f), 10.0), templates))
        assertEquals("O", GesturePaths.matchBest(arcPoints(150f, 150f, 110f, 65f, 0.0, 2.0 * PI, 48), templates))
        assertNull(GesturePaths.matchBest(listOf(0f to 0f, 50f to 100f, 10f to 20f, 90f to 30f, 20f to 120f), templates))
    }

    @Test fun repeatedNonFiniteAndDegeneratePathsAreSafe() {
        assertEquals(0f, GesturePaths.pathLength(emptyList()), 0.001f)
        assertEquals(0f, GesturePaths.pathLength(listOf(1f to 2f)), 0.001f)
        assertEquals(
            100f,
            GesturePaths.pathLength(listOf(0f to 0f, 100f to 0f, Float.NaN to 0f, 200f to Float.POSITIVE_INFINITY)),
            0.001f,
        )

        assertTrue(GesturePaths.normalize(emptyList()).isEmpty())
        assertTrue(GesturePaths.normalize(listOf(0f to 0f, 100f to 0f), count = 1).isEmpty())
        assertTrue(GesturePaths.normalize(listOf(Float.NaN to 0f, 100f to Float.POSITIVE_INFINITY)).isEmpty())
        assertTrue(GesturePaths.normalize(listOf(1f to 1f, 1f to 1f)).isEmpty())

        val withNan = listOf(0f to 0f, Float.NaN to 5f, 100f to 0f, 100f to 100f)
        val normNan = GesturePaths.normalize(withNan)
        assertEquals(32, normNan.size)
        assertTrue(normNan.all { it.first.isFinite() && it.second.isFinite() })

        val points = listOf(0f to 0f, 0f to 0f, 100f to 0f)
        assertEquals(32, GesturePaths.normalize(points).size)
        assertTrue(GesturePaths.normalize(points).all { it.first.isFinite() && it.second.isFinite() })

        // Hairpin fold-back exercises zero-length local tangent handling cleanly.
        val hairpin = GesturePaths.normalize(listOf(0f to 0f, 100f to 0f, 0f to 0f))
        assertEquals(0f, GesturePaths.distance(hairpin, hairpin), 0.001f)

        assertEquals(Float.POSITIVE_INFINITY, GesturePaths.distance(emptyList(), emptyList()))
        assertEquals(Float.POSITIVE_INFINITY, GesturePaths.distance(normNan, GesturePaths.normalize(points, count = 16)))
    }
}
