package io.github.opentouchpad

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import java.util.concurrent.TimeUnit

enum class AccessibilityRunState {
    DISABLED,
    ZOMBIE,
    RUNNING,
    UNKNOWN,
}

internal enum class AccessibilityAction { CONNECTED, OPEN_SETTINGS, RECONNECT }

internal fun resolveAccessibilityAction(
    state: AccessibilityRunState,
    hasPermission: () -> Boolean,
): AccessibilityAction = when {
    state == AccessibilityRunState.RUNNING -> AccessibilityAction.CONNECTED
    state == AccessibilityRunState.UNKNOWN || !hasPermission() -> AccessibilityAction.OPEN_SETTINGS
    else -> AccessibilityAction.RECONNECT
}

sealed class SecureSettingsReadResult {
    data class Success(val value: String?) : SecureSettingsReadResult()
    data class Failure(val error: Throwable) : SecureSettingsReadResult()
}

internal interface KeepAliveTaskScheduler {
    fun postDelayed(r: Runnable, delayMs: Long)
    fun removeCallbacks(r: Runnable)
}

internal interface KeepAliveSettingsStore {
    fun hasWriteSecureSettings(): Boolean
    fun isServiceRunning(): Boolean
    fun isGuardEnabled(): Boolean
    fun readEnabledServices(): SecureSettingsReadResult
    fun putEnabledServices(value: String): Boolean
    fun putAccessibilityEnabled(enabled: Int): Boolean
    fun onCircuitBreakerTripped()
    fun hasPendingSelfRemoveIntent(): Boolean = false
    fun setPendingSelfRemoveIntent(pending: Boolean): Boolean = true
}

/**
 * Pure-Kotlin circuit breaker preventing rapid or infinite self-heal loops if an OEM
 * repeatedly kills or rejects accessibility service binding.
 */
class SelfHealCircuitBreaker(
    val minCooldownMs: Long = 2_500L,
    val windowMs: Long = 60_000L,
    val maxAttemptsInWindow: Int = 3,
) {
    enum class Decision {
        ALLOW,
        COOLDOWN,
        TRIPPED,
    }

    private val attemptTimestamps = ArrayDeque<Long>()
    private var lastAttemptMs: Long = 0L
    private var hasAttempted: Boolean = false

    @Volatile
    var isTripped: Boolean = false
        private set

    fun tryAcquire(nowMs: Long): Decision = synchronized(this) {
        if (isTripped) return Decision.TRIPPED
        while (attemptTimestamps.isNotEmpty() && nowMs - attemptTimestamps.first() >= windowMs) {
            attemptTimestamps.removeFirst()
        }
        if (hasAttempted && (nowMs - lastAttemptMs) in 0 until minCooldownMs) {
            return Decision.COOLDOWN
        }
        if (attemptTimestamps.size >= maxAttemptsInWindow) {
            isTripped = true
            return Decision.TRIPPED
        }
        attemptTimestamps.addLast(nowMs)
        lastAttemptMs = nowMs
        hasAttempted = true
        Decision.ALLOW
    }

    fun remainingCooldownMs(nowMs: Long): Long = synchronized(this) {
        if (isTripped || !hasAttempted) return 0L
        val elapsed = nowMs - lastAttemptMs
        if (elapsed in 0 until minCooldownMs) minCooldownMs - elapsed else 0L
    }

    fun recordHealthy() = reset()

    fun reset() = synchronized(this) {
        attemptTimestamps.clear()
        lastAttemptMs = 0L
        hasAttempted = false
        isTripped = false
    }
}

/**
 * Pure-JVM coordinator that owns every delayed task for accessibility self-healing.
 * Keeps task scheduling isolated from caller lifecycles (such as KeepAliveService.onDestroy),
 * enforces strict Settings.Secure read/write error checks, and handles pause/interleaved heals.
 */
