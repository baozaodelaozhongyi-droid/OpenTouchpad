package io.github.opentouchpad

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Restores [KeepAliveService] and triggers an initial accessibility watchdog check after
 * device boot or app update. Intentionally avoids `LOCKED_BOOT_COMPLETED` because preferences
 * live in credential-encrypted SharedPreferences.
 */
class KeepAliveBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        val appCtx = context.applicationContext
        val prefs = Prefs(appCtx)
        if (prefs.keepAliveNotification || prefs.forceKeepAccessibility) {
            KeepAliveService.startAndCheckWatchdog(appCtx)
        }
        TouchpadTileService.requestTileUpdate(appCtx)
    }
}
