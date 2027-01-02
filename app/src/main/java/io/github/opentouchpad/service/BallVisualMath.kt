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
    private var blendFrom = 0f
    private var blendStartMs = 0L
    private var blendEndMs = 0L

    fun update(distance: Float, startMs: Long, dueMs: Long, nowMs: Long, smooth: Boolean): Boolean {
        if (this.distance == distance && this.startMs == startMs && this.dueMs == dueMs) return false
        val previous = progress(nowMs)
        this.distance = distance
        this.startMs = startMs
        this.dueMs = dueMs
        // A press may already have a future start to exclude ordinary taps.
        // Suppress brief swipe holds without moving the hardware deadline.
        visibleStartMs = if (startMs > nowMs) startMs else startMs + minOf(56L, (dueMs - startMs) / 5)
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

    fun progress(nowMs: Long): Float {
        val target = resolveBallChargeProgress(distance, visibleStartMs, dueMs, nowMs)
        if (blendEndMs <= blendStartMs || nowMs >= blendEndMs) return target
        val t = (nowMs - blendStartMs).coerceAtLeast(0L).toFloat() / (blendEndMs - blendStartMs)
        return blendFrom + (target - blendFrom) * t * (2f - t)
    }

    fun needsFrame(nowMs: Long): Boolean = nowMs < dueMs || nowMs < blendEndMs

    fun frameDelayMs(nowMs: Long): Long =
        if (distance == 0f && blendFrom == 0f) (visibleStartMs - nowMs).coerceAtLeast(0L) else 0L
}
