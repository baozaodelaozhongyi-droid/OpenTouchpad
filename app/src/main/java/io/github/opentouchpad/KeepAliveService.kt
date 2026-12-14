package io.github.opentouchpad

import android.app.AlarmManager
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings

/**
 * Independent foreground keep-alive service (`specialUse`) hosting the silent keep-alive
 * notification and pure event-driven accessibility self-healing watchdog (zero polling,
 * zero wake locks).
 */
class KeepAliveService : Service() {

    companion object {
        const val NOTIFICATION_CHANNEL_ID = "opentouchpad_keepalive"
        const val NOTIFICATION_ID_KEEPALIVE = 2001
        private const val NOTIFICATION_ID_CIRCUIT_BREAKER = 2002

        private const val ACTION_SYNC = "io.github.opentouchpad.keepalive.SYNC"
        private const val ACTION_WATCHDOG_CHECK = "io.github.opentouchpad.keepalive.WATCHDOG_CHECK"
        private const val ACTION_A11Y_CONNECTED = "io.github.opentouchpad.keepalive.A11Y_CONNECTED"
        private const val ACTION_A11Y_DISCONNECTED = "io.github.opentouchpad.keepalive.A11Y_DISCONNECTED"

        private const val DISCONNECT_DEBOUNCE_MS = 450L
        private const val OBSERVER_DEBOUNCE_MS = 150L
        private const val TASK_REMOVED_RECOVERY_DELAY_MS = 1_500L

        @Volatile
        private var instance: KeepAliveService? = null

        private val staticMainHandler by lazy { Handler(Looper.getMainLooper()) }

        fun sync(context: Context) {
            val appCtx = context.applicationContext
            val prefs = Prefs(appCtx)
            val shouldRun = prefs.keepAliveNotification || prefs.forceKeepAccessibility
            if (!shouldRun) {
                runCatching { appCtx.stopService(Intent(appCtx, KeepAliveService::class.java)) }
                cancelKeepAliveNotification(appCtx)
                return
            }
            startServiceAction(appCtx, ACTION_SYNC)
        }

        fun startAndCheckWatchdog(context: Context) {
            val appCtx = context.applicationContext
            val prefs = Prefs(appCtx)
            if (!prefs.keepAliveNotification && !prefs.forceKeepAccessibility) {
                sync(appCtx)
                return
            }
            val started = startServiceAction(appCtx, ACTION_WATCHDOG_CHECK)
            if (!started && prefs.forceKeepAccessibility && AccessibilityKeepAlive.hasWriteSecureSettings(appCtx)) {
                AccessibilityKeepAlive.healNow(appCtx, bypassCircuitBreaker = false) {
                    TouchpadTileService.requestTileUpdate(appCtx)
                }
            }
        }

        fun onAccessibilityConnected(context: Context) {
            val appCtx = context.applicationContext
            AccessibilityKeepAlive.recordHealthy()
            cancelCircuitBreakerNotification(appCtx)
            TouchpadTileService.requestTileUpdate(appCtx)
            val prefs = Prefs(appCtx)
            if (prefs.keepAliveNotification || prefs.forceKeepAccessibility) {
                startServiceAction(appCtx, ACTION_A11Y_CONNECTED)
            } else {
                sync(appCtx)
            }
        }

        fun onAccessibilityDisconnected(context: Context) {
            val appCtx = context.applicationContext
            TouchpadTileService.requestTileUpdate(appCtx)
            val prefs = Prefs(appCtx)
            if (prefs.keepAliveNotification || prefs.forceKeepAccessibility) {
                val started = startServiceAction(appCtx, ACTION_A11Y_DISCONNECTED)
                if (!started && prefs.forceKeepAccessibility && AccessibilityKeepAlive.hasWriteSecureSettings(appCtx)) {
                    staticMainHandler.postDelayed({
                        if (Prefs(appCtx).forceKeepAccessibility && TouchpadService.instance == null) {
                            AccessibilityKeepAlive.healNow(appCtx, bypassCircuitBreaker = false) {
                                TouchpadTileService.requestTileUpdate(appCtx)
                            }
                        }
                    }, DISCONNECT_DEBOUNCE_MS)
                }
            } else {
                sync(appCtx)
            }
        }

        fun postCircuitBreakerTrippedNotification(context: Context) {
            val appCtx = context.applicationContext
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            ensureNotificationChannel(appCtx, nm)

            val openIntent = Intent(appCtx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val openPi = PendingIntent.getActivity(appCtx, 10, openIntent, piFlags)

            val notification = Notification.Builder(appCtx, NOTIFICATION_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_lu_touchpad)
                .setContentTitle(appCtx.getString(R.string.notification_circuit_breaker_title))
                .setContentText(appCtx.getString(R.string.notification_circuit_breaker_desc))
                .setStyle(
                    Notification.BigTextStyle()
                        .bigText(appCtx.getString(R.string.notification_circuit_breaker_desc)),
                )
                .setContentIntent(openPi)
                .setAutoCancel(true)
                .build()

            runCatching { nm.notify(NOTIFICATION_ID_CIRCUIT_BREAKER, notification) }
        }

        fun cancelCircuitBreakerNotification(context: Context) {
            val nm = context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            runCatching { nm.cancel(NOTIFICATION_ID_CIRCUIT_BREAKER) }
        }

        private fun cancelKeepAliveNotification(context: Context) {
            val nm = context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            runCatching { nm.cancel(NOTIFICATION_ID_KEEPALIVE) }
        }

        private fun ensureNotificationChannel(context: Context, nm: NotificationManager) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                context.getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = context.getString(R.string.notification_channel_desc)
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
            }
            nm.createNotificationChannel(channel)
        }

