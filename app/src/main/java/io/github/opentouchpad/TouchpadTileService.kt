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

internal data class TouchpadTilePresentation(
    val active: Boolean,
    val subtitleRes: Int,
)

internal fun resolveTouchpadTilePresentation(
    state: AccessibilityRunState,
    minimized: Boolean,
): TouchpadTilePresentation {
    val running = state == AccessibilityRunState.RUNNING
    val subtitleRes = when {
        running && !minimized -> R.string.tile_state_running
        running && minimized -> R.string.tile_state_minimized
        state == AccessibilityRunState.ZOMBIE -> R.string.tile_state_disconnected
        state == AccessibilityRunState.UNKNOWN -> R.string.accessibility_state_unknown
        else -> R.string.tile_state_disabled
    }
    return TouchpadTilePresentation(
        active = running && !minimized,
        subtitleRes = subtitleRes,
    )
}

internal fun executeTouchpadTileClick(
    action: AccessibilityAction,
    onToggleMinimize: () -> Unit,
    onReconnect: () -> Unit,
    onOpenSettings: () -> Unit,
    onRefreshTile: () -> Unit,
) {
    when (action) {
        AccessibilityAction.CONNECTED -> {
            onToggleMinimize()
            onRefreshTile()
        }
        AccessibilityAction.RECONNECT -> {
            onReconnect()
            onRefreshTile()
        }
        AccessibilityAction.OPEN_SETTINGS -> onOpenSettings()
    }
}

/**
 * Quick Settings tile for toggling the touchpad panel or reconnecting the accessibility service
 * in one tap directly from the notification shade.
 */
open class TouchpadTileService : TileService() {

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onTileAdded() {
        super.onTileAdded()
        refreshTile()
    }

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val appCtx = applicationContext
        executeTouchpadTileClick(
            action = AccessibilityKeepAlive.manualAction(appCtx),
            onToggleMinimize = { TouchpadService.instance?.toggleMinimize() },
            onReconnect = {
                Toast.makeText(appCtx, R.string.keepalive_reconnecting_toast, Toast.LENGTH_SHORT).show()
                AccessibilityKeepAlive.healNow(appCtx, bypassCircuitBreaker = true) {
                    mainHandler.postDelayed({ refreshTile() }, 400L)
                }
                KeepAliveService.sync(appCtx)
            },
            onOpenSettings = { openAccessibilitySettings() },
            onRefreshTile = { refreshTile() },
        )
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
        val presentation = resolveTouchpadTilePresentation(
            state = AccessibilityKeepAlive.getRunState(this),
            minimized = prefs.minimized,
        )
        tile.label = getString(R.string.tile_label)
        tile.state = if (presentation.active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = getString(presentation.subtitleRes)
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