internal class AccessibilityKeepAliveCoordinator(
    private val scheduler: KeepAliveTaskScheduler,
    private val clock: () -> Long,
    val circuitBreaker: SelfHealCircuitBreaker = SelfHealCircuitBreaker(),
    private val zombieRebindDelayMs: Long = AccessibilityKeepAlive.ZOMBIE_REBIND_DELAY_MS,
    private val selfUpdateGuardMs: Long = AccessibilityKeepAlive.SELF_UPDATE_GUARD_MS,
) {
    @Volatile
    var isSelfUpdating: Boolean = false
        private set

    @Volatile
    var hasPendingSelfRemoveIntent: Boolean = false
        private set

    private var activeGen: Long = 0L
    private var clearGuardGen: Long = 0L
    private var pendingZombieReenableRunnable: Runnable? = null
    private var pendingZombieOnResult: ((Boolean) -> Unit)? = null
    private var pendingZombieIsGuardHeal: Boolean = false
    private var pendingClearSelfUpdatingRunnable: Runnable? = null
    private var pendingPostGuardCheck: (() -> Unit)? = null
    private var pendingCooldownRetryRunnable: Runnable? = null

    val hasPendingPostGuardCheck: Boolean
        get() = pendingPostGuardCheck != null

    val hasPendingCooldownRetry: Boolean
        get() = pendingCooldownRetryRunnable != null

    /**
     * Records a coalesced watchdog check to run once the current [isSelfUpdating] guard clears.
     * If no self-update guard is currently active, [action] runs immediately.
     */
    fun requestPostGuardCheck(action: () -> Unit) {
        if (!isSelfUpdating) {
            runCatching { action() }
            return
        }
        pendingPostGuardCheck = action
    }

    fun clearPendingPostGuardCheck() {
        pendingPostGuardCheck = null
    }

    private fun cancelPendingCooldownRetry() {
        pendingCooldownRetryRunnable?.let { scheduler.removeCallbacks(it) }
        pendingCooldownRetryRunnable = null
    }

    fun remainingCooldownMs(): Long = circuitBreaker.remainingCooldownMs(clock())

    /**
     * Schedules a single coalesced retry when a watchdog check hits [SelfHealCircuitBreaker.Decision.COOLDOWN]
     * (e.g. when a 750ms post-guard check fires before the 2500ms circuit-breaker cooldown elapses and the
     * service never reconnected). Cancelled immediately on [recordHealthy], [pauseGuardHeal], [resetAll],
     * or circuit-breaker trip so it can never create an infinite loop.
     */
    fun scheduleCooldownRetryIfNeeded(action: () -> Unit): Boolean {
        if (circuitBreaker.isTripped) {
            cancelPendingCooldownRetry()
            return false
        }
        val remaining = remainingCooldownMs()
        if (remaining <= 0L) return false
        cancelPendingCooldownRetry()
        val retryGen = activeGen
        val r = Runnable {
            if (activeGen != retryGen || circuitBreaker.isTripped) return@Runnable
            pendingCooldownRetryRunnable = null
            runCatching { action() }
        }
        pendingCooldownRetryRunnable = r
        scheduler.postDelayed(r, remaining + AccessibilityKeepAlive.COOLDOWN_RETRY_BUFFER_MS)
        return true
    }

    private fun cancelPendingZombie(notifyResultFalse: Boolean) {
        pendingZombieReenableRunnable?.let { scheduler.removeCallbacks(it) }
        pendingZombieReenableRunnable = null
        pendingZombieIsGuardHeal = false
        val cb = pendingZombieOnResult
        pendingZombieOnResult = null
        if (notifyResultFalse) {
            runCatching { cb?.invoke(false) }
        }
    }

    private fun scheduleClearSelfUpdating(guardGen: Long) {
        pendingClearSelfUpdatingRunnable?.let { scheduler.removeCallbacks(it) }
        val r = Runnable {
            if (clearGuardGen != guardGen) return@Runnable
            pendingClearSelfUpdatingRunnable = null
            isSelfUpdating = false
            val followUp = pendingPostGuardCheck
            pendingPostGuardCheck = null
            if (followUp != null) {
                runCatching { followUp.invoke() }
            }
        }
        pendingClearSelfUpdatingRunnable = r
        scheduler.postDelayed(r, selfUpdateGuardMs)
    }

    /**
     * Re-reads `ENABLED_ACCESSIBILITY_SERVICES` immediately before writing and re-merges if another
     * component changed the list concurrently (bounded by [AccessibilityKeepAlive.MAX_MERGE_RETRIES]).
     * Note: Android's `Settings.Secure` has no atomic compare-and-swap (CAS), so this narrows the
     * concurrent lost-update window rather than eliminating it completely.
     */
    private fun writeMergedServices(
        initialSnapshot: String,
        store: KeepAliveSettingsStore,
        transform: (String) -> String,
    ): Boolean {
        var snapshot = initialSnapshot
        for (attempt in 0..AccessibilityKeepAlive.MAX_MERGE_RETRIES) {
            val latest = (store.readEnabledServices() as? SecureSettingsReadResult.Success)?.value
                ?: return false
            if (latest == snapshot) {
                val merged = transform(latest)
                return runCatching { store.putEnabledServices(merged) }.getOrDefault(false)
            }
            snapshot = latest
        }
        return false
    }

    fun pauseGuardHeal(cancelManual: Boolean = false) {
        pendingPostGuardCheck = null
        cancelPendingCooldownRetry()
        if (pendingZombieReenableRunnable != null && (cancelManual || pendingZombieIsGuardHeal)) {
            activeGen++
            cancelPendingZombie(notifyResultFalse = true)
            hasPendingSelfRemoveIntent = false
            if (isSelfUpdating) {
                val nextGuardGen = ++clearGuardGen
                scheduleClearSelfUpdating(nextGuardGen)
            }
        }
    }

    fun resetAll() {
        activeGen++
        clearGuardGen++
        cancelPendingZombie(notifyResultFalse = true)
        cancelPendingCooldownRetry()
        pendingClearSelfUpdatingRunnable?.let { scheduler.removeCallbacks(it) }
        pendingClearSelfUpdatingRunnable = null
        pendingPostGuardCheck = null
        hasPendingSelfRemoveIntent = false
        isSelfUpdating = false
        circuitBreaker.reset()
    }

    fun recordHealthy() {
        pendingPostGuardCheck = null
        cancelPendingCooldownRetry()
        hasPendingSelfRemoveIntent = false
        circuitBreaker.recordHealthy()
    }

    fun resetCircuitBreaker() {
        circuitBreaker.reset()
    }

    fun isCircuitBreakerTripped(): Boolean = circuitBreaker.isTripped

    fun healNow(
        packageName: String,
        serviceClassName: String,
        store: KeepAliveSettingsStore,
        bypassCircuitBreaker: Boolean = false,
        onResult: ((Boolean) -> Unit)? = null,
    ): Boolean {
        if (!store.hasWriteSecureSettings()) {
            onResult?.invoke(false)
            return false
        }

        if (store.isServiceRunning()) {
            hasPendingSelfRemoveIntent = false
            store.setPendingSelfRemoveIntent(false)
            circuitBreaker.recordHealthy()
            onResult?.invoke(true)
            return true
        }

        if (!bypassCircuitBreaker && isSelfUpdating) {
            onResult?.invoke(false)
            return false
        }

        val initialRead = store.readEnabledServices()
        if (initialRead is SecureSettingsReadResult.Failure) {
            // Never treat a Settings.Secure read exception as an empty list (would wipe other services).
            onResult?.invoke(false)
            return false
        }
        val currentFlat = (initialRead as SecureSettingsReadResult.Success).value
        if (currentFlat == null) {
            // Never treat an unverifiable null Settings.Secure read as an empty list.
            onResult?.invoke(false)
            return false
        }
        val state = AccessibilityKeepAlive.classifyState(
            flat = currentFlat,
            packageName = packageName,
            serviceClassName = serviceClassName,
            isServiceRunning = false,
        )
        if (state == AccessibilityRunState.UNKNOWN) {
            onResult?.invoke(false)
            return false
        }

        if (bypassCircuitBreaker) {
            circuitBreaker.reset()
        } else {
            when (circuitBreaker.tryAcquire(clock())) {
                SelfHealCircuitBreaker.Decision.ALLOW -> Unit
                SelfHealCircuitBreaker.Decision.COOLDOWN -> {
                    onResult?.invoke(false)
                    return false
                }
                SelfHealCircuitBreaker.Decision.TRIPPED -> {
                    cancelPendingCooldownRetry()
                    store.onCircuitBreakerTripped()
                    onResult?.invoke(false)
                    return false
                }
            }
        }

        val gen = ++activeGen
        val guardGen = ++clearGuardGen
        pendingPostGuardCheck = null
        cancelPendingCooldownRetry()
        cancelPendingZombie(notifyResultFalse = true)
        pendingClearSelfUpdatingRunnable?.let { scheduler.removeCallbacks(it) }
        pendingClearSelfUpdatingRunnable = null

        if (state == AccessibilityRunState.DISABLED) {
            isSelfUpdating = true
            val putServicesOk = writeMergedServices(currentFlat, store) { latest ->
                AccessibilityKeepAlive.addService(latest, packageName, serviceClassName)
            }
            val ok = putServicesOk && runCatching { store.putAccessibilityEnabled(1) }.getOrDefault(false)
            if (ok) {
                hasPendingSelfRemoveIntent = false
                store.setPendingSelfRemoveIntent(false)
            }
            scheduleClearSelfUpdating(guardGen)
            onResult?.invoke(ok)
            return ok
        }

        // ZOMBIE: durably record recovery intent BEFORE removing ourselves, then re-enable after 180ms.
        isSelfUpdating = true
        val persistedIntent = runCatching { store.setPendingSelfRemoveIntent(true) }.getOrDefault(false)
        if (!persistedIntent) {
            scheduleClearSelfUpdating(guardGen)
            onResult?.invoke(false)
            return false
        }
        hasPendingSelfRemoveIntent = true
        val removedOk = writeMergedServices(currentFlat, store) { latest ->
            AccessibilityKeepAlive.removeService(latest, packageName, serviceClassName)
        }
        if (!removedOk) {
            hasPendingSelfRemoveIntent = false
            store.setPendingSelfRemoveIntent(false)
            scheduleClearSelfUpdating(guardGen)
            onResult?.invoke(false)
            return false
        }

        val reenableRunnable = Runnable {
            if (activeGen != gen) return@Runnable
            pendingZombieReenableRunnable = null
            pendingZombieIsGuardHeal = false
            val callback = pendingZombieOnResult
            pendingZombieOnResult = null

            if (store.isServiceRunning()) {
                hasPendingSelfRemoveIntent = false
                store.setPendingSelfRemoveIntent(false)
                circuitBreaker.recordHealthy()
                scheduleClearSelfUpdating(guardGen)
                runCatching { callback?.invoke(true) }
                return@Runnable
            }
            if (!bypassCircuitBreaker && !store.isGuardEnabled()) {
                hasPendingSelfRemoveIntent = false
                store.setPendingSelfRemoveIntent(false)
                scheduleClearSelfUpdating(guardGen)
                runCatching { callback?.invoke(false) }
                return@Runnable
            }

            val freshRead = store.readEnabledServices()
            val freshFlat = (freshRead as? SecureSettingsReadResult.Success)?.value
            val readdedOk = if (freshFlat != null) {
                val putServicesOk = writeMergedServices(freshFlat, store) { latest ->
                    AccessibilityKeepAlive.addService(latest, packageName, serviceClassName)
                }
                putServicesOk && runCatching { store.putAccessibilityEnabled(1) }.getOrDefault(false)
            } else {
                false
            }
            if (readdedOk) {
                hasPendingSelfRemoveIntent = false
                store.setPendingSelfRemoveIntent(false)
            }
            scheduleClearSelfUpdating(guardGen)
            runCatching { callback?.invoke(readdedOk) }
        }
        pendingZombieReenableRunnable = reenableRunnable
        pendingZombieOnResult = onResult
        pendingZombieIsGuardHeal = !bypassCircuitBreaker
        scheduler.postDelayed(reenableRunnable, zombieRebindDelayMs)
        return true
    }

    /**
     * Add-only recovery transaction for an interrupted zombie Phase 1 self-removal:
     * - Never removes our component again (if already present in `ENABLED_ACCESSIBILITY_SERVICES`,
     *   only ensures `ACCESSIBILITY_ENABLED = 1`).
     * - If missing, merges and adds our component onto the latest verified list.
     * - Clears the recovery intent once the service is running or re-enabled.
     */
    fun recoverPendingSelfRemoval(
        packageName: String,
        serviceClassName: String,
        store: KeepAliveSettingsStore,
        onResult: ((Boolean) -> Unit)? = null,
    ): Boolean {
        if (!store.hasPendingSelfRemoveIntent()) {
            hasPendingSelfRemoveIntent = false
            onResult?.invoke(false)
            return false
        }
        if (store.isServiceRunning()) {
            hasPendingSelfRemoveIntent = false
            store.setPendingSelfRemoveIntent(false)
            circuitBreaker.recordHealthy()
            onResult?.invoke(true)
            return true
        }
        if (!store.hasWriteSecureSettings() || isSelfUpdating) {
            onResult?.invoke(false)
            return false
        }
        val currentFlat = (store.readEnabledServices() as? SecureSettingsReadResult.Success)?.value
        if (currentFlat == null) {
            onResult?.invoke(false)
            return false
        }
        when (circuitBreaker.tryAcquire(clock())) {
            SelfHealCircuitBreaker.Decision.ALLOW -> Unit
            SelfHealCircuitBreaker.Decision.COOLDOWN -> {
                onResult?.invoke(false)
                return false
            }
            SelfHealCircuitBreaker.Decision.TRIPPED -> {
                cancelPendingCooldownRetry()
                hasPendingSelfRemoveIntent = false
                store.setPendingSelfRemoveIntent(false)
                store.onCircuitBreakerTripped()
                onResult?.invoke(false)
                return false
            }
        }

        val guardGen = ++clearGuardGen
        pendingPostGuardCheck = null
        cancelPendingCooldownRetry()
        pendingClearSelfUpdatingRunnable?.let { scheduler.removeCallbacks(it) }
        pendingClearSelfUpdatingRunnable = null
        isSelfUpdating = true

        val alreadyListed = AccessibilityKeepAlive.containsService(currentFlat, packageName, serviceClassName)
        val servicesOk = if (alreadyListed) {
            true
        } else {
            writeMergedServices(currentFlat, store) { latest ->
                AccessibilityKeepAlive.addService(latest, packageName, serviceClassName)
            }
        }
        val ok = servicesOk && runCatching { store.putAccessibilityEnabled(1) }.getOrDefault(false)
        if (ok) {
            hasPendingSelfRemoveIntent = false
            store.setPendingSelfRemoveIntent(false)
        }
        scheduleClearSelfUpdating(guardGen)
        onResult?.invoke(ok)
        return ok
    }
}

