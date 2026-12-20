package io.github.opentouchpad.e2e

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.gesture.Gesture
import android.gesture.GestureLibraries
import android.gesture.GesturePoint
import android.gesture.GestureStroke
import android.os.Build
import android.os.SystemClock
import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.opentouchpad.GestureShortcuts
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.Prefs
import io.github.opentouchpad.ServiceRecovery
import io.github.opentouchpad.ServiceRecoveryReceiver
import io.github.opentouchpad.TouchpadService
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AssistanceServiceE2ETest : ServiceE2ETestBase() {
    @Test
    fun recordedShortcutRunsThroughPanelButtonAndSurvivesCacheOnlyMatching() {
        val file = File(targetContext.filesDir, "assist-gestures")
        val original = file.takeIf { it.exists() }?.readBytes()
        try {
            val points = listOf(20f to 20f, 200f to 20f, 200f to 200f)
            val gesture = Gesture().apply {
                addStroke(GestureStroke(ArrayList(points.mapIndexed { i, point -> GesturePoint(point.first, point.second, i * 30L) })))
            }
            val library = GestureLibraries.fromFile(file)
            library.addGesture("service-shortcut", gesture)
            assertTrue(library.save())
            GestureShortcuts::class.java.getDeclaredMethod("refresh", Context::class.java)
                .apply { isAccessible = true }.invoke(GestureShortcuts, targetContext)
            val prefs = Prefs(targetContext).apply {
                setFeatureEnabled("gestures", true)
                gestureTwoFingerEntryEnabled = false
                setGestureAction("service-shortcut", "minimize")
            }
            val service = enableAccessibilityService()
            assertTrue(waitUntil { snapshotOnMain(service).isFullPanelVisible })
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                val pad = requireNotNull(service.padAreaForTest())
                service.performAction(PadAction.GESTURE_SHORTCUT)
                val start = SystemClock.uptimeMillis()
                val samples = points + points.last()
                for ((i, point) in samples.withIndex()) {
                    val action = when (i) {
                        0 -> MotionEvent.ACTION_DOWN
                        samples.lastIndex -> MotionEvent.ACTION_UP
                        else -> MotionEvent.ACTION_MOVE
                    }
                    MotionEvent.obtain(start, start + i * 30L, action, point.first, point.second, 0).also { event ->
                        pad.dispatchTouchEvent(event)
                        event.recycle()
                    }
                }
            }
            assertTrue("Matching the cached shape should execute Minimize", waitUntil { prefs.minimized })
            assertFalse(snapshotOnMain(service).isFullPanelVisible)
        } finally {
            if (original == null) file.delete() else file.writeBytes(original)
            GestureShortcuts::class.java.getDeclaredMethod("refresh", Context::class.java)
                .apply { isAccessible = true }.invoke(GestureShortcuts, targetContext)
        }
    }

    @Test
    fun disconnectedEnabledServiceGetsReminderAndExplicitDisableDoesNot() {
        val prefs = Prefs(targetContext)
        val manager = targetContext.getSystemService(NotificationManager::class.java)
        val hadPermission = Build.VERSION.SDK_INT < 33 ||
            targetContext.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        try {
            if (Build.VERSION.SDK_INT >= 33) shell("pm grant ${targetContext.packageName} android.permission.POST_NOTIFICATIONS")
            prefs.setFeatureEnabled("recovery", true)
            shell("settings put secure enabled_accessibility_services $serviceComponent")
            shell("settings put secure accessibility_enabled 0")
            assertNull(TouchpadService.instance)
            instrumentation.runOnMainSync { ServiceRecovery.remindIfDisconnected(targetContext) }
            assertTrue(waitUntil { manager.activeNotifications.any { it.id == 2003 } })
            instrumentation.runOnMainSync { ServiceRecovery.connected(targetContext) }
            assertTrue(waitUntil { manager.activeNotifications.none { it.id == 2003 } })
            shell("settings delete secure enabled_accessibility_services")
            instrumentation.runOnMainSync {
                ServiceRecoveryReceiver().onReceive(targetContext, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
            }
            assertTrue(manager.activeNotifications.none { it.id == 2003 })
        } finally {
            manager.cancel(2003)
            if (Build.VERSION.SDK_INT >= 33 && !hadPermission) shell("pm revoke ${targetContext.packageName} android.permission.POST_NOTIFICATIONS")
        }
    }
}