        internal fun buildKeepAliveNotification(context: Context, prefs: Prefs): Notification {
            val isRunning = TouchpadService.instance != null
            val forceGuard = prefs.forceKeepAccessibility
            val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val openPi = PendingIntent.getActivity(context, 0, openIntent, piFlags)

            val title: String
            val desc: String
            val primaryAction: Notification.Action

            if (isRunning) {
                title = context.getString(R.string.notification_keepalive_title)
                desc = context.getString(
                    if (forceGuard) {
                        R.string.notification_keepalive_desc_guarding
                    } else {
                        R.string.notification_keepalive_desc
                    },
                )
                val toggleIntent = Intent(context, TouchpadActionReceiver::class.java).apply {
                    action = TouchpadActionReceiver.ACTION_TOGGLE_PANEL
                }
                val togglePi = PendingIntent.getBroadcast(context, 1, toggleIntent, piFlags)
                primaryAction = Notification.Action.Builder(
                    null,
                    context.getString(R.string.notification_action_toggle),
                    togglePi,
                ).build()
            } else {
                title = context.getString(R.string.notification_keepalive_disconnected_title)
                desc = context.getString(
                    if (forceGuard) {
                        R.string.notification_keepalive_disconnected_guarding_desc
                    } else {
                        R.string.notification_keepalive_disconnected_desc
                    },
                )
                val reconnectPi = if (AccessibilityKeepAlive.shouldUseDirectSettingsActivityForReconnect(
                        isServiceRunning = false,
                        hasWriteSecureSettings = AccessibilityKeepAlive.hasWriteSecureSettings(context),
                    )
                ) {
                    PendingIntent.getActivity(
                        context,
                        2,
                        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        piFlags,
                    )
                } else {
                    val reconnectIntent = Intent(context, TouchpadActionReceiver::class.java).apply {
                        action = TouchpadActionReceiver.ACTION_RECONNECT_ACCESSIBILITY
                    }
                    PendingIntent.getBroadcast(context, 2, reconnectIntent, piFlags)
                }
                primaryAction = Notification.Action.Builder(
                    null,
                    context.getString(R.string.notification_action_reconnect),
                    reconnectPi,
                ).build()
            }

            val builder = Notification.Builder(context, NOTIFICATION_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_lu_touchpad)
                .setContentTitle(title)
                .setContentText(desc)
                .setContentIntent(openPi)
                .setOngoing(true)
                .setAutoCancel(false)
                .addAction(primaryAction)

            if (forceGuard) {
                val pauseIntent = Intent(context, TouchpadActionReceiver::class.java).apply {
                    action = TouchpadActionReceiver.ACTION_DISABLE_FORCE_KEEP_ALIVE
                }
                val pausePi = PendingIntent.getBroadcast(context, 3, pauseIntent, piFlags)
                val pauseAction = Notification.Action.Builder(
                    null,
                    context.getString(R.string.notification_action_pause_guard),
                    pausePi,
                ).build()
                builder.addAction(pauseAction)
            }

            return builder.build()
        }

