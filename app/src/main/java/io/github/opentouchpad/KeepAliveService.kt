package io.github.opentouchpad

import android.app.AlarmManager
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
import java.util.concurrent.atomic.AtomicBoolean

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
        internal const val RECEIVER_FALLBACK_HEAL_TIMEOUT_MS = 1_500L

        @Volatile
        private var instance: KeepAliveService? = null

        @Volatile
        private var pendingForegroundStart: Boolean = false

        internal val isRunningForTest: Boolean
            get() = instance?.isForegroundPromoted == true

        internal fun instanceForTest(): KeepAliveService? = instance

        private val staticMainHandler by lazy { Handler(Looper.getMainLooper()) }

        fun sync(context: Context) {
            val appCtx = context.applicationContext
            val prefs = Prefs(appCtx)
            val shouldRun = prefs.keepAliveNotification || prefs.forceKeepAccessibility
            if (!shouldRun) {
                if (!shouldDeferStopServiceUntilForegroundPromoted(
                        pendingForegroundStart = pendingForegroundStart,
                        isInstanceForegroundPromoted = instance?.isForegroundPromoted == true,
                    )
                ) {
                    runCatching { appCtx.stopService(Intent(appCtx, KeepAliveService::class.java)) }
                }
                cancelKeepAliveNotification(appCtx)
                return
            }
            startServiceAction(appCtx, ACTION_SYNC)
        }

        fun startAndCheckWatchdog(context: Context, receiver: BroadcastReceiver? = null) {
            val appCtx = context.applicationContext
            val prefs = Prefs(appCtx)
            val hasPendingRecovery = AccessibilityKeepAlive.hasActivePersistedSelfRemoveIntent(appCtx)
            if (!prefs.keepAliveNotification && !prefs.forceKeepAccessibility) {
                if (hasPendingRecovery && AccessibilityKeepAlive.hasWriteSecureSettings(appCtx)) {
                    runFallbackHealForReceiver(
                        appCtx = appCtx,
                        receiver = receiver,
                        bypassCircuitBreaker = false,
                        addOnlyRecovery = true,
                    )
                } else {
                    sync(appCtx)
                }
                return
            }
            val started = startServiceAction(appCtx, ACTION_WATCHDOG_CHECK)
            if (!started &&
                (prefs.forceKeepAccessibility || hasPendingRecovery) &&
                AccessibilityKeepAlive.hasWriteSecureSettings(appCtx)
            ) {
                runFallbackHealForReceiver(
                    appCtx = appCtx,
                    receiver = receiver,
                    bypassCircuitBreaker = false,
                    addOnlyRecovery = hasPendingRecovery,
                )
            }
        }

        internal fun runFallbackHealForReceiver(
            appCtx: Context,
            receiver: BroadcastReceiver?,
            bypassCircuitBreaker: Boolean,
            timeoutMs: Long = RECEIVER_FALLBACK_HEAL_TIMEOUT_MS,
            addOnlyRecovery: Boolean = false,
            onComplete: ((Boolean) -> Unit)? = null,
        ) {
            val pendingResult = receiver?.let { runCatching { it.goAsync() }.getOrNull() }
            val guard = pendingResult?.let { pr ->
                AsyncBroadcastFinishGuard(
                    finishAction = { pr.finish() },
                    scheduleTimeout = { r, delay -> staticMainHandler.postDelayed(r, delay) },
                    cancelTimeout = { r -> staticMainHandler.removeCallbacks(r) },
                    timeoutMs = timeoutMs,
                ).also { it.arm() }
            }
            val complete: (Boolean) -> Unit = { ok ->
                runCatching { onComplete?.invoke(ok) }
                TouchpadTileService.requestTileUpdate(appCtx)
                guard?.finishOnce()
            }
            try {
                if (addOnlyRecovery) {
                    AccessibilityKeepAlive.recoverPendingSelfRemovalIfNeeded(appCtx, onResult = complete)
                } else {
                    AccessibilityKeepAlive.healNow(
                        appCtx,
                        bypassCircuitBreaker = bypassCircuitBreaker,
                        onResult = complete,
                    )
                }
            } catch (_: Throwable) {
                guard?.finishOnce()
            }
        }

        fun onAccessibilityConnected(context: Context) {
            val appCtx = context.applicationContext
            AccessibilityKeepAlive.recordHealthy()
            AccessibilityKeepAlive.clearPersistedSelfRemoveIntent(appCtx)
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
                    scheduleDisconnectedFallbackHeal(
                        scheduleDelayed = { block -> staticMainHandler.postDelayed(block, DISCONNECT_DEBOUNCE_MS) },
                        postMain = { block -> staticMainHandler.post(block) },
                        isStillDisconnectedAndGuarded = {
                            Prefs(appCtx).forceKeepAccessibility && TouchpadService.instance == null
                        },
                        isSelfUpdating = { AccessibilityKeepAlive.isSelfUpdating },
                        requestPostGuardCheck = { cb -> AccessibilityKeepAlive.requestPostGuardCheck(cb) },
                        healNow = {
                            AccessibilityKeepAlive.healNow(appCtx, bypassCircuitBreaker = false) {
                                TouchpadTileService.requestTileUpdate(appCtx)
                            }
                        },
                    )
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
            val runState = AccessibilityKeepAlive.getRunState(context)
            val manualAction = resolveAccessibilityAction(runState) {
                AccessibilityKeepAlive.hasWriteSecureSettings(context)
            }
            val forceGuard = prefs.forceKeepAccessibility
            val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val openPi = PendingIntent.getActivity(context, 0, openIntent, piFlags)

            val title: String
            val desc: String
            val primaryAction: Notification.Action

            if (manualAction == AccessibilityAction.CONNECTED) {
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
                val unknown = runState == AccessibilityRunState.UNKNOWN
                title = context.getString(
                    if (unknown) R.string.accessibility_state_unknown else R.string.notification_keepalive_disconnected_title,
                )
                desc = context.getString(
                    when {
                        unknown -> R.string.notification_status_unknown
                        manualAction == AccessibilityAction.OPEN_SETTINGS -> R.string.notification_check_settings
                        forceGuard -> R.string.notification_keepalive_disconnected_guarding_desc
                        else -> R.string.notification_keepalive_disconnected_desc
                    },
                )
                // Launch settings directly to avoid notification trampolines on Android 12+.
                val reconnectPi = if (manualAction == AccessibilityAction.OPEN_SETTINGS) {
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
                    context.getString(
                        if (manualAction == AccessibilityAction.OPEN_SETTINGS) R.string.notification_action_settings
                        else R.string.notification_action_reconnect,
                    ),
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
            return dispatchServiceActionWithFallback(
                isAlreadyPromoted = instance?.isForegroundPromoted == true,
                startRegularService = { appCtx.startService(intent) },
                startForegroundService = {
                    appCtx.startForegroundService(intent)
                    pendingForegroundStart = true
                },
                notifyFallback = {
                    val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    if (nm != null) {
                        runCatching {
                            ensureNotificationChannel(appCtx, nm)
                            nm.notify(NOTIFICATION_ID_KEEPALIVE, buildKeepAliveNotification(appCtx, Prefs(appCtx)))
                        }
                    }
                },
            )
        }
    }

    private lateinit var prefs: Prefs
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var isForegroundPromoted: Boolean = false

    @Volatile
    private var isServiceDestroyed: Boolean = false

    private val watchdogRegistrar = KeepAliveWatchdogRegistrar<ContentObserver, BroadcastReceiver>(
        createObserver = {
            object : ContentObserver(mainHandler) {
                override fun onChange(selfChange: Boolean) {
                    if (!prefs.forceKeepAccessibility) return
                    if (AccessibilityKeepAlive.isSelfUpdating) {
                        scheduleDeferredWatchdogCheckAfterGuard()
                        return
                    }
                    mainHandler.removeCallbacks(debouncedObserverCheckRunnable)
                    mainHandler.postDelayed(debouncedObserverCheckRunnable, OBSERVER_DEBOUNCE_MS)
                }
            }
        },
        registerEnabledServicesObserver = { observer ->
            contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
                false,
                observer,
            )
        },
        registerAccessibilityEnabledObserver = { observer ->
            contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ACCESSIBILITY_ENABLED),
                false,
                observer,
            )
        },
        unregisterObserver = { observer ->
            runCatching { contentResolver.unregisterContentObserver(observer) }
        },
        createReceiver = {
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent?) {
                    if (intent?.action != Intent.ACTION_USER_PRESENT) return
                    if (!prefs.forceKeepAccessibility) return
                    triggerWatchdogCheck()
                }
            }
        },
        registerReceiver = { receiver ->
            val filter = IntentFilter(Intent.ACTION_USER_PRESENT)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(receiver, filter)
            }
        },
        unregisterReceiver = { receiver ->
            runCatching { unregisterReceiver(receiver) }
        },
    )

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
        pendingForegroundStart = false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!this::prefs.isInitialized) {
            prefs = Prefs(this)
        }
        val shouldRun = prefs.keepAliveNotification || prefs.forceKeepAccessibility
        if (!shouldRun) {
            if (!isForegroundPromoted && pendingForegroundStart) {
                promoteOrNotify()
            }
            pendingForegroundStart = false
            AccessibilityKeepAlive.pauseGuardHeal()
            mainHandler.removeCallbacksAndMessages(null)
            unregisterWatchdog()
            isForegroundPromoted = false
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            cancelKeepAliveNotification(this)
            stopSelf()
            return START_NOT_STICKY
        }

        val promoted = promoteOrNotify()
        if (!promoted) {
            // Foreground promotion failed (e.g. Android 12+ background FGS restriction):
            // fall back to best-effort one-shot heal if requested, keeping the service alive
            // only until the async heal finishes (or a short timeout expires) before stopSelf.
            val hasPendingRecovery = AccessibilityKeepAlive.hasActivePersistedSelfRemoveIntent(this)
            mainHandler.removeCallbacksAndMessages(null)
            unregisterWatchdog()
            if (instance === this) {
                instance = null
            }
            val appCtx = applicationContext
            executeUnpromotedServiceFallback(
                forceKeepAccessibility = prefs.forceKeepAccessibility,
                hasPendingRecovery = hasPendingRecovery,
                hasWriteSecureSettings = AccessibilityKeepAlive.hasWriteSecureSettings(this),
                isConnectedAction = intent?.action == ACTION_A11Y_CONNECTED,
                timeoutMs = RECEIVER_FALLBACK_HEAL_TIMEOUT_MS,
                scheduleTimeout = { r, delay -> mainHandler.postDelayed(r, delay) },
                cancelTimeout = { r -> mainHandler.removeCallbacks(r) },
                stopSelfAction = { stopSelf(startId) },
                requestTileUpdate = { TouchpadTileService.requestTileUpdate(appCtx) },
                recoverPendingSelfRemoval = { onDone ->
                    AccessibilityKeepAlive.recoverPendingSelfRemovalIfNeeded(appCtx, onResult = onDone)
                },
                healNow = { onDone ->
                    AccessibilityKeepAlive.healNow(appCtx, bypassCircuitBreaker = false, onResult = onDone)
                },
            )
            return START_NOT_STICKY
        }

        if (!prefs.forceKeepAccessibility) {
            AccessibilityKeepAlive.pauseGuardHeal()
        }
        syncWatchdogRegistration()

        when (intent?.action) {
            ACTION_A11Y_CONNECTED -> {
                mainHandler.removeCallbacks(debouncedDisconnectCheckRunnable)
                mainHandler.removeCallbacks(debouncedObserverCheckRunnable)
                AccessibilityKeepAlive.recordHealthy()
                AccessibilityKeepAlive.clearPersistedSelfRemoveIntent(this)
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
                val hasPendingRecovery = AccessibilityKeepAlive.hasActivePersistedSelfRemoveIntent(this)
                if (prefs.forceKeepAccessibility || hasPendingRecovery) {
                    triggerWatchdogCheck(allowPendingSelfRemoveRecovery = hasPendingRecovery)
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
        isServiceDestroyed = true
        pendingForegroundStart = false
        mainHandler.removeCallbacksAndMessages(null)
        unregisterWatchdog()
        isForegroundPromoted = false
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    private fun promoteOrNotify(): Boolean {
        if (isServiceDestroyed || instance !== this) return false
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return isForegroundPromoted
        ensureNotificationChannel(this, nm)
        val notification = buildKeepAliveNotification(this, prefs)
        val promoted = resolveForegroundPromotion(
            alreadyPromoted = isForegroundPromoted,
            startForegroundAction = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(
                        NOTIFICATION_ID_KEEPALIVE,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                    )
                } else {
                    startForeground(NOTIFICATION_ID_KEEPALIVE, notification)
                }
            },
            notifyAction = {
                runCatching { nm.notify(NOTIFICATION_ID_KEEPALIVE, notification) }
            },
        )
        isForegroundPromoted = promoted
        return promoted
    }

    private fun syncWatchdogRegistration() {
        val shouldWatch = prefs.forceKeepAccessibility && AccessibilityKeepAlive.hasWriteSecureSettings(this)
        watchdogRegistrar.sync(shouldWatch)
    }

    private fun unregisterWatchdog() {
        watchdogRegistrar.unregisterAll()
    }

    private fun scheduleDeferredWatchdogCheckAfterGuard(allowPendingSelfRemoveRecovery: Boolean = false) {
        AccessibilityKeepAlive.requestPostGuardCheck {
            mainHandler.post {
                if (!isServiceDestroyed && instance === this) {
                    triggerWatchdogCheck(allowPendingSelfRemoveRecovery = allowPendingSelfRemoveRecovery)
                }
            }
        }
    }

    private fun triggerWatchdogCheck(allowPendingSelfRemoveRecovery: Boolean = false) {
        if (isServiceDestroyed || instance !== this) return
        val hasPendingRecovery = allowPendingSelfRemoveRecovery &&
            AccessibilityKeepAlive.hasActivePersistedSelfRemoveIntent(this)
        if (!prefs.forceKeepAccessibility && !hasPendingRecovery) {
            AccessibilityKeepAlive.pauseGuardHeal()
            unregisterWatchdog()
            return
        }
        if (!AccessibilityKeepAlive.hasWriteSecureSettings(this)) {
            prefs.forceKeepAccessibility = false
            AccessibilityKeepAlive.clearPersistedSelfRemoveIntent(this)
            AccessibilityKeepAlive.pauseGuardHeal()
            unregisterWatchdog()
            sync(this)
            return
        }
        if (AccessibilityKeepAlive.isSelfUpdating) {
            scheduleDeferredWatchdogCheckAfterGuard(allowPendingSelfRemoveRecovery = hasPendingRecovery)
            return
        }
        if (TouchpadService.instance != null) {
            AccessibilityKeepAlive.recordHealthy()
            AccessibilityKeepAlive.clearPersistedSelfRemoveIntent(this)
            return
        }
        val appCtx = applicationContext
        val onHealDone: (Boolean) -> Unit = { ok ->
            if (shouldRefreshKeepAliveNotificationAfterHeal(
                    isCurrentInstance = instance === this,
                    isServiceDestroyed = isServiceDestroyed,
                    isForegroundPromoted = isForegroundPromoted,
                    forceKeepAccessibility = prefs.forceKeepAccessibility || hasPendingRecovery,
                )
            ) {
                promoteOrNotify()
            }
            TouchpadTileService.requestTileUpdate(appCtx)
            if (!ok &&
                !isServiceDestroyed &&
                instance === this &&
                TouchpadService.instance == null &&
                (prefs.forceKeepAccessibility || hasPendingRecovery)
            ) {
                AccessibilityKeepAlive.scheduleCooldownRetryIfNeeded {
                    mainHandler.post {
                        if (!isServiceDestroyed && instance === this) {
                            triggerWatchdogCheck(allowPendingSelfRemoveRecovery = hasPendingRecovery)
                        }
                    }
                }
            }
        }
        if (hasPendingRecovery) {
            AccessibilityKeepAlive.recoverPendingSelfRemovalIfNeeded(appCtx, onResult = onHealDone)
        } else {
            AccessibilityKeepAlive.healNow(appCtx, bypassCircuitBreaker = false, onResult = onHealDone)
        }
    }
}

