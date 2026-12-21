package io.github.opentouchpad.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.media.AudioManager
import android.os.Build
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.R
import io.github.opentouchpad.ScreenRotationLockMode
import io.github.opentouchpad.ScreenStroke
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceActionDispatcherTest {

    private class FakeActionHost : ServiceActionHost {
        override var screenW: Int = 1080
        override var screenH: Int = 2400
        override var scrollDistanceDp: Int = 180
        override var swipeDistanceDp: Int = 420
        override var excludeFromRecents: Boolean = false
        override var rootInActiveWindow: AccessibilityNodeInfo? = null
        override val settingsActivityClass: Class<*> = String::class.java

        val events = mutableListOf<String>()
        val globalActions = mutableListOf<Int>()
        val toasts = mutableListOf<String>()
        var hapticCount = 0
        var throwOnGlobalAction = false

        override fun dpToPx(dp: Int): Int = dp * 3
        override fun tapAtCursor() { events += "tap" }
        override fun longPressAtCursor() { events += "longPress" }
        override fun toggleTwoFinger(action: PadAction) { events += action.id }
        override fun toggleDragLock() { events += "dragLock" }
        override fun pinchAtCursor(zoomIn: Boolean) { events += if (zoomIn) "zoomIn" else "zoomOut" }
        override fun swipeBy(dx: Float, dy: Float, durationMs: Long) {
            events += "swipe(${dx.toInt()},${dy.toInt()},$durationMs)"
        }
        override fun dispatchPageTurnGesture(
            gesture: GestureDescription,
            checkPoints: FloatArray,
            startPoints: FloatArray,
            expectedMs: Long,
        ) = Unit
        override fun performGlobalAction(action: Int): Boolean {
            if (throwOnGlobalAction) throw IllegalStateException("global failed")
            globalActions += action
            return true
        }
        override fun toggleFlashlight() { events += "flashlight" }
        override fun toggleRadialMenu(kind: RadialMenuKind) { events += "radial:$kind" }
        override fun rotateClockwise() { events += "rotateCw" }
        override fun applyRotationLockMode(mode: ScreenRotationLockMode) { events += "rot:$mode" }
        override fun toggleMinimize() { events += "minimize" }
        override fun armGestureShortcut() { events += "gestureShortcut" }
        override fun haptic() { hapticCount++ }
        override fun showToast(message: String) { toasts += message }
    }

    private class FakeActionPlatform(
        override var sdkInt: Int = Build.VERSION_CODES.P,
    ) : ServiceActionPlatform {
        data class PageTurnCall(
            val stroke: ScreenStroke,
            val checkPoints: FloatArray,
            val startPoints: FloatArray,
            val durationMs: Long,
        )

        val pageTurns = mutableListOf<PageTurnCall>()
        val mediaKeys = mutableListOf<Int>()
        val volumeDirs = mutableListOf<Int>()
        val settingsOpens = mutableListOf<Pair<Class<*>, Boolean>>()
        var focusEditableCalls = 0
        var simulateNoEditableField = false
        var scheduledRunnable: Runnable? = null
        var scheduledDelayMs: Long = -1L
        var removedCount = 0

        override fun getString(resId: Int): String = when (resId) {
            R.string.screenshot_needs_p -> "screenshot_needs_p"
            R.string.lock_screen_needs_p -> "lock_screen_needs_p"
            R.string.no_input_field -> "no_input_field"
            else -> "res:$resId"
        }

        override fun postDelayed(runnable: Runnable, delayMs: Long) {
            scheduledRunnable = runnable
            scheduledDelayMs = delayMs
        }

        override fun removeCallbacks(runnable: Runnable) {
            if (scheduledRunnable === runnable) {
                scheduledRunnable = null
                removedCount++
            }
        }

        override fun dispatchPageTurnStroke(
            stroke: ScreenStroke,
            checkPoints: FloatArray,
            startPoints: FloatArray,
            durationMs: Long,
        ) {
            pageTurns += PageTurnCall(stroke, checkPoints, startPoints, durationMs)
        }

        override fun dispatchMediaKey(keyCode: Int) {
            mediaKeys += keyCode
        }

        override fun adjustMusicVolume(direction: Int) {
            volumeDirs += direction
        }

        override fun focusEditable(root: AccessibilityNodeInfo?, showNoFieldToast: () -> Unit) {
            focusEditableCalls++
            if (simulateNoEditableField) showNoFieldToast()
        }

        override fun openSettingsActivity(activityClass: Class<*>, excludeFromRecents: Boolean) {
            settingsOpens += activityClass to excludeFromRecents
        }
    }

    @Test
    fun performActionRoutesEveryPadActionAndHonorsHapticRules() {
        val host = FakeActionHost()
        val platform = FakeActionPlatform(sdkInt = Build.VERSION_CODES.P)
        val dispatcher = ServiceActionDispatcher(host, platform)

        // Core pointer actions
        dispatcher.performAction(PadAction.CLICK)
        dispatcher.performAction(PadAction.LONG_PRESS)
        dispatcher.performAction(PadAction.DRAG_LOCK, withHaptic = true) // DRAG_LOCK skips generic haptic
        dispatcher.performAction(PadAction.ZOOM_IN)
        dispatcher.performAction(PadAction.ZOOM_OUT, withHaptic = false)

        assertEquals(listOf("tap", "longPress", "dragLock", "zoomIn", "zoomOut"), host.events)
        assertEquals(3, host.hapticCount) // CLICK + LONG_PRESS + ZOOM_IN

        host.events.clear()
        val modes = PadAction.entries.filter { it.isTwoFinger }
        for (mode in modes) dispatcher.performAction(mode, withHaptic = false)
        assertEquals(modes.map { it.id }, host.events)

        // Scroll & swipe distances
        host.events.clear()
        dispatcher.performAction(PadAction.SCROLL_UP, withHaptic = false)
        dispatcher.performAction(PadAction.SCROLL_DOWN, withHaptic = false)
        dispatcher.performAction(PadAction.SCROLL_LEFT, withHaptic = false)
        dispatcher.performAction(PadAction.SCROLL_RIGHT, withHaptic = false)
        dispatcher.performAction(PadAction.SWIPE_UP, withHaptic = false)
        dispatcher.performAction(PadAction.SWIPE_DOWN, withHaptic = false)
        dispatcher.performAction(PadAction.SWIPE_LEFT, withHaptic = false)
        dispatcher.performAction(PadAction.SWIPE_RIGHT, withHaptic = false)
        assertEquals(
            listOf(
                "swipe(0,-540,150)",
                "swipe(0,540,150)",
                "swipe(-540,0,150)",
                "swipe(540,0,150)",
                "swipe(0,-1260,320)",
                "swipe(0,1260,320)",
                "swipe(-1260,0,320)",
                "swipe(1260,0,320)",
            ),
            host.events,
        )

        // Page turns produce 3 checkPoints (start, mid, end) and 220ms duration
        dispatcher.performAction(PadAction.PAGE_UP, withHaptic = false)
        dispatcher.performAction(PadAction.PAGE_DOWN, withHaptic = false)
        dispatcher.performAction(PadAction.PAGE_LEFT, withHaptic = false)
        dispatcher.performAction(PadAction.PAGE_RIGHT, withHaptic = false)
        assertEquals(4, platform.pageTurns.size)
        for (call in platform.pageTurns) {
            assertEquals(220L, call.durationMs)
            assertEquals(6, call.checkPoints.size)
            assertEquals(2, call.startPoints.size)
            assertEquals(call.stroke.startX, call.startPoints[0], 0.001f)
            assertEquals(call.stroke.startY, call.startPoints[1], 0.001f)
            assertEquals((call.stroke.startX + call.stroke.endX) * 0.5f, call.checkPoints[2], 0.001f)
            assertEquals((call.stroke.startY + call.stroke.endY) * 0.5f, call.checkPoints[3], 0.001f)
        }

        // Degenerate screen size skips page turn cleanly
        host.screenW = 0
        dispatcher.performAction(PadAction.PAGE_DOWN, withHaptic = false)
        assertEquals(4, platform.pageTurns.size)
        host.screenW = 1080

        // System global actions on API >= P
        dispatcher.performAction(PadAction.NOTIFICATIONS, withHaptic = false)
        dispatcher.performAction(PadAction.QUICK_SETTINGS, withHaptic = false)
        dispatcher.performAction(PadAction.LOCK_SCREEN, withHaptic = false)
        dispatcher.performAction(PadAction.POWER, withHaptic = false)
        dispatcher.performAction(PadAction.BACK, withHaptic = false)
        dispatcher.performAction(PadAction.HOME, withHaptic = false)
        dispatcher.performAction(PadAction.RECENTS, withHaptic = false)
        dispatcher.performAction(PadAction.SCREENSHOT, withHaptic = false)
        assertEquals(
            listOf(
                AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS,
                AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS,
                AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN,
                AccessibilityService.GLOBAL_ACTION_POWER_DIALOG,
                AccessibilityService.GLOBAL_ACTION_BACK,
                AccessibilityService.GLOBAL_ACTION_HOME,
                AccessibilityService.GLOBAL_ACTION_RECENTS,
                AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT,
            ),
            host.globalActions,
        )

        // Volume & media keys
        dispatcher.performAction(PadAction.VOLUME_UP, withHaptic = false)
        dispatcher.performAction(PadAction.VOLUME_DOWN, withHaptic = false)
        dispatcher.performAction(PadAction.VOLUME_MUTE, withHaptic = false)
        dispatcher.performAction(PadAction.VOLUME_PANEL, withHaptic = false)
        assertEquals(
            listOf(
                AudioManager.ADJUST_RAISE,
                AudioManager.ADJUST_LOWER,
                AudioManager.ADJUST_TOGGLE_MUTE,
                AudioManager.ADJUST_SAME,
            ),
            platform.volumeDirs,
        )

        dispatcher.performAction(PadAction.MEDIA_PLAY_PAUSE, withHaptic = false)
        dispatcher.performAction(PadAction.MEDIA_PREVIOUS, withHaptic = false)
        dispatcher.performAction(PadAction.MEDIA_NEXT, withHaptic = false)
        assertEquals(
            listOf(
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                KeyEvent.KEYCODE_MEDIA_PREVIOUS,
                KeyEvent.KEYCODE_MEDIA_NEXT,
            ),
            platform.mediaKeys,
        )

        // Rotation, radial, flashlight, minimize, keyboard, settings, and no-op actions
        host.events.clear()
        dispatcher.performAction(PadAction.FLASHLIGHT, withHaptic = false)
        dispatcher.performAction(PadAction.ROTATION_CONTROL, withHaptic = false)
        dispatcher.performAction(PadAction.ROTATE_CLOCKWISE, withHaptic = false)
        dispatcher.performAction(PadAction.ROTATE_PORTRAIT, withHaptic = false)
        dispatcher.performAction(PadAction.ROTATE_LANDSCAPE, withHaptic = false)
        dispatcher.performAction(PadAction.ROTATE_REVERSE_LANDSCAPE, withHaptic = false)
        dispatcher.performAction(PadAction.ROTATE_REVERSE_PORTRAIT, withHaptic = false)
        dispatcher.performAction(PadAction.ROTATE_FULL_SENSOR, withHaptic = false)
        dispatcher.performAction(PadAction.ROTATE_SYSTEM, withHaptic = false)
        dispatcher.performAction(PadAction.MINIMIZE, withHaptic = false)
        dispatcher.performAction(PadAction.QUICK_TOOLS, withHaptic = false)
        dispatcher.performAction(PadAction.MOVE_PANEL, withHaptic = false)
        dispatcher.performAction(PadAction.RESIZE_PANEL, withHaptic = false)
        dispatcher.performAction(PadAction.MOVE_BALL, withHaptic = false)
        dispatcher.performAction(PadAction.NEXT_PAGE, withHaptic = false)
        dispatcher.performAction(PadAction.NONE, withHaptic = false)
        assertEquals(
            listOf(
                "flashlight",
                "radial:ROTATION_CONTROL",
                "rotateCw",
                "rot:PORTRAIT",
                "rot:LANDSCAPE",
                "rot:REVERSE_LANDSCAPE",
                "rot:REVERSE_PORTRAIT",
                "rot:FULL_SENSOR",
                "rot:SYSTEM",
                "minimize",
                "radial:QUICK_TOOLS",
            ),
            host.events,
        )

        // Keyboard & Settings
        platform.simulateNoEditableField = true
        dispatcher.performAction(PadAction.KEYBOARD, withHaptic = false)
        assertEquals(1, platform.focusEditableCalls)
        assertEquals(listOf("no_input_field"), host.toasts)

        host.excludeFromRecents = true
        dispatcher.performAction(PadAction.SETTINGS, withHaptic = false)
        assertEquals(listOf(String::class.java to true), platform.settingsOpens)
    }

    @Test
    fun gestureShortcutArmsRecordingAndProvidesHapticFeedback() {
        val host = FakeActionHost()
        val dispatcher = ServiceActionDispatcher(host, FakeActionPlatform())

        dispatcher.performAction(PadAction.GESTURE_SHORTCUT)

        assertEquals(listOf("gestureShortcut"), host.events)
        assertEquals(1, host.hapticCount)
    }

    @Test
    fun preApi28FallbacksLastAppSchedulingCancellationAndGlobalExceptionSafety() {
        val host = FakeActionHost()
        val platform = FakeActionPlatform(sdkInt = Build.VERSION_CODES.O_MR1)
        val dispatcher = ServiceActionDispatcher(host, platform)

        // Pre-API 28 LOCK_SCREEN & SCREENSHOT emit localized toast instead of global action
        dispatcher.performAction(PadAction.LOCK_SCREEN, withHaptic = false)
        dispatcher.performAction(PadAction.SCREENSHOT, withHaptic = false)
        assertTrue(host.globalActions.isEmpty())
        assertEquals(listOf("lock_screen_needs_p", "screenshot_needs_p"), host.toasts)

        // LAST_APP dispatches immediate RECENTS + schedules second RECENTS after 160ms
        dispatcher.performAction(PadAction.LAST_APP, withHaptic = false)
        assertEquals(listOf(AccessibilityService.GLOBAL_ACTION_RECENTS), host.globalActions)
        assertNotNull(platform.scheduledRunnable)
        assertEquals(160L, platform.scheduledDelayMs)

        // Second LAST_APP replaces pending callback cleanly; cancelPendingActions removes it
        dispatcher.performAction(PadAction.LAST_APP, withHaptic = false)
        assertEquals(1, platform.removedCount)
        dispatcher.cancelPendingActions()
        assertNull(platform.scheduledRunnable)
        assertEquals(2, platform.removedCount)

        // Running scheduled callback fires second RECENTS
        dispatcher.performAction(PadAction.LAST_APP, withHaptic = false)
        platform.scheduledRunnable!!.run()
        assertEquals(4, host.globalActions.size)

        // Host throwing from performGlobalAction is safely swallowed
        host.throwOnGlobalAction = true
        dispatcher.performAction(PadAction.HOME, withHaptic = false)
    }
}
