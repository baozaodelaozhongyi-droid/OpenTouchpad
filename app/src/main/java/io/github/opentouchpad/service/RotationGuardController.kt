package io.github.opentouchpad.service

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.WindowManager
import io.github.opentouchpad.R
import io.github.opentouchpad.ScreenRotationLockMode
import io.github.opentouchpad.nextClockwiseRotationMode

internal interface RotationGuardHost {
    val windowManager: WindowManager?
    fun isLandscape(): Boolean
    fun isAutoHideLandscapeEnabled(): Boolean
    fun onRotationModeChanged(releasedForcedLandscape: Boolean)
    fun showToast(message: String)
}

/**
 * 全局屏幕方向锁定控制器：
 * - 通过 0x0 不可触摸的 TYPE_APPLICATION_OVERLAY 哨兵窗口强制应用全局方向策略；
 * - 严格不设置 FLAG_HARDWARE_ACCELERATED，避免为空哨兵窗分配 GPU Surface。
 */
internal class RotationGuardController(
    private val context: Context,
    private val host: RotationGuardHost,
) {
    var activeRotationLockMode: ScreenRotationLockMode = ScreenRotationLockMode.SYSTEM
        private set

    private var rotationGuardView: View? = null

    val isForced: Boolean
        get() = activeRotationLockMode != ScreenRotationLockMode.SYSTEM

    fun currentDisplayRotation(): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { context.display?.rotation }.getOrNull()?.let { return it }
        }
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        return runCatching { dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation }
            .getOrNull() ?: Surface.ROTATION_0
    }

    fun rotateClockwise() {
        val next = nextClockwiseRotationMode(activeRotationLockMode, currentDisplayRotation())
        applyRotationLockMode(next)
    }

    fun removeRotationGuardView(immediate: Boolean = false) {
        val wm = host.windowManager
        rotationGuardView?.let { v ->
            if (wm != null) {
                if (immediate) {
                    runCatching { wm.removeViewImmediate(v) }.onFailure { runCatching { wm.removeView(v) } }
                } else {
                    runCatching { wm.removeView(v) }
                }
            }
        }
        rotationGuardView = null
    }

    fun applyRotationLockMode(mode: ScreenRotationLockMode) {
        if (mode == ScreenRotationLockMode.SYSTEM) {
            val wasForced = activeRotationLockMode != ScreenRotationLockMode.SYSTEM
            removeRotationGuardView()
            activeRotationLockMode = ScreenRotationLockMode.SYSTEM
            val releasedForcedLandscape = wasForced && host.isLandscape() && host.isAutoHideLandscapeEnabled()
            host.onRotationModeChanged(releasedForcedLandscape)
            host.showToast(context.getString(R.string.rotation_mode_system))
            return
        }
        if (!Settings.canDrawOverlays(context)) {
            host.showToast(context.getString(R.string.rotation_needs_overlay_permission))
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            return
        }
        val wm = host.windowManager ?: return
        val targetOrientation = when (mode) {
            ScreenRotationLockMode.PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            ScreenRotationLockMode.LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            ScreenRotationLockMode.REVERSE_PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
            ScreenRotationLockMode.REVERSE_LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
            ScreenRotationLockMode.FULL_SENSOR -> ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
            ScreenRotationLockMode.SYSTEM -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        val lp = WindowManager.LayoutParams(
            0,
            0,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            @SuppressLint("RtlHardcoded")
            val topLeft = Gravity.TOP or Gravity.LEFT
            gravity = topLeft
            screenOrientation = targetOrientation
        }
        val previousMode = activeRotationLockMode
        activeRotationLockMode = mode
        val existing = rotationGuardView
        val applied = if (existing == null) {
            val guard = View(context)
            runCatching {
                wm.addView(guard, lp)
                rotationGuardView = guard
                true
            }.getOrDefault(false)
        } else {
            runCatching {
                wm.updateViewLayout(existing, lp)
                true
            }.getOrElse {
                removeRotationGuardView()
                val guard = View(context)
                runCatching {
                    wm.addView(guard, lp)
                    rotationGuardView = guard
                    true
                }.getOrDefault(false)
            }
        }
        if (!applied) {
            activeRotationLockMode = previousMode
            return
        }
        host.onRotationModeChanged(releasedForcedLandscape = false)
        val toastRes = when (mode) {
            ScreenRotationLockMode.PORTRAIT -> R.string.rotation_mode_portrait
            ScreenRotationLockMode.LANDSCAPE -> R.string.rotation_mode_landscape
            ScreenRotationLockMode.REVERSE_PORTRAIT -> R.string.rotation_mode_reverse_portrait
            ScreenRotationLockMode.REVERSE_LANDSCAPE -> R.string.rotation_mode_reverse_landscape
            ScreenRotationLockMode.FULL_SENSOR -> R.string.rotation_mode_full_sensor
            ScreenRotationLockMode.SYSTEM -> R.string.rotation_mode_system
        }
        host.showToast(context.getString(toastRes))
    }

    fun destroy() {
        removeRotationGuardView(immediate = true)
        activeRotationLockMode = ScreenRotationLockMode.SYSTEM
    }
}
