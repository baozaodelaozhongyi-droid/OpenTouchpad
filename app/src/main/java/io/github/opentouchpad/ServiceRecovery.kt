package io.github.opentouchpad

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings

/** Local reminders can be delivered only while Android permits this process to run. */
internal object ServiceRecovery {
    private const val ID = 2003
    private const val CHANNEL = "accessibility_recovery"

    fun connected(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(ID)
    }

    fun remindIfDisconnected(context: Context) {
        if (!Prefs(context).featureEnabled("recovery") || TouchpadService.instance != null) return
        val component = ComponentName(context, TouchpadService::class.java).flattenToString()
        val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            .orEmpty().split(':').any { it.equals(component, ignoreCase = true) }
        // Explicitly disabling the service in system settings is a user action.
        if (!enabled) return
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.assist_recovery), NotificationManager.IMPORTANCE_DEFAULT))
        val pending = PendingIntent.getActivity(context, ID,
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_lu_touchpad)
            .setContentTitle(context.getString(R.string.assist_recovery_title))
            .setContentText(context.getString(R.string.assist_recovery_text))
            .setContentIntent(pending).setAutoCancel(true).build()
        runCatching { manager.notify(ID, notification) }
    }
}

class ServiceRecoveryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_USER_PRESENT || intent?.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            ServiceRecovery.remindIfDisconnected(context)
        }
    }
}
