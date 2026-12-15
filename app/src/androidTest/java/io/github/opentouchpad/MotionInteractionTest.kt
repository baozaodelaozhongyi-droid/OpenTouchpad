package io.github.opentouchpad

import android.graphics.Color
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.ScrollView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.opentouchpad.settings.ThemeRevealController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MotionInteractionTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private fun send(target: View, action: Int, x: Float = 40f): Boolean {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, x, 40f, 0)
        return try {
            target.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    @Test
    fun invisibleDownIsConsumedUntilNextGesture() {
        instrumentation.runOnMainSync {
            val actions = mutableListOf<Int>()
            val root = object : PanelWindowLayout(instrumentation.targetContext) {
                override fun onTouchEvent(event: MotionEvent): Boolean {
                    actions.add(event.actionMasked)
                    return true
                }
            }
            root.alpha = 0f
            assertTrue(send(root, MotionEvent.ACTION_DOWN))
            root.alpha = 0.3f
            assertTrue(send(root, MotionEvent.ACTION_MOVE))
            assertTrue(send(root, MotionEvent.ACTION_UP))
            assertTrue(actions.isEmpty())
            // After terminal UP/CANCEL, ignoreGesture resets so non-DOWN events are not swallowed.
            assertTrue(send(root, MotionEvent.ACTION_OUTSIDE))
            assertEquals(listOf(MotionEvent.ACTION_OUTSIDE), actions)
            actions.clear()
            root.alpha = 0f
            assertTrue(send(root, MotionEvent.ACTION_DOWN))
            root.alpha = 1f
            assertTrue(send(root, MotionEvent.ACTION_CANCEL))
            assertTrue(actions.isEmpty())
            assertTrue(send(root, MotionEvent.ACTION_OUTSIDE))
            assertTrue(send(root, MotionEvent.ACTION_DOWN))
            assertTrue(send(root, MotionEvent.ACTION_UP))
            assertEquals(
                listOf(MotionEvent.ACTION_OUTSIDE, MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP),
                actions,
            )
        }
    }

    @Test
    fun revealKeepsGestureAfterLeavingCircleAndForwardsCancelAtZeroRadius() {
        instrumentation.runOnMainSync {
            val actions = mutableListOf<Int>()
            val context = instrumentation.targetContext
            val scroll = object : ScrollView(context) {
                override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                    actions.add(ev.actionMasked)
                    return true
                }
            }
            val root = ThemeRevealController.RevealLayout(context, scroll, Color.WHITE, null, 0)
            val spec = View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY)
            root.measure(spec, spec)
            root.layout(0, 0, 200, 200)
            root.cx = 40f
            root.cy = 40f
            root.maxRadius = 300f
            for (end in listOf(MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL)) {
                actions.clear()
                root.radius = 30f
                assertFalse(send(root, MotionEvent.ACTION_DOWN, 150f))
                assertTrue(send(root, MotionEvent.ACTION_DOWN))
                assertTrue(send(root, MotionEvent.ACTION_MOVE, 150f))
                root.radius = 0f
                assertTrue(send(root, end, 150f))
                assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, end), actions)
            }
        }
    }
}
