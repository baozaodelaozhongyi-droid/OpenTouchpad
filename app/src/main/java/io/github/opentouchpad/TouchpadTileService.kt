package io.github.opentouchpad

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast

/**
 * Quick Settings tile for toggling the touchpad panel or reconnecting the accessibility service
 * in one tap directly from the notification shade.
 */
class TouchpadTileService : TileService() {

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val appCtx = applicationContext
        when (AccessibilityKeepAlive.manualAction(appCtx)) {
            AccessibilityAction.CONNECTED -> {
                TouchpadService.instance?.toggleMinimize()
                refreshTile()
            }
            AccessibilityAction.RECONNECT -> {
                Toast.makeText(appCtx, R.string.keepalive_reconnecting_toast, Toast.LENGTH_SHORT).show()
                AccessibilityKeepAlive.healNow(appCtx, bypassCircuitBreaker = true) {
                    mainHandler.postDelayed({ refreshTile() }, 400L)
                }
                KeepAliveService.sync(appCtx)
                refreshTile()
            }
            AccessibilityAction.OPEN_SETTINGS -> openAccessibilitySettings()
        }
    }

    // API 34+ uses the PendingIntent overload; the Intent overload is retained strictly for API 26-33.
    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openAccessibilitySettings() {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            runCatching { startActivityAndCollapse(pi) }
        } else {
            @Suppress("DEPRECATION")
            runCatching { startActivityAndCollapse(intent) }
        }
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val prefs = Prefs(this)
        val state = AccessibilityKeepAlive.getRunState(this)
        val running = state == AccessibilityRunState.RUNNING

        tile.label = getString(R.string.tile_label)
        tile.state = if (running && !prefs.minimized) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when {
                running && !prefs.minimized -> getString(R.string.tile_state_running)
                running && prefs.minimized -> getString(R.string.tile_state_minimized)
                state == AccessibilityRunState.ZOMBIE -> getString(R.string.tile_state_disconnected)
                state == AccessibilityRunState.UNKNOWN -> getString(R.string.accessibility_state_unknown)
                else -> getString(R.string.tile_state_disabled)
            }
        }
        tile.updateTile()
    }

    companion object {
        fun requestTileUpdate(context: Context) {
            runCatching {
                val appCtx = context.applicationContext
                requestListeningState(appCtx, ComponentName(appCtx, TouchpadTileService::class.java))
            }
        }
    }
}
