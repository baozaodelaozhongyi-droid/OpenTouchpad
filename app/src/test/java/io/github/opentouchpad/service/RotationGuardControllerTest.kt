package io.github.opentouchpad.service

import android.content.pm.ActivityInfo
import android.view.Surface
import android.view.WindowManager
import io.github.opentouchpad.R
import io.github.opentouchpad.ScreenRotationLockMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RotationGuardControllerTest {

    private class FakeRotationHost(
        var landscape: Boolean = false,
        var autoHideLandscape: Boolean = true,
    ) : RotationGuardHost {
        override val windowManager: WindowManager? = null
        val modeChangedCalls = mutableListOf<Boolean>()
        val toasts = mutableListOf<String>()

        override fun isLandscape(): Boolean = landscape
        override fun isAutoHideLandscapeEnabled(): Boolean = autoHideLandscape
        override fun onRotationModeChanged(releasedForcedLandscape: Boolean) {
            modeChangedCalls += releasedForcedLandscape
        }
        override fun showToast(message: String) {
            toasts += message
        }
    }

    private class FakeRotationPlatform : RotationGuardPlatform {
        var displayRotation: Int = Surface.ROTATION_0
        var overlayPermission: Boolean = true
        var wmAvailable: Boolean = true
        var guardAttached: Boolean = false
        var addSucceeds: Boolean = true
        var updateSucceeds: Boolean = true
        var openSettingsCalls: Int = 0
        var removeImmediateCalls: Int = 0
        var removeNormalCalls: Int = 0
        val appliedOrientations = mutableListOf<Int>()

        override fun currentDisplayRotation(): Int = displayRotation
        override fun canDrawOverlays(): Boolean = overlayPermission
        override fun openOverlayPermissionSettings() { openSettingsCalls++ }
        override fun hasWindowManager(): Boolean = wmAvailable
        override fun hasGuardView(): Boolean = guardAttached
        override fun addGuardView(screenOrientation: Int): Boolean {
            if (!addSucceeds) return false
            guardAttached = true
            appliedOrientations += screenOrientation
            return true
        }
        override fun updateGuardView(screenOrientation: Int): Boolean {
            if (!updateSucceeds) return false
            appliedOrientations += screenOrientation
            return true
        }
        override fun removeGuardView(immediate: Boolean) {
            if (immediate) removeImmediateCalls++ else removeNormalCalls++
            guardAttached = false
        }
        override fun getString(resId: Int): String = when (resId) {
            R.string.rotation_mode_system -> "system"
            R.string.rotation_mode_portrait -> "portrait"
            R.string.rotation_mode_landscape -> "landscape"
            R.string.rotation_mode_reverse_portrait -> "reverse_portrait"
            R.string.rotation_mode_reverse_landscape -> "reverse_landscape"
            R.string.rotation_mode_full_sensor -> "full_sensor"
            R.string.rotation_needs_overlay_permission -> "needs_perm"
            else -> "res:$resId"
        }
    }

    @Test
    fun appliesAllRotationModesUpdatesExistingWindowAndReleasesForcedLandscape() {
        val host = FakeRotationHost(landscape = false, autoHideLandscape = true)
        val platform = FakeRotationPlatform()
        val controller = RotationGuardController(host, platform)

        assertFalse(controller.isForced)
        assertEquals(ScreenRotationLockMode.SYSTEM, controller.activeRotationLockMode)

        val expectedMap = listOf(
            ScreenRotationLockMode.PORTRAIT to (ActivityInfo.SCREEN_ORIENTATION_PORTRAIT to "portrait"),
            ScreenRotationLockMode.LANDSCAPE to (ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE to "landscape"),
            ScreenRotationLockMode.REVERSE_PORTRAIT to (ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT to "reverse_portrait"),
            ScreenRotationLockMode.REVERSE_LANDSCAPE to (ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE to "reverse_landscape"),
            ScreenRotationLockMode.FULL_SENSOR to (ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR to "full_sensor"),
        )
        for ((mode, pair) in expectedMap) {
            controller.applyRotationLockMode(mode)
            assertEquals(mode, controller.activeRotationLockMode)
            assertTrue(controller.isForced)
            assertTrue(controller.hasGuardWindowForTest)
            assertEquals(pair.first, platform.appliedOrientations.last())
            assertEquals(pair.second, host.toasts.last())
            assertFalse(host.modeChangedCalls.last())
        }

        // Switching to SYSTEM while in landscape + autoHideLandscape signals releasedForcedLandscape = true
        host.landscape = true
        controller.applyRotationLockMode(ScreenRotationLockMode.SYSTEM)
        assertFalse(controller.isForced)
        assertFalse(controller.hasGuardWindowForTest)
        assertTrue(host.modeChangedCalls.last())
        assertEquals("system", host.toasts.last())

        // Calling SYSTEM again when already SYSTEM reports releasedForcedLandscape = false
        controller.applyRotationLockMode(ScreenRotationLockMode.SYSTEM)
        assertFalse(host.modeChangedCalls.last())
    }

    @Test
    fun handlesPermissionDenialUpdateRetryFallbackRollbackClockwiseAndDestroy() {
        val host = FakeRotationHost()
        val platform = FakeRotationPlatform()
        val controller = RotationGuardController(host, platform)

        // Missing overlay permission opens settings & shows toast without locking
        platform.overlayPermission = false
        controller.applyRotationLockMode(ScreenRotationLockMode.LANDSCAPE)
        assertEquals(ScreenRotationLockMode.SYSTEM, controller.activeRotationLockMode)
        assertEquals(1, platform.openSettingsCalls)
        assertEquals(listOf("needs_perm"), host.toasts)

        // Missing WindowManager exits safely
        platform.overlayPermission = true
        platform.wmAvailable = false
        controller.applyRotationLockMode(ScreenRotationLockMode.LANDSCAPE)
        assertEquals(ScreenRotationLockMode.SYSTEM, controller.activeRotationLockMode)

        // addGuardView failure rolls back mode
        platform.wmAvailable = true
        platform.addSucceeds = false
        controller.applyRotationLockMode(ScreenRotationLockMode.PORTRAIT)
        assertEquals(ScreenRotationLockMode.SYSTEM, controller.activeRotationLockMode)
        assertFalse(controller.hasGuardWindowForTest)

        // Successful initial add, then update fails -> removes and re-adds guard window cleanly
        platform.addSucceeds = true
        controller.rotateClockwise() // display rotation 0 -> next clockwise is LANDSCAPE
        assertEquals(ScreenRotationLockMode.LANDSCAPE, controller.activeRotationLockMode)
        assertTrue(controller.hasGuardWindowForTest)

        platform.updateSucceeds = false
        controller.applyRotationLockMode(ScreenRotationLockMode.REVERSE_PORTRAIT)
        assertEquals(ScreenRotationLockMode.REVERSE_PORTRAIT, controller.activeRotationLockMode)
        assertEquals(1, platform.removeNormalCalls)
        assertTrue(controller.hasGuardWindowForTest)

        // Both update & fallback add fail after removing existing guard window -> mode resets to SYSTEM
        // so state matches the absent window and host is notified.
        host.landscape = true
        host.autoHideLandscape = true
        val modeCallsBeforeFail = host.modeChangedCalls.size
        platform.addSucceeds = false
        controller.applyRotationLockMode(ScreenRotationLockMode.FULL_SENSOR)
        assertEquals(ScreenRotationLockMode.SYSTEM, controller.activeRotationLockMode)
        assertFalse(controller.isForced)
        assertFalse(controller.hasGuardWindowForTest)
        assertEquals(modeCallsBeforeFail + 1, host.modeChangedCalls.size)
        assertTrue(host.modeChangedCalls.last())

        // Re-lock and destroy removes immediately and resets to SYSTEM
        platform.addSucceeds = true
        platform.updateSucceeds = true
        controller.applyRotationLockMode(ScreenRotationLockMode.PORTRAIT)
        assertTrue(controller.hasGuardWindowForTest)
        controller.destroy()
        assertEquals(1, platform.removeImmediateCalls)
        assertEquals(ScreenRotationLockMode.SYSTEM, controller.activeRotationLockMode)
    }
}
