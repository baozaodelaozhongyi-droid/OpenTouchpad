package io.github.opentouchpad

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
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

        when (action) {
            ACTION_TOGGLE_PANEL, ACTION_RECONNECT_ACCESSIBILITY -> {
                when (AccessibilityKeepAlive.manualAction(appCtx)) {
                    AccessibilityAction.CONNECTED -> {
                        if (action == ACTION_TOGGLE_PANEL) {
                            TouchpadService.instance?.toggleMinimize()
                        } else {
                            KeepAliveService.sync(appCtx)
                            TouchpadTileService.requestTileUpdate(appCtx)
                        }
                    }
                    AccessibilityAction.RECONNECT -> reconnect(appCtx)
                    AccessibilityAction.OPEN_SETTINGS -> openSettings(appCtx)
                }
            }
            ACTION_DISABLE_FORCE_KEEP_ALIVE -> {
                Prefs(appCtx).forceKeepAccessibility = false
                AccessibilityKeepAlive.clearPersistedSelfRemoveIntent(appCtx)
                AccessibilityKeepAlive.pauseGuardHeal()
                KeepAliveService.sync(appCtx)
                Toast.makeText(appCtx, R.string.keepalive_guard_paused_toast, Toast.LENGTH_SHORT).show()
            }
            ACTION_ENSURE_KEEP_ALIVE -> {
                val prefs = Prefs(appCtx)
                val hasPendingRecovery = AccessibilityKeepAlive.hasActivePersistedSelfRemoveIntent(appCtx)
                if (prefs.keepAliveNotification || prefs.forceKeepAccessibility || hasPendingRecovery) {
                    KeepAliveService.startAndCheckWatchdog(appCtx, receiver = this)
                }
            }
        }
    }

    private fun reconnect(appCtx: Context) {
        Toast.makeText(appCtx, R.string.keepalive_reconnecting_toast, Toast.LENGTH_SHORT).show()
        KeepAliveService.runFallbackHealForReceiver(
            appCtx = appCtx,
            receiver = this,
            bypassCircuitBreaker = true,
            onComplete = { KeepAliveService.sync(appCtx) },
        )
        KeepAliveService.sync(appCtx)
    }

    private fun openSettings(appCtx: Context) {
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
