package io.github.opentouchpad.e2e

import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import io.github.opentouchpad.LIVE_PAD_HOLD_MS
import io.github.opentouchpad.MainActivity
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.Prefs
import io.github.opentouchpad.TouchpadService
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue

/** Drive the installed trial through the service, without calling dispatchGesture from the test. */
abstract class LiveTrialTestBase : ServiceE2ETestBase() {
    protected val actions = CopyOnWriteArrayList<Int>()
    protected fun status(message: String) {
        instrumentation.sendStatus(2, Bundle().apply { putString("dualProbe", message) })
    }

    protected open fun recordTarget(event: MotionEvent) {}
    protected open val unbufferedTarget = false

    protected fun trial(
        action: PadAction? = null,
        pressTarget: ((View) -> Unit)? = null,
        exercise: (TouchpadService) -> Unit,
    ) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("virtualTouch") == "true")
        assertEquals("io.github.opentouchpad", targetContext.packageName)
        val prefs = Prefs(targetContext)
        assertFalse(prefs.realtimeTwoFinger)
        assertFalse(prefs.realtimeSingleSwipe)
        assertEquals(600, prefs.longPressMs)
        assertEquals(450, prefs.twoFingerLongPressMs)
        if (action == null) {
            // Both suites use the same single switch and the default hold intervals.
            prefs.realtimeSingleSwipe = true
            assertEquals(LIVE_PAD_HOLD_MS, prefs.longPressMs)
            assertEquals(450, prefs.twoFingerLongPressMs)
            assertTrue(prefs.padDragLockGestureEnabled)
        } else {
            prefs.realtimeTwoFinger = true
            assertEquals(LIVE_PAD_HOLD_MS, prefs.twoFingerLongPressMs)
            assertEquals(600, prefs.longPressMs)
        }
        val service = enableAccessibilityService()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val target = object : View(activity) {
                    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                        if (unbufferedTarget && event.actionMasked == MotionEvent.ACTION_DOWN) {
                            requestUnbufferedDispatch(event)
                        }
                        recordTarget(event)
                        actions.add(event.actionMasked)
                        return if (pressTarget != null) super.dispatchTouchEvent(event) else true
                    }
                }
                pressTarget?.invoke(target)
                activity.findViewById<ViewGroup>(android.R.id.content).addView(
                    target, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                )
            }
            assertTrue(waitForPadReady(service))
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                val state = service.snapshotOverlayStateForTest()
                service.moveCursorForTest(state.screenW * 0.5f, state.screenH * 0.3f)
                if (action != null) service.performAction(action, false)
            }
            exercise(service)
        }
    }

    protected fun touchRequest(service: TouchpadService): String {
        var request = ""
        instrumentation.runOnMainSync {
            val pad = requireNotNull(service.padAreaForTest())
            val loc = IntArray(2).also { pad.getLocationOnScreen(it) }
            request = "touch ${loc[0] + pad.width / 2} ${loc[1] + pad.height / 2} ${pad.width / 4}"
        }
        return request
    }

    // The pad animates under a press. Keep raw input relative to the original
    // screen coordinate and only update the view-local offset between events.
    protected inner class Contact(private val pad: View) {
        private val start = SystemClock.uptimeMillis()
        private val origin = IntArray(2).also { pad.getLocationOnScreen(it) }
        private val x = origin[0] + pad.width * 0.5f
        private val y = origin[1] + pad.height * 0.5f
        var dispatchedNs = 0L
            private set
        var dispatchedMs = 0L
            private set

        fun send(action: Int, dx: Float, dy: Float = 0f) = instrumentation.runOnMainSync {
            sendOnMain(action, dx, dy)
        }

        fun sendOnMain(action: Int, dx: Float, dy: Float = 0f) {
            val loc = IntArray(2).also { pad.getLocationOnScreen(it) }
            dispatchedNs = SystemClock.elapsedRealtimeNanos()
            dispatchedMs = SystemClock.uptimeMillis()
            dispatchScreenTouch(pad, loc, action, start, dispatchedMs, x + dx, y + dy)
        }
    }

    protected fun press(service: TouchpadService, initialDx: Float = 0f, initialDy: Float = 0f): Contact {
        lateinit var contact: Contact
        var initialMoveUs = -1L
        instrumentation.runOnMainSync {
            contact = Contact(requireNotNull(service.padAreaForTest()))
            contact.sendOnMain(MotionEvent.ACTION_DOWN, 0f)
            if (initialDx != 0f || initialDy != 0f) {
                // A round trip to the instrumentation thread can itself exceed
                // the zoom hold threshold on a busy emulator.
                val start = contact.dispatchedNs
                contact.sendOnMain(MotionEvent.ACTION_MOVE, initialDx, initialDy)
                initialMoveUs = (contact.dispatchedNs - start) / 1_000L
            }
        }
        if (initialMoveUs >= 0L) status("trial sourceMoveAfterDownUs=$initialMoveUs")
        return contact
    }
}
