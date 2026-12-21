package io.github.opentouchpad.service

import android.accessibilityservice.AccessibilityService.GestureResultCallback
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.graphics.Path
import android.os.Handler
import android.os.SystemClock
import android.view.View
import io.github.opentouchpad.BuildConfig
import io.github.opentouchpad.TrailPoint

internal interface LiveStrokeHost {
    val panel: View?
    val legacyLiveTimingForTest: Boolean
    fun dispatchAccessibilityGesture(
        gesture: GestureDescription,
        callback: GestureResultCallback,
        handler: Handler?,
    ): Boolean
}

/** Keep each virtual pointer attached to its own most recently accepted stroke. */
internal class AndroidLiveStrokeSink<T : Any>(
    private val host: LiveStrokeHost,
    private val count: Int,
    private val point: (T, Int) -> TrailPoint,
) : LiveStrokeSink<T> {
    private var open: GestureDescription? = null
    private val path = Path()
    private var last: T? = null
    private var refreshHz = 60f
    private var sentAtMs = 0L
    private val legacy get() = BuildConfig.DEBUG && host.legacyLiveTimingForTest
    override val maxPendingMoves get() = if (legacy) 2 else LIVE_MOVE_LIMIT

    override fun continuationDelayMs(lift: Boolean) =
        liveContinuationDelayMs(SystemClock.uptimeMillis() - sentAtMs, lift, legacy)

    override fun send(from: T, to: T, lift: Boolean, done: (Boolean) -> Unit): Boolean {
        val previous = open
        if (BuildConfig.DEBUG && previous == null) refreshHz = host.panel?.display?.refreshRate ?: 60f
        val duration = if (from == to) 1L else liveMotionDurationMs(refreshHz, legacy)
        val builder = GestureDescription.Builder()
        for (i in 0 until count) {
            val start = point(from, i)
            val end = point(to, i)
            // StrokeDescription takes a copy, so one scratch path suffices
            // even with a second pointer and callbacks still outstanding.
            path.rewind()
            path.moveTo(start.x, start.y)
            if (start != end) path.lineTo(end.x, end.y)
            val stroke = previous?.getStroke(i)?.continueStroke(path, 0L, duration, !lift)
                ?: StrokeDescription(path, 0L, duration, !lift)
            builder.addStroke(stroke)
        }
        val gesture = builder.build()
        // A null handler delivers results on the service main thread without
        // posting a second message behind pending overlay work.
        sentAtMs = SystemClock.uptimeMillis()
        val accepted = host.dispatchAccessibilityGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) = done(true)
            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (open === gesture) open = null
                done(false)
            }
        }, null)
        if (accepted) {
            open = if (lift) null else gesture
            last = if (lift) null else to
        }
        return accepted
    }

    override fun stop() {
        val end = last ?: return
        try {
            if (open != null) send(end, end, lift = true) {}
        } finally {
            open = null
            last = null
        }
    }
}