/**
 * MacroDroid-style `WRITE_SECURE_SETTINGS` accessibility service state inspection & self-healing.
 * Pure string/state logic is kept framework-independent for deterministic JVM unit testing.
 */
object AccessibilityKeepAlive {

    internal const val ZOMBIE_REBIND_DELAY_MS = 180L
    internal const val SELF_UPDATE_GUARD_MS = 750L
    internal const val COOLDOWN_RETRY_BUFFER_MS = 50L
    internal const val MAX_MERGE_RETRIES = 2
    internal const val PENDING_SELF_REMOVE_INTENT_TTL_MS = 60_000L

    private val ownMainHandler by lazy { Handler(Looper.getMainLooper()) }

    private val coordinator = AccessibilityKeepAliveCoordinator(
        scheduler = object : KeepAliveTaskScheduler {
            override fun postDelayed(r: Runnable, delayMs: Long) {
                ownMainHandler.postDelayed(r, delayMs)
            }

            override fun removeCallbacks(r: Runnable) {
                ownMainHandler.removeCallbacks(r)
            }
        },
        clock = { SystemClock.elapsedRealtime() },
    )

    val isSelfUpdating: Boolean
        get() = coordinator.isSelfUpdating

    fun canonicalComponentName(packageName: String, serviceClassName: String): String {
        val fullClass = if (serviceClassName.startsWith(".")) {
            "$packageName$serviceClassName"
        } else {
            serviceClassName
        }
        return "$packageName/$fullClass"
    }

