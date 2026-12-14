package io.github.opentouchpad

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast

/**
 * 接收来自通知栏快捷操作及保活恢复闹钟的广播。
 */
class TouchpadActionReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_TOGGLE_PANEL = "io.github.opentouchpad.ACTION_TOGGLE_PANEL"
        const val ACTION_RECONNECT_ACCESSIBILITY = "io.github.opentouchpad.ACTION_RECONNECT_ACCESSIBILITY"
        const val ACTION_DISABLE_FORCE_KEEP_ALIVE = "io.github.opentouchpad.ACTION_DISABLE_FORCE_KEEP_ALIVE"
        const val ACTION_ENSURE_KEEP_ALIVE = "io.github.opentouchpad.ACTION_ENSURE_KEEP_ALIVE"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val appCtx = context.applicationContext
        val mainHandler = Handler(Looper.getMainLooper())

        when (action) {
            ACTION_TOGGLE_PANEL -> {
                val service = TouchpadService.instance
                if (service != null) {
                    service.toggleMinimize()
                } else {
                    reconnectOrOpenSettings(appCtx, mainHandler)
                }
            }
            ACTION_RECONNECT_ACCESSIBILITY -> {
                if (TouchpadService.instance != null) {
                    KeepAliveService.sync(appCtx)
                    TouchpadTileService.requestTileUpdate(appCtx)
                } else {
                    reconnectOrOpenSettings(appCtx, mainHandler)
                }
            }
            ACTION_DISABLE_FORCE_KEEP_ALIVE -> {
                Prefs(appCtx).forceKeepAccessibility = false
                AccessibilityKeepAlive.pauseGuardHeal()
                KeepAliveService.sync(appCtx)
                Toast.makeText(appCtx, R.string.keepalive_guard_paused_toast, Toast.LENGTH_SHORT).show()
            }
            ACTION_ENSURE_KEEP_ALIVE -> {
                val prefs = Prefs(appCtx)
                if (prefs.keepAliveNotification || prefs.forceKeepAccessibility) {
                    KeepAliveService.startAndCheckWatchdog(appCtx)
                }
            }
        }
    }

    private fun reconnectOrOpenSettings(appCtx: Context, mainHandler: Handler) {
        if (AccessibilityKeepAlive.hasWriteSecureSettings(appCtx)) {
            Toast.makeText(appCtx, R.string.keepalive_reconnecting_toast, Toast.LENGTH_SHORT).show()
            val pendingResult = goAsync()
            var finished = false
            val finishOnce = Runnable {
                if (!finished) {
                    finished = true
                    runCatching { pendingResult.finish() }
                }
            }
            mainHandler.postDelayed(finishOnce, 1_000L)
            AccessibilityKeepAlive.healNow(appCtx, bypassCircuitBreaker = true) {
                KeepAliveService.sync(appCtx)
                TouchpadTileService.requestTileUpdate(appCtx)
                mainHandler.removeCallbacks(finishOnce)
                finishOnce.run()
            }
            KeepAliveService.sync(appCtx)
        } else {
            KeepAliveService.sync(appCtx)
            runCatching {
                appCtx.startActivity(
                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    },
                )
            }
        }
    }
}
