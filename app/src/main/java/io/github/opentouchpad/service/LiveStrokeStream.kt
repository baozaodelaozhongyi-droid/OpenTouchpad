package io.github.opentouchpad.service

import kotlin.math.roundToInt

// Submit the endpoint at the earliest positive stroke duration. The previous
// quarter-frame timing remains available for same-device debug comparisons.
internal fun liveMotionDurationMs(refreshHz: Float, legacy: Boolean = false): Long {
    if (!legacy) return 1L
    val hz = if (refreshHz.isFinite() && refreshHz > 0f) refreshHz else 60f
    return (250f / hz).roundToInt().coerceIn(2, 4).toLong()
}

// Pace additional submissions while a callback is outstanding. Three 1 ms
// segments bound the scheduled motion even if all callbacks arrive late.
internal const val LIVE_MOVE_LIMIT = 3
internal fun liveContinuationDelayMs(elapsedMs: Long, lift: Boolean, legacy: Boolean = false): Long? = when {
    lift -> 0L
    legacy -> if (elapsedMs >= 4L) 0L else null
    else -> (3L - elapsedMs).coerceAtLeast(0L)
}

internal enum class LiveGestureFailure { CANCELLED, REJECTED, CALLBACK_TIMEOUT, IDLE_TIMEOUT }

internal interface LiveStrokeSink<T : Any> {
    val maxPendingMoves: Int get() = LIVE_MOVE_LIMIT
    /** Null waits for the previous callback. Zero permits immediate chaining. */
    fun continuationDelayMs(lift: Boolean): Long? = null
    /** Acknowledgement is asynchronous on the same thread as the caller. */
    fun send(from: T, to: T, lift: Boolean, done: (Boolean) -> Unit): Boolean
    fun stop()
}

/** Bound outstanding moves, reserve a final lift and coalesce unsent positions. */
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
    private var retryScheduled = false
    private val retry = Runnable {
        if (!retryScheduled) return@Runnable
        retryScheduled = false
        pump()
    }

    private fun cancelRetry() {
        if (!retryScheduled) return
        retryScheduled = false
        scheduler.removeCallbacks(retry)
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
            cancelRetry()
            // Acknowledged contacts can rest while the user holds still. Bound
            // a lost physical UP separately from a missing dispatch callback.
            if (pending == 0L) armTimeout(60_000L)
            return
        }
        if (!lifting && pending >= sink.maxPendingMoves) return
        if (pending > 0) {
            val delay = sink.continuationDelayMs(lifting) ?: return
            if (delay > 0) {
                // The last MOVE of a burst may have no later input to wake us.
                // New samples replace the target without pushing out its deadline.
                if (!retryScheduled) {
                    retryScheduled = true
                    scheduler.postDelayed(retry, delay)
                }
                return
            }
        }
        cancelRetry()
        latest = null
        val terminal = lifting
        endpoint = to
        // Submitting another segment must not extend the oldest callback deadline.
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
        cancelRetry()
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