    private fun shortComponentName(packageName: String, serviceClassName: String): String {
        val fullClass = if (serviceClassName.startsWith(".")) {
            "$packageName$serviceClassName"
        } else {
            serviceClassName
        }
        return if (fullClass.startsWith("$packageName.")) {
            "$packageName/${fullClass.removePrefix(packageName)}"
        } else {
            "$packageName/$fullClass"
        }
    }

    private fun parseEntries(flat: String?): List<String> =
        flat.orEmpty()
            .split(':')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    private fun isTargetEntry(entry: String, packageName: String, serviceClassName: String): Boolean {
        val canonical = canonicalComponentName(packageName, serviceClassName)
        val shortName = shortComponentName(packageName, serviceClassName)
        return entry == canonical || entry == shortName
    }

    fun containsService(flat: String?, packageName: String, serviceClassName: String): Boolean =
        parseEntries(flat).any { isTargetEntry(it, packageName, serviceClassName) }

    fun addService(flat: String?, packageName: String, serviceClassName: String): String {
        val entries = parseEntries(flat)
        if (entries.any { isTargetEntry(it, packageName, serviceClassName) }) {
            return entries.joinToString(":")
        }
        return (entries + canonicalComponentName(packageName, serviceClassName)).joinToString(":")
    }

    fun removeService(flat: String?, packageName: String, serviceClassName: String): String =
        parseEntries(flat)
            .filterNot { isTargetEntry(it, packageName, serviceClassName) }
            .joinToString(":")

