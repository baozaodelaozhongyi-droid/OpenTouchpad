package io.github.opentouchpad.e2e

import android.app.UiAutomation
import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.test.platform.app.InstrumentationRegistry
import io.github.opentouchpad.AccessibilityKeepAlive
import io.github.opentouchpad.KeepAliveService
import io.github.opentouchpad.Prefs
import io.github.opentouchpad.ServiceOverlaySnapshotForTest
import io.github.opentouchpad.TouchpadService
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Before

/**
 * Shared harness for isolated real-AccessibilityService E2E instrumentation suites.
 * All subclasses live under `io.github.opentouchpad.e2e` so CI shards them independently
 * from non-service UI/render suites.
 */
abstract class ServiceE2ETestBase {

    protected val instrumentation
        get() = InstrumentationRegistry.getInstrumentation()

    protected val targetContext: Context
        get() = instrumentation.targetContext

    protected val serviceComponent: String
        get() = "${targetContext.packageName}/${TouchpadService::class.java.name}"

    @Before
    fun baseSetUp() {
        clearTestOverrides()
        disableAccessibilityService()
        restoreDisplayRotation()
        resetPermissionsAndKeepAlive()
        resetPrefs()
        // Disable autoHideLandscape by default so naturally-landscape tablets run all E2E tests cleanly;
        // autoHideLandscapeHidesOverlaysInLandscapeAndRestoresInPortrait explicitly enables it.
        Prefs(targetContext).autoHideLandscape = false
    }

    @After
    fun baseTearDown() {
        runCatching { shell("settings put global animator_duration_scale 1") }
        clearTestOverrides()
        restoreDisplayRotation()
        disableAccessibilityService()
        resetPermissionsAndKeepAlive()
        resetPrefs()
    }

    private fun clearTestOverrides() {
        TouchpadService.instance?.let { svc ->
            svc.imeVisibleOverrideForTest = null
            svc.allowOwnPackageAssistScanForTest = false
        }
    }

    private fun resetPermissionsAndKeepAlive() {
        runCatching {
            val pkg = targetContext.packageName
            shell("appops set $pkg SYSTEM_ALERT_WINDOW default")
            shell("pm revoke $pkg android.permission.WRITE_SECURE_SETTINGS")
        }
        runCatching {
            Prefs(targetContext).apply {
                keepAliveNotification = false
                forceKeepAccessibility = false
            }
            AccessibilityKeepAlive.clearPersistedSelfRemoveIntent(targetContext)
            KeepAliveService.sync(targetContext)
        }
    }

    protected fun resetPrefs() {
        Prefs.clearAllLivePreviews()
        targetContext.getSharedPreferences("opentouchpad", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    protected fun shell(command: String): String {
        val uiAutomation = instrumentation.getUiAutomation(
            UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES,
        )
        val pfd = uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().use { it.readText() }
    }

    protected fun enableAccessibilityService(): TouchpadService {
        shell("settings put secure enabled_accessibility_services $serviceComponent")
        shell("settings put secure accessibility_enabled 1")
        val connected = waitUntil(timeoutMs = 15_000L) {
            val svc = TouchpadService.instance ?: return@waitUntil false
            val snap = snapshotOnMain(svc)
            (snap.panelAttached || snap.floatingBallAttached || snap.landscapeAutoHidden) &&
                snap.screenW > 0 && snap.screenH > 0
        }
        if (!connected) {
            val enabledVal = runCatching { shell("settings get secure enabled_accessibility_services").trim() }.getOrDefault("err")
            val enabledFlag = runCatching { shell("settings get secure accessibility_enabled").trim() }.getOrDefault("err")
            val a11yDump = runCatching { shell("dumpsys accessibility").lineSequence().take(40).joinToString("\n") }.getOrDefault("err")
            throw AssertionError(
                "TouchpadService did not connect within timeout (service=$serviceComponent, " +
                    "enabled_accessibility_services=$enabledVal, accessibility_enabled=$enabledFlag, " +
                    "instance=${TouchpadService.instance})\n$a11yDump",
            )
        }
        return requireNotNull(TouchpadService.instance)
    }

    protected fun disableAccessibilityService() {
        runCatching { shell("settings put secure accessibility_enabled 0") }
        runCatching { shell("settings delete secure enabled_accessibility_services") }
        waitUntil(timeoutMs = 10_000L) { TouchpadService.instance == null }
    }

    protected fun setUserRotation(rotation: Int) {
        shell("settings put system accelerometer_rotation 0")
        shell("settings put system user_rotation $rotation")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            shell("wm user-rotation lock $rotation")
        }
    }

    protected fun restoreDisplayRotation() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                shell("wm user-rotation free")
            }
            shell("settings put system user_rotation 0")
            shell("settings put system accelerometer_rotation 1")
        }
    }

    internal fun snapshotOnMain(service: TouchpadService): ServiceOverlaySnapshotForTest {
        val ref = AtomicReference<ServiceOverlaySnapshotForTest>()
        instrumentation.runOnMainSync {
            ref.set(service.snapshotOverlayStateForTest())
        }
        return requireNotNull(ref.get())
    }

    protected fun waitUntil(timeoutMs: Long = 6_000L, stepMs: Long = 100L, predicate: () -> Boolean): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (predicate()) return true
            SystemClock.sleep(stepMs)
        }
        return predicate()
    }

    protected fun waitForPadReady(service: TouchpadService, timeoutMs: Long = 5_000L): Boolean =
        waitUntil(timeoutMs = timeoutMs) {
            val ready = AtomicReference(false)
            instrumentation.runOnMainSync {
                val pad = service.padAreaForTest()
                ready.set(pad != null && pad.isAttachedToWindow && pad.width > 40 && pad.height > 40)
            }
            ready.get()
        }

    protected fun dispatchScreenTouch(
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