/**
 * Pure-JVM guard deciding whether a delayed AccessibilityKeepAlive.healNow() completion callback
 * may refresh the keep-alive notification.
 * Requires the service instance to still be active, non-destroyed, already foreground-promoted
 * (so it never re-promotes via startForeground), and still actively guarding accessibility.
 */
internal fun shouldDeferStopServiceUntilForegroundPromoted(
    pendingForegroundStart: Boolean,
    isInstanceForegroundPromoted: Boolean,
): Boolean = pendingForegroundStart && !isInstanceForegroundPromoted

internal fun shouldRefreshKeepAliveNotificationAfterHeal(
    isCurrentInstance: Boolean,
    isServiceDestroyed: Boolean,
    isForegroundPromoted: Boolean,
    forceKeepAccessibility: Boolean,
): Boolean = isCurrentInstance && !isServiceDestroyed && isForegroundPromoted && forceKeepAccessibility

/**
 * Pure-JVM one-shot guard for `BroadcastReceiver.goAsync()` fallback heals:
 * ensures `finishAction()` runs at most once when either the async heal completes
 * (covering both phases of the 180ms zombie rebind) or the short safety timeout fires.
 */
internal class AsyncBroadcastFinishGuard(
    private val finishAction: () -> Unit,
    private val scheduleTimeout: (Runnable, Long) -> Unit,
    private val cancelTimeout: (Runnable) -> Unit,
    private val timeoutMs: Long,
) {
    private val finished = AtomicBoolean(false)
    private val timeoutRunnable = Runnable { finishOnce() }

    val isFinished: Boolean
        get() = finished.get()

    fun arm() {
        if (!finished.get()) {
            scheduleTimeout(timeoutRunnable, timeoutMs)
        }
    }

    fun finishOnce() {
        if (finished.compareAndSet(false, true)) {
            cancelTimeout(timeoutRunnable)
            runCatching { finishAction() }
        }
    }
}

