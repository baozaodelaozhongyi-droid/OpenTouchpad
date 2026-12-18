package io.github.opentouchpad.service

import io.github.opentouchpad.TrailPoint
import io.github.opentouchpad.TwoFingerBackend
import io.github.opentouchpad.TwoFingerMotion
import io.github.opentouchpad.TwoFingerOrientation
import io.github.opentouchpad.TwoFingerState

/** Owns every delayed action from mode entry through exit, independently of Drag Lock. */
internal class TwoFingerSession(
    private val width: Int,
    private val height: Int,
    private val density: Float,
    private val backend: TwoFingerBackend,
    private val scheduler: GestureDispatchScheduler,
    private val onState: (TwoFingerState) -> Unit,
) {
    var state = TwoFingerState.DEFAULT
        private set
    val adjusting get() = state == TwoFingerState.ZOOM || state == TwoFingerState.ROTATE
    var anchor: TrailPoint? = null
        private set
    private var start = TrailPoint(0f, 0f)
    private lateinit var motion: TwoFingerMotion
    val position get() = motion.position
    private var orientation = TwoFingerOrientation.HORIZONTAL
    private var spacingDp = 0
    private var stageHoldMs = 0L
    private var doubleTapMs = 0L
    private var secondTap = false
    private var enteredDuringHold = false
    private var tap: Runnable? = null
    private var stage: Runnable? = null

    private fun prepare(show: Boolean) {
        val origin = anchor ?: start
        motion = TwoFingerMotion(state, origin.x, origin.y, width, height, density, backend, orientation, spacingDp)
        motion.begin(start.x, start.y, show)
    }

    private fun switchTo(next: TwoFingerState) {
        state = next
        anchor = if (next == TwoFingerState.ANCHOR) start else null
        onState(next)
        prepare(adjusting)
        if (!adjusting) motion.idle()
    }

    fun begin(x: Float, y: Float, prefs: TouchpadGesturePrefs) {
        // Preserve one geometry from DOWN through any stage transitions and delayed tap.
        orientation = prefs.twoFingerOrientation
        spacingDp = prefs.twoFingerSpacingDp
        stageHoldMs = prefs.twoFingerStageHoldMs.toLong()
        doubleTapMs = prefs.twoFingerDoubleTapMs.toLong()
        // Reserve the second DOWN. Never inject a pending tap underneath a real contact.
        secondTap = tap != null
        cancelTimers()
        enteredDuringHold = false
        start = TrailPoint(x, y)
        prepare(state != TwoFingerState.DEFAULT)
    }

    fun hold(rebase: () -> Unit) {
        motion.preview()
        if (state != TwoFingerState.DEFAULT) return
        fun schedule(next: TwoFingerState) {
            val task = object : Runnable {
                override fun run() {
                    if (stage !== this) return
                    stage = null
                    enteredDuringHold = true
                    rebase()
                    switchTo(next)
                    if (next == TwoFingerState.ZOOM) schedule(TwoFingerState.ROTATE)
                }
            }
            stage = task
            scheduler.postDelayed(task, stageHoldMs)
        }
        schedule(TwoFingerState.ZOOM)
    }

    fun move(dx: Float, dy: Float, x: Float, y: Float, held: Boolean) {
        cancelStage()
        if (state != TwoFingerState.DEFAULT || held) motion.move(dx, dy, x, y, held)
    }

    fun finish(
        moved: Boolean, held: Boolean, vx: Float, vy: Float,
        longPressMs: Int, settleMs: Int, pinchMs: Long,
    ) {
        cancelStage()
        when {
            adjusting && !moved && !held && !enteredDuringHold -> switchTo(TwoFingerState.DEFAULT)
            adjusting || moved || held -> motion.finish(moved, held, vx, vy, longPressMs, settleMs, pinchMs)
            secondTap -> switchTo(if (anchor == null) TwoFingerState.ANCHOR else TwoFingerState.DEFAULT)
            else -> {
                motion.idle()
                val contact = motion
                val task = object : Runnable {
                    override fun run() {
                        if (tap !== this) return
                        tap = null
                        contact.finish(false, false, 0f, 0f, longPressMs, settleMs, pinchMs)
                    }
                }
                tap = task
                scheduler.postDelayed(task, doubleTapMs)
            }
        }
    }

    private fun cancelStage() {
        stage?.let(scheduler::removeCallbacks)
        stage = null
    }

    fun cancelTimers() {
        cancelStage()
        tap?.let(scheduler::removeCallbacks)
        tap = null
    }

    fun cancelContact() {
        cancelTimers()
        if (::motion.isInitialized) motion.idle()
    }

    fun close() {
        cancelTimers()
        backend.clear()
    }
}
