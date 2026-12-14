package io.github.opentouchpad

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.SystemClock
import android.provider.Settings
import java.util.concurrent.TimeUnit

enum class AccessibilityRunState {
    DISABLED,
    ZOMBIE,
    RUNNING,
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
 * MacroDroid-style `WRITE_SECURE_SETTINGS` accessibility service state inspection & self-healing.
 * Pure string/state logic is kept framework-independent for deterministic JVM unit testing.
 */
object AccessibilityKeepAlive {

    private const val ZOMBIE_REBIND_DELAY_MS = 180L
    private const val SELF_UPDATE_GUARD_MS = 750L

    private val circuitBreaker = SelfHealCircuitBreaker()

    @Volatile
    var isSelfUpdating: Boolean = false
        private set

    private val clearSelfUpdatingRunnable = Runnable {
        isSelfUpdating = false
    }

    private var pendingZombieReenableRunnable: Runnable? = null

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

    /**
     * Android 12+ blocks notification trampolines (BroadcastReceiver -> startActivity).
     * When the accessibility service is not running and WRITE_SECURE_SETTINGS is not granted,
     * the Reconnect notification action must launch Accessibility Settings directly via
     * PendingIntent.getActivity instead of bouncing through TouchpadActionReceiver.
     */
    fun shouldUseDirectSettingsActivityForReconnect(
        isServiceRunning: Boolean,
        hasWriteSecureSettings: Boolean,
    ): Boolean = !isServiceRunning && !hasWriteSecureSettings

    fun adbGrantCommand(packageName: String): String =
        "adb shell pm grant $packageName android.permission.WRITE_SECURE_SETTINGS"

    fun hasWriteSecureSettings(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED

    fun readEnabledServices(context: Context): String? = runCatching {
        Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        )
    }.getOrNull()

    fun getRunState(context: Context): AccessibilityRunState = classifyState(
        flat = readEnabledServices(context),
        packageName = context.packageName,
        serviceClassName = TouchpadService::class.java.name,
        isServiceRunning = TouchpadService.instance != null,
    )

    fun recordHealthy() {
        circuitBreaker.recordHealthy()
    }

    fun resetCircuitBreaker() {
        circuitBreaker.reset()
    }

    fun isCircuitBreakerTripped(): Boolean = circuitBreaker.isTripped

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
        mainHandler: Handler,
        bypassCircuitBreaker: Boolean = false,
        onResult: ((Boolean) -> Unit)? = null,
    ): Boolean {
        val appCtx = context.applicationContext
        if (!hasWriteSecureSettings(appCtx)) {
            onResult?.invoke(false)
            return false
        }

        val state = getRunState(appCtx)
        if (state == AccessibilityRunState.RUNNING) {
            circuitBreaker.recordHealthy()
            onResult?.invoke(true)
            return true
        }

        if (!bypassCircuitBreaker && isSelfUpdating) {
            onResult?.invoke(false)
            return false
        }

        if (bypassCircuitBreaker) {
            circuitBreaker.reset()
        } else {
            when (circuitBreaker.tryAcquire(SystemClock.elapsedRealtime())) {
                SelfHealCircuitBreaker.Decision.ALLOW -> Unit
                SelfHealCircuitBreaker.Decision.COOLDOWN -> {
                    onResult?.invoke(false)
                    return false
                }
                SelfHealCircuitBreaker.Decision.TRIPPED -> {
                    Prefs(appCtx).forceKeepAccessibility = false
                    KeepAliveService.postCircuitBreakerTrippedNotification(appCtx)
                    KeepAliveService.sync(appCtx)
                    onResult?.invoke(false)
                    return false
                }
            }
        }

        val cr = appCtx.contentResolver
        val pkg = appCtx.packageName
        val cls = TouchpadService::class.java.name
        val currentFlat = readEnabledServices(appCtx)

        pendingZombieReenableRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingZombieReenableRunnable = null
        mainHandler.removeCallbacks(clearSelfUpdatingRunnable)

        if (state == AccessibilityRunState.DISABLED) {
            isSelfUpdating = true
            val ok = runCatching {
                val updated = addService(currentFlat, pkg, cls)
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, updated)
                Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            }.isSuccess
            mainHandler.postDelayed(clearSelfUpdatingRunnable, SELF_UPDATE_GUARD_MS)
            onResult?.invoke(ok)
            return ok
        }

        // ZOMBIE: toggle our service off briefly, then re-enable after 180ms to force AMS rebind.
        isSelfUpdating = true
        val removedOk = runCatching {
            val removed = removeService(currentFlat, pkg, cls)
            Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, removed)
        }.isSuccess
        if (!removedOk) {
            mainHandler.postDelayed(clearSelfUpdatingRunnable, SELF_UPDATE_GUARD_MS)
            onResult?.invoke(false)
            return false
        }

        val reenableRunnable = Runnable {
            pendingZombieReenableRunnable = null
            val freshFlat = readEnabledServices(appCtx)
            val readdedOk = runCatching {
                val readded = addService(freshFlat, pkg, cls)
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, readded)
                Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            }.isSuccess
            mainHandler.removeCallbacks(clearSelfUpdatingRunnable)
            mainHandler.postDelayed(clearSelfUpdatingRunnable, SELF_UPDATE_GUARD_MS)
            onResult?.invoke(readdedOk)
        }
        pendingZombieReenableRunnable = reenableRunnable
        mainHandler.postDelayed(reenableRunnable, ZOMBIE_REBIND_DELAY_MS)
        return true
    }
}