/**
 * Pure-JVM foreground promotion helper:
 * - Already-promoted services refresh the notification via NotificationManager.notify() instead of
 *   re-invoking startForeground() from background callbacks.
 * - Initial promotion failures fall back to NotificationManager.notify() and return false so the
 *   service stops cleanly instead of staying alive as a non-foreground zombie.
 */
internal fun resolveForegroundPromotion(
    alreadyPromoted: Boolean,
    startForegroundAction: () -> Unit,
    notifyAction: () -> Unit,
): Boolean {
    if (alreadyPromoted) {
        notifyAction()
        return true
    }
    val promoted = try {
        startForegroundAction()
        true
    } catch (_: Throwable) {
        false
    }
    if (!promoted) {
        notifyAction()
    }
    return promoted
}

/**
 * Pure-JVM watchdog registration coordinator with rollback on partial ContentObserver registration.
 * If registering the second Settings.Secure URI fails after the first succeeds, the observer is
 * immediately unregistered so no partial registration leaks.
 */
internal class KeepAliveWatchdogRegistrar<O : Any, R : Any>(
    private val createObserver: () -> O,
    private val registerEnabledServicesObserver: (O) -> Unit,
    private val registerAccessibilityEnabledObserver: (O) -> Unit,
    private val unregisterObserver: (O) -> Unit,
    private val createReceiver: () -> R,
    private val registerReceiver: (R) -> Unit,
    private val unregisterReceiver: (R) -> Unit,
) {
    var settingsObserver: O? = null
        private set

    var userPresentReceiver: R? = null
        private set

    val isFullyRegistered: Boolean
        get() = settingsObserver != null && userPresentReceiver != null

    fun sync(shouldWatch: Boolean) {
        if (!shouldWatch) {
            unregisterAll()
            return
        }
        if (settingsObserver == null) {
            val observer = createObserver()
            var firstRegistered = false
            val bothRegistered = try {
                registerEnabledServicesObserver(observer)
                firstRegistered = true
                registerAccessibilityEnabledObserver(observer)
                true
            } catch (_: Throwable) {
                if (firstRegistered) {
                    runCatching { unregisterObserver(observer) }
                }
                false
            }
            if (bothRegistered) {
                settingsObserver = observer
            }
        }
        if (userPresentReceiver == null) {
            val receiver = createReceiver()
            val registered = try {
                registerReceiver(receiver)
                true
            } catch (_: Throwable) {
                false
            }
            if (registered) {
                userPresentReceiver = receiver
            }
        }
    }

    fun unregisterAll() {
        settingsObserver?.let { obs ->
            runCatching { unregisterObserver(obs) }
        }
        settingsObserver = null
        userPresentReceiver?.let { rcv ->
            runCatching { unregisterReceiver(rcv) }
        }
        userPresentReceiver = null
    }
}

