package io.github.opentouchpad.service

import io.github.opentouchpad.TrailPoint
import io.github.opentouchpad.TwoFingerBackend
import io.github.opentouchpad.TwoFingerMotion
import io.github.opentouchpad.TwoFingerState

/** One latched button per session. Only the contact geometry changes on each DOWN. */
internal class TwoFingerSession(
    private val width: Int,
    private val height: Int,
    private val density: Float,
    private val backend: TwoFingerBackend,
    val state: TwoFingerState,
    cursorX: Float,
    cursorY: Float,
    private val frames: OverlayFrameScheduler? = null,
) {
    val adjusting get() = state.adjusting
    val stream = backend as? LiveTwoFingerBackend
    val anchor = if (state == TwoFingerState.ANCHOR) TrailPoint(cursorX, cursorY) else null
    private lateinit var motion: TwoFingerMotion
    val position get() = motion.position

    // Keep every path knot and zoom-axis transition. Only materialize the two
    // preview paths once per display frame, never delay the release itself.
    private var previewPending = false
    private val render = Runnable {
        if (previewPending) {
            previewPending = false
            // A display callback must never submit a second gesture sample.
            if (stream == null) motion.preview() else stream.draw(motion.frame())
        }
    }

    private fun cancelPreview() {
        if (!previewPending) return
        previewPending = false
        frames?.removeFrame(render)
    }

    fun begin(x: Float, y: Float, prefs: TouchpadGesturePrefs) {
        cancelPreview()
        stream?.begin()
        motion = TwoFingerMotion(
            state, anchor?.x ?: x, anchor?.y ?: y, width, height, density, backend,
            prefs.twoFingerOrientation, prefs.twoFingerSpacingDp,
            liveZoom = stream != null,
        )
        motion.begin(x, y, show = state != TwoFingerState.DEFAULT)
    }

    fun hold() = motion.hold()

    fun move(dx: Float, dy: Float, x: Float, y: Float, held: Boolean, release: Boolean = false) {
        if (state == TwoFingerState.DEFAULT && !held) return
        motion.move(dx, dy, x, y, held, show = frames == null && !release)
        // UP can carry a final coordinate, but cannot start a live contact.
        if (release || frames == null) return
        if (stream?.eligible == true && (adjusting || held)) {
            stream.track(motion.frame(tipsOnly = true))
        }
        if (!previewPending) {
            previewPending = true
            frames.postFrame(render)
        }
    }

    fun finish(
        moved: Boolean, held: Boolean, vx: Float, vy: Float,
        longPressMs: Int, settleMs: Int, pinchMs: Long,
    ) {
        cancelPreview()
        if (stream != null && stream.finish(motion.frame(tipsOnly = true))) {
            motion.idle()
        } else {
            motion.finish(moved, held, vx, vy, longPressMs, settleMs, pinchMs)
        }
    }

    fun cancelContact() {
        cancelPreview()
        stream?.cancel()
        if (::motion.isInitialized) motion.idle()
    }

    fun close() {
        cancelPreview()
        stream?.cancel()
        backend.clear()
    }
}
