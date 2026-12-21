package io.github.opentouchpad.service

import io.github.opentouchpad.TrailPoint
import kotlin.math.roundToInt

// Leave about half of a frame for the Android callback and the next input.
// Avoid both a long queue on slow displays and a sub-4 ms dispatch loop.
internal fun liveMotionDurationMs(refreshHz: Float): Long {
    if (!refreshHz.isFinite() || refreshHz <= 0f) return 8L
    return (500f / refreshHz).roundToInt().coerceIn(4, 8).toLong()
}

// GestureDescription rounds path samples to pixels. A continuation with no
// pixel change and no lift produces zero events and Android cancels it.
internal fun pixelPoint(x: Float, y: Float) = TrailPoint(Math.round(x).toFloat(), Math.round(y).toFloat())
internal fun TrailPoint.pixel() = pixelPoint(x, y)

internal enum class LiveGestureFailure { CANCELLED, REJECTED, CALLBACK_TIMEOUT, IDLE_TIMEOUT }

internal interface LiveStrokeSink<T : Any> {
    /** Acknowledgement is asynchronous on the same thread as the caller. */
    fun send(from: T, to: T, lift: Boolean, done: (Boolean) -> Unit): Boolean
    fun stop()
}

/** Serialize continued strokes. Coalesce positions while waiting, but never lose the final lift. */
internal class LiveStrokeStream<T : Any>(
    private val scheduler: GestureDispatchScheduler,
    private val sink: LiveStrokeSink<T>,
    private val canStart: (T) -> Boolean,
    private val onIdle: () -> Unit,
    private val onFailure: (LiveGestureFailure) -> Unit,
) {
    private var endpoint: T? = null
    private var latest: T? = null
    private var generation = 0L
    private var awaiting = false
    private var lifting = false
    var eligible = false
        private set
    var claimed = false
        private set
    val busy get() = endpoint != null
    private val timeout = Runnable {
        stop(if (awaiting) LiveGestureFailure.CALLBACK_TIMEOUT else LiveGestureFailure.IDLE_TIMEOUT)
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
        if (busy) {
            latest = next
            lifting = true
            pump()
        }
        return true
    }

    private fun pump(initialDown: Boolean = false) {
        if (awaiting) return
        val from = endpoint ?: return
        val to = latest
        latest = null
        scheduler.removeCallbacks(timeout)
        if (to == null || (!initialDown && !lifting && from == to)) {
            // Acknowledged contacts can rest while the user holds still. Bound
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
