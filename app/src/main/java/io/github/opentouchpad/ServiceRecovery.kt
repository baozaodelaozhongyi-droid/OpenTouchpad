package io.github.opentouchpad

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings

/** Local reminders can be delivered only while Android permits this process to run. */
internal object ServiceRecovery {
    private const val ID = 2003
    private const val CHANNEL = "accessibility_recovery"

    fun connected(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(ID)
    }

    internal fun shouldRemindDisconnected(
        recoveryEnabled: Boolean,
        serviceConnected: Boolean,
        hasNotificationPermission: Boolean,
        packageName: String,
        serviceClassName: String,
        readEnabledServices: () -> SecureSettingsReadResult,
    ): Boolean {
        if (!recoveryEnabled || serviceConnected || !hasNotificationPermission) return false
        return when (val result = readEnabledServices()) {
            is SecureSettingsReadResult.Failure -> false
            // Explicitly disabling the service in system settings is a user action.
            is SecureSettingsReadResult.Success ->
                AccessibilityKeepAlive.containsService(result.value, packageName, serviceClassName)
        }
    }

    fun remindIfDisconnected(context: Context) {
        val hasPermission = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (!shouldRemindDisconnected(
                Prefs(context).featureEnabled("recovery"), TouchpadService.instance != null, hasPermission,
                context.packageName, TouchpadService::class.java.name,
            ) { AccessibilityKeepAlive.readEnabledServicesResult(context) }
        ) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled()) return
        val pending = PendingIntent.getActivity(
            context, ID, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        ) ?: return
        runCatching {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.assist_recovery), NotificationManager.IMPORTANCE_DEFAULT),
            )
            val notification = Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_lu_touchpad)
                .setContentTitle(context.getString(R.string.assist_recovery_title))
                .setContentText(context.getString(R.string.assist_recovery_text))
                .setContentIntent(pending).setAutoCancel(true).build()
            manager.notify(ID, notification)
        }
    }
}

class ServiceRecoveryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val appContext = context ?: return
        if (intent?.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            ServiceRecovery.remindIfDisconnected(appContext)
        }
    }
}
