package io.github.opentouchpad.service

import io.github.opentouchpad.TrailPoint
import io.github.opentouchpad.TwoFingerBackend
import io.github.opentouchpad.TwoFingerFrame

internal data class FingerPair(val a: TrailPoint, val b: TrailPoint)

private fun TwoFingerFrame.endPixels() = FingerPair(first.last().pixel(), second.last().pixel())

/**
 * One physical contact owns a chain of two continued strokes. Only the most recent
 * preview is retained while Android processes a segment. Once a segment was
 * attempted, never replay the drag as a fresh gesture, even on cancellation.
 */
internal class LiveTwoFingerBackend(
    private val fallback: TwoFingerBackend,
    scheduler: GestureDispatchScheduler,
    sink: LiveStrokeSink<FingerPair>,
    canStart: (FingerPair) -> Boolean,
    onIdle: () -> Unit,
    onFailure: (LiveGestureFailure) -> Unit,
) : TwoFingerBackend by fallback {
    private val stream = LiveStrokeStream(
        scheduler, sink, { start -> start.a != start.b && canStart(start) }, onIdle, onFailure,
    )
    val busy get() = stream.busy
    val eligible get() = stream.eligible
    override val needsReleasePath get() = !stream.claimed

    fun begin() = stream.begin()
    fun cancel() = stream.cancel()

    override fun preview(frame: TwoFingerFrame) {
        draw(frame)
        track(frame)
    }

    fun draw(frame: TwoFingerFrame) {
        // Do not keep drawing a moving pair after losing the target contact.
        if (stream.claimed && !busy && !frame.pinOnly) return
        fallback.preview(frame)
    }

    fun track(frame: TwoFingerFrame) {
        if (!stream.eligible || frame.pinOnly) return
        stream.move(frame.endPixels()) {
            FingerPair(frame.first.first().pixel(), frame.second.first().pixel())
        }
    }

    fun finish(frame: TwoFingerFrame): Boolean = stream.finish(frame.endPixels())
}
