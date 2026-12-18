package io.github.opentouchpad.e2e

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.opentouchpad.AccessibilityKeepAlive
import io.github.opentouchpad.KeepAliveService
import io.github.opentouchpad.MainActivity
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.Prefs
import io.github.opentouchpad.ScreenRotationLockMode
import io.github.opentouchpad.TouchpadActionReceiver
import io.github.opentouchpad.TouchpadService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * System-integration E2E suite verifying real OS interaction paths:
 * autoHideLandscape, IME keyboard auto-minimize/restore, SYSTEM_ALERT_WINDOW rotation guard,
 * TouchpadActionReceiver live panel toggle, and WRITE_SECURE_SETTINGS accessibility self-heal.
 */
@RunWith(AndroidJUnit4::class)
class SystemIntegrationE2ETest : ServiceE2ETestBase() {

    @Test
    fun autoHideLandscapeHidesOverlaysInLandscapeAndRestoresInPortrait() {
        Prefs(targetContext).autoHideLandscape = true
        val service = enableAccessibilityService()
        val initialSnap = snapshotOnMain(service)
        val landscapeRotation = if (initialSnap.isLandscape) 0 else 1
        val portraitRotation = if (initialSnap.isLandscape) 1 else 0

        ActivityScenario.launch(MainActivity::class.java).use {
            instrumentation.waitForIdleSync()

            setUserRotation(landscapeRotation)
            assertTrue(
                "autoHideLandscape=true should hide full panel & cursor in landscape (state=${snapshotOnMain(service)})",
                waitUntil(timeoutMs = 8_000L, stepMs = 150L) {
                    val s = snapshotOnMain(service)
                    s.isLandscape && s.landscapeAutoHidden && !s.cursorVisible
                },
            )

            setUserRotation(portraitRotation)
            assertTrue(
                "Rotating to portrait should restore full panel & cursor (state=${snapshotOnMain(service)})",
                waitUntil(timeoutMs = 8_000L, stepMs = 150L) {
                    val s = snapshotOnMain(service)
                    !s.isLandscape && !s.landscapeAutoHidden && s.isFullPanelVisible && s.cursorVisible
                },
            )
        }
    }