    fun classifyState(
        flat: String?,
        packageName: String,
        serviceClassName: String,
        isServiceRunning: Boolean,
    ): AccessibilityRunState = when {
        isServiceRunning -> AccessibilityRunState.RUNNING
        flat == null -> AccessibilityRunState.UNKNOWN
        containsService(flat, packageName, serviceClassName) -> AccessibilityRunState.ZOMBIE
        else -> AccessibilityRunState.DISABLED
    }

    /**
     * Never infers an empty list from a `null` `ENABLED_ACCESSIBILITY_SERVICES` read — even when
     * `ACCESSIBILITY_ENABLED` is `"0"`, other enabled services can still be listed while crashed
     * or rebinding, and `Settings.NameValueCache` also returns `null` on query errors.
     */
    internal fun interpretRawEnabledServicesRead(rawServices: String?): SecureSettingsReadResult =
        if (rawServices != null) {
            SecureSettingsReadResult.Success(rawServices)
        } else {
            SecureSettingsReadResult.Failure(
                IllegalStateException("Unverifiable null enabled_accessibility_services"),
            )
        }

    fun adbGrantCommand(packageName: String): String =
        "adb shell pm grant $packageName android.permission.WRITE_SECURE_SETTINGS"

    fun hasWriteSecureSettings(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED

    fun readEnabledServicesResult(context: Context): SecureSettingsReadResult = try {
        val rawServices = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        )
        interpretRawEnabledServicesRead(rawServices)
    } catch (t: Throwable) {
        SecureSettingsReadResult.Failure(t)
    }

