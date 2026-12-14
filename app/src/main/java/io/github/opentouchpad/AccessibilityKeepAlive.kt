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

    private var activeGen: Long = 0L
    private var clearGuardGen: Long = 0L
    private var pendingZombieReenableRunnable: Runnable? = null
    private var pendingZombieOnResult: ((Boolean) -> Unit)? = null
    private var pendingZombieIsGuardHeal: Boolean = false
    private var pendingClearSelfUpdatingRunnable: Runnable? = null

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
        }
        pendingClearSelfUpdatingRunnable = r
        scheduler.postDelayed(r, selfUpdateGuardMs)
    }

    fun pauseGuardHeal(cancelManual: Boolean = false) {
        if (pendingZombieReenableRunnable != null && (cancelManual || pendingZombieIsGuardHeal)) {
            activeGen++
            cancelPendingZombie(notifyResultFalse = true)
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
        pendingClearSelfUpdatingRunnable?.let { scheduler.removeCallbacks(it) }
        pendingClearSelfUpdatingRunnable = null
        isSelfUpdating = false
        circuitBreaker.reset()
    }

    fun recordHealthy() {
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
        val state = AccessibilityKeepAlive.classifyState(
            flat = currentFlat,
            packageName = packageName,
            serviceClassName = serviceClassName,
            isServiceRunning = false,
        )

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
                    store.onCircuitBreakerTripped()
                    onResult?.invoke(false)
                    return false
                }
            }
        }

        val gen = ++activeGen
        val guardGen = ++clearGuardGen
        cancelPendingZombie(notifyResultFalse = true)
        pendingClearSelfUpdatingRunnable?.let { scheduler.removeCallbacks(it) }
        pendingClearSelfUpdatingRunnable = null

        if (state == AccessibilityRunState.DISABLED) {
            isSelfUpdating = true
            val updated = AccessibilityKeepAlive.addService(currentFlat, packageName, serviceClassName)
            val putServicesOk = runCatching { store.putEnabledServices(updated) }.getOrDefault(false)
            val ok = putServicesOk && runCatching { store.putAccessibilityEnabled(1) }.getOrDefault(false)
            scheduleClearSelfUpdating(guardGen)
            onResult?.invoke(ok)
            return ok
        }

        // ZOMBIE: toggle our service off briefly, then re-enable after 180ms to force AMS rebind.
        isSelfUpdating = true
        val removed = AccessibilityKeepAlive.removeService(currentFlat, packageName, serviceClassName)
        val removedOk = runCatching { store.putEnabledServices(removed) }.getOrDefault(false)
        if (!removedOk) {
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
                circuitBreaker.recordHealthy()
                scheduleClearSelfUpdating(guardGen)
                runCatching { callback?.invoke(true) }
                return@Runnable
            }
            if (!bypassCircuitBreaker && !store.isGuardEnabled()) {
                scheduleClearSelfUpdating(guardGen)
                runCatching { callback?.invoke(false) }
                return@Runnable
            }

            val freshRead = store.readEnabledServices()
            val readdedOk = if (freshRead is SecureSettingsReadResult.Success) {
                val readded = AccessibilityKeepAlive.addService(freshRead.value, packageName, serviceClassName)
                val putServicesOk = runCatching { store.putEnabledServices(readded) }.getOrDefault(false)
                putServicesOk && runCatching { store.putAccessibilityEnabled(1) }.getOrDefault(false)
            } else {
                false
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
}

/**
 * MacroDroid-style `WRITE_SECURE_SETTINGS` accessibility service state inspection & self-healing.
 * Pure string/state logic is kept framework-independent for deterministic JVM unit testing.
 */
object AccessibilityKeepAlive {

    internal const val ZOMBIE_REBIND_DELAY_MS = 180L
    internal const val SELF_UPDATE_GUARD_MS = 750L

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
        containsService(flat, packageName, serviceClassName) -> AccessibilityRunState.ZOMBIE
        else -> AccessibilityRunState.DISABLED
    }

    fun adbGrantCommand(packageName: String): String =
        "adb shell pm grant $packageName android.permission.WRITE_SECURE_SETTINGS"

    fun hasWriteSecureSettings(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED

    fun readEnabledServicesResult(context: Context): SecureSettingsReadResult = try {
        SecureSettingsReadResult.Success(
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ),
        )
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

    fun resetCircuitBreaker() {
        coordinator.resetCircuitBreaker()
    }

    fun isCircuitBreakerTripped(): Boolean = coordinator.isCircuitBreakerTripped()

    fun pauseGuardHeal(cancelManual: Boolean = false) {
        coordinator.pauseGuardHeal(cancelManual = cancelManual)
    }

    fun grantViaRoot(packageName: String, timeoutMs: Long = 8_000L): Result<Unit> = runCatching {
        val process = ProcessBuilder(
            "su",
            "-c",
            "pm grant $packageName android.permission.WRITE_SECURE_SETTINGS",
        ).redirectErrorStream(true).start()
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

    fun healNow(
        context: Context,
        bypassCircuitBreaker: Boolean = false,
        onResult: ((Boolean) -> Unit)? = null,
    ): Boolean {
        val appCtx = context.applicationContext
        val cr = appCtx.contentResolver
        val store = object : KeepAliveSettingsStore {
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
                Prefs(appCtx).forceKeepAccessibility = false
                KeepAliveService.postCircuitBreakerTrippedNotification(appCtx)
                KeepAliveService.sync(appCtx)
            }
        }
        return coordinator.healNow(
            packageName = appCtx.packageName,
            serviceClassName = TouchpadService::class.java.name,
            store = store,
            bypassCircuitBreaker = bypassCircuitBreaker,
            onResult = onResult,
        )
    }
}
