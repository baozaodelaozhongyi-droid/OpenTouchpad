package io.github.opentouchpad.settings

import io.github.opentouchpad.service.OverlayFrameScheduler

/** One divider owns the map until release. Intermediate pointer samples have no side effects. */
internal class DividerDrag(
    private val frames: OverlayFrameScheduler,
    private val preview: (Float) -> Unit,
    private val commit: () -> Unit,
) {
    private var finished = false
    private var pending = false
    private var latest = 0f
    private val render = Runnable {
        if (pending && !finished) {
            pending = false
            preview(latest)
        }
    }

    fun move(delta: Float) {
        if (finished) return
        latest = delta
        if (pending) return
        pending = true
        frames.postFrame(render)
    }

    fun finish() {
        if (finished) return
        finished = true
        if (pending) {
            frames.removeFrame(render)
            pending = false
            preview(latest)
        }
        commit()
    }
}