    internal fun queryRunState(
        connected: Boolean,
        packageName: String,
        serviceClassName: String,
        read: () -> SecureSettingsReadResult,
    ): AccessibilityRunState {
        if (connected) return AccessibilityRunState.RUNNING
        return when (val result = read()) {
            is SecureSettingsReadResult.Failure -> AccessibilityRunState.UNKNOWN
            is SecureSettingsReadResult.Success -> classifyState(result.value, packageName, serviceClassName, false)
        }
    }

    fun getRunState(context: Context): AccessibilityRunState = queryRunState(
        TouchpadService.instance != null, context.packageName, TouchpadService::class.java.name,
    ) { readEnabledServicesResult(context) }

    internal fun manualAction(context: Context): AccessibilityAction =
        resolveAccessibilityAction(getRunState(context)) { hasWriteSecureSettings(context) }

    fun recordHealthy() {
        coordinator.recordHealthy()
    }

    fun requestPostGuardCheck(action: () -> Unit) {
        coordinator.requestPostGuardCheck(action)
    }

    fun clearPendingPostGuardCheck() {
        coordinator.clearPendingPostGuardCheck()
    }

    fun scheduleCooldownRetryIfNeeded(action: () -> Unit): Boolean =
        coordinator.scheduleCooldownRetryIfNeeded(action)

    fun resetCircuitBreaker() {
        coordinator.resetCircuitBreaker()
    }

    fun isCircuitBreakerTripped(): Boolean = coordinator.isCircuitBreakerTripped()

    fun pauseGuardHeal(cancelManual: Boolean = false) {
        coordinator.pauseGuardHeal(cancelManual = cancelManual)
    }

    internal fun clearPersistedSelfRemoveIntent(context: Context) {
        Prefs(context.applicationContext).commitPendingZombieRebindRecoveryMs(0L)
    }

