package io.github.opentouchpad.e2e

import android.app.UiAutomation
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.opentouchpad.BallRadialInteractionMode
import io.github.opentouchpad.MainActivity
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.Prefs
import io.github.opentouchpad.ThemeMode
import io.github.opentouchpad.TouchpadService
import io.github.opentouchpad.service.RadialMenuKind
import io.github.opentouchpad.settings.SettingsUiKit
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Opt-in screenshot & animated demo generator used exclusively by `.github/workflows/screenshots.yml`.
 * Skips immediately (< 1 ms) during standard CI/GMD test runs unless `-e captureScreenshots true` is passed.
 */
@RunWith(AndroidJUnit4::class)
class ScreenshotCaptureTest {

    private val instrumentation
        get() = InstrumentationRegistry.getInstrumentation()

    private val targetContext: Context
        get() = instrumentation.targetContext

    private val serviceComponent: String
        get() = "${targetContext.packageName}/${TouchpadService::class.java.name}"

    private val enabled: Boolean
        get() = InstrumentationRegistry.getArguments().getString("captureScreenshots") == "true"

    private val outRoot: File
        get() = File(targetContext.getExternalFilesDir(null), "screenshots").apply { mkdirs() }

    @Before
    fun setUp() {
        assumeTrue(
            "Screenshot capture is opt-in (pass -e captureScreenshots true)",
            enabled,
        )
        disableAccessibilityService()
        resetPrefs()
        SettingsUiKit.resetCardExpansionState()
        shell("settings put global animator_duration_scale 1")
        shell("settings put global transition_animation_scale 1")
        shell("settings put global window_animation_scale 1")
    }

    @After
    fun tearDown() {
        if (!enabled) return
        runCatching { disableAccessibilityService() }
        runCatching { resetPrefs() }
        runCatching { SettingsUiKit.resetCardExpansionState() }
    }

