package io.github.opentouchpad.service

import io.github.opentouchpad.TrailPoint
import io.github.opentouchpad.TwoFingerBackend
import io.github.opentouchpad.TwoFingerMotion
import io.github.opentouchpad.TwoFingerOrientation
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
) {
    val adjusting get() = state.adjusting
    val anchor = if (state == TwoFingerState.ANCHOR) TrailPoint(cursorX, cursorY) else null
    var verticalAdjustment = false
        private set
    private lateinit var motion: TwoFingerMotion
    val position get() = motion.position

    fun begin(x: Float, y: Float, prefs: TouchpadGesturePrefs) {
        val orientation = prefs.twoFingerOrientation
        verticalAdjustment = state == TwoFingerState.ZOOM && orientation == TwoFingerOrientation.VERTICAL
        motion = TwoFingerMotion(
            state, anchor?.x ?: x, anchor?.y ?: y, width, height, density, backend,
            orientation, prefs.twoFingerSpacingDp,
        )
        motion.begin(x, y, show = state != TwoFingerState.DEFAULT)
    }

    fun hold() = motion.preview()

    fun move(dx: Float, dy: Float, x: Float, y: Float, held: Boolean) {
        if (state != TwoFingerState.DEFAULT || held) motion.move(dx, dy, x, y, held)
    }

    fun finish(
        moved: Boolean, held: Boolean, vx: Float, vy: Float,
        longPressMs: Int, settleMs: Int, pinchMs: Long,
    ) {
        motion.finish(moved, held, vx, vy, longPressMs, settleMs, pinchMs)
    }

    fun cancelContact() {
        if (::motion.isInitialized) motion.idle()
    }

    fun close() {
        backend.clear()
    }
}