    internal fun hasActivePersistedSelfRemoveIntent(
        savedAtWallMs: Long,
        nowWallMs: Long,
    ): Boolean = savedAtWallMs > 0L && (nowWallMs - savedAtWallMs) in 0L..PENDING_SELF_REMOVE_INTENT_TTL_MS

    internal fun hasActivePersistedSelfRemoveIntent(context: Context): Boolean {
        val prefs = Prefs(context.applicationContext)
        val saved = prefs.pendingZombieRebindRecoveryMs
        if (saved == 0L) return false
        val active = hasActivePersistedSelfRemoveIntent(saved, System.currentTimeMillis())
        if (!active) {
            prefs.commitPendingZombieRebindRecoveryMs(0L)
        }
        return active
    }

    fun grantViaRoot(packageName: String, timeoutMs: Long = 8_000L): Result<Unit> =
        grantViaRoot(packageName, timeoutMs) { cmd ->
            ProcessBuilder(cmd).redirectErrorStream(true).start()
        }

    internal fun grantViaRoot(
        packageName: String,
        timeoutMs: Long = 8_000L,
        startProcess: (List<String>) -> Process,
    ): Result<Unit> = runCatching {
        val process = startProcess(
            listOf(
                "su",
                "-c",
                "pm grant $packageName android.permission.WRITE_SECURE_SETTINGS",
            ),
        )
        try {
            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                error("Root command timed out")
            }
            val exitCode = process.exitValue()
            if (exitCode != 0) {
                val output = runCatching {
                    process.inputStream.bufferedReader().readText().trim()
                }.getOrDefault("")
                error(
                    if (output.isNotEmpty()) "exit=$exitCode: $output" else "exit=$exitCode",
                )
            }
        } finally {
            runCatching { process.destroy() }
        }
    }

    private fun createSettingsStore(appCtx: Context): KeepAliveSettingsStore {
        val cr = appCtx.contentResolver
        return object : KeepAliveSettingsStore {
            override fun hasWriteSecureSettings(): Boolean =
                this@AccessibilityKeepAlive.hasWriteSecureSettings(appCtx)

            override fun isServiceRunning(): Boolean = TouchpadService.instance != null

            override fun isGuardEnabled(): Boolean = Prefs(appCtx).forceKeepAccessibility

            override fun readEnabledServices(): SecureSettingsReadResult =
                readEnabledServicesResult(appCtx)

            override fun putEnabledServices(value: String): Boolean =
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, value)

            override fun putAccessibilityEnabled(enabled: Int): Boolean =
                Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, enabled)

            override fun onCircuitBreakerTripped() {
                val prefs = Prefs(appCtx)
                prefs.forceKeepAccessibility = false
                prefs.commitPendingZombieRebindRecoveryMs(0L)
                KeepAliveService.postCircuitBreakerTrippedNotification(appCtx)
                KeepAliveService.sync(appCtx)
            }

            override fun hasPendingSelfRemoveIntent(): Boolean =
                hasActivePersistedSelfRemoveIntent(appCtx)

            override fun setPendingSelfRemoveIntent(pending: Boolean): Boolean =
                Prefs(appCtx).commitPendingZombieRebindRecoveryMs(
                    if (pending) System.currentTimeMillis() else 0L,
                )
        }
    }

    fun recoverPendingSelfRemovalIfNeeded(
        context: Context,
        onResult: ((Boolean) -> Unit)? = null,
    ): Boolean {
        val appCtx = context.applicationContext
        if (!hasActivePersistedSelfRemoveIntent(appCtx)) {
            onResult?.invoke(false)
            return false
        }
        return coordinator.recoverPendingSelfRemoval(
            packageName = appCtx.packageName,
            serviceClassName = TouchpadService::class.java.name,
            store = createSettingsStore(appCtx),
            onResult = onResult,
        )
    }

    fun healNow(
        context: Context,
        bypassCircuitBreaker: Boolean = false,
        onResult: ((Boolean) -> Unit)? = null,
    ): Boolean {
        val appCtx = context.applicationContext
        return coordinator.healNow(
            packageName = appCtx.packageName,
            serviceClassName = TouchpadService::class.java.name,
            store = createSettingsStore(appCtx),
            bypassCircuitBreaker = bypassCircuitBreaker,
            onResult = onResult,
        )
    }
}