    @Test
    fun captureAllScreenshots() {
        val localeTag = InstrumentationRegistry.getArguments().getString("screenshotLocale") ?: "en-US"
        val dir = File(outRoot, localeTag).apply {
            deleteRecursively()
            mkdirs()
        }

        // 1. Touchpad overlay + precision cursor over Home screen (positioned cleanly above dock)
        configureShowcasePrefs(minimized = false, hideBall = false)
        val service = enableAccessibilityService()
        goHome()
        assertTrue("Touchpad panel should become ready", waitForPadReady(service))
        repositionPanelForShowcase(service)
        instrumentation.runOnMainSync {
            val s = service.snapshotOverlayStateForTest()
            service.moveCursorForTest(s.screenW * 0.46f, s.screenH * 0.27f)
        }
        SystemClock.sleep(800L)
        saveScreenshot(File(dir, "01_touchpad_overlay.png"))

        // 2. Single-finger two-finger zoom preview over Home screen
        instrumentation.runOnMainSync {
            val s = service.snapshotOverlayStateForTest()
            service.moveCursorForTest(s.screenW * 0.50f, s.screenH * 0.28f)
            service.performAction(PadAction.TWO_FINGER_ZOOM, false)
        }
        SystemClock.sleep(200L)
        val pad = requireNotNull(fetchOnMain { service.padAreaForTest() })
        val loc = IntArray(2)
        val downTime = SystemClock.uptimeMillis()
        var startX = 0f
        var startY = 0f
        instrumentation.runOnMainSync {
            pad.getLocationOnScreen(loc)
            startX = loc[0] + pad.width * 0.38f
            startY = loc[1] + pad.height * 0.56f
            dispatchScreenTouch(pad, loc, MotionEvent.ACTION_DOWN, downTime, downTime, startX, startY)
        }
        for (step in 1..8) {
            SystemClock.sleep(20L)
            val frac = step / 8f
            val now = SystemClock.uptimeMillis()
            instrumentation.runOnMainSync {
                dispatchScreenTouch(
                    pad,
                    loc,
                    MotionEvent.ACTION_MOVE,
                    downTime,
                    now,
                    startX + 165f * frac,
                    startY - 70f * frac,
                )
            }
        }
        assertTrue(
            "TwoFingerGuideView should attach and compute zoom scale",
            waitUntil(timeoutMs = 3_000L, stepMs = 50L) {
                fetchOnMain {
                    val g = service.twoFingerGuideForTest
                    g != null && g.isAttachedToWindow && g.width > 0 && g.height > 0 &&
                        (g.frame.scale ?: 1f) > 1.15f
                }
            },
        )
        instrumentation.runOnMainSync {
            val g = service.twoFingerGuideForTest
            android.util.Log.i(
                "ScreenshotCapture",
                "twoFingerGuide size=${g?.width}x${g?.height} alpha=${g?.alpha} vis=${g?.visibility} " +
                    "scale=${g?.frame?.scale} a=${g?.frame?.first?.lastOrNull()} b=${g?.frame?.second?.lastOrNull()} " +
                    "occluded=${g?.source?.previewOccluded} indexHand=${g?.source?.twoFingerHandSizePx}",
            )
            g?.invalidate()
        }
        SystemClock.sleep(300L)
        val winDump = shell("dumpsys window windows")
            .lineSequence()
            .filter { it.contains("opentouchpad", ignoreCase = true) || it.contains("TwoFinger") || it.contains("mHasSurface") || it.contains("isOnScreen") }
            .take(40)
            .joinToString("\n")
        android.util.Log.i("ScreenshotCapture", "windowDump:\n$winDump")
        saveScreenshot(File(dir, "02_two_finger_zoom.png"))
        instrumentation.runOnMainSync {
            val now = SystemClock.uptimeMillis()
            dispatchScreenTouch(pad, loc, MotionEvent.ACTION_CANCEL, downTime, now, startX + 165f, startY - 70f)
            service.performAction(PadAction.TWO_FINGER_ZOOM, false)
        }
        SystemClock.sleep(350L)

        // 3. Floating ball + Radial Quick Tools menu over Home screen (ball positioned in open center-right sky)
        repositionBallForShowcase(service)
        instrumentation.runOnMainSync {
            service.toggleMinimize()
        }
        assertTrue(
            "Floating ball should attach after minimize",
            waitUntil(timeoutMs = 5_000L) {
                fetchOnMain {
                    val s = service.snapshotOverlayStateForTest()
                    val ball = service.floatingBallForTest()
                    s.floatingBallAttached && ball != null && ball.width > 20 && ball.alpha > 0.8f
                }
            },
        )
        SystemClock.sleep(450L)
        instrumentation.runOnMainSync {
            service.openRadialMenuForTest(dragSession = false, kind = RadialMenuKind.QUICK_TOOLS)
        }
        assertTrue(
            "Radial menu overlay should attach",
            waitUntil(timeoutMs = 4_000L) {
                fetchOnMain { service.snapshotOverlayStateForTest().radialOverlayAttached }
            },
        )
        SystemClock.sleep(650L)
        saveScreenshot(File(dir, "03_radial_quick_tools.png"))
        instrumentation.runOnMainSync {
            service.dismissRadialMenuForTest(immediate = true)
        }

        // Hide overlay while keeping Accessibility Service active so Settings shows the active green pill
        Prefs(targetContext).apply {
            hideFloatingBall = true
            minimized = true
        }
        instrumentation.runOnMainSync { service.reload() }
        SystemClock.sleep(350L)

        // 4. Settings Home (Light mode, warm editorial parchment theme)
        Prefs(targetContext).apply {
            themeMode = ThemeMode.LIGHT
            dynamicColor = false
        }
        SettingsUiKit.resetCardExpansionState()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForMainReady(scenario)
            SystemClock.sleep(500L)
            saveScreenshot(File(dir, "04_settings_light.png"))

            // 6. Visual Custom Button Layout Editor
            ensureCardExpanded(scenario, "buttons")
            scenario.onActivity { activity ->
                activity.window.decorView.findViewWithTag<View>("btn_layout_custom")?.performClick()
            }
            waitForViewVisible(scenario, "custom_layout_editor")
            SystemClock.sleep(450L)
            scrollCardToTop(scenario, "card_header_buttons")
            SystemClock.sleep(500L)
            saveScreenshot(File(dir, "06_custom_button_editor.png"))

            // 7. Opt-in Accessibility Assistance section
            ensureCardCollapsed(scenario, "buttons")
            ensureCardExpanded(scenario, "accessibility_assist")
            SystemClock.sleep(450L)
            scrollCardToTop(scenario, "card_header_accessibility_assist")
            SystemClock.sleep(500L)
            saveScreenshot(File(dir, "07_accessibility_assist.png"))
        }

