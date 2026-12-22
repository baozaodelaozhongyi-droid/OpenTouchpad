package io.github.opentouchpad.e2e

import android.accessibilityservice.AccessibilityServiceInfo
import android.animation.ValueAnimator
import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.opentouchpad.CustomBackgroundManager
import io.github.opentouchpad.MainActivity
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.Prefs
import io.github.opentouchpad.ThemeMode
import io.github.opentouchpad.TouchpadService
import io.github.opentouchpad.TouchpadSurfaceView
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Emulator-stable performance and power proxy E2E suite running against the real AccessibilityService:
 * 1. Dynamic AccessibilityServiceInfo event/flag convergence & zero-cameraserver torch standby;
 * 2. Real OS Battery Saver & API 29+ ThermalManagerService override propagation (+ API 35 LTPO votes);
 * 3. Idle zero-redraw, near-zero CPU, zero WakeLock, zero pending Alarm, and zero JobScheduler audit;
 * 4. Overlay FLAG_HARDWARE_ACCELERATED audit, wallpaper/TouchRing memory reclamation, and churn leak guard;
 * 5. High-frequency touch stream VSync layout batching and API 33+ pinhole IPC throttling.
 */
@RunWith(AndroidJUnit4::class)
class PowerAndPerformanceProxyE2ETest : ServiceE2ETestBase() {

    private data class A11ySubscription(val eventTypes: Int, val flags: Int) {
        val subscribesWindows: Boolean
            get() = (eventTypes and AccessibilityEvent.TYPE_WINDOWS_CHANGED) != 0 &&
                (flags and AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS) != 0

        val fullyUnsubscribed: Boolean
            get() = eventTypes == 0 &&
                (flags and AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS) == 0
    }

    private fun readSubscription(service: TouchpadService): A11ySubscription {
        val ref = AtomicReference<A11ySubscription>()
        instrumentation.runOnMainSync {
            val info = service.serviceInfo
            ref.set(A11ySubscription(info?.eventTypes ?: -1, info?.flags ?: 0))
        }
        return requireNotNull(ref.get())
    }

    private data class DumpedOverlayWindow(
        val type: String,
        val hardwareAccelerated: Boolean,
        val zeroSized: Boolean,
        val header: String,
    )

    private fun parseOwnOverlayWindows(windowDump: String, pkg: String): List<DumpedOverlayWindow> {
        val result = mutableListOf<DumpedOverlayWindow>()
        val blocks = mutableListOf<List<String>>()
        var current = mutableListOf<String>()
        for (line in windowDump.lineSequence()) {
            if (line.trimStart().startsWith("Window #")) {
                if (current.isNotEmpty()) blocks += current
                current = mutableListOf(line)
            } else if (current.isNotEmpty()) {
                current += line
            }
        }
        if (current.isNotEmpty()) blocks += current

        val hexFlagsRegex = Regex("""fl=(?:#|0x)([0-9a-fA-F]+)""")
        for (block in blocks) {
            val joined = block.joinToString("\n")
            if (!joined.contains(pkg)) continue
            val type = when {
                joined.contains("ty=APPLICATION_OVERLAY") || joined.contains("ty=2038") -> "APPLICATION_OVERLAY"
                joined.contains("ty=ACCESSIBILITY_OVERLAY") || joined.contains("ty=2032") -> "ACCESSIBILITY_OVERLAY"
                joined.contains("type=2038") -> "APPLICATION_OVERLAY"
                joined.contains("type=2032") -> "ACCESSIBILITY_OVERLAY"
                else -> continue
            }
            val hasSymbolic = joined.contains("HARDWARE_ACCELERATED")
            val hasHexBit = hexFlagsRegex.find(joined)?.groupValues?.get(1)?.toLongOrNull(16)
                ?.let { (it and WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED.toLong()) != 0L }
                ?: false
            val zeroSized = joined.contains("(0x0)") || joined.contains("Requested w=0 h=0")
            result += DumpedOverlayWindow(type, hasSymbolic || hasHexBit, zeroSized, block.first().trim())
        }
        return result
    }

