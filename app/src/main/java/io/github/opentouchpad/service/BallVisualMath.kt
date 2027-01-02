package io.github.opentouchpad.service

/** Compress only expansion, leaving the resting diameter and transverse squash intact. */
internal fun fitBallSwipeScale(scale: Float, framePx: Int, discPx: Int): Float {
    if (scale <= 1f || discPx <= 0 || framePx <= 0) return scale
    // FrameLayout rounds the centering offset down. Use the smaller side and
    // leave one physical pixel for the antialiased halo, even at odd sizes.
    val margin = ((framePx - discPx) / 2 - 1).coerceAtLeast(0)
    val available = 2f * margin / discPx
    // The largest requested stretch is 1.22 * 1.08. Map it continuously
    // into the window so stage two still grows after a long first-stage pull.
    val expansion = (scale - 1f).coerceAtMost(0.32f)
    return 1f + expansion * minOf(1f, available / 0.32f)
}

/** Presentation only. Input deadlines, distance thresholds and latch feedback stay authoritative. */
internal class BallChargeDisplay {
    private var distance = 0f
    private var startMs = 0L
    private var dueMs = 0L
    private var visibleStartMs = 0L
    private var retainedHold = 0f
    private var blendFrom = 0f
    private var blendStartMs = 0L
    private var blendEndMs = 0L

    fun update(
        distance: Float, startMs: Long, dueMs: Long, nowMs: Long,
        smooth: Boolean, continueHold: Boolean = false,
    ): Boolean {
        val newWindow = this.startMs != startMs || this.dueMs != dueMs
        if (!newWindow && this.distance == distance) return false
        val previous = progress(nowMs)
        if (newWindow) {
            // Carry only the visible timed portion. HYBRID distance must still follow the finger.
            // A delayed MOVE can supersede the old deadline. Only carry pre-deadline progress.
            retainedHold = if (continueHold && this.dueMs > 0L && dueMs > 0L) {
                minOf(previous, holdProgress(minOf(nowMs, this.dueMs - 1L)))
            } else {
                0f
            }
            // A press may already have a future start to exclude ordinary taps.
            val start = if (startMs > nowMs) startMs else startMs + minOf(56L, (dueMs - startMs) / 5)
            // Wait for half of the retained arc's time before advancing again. Repeated
            // brief stops then plateau instead of adding up to a false full ring.
            visibleStartMs = start + ((dueMs - start) * retainedHold * 0.5f).toLong()
        }
        this.distance = distance
        this.startMs = startMs
        this.dueMs = dueMs
        blendFrom = previous
        blendStartMs = nowMs
        // A release, cancellation or confirmed latch must appear immediately.
        val terminal = dueMs == 0L && (distance == 0f || distance == 1f)
        blendEndMs = if (smooth && !terminal) {
            minOf(nowMs + 64L, if (dueMs > 0L) dueMs else Long.MAX_VALUE)
        } else {
            nowMs
        }
        return true
    }

    private fun holdProgress(nowMs: Long): Float {
        val fraction = resolveBallChargeProgress(0f, visibleStartMs, dueMs, nowMs)
        return retainedHold + (1f - retainedHold) * fraction
    }

    fun progress(nowMs: Long): Float {
        val target = maxOf(distance, holdProgress(nowMs))
        if (blendEndMs <= blendStartMs || nowMs >= blendEndMs) return target
        val t = (nowMs - blendStartMs).coerceAtLeast(0L).toFloat() / (blendEndMs - blendStartMs)
        return blendFrom + (target - blendFrom) * t * (2f - t)
    }

    fun needsFrame(nowMs: Long): Boolean = nowMs < dueMs || nowMs < blendEndMs

    fun frameDelayMs(nowMs: Long): Long =
        if (distance == 0f && blendFrom == 0f) (visibleStartMs - nowMs).coerceAtLeast(0L) else 0L
}