        // 5. Settings Home (Dark mode, warm charcoal theme)
        Prefs(targetContext).apply {
            themeMode = ThemeMode.DARK
            dynamicColor = false
        }
        SettingsUiKit.resetCardExpansionState()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForMainReady(scenario)
            SystemClock.sleep(500L)
            saveScreenshot(File(dir, "05_settings_dark.png"))
        }
    }

    @Test
    fun captureInteractionDemoFrames() {
        val framesDir = File(outRoot, "demo_frames").apply {
            deleteRecursively()
            mkdirs()
        }

        configureShowcasePrefs(minimized = false, hideBall = false)
        val service = enableAccessibilityService()
        goHome()
        assertTrue("Touchpad panel should become ready", waitForPadReady(service))
        repositionPanelForShowcase(service)

        val snap = fetchOnMain { service.snapshotOverlayStateForTest() }
        val w = snap.screenW.toFloat()
        val h = snap.screenH.toFloat()
        var frameIdx = 0

        fun snapFrame(repeat: Int = 1) {
            val bmp = takeScreenBitmap()
            try {
                for (r in 0 until repeat) {
                    frameIdx++
                    val out = File(framesDir, String.format(Locale.US, "frame_%03d.png", frameIdx))
                    FileOutputStream(out).use { fos ->
                        bmp.compress(Bitmap.CompressFormat.PNG, 90, fos)
                    }
                }
            } finally {
                bmp.recycle()
            }
        }

        // Scene 1: Cursor smooth glide across upper screen
        instrumentation.runOnMainSync { service.moveCursorForTest(w * 0.25f, h * 0.24f) }
        SystemClock.sleep(300L)
        snapFrame(repeat = 4)

        val glideSteps = 10
        for (i in 1..glideSteps) {
            val t = i / glideSteps.toFloat()
            val eased = t * t * (3f - 2f * t)
            val cx = w * (0.25f + 0.45f * eased)
            val cy = h * (0.24f + 0.10f * kotlin.math.sin(eased * Math.PI).toFloat())
            instrumentation.runOnMainSync { service.moveCursorForTest(cx, cy) }
            SystemClock.sleep(40L)
            snapFrame()
        }
        snapFrame(repeat = 3)

        // Scene 2: Two-finger symmetric zoom preview via single-finger pad drag
        instrumentation.runOnMainSync {
            service.moveCursorForTest(w * 0.50f, h * 0.28f)
            service.performAction(PadAction.TWO_FINGER_ZOOM, false)
        }
        SystemClock.sleep(200L)
        val pad = requireNotNull(fetchOnMain { service.padAreaForTest() })
        val loc = IntArray(2)
        instrumentation.runOnMainSync { pad.getLocationOnScreen(loc) }
        val downX = loc[0] + pad.width * 0.35f
        val downY = loc[1] + pad.height * 0.56f
        val downTime = SystemClock.uptimeMillis()
        // Move past slop immediately before taking frames so twoFingerLongPressMs never fires
        instrumentation.runOnMainSync {
            dispatchScreenTouch(pad, loc, MotionEvent.ACTION_DOWN, downTime, downTime, downX, downY)
            dispatchScreenTouch(pad, loc, MotionEvent.ACTION_MOVE, downTime, downTime + 20L, downX + 45f, downY - 20f)
        }
        SystemClock.sleep(80L)
        snapFrame(repeat = 2)

        val zoomSteps = 8
        for (i in 1..zoomSteps) {
            val t = i / zoomSteps.toFloat()
            val eased = t * t * (3f - 2f * t)
            val mx = downX + 45f + 135f * eased
            val my = downY - 20f - 55f * eased
            instrumentation.runOnMainSync {
                dispatchScreenTouch(pad, loc, MotionEvent.ACTION_MOVE, downTime, SystemClock.uptimeMillis(), mx, my)
            }
            SystemClock.sleep(60L)
            snapFrame()
        }
        snapFrame(repeat = 6)

        instrumentation.runOnMainSync {
            dispatchScreenTouch(pad, loc, MotionEvent.ACTION_CANCEL, downTime, SystemClock.uptimeMillis(), downX + 180f, downY - 75f)
            service.performAction(PadAction.TWO_FINGER_ZOOM, false)
        }
        SystemClock.sleep(250L)
        snapFrame(repeat = 2)

        // Scene 3: Collapse to floating ball and open Radial Quick Tools
        repositionBallForShowcase(service)
        instrumentation.runOnMainSync { service.toggleMinimize() }
        assertTrue(
            "Floating ball should attach",
            waitUntil(timeoutMs = 5_000L) {
                fetchOnMain {
                    val s = service.snapshotOverlayStateForTest()
                    val ball = service.floatingBallForTest()
                    s.floatingBallAttached && ball != null && ball.width > 20 && ball.alpha > 0.8f
                }
            },
        )
        SystemClock.sleep(350L)
        snapFrame(repeat = 5)

        instrumentation.runOnMainSync {
            service.openRadialMenuForTest(dragSession = false, kind = RadialMenuKind.QUICK_TOOLS)
        }
        assertTrue(
            "Radial menu should attach",
            waitUntil(timeoutMs = 4_000L) {
                fetchOnMain { service.snapshotOverlayStateForTest().radialOverlayAttached }
            },
        )
        for (i in 0 until 4) {
            SystemClock.sleep(100L)
            snapFrame()
        }
        snapFrame(repeat = 10)

        instrumentation.runOnMainSync {
            service.dismissRadialMenuForTest(immediate = true)
        }
    }

    private fun configureShowcasePrefs(minimized: Boolean, hideBall: Boolean) {
        Prefs(targetContext).apply {
            this.minimized = minimized
            this.hideFloatingBall = hideBall
            autoHideLandscape = false
            themeMode = ThemeMode.LIGHT
            dynamicColor = false
            setPanelSize(widthDp = 240, widthPercent = 60, extraHeightDp = 44)
            twoFingerHandSizeDp = 44
            twoFingerSpacingDp = 84
            ballRadialInteractionMode = BallRadialInteractionMode.HYBRID
            ballRadialSlotCount = 6
            ballRadialShowLabels = true
            setBallRadialSlotAction(0, PadAction.MINIMIZE)
            setBallRadialSlotAction(1, PadAction.SCREENSHOT)
            setBallRadialSlotAction(2, PadAction.FLASHLIGHT)
            setBallRadialSlotAction(3, PadAction.VOLUME_UP)
            setBallRadialSlotAction(4, PadAction.ROTATION_CONTROL)
            setBallRadialSlotAction(5, PadAction.LOCK_SCREEN)
        }
    }

    private fun repositionPanelForShowcase(service: TouchpadService) {
        val snap = fetchOnMain { service.snapshotOverlayStateForTest() }
        val panel = fetchOnMain { service.panelViewForTest() } ?: return
        val pw = panel.width.coerceAtLeast(1)
        val ph = panel.height.coerceAtLeast(1)
        val targetX = ((snap.screenW - pw) * 0.5f).toInt().coerceAtLeast(0)
        val targetY = (snap.screenH * 0.49f).toInt().coerceAtMost((snap.screenH - ph).coerceAtLeast(0))
        Prefs(targetContext).setPadPosition(
            landscape = false,
            x = targetX,
            y = targetY,
            screenW = snap.screenW,
            screenH = snap.screenH,
            panelW = pw,
            panelH = ph,
        )
        instrumentation.runOnMainSync { service.reload() }
        assertTrue("Repositioned panel should be ready", waitForPadReady(service))
    }

    private fun repositionBallForShowcase(service: TouchpadService) {
        val snap = fetchOnMain { service.snapshotOverlayStateForTest() }
        val density = targetContext.resources.displayMetrics.density
        val ballSize = (Prefs(targetContext).floatingBallSizeDp * density).toInt().coerceAtLeast(1)
        val targetX = (snap.screenW * 0.60f).toInt().coerceAtMost((snap.screenW - ballSize).coerceAtLeast(0))
        val targetY = (snap.screenH * 0.38f).toInt().coerceAtMost((snap.screenH - ballSize).coerceAtLeast(0))
        Prefs(targetContext).setBallPosition(
            landscape = false,
            x = targetX,
            y = targetY,
            screenW = snap.screenW,
            screenH = snap.screenH,
            ballSize = ballSize,
        )
    }

    private fun goHome() {
        val home = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        targetContext.startActivity(home)
        SystemClock.sleep(800L)
    }

    private fun waitForMainReady(scenario: ActivityScenario<MainActivity>) {
        assertTrue(
            "MainActivity did not become ready",
            waitUntil(timeoutMs = 5_000L) {
                instrumentation.waitForIdleSync()
                var ok = false
                scenario.onActivity { activity ->
                    ok = activity.window.decorView.findViewWithTag<View>("card_header_buttons") != null
                }
                ok
            },
        )
    }

    private fun ensureCardExpanded(scenario: ActivityScenario<MainActivity>, cardId: String) {
        var alreadyOpen = false
        scenario.onActivity { activity ->
            val content = activity.window.decorView.findViewWithTag<View>("card_content_$cardId")
            alreadyOpen = content != null && content.visibility == View.VISIBLE && content.height > 0
        }
        if (!alreadyOpen) {
            scenario.onActivity { activity ->
                activity.window.decorView.findViewWithTag<View>("card_header_$cardId")?.performClick()
            }
            waitForViewVisible(scenario, "card_content_$cardId")
            SystemClock.sleep(350L)
        }
    }

    private fun ensureCardCollapsed(scenario: ActivityScenario<MainActivity>, cardId: String) {
        var isOpen = false
        scenario.onActivity { activity ->
            val content = activity.window.decorView.findViewWithTag<View>("card_content_$cardId")
            isOpen = content != null && content.visibility == View.VISIBLE && content.height > 0
        }
        if (isOpen) {
            scenario.onActivity { activity ->
                activity.window.decorView.findViewWithTag<View>("card_header_$cardId")?.performClick()
            }
            waitUntil(timeoutMs = 3_000L) {
                instrumentation.waitForIdleSync()
                var gone = false
                scenario.onActivity { activity ->
                    val content = activity.window.decorView.findViewWithTag<View>("card_content_$cardId")
                    gone = content == null || content.visibility != View.VISIBLE
                }
                gone
            }
            SystemClock.sleep(250L)
        }
    }

    private fun waitForViewVisible(scenario: ActivityScenario<MainActivity>, tag: String) {
        assertTrue(
            "Expected view '$tag' to become visible",
            waitUntil(timeoutMs = 4_000L) {
                instrumentation.waitForIdleSync()
                var ok = false
                scenario.onActivity { activity ->
                    val v = activity.window.decorView.findViewWithTag<View>(tag)
                    ok = v != null && v.visibility == View.VISIBLE && v.height > 0
                }
                ok
            },
        )
    }

    private fun scrollCardToTop(scenario: ActivityScenario<MainActivity>, headerTag: String) {
        scenario.onActivity { activity ->
            val root = activity.window.decorView
            val scroller = findFirstScrollView(root) ?: return@onActivity
            val header = root.findViewWithTag<View>(headerTag) ?: return@onActivity
            val scrollerLoc = IntArray(2)
            val headerLoc = IntArray(2)
            scroller.getLocationInWindow(scrollerLoc)
            header.getLocationInWindow(headerLoc)
            val targetY = (scroller.scrollY + (headerLoc[1] - scrollerLoc[1]) - (72 * activity.resources.displayMetrics.density).toInt())
                .coerceAtLeast(0)
            scroller.scrollTo(0, targetY)
        }
        instrumentation.waitForIdleSync()
    }

    private fun findFirstScrollView(view: View): ScrollView? {
        if (view is ScrollView && view.visibility == View.VISIBLE) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val found = findFirstScrollView(view.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    private fun takeScreenBitmap(): Bitmap {
        val ui = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val bmp = ui.takeScreenshot()
        return requireNotNull(bmp) { "UiAutomation.takeScreenshot() returned null" }
    }

    private fun saveScreenshot(outFile: File) {
        val bmp = takeScreenBitmap()
        try {
            FileOutputStream(outFile).use { fos ->
                assertTrue("Failed to compress PNG to ${outFile.path}", bmp.compress(Bitmap.CompressFormat.PNG, 100, fos))
            }
        } finally {
            bmp.recycle()
        }
    }

    private fun resetPrefs() {
        Prefs.clearAllLivePreviews()
        targetContext.getSharedPreferences("opentouchpad", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    private fun shell(command: String): String {
        val ui = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val pfd = ui.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().use { it.readText() }
    }

    private fun enableAccessibilityService(): TouchpadService {
        shell("settings put secure enabled_accessibility_services $serviceComponent")
        shell("settings put secure accessibility_enabled 1")
        val connected = waitUntil(timeoutMs = 15_000L) {
            val svc = TouchpadService.instance ?: return@waitUntil false
            val s = fetchOnMain { svc.snapshotOverlayStateForTest() }
            (s.panelAttached || s.floatingBallAttached) && s.screenW > 0 && s.screenH > 0
        }
        assertTrue("TouchpadService did not connect within timeout", connected)
        return requireNotNull(TouchpadService.instance)
    }

    private fun disableAccessibilityService() {
        runCatching { shell("settings put secure accessibility_enabled 0") }
        runCatching { shell("settings delete secure enabled_accessibility_services") }
        waitUntil(timeoutMs = 10_000L) { TouchpadService.instance == null }
    }

    private fun waitForPadReady(service: TouchpadService): Boolean =
        waitUntil(timeoutMs = 6_000L) {
            fetchOnMain {
                val pad = service.padAreaForTest()
                pad != null && pad.isAttachedToWindow && pad.width > 40 && pad.height > 40
            }
        }

    private fun <T> fetchOnMain(block: () -> T): T {
        val ref = AtomicReference<T>()
        instrumentation.runOnMainSync { ref.set(block()) }
        return ref.get()
    }

    private fun waitUntil(timeoutMs: Long = 6_000L, stepMs: Long = 100L, predicate: () -> Boolean): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (predicate()) return true
            SystemClock.sleep(stepMs)
        }
        return predicate()
    }

    private fun dispatchScreenTouch(
        view: View,
        viewLocOnScreen: IntArray,
        action: Int,
        downTime: Long,
        eventTime: Long,
        rawX: Float,
        rawY: Float,
    ) {
        val ev = MotionEvent.obtain(downTime, eventTime, action, rawX, rawY, 0)
        try {
            ev.offsetLocation(-viewLocOnScreen[0].toFloat(), -viewLocOnScreen[1].toFloat())
            view.dispatchTouchEvent(ev)
        } finally {
            ev.recycle()
        }
    }
}
