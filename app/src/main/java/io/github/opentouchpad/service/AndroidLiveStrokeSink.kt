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
    private val legacyHandler: Handler,
    private val count: Int,
    private val point: (T, Int) -> TrailPoint,
) : LiveStrokeSink<T> {
    private var open: List<StrokeDescription>? = null
    private var last: T? = null
    private var refreshHz = 60f
    private var motionMs = 4L
    private var sentAtMs = 0L
    private val legacy get() = BuildConfig.DEBUG && host.legacyLiveTimingForTest

    override fun canContinueEarly(lift: Boolean): Boolean =
        !legacy && canChainLiveStroke(SystemClock.uptimeMillis() - sentAtMs, lift)

    override fun send(from: T, to: T, lift: Boolean, done: (Boolean) -> Unit): Boolean {
        val previous = open
        // Read once per contact. Touch reports can arrive much faster than
        // display updates, and querying Display on each MOVE adds overhead.
        if (previous == null) {
            refreshHz = host.panel?.display?.refreshRate ?: 60f
            motionMs = liveMotionDurationMs(refreshHz)
        }
        val baseline = legacy
        val duration = when {
            from == to -> 1L
            baseline -> liveMotionDurationMs(refreshHz, legacy = true)
            else -> motionMs
        }
        val builder = GestureDescription.Builder()
        val strokes = List(count) { i ->
            val start = point(from, i)
            val end = point(to, i)
            val path = Path().apply {
                moveTo(start.x, start.y)
                if (start != end) lineTo(end.x, end.y)
            }
            val stroke = previous?.get(i)?.continueStroke(path, 0L, duration, !lift)
                ?: StrokeDescription(path, 0L, duration, !lift)
            builder.addStroke(stroke)
            stroke
        }
        // A null handler delivers results on the service main thread without
        // posting a second message behind pending overlay work.
        sentAtMs = SystemClock.uptimeMillis()
        val accepted = host.dispatchAccessibilityGesture(builder.build(), object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) = done(true)
            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (open === strokes) open = null
                done(false)
            }
        }, if (baseline) legacyHandler else null)
        if (accepted) {
            open = if (lift) null else strokes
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
