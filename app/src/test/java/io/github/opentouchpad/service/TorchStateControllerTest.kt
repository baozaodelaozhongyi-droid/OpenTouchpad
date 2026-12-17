package io.github.opentouchpad.service

import io.github.opentouchpad.PadAction
import io.github.opentouchpad.Prefs
import io.github.opentouchpad.R
import io.github.opentouchpad.StrictFakeSharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TorchStateControllerTest {

    private class FakeTorchPlatform(
        var cameras: List<TorchCameraInfo>? = listOf(
            TorchCameraInfo(id = "front", hasFlash = true, isBackFacing = false),
            TorchCameraInfo(id = "back", hasFlash = true, isBackFacing = true),
        ),
    ) : TorchPlatform {
        var registerReturns = true
        var setTorchReturns = true
        var registerCalls = 0
        var unregisterCalls = 0
        val setCalls = mutableListOf<Pair<String, Boolean>>()
        var onChanged: ((String, Boolean) -> Unit)? = null
        var onUnavailable: ((String) -> Unit)? = null

        override fun listCameras(): List<TorchCameraInfo>? = cameras

        override fun registerTorchCallback(
            onModeChanged: (cameraId: String, enabled: Boolean) -> Unit,
            onModeUnavailable: (cameraId: String) -> Unit,
        ): Boolean {
            registerCalls++
            if (!registerReturns) return false
            onChanged = onModeChanged
            onUnavailable = onModeUnavailable
            return true
        }

        override fun unregisterTorchCallback() {
            unregisterCalls++
            onChanged = null
            onUnavailable = null
        }

        override fun setTorchMode(cameraId: String, enabled: Boolean): Boolean {
            setCalls += cameraId to enabled
            return setTorchReturns
        }

        override fun getString(resId: Int): String = when (resId) {
            R.string.flashlight_unavailable -> "flashlight_unavailable"
            R.string.flashlight_busy -> "flashlight_busy"
            else -> "res:$resId"
        }
    }

    @Test
    fun prefersBackFlashCameraFallsBackToAnyFlashAndReportsUnavailableOrBusy() {
        // Back camera preferred over earlier front flash camera
        val platform = FakeTorchPlatform()
        val toasts = mutableListOf<String>()
        val states = mutableListOf<Boolean>()
        val controller = TorchStateController(
            platform = platform,
            onToast = { toasts += it },
            onTorchStateChanged = { states += it },
        )

        var synced = 0
        controller.toggle { synced++ }
        assertEquals(1, synced)
        assertEquals(listOf("back" to true), platform.setCalls)
        assertTrue(controller.isTorchEnabled)
        assertEquals(listOf(true), states)

        // Toggle off
        controller.toggle { synced++ }
        assertEquals(listOf("back" to true, "back" to false), platform.setCalls)
        assertFalse(controller.isTorchEnabled)
        assertEquals(listOf(true, false), states)

        // Busy error reports toast and leaves state untouched
        platform.setTorchReturns = false
        controller.toggle {}
        assertFalse(controller.isTorchEnabled)
        assertEquals(listOf("flashlight_busy"), toasts)

        // Fallback to non-back flash when no back camera has flash
        val fallbackPlatform = FakeTorchPlatform(
            cameras = listOf(
                TorchCameraInfo("no_flash", hasFlash = false, isBackFacing = true),
                TorchCameraInfo("front_flash", hasFlash = true, isBackFacing = false),
            ),
        )
        val fallbackController = TorchStateController(fallbackPlatform, onToast = { toasts += it })
        fallbackController.toggle {}
        assertEquals(listOf("front_flash" to true), fallbackPlatform.setCalls)

        // No flash camera / null camera list reports unavailable
        val noFlashPlatform = FakeTorchPlatform(
            cameras = listOf(TorchCameraInfo("cam0", hasFlash = false, isBackFacing = true)),
        )
        val noFlashToasts = mutableListOf<String>()
        TorchStateController(noFlashPlatform, onToast = { noFlashToasts += it }).toggle {}
        assertEquals(listOf("flashlight_unavailable"), noFlashToasts)

        noFlashPlatform.cameras = null
        TorchStateController(noFlashPlatform, onToast = { noFlashToasts += it }).toggle {}
        assertEquals(listOf("flashlight_unavailable", "flashlight_unavailable"), noFlashToasts)
    }

    @Test
    fun syncSubscriptionTracksBindingsScreenStateRadialOpenCallbacksAndDestroy() {
        val platform = FakeTorchPlatform()
        val states = mutableListOf<Boolean>()
        val controller = TorchStateController(
            platform = platform,
            onToast = {},
            onTorchStateChanged = { states += it },
        )
        val hotPrefs = HotPrefsCache()

        // Unbound -> never registers
        controller.syncSubscription(
            active = true,
            screenOff = false,
            radialQuickToolsOpen = false,
            activeTouchpadButtons = listOf(PadAction.HOME, PadAction.BACK),
            hotPrefs = hotPrefs,
        )
        assertFalse(controller.isCallbackRegistered)
        assertEquals(0, platform.registerCalls)

        // Direct binding on touchpad + screen on -> registers once
        controller.syncSubscription(
            active = true,
            screenOff = false,
            radialQuickToolsOpen = false,
            activeTouchpadButtons = listOf(PadAction.FLASHLIGHT),
            hotPrefs = hotPrefs,
        )
        assertTrue(controller.isCallbackRegistered)
        assertEquals(1, platform.registerCalls)

        // Repeating sync while already registered is idempotent
        controller.syncSubscription(
            active = true,
            screenOff = false,
            radialQuickToolsOpen = false,
            activeTouchpadButtons = listOf(PadAction.FLASHLIGHT),
            hotPrefs = hotPrefs,
        )
        assertEquals(1, platform.registerCalls)

        // External camera callback syncs enabled/unavailable and ignores unrelated cameraId
        platform.onChanged?.invoke("front", true)
        assertFalse(controller.isTorchEnabled)
        platform.onChanged?.invoke("back", true)
        assertTrue(controller.isTorchEnabled)
        assertEquals(listOf(true), states)
        platform.onChanged?.invoke("back", true) // duplicate -> no extra callback
        assertEquals(listOf(true), states)
        platform.onUnavailable?.invoke("front") // unrelated camera ignored
        assertTrue(controller.isTorchEnabled)
        platform.onUnavailable?.invoke("back")
        assertFalse(controller.isTorchEnabled)
        assertEquals(listOf(true, false), states)

        // Screen off -> unregisters cleanly
        controller.syncSubscription(
            active = true,
            screenOff = true,
            radialQuickToolsOpen = false,
            activeTouchpadButtons = listOf(PadAction.FLASHLIGHT),
            hotPrefs = hotPrefs,
        )
        assertFalse(controller.isCallbackRegistered)
        assertEquals(1, platform.unregisterCalls)

        // Radial-only flashlight: registers ONLY when radial quick tools open
        val radialPrefs = Prefs(StrictFakeSharedPreferences()).apply {
            ballRadialSlotCount = 4
            setBallRadialSlotAction(0, PadAction.FLASHLIGHT)
            setBallRadialSlotAction(1, PadAction.HOME)
            setBallRadialSlotAction(2, PadAction.BACK)
            setBallRadialSlotAction(3, PadAction.RECENTS)
        }
        hotPrefs.refreshAll(radialPrefs)
        controller.syncSubscription(
            active = true,
            screenOff = false,
            radialQuickToolsOpen = false,
            activeTouchpadButtons = listOf(PadAction.QUICK_TOOLS),
            hotPrefs = hotPrefs,
        )
        assertFalse(controller.isCallbackRegistered)

        controller.syncSubscription(
            active = true,
            screenOff = false,
            radialQuickToolsOpen = true,
            activeTouchpadButtons = listOf(PadAction.QUICK_TOOLS),
            hotPrefs = hotPrefs,
        )
        assertTrue(controller.isCallbackRegistered)

        // Inactive service -> unregisters
        controller.syncSubscription(
            active = false,
            screenOff = false,
            radialQuickToolsOpen = true,
            activeTouchpadButtons = listOf(PadAction.FLASHLIGHT),
            hotPrefs = hotPrefs,
        )
        assertFalse(controller.isCallbackRegistered)

        // Re-register then destroy clears state & unregisters
        controller.syncSubscription(
            active = true,
            screenOff = false,
            radialQuickToolsOpen = false,
            activeTouchpadButtons = listOf(PadAction.FLASHLIGHT),
            hotPrefs = hotPrefs,
        )
        platform.onChanged?.invoke("back", true)
        assertTrue(controller.isTorchEnabled)
        controller.destroy()
        assertFalse(controller.isCallbackRegistered)
        assertFalse(controller.isTorchEnabled)
    }
}
