package io.github.opentouchpad.service

import android.accessibilityservice.AccessibilityService.GestureResultCallback
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.graphics.Path
import android.os.Handler
import io.github.opentouchpad.TrailPoint

/** Only used by an opted-in trial session. Keep each continuation attached to its own stroke. */
internal class AndroidLiveStrokeSink<T : Any>(
    private val host: GestureDispatchHost,
    private val handler: Handler,
    private val count: Int,
    private val point: (T, Int) -> TrailPoint,
) : LiveStrokeSink<T> {
    private var open: List<StrokeDescription>? = null
    private var last: T? = null

    override fun send(from: T, to: T, lift: Boolean, done: (Boolean) -> Unit): Boolean {
        val previous = open
        val duration = if (from == to) 1L else 32L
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
        val accepted = host.dispatchAccessibilityGesture(builder.build(), object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) = done(true)
            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (open === strokes) open = null
                done(false)
            }
        }, handler)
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