    private fun extractActiveWakeLockMatches(powerDump: String, pkg: String, uid: Int): List<String> {
        val matches = mutableListOf<String>()
        var inWakeLocks = false
        for (line in powerDump.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("Wake Locks:")) {
                inWakeLocks = true
                continue
            }
            if (!inWakeLocks) continue
            if (trimmed.isEmpty() || !line.startsWith("  ")) {
                inWakeLocks = false
                continue
            }
            if (line.contains(pkg) || line.contains("uid=$uid ") || line.contains("uid=$uid)")) {
                matches += trimmed
            }
        }
        return matches
    }

    private fun extractPendingAlarmMatches(alarmDump: String, pkg: String): List<String> {
        val matches = mutableListOf<String>()
        for (line in alarmDump.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("Broadcast ref count:") ||
                trimmed.startsWith("Past Alarms:") ||
                trimmed.startsWith("Alarm Stats:") ||
                trimmed.startsWith("Recent Wakeups") ||
                trimmed.startsWith("App Standby")
            ) {
                break
            }
            if (trimmed.contains(pkg) && (
                    trimmed.contains("Alarm{") ||
                        trimmed.contains("PendingIntent{") ||
                        trimmed.contains("ELAPSED") ||
                        trimmed.contains("RTC")
                    )
            ) {
                matches += trimmed
            }
        }
        return matches
    }

    private fun extractScheduledJobMatches(jobDump: String, pkg: String): List<String> {
        val matches = mutableListOf<String>()
        for (line in jobDump.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("Job history:") ||
                trimmed.startsWith("Recent ") ||
                trimmed.startsWith("Historical ")
            ) {
                break
            }
            if (trimmed.contains(pkg) && (trimmed.contains("JOB #") || trimmed.contains("JobInfo"))) {
                matches += trimmed
            }
        }
        return matches
    }

    @Test
    fun accessibilityEventSubscriptionAndTorchMonitoringConvergeAcrossPowerStates() {
        Prefs(targetContext).minimizeOnKeyboard = true
        val service = enableAccessibilityService()
        assertTrue(waitForPadReady(service))

        // 1. Default active full panel with minimizeOnKeyboard=true subscribes to TYPE_WINDOWS_CHANGED,
        //    while unbound flashlight keeps zero cameraserver TorchCallback registrations.
        assertTrue(
            "Full panel with minimizeOnKeyboard=true should subscribe to window events (got=${readSubscription(service)})",
            waitUntil { readSubscription(service).subscribesWindows },
        )
        instrumentation.runOnMainSync {
            assertFalse("Unbound flashlight must not register TorchCallback", service.isTorchCallbackRegisteredForTest)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                assertTrue("Screen-on service must register API 29+ thermal listener", service.isThermalListenerRegisteredForTest)
            }
        }

        // 2. Disabling minimizeOnKeyboard clears eventTypes and FLAG_RETRIEVE_INTERACTIVE_WINDOWS.
        Prefs(targetContext).minimizeOnKeyboard = false
        assertTrue(
            "Disabling minimizeOnKeyboard must clear accessibility window subscription (got=${readSubscription(service)})",
            waitUntil { readSubscription(service).fullyUnsubscribed },
        )

        // 3. Re-enabling restores subscription.
        Prefs(targetContext).minimizeOnKeyboard = true
        assertTrue(
            "Re-enabling minimizeOnKeyboard must restore subscription (got=${readSubscription(service)})",
            waitUntil { readSubscription(service).subscribesWindows },
        )

        // 4. Manual minimize to floating ball clears window event subscription.
        instrumentation.runOnMainSync { service.toggleMinimize() }
        assertTrue(waitUntil { snapshotOnMain(service).floatingBallAttached })
        assertTrue(
            "Manual floating-ball minimize must clear accessibility window subscription (got=${readSubscription(service)})",
            waitUntil { readSubscription(service).fullyUnsubscribed },
        )

        // Expand back -> restores subscription.
        instrumentation.runOnMainSync { service.toggleMinimize() }
        assertTrue(waitUntil { snapshotOnMain(service).isFullPanelVisible })
        assertTrue(waitUntil { readSubscription(service).subscribesWindows })
        // Let the panel enter transition finish before testing keyboard-triggered minimize.
        SystemClock.sleep(350L)

        // 5. Keyboard-triggered minimize MUST keep subscription active so IME hide can auto-restore.
        try {
            instrumentation.runOnMainSync {
                service.imeVisibleOverrideForTest = false
                service.syncKeyboardMinimize(animate = false)
                service.imeVisibleOverrideForTest = true
                service.syncKeyboardMinimize(animate = false)
            }
            assertTrue(
                "Keyboard-triggered minimize should attach floating ball and mark minimizedByKeyboard " +
                    "(snap=${snapshotOnMain(service)}, minimizedByKeyboard=${Prefs(targetContext).minimizedByKeyboard})",
                waitUntil(timeoutMs = 5_000L) {
                    snapshotOnMain(service).floatingBallAttached && Prefs(targetContext).minimizedByKeyboard
                },
            )
            assertTrue(
                "Keyboard-triggered minimize must retain window subscription to detect IME dismiss",
                readSubscription(service).subscribesWindows,
            )
            instrumentation.runOnMainSync {
                service.imeVisibleOverrideForTest = false
                service.syncKeyboardMinimize(animate = false)
            }
            assertTrue(waitUntil { snapshotOnMain(service).isFullPanelVisible })
        } finally {
            service.imeVisibleOverrideForTest = null
        }

        // 6. Screen OFF clears window event subscription, torch listener, and API 29+ thermal listener.
        instrumentation.runOnMainSync { service.simulateScreenPowerForTest(screenOff = true) }
        assertTrue(
            "Screen-off must clear accessibility window subscription (got=${readSubscription(service)})",
            waitUntil { readSubscription(service).fullyUnsubscribed },
        )
        instrumentation.runOnMainSync {
            assertFalse("Screen-off must unregister torch callback", service.isTorchCallbackRegisteredForTest)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                assertFalse("Screen-off must unregister thermal status listener", service.isThermalListenerRegisteredForTest)
            }
        }

        // Screen ON restores both window subscription and thermal listener.
        instrumentation.runOnMainSync { service.simulateScreenPowerForTest(screenOff = false) }
        assertTrue(waitUntil { readSubscription(service).subscribesWindows })
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            instrumentation.runOnMainSync {
                assertTrue("Screen-on must re-register thermal listener", service.isThermalListenerRegisteredForTest)
            }
        }

        // 7. Landscape auto-hide clears window subscription and restores it in portrait.
        Prefs(targetContext).autoHideLandscape = true
        val initialSnap = snapshotOnMain(service)
        val landscapeRotation = if (initialSnap.isLandscape) 0 else 1
        val portraitRotation = if (initialSnap.isLandscape) 1 else 0
        ActivityScenario.launch(MainActivity::class.java).use {
            instrumentation.waitForIdleSync()
            setUserRotation(landscapeRotation)
            assertTrue(
                "Landscape auto-hide should engage",
                waitUntil(timeoutMs = 8_000L, stepMs = 150L) { snapshotOnMain(service).landscapeAutoHidden },
            )
            assertTrue(
                "Landscape auto-hide must clear accessibility window subscription (got=${readSubscription(service)})",
                waitUntil { readSubscription(service).fullyUnsubscribed },
            )
            setUserRotation(portraitRotation)
            assertTrue(
                "Portrait return should restore full panel and window subscription",
                waitUntil(timeoutMs = 8_000L, stepMs = 150L) {
                    val s = snapshotOnMain(service)
                    !s.landscapeAutoHidden && s.isFullPanelVisible && readSubscription(service).subscribesWindows
                },
            )
        }
    }

    @Test
    fun powerSaverAndThermalOverridesPropagateConservePowerAndFrameRateVotes() {
        val pm = targetContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        val service = enableAccessibilityService()
        assertTrue(waitForPadReady(service))

        fun readConserveTuple(): Triple<Boolean, Boolean, Boolean> {
            val ref = AtomicReference<Triple<Boolean, Boolean, Boolean>>()
            instrumentation.runOnMainSync {
                val pad = service.padAreaForTest() as? TouchpadSurfaceView
                val cursor = service.cursorViewForTest()
                ref.set(
                    Triple(
                        service.isConservePowerForTest,
                        pad?.conservePower == true,
                        cursor?.conservePower == true,
                    ),
                )
            }
            return requireNotNull(ref.get())
        }

        try {
            // Ensure clean baseline before enabling OS overrides.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching { shell("cmd thermalservice reset") }
                runCatching { shell("cmd power set-mode 0") }
            }
            runCatching { shell("settings put global low_power 0") }
            runCatching { shell("dumpsys battery reset") }

            assertTrue(
                "Baseline should start in NORMAL power mode (state=${readConserveTuple()})",
                waitUntil(timeoutMs = 5_000L) { readConserveTuple() == Triple(false, false, false) },
            )

            // 1. Real OS Battery Saver -> ACTION_POWER_SAVE_MODE_CHANGED -> conservePower=true everywhere.
            shell("dumpsys battery unplug")
            shell("dumpsys battery set level 50")
            shell("settings put global low_power 1")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                shell("cmd power set-mode 1")
            }
            assertTrue(
                "OS PowerManager should enter power save mode and propagate conservePower=true " +
                    "(isPowerSave=${pm.isPowerSaveMode}, tuple=${readConserveTuple()})",
                waitUntil(timeoutMs = 6_000L) {
                    pm.isPowerSaveMode && readConserveTuple() == Triple(true, true, true)
                },
            )

            // Disable Battery Saver -> restores NORMAL mode.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                shell("cmd power set-mode 0")
            }
            shell("settings put global low_power 0")
            shell("dumpsys battery reset")
            assertTrue(
                "Disabling power save mode must restore NORMAL mode " +
                    "(isPowerSave=${pm.isPowerSaveMode}, tuple=${readConserveTuple()})",
                waitUntil(timeoutMs = 6_000L) {
                    !pm.isPowerSaveMode && readConserveTuple() == Triple(false, false, false)
                },
            )

            // 2. API 29+ ThermalManagerService override -> THERMAL_STATUS_MODERATE -> conservePower=true.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                shell("cmd thermalservice override-status 2")
                assertTrue(
                    "THERMAL_STATUS_MODERATE override must propagate conservePower=true " +
                        "(thermal=${pm.currentThermalStatus}, tuple=${readConserveTuple()})",
                    waitUntil(timeoutMs = 6_000L) {
                        pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE &&
                            readConserveTuple() == Triple(true, true, true)
                    },
                )

                val snap = snapshotOnMain(service)
                if (ValueAnimator.areAnimatorsEnabled()) {
                    instrumentation.runOnMainSync {
                        service.showTouchRingForTest(snap.cursorX, snap.cursorY, 0L)
                        val ring = requireNotNull(service.touchRingViewForTest())
                        assertTrue("Newly shown TouchRingView must inherit conservePower=true", ring.conservePower)
                    }
                }

                // API 35+ LTPO frame-rate voting under thermal conservation.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                    instrumentation.runOnMainSync {
                        val pad = requireNotNull(service.padAreaForTest() as? TouchpadSurfaceView)
                        pad.setTilt(0f, 0f, 0f)
                        assertEquals(
                            View.REQUESTED_FRAME_RATE_CATEGORY_NO_PREFERENCE,
                            pad.requestedFrameRate,
                            0f,
                        )
                        pad.setTilt(0.45f, 0.35f, 0.8f)
                        assertEquals(
                            View.REQUESTED_FRAME_RATE_CATEGORY_NORMAL,
                            pad.requestedFrameRate,
                            0f,
                        )
                        pad.setTilt(0f, 0f, 0f)
                        assertEquals(
                            View.REQUESTED_FRAME_RATE_CATEGORY_NO_PREFERENCE,
                            pad.requestedFrameRate,
                            0f,
                        )
                    }
                }

                shell("cmd thermalservice reset")
                assertTrue(
                    "Resetting thermal override must restore NORMAL mode " +
                        "(thermal=${pm.currentThermalStatus}, tuple=${readConserveTuple()})",
                    waitUntil(timeoutMs = 6_000L) {
                        readConserveTuple() == Triple(false, false, false)
                    },
                )
            }
        } finally {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching { shell("cmd thermalservice reset") }
                runCatching { shell("cmd power set-mode 0") }
            }
            runCatching { shell("settings put global low_power 0") }
            runCatching { shell("dumpsys battery reset") }
        }
    }

    @Test
    fun idleStatesProduceZeroRedrawsNearZeroCpuAndZeroWakeLocksOrAlarms() {
        val service = enableAccessibilityService()
        assertTrue(waitForPadReady(service))

        // Warm up once and let initial overlays/animations settle completely.
        val initSnap = snapshotOnMain(service)
        instrumentation.runOnMainSync {
            service.moveCursorForTest(initSnap.screenW * 0.4f, initSnap.screenH * 0.3f)
        }
        assertTrue(
            "Overlays should settle to idle with zero scheduled frame loops",
            waitUntil(timeoutMs = 4_000L) {
                var settled = false
                instrumentation.runOnMainSync {
                    val pad = service.padAreaForTest() as? TouchpadSurfaceView
                    val cursor = service.cursorViewForTest()
                    settled = pad != null && cursor != null &&
                        !cursor.isFrameLoopActiveForTest &&
                        !pad.isTrailingGlassScheduledForTest &&
                        !service.isLayoutFlushScheduledForTest
                }
                settled
            },
        )
        SystemClock.sleep(500L)

        // Phase A: Full Panel Idle (2.5 s) -> strictly 0 redraws and minimal process CPU.
        val padDrawsBefore = AtomicInteger()
        val cursorDrawsBefore = AtomicInteger()
        instrumentation.runOnMainSync {
            padDrawsBefore.set((service.padAreaForTest() as TouchpadSurfaceView).drawCountForTest)
            cursorDrawsBefore.set(requireNotNull(service.cursorViewForTest()).drawCountForTest)
        }
        val fullCpuBefore = Process.getElapsedCpuTime()
        SystemClock.sleep(2_500L)
        val fullCpuDelta = Process.getElapsedCpuTime() - fullCpuBefore
        val padDrawsAfter = AtomicInteger()
        val cursorDrawsAfter = AtomicInteger()
        instrumentation.runOnMainSync {
            val pad = service.padAreaForTest() as TouchpadSurfaceView
            val cursor = requireNotNull(service.cursorViewForTest())
            padDrawsAfter.set(pad.drawCountForTest)
            cursorDrawsAfter.set(cursor.drawCountForTest)
            assertFalse("Cursor frame loop must stay stopped while idle", cursor.isFrameLoopActiveForTest)
            assertFalse("Layout batcher must have no scheduled flush while idle", service.isLayoutFlushScheduledForTest)
        }
        assertEquals(
            "TouchpadSurfaceView must perform 0 redraws during 2.5s idle window",
            0,
            padDrawsAfter.get() - padDrawsBefore.get(),
        )
        assertEquals(
            "CursorArrowView must perform 0 redraws during 2.5s idle window",
            0,
            cursorDrawsAfter.get() - cursorDrawsBefore.get(),
        )
        assertTrue(
            "Full-panel idle CPU delta over 2.5s exceeded budget: ${fullCpuDelta}ms (limit=250ms)",
            fullCpuDelta <= 250L,
        )

        // Phase B: Floating Ball Idle (2.0 s).
        instrumentation.runOnMainSync { service.toggleMinimize() }
        assertTrue(waitUntil { snapshotOnMain(service).floatingBallAttached })
        SystemClock.sleep(700L)
        val ballCpuBefore = Process.getElapsedCpuTime()
        SystemClock.sleep(2_000L)
        val ballCpuDelta = Process.getElapsedCpuTime() - ballCpuBefore
        instrumentation.runOnMainSync {
            assertFalse("Floating ball idle must not leave layout flush scheduled", service.isLayoutFlushScheduledForTest)
        }
        assertTrue(
            "Floating-ball idle CPU delta over 2.0s exceeded budget: ${ballCpuDelta}ms (limit=200ms)",
            ballCpuDelta <= 200L,
        )

        // Phase C: Screen-Off Idle (2.0 s).
        instrumentation.runOnMainSync { service.simulateScreenPowerForTest(screenOff = true) }
        SystemClock.sleep(400L)
        val offCpuBefore = Process.getElapsedCpuTime()
        SystemClock.sleep(2_000L)
        val offCpuDelta = Process.getElapsedCpuTime() - offCpuBefore
        instrumentation.runOnMainSync {
            assertFalse("Screen-off idle must not leave layout flush scheduled", service.isLayoutFlushScheduledForTest)
            assertNull("Screen-off must remove idle TouchRing overlay", service.touchRingViewForTest())
        }
        assertTrue(
            "Screen-off idle CPU delta over 2.0s exceeded budget: ${offCpuDelta}ms (limit=200ms)",
            offCpuDelta <= 200L,
        )
        instrumentation.runOnMainSync { service.simulateScreenPowerForTest(screenOff = false) }

        // Phase D: OS-level WakeLock / Alarm / JobScheduler hygiene audit.
        val pkg = targetContext.packageName
        val wakeLocks = extractActiveWakeLockMatches(shell("dumpsys power"), pkg, Process.myUid())
        assertTrue("Expected 0 active WakeLocks for $pkg, found: $wakeLocks", wakeLocks.isEmpty())

        val alarms = extractPendingAlarmMatches(shell("dumpsys alarm"), pkg)
        assertTrue("Expected 0 pending alarms for $pkg, found: $alarms", alarms.isEmpty())

        val jobs = extractScheduledJobMatches(shell("dumpsys jobscheduler"), pkg)
        assertTrue("Expected 0 scheduled jobs for $pkg, found: $jobs", jobs.isEmpty())
    }

    @Test
    fun overlayWindowFlagsMemoryRecoveryAndTouchRingIdleReclaimHoldUnderChurn() {
        val pkg = targetContext.packageName
        val srcJpg = File(targetContext.cacheDir, "e2e_perf_bg.jpg")
        val service = enableAccessibilityService()
        assertTrue(waitForPadReady(service))

        try {
            // 1. Live WindowManager hardware-acceleration audit:
            //    all visible ACCESSIBILITY_OVERLAY windows MUST enable FLAG_HARDWARE_ACCELERATED,
            //    while the 0x0 APPLICATION_OVERLAY rotation guard MUST omit it.
            shell("appops set $pkg SYSTEM_ALERT_WINDOW allow")
            instrumentation.runOnMainSync {
                val panelLp = service.panelViewForTest()?.layoutParams as? WindowManager.LayoutParams
                val cursorLp = service.cursorViewForTest()?.layoutParams as? WindowManager.LayoutParams
                assertNotNull(panelLp)
                assertNotNull(cursorLp)
                assertTrue(
                    "Panel WindowManager.LayoutParams must enable FLAG_HARDWARE_ACCELERATED",
                    (panelLp!!.flags and WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED) != 0,
                )
                assertTrue(
                    "Cursor WindowManager.LayoutParams must enable FLAG_HARDWARE_ACCELERATED",
                    (cursorLp!!.flags and WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED) != 0,
                )
                service.performAction(PadAction.ROTATE_LANDSCAPE, withHaptic = false)
            }
            assertTrue(waitUntil(timeoutMs = 4_000L) { snapshotOnMain(service).rotationGuardAttached })

            val rawWindowDump = shell("dumpsys window windows")
            val dumpedWindows = parseOwnOverlayWindows(rawWindowDump, pkg)
            val a11yWindows = dumpedWindows.filter { it.type == "ACCESSIBILITY_OVERLAY" }
            val appOverlayWindows = dumpedWindows.filter { it.type == "APPLICATION_OVERLAY" }
            val dumpPreview = rawWindowDump.lineSequence()
                .filter { it.contains(pkg) || it.contains("ty=") || it.contains("mAttrs=") }
                .take(25)
                .joinToString("\n")
            assertTrue(
                "Expected >= 2 ACCESSIBILITY_OVERLAY windows in dumpsys, found $a11yWindows\n$dumpPreview",
                a11yWindows.size >= 2,
            )
            assertTrue(
                "Every ACCESSIBILITY_OVERLAY window must have FLAG_HARDWARE_ACCELERATED: $a11yWindows",
                a11yWindows.all { it.hardwareAccelerated },
            )
            assertTrue(
                "Expected 0x0 rotation guard APPLICATION_OVERLAY window in dumpsys, found $appOverlayWindows\n$dumpPreview",
                appOverlayWindows.isNotEmpty(),
            )
            assertTrue(
                "Rotation guard APPLICATION_OVERLAY must stay 0x0 so it allocates zero visible surface area: $appOverlayWindows",
                appOverlayWindows.all { it.zeroSized },
            )

            instrumentation.runOnMainSync {
                service.performAction(PadAction.ROTATE_SYSTEM, withHaptic = false)
            }
            assertTrue(waitUntil(timeoutMs = 4_000L) { !snapshotOnMain(service).rotationGuardAttached })

            // 2. Custom wallpaper memory lifecycle under onTrimMemory.
            val srcBmp = Bitmap.createBitmap(1200, 900, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.rgb(48, 86, 132))
            }
            try {
                FileOutputStream(srcJpg).use { fos ->
                    assertTrue(srcBmp.compress(Bitmap.CompressFormat.JPEG, 90, fos))
                }
            } finally {
                srcBmp.recycle()
            }
            assertTrue(
                CustomBackgroundManager.saveBackgroundFromUri(
                    targetContext,
                    Uri.fromFile(srcJpg),
                    CustomBackgroundManager.getTouchpadBgSaveFile(targetContext),
                    maxDim = 1200,
                ),
            )
            instrumentation.runOnMainSync { service.reloadTouchpadBackground() }
            assertTrue(
                "Custom touchpad wallpaper should decode asynchronously onto visible panel",
                waitUntil(timeoutMs = 5_000L) {
                    var loaded = false
                    instrumentation.runOnMainSync { loaded = service.isTouchpadBgBitmapLoadedForTest }
                    loaded
                },
            )

            // Visible full panel must NOT drop its wallpaper on TRIM_MEMORY_UI_HIDDEN.
            instrumentation.runOnMainSync {
                service.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
                assertTrue(
                    "Visible full panel must retain custom wallpaper on TRIM_MEMORY_UI_HIDDEN",
                    service.isTouchpadBgBitmapLoadedForTest,
                )
            }

            // Minimized floating ball MUST release wallpaper bitmap on TRIM_MEMORY_UI_HIDDEN.
            instrumentation.runOnMainSync { service.toggleMinimize() }
            assertTrue(waitUntil { snapshotOnMain(service).floatingBallAttached })
            SystemClock.sleep(450L)
            instrumentation.runOnMainSync {
                service.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
                assertFalse(
                    "Hidden panel must reclaim custom wallpaper bitmap on TRIM_MEMORY_UI_HIDDEN",
                    service.isTouchpadBgBitmapLoadedForTest,
                )
            }

            // Expanding back reloads the wallpaper cleanly.
            instrumentation.runOnMainSync { service.toggleMinimize() }
            assertTrue(
                "Expanding panel must reload custom wallpaper bitmap cleanly",
                waitUntil(timeoutMs = 5_000L) {
                    var ready = false
                    instrumentation.runOnMainSync {
                        ready = service.snapshotOverlayStateForTest().isFullPanelVisible &&
                            service.isTouchpadBgBitmapLoadedForTest
                    }
                    ready
                },
            )

            // 3. TouchRing idle overlay window & GPU Surface reclamation.
            if (ValueAnimator.areAnimatorsEnabled()) {
                val snap = snapshotOnMain(service)
                instrumentation.runOnMainSync {
                    service.showTouchRingForTest(snap.cursorX, snap.cursorY, 0L)
                    val ring = requireNotNull(service.touchRingViewForTest())
                    val ringLp = ring.layoutParams as? WindowManager.LayoutParams
                    assertNotNull(ringLp)
                    assertTrue(
                        "TouchRing overlay must enable FLAG_HARDWARE_ACCELERATED",
                        (ringLp!!.flags and WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED) != 0,
                    )
                }
                assertTrue(
                    "TouchRing tap effect should finish and return to idle",
                    waitUntil(timeoutMs = 3_500L, stepMs = 50L) {
                        var idle = false
                        instrumentation.runOnMainSync { idle = service.touchRingViewForTest()?.isIdle == true }
                        idle
                    },
                )
                instrumentation.runOnMainSync {
                    service.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
                    assertNull(
                        "Idle TouchRing window must be removed on TRIM_MEMORY_BACKGROUND to free its Surface",
                        service.touchRingViewForTest(),
                    )
                }
            }

            // 4. Overlay & theme churn leak check: zero leaked WindowManager overlays and bounded Java heap.
            CustomBackgroundManager.clearTouchpadBg(targetContext)
            instrumentation.runOnMainSync { service.reloadTouchpadBackground() }
            SystemClock.sleep(300L)
            Runtime.getRuntime().gc()
            SystemClock.sleep(100L)
            val baselineOverlays = parseOwnOverlayWindows(shell("dumpsys window windows"), pkg)
                .count { it.type == "ACCESSIBILITY_OVERLAY" }
            val baselineHeapBytes = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()

            repeat(10) { cycle ->
                instrumentation.runOnMainSync { service.toggleMinimize() }
                assertTrue(
                    "Cycle $cycle failed to minimize to floating ball",
                    waitUntil(timeoutMs = 4_000L) { snapshotOnMain(service).floatingBallAttached },
                )
                instrumentation.runOnMainSync { service.toggleMinimize() }
                assertTrue(
                    "Cycle $cycle failed to expand back to full panel",
                    waitUntil(timeoutMs = 4_000L) { snapshotOnMain(service).isFullPanelVisible },
                )
                Prefs(targetContext).themeMode = if (cycle % 2 == 0) ThemeMode.DARK else ThemeMode.LIGHT
                instrumentation.runOnMainSync {
                    service.updatePanelAppearance()
                    service.openRadialMenuForTest(dragSession = false)
                }
                assertTrue(
                    "Cycle $cycle failed to open radial menu",
                    waitUntil(timeoutMs = 4_000L) { snapshotOnMain(service).radialOpen },
                )
                instrumentation.runOnMainSync { service.dismissRadialMenuForTest(immediate = true) }
                assertTrue(
                    "Cycle $cycle failed to dismiss radial menu",
                    waitUntil(timeoutMs = 4_000L) { !snapshotOnMain(service).radialOpen },
                )
            }

            SystemClock.sleep(400L)
            Runtime.getRuntime().gc()
            SystemClock.sleep(100L)
            val finalOverlays = parseOwnOverlayWindows(shell("dumpsys window windows"), pkg)
                .count { it.type == "ACCESSIBILITY_OVERLAY" }
            val finalHeapBytes = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()
            val heapGrowthBytes = finalHeapBytes - baselineHeapBytes

            assertTrue(
                "Overlay churn leaked ACCESSIBILITY_OVERLAY windows (baseline=$baselineOverlays, final=$finalOverlays)",
                finalOverlays <= baselineOverlays,
            )
            assertTrue(
                "Overlay churn caused excessive Java heap growth: ${heapGrowthBytes / (1024 * 1024)}MB (limit=32MB)",
                heapGrowthBytes < 32L * 1024L * 1024L,
            )
        } finally {
            srcJpg.delete()
            CustomBackgroundManager.clearTouchpadBg(targetContext)
            instrumentation.runOnMainSync {
                TouchpadService.instance?.performAction(PadAction.ROTATE_SYSTEM, withHaptic = false)
            }
            waitUntil(timeoutMs = 3_000L) {
                TouchpadService.instance?.let { !snapshotOnMain(it).rotationGuardAttached } ?: true
            }
            shell("appops set $pkg SYSTEM_ALERT_WINDOW default")
        }
    }

    @Test
    fun highFrequencyCursorSwipeThrottlesPinholeIpcAndBatchesOverlayLayouts() {
        val service = enableAccessibilityService()
        assertTrue(waitForPadReady(service))

        val panelLoc = IntArray(2)
        val padLoc = IntArray(2)
        var panelW = 0
        var panelH = 0
        var padCenterX = 0f
        var padCenterY = 0f

        instrumentation.runOnMainSync {
            val panel = requireNotNull(service.panelViewForTest())
            val pad = requireNotNull(service.padAreaForTest())
            panel.getLocationOnScreen(panelLoc)
            pad.getLocationOnScreen(padLoc)
            panelW = panel.width
            panelH = panel.height
            padCenterX = padLoc[0] + pad.width * 0.5f
            padCenterY = padLoc[1] + pad.height * 0.5f
            // Place cursor squarely inside the panel so API 33+ pinhole updates execute during the swipe.
            service.moveCursorForTest(
                panelLoc[0] + panelW * 0.5f,
                panelLoc[1] + panelH * 0.5f,
            )
        }
        SystemClock.sleep(150L)

        val startCursorUpdates = AtomicInteger()
        val startPinholeApplies = AtomicInteger()
        instrumentation.runOnMainSync {
            startCursorUpdates.set(service.cursorLayoutUpdateCountForTest)
            startPinholeApplies.set(service.pinholeApplyCountForTest)
        }

        // Dispatch 15 VSync-spaced bursts of 4 moves each (= 60 high-frequency ACTION_MOVE events)
        // oscillating gently around panel center so the cursor stays inside the panel bounds.
        val downTime = SystemClock.uptimeMillis()
        var currentX = padCenterX - 24f
        var currentY = padCenterY
        instrumentation.runOnMainSync {
            val pad = requireNotNull(service.padAreaForTest())
            dispatchScreenTouch(pad, padLoc, MotionEvent.ACTION_DOWN, downTime, downTime, currentX, currentY)
        }

        var moveIndex = 0
        val bursts = 15
        val movesPerBurst = 4
        val totalMoves = bursts * movesPerBurst
        for (burst in 0 until bursts) {
            instrumentation.runOnMainSync {
                val pad = requireNotNull(service.padAreaForTest())
                val baseT = SystemClock.uptimeMillis()
                for (sub in 0 until movesPerBurst) {
                    moveIndex++
                    val dx = when {
                        moveIndex == 1 -> 24f // Break past touch slop immediately on the first move.
                        (moveIndex / 6) % 2 == 0 -> 4f
                        else -> -4f
                    }
                    val dy = if (moveIndex % 2 == 0) 1.5f else -1.5f
                    currentX += dx
                    currentY += dy
                    dispatchScreenTouch(
                        pad,
                        padLoc,
                        MotionEvent.ACTION_MOVE,
                        downTime,
                        baseT + sub * 4L,
                        currentX,
                        currentY,
                    )
                }
            }
            SystemClock.sleep(16L)
        }

        instrumentation.runOnMainSync {
            val pad = requireNotNull(service.padAreaForTest())
            dispatchScreenTouch(pad, padLoc, MotionEvent.ACTION_UP, downTime, SystemClock.uptimeMillis(), currentX, currentY)
        }
        SystemClock.sleep(200L)

        val cursorUpdateDelta = AtomicInteger()
        val pinholeApplyDelta = AtomicInteger()
        instrumentation.runOnMainSync {
            cursorUpdateDelta.set(service.cursorLayoutUpdateCountForTest - startCursorUpdates.get())
            pinholeApplyDelta.set(service.pinholeApplyCountForTest - startPinholeApplies.get())
        }

        assertTrue(
            "Expected cursor layout updates to execute during swipe (delta=${cursorUpdateDelta.get()})",
            cursorUpdateDelta.get() >= 4,
        )
        assertTrue(
            "OverlayLayoutBatcher must coalesce $totalMoves high-frequency moves into <= 30 WindowManager IPCs " +
                "(actual=${cursorUpdateDelta.get()})",
            cursorUpdateDelta.get() <= 30,
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            assertTrue(
                "API 33+ PinholeRegionController should apply pinhole updates while cursor moves inside panel " +
                    "(delta=${pinholeApplyDelta.get()})",
                pinholeApplyDelta.get() >= 1,
            )
            assertTrue(
                "API 33+ PinholeRegionController must throttle $totalMoves moves to <= 25 setTouchableRegion IPCs " +
                    "(actual=${pinholeApplyDelta.get()})",
                pinholeApplyDelta.get() <= 25,
            )
        }
    }
}
