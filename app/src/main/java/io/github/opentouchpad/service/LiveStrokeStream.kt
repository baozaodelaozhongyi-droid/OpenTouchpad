package io.github.opentouchpad.service

import io.github.opentouchpad.TrailPoint
import kotlin.math.roundToInt

// A quarter frame per segment. The debug probe compares with the previous
// half-frame policy on the same display and contact.
internal fun liveMotionDurationMs(refreshHz: Float, legacy: Boolean = false): Long {
    val hz = if (refreshHz.isFinite() && refreshHz > 0f) refreshHz else 60f
    return if (legacy) (500f / hz).roundToInt().coerceIn(4, 8).toLong()
    else (250f / hz).roundToInt().coerceIn(2, 4).toLong()
}

// Never queue an extra MOVE inside the longest normal segment. An UP is
// already final, so there is no benefit in holding it for a fresher sample.
internal fun canChainLiveStroke(elapsedMs: Long, lift: Boolean) = lift || elapsedMs >= 4L

// GestureDescription rounds path samples to pixels. A continuation with no
// pixel change and no lift produces zero events and Android cancels it.
internal fun pixelPoint(x: Float, y: Float) = TrailPoint(Math.round(x).toFloat(), Math.round(y).toFloat())
internal fun TrailPoint.pixel() = pixelPoint(x, y)

internal enum class LiveGestureFailure { CANCELLED, REJECTED, CALLBACK_TIMEOUT, IDLE_TIMEOUT }

internal interface LiveStrokeSink<T : Any> {
    /** Can this sink chain from an accepted stroke before its completion callback? */
    fun canContinueEarly(lift: Boolean): Boolean = false
    /** Acknowledgement is asynchronous on the same thread as the caller. */
    fun send(from: T, to: T, lift: Boolean, done: (Boolean) -> Unit): Boolean
    fun stop()
}

/** Allow at most two outstanding moves and one final lift. Coalesce any unsent positions. */
internal class LiveStrokeStream<T : Any>(
    private val scheduler: GestureDispatchScheduler,
    private val sink: LiveStrokeSink<T>,
    private val canStart: (T) -> Boolean,
    private val onIdle: () -> Unit,
    private val onFailure: (LiveGestureFailure) -> Unit,
) {
    // The endpoint of the last submitted stroke, including an unacknowledged one.
    private var endpoint: T? = null
    private var latest: T? = null
    private var sequence = 0L
    private var retired = 0L
    val pending get() = sequence - retired
    private var lifting = false
    var eligible = false
        private set
    var claimed = false
        private set
    val busy get() = endpoint != null
    private val timeout = Runnable {
        stop(if (pending > 0) LiveGestureFailure.CALLBACK_TIMEOUT else LiveGestureFailure.IDLE_TIMEOUT)
    }

    fun begin(pressAt: T? = null) {
        cancel()
        claimed = false
        eligible = true
        if (pressAt != null && claim(pressAt)) {
            // A stationary first stroke generates DOWN. Only continuations
            // at the same pixel without an UP would be empty.
            latest = pressAt
            pump(initialDown = true)
        }
    }

    private fun claim(start: T): Boolean {
        if (!canStart(start)) {
            eligible = false
            return false
        }
        claimed = true
        endpoint = start
        return true
    }

    inline fun move(next: T, origin: () -> T) {
        if (!eligible) return
        if (!claimed) {
            val start = origin()
            if (start == next || !claim(start)) return
        }
        move(next)
    }

    fun move(next: T) {
        if (!eligible || !claimed) return
        latest = next
        pump()
    }

    /** True also after an interrupted injection. The source UP must then be consumed. */
    fun finish(next: T): Boolean {
        eligible = false
        if (!claimed) return false
        if (busy && !lifting) {
            latest = next
            lifting = true
            pump()
        }
        return true
    }

    private fun armTimeout(delayMs: Long) {
        scheduler.removeCallbacks(timeout)
        scheduler.postDelayed(timeout, delayMs)
    }

    private fun pump(initialDown: Boolean = false) {
        val from = endpoint ?: return
        val to = latest
        if (to == null || (!initialDown && !lifting && from == to)) {
            latest = null
            // Acknowledged contacts can rest while the user holds still. Bound
            // a lost physical UP separately from a missing dispatch callback.
            if (pending == 0L) armTimeout(60_000L)
            return
        }
        if (!lifting && pending >= 2) return
        if (pending > 0 && !sink.canContinueEarly(lifting)) return
        latest = null
        val terminal = lifting
        endpoint = to
        // Submitting a second segment must not extend the oldest callback deadline.
        if (pending == 0L) armTimeout(6_000L)
        val token = ++sequence
        val accepted = runCatching {
            sink.send(from, to, terminal) { completed ->
                // A successful continuation confirms the chain through its own
                // endpoint. Retire earlier callbacks even if delivered out of order.
                if (token <= retired) return@send
                retired = token
                if (!completed || terminal) {
                    stop(if (completed) null else LiveGestureFailure.CANCELLED)
                } else {
                    if (pending > 0) armTimeout(6_000L)
                    pump()
                }
            }
        }.getOrDefault(false)
        if (!accepted) stop(LiveGestureFailure.REJECTED)
    }

    fun cancel() = stop()

    private fun stop(failure: LiveGestureFailure? = null) {
        eligible = false
        if (!busy) return
        scheduler.removeCallbacks(timeout)
        endpoint = null
        latest = null
        lifting = false
        retired = sequence
        runCatching { sink.stop() }
        onIdle()
        if (failure != null) onFailure(failure)
    }
}