    @Test
    fun imeAutoMinimizeCollapsesPanelAndRestoresOnHideOrDisableToggle() {
        Prefs(targetContext).minimizeOnKeyboard = true
        val service = enableAccessibilityService()
        assertTrue(waitUntil { snapshotOnMain(service).isFullPanelVisible })

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            instrumentation.waitForIdleSync()
            lateinit var editText: EditText
            scenario.onActivity { activity ->
                val content = activity.findViewById<ViewGroup>(android.R.id.content)
                editText = EditText(activity).apply {
                    isFocusable = true
                    isFocusableInTouchMode = true
                }
                content.addView(
                    editText,
                    FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                )
                editText.requestFocus()
                val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(editText, InputMethodManager.SHOW_FORCED)
            }

            // If this emulator image has an enabled IME that renders a real TYPE_INPUT_METHOD window,
            // verify the organic OS IME path first; then hide IME and verify restore.
            val realImeAppeared = waitUntil(timeoutMs = 2_000L, stepMs = 100L) {
                var visible = false
                instrumentation.runOnMainSync { visible = service.isImeVisibleForTest() }
                visible
            }
            if (realImeAppeared) {
                assertTrue(
                    "Real OS IME window should auto-minimize TouchpadService to floating ball",
                    waitUntil(timeoutMs = 4_000L) {
                        val s = snapshotOnMain(service)
                        s.floatingBallAttached && Prefs(targetContext).minimizedByKeyboard
                    },
                )
                scenario.onActivity { activity ->
                    val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.hideSoftInputFromWindow(editText.windowToken, 0)
                }
                assertTrue(
                    "Hiding real OS IME should restore full panel automatically",
                    waitUntil(timeoutMs = 5_000L) {
                        val s = snapshotOnMain(service)
                        s.isFullPanelVisible && !Prefs(targetContext).minimizedByKeyboard
                    },
                )
            }

            // Deterministic TouchpadService.syncKeyboardMinimize lifecycle check (works identically on
            // headless aosp-atd images without an IME APK as well as full images):
            try {
                // 1. IME visible -> minimizes and marks minimizedByKeyboard
                instrumentation.runOnMainSync {
                    service.imeVisibleOverrideForTest = true
                    service.syncKeyboardMinimize(animate = false)
                }
                assertTrue(
                    "syncKeyboardMinimize(ime=true) should minimize to floating ball",
                    waitUntil(timeoutMs = 4_000L) {
                        val s = snapshotOnMain(service)
                        s.floatingBallAttached && !s.isFullPanelVisible
                    },
                )
                assertTrue(Prefs(targetContext).minimized)
                assertTrue(Prefs(targetContext).minimizedByKeyboard)

                // 2. Turning off minimizeOnKeyboard while keyboard-minimized restores immediately
                Prefs(targetContext).minimizeOnKeyboard = false
                instrumentation.runOnMainSync {
                    service.syncKeyboardMinimize(animate = false)
                }
                assertTrue(
                    "Disabling minimizeOnKeyboard while minimized by keyboard must restore full panel",
                    waitUntil(timeoutMs = 4_000L) {
                        val s = snapshotOnMain(service)
                        s.isFullPanelVisible && !s.floatingBallAttached
                    },
                )
                assertFalse(Prefs(targetContext).minimized)
                assertFalse(Prefs(targetContext).minimizedByKeyboard)

                // 3. Re-enable, minimize via IME, then hide IME -> restores automatically
                Prefs(targetContext).minimizeOnKeyboard = true
                instrumentation.runOnMainSync {
                    service.imeVisibleOverrideForTest = false
                    service.syncKeyboardMinimize(animate = false)
                    service.imeVisibleOverrideForTest = true
                    service.syncKeyboardMinimize(animate = false)
                }
                assertTrue(waitUntil(timeoutMs = 4_000L) { snapshotOnMain(service).floatingBallAttached })
                instrumentation.runOnMainSync {
                    service.imeVisibleOverrideForTest = false
                    service.syncKeyboardMinimize(animate = false)
                }
                assertTrue(
                    "IME hidden should restore full panel cleanly",
                    waitUntil(timeoutMs = 4_000L) {
                        val s = snapshotOnMain(service)
                        s.isFullPanelVisible && s.cursorVisible && !Prefs(targetContext).minimizedByKeyboard
                    },
                )
            } finally {
                service.imeVisibleOverrideForTest = null
            }
        }
    }

    @Test
    fun rotationGuardMountsUpdatesAndRemovesSentinelWindowWithOverlayPermission() {
        val pkg = targetContext.packageName
        val service = enableAccessibilityService()
        assertTrue(waitUntil { snapshotOnMain(service).isFullPanelVisible })

        try {
            // 1. Without SYSTEM_ALERT_WINDOW -> degrades gracefully without attaching guard window
            shell("appops set $pkg SYSTEM_ALERT_WINDOW deny")
            instrumentation.runOnMainSync {
                service.performAction(PadAction.ROTATE_LANDSCAPE, withHaptic = false)
            }
            val deniedSnap = snapshotOnMain(service)
            assertEquals(ScreenRotationLockMode.SYSTEM, deniedSnap.rotationLockMode)
            assertFalse(deniedSnap.rotationGuardAttached)

            // 2. Grant SYSTEM_ALERT_WINDOW -> mounts 0x0 sentinel window for LANDSCAPE, updates to PORTRAIT, clears on SYSTEM
            shell("appops set $pkg SYSTEM_ALERT_WINDOW allow")
            instrumentation.runOnMainSync {
                service.performAction(PadAction.ROTATE_LANDSCAPE, withHaptic = false)
            }
            assertTrue(
                "ROTATE_LANDSCAPE with overlay permission should mount rotation guard window",
                waitUntil(timeoutMs = 4_000L) {
                    val s = snapshotOnMain(service)
                    s.rotationLockMode == ScreenRotationLockMode.LANDSCAPE && s.rotationGuardAttached
                },
            )

            instrumentation.runOnMainSync {
                service.performAction(PadAction.ROTATE_PORTRAIT, withHaptic = false)
            }
            assertTrue(
                "ROTATE_PORTRAIT should update existing guard window",
                waitUntil(timeoutMs = 4_000L) {
                    val s = snapshotOnMain(service)
                    s.rotationLockMode == ScreenRotationLockMode.PORTRAIT && s.rotationGuardAttached
                },
            )

            instrumentation.runOnMainSync {
                service.performAction(PadAction.ROTATE_SYSTEM, withHaptic = false)
            }
            assertTrue(
                "ROTATE_SYSTEM should remove guard window cleanly",
                waitUntil(timeoutMs = 4_000L) {
                    val s = snapshotOnMain(service)
                    s.rotationLockMode == ScreenRotationLockMode.SYSTEM && !s.rotationGuardAttached
                },
            )
        } finally {
            instrumentation.runOnMainSync {
                TouchpadService.instance?.performAction(PadAction.ROTATE_SYSTEM, withHaptic = false)
            }
            shell("appops set $pkg SYSTEM_ALERT_WINDOW default")
        }
    }

    @Test
    fun actionReceiverTogglesLiveServiceAndKeepAliveHealsWithWriteSecureSettings() {
        val pkg = targetContext.packageName
        val service = enableAccessibilityService()
        assertTrue(waitUntil { snapshotOnMain(service).isFullPanelVisible })

        // 1. Live TouchpadActionReceiver ACTION_TOGGLE_PANEL minimizes and expands real service
        val receiver = TouchpadActionReceiver()
        instrumentation.runOnMainSync {
            receiver.onReceive(targetContext, Intent(TouchpadActionReceiver.ACTION_TOGGLE_PANEL))
        }
        assertTrue(
            "ACTION_TOGGLE_PANEL should minimize live TouchpadService to floating ball",
            waitUntil(timeoutMs = 5_000L) { snapshotOnMain(service).floatingBallAttached },
        )
        instrumentation.runOnMainSync {
            receiver.onReceive(targetContext, Intent(TouchpadActionReceiver.ACTION_TOGGLE_PANEL))
        }
        assertTrue(
            "Second ACTION_TOGGLE_PANEL should expand live TouchpadService back to full panel",
            waitUntil(timeoutMs = 5_000L) { snapshotOnMain(service).isFullPanelVisible },
        )

        // 2. Grant WRITE_SECURE_SETTINGS, start KeepAliveService, simulate accessibility drop, and verify healNow restores service
        shell("pm grant $pkg android.permission.WRITE_SECURE_SETTINGS")
        assertTrue(
            "WRITE_SECURE_SETTINGS must be granted via UiAutomation shell",
            AccessibilityKeepAlive.hasWriteSecureSettings(targetContext),
        )

        ActivityScenario.launch(MainActivity::class.java).use {
            instrumentation.waitForIdleSync()
            try {
                Prefs(targetContext).apply {
                    keepAliveNotification = true
                    forceKeepAccessibility = true
                }
                instrumentation.runOnMainSync {
                    KeepAliveService.sync(targetContext)
                }
                SystemClock.sleep(300L)

                // 1. Deleted (null) setting is treated as UNKNOWN -> healNow must safely refuse without writing
                shell("settings put secure accessibility_enabled 0")
                shell("settings delete secure enabled_accessibility_services")
                assertTrue(
                    "Service should disconnect when accessibility settings are cleared",
                    waitUntil(timeoutMs = 10_000L) { TouchpadService.instance == null },
                )
                var refusedNull = false
                instrumentation.runOnMainSync {
                    refusedNull = !AccessibilityKeepAlive.healNow(targetContext, bypassCircuitBreaker = true)
                }
                assertTrue("healNow must refuse when enabled_accessibility_services reads null (UNKNOWN)", refusedNull)

                // 2. Empty-string disabled state (standard Android disable) -> healNow restores & reconnects service
                shell("settings put secure enabled_accessibility_services \"\"")
                shell("settings put secure accessibility_enabled 0")
                instrumentation.runOnMainSync {
                    AccessibilityKeepAlive.healNow(targetContext, bypassCircuitBreaker = true)
                }
                assertTrue(
                    "AccessibilityKeepAlive.healNow with WRITE_SECURE_SETTINGS must restore and reconnect TouchpadService",
                    waitUntil(timeoutMs = 15_000L) {
                        val svc = TouchpadService.instance ?: return@waitUntil false
                        snapshotOnMain(svc).panelAttached
                    },
                )
            } finally {
                Prefs(targetContext).apply {
                    forceKeepAccessibility = false
                    keepAliveNotification = false
                }
                instrumentation.runOnMainSync {
                    KeepAliveService.sync(targetContext)
                }
                shell("pm revoke $pkg android.permission.WRITE_SECURE_SETTINGS")
            }
        }
    }

    @Test
    fun keepAliveWatchdogTaskRemovedActionReceiverReconnectAndSettingsControllerWorkEndToEnd() {
        val pkg = targetContext.packageName
        val receiver = TouchpadActionReceiver()

        // 1. ACTION_RECONNECT_ACCESSIBILITY without WRITE_SECURE_SETTINGS -> OPEN_SETTINGS branch (safe no-crash)
        instrumentation.runOnMainSync {
            receiver.onReceive(targetContext, Intent(TouchpadActionReceiver.ACTION_RECONNECT_ACCESSIBILITY))
        }
        instrumentation.waitForIdleSync()

        // 2. Grant WRITE_SECURE_SETTINGS and POST_NOTIFICATIONS (on API 33+)
        shell("pm grant $pkg android.permission.WRITE_SECURE_SETTINGS")
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            runCatching { shell("pm grant $pkg android.permission.POST_NOTIFICATIONS") }
        }

        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                instrumentation.waitForIdleSync()

                // 3. Exercise KeepAliveSettingsController with WRITE_SECURE_SETTINGS granted + dialog action buttons
                scenario.onActivity { activity ->
                    val ka = activity.keepAliveControllerForTest()
                    ka.checkAndEnableKeepAliveNotification(true) {}
                    ka.handleForceKeepAliveToggle(true)
                    ka.buildKeepAliveSummary()
                    ka.showWriteSecureSettingsDialog(isDark = false)
                }
                assertTrue(
                    "KeepAliveService should promote cleanly when forceKeepAccessibility enabled",
                    waitUntil(timeoutMs = 5_000L) { KeepAliveService.isRunningForTest },
                )
                assertTrue(
                    "WRITE_SECURE_SETTINGS dialog should appear",
                    waitUntil(timeoutMs = 3_000L) {
                        var shown = false
                        scenario.onActivity { shown = it.activeDialogForTest?.isShowing == true }
                        shown
                    },
                )
                scenario.onActivity { activity ->
                    val dlg = requireNotNull(activity.activeDialogForTest)
                    val decor = requireNotNull(dlg.window?.decorView)
                    fun findTextView(v: android.view.View, label: String): android.widget.TextView? {
                        if (v is android.widget.TextView && v.text?.toString() == label) return v
                        if (v is android.view.ViewGroup) {
                            for (i in 0 until v.childCount) findTextView(v.getChildAt(i), label)?.let { return it }
                        }
                        return null
                    }
                    findTextView(decor, activity.getString(io.github.opentouchpad.R.string.secure_settings_btn_copy_adb))?.performClick()
                    findTextView(decor, activity.getString(io.github.opentouchpad.R.string.secure_settings_btn_root_grant))?.performClick()
                    findTextView(decor, activity.getString(io.github.opentouchpad.R.string.secure_settings_btn_test_reconnect))?.performClick()
                }
                SystemClock.sleep(800L)
                scenario.onActivity { it.activeDialogForTest?.dismiss() }

                // Exercise onTaskRemoved on the live KeepAliveService instance
                instrumentation.runOnMainSync {
                    KeepAliveService.instanceForTest()?.onTaskRemoved(null)
                }

                // 4. Empty disabled accessibility settings -> exercise triggerManualAccessibilityRepair RECONNECT branch
                //    plus startAndCheckWatchdog add-only pending recovery fallback & ACTION_RECONNECT_ACCESSIBILITY
                shell("settings put secure enabled_accessibility_services \"\"")
                shell("settings put secure accessibility_enabled 0")
                assertTrue(waitUntil(timeoutMs = 8_000L) { TouchpadService.instance == null })

                // Exercise startAndCheckWatchdog when both toggles are OFF but a persisted self-remove intent exists
                Prefs(targetContext).apply {
                    keepAliveNotification = false
                    forceKeepAccessibility = false
                    commitPendingZombieRebindRecoveryMs(System.currentTimeMillis())
                }
                instrumentation.runOnMainSync {
                    KeepAliveService.startAndCheckWatchdog(targetContext)
                }
                assertTrue(
                    "Pending self-remove add-only recovery should restore TouchpadService",
                    waitUntil(timeoutMs = 15_000L) {
                        val svc = TouchpadService.instance ?: return@waitUntil false
                        snapshotOnMain(svc).panelAttached
                    },
                )

                // Disable again, then restore via KeepAliveSettingsController.triggerManualAccessibilityRepair (RECONNECT path)
                shell("settings put secure enabled_accessibility_services \"\"")
                shell("settings put secure accessibility_enabled 0")
                assertTrue(waitUntil(timeoutMs = 8_000L) { TouchpadService.instance == null })

                Prefs(targetContext).apply {
                    keepAliveNotification = true
                    forceKeepAccessibility = true
                    commitPendingZombieRebindRecoveryMs(System.currentTimeMillis())
                }
                scenario.onActivity { activity ->
                    activity.keepAliveControllerForTest().triggerManualAccessibilityRepair()
                }
                instrumentation.runOnMainSync {
                    KeepAliveService.startAndCheckWatchdog(targetContext)
                    receiver.onReceive(targetContext, Intent(TouchpadActionReceiver.ACTION_RECONNECT_ACCESSIBILITY))
                }
                assertTrue(
                    "ACTION_RECONNECT_ACCESSIBILITY with WRITE_SECURE_SETTINGS must restore TouchpadService",
                    waitUntil(timeoutMs = 15_000L) {
                        val svc = TouchpadService.instance ?: return@waitUntil false
                        snapshotOnMain(svc).panelAttached
                    },
                )

                // 5. While connected: ACTION_RECONNECT_ACCESSIBILITY and triggerManualAccessibilityRepair hit CONNECTED branch
                instrumentation.runOnMainSync {
                    receiver.onReceive(targetContext, Intent(TouchpadActionReceiver.ACTION_RECONNECT_ACCESSIBILITY))
                }
                scenario.onActivity { activity ->
                    val ka = activity.keepAliveControllerForTest()
                    ka.triggerManualAccessibilityRepair()
                    ka.handleForceKeepAliveToggle(false)
                    ka.checkAndEnableKeepAliveNotification(false) {}
                    ka.requestIgnoreBatteryOptimization()
                    ka.openAppDetailsSettings()
                }
                assertTrue(waitUntil(timeoutMs = 5_000L) { !KeepAliveService.isRunningForTest })
            }
        } finally {
            Prefs(targetContext).apply {
                forceKeepAccessibility = false
                keepAliveNotification = false
            }
            AccessibilityKeepAlive.clearPersistedSelfRemoveIntent(targetContext)
            instrumentation.runOnMainSync { KeepAliveService.sync(targetContext) }
            shell("pm revoke $pkg android.permission.WRITE_SECURE_SETTINGS")
        }
    }
}
