package io.github.opentouchpad.service

import io.github.opentouchpad.TrailPoint
import io.github.opentouchpad.TwoFingerBackend
import io.github.opentouchpad.TwoFingerFrame

internal data class FingerPair(val a: TrailPoint, val b: TrailPoint)

// GestureDescription rounds path samples to pixels. A continuation with no
// pixel change and no lift produces zero events and Android cancels it.
private fun TrailPoint.pixel() = TrailPoint(Math.round(x).toFloat(), Math.round(y).toFloat())
private fun TwoFingerFrame.endPixels() = FingerPair(first.last().pixel(), second.last().pixel())

internal enum class LiveGestureFailure { CANCELLED, REJECTED, CALLBACK_TIMEOUT, IDLE_TIMEOUT }

internal interface LiveStrokeSink {
    /** Acknowledgement is asynchronous on the same thread as the caller. */
    fun send(from: FingerPair, to: FingerPair, lift: Boolean, done: (Boolean) -> Unit): Boolean
    fun stop()
}

/**
 * One physical contact owns a chain of two continued strokes. Only the most recent
 * preview is retained while Android processes a segment. Once a segment was
 * attempted, never replay the drag as a fresh gesture, even on cancellation.
 */
internal class LiveTwoFingerBackend(
    private val fallback: TwoFingerBackend,
    private val scheduler: GestureDispatchScheduler,
    private val sink: LiveStrokeSink,
    private val canStart: (FingerPair) -> Boolean,
    private val onIdle: () -> Unit,
    private val onFailure: (LiveGestureFailure) -> Unit,
) : TwoFingerBackend by fallback {
    private var endpoint: FingerPair? = null
    private var latest: FingerPair? = null
    private var generation = 0L
    private var awaiting = false
    private var lifting = false
    private var eligible = false
    private var claimed = false
    val busy get() = endpoint != null
    private val timeout = Runnable {
        stop(if (awaiting) LiveGestureFailure.CALLBACK_TIMEOUT else LiveGestureFailure.IDLE_TIMEOUT)
    }

    fun begin() {
        cancel()
        claimed = false
        eligible = true
    }

    override fun preview(frame: TwoFingerFrame) {
        // Do not keep drawing a moving pair after losing the target contact.
        if (claimed && !busy && !frame.pinOnly) return
        fallback.preview(frame)
        if (!eligible || frame.pinOnly) return
        val next = frame.endPixels()
        if (!claimed) {
            // Taps, unheld anchor positioning and the initial preview never inject.
            val start = FingerPair(frame.first.first().pixel(), frame.second.first().pixel())
            if (start == next) return
            if (!canStart(start) || start.a == start.b) {
                eligible = false
                return
            }
            claimed = true
            endpoint = start
        }
        latest = next
        pump()
    }

    /** True also after an interrupted injection. The source UP must then be consumed. */
    fun finish(frame: TwoFingerFrame): Boolean {
        eligible = false
        if (!claimed) return false
        if (busy) {
            latest = frame.endPixels()
            lifting = true
            pump()
        }
        return true
    }

    private fun pump() {
        if (awaiting) return
        val from = endpoint ?: return
        val to = latest
        latest = null
        scheduler.removeCallbacks(timeout)
        if (to == null || (!lifting && from == to)) {
            // An acknowledged pair can rest while the user holds still. Bound
            // a lost physical UP separately from a missing dispatch callback.
            scheduler.postDelayed(timeout, 60_000L)
            return
        }
        val terminal = lifting
        val token = ++generation
        awaiting = true
        scheduler.postDelayed(timeout, 6_000L)
        val accepted = runCatching {
            sink.send(from, to, terminal) { completed ->
                if (generation != token || !awaiting) return@send
                awaiting = false
                if (!completed || terminal) {
                    stop(if (completed) null else LiveGestureFailure.CANCELLED)
                } else {
                    endpoint = to
                    pump()
                }
            }
        }.getOrDefault(false)
        if (!accepted && generation == token && awaiting) stop(LiveGestureFailure.REJECTED)
    }

    fun cancel() = stop()

    private fun stop(failure: LiveGestureFailure? = null) {
        eligible = false
        if (!busy) return
        generation++
        scheduler.removeCallbacks(timeout)
        endpoint = null
        latest = null
        lifting = false
        awaiting = false
        runCatching { sink.stop() }
        onIdle()
        if (failure != null) onFailure(failure)
    }
}
