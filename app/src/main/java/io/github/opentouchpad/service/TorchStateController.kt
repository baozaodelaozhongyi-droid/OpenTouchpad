package io.github.opentouchpad.service

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Handler
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.R
import io.github.opentouchpad.resolveTorchMonitoringMode
import io.github.opentouchpad.shouldMonitorTorchNow

internal data class TorchCameraInfo(
    val id: String,
    val hasFlash: Boolean,
    val isBackFacing: Boolean,
)

internal interface TorchPlatform {
    fun listCameras(): List<TorchCameraInfo>?
    fun registerTorchCallback(
        onModeChanged: (cameraId: String, enabled: Boolean) -> Unit,
        onModeUnavailable: (cameraId: String) -> Unit,
    ): Boolean
    fun unregisterTorchCallback()
    fun setTorchMode(cameraId: String, enabled: Boolean): Boolean
    fun getString(resId: Int): String
}

internal class AndroidTorchPlatform(
    private val context: Context,
    private val handler: Handler,
) : TorchPlatform {
    private var activeCallback: CameraManager.TorchCallback? = null

    private fun cameraManager(): CameraManager? =
        context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager

    override fun listCameras(): List<TorchCameraInfo>? {
        val cm = cameraManager() ?: return null
        val ids = runCatching { cm.cameraIdList }.getOrNull() ?: return null
        return ids.mapNotNull { id ->
            val chars = runCatching { cm.getCameraCharacteristics(id) }.getOrNull() ?: return@mapNotNull null
            TorchCameraInfo(
                id = id,
                hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true,
                isBackFacing = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK,
            )
        }
    }

    override fun registerTorchCallback(
        onModeChanged: (cameraId: String, enabled: Boolean) -> Unit,
        onModeUnavailable: (cameraId: String) -> Unit,
    ): Boolean {
        val cm = cameraManager() ?: return false
        val cb = object : CameraManager.TorchCallback() {
            override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                onModeChanged(cameraId, enabled)
            }

            override fun onTorchModeUnavailable(cameraId: String) {
                onModeUnavailable(cameraId)
            }
        }
        return runCatching {
            cm.registerTorchCallback(cb, handler)
            activeCallback = cb
            true
        }.getOrDefault(false)
    }

    override fun unregisterTorchCallback() {
        val cb = activeCallback ?: return
        runCatching { cameraManager()?.unregisterTorchCallback(cb) }
        activeCallback = null
    }

    override fun setTorchMode(cameraId: String, enabled: Boolean): Boolean {
        val cm = cameraManager() ?: return false
        return runCatching {
            cm.setTorchMode(cameraId, enabled)
            true
        }.getOrDefault(false)
    }

    override fun getString(resId: Int): String = context.getString(resId)
}

/**
 * 按需管理手电筒状态监听与开关切换：
 * - 未绑定手电筒动作或息屏时零 cameraserver 监听与唤醒；
 * - 仅在环形快捷工具栏里存在时，仅菜单打开瞬间注册、关闭即注销；
 * - 直接绑定到面板按键或悬浮球手势时，亮屏保持同步、息屏自动注销。
 */
internal class TorchStateController internal constructor(
    private val platform: TorchPlatform,
    private val onToast: (String) -> Unit,
    private val onTorchStateChanged: ((Boolean) -> Unit)? = null,
) {
    constructor(
        context: Context,
        handler: Handler,
        onToast: (String) -> Unit,
        onTorchStateChanged: ((Boolean) -> Unit)? = null,
    ) : this(AndroidTorchPlatform(context, handler), onToast, onTorchStateChanged)

    private var torchCameraId: String? = null
    private var torchEnabled: Boolean = false
    private var torchCallbackRegistered: Boolean = false

    val isCallbackRegistered: Boolean get() = torchCallbackRegistered
    val isTorchEnabled: Boolean get() = torchEnabled

    private fun handleTorchModeChanged(cameraId: String, enabled: Boolean) {
        if (torchCameraId == null || cameraId == torchCameraId) {
            torchCameraId = cameraId
            val changed = torchEnabled != enabled
            torchEnabled = enabled
            if (changed) {
                onTorchStateChanged?.invoke(enabled)
            }
        }
    }

    private fun handleTorchModeUnavailable(cameraId: String) {
        if (cameraId == torchCameraId) {
            val changed = torchEnabled
            torchEnabled = false
            if (changed) {
                onTorchStateChanged?.invoke(false)
            }
        }
    }

    private fun findFlashCameraId(): String? {
        var fallbackId: String? = null
        val cameras = platform.listCameras() ?: return null
        for (cam in cameras) {
            if (!cam.hasFlash) continue
            if (fallbackId == null) fallbackId = cam.id
            if (cam.isBackFacing) {
                return cam.id
            }
        }
        return fallbackId
    }

    private fun registerTorchCallbackIfNeeded() {
        if (torchCallbackRegistered) return
        if (torchCameraId == null) {
            torchCameraId = findFlashCameraId()
        }
        if (torchCameraId == null) return
        if (platform.registerTorchCallback(::handleTorchModeChanged, ::handleTorchModeUnavailable)) {
            torchCallbackRegistered = true
        }
    }

    private fun unregisterTorchCallbackIfNeeded() {
        if (!torchCallbackRegistered) return
        platform.unregisterTorchCallback()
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
        val cameraId = torchCameraId ?: findFlashCameraId()?.also { torchCameraId = it }
        if (cameraId == null) {
            onToast(platform.getString(R.string.flashlight_unavailable))
            return
        }
        syncBeforeToggle()
        val nextEnabled = !torchEnabled
        val ok = platform.setTorchMode(cameraId, nextEnabled)
        if (ok) {
            val changed = torchEnabled != nextEnabled
            torchEnabled = nextEnabled
            if (changed) {
                onTorchStateChanged?.invoke(nextEnabled)
            }
        } else {
            onToast(platform.getString(R.string.flashlight_busy))
        }
    }

    fun destroy() {
        unregisterTorchCallbackIfNeeded()
        torchCameraId = null
        torchEnabled = false
    }
}
