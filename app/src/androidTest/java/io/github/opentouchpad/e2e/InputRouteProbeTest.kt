package io.github.opentouchpad.e2e

import android.accessibilityservice.AccessibilityService.GestureResultCallback
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.Presentation
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.SeekBar
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import io.github.opentouchpad.MainActivity
import io.github.opentouchpad.TouchpadService
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Isolated emulator only. Use the real pad window, but replace its gesture policy for one contact. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35)
class InputRouteProbeTest : ServiceE2ETestBase() {
    private lateinit var service: TouchpadService
    private lateinit var activity: MainActivity
    private var width = 0
    private var height = 0
    private var displayId = Display.DEFAULT_DISPLAY
    private var origin = 0f
    @Volatile private var dx = 0f
    @Volatile private var down = false
    @Volatile private var sourceMoves = 0
    @Volatile private var sourceCancels = 0
    private val actions = CopyOnWriteArrayList<Int>()
    private val positions = CopyOnWriteArrayList<Float>()

    private fun status(message: String) {
        instrumentation.sendStatus(2, Bundle().apply { putString("dualProbe", message) })
    }

    private fun main(block: () -> Unit) = instrumentation.runOnMainSync(block)

    @SuppressLint("ClickableViewAccessibility")
    private fun experiment(name: String, body: () -> Unit) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("virtualTouch") == "true")
        service = enableAccessibilityService()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            assertTrue(waitForPadReady(service))
            var request = ""
            scenario.onActivity { host ->
                activity = host
                val state = service.snapshotOverlayStateForTest()
                width = state.screenW
                height = state.screenH
                val pad = requireNotNull(service.padAreaForTest())
                val loc = IntArray(2).also { pad.getLocationOnScreen(it) }
                request = "touch ${loc[0] + pad.width / 2} ${loc[1] + pad.height / 2} ${pad.width / 4}"
                pad.setOnTouchListener { _, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            origin = event.rawX
                            down = true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            dx = event.rawX - origin
                            sourceMoves++
                        }
                        MotionEvent.ACTION_CANCEL -> { sourceCancels++; down = false }
                        MotionEvent.ACTION_UP -> down = false
                    }
                    true
                }
            }
            try {
                touch = request
                body()
            } finally {
                status("lift")
                waitUntil(2_000, 20) { !down }
                status("route=$name sourceMoves=$sourceMoves sourceCancels=$sourceCancels released=${!down}")
            }
            assertTrue("No physical movement reached the pad", sourceMoves >= 3)
            status("result=measured-$name")
        }
    }

    private lateinit var touch: String
    private fun start() {
        instrumentation.waitForIdleSync()
        status(touch)
        assertTrue("No physical DOWN", waitUntil(6_000, 10) { down })
    }

    private fun motion() {
        status("move")
        assertTrue("Missing physical MOVE", waitUntil(5_000, 10) { sourceMoves >= 3 && abs(dx) > 10 })
    }

    private fun dispatch(strokes: List<StrokeDescription>): String {
        val description = GestureDescription.Builder().setDisplayId(displayId).apply {
            strokes.forEach { addStroke(it) }
        }.build()
        val done = CountDownLatch(1)
        var result = "timeout"
        val accepted = service.dispatchGesture(description, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                result = "ok"
                done.countDown()
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                result = "cancel"
                done.countDown()
            }
        }, null)
        if (!accepted) return "rejected"
        done.await(5, TimeUnit.SECONDS)
        return result
    }

    private fun receiver(context: Context) = object : View(context) {
        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_MOVE) {
                val index = event.pointerCount - 1
                for (h in 0 until event.historySize) positions += event.getHistoricalX(index, h)
                positions += event.getX(index)
            } else actions += event.actionMasked
            return true
        }
    }

    @Test fun sameDisplay() = experiment("sameDisplay") {
        main { activity.setContentView(receiver(activity)) }
        chains()
    }

    @Test fun otherDisplay() = experiment("otherDisplay") {
        // Public so Android tracks the display for accessibility. OWN_CONTENT_ONLY
        // prevents mirroring. Only the test Presentation renders to this surface.
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
        reader.setOnImageAvailableListener({ it.acquireLatestImage()?.close() }, Handler(Looper.getMainLooper()))
        try {
            withDisplay(reader.surface, height, ::receiver) { chains() }
        } finally {
            main { reader.close() }
        }
    }

    private fun withDisplay(surface: Surface, pixels: Int, content: (Context) -> View, run: () -> Unit) {
        var screen: VirtualDisplay? = null
        var window: Presentation? = null
        try {
            main {
                val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
                val manager = requireNotNull(activity.getSystemService(DisplayManager::class.java))
                val virtual = requireNotNull(manager.createVirtualDisplay(
                    "OpenTouchpad test", width, pixels, activity.resources.displayMetrics.densityDpi,
                    surface, flags,
                ))
                screen = virtual
                displayId = virtual.display.displayId
                check(displayId != Display.DEFAULT_DISPLAY)
                window = Presentation(activity, virtual.display).apply {
                    setContentView(content(context))
                    show()
                }
            }
            instrumentation.waitForIdleSync()
            run()
        } finally {
            main {
                window?.dismiss()
                screen?.release()
            }
        }
    }

    @Test fun visibleDisplay() = experiment("visibleDisplay") {
        val pixels = height / 2
        lateinit var preview: TextureView
        main {
            preview = TextureView(activity)
            activity.setContentView(FrameLayout(activity).apply { addView(preview, -1, pixels) })
        }
        var surface: Surface? = null
        assertTrue("No host texture", waitUntil(5_000, 50) {
            main {
                preview.surfaceTexture?.let {
                    it.setDefaultBufferSize(width, pixels)
                    surface = Surface(it)
                }
            }
            surface != null
        })
        try {
            withDisplay(requireNotNull(surface), pixels, ::sliderPanel) {
                val manager = requireNotNull(activity.getSystemService(ActivityManager::class.java))
                // Query only. Do not launch or mirror any existing application.
                val allowed = manager.isActivityStartAllowedOnDisplay(
                    activity, displayId, Intent(activity, MainActivity::class.java),
                )
                status("route=preflight display=$displayId ordinaryMainActivityAllowed=$allowed")
                operateSlider(preview, pixels)
            }
        } finally {
            surface?.release()
        }
    }

    private val progressUpdates = CopyOnWriteArrayList<Int>()

    @SuppressLint("ClickableViewAccessibility")
    private fun sliderPanel(context: Context): View {
        val panel = FrameLayout(context)
        panel.setBackgroundColor(Color.DKGRAY)
        slider = SeekBar(context).apply {
            max = 1000
            progress = 500
            setOnTouchListener { _, event ->
                if (event.actionMasked != MotionEvent.ACTION_MOVE) actions += event.actionMasked
                false
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    progressUpdates += value
                    panel.setBackgroundColor(when {
                        value < 380 -> Color.BLUE
                        value > 620 -> Color.GREEN
                        else -> Color.DKGRAY
                    })
                }
                override fun onStartTrackingTouch(bar: SeekBar) = Unit
                override fun onStopTrackingTouch(bar: SeekBar) = Unit
            })
        }
        panel.addView(slider, FrameLayout.LayoutParams(-1, 180, Gravity.CENTER))
        return panel
    }

    private fun operateSlider(preview: TextureView, pixels: Int) {
        // Read a color on the host texture, independent of the widget callbacks.
        // Only the test panel renders into this texture.
        fun renderedColor(): Int {
            var color = 0
            main {
                preview.getBitmap(16, 16)?.let { image ->
                    color = image.getPixel(8, 5)
                    image.recycle()
                }
            }
            return color
        }
        assertTrue("No rendered panel", waitUntil(5_000, 50) {
            val color = renderedColor()
            Color.red(color) in 60..76 && Color.green(color) in 60..76 && Color.blue(color) in 60..76
        })
        // A first frame can appear before the input window has been registered.
        SystemClock.sleep(500)
        val center = width / 2f
        var y = pixels / 2f
        main {
            val loc = IntArray(2).also { slider.getLocationOnScreen(it) }
            y = loc[1] + slider.height / 2f
            check(preview.isShown && preview.display?.displayId == Display.DEFAULT_DISPLAY)
        }
        start()
        var x = center
        var stroke = StrokeDescription(Path().apply { moveTo(x, y) }, 0L, 1L, true)
        val opened = dispatch(listOf(stroke))
        status("route=visibleDown callback=$opened target=$actions")
        motion()
        val visible = mutableListOf<String>()
        var sent = 0
        var result = opened
        val deadline = SystemClock.uptimeMillis() + 10_000L
        while (down && result == "ok" && visible.size < 5 && SystemClock.uptimeMillis() < deadline) {
            val next = (center + dx * 5f).coerceIn(width * 0.1f, width * 0.9f)
            if (abs(next - x) > 4f) {
                val path = Path().apply { moveTo(x, y); lineTo(next, y) }
                stroke = stroke.continueStroke(path, 0L, 1L, true)
                result = dispatch(listOf(stroke))
                sent++
                x = next
            }
            val color = renderedColor()
            val side = when {
                Color.blue(color) > 220 && Color.green(color) < 35 -> "left"
                Color.green(color) > 220 && Color.blue(color) < 35 -> "right"
                else -> null
            }
            if (side != null && side != visible.lastOrNull()) visible += side
            SystemClock.sleep(12)
        }
        val tracked = down && actions.toList() == listOf(MotionEvent.ACTION_DOWN) && visible.size >= 3
        status("route=visibleBeforeLift sourceDown=$down sent=$sent callback=$result actions=$actions " +
            "nativeUpdates=${progressUpdates.size} min=${progressUpdates.minOrNull()} " +
            "max=${progressUpdates.maxOrNull()} rendered=$visible")
        status("lift")
        assertTrue("Physical UP missing", waitUntil(3_000, 10) { !down })
        if (result == "ok") {
            stroke = stroke.continueStroke(Path().apply { moveTo(x, y) }, 0L, 1L, false)
            result = dispatch(listOf(stroke))
        }
        waitUntil(2_000, 20) { actions.lastOrNull() == MotionEvent.ACTION_UP }
        val clean = actions.toList() == listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)
        val observed = tracked && clean && sourceCancels == 0 && result == "ok"
        status("route=visibleAfterLift callback=$result actions=$actions sourceCancels=$sourceCancels observed=$observed")
    }

    private fun chains() {
        instrumentation.waitForIdleSync()
        chain("noFinger", 1, 16L)
        if (actions.isEmpty()) {
            // A newly attached Presentation may not yet have an input window.
            SystemClock.sleep(500)
            chain("noFingerRetry", 1, 16L)
        }
        start()
        chain("stationary", 1, 16L)
        chain("stationary", 2, 16L)
        motion()
        for (duration in listOf(1L, 16L, 48L, 48L, 16L, 1L)) {
            for (count in 1..2) chain("moving", count, duration)
        }
        // Also try closing the target *after* the physical UP, as the app does.
        chain("release", 1, 16L)
    }

    private fun chain(phase: String, count: Int, duration: Long) {
        val moving = phase == "moving" || phase == "release"
        val before = sourceMoves
        val callbacks = mutableListOf<String>()
        val expected = mutableListOf<Float>()
        val center = width * 0.5f
        val y = height * 0.3f
        var previous: List<StrokeDescription>? = null
        var last = 0f
        actions.clear()
        positions.clear()
        val began = SystemClock.uptimeMillis()
        val control = floatArrayOf(60f, -60f, 45f)
        val end = if (moving) 10 else control.lastIndex
        for (step in 0..end) {
            if (phase == "release" && step == end) {
                status("lift")
                assertTrue("No physical UP", waitUntil(3_000, 10) { !down })
            } else if (moving && step > 0) {
                if (!waitUntil(500, 8) { abs(dx - last) >= 8f || !down } || !down) break
            }
            val next = if (moving) dx else control[step]
            val lift = step == end
            val strokes = List(count) { i ->
                val x = if (count == 1) center else center + (if (i == 0) -180f else 180f)
                val sign = if (i == count - 1) 1 else -1
                val path = Path().apply {
                    moveTo(x + sign * last, y)
                    if (next != last) lineTo(x + sign * next, y)
                }
                previous?.get(i)?.continueStroke(path, 0, duration, !lift)
                    ?: StrokeDescription(path, 0, duration, !lift)
            }
            val result = dispatch(strokes)
            callbacks += result
            if (result != "ok") break
            expected += center + (if (count == 1) 0f else 180f) + next
            previous = strokes
            last = next
        }
        val elapsed = SystemClock.uptimeMillis() - began
        SystemClock.sleep(100)
        val path = positions.toList()
        var offset = 0
        val hits = expected.count { goal ->
            val i = (offset until path.size).firstOrNull { abs(path[it] - goal) <= 3f }
            if (i != null) offset = i + 1
            i != null
        }
        val clean = actions.toList() == if (count == 1) listOf(0, 1) else listOf(0, 5, 6, 1)
        val reversed = path.isNotEmpty() && path.max() - path.min() > 20f &&
            path.zipWithNext().any { (a, b) -> a < b } && path.zipWithNext().any { (a, b) -> a > b }
        status("route=chain display=$displayId phase=$phase fingers=$count ms=$duration " +
            "sourceDown=$down sourceMoves=${sourceMoves - before} callbacks=${callbacks.joinToString(",")} " +
            "elapsedMs=$elapsed actions=$actions moves=${path.size} matched=$hits reversed=$reversed clean=$clean")
    }

    private lateinit var scroll: ScrollView
    private lateinit var slider: SeekBar
    @Volatile private var clicks = 0

    private fun widgetsOnScreen() {
        main {
            slider = SeekBar(activity).apply {
                max = 1000
                progress = 500
                contentDescription = "ProbeSlider"
            }
            val contentHeight = height * 20
            scroll = object : ScrollView(activity) {
                override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                    actions += event.actionMasked
                    return super.dispatchTouchEvent(event)
                }
            }.apply {
                contentDescription = "ProbeScroll"
                addView(View(activity).apply {
                    // ScrollView measures its child with an unspecified vertical size.
                    minimumHeight = contentHeight
                    setOnClickListener { clicks++ }
                }, -1, contentHeight)
            }
            activity.setContentView(FrameLayout(activity).apply {
                addView(scroll, FrameLayout.LayoutParams(-1, -1).apply { topMargin = 180 })
                addView(slider, -1, 180)
            })
        }
        instrumentation.waitForIdleSync()
        main {
            scroll.scrollTo(0, height * 8)
            check(scroll.canScrollVertically(1) && scroll.canScrollVertically(-1)) {
                "No scroll range: viewport=${scroll.height}, child=${scroll.getChildAt(0).height}"
            }
        }
    }

    private fun scrollY(): Int {
        var value = 0
        main { value = scroll.scrollY }
        return value
    }

    private fun swipe(direction: Int, duration: Long, split: Boolean = false): String {
        val x = width * 0.5f
        val y = height * 0.4f
        val mid = y - direction * 80f
        val end = y - direction * 180f
        val path = Path().apply {
            moveTo(x, y)
            lineTo(x, if (split) mid else end)
        }
        val first = StrokeDescription(path, 0L, duration, split)
        val opened = dispatch(listOf(first))
        if (!split || opened != "ok") return opened
        val finish = Path().apply { moveTo(x, mid); lineTo(x, end) }
        return dispatch(listOf(first.continueStroke(finish, 0L, duration, false)))
    }

    @Test fun shortSwipes() = experiment("shortSwipes") {
        widgetsOnScreen()
        val y = scrollY()
        val baseline = swipe(1, 320L)
        assertTrue("Control swipe did not move ScrollView", waitUntil(2_000, 20) { scrollY() > y })
        status("route=scrollControl callback=$baseline delta=${scrollY() - y}")
        SystemClock.sleep(750)
        start()
        motion()
        // Independent, closed gestures. Measure actual scrolling and child
        // clicks because a successful callback can describe a tap or a fling.
        for ((duration, kind) in listOf(
            1L to "single", 8L to "single", 16L to "single", 32L to "single", 64L to "single",
            1L to "split", 1L to "plain",
        )) {
            main {
                scroll.getChildAt(0).isClickable = kind != "plain"
                scroll.scrollTo(0, height * 8)
            }
            val callbacks = mutableListOf<String>()
            val delta = mutableListOf<Int>()
            val directions = mutableListOf<Int>()
            val initial = scrollY()
            val before = sourceMoves
            actions.clear()
            clicks = 0
            var last = dx
            for (step in 1..10) {
                if (!waitUntil(500, 8) { !down || abs(dx - last) >= 12f } || !down) break
                val next = dx
                val direction = if (next > last) 1 else -1
                last = next
                directions += direction
                val from = scrollY()
                callbacks += swipe(direction, duration, split = kind == "split")
                SystemClock.sleep(80)
                delta += scrollY() - from
            }
            SystemClock.sleep(180)
            val events = actions.toList()
            status("route=short kind=$kind ms=$duration sourceDown=$down sourceMoves=${sourceMoves - before} " +
                "callbacks=${callbacks.joinToString(",")} downs=${events.count { it == 0 }} " +
                "moves=${events.count { it == 2 }} ups=${events.count { it == 1 }} " +
                "cancels=${events.count { it == 3 }} clicks=$clicks directions=$directions " +
                "deltas=$delta net=${scrollY() - initial}")
        }
    }

    private fun ownNode(label: String): AccessibilityNodeInfo? {
        for (window in service.windows) {
            val root = window.root ?: continue
            if (root.packageName != targetContext.packageName) continue
            val node = root.findAccessibilityNodeInfosByText(label).firstOrNull {
                it.contentDescription == label && it.packageName == targetContext.packageName
            }
            if (node != null) return node
        }
        return null
    }

    @Test fun widgets() = experiment("widgets") {
        widgetsOnScreen()
        assertTrue("Probe widgets missing from app window", waitUntil(5_000, 100) {
            ownNode("ProbeSlider") != null && ownNode("ProbeScroll") != null
        })
        val bar = requireNotNull(ownNode("ProbeSlider"))
        val list = requireNotNull(ownNode("ProbeScroll"))
        start()
        motion()
        val values = mutableListOf<Int>()
        var accepted = 0
        var matched = 0
        var last = dx
        for (i in 1..24) {
            if (!waitUntil(500, 8) { !down || abs(dx - last) >= 10f } || !down) break
            last = dx
            val desired = (500 + last * 5).toInt().coerceIn(0, 1000)
            val args = Bundle().apply {
                putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, desired.toFloat())
            }
            if (bar.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, args)) accepted++
            main { values += slider.progress }
            if (values.last() == desired) matched++
        }
        status("route=slider sourceDown=$down accepted=$accepted matched=$matched values=$values")
        val y = scrollY()
        val fraction = Bundle().apply {
            putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_SCROLL_AMOUNT_FLOAT, 0.125f)
        }
        val scrolled = list.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD.id, fraction)
        SystemClock.sleep(900)
        val delta = scrollY() - y
        status("route=scroll sourceDown=$down granular=${list.isGranularScrollingSupported} " +
            "accepted=$scrolled requested=0.125 viewport=${scroll.height} delta=$delta touchEvents=${actions.size}")
    }
}
