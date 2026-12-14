package io.github.opentouchpad.settings

import io.github.opentouchpad.service.OverlayFrameScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DividerDragTest {
    private class Frames : OverlayFrameScheduler {
        var pending: Runnable? = null
        override fun postFrame(callback: Runnable) {
            check(pending == null)
            pending = callback
        }

        override fun removeFrame(callback: Runnable) {
            if (pending === callback) pending = null
        }

        fun tick() {
            val callback = pending
            pending = null
            callback?.run()
        }
    }

    @Test
    fun previewsOnlyLatestSampleAndCommitsLastMoveEvenBeforeItsFrame() {
        val frames = Frames()
        val samples = mutableListOf<Float>()
        val commits = mutableListOf<Float>()
        val drag = DividerDrag(frames, { samples.add(it) }, { commits.add(samples.last()) })
        repeat(100) { drag.move(it.toFloat()) }
        assertEquals(0, samples.size)
        frames.tick()
        assertEquals(listOf(99f), samples)
        assertEquals(0, commits.size)
        drag.move(70f)
        drag.move(42f)
        val stale = checkNotNull(frames.pending)
        drag.finish()
        assertNull(frames.pending)
        drag.finish()
        stale.run()
        drag.move(11f)
        assertNull(frames.pending)
        assertEquals(listOf(99f, 42f), samples)
        assertEquals(listOf(42f), commits)
    }

    @Test
    fun returningToOriginBeforeFrameSupersedesPendingMove() {
        val frames = Frames()
        val samples = mutableListOf<Float>()
        var commits = 0
        val drag = DividerDrag(frames, { samples.add(it) }, { commits++ })
        drag.move(24f)
        drag.move(0f)
        frames.tick()
        drag.finish()
        assertEquals(listOf(0f), samples)
        assertEquals(1, commits)
    }
}
