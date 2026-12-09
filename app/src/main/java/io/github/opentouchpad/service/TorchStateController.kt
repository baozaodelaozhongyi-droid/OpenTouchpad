package io.github.opentouchpad.service

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Handler
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.R
import io.github.opentouchpad.resolveTorchMonitoringMode
import io.github.opentouchpad.shouldMonitorTorchNow

/**
 * 按需管理手电筒状态监听与开关切换：
 * - 未绑定手电筒动作或息屏时零 cameraserver 监听与唤醒；
 * - 仅在环形快捷工具栏里存在时，仅菜单打开瞬间注册、关闭即注销；
 * - 直接绑定到面板按键或悬浮球手势时，亮屏保持同步、息屏自动注销。
 */
internal class TorchStateController(
    private val context: Context,
    private val handler: Handler,
    private val onToast: (String) -> Unit,
    private val onTorchStateChanged: ((Boolean) -> Unit)? = null,
) {
    private var torchCameraId: String? = null
    private var torchEnabled: Boolean = false
    private var torchCallbackRegistered: Boolean = false

    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            if (torchCameraId == null || cameraId == torchCameraId) {
                torchCameraId = cameraId
                val changed = torchEnabled != enabled
                torchEnabled = enabled
                if (changed) {
                    onTorchStateChanged?.invoke(enabled)
                }
            }
        }

        override fun onTorchModeUnavailable(cameraId: String) {
            if (cameraId == torchCameraId) {
                val changed = torchEnabled
                torchEnabled = false
                if (changed) {
                    onTorchStateChanged?.invoke(false)
                }
            }
        }
    }

    private fun findFlashCameraId(cm: CameraManager): String? {
        var fallbackId: String? = null
        val ids = runCatching { cm.cameraIdList }.getOrNull() ?: return null
        for (id in ids) {
            val chars = runCatching { cm.getCameraCharacteristics(id) }.getOrNull() ?: continue
            val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            if (!hasFlash) continue
            if (fallbackId == null) fallbackId = id
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            if (facing == CameraCharacteristics.LENS_FACING_BACK) {
                return id
            }
        }
        return fallbackId
    }

    private fun registerTorchCallbackIfNeeded() {
        if (torchCallbackRegistered) return
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
        if (torchCameraId == null) {
            torchCameraId = findFlashCameraId(cm)
        }
        if (torchCameraId == null) return
        runCatching {
            cm.registerTorchCallback(torchCallback, handler)
            torchCallbackRegistered = true
        }
    }

    private fun unregisterTorchCallbackIfNeeded() {
        if (!torchCallbackRegistered) return
        runCatching {
            (context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager)?.unregisterTorchCallback(torchCallback)
        }
        torchCallbackRegistered = false
    }

    fun syncSubscription(
        active: Boolean,
        screenOff: Boolean,
        radialQuickToolsOpen: Boolean,
        activeTouchpadButtons: List<PadAction>,
        hotPrefs: HotPrefsCache,
    ) {
        if (!active) {
            unregisterTorchCallbackIfNeeded()
            return
        }
        val ballDirectActions = hotPrefs.collectBallDirectActions()
        val radialMenuReachable = radialQuickToolsOpen ||
            PadAction.QUICK_TOOLS in activeTouchpadButtons ||
            (hotPrefs.ballGesturesEnabled && PadAction.QUICK_TOOLS in ballDirectActions)
        val mode = resolveTorchMonitoringMode(
            touchpadButtons = activeTouchpadButtons,
            ballGesturesEnabled = hotPrefs.ballGesturesEnabled,
            ballDirectActions = ballDirectActions,
            radialSlotActions = hotPrefs.ballRadialSlotActions,
            radialMenuReachable = radialMenuReachable,
        )
        val shouldMonitor = shouldMonitorTorchNow(
            mode = mode,
            screenOff = screenOff,
            radialQuickToolsOpen = radialQuickToolsOpen,
        )
        if (shouldMonitor) {
            registerTorchCallbackIfNeeded()
        } else {
            unregisterTorchCallbackIfNeeded()
        }
    }

    fun toggle(syncBeforeToggle: () -> Unit) {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        if (cm == null) {
            onToast(context.getString(R.string.flashlight_unavailable))
            return
        }
        val cameraId = torchCameraId ?: findFlashCameraId(cm)?.also { torchCameraId = it }
        if (cameraId == null) {
            onToast(context.getString(R.string.flashlight_unavailable))
            return
        }
        syncBeforeToggle()
        val nextEnabled = !torchEnabled
        val ok = runCatching {
            cm.setTorchMode(cameraId, nextEnabled)
            true
        }.getOrDefault(false)
        if (ok) {
            val changed = torchEnabled != nextEnabled
            torchEnabled = nextEnabled
            if (changed) {
                onTorchStateChanged?.invoke(nextEnabled)
            }
        } else {
            onToast(context.getString(R.string.flashlight_busy))
        }
    }

    fun destroy() {
        unregisterTorchCallbackIfNeeded()
        torchCameraId = null
        torchEnabled = false
    }
}