        private fun startServiceAction(context: Context, action: String): Boolean {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, KeepAliveService::class.java).apply {
                this.action = action
            }
            if (instance != null) {
                val delivered = runCatching { appCtx.startService(intent) }.isSuccess
                if (delivered) return true
            }
            val startedFgs = try {
                appCtx.startForegroundService(intent)
                true
            } catch (_: SecurityException) {
                false
            } catch (e: Exception) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    e is ForegroundServiceStartNotAllowedException
                ) {
                    false
                } else {
                    false
                }
            }
            if (!startedFgs) {
                val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                if (nm != null) {
                    runCatching {
                        ensureNotificationChannel(appCtx, nm)
                        nm.notify(NOTIFICATION_ID_KEEPALIVE, buildKeepAliveNotification(appCtx, Prefs(appCtx)))
                    }
                }
            }
            return startedFgs
        }
    }

    private lateinit var prefs: Prefs
    private val mainHandler = Handler(Looper.getMainLooper())
    private var watchdogRegistered = false
    private var settingsObserver: ContentObserver? = null
    private var userPresentReceiver: BroadcastReceiver? = null

    private val debouncedDisconnectCheckRunnable = Runnable {
        triggerWatchdogCheck()
    }

    private val debouncedObserverCheckRunnable = Runnable {
        triggerWatchdogCheck()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = Prefs(this)
        promoteOrNotify()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!this::prefs.isInitialized) {
            prefs = Prefs(this)
        }
        val shouldRun = prefs.keepAliveNotification || prefs.forceKeepAccessibility
        if (!shouldRun) {
            mainHandler.removeCallbacksAndMessages(null)
            unregisterWatchdog()
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            cancelKeepAliveNotification(this)
            stopSelf()
            return START_NOT_STICKY
        }

        promoteOrNotify()
        syncWatchdogRegistration()

        when (intent?.action) {
            ACTION_A11Y_CONNECTED -> {
                mainHandler.removeCallbacks(debouncedDisconnectCheckRunnable)
                mainHandler.removeCallbacks(debouncedObserverCheckRunnable)
                AccessibilityKeepAlive.recordHealthy()
                cancelCircuitBreakerNotification(this)
                promoteOrNotify()
                TouchpadTileService.requestTileUpdate(this)
            }
            ACTION_A11Y_DISCONNECTED -> {
                promoteOrNotify()
                TouchpadTileService.requestTileUpdate(this)
                if (prefs.forceKeepAccessibility) {
                    mainHandler.removeCallbacks(debouncedDisconnectCheckRunnable)
                    mainHandler.postDelayed(debouncedDisconnectCheckRunnable, DISCONNECT_DEBOUNCE_MS)
                }
            }
            ACTION_WATCHDOG_CHECK, ACTION_SYNC, null -> {
                if (prefs.forceKeepAccessibility) {
                    triggerWatchdogCheck()
                }
            }
        }

        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val activePrefs = if (this::prefs.isInitialized) prefs else Prefs(this)
        if (!activePrefs.keepAliveNotification && !activePrefs.forceKeepAccessibility) return
        runCatching {
            val am = getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return@runCatching
            val intent = Intent(this, TouchpadActionReceiver::class.java).apply {
                action = TouchpadActionReceiver.ACTION_ENSURE_KEEP_ALIVE
            }
            val pi = PendingIntent.getBroadcast(
                this,
                4,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            am.set(
                AlarmManager.ELAPSED_REALTIME,
                SystemClock.elapsedRealtime() + TASK_REMOVED_RECOVERY_DELAY_MS,
                pi,
            )
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        unregisterWatchdog()
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    private fun promoteOrNotify() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        ensureNotificationChannel(this, nm)
        val notification = buildKeepAliveNotification(this, prefs)
        val promoted = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID_KEEPALIVE,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            } else {
                startForeground(NOTIFICATION_ID_KEEPALIVE, notification)
            }
            true
        } catch (_: SecurityException) {
            false
        } catch (e: Exception) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e is ForegroundServiceStartNotAllowedException
            ) {
                false
            } else {
                false
            }
        }
        if (!promoted) {
            runCatching { nm.notify(NOTIFICATION_ID_KEEPALIVE, notification) }
        }
    }

    private fun syncWatchdogRegistration() {
        val shouldWatch = prefs.forceKeepAccessibility && AccessibilityKeepAlive.hasWriteSecureSettings(this)
        if (shouldWatch && !watchdogRegistered) {
            registerWatchdog()
        } else if (!shouldWatch && watchdogRegistered) {
            unregisterWatchdog()
        }
    }

    private fun registerWatchdog() {
        if (watchdogRegistered) return
        val observer = object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean) {
                if (AccessibilityKeepAlive.isSelfUpdating) return
                if (!prefs.forceKeepAccessibility) return
                mainHandler.removeCallbacks(debouncedObserverCheckRunnable)
                mainHandler.postDelayed(debouncedObserverCheckRunnable, OBSERVER_DEBOUNCE_MS)
            }
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent?) {
                if (intent?.action != Intent.ACTION_USER_PRESENT) return
                if (!prefs.forceKeepAccessibility) return
                triggerWatchdogCheck()
            }
        }

        val observerOk = runCatching {
            contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
                false,
                observer,
            )
            contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ACCESSIBILITY_ENABLED),
                false,
                observer,
            )
        }.isSuccess

        val receiverOk = runCatching {
            val filter = IntentFilter(Intent.ACTION_USER_PRESENT)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(receiver, filter)
            }
        }.isSuccess

        if (observerOk) settingsObserver = observer
        if (receiverOk) userPresentReceiver = receiver
        watchdogRegistered = observerOk || receiverOk
    }

    private fun unregisterWatchdog() {
        settingsObserver?.let { obs ->
            runCatching { contentResolver.unregisterContentObserver(obs) }
        }
        settingsObserver = null
        userPresentReceiver?.let { rcv ->
            runCatching { unregisterReceiver(rcv) }
        }
        userPresentReceiver = null
        watchdogRegistered = false
    }

    private fun triggerWatchdogCheck() {
        if (!prefs.forceKeepAccessibility) {
            AccessibilityKeepAlive.pauseGuardHeal()
            unregisterWatchdog()
            return
        }
        if (!AccessibilityKeepAlive.hasWriteSecureSettings(this)) {
            prefs.forceKeepAccessibility = false
            AccessibilityKeepAlive.pauseGuardHeal()
            unregisterWatchdog()
            sync(this)
            return
        }
        if (AccessibilityKeepAlive.isSelfUpdating) return
        val state = AccessibilityKeepAlive.getRunState(this)
        if (state == AccessibilityRunState.RUNNING) {
            AccessibilityKeepAlive.recordHealthy()
            return
        }
        AccessibilityKeepAlive.healNow(this, bypassCircuitBreaker = false) {
            promoteOrNotify()
            TouchpadTileService.requestTileUpdate(this)
        }
    }
}