/**
 * Pure-JVM service action dispatcher with foreground-service fallback notification when
 * Android 12+ background FGS start restrictions reject `startForegroundService()`.
 */
internal fun dispatchServiceActionWithFallback(
    isAlreadyPromoted: Boolean,
    startRegularService: () -> Unit,
    startForegroundService: () -> Unit,
    notifyFallback: () -> Unit,
): Boolean {
    if (isAlreadyPromoted) {
        val delivered = runCatching { startRegularService() }.isSuccess
        if (delivered) return true
    }
    val startedFgs = try {
        startForegroundService()
        true
    } catch (_: Throwable) {
        false
    }
    if (!startedFgs) {
        notifyFallback()
    }
    return startedFgs
}

/**
 * Pure-JVM fallback scheduler when `onAccessibilityDisconnected` cannot launch `KeepAliveService`:
 * waits out the debounce interval, defers behind an active self-update guard if needed, and then
 * triggers a one-shot self-heal if still disconnected and guarded.
 */
internal fun scheduleDisconnectedFallbackHeal(
    scheduleDelayed: (() -> Unit) -> Unit,
    postMain: (() -> Unit) -> Unit,
    isStillDisconnectedAndGuarded: () -> Boolean,
    isSelfUpdating: () -> Boolean,
    requestPostGuardCheck: (() -> Unit) -> Unit,
    healNow: () -> Unit,
) {
    scheduleDelayed {
        if (isStillDisconnectedAndGuarded()) {
            if (isSelfUpdating()) {
                requestPostGuardCheck {
                    postMain {
                        if (isStillDisconnectedAndGuarded()) {
                            healNow()
                        }
                    }
                }
            } else {
                healNow()
            }
        }
    }
}

