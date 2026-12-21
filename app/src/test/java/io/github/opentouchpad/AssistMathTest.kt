package io.github.opentouchpad

import org.junit.Assert.*
import org.junit.Test

class AssistMathTest {
    @Test fun recordedPathsMatchAfterTranslationAndScaling() {
        val shape = listOf(0f to 0f, 100f to 0f, 0f to 100f, 100f to 100f)
        val transformed = shape.map { (it.first * 3 + 200) to (it.second * 3 + 80) }
        assertEquals(0f, GesturePaths.distance(GesturePaths.normalize(shape), GesturePaths.normalize(transformed)), 0.001f)
        assertTrue(GesturePaths.distance(GesturePaths.normalize(shape), GesturePaths.normalize(shape.reversed())) > 0.16f)
    }

    @Test fun repeatedPointsAndEmptyPathsAreSafe() {
        assertTrue(GesturePaths.normalize(emptyList()).isEmpty())
        assertTrue(GesturePaths.normalize(listOf(1f to 1f, 1f to 1f)).isEmpty())
        val points = listOf(0f to 0f, 0f to 0f, 100f to 0f)
        assertEquals(32, GesturePaths.normalize(points).size)
        assertTrue(GesturePaths.normalize(points).all { it.first.isFinite() && it.second.isFinite() })
    }

    @Test fun smallTremorsAreDampedAndLargeMovementPassesThrough() {
        val filter = TremorFilter()
        assertTrue(filter.filter(1f, 0f, 1f).first < 1f)
        filter.reset()
        assertEquals(30f, filter.filter(30f, 0f, 1f).first, 0.001f)
    }
}