/**
 * Pure-JVM unpromoted service fallback coordinator: when foreground promotion fails in
 * `onStartCommand()`, runs a bounded one-shot heal or add-only recovery before calling `stopSelf`.
 */
internal fun executeUnpromotedServiceFallback(
    forceKeepAccessibility: Boolean,
    hasPendingRecovery: Boolean,
    hasWriteSecureSettings: Boolean,
    isConnectedAction: Boolean,
    timeoutMs: Long,
    scheduleTimeout: (Runnable, Long) -> Unit,
    cancelTimeout: (Runnable) -> Unit,
    stopSelfAction: () -> Unit,
    requestTileUpdate: () -> Unit,
    recoverPendingSelfRemoval: ((Boolean) -> Unit) -> Unit,
    healNow: ((Boolean) -> Unit) -> Unit,
) {
    val shouldHeal = (forceKeepAccessibility || hasPendingRecovery) &&
        hasWriteSecureSettings &&
        !isConnectedAction
    if (!shouldHeal) {
        stopSelfAction()
        return
    }
    val stopGuard = AsyncBroadcastFinishGuard(
        finishAction = stopSelfAction,
        scheduleTimeout = scheduleTimeout,
        cancelTimeout = cancelTimeout,
        timeoutMs = timeoutMs,
    ).also { it.arm() }
    val onDone: (Boolean) -> Unit = {
        requestTileUpdate()
        stopGuard.finishOnce()
    }
    try {
        if (hasPendingRecovery) {
            recoverPendingSelfRemoval(onDone)
        } else {
            healNow(onDone)
        }
    } catch (_: Throwable) {
        stopGuard.finishOnce()
    }
}
